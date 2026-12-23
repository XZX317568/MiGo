package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.os.Binder
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.time.Duration
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.ui.PeerAudioCardView
import me.hyperpods.bridge.ui.PeerAudioPresentation
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w320dp-h900dp-notnight-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeHubPeerAudioReplayTest {
    private val owner = Robolectric.buildActivity(Activity::class.java)
    private lateinit var activity: Activity
    private lateinit var root: LinearLayout
    private lateinit var support: DeviceSupportRegistry.Lease
    private lateinit var helper: NativeHubPeerAudio
    private lateinit var api: Api
    private var channel: IAirPodsControl? = null
    private var targetAddress = ADDRESS
    private val commands = ArrayDeque<Runnable>()

    private class Api : IAirPodsControl.Default() {
        var current = remote()
        var result = AirPodsResult.OK
        var returnFailure: RuntimeException? = null
        var concurrentRequest = false
        var cancelImmediately = false
        var legacyCalls = 0
        var wroteOnMain = false
        val returns = mutableListOf<PeerAudioPresentation.Target>()
        private val binder by lazy { Binder().apply {
            attachInterface(this@Api, NativeUiSnapshotTransaction.DESCRIPTOR)
        } }
        override fun asBinder() = binder
        override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(current)
        override fun takeOverAudio(): Int { legacyCalls++; return AirPodsResult.OK }
        override fun returnAudio(address: String, sessionId: Long, occupancyGeneration: Long): Int {
            wroteOnMain = Looper.myLooper() == Looper.getMainLooper()
            returnFailure?.let { throw it }
            returns += PeerAudioPresentation.Target(address, sessionId, occupancyGeneration)
            if (!cancelImmediately && (result == AirPodsResult.OK || concurrentRequest)) current = current.copy(
                textValues = current.textValues + ("peer_phase" to "requesting"),
                booleanValues = current.booleanValues + ("peer_can_return" to false))
            return result
        }
    }

    @Before fun setUp() {
        activity = owner.setup().visible().get().apply { setTheme(R.style.Theme_HyperPodsBridge) }
        root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
            addView(TextView(activity).apply { text = "音量" })
            addView(TextView(activity).apply {
                text = "更多设置"
                isClickable = true
                minHeight = 48
                background = GradientDrawable().apply { setColor(0xFFDDDDDD.toInt()); cornerRadius = 16f }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        activity.setContentView(root)
        SystemEnhancementGateFixture.enable(activity)
        SupportLeaseFixture.resetHost()
        support = SupportLeaseFixture.grant(ADDRESS, session = SESSION)
        api = Api()
        channel = api
        helper = newHelper()
    }

    @After fun tearDown() {
        helper.close()
        commands.clear()
        owner.close()
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test fun currentServiceStateEnablesAndWithdrawsTheCardWithoutLegacyFields() {
        val raw = remote().copy(booleanValues = mapOf("peer_can_return" to true))
        api.current = me.hyperpods.bridge.service.EnhancementAccess.State(false).append(raw)
        refresh()
        assertNotNull("Current service state must reach the hub card", card())
        assertTrue(button().isEnabled)
        api.current = me.hyperpods.bridge.service.EnhancementAccess.State(true).append(raw)
        refresh()
        assertNull(card())
    }

    @Test fun actualCardUsesScopedIpcAndOnlyAuthoritativeSnapshotsConfirmSuccess() {
        refresh()
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_remote_unknown)))
        val button = button()
        button.performClick()
        assertFalse("the accepted tap is immediately busy", button.isEnabled)
        button.performClick()
        assertEquals(1, commands.size)
        assertFalse(labels().contains(activity.getString(R.string.peer_audio_confirmed)))
        runCommand()
        assertEquals(listOf(PeerAudioPresentation.Target(ADDRESS, SESSION, GENERATION)), api.returns)
        assertEquals(0, api.legacyCalls)
        assertFalse("Binder return is dispatched off the host UI thread", api.wroteOnMain)
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_returning)))
        assertFalse(labels().contains(activity.getString(R.string.peer_audio_confirmed)))
        assertTrue(descendants(card()!!).filterIsInstance<Button>().none { it.visibility == View.VISIBLE })
        button.performClick()
        assertTrue(commands.isEmpty())

        // Wrong/speaker routing stays a failed authoritative state; the host never upgrades OK.
        api.current = api.current.copy(textValues = api.current.textValues + ("peer_phase" to "failed"),
            booleanValues = api.current.booleanValues + ("peer_can_return" to true))
        refresh()
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_failed)))
        assertFalse(labels().contains(activity.getString(R.string.peer_audio_confirmed)))
        api.current = api.current.copy(textValues = api.current.textValues +
            mapOf("peer_phase" to "confirmed", "peer_occupancy" to "local_media"))
        refresh()
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_confirmed)))
        api.current = api.current.copy(textValues = api.current.textValues + ("peer_phase" to "idle"))
        refresh()
        assertNull("normal local playback leaves no extra card", card())
    }

    @Test fun cancelledReturnOnTheSamePeerAllowsRetryWithoutReopeningTheCard() {
        refresh()
        button().performClick(); runCommand()
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_returning)))
        api.current = remote()
        refresh()
        assertTrue(button().isEnabled)
        button().performClick(); runCommand()
        assertEquals(2, api.returns.size)
    }

    @Test fun cancellationBeforeTheFirstPostSubmitSnapshotStillReleasesTheTap() {
        refresh()
        api.cancelImmediately = true
        button().performClick()
        refresh() // a pre-submit refresh cannot unlock the pending command
        assertFalse(button().isEnabled)
        runCommand()
        assertTrue(button().isEnabled)
        assertFalse(labels().contains(activity.getString(R.string.peer_audio_confirmed)))
    }

    @Test fun aBusyCooldownRestoresTheActionAndTheNextAcceptedRequestStaysBusy() {
        api.result = AirPodsResult.ERR_BUSY
        refresh()
        val action = button()
        action.performClick()
        assertFalse(action.isEnabled)
        action.performClick()
        assertEquals(1, commands.size)
        runCommand()
        assertEquals(1, api.returns.size)
        assertTrue("cooldown did not accept a request", button().isEnabled)
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_remote_unknown)))
        assertFalse(labels().contains(activity.getString(R.string.peer_audio_confirmed)))

        api.result = AirPodsResult.OK
        button().performClick()
        button().performClick()
        assertEquals(1, commands.size)
        runCommand()
        assertEquals(2, api.returns.size)
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_returning)))
        assertTrue(descendants(card()!!).filterIsInstance<Button>().none { it.visibility == View.VISIBLE })
        assertFalse(labels().contains(activity.getString(R.string.peer_audio_confirmed)))
    }

    @Test fun aBusyResponseWithAnAuthoritativeRequestingSnapshotKeepsTheActionHidden() {
        api.result = AirPodsResult.ERR_BUSY
        api.concurrentRequest = true
        refresh()
        val oldAction = button()
        oldAction.performClick()
        runCommand()
        assertEquals(1, api.returns.size)
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_returning)))
        assertTrue(descendants(card()!!).filterIsInstance<Button>().none { it.visibility == View.VISIBLE })
        oldAction.performClick()
        assertTrue(commands.isEmpty())
        assertFalse(labels().contains(activity.getString(R.string.peer_audio_confirmed)))
    }

    @Test fun aFailedBinderCallReleasesLocalBusyStateWithoutClaimingSuccess() {
        api.returnFailure = IllegalStateException("service stopped")
        refresh()
        button().performClick()
        runCommand()
        assertTrue(button().isEnabled)
        assertTrue(api.returns.isEmpty())
        assertFalse(labels().contains(activity.getString(R.string.peer_audio_confirmed)))
        api.returnFailure = null
        button().performClick()
        runCommand()
        assertEquals(1, api.returns.size)
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_returning)))
    }

    @Test fun staleOccupancyAndRecycledTargetsCannotSubmitTheOldAction() {
        refresh()
        val old = button()
        api.current = remote(generation = GENERATION + 1)
        old.performClick()
        runCommand()
        assertTrue(api.returns.isEmpty())
        assertEquals(0, api.legacyCalls)
        assertTrue(button().isEnabled)
        targetAddress = "00:11:22:33:44:66"
        button().performClick()
        assertTrue("a recycled card is checked before queueing", commands.isEmpty())
        helper.refresh()
        assertNull(card())
        old.performClick()
        assertTrue(api.returns.isEmpty())
    }

    @Test fun aQueuedActionRejectsAChangedHostTargetBeforeAnotherPaint() {
        refresh()
        button().performClick()
        targetAddress = "00:11:22:33:44:66"
        runCommand()
        assertTrue(api.returns.isEmpty())
        assertEquals(0, api.legacyCalls)
    }

    @Test fun withdrawalCancelsQueuedDispatchAndOldControlsDoNotReviveWhenEnabledAgain() {
        refresh()
        val old = button()
        old.performClick()
        SystemEnhancementGateFixture.setPaused(true)
        helper.refresh()
        assertNull(card())
        runCommand()
        old.performClick()
        assertTrue(api.returns.isEmpty())
        assertTrue(commands.isEmpty())
        SystemEnhancementGateFixture.setPaused(false)
        refresh()
        assertNotSame(old, button())
        old.performClick()
        assertTrue(commands.isEmpty())
        button().performClick()
        runCommand()
        assertEquals(1, api.returns.size)
    }

    @Test fun detachAndBinderReplacementInvalidatePreviouslyQueuedWork() {
        refresh()
        val old = button()
        old.performClick()
        activity.setContentView(View(activity))
        runCommand()
        assertTrue(api.returns.isEmpty())
        assertNull(card())
        old.performClick()
        assertTrue(commands.isEmpty())
        activity.setContentView(root)
        refresh()
        button().performClick()
        val replacement = Api()
        channel = replacement
        refresh()
        runCommand()
        assertTrue(api.returns.isEmpty())
        assertTrue(replacement.returns.isEmpty())
        button().performClick()
        runCommand()
        assertEquals(1, replacement.returns.size)
    }

    @Test fun hidingTheWindowCancelsQueuedWorkAndReopeningUsesANewControl() {
        refresh()
        val old = button()
        old.performClick()
        root.visibility = View.GONE
        root.viewTreeObserver.dispatchOnGlobalLayout()
        runCommand()
        assertTrue(api.returns.isEmpty())
        assertNull(card())
        old.performClick()
        assertTrue(commands.isEmpty())
        root.visibility = View.VISIBLE
        root.viewTreeObserver.dispatchOnGlobalLayout()
        idle()
        assertNotSame(old, button())
        button().performClick()
        runCommand()
        assertEquals(1, api.returns.size)
    }

    @Test fun callsAndMissingCurrentAuthorityNeverExposeAnActiveReturnButton() {
        api.current = remote().copy(textValues = remote().textValues + ("peer_occupancy" to "remote_call"))
        refresh()
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_call_unknown)))
        assertTrue(descendants(card()!!).filterIsInstance<Button>().none { it.visibility == View.VISIBLE })
        api.current = remote().copy(booleanValues = remote().booleanValues + ("peer_local_call" to true))
        refresh()
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_local_call)))
        assertTrue(descendants(card()!!).filterIsInstance<Button>().none { it.visibility == View.VISIBLE })
        api.current = remote().copy(booleanValues = remote().booleanValues + ("peer_local_audio_unavailable" to true))
        refresh()
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_state_unavailable)))
        assertTrue(descendants(card()!!).filterIsInstance<Button>().none { it.visibility == View.VISIBLE })
        api.current = remote().copy(sessionId = SESSION + 1)
        refresh()
        assertNull(card())
        assertTrue(api.returns.isEmpty())
    }

    @Test fun unavailableStateClearsTheBusyReceiptAndRecoveryAllowsANewAction() {
        refresh()
        button().performClick()
        runCommand()
        api.current = api.current.copy(textValues = api.current.textValues + ("peer_phase" to "failed"),
            booleanValues = api.current.booleanValues + ("peer_local_audio_unavailable" to true))
        refresh()
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_state_unavailable)))
        assertTrue(descendants(card()!!).filterIsInstance<Button>().none { it.visibility == View.VISIBLE })
        api.current = remote(generation = GENERATION + 1)
        refresh()
        assertTrue(button().isEnabled)
        button().performClick()
        runCommand()
        assertEquals(2, api.returns.size)
        assertEquals(GENERATION + 1, api.returns.last().generation)
    }

    @Test fun delayedSnapshotAfterCloseCannotRecreateTheCard() {
        helper.refresh()
        helper.close()
        idle()
        assertNull(card())
        assertTrue(commands.isEmpty())
    }

    @Test fun aCapturedSnapshotCannotCreateTheCardAfterTheBindingIsLost() {
        val deliveries = holdSnapshotDeliveries()
        helper.refresh(); idle()
        assertEquals("the real reader has captured a result awaiting UI delivery", 1, deliveries.size)
        channel = null
        deliveries.removeFirst().run()
        assertNull("a result from the disconnected binding cannot create an actionable card", card())
        assertTrue(commands.isEmpty())

        channel = api
        helper.refresh(); idle(); deliveries.removeFirst().run()
        assertTrue(button().isEnabled)
        button().performClick(); runCommand()
        assertEquals("the same API can recover through a new subscription", 1, api.returns.size)
        deliveries.removeFirst().run()
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_returning)))
    }

    @Test fun aLateOldConfirmationRetiresItsCardAndRecoversTheCurrentBinding() {
        val deliveries = holdSnapshotDeliveries()
        helper.refresh(); idle(); deliveries.removeFirst().run()
        val oldAction = button()
        api.current = remote().copy(textValues = remote().textValues +
            mapOf("peer_phase" to "confirmed", "peer_occupancy" to "local_media"))
        helper.refresh(); idle()
        assertEquals(1, deliveries.size)
        val replacement = Api().apply {
            current = remote().copy(textValues = remote().textValues + ("peer_name" to "当前 iPad"))
        }
        channel = replacement
        deliveries.removeFirst().run()
        assertNull("a retired service cannot claim success or retain its old card", card())
        oldAction.performClick()
        assertTrue(commands.isEmpty())

        idle()
        assertEquals("visible recovery subscribes to the current binding without another host event", 1, deliveries.size)
        deliveries.removeFirst().run()
        assertTrue(labels().any { it.contains("当前 iPad") })
        assertTrue(button().isEnabled)
        button().performClick(); runCommand()
        assertTrue(api.returns.isEmpty())
        assertEquals(1, replacement.returns.size)
        deliveries.removeFirst().run()
        assertTrue(labels().contains(activity.getString(R.string.peer_audio_returning)))
    }

    @Test fun anOldDeliveryCannotEraseAnAlreadyAcceptedReplacementCard() {
        val deliveries = holdSnapshotDeliveries()
        helper.refresh(); idle()
        val oldDelivery = deliveries.removeFirst()
        val replacement = Api().apply {
            current = remote().copy(textValues = remote().textValues + ("peer_name" to "新的 Mac"))
        }
        channel = replacement
        helper.refresh(); idle(); deliveries.removeFirst().run()
        val currentCard = card()
        assertNotNull(currentCard)
        oldDelivery.run()
        assertSame("late cleanup must not clear a newer subscription's view", currentCard, card())
        assertTrue(labels().any { it.contains("新的 Mac") })
        button().performClick(); runCommand()
        assertTrue(api.returns.isEmpty())
        assertEquals(1, replacement.returns.size)
    }

    @Test fun lightNarrowCardHasReadableCopyAndLargeAction() = render(1f, false)
    @Test fun lightNarrowCardSupportsLargeFonts() = render(1.8f, false)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h900dp-night-mdpi")
    fun darkNarrowCardHasReadableCopyAndLargeAction() = render(1f, true)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h900dp-night-mdpi")
    fun darkNarrowCardSupportsLargeFonts() = render(1.8f, true)
    @Test fun unavailableNarrowCardKeepsTheCompleteLargeChineseStatus() = render(1.8f, false, true)
    @Test @Config(qualifiers = "en-rUS-w320dp-h900dp-mdpi")
    fun unavailableNarrowCardKeepsTheCompleteLargeEnglishStatus() = render(1.8f, false, true)

    private fun render(fontScale: Float, dark: Boolean, unavailable: Boolean = false) {
        RuntimeEnvironment.setFontScale(fontScale)
        (activity.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).setNightMode(
            if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO)
        root.setBackgroundColor(if (dark) 0xFF151518.toInt() else 0xFFF2F2F7.toInt())
        api.current = remote().copy(textValues = remote().textValues +
            ("peer_name" to "工作用 iPad Pro 与一个很长的设备名称"),
            booleanValues = remote().booleanValues + ("peer_local_audio_unavailable" to unavailable))
        refresh()
        root.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 320, 900)
        val card = card()!!
        assertEquals(View.VISIBLE, card.visibility)
        val button = button()
        if (unavailable) {
            assertEquals(View.GONE, button.visibility)
            assertTrue(labels().contains(activity.getString(R.string.peer_audio_state_unavailable)))
            assertTrue(labels().contains(activity.getString(R.string.peer_audio_state_unavailable_detail)))
        } else {
            assertTrue("48dp touch target at $fontScale", button.height >= 48 * root.resources.displayMetrics.density)
            assertTrue(button.isEnabled)
        }
        for (text in descendants(card).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }) {
            val layout = requireNotNull(text.layout)
            assertTrue("text fits ${text.text}", text.height >= layout.height + text.compoundPaddingTop + text.compoundPaddingBottom)
            assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
            assertEquals("whole label ${text.text}", text.text.length, layout.getLineEnd(layout.lineCount - 1))
        }
        val bitmap = Bitmap.createBitmap(320, 900, Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(bitmap))
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { output ->
                val suffix = if (unavailable) "-unavailable-${activity.resources.configuration.locales[0].language}" else ""
                val file = File(output, "hub-peer-${if (dark) "dark" else "light"}-$fontScale$suffix.png")
                file.parentFile!!.mkdirs()
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        } finally { bitmap.recycle() }
    }

    private fun newHelper(reader: NativeUiSnapshotReader = ReplaySnapshotReader.create()) =
        NativeHubPeerAudio(root, support,
            owns = { view -> view === root && targetAddress == ADDRESS },
            control = { channel }, reader = reader,
            background = { commands.addLast(it) })

    /** Hold only UI delivery; capture still uses the production reader and transaction off-main. */
    private fun holdSnapshotDeliveries(): ArrayDeque<Runnable> {
        val deliveries = ArrayDeque<Runnable>()
        val main = android.os.Handler(Looper.getMainLooper())
        helper.close()
        helper = newHelper(NativeUiSnapshotReader(
            { task, delay -> main.postDelayed(task, delay); Unit },
            { task -> main.post { Thread(task, "hub-snapshot-replay").apply {
                start(); join(5_000); check(!isAlive) { "snapshot capture did not finish" }
            } }; Unit },
            { deliveries.addLast(it) }))
        return deliveries
    }

    private fun refresh() { helper.refresh(); idle() }
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
    private fun runCommand() {
        val task = commands.removeFirst()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val thread = Thread({ runCatching { task.run() }.onFailure(failure::set) }, "hub-return-replay")
        thread.start()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (thread.isAlive && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            thread.join(10)
        }
        check(!thread.isAlive) { "scoped Binder command did not finish" }
        failure.get()?.let { throw it }
        idle()
    }
    private fun card() = root.findViewWithTag<PeerAudioCardView>(NativeHubPeerAudio.TAG)
    private fun button() = descendants(card()!!).filterIsInstance<Button>().single()
    private fun labels() = descendants(card()!!).filterIsInstance<TextView>().map { it.text.toString() }
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    companion object {
        private const val ADDRESS = "00:11:22:33:44:55"
        private const val SESSION = 7L
        private const val GENERATION = 9L
        private fun remote(generation: Long = GENERATION) = ControlUiSnapshot(
            SESSION, 100, ADDRESS, true, 0,
            mapOf("model_number" to "A3049", "peer_occupancy" to "remote_media",
                "peer_phase" to "idle", "peer_generation" to generation.toString()),
            mapOf("enhancement_entitled" to true, "enhancements_paused" to false, "peer_can_return" to true))
    }
}
