package com.tencent.qqnt.notification.struct
import android.content.Intent
import com.tencent.qqnt.replay.Patched
import mqq.app.AppRuntime

class MessageInfo {
    @JvmField var peerUid = "friend-original"
    @JvmField var peerUin = 42L
    @JvmField var chatType = 1
    @JvmField var msgUniqueId = 91L
    @JvmField var msgSeq = 12L
    @JvmField var msgTime = 100L
    @JvmField var msgRandom = 88L
}
class RecallInfo { @JvmField var isRecallNotify = false; @JvmField var isTracelessRecall = false }
class MsgNotifyItem { @JvmField val msgInfo = MessageInfo(); @JvmField var recallInfo: RecallInfo? = null }
class RecentContactInfo(info: MessageInfo = MessageInfo()) {
    @JvmField var peerUid = info.peerUid
    @JvmField var peerUin = info.peerUin
    @JvmField var chatType = info.chatType
    @JvmField var msgId = info.msgUniqueId
    @JvmField var msgSeq = info.msgSeq
    @JvmField var msgTime = info.msgTime
    @JvmField var msgUid = 7L
    @JvmField var msgRandom = info.msgRandom
    @JvmField var msgUniqueId = "original-message-id"
    @JvmField var contactId = 9L
    @JvmField var id = "contact-key"
    @JvmField var sessionType = 0
    @JvmField var c2cClientMsgSeq = 1L
}
class d(val info: MessageInfo) {
    var preview = true
    var notificationId = 81
    var channel = "qq-message"
    val intent = Intent().putExtra("key_peerId", info.peerUid).putExtra("key_peerUin", info.peerUin)
        .putExtra("key_chat_type", info.chatType).putExtra("key_msg_id", info.msgUniqueId)
        .putExtra("key_msg_seq", info.msgSeq).putExtra("key_msg_time", info.msgTime)
    fun j() = preview
    fun c() = info.chatType
    fun f() = intent
    fun k() = notificationId
    fun b() = channel
}
class MsgNotificationElementBuilder(@JvmField var a: MsgNotifyItem, val result: d) : Patched() { fun a() = result }
class NotificationElementBuilder(@JvmField var a: AppRuntime, @JvmField var b: RecentContactInfo, val result: d) : Patched() { fun b() = result }
open class BaseUinTypeProcessor : Patched()
class ProcessorFactory : Patched() {
    var result: Any? = null
    fun b(owner: AppRuntime, item: Any) = result
    fun c(owner: AppRuntime, item: Any) = result
}
