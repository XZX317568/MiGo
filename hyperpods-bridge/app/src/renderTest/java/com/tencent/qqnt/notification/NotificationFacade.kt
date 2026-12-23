package com.tencent.qqnt.notification
import android.app.Notification
import com.tencent.qqnt.notification.struct.*
import com.tencent.qqnt.replay.Patched
import mqq.app.AppRuntime
class NotificationPolicy { var robot = false; fun isRobotUin(uin: String) = robot }
class Inject(val policy: NotificationPolicy) { fun b() = policy }
class NotificationFacade : Patched() {
    @JvmField val b = Inject(NotificationPolicy())
    var pipeline: (() -> Unit)? = null
    var published: Notification? = null
    fun G(owner: AppRuntime, original: MsgNotifyItem, recall: Boolean) = Unit
    fun H(owner: AppRuntime, original: RecentContactInfo, recall: Boolean) = Unit
    fun x(facade: NotificationFacade, owner: AppRuntime, original: MsgNotifyItem, recall: Boolean, p: Any?, q: Any?) { pipeline?.invoke() }
    fun y(facade: NotificationFacade, owner: AppRuntime, original: RecentContactInfo, p: Any?, recall: Boolean, q: Any?, r: Any?) { pipeline?.invoke() }
    fun C(channel: String, notification: Notification, id: Int) { published = notification }
}
