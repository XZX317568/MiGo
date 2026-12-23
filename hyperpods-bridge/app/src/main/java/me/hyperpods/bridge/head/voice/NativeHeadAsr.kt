package me.hyperpods.bridge.head.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XCallback
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/** XiaoAI's own authenticated ASR core, with a private recorder and no assistant task dispatch. */
internal class NativeHeadAsr(
    private val context: Context,
    private val loader: ClassLoader,
    private val route: HeadVoiceAudioRoute,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onListeningStarted(id: String, generation: Long, headsetMicrophone: Boolean)
        fun onResult(id: String, generation: Long, text: String)
        fun onFailed(id: String, generation: Long, reason: String)
    }
    private class Job(val id: String, val generation: Long, val address: String, val event: Any,
        val flow: HeadAsrLifecycle, val isCurrent: () -> Boolean) {
        val prefix = "hyperpods_asr_${UUID.randomUUID()}"
        val lock = Any()
        var config: Any? = null
        var proxy: Any? = null
        @Volatile var engine: Any? = null
        var core: Any? = null
        @Volatile var recorder: AudioRecord? = null
        var focus: AudioFocusRequest? = null
        var started = false
        var workerStarted = false
        var disposed = false
        val inputId = AtomicInteger(-1)
    }
    private val main = Handler(Looper.getMainLooper())
    private val privacy = NativeHeadVoicePrivacy.forLoader(loader)
    private val owned = Collections.synchronizedMap(WeakHashMap<Any, Unit>())
    private var creating: Job? = null
    @Volatile private var active: Job? = null
    private var closed = false
    private fun requireMain() = check(Looper.myLooper() === main.looper)
    private fun live(job: Job) = active === job && job.flow.live() && job.isCurrent()
    private fun cls(name: String) = XposedHelpers.findClass(name, loader)
    private fun call(target: Any, name: String, vararg args: Any?): Any? = XposedHelpers.callMethod(target, name, *args)
    private fun static(name: String, method: String, vararg args: Any?): Any? = XposedHelpers.callStaticMethod(cls(name), method, *args)

    fun resolveContract() {
        privacy.resolveContract()
        XposedHelpers.findMethodExact(cls("com.xiaomi.voiceassist.engine.SpeechEngineHelper"), "createOptionalAuthModeSpeechEngine",
            Boolean::class.javaPrimitiveType, cls("p31.p"))
        XposedHelpers.findMethodExact(cls("com.xiaomi.voiceassist.engine.SpeechEngineHelper"), "destroySpeechEngine", cls("p31.c1"))
        for (field in listOf("D", "S", "K", "v")) XposedHelpers.findField(cls("p31.o0"), field)
        for (field in listOf("n", "p")) XposedHelpers.findField(cls("p31.c1"), field)
        XposedHelpers.findMethodExact(cls("p31.o0"), "H0", cls("com.xiaomi.ai.api.common.Instruction"))
        XposedHelpers.findMethodExact(cls("p31.o0"), "C0", cls("com.xiaomi.ai.error.AivsError"))
        XposedHelpers.findMethodExact(cls("com.xiaomi.ai.android.core.Engine"), "postData", ByteArray::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        XposedHelpers.findMethodExact(cls("com.xiaomi.ai.android.core.Engine"), "postEvent", cls("com.xiaomi.ai.api.common.Event"))
        XposedHelpers.findMethodExact(cls("com.xiaomi.ai.api.common.APIUtils"), "buildEvent",
            cls("com.xiaomi.ai.api.common.EventPayload"), List::class.java, String::class.java)
        XposedHelpers.findMethodExact(cls("com.xiaomi.ai.api.SpeechRecognizer\$RecognizeResult"), "getResults", *emptyArray<Class<*>>())
        XposedHelpers.findMethodExact(cls("com.xiaomi.ai.api.SpeechRecognizer\$RecognizeResultItem"), "getText", *emptyArray<Class<*>>())
        XposedHelpers.findField(cls("u51.f"), "o")
        XposedHelpers.findField(cls("w31.a"), "d")
    }

    fun install(ownUnhook: (() -> Unit) -> Unit) {
        requireMain()
        privacy.install(ownUnhook)
        XposedBridge.hookAllConstructors(cls("p31.o0"), object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
            override fun afterHookedMethod(param: MethodHookParam) {
                val job = creating ?: return
                val config = param.args.lastOrNull() ?: return
                if (runCatching { XposedHelpers.getObjectField(config, "b") }.getOrNull() != job.prefix) return
                owned[param.thisObject] = Unit
                job.engine = param.thisObject
            }
        }).forEach { unhook -> ownUnhook { unhook.unhook() } }
        fun hook(name: String, vararg args: Any?) {
            val unhook = XposedHelpers.findAndHookMethod(cls("p31.o0"), name, *args)
            ownUnhook { unhook.unhook() }
        }
        hook("H0", cls("com.xiaomi.ai.api.common.Instruction"), object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!owned.containsKey(param.thisObject)) return
                // Consume before the native logger, UI/NLP dispatcher and Mika's ordinary-ASR hook.
                param.result = null
                val job = active?.takeIf { it.engine === param.thisObject && live(it) } ?: return
                val instruction = param.args[0] ?: return
                runCatching {
                    val optional = call(instruction, "getDialogId") ?: return
                    if (call(optional, "isPresent") != true || call(optional, "get") != job.flow.dialog) return
                    when (call(instruction, "getFullName")) {
                        "SpeechRecognizer.StopCapture" -> main.post { endCapture(job) }
                        "SpeechRecognizer.RecognizeResult" -> {
                            val payload = call(instruction, "getPayload") ?: return
                            if (call(payload, "isFinal") != true) return
                            val first = (call(payload, "getResults") as? List<*>)?.firstOrNull()
                            val text = first?.let { call(it, "getText") as? String }
                            main.post { finish(job, text) }
                        }
                    }
                }.onFailure { main.post { fail(job, "小爱识音返回格式不匹配") } }
            }
        })
        hook("C0", cls("com.xiaomi.ai.error.AivsError"), object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!owned.containsKey(param.thisObject)) return
                param.result = null
                active?.takeIf { it.engine === param.thisObject }?.let { job -> main.post { fail(job, "小爱原生识音请求失败") } }
            }
        })
        for (method in listOf("c0", "d0", "e0")) {
            val parameters = if (method == "c0") arrayOf<Any?>(ByteArray::class.java) else emptyArray()
            hook(method, *parameters, object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (owned.containsKey(param.thisObject)) param.result = null
                }
            })
        }
    }

    @SuppressLint("MissingPermission")
    fun listen(id: String, generation: Long, address: String, isCurrent: () -> Boolean = { true }) {
        requireMain()
        check(!closed)
        active?.let { cancel(it.id, it.generation) }
        if (!isCurrent()) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            callbacks.onFailed(id, generation, "请允许小爱使用麦克风"); return
        }
        val event = runCatching { recognitionEvent() }.getOrElse {
            callbacks.onFailed(id, generation, "小爱识音参数未就绪"); return
        }
        val dialog = call(event, "getId") as? String
        if (dialog.isNullOrBlank()) { callbacks.onFailed(id, generation, "无法绑定小爱识音请求"); return }
        val job = Job(id, generation, address, event, HeadAsrLifecycle(dialog), isCurrent)
        active = job
        runCatching {
            check(live(job))
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs).setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener({ change ->
                    if (change < 0) fail(job, "其他音频任务已接管，本次口述已取消")
                }, main).build()
            synchronized(job.lock) {
                check(live(job))
                job.focus = focus
                check(route.manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            }
            check(route.reason(address) == null && !route.manager.isMicrophoneMute)
            val config = static("w31.a", "getDefaultConfigs")!!
            job.config = config
            privacy.prepareConfig(config)
            call(config, "putInt", "connection.keep_alive_type", 2)
            call(config, "putBoolean", "push.disable_push", true)
            call(config, "putBoolean", "track.enable", false)
            call(config, "putBoolean", "asr.enable_timeout", true)
            call(config, "putInt", "asr.max_audio_seconds", 15)
            call(config, "putInt", "asr.recv_timeout", 18)
            // postData accepts raw PCM; this SDK owns OPUS encoding (verified in core.l).
            call(config, "putBoolean", "asr.encoded_by_client", false)
            call(config, "putInt", "asr.bits", 16)
            call(config, "putInt", "asr.bitrate", 16000)
            call(config, "putInt", "asr.channel", 1)
            val nativeConfig = XposedHelpers.newInstance(cls("p31.p"))
            XposedHelpers.setObjectField(nativeConfig, "a", config)
            XposedHelpers.setObjectField(nativeConfig, "b", job.prefix)
            XposedHelpers.setBooleanField(nativeConfig, "c", false)
            check(live(job))
            creating = job
            val proxy = try { static("com.xiaomi.voiceassist.engine.SpeechEngineHelper", "createOptionalAuthModeSpeechEngine", false, nativeConfig)!! }
                finally { creating = null }
            job.proxy = proxy
            XposedHelpers.setBooleanField(proxy, "p", false)
            val engine = XposedHelpers.getObjectField(proxy, "n")
            check(job.engine === engine && owned.containsKey(engine))
            privacy.bindEngine(engine)
            job.core = call(engine, "getCoreEngine") ?: error("native core")
            if (!live(job)) { cancel(id, generation); return }
            awaitConnected(job, SystemClock.elapsedRealtime() + 6_000)
        }.onFailure { fail(job, "小爱识音未能启动，请检查麦克风、网络与音频占用") }
        main.postDelayed({ fail(job, "口述超时，请重新点头回复") }, 20_000)
    }

    private fun recognitionEvent(): Any {
        val output = call(static("p31.g", "getInstance")!!, "getOutImplCallback")!!
        val lang = (call(output, "getDialectTag") as? String)?.takeIf { it.isNotBlank() } ?: "cmn-Hans-CN"
        val config = XposedHelpers.newInstance(cls("com.xiaomi.ai.api.Settings\$AsrConfig"))
        call(config, "setLang", lang)
        call(config, "setVad", true)
        val tuning = XposedHelpers.newInstance(cls("com.xiaomi.ai.api.Settings\$AsrTuningParams"))
        call(tuning, "setEnableTimeout", true)
        call(config, "setTuningParams", tuning)
        val recognize = XposedHelpers.newInstance(cls("com.xiaomi.ai.api.SpeechRecognizer\$Recognize"))
        call(recognize, "setAsr", config)
        val control = static("com.xiaomi.voiceassist.engine.context.g0", "buildDisableTtsAndNlpContext")!!
        return static("com.xiaomi.ai.api.common.APIUtils", "buildEvent", recognize, listOf(control))!!
    }

    private fun awaitConnected(job: Job, deadline: Long) {
        if (!live(job)) { cancel(job.id, job.generation); return }
        if (runCatching { XposedHelpers.getBooleanField(job.engine, "K") }.getOrDefault(false)) {
            startCapture(job); return
        }
        if (SystemClock.elapsedRealtime() >= deadline) { fail(job, "小爱识音服务连接超时"); return }
        main.postDelayed({ awaitConnected(job, deadline) }, 50)
    }

    @SuppressLint("MissingPermission")
    private fun startCapture(job: Job) {
        runCatching {
            check(live(job))
            check(route.reason(job.address) == null && !route.manager.isMicrophoneMute)
            val size = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(size > 0)
            val recorder = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(size, 6400)).build()
            job.recorder = recorder
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            // Preference does not establish a route. The capture loop checks the real input;
            // it may be this headset or the phone microphone, never another connected device.
            val inputs = route.manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val input = inputs.firstOrNull { route.matches(it, job.address) } ?:
                inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                ?: error("No permitted microphone")
            check(recorder.setPreferredDevice(input))
            synchronized(job.lock) {
                check(live(job))
                check(call(job.core!!, "postEvent", job.event) == true)
                job.started = true
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                Thread({ capture(job, recorder) }, "HyperPodsHeadAsr").apply { isDaemon = true; start() }
                job.workerStarted = true
            }
            main.postDelayed({ endCapture(job) }, 15_000)
        }.onFailure { fail(job, "无法开始录音，请检查小爱麦克风权限和当前通话") }
    }

    private fun capture(job: Job, recorder: AudioRecord) {
        val data = ByteArray(1280)
        var routeCheckAt = 0L
        try {
            while (job.flow.capturing() && job.isCurrent()) {
                val count = recorder.read(data, 0, data.size, AudioRecord.READ_BLOCKING)
                if (!job.flow.capturing() || !job.isCurrent()) break
                check(count > 0 && count % 2 == 0)
                check(!route.manager.isMicrophoneMute)
                val input = recorder.routedDevice ?: error("No active microphone")
                check(input.type == AudioDeviceInfo.TYPE_BUILTIN_MIC || route.matches(input, job.address))
                if (job.inputId.compareAndSet(-1, input.id)) main.post {
                    if (live(job) && job.flow.capturing()) callbacks.onListeningStarted(job.id, job.generation,
                        input.type != AudioDeviceInfo.TYPE_BUILTIN_MIC)
                }
                check(job.inputId.get() == input.id)
                if (SystemClock.elapsedRealtime() >= routeCheckAt) {
                    check(route.reason(job.address) == null)
                    routeCheckAt = SystemClock.elapsedRealtime() + 500
                }
                synchronized(job.lock) {
                    if (job.flow.capturing() && job.isCurrent()) check(call(job.core!!, "postData", data, 0, count, false) == true)
                }
            }
        } catch (_: Throwable) {
            // stop() can wake a blocking read with an exception. A server StopCapture
            // has already ended capture but still owns the pending recognition final.
            if (job.flow.capturing()) main.post {
                if (job.flow.capturing()) fail(job, "本次录音已中断，请重新回复")
            }
        } finally {
            data.fill(0)
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            synchronized(job.lock) { if (job.recorder === recorder) job.recorder = null }
        }
    }

    private fun endCapture(job: Job) {
        if (!live(job) || !job.flow.endCapture()) return
        runCatching { job.recorder?.stop() }
        runCatching {
            synchronized(job.lock) {
                if (!live(job) || !job.started) return
                val end = XposedHelpers.newInstance(cls("com.xiaomi.ai.api.SpeechRecognizer\$RecognizeStreamFinished"))
                val event = static("com.xiaomi.ai.api.common.APIUtils", "buildEvent", end, null, job.flow.dialog)!!
                check(call(job.core!!, "postData", null, 0, 0, true) == true)
                check(call(job.core!!, "postEvent", event) == true)
            }
        }.onFailure { fail(job, "小爱未能完成本次识音") }
    }

    private fun finish(job: Job, text: String?) {
        if (!live(job) || !job.flow.finish(job.flow.dialog, true)) return
        active = null
        dispose(job)
        if (text.isNullOrBlank() || text.length > HeadVoiceProtocol.MAX_TEXT)
            callbacks.onFailed(job.id, job.generation, "没有取得有效的口述内容")
        else callbacks.onResult(job.id, job.generation, text)
    }
    private fun fail(job: Job, reason: String) {
        if (active !== job || !job.flow.cancel()) return
        active = null
        dispose(job)
        callbacks.onFailed(job.id, job.generation, reason)
    }
    fun cancel(id: String, generation: Long) {
        requireMain()
        val job = active?.takeIf { it.id == id && it.generation == generation } ?: return
        synchronized(job.lock) { job.flow.cancel() }
        active = null
        dispose(job)
    }

    /** Called synchronously by ordinary-assistant entry hooks before native recording starts. */
    fun preempt(id: String, generation: Long) {
        val job = active?.takeIf { it.id == id && it.generation == generation } ?: return
        synchronized(job.lock) {
            job.flow.cancel()
            runCatching { job.recorder?.stop() }
            // Serialize with focus acquisition so an already cancelled setup cannot
            // acquire focus after the ordinary assistant has begun its next request.
            job.focus?.let { runCatching { route.manager.abandonAudioFocusRequest(it) } }
            job.focus = null
        }
        main.post { if (active === job) active = null; dispose(job) }
    }

    fun close() {
        if (Looper.myLooper() !== main.looper) { main.post { close() }; return }
        active?.let { cancel(it.id, it.generation) }
        closed = true
    }

    private fun dispose(job: Job) {
        synchronized(job.lock) {
            if (job.disposed) return
            job.disposed = true
            runCatching { job.recorder?.stop() }
            if (!job.workerStarted) { runCatching { job.recorder?.release() }; job.recorder = null }
            job.core = null
            job.focus?.let { runCatching { route.manager.abandonAudioFocusRequest(it) } }
            job.focus = null
            job.engine?.let { engine ->
                // ASR never initializes this lazy player. Prevent release() from creating it.
                runCatching {
                    val task = XposedHelpers.getObjectField(engine, "S")
                    XposedHelpers.setObjectField(engine, "S", null)
                    @Suppress("UNCHECKED_CAST")
                    val tasks = XposedHelpers.getStaticObjectField(cls("u51.f"), "o") as java.util.concurrent.ConcurrentMap<String, Any>
                    if (task != null) tasks.remove(job.prefix, task)
                }
            }
            job.proxy?.let { proxy -> runCatching {
                static("com.xiaomi.voiceassist.engine.SpeechEngineHelper", "destroySpeechEngine", proxy)
            } } ?: job.engine?.let { runCatching { call(it, "release") } }
            job.config?.let { config -> runCatching {
                @Suppress("UNCHECKED_CAST")
                val configs = XposedHelpers.getStaticObjectField(cls("w31.a"), "d") as MutableList<Any>
                configs.removeAll { it === config }
            } }
            job.proxy = null
            job.engine = null
            job.config = null
        }
    }
}
