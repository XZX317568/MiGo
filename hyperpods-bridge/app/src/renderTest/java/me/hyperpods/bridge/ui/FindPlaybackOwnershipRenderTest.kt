package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.utils.AudioPlayer
import me.hyperpods.bridge.utils.FindToneSession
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

/** Real Activity cleanup and player ownership. Seed a pending session without creating audio. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class FindPlaybackOwnershipRenderTest {
    private val controllers = mutableListOf<ActivityController<UiStatePolishRenderTest.PolishActivity>>()
    private val device = UiStatePolishRenderTest.PolishControl()
    private lateinit var originalClock: () -> Long

    @Before fun setUp() {
        originalClock = HpControlBus.monotonicMs
        HpControlBus.monotonicMs = { SystemClock.elapsedRealtime() }
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        AudioPlayer.stopAll()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun tearDown() {
        controllers.asReversed().forEach { it.close() }
        AudioPlayer.stopAll()
        HpControlBus.attach(null)
        HpControlBus.monotonicMs = originalClock
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        UiStatePolishRenderTest.PolishActivity.pending = null
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test fun peerCallStopsOwnedPlaybackAndReleasesOnlyItsRoute() {
        val owner = launch().get()
        val token = seedPlayback(owner)
        device.grantFindRoute = true
        val route = requireNotNull(me.hyperpods.bridge.backend.FindRouteHandle.acquire(
            device, device.address, device.physicalSession))
        field("findRouteLease").set(owner, route)
        val watch = field("findRouteWatch").get(owner) as Runnable
        device.settingOverrides = mapOf("peer_occupancy" to "remote_media")
        watch.run()
        assertTrue(AudioPlayer.isPlayingSession(token))
        device.settingOverrides = mapOf("peer_occupancy" to "remote_call")
        watch.run()
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertNull(field("findRouteLease").get(owner))
        assertEquals(listOf("ACQUIRE", "RELEASE"), device.routeActions.map { it.name })
    }

    @Test fun aStoppedOldActivityCannotEndTheNewOwnersSession() {
        val old = launch()
        seedPlayback(old.get())
        val next = launch()
        val fresh = seedPlayback(next.get())
        old.pause().stop()
        assertTrue("旧页面后台清理不能停掉另一实例的新查找", AudioPlayer.isPlayingSession(fresh))
        assertEquals(0, field("findPlayingChannel").getInt(old.get()))
    }

    @Test fun aDestroyedOldActivityCannotEndPlaybackStartedAfterItStopped() {
        val old = launch()
        old.pause().stop()
        val next = launch()
        val fresh = seedPlayback(next.get())
        old.destroy()
        controllers.remove(old)
        assertTrue("onDestroy 同样不能全局停音", AudioPlayer.isPlayingSession(fresh))
    }

    @Test fun aStaleRouteWatchClearsOnlyItsOldPresentation() {
        val old = launch().get()
        val stale = seedPlayback(old)
        val next = launch().get()
        val fresh = seedPlayback(next)
        assertFalse(AudioPlayer.isPlayingSession(stale))
        (field("findRouteWatch").get(old) as Runnable).run()
        assertEquals(0, field("findPlayingChannel").getInt(old))
        assertNull(field("findPlaybackToken").get(old))
        assertTrue(AudioPlayer.isPlayingSession(fresh))
    }

    @Test fun anIdleActivityCannotStopAnotherSessionByNavigating() {
        val owner = launch().get()
        val fresh = seedPlayback(owner)
        val idle = launch().get()
        idle.openPage("more"); settle()
        assertTrue("从未播放的实例切页也不能全局停音", AudioPlayer.isPlayingSession(fresh))
    }

    @Test fun theCurrentOwnerStillStopsItsPlaybackWhenBackgrounded() {
        val owner = launch()
        val current = seedPlayback(owner.get())
        owner.pause().stop()
        assertFalse(AudioPlayer.isPlayingSession(current))
        assertFalse(AudioPlayer.isPlaying)
        assertNull(field("findPlaybackToken").get(owner.get()))
    }

    @Test fun selectingAStalePlayingRowOpensANewConfirmationWithoutStoppingTheNewOwner() {
        val old = launch().get()
        old.openPage("find"); settle()
        seedPlayback(old)
        val next = launch().get()
        val fresh = seedPlayback(next)
        old.findViewById<View>(R.id.rowFindLeft).performClick()
        val confirmation = field("confirmFindDialog").get(old) as android.app.Dialog
        assertTrue("旧正在播放行不能误当成新会话的停止按钮", confirmation.isShowing)
        assertTrue("尚未确认新播放时不能停掉当前所有者", AudioPlayer.isPlayingSession(fresh))
    }

    @Test fun aStaleTimeoutCleanupCannotStopTheNewOwner() {
        val old = launch().get()
        seedPlayback(old)
        val fresh = seedPlayback(launch().get())
        MainActivity::class.java.getDeclaredMethod("stopFindPlayback", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(old, true)
        assertTrue(AudioPlayer.isPlayingSession(fresh))
    }

    @Test fun tokenScopedStopRejectsIdleAndOldTokensButStopsTheCurrentOneOnce() {
        assertFalse(AudioPlayer.stopSession(0L))
        val old = session().begin()
        val fresh = session().begin()
        assertFalse(AudioPlayer.stopSession(old))
        assertTrue(AudioPlayer.isPlayingSession(fresh))
        assertTrue(AudioPlayer.stopSession(fresh))
        assertFalse(AudioPlayer.stopSession(fresh))
        assertFalse(AudioPlayer.isPlaying)
    }

    @Test fun theExistingGlobalStopStillEndsAnOwnedSession() {
        val token = session().begin()
        assertTrue(AudioPlayer.isPlayingSession(token))
        AudioPlayer.stopAll()
        assertFalse(AudioPlayer.isPlayingSession(token))
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
    fun mutedRoutePreparationDoesNotClaimThatTheFindSoundIsPlaying() {
        val owner = launch().get()
        owner.openPage("find"); settle()
        val token = seedPlayback(owner)
        refreshRows(owner)
        assertEquals("seeded playback represents the real muted admission state",
            FindToneSession.Phase.PENDING, session().phase)
        val left = owner.findViewById<View>(R.id.rowFindLeft)
        val right = owner.findViewById<View>(R.id.rowFindRight)
        assertFalse("routing can still time out; admission alone is not audible playback",
            texts(left).contains(owner.getString(R.string.row_find_pods_playing)))
        val preparingId = owner.resources.getIdentifier("row_find_pods_preparing", "string", owner.packageName)
        assertNotEquals(0, preparingId)
        val preparing = owner.getString(preparingId)
        assertTrue(texts(left).contains(preparing))
        assertTrue(texts(right).contains(owner.getString(R.string.row_find_right_sub)))
        captureFindState(owner, "find-preparing")

        assertTrue(session().markPlaying(token))
        (field("findRouteWatch").get(owner) as Runnable).run()
        assertTrue("the existing route watcher publishes the confirmed transition",
            texts(left).contains(owner.getString(R.string.row_find_pods_playing)))
        assertFalse(texts(left).contains(preparing))
        captureFindState(owner, "find-playing")

        assertTrue("the active row is the visible stop action", left.performClick())
        assertFalse(AudioPlayer.isPlayingSession(token))
        assertNull(field("confirmFindDialog").get(owner))
        assertTrue(texts(left).contains(owner.getString(R.string.row_find_left_sub)))
        assertFalse(texts(left).contains(owner.getString(R.string.row_find_pods_playing)))
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    fun narrowLargeEnglishFindRowsExplainAndPerformCancelAndStop() {
        RuntimeEnvironment.setFontScale(1.8f)
        val owner = launch().get()
        owner.openPage("find"); settle()
        val left = owner.findViewById<View>(R.id.rowFindLeft)
        val pending = seedPlayback(owner)
        refreshRows(owner)
        captureFindState(owner, "find-preparing-en-narrow-large", 320, 800)
        assertTrue(accessibleTexts(left).contains(owner.getString(R.string.row_find_pods_preparing)))
        assertTrue(left.performClick())
        assertFalse("tapping the preparing row cancels its pending player", AudioPlayer.isPlayingSession(pending))
        assertNull(field("confirmFindDialog").get(owner))
        assertTrue(texts(left).contains(owner.getString(R.string.row_find_left_sub)))

        val playing = seedPlayback(owner)
        assertTrue(session().markPlaying(playing))
        refreshRows(owner)
        captureFindState(owner, "find-playing-en-narrow-large", 320, 800)
        assertTrue(accessibleTexts(left).contains(owner.getString(R.string.row_find_pods_playing)))
        assertTrue(left.performClick())
        assertFalse("tapping the playing row stops its own player", AudioPlayer.isPlayingSession(playing))
        assertNull(field("confirmFindDialog").get(owner))
        assertTrue(texts(left).contains(owner.getString(R.string.row_find_left_sub)))
    }

    @Test fun staleRowRefreshNeverClaimsTheNewOwnersPendingOrPlayingSound() {
        val old = launch().get()
        old.openPage("find"); settle()
        seedPlayback(old)
        val fresh = session().begin()
        assertTrue(session().markPlaying(fresh))
        refreshRows(old)
        val left = old.findViewById<View>(R.id.rowFindLeft)
        assertTrue(texts(left).contains(old.getString(R.string.row_find_left_sub)))
        assertFalse(texts(left).contains(old.getString(R.string.row_find_pods_playing)))
        assertTrue("presentation cannot end another owner's current session",
            AudioPlayer.isPlayingSession(fresh))
    }

    private fun launch(): ActivityController<UiStatePolishRenderTest.PolishActivity> {
        UiStatePolishRenderTest.PolishActivity.pending = device
        return Robolectric.buildActivity(UiStatePolishRenderTest.PolishActivity::class.java,
            Intent(RuntimeEnvironment.getApplication(), UiStatePolishRenderTest.PolishActivity::class.java))
            .also { controllers += it }.setup().also { settle() }
    }

    private fun seedPlayback(activity: MainActivity): Long = session().begin().also { token ->
        field("findPlaybackToken").set(activity, token)
        field("findPlayingChannel").setInt(activity, 1)
        field("findPlayingAddress").set(activity, device.address)
    }

    private fun session(): FindToneSession = AudioPlayer::class.java.getDeclaredField("session")
        .apply { isAccessible = true }.get(null) as FindToneSession

    private fun refreshRows(activity: MainActivity) =
        MainActivity::class.java.getDeclaredMethod("refreshFindRows").apply { isAccessible = true }.invoke(activity)

    private fun texts(view: View): List<String> = (if (view is TextView) listOf(view.text.toString()) else emptyList()) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else emptyList()

    private fun accessibleTexts(view: View): List<String> =
        (if (view is TextView) listOf(view.createAccessibilityNodeInfo().text.toString()) else emptyList()) +
            if (view is ViewGroup) (0 until view.childCount).flatMap { accessibleTexts(view.getChildAt(it)) } else emptyList()

    private fun captureFindState(activity: MainActivity, name: String, width: Int = 400, height: Int = 800) {
        val decor = activity.window.decorView
        decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        decor.layout(0, 0, width, height)
        shadowOf(Looper.getMainLooper()).idle()
        fun textViews(view: View): List<TextView> =
            (if (view is TextView) listOf(view) else emptyList()) +
                if (view is ViewGroup) (0 until view.childCount).flatMap { textViews(view.getChildAt(it)) }
                else emptyList()
        for (id in listOf(R.id.rowFindLeft, R.id.rowFindRight)) {
            for (text in textViews(activity.findViewById(id)).filter { it.isShown && it.text.isNotEmpty() }) {
                val layout = text.layout
                assertNotNull("find text must be laid out: ${text.text}", layout)
                assertTrue(text.width > 0 && text.height > 0)
                for (line in 0 until layout.lineCount)
                    assertEquals("find text is not ellipsized: ${text.text}", 0, layout.getEllipsisCount(line))
                assertTrue("find text is not vertically cropped: ${text.text}",
                    layout.getLineBottom(layout.lineCount - 1) <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
            }
        }
        System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { directory ->
            val image = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            try {
                decor.draw(Canvas(image))
                val file = File(directory, "$name.png")
                file.parentFile?.mkdirs()
                assertFalse("Evidence must not overwrite an earlier run: $file", file.exists())
                file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { image.recycle() }
        }
    }

    private fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
}
