/*
 * Native symbol/callback adapter derived from Mika's XiaoAiEnhancementHook / XiaoAiAsrSessions.
 * Copyright Mika contributors. Source: https://github.com/wangzan101/Mika (Apache-2.0).
 * HyperPods owns only its explicit Binder sessions; no Mika task/router code is included.
 */
package me.hyperpods.bridge.head.voice

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.BuildConfig
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Install from both Xposed entrypoints; once per native XiaoAI main process. */
object NativeHeadVoiceHook {
    private val installations = HeadVoiceInstallationSlot()

    @JvmStatic fun install(packageName: String, classLoader: ClassLoader) {
        if (packageName != HeadVoiceProtocol.HOST) return
        val ticket = installations.acquire() ?: return
        val attached = AtomicBoolean()
        val attachHook = AtomicReference<XC_MethodHook.Unhook?>()
        fun release() {
            runCatching { attachHook.getAndSet(null)?.unhook() }
            installations.release(ticket)
        }
        fun attach(context: Context) {
            if (!installations.owns(ticket)) return
            if (Application.getProcessName() != HeadVoiceProtocol.HOST) { release(); return }
            if (!attached.compareAndSet(false, true)) return
            runCatching { attachHook.getAndSet(null)?.unhook() }
            runCatching {
                Client(context.applicationContext ?: context, classLoader,
                    { installations.owns(ticket) }, ::release).install()
            }.onFailure {
                release()
                XposedBridge.log("HyperPods/HeadVoice: native adapter initialization unavailable build=${BuildConfig.VERSION_NAME}")
            }
        }
        runCatching {
            val current = runCatching {
                XposedHelpers.callStaticMethod(XposedHelpers.findClass("android.app.ActivityThread", null), "currentApplication") as? Application
            }.getOrNull()
            if (current != null) attach(current) else {
                attachHook.set(XposedHelpers.findAndHookMethod(Application::class.java, "attach", Context::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) { attach(param.args[0] as Context) }
                    }))
                if (attached.get() || !installations.owns(ticket)) runCatching { attachHook.getAndSet(null)?.unhook() }
            }
        }.onFailure { release() }
    }

    private class Client(private val context: Context, private val loader: ClassLoader,
        isCurrent: () -> Boolean, release: () -> Unit) {
        private val main = Handler(Looper.getMainLooper())
        private val ownership = HeadVoiceOwnership()
        private val requests = HeadVoiceRequestGate()
        private val sessionLock = Any()
        private data class VoiceSession(val request: HeadVoiceRequestGate.Ticket, val lease: HeadVoiceOwnership.Lease)
        private val route = HeadVoiceAudioRoute(context)
        private val hookInstallation = HeadVoiceHookInstallation()
        private val tts = NativeHeadTts(context, loader, route, object : NativeHeadTts.Callbacks {
            override fun onFinished(sessionId: String, generation: Long) {
                val lease = synchronized(sessionLock) {
                    session?.takeIf { it.request.nativeId == sessionId && it.request.generation == generation &&
                        requests.matches(it.request) && ownership.finishSpeech(it.lease, now()) }
                } ?: return
                // Keep the interaction lease during the user's OFFER/CONFIRM pause.
                report(lease.request, HeadVoiceProtocol.SPEECH_FINISHED)
            }
            override fun onFailed(sessionId: String, generation: Long, reason: String) = componentFailed(sessionId, generation, reason)
        })
        private val asr: NativeHeadAsr = NativeHeadAsr(context, loader, route, object : NativeHeadAsr.Callbacks {
            override fun onListeningStarted(id: String, generation: Long, headsetMicrophone: Boolean) {
                val lease = session?.takeIf { it.request.nativeId == id && it.request.generation == generation && current(it) } ?: return
                report(lease.request, HeadVoiceProtocol.LISTENING_STARTED, if (headsetMicrophone) "headset" else "phone")
            }
            override fun onResult(id: String, generation: Long, text: String) {
                val lease = synchronized(sessionLock) {
                    session?.takeIf { it.request.nativeId == id && it.request.generation == generation &&
                        requests.matches(it.request) && ownership.finishListening(it.lease, now()) }
                } ?: return
                report(lease.request, HeadVoiceProtocol.RECOGNITION, text)
            }
            override fun onFailed(id: String, generation: Long, reason: String) = componentFailed(id, generation, reason)
        })
        private val signers = runCatching { HeadVoiceProtocol.appSigners(context) }.getOrDefault(emptySet())
        @Volatile private var bridge: IHeadVoiceBridge? = null
        @Volatile private var token = ""
        @Volatile private var session: VoiceSession? = null
        @Volatile private var failure: String? = "小爱适配器尚未初始化"
        @Volatile private var externalBusyUntil = 0L
        private val externalGeneration = AtomicLong()
        private var bound = false
        private var bridgeDeath: IBinder.DeathRecipient? = null
        private var bridgeWork: HeadVoiceClientLifecycle.RemoteConnection? = null
        private data class Disconnected(val voice: VoiceSession?, val service: IHeadVoiceBridge?,
            val token: String, val death: IBinder.DeathRecipient?, val work: HeadVoiceClientLifecycle.RemoteConnection?)
        private val lifecycle: HeadVoiceClientLifecycle = HeadVoiceClientLifecycle(main, isCurrent,
            initialize = {
                failure = HeadVoiceProtocol.hostReason(context)
                check(failure == null) { failure.orEmpty() }
                failure = "小爱原生接口正在初始化"
                resolveContract()
                hookInstallation.install { installNativeHooks() }
                failure = null
                XposedBridge.log("HyperPods/HeadVoice: hooks ready build=${BuildConfig.VERSION_NAME} process=${Application.getProcessName()}")
            }, bind = { bind() }, cleanup = {
                // This Handler belongs only to this adapter; invalidate callbacks before releasing
                // its generation. Failed installers cannot rebind or affect their successor.
                failure = "小爱原生接口与 $HeadVoiceVersion 不匹配，请更新 HyperPods 适配"
                main.removeCallbacksAndMessages(null)
                runCatching { disconnected(notifyRemote = true) }
                unbind()
                hookInstallation.rollback()
                runCatching { tts.close() }
                runCatching { asr.close() }
            }, release = release, onFailure = {
                XposedBridge.log("HyperPods/HeadVoice: adapter unavailable build=${BuildConfig.VERSION_NAME} process=${Application.getProcessName()}")
            })

        private fun clazz(name: String): Class<*> = XposedHelpers.findClass(name, loader)
        private fun singleton(name: String): Any = XposedHelpers.callStaticMethod(clazz(name), "getInstance")
        private fun ui(): Any = XposedHelpers.callStaticMethod(clazz("com.xiaomi.voiceassistant.n0"), "getUiManagerBridge")
        private fun now() = SystemClock.elapsedRealtime()

        private val host = object : IHeadVoiceHost.Stub() {
            override fun readiness(address: String): String? {
                HeadVoiceProtocol.checkApp(context, signers)
                return reason(address)
            }
            override fun speak(connection: String, sessionId: String, generation: Long, address: String, text: String) {
                HeadVoiceProtocol.checkApp(context, signers)
                require(sessionId.length in 1..128 && text.length in 1..HeadVoiceProtocol.MAX_TEXT && address.length <= 64)
                enqueue(connection, sessionId, generation) { startSpeech(it, address, text) }
            }
            override fun listen(connection: String, sessionId: String, generation: Long, address: String) {
                HeadVoiceProtocol.checkApp(context, signers)
                require(sessionId.length in 1..128 && address.length <= 64)
                enqueue(connection, sessionId, generation) { startListening(it, address) }
            }
            override fun cancel(connection: String, sessionId: String, generation: Long) {
                HeadVoiceProtocol.checkApp(context, signers)
                val old = synchronized(sessionLock) {
                    val cancelled = requests.cancel(connection, sessionId, generation) ?: return
                    if (session?.request === cancelled) detachSession() else null
                }
                stopVoice(old)
            }
        }

        private val retryBind = Runnable { bind() }

        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (!lifecycle.active) { unbind(); return }
                main.removeCallbacks(retryBind)
                runCatching {
                    val service = IHeadVoiceBridge.Stub.asInterface(binder)
                    val accepted = lifecycle.acceptConnection(connect = { service.connect(host) }, adopt = { connected, channel ->
                        val death = IBinder.DeathRecipient { connectionDied(binder, connected, channel) }
                        try {
                            binder.linkToDeath(death, 0)
                            disconnected(notifyRemote = true, invalidateAttempt = false)
                            synchronized(sessionLock) {
                                bridgeDeath = death
                                bridgeWork = channel
                                bridge = service
                                ownership.newConnection()
                                requests.connect(connected)
                                token = connected
                            }
                            check(binder.isBinderAlive)
                            rebindDelayMs = 2_000L
                            XposedBridge.log("HyperPods/HeadVoice: bridge connected build=${BuildConfig.VERSION_NAME} process=${Application.getProcessName()}")
                        } catch (failure: Throwable) {
                            runCatching { binder.unlinkToDeath(death, 0) }
                            throw failure
                        }
                    }, discard = { service.disconnect(it) })
                    if (!accepted && bridge == null) { unbind(); scheduleRebind() }
                }.onFailure {
                    val wasBound = bound
                    disconnected()
                    unbind()
                    if (wasBound) scheduleRebind()
                }
            }
            override fun onServiceDisconnected(name: ComponentName) { disconnected() }
            override fun onNullBinding(name: ComponentName) { disconnected(); unbind() }
            override fun onBindingDied(name: ComponentName) { disconnected(); unbind(); scheduleRebind() }
        }

        fun install() = lifecycle.install()

        private fun hook(type: Class<*>, name: String, vararg parameters: Any?) {
            val installedHook = XposedHelpers.findAndHookMethod(type, name, *parameters)
            hookInstallation.own { installedHook.unhook() }
        }

        private fun resolveContract() {
            tts.resolveContract()
            asr.resolveContract()
            XposedHelpers.findMethodExact(clazz("p31.g"), "isTtsPlaying", *emptyArray<Class<*>>())
            XposedHelpers.findMethodExact(clazz("p31.g"), "startAsr", Intent::class.java)
            XposedHelpers.findMethodExact(clazz("p31.g"), "startSpeechRecognizeByVoice", Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Intent::class.java)
            XposedHelpers.findMethodExact(clazz("com.xiaomi.voiceassist.engine.context.n1"), "startAsr", clazz("w31.c"))
            XposedHelpers.findMethodExact(clazz("com.xiaomi.voiceassist.engine.context.n1"), "startSpeech", clazz("w31.c"))
            XposedHelpers.findMethodExact(clazz("com.xiaomi.voiceassistant.UiManager"), "addTtsAndCard", String::class.java,
                Int::class.javaPrimitiveType, clazz("g21.a"))
            XposedHelpers.findMethodExact(clazz("io1.w"), "cancelCurrentQuery", *emptyArray<Class<*>>())
        }

        private fun reason(address: String): String? {
            if (!lifecycle.active) return failure ?: "小爱语音适配器已停用"
            failure?.let { return it }
            if (bridge == null || token.isEmpty()) return "小爱语音桥接尚未连接"
            if (now() < externalBusyUntil) return "小爱正在处理其他语音任务"
            val occupied = runCatching {
                val conversation = singleton("p31.g")
                val output = XposedHelpers.callMethod(conversation, "getOutImplCallback")
                // Native playback can outlast the entry timeout. Our isolated player does not
                // set this ordinary-assistant flag, so it remains a live occupancy signal.
                XposedHelpers.callMethod(conversation, "isTtsPlaying") == true ||
                listOf("isSkillModeActive", "isNeedInterceptRequest", "isStickyBootstrapMode", "isAwaitingNewUserName", "isIntentionalBallMode")
                    .any { XposedHelpers.callMethod(output, it) == true } ||
                    XposedHelpers.callMethod(ui(), "isGroupMode") == true
            }.getOrNull() ?: return "无法核实小爱当前会话状态"
            if (occupied) return "小爱正在处理其他助手任务"
            return route.reason(address)
        }

        private var rebindDelayMs = 2_000L
        private fun scheduleRebind() {
            main.removeCallbacks(retryBind)
            if (!lifecycle.active) return
            val delay = rebindDelayMs
            rebindDelayMs = (rebindDelayMs * 2L).coerceAtMost(120_000L)
            main.postDelayed(retryBind, delay)
        }

        private fun bind() {
            if (!lifecycle.active || bound || signers.isEmpty()) return
            bound = runCatching {
                context.bindService(Intent().setComponent(ComponentName(BuildConfig.APPLICATION_ID, HeadVoiceProtocol.SERVICE)),
                    connection, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
            if (!bound) scheduleRebind()
        }

        private fun unbind() {
            if (!bound) return
            bound = false
            runCatching { context.unbindService(connection) }
        }

        private fun disconnected(notifyRemote: Boolean = false, invalidateAttempt: Boolean = true,
            expectedChannel: HeadVoiceClientLifecycle.RemoteConnection? = null) {
            val previous = synchronized(sessionLock) {
                // A posted old report/death failure may outlive both a pending handshake and
                // its adoption. Clear only its own channel; never invalidate a newer attempt.
                if (expectedChannel != null && bridgeWork !== expectedChannel) return
                if (invalidateAttempt) lifecycle.invalidateConnection(expectedChannel?.attempt)
                requests.disconnect(token)
                val old = Disconnected(detachSession(), bridge, token, bridgeDeath, bridgeWork)
                bridge = null
                bridgeDeath = null
                bridgeWork = null
                token = ""
                old
            }
            stopVoice(previous.voice)
            val service = previous.service
            if (service != null) {
                previous.death?.let { runCatching { service.asBinder().unlinkToDeath(it, 0) } }
                if (notifyRemote && previous.token.isNotEmpty()) {
                    previous.work?.close { runCatching { service.disconnect(previous.token) } }
                } else previous.work?.close()
            }
        }

        private fun connectionDied(binder: IBinder, connection: String,
            channel: HeadVoiceClientLifecycle.RemoteConnection) {
            val old = synchronized(sessionLock) {
                if (!lifecycle.active || bridge?.asBinder() !== binder || token != connection || bridgeWork !== channel) return
                requests.disconnect(connection)
                detachSession()
            }
            stopVoice(old)
            main.post {
                if (bridge?.asBinder() === binder && token == connection && bridgeWork === channel)
                    disconnected(expectedChannel = channel)
            }
        }

        private fun enqueue(connection: String, id: String, generation: Long, start: (HeadVoiceRequestGate.Ticket) -> Unit) {
            val accepted = synchronized(sessionLock) {
                if (!lifecycle.active) return
                val request = requests.offer(connection, id, generation) ?: return
                request to detachSession()
            }
            stopVoice(accepted.second)
            main.post { if (lifecycle.active && requests.matches(accepted.first)) start(accepted.first) }
        }

        private fun componentFailed(id: String, generation: Long, reason: String) {
            val request = session?.request?.takeIf { it.nativeId == id && it.generation == generation } ?: return
            failRequest(request, reason)
        }

        private fun failRequest(request: HeadVoiceRequestGate.Ticket, reason: String) {
            val old = synchronized(sessionLock) {
                if (!requests.matches(request)) return
                requests.revoke()
                if (session?.request === request) detachSession() else null
            }
            stopVoice(old)
            report(request, HeadVoiceProtocol.INTERRUPTED, reason)
        }

        private fun startSpeech(request: HeadVoiceRequestGate.Ticket, address: String, text: String) {
            if (!requests.matches(request)) return
            reason(address)?.let { failRequest(request, it); return }
            val active = begin(request, HeadVoiceOwnership.Phase.SPEAKING) ?: return
            tts.speak(request.nativeId, request.generation, address, text) { current(active) }
            scheduleDeadline(active)
        }

        private fun startListening(request: HeadVoiceRequestGate.Ticket, address: String) {
            if (!requests.matches(request)) return
            reason(address)?.let { failRequest(request, it); return }
            if (route.manager.isMicrophoneMute) { failRequest(request, "麦克风已关闭"); return }
            val active = begin(request, HeadVoiceOwnership.Phase.LISTENING) ?: return
            asr.listen(request.nativeId, request.generation, address) { current(active) }
            scheduleDeadline(active)
        }

        private fun begin(request: HeadVoiceRequestGate.Ticket, phase: HeadVoiceOwnership.Phase): VoiceSession? =
            synchronized(sessionLock) {
                if (!requests.matches(request)) return@synchronized null
                ownership.begin(request.nativeId, request.generation, phase, now())?.let {
                    VoiceSession(request, it).also { active -> session = active }
                }
            }

        private fun current(active: VoiceSession) = lifecycle.active && session === active && requests.matches(active.request) && ownership.matches(active.lease, now())

        private fun scheduleDeadline(active: VoiceSession) {
            main.postDelayed({
                if (session === active && ownership.active() == active.lease) failRequest(active.request, "小爱语音会话超时")
            }, (active.lease.deadline - now()).coerceAtLeast(1))
        }

        private fun report(request: HeadVoiceRequestGate.Ticket, event: Int, value: String = "") {
            val captured = synchronized(sessionLock) {
                if (!lifecycle.active || token != request.connection) return
                val service = bridge ?: return
                val channel = bridgeWork ?: return
                service to channel
            }
            val (service, channel) = captured
            channel.event(request.generation, event != HeadVoiceProtocol.LISTENING_STARTED) {
                runCatching { service.report(request.connection, request.id, request.generation, event, value) }
                    .onFailure { connectionDied(service.asBinder(), request.connection, channel) }
            }
        }

        /** Called under sessionLock; output operations never wait while holding this lock. */
        private fun detachSession(): VoiceSession? {
            ownership.revoke()
            return session.also { session = null }
        }

        private fun stopVoice(old: VoiceSession?) {
            if (old == null) return
            val request = old.request
            tts.preempt(request.nativeId, request.generation)
            asr.preempt(request.nativeId, request.generation)
            val cleanup = Runnable {
                tts.cancel(request.nativeId, request.generation)
                asr.cancel(request.nativeId, request.generation)
            }
            if (Looper.myLooper() === main.looper) cleanup.run() else main.post(cleanup)
        }

        private fun revoke(reason: String, report: Boolean = true) {
            val previous = synchronized(sessionLock) { requests.revoke() to detachSession() }
            stopVoice(previous.second)
            if (report) previous.first?.let { report(it, HeadVoiceProtocol.INTERRUPTED, reason) }
        }

        /** Revoke only our instances before a new native request enters. */
        private fun externalEntry(busyMillis: Long = 35_000) {
            if (!lifecycle.active) return
            val previous = synchronized(sessionLock) {
                externalGeneration.incrementAndGet()
                externalBusyUntil = if (busyMillis == 0L) 0 else now() + busyMillis
                requests.revoke() to detachSession()
            }
            stopVoice(previous.second)
            previous.first?.let { request -> main.post { report(request, HeadVoiceProtocol.INTERRUPTED, "小爱正在处理其他语音任务") } }
        }

        private fun installNativeHooks() {
            tts.install { hookInstallation.own(it) }
            asr.install { hookInstallation.own(it) }
            fun externalHook() = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) { if (hookInstallation.ready) externalEntry() }
            }
            hook(clazz("p31.g"), "startSpeechRecognizeByVoice", Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Intent::class.java, externalHook())
            hook(clazz("p31.g"), "startAsr", Intent::class.java, externalHook())
            hook(clazz("com.xiaomi.voiceassist.engine.context.n1"), "startAsr", clazz("w31.c"), externalHook())
            hook(clazz("com.xiaomi.voiceassist.engine.context.n1"), "startSpeech", clazz("w31.c"), externalHook())
            hook(clazz("com.xiaomi.voiceassistant.UiManager"), "addTtsAndCard", String::class.java,
                Int::class.javaPrimitiveType, clazz("g21.a"), object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!lifecycle.active || !hookInstallation.ready) return
                        externalEntry(45_000)
                        val expected = externalGeneration.get()
                        val original = param.args[2]
                        param.args[2] = Proxy.newProxyInstance(loader, arrayOf(clazz("g21.a"))) { proxy, method, args ->
                            if (method.name == "onPlayFinish") main.post {
                                if (lifecycle.active && externalGeneration.get() == expected) externalBusyUntil = 0
                            }
                            if (original != null) {
                                try {
                                    method.invoke(original, *(args ?: emptyArray()))
                                } catch (e: java.lang.reflect.InvocationTargetException) {
                                    throw e.targetException
                                }
                            } else when (method.name) {
                                "hashCode" -> System.identityHashCode(proxy)
                                "equals" -> proxy === args?.firstOrNull()
                                "toString" -> "HyperPodsExternalTtsObserver"
                                else -> defaultReturnValue(method.returnType)
                            }
                        }
                    }
                })
            hook(clazz("io1.w"), "cancelCurrentQuery", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!lifecycle.active || !hookInstallation.ready) return
                    externalEntry(0)
                }
            })
        }

        private fun defaultReturnValue(type: Class<*>): Any? = when (type) {
            Boolean::class.javaPrimitiveType -> false
            Byte::class.javaPrimitiveType -> 0.toByte()
            Short::class.javaPrimitiveType -> 0.toShort()
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            Char::class.javaPrimitiveType -> '\u0000'
            else -> null
        }

        companion object { private const val HeadVoiceVersion = HeadVoiceProtocol.VERSION }
    }
}
