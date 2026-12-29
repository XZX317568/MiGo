package me.hyperpods.bridge.ui

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.ui.OnboardingSetupChecks.Facts
import me.hyperpods.bridge.ui.OnboardingSetupChecks.Hint
import me.hyperpods.bridge.ui.OnboardingSetupChecks.Item
import me.hyperpods.bridge.ui.OnboardingSetupChecks.Phone
import me.hyperpods.bridge.ui.OnboardingSetupChecks.Status
import org.junit.Assert.*
import org.junit.Test

class OnboardingSetupChecksTest {
    private val now = 20_000L
    private val target = "AA:BB:CC:DD:EE:01"
    private val phone = Phone("Redmi", "25053RT47C", "onyx", "generic Android build", "OS4.0.2.0.XOLCNXM")
    private val snapshot = ControlUiSnapshot(7L, now, target, true, 0,
        textValues = mapOf(ControlUiSnapshot.MODEL_NUMBER to "A3049"),
        intValues = mapOf("runtime_aacp_control_state" to 1))
    private val ready = Facts(true, true, true, target, snapshot, phone, true)

    private fun report(f: Facts?, skipped: Set<Item> = emptySet(), at: Long = now) =
        OnboardingSetupChecks.evaluate(f, at, skipped = skipped)

    @Test fun openingAndPerItemDetectionCannotMarkUnexaminedCardsAsPassed() {
        val initial = report(null)
        assertTrue(initial.rows.all { it.status == Status.NOT_CHECKED })
        assertFalse(initial.canContinue)
        assertEquals(Item.BLUETOOTH_PERMISSION, initial.firstBlocking)
        val one = OnboardingSetupChecks.evaluate(ready, now, checked = setOf(Item.PHONE_MODEL))
        assertEquals(Status.VERIFIED, one[Item.PHONE_MODEL].status)
        assertEquals(Status.NOT_CHECKED, one[Item.BLUETOOTH_PERMISSION].status)
        assertFalse(one.canContinue)
    }

    @Test fun permissionDenialOrRevocationWinsOverPreviousPositiveDeviceEvidence() {
        assertTrue(report(ready).canContinue)
        val denied = report(ready.copy(bluetoothGranted = false))
        assertEquals(Status.NEEDS_SETUP, denied[Item.BLUETOOTH_PERMISSION].status)
        for (item in listOf(Item.BLUETOOTH_POWER, Item.PAIRED_TARGET, Item.CONTROL_CONNECTION, Item.HEADPHONE_MODEL)) {
            assertEquals(Status.UNKNOWN, denied[item].status)
            assertEquals(Hint.CHECK_PERMISSION, denied[item].hint)
        }
        assertFalse(denied.canContinue)
        assertEquals(Status.UNKNOWN, report(ready.copy(bluetoothGranted = null))[Item.BLUETOOTH_PERMISSION].status)
        assertTrue(report(ready).canContinue)
    }

    @Test fun powerOffOrUnreadableCannotBecomeNotPaired() {
        val off = report(ready.copy(bluetoothOn = false, pairedWithTarget = false))
        assertEquals(Status.NEEDS_SETUP, off[Item.BLUETOOTH_POWER].status)
        assertEquals(Status.UNKNOWN, off[Item.PAIRED_TARGET].status)
        assertEquals(Hint.CHECK_BLUETOOTH, off[Item.PAIRED_TARGET].hint)
        assertEquals(Status.UNKNOWN, report(ready.copy(bluetoothOn = null))[Item.BLUETOOTH_POWER].status)
    }

    @Test fun skipChangesNavigationButPreservesTheEvidenceAndOtherBlockers() {
        val absent = ready.copy(bluetoothGranted = false)
        val one = report(absent, setOf(Item.BLUETOOTH_PERMISSION))
        assertTrue(one[Item.BLUETOOTH_PERMISSION].skipped)
        assertTrue(one[Item.BLUETOOTH_PERMISSION].canAdvance)
        assertEquals(Status.NEEDS_SETUP, one[Item.BLUETOOTH_PERMISSION].status)
        assertEquals(Item.BLUETOOTH_POWER, one.firstBlocking)
        val all = report(absent, one.rows.filter { !it.canAdvance }.map { it.item }.toSet() + Item.BLUETOOTH_PERMISSION)
        assertTrue(all.canContinue)
        assertEquals(Status.UNKNOWN, all[Item.CONTROL_CONNECTION].status)
        assertFalse(report(absent).canContinue) // a new visit does not inherit this visit's skip
    }

    @Test fun pairingRequiresTheTargetNotJustAnUnrelatedBondOrCachedSession() {
        val noTarget = report(ready.copy(targetAddress = null))
        assertEquals(Status.UNKNOWN, noTarget[Item.PAIRED_TARGET].status)
        assertEquals(Status.UNKNOWN, noTarget[Item.CONTROL_CONNECTION].status)
        val removed = report(ready.copy(pairedWithTarget = false))
        assertEquals(Status.NEEDS_SETUP, removed[Item.PAIRED_TARGET].status)
        assertEquals(Status.UNKNOWN, removed[Item.CONTROL_CONNECTION].status)
        val other = report(ready.copy(targetAddress = "AA:BB:CC:DD:EE:02"))
        assertEquals(Status.UNKNOWN, other[Item.CONTROL_CONNECTION].status)
        assertEquals(Status.UNKNOWN, other[Item.HEADPHONE_MODEL].status)
    }

    @Test fun freshSystemOnlyOrOfflineIsDifferentFromControlReady() {
        val systemOnly = report(ready.copy(snapshot = snapshot.copy(connected = false, linkState = 1)))
        assertEquals(Status.VERIFIED, systemOnly[Item.PAIRED_TARGET].status)
        assertEquals(Status.NEEDS_SETUP, systemOnly[Item.CONTROL_CONNECTION].status)
        assertEquals(Hint.SYSTEM_ONLY, systemOnly[Item.CONTROL_CONNECTION].hint)
        assertEquals(Status.UNKNOWN, systemOnly[Item.HEADPHONE_MODEL].status)
        val offline = report(ready.copy(snapshot = snapshot.copy(connected = false, linkState = 2)))
        assertEquals(Hint.DISCONNECTED, offline[Item.CONTROL_CONNECTION].hint)
        assertEquals(Status.VERIFIED, report(ready)[Item.CONTROL_CONNECTION].status)
    }

    @Test fun absentExpiredOrFutureSnapshotNeverProvesIdentityOrCurrentControl() {
        assertEquals(Status.VERIFIED, report(ready, at = now + 15_000)[Item.CONTROL_CONNECTION].status)
        for (r in listOf(report(ready, at = now + 15_001), report(ready, at = now - 1),
            report(ready.copy(snapshot = null)))) {
            assertEquals(Status.UNKNOWN, r[Item.CONTROL_CONNECTION].status)
            assertEquals(Status.UNKNOWN, r[Item.HEADPHONE_MODEL].status)
            assertFalse(r.canContinue)
        }
        val missingHandshake = report(ready.copy(snapshot = snapshot.copy(intValues = emptyMap())))
        assertEquals(Status.UNKNOWN, missingHandshake[Item.CONTROL_CONNECTION].status)
        assertEquals(Status.VERIFIED, missingHandshake[Item.HEADPHONE_MODEL].status)
    }

    @Test fun identifiedOtherModelIsNotTheLaunchHeadsetAndMissingIdentityStaysUnknown() {
        fun headset(code: String) = report(ready.copy(snapshot = snapshot.copy(textValues =
            mapOf(ControlUiSnapshot.MODEL_NUMBER to code))))[Item.HEADPHONE_MODEL]
        assertEquals(Status.VERIFIED, headset("A3049").status)
        assertEquals(Status.OUTSIDE_RELEASE, headset("A3048").status)
        assertEquals(Status.UNKNOWN, headset("A0000").status)
        assertNull(headset("user supplied alias").value)
        val rejected = report(ready.copy(snapshot = snapshot.copy(intValues = mapOf(
            "identity_result" to AirPodsResult.ERR_UNSUPPORTED, "runtime_aacp_control_state" to 1))))
        assertEquals(Hint.IDENTITY_REJECTED, rejected[Item.HEADPHONE_MODEL].hint)
        assertNotEquals(Status.VERIFIED, rejected[Item.CONTROL_CONNECTION].status)
    }

    @Test fun publicHardwareAndExactSystemBuildAreIndependentChecks() {
        assertFalse(Item.PHONE_MODEL.required)
        assertFalse(Item.PHONE_MODEL.shownInGuide)
        assertFalse(Item.SYSTEM_VERSION.required)
        assertFalse(Item.SYSTEM_VERSION.shownInGuide)
        assertFalse(Item.HEADPHONE_MODEL.required)
        assertFalse(Item.HEADPHONE_MODEL.shownInGuide)
        val partial = report(ready.copy(phone = phone.copy(incremental = "17", display = "Android 17")))
        assertEquals(Status.VERIFIED, partial[Item.PHONE_MODEL].status)
        assertEquals(Status.UNKNOWN, partial[Item.SYSTEM_VERSION].status)
        assertEquals(Hint.COMPARE_SYSTEM_VERSION, partial[Item.SYSTEM_VERSION].hint)
        assertTrue(partial.canContinue)
        assertNull(partial.firstBlocking)
        val foreign = report(ready.copy(phone = phone.copy(manufacturer = "other")))
        assertEquals(Status.OUTSIDE_RELEASE, foreign[Item.PHONE_MODEL].status)
        assertTrue(foreign.canContinue)
        assertEquals(Status.UNKNOWN, report(ready.copy(phone = Phone()))[Item.PHONE_MODEL].status)
        assertEquals(Status.VERIFIED, report(ready)[Item.SYSTEM_VERSION].status)
    }

    @Test fun missingOrDeniedOptionalNotificationAccessDoesNotBlockOrBecomeVerified() {
        val denied = report(ready.copy(notificationsEnabled = false))
        assertEquals(Status.NEEDS_SETUP, denied[Item.NOTIFICATIONS].status)
        assertFalse(denied[Item.NOTIFICATIONS].skipped)
        assertTrue(denied.canContinue)
        val unknown = report(ready.copy(notificationsEnabled = null))
        assertEquals(Status.UNKNOWN, unknown[Item.NOTIFICATIONS].status)
        assertNull(unknown.firstBlocking)
    }

    @Test fun optionalBleLocationAccessDoesNotBlockAndReportsGrantedState() {
        assertFalse(Item.BLE_LOCATION.required)
        assertFalse(Item.BLE_LOCATION.shownInGuide)
        val denied = report(ready.copy(bleLocationGranted = false))
        assertEquals(Status.NEEDS_SETUP, denied[Item.BLE_LOCATION].status)
        assertTrue(denied.canContinue)
        assertNull(denied.firstBlocking)
        val granted = report(ready.copy(bleLocationGranted = true))
        assertEquals(Status.VERIFIED, granted[Item.BLE_LOCATION].status)
    }
}
