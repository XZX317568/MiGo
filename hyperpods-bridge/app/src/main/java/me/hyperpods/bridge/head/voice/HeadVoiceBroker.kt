package me.hyperpods.bridge.head.voice

import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.util.UUID

/** One local consumer and one authenticated host connection. No content is persisted. */
internal object HeadVoiceBroker {
    private data class Connection(val token: String, val host: IHeadVoiceHost, val death: IBinder.DeathRecipient,
        val work: HeadVoiceWorkBudget.Lane, var issuedThrough: Long = 0, var ackedThrough: Long = 0,
        var cancelTimeout: Runnable? = null)
    private data class Operation(val owner: NativeHeadVoice, val sessionId: String, val generation: Long, val speech: Boolean,
        var listeningStarted: Boolean = false)
    private val main = Handler(Looper.getMainLooper())
    private var connection: Connection? = null
    private var owner: NativeHeadVoice? = null
    private var operation: Operation? = null
    private var session: Operation? = null
    private var generation = 0L
    private data class Readiness(val link: Connection, val client: NativeHeadVoice, val address: String,
        var reason: String? = "正在检查小爱语音状态", var completedAt: Long? = null)
    private var readiness: Readiness? = null
    private val workBudget = HeadVoiceWorkBudget()
    private var disconnectedReason = "小爱桥接尚未连接；请启用小爱 LSPosed 作用域并重载小爱"

    @Synchronized private fun cancelRemote(link: Connection, active: Operation) {
        if (active.generation <= link.ackedThrough) return
        link.issuedThrough = maxOf(link.issuedThrough, active.generation)
        if (link.cancelTimeout == null && connection === link) {
            val timeout = object : Runnable {
                override fun run() {
                    synchronized(this@HeadVoiceBroker) {
                        // removeCallbacks cannot recall a timer already dequeued by the Looper.
                        // Only this exact outstanding deadline may retire its cancellation window.
                        if (link.cancelTimeout !== this || connection !== link) return
                        link.cancelTimeout = null
                        if (link.ackedThrough < link.issuedThrough)
                            disconnect(link.token, "小爱语音取消超时，已停用此连接；请重载小爱后重试")
                    }
                }
            }
            link.cancelTimeout = timeout
            // One earliest unacknowledged deadline. A burst never extends this window.
            main.postDelayed(timeout, 2_000)
        }
        val accepted = link.work.cancelThrough(active.generation) {
            runCatching { link.host.cancel(link.token, active.sessionId, active.generation) }
                .onSuccess { acknowledgeCancellation(link, active.generation) }
                .onFailure { disconnect(link.token, "小爱语音取消失败，已停用此连接；请重载小爱后重试") }
                // Let the lane distinguish a failed attempt from a remotely acknowledged revoke.
                .getOrThrow()
        }
        if (!accepted) disconnect(link.token, "小爱语音取消无响应，已停用此连接；请重载小爱后重试")
    }

    @Synchronized private fun acknowledgeCancellation(link: Connection, generation: Long) {
        link.ackedThrough = maxOf(link.ackedThrough, generation)
        if (link.ackedThrough >= link.issuedThrough) {
            link.cancelTimeout?.let(main::removeCallbacks)
            link.cancelTimeout = null
        }
    }

    @Synchronized fun connect(host: IHeadVoiceHost): String {
        val work = workBudget.acquire() ?: run {
            disconnectedReason = "小爱语音工作线程仍被旧连接占用，请重载 HyperPods 后重试"
            throw IllegalStateException(disconnectedReason)
        }
        val token = UUID.randomUUID().toString()
        val death = IBinder.DeathRecipient { disconnect(token, "小爱进程已退出") }
        try {
            host.asBinder().linkToDeath(death, 0)
            check(host.asBinder().isBinderAlive)
        } catch (failure: Throwable) {
            runCatching { host.asBinder().unlinkToDeath(death, 0) }
            work.close()
            throw failure
        }
        connection?.let { old -> disconnect(old.token, "小爱语音连接已更新") }
        connection = Connection(token, host, death, work)
        readiness = null
        owner?.let { client -> main.post { client.listener.onReadinessChanged() } }
        return token
    }

    @Synchronized fun disconnect(token: String, reason: String) {
        val old = connection?.takeIf { it.token == token } ?: return
        connection = null
        old.cancelTimeout?.let(main::removeCallbacks)
        old.cancelTimeout = null
        disconnectedReason = reason
        readiness = null
        val active = session
        operation = null
        session = null
        if (active != null) cancelRemote(old, active)
        old.work.close()
        runCatching { old.host.asBinder().unlinkToDeath(old.death, 0) }
        if (active != null) notifyInterrupted(active, reason)
        owner?.let { client -> main.post { client.listener.onReadinessChanged() } }
    }

    @Synchronized fun claim(client: NativeHeadVoice) {
        if (owner === client) return
        owner?.let { cancelOwner(it, "头部动作控制会话已更新") }
        owner = client
        readiness = null
    }

    @Synchronized fun release(client: NativeHeadVoice) {
        cancelOwner(client, null)
        if (owner === client) owner = null
        if (readiness?.client === client) readiness = null
    }

    @Synchronized fun readiness(client: NativeHeadVoice): String? {
        if (owner !== client) return "头部动作语音由另一个控制会话占用"
        val link = connection ?: return disconnectedReason
        val address = client.outputAddress.orEmpty()
        val cached = readiness?.takeIf { it.link === link && it.client === client && it.address == address }
        if (cached != null && (cached.completedAt == null || SystemClock.elapsedRealtime() - cached.completedAt!! < 2_000))
            return cached.reason
        val query = Readiness(link, client, address)
        readiness = query
        if (!link.work.request {
                val reason = runCatching { link.host.readiness(address)?.takeIf { it.isNotBlank() } }
                    .getOrDefault("小爱语音连接中断")
                main.post { completeReadiness(query, reason) }
            }) {
            query.reason = "小爱语音服务无响应，请稍后重试"
            query.completedAt = SystemClock.elapsedRealtime()
        }
        main.postDelayed({ completeReadiness(query, "小爱语音状态查询超时") }, 3_000)
        return query.reason
    }

    @Synchronized fun admissionReason(client: NativeHeadVoice): String? = when {
        owner !== client -> "头部动作语音由另一个控制会话占用"
        connection == null -> disconnectedReason
        else -> null
    }

    @Synchronized private fun completeReadiness(query: Readiness, reason: String?) {
        if (readiness !== query || query.completedAt != null || connection !== query.link ||
            owner !== query.client || query.client.outputAddress != query.address) return
        query.reason = reason
        query.completedAt = SystemClock.elapsedRealtime()
        main.post {
            val current = synchronized(this) { readiness === query && owner === query.client }
            if (current) query.client.listener.onReadinessChanged()
        }
    }

    @Synchronized fun start(client: NativeHeadVoice, sessionId: String, text: String?) {
        if (sessionId.isBlank() || sessionId.length > 128 || text != null && (text.isBlank() || text.length > HeadVoiceProtocol.MAX_TEXT)) {
            main.post { client.listener.onInterrupted(sessionId, "语音会话或内容无效") }
            return
        }
        client.admissionReason()?.let { reason -> main.post { client.listener.onInterrupted(sessionId, reason) }; return }
        val link = connection ?: return
        cancelOwner(client, null)
        if (connection !== link) {
            main.post { client.listener.onInterrupted(sessionId, disconnectedReason) }
            return
        }
        val next = Operation(client, sessionId, ++generation, text != null)
        operation = next
        session = next
        val address = client.outputAddress.orEmpty()
        main.postDelayed({ expire(next) }, if (text != null) HeadVoiceTiming.SPEECH_OPERATION_MS else HeadVoiceTiming.LISTEN_OPERATION_MS)
        if (!link.work.request {
                if (!isCurrent(link, next, address)) return@request
                runCatching {
                    // Revalidate native occupancy outside the monitor, immediately before dispatch.
                    val reason = link.host.readiness(address)?.takeIf { it.isNotBlank() }
                    if (reason != null) { fail(next, reason); return@request }
                    if (!isCurrent(link, next, address)) return@request
                    if (text != null) link.host.speak(link.token, sessionId, next.generation, address, text)
                    else link.host.listen(link.token, sessionId, next.generation, address)
                    // If cancellation won the race, revoke again after a delayed native ingress.
                    if (!isCurrent(link, next, address)) cancelRemote(link, next)
                }.onFailure { fail(next, "小爱语音请求失败，未自动重试") }
            }) fail(next, "小爱语音服务无响应，请稍后重试")
    }

    @Synchronized private fun isCurrent(link: Connection, expected: Operation, address: String) =
        connection === link && session === expected && owner === expected.owner && expected.owner.outputAddress == address

    @Synchronized private fun fail(expected: Operation, reason: String) {
        if (operation === expected) cancelOwner(expected.owner, reason)
    }

    @Synchronized fun cancel(client: NativeHeadVoice, sessionId: String) {
        if (session?.let { it.owner === client && it.sessionId == sessionId } == true) cancelOwner(client, null)
    }

    @Synchronized fun cancelOwner(client: NativeHeadVoice, reason: String?) {
        val old = session?.takeIf { it.owner === client } ?: return
        operation = null
        session = null
        connection?.let { cancelRemote(it, old) }
        if (reason != null) notifyInterrupted(old, reason)
    }

    @Synchronized private fun expire(expected: Operation) {
        if (operation != expected) return
        cancelOwner(expected.owner, "小爱语音会话超时")
    }

    fun report(token: String, sessionId: String, generation: Long, event: Int, value: String) {
        main.post {
            val accepted = synchronized(this) {
                if (connection?.token != token) return@synchronized null
                val active = (if (event == HeadVoiceProtocol.INTERRUPTED) session else operation) ?: return@synchronized null
                if (active.sessionId != sessionId || active.generation != generation) return@synchronized null
                if (event == HeadVoiceProtocol.LISTENING_STARTED) {
                    if (active.speech || active.listeningStarted || value !in setOf("phone", "headset")) return@synchronized null
                    active.listeningStarted = true
                    return@synchronized active
                }
                if (event != HeadVoiceProtocol.INTERRUPTED &&
                    event != if (active.speech) HeadVoiceProtocol.SPEECH_FINISHED else HeadVoiceProtocol.RECOGNITION) return@synchronized null
                operation = null
                if (event == HeadVoiceProtocol.INTERRUPTED) session = null
                active
            } ?: return@post
            when (event) {
                HeadVoiceProtocol.LISTENING_STARTED -> accepted.owner.listener.onListeningStarted(sessionId, value == "headset")
                HeadVoiceProtocol.SPEECH_FINISHED -> accepted.owner.listener.onSpeechFinished(sessionId)
                HeadVoiceProtocol.RECOGNITION -> if (value.isNotBlank()) accepted.owner.listener.onRecognition(sessionId, value)
                    else accepted.owner.listener.onInterrupted(sessionId, "没有听清回复内容")
                HeadVoiceProtocol.INTERRUPTED -> accepted.owner.listener.onInterrupted(sessionId, value.ifBlank { "小爱语音会话已中止" })
            }
        }
    }

    private fun notifyInterrupted(active: Operation, reason: String) {
        main.post { active.owner.listener.onInterrupted(active.sessionId, reason) }
    }
}
