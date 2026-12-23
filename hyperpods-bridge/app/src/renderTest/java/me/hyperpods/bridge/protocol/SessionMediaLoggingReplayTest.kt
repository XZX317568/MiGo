package me.hyperpods.bridge.protocol

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.IOException

/** Exercise the original diagnostic and cleanup contract, not a source/log-string search. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class SessionMediaLoggingReplayTest {
    @Test fun failedYieldReleaseIsObservableAndDoesNotBlockTheRemainingCleanup() {
        ShadowLog.clear()
        val f = SessionMediaCoordinatorTest.Fixture()
        f.writeError = IOException("recorded wire failure")
        f.coordinator.onOwnershipChangeReceived(false)
        val logs = ShadowLog.getLogsForTag("HyperPods/Protocol")
        assertTrue(logs.any { it.msg.contains("yield release (OWNS=0/mediaInfo) failed") &&
            it.msg.contains("IOException recorded wire failure") })
        assertEquals("音频在另一设备", f.state.statusMessage)
        assertTrue(f.state.peerHoldsAudio); assertEquals(1, f.yielded)
        assertTrue(f.events.contains("route:hfp")); assertTrue(f.notifications > 0)
    }
}
