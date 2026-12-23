package me.hyperpods.bridge.head.comms

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Each notification retains the original runtime and all native receivers derived from its session. */
internal class NativeQqAccount(private val runtime: NativeCommsRuntime) {
    private val loader = runtime.loader
    private val generation = AtomicLong()
    private val hooked = HashSet<Class<*>>()
    val revoked = CopyOnWriteArrayList<() -> Unit>()

    private fun invalidate() {
        generation.incrementAndGet()
        revoked.forEach { runCatching(it) }
    }

    fun install() {
        hookRuntime(XposedHelpers.findClass("mqq.app.AppRuntime", loader))
        val release = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) = invalidate()
        }
        check(XposedBridge.hookAllMethods(XposedHelpers.findClass("mqq.app.MobileQQ", loader), "createNewRuntime", release).isNotEmpty())
        val kernel = XposedHelpers.findClass("com.tencent.qqnt.kernel.api.impl.KernelServiceImpl", loader)
        listOf("destroy", "onDestroy", "startSession").forEach {
            check(XposedBridge.hookAllMethods(kernel, it, release).isNotEmpty())
        }
        runtime.configured.add(::invalidate)
    }

    @Synchronized private fun hookRuntime(type: Class<*>) {
        if (!hooked.add(type)) return
        type.superclass?.takeIf { it.name != "java.lang.Object" }?.let(::hookRuntime)
        type.declaredMethods.filter { it.name in setOf("logout", "onDestroy", "switchAccount", "ntTriggerLogout") }
            .forEach { method -> XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = invalidate()
            }) }
    }

    private fun current(): Any? = NativeQqReflect.static(loader, "com.tencent.common.app.BaseApplicationImpl", "getApplication")
        ?.let { NativeQqReflect.call(it, "peekAppRuntime") }

    fun capture(owner: Any): Binding? = runCatching {
        hookRuntime(owner.javaClass)
        if (!contract() || current() !== owner || NativeQqReflect.call(owner, "isLogin") != true ||
            NativeQqReflect.call(owner, "isRunning") != true) return null
        val epoch = generation.get()
        val uin = NativeQqReflect.call(owner, "getCurrentAccountUin") as? String ?: return null
        val uid = NativeQqReflect.call(owner, "getCurrentUid") as? String ?: return null
        if (uin.isBlank() || uin == "0" || uid.isBlank() || NativeQqReflect.call(owner, "getCurrentUin") != uin) return null
        val api = XposedHelpers.findClass("com.tencent.qqnt.kernel.api.IKernelService", loader)
        val kernel = NativeQqReflect.call(owner, "getRuntimeService", api, "") ?: return null
        if (kernel.javaClass.name != "com.tencent.qqnt.kernel.api.impl.KernelServiceImpl") return null
        val session = NativeQqReflect.field(kernel, "wrapperSession") ?: return null
        val content = NativeQqReflect.field(kernel, "serviceContent") ?: return null
        val sessionId = NativeQqReflect.call(session, "getSessionId") as? String ?: return null
        if (sessionId.isBlank()) return null
        val msg = NativeQqReflect.call(kernel, "getMsgService") ?: return null
        val nativeMsg = NativeQqReflect.call(msg, "getService") ?: return null
        val nativeGroup = NativeQqReflect.call(session, "getGroupService") ?: return null
        Binding(owner, uin, uid, epoch, kernel, session, content, sessionId, msg, nativeMsg, nativeGroup).takeIf { it.valid() }
    }.getOrNull()

    inner class Binding internal constructor(
        val owner: Any, val uin: String, private val uid: String, val epoch: Long,
        val kernel: Any, val session: Any, private val content: Any, private val sessionId: String,
        val msgService: Any, val nativeMsg: Any, val nativeGroup: Any,
    ) {
        /** Cleanup is allowed after config/epoch revocation, only on this still-live original receiver. */
        private fun receiverCallable(receiver: Any, method: String): Boolean = runCatching {
            !XposedHelpers.getBooleanField(kernel, "isDestroy") &&
                NativeQqReflect.field(kernel, "wrapperSession") === session &&
                NativeQqReflect.call(session, "getSessionId") == sessionId &&
                NativeQqReflect.call(session, method) === receiver && NativeQqReflect.long(receiver, "nativeRef") != 0L &&
                (NativeQqReflect.field(receiver, "destroyed") as? AtomicBoolean)?.get() == false
        }.getOrDefault(false)
        fun groupReceiverCallable(): Boolean = receiverCallable(nativeGroup, "getGroupService")
        fun msgReceiverCallable(): Boolean = receiverCallable(nativeMsg, "getMsgService")

        fun valid(): Boolean = runCatching {
            epoch == generation.get() && runtime.messagesEnabled && contract() && current() === owner &&
                NativeQqReflect.call(owner, "isLogin") == true && NativeQqReflect.call(owner, "isRunning") == true &&
                NativeQqReflect.call(owner, "getCurrentAccountUin") == uin && NativeQqReflect.call(owner, "getCurrentUin") == uin &&
                NativeQqReflect.call(owner, "getCurrentUid") == uid &&
                NativeQqReflect.call(owner, "getRuntimeService", XposedHelpers.findClass("com.tencent.qqnt.kernel.api.IKernelService", loader), "") === kernel &&
                XposedHelpers.getBooleanField(kernel, "isDestroy") == false &&
                (NativeQqReflect.field(kernel, "isNTStartFinish") as? AtomicBoolean)?.get() == true &&
                NativeQqReflect.field(kernel, "wrapperSession") === session && NativeQqReflect.field(kernel, "serviceContent") === content &&
                NativeQqReflect.call(session, "getSessionId") == sessionId && NativeQqReflect.call(content, "d") == sessionId &&
                NativeQqReflect.call(content, "c") === owner && NativeQqReflect.string(content, "b") == uin &&
                NativeQqReflect.call(kernel, "getMsgService") === msgService && NativeQqReflect.call(msgService, "getContent") === content &&
                NativeQqReflect.call(msgService, "getService") === nativeMsg && NativeQqReflect.call(session, "getMsgService") === nativeMsg &&
                NativeQqReflect.call(session, "getGroupService") === nativeGroup &&
                nativeMsg.javaClass.name == "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService\$CppProxy" &&
                NativeQqReflect.long(nativeMsg, "nativeRef") != 0L && NativeQqReflect.long(nativeGroup, "nativeRef") != 0L &&
                (NativeQqReflect.field(nativeMsg, "destroyed") as? AtomicBoolean)?.get() == false &&
                (NativeQqReflect.field(nativeGroup, "destroyed") as? AtomicBoolean)?.get() == false &&
                epoch == generation.get()
        }.getOrDefault(false)
    }

    private fun contract(): Boolean = listOf(
        "com.tencent.qqnt.kernel.api.impl.KernelServiceImpl" to intArrayOf(7, 11, 63),
        "com.tencent.qqnt.kernel.api.impl.BaseService" to intArrayOf(3, 4, 12, 14),
        "com.tencent.qqnt.kernel.api.impl.sg" to intArrayOf(1, 4, 6),
        "com.tencent.qqnt.kernel.api.impl.MsgService" to intArrayOf(32, 42),
        "com.tencent.qqnt.kernel.api.impl.MsgService\$sendMsg\$1" to intArrayOf(1, 2),
        "com.tencent.qqnt.kernel.api.impl.MsgService\$generateMsgUniqueId\$1" to intArrayOf(2),
    ).all { (type, ids) -> NativeQqReflect.patchFree(loader, type, *ids) }
}
