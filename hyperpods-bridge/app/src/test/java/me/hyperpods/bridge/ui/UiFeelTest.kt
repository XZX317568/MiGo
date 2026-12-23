package me.hyperpods.bridge.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 「观感与手感」这一批里能被源码钉住的部分：
 *   · 状态广播引发的逐行重读必须合并（每行一次 Binder 往返，成串到达就成串重付）；
 *   · 自检卡只在它那一页可见时重算（四次系统查询，不该被每次广播带着跑）；
 *   · 自适应强度控件**拿起/确认释放**各有一次轻反馈，但拖动采样必须安静；
 *   · 失败提示走共享字符串资源，不再写死中文。
 */
class UiFeelTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(module(), rel).readText()

    private val activity: String get() = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
    private val bus: String get() = read("src/main/java/me/hyperpods/bridge/ui/HpControlBus.kt")
    private val adaptive: String get() = read("src/main/java/me/hyperpods/bridge/ui/IosAdaptiveStrengthControl.kt")
    private val segmented: String get() = read("src/main/java/me/hyperpods/bridge/ui/IosSegmented.kt")

    @Test
    fun theStateRefreshCoalescesRowReads() {
        val refresh = activity.substringAfter("private fun refresh()").substringBefore("private fun applySectionVisibility")
        assertTrue(
            "refresh() 必须用合并版扇出：它由状态广播驱动，成串到达时不能逐次重读所有行",
            refresh.contains("HpControlBus.notifyChangedSoon()")
        )
        assertFalse(
            "refresh() 里不允许退回同步扇出",
            refresh.contains("HpControlBus.notifyChanged()")
        )
        assertTrue("合并器必须留在 bus 层", bus.contains("fun notifyChangedSoon()"))
        assertTrue("观察（模式失败反馈）必须同步做，否则失败提示会丢", bus.contains("private fun observeNow()"))
    }

    @Test
    fun theTwoStatePathsShareOneRefresh() {
        assertTrue("合并刷新的助手必须存在", activity.contains("private fun scheduleStateRefresh()"))
        assertTrue("要有「正在排队」的守卫", activity.contains("private var refreshScheduled"))
        val uses = Regex("scheduleStateRefresh\\(\\)").findAll(activity).count()
        assertTrue("Binder 回调与广播两条路径都要走合并刷新（当前 $uses 处）", uses >= 3)
        assertTrue(
            "断连时先失效会话再排队刷新",
            activity.contains("if (!connected) HpControlBus.invalidateSession()") &&
                activity.contains("scheduleStateRefresh()")
        )
    }

    /**
     * 20261028-labui1：「只在那一页可见时重算」从 refresh() 里的 `if (当前页 == lab)` 改成结构保证 ——
     * 状态行是 IosRow，只有挂在窗口上才在 bus 里注册；换页结束时非当前页整页 removeView。
     * refresh() 本身不再写这三行（以前它与扇出两个写者互相覆盖，宿主 detail 后缀因此留不住）。
     */
    @Test
    fun theReadinessCardOnlyRecomputesWhileItIsOnScreen() {
        val refresh = activity.substringAfter("private fun refresh()").substringBefore("private fun applySectionVisibility")
        assertFalse("refresh() 不再直接算自检卡（四次系统查询不该被每次广播带着跑）", refresh.contains("DailyReadiness.describe"))
        assertFalse("refresh() 不再直接写状态行", refresh.contains("rowDailyReadiness") || refresh.contains("rowLabStatus"))
        val row = read("src/main/java/me/hyperpods/bridge/ui/IosRow.kt")
        assertTrue("状态行只在扇出时经 LabStatus 计算", row.contains("Kind.STATUS -> LabStatus.resolve(context, rowFeatureName())"))
        assertTrue("挂上窗口才注册", row.substringAfter("override fun onAttachedToWindow()").contains("HpControlBus.register(this)"))
        assertTrue("离开窗口要注销", row.substringAfter("override fun onDetachedFromWindow()").contains("HpControlBus.unregister(this)"))
        val finish = activity.substringAfter("private fun finishPageTransition()").substringBefore("// ── iOS 的左缘返回手势")
        assertTrue("换页结束要摘掉非当前页，否则 lab 的状态行在别的页上也会被扇出", finish.contains("pageContainer.removeView(page)"))
        assertTrue("回到前台要让缓存失效（用户可能刚改过系统设置）", activity.contains("DailyReadiness.invalidate()"))
    }

    @Test
    fun theStrengthControlGivesFeedbackOnGrabAndOnConfirmedRelease() {
        val down = adaptive.substringAfter("MotionEvent.ACTION_DOWN").substringBefore("MotionEvent.ACTION_MOVE")
        assertTrue("拿起时要有一记轻反馈", down.contains("HapticFeedbackConstants.CONTEXT_CLICK"))
        val up = adaptive.substringAfter("MotionEvent.ACTION_UP ->")
            .substringAfter("if (event.actionMasked == MotionEvent.ACTION_UP)")
            .substringBefore("return true")
        assertTrue("确认释放时给细反馈", up.contains("HapticFeedbackConstants.CLOCK_TICK"))
        val sample = adaptive.substringAfter("private fun sampleStrength()").substringBefore("private fun writeStrength")
        assertFalse("拖动采样必须安静：100ms 一次的高频震动不是手感变好", sample.contains("performHapticFeedback"))
    }

    @Test
    fun theFailureToastUsesTheSharedString() {
        assertTrue(segmented.contains("R.string.toast_set_failed"))
        assertFalse(
            "不许再写死中文提示（设置页那侧无法翻译）",
            segmented.contains("设置失败")
        )
    }

    @Test
    fun modeRowExpansionUsesAShortSmoothTransitionWithoutOvershoot() {
        assertFalse("模式切换不能让自适应格过冲后再弹回", segmented.contains("OvershootInterpolator"))
        assertTrue("切换动画应短而有界", segmented.contains("duration = 280"))
        assertTrue("使用平滑的 ease-in-out 曲线",
            segmented.contains("PathInterpolator(0.4f, 0f, 0.2f, 1f)"))
    }

}
