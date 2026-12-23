package me.hyperpods.bridge.head.comms

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.tencent.mobileqq.app.notification.processor.basemessage.NTC2CFriendNotificationProcessor
import com.tencent.mobileqq.app.notification.processor.basemessage.NTTroopNotificationProcessor
import com.tencent.qqnt.notification.NotificationFacade
import com.tencent.qqnt.notification.logic.NotificationHandler
import com.tencent.qqnt.notification.struct.*
import de.robv.android.xposed.XposedHelpers
import mqq.app.AppRuntime

/** Replays the host call sequence; all provenance decisions belong to NativeQqReplyAdapter. */
internal class NativeQqReplayPublication(
    val env: NativeQqReplayEnvironment,
    val recent: Boolean = false,
    val group: Boolean = false,
) {
    val original = MsgNotifyItem().apply {
        if (group) { msgInfo.chatType = 2; msgInfo.peerUid = "12345"; msgInfo.peerUin = 12345L }
    }
    val recentInfo = RecentContactInfo(original.msgInfo)
    val facade = NotificationFacade()
    val structure = d(original.msgInfo)
    val builder = NotificationCompat.Builder(env.context, structure.channel)
        .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Replay sender").setContentText("Replay incoming")
    val manager = env.app.getSystemService(NotificationManager::class.java)
    var frameSource: Any = if (recent) recentInfo else original
    var processorOwner: AppRuntime = env.owner
    var processorPeer = RecentContactInfo(original.msgInfo)
    var builderSource: Any = if (recent) recentInfo else original
    var actualBuilder: NotificationCompat.Builder = builder
    var copyAtFacade = false
    var remoteInput = false
    lateinit var notification: Notification

    init { manager.createNotificationChannel(NotificationChannel(structure.channel, "Replay", NotificationManager.IMPORTANCE_DEFAULT)) }

    fun capture() {
        XposedHelpers.callMethod(facade, if (recent) "H" else "G", env.owner, if (recent) recentInfo else original, false)
        facade.pipeline = {
            val processor = if (group) NTTroopNotificationProcessor(processorOwner, processorPeer)
                else NTC2CFriendNotificationProcessor(processorOwner, processorPeer)
            val factory = ProcessorFactory().also { it.result = processor }
            XposedHelpers.callMethod(factory, if (recent) "c" else "b", env.owner, frameSource)
            if (recent) XposedHelpers.callMethod(NotificationElementBuilder(env.owner, builderSource as RecentContactInfo, structure), "b")
            else XposedHelpers.callMethod(MsgNotificationElementBuilder(builderSource as MsgNotifyItem, structure), "a")
            XposedHelpers.callMethod(NotificationHandler(builder), "g", structure.channel)
            notification = XposedHelpers.callMethod(actualBuilder, "build") as Notification
            if (remoteInput) notification.actions = arrayOf(replyAction())
            if (copyAtFacade) notification = notification.clone()
            XposedHelpers.callMethod(facade, "C", structure.channel, notification, structure.notificationId)
        }
        if (recent) XposedHelpers.callMethod(facade, "y", facade, env.owner, frameSource, null, false, null, null)
        else XposedHelpers.callMethod(facade, "x", facade, env.owner, frameSource, false, null, null)
    }

    fun post(value: Notification = notification, id: Int = structure.notificationId, tag: String? = null) {
        if (tag == null) XposedHelpers.callMethod(manager, "notify", id, value)
        else XposedHelpers.callMethod(manager, "notify", tag, id, value)
        env.idle()
    }

    fun captureAndPost(): NativeCommsRuntime.Target? { capture(); post(); return target() }
    fun token() = notification.extras.getString(HeadCommsProtocol.TOKEN)
    fun target() = token()?.let(env::target)
    fun retract() { XposedHelpers.callMethod(manager, "cancel", structure.notificationId); env.idle() }

    fun replyAction(): Notification.Action {
        val pending = PendingIntent.getBroadcast(env.context, 73,
            Intent("qq.replay.REPLY").setPackage(env.context.packageName), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(null, "Reply", pending)
            .addRemoteInput(RemoteInput.Builder("original-qq-reply").setAllowFreeFormInput(true).build()).build()
    }
}
