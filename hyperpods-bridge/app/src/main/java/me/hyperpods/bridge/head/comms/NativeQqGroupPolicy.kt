package me.hyperpods.bridge.head.comms

import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/** One notification's group policy, pinned to the source account's original native receiver. */
internal class NativeQqGroupPolicy(
    private val runtime: NativeCommsRuntime,
    private val binding: NativeQqAccount.Binding,
    private val code: Long,
    private val deadline: Long,
    private val revoked: () -> Unit,
) {
    private val receiver = binding.nativeGroup
    private val evidence = NativeQqPolicy.GroupEvidence(code, deadline)
    private val lock = Any()
    private var active = true
    private var prepared = false
    private var initialized = false
    private var granted = false
    private var grantServerSeconds: Long? = null
    private var prepareDeadline = deadline
    private var callback: ((Int) -> Unit)? = null
    private var completion: Int? = null
    private var completionPosted = false
    private var evaluationPosted = false
    private var shape: Shape? = null
    private var listener: Any? = null
    private var listenerHandle: Long? = null
    private var exitHook: XC_MethodHook.Unhook? = null
    private var simpleKnown = false
    private var pending: NativeQqPolicy.GroupEvidence.Query? = null
    private var queryCount = 0
    private var refreshEligible = false

    private val preparationTimeout = Runnable {
        stop(if (now() >= deadline) HeadCommsProtocol.AUTH_EXPIRED else HeadCommsProtocol.AUTH_TIMEOUT)
    }
    private val targetTimeout = Runnable { stop(HeadCommsProtocol.AUTH_EXPIRED) }

    fun prepare(callback: (Int) -> Unit) {
        val accepted = synchronized(lock) {
            if (prepared || !active) false else {
                prepared = true
                this.callback = callback
                prepareDeadline = minOf(deadline, now() + PREPARE_MILLIS)
                runtime.main.postDelayed(preparationTimeout, (prepareDeadline - now()).coerceAtLeast(0L))
                runtime.main.postDelayed(targetTimeout, (deadline - now()).coerceAtLeast(0L))
                true
            }
        }
        if (!accepted) {
            runtime.onMain { callback(HeadCommsProtocol.AUTH_EXPIRED) }
            return
        }
        runtime.onMain { start() }
    }

    /** Also used at the final send boundary; it never consults a global group cache. */
    fun valid(): Boolean {
        if (!synchronized(lock) { active && granted }) return false
        if (!live()) return false
        val seconds = serverSeconds() ?: run { stop(HeadCommsProtocol.AUTH_UNAVAILABLE); return false }
        if (!live()) return false
        val valid = synchronized(lock) {
            active && granted && evidence.authorizationValid(seconds, now())
        }
        if (!valid) stop(HeadCommsProtocol.AUTH_POLICY_DENIED)
        return valid
    }

    /** Native requests have no cancellation API; retire this consumer and its exact listener. */
    fun cancel() = stop(null)

    private fun start() {
        if (code <= 0L) { stop(HeadCommsProtocol.AUTH_UNAVAILABLE); return }
        if (!live()) return
        try {
            val api = Shape(runtime.loader)
            require(api.service.isInstance(receiver))
            synchronized(lock) { if (!active) return; shape = api }
            val hook = XposedBridge.hookMethod(api.jceExit, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val group = param.args.singleOrNull() as? String ?: return
                    if (NativeQqPolicy.groupCode(group, 0L) == code) {
                        // This is a revocation signal even if the legacy repository's account is unknown.
                        stop(HeadCommsProtocol.AUTH_POLICY_DENIED)
                    }
                }
            })
            if (!synchronized(lock) { if (active) { exitHook = hook; true } else false }) {
                hook.unhook()
                return
            }
            val observer = NativeQqReflect.proxy(runtime.loader, NATIVE + "IKernelGroupListener") { name, args ->
                onEvent(api, name, args)
                null
            }
            synchronized(lock) { if (!active) return; listener = observer }
            if (!live()) return
            // Do not hold our monitor: add may synchronously invoke the observer and cancel us.
            val handle = api.add.invoke(receiver, observer) as? Long ?: error("listener handle")
            val retained = synchronized(lock) {
                if (active) { listenerHandle = handle; initialized = true; true } else false
            }
            if (!retained) { removeListener(api, handle); return }
            if (!live()) return
            requestDetails(api)
            if (synchronized(lock) { active && !simpleKnown }) requestList(api)
        } catch (_: Throwable) {
            stop(HeadCommsProtocol.AUTH_UNAVAILABLE)
        }
    }

    private fun requestList(api: Shape) {
        if (!live()) return
        val result = NativeQqReflect.proxy(runtime.loader, NATIVE + "IOperateCallback") { name, args ->
            if (name == "onResult" && live()) {
                // The String is native diagnostic content. Never read, retain or publish it.
                if (args.size != 2 || args[0] !is Int || args[0] != 0)
                    stop(HeadCommsProtocol.AUTH_UNAVAILABLE)
                else scheduleEvaluation()
            }
            null
        }
        if (live()) api.list.invoke(receiver, false, result)
    }

    private fun requestDetails(api: Shape) {
        if (!live()) return
        val query = synchronized(lock) {
            if (!active || granted || pending != null) return
            evidence.beginQuery(now())?.also { pending = it; queryCount++; refreshEligible = false }
        } ?: return
        try {
            val request = api.request.newInstance()
            api.groupCodes.set(request, arrayListOf(code))
            val result = NativeQqReflect.proxy(runtime.loader, NATIVE + "IBatchQueryCachedGroupDetailInfoCallback") { name, args ->
                if (name == "onResult" && live()) {
                    try {
                        if (synchronized(lock) { pending !== query }) return@proxy null
                        require(args.size == 1)
                        val values = api.details(args[0], code)
                        if (!live()) return@proxy null
                        synchronized(lock) {
                            if (!active || pending !== query) return@proxy null
                            pending = null
                            refreshEligible = values.size == 1
                            evidence.queryResult(query, values, now())
                        }
                        changed()
                    } catch (_: Throwable) { stop(HeadCommsProtocol.AUTH_UNAVAILABLE) }
                }
                null
            }
            if (live()) api.query.invoke(receiver, request, result)
        } catch (_: Throwable) { stop(HeadCommsProtocol.AUTH_UNAVAILABLE) }
    }

    private fun onEvent(api: Shape, name: String, args: Array<out Any?>) {
        if (name != "onGroupDetailInfoChange" && name != "onGroupListUpdate" && name != "onGroupListInited") return
        if (!live()) return
        try {
            when (name) {
                "onGroupDetailInfoChange" -> {
                    require(args.size == 1)
                    val detail = api.detail(args[0], code) ?: return
                    if (!live()) return
                    synchronized(lock) { if (!active) return; evidence.detailChanged(detail) }
                }
                "onGroupListUpdate" -> {
                    require(args.size == 2)
                    val update = NativeQqPolicy.Update.valueOf(api.enumName(args[0], api.updateType))
                    val values = api.simples(args[1], code)
                    if (!live()) return
                    synchronized(lock) {
                        if (!active) return
                        when (update) {
                            NativeQqPolicy.Update.GETALL, NativeQqPolicy.Update.REFRESHALL -> simpleKnown = values.isNotEmpty()
                            NativeQqPolicy.Update.MODIFIED -> if (values.isNotEmpty()) simpleKnown = true
                            NativeQqPolicy.Update.REMOVE -> if (values.isNotEmpty()) simpleKnown = false
                            NativeQqPolicy.Update.NOTHINGCHANGE -> Unit
                        }
                        evidence.listUpdate(update, values)
                    }
                }
                "onGroupListInited" -> {
                    require(args.size == 1 && args[0] is Boolean)
                    if (!live()) return
                    synchronized(lock) {
                        if (!active) return
                        // An initialized empty list clears membership; a nonempty list proves no target.
                        if (args[0] == true) {
                            simpleKnown = false
                            evidence.listUpdate(NativeQqPolicy.Update.GETALL, emptyList())
                        }
                    }
                }
            }
            changed()
        } catch (_: Throwable) { stop(HeadCommsProtocol.AUTH_UNAVAILABLE) }
    }

    private fun changed() {
        // Mutations above are synchronous. Revoke before any posted evaluation can consume a grant.
        // The grant's known server time is enough to detect a changed/removed snapshot immediately;
        // the final valid() check still reads fresh server time for time-dependent policy.
        val lost = synchronized(lock) {
            active && granted && !evidence.authorizationValid(grantServerSeconds, now())
        }
        if (lost) { stop(HeadCommsProtocol.AUTH_POLICY_DENIED); return }
        scheduleEvaluation()
    }

    private fun scheduleEvaluation() {
        val post = synchronized(lock) {
            if (!active || granted || evaluationPosted) false else { evaluationPosted = true; true }
        }
        if (post) runtime.main.post {
            synchronized(lock) { evaluationPosted = false }
            evaluate()
        }
    }

    private fun evaluate() {
        if (!live()) return
        val seconds = serverSeconds() ?: run { stop(HeadCommsProtocol.AUTH_UNAVAILABLE); return }
        if (!live()) return
        val decision = synchronized(lock) {
            if (!active || granted || !initialized) return
            evidence.authorize(seconds, now()).also {
                if (it == NativeQqPolicy.Decision.ALLOWED) { granted = true; grantServerSeconds = seconds }
            }
        }
        when (decision) {
            NativeQqPolicy.Decision.ALLOWED -> {
                runtime.main.removeCallbacks(preparationTimeout)
                postCompletion(HeadCommsProtocol.AUTH_ALLOWED)
            }
            NativeQqPolicy.Decision.DENIED -> stop(HeadCommsProtocol.AUTH_POLICY_DENIED)
            NativeQqPolicy.Decision.UNKNOWN -> {
                // A single posted evaluation may refresh an out-of-order/conflicting snapshot.
                // Missing query data alone never triggers another query, and native events do not recurse.
                val api = synchronized(lock) {
                    shape?.takeIf { active && pending == null && queryCount == 1 && refreshEligible && simpleKnown }
                }
                if (api != null) requestDetails(api)
            }
        }
    }

    private fun live(): Boolean {
        if (!synchronized(lock) { active }) return false
        val status = when {
            now() >= deadline -> HeadCommsProtocol.AUTH_EXPIRED
            !runCatching { binding.valid() }.getOrDefault(false) -> HeadCommsProtocol.AUTH_EXPIRED
            !receiverCallable() -> HeadCommsProtocol.AUTH_EXPIRED
            !runCatching { NativeQqReflect.patchFree(runtime.loader, JCE_CLASS, 9) }.getOrDefault(false) -> HeadCommsProtocol.AUTH_UNAVAILABLE
            else -> null
        }
        if (status != null) { stop(status); return false }
        val expired = synchronized(lock) { active && prepared && !granted && now() >= prepareDeadline }
        if (expired) { stop(HeadCommsProtocol.AUTH_TIMEOUT); return false }
        return synchronized(lock) { active }
    }

    private fun serverSeconds(): Long? = runCatching {
        (NativeQqReflect.static(runtime.loader, "com.tencent.mobileqq.msf.core.NetConnInfoCenter", "getServerTime") as? Long)
            ?.takeIf { it > 0L }
    }.getOrNull()

    private fun postCompletion(status: Int) {
        val post = synchronized(lock) {
            if (callback == null) return
            // An already queued ALLOWED must not overwrite a synchronous revocation.
            if (active || status != HeadCommsProtocol.AUTH_ALLOWED) completion = status
            if (completionPosted) false else { completionPosted = true; true }
        }
        if (post) runtime.main.post {
            if (synchronized(lock) { completion == HeadCommsProtocol.AUTH_ALLOWED }) valid()
            val delivery = synchronized(lock) {
                completionPosted = false
                val result = callback
                val value = completion
                callback = null
                completion = null
                if (result != null && value != null) result to value else null
            }
            delivery?.let { (result, value) -> result(value) }
        }
    }

    private fun stop(status: Int?) {
        val cleanup = synchronized(lock) {
            if (!active) {
                if (status == null) { callback = null; completion = null }
                return
            }
            active = false
            val hadGrant = granted
            granted = false
            grantServerSeconds = null
            evidence.cancel()
            pending = null
            val resources = Cleanup(hadGrant, shape, listenerHandle, exitHook)
            listenerHandle = null
            listener = null
            exitHook = null
            if (status == null) { callback = null; completion = null } else completion = status
            resources
        }
        // Never invoke the target/gate while holding our monitor (final commits check valid()).
        if (cleanup.granted) runCatching { revoked() }
        runtime.main.removeCallbacks(preparationTimeout)
        runtime.main.removeCallbacks(targetTimeout)
        runCatching { cleanup.hook?.unhook() }
        if (cleanup.api != null && cleanup.handle != null) removeListener(cleanup.api, cleanup.handle)
        if (status != null) postCompletion(status)
    }

    private fun removeListener(api: Shape, handle: Long) {
        if (receiverCallable()) runCatching { api.remove.invoke(receiver, handle) }
    }

    private fun receiverCallable(): Boolean {
        // Authorization may be disabled while this exact receiver still needs cleanup. Inspect only
        // its original owning objects; never look up the current account or transfer the old handle.
        return runCatching {
            receiver === binding.nativeGroup &&
                receiver.javaClass.name == NATIVE + "IKernelGroupService\$CppProxy" &&
                binding.groupReceiverCallable() &&
                (NativeQqReflect.field(receiver, "destroyed") as? AtomicBoolean)?.get() == false
        }.getOrDefault(false)
    }

    private data class Cleanup(val granted: Boolean, val api: Shape?, val handle: Long?, val hook: XC_MethodHook.Unhook?)

    /** Exact pinned signatures and raw fields; getters with default/fallback values are not evidence. */
    private class Shape(loader: ClassLoader) {
        val service = loader.loadClass(NATIVE + "IKernelGroupService")
        private val listenerType = loader.loadClass(NATIVE + "IKernelGroupListener")
        private val detailType = loader.loadClass(NATIVE + "GroupDetailInfo")
        private val simpleType = loader.loadClass(NATIVE + "GroupSimpleInfo")
        val updateType = loader.loadClass(NATIVE + "GroupListUpdateType")
        private val roleType = loader.loadClass("com.tencent.qqnt.kernelpublic.nativeinterface.MemberRole")
        private val statusType = loader.loadClass(NATIVE + "GroupStatus")
        private val requestType = loader.loadClass(NATIVE + "BatchQueryCachedGroupDetailInfoReq")
        private val queryCallback = loader.loadClass(NATIVE + "IBatchQueryCachedGroupDetailInfoCallback")
        private val operationCallback = loader.loadClass(NATIVE + "IOperateCallback")
        val request = requestType.getConstructor()
        val groupCodes = field(requestType, "groupCodes", ArrayList::class.java)
        val add = method(service, "addKernelGroupListener", Long::class.javaPrimitiveType!!, listenerType)
        val remove = method(service, "removeKernelGroupListener", Void.TYPE, Long::class.javaPrimitiveType!!)
        val query = method(service, "batchQueryCachedGroupDetailInfo", Void.TYPE, requestType, queryCallback)
        val list = method(service, "getGroupList", Void.TYPE, Boolean::class.javaPrimitiveType!!, operationCallback)
        val jceExit = method(loader.loadClass(JCE_CLASS), "onJceExitTroop", Void.TYPE, String::class.java)
        private val detailCode = field(detailType, "groupCode", Long::class.javaPrimitiveType!!)
        private val detailRole = field(detailType, "cmdUinPrivilege", roleType)
        private val exitReason = field(detailType, "localExitGroupReason", Int::class.javaPrimitiveType!!)
        private val allStamp = field(detailType, "shutUpAllTimestamp", Int::class.javaPrimitiveType!!)
        private val meStamp = field(detailType, "shutUpMeTimestamp", Int::class.javaPrimitiveType!!)
        private val simpleCode = field(simpleType, "groupCode", Long::class.javaPrimitiveType!!)
        private val simpleStatus = field(simpleType, "groupStatus", statusType)
        private val simpleRole = field(simpleType, "memberRole", roleType)

        init {
            method(listenerType, "onGroupDetailInfoChange", Void.TYPE, detailType)
            method(listenerType, "onGroupListUpdate", Void.TYPE, updateType, ArrayList::class.java)
            method(listenerType, "onGroupListInited", Void.TYPE, Boolean::class.javaPrimitiveType!!)
            method(queryCallback, "onResult", Void.TYPE, ArrayList::class.java)
            method(operationCallback, "onResult", Void.TYPE, Int::class.javaPrimitiveType!!, String::class.java)
        }

        fun enumName(value: Any?, type: Class<*>): String {
            require(type.isInstance(value))
            return (value as? Enum<*>)?.name ?: error("enum type")
        }

        fun detail(value: Any?, code: Long): NativeQqPolicy.Detail? {
            require(detailType.isInstance(value))
            val actual = detailCode.getLong(value)
            if (actual != code) return null
            return NativeQqPolicy.Detail(actual, NativeQqPolicy.Role.valueOf(enumName(detailRole.get(value), roleType)),
                exitReason.getInt(value), allStamp.getInt(value), meStamp.getInt(value))
        }

        fun details(value: Any?, code: Long): List<NativeQqPolicy.Detail> {
            require(value is ArrayList<*>)
            return value.mapNotNull { detail(it, code) }
        }

        fun simples(value: Any?, code: Long): List<NativeQqPolicy.Simple> {
            require(value is ArrayList<*>)
            return value.mapNotNull {
                require(simpleType.isInstance(it))
                val actual = simpleCode.getLong(it)
                if (actual != code) null else NativeQqPolicy.Simple(actual,
                    NativeQqPolicy.Status.valueOf(enumName(simpleStatus.get(it), statusType)),
                    NativeQqPolicy.Role.valueOf(enumName(simpleRole.get(it), roleType)))
            }
        }

        private fun field(type: Class<*>, name: String, expected: Class<*>): Field =
            type.getField(name).also { require(it.type == expected) }

        private fun method(type: Class<*>, name: String, result: Class<*>, vararg parameters: Class<*>): Method =
            type.getMethod(name, *parameters).also { require(it.returnType == result) }
    }

    private companion object {
        const val NATIVE = "com.tencent.qqnt.kernel.nativeinterface."
        const val JCE_CLASS = "com.tencent.qqnt.inner.impl.TroopInfoInnerServiceImpl"
        const val PREPARE_MILLIS = 6_500L
        fun now() = SystemClock.elapsedRealtime()
    }
}
