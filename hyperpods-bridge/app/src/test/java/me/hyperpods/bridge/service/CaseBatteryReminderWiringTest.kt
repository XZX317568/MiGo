package me.hyperpods.bridge.service

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Contracts at the real receive/queue boundary complement event-policy and Android host tests. */
class CaseBatteryReminderWiringTest {
    private fun source(path: String) = File("src/main/$path").readText()
    private fun kotlin(path: String) = source("java/me/hyperpods/bridge/$path.kt")

    @Test fun rawCaseKeepsUnknownWireValuesAndRequiresAnExplicitComponent() {
        // The actual callback/probe order is executed by ControlUiSnapshotServiceReplayTest.
        // Here keep the independent raw-vs-display contract executable, not indentation based.
        val bytes = byteArrayOf(4, 0, 4, 0, 4, 0, 3,
            4, 0, 80, 2, 0, 2, 0, 75, 2, 0, 8, 0, -1, 5, 0)
        val raw = requireNotNull(me.hyperpods.bridge.backend.CaseBatteryObservation.fromPacket(
            "aa:bb:cc:dd:ee:ff", 17, 1, 1_000, bytes))
        assertEquals(255, raw.level)
        assertEquals(5, raw.status)
        bytes[17] = 99
        assertNull(me.hyperpods.bridge.backend.CaseBatteryObservation.fromPacket(
            raw.deviceAddress, 17, 2, 1_001, bytes))
    }

    @Test fun serviceCapturesBeforePostingAndDoesNotUseRefreshOrCacheAsAnObservation() {
        val service = kotlin("service/AirPodsControlService")
        val listener = service.substringAfter("owner.setOnStateChanged {").substringBefore("owner.onStart()")
        assertTrue(listener.indexOf("CaseBatteryState.capture(owner)") in 0 until listener.indexOf("readState { backend"))
        assertTrue(listener.contains("deliverCaseBatteryState(frame.device, caseState, caseSupport)"))
        val dispatch = service.substringAfter("private fun dispatchState(")
        assertFalse(dispatch.contains("caseBatteryReminder?.onBackendState"))
        assertFalse(kotlin("service/CaseBatteryReminder").contains("BatterySnapshotStore"))
    }

    @Test fun backendExtensionDefaultsToNoObservationWithoutChangingAidl() {
        assertTrue(kotlin("backend/AirPodsBackend").contains("fun caseBatteryObservation(): CaseBatteryObservation? = null"))
        assertTrue(kotlin("backend/ProtocolAirPodsBackend").contains("override fun caseBatteryObservation() = session.caseBatteryObservation"))
        for (aidl in listOf("IAirPodsControl.aidl", "IAirPodsCallback.aidl")) {
            assertFalse(source("aidl/me/hyperpods/bridge/$aidl").contains("CaseBattery"))
        }
    }

    @Test fun noNewPollingWakeupsConnectionsOrBudStateAreAddedToTheReminder() {
        for (path in listOf("service/CaseBatteryAlert", "service/CaseBatteryReminder", "service/CaseBatteryAlertPreferences")) {
            val text = kotlin(path)
            for (forbidden in listOf("postDelayed", "AlarmManager", "WakeLock", "requestBatteryProbe", "withBackend", "LowBatteryAlert.next")) {
                assertFalse("$path must not contain $forbidden", text.contains(forbidden))
            }
        }
        val reminder = kotlin("service/CaseBatteryReminder")
        assertTrue(reminder.contains("NOTIFICATION_ID = 45"))
        assertTrue(reminder.contains("CHANNEL_ID = \"hyperpods_battery\""))
        assertTrue(reminder.contains(".setSilent(true)"))
    }

    @Test fun realDisconnectAndNormalShutdownHaveDedicatedCancellation() {
        val service = kotlin("service/AirPodsControlService")
        assertTrue(service.contains("android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED"))
        assertTrue(service.contains("caseBatteryReminder?.onDisconnected(address)"))
        val shutdown = service.substringAfter("override fun onDestroy()").substringBefore("private fun startAsForeground")
        assertTrue(shutdown.contains("caseBatteryReminder?.close()"))
    }
}
