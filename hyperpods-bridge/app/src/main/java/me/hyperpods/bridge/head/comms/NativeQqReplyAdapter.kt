package me.hyperpods.bridge.head.comms

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** QQ 9.3.55 / 15900: dedicated plain-text reply when the exact notification offers no RemoteInput. */
internal class NativeQqReplyAdapter(private val runtime: NativeCommsRuntime) {
    private val loader = runtime.loader
    private val account = NativeQqAccount(runtime)
    private val authorization = NativeQqAuthorization(runtime, account)
    @Volatile private var ready = false
    private val sources = Collections.synchronizedMap(IdentityHashMap<Any, Source>())
    private val notifications = Collections.synchronizedMap(IdentityHashMap<Notification, ReplyTarget>())
    private val targets = ConcurrentHashMap<String, ReplyTarget>()
    private val operations = ConcurrentHashMap<Long, Operation>()
    private val frame = ThreadLocal<Frame>()
    private val constructingSend = ThreadLocal<Operation>()
    private val executingSend = ThreadLocal<QueuedSend>()
    private val sendMarker = "hyperpods.qq.ownQueuedSend"

    // The marker remains on QQ's queued lambda after cancellation; a retired marker contains no payload.
    private class QueuedSend(@Volatile var operation: Operation?)

    private data class Identity(val peer: String, val peerUin: Long, val chatType: Int,
                                val messageId: Long, val seq: Long, val time: Long, val tuple: List<Any?>)
    private class Source(val original: Any, val recent: Boolean, val binding: NativeQqAccount.Binding,
                         val identity: Identity, val deadline: Long) {
        @Volatile var revoked = false
    }
    private class Frame(val source: Source, val facade: Any) {
        var processor: Any? = null
        var structure: Any? = null
        var builder: Any? = null
        var notification: Notification? = null
    }

    fun install() {
        check(notificationContract() && sendContract())
        account.install(); authorization.install()
        val revokeAll = { targets.values.toList().forEach { it.revoke() }; Unit }
        account.revoked.add(revokeAll); authorization.revoked.add(revokeAll)
        runtime.configured.add { synchronized(sources) { sources.values.forEach { it.revoked = true }; sources.clear() } }
        installSources()
        installPublication()
        installSendBoundary()
        ready = true
    }

    private fun installSources() {
        val facade = XposedHelpers.findClass("com.tencent.qqnt.notification.NotificationFacade", loader)
        listOf("G" to false, "H" to true).forEach { (name, recent) ->
            check(XposedBridge.hookAllMethods(facade, name, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ready || !runtime.messagesEnabled) return
                    runCatching {
                        val owner = param.args[0] ?: return
                        val original = param.args[1] ?: return
                        sources.remove(original)?.let { stale -> stale.revoked = true
                            targets.values.filter { it.source === stale }.forEach { it.revoke() } }
                        if (param.args.lastOrNull() == true || (!recent && hasRecall(original))) {
                            // Revocation is conservative when the original callback lacks a complete recall ID.
                            targets.values.filter { it.source.binding.owner === owner }.forEach { it.revoke() }
                            return
                        }
                        val binding = account.capture(owner) ?: return
                        val identity = identity(original, recent) ?: return
                        val source = Source(original, recent, binding, identity, now() + 120_000L)
                        sources[original] = source
                        runtime.main.postDelayed({ synchronized(sources) {
                            if (sources[original] === source) sources.remove(original)
                        }; source.revoked = true }, 120_000L)
                    }
                }
            }).isNotEmpty())
        }
        listOf("x" to false, "y" to true).forEach { (name, recent) ->
            val method = facade.declaredMethods.single { it.name == name && it.parameterTypes.size == (if (recent) 7 else 6) }
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.setObjectExtra("hyperpods_qq_frame", frame.get()); frame.remove()
                    runCatching {
                        val source = sources[param.args[2]] ?: return
                        if (source.recent != recent || source.binding.owner !== param.args[1] ||
                            param.args[if (recent) 4 else 3] == true || !valid(source)) return
                        frame.set(Frame(source, param.args[0]))
                    }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) frame.get()?.source?.let { source ->
                        source.revoked = true; targets.values.filter { it.source === source }.forEach { it.revoke() }
                    }
                    val previous = param.getObjectExtra("hyperpods_qq_frame") as? Frame
                    if (previous == null) frame.remove() else frame.set(previous)
                }
            })
        }
        val factory = XposedHelpers.findClass("com.tencent.qqnt.notification.struct.ProcessorFactory", loader)
        listOf("b", "c").forEach { name -> XposedBridge.hookAllMethods(factory, name, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val current = frame.get() ?: return
                if (param.hasThrowable() || param.args.size != 2 || param.args[0] !== current.source.binding.owner) return
                val processor = param.result ?: return
                val expected = if (current.source.identity.chatType == 1) "NTC2CFriendNotificationProcessor" else "NTTroopNotificationProcessor"
                runCatching {
                    val copied = NativeQqReflect.field(processor, "b") ?: return
                    val identity = current.source.identity
                    if (processor.javaClass.name == "com.tencent.mobileqq.app.notification.processor.basemessage.$expected" &&
                        NativeQqReflect.field(processor, "a") === current.source.binding.owner &&
                        NativeQqReflect.string(copied, "peerUid") == identity.peer &&
                        NativeQqReflect.long(copied, "peerUin") == identity.peerUin &&
                        NativeQqReflect.int(copied, "chatType") == identity.chatType) current.processor = processor
                }
            }
        }) }
        listOf("MsgNotificationElementBuilder" to "a", "NotificationElementBuilder" to "b").forEach { (type, method) ->
            XposedHelpers.findAndHookMethod("com.tencent.qqnt.notification.struct.$type", loader, method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val current = frame.get() ?: return
                    runCatching {
                        val originalField = if (current.source.recent) "b" else "a"
                        if (param.hasThrowable() || NativeQqReflect.field(param.thisObject, originalField) !== current.source.original ||
                            !valid(current.source) || current.processor == null) return
                        if (current.source.recent && NativeQqReflect.field(param.thisObject, "a") !== current.source.binding.owner) return
                        val structure = param.result ?: return
                        if (structureValid(current, structure)) current.structure = structure
                    }
                }
            })
        }
        XposedHelpers.findAndHookMethod("com.tencent.qqnt.notification.logic.NotificationHandler", loader, "g",
            String::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val current = frame.get() ?: return
                    val structure = current.structure ?: return
                    runCatching {
                        if (!param.hasThrowable() && param.args[0] == NativeQqReflect.call(structure, "b")) {
                            current.builder = param.result
                            current.notification = null
                        }
                    }
                }
            })
        XposedHelpers.findAndHookMethod("androidx.core.app.NotificationCompat\$Builder", loader, "build", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val current = frame.get() ?: return
                if (!param.hasThrowable() && current.structure != null && current.builder === param.thisObject)
                    current.notification = param.result as? Notification
            }
        })
        XposedHelpers.findAndHookMethod(facade, "C", String::class.java, Notification::class.java,
            Int::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val current = frame.get() ?: return
                    runCatching {
                        val notification = param.args[1] as? Notification ?: return
                        val structure = current.structure ?: return
                        if (notification !== current.notification || current.facade !== param.thisObject ||
                            hasRemoteInput(notification) || !valid(current.source) || !structureValid(current, structure)) return
                        val id = NativeQqReflect.call(structure, "k") as? Int ?: return
                        if (param.args[2] != id || id == 0 || id in setOf(-113, 265, 275)) return
                        notifications.remove(notification)?.revoke()
                        val target = ReplyTarget(current.source, current.facade, structure, id)
                        targets[target.id] = target; notifications[notification] = target
                        // Opaque token only; peer/account/message/text never enter notification extras.
                        runtime.capture(notification, target)
                    }
                }
            })
    }

    private fun installPublication() {
        // Sanitize object provenance before NativeCommsRuntime's default-priority token consumer,
        // regardless of installation order. The runtime alone retires targets replaced at the same key.
        XposedBridge.hookAllMethods(NotificationManager::class.java, "notify", object : XC_MethodHook(XC_MethodHook.PRIORITY_HIGHEST) {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val notification = param.args.lastOrNull() as? Notification ?: return
                val target = notifications[notification] ?: run {
                    // A copied Notification can retain our opaque token. The token alone never
                    // transfers the source/builder provenance to another notification object.
                    notification.extras.getString(HeadCommsProtocol.TOKEN)?.let(targets::get)?.let {
                        notification.extras.remove(HeadCommsProtocol.TOKEN)
                    }
                    return
                }
                val id = param.args.getOrNull(param.args.size - 2) as? Int
                val tag = if (param.args.size == 3) param.args[0] else null
                if (tag != null || id != target.notificationId || hasRemoteInput(notification) || !valid(target.source)) {
                    notification.extras.remove(HeadCommsProtocol.TOKEN); target.revoke(); return
                }
                // App-side NLS still validates the exact posted notification revision before use.
                // Install eligibility before the Binder post; revoke synchronously on any failure.
                target.posting = true
                param.setObjectExtra("hyperpods_qq_post", target)
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                val target = param.getObjectExtra("hyperpods_qq_post") as? ReplyTarget ?: return
                if (param.hasThrowable()) target.revoke()
            }
        })
    }

    private fun hasRemoteInput(notification: Notification) = notification.actions?.any { action ->
        action.remoteInputs?.any { it.allowFreeFormInput } == true
    } == true

    private fun hasRecall(original: Any): Boolean {
        val recall = NativeQqReflect.field(original, "recallInfo") ?: return false
        return XposedHelpers.getBooleanField(recall, "isRecallNotify") || XposedHelpers.getBooleanField(recall, "isTracelessRecall")
    }

    private fun identity(original: Any, recent: Boolean): Identity? = runCatching {
        val value = if (recent) original else NativeQqReflect.field(original, "msgInfo") ?: return null
        val peer = NativeQqReflect.string(value, "peerUid") ?: return null
        val peerUin = NativeQqReflect.long(value, "peerUin")
        val type = NativeQqReflect.int(value, "chatType")
        val messageId = NativeQqReflect.long(value, if (recent) "msgId" else "msgUniqueId")
        val seq = NativeQqReflect.long(value, "msgSeq")
        val time = NativeQqReflect.long(value, "msgTime")
        if (peer.isBlank() || type !in 1..2 || messageId == 0L || time <= 0L ||
            (type == 2 && NativeQqPolicy.groupCode(peer, peerUin) == null)) return null
        val tuple = if (recent) listOf(NativeQqReflect.long(value, "msgUid"), NativeQqReflect.long(value, "msgRandom"),
            NativeQqReflect.field(value, "msgUniqueId"), NativeQqReflect.long(value, "contactId"), NativeQqReflect.string(value, "id"),
            NativeQqReflect.int(value, "sessionType"), NativeQqReflect.long(value, "c2cClientMsgSeq"))
        else listOf(NativeQqReflect.long(value, "msgRandom"))
        Identity(peer, peerUin, type, messageId, seq, time, tuple)
    }.getOrNull()

    private fun valid(source: Source): Boolean = ready && !source.revoked && now() < source.deadline &&
        source.binding.valid() && notificationContract() && identity(source.original, source.recent) == source.identity

    private fun structureValid(current: Frame, structure: Any): Boolean =
        structureValid(current.source, current.facade, structure)

    private fun structureValid(source: Source, facade: Any, structure: Any): Boolean = runCatching {
        if (NativeQqReflect.call(structure, "j") != true || NativeQqReflect.call(structure, "c") != source.identity.chatType) return false
        val intent = NativeQqReflect.call(structure, "f") as? Intent ?: return false
        val id = source.identity
        if (intent.getStringExtra("key_peerId") != id.peer || intent.getLongExtra("key_peerUin", 0L) != id.peerUin ||
            intent.getIntExtra("key_chat_type", 0) != id.chatType || intent.getLongExtra("key_msg_id", 0L) != id.messageId ||
            intent.getLongExtra("key_msg_seq", Long.MIN_VALUE) != id.seq || intent.getLongExtra("key_msg_time", Long.MIN_VALUE) != id.time) return false
        val inject = NativeQqReflect.field(facade, "b") ?: return false
        val policy = NativeQqReflect.call(inject, "b") ?: return false
        // Foreground only suppresses QQ's notification button. QQ's original unlock proof is checked separately.
        NativeQqReflect.call(policy, "isRobotUin", id.peerUin.toString()) == false
    }.getOrDefault(false)

    private inner class ReplyTarget(val source: Source, private val facade: Any, private val structure: Any,
                                   val notificationId: Int) : NativeCommsRuntime.Target(HeadCommsProtocol.MESSAGE) {
        @Volatile var posting = false
        @Volatile private var prepared = false
        private val preparing = AtomicBoolean()
        private var group: NativeQqGroupPolicy? = null
        private var operation: Operation? = null
        override fun valid(): Boolean = posting && valid(source) && structureValid(source, facade, structure) &&
            (!prepared || authorization.status(source.binding) == HeadCommsProtocol.AUTH_ALLOWED)
        fun revoke() { gate.invalidate(); runtime.remove(id) }
        override fun prepareReply(callback: (Int) -> Unit) {
            if (!preparing.compareAndSet(false, true) || !valid()) { callback(HeadCommsProtocol.AUTH_EXPIRED); return }
            val auth = authorization.status(source.binding)
            if (auth != HeadCommsProtocol.AUTH_ALLOWED) { callback(auth); return }
            if (source.identity.chatType == 1) { prepared = true; callback(HeadCommsProtocol.AUTH_ALLOWED); return }
            val code = NativeQqPolicy.groupCode(source.identity.peer, source.identity.peerUin)
            if (code == null) { callback(HeadCommsProtocol.AUTH_GROUP_UNAVAILABLE); return }
            group = NativeQqGroupPolicy(runtime, source.binding, code, source.deadline, ::revoke).also { policy ->
                policy.prepare { status ->
                    runtime.onMain {
                        val final = if (!runtime.owns(this) || !valid()) HeadCommsProtocol.AUTH_EXPIRED
                            else if (status == HeadCommsProtocol.AUTH_ALLOWED) authorization.status(source.binding) else status
                        prepared = final == HeadCommsProtocol.AUTH_ALLOWED
                        callback(final)
                    }
                }
            }
        }
        fun authorized(): Boolean = prepared && valid() && authorization.status(source.binding) == HeadCommsProtocol.AUTH_ALLOWED &&
            (source.identity.chatType == 1 || group?.valid() == true)
        override fun perform(action: Int, text: String?, result: (Int) -> Unit) {
            if (action != HeadCommsProtocol.REPLY || !authorized() || !NativeQqPolicy.textAllowed(text, textLimit()) || !sendContract()) {
                result(HeadCommsProtocol.FAILED); return
            }
            val op = Operation(this, result)
            operation = op
            op.start(requireNotNull(text))
        }
        override fun cancelled() {
            group?.cancel(); group = null
            targets.remove(id, this)
            synchronized(notifications) { notifications.entries.removeAll { it.value === this } }
            operation?.cancel()
        }
    }

    private fun textLimit(): Int? = runCatching {
        NativeQqReflect.static(loader, "com.tencent.mobileqq.aio.input.edit.AIOEditText", "c") as? Int
    }.getOrNull()

    private fun notificationContract(): Boolean = listOf(
        "com.tencent.qqnt.notification.NotificationFacade" to intArrayOf(21, 22),
        "com.tencent.qqnt.notification.struct.MsgNotificationElementBuilder" to intArrayOf(2),
        "com.tencent.qqnt.notification.struct.NotificationElementBuilder" to intArrayOf(2),
        "com.tencent.qqnt.notification.struct.ProcessorFactory" to intArrayOf(3, 4, 6),
        "com.tencent.qqnt.notification.struct.BaseUinTypeProcessor" to intArrayOf(10),
        "com.tencent.qqnt.notification.logic.NotificationHandler" to intArrayOf(2),
    ).all { (type, ids) -> NativeQqReflect.patchFree(loader, type, *ids) }

    private fun sendContract(): Boolean = listOf(
        "com.tencent.qqnt.msg.api.impl.MsgUtilApiImpl" to intArrayOf(5),
        "com.tencent.qqnt.msg.MsgUtil" to intArrayOf(3),
        "com.tencent.qqnt.kernel.aio.msg.b" to intArrayOf(2, 4),
    ).all { (type, ids) -> NativeQqReflect.patchFree(loader, type, *ids) }

    private fun now() = SystemClock.elapsedRealtime()

    // The registered callback/receiver and final native invocation below belong to one own msgId.
    private inner class Operation(val target: ReplyTarget, result: (Int) -> Unit) {
        val finished = AtomicBoolean()
        val outcome = NativeQqPolicy.SendOutcome()
        @Volatile var committed = false
        @Volatile var messageId = 0L
        @Volatile var contact: Any? = null
        @Volatile var elements: ArrayList<Any>? = null
        @Volatile private var expectedText: String? = null
        private var resultCallback: ((Int) -> Unit)? = result
        val queued = QueuedSend(this)
        val lambdaCaptured = AtomicBoolean()
        private var listenerHandle: Long? = null
        private var listener: Any? = null

        fun start(text: String) {
            try {
                val binding = target.source.binding
                val id = NativeQqReflect.call(binding.msgService, "generateMsgUniqueId", target.source.identity.chatType) as? Long
                if (id == null || id == 0L || !target.authorized()) { finish(HeadCommsProtocol.FAILED); return }
                messageId = id
                if (operations.putIfAbsent(id, this) != null) { finish(HeadCommsProtocol.FAILED); return }
                val destination = target.source.identity
                contact = XposedHelpers.newInstance(XposedHelpers.findClass("com.tencent.qqnt.kernelpublic.nativeinterface.Contact", loader),
                    destination.chatType, destination.peer, "")
                val textElement = XposedHelpers.newInstance(XposedHelpers.findClass("com.tencent.qqnt.kernel.nativeinterface.TextElement", loader))
                NativeQqReflect.call(textElement, "setContent", text)
                val api = NativeQqReflect.static(loader, "com.tencent.mobileqq.qroute.QRoute", "api",
                    XposedHelpers.findClass("com.tencent.qqnt.msg.api.IMsgUtilApi", loader)) ?: error("QQ text API")
                val element = NativeQqReflect.call(api, "createTextElement", textElement) ?: error("QQ text element")
                if (NativeQqReflect.int(element, "elementType") != 1 || NativeQqReflect.field(element, "textElement") !== textElement) error("QQ text shape")
                elements = arrayListOf(element)
                expectedText = text
                listener = NativeQqReflect.proxy(loader, "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener") { name, args ->
                    if (!finished.get()) runCatching {
                        if (!binding.valid()) { finish(wire(outcome.finishUnknown())); return@runCatching }
                        when (name) {
                            "onAddSendMsg" -> args.firstOrNull()?.let(::record)
                            "onMsgInfoListUpdate" -> (args.firstOrNull() as? List<*>)?.forEach { it?.let(::record) }
                            "onSendMsgError" -> if (args.getOrNull(0) == messageId && sameContact(args.getOrNull(1))) {
                                finish(wire(outcome.sendError()))
                            }
                        }
                    }
                    null
                }
                val handle = NativeQqReflect.call(binding.nativeMsg, "addKernelMsgListener", listener) as? Long ?: error("QQ listener")
                val removeImmediately = synchronized(this) {
                    if (finished.get()) true else { listenerHandle = handle; false }
                }
                if (removeImmediately && binding.msgReceiverCallable()) {
                    runCatching { NativeQqReflect.call(binding.nativeMsg, "removeKernelMsgListener", handle) }
                }
                if (finished.get() || !target.authorized() || !runtime.owns(target)) { finish(HeadCommsProtocol.FAILED); return }
                val callback = NativeQqReflect.proxy(loader, "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback") { name, args ->
                    if (name == "onResult" && !finished.get()) {
                        if (!binding.valid()) finish(wire(outcome.finishUnknown()))
                        else (args.firstOrNull() as? Int)?.let { code ->
                            val update = if (code == 0 && !committed) outcome.finishUnknown() else outcome.operationResult(code)
                            if (update != NativeQqPolicy.Outcome.SUBMITTED) finish(wire(update))
                        }
                    }
                    null
                }
                val previous = constructingSend.get()
                constructingSend.set(this)
                try {
                    NativeQqReflect.call(binding.msgService, "sendMsg", messageId, contact, elements, HashMap<Int, Any>(), callback)
                } finally {
                    if (previous == null) constructingSend.remove() else constructingSend.set(previous)
                }
                if (!lambdaCaptured.get() && !finished.get()) finish(HeadCommsProtocol.FAILED)
                runtime.main.postDelayed({ finish(wire(outcome.finishTimeout())) }, 5_500L)
            } catch (_: Throwable) { finish(if (committed) HeadCommsProtocol.UNKNOWN else HeadCommsProtocol.FAILED) }
        }

        fun sameContact(value: Any?): Boolean = runCatching {
            value != null && NativeQqReflect.int(value, "chatType") == target.source.identity.chatType &&
                NativeQqReflect.string(value, "peerUid") == target.source.identity.peer && NativeQqReflect.string(value, "guildId").isNullOrEmpty()
        }.getOrDefault(false)

        fun unchangedElements(value: Any?): Boolean = runCatching {
            val expected = expectedText ?: return false
            val list = value as? ArrayList<*> ?: return false
            if (value !== elements || list.size != 1) return false
            val element = list[0] ?: return false
            if (NativeQqReflect.int(element, "elementType") != 1) return false
            val plain = NativeQqReflect.field(element, "textElement") ?: return false
            NativeQqReflect.string(plain, "content") == expected && NativeQqPolicy.textAllowed(expected, textLimit())
        }.getOrDefault(false)

        fun enteredNative() { committed = true; expectedText = null }

        private fun record(value: Any) {
            if (!committed || NativeQqReflect.long(value, "msgId") != messageId ||
                NativeQqReflect.int(value, "chatType") != target.source.identity.chatType ||
                NativeQqReflect.string(value, "peerUid") != target.source.identity.peer) return
            val update = outcome.sendStatus(NativeQqReflect.int(value, "sendStatus")) ?: return
            if (update != NativeQqPolicy.Outcome.SUBMITTED) finish(wire(update))
        }

        fun cancel() {
            if (!committed) finish(HeadCommsProtocol.FAILED)
            // A native commit cannot be undone. Retain only its result listener until its deadline.
            else if (!target.source.binding.valid()) finish(wire(outcome.finishUnknown()))
        }

        fun finish(value: Int) {
            if (!finished.compareAndSet(false, true)) return
            queued.operation = null
            operations.remove(messageId, this)
            val handle = synchronized(this) { listenerHandle.also { listenerHandle = null } }
            if (handle != null && target.source.binding.msgReceiverCallable())
                runCatching { NativeQqReflect.call(target.source.binding.nativeMsg, "removeKernelMsgListener", handle) }
            listener = null; elements = null; contact = null; expectedText = null
            val callback = resultCallback; resultCallback = null
            callback?.invoke(value)
        }
    }

    private fun installSendBoundary() {
        val lambda = XposedHelpers.findClass("com.tencent.qqnt.kernel.api.impl.MsgService\$sendMsg\$1", loader)
        XposedHelpers.findAndHookConstructor(lambda,
            "com.tencent.qqnt.kernel.api.impl.MsgService", "com.tencent.qqnt.kernelpublic.nativeinterface.Contact",
            ArrayList::class.java, HashMap::class.java, Long::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val op = constructingSend.get() ?: return
                    // Always mark the own constructor, even if it was changed or failed. It may be queued later.
                    XposedHelpers.setAdditionalInstanceField(param.thisObject, sendMarker, op.queued)
                    if (param.hasThrowable() || !op.lambdaCaptured.compareAndSet(false, true) ||
                        param.args[0] !== op.target.source.binding.msgService || param.args[1] !== op.contact ||
                        param.args[2] !== op.elements || param.args[4] != op.messageId) op.finish(HeadCommsProtocol.FAILED)
                }
            })
        XposedHelpers.findAndHookMethod(lambda, "invoke", "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val marker = XposedHelpers.getAdditionalInstanceField(param.thisObject, sendMarker) as? QueuedSend ?: return
                    val op = marker.operation
                    val allowed = runCatching {
                        op != null && !op.finished.get() && !op.committed && op.target.authorized() && runtime.owns(op.target) &&
                            NativeQqReflect.field(param.thisObject, "this\$0") === op.target.source.binding.msgService &&
                            NativeQqReflect.long(param.thisObject, "\$msgId") == op.messageId &&
                            NativeQqReflect.field(param.thisObject, "\$peer") === op.contact && op.sameContact(op.contact) &&
                            op.unchangedElements(NativeQqReflect.field(param.thisObject, "\$msgElements"))
                    }.getOrDefault(false)
                    if (!allowed) {
                        param.result = XposedHelpers.getStaticObjectField(XposedHelpers.findClass("kotlin.Unit", loader), "INSTANCE")
                        // A duplicate queued invocation cannot downgrade a previously committed send.
                        if (op != null && !op.committed) op.finish(HeadCommsProtocol.FAILED)
                        return
                    }
                    param.args[0]?.let { XposedHelpers.setAdditionalInstanceField(it, sendMarker, marker) }
                    param.setObjectExtra("hyperpods_qq_execution", marker)
                    param.setObjectExtra("hyperpods_qq_previous_execution", executingSend.get())
                    executingSend.set(marker)
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val marker = param.getObjectExtra("hyperpods_qq_execution") as? QueuedSend ?: return
                    val previous = param.getObjectExtra("hyperpods_qq_previous_execution") as? QueuedSend
                    if (previous == null) executingSend.remove() else executingSend.set(previous)
                    if (param.hasThrowable()) marker.operation?.let { it.finish(if (it.committed) HeadCommsProtocol.UNKNOWN else HeadCommsProtocol.FAILED) }
                }
            })
        // QQ's own send helpers may format text for diagnostics; suppress QLog only in this own synchronous scope.
        val log = XposedHelpers.findClass("com.tencent.qphone.base.util.QLog", loader)
        log.declaredMethods.filter { it.name in setOf("d", "i", "w", "e") && it.returnType == Void.TYPE }
            .forEach { method -> XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (constructingSend.get() != null || executingSend.get() != null) param.result = null
                }
            }) }
        XposedHelpers.findAndHookMethod("com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService\$CppProxy", loader, "sendMsg",
            Long::class.javaPrimitiveType, "com.tencent.qqnt.kernelpublic.nativeinterface.Contact", ArrayList::class.java,
            HashMap::class.java, "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val marker = executingSend.get() ?: param.args[4]?.let {
                        XposedHelpers.getAdditionalInstanceField(it, sendMarker) as? QueuedSend
                    } ?: return
                    val op = marker.operation
                    val allowed = op != null && synchronized(op) {
                        runCatching {
                            (!op.finished.get() && !op.committed && param.thisObject === op.target.source.binding.nativeMsg &&
                                param.args[0] == op.messageId && param.args[1] === op.contact && op.sameContact(param.args[1]) &&
                                op.unchangedElements(param.args[2]) && op.target.authorized() && sendContract() &&
                                runtime.directReplyAllowed() && runtime.tryCommit(op.target)).also { if (it) op.enteredNative() }
                        }.getOrDefault(false)
                    }
                    if (!allowed) {
                        param.result = null
                        if (op != null && !op.committed) op.finish(HeadCommsProtocol.FAILED)
                        return
                    }
                    param.setObjectExtra("hyperpods_qq_send", op)
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val op = param.getObjectExtra("hyperpods_qq_send") as? Operation ?: return
                    if (param.hasThrowable()) op.finish(HeadCommsProtocol.UNKNOWN)
                }
            })
    }

    private fun wire(value: NativeQqPolicy.Outcome): Int = when (value) {
        NativeQqPolicy.Outcome.SUBMITTED -> HeadCommsProtocol.SUBMITTED
        NativeQqPolicy.Outcome.CONFIRMED -> HeadCommsProtocol.CONFIRMED
        NativeQqPolicy.Outcome.FAILED -> HeadCommsProtocol.FAILED
        NativeQqPolicy.Outcome.UNKNOWN -> HeadCommsProtocol.UNKNOWN
    }
}
