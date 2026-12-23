package me.hyperpods.bridge.head.comms

import java.lang.ref.Reference
import java.lang.reflect.Field
import java.util.concurrent.CancellationException
import java.util.concurrent.Future

/** The pinned x1 banner/float continuation, with captured receivers at every
 * host boundary. A replacement stops the old continuation before its next
 * effect. No old animation listener is allowed to clear a newer banner. */
internal class ModernWechatTransitions(private val loader: ClassLoader) {
    private val bool = Boolean::class.javaPrimitiveType!!
    private val int = Int::class.javaPrimitiveType!!
    private fun cls(name: String) = loader.loadClass(name)
    private fun field(type: Class<*>, name: String): Field {
        var current: Class<*>? = type
        while (current != null) {
            try { return current.getDeclaredField(name).apply { isAccessible = true } }
            catch (_: NoSuchFieldException) { current = current.superclass }
        }
        throw NoSuchFieldException(name)
    }
    private fun read(value: Any, name: String) = field(value.javaClass, name).get(value)
    private fun static(type: String, name: String) = field(cls(type), name).get(null)
    private fun method(type: Class<*>, name: String, vararg types: Class<*>) =
        type.getMethod(name, *types).apply { isAccessible = true }
    private fun call(value: Any, name: String) = method(value.javaClass, name).invoke(value)
    private fun service(type: String) = method(cls("sd5.n0"), "c", Class::class.java).invoke(null, cls(type))!!

    fun unavailableReason(origin: ModernWechatSubcallOrigin): String? = try {
        capture(origin, { true }); null
    } catch (failure: AbiMismatch) { failure.reason }
      catch (_: Throwable) { "subcall_transition_symbols_mismatch" }

    fun capture(origin: ModernWechatSubcallOrigin, valid: () -> Boolean): Captured = Captured(origin, valid)

    private class AbiMismatch(val reason: String) : RuntimeException()
    private class Stale : RuntimeException()

    inner class Captured internal constructor(private val origin: ModernWechatSubcallOrigin,
        private val valid: () -> Boolean) {
        private inner class Slot(val target: Any?, val field: Field) {
            var expected: Any? = field.get(target)
            fun matches(): Boolean {
                val actual = field.get(target)
                return if (field.type.isPrimitive) actual == expected else actual === expected
            }
        }
        private val slots = mutableListOf<Slot>()
        private fun slot(target: Any, name: String): Slot =
            Slot(target, field(target.javaClass, name)).also { slots.add(it) }
        private fun global(type: String, name: String): Slot =
            Slot(null, field(cls(type), name)).also { slots.add(it) }
        private val banner = origin.banner.also {
            if (it.javaClass != cls("bt5.p")) throw AbiMismatch("subcall_banner_type_mismatch")
        }
        private val bannerSlots = listOf("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k",
            "l", "q", "r", "s", "v", "w", "x", "z", "A", "C", "D", "E", "F", "H", "I")
            .associateWith { slot(banner, it) }
        private val floatView = global("vs5.c3", "i").also {
            if (it.expected != null && !cls("com.tencent.mm.voipmp.LifeCycledFrameLayout").isInstance(it.expected))
                throw AbiMismatch("subcall_float_type_mismatch")
        }
        private val container = global("vs5.c3", "m").also {
            if (it.expected != null && it.expected!!.javaClass != cls("com.tencent.mm.voipmp.v2.floatcard.subfloat.VoIPMPFloatSlotContainer"))
                throw AbiMismatch("subcall_float_type_mismatch")
        }
        private val attachment = global("vs5.c3", "h").also {
            if (it.expected != null && it.expected!!.javaClass != cls("ok0.o1"))
                throw AbiMismatch("subcall_float_type_mismatch")
        }
        private val ball = if (floatView.expected != null || container.expected != null) global("ku4.b", "a") else null
        private val ballInfo = ball?.expected?.let { slot(it, "d") }
        private val ballService = ball?.expected?.let { slot(it, "h") }
        private val ballPending = ball?.expected?.let { slot(it, "p") }
        private val child = container.expected?.let { slot(it, "e") }
        private val subChild = container.expected?.let { slot(it, "f") }
        private val containerState = container.expected?.let { slot(it, "s") }
        private val attachmentEngine = attachment.expected?.let { slot(it, "o") }
        private val attachmentInstance = attachment.expected?.let { slot(it, "d") }
        private val plugin = attachmentInstance?.expected?.let { slot(it, "j") }
        private val pluginHandler = plugin?.expected?.let { slot(it, "i") }
        private val stats = global("tu4.s", "c")
        private val statsType = stats.expected?.let { slot(it, "d") }
        private val statsStart = global("tu4.s", "b")
        private val lifecycle = global("com.tencent.mm.app.c", "r")
        private val animator = bannerSlots.getValue("j").expected
        private val listeners: List<Any>
        private var expectedListeners: List<Any> = emptyList()
        private val renderController = bannerSlots.getValue("C").expected?.let { slot(it, "a") }
        private val renderTarget = renderController?.expected?.let { slot(it, "a") }
        private val timer = bannerSlots.getValue("i").expected?.let { slot(it, "f") }
        private val dynamicText = bannerSlots.getValue("i").expected?.let { slot(it, "c") }
        private val floatReporter = service("mc5.m0")
        private val exposureReporter = if (bannerSlots.getValue("x").expected == true) service("n12.r") else null
        private val members = bannerSlots.getValue("I").expected as MutableMap<*, *>
        private var membersSnapshot = members.toMap()

        init {
            if (ball != null && ball.expected?.javaClass != cls("ku4.c"))
                throw AbiMismatch("subcall_float_type_mismatch")
            listeners = if (animator == null) emptyList() else {
                if (!cls("android.animation.ValueAnimator").isInstance(animator))
                    throw AbiMismatch("subcall_banner_animator_type_mismatch")
                @Suppress("UNCHECKED_CAST")
                val found = (call(animator, "getListeners") as? List<Any>).orEmpty().toList()
                if (found.any { it.javaClass != cls("lu4.h0") || read(it, "e") !== banner ||
                        read(it, "d") !== bannerSlots.getValue("e").expected })
                    throw AbiMismatch("subcall_banner_listener_mismatch")
                method(animator.javaClass, "removeAllListeners")
                method(animator.javaClass, "removeAllUpdateListeners")
                method(animator.javaClass, "cancel")
                found
            }
            expectedListeners = listeners
            method(cls("android.view.View"), "setVisibility", int)
            method(cls("android.view.ViewManager"), "removeView", cls("android.view.View"))
            method(lifecycle.expected!!.javaClass, "p", cls("com.tencent.mm.app.s2"))
            method(cls("kotlinx.coroutines.r2"), "b", CancellationException::class.java)
            method(cls("mc5.d1"), "nj", String::class.java)
            method(cls("m12.a"), "Bj", String::class.java, Map::class.java, int)
            field(stats.expected!!.javaClass, "a"); field(stats.expected!!.javaClass, "e"); field(stats.expected!!.javaClass, "b")
            bannerSlots.getValue("e").expected?.let {
                if (cls("com.tencent.mm.voipmp.LifeCycledFrameLayout").isInstance(it)) {
                    method(it.javaClass, "setOnConfigurationChangedListener", cls("b56.l")); static("bt5.k", "d")
                }
            }
            timer?.expected?.let { method(it.javaClass, "d") }
            renderTarget?.expected?.let { method(cls("vs5.q0"), "b", int, cls("xt5.h"), bool) }
            method(cls("android.view.View"), "findViewById", int)
            method(cls("android.view.ViewGroup"), "removeView", cls("android.view.View"))
            ball?.expected?.let {
                listOf("f", "g", "n", "o").forEach { name -> field(it.javaClass, name) }
                listOf("v0", "s0", "S", "R").forEach { name ->
                    method(cls("ls1.v"), name, cls("com.tencent.mm.plugin.ball.model.BallInfo"))
                }
                method(cls("com.tencent.mm.sdk.platformtools.u3"), "l", Runnable::class.java)
            }
            ballInfo?.expected?.let { field(it.javaClass, "i") }
            attachment.expected?.let { method(it.javaClass, "b") }
            attachmentEngine?.expected?.let { method(it.javaClass, "onDestroy") }
            container.expected?.let {
                method(it.javaClass, "h", it.javaClass, bool, bool, bool, int, Any::class.java)
                method(it.javaClass, "e")
                check((containerState!!.expected as Enum<*>).ordinal in 0..3)
                static("ct5.c", "d"); static("ct5.c", "f")
                method(origin.context.javaClass, "getResources")
                method(cls("android.content.res.Resources"), "getDisplayMetrics")
                method(cls("android.util.TypedValue"), "applyDimension", int, Float::class.javaPrimitiveType!!,
                    cls("android.util.DisplayMetrics"))
                cls("android.graphics.Point").getConstructor(int, int)
            }
        }

        fun current(): Boolean = runCatching {
            valid() && origin.current() && slots.all { it.matches() } && members == membersSnapshot &&
                (animator == null || ((call(animator, "getListeners") as? List<*>).orEmpty().let { actual ->
                    actual.size == expectedListeners.size && actual.indices.all { actual[it] === expectedListeners[it] }
                }))
        }.getOrDefault(false)
        private fun guard() { if (!current()) throw Stale() }
        private fun effect(block: () -> Unit) { guard(); block(); guard() }
        private fun write(slot: Slot, value: Any?) {
            guard(); slot.field.set(slot.target, value); slot.expected = value
        }
        private fun writeBanner(name: String, value: Any?) = write(bannerSlots.getValue(name), value)
        private fun value(name: String) = bannerSlots.getValue(name).expected

        fun dismiss(): Boolean = runCatching {
            guard()
            dismissBanner()
            dismissFloat()
            current()
        }.getOrDefault(false)

        private fun dismissBanner() {
            // j may have a start delay: isRunning() is not an ownership test.
            animator?.let {
                guard(); call(it, "removeAllListeners"); expectedListeners = emptyList(); guard()
                effect { call(it, "removeAllUpdateListeners") }
                effect { call(it, "cancel") }
                writeBanner("j", null); writeBanner("s", false)
            }
            val view = value("e")
            if (view != null && cls("com.tencent.mm.voipmp.LifeCycledFrameLayout").isInstance(view)) {
                effect { method(view.javaClass, "setOnConfigurationChangedListener", cls("b56.l"))
                    .invoke(view, static("bt5.k", "d")) }
            }
            (value("w") as? Future<*>)?.let { effect { it.cancel(false) } }
            writeBanner("w", null)
            effect { method(lifecycle.expected!!.javaClass, "p", cls("com.tencent.mm.app.s2"))
                .invoke(lifecycle.expected, value("v")) }
            if (statsType?.expected == 1) {
                effect { field(stats.expected!!.javaClass, "a").setInt(stats.expected, 1) }
                effect { field(stats.expected!!.javaClass, "e").setLong(stats.expected,
                    System.currentTimeMillis() - (statsStart.expected as Long)) }
            }
            if (view != null) {
                effect { method(cls("android.view.View"), "setVisibility", int).invoke(view, 8) }
                value("d")?.let { manager -> effect {
                    method(cls("android.view.ViewManager"), "removeView", cls("android.view.View")).invoke(manager, view)
                } }
                if (statsType?.expected == 1)
                    effect { field(stats.expected!!.javaClass, "b").setInt(stats.expected, 1) }
                writeBanner("d", null); writeBanner("b", false)
            }
            writeBanner("l", false)
            timer?.expected?.let { effect { call(it, "d") } }
            dynamicText?.let { write(it, null) }
            writeBanner("i", null)
            // c is the shared host scope. Detach its reference, never cancel it.
            writeBanner("c", null)
            value("a")?.let { job -> effect {
                method(cls("kotlinx.coroutines.r2"), "b", CancellationException::class.java).invoke(job, null)
            } }
            writeBanner("a", null); writeBanner("k", "")
            effect { method(cls("mc5.d1"), "nj", String::class.java).invoke(floatReporter, ".ui.voip.VoipFloatView") }
            writeBanner("r", 0)
            if (value("x") == true) effect {
                val report = linkedMapOf("view_id" to "voip_banner_after_reject",
                    "voip_roomid" to value("h"), "voip_roomKey" to value("g"))
                method(cls("m12.a"), "Bj", String::class.java, Map::class.java, int)
                    .invoke(exposureReporter, "view_unexp", report, 26804)
            }
            if (value("z") == true) {
                value("E")?.let { render ->
                    renderTarget?.expected?.let { target -> effect {
                        method(cls("vs5.q0"), "b", int, cls("xt5.h"), bool).invoke(target, value("D"), render, false)
                    } }
                    value("q")?.let { root ->
                        guard()
                        val parent = method(cls("android.view.View"), "findViewById", int).invoke(root, 0x7f094e7b)
                        guard()
                        if (parent != null) effect {
                            method(cls("android.view.ViewGroup"), "removeView", cls("android.view.View")).invoke(parent, render)
                        }
                    }
                }
                writeBanner("E", null)
            }
            // Retain a pending old h0's release intent, without invoking its
            // unguarded callback over mutable banner fields.
            if (listeners.any { read(it, "f") == true }) {
                writeBanner("f", null); writeBanner("e", null); writeBanner("q", null)
            }
            writeBanner("x", false); writeBanner("A", false); writeBanner("F", null)
            guard(); members.clear(); membersSnapshot = emptyMap<Any?, Any?>(); guard()
            writeBanner("H", 0)
        }

        private fun dismissFloat() {
            val helper = ball?.expected
            val info = ballInfo?.expected
            val manager = ballService?.expected
            fun managerCall(name: String): Any? {
                guard()
                val result = if (manager == null) null else method(cls("ls1.v"), name,
                    cls("com.tencent.mm.plugin.ball.model.BallInfo")).invoke(manager, info)
                guard(); return result
            }
            if (floatView.expected != null) {
                effect { field(helper!!.javaClass, "f").setBoolean(helper, false) }
                managerCall("v0")
                if (info != null) {
                    val present = managerCall("s0") != null
                    effect { field(helper!!.javaClass, "g").setBoolean(helper, present) }
                    // Exact ku4.c inherits n()==instanceof choosemsgfile.b0,
                    // which is false; P/O have no effect for this helper.
                }
            }
            container.expected?.let { slotView ->
                child?.expected?.let { mainView ->
                    effect { method(cls("android.view.ViewGroup"), "removeView", cls("android.view.View")).invoke(slotView, mainView) }
                    write(child, null)
                    // h(false,true,true,1,null) only changes this captured
                    // container's state/shadow; its launcher callback only logs.
                    val old = (containerState!!.expected as Enum<*>).ordinal
                    val next = static("ct5.c", if (old == 1 || old == 0) "d" else "f")
                    guard()
                    method(slotView.javaClass, "h", slotView.javaClass, bool, bool, bool, int, Any::class.java)
                        .invoke(null, slotView, false, true, true, 1, null)
                    containerState.expected = next
                    guard()
                    effect { call(slotView, "e") }
                }
                if (containerState!!.expected === static("ct5.c", "f")) {
                    if (info != null) {
                        guard(); val resources = call(origin.context, "getResources")!!; guard()
                        val metrics = call(resources, "getDisplayMetrics")!!; guard()
                        val pixels = (method(cls("android.util.TypedValue"), "applyDimension", int,
                            Float::class.javaPrimitiveType!!, cls("android.util.DisplayMetrics"))
                            .invoke(null, 1, 72f, metrics) as Float + 0.5f).toInt()
                        if (pixels > 0) {
                            val size = cls("android.graphics.Point").getConstructor(int, int).newInstance(pixels, pixels)
                            effect { field(info.javaClass, "i").set(info, size) }
                            managerCall("S")
                        }
                    }
                } else {
                    (ballPending?.expected as? Reference<*>)?.get()?.let { pending ->
                        effect { method(cls("com.tencent.mm.sdk.platformtools.u3"), "l", Runnable::class.java).invoke(null, pending) }
                        write(ballPending, null)
                    }
                    if (managerCall("s0") != null) {
                        effect { field(helper!!.javaClass, "n").setLong(helper, System.currentTimeMillis()) }
                        effect { field(helper!!.javaClass, "o").setLong(helper, 0L) }
                        managerCall("R")
                    }
                    write(container, null)
                }
            }
            write(floatView, null)
            attachment.expected?.let { attached ->
                effect { call(attached, "b") }
                pluginHandler?.let { write(it, null) }
                attachmentEngine?.expected?.let { effect { call(it, "onDestroy") } }
                write(attachment, null)
            }
            // Preserve null h even when no attachment existed.
            if (attachment.expected == null) write(attachment, null)
        }
    }
}
