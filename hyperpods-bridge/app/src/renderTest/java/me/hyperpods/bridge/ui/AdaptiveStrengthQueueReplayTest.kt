package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.xposed.NativeAdaptiveStrength
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast

/** Real shared editor, touch events and worker. Only the device transport is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class AdaptiveStrengthQueueReplayTest {
    private lateinit var controller: ActivityController<Activity>
    private lateinit var root: FrameLayout
    private lateinit var editor: IosAdaptiveStrengthControl
    private val source = RecordingSource()
    private val releases = mutableListOf<CountDownLatch>()
    private var downAt = 0L
    private val writer: ExecutorService get() = IosAdaptiveStrengthControl::class.java
        .getDeclaredField("WRITER").apply { isAccessible = true }.get(null) as ExecutorService

    @Before fun setUp() {
        ShadowToast.reset()
        controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_HyperPodsBridge)
        root = FrameLayout(activity)
        editor = IosAdaptiveStrengthControl(activity, source)
        root.addView(editor, FrameLayout.LayoutParams(280, 56))
        activity.setContentView(root)
        layout(); editor.sync()
        assertTrue(editor.isAttachedToWindow && editor.isShown)
        assertEquals(50, editor.progress)
    }

    @After fun tearDown() {
        releases.forEach { it.countDown() }
        awaitWriter()
        controller.close()
        awaitWriter()
        shadowOf(Looper.getMainLooper()).idle()
        HpControlBus.attach(null)
    }

    @Test fun aCancelledDragDropsItsQueuedSample() {
        val release = blockWorker()
        beginAndMove()
        touch(MotionEvent.ACTION_CANCEL, .8f)
        release.countDown(); awaitWriter()
        assertTrue("取消后尚未发送的采样不能继续写设备", source.writes.isEmpty())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun aSecondPointerCancelsTheQueuedSample() {
        val release = blockWorker()
        beginAndMove()
        touch(MotionEvent.ACTION_POINTER_DOWN, .8f)
        release.countDown(); awaitWriter()
        assertTrue(source.writes.isEmpty())
    }

    @Test fun aQueuedValueCannotFollowAnotherDeviceWithoutAUiRefresh() {
        val release = blockWorker()
        beginAndMove()
        source.token = 1L to "device-B"
        touch(MotionEvent.ACTION_UP, .9f)
        release.countDown(); awaitWriter()
        assertTrue("worker必须核对真实当前目标，不能把按下时的值写给新设备", source.writes.isEmpty())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun reconnectingTheSameDeviceDoesNotReviveAnOldSample() {
        val release = blockWorker()
        beginAndMove()
        source.token = 2L to "device-A"
        release.countDown(); awaitWriter()
        assertTrue(source.writes.isEmpty())
    }

    @Test fun leavingAdaptiveModeDropsTheQueuedSample() {
        val release = blockWorker()
        beginAndMove()
        source.available = false
        editor.sync()
        release.countDown(); awaitWriter()
        assertTrue(source.writes.isEmpty())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun explicitHostCancellationDropsTheQueuedFinalValue() {
        val release = blockWorker()
        beginAndMove()
        touch(MotionEvent.ACTION_UP, .9f)
        editor.cancelInput()
        release.countDown(); awaitWriter()
        assertTrue("Settings离页取消也要撤掉尚未发送的最终值", source.writes.isEmpty())
    }

    @Test fun detachingStillDropsAnUnsentSample() {
        val release = blockWorker()
        beginAndMove()
        root.removeView(editor)
        release.countDown(); awaitWriter()
        assertTrue(source.writes.isEmpty())
    }

    @Test fun anOldFailureCannotCancelANewerGesture() {
        oldFailureDoesNotCancelNewGesture(reattach = false)
    }

    @Test fun anOldFailureCannotReturnAfterTheSameViewIsReattached() {
        oldFailureDoesNotCancelNewGesture(reattach = true)
    }

    private fun oldFailureDoesNotCancelNewGesture(reattach: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also { releases.add(it) }
        source.beforeWrite = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            -4
        }
        beginAndMove()
        assertTrue("必须已经进入真实worker写调用", entered.await(5, TimeUnit.SECONDS))
        touch(MotionEvent.ACTION_CANCEL, .8f)
        if (reattach) {
            root.removeView(editor)
            root.addView(editor, FrameLayout.LayoutParams(280, 56))
            layout(); editor.sync()
        }
        touch(MotionEvent.ACTION_DOWN, .5f)
        assertTrue(editor.isDragging)
        release.countDown(); awaitWriter()
        assertTrue("旧写入返回的失败不能取消新的手势", editor.isDragging)
        assertEquals("旧输入的失败不能在新输入上弹出", 0, ShadowToast.shownToastCount())
    }

    @Test fun theLatestReleasedValueStillWritesExactlyOnce() {
        val release = blockWorker()
        beginAndMove()
        touch(MotionEvent.ACTION_MOVE, .72f)
        touch(MotionEvent.ACTION_UP, .9f)
        val finalValue = editor.progress
        assertTrue(finalValue > 50)
        release.countDown(); awaitWriter()
        assertEquals(listOf(source.token to finalValue), source.snapshot())
        assertEquals(finalValue, source.progress)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun startingAnUnmovedGestureDoesNotLoseThePreviousReleasedValue() {
        val release = blockWorker()
        beginAndMove()
        touch(MotionEvent.ACTION_UP, .9f)
        val finalValue = editor.progress
        touch(MotionEvent.ACTION_DOWN, .5f)
        release.countDown(); awaitWriter()
        assertEquals("新触摸未调节不能撤销前一次已确认的最终值", listOf(source.token to finalValue), source.snapshot())
    }

    @Test fun aKeyboardEditSupersedesTheQueuedFingerSample() {
        val release = blockWorker()
        beginAndMove()
        editor.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        val finalValue = editor.progress
        release.countDown(); awaitWriter()
        assertEquals(listOf(source.token to finalValue), source.snapshot())
    }

    @Test fun keyboardAndAccessibilityDoNotWaitForAnInFlightFingerWrite() {
        listOf(false, true).forEach { accessibility ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1).also { releases.add(it) }
            val inputReturned = CountDownLatch(1)
            val returnedBeforeWriteRelease = java.util.concurrent.atomic.AtomicBoolean()
            val blockOnce = java.util.concurrent.atomic.AtomicBoolean(true)
            source.progress = 50
            editor.sync()
            source.beforeWrite = {
                if (blockOnce.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                0
            }
            beginAndMove()
            assertTrue("finger write must already hold the actual write lock", entered.await(5, TimeUnit.SECONDS))
            val target = editor.progress - 5
            val watchdog = Thread {
                // Bound the old implementation's deadlock without turning this into a timing benchmark.
                returnedBeforeWriteRelease.set(inputReturned.await(2, TimeUnit.SECONDS))
                release.countDown()
            }.apply { start() }
            val handled = if (accessibility) editor.performAccessibilityAction(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, Bundle().apply {
                    putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, target.toFloat())
                }) else editor.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            inputReturned.countDown()
            watchdog.join(3_000)
            awaitWriter()
            assertTrue("input must be accepted", handled)
            assertTrue("input must return before the old device write is released (accessibility=$accessibility)",
                returnedBeforeWriteRelease.get())
            assertEquals("the explicit edit must land after the older write", target, source.progress)
            assertEquals(target, editor.progress)
        }
    }

    @Test fun accessibilityCanRestoreTheReadValueWhileAnOlderWriteIsInFlight() =
        restoreReadValueWhileWriting(replaceEditor = false)

    @Test fun aReplacementEditorCanRestoreTheReadValueWhileTheOldPageIsStillWriting() =
        restoreReadValueWhileWriting(replaceEditor = true)

    private fun restoreReadValueWhileWriting(replaceEditor: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also { releases.add(it) }
        val blockOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        source.beforeWrite = {
            if (blockOnce.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            0
        }
        beginAndMove()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        if (replaceEditor) replaceSource(source)
        assertEquals(50, source.progress)
        assertTrue(editor.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, Bundle().apply {
            putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 50f)
        }))
        release.countDown(); awaitWriter()
        assertEquals("the pending old write must not override an explicit request for the last read value",
            50, source.progress)
        assertEquals(50, editor.progress)
        assertEquals(source.token to 50, source.snapshot().last())
    }

    @Test fun repeatedKeyboardEditsKeepOnlyTheLatestLocalTargetUntilTheWorkerCanRun() {
        val release = blockWorker()
        repeat(3) {
            assertTrue(editor.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
            editor.sync() // An unchanged physical snapshot must not undo the pending user input.
        }
        assertEquals(65, editor.progress)
        assertTrue(source.writes.isEmpty())
        release.countDown(); awaitWriter()
        assertEquals(listOf(source.token to 65), source.snapshot())
        assertEquals(65, editor.progress)
    }

    @Test fun leavingTheHostCancelsAQueuedKeyboardEdit() {
        val release = blockWorker()
        editor.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        root.removeView(editor)
        release.countDown(); awaitWriter()
        assertTrue(source.writes.isEmpty())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun anOldFailureDoesNotDropANewGesturesQueuedValue() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also { releases.add(it) }
        source.beforeWrite = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            -4
        }
        beginAndMove()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        touch(MotionEvent.ACTION_CANCEL, .8f)
        source.beforeWrite = null
        beginAndMove()
        touch(MotionEvent.ACTION_UP, .9f)
        val finalValue = editor.progress
        release.countDown(); awaitWriter()
        assertEquals(2, source.writes.size)
        assertEquals(source.token to finalValue, source.snapshot().last())
        assertEquals(finalValue, source.progress)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun aNewGestureReplacesTheOlderReleasedValueOnlyAfterItMoves() {
        val release = blockWorker()
        beginAndMove()
        touch(MotionEvent.ACTION_UP, .9f)
        val previous = editor.progress
        touch(MotionEvent.ACTION_DOWN, .5f)
        touch(MotionEvent.ACTION_MOVE, .35f)
        touch(MotionEvent.ACTION_UP, .3f)
        val finalValue = editor.progress
        assertTrue(finalValue < previous)
        release.countDown(); awaitWriter()
        assertEquals(listOf(source.token to finalValue), source.snapshot())
    }

    @Test fun realWorkerChecksDoNotAddTransportReadsToEveryUiMove() {
        val release = blockWorker()
        touch(MotionEvent.ACTION_DOWN, .5f)
        val readsAtDown = source.activeReads + source.sessionReads
        repeat(20) { touch(MotionEvent.ACTION_MOVE, .5f + it / 100f) }
        assertEquals("不能为会话守卫把每个MOVE变成Binder查询", readsAtDown, source.activeReads + source.sessionReads)
        touch(MotionEvent.ACTION_UP, .8f)
        release.countDown(); awaitWriter()
        assertEquals(1, source.writes.size)
    }

    @Test fun cancellationDuringASlowWorkerReadStillPreventsTheWrite() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also { releases.add(it) }
        beginAndMoveAfterBlockingRead(entered, release)
        touch(MotionEvent.ACTION_CANCEL, .8f)
        release.countDown(); awaitWriter()
        assertTrue("实时读取期间取消，也不能在读取返回后继续写入", source.writes.isEmpty())
    }

    private fun beginAndMoveAfterBlockingRead(entered: CountDownLatch, release: CountDownLatch) {
        touch(MotionEvent.ACTION_DOWN, .5f)
        source.beforeActive = {
            if (Thread.currentThread() !== Looper.getMainLooper().thread) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        touch(MotionEvent.ACTION_MOVE, .65f)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
    }

    @Test fun theAppSourceRejectsAQueuedValueAfterTheRealControlBusChangesDevice() {
        val api = UiStatePolishRenderTest.PolishControl()
        val written = mutableListOf<Int>()
        val control = object : SnapshotStrengthControl() {
            override fun isConnected() = true
            override fun getModelNumber() = "A3049"
            override fun getNoiseMode() = NoiseMode.ADAPTIVE
            override fun getConnectedDeviceAddress() = api.address
            override fun getAdaptiveAncStrength() = 50
            override fun setAdaptiveAncStrength(value: Int): Int { written += value; return 0 }
        }
        HpControlBus.attach(control)
        replaceSource(AppAdaptiveStrengthSource)
        val release = blockWorker()
        beginAndMove()
        api.address = "00:00:00:00:00:02"
        release.countDown(); awaitWriter()
        assertTrue(written.isEmpty())
    }

    @Test fun theSettingsSourceRejectsAQueuedValueAfterItsActualEpochChanges() {
        var epoch = 1L
        val written = mutableListOf<Int>()
        val api = object : SnapshotStrengthControl() {
            override fun isConnected() = true
            override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:01"
            override fun getModelNumber() = "A3049"
            override fun getAdaptiveAncStrength() = 50
            override fun setAdaptiveAncStrength(value: Int): Int { written += value; return 0 }
        }
        replaceSource(NativeAdaptiveStrength({ api }, { NoiseMode.ADAPTIVE },
            { epoch to api.connectedDeviceAddress },
            snapshot = { strengthSnapshot(api.connectedDeviceAddress, epoch) }))
        val release = blockWorker()
        beginAndMove()
        assertNotNull("known native readback must produce an actual queued edit",
            IosAdaptiveStrengthControl::class.java.getDeclaredField("writeLatest")
                .apply { isAccessible = true }.get(editor))
        epoch++
        release.countDown(); awaitWriter()
        assertTrue(written.isEmpty())
    }

    @Test fun appQueuedStrengthCannotWriteAcrossAnUndeliveredSameAddressReconnect() {
        val writes = mutableListOf<Int>()
        val control = object : SnapshotStrengthControl() {
            override fun isConnected() = true
            override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:01"
            override fun getModelNumber() = "A3049"
            override fun getNoiseMode() = NoiseMode.ADAPTIVE
            override fun getAdaptiveAncStrength() = 50
            override fun setAdaptiveAncStrength(value: Int): Int { writes += value; return 0 }
        }
        HpControlBus.attach(control)
        replaceSource(AppAdaptiveStrengthSource)
        val release = blockWorker()
        beginAndMove()
        touch(MotionEvent.ACTION_UP, .8f)
        assertNotNull(IosAdaptiveStrengthControl::class.java.getDeclaredField("writeLatest")
            .apply { isAccessible = true }.get(editor))
        control.physicalSession++
        release.countDown(); awaitWriter()
        assertTrue("same address does not authorize the queued physical-session-1 write", writes.isEmpty())

        HpControlBus.notifyChanged()
        replaceSource(AppAdaptiveStrengthSource)
        val replacementRelease = blockWorker()
        beginAndMove()
        touch(MotionEvent.ACTION_UP, .8f)
        replacementRelease.countDown()
        awaitWriter()
        assertEquals("an edit begun after the new snapshot still works", 1, writes.size)
        assertEquals(writes.single(), HpControlBus.displayedAdaptiveStrength().value)
    }

    @Test fun appModeClickKeepsItsDisplayedPhysicalSessionUntilServiceAdmission() {
        val modes = mutableListOf<Int>()
        val control = object : SnapshotStrengthControl() {
            override fun isConnected() = true
            override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:01"
            override fun getModelNumber() = "A3049"
            override fun getNoiseMode() = NoiseMode.ADAPTIVE
            override fun setNoiseMode(mode: Int): Int { modes += mode; return 0 }
        }
        HpControlBus.attach(control)
        control.physicalSession++
        assertNotEquals(0, HpControlBus.selectNoiseMode(NoiseMode.TRANSPARENCY))
        assertTrue(modes.isEmpty())
        HpControlBus.notifyChanged()
        assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
        assertEquals(listOf(NoiseMode.NOISE_CANCELLATION), modes)
    }

    @Test fun oldServiceRejectsScopedEditorsWithoutFallingBackToItsUnscopedSetters() {
        var legacyWrites = 0
        val control = object : SnapshotStrengthControl() {
            override fun isConnected() = true
            override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:01"
            override fun getModelNumber() = "A3049"
            override fun getNoiseMode() = NoiseMode.ADAPTIVE
            override fun getAdaptiveAncStrength() = 50
            override fun setExtendedConfigJson(json: String) = me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
            override fun setAdaptiveAncStrength(value: Int): Int { legacyWrites++; return 0 }
            override fun setNoiseMode(mode: Int): Int { legacyWrites++; return 0 }
        }
        HpControlBus.attach(control)
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED, HpControlBus.selectAdaptiveStrength(75))
        assertEquals(50, HpControlBus.displayedAdaptiveStrength().value)
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED,
            HpControlBus.selectNoiseMode(NoiseMode.TRANSPARENCY))
        assertEquals(0, legacyWrites)
        assertEquals(NoiseMode.ADAPTIVE, HpControlBus.displayedNoiseMode())
    }

    private fun replaceSource(next: AdaptiveStrengthSource) {
        root.removeView(editor)
        editor = IosAdaptiveStrengthControl(controller.get(), next)
        root.addView(editor, FrameLayout.LayoutParams(280, 56))
        layout(); editor.sync()
    }

    @Test fun anOldAppWriteFailureCannotDiscardAReplacementEditorsQueuedKeyboardEdit() {
        lateAppFailure(invalidateSession = false, rejectCurrent = false)
    }

    @Test fun anOldAppWriteFailureCannotRevertAnEditAfterSameAddressReconnection() {
        lateAppFailure(invalidateSession = true, rejectCurrent = false)
    }

    @Test fun aReplacementEditorsOwnFailureStillReturnsToTheKnownValue() {
        lateAppFailure(invalidateSession = false, rejectCurrent = true)
    }

    @Test fun aLateOldApiReadCannotClearTheReplacementEditorsAcceptedValue() {
        lateAppSessionRead(replaceApi = true)
    }

    @Test fun aLateOldAddressReadCannotUndoANewerReadOnTheSameApi() {
        lateAppSessionRead(replaceApi = false)
    }

    @Test fun aLateOldDisconnectedReadCannotClearANewerSameAddressObservation() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also { releases.add(it) }
        val blockOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        val writes = java.util.concurrent.atomic.AtomicInteger()
        HpControlBus.attach(object : SnapshotStrengthControl() {
            override fun isConnected(): Boolean {
                if (Thread.currentThread() !== Looper.getMainLooper().thread &&
                    blockOnce.compareAndSet(true, false)) {
                    // Capture the brief disconnect, but deliver it after the same device reconnects.
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return false
                }
                return true
            }
            override fun getModelNumber() = "A3049"
            override fun getNoiseMode() = NoiseMode.ADAPTIVE
            override fun getAdaptiveAncStrength() = 50
            override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:01"
            override fun setAdaptiveAncStrength(value: Int): Int { writes.incrementAndGet(); return 0 }
        })
        replaceSource(AppAdaptiveStrengthSource)
        val currentSession = HpControlBus.sessionToken()
        writer.execute { AppAdaptiveStrengthSource.session() }
        assertTrue("worker must be awaiting the old disconnected result", entered.await(5, TimeUnit.SECONDS))
        assertEquals("new same-address observation preserves the public token", currentSession, HpControlBus.sessionToken())
        replaceSource(AppAdaptiveStrengthSource)
        val target = editor.progress + 5
        editor.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(target, editor.progress)
        release.countDown(); awaitWriter()
        editor.sync()
        assertEquals("stale disconnect must not invent a session transition", currentSession, HpControlBus.sessionToken())
        assertEquals(target, HpControlBus.displayedAdaptiveStrength().value)
        assertEquals(target, editor.progress)
        assertEquals(1, writes.get())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun aLateOldQueuedValueCannotUseAStaleTokenWhileANewerReadIsPending() {
        val workerEntered = CountDownLatch(1)
        val workerRelease = CountDownLatch(1).also { releases.add(it) }
        val observerEntered = CountDownLatch(1)
        val observerRelease = CountDownLatch(1).also { releases.add(it) }
        val address = java.util.concurrent.atomic.AtomicReference("AA:BB:CC:DD:EE:01")
        val switchOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        val blockWorkerOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        val writes = Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
        HpControlBus.attach(object : SnapshotStrengthControl() {
            override fun isConnected() = true
            override fun getModelNumber() = "A3049"
            override fun getNoiseMode() = NoiseMode.ADAPTIVE
            override fun getAdaptiveAncStrength() = 50
            override fun getConnectedDeviceAddress(): String {
                val captured = address.get()
                if (Thread.currentThread().name == "pending-session-observer") {
                    observerEntered.countDown()
                    check(observerRelease.await(5, TimeUnit.SECONDS))
                } else if (captured == "AA:BB:CC:DD:EE:02" &&
                    Thread.currentThread() !== Looper.getMainLooper().thread &&
                    blockWorkerOnce.compareAndSet(true, false)) {
                    workerEntered.countDown()
                    check(workerRelease.await(5, TimeUnit.SECONDS))
                }
                return captured
            }
            override fun setAdaptiveAncStrength(value: Int): Int {
                writes.add(address.get() to value)
                return 0
            }
        })
        replaceSource(object : AdaptiveStrengthSource by AppAdaptiveStrengthSource {
            override fun active(): Boolean {
                val active = AppAdaptiveStrengthSource.active()
                if (Thread.currentThread() !== Looper.getMainLooper().thread &&
                    switchOnce.compareAndSet(true, false)) address.set("AA:BB:CC:DD:EE:02")
                return active
            }
        })
        beginAndMove()
        assertTrue("worker captured the replacement address", workerEntered.await(5, TimeUnit.SECONDS))
        val observer = Thread({ AppAdaptiveStrengthSource.session() }, "pending-session-observer")
        observer.start()
        try {
            assertTrue("newer observation is still in Binder", observerEntered.await(5, TimeUnit.SECONDS))
            workerRelease.countDown(); awaitWriter()
            assertTrue("a pending read must not hide B and admit the queued A write: $writes", writes.isEmpty())
        } finally {
            observerRelease.countDown()
            observer.join(5_000)
            assertFalse("observer must finish", observer.isAlive)
        }
    }

    private fun lateAppSessionRead(replaceApi: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also { releases.add(it) }
        val blockOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        val address = java.util.concurrent.atomic.AtomicReference("AA:BB:CC:DD:EE:01")
        val oldWrites = java.util.concurrent.atomic.AtomicInteger()
        val newWrites = java.util.concurrent.atomic.AtomicInteger()
        val oldApi = object : SnapshotStrengthControl() {
            override fun isConnected() = true
            override fun getModelNumber() = "A3049"
            override fun getNoiseMode() = NoiseMode.ADAPTIVE
            override fun getAdaptiveAncStrength() = 50
            override fun getConnectedDeviceAddress(): String {
                val captured = address.get()
                if (Thread.currentThread() !== Looper.getMainLooper().thread &&
                    blockOnce.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                return captured
            }
            override fun setAdaptiveAncStrength(value: Int): Int {
                oldWrites.incrementAndGet()
                return 0
            }
        }
        HpControlBus.attach(oldApi)
        replaceSource(AppAdaptiveStrengthSource)
        beginAndMove()
        assertTrue("real worker must be inside the old session read", entered.await(5, TimeUnit.SECONDS))
        if (replaceApi) {
            HpControlBus.attach(object : SnapshotStrengthControl() {
                override fun isConnected() = true
                override fun getModelNumber() = "A3049"
                override fun getNoiseMode() = NoiseMode.ADAPTIVE
                override fun getAdaptiveAncStrength() = 50
                override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:02"
                override fun setAdaptiveAncStrength(value: Int): Int {
                    newWrites.incrementAndGet()
                    return 0
                }
            })
        } else {
            address.set("AA:BB:CC:DD:EE:02")
            HpControlBus.sessionToken() // Newer read commits B on the SAME Binder.
            HpControlBus.notifyChanged() // Supply B's physical snapshot before B becomes editable.
        }
        replaceSource(AppAdaptiveStrengthSource) // Detaches A without waiting for its worker read.
        val currentSession = HpControlBus.sessionToken()
        val target = editor.progress + 5
        editor.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(target, editor.progress)
        release.countDown(); awaitWriter()
        editor.sync()
        assertEquals("stale read must not manufacture two new generations", currentSession, HpControlBus.sessionToken())
        assertEquals("accepted B target must survive late A read", target, HpControlBus.displayedAdaptiveStrength().value)
        assertEquals(target, editor.progress)
        assertEquals(if (replaceApi) 0 else 1, oldWrites.get())
        assertEquals(if (replaceApi) 1 else 0, newWrites.get())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    private fun lateAppFailure(invalidateSession: Boolean, rejectCurrent: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also { releases.add(it) }
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val control = object : SnapshotStrengthControl() {
            override fun isConnected() = true
            override fun getModelNumber() = "A3049"
            override fun getNoiseMode() = NoiseMode.ADAPTIVE
            override fun getConnectedDeviceAddress() = "AA:BB:CC:DD:EE:01"
            override fun getAdaptiveAncStrength() = 50
            override fun setAdaptiveAncStrength(value: Int): Int {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return -4
                }
                return if (rejectCurrent) -4 else 0
            }
        }
        HpControlBus.attach(control)
        replaceSource(AppAdaptiveStrengthSource)
        beginAndMove()
        assertTrue("Old editor must enter the real bus Binder write", entered.await(5, TimeUnit.SECONDS))
        if (invalidateSession) {
            HpControlBus.invalidateSession()
            control.physicalSession++
            HpControlBus.notifyChanged()
        }
        replaceSource(AppAdaptiveStrengthSource)
        val target = editor.progress + 5
        editor.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals("The replacement editor must return before the old write completes", 1, calls.get())
        assertEquals("The new target is local until its queued write is accepted", target, editor.progress)
        val expected = if (rejectCurrent) 50 else target
        release.countDown(); awaitWriter()
        assertEquals(2, calls.get())
        editor.sync()
        assertEquals("Old rejected completion must not erase the newer local choice",
            expected, HpControlBus.displayedAdaptiveStrength().value)
        assertEquals(expected, editor.progress)
        assertEquals(if (rejectCurrent) 1 else 0, ShadowToast.shownToastCount())
    }

    @Test fun aCurrentTransportFailureStopsTheGestureAndReportsOnce() {
        source.beforeWrite = { -4 }
        beginAndMove()
        awaitWriter()
        assertFalse(editor.isDragging)
        assertEquals(1, source.writes.size)
        assertEquals(1, ShadowToast.shownToastCount())
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        awaitWriter()
        assertEquals("失败后采样定时器不重试", 1, source.writes.size)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-notnight-mdpi")
    fun renderCancelledEditorLight() = renderCancelledEditor("light")

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun renderCancelledEditorDark() = renderCancelledEditor("dark")

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
    fun renderCancelledEditorNarrow() = renderCancelledEditor("narrow")

    private fun renderCancelledEditor(name: String) {
        val release = blockWorker()
        val before = capture("strength-$name-before")
        try {
            beginAndMove()
            shadowOf(Looper.getMainLooper()).idleFor(130, TimeUnit.MILLISECONDS)
            capture("strength-$name-drag").recycle()
            touch(MotionEvent.ACTION_CANCEL, .8f)
            release.countDown(); awaitWriter()
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val after = capture("strength-$name-cancelled")
            try { assertTrue("取消后恢复真实值和原有静止外观", before.sameAs(after)) }
            finally { after.recycle() }
            assertEquals(50, editor.progress)
            assertTrue(source.writes.isEmpty())
        } finally { before.recycle() }
    }

    private fun capture(name: String): Bitmap {
        val image = Bitmap.createBitmap(editor.width, editor.height, Bitmap.Config.ARGB_8888)
        editor.draw(Canvas(image))
        System.getenv("HP_RENDER_EVIDENCE_DIR")?.let {
            val file = File(it, "$name.png")
            file.parentFile?.mkdirs()
            assertFalse("Evidence must not overwrite an earlier run: $file", file.exists())
            file.outputStream().use { stream -> assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, stream)) }
        }
        return image
    }

    private fun blockWorker(): CountDownLatch {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1).also { releases.add(it) }
        writer.execute { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        return release
    }

    private fun beginAndMove() {
        touch(MotionEvent.ACTION_DOWN, .5f)
        touch(MotionEvent.ACTION_MOVE, .65f)
        assertTrue(editor.isDragging)
        assertTrue(editor.progress > 50)
    }

    private fun touch(action: Int, x: Float) {
        if (action == MotionEvent.ACTION_DOWN) downAt = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action,
            editor.width * x, editor.height / 2f, 0)
        try { editor.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun awaitWriter() {
        repeat(2) { writer.submit {}.get(5, TimeUnit.SECONDS) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun layout() {
        root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 400, 800)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** IPC seam accepts both old clients and the new scoped command, like the real service. */
    private open class SnapshotStrengthControl : me.hyperpods.bridge.IAirPodsControl.Default() {
        @Volatile var physicalSession = 1L
        @Volatile private var acceptedStrength: Triple<String, Long, Int>? = null
        override fun getUiSnapshot(): android.os.Bundle {
            val snapshot = strengthSnapshot(connectedDeviceAddress, physicalSession)
            val requested = acceptedStrength?.takeIf {
                it.first == snapshot.deviceAddress && it.second == snapshot.sessionId
            }
            return me.hyperpods.bridge.backend.ControlUiSnapshotCodec.encode(if (requested == null) snapshot else
                snapshot.copy(textValues = snapshot.textValues + mapOf(
                    "setting_adaptive_strength_state" to "requested",
                    "setting_adaptive_strength_target" to requested.third.toString())))
        }
        override fun setExtendedConfigJson(json: String): Int {
            val edit = org.json.JSONObject(json)
            if (edit.getLong("session") != physicalSession ||
                edit.getString("address") != connectedDeviceAddress) return me.hyperpods.bridge.AirPodsResult.ERR_NOT_READY
            return when (edit.getString("schema")) {
                "hyperpods.strength.v1" -> setAdaptiveAncStrength(edit.getInt("target")).also { result ->
                    // The real settings controller exposes accepted targets to every reader.
                    // Keep the race fixture's snapshot truthful while preserving its blocked
                    // transport and late-error assertions.
                    if (result == 0 && edit.getLong("session") == physicalSession &&
                        edit.getString("address") == connectedDeviceAddress)
                        acceptedStrength = Triple(connectedDeviceAddress, physicalSession, edit.getInt("target"))
                }
                "hyperpods.mode.v1" -> setNoiseMode(edit.getInt("mode"))
                else -> me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
            }
        }
    }

    private companion object {
        fun strengthSnapshot(address: String, session: Long) =
            me.hyperpods.bridge.backend.ControlUiSnapshot(session, 1, address, true, 0,
                textValues = mapOf("model_number" to "A3049",
                    "setting_adaptive_strength_state" to "confirmed",
                    "setting_adaptive_strength_confirmed" to "50"),
                intValues = mapOf("noise_mode" to NoiseMode.ADAPTIVE, "adaptive_strength" to 50))
    }

    private class RecordingSource : AdaptiveStrengthSource {
        @Volatile var available = true
        @Volatile var progress = 50
        @Volatile var token = 1L to "device-A"
        @Volatile var beforeWrite: ((Int) -> Int)? = null
        @Volatile var beforeActive: (() -> Unit)? = null
        @Volatile var activeReads = 0
        @Volatile var sessionReads = 0
        val writes = Collections.synchronizedList(mutableListOf<Pair<Pair<Long, String>, Int>>())
        override fun active(): Boolean { activeReads++; beforeActive?.invoke(); return available }
        override fun value() = progress
        override fun session(): Pair<Long, String> { sessionReads++; return token }
        override fun write(value: Int): Int {
            val result = beforeWrite?.invoke(value) ?: 0
            writes.add(token to value)
            if (result == 0) progress = value
            return result
        }
        fun snapshot() = synchronized(writes) { writes.toList() }
    }
}
