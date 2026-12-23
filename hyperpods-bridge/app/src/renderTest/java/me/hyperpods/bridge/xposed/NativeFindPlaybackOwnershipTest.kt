package me.hyperpods.bridge.xposed

import android.app.Application
import java.lang.reflect.Proxy
import me.hyperpods.bridge.utils.AudioPlayer
import me.hyperpods.bridge.utils.FindToneSession
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real native cleanup and player identity, with a muted session and no physical audio. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeFindPlaybackOwnershipTest {
    @Before fun before() { AudioPlayer.stopAll() }
    @After fun after() { AudioPlayer.stopAll() }

    @Test fun anIdleNativePageCannotStopAnotherPagesFindSession() {
        val idle = actions()
        val current = session().begin()
        idle.stopNativeFind()
        assertTrue("cleanup of an idle settings page must preserve another owner's playback",
            AudioPlayer.isPlayingSession(current))
        assertTrue("the actual owner's token must still stop the session", AudioPlayer.stopSession(current))
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun aStaleNativeOwnerCannotEndTheNewOwnersSession() {
        val old = actions()
        val stale = session().begin()
        own(old, stale)
        val currentOwner = actions()
        val current = session().begin()
        own(currentOwner, current)
        old.stopNativeFind()
        assertTrue(AudioPlayer.isPlayingSession(current))
        currentOwner.stopNativeFind()
        assertFalse("the current native owner must still stop its playback", AudioPlayer.isPlaying)
    }

    @Test fun repeatedCleanupCannotEndPlaybackStartedAfterThePageStopped() {
        val page = actions()
        val first = session().begin()
        own(page, first)
        page.stopNativeFind()
        assertFalse(AudioPlayer.isPlayingSession(first))
        val next = session().begin()
        page.stopNativeFind()
        assertTrue("a second cleanup has no authority over later playback", AudioPlayer.isPlayingSession(next))
    }

    private fun own(page: NativeDeviceActions, token: Long) {
        NativeDeviceActions::class.java.getDeclaredField("findPlaybackToken")
            .apply { isAccessible = true }.set(page, token)
    }

    private fun actions(): NativeDeviceActions {
        val host = Proxy.newProxyInstance(NativeEditorHost::class.java.classLoader,
            arrayOf(NativeEditorHost::class.java)) { _, method, _ ->
            error("cleanup must not invoke host method: "+method.name)
        } as NativeEditorHost
        return NativeDeviceActions(host) { _, _ -> error("cleanup must not schedule work") }
    }

    private fun session(): FindToneSession = AudioPlayer::class.java.getDeclaredField("session")
        .apply { isAccessible = true }.get(null) as FindToneSession
}
