package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** IPC/UI boundary guards; volume lifecycle also has pure behavioural tests. */
class ToneVolumeIntegrationTest {
    private fun source(path: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/$path")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("Missing $path")
    }
    @Test fun appUsesTheEarbudToneChannelNotTheCaseChannel() {
        val app = source("java/me/hyperpods/bridge/ui/IosRow.kt")
        val lines = app.lines().filter { it.trimStart().startsWith("\"chime_volume\" ->") }
        assertEquals(2, lines.size)
        assertTrue(lines.any { it.contains("HpControlBus.setting(\"chime_volume\").intValue() ?: UNREAD_SLIDER") })
        assertTrue(lines.any { it.contains("\"chime_volume\" -> toneEdit?.let") })
        assertTrue(app.contains("HpControlBus.applyToneEdit(it.copy(target = value))"))
        assertFalse(app.contains("it.setToneVolume(value)"))
        assertFalse(lines.any { it.contains("InCaseToneVolume") })
    }
    @Test fun nativeToneVolumeDoesNotRequireAChargingCase() {
        val ui = source("java/me/hyperpods/bridge/xposed/NativeAudioEditors.kt")
        assertFalse(ui.contains("setCasePrefEnabled(screen, KEY_CHIME_VOLUME"))
        val start = ui.indexOf("fun showChimeVolumeDialog(")
        val end = ui.indexOf("fun showEqualizerDialog(", start)
        assertTrue(start >= 0 && end > start)
        val dialog = ui.substring(start, end)
        assertTrue(dialog.contains("ScopedToneEdit.from("))
        assertTrue(dialog.contains("host.settingValues()?.snapshot"))
        assertTrue(dialog.contains("device_info_unread"))
        assertTrue("an unread volume must not open an editor with a fabricated value",
            dialog.indexOf("device_info_unread") < dialog.indexOf("showSliderDialog("))
        assertTrue(dialog.contains("ScopedToneEditCodec.encode("))
        assertTrue(dialog.contains("opening.copy(target = v)"))
        assertFalse(dialog.contains("c.setInCaseToneVolume"))
    }
    @Test fun newIpcMethodsFollowAllExistingTransactions() {
        val aidl = source("aidl/me/hyperpods/bridge/IAirPodsControl.aidl")
        assertTrue(aidl.indexOf("int getToneVolume();") > aidl.indexOf("String getConnectedDeviceAddress();"))
        assertTrue(aidl.indexOf("int setToneVolume(int volume);") > aidl.indexOf("int getToneVolume();"))
    }
}
