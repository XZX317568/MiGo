package me.hyperpods.bridge.head.comms

import android.app.Notification
import android.content.Context
import android.content.Intent
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Pins the real m0 message/talker to the exact Notification; the ordinary native send path is reused. */
internal class NativeWechatReplyAdapter(private val runtime: NativeCommsRuntime, private val account: NativeWechatAccount) {
    private val loader = runtime.loader
    @Volatile private var ready = false
    private data class Source(val account: NativeWechatAccount.Snapshot, val message: Any, val peer: String, val serverId: Long)
    private class Operation(val source: Source, val result: (Int) -> Unit) {
        val finished = AtomicBoolean()
        @Volatile var messageId = 0L
        @Volatile var submitted = false
    }
    private val building = ThreadLocal<Source>()
    private val sending = ThreadLocal<Operation>()
    private val requests = Collections.synchronizedMap(IdentityHashMap<Any, Operation>())
    private val callbacks = Collections.synchronizedMap(IdentityHashMap<Any, Operation>())
    private val messages = ConcurrentHashMap<Long, Operation>()
    private val notificationTargets = ConcurrentHashMap<String, ReplyTarget>()
    private val ownCarReply = ThreadLocal<Boolean>()

    fun install() {
        XposedHelpers.findAndHookMethod("com.tencent.mm.booter.notification.m0", loader, "a",
            "com.tencent.mm.storage.e9", Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType,
            String::class.java, String::class.java, Intent::class.java, Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.setObjectExtra("head_previous_source", building.get())
                    building.remove()
                    if (!ready || !runtime.messagesEnabled || param.args[9] == true) return
                    runCatching {
                        val owner = account.current() ?: return
                        val message = param.args[0] ?: return
                        val peer = param.args[6] as? String ?: return
                        val serverId = param.args[1] as Long
                        if (peer.isBlank() || serverId <= 0 || XposedHelpers.callMethod(message, "Q0") != peer ||
                            XposedHelpers.callMethod(message, "K0") != serverId) return
                        building.set(Source(owner, message, peer, serverId))
                    }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val previous = param.getObjectExtra("head_previous_source") as? Source
                    if (previous == null) building.remove() else building.set(previous)
                }
            })
        XposedHelpers.findAndHookMethod("com.tencent.mm.booter.notification.e0", loader, "b", "tm.a",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val source = building.get() ?: return
                    val notification = param.result as? Notification ?: return
                    runCatching {
                        if (param.hasThrowable() || XposedHelpers.getObjectField(param.args[0], "o") != source.peer || !valid(source)) return
                        val car = XposedHelpers.findClass("lq1.a", loader)
                        notification.extras.putBoolean(HeadCommsProtocol.CAR_REPLY_READY,
                            listOf("e", "h", "c").all { XposedHelpers.callStaticMethod(car, it) == true })
                        val target = ReplyTarget(source)
                        notificationTargets[target.id] = target
                        runtime.capture(notification, target)
                    }
                }
            })
        XposedHelpers.findAndHookMethod("com.tencent.mm.plugin.auto.service.MMAutoMessageReplyReceiver", loader,
            "onReceive", Context::class.java, Intent::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val intent = param.args[1] as? Intent ?: return
                    val token = intent.getStringExtra(HeadCommsProtocol.REPLY_OPERATION) ?: return
                    val target = notificationTargets[token]
                    if (target == null || intent.getStringExtra("key_username") != target.peer ||
                        !runtime.owns(target) || !target.valid() || !target.gate.claim() || !runtime.tryCommit(target)) {
                        param.result = null
                        return
                    }
                    param.setObjectExtra("head_wechat_car", target)
                    param.setObjectExtra("head_previous_car", ownCarReply.get())
                    ownCarReply.set(true)
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val target = param.getObjectExtra("head_wechat_car") as? ReplyTarget ?: return
                    val previous = param.getObjectExtra("head_previous_car") as? Boolean
                    if (previous == null) ownCarReply.remove() else ownCarReply.set(previous)
                    runtime.remove(target.id)
                }
            })
        // The stock car receiver logs reply content. Keep other assistant/app logging untouched.
        XposedHelpers.findAndHookMethod("com.tencent.mars.xlog.Log", loader, "i", String::class.java,
            String::class.java, Array<Any>::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (ownCarReply.get() == true && param.args[0] == "MicroMsg.auto.MMAutoMessageReplyReceiver")
                        param.result = null
                }
            })
        XposedHelpers.findAndHookMethod("o41.r1", loader, "a", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val operation = sending.get() ?: return
                if (param.hasThrowable() || !sameBuilder(param.thisObject, operation)) return
                val request = param.result ?: return
                runCatching {
                    val id = XposedHelpers.getLongField(request, "b")
                    synchronized(operation) {
                        if (id > 0 && !operation.finished.get()) {
                            operation.messageId = id; messages[id] = operation; requests[request] = operation
                        }
                    }
                }
            }
        })
        XposedHelpers.findAndHookMethod("o41.n1", loader, "a", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val operation = requests.remove(param.thisObject) ?: return
                if (param.hasThrowable()) finish(operation, HeadCommsProtocol.UNKNOWN)
                else if (param.result == true) operation.submitted = true
                else finish(operation, HeadCommsProtocol.FAILED)
            }
        })
        XposedHelpers.findAndHookMethod("o41.r1", loader, "c", "b56.l", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val operation = sending.get() ?: return
                synchronized(operation) {
                    if (!operation.finished.get() && sameBuilder(param.thisObject, operation)) callbacks[param.args[0]] = operation
                }
            }
        })
        XposedHelpers.findAndHookMethod("to5.v5\$\$c", loader, "invoke", Any::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val operation = callbacks.remove(param.thisObject) ?: return
                val id = param.args[0] as? Long ?: return
                synchronized(operation) {
                    if (operation.finished.get()) return
                    if (id > 0 && account.matches(operation.source.account)) {
                        operation.messageId = id; operation.submitted = true; messages[id] = operation
                    } else finish(operation, HeadCommsProtocol.UNKNOWN)
                }
            }
        })
        // Observe only exact IDs captured from this feature's own send invocation; never query the inbox/outbox.
        XposedHelpers.findAndHookMethod("com.tencent.mm.sdk.event.IEvent", loader, "e", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (messages.isEmpty()) return
                val success = when (param.thisObject.javaClass.name) {
                    "com.tencent.mm.autogen.events.SendMsgSuccessEvent" -> true
                    "com.tencent.mm.autogen.events.SendMsgFailEvent" -> false
                    else -> return
                }
                runCatching {
                    val payload = XposedHelpers.getObjectField(param.thisObject, "g") ?: return
                    val message = XposedHelpers.getObjectField(payload, "a") ?: return
                    val id = XposedHelpers.callMethod(message, "getMsgId") as? Long ?: return
                    val operation = messages[id] ?: return
                    if (account.matches(operation.source.account) && XposedHelpers.callMethod(message, "Q0") == operation.source.peer) {
                        finish(operation, if (success) HeadCommsProtocol.CONFIRMED else HeadCommsProtocol.FAILED)
                    }
                }
            }
        })
        ready = true
    }

    private fun valid(source: Source): Boolean = runCatching {
        ready && runtime.messagesEnabled && account.matches(source.account) &&
            XposedHelpers.callMethod(source.message, "Q0") == source.peer &&
            XposedHelpers.callMethod(source.message, "K0") == source.serverId
    }.getOrDefault(false)

    private fun sameBuilder(builder: Any, operation: Operation): Boolean = runCatching {
        account.matches(operation.source.account) && XposedHelpers.getObjectField(builder, "b") == operation.source.peer
    }.getOrDefault(false)

    private fun finish(operation: Operation, result: Int) {
        synchronized(operation) {
            if (!operation.finished.compareAndSet(false, true)) return
            messages.remove(operation.messageId, operation)
            synchronized(requests) { requests.entries.removeAll { it.value === operation } }
            synchronized(callbacks) { callbacks.entries.removeAll { it.value === operation } }
        }
        operation.result(result)
    }

    private inner class ReplyTarget(private val source: Source) : NativeCommsRuntime.Target(HeadCommsProtocol.MESSAGE) {
        val peer get() = source.peer
        override fun valid() = valid(source)
        override fun cancelled() { notificationTargets.remove(id, this) }
        override fun perform(action: Int, text: String?, result: (Int) -> Unit) {
            if (action != HeadCommsProtocol.REPLY || text.isNullOrBlank() || !valid()) { result(HeadCommsProtocol.FAILED); return }
            val operation = Operation(source, result)
            val previous = sending.get()
            sending.set(operation)
            try {
                val manager = XposedHelpers.callStaticMethod(XposedHelpers.findClass("ll3.u1", loader), "a")
                val type = XposedHelpers.callStaticMethod(XposedHelpers.findClass("u21.e2", loader), "C", source.peer)
                if (!valid() || !runtime.directReplyAllowed() || !runtime.tryCommit(this)) {
                    finish(operation, HeadCommsProtocol.FAILED); return
                }
                XposedHelpers.callMethod(manager, "fj", source.peer, text, type, 0)
                runtime.main.postDelayed({ finish(operation,
                    if (operation.submitted) HeadCommsProtocol.SUBMITTED else HeadCommsProtocol.UNKNOWN) }, 5_500L)
            } catch (_: Throwable) { finish(operation, HeadCommsProtocol.UNKNOWN) }
            finally { if (previous == null) sending.remove() else sending.set(previous) }
        }
    }
}
