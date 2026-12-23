package me.hyperpods.bridge.head.voice

import android.app.Service
import android.content.Intent
import android.os.IBinder

/** Exported solely for the native XiaoAI hook. Binding alone never starts speech or changes settings. */
class HeadVoiceBridgeService : Service() {
    private val binder = object : IHeadVoiceBridge.Stub() {
        override fun connect(host: IHeadVoiceHost): String {
            HeadVoiceProtocol.checkHost(this@HeadVoiceBridgeService)
            return HeadVoiceBroker.connect(host)
        }

        override fun report(connection: String, sessionId: String, generation: Long, event: Int, value: String) {
            HeadVoiceProtocol.checkHost(this@HeadVoiceBridgeService)
            require(connection.length <= 128 && sessionId.length <= 128 && value.length <= HeadVoiceProtocol.MAX_TEXT)
            HeadVoiceBroker.report(connection, sessionId, generation, event, value)
        }

        override fun disconnect(connection: String) {
            HeadVoiceProtocol.checkHost(this@HeadVoiceBridgeService)
            HeadVoiceBroker.disconnect(connection, "小爱桥接已断开")
        }
    }

    override fun onBind(intent: Intent): IBinder = binder
}
