package com.tencent.mm.replay

import android.app.Notification
import de.robv.android.xposed.XposedBridge

/** Synthetic original bodies and observations only. The real adapter owns all decisions. */
object WechatHost {
    enum class Path { DIRECT, PPC, NONE, THROW }
    data class Send(val peer: String, val text: String, val type: Int, val flags: Int)
    var nextNotification: Notification? = null
    var built: Notification? = null
    var notificationPeer: String? = null
    var builderPeer: String? = null
    var beforeType: (() -> Unit)? = null
    var path = Path.DIRECT
    var messageId = 701L
    var submit = true
    var throwRequest = false
    var requestEntries = 0
    val sends = mutableListOf<Send>()
    val callbacks = mutableListOf<b56.l>()

    fun reset() {
        nextNotification = null; built = null; notificationPeer = null; builderPeer = null
        beforeType = null; path = Path.DIRECT; messageId = 701; submit = true
        throwRequest = false; requestEntries = 0; sends.clear(); callbacks.clear()
        ho0.j1.ready = true; u21.z1.username = "synthetic-account"; lq1.a.carReady = false
    }

    fun invoke(type: Class<*>, name: String, receiver: Any?, vararg args: Any?): Any? {
        val method = type.declaredMethods.single { it.name == name && it.parameterCount == args.size }
        method.isAccessible = true
        return XposedBridge.invokeHooked(method, receiver, *args)
    }
}
