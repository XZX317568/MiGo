package me.hyperpods.bridge

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class NativePopupOwnershipTest {
    private fun source(name: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/java/me/hyperpods/bridge/xposed/$name.kt")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("Module source not found")
    }

    @Test fun batteryInstallerNeverRegistersProductArtOnTheNativeSheet() {
        val installer = source("NativeFastConnectBatteryDisplay")
        assertFalse(installer.contains("NativeDeviceArt.install("))
        assertTrue(installer.contains("setConnectSuccessLayoutDetail"))
        val art = source("NativeDeviceArt")
        assertFalse(art.contains("loadDynamicPicture"))
        assertFalse(art.contains("updateSheet("))
        assertFalse(art.contains("sheetPlaceholder"))
    }

    @Test fun theNativeBatteryFunnelAndSnapshotRequestRemainWired() {
        val feed = source("FastConnectBatteryFeed")
        assertTrue(feed.contains("notifyAndSaveBattery"))
        assertTrue(feed.contains("deviceBatteryStateUpdateCallBackForAirPods"))
        assertTrue(source("NativeFastConnectRepair").contains("FastConnectBatteryFeed.requestSnapshot(helper)"))
    }
}
