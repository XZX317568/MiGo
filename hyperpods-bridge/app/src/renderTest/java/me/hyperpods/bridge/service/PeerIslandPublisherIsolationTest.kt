package me.hyperpods.bridge.service

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.time.Duration
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PeerIslandPublisherIsolationTest {
    @org.junit.Before fun supportEnabled() {
        me.hyperpods.bridge.SystemHostFixture.install(RuntimeEnvironment.getApplication(), PeerIslandPublisher.NOTIFICATION_HOST)
    }

    private class Sender(base: Context) : ContextWrapper(base) {
        /** Broadcasts that actually reached the host. */
        val sent = mutableListOf<Intent>()
        /** Every send attempt, including the ones that threw — what a retry budget must count. */
        val attempts = mutableListOf<Intent>()
        var failNext = false
        var failAll = false
        var failureMessage = "transport failure"
        override fun sendBroadcast(intent: Intent) {
            attempts += Intent(intent)
            if (failAll) throw IllegalStateException(failureMessage)
            if (failNext) { failNext = false; throw IllegalStateException(failureMessage) }
            sent += Intent(intent)
        }
    }

    private class Support {
        var current: DeviceSupportChannel.Token? = null
        fun admit(session: Long, address: String = A, publisher: Long = 101) {
            current = DeviceSupportChannel.Token(address, publisher, session)
        }
        fun token(address: String) = current?.takeIf { it.address == address }
    }

    private fun snapshot(session: Long, address: String = A, model: String = "A3049", connected: Boolean = true) =
        ControlUiSnapshot(session, SystemClock.elapsedRealtime(), address, connected, 2,
            textValues = mapOf("model_number" to model, "peer_generation" to "7", "device_name" to "AirPods"),
            booleanValues = mapOf("peer_visible" to true, "peer_can_return" to false))

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Every clear broadcast attempted, including the ones the transport threw on. */
    private fun clears(sender: Sender) = sender.attempts.filter { it.getBooleanExtra("clear", false) }

    @Test fun targetSwitchRejectsOldSnapshotAndWithdrawalNamesCurrentPublication() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(41)); idle()
        support.admit(42, B)
        publisher.update(snapshot(42, B)); idle()
        assertEquals(B, sender.sent.last().getStringExtra("address"))
        assertEquals(42L, sender.sent.last().getLongExtra("session", -1))
        publisher.update(snapshot(41, connected = false)); idle()
        assertEquals("late old-session update cannot withdraw new device", 2, sender.sent.size)
        publisher.clear(); idle()
        val clear = sender.sent.last()
        assertTrue(clear.getBooleanExtra("clear", false))
        assertEquals(B, clear.getStringExtra("address"))
        assertEquals("$B/42/7", clear.getStringExtra("key"))
        assertEquals(101L, clear.getLongExtra("support_publisher", -1))
        assertEquals(42L, clear.getLongExtra("support_session", -1))
        val count = sender.sent.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertEquals(count, sender.sent.size)
        publisher.stop(); idle()
    }

    @Test fun rejectedModelCannotPublishAndClearsOnlyThePreviouslyDisplayedTarget() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(1) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(1)); idle()
        publisher.update(snapshot(2, B, "A2096")); idle()
        assertEquals(2, sender.sent.size)
        assertTrue(sender.sent.last().getBooleanExtra("clear", false))
        assertEquals(A, sender.sent.last().getStringExtra("address"))
        for ((index, model) in listOf("A3184", "A3454", "A2576", "unknown", "A2968").withIndex()) {
            publisher.update(snapshot(3L + index, B, model)); idle()
        }
        assertEquals(2, sender.sent.size)
        publisher.stop(); idle()
    }

    @Test fun heartbeatRefreshWithdrawsBeforeItCanRepublishAStaleSnapshot() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        lateinit var publisher: PeerIslandPublisher
        var rejectOnRefresh = false
        publisher = PeerIslandPublisher(sender, support::token) {
            if (rejectOnRefresh) publisher.update(snapshot(42, connected = false))
        }
        publisher.update(snapshot(41)); idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(29))
        rejectOnRefresh = true
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(1, sender.sent.count { !it.getBooleanExtra("clear", false) })
        assertEquals(1, sender.sent.count { it.getBooleanExtra("clear", false) })
        publisher.stop(); idle()
    }

    @Test fun recoveredOrCancelledReturnWithdrawsFailureAndHeartbeatCannotReviveIt() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val failure = snapshot(41).let { it.copy(textValues = it.textValues + ("peer_phase" to "failed")) }
        val local = failure.copy(textValues = failure.textValues + ("peer_phase" to "idle"),
            booleanValues = failure.booleanValues + ("peer_visible" to false))
        var current = failure
        lateinit var publisher: PeerIslandPublisher
        publisher = PeerIslandPublisher(sender, support::token) { publisher.update(current) }
        publisher.update(current); idle()
        assertEquals(1, sender.sent.count { !it.getBooleanExtra("clear", false) })
        current = local
        publisher.update(current); idle()
        assertTrue(sender.sent.last().getBooleanExtra("clear", false))
        val count = sender.sent.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(121))
        assertEquals("neither the 30s renewal nor the 120s notification lifetime can revive failure",
            count, sender.sent.size)
        publisher.stop(); idle()
    }

    @Test fun oneFailedWithdrawalRetriesSuccessfullyThenStops() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(41)); idle()
        sender.failNext = true
        publisher.clear(); idle()
        assertEquals(1, clears(sender).size)
        assertEquals(0, sender.sent.count { it.getBooleanExtra("clear", false) })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(999))
        assertEquals(1, clears(sender).size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        assertEquals(2, clears(sender).size)
        val clear = sender.sent.single { it.getBooleanExtra("clear", false) }
        assertEquals("$A/41/7", clear.getStringExtra("key"))
        assertEquals(A, clear.getStringExtra("address"))
        assertEquals(41L, clear.getLongExtra("support_session", -1))
        val attempts = sender.attempts.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(121))
        publisher.stop(); idle()
        assertEquals("successful clear must retire both retries and the publication", attempts, sender.attempts.size)
    }

    @Test fun failedWithdrawRetriesTheSavedTargetOnceASecondAndStopsAfterThreeAttempts() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(41)); idle()
        assertEquals(A, sender.sent.single().getStringExtra("address"))
        sender.failAll = true
        publisher.clear(); idle()
        assertEquals(1, clears(sender).size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals("the retry is one second later", 2, clears(sender).size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(3, clears(sender).size)
        assertEquals("the successful publish plus three thrown clear attempts", 4, sender.attempts.size)
        assertEquals("no clear reached the host, so only the publish was delivered", 1, sender.sent.size)
        assertFalse(sender.sent.single().getBooleanExtra("clear", false))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertEquals("a stuck transport must not loop", 3, clears(sender).size)
        assertTrue("the retry keeps the saved clear target", clears(sender).all {
            it.getStringExtra("key") == "$A/41/7" && it.getStringExtra("address") == A &&
                it.getLongExtra("support_session", -1) == 41L && it.getLongExtra("support_publisher", -1) == 101L
        })
        publisher.stop(); idle()
        assertEquals("no budget is left for a final attempt either", 3, clears(sender).size)
    }

    @Test fun exhaustedWithdrawalWarningKeepsFailureDetailsWithoutDeviceIdentity() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        val deviceName = "Private earbuds"
        val peerName = "Private phone"
        val publication = snapshot(41).let {
            it.copy(textValues = it.textValues + mapOf("device_name" to deviceName, "peer_name" to peerName))
        }
        publisher.update(publication); idle()
        val key = sender.sent.single().getStringExtra("key")!!
        sender.failureMessage = "transport failure for $key ($deviceName, $peerName)"
        sender.failAll = true
        ShadowLog.clear()
        fun warnings() = ShadowLog.getLogsForTag("HyperPods/PeerIsland").filter { it.type == Log.WARN }
        publisher.clear(); idle()
        assertEquals(1, clears(sender).size)
        assertTrue(warnings().isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PeerIslandPublisher.CLEAR_RETRY_DELAY_MS))
        assertEquals(2, clears(sender).size)
        assertTrue(warnings().isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PeerIslandPublisher.CLEAR_RETRY_DELAY_MS))
        assertEquals(3, clears(sender).size)
        val warning = warnings().single()
        assertTrue("warning must explain the exhausted retry budget", warning.msg.contains("gave up after 3 attempts"))
        assertFalse("warning must not expose the synthetic MAC", warning.msg.contains(A))
        assertFalse("warning must not expose the publication key", warning.msg.contains(key))
        assertFalse("warning must not expose the device name", warning.msg.contains(deviceName))
        assertFalse("warning must not expose the peer name", warning.msg.contains(peerName))
        assertFalse("warning must not expose the exception message", warning.msg.contains(sender.failureMessage))
        assertNull("exception messages and stack traces must not enter the log", warning.throwable)
        assertTrue("warning must identify the saved session", warning.msg.contains("session=41"))
        assertTrue("warning must retain the exception type", warning.msg.contains("IllegalStateException"))
        assertEquals("withdraw session=41 gave up after 3 attempts; error=IllegalStateException", warning.msg)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        publisher.stop(); idle()
        assertEquals("exhaustion must not restart retries", 3, clears(sender).size)
        assertEquals("exhaustion is reported only once", 1, warnings().size)
    }

    @Test fun repeatedWithdrawOfTheSameIslandReusesThePendingRetryWithoutExtendingIt() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(41)); idle()
        sender.failAll = true
        publisher.clear(); idle()
        assertEquals(1, clears(sender).size)
        repeat(4) { publisher.clear(); idle() }
        repeat(4) { publisher.update(snapshot(41, connected = false)); idle() }
        assertEquals("re-requesting the withdraw must not repeat or restart it", 1, clears(sender).size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals("the scheduled retry still fires on its own schedule", 2, clears(sender).size)
        repeat(4) { publisher.clear(); idle(); publisher.update(snapshot(41, connected = false)); idle() }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals("the retry keeps its own budget of three attempts", 3, clears(sender).size)
        repeat(4) { publisher.clear(); idle(); publisher.update(snapshot(41, connected = false)); idle() }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertEquals(3, clears(sender).size)
        publisher.stop(); idle()
        assertEquals("stop cannot re-open a spent budget", 3, clears(sender).size)
        assertEquals("every reuse still names the saved target", clears(sender).map {
            it.getStringExtra("key") to it.getStringExtra("address")
        }.toSet(), setOf("$A/41/7" to A))
    }

    @Test fun successfulNewPublicationDropsTheStaleWithdrawalRetry() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(41)); idle()
        sender.failAll = true
        publisher.clear(); idle()
        assertEquals(1, clears(sender).size)
        sender.failAll = false
        support.admit(42, B)
        publisher.update(snapshot(42, B)); idle()
        val published = sender.sent.last()
        assertFalse("a new island was published", published.getBooleanExtra("clear", false))
        assertEquals(B, published.getStringExtra("address"))
        assertEquals("$B/42/7", published.getStringExtra("key"))
        val attempts = sender.attempts.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertEquals("the stale clear retry must not fire over the new island", attempts, sender.attempts.size)
        assertFalse(sender.sent.last().getBooleanExtra("clear", false))
        publisher.stop(); idle()
    }

    @Test fun stopCancelsTheRetryAndPerformsOneBoundedFinalWithdrawal() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(41)); idle()
        sender.failAll = true
        publisher.clear(); idle()
        assertEquals(1, clears(sender).size)
        ShadowLog.clear()
        publisher.stop(); idle()
        assertEquals("a failing stop adds exactly one final attempt", 2, clears(sender).size)
        val warning = ShadowLog.getLogsForTag("HyperPods/PeerIsland").single { it.type == Log.WARN }
        assertEquals("withdraw session=41 gave up after 2 attempts; error=IllegalStateException", warning.msg)
        assertNull("shutdown must not log an exception message or stack trace", warning.throwable)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertEquals("stop must not leave a retry loop behind", 2, clears(sender).size)
        assertEquals(A, clears(sender).last().getStringExtra("address"))
        assertEquals("$A/41/7", clears(sender).last().getStringExtra("key"))
    }

    @Test fun stopAfterASuccessfulWithdrawSendsNothingMore() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(41)); idle()
        publisher.clear(); idle()
        assertEquals(1, clears(sender).size)
        val attempts = sender.attempts.size
        publisher.stop(); idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertEquals(attempts, sender.attempts.size)
    }

    @Test fun failedReplacementStillWithdrawsTheLastSuccessfulPublication() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(41)); idle()
        sender.failNext = true
        support.admit(42, B)
        publisher.update(snapshot(42, B)); idle()
        publisher.clear(); idle()
        assertEquals(A, sender.sent.last().getStringExtra("address"))
        assertEquals("$A/41/7", sender.sent.last().getStringExtra("key"))
        assertEquals(41L, sender.sent.last().getLongExtra("support_session", -1))
        publisher.stop(); idle()
    }

    @Test fun revokedLeaseWithdrawsAndOldSnapshotCannotBorrowTheNewSameAddressSession() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(41)); idle()
        support.current = null
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PeerIslandPublisher.RENEWAL_MS))
        assertTrue(sender.sent.last().getBooleanExtra("clear", false))
        assertEquals(41L, sender.sent.last().getLongExtra("support_session", -1))
        support.admit(42)
        publisher.update(snapshot(41)); idle()
        assertEquals(2, sender.sent.size)
        publisher.update(snapshot(42)); idle()
        assertEquals(42L, sender.sent.last().getLongExtra("support_session", -1))
        publisher.stop(); idle()
    }

    @Test fun lockedAccessCannotPublishAndClearingSupportWithdrawsTheCurrentIsland() {
        val context = RuntimeEnvironment.getApplication()
        val sender = Sender(context)
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        PeerIslandPreferences.setEnabled(context, false)
        publisher.update(snapshot(41)); idle()
        assertTrue(sender.sent.isEmpty())
        PeerIslandPreferences.setEnabled(context, true)
        publisher.update(snapshot(41)); idle()
        assertEquals(1, sender.sent.size)
        PeerIslandPreferences.setEnabled(context, false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(sender.sent.last().getBooleanExtra("clear", false))
        PeerIslandPreferences.setEnabled(context, true)
        publisher.update(snapshot(41)); idle()
        assertFalse(sender.sent.last().getBooleanExtra("clear", false))
        publisher.stop(); idle()
    }

    @Test fun toggleRefreshesCurrentSessionAndStoppedPublishersNeverRestart() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        var current = snapshot(41)
        var refreshes = 0
        lateinit var publisher: PeerIslandPublisher
        publisher = PeerIslandPublisher(sender, support::token) { refreshes++; publisher.update(current) }
        publisher.update(current); idle()
        PeerIslandPreferences.setEnabled(sender, false); idle()
        assertTrue(sender.sent.last().getBooleanExtra("clear", false))
        val count = sender.sent.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertEquals(count, sender.sent.size)
        assertEquals(0, refreshes)
        support.admit(42, B)
        current = snapshot(42, B)
        PeerIslandPreferences.setEnabled(sender, true); idle()
        assertEquals(1, refreshes)
        assertEquals(B, sender.sent.last().getStringExtra("address"))
        assertEquals(42L, sender.sent.last().getLongExtra("session", -1))
        publisher.update(snapshot(41)); idle()
        assertEquals(B, sender.sent.last().getStringExtra("address"))
        publisher.stop(); idle()
        val stopped = sender.sent.size
        PeerIslandPreferences.setEnabled(sender, false)
        PeerIslandPreferences.setEnabled(sender, true); idle()
        assertEquals(stopped, sender.sent.size)
        assertEquals(1, refreshes)
    }

    @Test fun lateVisibleObservationCannotRepublishAfterTheSessionHasGoneHidden() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        val visible = snapshot(41)
        publisher.update(visible.copy(capturedAtElapsedMs = 100L)); idle()
        assertEquals(1, sender.sent.count { !it.getBooleanExtra("clear", false) })
        publisher.update(visible.copy(capturedAtElapsedMs = 200L,
            booleanValues = mapOf("peer_visible" to false, "peer_can_return" to false))); idle()
        assertTrue("hidden observation withdraws the island", sender.sent.last().getBooleanExtra("clear", false))
        val count = sender.sent.size
        publisher.update(visible.copy(capturedAtElapsedMs = 100L)); idle()
        assertEquals("a late t100 observation cannot undo the t200 withdrawal", count, sender.sent.size)
        assertEquals(1, sender.sent.count { !it.getBooleanExtra("clear", false) })
        publisher.stop(); idle()
    }

    @Test fun lateHiddenObservationCannotClearAfterTheSessionHasGoneVisibleAgain() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        val base = snapshot(41)
        val hidden = base.copy(booleanValues = mapOf("peer_visible" to false, "peer_can_return" to false))
        publisher.update(hidden.copy(capturedAtElapsedMs = 100L)); idle()
        assertTrue("nothing was ever published", sender.sent.isEmpty())
        publisher.update(base.copy(capturedAtElapsedMs = 200L)); idle()
        assertEquals(1, sender.sent.count { !it.getBooleanExtra("clear", false) })
        publisher.update(hidden.copy(capturedAtElapsedMs = 100L)); idle()
        assertEquals("a late t100 hidden observation cannot clear the t200 publication", 1, sender.sent.size)
        assertEquals(0, sender.sent.count { it.getBooleanExtra("clear", false) })
        publisher.stop(); idle()
    }

    @Test fun equalCaptureTimestampStillAllowsAPhaseChangeToUpdate() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        val base = snapshot(41).copy(capturedAtElapsedMs = 100L)
        publisher.update(base.copy(textValues = base.textValues + ("peer_phase" to "idle"))); idle()
        assertEquals("idle", sender.sent.last().getStringExtra("phase"))
        publisher.update(base.copy(textValues = base.textValues + ("peer_phase" to "requesting"))); idle()
        assertEquals("the stale-time guard must not block an equal-timestamp update", 2, sender.sent.size)
        assertEquals("requesting", sender.sent.last().getStringExtra("phase"))
        publisher.stop(); idle()
    }

    @Test fun largerSessionWithAnEarlierTimestampIsStillAdmittedAndPublished() {
        val sender = Sender(RuntimeEnvironment.getApplication())
        val support = Support().apply { admit(41) }
        val publisher = PeerIslandPublisher(sender, support::token) {}
        publisher.update(snapshot(41).copy(capturedAtElapsedMs = 200L)); idle()
        assertEquals(41L, sender.sent.last().getLongExtra("session", -1))
        support.admit(42)
        publisher.update(snapshot(42).copy(capturedAtElapsedMs = 100L)); idle()
        assertEquals("a larger session is legal even with an earlier timestamp", 2, sender.sent.size)
        assertFalse(sender.sent.last().getBooleanExtra("clear", false))
        assertEquals(42L, sender.sent.last().getLongExtra("session", -1))
        assertEquals("$A/42/7", sender.sent.last().getStringExtra("key"))
        assertEquals(42L, sender.sent.last().getLongExtra("support_session", -1))
        publisher.stop(); idle()
    }

    companion object {
        private const val A = "00:11:22:33:44:55"
        private const val B = "00:11:22:33:44:66"
    }
}
