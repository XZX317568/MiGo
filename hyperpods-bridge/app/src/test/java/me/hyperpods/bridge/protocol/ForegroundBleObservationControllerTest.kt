package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test

class ForegroundBleObservationControllerTest {
    @Before fun resetStore() { AppBleBatteryStore.clear() }
    @After fun cleanupStore() { AppBleBatteryStore.clear() }

    private class Clock : BleObservationScheduler {
        data class Job(val at: Long, val block: () -> Unit, var cancelled: Boolean = false)
        var now = 1000L
        val jobs = mutableListOf<Job>()
        override fun nowMs() = now
        override fun after(delayMs: Long, task: () -> Unit): BleObservationCancellation {
            val job = Job(now + delayMs, task)
            jobs += job
            return BleObservationCancellation { job.cancelled = true }
        }
        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = jobs.filter { !it.cancelled && it.at <= end }.minByOrNull { it.at } ?: break
                now = next.at; next.cancelled = true; next.block()
            }
            now = end
        }
        fun pending() = jobs.count { !it.cancelled }
    }
    private class Scanner : BleObservationScanner {
        val listeners = mutableListOf<BleObservationScanner.Listener>()
        var stops = 0
        var throwPermission = false
        var failSynchronously = false
        override fun start(listener: BleObservationScanner.Listener): BleObservationCancellation {
            listeners += listener
            if (throwPermission) throw SecurityException()
            if (failSynchronously) listener.failed()
            return BleObservationCancellation { stops++ }
        }
    }
    private class Fixture(changed: (BleObservationState) -> Unit = {}) {
        val target = "AA:BB:CC:DD:EE:FF"
        val clock = Clock()
        val scanner = Scanner()
        var blocked: BleObservationReason? = null
        var hasIdentity = true
        var identityFails = false
        val updates = mutableListOf<BleObservationState>()
        val controller = ForegroundBleObservationController(scanner, clock, { blocked }, { selected ->
            if (identityFails) error("identity storage unavailable")
            if (!hasIdentity) null else BleObservationIdentity.fromPairedTarget(selected, target, true,
                "ec0234a357c8ad05341010a60a397d9b".chunked(2).map { it.toInt(16).toByte() }
                    .toByteArray().reversedArray())
        }, { updates += it; changed(it) })
        init { controller.setTarget(target) }
        fun begin() = controller.setForeground(true)
        fun emit(listener: Int = scanner.listeners.lastIndex, address: String = "70:81:94:0D:FB:AA",
            at: Long = clock.now, level: Int = 7) {
            scanner.listeners[listener].result(address, ByteArray(27).apply {
                this[0] = 7; this[1] = 0x19; this[2] = 1; this[5] = 0x20
                this[6] = (0x80 or level).toByte(); this[7] = 6
            }, at)
        }
    }

    @Test fun foregroundEntryRunsOneBoundedWindowAndDoesNotRetry() {
        val f = Fixture(); f.begin()
        assertEquals(1, f.scanner.listeners.size)
        f.clock.advance(ForegroundBleObservationController.SCAN_WINDOW_MS)
        assertFalse(f.controller.snapshot().scanning)
        assertEquals(BleObservationReason.TIMEOUT, f.controller.snapshot().reason)
        assertEquals(1, f.scanner.stops)
        assertEquals(0, f.clock.pending())
        f.clock.advance(60_000)
        assertEquals(1, f.scanner.listeners.size)
    }

    @Test fun refreshAndRepeatedForegroundSignalDoNotExtendAnActiveWindow() {
        val f = Fixture(); f.begin(); f.clock.advance(6000)
        f.controller.refresh(); f.controller.setForeground(true)
        f.clock.advance(6000)
        assertFalse(f.controller.snapshot().scanning)
        assertEquals(1, f.scanner.listeners.size)
    }

    @Test fun refreshAfterTimeoutIsExplicitAndBackgroundRefreshIsInert() {
        val f = Fixture(); f.begin(); f.clock.advance(12_000)
        f.controller.refresh()
        assertEquals(2, f.scanner.listeners.size)
        f.controller.setForeground(false); f.clock.advance(12_000); f.controller.refresh()
        assertEquals(2, f.scanner.listeners.size)
        assertEquals(0, f.clock.pending())
    }

    @Test fun leavingForegroundStopsAndDiscardsLateResults() {
        val f = Fixture(); f.begin(); f.controller.setForeground(false); f.emit()
        assertEquals(1, f.scanner.stops)
        assertNull(f.controller.snapshot().reading)
        assertEquals(BleObservationReason.LEFT_FOREGROUND, f.controller.snapshot().reason)
        assertEquals(0, f.clock.pending())
    }

    @Test fun cancelledRoundCannotRestartFromCallbacksOrRepeatedVisibility() {
        val f = Fixture(); f.begin(); f.controller.cancel(); f.emit()
        f.controller.setForeground(true); f.clock.advance(60_000)
        assertEquals(1, f.scanner.listeners.size)
        assertEquals(BleObservationReason.CANCELLED, f.controller.snapshot().reason)
        assertNull(f.controller.snapshot().reading)
    }

    @Test fun targetChangeStopsAndClearsBothReadingAndIdentityEvidence() {
        val f = Fixture(); f.begin(); f.emit()
        assertNotNull(f.controller.snapshot().reading)
        f.controller.setTarget("BB:BB:CC:DD:EE:FF"); f.emit()
        assertEquals(1, f.scanner.stops)
        assertNull(f.controller.snapshot().reading)
        assertFalse(f.controller.snapshot().identityAvailable)
        assertEquals(1, f.scanner.listeners.size)
        assertEquals(BleObservationReason.TARGET_CHANGED, f.controller.snapshot().reason)
    }

    @Test fun permissionLossStopsWithinTheActiveWatchdogAndClearsTheReading() {
        val f = Fixture(); f.begin(); f.emit(); f.blocked = BleObservationReason.PERMISSION
        f.clock.advance(1000)
        assertEquals(BleObservationReason.PERMISSION, f.controller.snapshot().reason)
        assertNull(f.controller.snapshot().reading)
        assertEquals(1, f.scanner.stops)
        assertEquals(0, f.clock.pending())
    }

    @Test fun aResultCannotSlipThroughAfterPermissionRevocation() {
        val f = Fixture(); f.begin(); f.blocked = BleObservationReason.PERMISSION; f.emit()
        assertNull(f.controller.snapshot().reading)
        assertFalse(f.controller.snapshot().scanning)
    }

    @Test fun bluetoothOffUnpairingAndLocationOffStopTheSameWay() {
        for (reason in listOf(BleObservationReason.BLUETOOTH_OFF, BleObservationReason.NOT_PAIRED,
            BleObservationReason.LOCATION_OFF)) {
            val f = Fixture(); f.begin(); f.emit(); f.blocked = reason; f.controller.recheckAccess()
            assertEquals(reason, f.controller.snapshot().reason)
            assertNull(f.controller.snapshot().reading)
            assertEquals(1, f.scanner.stops)
        }
    }

    @Test fun blockedEntryDoesNotScanOrRequestPermissionItself() {
        val f = Fixture(); f.blocked = BleObservationReason.PERMISSION; f.begin()
        assertTrue(f.scanner.listeners.isEmpty())
        assertEquals(0, f.clock.pending())
        f.blocked = null; f.controller.recheckAccess()
        assertTrue(f.scanner.listeners.isEmpty())
        f.controller.refresh()
        assertEquals(1, f.scanner.listeners.size)
    }

    @Test fun unknownIdentityAndNeighbourOnlyChangeDetectionStatus() {
        val f = Fixture(); f.hasIdentity = false; f.begin(); f.emit()
        assertTrue(f.controller.snapshot().nearbyDetected)
        assertNull(f.controller.snapshot().reading)
        val owned = Fixture(); owned.begin(); owned.emit(address = "70:81:94:0D:FB:AB")
        assertTrue(owned.controller.snapshot().nearbyDetected)
        assertNull(owned.controller.snapshot().reading)
    }

    @Test fun unavailableIdentityStorageDegradesToDetectionWithoutCrashing() {
        val f = Fixture(); f.identityFails = true; f.begin(); f.emit()
        assertFalse(f.controller.snapshot().identityAvailable)
        assertTrue(f.controller.snapshot().nearbyDetected)
        assertNull(f.controller.snapshot().reading)
    }

    @Test fun acceptedReadingDoesNotGetRefreshedByOldOrNeighbourAds() {
        val f = Fixture(); f.begin(); f.clock.advance(100); f.emit()
        val reading = f.controller.snapshot().reading
        assertNotNull(reading)
        f.clock.advance(100); f.emit(at = 1000, level = 1)
        f.emit(address = "70:81:94:0D:FB:AB", level = 2)
        assertEquals(reading, f.controller.snapshot().reading)
    }

    @Test fun previousRunCallbacksCannotOverwriteNewRunData() {
        val f = Fixture(); f.begin(); f.clock.advance(12_000); f.controller.refresh()
        f.emit(listener = 1, level = 3)
        f.clock.advance(100); f.emit(listener = 0, level = 9)
        assertEquals(30, f.controller.snapshot().reading!!.battery.left.level)
        f.scanner.listeners[0].failed()
        assertTrue(f.controller.snapshot().scanning)
    }

    @Test fun scanFailureAndPermissionExceptionReleaseTimersWithoutRetry() {
        val f = Fixture(); f.scanner.throwPermission = true; f.begin()
        assertEquals(BleObservationReason.PERMISSION, f.controller.snapshot().reason)
        assertEquals(0, f.clock.pending())
        val failed = Fixture(); failed.scanner.failSynchronously = true; failed.begin()
        assertEquals(BleObservationReason.SCAN_FAILED, failed.controller.snapshot().reason)
        assertEquals(1, failed.scanner.stops)
        assertEquals(0, failed.clock.pending())
    }

    @Test fun rapidCancelRefreshIsRateLimitedWithoutSchedulingAutomaticRetry() {
        val f = Fixture(); f.begin(); f.controller.cancel(); f.controller.refresh()
        assertEquals(BleObservationReason.RATE_LIMITED, f.controller.snapshot().reason)
        assertEquals(1, f.scanner.listeners.size)
        assertEquals(0, f.clock.pending())
        f.clock.advance(10_000); assertEquals(1, f.scanner.listeners.size)
        f.controller.refresh(); assertEquals(2, f.scanner.listeners.size)
    }

    @Test fun platformThrottleAndUnsupportedReasonsRemainActionableWithoutRetry() {
        for (reason in listOf(BleObservationReason.RATE_LIMITED, BleObservationReason.UNSUPPORTED)) {
            val f = Fixture(); f.begin(); f.scanner.listeners.last().failed(reason)
            assertEquals(reason, f.controller.snapshot().reason)
            assertFalse(f.controller.snapshot().scanning)
            assertEquals(1, f.scanner.stops)
            assertEquals(0, f.clock.pending())
            f.clock.advance(60_000)
            assertEquals(1, f.scanner.listeners.size)
        }
    }

    @Test fun closeStopsOnceAndMakesEveryTriggerInert() {
        val f = Fixture(); f.begin(); f.emit(); f.controller.close(); f.controller.close()
        f.clock.advance(12_000); f.controller.refresh(); f.controller.setForeground(true)
        f.controller.setTarget(f.target); f.emit()
        assertEquals(1, f.scanner.stops)
        assertEquals(1, f.scanner.listeners.size)
        assertNull(f.controller.snapshot().reading)
        assertEquals(0, f.clock.pending())
    }

    @Test fun observationExpiresWithoutChangingItsTimestamp() {
        val f = Fixture(); f.begin(); f.emit(); f.clock.advance(BatteryFreshness.STALE_AFTER_MS + 1)
        assertNull(f.controller.snapshot().reading)
        assertEquals(1, f.scanner.listeners.size)
    }

    @Test fun oldPageLeavingAndClosingCannotOverwriteOrClearNewPagesReading() {
        val a = Fixture(AppBleBatteryStore::update); a.begin(); a.emit(level = 6)
        val b = Fixture(AppBleBatteryStore::update); b.clock.now = 2000; b.begin(); b.emit(level = 8)
        assertNotSame(a.controller.snapshot().observerId, b.controller.snapshot().observerId)
        a.controller.setForeground(false)
        assertEquals(80, AppBleBatteryStore.fallback(a.target, 2000, false)?.battery?.left?.level)
        a.controller.close()
        assertEquals(80, AppBleBatteryStore.fallback(a.target, 2000, false)?.battery?.left?.level)
        b.controller.close()
        assertNull(AppBleBatteryStore.fallback(a.target, 2000, false))
    }

    @Test fun delayedActivePageCallbackCannotRegressAnotherPagesSharedSample() {
        val a = Fixture(AppBleBatteryStore::update); a.begin()
        val b = Fixture(AppBleBatteryStore::update); b.clock.now = 2000; b.begin(); b.emit(level = 8)
        a.clock.now = 2000; a.emit(at = 1000, level = 6)
        assertEquals(60, a.controller.snapshot().reading?.battery?.left?.level)
        assertEquals(80, AppBleBatteryStore.fallback(a.target, 2000, false)?.battery?.left?.level)
    }

    @Test fun ownerTargetChangeAndPermissionRevocationStillClearSharedReading() {
        val changed = Fixture(AppBleBatteryStore::update); changed.begin(); changed.emit()
        val observer = changed.controller.snapshot().observerId
        changed.controller.setTarget("BB:BB:CC:DD:EE:FF")
        assertSame(observer, changed.controller.snapshot().observerId)
        assertNull(AppBleBatteryStore.fallback(changed.target, 1000, false))
        val revoked = Fixture(AppBleBatteryStore::update); revoked.begin(); revoked.emit()
        revoked.blocked = BleObservationReason.PERMISSION; revoked.controller.recheckAccess()
        assertNull(AppBleBatteryStore.fallback(revoked.target, 1000, false))
    }

    @Test fun observerOwnershipSurvivesTimeoutAndRefreshUntilClose() {
        val f = Fixture(AppBleBatteryStore::update); f.begin(); f.emit()
        val observer = f.controller.snapshot().observerId
        f.clock.advance(ForegroundBleObservationController.SCAN_WINDOW_MS)
        f.controller.refresh()
        assertSame(observer, f.controller.snapshot().observerId)
        assertNotNull(AppBleBatteryStore.fallback(f.target, f.clock.now, false))
        f.controller.close()
        assertNull(AppBleBatteryStore.fallback(f.target, f.clock.now, false))
    }
}
