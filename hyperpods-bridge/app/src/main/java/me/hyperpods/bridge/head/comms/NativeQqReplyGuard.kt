package me.hyperpods.bridge.head.comms

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Preserves QQ's actual RemoteInput and installs the separate pinned dedicated text adapter. */
internal class NativeQqReplyGuard(private val runtime: NativeCommsRuntime) {
    private val loader = runtime.loader
    @Volatile private var ready = false
    @Volatile var dedicatedReady = false
        private set
    private val generation = AtomicLong()
    private val builders = Collections.synchronizedMap(WeakHashMap<Any, ReplyGuard>())
    private val guardedBuilders = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private data class Destination(val peer: String, val chatType: Int, val time: Long, val notificationId: Int)
    private val intents = Collections.synchronizedMap(WeakHashMap<PendingIntent, Destination>())
    private val operations = ConcurrentHashMap<String, ReplyGuard>()
    private val ownReply = ThreadLocal<Boolean>()

    fun install() {
        XposedHelpers.findAndHookMethod(PendingIntent::class.java, "getBroadcast", Context::class.java,
            Int::class.javaPrimitiveType, Intent::class.java, Int::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!ready || !runtime.messagesEnabled || param.hasThrowable()) return
                    val intent = param.args[2] as? Intent ?: return
                    val destination = destination(intent) ?: return
                    val pending = param.result as? PendingIntent ?: return
                    intents[pending] = destination
                }
            })
        val accountClass = XposedHelpers.findClass("mqq.app.AppRuntime", loader)
        listOf("logout", "onDestroy", "switchAccount").forEach { method ->
            check(XposedBridge.hookAllMethods(accountClass, method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    generation.incrementAndGet()
                    runtime.onMain { runtime.prune() }
                }
            }).isNotEmpty())
        }
        XposedHelpers.findAndHookMethod("com.tencent.qqnt.notification.NotificationFacade", loader, "A",
            "com.tencent.qqnt.notification.struct.d", "mqq.app.AppRuntime", "androidx.core.app.NotificationCompat\$Builder",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (ready && runtime.messagesEnabled) guardedBuilders[param.args[2]] = true
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable() || !runtime.messagesEnabled) return
                    runCatching {
                        val source = param.args[0]
                        val owner = param.args[1]
                        val uin = XposedHelpers.callMethod(owner, "getCurrentAccountUin") as? String ?: return
                        val intent = XposedHelpers.callMethod(source, "i") as? PendingIntent ?: return
                        val destination = intents[intent] ?: return
                        val target = ReplyGuard(source, owner, uin, generation.get(), intent, destination)
                        if (target.valid()) builders[param.args[2]] = target
                    }
                }
            })
        XposedHelpers.findAndHookMethod("androidx.core.app.NotificationCompat\$Builder", loader, "build", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (guardedBuilders.remove(param.thisObject) != true) return
                val target = builders.remove(param.thisObject)
                val notification = param.result as? Notification ?: return
                val actions = notification.actions ?: return
                if (param.hasThrowable() || actions.none { action ->
                        action.remoteInputs?.any { it.allowFreeFormInput } == true }) return
                notification.extras.putBoolean(HeadCommsProtocol.REPLY_GUARD_ONLY, true)
                if (target == null || !target.valid() || actions.none { it.actionIntent == target.intent }) {
                    runtime.captureReplyGuard(notification)
                } else { operations[target.id] = target; runtime.capture(notification, target) }
            }
        })
        XposedHelpers.findAndHookMethod("com.tencent.qqnt.notification.logic.NotificationBroadcastReceiver", loader,
            "onReceive", "mqq.app.AppRuntime", Context::class.java, Intent::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val intent = param.args[2] as? Intent ?: return
                    val token = intent.getStringExtra(HeadCommsProtocol.REPLY_OPERATION) ?: return
                    val target = operations[token]
                    if (target == null || param.args[0] !== target.owner || destination(intent) != target.destination ||
                        !runtime.owns(target) || !target.valid() || !target.gate.claim() || !runtime.tryCommit(target)) {
                        param.result = null
                        return
                    }
                    param.setObjectExtra("head_qq_guard", target)
                    param.setObjectExtra("head_previous_reply", ownReply.get())
                    ownReply.set(true)
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val target = param.getObjectExtra("head_qq_guard") as? ReplyGuard ?: return
                    val previous = param.getObjectExtra("head_previous_reply") as? Boolean
                    if (previous == null) ownReply.remove() else ownReply.set(previous)
                    runtime.remove(target.id)
                }
            })
        // The native receiver logs the first dictated character; suppress only our receiver's own log line.
        XposedHelpers.findAndHookMethod("com.tencent.qphone.base.util.QLog", loader, "i", String::class.java,
            Int::class.javaPrimitiveType, String::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (ownReply.get() == true && param.args[0] == "NotificationBroadcastReceiver") param.result = null
                }
            })
        ready = true
        // A dedicated-path shape mismatch leaves QQ's actual RemoteInput guard available.
        // The dedicated adapter publishes no targets until every required hook has installed.
        dedicatedReady = runCatching { NativeQqReplyAdapter(runtime).install() }.onFailure {
            XposedBridge.log("HyperPods/HeadComms: QQ dedicated text contract unavailable")
        }.isSuccess
    }

    private fun destination(intent: Intent): Destination? {
        if (intent.action != "com.tencent.mobileqq.notification.action.reply") return null
        val peer = intent.getStringExtra("key_peerId") ?: return null
        val type = intent.getIntExtra("key_chat_type", 0)
        val time = intent.getLongExtra("key_notification_time", 0L)
        if (peer.isBlank() || type == 0 || time <= 0L) return null
        return Destination(peer, type, time, intent.getIntExtra("notification_reply_notify_id", 0))
    }

    private inner class ReplyGuard(private val source: Any, val owner: Any, private val uin: String,
                                   private val epoch: Long, val intent: PendingIntent, val destination: Destination) :
        NativeCommsRuntime.Target(HeadCommsProtocol.MESSAGE) {
        override fun valid(): Boolean = runCatching {
            val application = XposedHelpers.callStaticMethod(XposedHelpers.findClass("com.tencent.common.app.BaseApplicationImpl", loader), "getApplication")
            ready && runtime.messagesEnabled && uin.isNotBlank() && generation.get() == epoch &&
                XposedHelpers.callMethod(application, "peekAppRuntime") === owner &&
                XposedHelpers.callMethod(owner, "isLogin") == true && XposedHelpers.callMethod(owner, "getCurrentAccountUin") == uin &&
                XposedHelpers.callMethod(source, "i") == intent && intents[intent] == destination
        }.getOrDefault(false)
        override fun perform(action: Int, text: String?, result: (Int) -> Unit) { result(HeadCommsProtocol.FAILED) }
        override fun cancelled() { operations.remove(id, this) }
    }
}
