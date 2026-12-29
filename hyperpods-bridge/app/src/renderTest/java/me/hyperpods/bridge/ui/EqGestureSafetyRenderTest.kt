package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.UiSessionRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Production EQ gestures and Activity callbacks; only the control service is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class EqGestureSafetyRenderTest {
    private var controller: ActivityController<UiStatePolishRenderTest.PolishActivity>? = null
    private lateinit var originalClock: () -> Long

    @Before fun setUp() {
        originalClock = HpControlBus.monotonicMs
        HpControlBus.monotonicMs = { SystemClock.elapsedRealtime() }
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun tearDown() {
        controller?.close()
        HpControlBus.attach(null)
        HpControlBus.monotonicMs = originalClock
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        UiStatePolishRenderTest.PolishActivity.pending = null
    }

    @Test fun cancellingAfterAnIntermediateSubmitShowsThatSubmitWithoutAnExtraWrite() {
        val graph = standaloneGraph()
        val writes = mutableListOf<List<Int>>()
        graph.onBandCommitted = { low, mid, high -> writes += listOf(low, mid, high) }
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_MOVE, .2f, down)
        assertEquals(1, writes.size)
        val submitted = writes.single()
        touch(graph, MotionEvent.ACTION_MOVE, .8f, down)
        assertNotEquals(submitted, values(graph))
        touch(graph, MotionEvent.ACTION_CANCEL, .8f, down)
        assertEquals("取消不向设备发送回滚或最终预览", 1, writes.size)
        assertEquals("显示最后提交值，不假装耳机已回到起点", submitted, values(graph))
    }

    @Test fun tappingACurveNodeWithoutMovingDoesNotRewriteItsCurrentValues() {
        val graph = standaloneGraph()
        var writes = 0
        graph.onBandCommitted = { _, _, _ -> writes++ }
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_UP, .5f, down)
        assertEquals(0, writes)
        assertEquals(listOf(40, 50, 60), values(graph))
    }

    @Test fun aCancelledUnchangedGestureKeepsTheOriginalValuesAndDoesNotWrite() {
        val graph = standaloneGraph()
        var writes = 0
        graph.onBandCommitted = { _, _, _ -> writes++ }
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_CANCEL, .9f, down)
        assertEquals(0, writes)
        assertEquals(listOf(40, 50, 60), values(graph))
    }

    @Test fun releaseStillCommitsTheFinalUnsubmittedValueExactlyOnce() {
        val graph = standaloneGraph()
        val writes = mutableListOf<List<Int>>()
        graph.onBandCommitted = { low, mid, high -> writes += listOf(low, mid, high) }
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_MOVE, .2f, down)
        touch(graph, MotionEvent.ACTION_MOVE, .8f, down)
        val final = values(graph)
        touch(graph, MotionEvent.ACTION_UP, .8f, down)
        assertEquals(2, writes.size)
        assertEquals(final, writes.last())
    }

    @Test fun releaseOnlyPreviewCommitsTheFinalCurveOnce() {
        val graph = standaloneGraph().apply { commitWhileDragging = false }
        val writes = mutableListOf<List<Int>>()
        graph.onBandCommitted = { low, mid, high -> writes += listOf(low, mid, high) }
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_MOVE, .2f, down)
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        touch(graph, MotionEvent.ACTION_MOVE, .8f, down)
        val final = values(graph)
        assertTrue(writes.isEmpty())
        touch(graph, MotionEvent.ACTION_UP, .8f, down)
        assertEquals(listOf(final), writes)
    }

    @Test fun cancellingAReleaseOnlyPreviewRestoresTheReadCurveWithoutWriting() {
        val graph = standaloneGraph().apply { commitWhileDragging = false }
        var writes = 0
        graph.onBandCommitted = { _, _, _ -> writes++ }
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_MOVE, .2f, down)
        assertNotEquals(listOf(40, 50, 60), values(graph))
        touch(graph, MotionEvent.ACTION_CANCEL, .2f, down)
        assertEquals(0, writes)
        assertEquals(listOf(40, 50, 60), values(graph))
    }

    @Test fun changingTheSessionEndsTheGestureBeforeNewBandsAreRead() {
        val graph = standaloneGraph()
        var writes = 0
        graph.onBandCommitted = { _, _, _ -> writes++ }
        graph.controlSession = 1L to "old"
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_MOVE, .2f, down)
        val before = writes
        graph.controlSession = 2L to "new"
        graph.setBands(15, 25, 35)
        touch(graph, MotionEvent.ACTION_MOVE, .9f, down)
        touch(graph, MotionEvent.ACTION_UP, .9f, down)
        assertEquals(before, writes)
        assertEquals(listOf(15, 25, 35), values(graph))
    }

    @Test fun replacingTheDeviceWithoutAStatePushCannotWriteTheOldCurveToIt() {
        val device = UiStatePolishRenderTest.PolishControl()
        val activity = launch(device)
        val graph = activity.findViewById<IosEqGraph>(R.id.eqGraph)
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_MOVE, .2f, down)
        assertTrue(device.eqEdits.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        device.address = "00:00:00:00:00:02"
        device.eqLow = 11; device.eqMid = 22; device.eqHigh = 33
        // 没有publishState：点击守卫必须比延迟刷新更早生效。
        touch(graph, MotionEvent.ACTION_MOVE, .9f, down)
        touch(graph, MotionEvent.ACTION_UP, .9f, down)
        assertTrue("旧设备的曲线不能在松手时写给新设备", device.eqEdits.isEmpty())
        assertEquals(listOf(11, 22, 33), listOf(device.eqLow, device.eqMid, device.eqHigh))
    }

    @Test fun aPublishedDeviceChangeReplacesTheOldDraggingCurveImmediately() {
        val device = UiStatePolishRenderTest.PolishControl()
        val activity = launch(device)
        val graph = activity.findViewById<IosEqGraph>(R.id.eqGraph)
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_MOVE, .2f, down)
        device.address = "00:00:00:00:00:02"
        device.physicalSession++; device.settingOverrides = emptyMap()
        device.eqLow = 11; device.eqMid = 22; device.eqHigh = 33
        device.publishState(); settle()
        assertEquals(listOf(11, 22, 33), values(graph))
        touch(graph, MotionEvent.ACTION_UP, .9f, down)
        assertTrue(device.eqEdits.isEmpty())
    }

    @Test fun switchingOffCustomDuringADragReadsTheInactiveCurveBeforeDisplayingIt() {
        val device = UiStatePolishRenderTest.PolishControl()
        val activity = launch(device)
        val graph = activity.findViewById<IosEqGraph>(R.id.eqGraph)
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_MOVE, .2f, down)
        device.custom = false
        device.settingOverrides = emptyMap()
        device.eqLow = 18; device.eqMid = 28; device.eqHigh = 38
        device.publishState(); settle()
        assertFalse(graph.graphEnabled)
        assertEquals("取消手势必须先于setBands，不能等下一次推送才能对齐", listOf(18, 28, 38), values(graph))
        touch(graph, MotionEvent.ACTION_UP, .9f, down)
        assertTrue(device.eqEdits.isEmpty())
    }

    @Test fun aRejectedReleaseRestoresTheConfirmedCurveWithoutAnotherWrite() {
        val device = UiStatePolishRenderTest.PolishControl().apply { eqBandsResult = -5 }
        val activity = launch(device)
        val graph = activity.findViewById<IosEqGraph>(R.id.eqGraph)
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_MOVE, .2f, down)
        assertTrue(device.eqEdits.isEmpty())
        touch(graph, MotionEvent.ACTION_UP, .9f, down)
        touch(graph, MotionEvent.ACTION_UP, .9f, down)
        assertEquals(1, device.eqEdits.size)
        assertEquals(listOf(70, 50, 35), values(graph))
    }

    @Test fun submittedCurveCannotSupplyAnotherEditUntilTheHeadsetReportsIt() {
        val device = UiStatePolishRenderTest.PolishControl()
        val activity = launch(device)
        val graph = activity.findViewById<IosEqGraph>(R.id.eqGraph)
        val down = begin(graph)
        touch(graph, MotionEvent.ACTION_MOVE, .2f, down)
        touch(graph, MotionEvent.ACTION_MOVE, .8f, down)
        val final = values(graph)
        assertTrue("拖动只预览，不会被第一条在途请求截断", device.eqEdits.isEmpty())
        touch(graph, MotionEvent.ACTION_UP, .8f, down)
        settle()
        assertEquals(1, device.eqEdits.size)
        assertEquals(final, device.eqEdits.single().target.let { listOf(it.low, it.mid, it.high) })
        assertFalse(graph.graphEnabled)
        assertTrue(graph.contentDescription.toString().contains(activity.getString(R.string.setting_value_sent)))
        assertNull(HpControlBus.eqSnapshot())
        assertFalse(touch(graph, MotionEvent.ACTION_DOWN, .6f, SystemClock.uptimeMillis()))
        assertEquals("No second packet may borrow pending bands", 1, device.eqEdits.size)
        device.acceptEqReadback(); device.publishState(); settle()
        assertTrue(graph.graphEnabled)
        assertEquals(device.eqEdits.single().target.low, values(graph).first())
    }

    private fun launch(device: UiStatePolishRenderTest.PolishControl): MainActivity {
        UiStatePolishRenderTest.PolishActivity.pending = device
        val owner = Robolectric.buildActivity(UiStatePolishRenderTest.PolishActivity::class.java,
            Intent(RuntimeEnvironment.getApplication(), UiStatePolishRenderTest.PolishActivity::class.java))
        controller = owner
        val activity = owner.setup().get()
        activity.openPage("eq"); settle()
        size(activity.findViewById(R.id.appRoot), 400, 800)
        return activity
    }

    private fun standaloneGraph() = IosEqGraph(RuntimeEnvironment.getApplication()).apply {
        FrameLayout(context).addView(this)
        setBands(40, 50, 60)
        size(this, 400, 240)
    }

    private fun values(graph: IosEqGraph): List<Int> = IosEqGraph::class.java.getDeclaredField("bands")
        .apply { isAccessible = true }.let { (it.get(graph) as IntArray).toList() }

    private fun begin(graph: IosEqGraph): Long = SystemClock.uptimeMillis().also {
        assertTrue(touch(graph, MotionEvent.ACTION_DOWN, .5f, it))
    }

    private fun touch(graph: IosEqGraph, action: Int, yFraction: Float, down: Long): Boolean {
        val bounds = IosEqGraph::class.java.getDeclaredMethod("graphBounds")
            .apply { isAccessible = true }.invoke(graph) as EqGraphBounds
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
            bounds.xForBand(0), bounds.top + (bounds.bottom - bounds.top) * yFraction, 0)
        return try { graph.onTouchEvent(event) } finally { event.recycle() }
    }

    private fun size(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
}
