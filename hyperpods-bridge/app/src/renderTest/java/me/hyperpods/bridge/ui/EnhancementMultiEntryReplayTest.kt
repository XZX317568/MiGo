package me.hyperpods.bridge.ui

import android.app.Application
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.service.SystemEnhancementPreferences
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
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

/** Two live App routes can act before either receives another service/UI refresh. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class EnhancementMultiEntryReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val activities = mutableListOf<ActivityController<SystemEnhancementsRenderTest.CatalogActivity>>()

    @Before fun setup() {
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ANDROID_ID, "aabbccddeeff0011")
        SystemEnhancementPreferences.setPaused(app, false)
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
    }

    @After fun cleanup() {
        activities.asReversed().forEach { it.close() }
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        SystemEnhancementPreferences.setPaused(app, false)
    }

    @Test fun twoVisiblePauseActionsDoNotResumeTheFirstPagesPause() =
        replayRuntimeAction(initiallyPaused = false)

    @Test fun twoVisibleResumeActionsDoNotPauseTheFirstPagesResume() =
        replayRuntimeAction(initiallyPaused = true)

    private fun replayRuntimeAction(initiallyPaused: Boolean) {
        assertTrue(SystemEnhancementPreferences.setPaused(app, initiallyPaused))
        val first = open("system_enhancements")
        val second = open("system_enhancements")
        val firstAction = first.findViewWithTag<Button>("enhancement-pause-action")
        val secondAction = second.findViewWithTag<Button>("enhancement-pause-action")
        val actionText = app.getString(if (initiallyPaused) R.string.enhancement_resume_action
            else R.string.enhancement_pause_action)
        assertEquals(actionText, firstAction.text)
        assertEquals(actionText, secondAction.text)
        assertTrue(firstAction.isShown)
        assertTrue(secondAction.isShown)

        assertTrue(firstAction.performClick())
        assertEquals(!initiallyPaused, SystemEnhancementPreferences.paused(app))
        val firstGeneration = SystemEnhancementPreferences.generation(app)
        assertEquals("The other route still presents the same user intent", actionText, secondAction.text)
        assertTrue(secondAction.performClick())
        assertEquals("The second explicit $actionText must not invert the saved result",
            !initiallyPaused, SystemEnhancementPreferences.paused(app))
        assertEquals("A repeated identical action must not create another state edge",
            firstGeneration, SystemEnhancementPreferences.generation(app))
        assertEquals(app.getString(if (initiallyPaused) R.string.enhancement_pause_action
            else R.string.enhancement_resume_action), secondAction.text)

        // After the page presents the opposite action, that new explicit choice remains usable.
        assertTrue(secondAction.performClick())
        assertEquals(initiallyPaused, SystemEnhancementPreferences.paused(app))
        assertEquals(firstGeneration + 1L, SystemEnhancementPreferences.generation(app))
    }

    private fun open(route: String): SystemEnhancementsView {
        val controller = Robolectric.buildActivity(SystemEnhancementsRenderTest.CatalogActivity::class.java).setup()
        activities += controller
        val activity = controller.get()
        activity.openPage(route)
        shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS)
        return activity.findViewById(R.id.systemEnhancementsView)
    }
}
