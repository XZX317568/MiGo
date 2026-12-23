package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.UiSessionRegistry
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

/** Exercises the real Home -> More -> Experiments row and MainActivity action routing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w320dp-h640dp-notnight-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class TransparencyTuningNavigationIntegrationTest {
    private val owner = Any()
    private val control = UiStatePolishRenderTest.PolishControl()
    private var controller: ActivityController<UiStatePolishRenderTest.PolishActivity>? = null
    private var endpointOpens = 0

    @Before fun setup() {
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
        TransparencyTuningEndpoint.attach(owner) {
            endpointOpens++
            error("MainActivity navigation must not open the ATT endpoint")
        }
    }

    @After fun cleanup() {
        controller?.close()
        TransparencyTuningEndpoint.detach(owner)
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        UiStatePolishRenderTest.PolishActivity.pending = null
    }

    @Test fun a3049OpensTheRealActivityThroughTheExperimentsRow() {
        launch("A3049")
        openExperimentsFromHome()
        val action = transparencyRow()
        assertTrue(action.isShown)
        assertTrue(action.isEnabled)
        assertNull(shadowOf(activity()).nextStartedActivity)

        action.performClick()

        assertTransparencyActivityStarted()
        assertEquals(0, endpointOpens)
        assertEquals(0, control.connectRequests)
    }

    @Test fun recognizedA3049KeepsItsEntryWhenDisconnectedWithoutReconnecting() {
        launch("A3049")
        assertEquals("A3049", HpControlBus.visibleModelNumber())
        control.connected = false
        control.number = ""
        control.publishState()
        settle()
        assertFalse(HpControlBus.isConnected)
        assertEquals("A3049", HpControlBus.visibleModelNumber())

        openExperimentsFromHome()
        val action = transparencyRow()
        assertTrue("Known disconnected model must keep its experiment entry", action.isShown)
        assertTrue("Opening a local page must remain possible while disconnected", action.isEnabled)
        action.performClick()

        assertTransparencyActivityStarted()
        assertEquals(0, endpointOpens)
        assertEquals(0, control.connectRequests)
    }

    @Test fun otherKnownPro2ModelDoesNotExposeOrRouteToTheExperiment() {
        launch("A2931")
        assertHiddenAndRouteRejected()
    }

    @Test fun unidentifiedDeviceDoesNotExposeOrRouteToTheExperiment() {
        launch("", connected = false)
        assertHiddenAndRouteRejected()
    }

    @Test fun changedTargetCannotReuseThePreviousA3049Entry() {
        launch("A3049")
        openExperimentsFromHome()
        val oldRow = transparencyRow()
        assertTrue(oldRow.isShown)

        control.address = "00:00:00:00:00:02"
        control.number = "A3063"
        control.physicalSession++
        control.publishState()
        settle()

        assertFalse(oldRow.isShown)
        activity().runRowAction("transparency_tuning", oldRow)
        assertNull(shadowOf(activity()).nextStartedActivity)
        assertEquals(0, endpointOpens)
    }

    private fun launch(model: String, connected: Boolean = true) {
        control.number = model
        control.connected = connected
        UiStatePolishRenderTest.PolishActivity.pending = control
        val app = RuntimeEnvironment.getApplication()
        controller = Robolectric.buildActivity(UiStatePolishRenderTest.PolishActivity::class.java,
            Intent(app, UiStatePolishRenderTest.PolishActivity::class.java)).setup()
        settle()
    }

    private fun openExperimentsFromHome() {
        rows().single { it.titleText() == activity().getString(R.string.help_settings_title) }.performClick()
        settle()
        rows().single { it.titleText() == activity().getString(R.string.product_experiments_title) }
            .performClick()
        settle()
        assertEquals(activity().getString(R.string.product_experiments_title),
            activity().findViewById<TextView>(R.id.tvNavTitle).text.toString())
    }

    private fun assertHiddenAndRouteRejected() {
        openExperimentsFromHome()
        val action = transparencyRow()
        assertFalse(action.isShown)
        // Check the action boundary as well as row visibility (e.g. a stale callback).
        activity().runRowAction("transparency_tuning", action)
        assertNull(shadowOf(activity()).nextStartedActivity)
        assertEquals(0, endpointOpens)
    }

    private fun assertTransparencyActivityStarted() {
        val intent = requireNotNull(shadowOf(activity()).nextStartedActivity)
        assertEquals(TransparencyTuningActivity::class.java.name, intent.component?.className)
        assertNull(shadowOf(activity()).nextStartedActivity)
    }

    private fun activity() = requireNotNull(controller).get()
    private fun transparencyRow() = rows().single { it.rowFeatureName() == "transparency_tuning" }
    private fun rows() = descendants(activity().findViewById(R.id.pageContainer)).filterIsInstance<IosRow>()
    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
    }
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
}
