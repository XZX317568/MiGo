package me.hyperpods.bridge.service

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.RemoteCallbackList
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import me.hyperpods.bridge.IAirPodsCallback
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.AppBatterySnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.BatteryFreshness
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.protocol.FastConnectBattery
import me.hyperpods.bridge.ui.AppBatteryState
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [ServiceReliabilityReplayTest.Notifications::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ServiceReliabilityReplayTest {
    @Implements(NotificationManager::class)
    class Notifications : ShadowNotificationManager() {
        private val batteryCalls = AtomicInteger()
        val batteryAttempts get() = batteryCalls.get()
        private val serviceCalls = AtomicInteger()
        val serviceAttempts get() = serviceCalls.get()
        var nextFailure: RuntimeException? = null
        var beforeBatteryNotify: (() -> Unit)? = null
        var beforeServiceNotify: (() -> Unit)? = null

        @Implementation
        override fun notify(tag: String?, id: Int, notification: Notification) {
            if (id == SERVICE_NOTIFICATION) {
                serviceCalls.incrementAndGet()
                beforeServiceNotify?.invoke()
            }
            if (id == BATTERY_NOTIFICATION) {
                batteryCalls.incrementAndGet()
                beforeBatteryNotify?.invoke()
                nextFailure?.let { nextFailure = null; throw it }
            }
            super.notify(tag, id, notification)
        }
    }

    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Before fun resetState() {
        me.hyperpods.bridge.SystemHostFixture.install(context, "com.android.settings")
        me.hyperpods.bridge.xposed.SupportLeaseFixture.resetPublisher(context)
        FastConnectBattery.forget()
        context.getSharedPreferences("hyperpods_alerts", 0).edit().clear().commit()
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
    }

    @Test fun visibilityUsesLatestOwnersAfterShowHideAndCallbackDeathInterleave() {
        Fixture().use { f ->
            val callback = callback()
            f.binder.registerCallback(callback)
            val gateLock = requireNotNull(f.gate.javaClass.getDeclaredField("lock").read(f.gate))
            val failure = AtomicReference<Throwable?>()
            val show = Thread {
                try { f.binder.notifyUiSurfaceOwned(callback, true) }
                catch (error: Throwable) { failure.set(error) }
            }.apply { isDaemon = true }
            try {
                synchronized(gateLock) {
                    show.start()
                    // Before the fix, the show transaction captures true and blocks on the
                    // backend gate. With queued publication it finishes without taking it.
                    fun waitingAtGate() = show.state == Thread.State.BLOCKED && show.stackTrace.any {
                        it.className == BackendLifecycleGate::class.java.name && it.methodName == "acquireExisting"
                    }
                    var waits = 0
                    while (!waitingAtGate() && show.state != Thread.State.TERMINATED && waits++ < 200) {
                        show.join(10)
                    }
                    assertTrue("show did not reach publication", waitingAtGate() || show.state == Thread.State.TERMINATED)
                    f.binder.notifyUiSurfaceOwned(callback, false)
                    f.callbacks.onCallbackDied(callback, Binder.getCallingUid())
                }
            } finally { show.join(2_000) }
            assertFalse("show transaction did not finish", show.isAlive)
            failure.get()?.let { throw AssertionError("show transaction failed", it) }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(f.visibility.isNotEmpty())
            assertFalse("a delayed show must not resurrect the dead page", f.visibility.last())
        }
    }

    @Test fun destroyedServiceDiscardsQueuedVisibilityPublication() {
        Fixture().use { f ->
            val callback = callback()
            f.binder.registerCallback(callback)
            f.binder.notifyUiSurfaceOwned(callback, true)
            f.service.javaClass.getDeclaredField("destroyed").write(f.service, true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("destroyed services must not publish queued owner state", f.visibility.isEmpty())
        }
    }

    @Test fun batteryAndUiRefreshLeaveMainFreeWhileProtocolWriterHoldsLock() {
        Fixture().use { f ->
            val bus = me.hyperpods.bridge.ui.HpControlBus
            val lock = me.hyperpods.bridge.protocol.SessionState().pendingControls
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pending = CountDownLatch(2)
            var painted = false
            var marked = false
            val writer = kotlin.concurrent.thread {
                synchronized(lock) {
                    held.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            assertTrue(held.await(2, TimeUnit.SECONDS))
            f.beforeSnapshot = { pending.countDown(); synchronized(lock) {} }
            shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
            try {
                bus.attach(f.binder, live = true)
                bus.refreshBound(this) { painted = true }
                f.tick.run()
                Handler(Looper.getMainLooper()).post { marked = writer.isAlive }
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(pending.await(2, TimeUnit.SECONDS))
                assertTrue(marked)
                assertFalse(painted)
                bus.attach(null)
                f.bumpEpoch()
            } finally {
                release.countDown()
                writer.join(2000)
                bus.attach(null)
            }
            f.service.awaitStateReader()
            assertFalse(painted)
            assertTrue(f.visible().isEmpty())
        }
    }

    @Test fun chargingTickSharesOneObservationAndPreservesItsScreenAndConnectionGates() {
        Fixture().use { f ->
            val power = shadowOf(context.getSystemService(PowerManager::class.java))
            power.setIsInteractive(true)
            val before = f.snapshotReads.get()
            f.notifications.beforeServiceNotify = { f.left = 80; f.leftCharging = true }
            f.runTick()
            assertEquals("one read across all five publishers", before + 1, f.snapshotReads.get())
            assertBatteryBroadcast(listOf(18, 70, 55), false)
            assertEquals(setOf(LowBatteryAlert.LEFT), f.visible())
            assertSettingsCharging(false)
            f.notifications.beforeServiceNotify = null
            f.runTick()
            assertEquals(before + 2, f.snapshotReads.get())
            assertEquals(80, shadowOf(context).broadcastIntents.last {
                it.action == AirPodsControlService.ACTION_STATE_CHANGED
            }.getIntExtra(AirPodsControlService.EXTRA_BATTERY_LEFT, -1))
            assertTrue(f.visible().isEmpty())
            power.setIsInteractive(false)
            f.runTick()
            assertEquals("screen off does not capture", before + 2, f.snapshotReads.get())
            power.setIsInteractive(true)
            f.connected = false
            f.runTick()
            assertEquals("disconnected does not capture", before + 2, f.snapshotReads.get())
        }
    }

    @Test fun chargingTickWithdrawsExpiredBatteryWithoutAnotherBackendEvent() {
        Fixture().use { f ->
            f.refresh()
            assertNotNull(f.notification())
            ShadowSystemClock.advanceBy(Duration.ofMillis(BatteryFreshness.STALE_AFTER_MS + 1))
            f.renewSupport() // Authorization is fresh; only the battery reading has expired.
            f.runTick()
            assertNull(f.notification())
            assertEquals(emptySet<Int>(), f.visible())
            assertEquals(setOf(LowBatteryAlert.LEFT), f.shown())
        }
    }

    @Test fun earbudBatteryNotificationUpdatesAtTwentyTenAndFivePercentOnly() {
        Fixture().use { f ->
            val before = f.notifications.batteryAttempts
            f.left = 20
            f.refresh()
            assertEquals(before + 1, f.notifications.batteryAttempts)
            assertTrue(requireNotNull(f.text()).contains("20%"))
            assertEquals(20, f.thresholds()[LowBatteryAlert.LEFT])

            f.left = 18
            f.refresh()
            assertEquals("same 20% tier must not repeat", before + 1, f.notifications.batteryAttempts)
            assertTrue(requireNotNull(f.text()).contains("20%"))

            f.left = 10
            f.refresh()
            assertEquals(before + 2, f.notifications.batteryAttempts)
            assertTrue(requireNotNull(f.text()).contains("10%"))
            assertEquals(10, f.thresholds()[LowBatteryAlert.LEFT])

            f.left = 5
            f.refresh()
            assertEquals(before + 3, f.notifications.batteryAttempts)
            assertTrue(requireNotNull(f.text()).contains("5%"))
            assertEquals(5, f.thresholds()[LowBatteryAlert.LEFT])

            f.left = 4
            f.refresh()
            assertEquals("same 5% tier must not repeat", before + 3, f.notifications.batteryAttempts)
        }
    }

    @Test fun ticksStopRepublishingExpiredBatteryAndChargingThenAcceptANewReading() {
        Fixture().use { f ->
            val appState = AppBatteryState().apply { beginRequest("battery-expiry") }
            f.leftCharging = true; f.rightCharging = true; f.caseCharging = true
            f.request("battery-expiry")
            acceptBatteryBroadcast(appState, assertBatteryBroadcast(listOf(18, 70, 55), true))
            f.runTick()
            acceptBatteryBroadcast(appState, assertBatteryBroadcast(listOf(18, 70, 55), true))
            assertSettingsCharging(true)
            ShadowSystemClock.advanceBy(Duration.ofMillis(BatteryFreshness.STALE_AFTER_MS + 1))
            f.renewSupport()
            repeat(2) {
                f.runTick()
                acceptBatteryBroadcast(appState, assertBatteryBroadcast(listOf(-1, -1, -1), false))
                assertEquals(AppBatterySnapshot.Slot(), appState.snapshot.left)
                assertEquals(AppBatterySnapshot.Slot(), appState.snapshot.right)
                assertEquals(AppBatterySnapshot.Slot(), appState.snapshot.case)
                assertSettingsCharging(false)
            }
            f.readingAt = SystemClock.elapsedRealtime(); f.batterySequence++
            f.left = 42; f.right = 63; f.caseLevel = 81
            f.runTick()
            acceptBatteryBroadcast(appState, assertBatteryBroadcast(listOf(42, 63, 81), true, sequence = 5L))
            assertEquals(AppBatterySnapshot.Slot(42, true), appState.snapshot.left)
            assertEquals(AppBatterySnapshot.Slot(63, true), appState.snapshot.right)
            assertEquals(AppBatterySnapshot.Slot(81, true), appState.snapshot.case)
            assertSettingsCharging(true)
        }
    }

    private fun acceptBatteryBroadcast(state: AppBatteryState, intent: Intent) {
        fun slot(level: String, charging: String) = AppBatterySnapshot.Slot(
            intent.getIntExtra(level, -1), intent.getBooleanExtra(charging, false))
        val report = AppBatterySnapshot(
            intent.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SESSION, 0),
            intent.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SEQUENCE, 0),
            slot(AirPodsControlService.EXTRA_BATTERY_LEFT, AirPodsControlService.EXTRA_CHARGING_LEFT),
            slot(AirPodsControlService.EXTRA_BATTERY_RIGHT, AirPodsControlService.EXTRA_CHARGING_RIGHT),
            slot(AirPodsControlService.EXTRA_BATTERY_CASE, AirPodsControlService.EXTRA_CHARGING_CASE))
        assertFalse("expiry must keep the physical session", state.hasNewPhysicalSession(report))
        assertTrue("same-sequence expiry must clear the App snapshot",
            state.accept(intent.getStringExtra(AirPodsControlService.EXTRA_APP_STATE_REQUEST), report))
        assertEquals(report, state.snapshot)
    }

    @Test fun firstRequestAfterBatteryExpiryKeepsCorrelationAndStrengthButNoOldBattery() {
        Fixture().use { f ->
            f.leftCharging = true
            ShadowSystemClock.advanceBy(Duration.ofMillis(BatteryFreshness.STALE_AFTER_MS + 1))
            f.renewSupport()
            f.request("opened-after-expiry")
            val reply = assertBatteryBroadcast(listOf(-1, -1, -1), false)
            assertEquals("opened-after-expiry", reply.getStringExtra(AirPodsControlService.EXTRA_APP_STATE_REQUEST))
            assertEquals(SESSION, reply.getLongExtra(AirPodsControlService.EXTRA_STRENGTH_SESSION, -1L))
            assertEquals(10L, reply.getLongExtra(AirPodsControlService.EXTRA_STRENGTH_SEQUENCE, -1L))
            assertEquals(123L, reply.getLongExtra(AirPodsControlService.EXTRA_STRENGTH_OBSERVED_AT, -1L))
            assertEquals(65, reply.getIntExtra(AirPodsControlService.EXTRA_STRENGTH_VALUE, -1))
        }
    }

    @Test fun missingOrFutureBatteryReadingDoesNotAcquireFreshnessFromPublication() {
        Fixture().use { f ->
            f.leftCharging = true; f.rightCharging = true; f.caseCharging = true
            for (readingAt in listOf(0L, SystemClock.elapsedRealtime() + 60_001L)) {
                f.readingAt = readingAt
                f.runTick()
                assertBatteryBroadcast(listOf(-1, -1, -1), false)
                assertSettingsCharging(false)
            }
        }
    }

    private fun assertBatteryBroadcast(levels: List<Int>, charging: Boolean, sequence: Long = 4L): Intent {
        val intent = shadowOf(context).broadcastIntents.last {
            it.action == AirPodsControlService.ACTION_STATE_CHANGED && it.`package` == context.packageName
        }
        assertEquals(ADDRESS, intent.getStringExtra(AirPodsControlService.EXTRA_DEVICE_ADDRESS))
        assertEquals(SESSION, intent.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SESSION, -1L))
        assertEquals(sequence, intent.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SEQUENCE, -1L))
        assertEquals(levels, listOf(AirPodsControlService.EXTRA_BATTERY_LEFT,
            AirPodsControlService.EXTRA_BATTERY_RIGHT, AirPodsControlService.EXTRA_BATTERY_CASE)
            .map { intent.getIntExtra(it, -999) })
        assertCharging(intent, charging)
        return intent
    }

    private fun assertSettingsCharging(charging: Boolean) {
        val intent = shadowOf(context).broadcastIntents.last {
            it.action == AirPodsControlService.ACTION_CHARGING_STATE && it.`package` == "com.android.settings"
        }
        assertEquals(ADDRESS, intent.getStringExtra(AirPodsControlService.EXTRA_DEVICE_ADDRESS))
        assertCharging(intent, charging)
    }

    private fun assertCharging(intent: Intent, charging: Boolean) {
        for (key in listOf(AirPodsControlService.EXTRA_CHARGING_LEFT,
            AirPodsControlService.EXTRA_CHARGING_RIGHT, AirPodsControlService.EXTRA_CHARGING_CASE)) {
            assertTrue("missing $key", intent.hasExtra(key))
            assertEquals(key, charging, intent.getBooleanExtra(key, !charging))
        }
    }

    @Test fun screenOnRunsExpiryRefreshImmediately() {
        Fixture().use { f ->
            f.invoke("registerScreenStateReceiver")
            f.refresh()
            shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(false)
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            shadowOf(Looper.getMainLooper()).idle()
            ShadowSystemClock.advanceBy(Duration.ofMillis(BatteryFreshness.STALE_AFTER_MS + 1))
            f.renewSupport()
            assertNotNull(f.notification())
            shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            shadowOf(Looper.getMainLooper()).idle()
            f.service.awaitStateReader()
            assertNull("screen-on must not wait for the next periodic tick", f.notification())
            assertEquals(emptySet<Int>(), f.visible())
        }
    }

    @Test fun deniedNotificationPermissionRemainsRetryableAfterPermissionReturns() {
        Fixture().use { f ->
            f.notifications.setNotificationsEnabled(false)
            f.refresh()
            f.assertUndelivered()
            assertEquals(0, f.notifications.batteryAttempts)
            f.notifications.setNotificationsEnabled(true)
            f.refresh()
            f.assertLeftDelivered()
            assertEquals(1, f.notifications.batteryAttempts)
        }
    }

    @Test fun blockedBatteryChannelRemainsRetryableAfterChannelReturns() {
        Fixture().use { f ->
            f.manager.createNotificationChannel(NotificationChannel(AirPodsControlService.LOW_BATTERY_CHANNEL_ID,
                "battery", NotificationManager.IMPORTANCE_NONE))
            f.refresh()
            f.assertUndelivered()
            assertEquals(0, f.notifications.batteryAttempts)
            // A user changes the existing channel; creating it again cannot raise importance.
            f.manager.getNotificationChannel(AirPodsControlService.LOW_BATTERY_CHANNEL_ID)
                .importance = NotificationManager.IMPORTANCE_LOW
            f.refresh()
            f.assertLeftDelivered()
            assertEquals(1, f.notifications.batteryAttempts)
        }
    }

    @Test fun notificationExceptionDoesNotCommitMemoryAndSuccessfulRetryStaysDismissed() {
        Fixture().use { f ->
            f.notifications.nextFailure = SecurityException("permission changed during notify")
            f.refresh()
            f.assertUndelivered()
            assertEquals(1, f.notifications.batteryAttempts)
            f.refresh()
            f.assertLeftDelivered()
            assertEquals(2, f.notifications.batteryAttempts)
            f.manager.cancel(BATTERY_NOTIFICATION) // The user swipes away the successful alert.
            f.left = 17
            f.refresh()
            assertNull(f.notification())
            assertEquals(setOf(LowBatteryAlert.LEFT), f.persisted())
            assertEquals("same low cycle must stay dismissed", 2, f.notifications.batteryAttempts)
        }
    }

    @Test fun failedSecondBudAlertPreservesOnlyPreviouslySuccessfulDelivery() {
        Fixture().use { f ->
            f.refresh()
            f.assertLeftDelivered()
            val priorText = f.text()
            f.right = 19
            f.notifications.nextFailure = IllegalStateException("notification service unavailable")
            f.refresh()
            assertEquals(setOf(LowBatteryAlert.LEFT), f.shown())
            assertEquals(setOf(LowBatteryAlert.LEFT), f.visible())
            assertEquals(setOf(LowBatteryAlert.LEFT), f.persisted())
            assertEquals(priorText, f.text())
            f.refresh()
            assertEquals(setOf(LowBatteryAlert.LEFT, LowBatteryAlert.RIGHT), f.shown())
            assertEquals(f.shown(), f.visible())
            assertEquals(f.shown(), f.persisted())
            assertNotEquals(priorText, f.text())
            assertEquals(3, f.notifications.batteryAttempts)
        }
    }

    @Test fun chargingUnknownAndRecoveryKeepTheExistingLowBatteryCycleRules() {
        Fixture().use { f ->
            f.refresh()
            f.leftCharging = true
            f.refresh()
            assertNull(f.notification())
            assertEquals(setOf(LowBatteryAlert.LEFT), f.persisted())
            f.leftCharging = false
            f.left = -1
            f.refresh()
            assertNull(f.notification())
            assertEquals(setOf(LowBatteryAlert.LEFT), f.persisted())
            f.left = 24
            f.refresh()
            f.assertLeftDelivered()
            f.left = 26
            f.refresh()
            f.assertUndelivered()
            f.left = 20
            f.refresh()
            f.assertLeftDelivered()
        }
    }

    @Test fun failedReplacementStillEndsARecoveredBudsCycle() {
        Fixture().use { f ->
            f.refresh()
            val originalText = f.text()
            f.left = 26
            f.right = 19
            f.notifications.nextFailure = IllegalStateException("notification service unavailable")
            f.refresh()
            assertEquals(emptySet<Int>(), f.shown())
            assertEquals(emptySet<Int>(), f.persisted())
            f.left = 20
            f.right = 70
            f.refresh()
            f.assertLeftDelivered()
            assertEquals(originalText, f.text())
            assertEquals("the new low cycle may reuse the old text", 3, f.notifications.batteryAttempts)
        }
    }

    @Test fun concurrentRefreshWaitsForTheSuccessfulSendBeforeEvaluatingAgain() {
        refreshWhileSending(recovered = false)
    }

    @Test fun concurrentRecoveryWinsAfterTheEarlierLowNotificationCompletes() {
        refreshWhileSending(recovered = true)
    }

    private fun refreshWhileSending(recovered: Boolean) {
        Fixture().use { f ->
            val sending = CountDownLatch(1)
            val releaseSend = CountDownLatch(1)
            val secondStarted = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            f.notifications.beforeBatteryNotify = {
                sending.countDown()
                check(releaseSend.await(5, TimeUnit.SECONDS)) { "notification was not released" }
            }
            fun refresh() {
                try { f.refresh() }
                catch (error: Throwable) { failure.compareAndSet(null, error) }
            }
            val first = Thread { refresh() }.apply { isDaemon = true }
            val second = Thread { secondStarted.countDown(); refresh() }.apply { isDaemon = true }
            try {
                first.start()
                assertTrue("first refresh did not reach notify", sending.await(5, TimeUnit.SECONDS))
                if (recovered) f.left = 26
                second.start()
                assertTrue(secondStarted.await(2, TimeUnit.SECONDS))
                fun waitingForRefresh() = second.state == Thread.State.BLOCKED && second.stackTrace.any {
                    it.className == AirPodsControlService::class.java.name && it.methodName == "refreshLowBatteryNotification"
                }
                var waits = 0
                while (!waitingForRefresh() && second.state != Thread.State.TERMINATED && waits++ < 200) {
                    second.join(10)
                }
                assertTrue("the second caller must await the first send and commit", waitingForRefresh())
                assertEquals("only one snapshot may enter the delivery transaction", 1, f.snapshotReads.get())
            } finally {
                releaseSend.countDown()
                first.join(2_000)
                second.join(2_000)
            }
            assertFalse(first.isAlive)
            assertFalse(second.isAlive)
            failure.get()?.let { throw AssertionError("concurrent refresh failed", it) }
            assertEquals(1, f.notifications.batteryAttempts)
            if (recovered) f.assertUndelivered() else f.assertLeftDelivered()
        }
    }

    @Test fun restartingSameDeviceSurvivesStartupEventsAndWaitsForFreshBattery() {
        Fixture().use { first ->
            first.refresh()
            first.assertLeftDelivered()
            assertEquals(ADDRESS, context.getSharedPreferences("hyperpods_alerts", 0)
                .getString("low_battery_address", null))
            first.manager.cancel(BATTERY_NOTIFICATION)
        }
        Fixture().use { restarted ->
            val attempts = restarted.notifications.batteryAttempts
            restarted.invoke("restoreLowBatteryMemory")
            restarted.connected = false
            repeat(2) { restarted.bumpEpoch(); restarted.refresh() }
            assertEquals(setOf(LowBatteryAlert.LEFT), restarted.persisted())
            restarted.connected = true
            val freshAt = restarted.readingAt
            restarted.readingAt = 0L
            restarted.refresh()
            assertEquals(attempts, restarted.notifications.batteryAttempts)
            restarted.readingAt = freshAt
            restarted.refresh()
            assertNull("the dismissed same-device cycle must stay dismissed", restarted.notification())
            assertEquals(setOf(LowBatteryAlert.LEFT), restarted.shown())
            assertEquals(attempts, restarted.notifications.batteryAttempts)
        }
    }

    @Test fun restartAndReadmissionPreserveDismissedTenAndFivePercentTiers() {
        for (tier in listOf(10, 5)) {
            Fixture().use { old ->
                old.left = tier; old.refresh()
                assertEquals(tier, old.thresholds()[LowBatteryAlert.LEFT])
                old.manager.cancel(BATTERY_NOTIFICATION)
            }
            Fixture().use { fresh ->
                val before = fresh.notifications.batteryAttempts
                fresh.invoke("restoreLowBatteryMemory")
                fresh.connected = false; fresh.bumpEpoch(); fresh.refresh()
                fresh.connected = true; fresh.left = tier - 1
                val at = fresh.readingAt
                fresh.readingAt = 0; fresh.refresh()
                fresh.readingAt = at; repeat(2) { fresh.refresh() }
                assertEquals(tier, fresh.thresholds()[LowBatteryAlert.LEFT])
                assertEquals(before, fresh.notifications.batteryAttempts)
                assertNull(fresh.notification())
                if (tier == 10) {
                    fresh.left = 5; repeat(2) { fresh.refresh() }
                    assertEquals(before + 1, fresh.notifications.batteryAttempts)
                    assertEquals(5, fresh.thresholds()[LowBatteryAlert.LEFT])
                }
                fresh.aclDisconnected(ADDRESS)
                assertTrue(fresh.persisted().isEmpty())
            }
        }
    }

    @Test fun startupEpochWithoutAnIntermediateRefreshDoesNotConsumeRestoredMemory() {
        rememberLeft(ADDRESS)
        Fixture().use { f ->
            f.invoke("restoreLowBatteryMemory")
            f.bumpEpoch() // The startup callback happened, but its queued dispatch sees ready.
            val attempts = f.notifications.batteryAttempts
            f.refresh()
            assertNull(f.notification())
            assertEquals(setOf(LowBatteryAlert.LEFT), f.shown())
            assertEquals(attempts, f.notifications.batteryAttempts)
        }
    }

    @Test fun restoredMemoryCannotSilenceAnotherDevice() {
        rememberLeft(ADDRESS)
        Fixture().use { f ->
            f.invoke("restoreLowBatteryMemory")
            f.connected = false
            f.bumpEpoch(); f.refresh()
            f.address = OTHER_ADDRESS
            f.connected = true
            f.renewSupport()
            val attempts = f.notifications.batteryAttempts
            f.refresh()
            f.assertLeftDelivered()
            assertEquals(attempts + 1, f.notifications.batteryAttempts)
            assertEquals(OTHER_ADDRESS, context.getSharedPreferences("hyperpods_alerts", 0)
                .getString("low_battery_address", null))
        }
    }

    @Test fun realAclDisconnectClearsPendingRestoreOnlyForItsDevice() {
        rememberLeft(ADDRESS)
        Fixture().use { f ->
            f.invoke("restoreLowBatteryMemory")
            f.connected = false
            f.bumpEpoch(); f.refresh()
            f.aclDisconnected(OTHER_ADDRESS)
            assertEquals(setOf(LowBatteryAlert.LEFT), f.persisted())
            f.aclDisconnected(ADDRESS)
            assertEquals(emptySet<Int>(), f.persisted())
            f.connected = true
            val attempts = f.notifications.batteryAttempts
            f.refresh()
            f.assertLeftDelivered()
            assertEquals(attempts + 1, f.notifications.batteryAttempts)
        }
    }

    @Test fun disconnectAfterRestoredAdmissionStillStartsANewLowCycle() {
        rememberLeft(ADDRESS)
        Fixture().use { f ->
            f.invoke("restoreLowBatteryMemory")
            f.refresh()
            assertNull(f.notification())
            assertEquals(setOf(LowBatteryAlert.LEFT), f.shown())
            f.connected = false
            f.bumpEpoch(); f.refresh()
            assertEquals(emptySet<Int>(), f.persisted())
            f.connected = true
            f.refresh()
            f.assertLeftDelivered()
        }
    }

    @Test fun recordsWithoutADeviceAddressCannotSilenceTheCurrentDevice() {
        rememberLeft(null)
        Fixture().use { f ->
            f.invoke("restoreLowBatteryMemory")
            f.refresh()
            f.assertLeftDelivered()
        }
    }

    @Test fun readyDeviceReplacementWithoutADisconnectCannotReuseThePreviousMemory() {
        Fixture().use { f ->
            f.refresh()
            f.manager.cancel(BATTERY_NOTIFICATION)
            val attempts = f.notifications.batteryAttempts
            f.address = OTHER_ADDRESS
            f.renewSupport()
            f.refresh()
            f.assertLeftDelivered()
            assertEquals(attempts + 1, f.notifications.batteryAttempts)
        }
    }

    private fun rememberLeft(address: String?) {
        context.getSharedPreferences("hyperpods_alerts", 0).edit()
            .putString("low_battery_notified", LowBatteryPersistence.encode(setOf(LowBatteryAlert.LEFT)))
            .putLong("low_battery_notified_at_ms", LowBatteryPersistence.nowMs())
            .putString("low_battery_address", address)
            .commit()
    }

    @Test fun destroyWithdrawsAnAlreadyEnteredLowBatterySend() {
        destroyWhileSending(lowBattery = true)
    }

    @Test fun destroyWithdrawsAnAlreadyEnteredForegroundSend() {
        destroyWhileSending(lowBattery = false)
    }

    private fun destroyWhileSending(lowBattery: Boolean) {
        Fixture().use { f ->
            val sending = CountDownLatch(1)
            val releaseSend = CountDownLatch(1)
            val destroyStarted = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val hook: () -> Unit = {
                sending.countDown()
                check(releaseSend.await(5, TimeUnit.SECONDS)) { "notification was not released" }
            }
            if (lowBattery) f.notifications.beforeBatteryNotify = hook
            else f.notifications.beforeServiceNotify = hook
            fun safely(action: () -> Unit) {
                try { action() } catch (error: Throwable) { failure.compareAndSet(null, error) }
            }
            val sender = Thread { safely {
                f.invoke(if (lowBattery) "refreshLowBatteryNotification" else "notifyServiceState")
            } }.apply { isDaemon = true }
            val destroyer = Thread {
                destroyStarted.countDown()
                safely { f.service.onDestroy() }
            }.apply { isDaemon = true }
            try {
                sender.start()
                assertTrue("send did not enter notify", sending.await(5, TimeUnit.SECONDS))
                destroyer.start()
                assertTrue(destroyStarted.await(2, TimeUnit.SECONDS))
                fun waitingForCommit() = destroyer.state == Thread.State.BLOCKED &&
                    destroyer.stackTrace.any {
                        it.className == AirPodsControlService::class.java.name && it.methodName == "onDestroy"
                    }
                var waits = 0
                while (!waitingForCommit() && destroyer.state != Thread.State.TERMINATED && waits++ < 200) {
                    destroyer.join(10)
                }
                assertTrue("destroy did not reach the publication boundary",
                    waitingForCommit() || destroyer.state == Thread.State.TERMINATED)
            } finally {
                releaseSend.countDown()
                sender.join(2_000)
                destroyer.join(2_000)
            }
            assertFalse(sender.isAlive)
            assertFalse(destroyer.isAlive)
            failure.get()?.let { throw AssertionError("destroy/send replay failed", it) }
            val id = if (lowBattery) BATTERY_NOTIFICATION else SERVICE_NOTIFICATION
            assertNull("destroy must leave no orphan notification", f.notifications.getNotification(id))
        }
    }

    @Test fun destroyDoesNotWaitForBackendReadsAndBlocksBothLatePublications() {
        for (lowBattery in listOf(true, false)) {
            Fixture().use { f ->
                val reading = CountDownLatch(1)
                val releaseRead = CountDownLatch(1)
                val destroyed = CountDownLatch(1)
                val failure = AtomicReference<Throwable?>()
                f.beforeSnapshot = {
                    reading.countDown()
                    check(releaseRead.await(5, TimeUnit.SECONDS)) { "snapshot was not released" }
                }
                val batteryAttempts = f.notifications.batteryAttempts
                val serviceAttempts = f.notifications.serviceAttempts
                fun safely(action: () -> Unit) {
                    try { action() } catch (error: Throwable) { failure.compareAndSet(null, error) }
                }
                val reader = Thread { safely {
                    f.invoke(if (lowBattery) "refreshLowBatteryNotification" else "notifyServiceState")
                } }.apply { isDaemon = true }
                val destroyer = Thread {
                    safely { f.service.onDestroy() }
                    destroyed.countDown()
                }.apply { isDaemon = true }
                try {
                    reader.start()
                    assertTrue(reading.await(5, TimeUnit.SECONDS))
                    destroyer.start()
                    assertTrue("shutdown must not wait for the backend/service monitor",
                        destroyed.await(2, TimeUnit.SECONDS))
                } finally {
                    releaseRead.countDown()
                    reader.join(2_000)
                    destroyer.join(2_000)
                }
                assertFalse(reader.isAlive)
                assertFalse(destroyer.isAlive)
                failure.get()?.let { throw AssertionError("destroy/read replay failed", it) }
                assertEquals(batteryAttempts, f.notifications.batteryAttempts)
                assertEquals(serviceAttempts, f.notifications.serviceAttempts)
            }
        }
    }

    @Test fun sharedWritePathPreservesEveryCommandArgumentResultAndPublication() {
        val commands: List<Pair<String, (IAirPodsControl) -> Int>> = listOf(
            "setDeviceName:" to { it.setDeviceName(null) },
            "setDeviceName:AirPods 100%" to { it.setDeviceName("AirPods 100%") },
            "setEarDetectionEnabled:true" to { it.setEarDetectionEnabled(true) },
            "setConversationalAwarenessEnabled:false" to { it.setConversationalAwarenessEnabled(false) },
            "setAdaptiveVolumeEnabled:true" to { it.setAdaptiveVolumeEnabled(true) },
            "setCustomEqEnabled:false" to { it.setCustomEqEnabled(false) },
            "setInCaseToneEnabled:true" to { it.setInCaseToneEnabled(true) },
            "setInCaseToneVolume:75" to { it.setInCaseToneVolume(75) },
            "setToneVolume:101" to { it.setToneVolume(101) },
            "setChoiceFeature:press_speed/2" to { it.setChoice("press_speed", 2) },
            "setHearingAidEnabled:false" to { it.setHearingAidEnabled(false) },
            "setLongPressNoiseModes:15" to { it.setLongPressNoiseModes(15) },
            "setPressHoldLeft:1" to { it.setPressHoldLeft(1) },
            "setPressHoldRight:0" to { it.setPressHoldRight(0) },
            "setAutomaticConnectionEnabled:true" to { it.setAutomaticConnectionEnabled(true) },
            "playCaseFindSound:" to { it.playCaseFindSound() },
            "stopCaseFindSound:" to { it.stopCaseFindSound() }
        )
        Fixture().use { f ->
            var publications = 0
            val listener = callback { publications++ }
            f.binder.registerCallback(listener)
            for ((expected, execute) in commands) {
                for (code in listOf(AirPodsResult.OK, AirPodsResult.ERR_PROTOCOL,
                    AirPodsResult.ERR_NOT_CONNECTED, AirPodsResult.ERR_INVALID_ARG, 1)) {
                    f.commandResult = code
                    f.commands.clear()
                    publications = 0
                    assertEquals(expected, code, execute(f.binder))
                f.service.awaitStateReader()
                    assertEquals("Exactly one command with unchanged arguments", listOf(expected), f.commands)
                    assertEquals("Publish only after OK: $expected/$code", if (code == 0) 1 else 0, publications)
                }
            }
        }
    }

    @Test fun failedCommandDoesNotPublishAndReleasesItsLeaseForTheNextCall() {
        Fixture().use { f ->
            var publications = 0
            val listener = callback { publications++ }
            f.binder.registerCallback(listener)
            publications = 0
            val failure = IllegalStateException("transport unavailable")
            f.commandFailure = failure
            try { f.binder.setToneVolume(50); fail("Exception swallowed") }
            catch (actual: IllegalStateException) { assertSame(failure, actual) }
            assertEquals(0, publications)
            f.commandFailure = null
            assertEquals(AirPodsResult.OK, f.binder.setToneVolume(50))
            f.service.awaitStateReader()
            assertEquals(1, publications)
            assertEquals(listOf("setToneVolume:50", "setToneVolume:50"), f.commands)
            f.gate.close()
            assertEquals("Neither command leaked a backend lease", 1, f.backendStops)
        }
    }

    private inner class Fixture : AutoCloseable {
        var address = ADDRESS
        var connected = true
        var beforeSnapshot: (() -> Unit)? = null
        var left = 18
        var right = 70
        var caseLevel = 55
        var leftCharging = false
        var rightCharging = false
        var caseCharging = false
        var readingAt = SystemClock.elapsedRealtime()
        var batterySequence = 4L
        val visibility = CopyOnWriteArrayList<Boolean>()
        val snapshotReads = AtomicInteger()
        val commands = mutableListOf<String>()
        var commandResult = AirPodsResult.OK
        var commandFailure: RuntimeException? = null
        private val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, args ->
            when (method.name) {
                "uiSnapshot" -> {
                    snapshotReads.incrementAndGet()
                    beforeSnapshot?.invoke()
                    ControlUiSnapshot(SESSION, SystemClock.elapsedRealtime(), address, connected, 0,
                        mapOf("model_number" to "A3049", "battery_reading_at" to readingAt.toString(),
                            "battery_sequence" to batterySequence.toString(), "strength_sequence" to "10",
                            "strength_observed_at" to "123"),
                        mapOf("battery_left_charging" to leftCharging, "battery_right_charging" to rightCharging,
                            "battery_case_charging" to caseCharging),
                        mapOf("battery_left" to left, "battery_right" to right, "battery_case" to caseLevel,
                            "strength_value" to 65))
                }
                "isConnected", "systemLinkUp" -> connected
                "requestBatteryProbe" -> true
                "notifyUiSurface" -> { visibility += args!![0] as Boolean; Unit }
                "setDeviceName", "setEarDetectionEnabled", "setConversationalAwarenessEnabled",
                "setAdaptiveVolumeEnabled", "setCustomEqEnabled", "setInCaseToneEnabled",
                "setInCaseToneVolume", "setToneVolume", "setChoiceFeature", "setHearingAidEnabled",
                "setLongPressNoiseModes", "setPressHoldLeft", "setPressHoldRight",
                "setAutomaticConnectionEnabled", "playCaseFindSound", "stopCaseFindSound" -> {
                    commands += method.name + ":" + args.orEmpty().joinToString("/")
                    commandFailure?.let { throw it }
                    commandResult
                }
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        var backendStops = 0
        val gate = BackendLifecycleGate(create = { backend }, start = {}, stop = { backendStops++ })
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val manager = service.getSystemService(NotificationManager::class.java)
        val notifications = Shadow.extract<Notifications>(manager)
        val binder: IAirPodsControl get() = field("binder") as IAirPodsControl
        @Suppress("UNCHECKED_CAST")
        val callbacks get() = field("callbacks") as RemoteCallbackList<IAirPodsCallback>
        fun runTick() { tick.run(); service.awaitStateReader() }
        val tick get() = field("chargingTick") as Runnable

        init {
            gate.acquire().close()
            service.javaClass.getDeclaredField("backendHolder").write(service, gate)
            notifications.setNotificationsEnabled(true)
            renewSupport()
        }

        fun renewSupport() = DeviceSupportChannel.publish(context, address, "A3049", SESSION, true)
        fun bumpEpoch() { (field("connectionEpoch") as java.util.concurrent.atomic.AtomicLong).incrementAndGet() }
        fun aclDisconnected(address: String) {
            if (field("caseDisconnectReceiver") == null) invoke("registerCaseDisconnectReceiver")
            val device = android.bluetooth.BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
            (field("caseDisconnectReceiver") as BroadcastReceiver).onReceive(service,
                Intent(android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED)
                    .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, device))
        }
        fun invoke(name: String) = service.javaClass.getDeclaredMethod(name)
            .apply { isAccessible = true }.invoke(service)
        fun refresh() { invoke("refreshLowBatteryNotification") }
        fun request(id: String) = service.javaClass.getDeclaredMethod("sendAppState", String::class.java)
            .apply { isAccessible = true }.invoke(service, id)
        fun notification() = notifications.getNotification(BATTERY_NOTIFICATION)
        private fun field(name: String) = service.javaClass.getDeclaredField(name).read(service)
        @Suppress("UNCHECKED_CAST") fun shown() = field("lowBatteryShown") as Set<Int>
        @Suppress("UNCHECKED_CAST") fun visible() = field("lowBatteryVisible") as Set<Int>
        fun text() = field("lastLowBatteryText") as String?
        fun thresholds() = LowBatteryPersistence.decodeThresholds(
            context.getSharedPreferences("hyperpods_alerts", 0).getString("low_battery_thresholds", null),
            shown())
        fun persisted() = LowBatteryPersistence.decode(context.getSharedPreferences("hyperpods_alerts", 0)
            .getString("low_battery_notified", null))
        fun assertUndelivered() {
            assertNull(notification())
            assertEquals(emptySet<Int>(), shown())
            assertEquals(emptySet<Int>(), visible())
            assertEquals(emptySet<Int>(), persisted())
            assertNull(text())
        }
        fun assertLeftDelivered() {
            assertNotNull(notification())
            assertEquals(setOf(LowBatteryAlert.LEFT), shown())
            assertEquals(shown(), visible())
            assertEquals(shown(), persisted())
            assertNotNull(text())
        }
        override fun close() {
            notifications.beforeBatteryNotify = null
            notifications.beforeServiceNotify = null
            (field("stateHandler") as Handler).removeCallbacksAndMessages(null)
            (field("screenStateReceiver") as BroadcastReceiver?)?.let(service::unregisterReceiver)
            (field("caseDisconnectReceiver") as BroadcastReceiver?)?.let(service::unregisterReceiver)
            callbacks.kill()
            gate.close()
            manager.cancelAll()
        }
    }

    private fun callback(onState: () -> Unit = {}) = object : IAirPodsCallback.Stub() {
        override fun onStateChanged(connected: Boolean, noiseMode: Int, batteryLeft: Int,
            batteryRight: Int, batteryCase: Int, earDetectionEnabled: Boolean,
            conversationalAwarenessEnabled: Boolean, deviceName: String?, statusMessage: String?) = onState()
        override fun onLinkState(state: Int) = Unit
    }

    private fun java.lang.reflect.Field.read(owner: Any): Any? = apply { isAccessible = true }.get(owner)
    private fun java.lang.reflect.Field.write(owner: Any, value: Any?) { isAccessible = true; set(owner, value) }

    companion object {
        private const val ADDRESS = "02:11:22:33:44:55"
        private const val OTHER_ADDRESS = "02:11:22:33:44:66"
        private const val SESSION = 17L
        private const val SERVICE_NOTIFICATION = 42
        private const val BATTERY_NOTIFICATION = 43
    }
}

internal fun AirPodsControlService.awaitStateReader() {
    val reader = javaClass.getDeclaredField("stateReader").apply { isAccessible = true }.get(this)
        as java.util.concurrent.ExecutorService
    reader.submit {}.get(5, TimeUnit.SECONDS)
    shadowOf(Looper.getMainLooper()).idle()
}
