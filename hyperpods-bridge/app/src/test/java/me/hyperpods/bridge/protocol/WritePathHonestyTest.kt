package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 20261021-writehonest1：写入路径的"失败无文案"与"未知值被折叠"。 */
class WritePathHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val src: String
        get() = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)

    /** 音量写失败要改文案：注入页读的是实时 statusMessage。 */
    @Test
    fun aFailedVolumeWriteSaysSo() {
        val f = SessionSettingsControllerTest.Fixture()
        assertEquals(0, f.controller.setToneVolume(35))
        val success = f.statusMessage
        f.wire.accepted = false
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_PROTOCOL, f.controller.setToneVolume(60))
        assertTrue(f.statusMessage.isNotBlank()); assertFalse(f.statusMessage == success)
        val toneFailure = f.statusMessage
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_PROTOCOL, f.controller.setInCaseToneVolume(80))
        assertTrue(f.statusMessage.isNotBlank()); assertFalse(f.statusMessage == success)
        assertFalse(f.statusMessage == toneFailure)
        org.junit.Assert.assertEquals(35, f.state.toneVolume)
    }

    /** 手机保存过的麦克风值也不能在重连时覆盖另一台主机的选择。 */
    @Test
    fun theMicModeIsNeverReplayedFromThisPhone() {
        val f = SessionSettingsControllerTest.Fixture(); f.state.automaticConnectionEnabled = false
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty())
        f.prefs.saved["mic_mode"] = 2; f.state.micMode = 2
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty())
        org.junit.Assert.assertEquals(0, f.prefs.commits)
    }

    @Test fun anUnrecordedMicrophoneModeIsNotPresentedAsAutomatic() {
        val f = SessionSettingsControllerTest.Fixture(); f.prefs.saved["mic_mode"] = 2
        assertFalse(f.controller.isSettingReported("mic_mode"))
        f.report(0x01, 0)
        assertTrue(f.controller.isSettingReported("mic_mode"))
        assertTrue(src.contains("val micModeKnown: Boolean get() = settingsController.isSettingReported(\"mic_mode\")"))
        val backend = File(module(), "src/main/java/me/hyperpods/bridge/backend/ProtocolAirPodsBackend.kt").readText()
        assertTrue(backend.contains("override fun micMode(): Int = if (session.micModeKnown) session.micMode else -1"))
        val replay = File(module().parentFile, "tools/state-regression/SettingsReportRegression.java").readText()
        assertTrue(replay.contains("mic_unrecorded_readback_and_offline_rejection"))
    }

    /** 越界参数拒绝，不静默修正。 */
    @Test
    fun outOfRangeParametersAreRejectedNotCoerced() {
        val f = SessionSettingsControllerTest.Fixture()
        for (mode in listOf(-1, 3, 5)) {
            org.junit.Assert.assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG, f.controller.setMicMode(mode))
        }
        for (bands in listOf(listOf(-1, 50, 50), listOf(50, 150, 50), listOf(50, 50, 101))) {
            org.junit.Assert.assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG,
                f.controller.setCustomEq(bands[0], bands[1], bands[2]))
        }
        assertTrue(f.wire.commands.isEmpty()); assertTrue(f.wire.eq.isEmpty())
        assertTrue(f.prefs.saved.isEmpty()); org.junit.Assert.assertEquals(0, f.state.micMode)
        org.junit.Assert.assertEquals(50, f.state.customEqLow)
    }

    /** 长按动作回读只认合法编码。 */
    @Test
    fun anUnknownHoldActionIsNotFoldedIntoListeningMode() {
        val f = SessionSettingsControllerTest.Fixture()
        f.state.pressHoldLeft = 1; f.state.pressHoldRight = 1
        for (bytes in listOf(intArrayOf(0x7f, 0x05), intArrayOf(0x05, 0x7f), intArrayOf(0x05))) {
            f.report(0x16, *bytes)
            assertEquals(1, f.state.pressHoldLeft); assertEquals(1, f.state.pressHoldRight)
        }
        assertTrue(f.prefs.saved.isEmpty()); assertTrue(f.wire.commands.isEmpty())
        assertEquals(0, f.notifications)
        f.report(0x16, 0x01, 0x05)
        assertEquals(0, f.state.pressHoldLeft); assertEquals(1, f.state.pressHoldRight)
        assertEquals(1, f.prefs.commits)
    }
}
