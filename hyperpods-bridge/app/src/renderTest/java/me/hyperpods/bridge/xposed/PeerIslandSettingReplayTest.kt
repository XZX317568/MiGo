package me.hyperpods.bridge.xposed

import android.app.Application
import android.content.Context
import android.os.Looper
import java.util.concurrent.Executor
import me.hyperpods.bridge.service.PeerIslandPreferences
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PeerIslandSettingReplayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val work = ArrayDeque<Runnable>()
    private val values = mutableListOf<Boolean?>()
    private lateinit var setting: PeerIslandSetting
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun drain() { while (work.isNotEmpty()) { work.removeFirst().run(); idle() } }

    @Before fun setup() {
        PeerIslandSettingFixture.install(app)
        PeerIslandSetting.executorForTest = Executor { work.addLast(it) }
        setting = PeerIslandSetting(app) { values += it }
    }

    @After fun cleanup() {
        setting.close(); drain()
        PeerIslandSetting.executorForTest = null
    }

    @Test fun readsAreDeferredAndChangedPreferenceImmediatelyInvalidatesQueuedResult() {
        setting.refresh()
        assertTrue(values.isEmpty())
        drain()
        assertEquals(listOf(true), values)
        setting.refresh() // A provider read already queued when the user closes the island.
        PeerIslandPreferences.setEnabled(app, false); idle()
        assertNull("observer invalidates before worker is allowed to run", values.last())
        val count = values.size
        work.removeFirst().run(); idle()
        assertEquals("superseded read cannot publish", count, values.size)
        drain()
        assertEquals(false, values.last())
        PeerIslandPreferences.setEnabled(app, true); idle(); drain()
        assertEquals(true, values.last())
    }

    @Test fun closingDropsPendingReadAndUnregistersObserver() {
        setting.refresh(); drain()
        setting.refresh()
        setting.close()
        val count = values.size
        drain()
        PeerIslandPreferences.setEnabled(app, false); idle()
        assertEquals(count, values.size)
        assertTrue(work.isEmpty())
    }
}
