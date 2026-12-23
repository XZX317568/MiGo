package com.tencent.mm.booter.notification

import android.app.Notification
import android.content.Intent
import com.tencent.mm.replay.WechatHost
import com.tencent.mm.storage.e9

class m0 {
    fun a(message: e9?, serverId: Long, sound: Boolean, shake: Boolean, content: String,
          type: Int, talker: String, custom: String, intent: Intent, revoke: Boolean) {
        val data = tm.a(WechatHost.notificationPeer ?: talker)
        WechatHost.built = WechatHost.invoke(e0::class.java, "b", e0(), data) as Notification
    }
}
class e0 {
    fun b(data: tm.a): Notification = requireNotNull(WechatHost.nextNotification)
}
