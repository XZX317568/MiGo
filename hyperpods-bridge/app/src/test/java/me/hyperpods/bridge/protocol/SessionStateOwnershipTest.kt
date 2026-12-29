package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Modifier

/** Runtime field contracts: visibility belongs to storage, not a forwarding property. */
class SessionStateOwnershipTest {
    @Test fun crossThreadTruthRetainsItsVolatileVisibilityOnTheSingleStorage() {
        val names = listOf("desiredRunning", "watchdogRestarts", "pendingAudioTakeover", "takeoverGeneration",
            "controlReady", "controlSessionId", "connected", "systemLinkObservation", "airPodsDevice", "localMac",
            "peerHoldsAudio", "otherDeviceTookOver", "lastDropAtMs", "aclMissStreak", "failedConnectAttempts",
            "immediateAttempt", "externalUiVisible", "appBatteryReport", "caseBatteryObservation", "noiseMode",
            "leftInEar", "rightInEar", "leftStablyWorn", "rightStablyWorn", "earStateInitialized",
            "preferredNoiseMode", "conversationSpeaking", "lastYieldAtMs", "lastTakeOverAtMs", "holdOwnershipUntilMs")
        for (name in names) assertTrue(name, Modifier.isVolatile(SessionState::class.java.getDeclaredField(name).modifiers))
        for (name in listOf("earDetection", "conversational", "adaptiveVolume", "micMode", "customEqEnabled",
            "customEqLow", "customEqMid", "customEqHigh", "toneVolume", "inCaseToneVolume", "adaptiveAncStrength")) {
            assertTrue(name, Modifier.isVolatile(SessionSettingsState::class.java.getDeclaredField(name).modifiers))
        }
    }

    @Test fun constructionKeepsOriginalDefaultsAndIndependentQueuesWithoutPlatformResources() {
        val a = SessionState(); val b = SessionState()
        assertFalse(a.running.get()); assertFalse(a.connected); assertFalse(a.controlReady)
        assertEquals(0L, a.controlSessionId); assertEquals(-1L, a.modelReplaySessionId)
        assertEquals(-1, a.batteryLeft); assertEquals(-1, a.batteryRight); assertEquals(-1, a.batteryCase)
        assertFalse(a.multiDeviceEnabled); assertTrue(a.multiDeviceDesired); assertTrue(a.settings.automaticConnectionEnabled)
        assertEquals(listOf(0, 1, 2), a.settings.stemPressActions.toList())
        assertEquals(listOf(50, 50, 50), listOf(a.settings.customEqLow, a.settings.customEqMid, a.settings.customEqHigh))
        assertEquals(75, a.settings.toneVolume); assertEquals(80, a.settings.inCaseToneVolume)
        assertEquals(250L, a.connectRetryPolicy.nextDelay(true, false, 4000L))
        assertEquals(1, a.connectRetryPolicy.fastStreak)
        assertEquals(0, b.connectRetryPolicy.fastStreak)
        assertFalse(a.deviceNameDeniedOnce.get())
        a.pendingControls["one"] = PendingControl(0, "AA", { 0 })
        assertTrue(b.pendingControls.isEmpty()); assertNotSame(a.settings, b.settings)
        for (field in SessionState::class.java.declaredFields) {
            assertFalse(field.name, Thread::class.java.isAssignableFrom(field.type))
            assertFalse(field.name, field.type.name in setOf("android.content.Context", "android.bluetooth.BluetoothSocket"))
        }
    }

    @Test fun settingsCannotWriteConnectionIdentityOrAccessTheOwnerQueue() {
        val setters = SessionSettingsHost::class.java.methods.map { it.name }.filter { it.startsWith("set") }
        assertEquals(listOf("setStatusMessage"), setters)
        val stored = SessionSettingsState::class.java.declaredFields.map { it.name }
        assertFalse(stored.contains("connected")); assertFalse(stored.contains("controlReady"))
        assertFalse(stored.contains("controlSessionId")); assertFalse(stored.contains("airPodsDevice"))
        assertFalse(stored.contains("pendingControls"))
    }

    @Test fun replacementOwnerCannotReuseThePreviousOwnersGeneration() {
        val first = SessionState()
        first.advanceControlSession()
        val connected = first.controlSessionId
        first.advanceControlSession()
        val closed = first.controlSessionId
        assertTrue(closed > connected)
        val replacement = SessionState()
        replacement.advanceControlSession()
        assertTrue(replacement.controlSessionId > closed)
        val replacementId = replacement.controlSessionId
        first.advanceControlSession()
        assertTrue(first.controlSessionId > replacementId)
    }
}
