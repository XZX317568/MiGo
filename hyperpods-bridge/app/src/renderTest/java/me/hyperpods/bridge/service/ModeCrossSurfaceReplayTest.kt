package me.hyperpods.bridge.service

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.reflect.Proxy
import java.time.Duration
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.HeadTrackingState
import me.hyperpods.bridge.protocol.ListeningModeReadback
import me.hyperpods.bridge.ui.HpControlBus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/** Real Binder, state callback and main queue; only the protocol backend is recorded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ModeCrossSurfaceReplayTest {
    @Test fun legacyStatusReadOnlyCapturesWhenItMustValidateAnOperationScope() {
        Fixture().use { f ->
            val idleReads = f.snapshotReads
            assertEquals("Connected", f.binder.statusMessage)
            assertEquals("ordinary status queries retain the cheap backend getter", idleReads, f.snapshotReads)
            f.request(NoiseMode.TRANSPARENCY, "accepted")
            val pendingReads = f.snapshotReads
            assertEquals("Changing noise mode: 2", f.binder.statusMessage)
            assertEquals(pendingReads + 1, f.snapshotReads)
            f.session++
            assertEquals("Connected", f.binder.statusMessage)
            assertEquals(pendingReads + 2, f.snapshotReads)
        }
    }

    @Test fun aNewAdmissionClearsThePreviousFailureBeforeTheMainQueueRuns() {
        Fixture().use { f ->
            f.modeWriteResult = AirPodsResult.ERR_PROTOCOL
            f.request(NoiseMode.TRANSPARENCY, "failed")
            f.advance(121)
            assertEquals(NotificationPhase.MODE_FAILED, f.card().phase)
            f.request(NoiseMode.NOISE_CANCELLATION, "new")
            val state = f.snapshot()
            assertEquals("accepted", state.textValues["mode_operation_phase"])
            assertEquals("Changing noise mode: 1", state.textValues["status"])
            assertEquals("Changing noise mode: 1", f.binder.statusMessage)
            assertEquals(NotificationPhase.MODE_PENDING, f.card().phase)
            assertEquals(listOf("mode:1:2"), f.writes)
        }
    }

    @Test fun anOlderTickCannotOverwriteAdmissionDuringItsWireCall() {
        Fixture().use { f ->
            f.request(NoiseMode.TRANSPARENCY, "old")
            f.idle()
            f.beforeModeWrite = { f.request(NoiseMode.NOISE_CANCELLATION, "new") }
            ShadowSystemClock.advanceBy(Duration.ofMillis(121))
            (f.field("modeTick") as Runnable).run()
            val state = f.snapshot()
            assertEquals("new", state.textValues["mode_operation_token"])
            assertEquals("accepted", state.textValues["mode_operation_phase"])
            assertEquals("Changing noise mode: 1", state.textValues["status"])
            assertEquals("Changing noise mode: 1", f.binder.statusMessage)
            f.advance(1500)
            assertEquals(listOf("mode:1:2", "mode:1:1"), f.writes)
        }
    }

    @Test fun replacementSessionCannotInheritPendingStatusBeforeCleanupRuns() {
        Fixture().use { f ->
            f.request(NoiseMode.TRANSPARENCY, "old")
            f.idle()
            f.session++
            val state = f.snapshot()
            assertEquals("idle", state.textValues["mode_operation_phase"])
            assertEquals("Connected", state.textValues["status"])
            assertEquals("Connected", f.binder.statusMessage)
            assertEquals(NotificationPhase.IDLE, f.card().phase)
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun capturedFailureKeepsItsDeadlineWhenANewerRequestIsAccepted() {
        Fixture().use { f ->
            f.modeWriteResult = AirPodsResult.ERR_PROTOCOL
            f.request(NoiseMode.TRANSPARENCY, "failed")
            f.advance(121)
            val frame = f.frame()
            val deadline = frame.mode.failureUntilMs
            assertTrue(deadline > SystemClock.elapsedRealtime())
            f.request(NoiseMode.NOISE_CANCELLATION, "new")
            assertEquals(NotificationPhase.MODE_FAILED, f.card(frame).phase)
            assertEquals(NotificationPhase.MODE_PENDING, f.card().phase)
            assertEquals(deadline, frame.mode.failureUntilMs)
            assertEquals(0L, f.frame().mode.failureUntilMs)
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(deadline - SystemClock.elapsedRealtime() + 1))
            assertEquals(NotificationPhase.IDLE, f.card(frame).phase)
        }
    }

    @Test fun repeatedFailureObservationsDoNotExtendTheNoticeOrResend() {
        Fixture().use { f ->
            f.modeWriteResult = AirPodsResult.ERR_PROTOCOL
            f.request(NoiseMode.TRANSPARENCY, "failed")
            f.advance(121)
            val deadline = f.frame().mode.failureUntilMs
            repeat(3) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(100))
                (f.field("modeTick") as Runnable).run()
                assertEquals(deadline, f.frame().mode.failureUntilMs)
            }
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(deadline - SystemClock.elapsedRealtime() + 1))
            (f.field("modeTick") as Runnable).run()
            assertEquals(NotificationPhase.IDLE, f.card().phase)
            assertEquals(listOf("mode:1:2"), f.writes)
        }
    }

    @Test fun anUnsentModeIntentExpiresDuringSleepWithoutAWrite() {
        Fixture().use { f ->
            HpControlBus.attach(f.binder)
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            f.idle()
            assertEquals("queued", f.snapshot().textValues["mode_operation_phase"])
            val uptime = SystemClock.uptimeMillis()
            ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
            assertEquals("deep sleep does not run the Handler clock", uptime, SystemClock.uptimeMillis())
            // Invoke the actual overdue Handler callback on wake without idleFor, which
            // advances Robolectric's uptime queue independently of its simulated sleep.
            (f.field("modeTick") as Runnable).run()
            assertTrue("an old queued tap must not overwrite the headset after wake", f.writes.isEmpty())
            assertNull(f.scheduler.pendingMode)
            assertEquals("expired_before_send", f.snapshot().textValues["mode_operation_phase"])
            assertEquals(NotificationPhase.MODE_FAILED, f.card().phase)
            HpControlBus.notifyChanged()
            assertEquals(NoiseMode.ADAPTIVE, HpControlBus.displayedNoiseMode())
            assertEquals(me.hyperpods.bridge.ui.ModeRequestFeedback.Failure.SEND_FAILED, HpControlBus.takeModeFailure())
            f.request(NoiseMode.TRANSPARENCY, "fresh-after-wake")
            f.idle()
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1500))
            (f.field("modeTick") as Runnable).run()
            assertEquals(listOf("mode:1:2"), f.writes)
        }
    }

    @Test fun modeAdmissionTimeSurvivesADelayedMainQueue() {
        Fixture().use { f ->
            f.request(NoiseMode.NOISE_CANCELLATION, "accepted-before-sleep")
            assertEquals("accepted", f.snapshot().textValues["mode_operation_phase"])
            ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
            f.idle()
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(121))
            (f.field("modeTick") as Runnable).run()
            assertTrue("main-queue delivery cannot grant a stale admission another send window", f.writes.isEmpty())
            assertEquals("expired_before_send", f.snapshot().textValues["mode_operation_phase"])
            assertEquals(NotificationPhase.MODE_FAILED, f.card().phase)
        }
    }

    @Test fun admissionImmediatelyPublishesTheSameTargetToAppAndNotification() {
        Fixture().use { f ->
            HpControlBus.attach(f.binder)
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            val state = f.snapshot()
            assertEquals("accepted", state.textValues["mode_operation_phase"])
            assertEquals(NoiseMode.NOISE_CANCELLATION, state.intValues["mode_operation_target"])
            assertEquals(1L, state.textValues["mode_operation_session"]!!.toLong())
            assertEquals(ADDRESS, state.textValues["mode_operation_address"])
            assertEquals(NoiseMode.NOISE_CANCELLATION, HpControlBus.displayedNoiseMode())
            assertEquals(NotificationPhase.MODE_PENDING, f.card().phase)
            assertEquals(NoiseMode.ADAPTIVE, f.card().currentMode)
            assertEquals(NoiseMode.NOISE_CANCELLATION, f.card().pendingMode)
            assertTrue("admission is not a physical write or confirmation", f.writes.isEmpty())
        }
    }

    @Test fun sameTargetAdoptionNeedsAReportNewerThanTheSecondClickWithoutAnotherWrite() {
        Fixture().use { f ->
            f.request(NoiseMode.NOISE_CANCELLATION, "first-entry")
            f.advance(121)
            f.report(NoiseMode.NOISE_CANCELLATION) // arrived before the second action; tick has not consumed it
            f.request(NoiseMode.NOISE_CANCELLATION, "second-entry")
            f.idle()
            assertEquals("a pre-admission packet cannot finish the second request",
                NoiseMode.NOISE_CANCELLATION, f.scheduler.pendingMode)
            val adopted = f.snapshot()
            assertEquals("second-entry", adopted.textValues["mode_operation_token"])
            assertEquals("sent", adopted.textValues["mode_operation_phase"])
            f.advance(121)
            assertEquals("the old report cannot confirm the new operation", "sent",
                f.snapshot().textValues["mode_operation_phase"])
            assertEquals(listOf("mode:1:1"), f.writes)
            f.report(NoiseMode.NOISE_CANCELLATION)
            f.advance(121)
            assertEquals("observed_match", f.snapshot().textValues["mode_operation_phase"])
            assertEquals(listOf("mode:1:1"), f.writes)
        }
    }

    @Test fun anUnpublishedLocalClickSurvivesAnOlderSnapshotDuringItsBinderCall() {
        Fixture().use { f ->
            var intervened = false
            var displayedBeforeAdmission: Int? = null
            val proxy = Proxy.newProxyInstance(IAirPodsControl::class.java.classLoader,
                arrayOf(IAirPodsControl::class.java)) { _, method, args ->
                if (method.name == "setExtendedConfigJson") {
                    intervened = true
                    HpControlBus.notifyChanged()
                    displayedBeforeAdmission = HpControlBus.displayedNoiseMode()
                }
                method.invoke(f.binder, *(args ?: emptyArray()))
            } as IAirPodsControl
            HpControlBus.attach(proxy)
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            assertTrue(intervened)
            assertEquals("read before admission must retain the new local gesture",
                NoiseMode.NOISE_CANCELLATION, displayedBeforeAdmission)
            assertEquals(NoiseMode.NOISE_CANCELLATION, HpControlBus.displayedNoiseMode())
            f.advance(121)
            f.report(NoiseMode.NOISE_CANCELLATION)
            f.advance(121)
            HpControlBus.notifyChanged()
            assertNull(HpControlBus.takeModeFailure())
        }
    }

    @Test fun aSameTargetReportAfterAdmissionButBeforeMainQueueStillConfirmsTheNewAction() {
        Fixture().use { f ->
            f.request(NoiseMode.NOISE_CANCELLATION, "first")
            f.advance(121)
            f.request(NoiseMode.NOISE_CANCELLATION, "adopted")
            f.report(NoiseMode.NOISE_CANCELLATION)
            f.idle()
            assertEquals("adopted", f.snapshot().textValues["mode_operation_token"])
            assertEquals("observed_match", f.snapshot().textValues["mode_operation_phase"])
            assertEquals(listOf("mode:1:1"), f.writes)
        }
    }

    @Test fun sameTargetFailureFromAnotherEntryDoesNotBelongToTheAppEvenWithoutPendingDelivery() {
        Fixture().use { f ->
            HpControlBus.attach(f.binder)
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            assertEquals(0, f.binder.setExtendedConfigJson(scopedMode(1, NoiseMode.NOISE_CANCELLATION, "same-newer")))
            f.modeWriteResult = AirPodsResult.ERR_PROTOCOL
            f.advance(1300)
            assertEquals("send_failed", f.snapshot().textValues["mode_operation_phase"])
            HpControlBus.notifyChanged()
            assertNull("equal target values do not identify equal requests", HpControlBus.takeModeFailure())
            assertEquals(NoiseMode.ADAPTIVE, HpControlBus.displayedNoiseMode())
        }
    }

    @Test fun aRejectedReplacementImmediatelyWithdrawsOlderPendingPresentation() {
        Fixture().use { f ->
            HpControlBus.attach(f.binder)
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.TRANSPARENCY))
            f.idle()
            f.allowOff = false
            f.permissionResult = AirPodsResult.ERR_PROTOCOL
            assertEquals(AirPodsResult.ERR_PROTOCOL,
                f.binder.setExtendedConfigJson(scopedMode(1, NoiseMode.OFF, "rejected")))
            assertEquals("rejected", f.snapshot().textValues["mode_operation_phase"])
            assertEquals(NotificationPhase.IDLE, f.card().phase)
            assertNull(f.card().pendingMode)
            HpControlBus.notifyChanged()
            assertEquals(NoiseMode.ADAPTIVE, HpControlBus.displayedNoiseMode())
            assertNull(HpControlBus.takeModeFailure())
            f.advance(1500)
            assertEquals("rejected", f.snapshot().textValues["mode_operation_token"])
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun aSameAddressReplacementSessionCannotInheritAnOldOperationOrItsFailure() {
        Fixture().use { f ->
            HpControlBus.attach(f.binder)
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            f.advance(121)
            f.session++
            HpControlBus.notifyChanged()
            assertEquals("idle", f.snapshot().textValues["mode_operation_phase"])
            assertEquals(2L, f.snapshot().textValues["mode_operation_session"]!!.toLong())
            assertEquals(NoiseMode.ADAPTIVE, HpControlBus.displayedNoiseMode())
            f.report(NoiseMode.NOISE_CANCELLATION)
            f.advance(4500)
            HpControlBus.notifyChanged()
            assertNull(HpControlBus.takeModeFailure())
            assertEquals("idle", f.snapshot().textValues["mode_operation_phase"])
            assertEquals(listOf("mode:1:1"), f.writes)
        }
    }

    @Test fun aStaleNotificationActionCannotRevokeANewerAppRequest() {
        Fixture().use { f ->
            HpControlBus.attach(f.binder)
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            val own = f.snapshot().textValues["mode_operation_token"]
            val stale = NotificationCommandScope.token(1, ADDRESS, "retained", "retired-service")
            assertEquals(AirPodsResult.ERR_NOT_READY,
                f.binder.setNoiseModeIntent(NoiseMode.TRANSPARENCY, stale, false))
            assertEquals(own, f.snapshot().textValues["mode_operation_token"])
            f.advance(1500)
            assertEquals(listOf("mode:1:1"), f.writes)
        }
    }

    @Test fun onlyTheAppsOwnTerminalFailureIsAnnouncedOnce() {
        Fixture().use { f ->
            HpControlBus.attach(f.binder)
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            f.advance(4300)
            HpControlBus.notifyChanged()
            assertEquals(me.hyperpods.bridge.ui.ModeRequestFeedback.Failure.UNCONFIRMED, HpControlBus.takeModeFailure())
            HpControlBus.notifyChanged()
            assertNull(HpControlBus.takeModeFailure())
            assertEquals(NoiseMode.ADAPTIVE, HpControlBus.displayedNoiseMode())
        }
    }

    @Test fun missingOperationFieldsKeepsTheOlderSnapshotFeedbackContract() {
        Fixture().use { f ->
            val old = f.snapshotProxy { state -> state.copy(
                textValues = state.textValues.filterKeys { !it.startsWith("mode_operation_") },
                intValues = state.intValues.filterKeys { !it.startsWith("mode_operation_") }) }
            HpControlBus.attach(old)
            f.modeWriteResult = AirPodsResult.ERR_PROTOCOL
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            assertEquals(NoiseMode.NOISE_CANCELLATION, HpControlBus.displayedNoiseMode())
            f.advance(121)
            HpControlBus.notifyChanged()
            assertEquals(me.hyperpods.bridge.ui.ModeRequestFeedback.Failure.SEND_FAILED, HpControlBus.takeModeFailure())
            assertEquals(NoiseMode.ADAPTIVE, HpControlBus.displayedNoiseMode())
        }
    }

    @Test fun unknownOperationMetadataCannotBecomeConfirmationOrAnUnrelatedLegacyFailure() {
        Fixture().use { f ->
            var future = false
            val api = f.snapshotProxy { state -> if (!future) state else state.copy(
                textValues = state.textValues + mapOf("mode_operation_phase" to "future-phase",
                    "status" to me.hyperpods.bridge.ListeningModePresentation.SEND_FAILED_STATUS),
                intValues = state.intValues + ("mode_operation_target" to 999)) }
            HpControlBus.attach(api)
            assertEquals(0, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            future = true
            HpControlBus.notifyChanged()
            assertEquals(NoiseMode.ADAPTIVE, HpControlBus.displayedNoiseMode())
            assertNull(HpControlBus.takeModeFailure())
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun aNewerModeRequestCannotLeaveAnOlderAppSelectionOnScreen() {
        Fixture().use { f ->
            HpControlBus.attach(f.binder)
            assertEquals(AirPodsResult.OK, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            f.advance(121)
            assertEquals(AirPodsResult.OK, f.binder.setExtendedConfigJson(
                scopedMode(f.session, NoiseMode.TRANSPARENCY, "settings-newer")))
            f.advance(1300)
            assertEquals(listOf("mode:1:1", "mode:1:2"), f.writes)
            f.report(NoiseMode.TRANSPARENCY)
            f.advance(121)
            assertNull(f.scheduler.pendingMode)
            HpControlBus.notifyChanged()
            assertEquals(NoiseMode.TRANSPARENCY, f.card().currentMode)
            assertEquals("new shared confirmed state supersedes an older entry's local tap",
                NoiseMode.TRANSPARENCY, HpControlBus.displayedNoiseMode())
        }
    }

    @Test fun anotherEntrysFailureCannotBeAnnouncedForTheAppsSupersededRequest() {
        Fixture().use { f ->
            HpControlBus.attach(f.binder)
            assertEquals(AirPodsResult.OK, HpControlBus.selectNoiseMode(NoiseMode.NOISE_CANCELLATION))
            f.advance(121)
            assertEquals(AirPodsResult.OK, f.binder.setExtendedConfigJson(
                scopedMode(f.session, NoiseMode.TRANSPARENCY, "settings-newer")))
            f.modeWriteResult = AirPodsResult.ERR_PROTOCOL
            f.advance(1300)
            assertEquals("send_failed", f.scheduler.diagnostic.phase)
            HpControlBus.notifyChanged()
            assertNull("the App did not submit the failed transparency request", HpControlBus.takeModeFailure())
        }
    }

    @Test fun displayedModeScopeIsRejectedBeforeAdmissionOnSameAddressReconnect() {
        Fixture().use { f ->
            val old = scopedMode(f.session, NoiseMode.OFF, "old-page")
            f.session++
            f.allowOff = false
            assertEquals(AirPodsResult.ERR_NOT_READY, f.binder.setExtendedConfigJson(old))
            f.advance(1500)
            assertTrue("stale Off must not change permission or schedule a mode", f.writes.isEmpty())
            assertEquals(AirPodsResult.OK, f.binder.setExtendedConfigJson(
                scopedMode(f.session, NoiseMode.OFF, "new-page")))
            f.advance(1500)
            assertEquals(listOf("permission:2", "mode:2:0"), f.writes)
        }
    }

    @Test fun scopedModeKeepsSchedulerCancellationAndDoesNotReplayAcceptedClicks() {
        Fixture().use { f ->
            val command = scopedMode(f.session, NoiseMode.TRANSPARENCY, "scoped")
            assertEquals(AirPodsResult.OK, f.binder.setExtendedConfigJson(command))
            assertEquals(AirPodsResult.ERR_NOT_READY, f.binder.setExtendedConfigJson(command))
            f.idle()
            f.session++
            f.advance(1500)
            assertTrue(f.writes.isEmpty())
            assertEquals(AirPodsResult.ERR_NOT_READY, f.binder.setExtendedConfigJson(
                scopedMode(1, NoiseMode.TRANSPARENCY, "scoped", retry = true)))
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun oldScopedPageCannotCancelANewerValidModeIntent() {
        Fixture().use { f ->
            f.session = 2
            assertEquals(AirPodsResult.OK, f.binder.setExtendedConfigJson(
                scopedMode(2, NoiseMode.NOISE_CANCELLATION, "current")))
            assertEquals(AirPodsResult.ERR_NOT_READY, f.binder.setExtendedConfigJson(
                scopedMode(1, NoiseMode.TRANSPARENCY, "stale")))
            f.advance(1500)
            assertEquals(listOf("mode:2:1"), f.writes)
        }
    }

    @Test fun malformedScopedModeCannotBecomeALegacyOrBackendCommand() {
        Fixture().use { f ->
            val valid = scopedMode(1, NoiseMode.TRANSPARENCY, "valid")
            for (invalid in listOf(
                valid.replace("\"session\":1", "\"session\":0"),
                valid.replace("\"mode\":2", "\"mode\":4"),
                valid.replace("\"mode\":2", "\"mode\":\"2\""),
                valid.replace("\"retry\":false", "\"retry\":0"),
                valid.replace("\"token\":\"valid\"", "\"token\":\"\""),
                valid.replace("\"mode\":2", "\"mode\":2,\"unknown\":true"),
                valid + "tail"
            )) assertEquals(AirPodsResult.ERR_INVALID_ARG, f.binder.setExtendedConfigJson(invalid))
            f.advance(1500)
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun overdueTickCannotWriteIntoSameAddressReconnectBeforeDisconnectCallbackDrains() {
        Fixture().use { f ->
            f.request(NoiseMode.TRANSPARENCY, "old")
            f.idle()
            ShadowSystemClock.advanceBy(Duration.ofMillis(121))
            f.reconnect() // The overdue tick precedes the queued disconnect cleanup.
            f.idle()
            assertTrue("old click reached the new physical session: ${f.writes}", f.writes.isEmpty())
            f.request(NoiseMode.NOISE_CANCELLATION, "new")
            f.advance(1500)
            assertEquals(listOf("mode:2:1"), f.writes)
        }
    }

    @Test fun sessionChangeWithoutDisconnectDeliveryStillRevokesQueuedMode() {
        Fixture().use { f ->
            f.request(NoiseMode.TRANSPARENCY, "old")
            f.idle()
            f.session++
            f.advance(121)
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun reconnectBetweenLastCheckAndModeWriteIsRejectedByBackendIdentity() {
        Fixture().use { f ->
            f.request(NoiseMode.TRANSPARENCY, "old")
            f.idle()
            f.beforeModeWrite = { f.session++ }
            f.advance(121)
            assertTrue("the writer must check the captured identity", f.writes.isEmpty())
        }
    }

    @Test fun offPermissionCannotBeWrittenIntoAReplacementSession() {
        Fixture().use { f ->
            f.allowOff = false
            f.beforePermissionWrite = { f.session++ }
            assertNotEquals(AirPodsResult.OK, f.binder.setNoiseModeIntent(NoiseMode.OFF, "off", false))
            f.advance(1500)
            assertTrue("permission write escaped its accepting session: ${f.writes}", f.writes.isEmpty())
        }
    }

    @Test fun rejectedReplacementClearsOldPendingAndFailurePresentation() {
        Fixture().use { f ->
            f.request(NoiseMode.TRANSPARENCY, "a")
            f.idle()
            assertTrue(f.binder.statusMessage.startsWith("Changing noise mode"))
            f.allowOff = false
            f.permissionResult = AirPodsResult.ERR_PROTOCOL
            assertEquals(AirPodsResult.ERR_PROTOCOL, f.binder.setNoiseModeIntent(NoiseMode.OFF, "b", false))
            f.advance(1500)
            assertNull(f.scheduler.pendingMode)
            assertFalse("cancelled request kept its pending label", f.binder.statusMessage.startsWith("Changing noise mode"))
            assertEquals(0L, (f.field("modeState") as ServiceModeState).failureUntilMs)
            f.request(NoiseMode.NOISE_CANCELLATION, "c")
            f.advance(1500)
            assertEquals(listOf("mode:1:1"), f.writes)
        }
    }

    @Test fun currentOffRequestRestoresPermissionOnceAndUsesCurrentSession() {
        Fixture().use { f ->
            f.allowOff = false
            f.request(NoiseMode.OFF, "off")
            f.advance(1500)
            assertEquals(listOf("permission:1", "mode:1:0"), f.writes)
        }
    }

    @Test fun unknownOffPermissionCannotWritePermissionOrMode() {
        Fixture().use { f ->
            f.allowOff = null
            assertEquals(AirPodsResult.ERR_NOT_READY, f.binder.setNoiseModeIntent(NoiseMode.OFF, "unknown-off", false))
            f.advance(1500)
            assertTrue("unknown permission issued a setting or mode command: ${f.writes}", f.writes.isEmpty())
        }
    }

    @Test fun legacyClientReadsOnlyThreeWireCodesFromNewServiceAndGetsAnExceptionOnFailure() {
        Fixture().use { f ->
            // Original IAirPodsControl transaction number, deliberately independent of generated constants.
            fun readOldClient(): Int {
                val data = android.os.Parcel.obtain()
                val reply = android.os.Parcel.obtain()
                try {
                    data.writeInterfaceToken("me.hyperpods.bridge.IAirPodsControl")
                    assertTrue(f.binder.asBinder().transact(android.os.IBinder.FIRST_CALL_TRANSACTION + 68, data, reply, 0))
                    reply.readException()
                    return reply.readInt().also { assertTrue(it in 0..2) }
                } finally { data.recycle(); reply.recycle() }
            }
            assertEquals(0, readOldClient())
            f.connected = false; f.systemLink = true
            assertEquals(1, readOldClient())
            f.systemLink = false
            assertEquals(2, readOldClient())
            f.failLink = true
            assertThrows(IllegalStateException::class.java) { readOldClient() }
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun newClientConsumesLegacyReadsWithoutInventingAnOfflineOrWritableSession() {
        for (code in listOf(0, 1, 2, -1, 7, null)) {
            val old = object : IAirPodsControl.Default() {
                override fun isConnected() = code == 0
                override fun getLinkState(): Int = code ?: error("query unavailable")
                override fun getModelNumber() = "A3049"
                override fun getConnectedDeviceAddress() = ADDRESS
            }
            val frame = HpControlBus.legacyConnection(old)
            assertEquals(0L, frame.sessionId)
            assertEquals(code == 0, frame.connected)
            assertEquals(code?.takeIf { it in 0..2 } ?: me.hyperpods.bridge.ui.LinkStateReadPolicy.UNKNOWN, frame.linkState)
        }
    }

    @Test fun synchronousStartupAndTwoLaterReportsPublishWithoutAnotherRequest() {
        Fixture(notifyAtStartup = true).use { f ->
            f.service.awaitStateReader()
            assertTrue("onStart must eventually capture its first frame", f.snapshotReads > 0)
            val reports = mutableListOf<Int>()
            val callback = object : me.hyperpods.bridge.IAirPodsCallback.Stub() {
                override fun onStateChanged(connected: Boolean, noiseMode: Int, batteryLeft: Int,
                    batteryRight: Int, batteryCase: Int, earDetectionEnabled: Boolean,
                    conversationalAwarenessEnabled: Boolean, deviceName: String?, statusMessage: String?) = Unit
                override fun onLinkState(state: Int) { reports.add(state) }
            }
            f.binder.registerCallback(callback)
            val initial = reports.size
            assertTrue(initial > 0)
            f.signalChange(); f.service.awaitStateReader()
            assertEquals(initial + 1, reports.size)
            f.signalChange(); f.service.awaitStateReader()
            assertEquals(initial + 2, reports.size)
            assertTrue(reports.all { it == 0 })
            assertTrue(f.writes.isEmpty())
        }
    }

    internal class Fixture(private val address: String = ADDRESS, notifyAtStartup: Boolean = false) : AutoCloseable {
        var session = 1L
        var connected = true
        var systemLink: Boolean? = null
        var failLink = false
        var allowOff: Boolean? = true
        var permissionResult = AirPodsResult.OK
        var modeWriteResult = AirPodsResult.OK
        var reportedMode = NoiseMode.ADAPTIVE
        var modeReport = ListeningModeReadback(sessionId = 1, sequence = 1,
            observedAtMs = SystemClock.elapsedRealtime(), mode = NoiseMode.ADAPTIVE)
        var beforeModeWrite: (() -> Unit)? = null
        var beforePermissionWrite: (() -> Unit)? = null
        var snapshotReads = 0
        val writes = mutableListOf<String>()
        private var changed: (() -> Unit)? = null
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val binder get() = field("binder") as IAirPodsControl
        val scheduler get() = field("modeScheduler") as NoiseModeScheduler
        private val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, args ->
            when (method.name) {
                "onStart" -> { if (notifyAtStartup) signalChange(); Unit }
                "uiSnapshot" -> { snapshotReads++; ControlUiSnapshot(session, SystemClock.elapsedRealtime(), address, connected, 0,
                    mapOf("model_number" to "A3049", "status" to "Connected"),
                    intValues = mapOf("noise_mode" to reportedMode, "confirmed_noise_mode" to reportedMode)) }
                "isConnected", "isReady" -> connected
                "systemLinkUp" -> if (failLink) error("ACL query unavailable") else systemLink ?: connected
                "observedLinkState" -> when {
                    connected -> 0
                    failLink -> error("ACL query unavailable")
                    systemLink == true -> 1
                    else -> 2
                }
                "connectedDeviceAddress" -> address
                "modelNumber" -> "A3049"
                "statusMessage" -> "Connected"
                "boolFeature" -> allowOff == true
                "headTrackingState" -> HeadTrackingState()
                "caseBatteryObservation" -> null
                "noiseMode", "confirmedNoiseMode" -> reportedMode
                "listeningModeReadback" -> modeReport.copy(sessionId = session)
                "setOnStateChanged" -> { @Suppress("UNCHECKED_CAST")
                    changed = args!![0] as (() -> Unit)?; Unit }
                "setNoiseMode", "setNoiseModeForSession" -> {
                    beforeModeWrite?.also { beforeModeWrite = null; it() }
                    if (method.name == "setNoiseModeForSession" && (args!![1] != session || args[2] != address))
                        AirPodsResult.ERR_NOT_READY
                    else { writes += "mode:$session:${args!![0]}"; modeWriteResult }
                }
                "setBoolFeature", "ensureOffModeForSession" -> {
                    beforePermissionWrite?.also { beforePermissionWrite = null; it() }
                    if (method.name == "ensureOffModeForSession" && (args!![0] != session || args[1] != address))
                        AirPodsResult.ERR_NOT_READY
                    else if (method.name == "ensureOffModeForSession" && allowOff == null)
                        AirPodsResult.ERR_NOT_READY
                    else if (permissionResult != AirPodsResult.OK) permissionResult
                    else { if (allowOff != true) writes += "permission:$session"; allowOff = true; AirPodsResult.OK }
                }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    String::class.java -> ""
                    else -> null
                }
            }
        } as AirPodsBackend

        init {
            // Keep the actual backend start/stop closures (including its state listener).
            // Replace only the lazy factory, before the real Binder first realizes it.
            val gate = field("backendHolder")!!
            val holder = get(gate, "holder")!!
            val initializer = get(holder, "initializer")!!
            @Suppress("UNCHECKED_CAST")
            val start = initializer.javaClass.declaredFields.single {
                it.type == kotlin.jvm.functions.Function1::class.java
            }.apply { isAccessible = true }.get(initializer) as (AirPodsBackend) -> Unit
            @Suppress("UNCHECKED_CAST")
            val stop = get(gate, "stop") as (AirPodsBackend) -> Unit
            service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true }
                .set(service, BackendLifecycleGate(create = { backend }, start = start, stop = stop))
            assertTrue(binder.isServiceReady)
            idle()
        }

        fun signalChange() { checkNotNull(changed).invoke() }
        fun reconnect() {
            connected = false
            checkNotNull(changed).invoke()
            session++
            connected = true
            checkNotNull(changed).invoke()
        }
        fun request(mode: Int, token: String) {
            assertEquals(AirPodsResult.OK, binder.setNoiseModeIntent(mode, token, false))
        }
        fun report(mode: Int) {
            reportedMode = mode
            modeReport = ListeningModeReadback(sessionId = session, sequence = modeReport.sequence + 1,
                observedAtMs = SystemClock.elapsedRealtime(), mode = mode)
        }
        fun card() = service.javaClass.getDeclaredMethod("notificationCard").apply {
            isAccessible = true
        }.invoke(service) as NotificationCardState
        fun card(frame: ServiceStateCapture.Frame) = service.javaClass.getDeclaredMethod(
            "notificationCard", ServiceStateCapture.Frame::class.java).apply { isAccessible = true }
            .invoke(service, frame) as NotificationCardState
        @Suppress("UNCHECKED_CAST")
        fun frame() = (field("stateCapture\$delegate") as Lazy<ServiceStateCapture>).value.capture(backend)
        fun snapshot() = me.hyperpods.bridge.backend.ControlUiSnapshotCodec.decode(binder.uiSnapshot)!!
        fun snapshotProxy(transform: (ControlUiSnapshot) -> ControlUiSnapshot): IAirPodsControl =
            Proxy.newProxyInstance(IAirPodsControl::class.java.classLoader,
                arrayOf(IAirPodsControl::class.java)) { _, method, args ->
                if (method.name == "getUiSnapshot")
                    me.hyperpods.bridge.backend.ControlUiSnapshotCodec.encode(transform(snapshot()))
                else method.invoke(binder, *(args ?: emptyArray()))
            } as IAirPodsControl
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        fun advance(ms: Long) { idle(); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)) }
        fun field(name: String) = get(service, name)
        override fun close() {
            HpControlBus.attach(null)
            service.onDestroy()
            (field("stateHandler") as Handler).removeCallbacksAndMessages(null)
        }
        private fun get(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(owner)
    }

    companion object {
        private const val ADDRESS = "02:11:22:33:44:55"
        private fun scopedMode(session: Long, mode: Int, token: String, retry: Boolean = false) =
            org.json.JSONObject().put("schema", "hyperpods.mode.v1").put("address", ADDRESS)
                .put("session", session).put("mode", mode).put("token", token).put("retry", retry).toString()
    }
}
