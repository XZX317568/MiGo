package me.hyperpods.bridge.head.comms

import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

/** Exact Java invitation captured at FBV, never looked up from a gesture. */
internal class ModernWechatSubcallOrigin private constructor(
    val core: Any,
    val invitation: Any,
    val controller: Any,
    val banner: Any,
    val context: Any,
    val launcher: Any,
    val accountGeneration: Long,
    val accountUsername: String,
    private val memberId: Int,
    private val roomType: Int,
    private val roomId: Long,
    private val roomKey: Long,
    private val callerUsername: String
) {
    fun current(): Boolean = runCatching {
        read(core, "L") === invitation && read(core, "n") === controller &&
            read(controller, "c") === banner &&
            read(invitation, "a") == memberId &&
            read(read(invitation, "b")!!, "d") == roomType &&
            read(invitation, "c") == roomId && read(invitation, "d") == roomKey &&
            read(invitation, "e") == callerUsername &&
            call(launcher, "k") === core
    }.getOrDefault(false)

    override fun toString(): String = "ModernWechatSubcallOrigin"

    companion object {
        /** Called only from the pinned FBV hook after the exact g object is stored
         * in capturedCore.L. Incoming native provenance supplies the handle/tuple;
         * callers must not obtain capturedCore from a later global-current lookup. */
        fun capture(
            loader: ClassLoader, capturedCore: Any, capturedInvitation: Any,
            memberId: Int, roomType: Int, roomId: Long, roomKey: Long,
            callerUsername: String, accountGeneration: Long, accountUsername: String
        ): ModernWechatSubcallOrigin? = runCatching {
            if (capturedCore.javaClass != loader.loadClass("vs5.w0") ||
                capturedInvitation.javaClass != loader.loadClass("vs5.g") ||
                accountUsername.isEmpty() || callerUsername.isEmpty()) return@runCatching null
            val controller = read(capturedCore, "n") ?: return@runCatching null
            val banner = read(controller, "c") ?: return@runCatching null
            val context = loader.loadClass("com.tencent.mm.sdk.platformtools.x2").getField("a").get(null)
                ?: return@runCatching null
            val launcher = loader.loadClass("vs5.c3").getField("d").get(null)
                ?: return@runCatching null
            ModernWechatSubcallOrigin(capturedCore, capturedInvitation, controller, banner,
                context, launcher, accountGeneration, accountUsername, memberId, roomType,
                roomId, roomKey, callerUsername).takeIf { it.current() }
        }.getOrNull()
    }
}

internal interface ModernWechatSubcallUi {
    fun interface Confirmation { fun dismiss() }
    fun interface Route { fun cancel() }
    /** A stable machine reason; contains neither identities nor message content. */
    fun unavailableReason(origin: ModernWechatSubcallOrigin): String?
    fun showConfirmation(origin: ModernWechatSubcallOrigin, valid: () -> Boolean,
        accepted: () -> Unit, cancelled: () -> Unit): Confirmation?
    /** Main-thread only. Completion may be inline. Cancellation owns every
     * retained continuation and never dispatches native acceptance itself. */
    fun runAcceptedRoute(origin: ModernWechatSubcallOrigin, valid: () -> Boolean,
        prepareTraffic: () -> Boolean, completed: (Boolean) -> Unit): Route
}

internal object UnavailableModernWechatSubcallUi : ModernWechatSubcallUi {
    override fun unavailableReason(origin: ModernWechatSubcallOrigin) = "subcall_ui_not_installed"
    override fun showConfirmation(origin: ModernWechatSubcallOrigin, valid: () -> Boolean,
        accepted: () -> Unit, cancelled: () -> Unit): ModernWechatSubcallUi.Confirmation? = null
    override fun runAcceptedRoute(origin: ModernWechatSubcallOrigin, valid: () -> Boolean,
        prepareTraffic: () -> Boolean, completed: (Boolean) -> Unit): ModernWechatSubcallUi.Route {
        completed(false)
        return ModernWechatSubcallUi.Route {}
    }
}

/** Pinned WeChat 8.0.77/3160 candidate. Uses its actual u1/j0/w1 dialog.
 * The native accept remains x0.d(true,true). Cold creation carries a distinct
 * host coroutine context and retains ownership through the page continuation. */
internal class ReflectiveModernWechatSubcallUi(private val loader: ClassLoader) : ModernWechatSubcallUi {
    private fun cls(name: String): Class<*> = loader.loadClass(name)
    private val bool = Boolean::class.javaPrimitiveType!!
    private val int = Int::class.javaPrimitiveType!!
    private val cold by lazy { ModernWechatColdRoute(loader) }
    private val transitions by lazy { ModernWechatTransitions(loader) }

    // Preserve w0.k(false)'s disabled no-op; enabled uses target-bound admission.
    private fun trafficSavingDisabled(): Boolean {
        val config = cls("com.tencent.mm.repairer.config.ilink_voip.RepairerConfigVoIPTrafficSavingEnable")
            .getConstructor().newInstance()
        val settings = readStatic("rq5.n1", "a") ?: return false
        return method(settings.javaClass, "h", cls("x95.e")).invoke(settings, config) == -1
    }

    override fun unavailableReason(origin: ModernWechatSubcallOrigin): String? = runCatching {
        when {
            !origin.current() -> "subcall_origin_stale"
            read(origin.controller, "b") != null -> "subcall_confirmation_already_open"
            transitions.unavailableReason(origin) != null -> transitions.unavailableReason(origin)
            else -> {
                val instance = read(call(origin.launcher, "i")!!, "b")
                when {
                    instance == null -> null // x1 skips both l1 calls when d1.b is absent.
                    read(instance, "i") != true -> "subcall_flutter_inactive"
                    read(instance, "g") == null -> cold.unavailableReason()
                    else -> null
                }
            }
        }
    }.getOrElse { "subcall_symbols_mismatch" }

    override fun showConfirmation(origin: ModernWechatSubcallOrigin, valid: () -> Boolean,
        accepted: () -> Unit, cancelled: () -> Unit): ModernWechatSubcallUi.Confirmation? {
        if (!valid() || unavailableReason(origin) != null) return null
        var ownedDialog: Any? = null
        val closed = AtomicBoolean(false)
        val chosen = AtomicBoolean(false)
        val ownerField = origin.controller.javaClass.getField("b")
        fun dismissOwned() {
            closed.set(true)
            val dialog = ownedDialog ?: return
            runCatching { call(dialog, "dismiss") }
            // A new original dialog may have replaced ours. Never clear its ownership.
            runCatching { if (ownerField.get(origin.controller) === dialog) ownerField.set(origin.controller, null) }
        }
        return try {
            val dialogType = cls("com.tencent.mm.ui.widget.dialog.u1")
            val listenerType = cls("com.tencent.mm.ui.widget.dialog.w1")
            val contextType = cls("android.content.Context")
            val builder = dialogType.getConstructor(contextType).newInstance(origin.context)
            val resources = cls("sa5.a")
            fun label(id: Int) = method(resources, "r", contextType, int).invoke(null, origin.context, id)
            fun listener(positive: Boolean): Any = Proxy.newProxyInstance(loader, arrayOf(listenerType)) { proxy, m, args ->
                when {
                    m.name == "a" && m.parameterTypes.contentEquals(arrayOf(bool, String::class.java)) -> {
                        if (!closed.get() && chosen.compareAndSet(false, true)) {
                            if (valid()) { if (positive) accepted() else cancelled() }
                            else cancelled()
                        }
                        null
                    }
                    m.declaringClass == Any::class.java -> objectMethod(proxy, m, args)
                    else -> throw UnsupportedOperationException("Unsupported confirmation callback")
                }
            }
            method(dialogType, "t", CharSequence::class.java).invoke(builder, label(0x7f105cf8))
            method(dialogType, "j", String::class.java).invoke(builder, label(0x7f1003e3))
            method(dialogType, "i", listenerType).invoke(builder, listener(false))
            method(dialogType, "m", int).invoke(builder, 0x7f105cf7)
            val color = method(resources, "d", contextType, int).invoke(null, origin.context, 0x7f0607b5)
            method(dialogType, "k", int).invoke(builder, color)
            method(dialogType, "l", listenerType).invoke(builder, listener(true))
            if (!valid() || ownerField.get(origin.controller) != null) return null
            // u1.r preserves original overlay type, flags, non-cancelable policy and show().
            ownedDialog = method(dialogType, "r").invoke(builder) ?: return null
            if (!valid() || ownerField.get(origin.controller) != null) {
                dismissOwned()
                return null
            }
            ownerField.set(origin.controller, ownedDialog)
            ModernWechatSubcallUi.Confirmation { dismissOwned() }
        } catch (_: Throwable) {
            dismissOwned()
            null
        }
    }

    override fun runAcceptedRoute(origin: ModernWechatSubcallOrigin, valid: () -> Boolean,
        prepareTraffic: () -> Boolean, completed: (Boolean) -> Unit): ModernWechatSubcallUi.Route {
        return try {
            if (!valid() || unavailableReason(origin) != null) {
                completed(false)
                return ModernWechatSubcallUi.Route {}
            }
            val instance = read(call(origin.launcher, "i")!!, "b")
            fun originValid() = valid() && origin.current() && read(origin.controller, "b") == null &&
                read(call(origin.launcher, "i")!!, "b") === instance &&
                (instance == null || read(instance, "i") == true)
            val transition = transitions.capture(origin, ::originValid)
            if (!transition.dismiss()) {
                completed(false)
                return ModernWechatSubcallUi.Route {}
            }
            if (instance == null || read(instance, "g") != null) {
                completed(runReadyRoute(origin, transition::current, prepareTraffic, instance, false))
                ModernWechatSubcallUi.Route {}
            } else {
                fun guarded() = transition.current()
                if (!guarded()) {
                    completed(false)
                    ModernWechatSubcallUi.Route {}
                } else cold.start(instance, ::guarded) { session, success ->
                    val routed = success && session.current() &&
                        runReadyRoute(origin, { guarded() && session.current() }, prepareTraffic, instance, true)
                    if (routed && session.commit()) completed(true)
                    else { session.cancel(); completed(false) }
                }
            }
        } catch (_: Throwable) {
            completed(false)
            ModernWechatSubcallUi.Route {}
        }
    }

    private fun runReadyRoute(origin: ModernWechatSubcallOrigin, valid: () -> Boolean,
        prepareTraffic: () -> Boolean, instance: Any?, alreadyRouted: Boolean): Boolean = runCatching {
        if (!valid()) return@runCatching false
        val flutter = instance?.let { read(it, "g") ?: return@runCatching false }
        fun guarded(): Boolean = valid() && origin.current() &&
            read(origin.controller, "b") == null &&
            read(call(origin.launcher, "i")!!, "b") === instance &&
            (instance == null || (read(instance, "g") === flutter && read(instance, "i") == true))
        val contextType = cls("android.content.Context")
        val continuationType = cls("kotlin.coroutines.Continuation")
        val pageType = cls("com.tencent.mm.flutter.ui.FlutterPageStyle")
        val bundleType = cls("android.os.Bundle")
        val modeType = cls("io.flutter.embedding.android.FlutterActivityLaunchConfigs\$BackgroundMode")
        // There is no no-arg constructor in this DEX. These are the exact mask
        // 16383 defaults (0x265620), with x1's e=-1/f=opaque/o=false overrides.
        val page = pageType.getConstructor(int, int, modeType, bool, bool, bool,
            Int::class.javaObjectType, int, bool, bool, bool, Int::class.javaObjectType,
            bool, bool).newInstance(0, -1, modeType.getField("opaque").get(null),
                true, true, true, null, 0, false, true, true, null, false, false)
        val bundle = bundleType.getConstructor().newInstance()
        val finderType = cls("y23.l6")
        val finder = method(cls("sd5.n0"), "c", Class::class.java).invoke(null, finderType)
        if (call(read(finder, "x0")!!, "mj") == true) {
            method(bundleType, "putBoolean", String::class.java, bool).invoke(bundle, "EXTRA_VOIP_FROM_FINDER", true)
        }
        if (!guarded()) return@runCatching false
        if (!alreadyRouted) {
            if (instance != null) {
                val params = linkedMapOf<String, Any>("fromBanner" to false, "fromIgnore" to false)
                val routeResult = method(instance.javaClass, "o", String::class.java, Map::class.java,
                    bool, continuationType).invoke(instance, "full_screen", params, false, null)
                if (routeResult === readStatic("s46.a", "d") || !guarded()) return@runCatching false
            }
        }
        origin.core.javaClass.getField("B").setBoolean(origin.core, false)
        if (!guarded()) return@runCatching false
        method(origin.core.javaClass, "n", int).invoke(origin.core, 13)
        if (!guarded()) return@runCatching false
        if (instance != null) {
            val intent = method(instance.javaClass, "d", contextType, pageType, Class::class.java,
                Long::class.javaObjectType, bundleType, continuationType).invoke(instance, origin.context,
                    page, cls("com.tencent.mm.plugin.voip.ui.VideoActivity"), null, bundle, null)
            if (intent === readStatic("s46.a", "d") || !guarded()) return@runCatching false
            if (intent != null) method(contextType, "startActivity", cls("android.content.Intent")).invoke(origin.context, intent)
        }
        if (!guarded()) return@runCatching false
        // Match w0.k(false)'s config decision at its original point. Enabled
        // configuration enters only the target-bound native one-shot API.
        if (!trafficSavingDisabled() && !prepareTraffic()) return@runCatching false
        guarded()
    }.getOrDefault(false)

    private fun readStatic(type: String, name: String): Any? = cls(type).getField(name).get(null)
}

private fun read(value: Any, name: String): Any? = value.javaClass.getField(name).get(value)
private fun call(value: Any, name: String): Any? = method(value.javaClass, name).invoke(value)
private fun method(type: Class<*>, name: String, vararg parameters: Class<*>): Method =
    type.getMethod(name, *parameters).apply { isAccessible = true }
private fun objectMethod(proxy: Any, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
    "toString" -> "HyperPodsSubcallConfirmation"
    "hashCode" -> System.identityHashCode(proxy)
    "equals" -> proxy === args?.firstOrNull()
    else -> null
}
