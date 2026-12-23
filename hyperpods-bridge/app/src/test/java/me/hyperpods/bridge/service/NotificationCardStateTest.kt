package me.hyperpods.bridge.service

import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.*
import org.junit.Test

class NotificationCardStateTest {
    @Test fun notificationAndAppShareTheCaseHistoryAndItsActualObservationTime() {
        val source = snapshot(connected = false).copy(
            textValues = mapOf("passive_battery_source" to "ble_verified",
                "passive_battery_address" to "AA:BB:CC:DD:EE:FF",
                "passive_battery_observed_at" to "90", "passive_battery_case_observed_at" to "80"),
            booleanValues = mapOf("passive_battery_available" to true),
            intValues = mapOf("passive_battery_left" to 60, "passive_battery_case" to 30))
        val card = NotificationCardState.from(source, NotificationPhase.SYSTEM_ONLY, null)
        val app = me.hyperpods.bridge.backend.BatteryDisplaySnapshot.from(source)
        assertTrue(card.caseHistorical)
        assertEquals(app.caseHistorical, card.caseHistorical)
        assertEquals(80L, card.caseObservedAtElapsedMs)
        assertEquals(app.caseObservedAtElapsedMs, card.caseObservedAtElapsedMs)
        assertEquals(app.case.level, card.batteries.single { it.part == NotificationCardState.Part.CASE }.level)
        assertNotEquals(card, card.copy(caseObservedAtElapsedMs = 81L))
        assertNotEquals(card, card.copy(caseHistorical = false))
    }

    @Test fun passiveBatteryNeverCreatesControlsAndStillAllowsExplicitReconnect() {
        val source = snapshot(connected = false).copy(
            booleanValues = mapOf("passive_battery_available" to true),
            intValues = mapOf("passive_battery_left" to 60, "passive_battery_right" to 70,
                "passive_battery_case" to -1),
            textValues = mapOf("passive_battery_observed_at" to "80"))
        val card = NotificationCardState.from(source, NotificationPhase.SYSTEM_ONLY, null)
        assertTrue(card.batteryApproximate)
        assertEquals(80L, card.batteryObservedAtElapsedMs)
        assertEquals(listOf(60, 70, -1), card.batteries.map { it.level })
        assertTrue(card.modes.isEmpty())
        assertFalse(card.showsStrength)
        assertFalse(card.opensNativeCard)
        assertTrue(card.canReconnect)
    }
    private fun snapshot(number: String = "A3049", fresh: Boolean = true, connected: Boolean = true,
        mode: Int = 1, charging: Boolean = true, left: Int = 0) = ControlUiSnapshot(
        7, 100, "AA:BB:CC:DD:EE:FF", connected, if (connected) 0 else 1,
        mapOf("model_number" to number, "device_name" to "My pods"),
        mapOf("notification_battery_fresh" to fresh, "battery_left_charging" to charging),
        mapOf("noise_mode" to 3, "confirmed_noise_mode" to mode, "battery_left" to left,
            "battery_right" to 72, "battery_case" to 40))
    private fun card(number: String) = NotificationCardState.from(
        snapshot(number, connected = me.hyperpods.bridge.protocol.AirPodsModels.isKnown(number)),
        NotificationPhase.IDLE, null)

    @Test fun actionsFollowActualCapabilitiesAndNeverOfferOff() {
        assertEquals(listOf(1, 3), card("A3049").modes)
        assertEquals(listOf(1), card("A2084").modes)
        assertEquals(emptyList<Int>(), card("A2096").modes)
        assertEquals(emptyList<Int>(), card("A1914").modes)
        assertEquals(emptyList<Int>(), card("A2032").modes)
        assertEquals(emptyList<Int>(), card("unknown").modes)
    }
    @Test fun admittedAirPodsShowTheirPartsAndRejectedModelsShowNoBatteryPanel() {
        val parts = listOf(NotificationCardState.Part.LEFT, NotificationCardState.Part.RIGHT,
            NotificationCardState.Part.CASE)
        assertEquals(parts, card("A3049").batteries.map { it.part })
        assertEquals(parts, card("A2032").batteries.map { it.part })
        for (number in listOf("A2096", "A3150", "A1914", "unknown")) {
            assertFalse(card(number).connected)
            assertTrue(card(number).batteries.isEmpty())
        }
    }
    @Test fun zeroIsRealAndChargingExpiresWithTheReading() {
        val fresh = NotificationCardState.from(snapshot(), NotificationPhase.IDLE, null)
        assertEquals(0, fresh.batteries.first().level)
        assertTrue(fresh.batteries.first().charging)
        val stale = NotificationCardState.from(snapshot(fresh = false), NotificationPhase.IDLE, null)
        assertTrue(stale.batteries.all { it.level == -1 && !it.charging })
        val missing = NotificationCardState.from(snapshot(left = -1), NotificationPhase.IDLE, null)
        assertFalse(missing.batteries.first().charging)
    }
    @Test fun pendingAndFailureNeverSelectTheTargetBeforeConfirmation() {
        val pending = NotificationCardState.from(snapshot(), NotificationPhase.MODE_PENDING, 3)
        assertEquals(1, pending.currentMode)
        assertEquals(3, pending.pendingMode)
        val failure = NotificationCardState.from(snapshot(), NotificationPhase.MODE_FAILED, 3)
        assertEquals(1, failure.currentMode)
        assertNull(failure.pendingMode)
        val confirmed = NotificationCardState.from(snapshot(mode = 3), NotificationPhase.IDLE, null)
        assertEquals(3, confirmed.currentMode)
    }
    @Test fun disconnectedAndUninitializedHaveNoEmptyControlPanel() {
        val standby = NotificationCardState.from(snapshot(connected = false), NotificationPhase.SYSTEM_ONLY, 2)
        assertTrue(standby.batteries.isEmpty())
        assertTrue(standby.modes.isEmpty())
        assertFalse(standby.opensNativeCard)
        assertTrue(standby.copy(nativeCardAvailable = true).opensNativeCard)
        assertTrue(standby.canReconnect)
        assertFalse(standby.copy(systemConnected = false).opensNativeCard)
        assertFalse(NotificationCardState().canReconnect)
        assertFalse(NotificationCardState().opensNativeCard)
    }
    @Test fun repaintEqualityIncludesEveryGraphicalAndClickChange() {
        val original = card("A3049")
        assertNotEquals(original, original.copy(currentMode = 3))
        assertNotEquals(original, original.copy(modelNumber = "A2096"))
        assertNotEquals(original, original.copy(address = "11:22:33:44:55:66"))
        assertNotEquals(original, original.copy(sessionId = 8))
        assertNotEquals(original, original.copy(adaptiveStrength = 50))
        assertNotEquals(original, original.copy(strengthSent = true))
        assertNotEquals(original, original.copy(nativeCardAvailable = true))
        assertNotEquals(original, NotificationCardState.from(snapshot(charging = false), NotificationPhase.IDLE, null))
        assertEquals(original, card("A3049"))
    }
    @Test fun strengthRequiresConfirmedAdaptiveModeAndNeverFallsBackToSavedPreference() {
        val source = snapshot(mode = 3)
        val unknown = NotificationCardState.from(source.copy(intValues = source.intValues +
            ("adaptive_strength" to 75)), NotificationPhase.IDLE, null)
        assertTrue(unknown.showsStrength)
        assertEquals(-1, unknown.adaptiveStrength)
        val read = NotificationCardState.from(source.copy(intValues = source.intValues +
            ("strength_value" to 0)), NotificationPhase.IDLE, null)
        assertEquals(0, read.adaptiveStrength)
        assertFalse(read.copy(currentMode = 1).showsStrength)
        assertFalse(read.copy(connected = false).showsStrength)
    }
    @Test fun acceptedStrengthIsDiscardedByReadbackDisconnectOrReplacement() {
        val source = snapshot(mode = 3).copy(textValues = snapshot().textValues +
            ("strength_sequence" to "4"))
        val accepted = NotificationStrengthCommand.accepted(source, 75)
        assertTrue(accepted.appliesTo(source))
        assertFalse(accepted.appliesTo(source.copy(sessionId = 8)))
        assertFalse(accepted.appliesTo(source.copy(deviceAddress = "11:22:33:44:55:66")))
        assertFalse(accepted.appliesTo(source.copy(connected = false)))
        assertFalse(accepted.appliesTo(source.copy(textValues = source.textValues +
            ("strength_sequence" to "5"))))
    }
    @Test fun oldNotificationCommandsCannotCrossDeviceOrSessionAndLegacyTokensStillWork() {
        val token = NotificationCommandScope.token(7, "AA:BB:CC:DD:EE:FF", "unique")
        assertTrue(NotificationCommandScope.matches(token, 7, "aa:bb:cc:dd:ee:ff"))
        assertFalse(NotificationCommandScope.matches(token, 8, "AA:BB:CC:DD:EE:FF"))
        assertFalse(NotificationCommandScope.matches(token, 7, "11:22:33:44:55:66"))
        assertFalse(NotificationCommandScope.matches("notification/broken", 7, "AA:BB:CC:DD:EE:FF"))
        assertTrue(NotificationCommandScope.matches("legacy-token", 8, ""))
    }
}
