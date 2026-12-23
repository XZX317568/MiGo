package me.hyperpods.bridge.head.comms

import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Private candidate; production capability waits for native integration and device acceptance. */
internal class ModernWechatAdapter(
    private val runtime: NativeCommsRuntime,
    private val account: NativeWechatAccount,
    private val loader: ClassLoader,
    private val engine: ModernWechatNativeEngine = ModernWechatJniEngine,
    private val cancellationExecutor: Executor = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "HyperPods-ModernCancel").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) },
    private val subcallUi: ModernWechatSubcallUi = ReflectiveModernWechatSubcallUi(loader),
    private val stateObserver: (ModernWechatNativeState) -> Unit = {},
    private val trafficPreparation: (Long, Long, Any, java.nio.ByteBuffer) -> Long =
        ModernWechatPreparationApi::nTrafficPreparation
) : ModernWechatNativeReceiver {
    private class Pending(
        val handle: Long,
        val snapshot: NativeWechatAccount.Snapshot,
        val target: NativeCommsRuntime.Target
    ) {
        @Volatile var result: ((Int) -> Unit)? = null
        private val completed = AtomicBoolean(false)
        val requestedAction = java.util.concurrent.atomic.AtomicInteger(0)
        val origin = java.util.concurrent.atomic.AtomicReference<ModernWechatSubcallOrigin?>(null)
        val confirmation = java.util.concurrent.atomic.AtomicReference<ModernWechatSubcallUi.Confirmation?>(null)
        val confirmationQueued = AtomicBoolean(false)
        val confirmationChosen = AtomicBoolean(false)
        val route = java.util.concurrent.atomic.AtomicReference<ModernWechatRouteSlot?>(null)
        fun complete(outcome: Int) {
            val callback = result ?: return
            if (completed.compareAndSet(false, true)) callback(outcome)
        }
    }

    private val pending = ConcurrentHashMap<Long, Pending>()
    private val attempted = AtomicBoolean(false)
    private val loadedSource = java.util.concurrent.atomic.AtomicReference<(() -> Boolean)?>(null)
    private val stateLock = Any()
    private var stateReported = false
    @Volatile private var closed = false
    @Volatile var unavailableReason: Int = 0
        private set
    @Volatile var subcallUnavailableReason: String? = null
        private set
    @Volatile var state = ModernWechatNativeState(ModernWechatNativeState.PENDING, 0)
        private set

    fun install(identity: ModernWechatInstallIdentity): Boolean {
        if (closed || !attempted.compareAndSet(false, true)) return false
        if (!sourceCurrent()) return false
        val accepted = runCatching { engine.install(identity, this) }.getOrDefault(false)
        if (!accepted && state.phase != ModernWechatNativeState.FAILED &&
            state.phase != ModernWechatNativeState.DISABLED) onState(ModernWechatNativeState.FAILED, 4)
        return accepted
    }

    /** Installed once by the startup gate before native observation is enabled. */
    fun bindLoadedSource(current: () -> Boolean): Boolean =
        !closed && !attempted.get() && loadedSource.compareAndSet(null, current)

    private fun sourceCurrent(): Boolean {
        val current = loadedSource.get() ?: return true // Isolated boundary fixtures do not own startup.
        if (runCatching { current() }.getOrDefault(false)) return true
        onState(ModernWechatNativeState.FAILED, 3)
        return false
    }

    /** Run outside the native loader callback and without holding a Java monitor. */
    fun drainCancellation() = engine.drainCancellation()

    override fun accountSnapshot(): ModernWechatAccountIdentity? = account.current()?.let {
        ModernWechatAccountIdentity(it.generation, it.username)
    }

    override fun onIncoming(handle: Long, accountGeneration: Long, username: String) {
        val snapshot = account.current()
        if (closed || !state.ready || !sourceCurrent() || handle == 0L || !runtime.callsEnabled || snapshot == null ||
            username.isEmpty() || snapshot.generation != accountGeneration ||
            snapshot.username != username || !nativeLive(handle)) {
            if (handle != 0L) cancelNative(handle)
            return
        }
        val target = object : NativeCommsRuntime.Target(HeadCommsProtocol.CALL) {
            override fun valid(): Boolean = live(handle, snapshot) &&
                pending[handle]?.origin?.get()?.current() != false
            override fun perform(action: Int, text: String?, result: (Int) -> Unit) =
                performAction(handle, this, action, text, result)
            override fun cancelled() {
                pending.remove(handle)?.let { item ->
                    closeConfirmation(item)
                    item.complete(HeadCommsProtocol.UNKNOWN)
                }
                cancelNative(handle)
            }
        }
        val item = Pending(handle, snapshot, target)
        // Store synchronously before posting: retire/cancel can find and invalidate it now.
        if (pending.putIfAbsent(handle, item) != null) return
        runtime.onMain {
            if (pending[handle] !== item || !live(handle, snapshot)) {
                retire(item)
                return@onMain
            }
            runtime.offer(target)
            if (!runtime.owns(target)) retire(item)
        }
    }

    private fun cancelNative(handle: Long) {
        runCatching { engine.cancel(handle) }
        cancellationExecutor.execute { runCatching { engine.drainCancellation() } }
    }

    private fun nativeLive(handle: Long): Boolean =
        runCatching { engine.isLive(handle) }.getOrDefault(false)

    private fun live(handle: Long, snapshot: NativeWechatAccount.Snapshot): Boolean =
        !closed && state.ready && sourceCurrent() && runtime.callsEnabled && account.matches(snapshot) && nativeLive(handle)

    /** The FBV/native provenance owner binds this exact object once, after onIncoming.
     * Repeated or replacement bindings cannot retarget a live invitation handle. */
    fun bindSubcallOrigin(handle: Long, origin: ModernWechatSubcallOrigin): Boolean {
        val item = pending[handle] ?: return false
        if (origin.accountGeneration != item.snapshot.generation ||
            origin.accountUsername != item.snapshot.username || !origin.current() ||
            !live(handle, item.snapshot)) return false
        return item.origin.compareAndSet(null, origin)
    }

    /** Consumer for the launch-card/FBV provenance owner. Invoke after onIncoming
     * with the canonical handle belonging to that exact callback, never a later
     * lookup by caller, room tuple, or current core. Only in-memory values cross
     * this process-local boundary. A failed bind must retire that native handle. */
    fun onSubcallOrigin(
        handle: Long, capturedCore: Any, capturedInvitation: Any,
        memberId: Int, roomType: Int, roomId: Long, roomKey: Long,
        callerUsername: String, accountGeneration: Long, accountUsername: String
    ): Boolean {
        val origin = ModernWechatSubcallOrigin.capture(loader, capturedCore, capturedInvitation,
            memberId, roomType, roomId, roomKey, callerUsername, accountGeneration, accountUsername)
        val bound = origin != null && bindSubcallOrigin(handle, origin)
        if (!bound) pending[handle]?.let(::retire)
        return bound
    }

    private fun performAction(
        handle: Long, target: NativeCommsRuntime.Target, action: Int,
        text: String?, result: (Int) -> Unit
    ) {
        val item = pending[handle]
        if (text != null || !isAction(action) || item == null || item.target !== target ||
            !runtime.owns(target) || !live(handle, item.snapshot)) {
            result(HeadCommsProtocol.FAILED)
            return
        }
        if (!item.requestedAction.compareAndSet(0, action)) {
            result(HeadCommsProtocol.FAILED)
            return
        }
        item.result = result
        // A false/throwing begin may follow a partially entered native path: never retry.
        if (!runCatching { engine.begin(handle, action) }.getOrDefault(false)) {
            item.complete(HeadCommsProtocol.UNKNOWN)
        }
    }

    override fun probe(handle: Long, first: Boolean): Boolean {
        val item = pending[handle] ?: return false
        if (!runtime.owns(item.target) || !live(handle, item.snapshot)) return false
        if (item.origin.get()?.current() == false) return false
        // Only the native Ticket's first-stage boundary requests first=true.
        // This short synchronized decision never holds the gate over native work.
        return !first || runtime.tryCommit(item.target)
    }

    override fun dispatch(handle: Long, action: Int, isSubCall: Boolean, secondBoolean: Boolean): Boolean {
        val item = pending[handle] ?: return false
        if (!isAction(action) || item.requestedAction.get() != action || !probe(handle, first = false)) return false
        if (action == HeadCommsProtocol.ACCEPT && isSubCall) return queueSubcallConfirmation(item)
        return dispatchNative(handle, action, isSubCall, secondBoolean)
    }

    private fun queueSubcallConfirmation(item: Pending): Boolean {
        val origin = item.origin.get() ?: run {
            subcallUnavailableReason = "subcall_origin_not_bound"
            return false
        }
        if (!item.confirmationQueued.compareAndSet(false, true)) return false
        // nBegin retains the same ticket while the original dialog waits for touch.
        // No tryCommit and no x0 call until its positive callback is admitted below.
        runtime.onMain {
            fun valid() = pending[item.handle] === item && probe(item.handle, first = false)
            if (!valid()) { retire(item); return@onMain }
            subcallUnavailableReason = subcallUi.unavailableReason(origin)
            if (subcallUnavailableReason != null) { retire(item); return@onMain }
            val dialog = subcallUi.showConfirmation(origin, ::valid,
                accepted = { chooseSubcall(item, origin, true) },
                cancelled = { chooseSubcall(item, origin, false) })
            if (dialog == null) {
                subcallUnavailableReason = "subcall_confirmation_unavailable"
                retire(item)
            } else {
                item.confirmation.set(dialog)
                if (!valid()) retire(item)
            }
        }
        return true
    }

    private fun chooseSubcall(item: Pending, origin: ModernWechatSubcallOrigin, accepted: Boolean) {
        if (!item.confirmationChosen.compareAndSet(false, true)) return
        runtime.onMain {
            closeConfirmationNow(item)
            fun valid() = pending[item.handle] === item && item.origin.get() === origin &&
                probe(item.handle, first = false)
            if (!accepted || !valid()) { retire(item); return@onMain }
            val slot = ModernWechatRouteSlot()
            if (!item.route.compareAndSet(null, slot)) { retire(item); return@onMain }
            try {
                val route = subcallUi.runAcceptedRoute(origin, { slot.active() && valid() },
                    prepareTraffic = { slot.active() && valid() && prepareTraffic(item) },
                    completed = { successful ->
                        runtime.onMain routeDone@ {
                            if (!slot.finish()) return@routeDone
                            item.route.compareAndSet(slot, null)
                            if (!successful || !valid() ||
                                !dispatchNative(item.handle, HeadCommsProtocol.ACCEPT, true, true)) retire(item)
                        }
                    })
                slot.attach(route)
            } catch (_: Throwable) {
                slot.cancel()
                retire(item)
            }
        }
    }

    private fun closeConfirmation(item: Pending) {
        runtime.onMain { closeConfirmationNow(item) }
    }

    private fun closeConfirmationNow(item: Pending) {
        item.confirmation.getAndSet(null)?.let { runCatching { it.dismiss() } }
        item.route.getAndSet(null)?.cancel()
    }

    private fun prepareTraffic(item: Pending): Boolean = runCatching {
        if (!probe(item.handle, first = false)) return@runCatching false
        val type = loader.loadClass("com.tencent.mm.plugin.voipmp.platform.x0")
        val holder = type.getDeclaredField("b").apply { isAccessible = true }.get(null)
            ?: return@runCatching false
        val handler = loader.loadClass("com.tencent.wechat.zidl2.ZidlBaseCaller")
            .getDeclaredField("nativeHandler").apply { isAccessible = true }.getLong(holder)
        val proxy = type.getDeclaredField("a").apply { isAccessible = true }.get(holder)
            ?: return@runCatching false
        if (handler == 0L) return@runCatching false
        val bytes = java.nio.ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bytes.clear()
        bytes.putShort(0)
        val result = trafficPreparation(item.handle, handler, proxy, bytes)
        (result ushr 32) == 1L && result.toInt() == 0 && probe(item.handle, first = false)
    }.getOrDefault(false)

    private fun dispatchNative(handle: Long, action: Int, isSubCall: Boolean, secondBoolean: Boolean): Boolean {
        return try {
            val klass = loader.loadClass("com.tencent.mm.plugin.voipmp.platform.x0")
            val singleton = klass.getDeclaredField("b").apply { isAccessible = true }.get(null)
                ?: return false
            val callbackClass = loader.loadClass("com.tencent.mm.plugin.voipmp.platform." +
                if (action == HeadCommsProtocol.ACCEPT) "c0" else "e0")
            val callback = completionProxy(callbackClass, handle)
            val handler = loader.loadClass("com.tencent.wechat.zidl2.ZidlBaseCaller")
                .getDeclaredField("nativeHandler").apply { isAccessible = true }.getLong(singleton)
            if (handler == 0L || !engine.enterDispatch(handle, handler, action, callback)) return false
            try {
                if (!probe(handle, first = false)) return false
                if (action == HeadCommsProtocol.ACCEPT) {
                    klass.getDeclaredMethod("d", Boolean::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType, callbackClass).apply { isAccessible = true }
                        .invoke(singleton, isSubCall, secondBoolean, callback)
                } else {
                    klass.getDeclaredMethod("f", Boolean::class.javaPrimitiveType, callbackClass)
                        .apply { isAccessible = true }.invoke(singleton, isSubCall, callback)
                }
                true
            } finally {
                engine.exitDispatch(handle)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun completionProxy(callbackClass: Class<*>, handle: Long): Any {
        require(callbackClass.isInterface)
        val completion = callbackClass.getMethod("complete")
        require(completion.returnType == Void.TYPE && completion.parameterTypes.isEmpty())
        return Proxy.newProxyInstance(loader, arrayOf(callbackClass)) { proxy, method, args ->
            when {
                method == completion -> {
                    // Early ZIDL completion precedes native authorization; never emit result here.
                    runCatching { engine.earlyCompletion(handle) }
                    null
                }
                method.declaringClass == Any::class.java -> objectMethod(proxy, method, args)
                else -> throw UnsupportedOperationException("Unsupported completion method")
            }
        }
    }

    private fun objectMethod(proxy: Any, method: Method, args: Array<out Any?>?): Any? =
        when (method.name) {
            "toString" -> "HyperPodsCompletion"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            else -> null
        }

    override fun onResult(handle: Long, outcome: Int) {
        val item = pending[handle] ?: return
        if (outcome != HeadCommsProtocol.CONFIRMED && outcome != HeadCommsProtocol.FAILED &&
            outcome != HeadCommsProtocol.UNKNOWN) return
        // Binder cancellation may already have revoked the gate before main removes it.
        val current = !closed && runtime.owns(item.target) && account.matches(item.snapshot)
        item.complete(if (current) outcome else HeadCommsProtocol.UNKNOWN)
    }

    override fun onRetired(handle: Long) {
        pending[handle]?.let(::retire)
    }

    private fun retire(item: Pending) {
        item.target.gate.invalidate()
        pending.remove(item.handle, item)
        closeConfirmation(item)
        cancelNative(item.handle)
        item.complete(HeadCommsProtocol.UNKNOWN)
        runtime.onMain { runtime.remove(item.target.id) }
    }

    override fun onUnavailable(reasonCode: Int) {
        onState(ModernWechatNativeState.FAILED, reasonCode)
    }

    override fun onState(phase: Int, reasonCode: Int) {
        val next = synchronized(stateLock) {
            if (closed) return
            advanceState(phase, reasonCode)
        } ?: return
        // PENDING is admitted only before readiness and cannot own a live target.
        // Retiring it after another thread advances to READY would cancel a new call.
        if (next.phase == ModernWechatNativeState.DISABLED || next.phase == ModernWechatNativeState.FAILED)
            pending.values.toList().forEach(::retire)
        notifyState(next)
    }

    /** Requires stateLock. Share the actual production terminal/no-restart policy. */
    private fun advanceState(phase: Int, reasonCode: Int): ModernWechatNativeState? {
        val current = state
        val accepted = HeadModernCallStatus.advance(
            HeadModernCallStatus(current.phase, current.reasonCode), phase, reasonCode)
        val next = if (accepted.phase == current.phase && accepted.reason == current.reasonCode) current
            else ModernWechatNativeState(accepted.phase, accepted.reason)
        if (stateReported && next === current) return null
        stateReported = true
        state = next
        unavailableReason = next.reasonCode
        return next
    }

    private fun notifyState(next: ModernWechatNativeState) {
        runtime.onMain {
            // Superseded nonterminal callbacks cannot re-grant readiness. Terminal
            // state is immutable, including through close, so its notification survives.
            if (state === next) runCatching { stateObserver(next) }
        }
    }

    fun close() {
        val next = synchronized(stateLock) {
            if (closed) return
            closed = true
            advanceState(ModernWechatNativeState.DISABLED, 6)
        }
        pending.values.toList().forEach(::retire)
        next?.let(::notifyState)
        runCatching { engine.close() }
    }

    private fun isAction(action: Int): Boolean =
        action == HeadCommsProtocol.ACCEPT || action == HeadCommsProtocol.REJECT
}

/** Installed before calling foreign UI so inline completion and cancellation
 * before return cannot lose ownership of a subsequently returned route. */
internal class ModernWechatRouteSlot {
    private var state = 0 // active, completed, cancelled
    private var attached = false
    private var route: ModernWechatSubcallUi.Route? = null
    @Synchronized fun active(): Boolean = state == 0
    fun attach(value: ModernWechatSubcallUi.Route) {
        val dispose = synchronized(this) {
            check(!attached)
            attached = true
            if (state == 0) { route = value; false } else true
        }
        if (dispose) runCatching { value.cancel() }
    }
    fun finish(): Boolean = end(1)
    fun cancel() { end(2) }
    private fun end(next: Int): Boolean {
        val owned: ModernWechatSubcallUi.Route?
        synchronized(this) {
            if (state != 0) return false
            state = next
            owned = route
            route = null
        }
        owned?.let { runCatching { it.cancel() } }
        return true
    }
}


