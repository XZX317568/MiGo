package me.hyperpods.bridge.protocol

import java.io.File
import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

class DailyCandidateRegressionTest {
    @Test fun takeoverIntentExpiresAndNeverChangesSource() {
        val automatic = AudioTakeoverRequest(false, "AA:BB", 10, 30_000)
        assertTrue(automatic.isValid(29_999, "aa:bb", 10))
        assertTrue(automatic.isValid(29_999, "AA:BB", 11)) // Fresh connection establishment.
        assertFalse(automatic.userInitiated)
        assertFalse(automatic.isValid(30_000, "AA:BB", 11))
        assertFalse(automatic.isValid(20_000, "CC:DD", 11))
        assertFalse(automatic.isValid(20_000, "AA:BB", 12))
        assertFalse(automatic.isValid(20_000, "AA:BB", 9))
        assertTrue(automatic.copy(userInitiated = true).userInitiated)
    }

    @Test fun connectedWriteFailureNeverCommitsIncludingExceptions() {
        for (throwing in listOf(false, true)) {
            var saved = false
            val result = commitSetting(true, {
                if (throwing) error("transport gone")
                false
            }, { saved = true })
            assertEquals(AirPodsResult.ERR_PROTOCOL, result)
            assertFalse(saved)
        }
    }

    @Test fun connectedSuccessCommitsAfterSendAndOfflinePreferenceIsPreserved() {
        val order = mutableListOf<String>()
        assertEquals(AirPodsResult.OK, commitSetting(true, { order += "send"; true }, { order += "save" }))
        assertEquals(listOf("send", "save"), order)
        order.clear()
        assertEquals(AirPodsResult.OK, commitSetting(false, { error("offline send") }, { order += "save" }))
        assertEquals(listOf("save"), order)
    }

    @Test fun notificationDenialIsNotABluetoothPrerequisite() {
        val source = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        val permissions = source.substringAfter("private fun hasBluetoothPermissions()")
            .substringBefore("protected open fun shouldShowBluetoothPermissionRationale")
        assertTrue(permissions.contains("BluetoothConnectAccess.granted(this)"))
        assertFalse(permissions.contains("POST_NOTIFICATIONS"))
        val callback = source.substringAfter("private val permissionLauncher").substringBefore("private val conn")
        assertTrue(callback.contains("if (hasBluetoothPermissions())"))
        assertFalse(callback.contains("result.values.all"))
    }

    @Test fun localMacProcessHasAnActualTimeout() {
        val java = File(System.getProperty("java.home"),
            if (System.getProperty("os.name").lowercase().contains("win")) "bin/java.exe" else "bin/java").absolutePath
        val start = System.nanoTime()
        // JVM prints its version promptly and exits; no root shell is involved.
        assertNotNull(BoundedCommand.read(listOf(java, "-version"), 3000))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5000)
        // Windows timeout reads stdin and can exit early; a Java source process is deterministic.
        val source = File.createTempFile("HyperPodsSlowCommand", ".java")
        try {
            source.writeText("class Slow { public static void main(String[] args) throws Exception { Thread.sleep(30000); } }")
            val before = System.nanoTime()
            assertNull(BoundedCommand.read(listOf(java, source.absolutePath), 100))
            assertTrue((System.nanoTime() - before) / 1_000_000 < 3000)
        } finally { source.delete() }
    }
}
