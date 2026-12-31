package me.hyperpods.bridge.xposed

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.google.common.collect.ImmutableList
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder

/** The production permission, route, reflection and readback path; no physical audio is used. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class HubSpatialEngineReplayTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val audio: AudioManager get() = app.getSystemService(AudioManager::class.java)
    private val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

    private fun route() {
        shadowOf(app).grantPermissions("android.permission.MODIFY_DEFAULT_AUDIO_EFFECTS")
        shadowOf(audio).setAudioDevicesForAttributes(media, ImmutableList.of(
            AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()))
    }

    open class Renderer {
        var spatialEnabled = true
        var tracking = 0
        var available = true
        var failure: RuntimeException? = null
        val writes = mutableListOf<String>()
        fun isEnabled() = spatialEnabled
        fun getHeadTrackingMode(): Int { failure?.let { throw it }; return tracking }
        fun isAvailableForDevice(device: Any) = available
        fun isAvailableForDevice(device: String) = false
        fun getSupportedHeadTrackingModes() = listOf(1)
        fun hasHeadTracker(device: Any) = true
        fun setEnabled(value: Boolean) { writes += "enabled:$value" }
        fun setDesiredHeadTrackingMode(value: Int) { writes += "tracking:$value" }
    }
    class MissingRenderer { fun isEnabled() = true }
    class BadReadbackRenderer { fun isEnabled(): String = "not a Boolean" }
    class AmbiguousRenderer : Renderer() { fun hasHeadTracker(device: android.os.Parcelable) = true }

    @Test fun supportedRouteUsesRealReadbackRatherThanAcceptedSetter() {
        route(); val renderer = Renderer(); val engine = AndroidHubSpatialEngine(app, "") { renderer }
        assertEquals(HubSpatialState(HubSpatialMode.IMMERSIVE, true, true), engine.read())
        engine.write(HubSpatialMode.TRACKED)
        assertEquals(listOf("tracking:1", "enabled:true"), renderer.writes)
        assertEquals(HubSpatialMode.IMMERSIVE, engine.read().mode)
        renderer.tracking = 1; assertEquals(HubSpatialMode.TRACKED, engine.read().mode)
        renderer.spatialEnabled = false; assertEquals(HubSpatialMode.OFF, engine.read().mode)
    }

    @Test fun missingAmbiguousWrongTypeAndThrowingRomMethodsDisableControl() {
        route()
        for (renderer in listOf(MissingRenderer(), AmbiguousRenderer(), BadReadbackRenderer(),
            Renderer().apply { failure = IllegalArgumentException("Injected ROM read error") })) {
            val engine = AndroidHubSpatialEngine(app, "") { renderer }
            val state = engine.read()
            assertNull("$renderer must not invent a successful mode", state.mode)
            assertFalse(state.writable); assertFalse(state.trackingSupported); assertNotNull(state.reason)
            assertTrue(runCatching { engine.write(HubSpatialMode.IMMERSIVE) }.isFailure)
        }
    }

    @Test fun missingPermissionAndWrongRouteNeverReachTheRenderer() {
        var calls = 0; val renderer = Renderer(); val engine = AndroidHubSpatialEngine(app, "") { calls++; renderer }
        shadowOf(app).denyPermissions("android.permission.MODIFY_DEFAULT_AUDIO_EFFECTS")
        assertFalse(engine.read().writable); assertEquals(0, calls)
        route()
        val wrongRoute = AndroidHubSpatialEngine(app, "another-device") { calls++; renderer }
        assertFalse(wrongRoute.read().writable); assertEquals(0, calls)
        assertTrue(runCatching { wrongRoute.write(HubSpatialMode.TRACKED) }.isFailure)
        assertTrue(renderer.writes.isEmpty())
    }

    @Test fun unavailableDeviceCannotBorrowTheGloballyEnabledMode() {
        route(); val renderer = Renderer().apply { available = false }
        val engine = AndroidHubSpatialEngine(app, "") { renderer }
        val state = engine.read()
        assertNull(state.mode); assertFalse(state.writable); assertFalse(state.trackingSupported)
        assertTrue(runCatching { engine.write(HubSpatialMode.IMMERSIVE) }.isFailure)
        assertTrue(renderer.writes.isEmpty())
    }

    @Test @Config(sdk = [29]) fun unsupportedRomNeverReachesTheRenderer() {
        var calls = 0
        val engine = AndroidHubSpatialEngine(app, "") { calls++; Renderer() }
        assertNull(engine.read().mode); assertFalse(engine.read().writable); assertEquals(0, calls)
        assertTrue(runCatching { engine.write(HubSpatialMode.IMMERSIVE) }.exceptionOrNull() is UnsupportedOperationException)
    }
}
