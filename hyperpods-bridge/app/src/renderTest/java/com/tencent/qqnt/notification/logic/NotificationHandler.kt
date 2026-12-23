package com.tencent.qqnt.notification.logic
import androidx.core.app.NotificationCompat
class NotificationHandler(val builder: NotificationCompat.Builder) : com.tencent.qqnt.replay.Patched() {
    fun g(channel: String) = builder
}
