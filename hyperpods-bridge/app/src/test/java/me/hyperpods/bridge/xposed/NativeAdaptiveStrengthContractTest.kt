package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Wiring guards supplement the shared gesture/geometry's executable behavioral tests. */
class NativeAdaptiveStrengthContractTest {
    private fun source(name: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/java/me/hyperpods/bridge/$name.kt")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error(name)
    }

    @Test fun settingsAndAppUseExactlyTheSameEditor() {
        val adapter = source("xposed/NativeAdaptiveStrength")
        assertTrue(adapter.contains("IosSegmented.forSettings(ctx)"))
        assertTrue(adapter.contains("view.useExternalSource(object : ListeningRowSource"))
        assertTrue(source("ui/IosSegmented").contains("IosAdaptiveStrengthControl(context, externalSource?.strength ?: AppAdaptiveStrengthSource)"))
        val editor = source("ui/IosAdaptiveStrengthControl")
        assertTrue(editor.contains("private val source: AdaptiveStrengthSource = AppAdaptiveStrengthSource"))
        val body = editor.substringAfter("internal class IosAdaptiveStrengthControl")
        assertFalse("Settings must not read the App process singleton", body.contains("HpControlBus"))
        assertTrue(body.contains("gesture.sample(now, gestureActive, session)"))
        assertTrue(body.contains("gesture.release(gestureActive, gestureSession"))
        // 2026-10-19 真机：拖动期间不能每个 MOVE 都跨进程问 active()/session()，
        // 那会把触摸事件拖成 60~130ms 一批（用户感受到的"拖动迟滞"）。
        assertFalse(
            "不得在每个采样点重新跨进程取 active()/session()",
            body.contains("gesture.sample(now, active(), source.session())")
        )
    }

    /**
     * 20261021-adaptqueue1：强度滑杆的写队列三条不变量。
     *
     *  · 原来每个 View 实例都自建一个单线程池，而 `onDetachedFromWindow` 从不 shutdown ——
     *    设置页/App 每次重建页面都新建一个实例，线程（都叫 HyperPods-strength-write）只增不减。
     *  · 松手时的最终值原先是**在 UI 线程直接写**，会和排队中/在途的采样值赛跑：
     *    旧采样晚一步落地就把最终值盖回去（拖快后松手，强度停在中间值）。
     */
    @Test fun theStrengthWriteQueueIsSharedSerializedAndKeepsTheFinalValue() {
        val editor = source("ui/IosAdaptiveStrengthControl")
        val body = editor.substringAfter("internal class IosAdaptiveStrengthControl")
        assertTrue("队列必须是进程内共享", body.contains("private val writer get() = WRITER"))
        assertTrue("共享池定义在 companion", body.contains("val WRITER: java.util.concurrent.ExecutorService"))
        assertEquals(
            "只允许出现一处线程池创建（进程内共享）",
            1,
            Regex("newSingleThreadExecutor").findAll(editor).count()
        )
        assertTrue("松手最终值要走同一条队列", body.contains("enqueueWrite(value)"))
        assertFalse(
            "松手不许再直写（会与队列赛跑）",
            body.contains("writeStrength(value)")
        )
        assertTrue("离开窗口要丢掉排队值", body.contains("writeLatest = null"))
    }

    @Test fun settingsUsesModuleResourcesAndSystemTheme() {
        val adapter = source("xposed/NativeAdaptiveStrength")
        assertTrue(adapter.contains("host.createPackageContext(pkg, 0)"))
        assertTrue(adapter.contains("NightMode.isNight(host)"))
        assertTrue(adapter.contains("base.createConfigurationContext(config)"))
    }

    @Test fun nativeStrengthDoesNotCreateADuplicatePreference() {
        assertFalse(source("xposed/FeatureUiInjector").contains("hyperpods_adaptive_strength"))
        // Mode eligibility, off-main passive reads, live address/capability rejection and the
        // exact protocol value are executed in SettingsUiSnapshotReplayTest. Keep only this
        // static inventory guard here; moving the implementation must not break it.
    }

    @Test fun nativeLayoutAndLifetimeFollowTheSelectedMode() {
        val injector = source("xposed/SettingsInjector")
        assertTrue(injector.contains("NativeModeRowGeometry.cells("))
        assertTrue(injector.contains("it.visibility != View.GONE"))
        assertTrue(injector.contains("adaptiveStrength.refresh()"))
        assertTrue(injector.contains("adaptiveStrength.release()"))
        assertTrue(injector.contains("strengthEpoch++"))
        val adapter = source("xposed/NativeAdaptiveStrength")
        assertTrue(adapter.contains("widget?.cancelInput()"))
        assertTrue(adapter.contains("widget?.isEnabled = false"))
        assertTrue(adapter.contains("parent.addView(row, index, originalParams)"))
    }

    @Test fun touchRoutingPrecedesTheHostRowAndIsLimitedToTheSharedWidget() {
        val injector = source("xposed/SettingsInjector")
        assertTrue(injector.contains("\"dispatchTouchEvent\", android.view.MotionEvent::class.java"))
        assertTrue(injector.contains("param.thisObject === pageActivity"))
        assertTrue(injector.contains("adaptiveStrength.routeTouch("))
        assertTrue(injector.contains("adaptiveStrength.cancelInput()"))
        val adapter = source("xposed/NativeAdaptiveStrength")
        assertTrue(adapter.contains("view.isShown && view.isEnabled &&"))
        assertTrue(adapter.contains("event.rawX < location[0] + view.width"))
        assertTrue(adapter.contains("event.rawY < location[1] + view.height"))
        assertTrue(adapter.contains("local.recycle()"))
    }

    @Test fun completeRowReplacesTheNativeIconConstraints() {
        val adapter = source("xposed/NativeAdaptiveStrength")
        assertTrue(source("xposed/SettingsInjector").contains("adaptiveStrength.mount(parent)"))
        assertTrue(adapter.contains("frame.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT"))
        val refresh = adapter.substringAfter("fun refresh()").substringBefore("catch (t: Throwable)")
        assertTrue(refresh.contains("val row = nativeRow"))
        assertTrue(refresh.contains("if (row != null && row.visibility != View.GONE) row.visibility = View.GONE"))
        assertTrue(refresh.contains("if (it.visibility != wanted) it.visibility = wanted"))
        assertFalse(adapter.contains("iconAncestors"))
    }

    @Test fun releaseRestoresTheNativeRowAndItsOriginalLayout() {
        val adapter = source("xposed/NativeAdaptiveStrength")
        assertTrue(adapter.contains("originalParams = row.layoutParams"))
        assertTrue(adapter.contains("originalVisibility = row.visibility"))
        val release = adapter.substringAfter("fun release()")
        assertTrue(release.contains("row.visibility = originalVisibility"))
        assertTrue(release.contains("parent.addView(row, index, originalParams)"))
    }
    @Test fun systemSkinUsesTheOriginalHostDrawablesAndNoAppOutline() {
        val adapter = source("xposed/NativeAdaptiveStrength")
        assertTrue(adapter.contains("view.useHostAppearance(object : ListeningRowAppearance"))
        assertTrue(adapter.contains("NativeModeDrawables(row.context, ctx)"))
        assertTrue(adapter.contains("icons.icon(mode, selected)"))
        assertTrue(adapter.contains("native?.currentTextColor"))
        val widget = source("ui/IosSegmented")
        val appearance = widget.substringAfter("internal fun useHostAppearance(")
            .substringBefore("internal fun useExternalSource(")
        assertTrue(appearance.contains("iconRow.background = null"))
        assertTrue(appearance.contains("selection.visibility = View.GONE"))
        assertTrue(widget.contains("if (appearance == null) ImageViewCompat.setImageTintList"))
    }

}
