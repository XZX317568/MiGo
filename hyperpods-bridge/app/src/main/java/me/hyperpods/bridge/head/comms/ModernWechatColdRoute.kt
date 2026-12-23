package me.hyperpods.bridge.head.comms

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Exact cached 8.0.77/3160 coroutine ABI. Installation is allowed only inside
 * the loaded-DEX lease used by the parent startup; this is not version discovery.
 * No host coroutine/context is cast to the module's Kotlin coroutine types. */
internal class ModernWechatColdRoute(private val loader: ClassLoader) {
    private fun cls(name: String) = loader.loadClass(name)
    private val groupName = "io.flutter.embedding.engine.MMFlutterEngineGroup"
    private val bool = Boolean::class.javaPrimitiveType!!
    private val int = Int::class.javaPrimitiveType!!
    private val contexts by lazy { cls("r46.l") }
    private val continuation by lazy { cls("kotlin.coroutines.Continuation") }
    private val unit by lazy { static("m46.f0", "a")!! }
    private val empty by lazy { static("r46.m", "d")!! }
    private val markerKey by lazy { proxy(cls("r46.j")) { _, _, _ -> null } }
    private val lock = Any()
    private val params = IdentityHashMap<Any, Owned>()
    private val routes = IdentityHashMap<Any, Owned>()
    private val markers = IdentityHashMap<Any, Owned>()
    private val engines = IdentityHashMap<Any, Owned>()
    private val deferredReleases = mutableListOf<Pair<Owned, Boolean>>()
    private val stack = ThreadLocal.withInitial { mutableListOf<Owned?>() }
    private val spawnScopes = ThreadLocal.withInitial { mutableListOf<Spawn?>() }
    private val spawnCalls = ThreadLocal.withInitial { mutableListOf<Spawn?>() }
    private val hooks = mutableListOf<XC_MethodHook.Unhook>()
    private var attempted = false
    private var reason: String? = "subcall_cold_hooks_not_installed"

    private inner class Owned(val instance: Any, val valid: () -> Boolean,
        val ready: (ModernWechatColdSession, Boolean) -> Unit) {
        val oldPending = field(instance, "r")
        val manager = field(instance, "a")!!
        val job = method(cls("kotlinx.coroutines.v2"), "a", cls("kotlinx.coroutines.r2"), int, Any::class.java)
            .invoke(null, null, 1, null)!!
        val marker = proxy(cls("r46.i")) { self, m, args ->
            when (m.name) {
                "getKey" -> markerKey
                "get" -> if (args!![0] === markerKey) self else null
                "minusKey" -> if (args!![0] === markerKey) empty else self
                "fold" -> method(cls("b56.p"), "invoke", Any::class.java, Any::class.java)
                    .invoke(args!![1], args[0], self)
                "plus" -> method(contexts, "fold", Any::class.java, cls("b56.p"))
                    .invoke(args!![0], self, static("r46.k", "d"))
                else -> error("unsupported host context method")
            }
        }
        val context: Any = plus(plus(method(cls("kotlinx.coroutines.y0"), "getCoroutineContext")
            .invoke(static("vs5.c3", "e")), job), marker)
        val routeParams = linkedMapOf<String, Any>("fromBanner" to false, "fromIgnore" to false)
        val created = IdentityHashMap<Any, String?>()
        val channels = IdentityHashMap<Any, Any>()
        // A native child exists before the FlutterEngine constructor can return.
        // Null means the exact JNI is still orphaned; a returned engine owns its release.
        val spawned = IdentityHashMap<Any, Any?>()
        var pending: Any? = null
        var group: Any? = null
        val session: ModernWechatColdSession
        private fun sessionValue(): ModernWechatColdSession = session
        init {
            session = ModernWechatColdSession({
                valid() && (field(instance, "g")?.let { engine -> synchronized(lock) { created.containsKey(engine) } } != false)
            },
                cancelJobs = { cleanup { cancelJob(job) } },
                release = { committed ->
                    if (!onMain { release(this, committed) }) synchronized(lock) {
                        deferredReleases.add(this to committed)
                    }
                },
                prepared = { success ->
                    val currentSession = sessionValue()
                    if (!onMain { ready(currentSession, success) }) {
                        currentSession.cancel()
                        // False takes no host UI action. The adapter posts its
                        // terminal result through runtime.onMain itself.
                        ready(currentSession, false)
                    }
                })
        }
    }

    private inner class Spawn(val owner: Owned, val group: Any, val parent: Any,
        val source: Any, val holder: Long) {
        var child: Any? = null
        var entered = false
        fun current(): Boolean = owner.session.current() &&
            (method(group.javaClass, "getActiveEngines").invoke(group) as List<*>).firstOrNull() === parent &&
            field(parent, "flutterJNI") === source && field(source, "nativeShellHolderId") == holder
    }

    /** Symbol resolution and hooks are transactional; an incomplete install can
     * never make the cold branch available. Unrelated host calls pass through. */
    @Synchronized fun unavailableReason(): String? {
        drainDeferredReleases()
        if (attempted) return reason
        attempted = true
        return try {
            val deopt = XposedBridge::class.java.getDeclaredMethod("deoptimizeMethod", Member::class.java)
            val l1 = cls("ok0.l1")
            val a0 = method(cls("ok0.a0"), "a", String::class.java, String::class.java,
                Map::class.java, bool, String::class.java)
            val group = cls(groupName)
            val create = method(group, "createAndRunEngineAsync", cls("$groupName\$Options"), continuation)
            val enter = method(l1, "e", String::class.java, Map::class.java, continuation)
            val route = method(l1, "o", String::class.java, Map::class.java, bool, continuation)
            val q = method(cls("ok0.q"), "g", cls("ok0.m1"), bool, bool, bool, cls("b56.l"), continuation)
            val launch = method(cls("kotlinx.coroutines.l"), "d", cls("kotlinx.coroutines.y0"),
                contexts, cls("kotlinx.coroutines.a1"), cls("b56.p"), int, Any::class.java)
            val rootClass = cls("$groupName\$createAndRunEngineAsync\$2")
            // Resolve every required member before any hook is installed.
            val resumes = (2..5).map { n -> method(cls("$groupName\$createAndRunEngineAsync\$$n"),
                "invokeSuspend", Any::class.java) }
            val spawn = cls("$groupName\$createAndRunEngineAsync\$spawnEngine\$1").declaredMethods.single {
                it.name == "invoke" && it.parameterCount == 0 && it.returnType == cls("io.flutter.embedding.engine.FlutterEngine")
            }.apply { isAccessible = true }
            val createEngine = method(group, "createEngine", cls("android.content.Context"), bool, String::class.java)
            val cachePut = method(cls("io.flutter.embedding.engine.FlutterEngineCache"), "put",
                String::class.java, cls("io.flutter.embedding.engine.FlutterEngine"))
            val navigation = method(cls("io.flutter.embedding.engine.systemchannels.NavigationChannel"),
                "setInitialRoute", String::class.java)
            val executor = method(cls("io.flutter.embedding.engine.dart.DartExecutor"), "executeDartEntrypoint",
                cls("io.flutter.embedding.engine.dart.DartExecutor\$DartEntrypoint"), List::class.java)
            val forceExecutor = method(cls("io.flutter.embedding.engine.dart.DartExecutor"), "executeDartEntrypointForce",
                cls("io.flutter.embedding.engine.dart.DartExecutor\$DartEntrypoint"), List::class.java)
            val engineType = cls("io.flutter.embedding.engine.FlutterEngine")
            val jniType = cls("io.flutter.embedding.engine.FlutterJNI")
            val long = Long::class.javaPrimitiveType!!
            val engineSpawn = method(engineType, "spawn", cls("android.content.Context"),
                cls("io.flutter.embedding.engine.dart.DartExecutor\$DartEntrypoint"), String::class.java,
                List::class.java, cls("io.flutter.plugin.platform.PlatformViewsController"), bool, bool, bool, bool)
            val jniSpawns = listOf("spawn", "spawnNotInMainThread").map { name -> method(jniType, name,
                String::class.java, String::class.java, String::class.java, List::class.java, bool, bool, bool, long) }
            val nativeSpawn = jniType.getDeclaredMethod("nativeSpawn", long, String::class.java,
                String::class.java, String::class.java, List::class.java, bool, bool, bool, long).apply { isAccessible = true }
            method(group, "getActiveEngines")
            engineType.getDeclaredField("flutterJNI")
            jniType.getDeclaredField("nativeShellHolderId")
            method(jniType, "detachFromNativeAndReleaseResources")
            // Cancellation retains the original EngineExit acknowledgement /
            // 1 s timeout, but addresses the exact engine's channel directly.
            cls("ok0.k0").getDeclaredField("d")
            cls("ok0.k0").getDeclaredField("a")
            cls("io.flutter.plugin.common.BasicMessageChannel").getDeclaredField("messenger")
            method(cls("io.flutter.plugin.common.BasicMessageChannel"), "send", Any::class.java,
                cls("io.flutter.plugin.common.BasicMessageChannel\$Reply"))
            method(cls("android.os.Handler"), "postDelayed", Runnable::class.java, Long::class.javaPrimitiveType!!)
            method(cls("android.os.Handler"), "removeCallbacks", Runnable::class.java)
            method(cls("kotlinx.coroutines.r2"), "b", CancellationException::class.java)
            method(cls("kotlinx.coroutines.r2"), "k", cls("b56.l"))

            hook(a0, after = { p ->
                val owner = synchronized(lock) { params[p.args[2]] } ?: return@hook
                if (!p.hasThrowable() && p.result != null) synchronized(lock) {
                    routes[p.result] = owner
                    val pending = field(owner.instance, "r")
                    if (pending !== owner.oldPending) owner.pending = pending
                }
            })
            frame(enter, { p -> ownerOfContinuation(p.args[2]) })
            frame(q, { p -> ownerOfContinuation(p.args[5]) })
            frame(create, { p -> ownerOfContinuation(p.args[1]) }, before = { owner, p -> owner.group = p.thisObject })
            resumes.forEach { resume -> frame(resume, { p -> ownerOfContinuation(p.thisObject) }) }
            frame(spawn, { p -> synchronized(lock) { routes[field(p.thisObject, "\$initialRoute")] } },
                before = { owner, p ->
                    val scope = runCatching {
                        val sourceGroup = field(p.thisObject, "this\$0")!!
                        check(sourceGroup === owner.group)
                        val parent = (method(group, "getActiveEngines").invoke(sourceGroup) as List<*>).first()!!
                        val source = field(parent, "flutterJNI")!!
                        val holder = field(source, "nativeShellHolderId") as Long
                        check(holder != 0L)
                        Spawn(owner, sourceGroup, parent, source, holder)
                    }.getOrNull()
                    spawnScopes.get().add(scope)
                    p.setObjectExtra("hyperpods.cold.spawn", true)
                    if (scope == null) { owner.session.cancel(); p.throwable = cancelled() }
                }, after = { owner, p ->
                    try {
                        if (!p.hasThrowable() && synchronized(lock) { engines[p.result] !== owner }) {
                            owner.session.cancel(); p.throwable = cancelled()
                        }
                    } finally { if (p.getObjectExtra("hyperpods.cold.spawn") == true)
                        spawnScopes.get().removeAt(spawnScopes.get().lastIndex) }
                })
            hook(engineSpawn, before = { p ->
                // A plugin/constructor may synchronously spawn an independent
                // engine. Only the first call consumes this original lambda's
                // scope; nested calls mask it without adopting host resources.
                val scope = spawnScopes.get().lastOrNull()?.takeIf { candidate ->
                    stack.get().lastOrNull() === candidate.owner && spawnCalls.get().none { it === candidate }
                }
                spawnCalls.get().add(scope)
                p.setObjectExtra("hyperpods.cold.spawnCall", true)
                if (scope != null && (p.thisObject !== scope.parent || !scope.current())) {
                    scope.owner.session.cancel(); p.throwable = cancelled()
                }
            }, after = { p ->
                try {
                    val scope = spawnCalls.get().lastOrNull()
                    if (scope != null && !p.hasThrowable()) {
                        val engine = p.result
                        if (engine != null && scope.child != null && field(engine, "flutterJNI") === scope.child) {
                            synchronized(lock) { scope.owner.spawned[scope.child!!] = engine }
                            captureEngine(scope.owner, engine)
                        } else scope.owner.session.cancel()
                        if (!scope.owner.session.current()) p.throwable = cancelled()
                    }
                } finally { if (p.getObjectExtra("hyperpods.cold.spawnCall") == true)
                    spawnCalls.get().removeAt(spawnCalls.get().lastIndex) }
            })
            jniSpawns.forEach { wrapper -> hook(wrapper, before = { p ->
                val scope = spawnCalls.get().lastOrNull()?.takeIf { stack.get().lastOrNull() === it.owner }
                    ?: return@hook
                if (p.thisObject !== scope.source || !scope.current()) {
                    scope.owner.session.cancel(); p.throwable = cancelled()
                }
            }) }
            hook(nativeSpawn, before = { p ->
                val scope = spawnCalls.get().lastOrNull()?.takeIf { stack.get().lastOrNull() === it.owner }
                    ?: return@hook
                if (scope.entered || p.thisObject !== scope.source || p.args[0] != scope.holder || !scope.current()) {
                    scope.owner.session.cancel(); p.throwable = cancelled()
                } else { scope.entered = true; p.setObjectExtra("hyperpods.cold.nativeSpawn", scope) }
            }, after = { p ->
                val scope = p.getObjectExtra("hyperpods.cold.nativeSpawn") as? Spawn ?: return@hook
                if (!p.hasThrowable() && p.result != null && p.result !== scope.source) {
                    scope.child = p.result
                    synchronized(lock) { scope.owner.spawned[p.result] = null }
                } else { scope.owner.session.cancel(); p.throwable = cancelled() }
            })
            frame(createEngine, { p -> stack.get().lastOrNull()?.takeIf { it.group === p.thisObject } },
                after = { owner, p -> if (!p.hasThrowable()) captureEngine(owner, p.result) })
            hook(cachePut, after = { p ->
                if (!p.hasThrowable()) synchronized(lock) {
                    engines[p.args[1]]?.created?.set(p.args[1], p.args[0] as String)
                }
            })
            hook(launch, before = { p ->
                val block = p.args[3] ?: return@hook
                if (block.javaClass != rootClass) return@hook
                val owner = synchronized(lock) { routes[field(block, "\$initialRoute")] } ?: return@hook
                val root = owner.session.root()
                if (root == null) { p.throwable = cancelled(); return@hook }
                p.setObjectExtra("hyperpods.cold.root", Pair(owner, root))
                // Original mask3 defaults context/start. Retain DEFAULT start and
                // replace only context, so launch ordering is unchanged.
                val base = method(cls("kotlinx.coroutines.y0"), "getCoroutineContext").invoke(p.args[0])
                val supplied = p.args[1]
                val inherited = if ((p.args[4] as Int) and 1 == 0 && supplied != null) plus(base, supplied) else base
                p.args[1] = plus(plus(inherited, owner.job), owner.marker)
                p.args[4] = (p.args[4] as Int) and 1.inv()
            }, after = { p ->
                @Suppress("UNCHECKED_CAST")
                val pair = p.getObjectExtra("hyperpods.cold.root") as? Pair<Owned, ModernWechatColdSession.Root>
                    ?: return@hook
                if (p.hasThrowable() || p.result == null) pair.second.complete(false)
                else {
                    val child = p.result
                    try {
                        val listener = proxy(cls("b56.l")) { _, m, args ->
                            check(m.name == "invoke")
                            pair.second.complete(args?.firstOrNull() == null)
                            unit
                        }
                        method(cls("kotlinx.coroutines.r2"), "k", cls("b56.l")).invoke(child, listener)
                        if (!pair.first.session.current()) cancelJob(child)
                    } catch (_: Throwable) {
                        cleanup { cancelJob(child) }
                        pair.second.complete(false)
                    }
                }
            })
            listOf(navigation, executor, forceExecutor).forEach { sideEffect -> hook(sideEffect, before = { p ->
                val owner = synchronized(lock) { markers.values.firstOrNull { it.channels.containsKey(p.thisObject) } }
                if (owner != null && !owner.session.current()) p.throwable = cancelled()
            }) }
            // Deoptimize actual small callers as well as observed methods; no
            // generic coroutine method is deoptimized across unrelated use.
            (listOf(route, enter, q, create, a0, spawn, engineSpawn) + jniSpawns + resumes).forEach { deopt.invoke(null, it) }
            reason = null
            null
        } catch (_: Throwable) {
            hooks.asReversed().forEach { runCatching { it.unhook() } }
            hooks.clear()
            reason = "subcall_cold_symbols_or_hooks_mismatch"
            reason
        }
    }

    fun start(instance: Any, valid: () -> Boolean,
        ready: (ModernWechatColdSession, Boolean) -> Unit): ModernWechatSubcallUi.Route {
        check(unavailableReason() == null)
        val owner = Owned(instance, valid, ready)
        synchronized(lock) { params[owner.routeParams] = owner; markers[owner.marker] = owner }
        val completion = proxy(continuation) { _, m, args ->
            when (m.name) {
                "getContext" -> owner.context
                "resumeWith" -> {
                    val success = runCatching { method(cls("kotlin.ResultKt"), "throwOnFailure", Any::class.java)
                        .invoke(null, args!![0]) }.isSuccess
                    owner.session.outerCompleted(success)
                    null
                }
                else -> error("unsupported host continuation method")
            }
        }
        val frame = owner.session.enter()
        if (frame == null) { owner.session.outerCompleted(false); return owner.session }
        try {
            val result = method(instance.javaClass, "o", String::class.java, Map::class.java, bool, continuation)
                .invoke(instance, "full_screen", owner.routeParams, false, completion)
            if (result !== static("s46.a", "d")) owner.session.outerCompleted(true)
        } catch (_: Throwable) { owner.session.outerCompleted(false) }
        finally { frame.close() }
        return owner.session
    }

    private fun ownerOfContinuation(value: Any?): Owned? {
        if (value == null || !continuation.isInstance(value)) return null
        val context = method(continuation, "getContext").invoke(value)
        val marker = method(contexts, "get", cls("r46.j")).invoke(context, markerKey)
        return synchronized(lock) { markers[marker] }
    }

    private fun captureEngine(owner: Owned, engine: Any?) {
        if (engine == null) return
        synchronized(lock) {
            if (engines[engine] != null) return
            engines[engine] = owner
            owner.created[engine] = null
            owner.channels[method(engine.javaClass, "getNavigationChannel").invoke(engine)] = engine
            owner.channels[method(engine.javaClass, "getDartExecutor").invoke(engine)] = engine
        }
    }

    /** Runs on main only after owned callbacks and frames have all settled.
     * Compare exact objects at every shared registry; never call l1.g after
     * cancelling r (its unguarded join would skip destruction). */
    private fun release(owner: Owned, committed: Boolean) {
        try { if (!committed) {
            val ownedPending = owner.pending
            if (ownedPending != null) {
                cleanup { if (field(owner.instance, "r") === ownedPending) set(owner.instance, "r", owner.oldPending) }
                cleanup { cancelJob(ownedPending) }
            }
            owner.created.forEach { (engine, key) ->
                cleanup { if (field(owner.instance, "g") === engine) {
                    set(owner.instance, "g", null)
                    set(owner.instance, "f", "")
                    set(owner.instance, "i", false)
                    method(owner.manager.javaClass, "f", Any::class.java).invoke(owner.manager, owner.instance)
                } }
                cleanup { if (field(owner.manager, "e") === engine) set(owner.manager, "e", null) }
                if (key != null) {
                    cleanup {
                        val cache = method(cls("io.flutter.embedding.engine.FlutterEngineCache"), "getInstance").invoke(null)
                        if (method(cache.javaClass, "get", String::class.java).invoke(cache, key) === engine)
                        method(cache.javaClass, "remove", String::class.java).invoke(cache, key)
                    }
                    cleanup {
                        @Suppress("UNCHECKED_CAST")
                        val registry = static("ok0.v0", "b") as MutableMap<String, Any>
                        if (registry[key] === owner.instance) registry.remove(key)
                    }
                }
                exitThenDestroy(engine, key)
            }
            owner.spawned.forEach { (jni, engine) -> if (engine == null) cleanup {
                // detach asserts main thread and clears the holder before scheduling
                // destruction. A constructor may already have detached the child.
                if (field(jni, "nativeShellHolderId") != null)
                    method(jni.javaClass, "detachFromNativeAndReleaseResources").invoke(jni)
            } }
        } } finally {
            synchronized(lock) {
                params.entries.removeAll { it.value === owner }
                routes.entries.removeAll { it.value === owner }
                markers.entries.removeAll { it.value === owner }
                engines.entries.removeAll { it.value === owner }
            }
            // The detached root and all observed frames have settled. This is
            // our independent supervisor, never the shared host scope's Job.
            cleanup { cancelJob(owner.job) }
        }
    }

    private fun exitThenDestroy(engine: Any, key: String?) {
        val finished = AtomicBoolean(false)
        var registry: MutableMap<String, Any>? = null
        var channel: Any? = null
        var handler: Any? = null
        var timeout: Runnable? = null
        fun finish() {
            if (!finished.compareAndSet(false, true)) return
            cleanup { handler?.let { method(it.javaClass, "removeCallbacks", Runnable::class.java).invoke(it, timeout) } }
            cleanup { method(engine.javaClass, "destroy").invoke(engine) }
            cleanup { if (key != null && channel != null && registry?.get(key) === channel) registry?.remove(key) }
        }
        try {
            @Suppress("UNCHECKED_CAST")
            val channels = static("ok0.k0", "d") as MutableMap<String, Any>
            registry = channels
            channel = key?.let { channels[it] }?.takeIf {
                field(field(it, "a")!!, "messenger") === method(engine.javaClass, "getDartExecutor").invoke(engine)
            }
            if (channel == null) { finish(); return }
            val looper = cls("android.os.Looper")
            val mainHandler = cls("android.os.Handler").getConstructor(looper)
                .newInstance(method(looper, "getMainLooper").invoke(null))
            handler = mainHandler
            timeout = Runnable { finish() }
            check(method(mainHandler.javaClass, "postDelayed", Runnable::class.java, Long::class.javaPrimitiveType!!)
                .invoke(handler, timeout, 1_000L) == true)
            val reply = proxy(cls("io.flutter.plugin.common.BasicMessageChannel\$Reply")) { _, m, args ->
                check(m.name == "reply")
                if (args?.firstOrNull() == "HybridNavPageState.EngineExit") onMain { finish() }
                null
            }
            method(cls("io.flutter.plugin.common.BasicMessageChannel"), "send", Any::class.java,
                cls("io.flutter.plugin.common.BasicMessageChannel\$Reply"))
                .invoke(field(channel, "a"), "HybridNavPageState.EngineExit", reply)
        } catch (_: Throwable) {
            reason = "subcall_cold_cleanup_failed"
            finish()
        }
    }

    private inline fun cleanup(block: () -> Unit) {
        try { block() } catch (_: Throwable) { reason = "subcall_cold_cleanup_failed" }
    }

    private fun frame(member: Method, owner: (XC_MethodHook.MethodHookParam) -> Owned?,
        before: (Owned, XC_MethodHook.MethodHookParam) -> Unit = { _, _ -> },
        after: (Owned, XC_MethodHook.MethodHookParam) -> Unit = { _, _ -> }) {
        hook(member, before = { p ->
            val bound = owner(p)
            stack.get().add(bound) // Null masks an unrelated nested coroutine.
            p.setObjectExtra("hyperpods.cold.stack", true)
            if (bound != null) {
                val entered = bound.session.enter()
                if (entered == null) p.throwable = cancelled()
                else { p.setObjectExtra("hyperpods.cold.frame", Pair(bound, entered)); before(bound, p) }
            }
        }, after = { p ->
            @Suppress("UNCHECKED_CAST")
            val pair = p.getObjectExtra("hyperpods.cold.frame") as? Pair<Owned, ModernWechatColdSession.Frame>
            try { if (pair != null) after(pair.first, p) }
            finally {
                if (p.getObjectExtra("hyperpods.cold.stack") == true) stack.get().removeAt(stack.get().lastIndex)
                pair?.second?.close()
            }
        })
    }

    private fun hook(member: Method, before: (XC_MethodHook.MethodHookParam) -> Unit = {},
        after: (XC_MethodHook.MethodHookParam) -> Unit = {}) {
        hooks += XposedBridge.hookMethod(member, object : XC_MethodHook(PRIORITY_HIGHEST) {
            override fun beforeHookedMethod(param: MethodHookParam) = before(param)
            override fun afterHookedMethod(param: MethodHookParam) = after(param)
        })
    }
    private fun plus(left: Any, right: Any): Any = method(contexts, "plus", contexts).invoke(left, right)
    private fun cancelJob(job: Any) { method(cls("kotlinx.coroutines.r2"), "b", CancellationException::class.java)
        .invoke(job, cancelled()) }
    private fun cancelled() = CancellationException("HyperPods subcall retired")
    private fun static(type: String, name: String): Any? = cls(type).getDeclaredField(name).apply { isAccessible = true }.get(null)
    private fun drainDeferredReleases() {
        if (synchronized(lock) { deferredReleases.isEmpty() }) return
        val looper = cls("android.os.Looper")
        if (method(looper, "myLooper").invoke(null) !== method(looper, "getMainLooper").invoke(null)) return
        val pending = synchronized(lock) { deferredReleases.toList().also { deferredReleases.clear() } }
        pending.forEach { (owner, committed) -> release(owner, committed) }
    }
    private fun onMain(block: () -> Unit): Boolean {
        val dispatch = try {
            val looper = cls("android.os.Looper")
            val main = method(looper, "getMainLooper").invoke(null)
            Triple(looper, main, method(looper, "myLooper").invoke(null) === main)
        } catch (_: Throwable) {
            reason = "subcall_cold_main_unavailable"
            return false
        }
        if (dispatch.third) {
            // A callback failure is not a dispatch failure: never invoke the
            // same ready callback again with false after it already ran true.
            drainDeferredReleases()
            block()
            return true
        }
        val invoked = AtomicBoolean(false)
        return try {
            val (looper, main) = dispatch
            val handler = cls("android.os.Handler").getConstructor(looper).newInstance(main)
            val posted = method(handler.javaClass, "post", Runnable::class.java)
                .invoke(handler, Runnable { invoked.set(true); drainDeferredReleases(); block() }) == true
            if (!posted) reason = "subcall_cold_main_unavailable"
            posted
        } catch (failure: Throwable) {
            if (invoked.get()) throw failure
            reason = "subcall_cold_main_unavailable"
            false
        }
    }
    private fun proxy(type: Class<*>, body: (Any, Method, Array<out Any?>?) -> Any?): Any =
        Proxy.newProxyInstance(loader, arrayOf(type)) { self, m, args ->
            if (m.declaringClass == Any::class.java) when (m.name) {
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "HyperPodsColdRoute"
                else -> null
            } else body(self, m, args)
        }
    private fun method(type: Class<*>, name: String, vararg args: Class<*>) = type.getMethod(name, *args).apply { isAccessible = true }
    private fun field(value: Any, name: String): Any? = value.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(value)
    private fun set(value: Any, name: String, content: Any?) = value.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(value, content)
}
