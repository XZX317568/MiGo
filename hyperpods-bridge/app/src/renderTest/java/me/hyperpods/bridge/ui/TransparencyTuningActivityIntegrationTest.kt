package me.hyperpods.bridge.ui

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.transparency.TestAuthority
import me.hyperpods.bridge.protocol.transparency.TestChannel
import me.hyperpods.bridge.protocol.transparency.TransparencySettingsTest
import me.hyperpods.bridge.protocol.transparency.TransparencyTuningController
import me.hyperpods.bridge.protocol.transparency.TransparencyTuningEndpoint
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real Activity + controller + ATT client; only the packet transport is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class TransparencyTuningActivityIntegrationTest {
    private val owner = Any()
    private val authority = TestAuthority()
    private val opened = mutableListOf<TransparencyTuningController>()
    private val channels = LinkedBlockingQueue<TestChannel>()
    private val sends = LinkedBlockingQueue<TestChannel>()
    private val observed = LinkedBlockingQueue<Unit>()
    private var activityController: ActivityController<TransparencyTuningActivity>? = null

    @Before fun setup() {
        // Establish a known empty endpoint without depending on another test's owner identity.
        attachEndpoint()
        TransparencyTuningEndpoint.detach(owner)
    }

    @After fun cleanup() {
        activityController?.close()
        opened.forEach { it.close() }
        channels.forEach { it.close() }
        TransparencyTuningEndpoint.detach(owner)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun entryStartsOffWithoutOpeningAnAttChannel() {
        attachEndpoint()
        launch()
        assertStatus(R.string.transparency_off)
        assertEquals(1, opened.size)
        assertTrue(channels.isEmpty())
        assertTrue(button(R.string.transparency_read).isEnabled)
        assertTrue(views().filterIsInstance<SeekBar>().isEmpty())
    }

    @Test fun explicitReadShowsControlsOnlyAfterACompleteResponseAndNeverWrites() {
        attachEndpoint()
        launch()
        button(R.string.transparency_read).performClick()
        val channel = awaitRead()
        assertStatus(R.string.transparency_reading)
        assertFalse(button(R.string.transparency_refresh).isEnabled)
        assertTrue(views().filterIsInstance<SeekBar>().isEmpty())

        respond(channel)
        awaitStatus(R.string.transparency_ready)
        assertTrue(views().filterIsInstance<SeekBar>().any { it.isEnabled })
        assertEquals(1, channel.packets.size)
        assertArrayEquals(byteArrayOf(0x0A, 0x18, 0), channel.packets.single())
    }

    @Test fun onStopClosesAPendingReadAndRetiresItsControllerSynchronously() {
        attachEndpoint()
        launch()
        button(R.string.transparency_read).performClick()
        val channel = awaitRead()
        val old = opened.single()

        requireNotNull(activityController).pause().stop()

        assertTrue("Leaving the page must interrupt the pending receive", channel.closed)
        assertFalse("A retired Activity controller must reject later reads", old.read())
        assertEquals(1, channel.packets.size)
    }

    @Test fun foregroundReturnStartsOffAndIgnoresTheOldPendingResponse() {
        attachEndpoint()
        launch()
        button(R.string.transparency_read).performClick()
        val oldChannel = awaitRead()
        val old = opened.single()
        requireNotNull(activityController).pause().stop()
        respond(oldChannel)

        requireNotNull(activityController).start().resume().visible()
        shadowOf(Looper.getMainLooper()).idle()

        assertStatus(R.string.transparency_off)
        assertEquals(2, opened.size)
        assertNotSame(old, opened.last())
        assertTrue(oldChannel.closed)
        assertEquals("Returning to the page must not reconnect ATT", 1, channels.size)
        assertTrue(views().filterIsInstance<SeekBar>().isEmpty())

        button(R.string.transparency_read).performClick()
        val nextChannel = awaitRead()
        assertNotSame(oldChannel, nextChannel)
        respond(nextChannel)
        awaitStatus(R.string.transparency_ready)
    }

    @Test fun unavailableEndpointCanBeRetriedAfterTheProtocolOwnerAppears() {
        launch()
        assertStatus(R.string.transparency_unavailable)
        assertTrue(button(R.string.transparency_retry).isEnabled)
        button(R.string.transparency_retry).performClick()
        assertStatus(R.string.transparency_unavailable)
        assertTrue(channels.isEmpty())

        attachEndpoint()
        button(R.string.transparency_retry).performClick()
        val channel = awaitRead()
        respond(channel)
        awaitStatus(R.string.transparency_ready)
        assertEquals(1, opened.size)
    }

    @Test fun unavailableSessionDoesNotOpenTransportAndExplicitRetryUsesCurrentAuthority() {
        val key = authority.key
        authority.key = null
        attachEndpoint()
        launch()
        button(R.string.transparency_read).performClick()
        awaitStatus(R.string.transparency_unavailable)
        assertTrue(channels.isEmpty())

        authority.key = key
        button(R.string.transparency_retry).performClick()
        val channel = awaitRead()
        respond(channel)
        awaitStatus(R.string.transparency_ready)
        assertEquals(1, opened.size)
    }

    private fun attachEndpoint() {
        TransparencyTuningEndpoint.attach(owner) {
            TransparencyTuningController(authority, {
                TestChannel().also { channel ->
                    channel.onSend = { sends.offer(channel) }
                    channels.offer(channel)
                }
            }, dispatch = { action -> action(); observed.offer(Unit) }).also(opened::add)
        }
    }

    private fun launch() {
        val app = RuntimeEnvironment.getApplication()
        val next = Robolectric.buildActivity(TransparencyTuningActivity::class.java,
            Intent(app, TransparencyTuningActivity::class.java))
        // Config.NONE has no manifest theme; apply the actual app theme before onCreate.
        next.get().setTheme(R.style.Theme_HyperPodsBridge)
        activityController = next
        next.setup()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitRead(): TestChannel {
        val channel = sends.poll(2, TimeUnit.SECONDS)
        assertNotNull("Explicit action did not issue an ATT read", channel)
        shadowOf(Looper.getMainLooper()).idle()
        return requireNotNull(channel)
    }

    private fun respond(channel: TestChannel) {
        channel.incoming.offer(byteArrayOf(0x0B) + TransparencySettingsTest.fixture())
    }

    private fun awaitStatus(expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (statusText() == activity().getString(expected)) return
            observed.poll(50, TimeUnit.MILLISECONDS)
        }
        assertStatus(expected)
    }

    private fun activity() = requireNotNull(activityController).get()
    private fun assertStatus(expected: Int) = assertEquals(activity().getString(expected), statusText())
    private fun statusText() = views().filterIsInstance<TextView>()
        .single { it.tag == "transparency-status" }.text.toString()
    private fun button(label: Int) = views().filterIsInstance<Button>()
        .single { it.text.toString() == activity().getString(label) }
    private fun views() = descendants(activity().findViewById(android.R.id.content))
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
    }
}
