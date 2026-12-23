package me.hyperpods.bridge.head.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder

/** App control-service facade. The coordinator supplies the current connection's headset address. */
class NativeHeadVoice(context: Context, internal val listener: Listener) : AutoCloseable {
    interface Listener {
        fun onReadinessChanged() {}
        fun onListeningStarted(sessionId: String, headsetMicrophone: Boolean) {}
        fun onSpeechFinished(sessionId: String)
        fun onRecognition(sessionId: String, text: String)
        fun onInterrupted(sessionId: String, reason: String)
    }

    internal val context = context.applicationContext
    internal var outputAddress: String? = null
        private set
    private var prepared = false
    private var closed = false
    private var warmBound = false
    private val warmConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
        override fun onServiceDisconnected(name: ComponentName) = Unit
        override fun onNullBinding(name: ComponentName) { releaseWarmBinding() }
        override fun onBindingDied(name: ComponentName) { releaseWarmBinding() }
    }

    fun prepare(bindHost: Boolean = true) {
        if (closed) return
        if (!prepared) {
            prepared = true
            HeadVoiceBroker.claim(this)
        }
        if (!bindHost) {
            releaseWarmBinding()
            return
        }
        // Setup can be retried after a missing/stopped host becomes available.
        if (warmBound) return
        if (HeadVoiceProtocol.hostReason(context) != null) return
        // Binding initializes the host process only: no ASSIST/voice-trigger action and no microphone request.
        warmBound = runCatching {
            context.bindService(Intent().setComponent(ComponentName(HeadVoiceProtocol.HOST,
                "com.xiaomi.voiceassistant.VoiceService")), warmConnection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
    }

    fun setExpectedOutputAddress(address: String?) {
        val normalized = me.hyperpods.bridge.protocol.utils.FastBleCrypto.normalizeExactMac(address)
        if (outputAddress == normalized) return
        HeadVoiceBroker.cancelOwner(this, "耳机音频出口已变化")
        outputAddress = normalized
    }

    private fun localReason(): String? {
        if (closed) return "头部动作语音会话已关闭"
        if (!prepared) return "尚未准备小爱语音桥接"
        HeadVoiceProtocol.hostReason(context)?.let { return it }
        if (outputAddress == null) return "尚未绑定本次耳机音频出口"
        return null
    }

    /** Diagnostic reads refresh asynchronously; they do not decide whether a new request is lost. */
    fun readiness(): String? = localReason() ?: HeadVoiceBroker.readiness(this)

    /** The worker and native ingress check live remote occupancy before producing any output. */
    internal fun admissionReason(): String? = localReason() ?: HeadVoiceBroker.admissionReason(this)

    fun speak(sessionId: String, text: String) {
        if (!prepared) prepare()
        HeadVoiceBroker.start(this, sessionId, text)
    }

    fun listen(sessionId: String) {
        if (!prepared) prepare()
        HeadVoiceBroker.start(this, sessionId, null)
    }

    fun cancel(sessionId: String) { HeadVoiceBroker.cancel(this, sessionId) }

    override fun close() {
        if (closed) return
        closed = true
        HeadVoiceBroker.release(this)
        releaseWarmBinding()
    }

    internal fun releaseWarmBinding() {
        if (!warmBound) return
        warmBound = false
        runCatching { context.unbindService(warmConnection) }
    }
}
