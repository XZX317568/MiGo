package me.hyperpods.bridge.head.comms

import android.app.Notification
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.head.HeadReplyAuthorization
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

/** Host-process state; no targets, account identities or dictated text are persisted. */
internal class NativeCommsRuntime(val context: Context, val loader: ClassLoader) {
    val main = Handler(Looper.getMainLooper())
    val instance = UUID.randomUUID().toString()
    private val signers = HeadCommsProtocol.appSigners(context)
    private val targets = ConcurrentHashMap<String, Target>()
    private val notifications = ConcurrentHashMap<String, String>()
    // Admission and immediate revocation share one short boundary. Never call a host,
    // adapter or Binder while holding it.
    private val admissionLock = Any()
    private var configurationGeneration = 0L
    private var pageGeneration = 0L
    @Volatile private var modernCallStatus: HeadModernCallStatus? = null
    @Volatile private var config = Bundle()
    private data class BridgeConnection(val remote: IHeadCommsBridge, val id: String)
    @Volatile private var activeConnection: BridgeConnection? = null
    private var connectionGeneration = 0L
    // A target is retired on the exact endpoint that admitted its publication, never a later bind.
    private val publications = mutableMapOf<String, BridgeConnection>()
    private var bound = false
    @Volatile var capabilities = 0
        set(value) {
            var pageLost = false
            synchronized(admissionLock) {
                if (field == value) return
                pageLost = (field and value.inv() and HeadCommsProtocol.PAGE_REPLY_CAPABILITIES) != 0
                if (pageLost) ++pageGeneration
                field = value
                // Include an admission that was already checking/inserting when loss arrived.
                targets.values.filter { !supports(it, value) }.forEach {
                    it.gate.invalidate(); it.preparation.cancel()
                }
            }
            onMain {
                if (pageLost) pageInvalidated.toList().forEach { runCatching(it) }
                targets.values.filter { !enabled(it) || it.gate.revoked() }.toList().forEach { remove(it.id) }
                publishCapabilities()
                publishModernCallState()
            }
        }
    val configured = mutableListOf<() -> Unit>()
    val pageInvalidated = mutableListOf<() -> Unit>()
    // Startup must be possible even when no call adapter has earned readiness yet.
    val callsRequested get() = config.let { it.getBoolean("enabled") && it.getBoolean("calls") }
    val callsEnabled get() = (capabilities and HeadCommsProtocol.CAP_CALLS) != 0 && callsRequested
    val messagesEnabled get() = (capabilities and HeadCommsProtocol.CAP_REPLY) != 0 && config.getBoolean("enabled") && config.getBoolean("notifications") && config.getBoolean("messages_selected")
    private val pageRepliesEnabled get() = messagesEnabled &&
        config.getInt(HeadCommsProtocol.PAGE_REPLY_CONTRACT) == 1 &&
        capabilities and HeadCommsProtocol.PAGE_REPLY_CAPABILITIES == HeadCommsProtocol.PAGE_REPLY_CAPABILITIES
    fun pageEpoch(): Long? = synchronized(admissionLock) {
        pageGeneration.takeIf { pageRepliesEnabled && activeConnection != null }
    }

    data class PageReply(val recipientLabel: String, val simSlot: Int)
    abstract class Target(val kind: Int, val requiresUnlock: Boolean = false, val pageReply: PageReply? = null) {
        val id: String = UUID.randomUUID().toString()
        val gate = HeadActionGate()
        val preparation = HeadReplyPreparation()
        @Volatile var preparationTimeout: Runnable? = null
        @Volatile var published = false
        open fun prepareReply(callback: (Int) -> Unit) { callback(HeadCommsProtocol.AUTH_ALLOWED) }
        abstract fun valid(): Boolean
        abstract fun perform(action: Int, text: String?, result: (Int) -> Unit)
        open fun cancelled() = Unit
    }
    private val host = object : IHeadCommsHost.Stub() {
        override fun configure(settings: Bundle) {
            HeadCommsProtocol.checkApp(context, signers)
            // Revoke now: host main may be blocked while an SMS worker is about to enter.
            val requested = Bundle(settings)
            val (generation, retired) = synchronized(admissionLock) {
                config = Bundle()
                ++pageGeneration
                val retired = targets.values.toList()
                retired.forEach { it.gate.invalidate(); it.preparation.cancel() }
                ++configurationGeneration to retired
            }
            main.post {
                // A setting change cancels old capabilities; ordinary messages are not replayed.
                retired.forEach { remove(it.id) }
                pageInvalidated.toList().forEach { runCatching(it) }
                synchronized(admissionLock) {
                    if (generation != configurationGeneration) return@post
                    config = requested
                }
                configured.toList().forEach { runCatching(it) }
            }
        }
        override fun isValid(target: String): Boolean {
            HeadCommsProtocol.checkApp(context, signers)
            return onMainValue { targets[target]?.let { enabled(it) && it.gate.available() && it.valid() } == true }
        }
        override fun perform(target: String, action: Int, text: String?, result: IHeadCommsResult) {
            HeadCommsProtocol.checkApp(context, signers)
            main.post {
                val item = targets[target]
                if (item == null || !enabled(item) || !runCatching { item.valid() }.getOrDefault(false) ||
                    (item.kind == HeadCommsProtocol.MESSAGE) != (action == HeadCommsProtocol.REPLY) ||
                    (action == HeadCommsProtocol.REPLY && (!item.preparation.authorized() || !directReplyAllowed())) ||
                    (action == HeadCommsProtocol.REPLY && (text.isNullOrBlank() || text.length > 4000)) || !item.gate.claim()) {
                    runCatching { result.completed(HeadCommsProtocol.FAILED) }; return@post
                }
                var finished = false
                val finish: (Int) -> Unit = { outcome ->
                    onMain {
                        if (!finished) {
                            finished = true
                            // Revoke queued native work before publishing a terminal result/timeout.
                            remove(item.id)
                            runCatching { result.completed(outcome) }
                        }
                    }
                }
                main.postDelayed({ finish(HeadCommsProtocol.UNKNOWN) }, 7_000L)
                runCatching { item.perform(action, text, finish) }.onFailure { finish(HeadCommsProtocol.UNKNOWN) }
            }
        }
        override fun prepareReply(target: String, result: IHeadCommsAuthorization) {
            HeadCommsProtocol.checkApp(context, signers)
            main.post {
                val item = targets[target] ?: run {
                    runCatching { result.completed(HeadCommsProtocol.AUTH_EXPIRED) }
                    return@post
                }
                val expectedConnection = activeConnection
                fun current() = expectedConnection != null && activeConnection === expectedConnection &&
                    owns(item) && item.kind == HeadCommsProtocol.MESSAGE && item.gate.available() &&
                    runCatching { item.valid() }.getOrDefault(false)
                if (!current() || !item.preparation.begin()) {
                    runCatching { result.completed(HeadCommsProtocol.AUTH_EXPIRED) }
                    return@post
                }
                fun finish(value: Int) = onMain {
                    val requested = HeadReplyAuthorization.fromWire(value)
                    val authorization = if (requested != HeadReplyAuthorization.ALLOWED || current()) requested else HeadReplyAuthorization.EXPIRED
                    if (item.preparation.complete(authorization)) {
                        item.preparationTimeout?.let(main::removeCallbacks)
                        item.preparationTimeout = null
                        val delivered = runCatching { result.completed(authorization.wireCode) }.isSuccess
                        if (!delivered || authorization != HeadReplyAuthorization.ALLOWED) remove(item.id)
                    }
                }
                item.preparationTimeout = Runnable { finish(HeadCommsProtocol.AUTH_TIMEOUT) }
                main.postDelayed(item.preparationTimeout!!, 7_000L)
                val system = HeadSystemAppLock.authorizeReply(context.packageName)
                if (system != HeadReplyAuthorization.ALLOWED) finish(system.wireCode)
                else if (!current()) finish(HeadCommsProtocol.AUTH_EXPIRED)
                else runCatching { item.prepareReply(::finish) }.onFailure { finish(HeadCommsProtocol.AUTH_UNAVAILABLE) }
            }
        }
        override fun cancel(target: String) {
            HeadCommsProtocol.checkApp(context, signers)
            // Binder arrival, not the later main runnable, is the cancellation boundary.
            // The adapter's final tryCommit shares this exact target's monitor.
            targets[target]?.let { it.gate.invalidate(); it.preparation.cancel() }
            main.post { remove(target) }
        }
    }
    private val retryBind = Runnable { bind() }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            main.removeCallbacks(retryBind)
            // Retire first, including any blocked publication on the previous connection.
            val attempt = disconnected() ?: return
            runCatching {
                val remote = IHeadCommsBridge.Stub.asInterface(binder) ?: return
                val endpoint = BridgeConnection(remote, remote.registerHost(context.packageName, host))
                val adopted = synchronized(admissionLock) {
                    if (attempt != connectionGeneration) false
                    else { activeConnection = endpoint; true }
                }
                if (!adopted) {
                    runCatching { remote.unregisterHost(endpoint.id) }
                    return
                }
                publishCapabilities()
                publishModernCallState()
                if (activeConnection === endpoint) {
                    rebindDelayMs = REBIND_INITIAL_MS
                    XposedBridge.log("HyperPods/HeadComms: bridge connected build=${BuildConfig.VERSION_NAME} process=${Application.getProcessName()} capabilities=$capabilities")
                }
            }.onFailure {
                val wasBound = bound
                if (disconnected(expectedAttempt = attempt) != null) {
                    unbind()
                    if (wasBound) scheduleRebind()
                }
            }
        }
        override fun onServiceDisconnected(name: ComponentName) { disconnected() }
        override fun onBindingDied(name: ComponentName) {
            disconnected()
            unbind()
            scheduleRebind()
        }
        override fun onNullBinding(name: ComponentName) {
            disconnected()
            unbind()
        }
    }
    private var rebindDelayMs = REBIND_INITIAL_MS
    private fun scheduleRebind() {
        main.removeCallbacks(retryBind)
        val delay = rebindDelayMs
        rebindDelayMs = (rebindDelayMs * 2L).coerceAtMost(REBIND_MAX_MS)
        main.postDelayed(retryBind, delay)
    }
    private fun unbind() {
        if (!bound) return
        bound = false
        runCatching { context.unbindService(connection) }
    }
    fun bind() {
        if (bound) return
        bound = runCatching { context.bindService(Intent().setComponent(ComponentName(BuildConfig.APPLICATION_ID,
            HeadCommsProtocol.SERVICE)), connection, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!bound) scheduleRebind()
    }
    private fun publishCapabilities() {
        val endpoint = synchronized(admissionLock) { activeConnection } ?: return
        runCatching { endpoint.remote.capabilities(endpoint.id, capabilities) }.onFailure {
            val wasBound = bound
            if (disconnected(expected = endpoint) != null) {
                unbind()
                if (wasBound) scheduleRebind()
            }
        }
    }
    /** Called by the native adapter state observer. This diagnostic alone grants no capability. */
    fun reportModernCallState(phase: Int, reason: Int): HeadModernCallStatus {
        check(context.packageName == "com.tencent.mm")
        val state = synchronized(admissionLock) {
            HeadModernCallStatus.advance(modernCallStatus, phase, reason).also { modernCallStatus = it }
        }
        onMain { publishModernCallState() }
        return state
    }
    private fun publishModernCallState() {
        val state = modernCallStatus ?: return
        val endpoint = synchronized(admissionLock) { activeConnection } ?: return
        // A previously loaded App may not implement the appended diagnostic transaction yet.
        // Its ordinary communication contract remains usable; no readiness is inferred on failure.
        runCatching { endpoint.remote.modernCallState(endpoint.id, state.phase, state.reason) }
    }
    private fun disconnected(expected: BridgeConnection? = null, expectedAttempt: Long? = null): Long? {
        val (attempt, generation, retired) = synchronized(admissionLock) {
            if (expected != null && activeConnection !== expected ||
                expectedAttempt != null && connectionGeneration != expectedAttempt) return null
            activeConnection = null; config = Bundle()
            ++pageGeneration
            Triple(++connectionGeneration, ++configurationGeneration, targets.values.toList().onEach {
                it.gate.invalidate(); it.preparation.cancel()
            })
        }
        retired.forEach { remove(it.id) }
        // Always defer observers, including a main-thread replacement. Revocation above is
        // immediate, but a configure arriving in this same turn may supersede the loss.
        main.post {
            if (synchronized(admissionLock) { configurationGeneration != generation }) return@post
            pageInvalidated.toList().forEach { runCatching(it) }
            configured.toList().forEach { runCatching(it) }
        }
        return attempt
    }
    private fun supports(target: Target, bits: Int): Boolean {
        val required = when {
            target.pageReply != null -> HeadCommsProtocol.PAGE_REPLY_CAPABILITIES
            target.kind == HeadCommsProtocol.CALL -> HeadCommsProtocol.CAP_CALLS
            else -> HeadCommsProtocol.CAP_REPLY
        }
        return bits and required == required
    }
    private fun enabled(target: Target) = when {
        target.pageReply != null -> pageRepliesEnabled
        target.kind == HeadCommsProtocol.CALL -> callsEnabled
        else -> messagesEnabled
    }
    fun capture(notification: Notification, target: Target) {
        val admitted = synchronized(admissionLock) {
            if (target.pageReply != null || !messagesEnabled || target.gate.revoked()) false
            else {
                targets[target.id] = target
                true
            }
        }
        if (!admitted) {
            target.gate.invalidate()
            onMain { target.cancelled() }
            return
        }
        notification.extras.putString(HeadCommsProtocol.TOKEN, target.id)
        main.postDelayed({ remove(target.id) }, 120_000L)
    }
    fun captureReplyGuard(notification: Notification) = capture(notification, object : Target(HeadCommsProtocol.MESSAGE) {
        override fun valid() = false
        override fun perform(action: Int, text: String?, result: (Int) -> Unit) { result(HeadCommsProtocol.FAILED) }
    })
    fun offer(target: Target) {
        synchronized(admissionLock) {
            if (target.pageReply != null || !enabled(target) || target.gate.revoked()) return
            targets[target.id] = target
        }
        publish(target)
    }
    fun offerPageReply(target: Target): Boolean {
        val metadata = target.pageReply ?: return false
        val epoch = pageEpoch() ?: return false
        if (target.kind != HeadCommsProtocol.MESSAGE || !target.requiresUnlock ||
            !HeadCommsProtocol.validPageMetadata(metadata.recipientLabel, metadata.simSlot) ||
            !runCatching { target.valid() }.getOrDefault(false)) return false
        val endpoint = synchronized(admissionLock) {
            if (pageEpoch() != epoch || target.gate.revoked()) return false
            val endpoint = activeConnection ?: return false
            targets[target.id] = target
            publications[target.id] = endpoint
            endpoint
        }
        val accepted = runCatching {
            endpoint.remote.offerPageReply(endpoint.id, target.id, metadata.recipientLabel, metadata.simSlot)
        }.getOrDefault(false)
        val current = synchronized(admissionLock) {
            (accepted && activeConnection === endpoint && owns(target)).also {
                if (it) target.published = true
            }
        }
        if (!current) {
            remove(target.id)
            // Concurrent revocation may already have removed the local map entry. A late
            // successful offer must still be revoked on the original physical bridge/token.
            if (accepted) runCatching { endpoint.remote.removed(endpoint.id, target.id) }
        }
        return current
    }
    private fun publish(target: Target) {
        val endpoint = synchronized(admissionLock) {
            if (target.published || !owns(target)) return
            val endpoint = activeConnection ?: return
            publications[target.id] = endpoint
            endpoint
        }
        runCatching { endpoint.remote.available(endpoint.id, target.id, target.kind, target.requiresUnlock) }
            .onSuccess {
                // available() may block while remove() revokes this target. Re-check ownership
                // and mark publication in the same boundary as connection replacement/removal.
                val current = synchronized(admissionLock) {
                    (activeConnection === endpoint && owns(target)).also {
                        if (it) target.published = true
                    }
                }
                if (!current) runCatching { endpoint.remote.removed(endpoint.id, target.id) }
            }
            .onFailure { remove(target.id) }
    }
    fun remove(id: String) {
        val (target, endpoint) = synchronized(admissionLock) {
            val target = targets.remove(id) ?: return
            target.gate.invalidate()
            target.preparation.cancel()
            target to publications.remove(id)
        }
        target.preparationTimeout?.let(main::removeCallbacks)
        target.preparationTimeout = null
        onMain { target.cancelled() }
        notifications.entries.removeAll { it.value == id }
        endpoint?.let { runCatching { it.remote.removed(it.id, id) } }
    }
    fun prune() { targets.values.filter { !enabled(it) || !runCatching { it.valid() }.getOrDefault(false) }
        .toList().forEach { remove(it.id) } }
    fun owns(target: Target): Boolean = targets[target.id] === target && enabled(target) && !target.gate.revoked()
    /** Call immediately before entering the original app action, after its identity/auth checks. */
    fun tryCommit(target: Target): Boolean = owns(target) && target.gate.tryCommit()
    // This applies to our non-UI sends, not isValid(): the same target can guard an actual app-offered
    // RemoteInput, whose original PendingIntent keeps the application's own authentication behavior.
    fun directReplyAllowed(): Boolean = HeadSystemAppLock.authorizeReply(context.packageName) == HeadReplyAuthorization.ALLOWED
    fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    fun hookNotifications() {
        XposedBridge.hookAllMethods(NotificationManager::class.java, "notify", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val notification = param.args.lastOrNull() as? Notification ?: return
                val notificationId = param.args.getOrNull(param.args.size - 2) as? Int ?: return
                val tag = if (param.args.size == 3) param.args[0] as? String else null
                val key = "$tag:$notificationId"
                val token = notification.extras.getString(HeadCommsProtocol.TOKEN)
                val target = token?.let(targets::get)
                notifications[key]?.takeIf { it != token }?.let(::remove)
                if (target != null) {
                    notifications[key] = target.id
                    publish(target) // Registry is installed synchronously before Android posts the notification.
                    param.setObjectExtra("head_target", target.id)
                }
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.hasThrowable()) (param.getObjectExtra("head_target") as? String)?.let(::remove)
            }
        })
        XposedBridge.hookAllMethods(NotificationManager::class.java, "cancel", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val id = param.args.lastOrNull() as? Int ?: return
                val tag = if (param.args.size == 2) param.args[0] as? String else null
                notifications["$tag:$id"]?.let(::remove)
            }
        })
        XposedBridge.hookAllMethods(NotificationManager::class.java, "cancelAll", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) { notifications.values.toList().forEach(::remove) }
        })
    }
    companion object {
        private const val REBIND_INITIAL_MS = 2_000L
        private const val REBIND_MAX_MS = 120_000L
    }

    private fun onMainValue(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(block).getOrDefault(false)
        val ready = CountDownLatch(1)
        var result = false
        main.post { try { result = runCatching(block).getOrDefault(false) } finally { ready.countDown() } }
        return ready.await(1, TimeUnit.SECONDS) && result
    }
}
