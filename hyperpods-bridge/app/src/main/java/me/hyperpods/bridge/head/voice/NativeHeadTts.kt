package me.hyperpods.bridge.head.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** One native synthesis engine and PCM player per utterance on XiaoAI 8.2.65.4714. */
internal class NativeHeadTts(
    private val context: Context,
    private val loader: ClassLoader,
    private val route: HeadVoiceAudioRoute,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onFinished(sessionId: String, generation: Long)
        fun onFailed(sessionId: String, generation: Long, reason: String)
    }

    private class Utterance(val id: String, val generation: Long, val address: String, isCurrent: () -> Boolean) {
        val prefix = "hyperpods_head_" + UUID.randomUUID().toString().replace("-", "")
        val output = NativeTtsOutputGate(isCurrent)
        val ingress = Any()
        val wake = CountDownLatch(1)
        val failure = AtomicReference<String?>(null)
        val live get() = output.isLive()
        @Volatile var started = false
        @Volatile var transmitted = false
        var streamBegun = false
        @Volatile var drain: NativeTtsDrain? = null
        var config: Any? = null
        var proxy: Any? = null
        var engine: Any? = null
        var task: Any? = null
        var combine: Any? = null
        var pcm: Any? = null
        var writer: Any? = null
        @Volatile var track: AudioTrack? = null
        var focus: AudioFocusRequest? = null
        var eventId = ""
    }

    private val main = Handler(Looper.getMainLooper())
    private val privacy = NativeHeadVoicePrivacy.forLoader(loader)
    private val engines = NativeTtsBindings<Utterance>()
    private val players = NativeTtsBindings<Utterance>()
    private val tracks = NativeTtsBindings<Utterance>()
    @Volatile private var installed = false
    @Volatile private var current: Utterance? = null
    private var closed = false
    private fun clazz(name: String) = XposedHelpers.findClass(name, loader)
    private fun call(receiver: Any, name: String, vararg args: Any?): Any? = XposedHelpers.callMethod(receiver, name, *args)
    private fun static(name: String, method: String, vararg args: Any?): Any? =
        XposedHelpers.callStaticMethod(clazz(name), method, *args)
    private fun field(receiver: Any, name: String): Any? = XposedHelpers.getObjectField(receiver, name)
    private fun set(receiver: Any, name: String, value: Any?) = XposedHelpers.setObjectField(receiver, name, value)
    private fun requireMain() = check(Looper.myLooper() === main.looper)
    private fun active(owner: Utterance) = current === owner && owner.live && owner.failure.get() == null

    /** Resolve everything before installing hooks or submitting private text. */
    fun resolveContract() {
        check(HeadVoiceProtocol.hostReason(context) == null)
        privacy.resolveContract()
        val boolean = java.lang.Boolean.TYPE
        val integer = Integer.TYPE
        fun method(type: String, name: String, vararg params: Class<*>) =
            XposedHelpers.findMethodExact(clazz(type), name, *params)
        fun fields(type: String, vararg names: String) = names.forEach { XposedHelpers.findField(clazz(type), it) }
        method(HELPER, "createOptionalAuthModeSpeechEngine", boolean, clazz("p31.p"))
        method(HELPER, "destroySpeechEngine", clazz("p31.c1"))
        method("p31.c1", "getSpeechEngine")
        method("p31.c1", "setTtsListener", clazz("p31.f1"))
        method("p31.c1", "setErrorListener", clazz("p31.t"))
        fields("p31.c1", "p", "n")
        fields("p31.p", "a", "b", "c")
        XposedHelpers.findConstructorExact(clazz("p31.p"), *emptyArray<Class<*>>())
        fields("p31.o0", "S")
        method("p31.o0", "sendEvent", clazz(EVENT), boolean)
        method("p31.o0", "D0", clazz(EVENT))
        method("p31.o0", "getCoreEngine")
        method("p31.o0", "c0", ByteArray::class.java)
        method("p31.o0", "e0")
        method("p31.o0", "d0")
        method("u51.f", "getAudioTrackByName", String::class.java)
        method("u51.f", "g")
        method("u51.f", "setSessionId", String::class.java)
        method("u51.f", "setDefaultListenerList", List::class.java)
        method("u51.g", "release")
        fields("u51.f", "o", "g")
        method(COMBINE, "getTtsPcmPlayer")
        method(COMBINE, "getMediaPlayer")
        method(COMBINE, "setListener", clazz(PLAY_CALLBACK))
        fields(PCM, "audioTrackPlayer")
        method(PCM, "setSampleRate", integer)
        method(PCM, "put", ByteArray::class.java, integer)
        listOf("play", "stop", "clearQueue").forEach { method(PCM, it) }
        fields("yd0.d", "c", "d")
        method("yd0.d", "setRequestId", String::class.java)
        method("yd0.d", "release")
        method("w31.a", "getDefaultConfigs")
        method("w31.a", "getAivsConfigList")
        method("com.xiaomi.ai.core.AivsConfig", "putBoolean", String::class.java, boolean)
        method("com.xiaomi.ai.core.AivsConfig", "putInt", String::class.java, integer)
        method("com.xiaomi.ai.core.AivsConfig", "putString", String::class.java, String::class.java)
        XposedHelpers.findConstructorExact(clazz(SYNTHESIZE), String::class.java)
        XposedHelpers.findConstructorExact(clazz(TTS_CONFIG), *emptyArray<Class<*>>())
        method("com.xiaomi.ai.api.common.APIUtils", "buildEvent", clazz("com.xiaomi.ai.api.common.EventPayload"))
        method("com.xiaomi.ai.android.core.Engine", "postEvent", clazz(EVENT))
        method(EVENT, "getId")
        method("p31.g", "getInstance")
        method("p31.g", "getOutImplCallback")
        method("u41.g", "getTtsVendorConfig")
        method("u41.g", "updateTtsLang", clazz(TTS_CONFIG))
        method("w31.g", "getVendor")
        method("w31.g", "getSpeaker")
        method("p31.f1", "onTtsTransStart", integer)
        method("p31.f1", "onTtsTransEnd", boolean)
        method("p31.t", "onError", clazz("b41.b"))
        method(PLAY_CALLBACK, "onPlayStart", clazz("com.xiaomi.ai.ttsplayer.ITTSPlayer"))
        method(PLAY_CALLBACK, "onPlayFinish", boolean, clazz("com.xiaomi.ai.ttsplayer.ITTSPlayer"))
        method(SYNTHESIZE, "setTts", clazz(TTS_CONFIG))
        method(TTS_CONFIG, "setVendor", String::class.java)
        method(TTS_CONFIG, "setSpeaker", String::class.java)
        method(TTS_CONFIG, "setNeedFilterSpeakText", boolean)
        clazz("p31.f1"); clazz("p31.t"); clazz(PLAY_CALLBACK)
    }

    /** Root's installation transaction owns every unhook, including this component's disable. */
    fun install(ownUnhook: (() -> Unit) -> Unit) {
        requireMain()
        check(!installed && !closed)
        val added = ArrayList<() -> Unit>()
        fun hook(type: Class<*>, name: String, vararg signature: Any) {
            val unhook = XposedHelpers.findAndHookMethod(type, name, *signature)
            val undo = { unhook.unhook(); Unit }
            added += undo
            ownUnhook(undo)
        }
        try {
            privacy.install(ownUnhook)
            listOf("e0", "c0", "d0").forEach { name ->
                val callback = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!installed) return
                        val binding = engines.lookup(param.thisObject)
                        if (!binding.owned) return
                        param.result = null
                        val owner = binding.value ?: return
                        synchronized(owner.ingress) {
                            if (!active(owner)) return
                            runCatching {
                                check(field(owner.proxy!!, "n") === param.thisObject)
                                when (name) {
                                    "e0" -> {
                                        check(!owner.streamBegun && !owner.transmitted)
                                        owner.streamBegun = true
                                        call(owner.pcm!!, "put", byteArrayOf(), 0)
                                    }
                                    "c0" -> {
                                        check(owner.streamBegun && !owner.transmitted)
                                        call(owner.pcm!!, "put", param.args[0] as ByteArray, 1)
                                    }
                                    "d0" -> {
                                        check(owner.streamBegun && !owner.transmitted)
                                        owner.transmitted = true
                                        owner.drain?.transmissionEnded(true)
                                        call(owner.pcm!!, "put", byteArrayOf(), 2)
                                    }
                                }
                            }.onFailure { fail(owner, "小爱原生音频接收失败") }
                        }
                    }
                }
                if (name == "c0") hook(clazz("p31.o0"), name, ByteArray::class.java, callback)
                else hook(clazz("p31.o0"), name, callback)
            }
            hook(clazz("p31.o0"), "D0", clazz(EVENT), object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!installed) return
                    val binding = engines.lookup(param.thisObject)
                    if (!binding.owned) return
                    param.result = false
                    val owner = binding.value ?: return
                    if (!active(owner)) return
                    runCatching {
                        val event = param.args[0]!!
                        check(call(event, "getId") == owner.eventId)
                        val core = call(param.thisObject, "getCoreEngine")!!
                        if (!active(owner)) return
                        // Submission never holds the output lock needed by synchronous preempt.
                        val posted = call(core, "postEvent", event) == true
                        param.result = posted
                        if (!posted) fail(owner, "小爱原生合成请求未被接受")
                    }.onFailure { fail(owner, "小爱原生合成请求失败") }
                }
            })
            hook(clazz(PCM), "put", ByteArray::class.java, Integer.TYPE, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!installed) return
                    val binding = players.lookup(param.thisObject)
                    if (!binding.owned) return
                    param.result = null
                    val owner = binding.value ?: return
                    owner.output.withOutput {
                        if (active(owner)) {
                            runCatching { XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args) }
                                .onFailure { fail(owner, "小爱原生音频入队失败") }
                        }
                    }
                }
            })
            hook(AudioTrack::class.java, "play", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!installed) return
                    val binding = tracks.lookup(param.thisObject)
                    if (!binding.owned) return
                    param.result = null
                    val owner = binding.value ?: return
                    owner.output.withOutput {
                        if (active(owner) && owner.track === param.thisObject) {
                            runCatching { XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args) }
                                .onFailure { fail(owner, "小爱原生音轨未能播放") }
                        }
                    }
                }
            })
            hook(AudioTrack::class.java, "write", ByteArray::class.java, Integer.TYPE, Integer.TYPE,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!installed) return
                        val binding = tracks.lookup(param.thisObject)
                        if (!binding.owned) return
                        val owner = binding.value
                        val track = param.thisObject as AudioTrack
                        if (owner == null || !active(owner) || !owner.started || owner.track !== track || owner.drain?.isLive() != true) {
                            param.result = AudioTrack.ERROR_INVALID_OPERATION
                            return
                        }
                        // A blocking write can race pause/flush and remain stuck after cancel.
                        // Keep the native writer but use bounded nonblocking writes on its exact track.
                        param.result = writeOwned(owner, track, param.args[0] as ByteArray,
                            param.args[1] as Int, param.args[2] as Int)
                    }
                })
            installed = true
            ownUnhook { installed = false; close() }
        } catch (error: Throwable) {
            installed = false
            added.asReversed().forEach { runCatching(it) }
            throw error
        }
    }

    fun speak(id: String, generation: Long, address: String, text: String, isCurrent: () -> Boolean = { true }) {
        requireMain()
        check(installed && !closed)
        current?.let { finish(it, null, report = false) }
        val owner = Utterance(id, generation, address, isCurrent)
        current = owner
        if (!owner.live) { finish(owner, null, report = false); return }
        runCatching {
            check(route.reason(address) == null)
            val config = static("w31.a", "getDefaultConfigs")!!
            owner.config = config
            privacy.prepareConfig(config)
            call(config, "putBoolean", "tts.enable_internal_player", false)
            call(config, "putBoolean", "push.disable_push", true)
            call(config, "putInt", "connection.keep_alive_type", 2)
            call(config, "putString", "tts.audio_type", "pcm")
            val spec = XposedHelpers.newInstance(clazz("p31.p"))
            set(spec, "a", config); set(spec, "b", owner.prefix)
            XposedHelpers.setBooleanField(spec, "c", false)
            if (!active(owner)) { finish(owner, null, report = false); return }
            val proxy = static(HELPER, "createOptionalAuthModeSpeechEngine", false, spec)!!
            owner.proxy = proxy
            XposedHelpers.setBooleanField(proxy, "p", false)
            val engine = call(proxy, "getSpeechEngine")!!
            owner.engine = engine
            privacy.bindEngine(engine)
            engines.bind(engine, owner)
            val task = static("u51.f", "getAudioTrackByName", owner.prefix)!!
            owner.task = task
            call(task, "setDefaultListenerList", emptyList<Any>())
            val combine = call(task, "g")!!
            owner.combine = combine
            val pcm = call(combine, "getTtsPcmPlayer")!!
            check(clazz(PCM).isInstance(pcm))
            owner.pcm = pcm
            players.bind(pcm, owner)
            owner.writer = field(pcm, "audioTrackPlayer")!!
            privacy.bindWriter(owner.writer!!)
            call(combine, "setListener", callback(PLAY_CALLBACK) { name, args ->
                when (name) {
                    "onPlayStart" -> if (args?.getOrNull(0) === pcm && active(owner)) owner.started = true
                    "onPlayFinish" -> if (args?.getOrNull(1) === pcm && active(owner)) {
                        if (args?.getOrNull(0) == true) fail(owner, "小爱播报已中断") else awaitDrain(owner)
                    }
                    "onError" -> fail(owner, "小爱原生播放器失败")
                }
            })
            call(proxy, "setTtsListener", callback("p31.f1") { name, args ->
                when (name) {
                    "onTtsTransStart" -> main.post { startPlayer(owner, args?.firstOrNull() as? Int ?: 0) }
                    "onTtsTransEnd" -> if (args?.firstOrNull() != true) fail(owner, "小爱音频合成未完成")
                }
            })
            call(proxy, "setErrorListener", callback("p31.t") { name, _ ->
                if (name == "onError") fail(owner, "小爱原生合成服务失败")
            })
            val synthesize = XposedHelpers.newInstance(clazz(SYNTHESIZE), text)
            val settings = XposedHelpers.newInstance(clazz(TTS_CONFIG))
            val native = static("p31.g", "getInstance")!!
            val output = call(native, "getOutImplCallback")!!
            val voice = call(output, "getTtsVendorConfig")!!
            call(settings, "setVendor", call(voice, "getVendor"))
            call(settings, "setSpeaker", call(voice, "getSpeaker"))
            call(output, "updateTtsLang", settings)
            call(settings, "setNeedFilterSpeakText", true)
            call(synthesize, "setTts", settings)
            val event = static("com.xiaomi.ai.api.common.APIUtils", "buildEvent", synthesize)!!
            owner.eventId = call(event, "getId") as String
            check(owner.eventId.isNotBlank())
            call(task, "setSessionId", owner.eventId)
            call(owner.writer!!, "setRequestId", owner.eventId)
            check(field(proxy, "n") === engine)
            if (!active(owner)) { finish(owner, null, report = false); return }
            call(engine, "sendEvent", event, false)
            main.postDelayed({ if (current === owner) fail(owner, "小爱播报超时") }, HeadVoiceTiming.SPEECH_MS)
        }.onFailure { finish(owner, "小爱原生播报未能启动") }
    }

    /** May run off-main. Native entry may proceed only after the exact owned output is paused. */
    fun preempt(id: String, generation: Long) {
        current?.takeIf { it.id == id && it.generation == generation }?.let(::invalidate)
    }

    private fun invalidate(owner: Utterance) {
        owner.output.invalidate {
            owner.drain?.cancel()
            owner.wake.countDown()
            owner.track?.let { runCatching { it.pause() } }
        }
    }

    fun cancel(id: String, generation: Long) {
        requireMain()
        current?.takeIf { it.id == id && it.generation == generation }?.let { finish(it, null, report = false) }
    }

    fun close() {
        if (Looper.myLooper() !== main.looper) { main.post { close() }; return }
        current?.let { finish(it, null, report = false) }
        closed = true
    }

    private fun startPlayer(owner: Utterance, sampleRate: Int) {
        if (!active(owner) || owner.drain != null) return
        runCatching {
            check(sampleRate in setOf(8000, 16000, 22050, 24000, 32000, 44100, 48000))
            check(field(owner.proxy!!, "n") === owner.engine)
            check(route.reason(owner.address) == null)
            call(owner.pcm!!, "setSampleRate", sampleRate)
            val track = field(owner.writer!!, "d") as AudioTrack
            check(track.state == AudioTrack.STATE_INITIALIZED && track.channelCount == 1 &&
                track.audioFormat == android.media.AudioFormat.ENCODING_PCM_16BIT)
            if (owner.output.withOutput {
                owner.track = track
                val drain = NativeTtsDrain(sampleRate)
                owner.drain = drain
                if (owner.transmitted) drain.transmissionEnded(true)
                tracks.bind(track, owner)
                true
            } != true) return
            val device = route.output(owner.address) ?: error("Owned output unavailable")
            check(track.setPreferredDevice(device))
            val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener({ change ->
                    if (change < 0) fail(owner, "其他音频任务已接管播放")
                }, main).build()
            owner.focus = focus
            val focused = owner.output.withOutput {
                if (active(owner)) route.manager.requestAudioFocus(focus) else null
            } ?: return
            check(focused == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            if (!active(owner)) {
                route.manager.abandonAudioFocusRequest(focus)
                return
            }
            call(owner.pcm!!, "play")
        }.onFailure { finish(owner, "无法在本次耳机启动小爱播报") }
    }

    private fun writeOwned(owner: Utterance, track: AudioTrack, bytes: ByteArray, offset: Int, count: Int): Int {
        if (count <= 0 || offset < 0 || offset > bytes.size - count) {
            fail(owner, "小爱音频数据无效")
            return AudioTrack.ERROR_BAD_VALUE
        }
        var accepted = 0
        val deadline = SystemClock.elapsedRealtime() + (count.toLong() * 1000 / (track.sampleRate * 2) + 2000)
        try {
            while (accepted < count && active(owner) && owner.drain?.isLive() == true) {
                if (!route.matches(track.routedDevice, owner.address)) {
                    fail(owner, "播报音频已离开本次耳机")
                    return AudioTrack.ERROR_INVALID_OPERATION
                }
                val written = owner.output.withOutput {
                    if (active(owner) && owner.track === track && owner.drain?.isLive() == true)
                        track.write(bytes, offset + accepted, count - accepted, AudioTrack.WRITE_NON_BLOCKING)
                    else AudioTrack.ERROR_INVALID_OPERATION
                } ?: AudioTrack.ERROR_INVALID_OPERATION
                if (written < 0) { fail(owner, "小爱音频写入中断"); return written }
                accepted += written
                if (accepted < count) {
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        fail(owner, "耳机音频写入超时")
                        return AudioTrack.ERROR_INVALID_OPERATION
                    }
                    owner.wake.await(4, TimeUnit.MILLISECONDS)
                }
            }
        } catch (_: Exception) {
            if (owner.live) fail(owner, "小爱音频写入中断")
            return AudioTrack.ERROR_INVALID_OPERATION
        }
        if (!active(owner) || owner.drain?.isLive() != true) return AudioTrack.ERROR_INVALID_OPERATION
        owner.drain?.write(count, accepted)
        return accepted
    }

    /** Runs on the private PCM writer, before native stop resets its playback head. */
    private fun awaitDrain(owner: Utterance) {
        val track = owner.track ?: return fail(owner, "小爱播放器未绑定音轨")
        val drain = owner.drain ?: return fail(owner, "小爱播放器未启动")
        if (Looper.myLooper() === main.looper || Looper.myLooper() !== (field(owner.writer!!, "c") as Handler).looper) {
            fail(owner, "小爱播放完成回调线程不匹配")
            return
        }
        drain.nativeFinished()
        val deadline = SystemClock.elapsedRealtime() + drain.drainBudgetMs()
        while (active(owner)) {
            if (!runCatching { route.matches(track.routedDevice, owner.address) }.getOrDefault(false))
                return fail(owner, "播报音频已离开本次耳机")
            val result = runCatching { drain.observe(track.playbackHeadPosition) }.getOrElse { NativeTtsDrain.Result.FAILED }
            when (result) {
                NativeTtsDrain.Result.DRAINED -> {
                    main.post { if (active(owner) && drain.isLive()) finish(owner, null) }
                    return
                }
                NativeTtsDrain.Result.CANCELLED -> return
                NativeTtsDrain.Result.FAILED -> return fail(owner, "小爱播报未完整播放")
                NativeTtsDrain.Result.WAITING -> Unit
            }
            if (SystemClock.elapsedRealtime() >= deadline) return fail(owner, "耳机音频播放未完成")
            try { owner.wake.await(10, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
                if (owner.live) fail(owner, "小爱播报已中断")
                return
            }
        }
    }

    private fun fail(owner: Utterance, reason: String) {
        if (!active(owner) || !owner.failure.compareAndSet(null, reason)) return
        owner.drain?.fail()
        owner.wake.countDown()
        main.post { if (current === owner && owner.live) finish(owner, reason) }
    }

    /** Main-thread invalidation precedes stop; final release runs after the exact writer exits. */
    private fun finish(owner: Utterance, reason: String?, report: Boolean = true) {
        requireMain()
        if (current !== owner || !owner.output.beginCleanup()) return
        val mayReport = report && owner.live
        invalidate(owner)
        current = null
        owner.pcm?.let { pcm ->
            runCatching { call(pcm, "stop") }
            runCatching { call(pcm, "clearQueue") }
        }
        // Native finish has state 1 already, where native stop() does nothing.
        owner.track?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
        }
        owner.writer?.let { writer ->
            val handler = runCatching { field(writer, "c") as Handler }.getOrNull()
            handler?.post {
                runCatching { call(writer, "release") }
                handler.looper.quitSafely()
            }
        }
        // Avoid f.release's asynchronous combine/current-player path; we own each child below.
        owner.engine?.let { runCatching { set(it, "S", null) } }
        owner.proxy?.let { runCatching { static(HELPER, "destroySpeechEngine", it) } }
        owner.combine?.let { combine -> runCatching { call(call(combine, "getMediaPlayer")!!, "release") } }
        owner.task?.let { task ->
            runCatching { call(field(task, "g")!!, "release") }
            runCatching {
                @Suppress("UNCHECKED_CAST")
                val named = XposedHelpers.getStaticObjectField(clazz("u51.f"), "o") as ConcurrentHashMap<String, Any>
                named.remove(owner.prefix, task)
            }
        }
        owner.config?.let { config -> runCatching {
            @Suppress("UNCHECKED_CAST")
            val configs = static("w31.a", "getAivsConfigList") as MutableList<Any>
            configs.removeAll { it === config }
        } }
        owner.focus?.let { runCatching { route.manager.abandonAudioFocusRequest(it) } }
        if (mayReport && owner.output.leaseIsCurrent()) {
            val failure = reason ?: owner.failure.get()
            if (failure == null) callbacks.onFinished(owner.id, owner.generation)
            else callbacks.onFailed(owner.id, owner.generation, failure)
        }
    }

    private fun callback(type: String, action: (String, Array<out Any?>?) -> Unit): Any =
        Proxy.newProxyInstance(loader, arrayOf(clazz(type))) { proxy, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "HyperPodsOwnedTtsCallback"
                else -> { action(method.name, args); null }
            }
        }

    companion object {
        private const val HELPER = "com.xiaomi.voiceassist.engine.SpeechEngineHelper"
        private const val EVENT = "com.xiaomi.ai.api.common.Event"
        private const val SYNTHESIZE = "com.xiaomi.ai.api.SpeechSynthesizer\$Synthesize"
        private const val TTS_CONFIG = "com.xiaomi.ai.api.Settings\$TtsConfig"
        private const val COMBINE = "com.xiaomi.ai.ttsplayer.TTSPlayerCombine"
        private const val PCM = "com.xiaomi.ai.ttsplayer.audiotrack.TTSPcmPlayer"
        private const val PLAY_CALLBACK = "com.xiaomi.ai.ttsplayer.PlayCallbackListener"
    }
}
