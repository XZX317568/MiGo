package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * tone volume(0x1F)与 case volume(0x40)的全链路接线守卫(2026-10-12)。
 *
 * 纯逻辑行为在 [ToneVolumeWriterTest] 与 ToneVolumeIntegrationTest;这里只钉「两个 opcode 有没有
 * 在某一层又被搅在一起」以及 IPC 追加位置 —— 这类越界不会编译报错,只在真机上表现为设置互相污染。
 */
class ToneVolumeWiringGuardTest {

    private fun src(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val f = File(dir, "src/main/$rel")
            if (f.isFile) return f.readText()
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    private fun body(text: String, sig: String): String {
        val i = text.indexOf(sig)
        assertTrue("missing $sig", i >= 0)
        val j = Regex("""(?m)^ {4,8}(?:(?:private|internal|override) )?fun """)
            .find(text, i + sig.length)?.range?.first ?: text.length
        assertTrue("unterminated $sig", j > i)
        return text.substring(i, j)
    }

    @Test
    fun `tone ipc methods are appended after the diagnostic probe`() {
        val aidl = src("aidl/me/hyperpods/bridge/IAirPodsControl.aidl")
        val probe = aidl.indexOf("int runDiagnosticProbe(String name, int value);")
        val get = aidl.indexOf("int getToneVolume();")
        val set = aidl.indexOf("int setToneVolume(int volume);")
        assertTrue(probe >= 0 && get > probe)
        assertTrue(set > get)
        // 追加而非插队:旧方法一个都没被挪到新方法之后。
        assertTrue(get > aidl.indexOf("String getConnectedDeviceAddress();"))
    }

    @Test
    fun `backend exposes the tone channel and marks writes as heavyweight`() {
        assertTrue(src("java/me/hyperpods/bridge/backend/AirPodsBackend.kt").contains("fun toneVolume(): Int"))
        val impl = src("java/me/hyperpods/bridge/backend/ProtocolAirPodsBackend.kt")
        assertTrue(impl.contains("override fun toneVolume(): Int = session.toneVolume"))
        for (key in listOf("setToneVolume", "setInCaseToneVolume", "setInCaseToneEnabled")) {
            val b = body(impl, "override fun $key(")
            assertTrue("$key must not queue while handshaking", b.contains("queueWhileHandshaking = false"))
        }
    }

    @Test
    fun `service forwards the tone channel without touching the case one`() {
        val svc = src("java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        assertTrue(Regex("override fun getToneVolume\\(\\): Int = withBackend \\{ backend ->\\s+backend.toneVolume\\(\\)").containsMatchIn(svc))
        assertTrue(body(svc, "override fun setToneVolume(").contains("backend.setToneVolume("))
    }

    @Test
    fun `each session setter speaks exactly one opcode`() {
        val f = SessionSettingsControllerTest.Fixture()
        assertEquals(0, f.controller.setToneVolume(45))
        assertEquals(0, f.controller.setInCaseToneVolume(60))
        assertEquals(0, f.controller.setInCaseToneEnabled(false))
        assertEquals(listOf(0x1f to listOf(45), 0x40 to listOf(60), 0x31 to listOf(2)), f.wire.commands)
        assertEquals(3, f.prefs.commits)
    }

    @Test
    fun `case toggle never persists before the case gate passes`() {
        val f = SessionSettingsControllerTest.Fixture(); f.casePresent = false
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_CASE_NOT_CONNECTED, f.controller.setInCaseToneEnabled(false))
        assertTrue(f.state.inCaseToneEnabled); assertTrue(f.prefs.saved.isEmpty())
        assertTrue(f.wire.commands.isEmpty()); assertEquals(0, f.prefs.commits)
    }

    /**
     * 2026-10-20 审查 S2-9：盒音量(0x40)与盒开关(0x31)必须是**同一个门**。
     *
     * 旧实现里 setInCaseToneEnabled 先过 requireCaseConnected()，setInCaseToneVolume 只判
     * connected —— 于是盒不在身边时拖那个滑杆会返回 OK 并落盘，用户以为设置成功了，
     * 耳机侧根本没收到。同页两个盒控件判据不一致，本身就是"假成功"的温床。
     */
    @Test
    fun `the case volume slider is gated by the same case link as the case toggle`() {
        val f = SessionSettingsControllerTest.Fixture(); f.casePresent = false
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_CASE_NOT_CONNECTED, f.controller.setInCaseToneVolume(60))
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_CASE_NOT_CONNECTED, f.controller.setInCaseToneEnabled(false))
        assertTrue(f.prefs.saved.isEmpty()); assertTrue(f.wire.commands.isEmpty())
        f.casePresent = true
        assertEquals(0, f.controller.setInCaseToneVolume(60))
        assertEquals(0, f.controller.setInCaseToneEnabled(false))
        assertEquals(listOf(0x40, 0x31), f.wire.commands.map { it.first })
    }

    /**
     * 2026-10-20 审查 S2-14：身份密钥（IRK / ENC_KEY）不得以明文进日志。
     *
     * 同一条数据在 ProtocolSession.handleIncoming 已经脱敏（"RX proximity identity (redacted)"），
     * 但 AACPManager.parseProximityKeysResponse 又把它整段 hex 打了出去 —— release 不开 R8，
     * Log.d 在正式包里照常输出，导一次 logcat 就把它带走了。
     */
    @Test
    fun `the proximity identity key is never written to the log in clear text`() {
        val aacp = src("java/me/hyperpods/bridge/protocol/bluetooth/AACPManager.kt")
        val start = aacp.indexOf("fun parseProximityKeysResponse(")
        assertTrue("anchor moved", start >= 0)
        val body = aacp.substring(start, minOf(aacp.length, start + 2200))
        assertFalse(
            "IRK 不得以 hex 形式进日志（%02X / toHexString 都会泄漏密钥）",
            body.contains("joinToString(\" \") { \"%02X\".format(it) }") ||
                body.contains("key.toHexString()")
        )
        assertTrue("脱敏后仍要能看出是哪条日志", body.contains("redacted"))
    }

    @Test
    fun `handshake never pushes remembered volumes or case tone`() {
        val f = SessionSettingsControllerTest.Fixture(); f.state.automaticConnectionEnabled = false
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty())
        f.prefs.saved["tone_volume"] = 45; f.state.toneVolume = 45
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty())
        f.wire.commands.clear()
        f.prefs.saved["in_case_tone_volume"] = 60; f.state.inCaseToneVolume = 60
        f.prefs.saved["in_case_tone"] = false; f.state.inCaseToneEnabled = false
        f.controller.replaySavedSettings()
        assertTrue(f.wire.commands.isEmpty())
        assertEquals(0, f.prefs.commits)
    }
}
