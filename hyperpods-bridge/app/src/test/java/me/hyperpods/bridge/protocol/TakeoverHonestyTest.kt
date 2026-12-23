package me.hyperpods.bridge.protocol

import org.junit.Assert.assertTrue
import org.junit.Test

/** An old ownership flag can restore profiles, but cannot declare the audio route ready. */
class TakeoverHonestyTest {

    /** CONNECT_AUDIO_ONLY 的文档承诺是"只需恢复 A2DP/HFP 连接"—— 实现必须真的去连。 */
    @Test
    fun theAlreadyOwnedBranchActuallyRestoresAudio() {
        val f = SessionMediaCoordinatorTest.Fixture(); f.owns = true
        org.junit.Assert.assertEquals(0, f.coordinator.takeOverAudio())
        assertTrue(f.events.contains("route:connect")); assertTrue(f.events.contains("route:hfp"))
        org.junit.Assert.assertEquals("正在切回手机…", f.state.statusMessage)
        assertTrue(f.commands.isEmpty())
        f.activeRoute = true
        f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
        f.run("takeover")
        org.junit.Assert.assertEquals("已切回手机", f.state.statusMessage)
        org.junit.Assert.assertEquals("confirmed", f.state.peerAudio.phase)
        assertTrue(f.commands.isEmpty())
    }
}
