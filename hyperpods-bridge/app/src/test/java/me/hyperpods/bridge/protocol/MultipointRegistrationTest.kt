package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.SessionMediaCoordinatorTest.Fixture
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import org.junit.Assert.*
import org.junit.Test

class MultipointRegistrationTest {
    private fun Fixture.report(vararg peers: String) {
        oldConnectedDevices = connectedDevices
        connectedDevices = (listOf(state.localMac) + peers).map {
            AACPManager.Companion.ConnectedDevice(it, 0, 1, null)
        }
        coordinator.onConnectedDevicesReceived(connectedDevices)
    }

    @Test fun nextListRetriesOnlyTheFailedRegistrationStepOnce() {
        for (failed in listOf("new", "tipi")) with(Fixture()) {
            registrationResult = { it != failed }
            report(A)
            assertRegistrations(A)
            call = true
            report(A)
            assertRegistrations(A)
            call = false
            registrationResult = { true }
            repeat(3) { report(A) }
            assertEquals(listOf("new:$A", "tipi:$A", "$failed:$A"), events.filter { it.endsWith(":$A") })
        }
    }

    @Test fun retryBudgetAndFailedStepsCannotCrossDisableOrSessionChange() = with(Fixture()) {
        registrationResult = { it != "tipi" }
        repeat(5) { report(A) }
        assertEquals(2, events.count { it == "tipi:$A" })
        assertEquals(1, events.count { it == "new:$A" })
        state.advanceControlSession()
        report(A)
        assertEquals(2, events.count { it == "new:$A" })
        coordinator.setMultiDeviceEnabled(false)
        report(A)
        assertEquals(3, events.count { it == "tipi:$A" })
    }

    private fun Fixture.singleBudTransition() {
        ear(0, 0)
        run("ear-dwell")
        ear(0, 2)
    }

    private fun Fixture.assertRegistrations(vararg peers: String) {
        assertEquals(peers.flatMap { listOf("new:$it", "tipi:$it") },
            events.filter { it.startsWith("new:") || it.startsWith("tipi:") })
    }

    @Test fun twoOneOneTwoClearsCallAndHoldButDoesNotRegisterAgainAfter1922ms() {
        with(Fixture()) {
            report(A)
            clock += 60_000L
            singleBudTransition()
            audioSource = AACPManager.Companion.AudioSource(A, AACPManager.Companion.AudioSourceType.CALL)
            coordinator.onAudioSourceReceived(byteArrayOf())
            coordinator.onOwnershipChangeReceived(false)
            assertTrue(state.peerHoldsAudio)
            report()
            assertNull(audioSource)
            assertFalse(state.peerHoldsAudio)
            assertFalse(state.otherDeviceTookOver)
            assertFalse(state.peerAudio.visible)
            clock += 1_000L
            report()
            clock += 922L
            val before = notifications
            report("aa-bb-cc-dd-ee-01")
            assertEquals(before + 1, notifications)
            clock += 6_000L
            report(A)
            assertRegistrations(A)
        }
    }

    @Test fun sameSizeReplacementAndMixedReturnOnlyRegisterNewIdentities() {
        with(Fixture()) {
            singleBudTransition()
            report(A, "aa-bb-cc-dd-ee-01", state.localMac.replace(':', '-'))
            report(B)
            report(A, B, C)
            assertRegistrations(A, B, C)
            assertEquals("双设备：已发现 1 台对端", state.statusMessage)
        }
    }

    @Test fun repeatedAbsenceDoesNotExtendTheThreeSecondGap() {
        with(Fixture()) {
            report(A)
            singleBudTransition()
            report()
            clock += 2_900L
            report()
            clock += 101L
            report(A)
            assertRegistrations(A, A)
        }
    }

    @Test fun shortReconnectWithoutRecentTransitionStillRegisters() {
        with(Fixture()) {
            report(A)
            report()
            clock += 100L
            report(A)
            singleBudTransition()
            clock += 5_001L
            report()
            report(A)
            assertRegistrations(A, A, A)
        }
    }

    @Test fun replacementControlSessionAndOffOnDiscardRecentDepartures() {
        with(Fixture()) {
            singleBudTransition()
            report(A)
            report()
            state.advanceControlSession()
            report(A)
            report()
            coordinator.setMultiDeviceEnabled(false)
            coordinator.setMultiDeviceEnabled(true)
            report(A)
            assertRegistrations(A, A, A)
        }
    }

    @Test fun disabledReportsCannotConsumeFirstRegistrationAfterEnable() {
        with(Fixture()) {
            report(A)
            coordinator.setMultiDeviceEnabled(false)
            report(A, B)
            assertRegistrations(A)
            coordinator.setMultiDeviceEnabled(true)
            report(A, B)
            report(B, A)
            assertRegistrations(A, A, B)
        }
    }

    @Test fun otherModelsKeepTheirNormalReconnect() = with(Fixture()) {
        state.modelNumber = "A2698"
        report(A)
        singleBudTransition()
        report()
        clock += 1_922L
        report(A)
        assertRegistrations(A, A)
    }

    private companion object {
        const val A = "AA:BB:CC:DD:EE:01"
        const val B = "AA:BB:CC:DD:EE:02"
        const val C = "AA:BB:CC:DD:EE:03"
    }
}
