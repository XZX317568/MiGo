package me.hyperpods.bridge.head.comms

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.view.ViewTreeObserver
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.head.HeadReplyAuthorization
import java.util.Collections
import java.util.IdentityHashMap
import java.util.LinkedList
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/** WeChat 8.0.77 ordinary Flutter route; modern VoIPMP is a separate capability. */
internal class NativeWechatOrdinaryCallAdapter(
    private val runtime: NativeCommsRuntime,
    private val account: NativeWechatAccount
) {
    private val loader = runtime.loader
    private val plugins = Collections.synchronizedMap(IdentityHashMap<Any, Owner>())
    private val epochs = Collections.synchronizedMap(WeakHashMap<Any, AtomicLong>())
    private val resumed = Collections.synchronizedMap(WeakHashMap<Activity, Boolean>())
    private val scenes = Collections.synchronizedMap(IdentityHashMap<Any, CallTarget>())
    private val waiting = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<CallTarget, Boolean>()))
    private val scope = ThreadLocal<CallTarget?>()
    private val hooks = mutableListOf<XC_MethodHook.Unhook>()
    @Volatile private var ready = false

    private class Owner(val plugin: Any, val binding: Any, val messenger: Any, val queue: Any) {
        val activityEpoch = AtomicLong()
        @Volatile var activity: Activity? = null
        @Volatile var target: NativeCommsRuntime.Target? = null
        var viewObserver: ViewTreeObserver? = null
        var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
    }

    fun install() {
        try {
            hook("c53.t", "onAttachedToEngine", "io.flutter.embedding.engine.plugins.FlutterPlugin\$FlutterPluginBinding",
                after { p ->
                    val binding = p.args[0]
                    val messenger = call(binding, "getBinaryMessenger") ?: return@after
                    val dart = when (messenger.javaClass.name) {
                        "io.flutter.embedding.engine.dart.DartExecutor\$DefaultBinaryMessenger" -> field(messenger, "messenger")
                        "io.flutter.embedding.engine.dart.DartMessenger" -> messenger
                        else -> null
                    } ?: return@after
                    val queue = field(dart, "platformTaskQueue") ?: return@after
                    if (queue.javaClass.name != "io.flutter.embedding.engine.dart.PlatformTaskQueue") return@after
                    plugins.remove(p.thisObject)?.let(::clearActivity)
                    plugins[p.thisObject] = Owner(p.thisObject, binding, messenger, queue)
                })
            val attach = after { p ->
                val owner = plugins[p.thisObject] ?: return@after
                clearActivity(owner)
                owner.activity = field(owner.plugin, "f") as? Activity
                owner.activity?.window?.decorView?.viewTreeObserver?.let { observer ->
                    val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                        if (focused) offer(owner) else retire(owner)
                    }
                    owner.viewObserver = observer; owner.focusListener = listener
                    observer.addOnWindowFocusChangeListener(listener)
                }
                offer(owner)
            }
            hook("c53.t", "onAttachedToActivity", "io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding", attach)
            hook("c53.t", "onReattachedToActivityForConfigChanges", "io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding", attach)
            hook("c53.t", "onRendered", after { p -> plugins[p.thisObject]?.let(::offer) })
            val detach = before { p -> plugins[p.thisObject]?.let(::clearActivity) }
            hook("c53.t", "onDetachedFromActivity", detach)
            hook("c53.t", "onDetachedFromActivityForConfigChanges", detach)
            hook("c53.t", "onDetachedFromEngine", "io.flutter.embedding.engine.plugins.FlutterPlugin\$FlutterPluginBinding",
                before { p -> plugins.remove(p.thisObject)?.let(::clearActivity) })

            // Publish boundaries distinguish repeated room IDs and reused Java objects.
            val publish = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) { observe {
                    epoch(param.thisObject).incrementAndGet()
                    targets().filter { it.dispatcher === param.thisObject }.forEach { it.invalidate() }
                } }
                override fun afterHookedMethod(param: MethodHookParam) { observe {
                    runtime.onMain { owners().forEach(::offer) }
                } }
            }
            hook("com.tencent.mm.plugin.voip.model.d3", "p", "y85.o87", publish)
            hook("com.tencent.mm.plugin.voip.model.d3", "a", String::class.java,
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, publish)

            hook("d53.m", "F0", Int::class.javaPrimitiveType!!, after { p ->
                // Only the synchronous original reject stack can supply its local termination.
                scope.get()?.let { target ->
                    if (target.manager === p.thisObject && p.args[0] == 4099) target.localTermination()
                }
                runtime.onMain { targets().forEach { it.stateChanged() }; runtime.prune(); owners().forEach(::offer) }
            })
            listOf("q0", "n0").forEach { method -> hook("d53.m", method,
                after { runtime.onMain { targets().forEach { it.stateChanged() }; runtime.prune() } }) }
            hook("d53.m", "K", Boolean::class.javaPrimitiveType!!,
                after { runtime.onMain { targets().forEach { it.stateChanged() }; runtime.prune() } })

            hooks += XposedHelpers.findAndHookConstructor(XposedHelpers.findClass("ou4.g", loader),
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                ByteArray::class.java, ByteArray::class.java, Long::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!, LinkedList::class.java,
                after { p -> scope.get()?.captureScene(p.thisObject) })
            hook("ou4.e0", "onGYNetEnd", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!, String::class.java, "com.tencent.mm.network.v0", ByteArray::class.java,
                before { p ->
                    val target = scenes[p.thisObject] ?: return@before
                    // Snapshot before original callbacks mutate state; never replace or suppress them.
                    val response = call(p.thisObject, "K")
                    val result = if (response == null) null else Response(
                        int(response, "f"), long(response, "g"),
                        call(response, "getBaseResponse")?.let { int(it, "d") },
                        p.args[1] as Int, p.args[2] as Int)
                    runtime.main.post { target.sceneResult(p.thisObject, result) }
                })
            val application = runtime.context.applicationContext as Application
            application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) { resumed[activity] = true; owners().filter { it.activity === activity }.forEach(::offer) }
                override fun onActivityPaused(activity: Activity) { resumed[activity] = false; owners().filter { it.activity === activity }.forEach(::retire) }
                override fun onActivityDestroyed(activity: Activity) { resumed.remove(activity); owners().filter { it.activity === activity }.forEach(::clearActivity) }
                override fun onActivityCreated(a: Activity, state: Bundle?) = Unit
                override fun onActivityStarted(a: Activity) = Unit
                override fun onActivityStopped(a: Activity) = Unit
                override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
            })
            runtime.configured += { owners().forEach { retire(it); offer(it) } }
            ready = true
        } catch (failure: Throwable) {
            ready = false
            hooks.forEach { runCatching { it.unhook() } }; hooks.clear()
            throw failure
        }
    }

    private fun hook(type: String, method: String, vararg arguments: Any) {
        hooks += XposedHelpers.findAndHookMethod(type, loader, method, *arguments)
    }
    private fun before(action: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) { observe { action(param) } }
    }
    private fun after(action: (XC_MethodHook.MethodHookParam) -> Unit) = object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) { if (!param.hasThrowable()) observe { action(param) } }
    }
    private inline fun observe(block: () -> Unit) { runCatching(block) }
    private fun owners() = synchronized(plugins) { plugins.values.toList() }
    private fun targets() = synchronized(waiting) { waiting.toList() }
    private fun epoch(dispatcher: Any) = synchronized(epochs) { epochs.getOrPut(dispatcher) { AtomicLong() } }
    private fun retire(owner: Owner) {
        owner.activityEpoch.incrementAndGet()
        val target = owner.target as? CallTarget
        owner.target = null
        // After commit, page closure is the application's own normal completion path.
        if (target != null && !target.committed) target.invalidate()
    }
    private fun clearActivity(owner: Owner) {
        retire(owner)
        owner.focusListener?.let { listener ->
            owner.viewObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(listener)
        }
        owner.viewObserver = null; owner.focusListener = null; owner.activity = null
    }
    private fun service() = XposedHelpers.callStaticMethod(XposedHelpers.findClass("iu4.v", loader), "Vi")
    private fun field(receiver: Any, name: String): Any? = XposedHelpers.getObjectField(receiver, name)
    private fun call(receiver: Any, name: String, vararg args: Any?): Any? = XposedHelpers.callMethod(receiver, name, *args)
    private fun int(receiver: Any, name: String) = XposedHelpers.getIntField(receiver, name)
    private fun long(receiver: Any, name: String) = XposedHelpers.getLongField(receiver, name)
    private fun bool(receiver: Any, name: String) = XposedHelpers.getBooleanField(receiver, name)

    private fun offer(owner: Owner) {
        if (!ready || !runtime.callsEnabled || Looper.myLooper() != Looper.getMainLooper()) return
        observe {
            val old = owner.target as? CallTarget
            if (old != null && old.sameGeneration()) return
            old?.invalidate(); owner.target = null
            val appAccount = account.current() ?: return@observe
            val activity = owner.activity ?: return@observe
            val controller = field(activity, "d") ?: return@observe
            val engine = call(controller, "getFlutterEngine") ?: return@observe
            val manager = field(owner.plugin, "m") ?: return@observe
            val service = service() ?: return@observe
            val dispatcher = field(service, "a") ?: return@observe
            val session = field(dispatcher, "a") ?: return@observe
            val protocol = field(session, "x") ?: return@observe
            val generation = epoch(dispatcher).get()
            // A process loaded midway through an old call has not observed its incoming boundary.
            if (generation == 0L) return@observe
            val target = CallTarget(owner, owner.activityEpoch.get(), activity, controller, engine,
                service, dispatcher, session, protocol, manager, appAccount, generation,
                field(manager, "p") as? String ?: return@observe, int(protocol, "q"), long(protocol, "s"),
                int(protocol, "J"), bool(manager, "s"))
            if (target.valid()) { owner.target = target; runtime.offer(target) }
        }
    }

    private data class Response(val room: Int, val key: Long, val ret: Int?, val errorType: Int, val errorCode: Int)

    private inner class CallTarget(
        val owner: Owner, val activityGeneration: Long, val activity: Activity, val controller: Any,
        val engine: Any, val service: Any, val dispatcher: Any, val session: Any,
        val protocol: Any, val manager: Any, val appAccount: NativeWechatAccount.Snapshot,
        val generation: Long, val peer: String, val room: Int, val roomKey: Long, val type: Int, val video: Boolean
    ) : NativeCommsRuntime.Target(HeadCommsProtocol.CALL) {
        @Volatile var committed = false
            private set
        private var action = 0
        private var result: ((Int) -> Unit)? = null
        private var exactScene: Any? = null
        private var sceneSuccess = false
        private var localEnded = false
        private var nativeReturned = false
        private var nativeAccepted = false
        private var connected = false
        private val timeout = Runnable { finish(if (sceneSuccess) HeadCommsProtocol.SUBMITTED else HeadCommsProtocol.UNKNOWN) }

        fun sameGeneration() = account.matches(appAccount) && epoch(dispatcher).get() == generation
        private fun sameRoom(): Boolean = sameGeneration() && service() === service &&
            field(service, "b") === manager && field(service, "a") === dispatcher &&
            field(dispatcher, "a") === session && field(session, "x") === protocol && field(session, "z") === manager &&
            field(manager, "p") == peer && !bool(manager, "r") && bool(manager, "s") == video &&
            int(protocol, "q") == room && long(protocol, "s") == roomKey && field(protocol, "i") == peer && int(protocol, "J") == type
        private fun state() = call(manager, "c0") as? Int
        private fun pageReady(): Boolean {
            if (plugins[owner.plugin] !== owner || owner.activityEpoch.get() != activityGeneration || owner.activity !== activity ||
                activity.javaClass.name != "com.tencent.mm.plugin.voip.ui.VideoActivity" || controller.javaClass.name != "y43.c" ||
                field(activity, "d") !== controller || call(controller, "getFlutterEngine") !== engine ||
                field(owner.plugin, "f") !== activity || field(owner.plugin, "m") !== manager || field(manager, "R1") !== activity ||
                activity.isDestroyed || activity.isFinishing || resumed[activity] != true) return false
            val executor = call(engine, "getDartExecutor") ?: return false
            if (call(executor, "getBinaryMessenger") !== owner.messenger) return false
            val decor = activity.window?.decorView ?: return false
            return decor.isAttachedToWindow && decor.isShown && decor.hasWindowFocus() &&
                runtime.context.getSystemService(PowerManager::class.java)?.isInteractive == true
        }
        override fun valid(): Boolean = runCatching {
            ready && runtime.callsEnabled && if (committed) result != null && sameGeneration()
            else peer.isNotBlank() && room > 0 && roomKey != 0L && sameRoom() && pageReady() &&
                int(session, "a") == 3 && state() == if (video) 256 else 257
        }.getOrDefault(false)
        private fun authorized(): Boolean {
            if (action == HeadCommsProtocol.ACCEPT &&
                (runtime.context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
                    video && runtime.context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)) return false
            // Explicit action only; this query is not used by availability/readiness polling.
            return HeadSystemAppLock.authorizeAction(runtime.context.packageName) == HeadReplyAuthorization.ALLOWED
        }
        override fun perform(action: Int, text: String?, result: (Int) -> Unit) {
            if (this.result != null || action !in listOf(HeadCommsProtocol.ACCEPT, HeadCommsProtocol.REJECT) || !valid()) {
                result(HeadCommsProtocol.FAILED); return
            }
            this.action = action; this.result = result; waiting.add(this)
            val task = Runnable {
                try {
                    // Exact original async PlatformTaskQueue: never inline, even on main.
                    if (Looper.myLooper() != Looper.getMainLooper() || !runtime.owns(this) || !valid() || !authorized() || !valid()) {
                        finish(HeadCommsProtocol.FAILED); return@Runnable
                    }
                    val params = if (action == HeadCommsProtocol.ACCEPT) XposedHelpers.newInstance(
                        XposedHelpers.findClass("com.tencent.pigeon.flutter_voip.AcceptParams", loader), false) else null
                    if (!valid() || !runtime.tryCommit(this)) { finish(HeadCommsProtocol.FAILED); return@Runnable }
                    committed = true
                    val previous = scope.get()
                    scope.set(this)
                    try { nativeAccepted = if (params == null) call(owner.plugin, "reject") == true else call(owner.plugin, "accept", params) == true }
                    finally { scope.set(previous); nativeReturned = true }
                    if (!nativeAccepted && exactScene == null) finish(HeadCommsProtocol.FAILED)
                    else { stateChanged(); runtime.main.postDelayed(timeout, 6_000L) }
                } catch (_: Throwable) { finish(if (committed) HeadCommsProtocol.UNKNOWN else HeadCommsProtocol.FAILED) }
            }
            try { call(owner.queue, "dispatch", task) }
            catch (_: Throwable) { finish(HeadCommsProtocol.UNKNOWN) }
        }
        fun captureScene(scene: Any) {
            if (!committed || result == null || exactScene != null) return
            val request = field(field(field(scene, "d") ?: return, "a") ?: return, "a") ?: return
            if (int(request, "e") != room || long(request, "i") != roomKey ||
                int(request, "f") != if (action == HeadCommsProtocol.ACCEPT) 1 else 2) return
            exactScene = scene; scenes[scene] = this
        }
        fun localTermination() {
            if (committed && action == HeadCommsProtocol.REJECT && sameGeneration() && state() == 262) localEnded = true
        }
        fun sceneResult(scene: Any, response: Response?) {
            if (result == null || scene !== exactScene) return
            if (!sameGeneration() || response == null || response.room != room || response.key != roomKey) {
                finish(HeadCommsProtocol.UNKNOWN); return
            }
            if (response.errorType != 0 || response.errorCode != 0 || response.ret != 0) {
                finish(if (response.errorType == 0 && response.errorCode == 0 && response.ret == null)
                    HeadCommsProtocol.UNKNOWN else HeadCommsProtocol.FAILED); return
            }
            sceneSuccess = true
            stateChanged()
        }
        fun stateChanged() {
            if (result == null || !committed || !nativeReturned) return
            if (!sameGeneration()) { finish(HeadCommsProtocol.UNKNOWN); return }
            if (action == HeadCommsProtocol.ACCEPT) {
                if (runCatching { sameRoom() && state() in listOf(260, 261) }.getOrDefault(false)) connected = true
                if (sceneSuccess && connected) finish(HeadCommsProtocol.CONFIRMED)
                else if (runCatching { sameRoom() && state() == 262 }.getOrDefault(false)) finish(HeadCommsProtocol.FAILED)
            } else if (sceneSuccess && localEnded) finish(HeadCommsProtocol.CONFIRMED)
        }
        fun invalidate() { gate.invalidate(); runtime.onMain { finish(HeadCommsProtocol.UNKNOWN); runtime.remove(id) } }
        override fun cancelled() { finish(HeadCommsProtocol.UNKNOWN) }
        private fun finish(outcome: Int) {
            val callback = result ?: return
            result = null
            runtime.main.removeCallbacks(timeout)
            exactScene?.let { if (scenes[it] === this) scenes.remove(it) }; exactScene = null
            waiting.remove(this)
            callback(outcome)
        }
    }
}
