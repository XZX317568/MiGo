package me.hyperpods.bridge.protocol

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.ResultReceiver
import java.lang.reflect.InvocationTargetException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/** Real session, query receiver and watch closure; only host broadcasts are intercepted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE,
    shadows = [FrameworkResultReceiverTransport::class])
@LooperMode(LooperMode.Mode.PAUSED)
class RuntimeHostConsumerReplayTest {
    private val fixtures = mutableListOf<Fixture>()

    private class HostBoundary(base: Context) : ContextWrapper(base) {
        val broadcasts = CopyOnWriteArrayList<Intent>()
        val queryEntered = CountDownLatch(1)
        val releaseQuery = CountDownLatch(1)
        val firstQuery = AtomicBoolean(true)
        @Volatile var blockQuery = false
        @Volatile var permission = true

        override fun getApplicationContext(): Context = this
        override fun checkSelfPermission(permissionName: String): Int =
            if (permissionName == android.Manifest.permission.BLUETOOTH_CONNECT) {
                if (permission) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            } else super.checkSelfPermission(permissionName)

        override fun sendBroadcast(intent: Intent) {
            if (intent.action != RuntimeHostBridge.ACTION) return
            broadcasts += intent
            if (intent.getStringExtra("command") == null && firstQuery.compareAndSet(true, false)) {
                queryEntered.countDown()
                if (blockQuery && !releaseQuery.await(5, TimeUnit.SECONDS)) {
                    error("test did not release the captured query broadcast")
                }
            }
        }

        fun latestWatch(): Intent = broadcasts.last { it.getStringExtra("command") == "subscribe" }
        fun query(): Intent = broadcasts.first { it.getStringExtra("command") == null }
    }

    private inner class Fixture {
        val boundary = HostBoundary(RuntimeEnvironment.getApplication())
        val session = ProtocolSession(boundary)
        val state = field(session, "state") as SessionState
        var worker: Thread? = null
        val workerFailure = AtomicReference<Throwable?>()

        init {
            fixtures += this
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
            state.running.set(true)
            state.advanceControlSession()
        }

        fun startWatch(): RuntimeHostBridge.Watch = synchronized(state.pendingControls) {
            call(session, "ensureRuntimeWatch")
            field(session, "runtimeWatch") as RuntimeHostBridge.Watch
        }

        fun refreshOnWorker() {
            boundary.blockQuery = true
            worker = Thread({
                try { call(session, "refreshRuntimeEnvironment") }
                catch (error: Throwable) { workerFailure.set(error) }
            }, "runtime-consumer-replay").also { it.start() }
            assertTrue("production query reached the captured host boundary",
                boundary.queryEntered.await(2, TimeUnit.SECONDS))
        }

        fun finishQuery() {
            boundary.releaseQuery.countDown()
            worker?.join(2_000)
            assertFalse("query worker did not finish", worker?.isAlive == true)
            workerFailure.get()?.let { throw AssertionError("production query failed", it) }
        }

        fun evidence(): RuntimeHostEvidence = field(session, "runtimeHost") as RuntimeHostEvidence

        fun close() {
            boundary.releaseQuery.countDown()
            worker?.join(2_000)
            session.stop()
        }
    }

    @After fun cleanup() { fixtures.forEach { it.close() } }

    @Test fun pausedUnpaidSessionStillConsumesTheFreeEarCapability() {
        val f = Fixture()
        f.boundary.getSharedPreferences("hyperpods_session", 0).edit()
            .putBoolean(me.hyperpods.bridge.ModuleContract.ENHANCEMENTS_PAUSED_KEY, true).commit()
        f.startWatch()
        respond(f.boundary.latestWatch(), vendor = false, sequence = 1, ear = true)
        assertEquals(true, f.evidence().earPlaybackReady)
        respond(f.boundary.latestWatch(), vendor = false, sequence = 2, ear = false)
        assertEquals(false, f.evidence().earPlaybackReady)
    }

    @Test fun oldHostWithoutTheNewFieldCannotClaimEarCapability() {
        val f = Fixture()
        f.startWatch()
        respond(f.boundary.latestWatch(), vendor = true, sequence = 1)
        assertEquals(true, f.evidence().preciseRoutingReady)
        assertNull(f.evidence().earPlaybackReady)
    }

    @Test fun enhancementPauseKeepsEarEvidenceButReplacesPrivilegedWatch() {
        val f = Fixture()
        val watch = f.startWatch()
        respond(f.boundary.latestWatch(), vendor = true, sequence = 1, ear = true)
        synchronized(f.state.pendingControls) {
            f.session.javaClass.getDeclaredMethod("invalidateRuntimeEnvironment", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(f.session, true)
        }
        assertEquals(true, f.evidence().earPlaybackReady)
        assertNull(f.evidence().preciseRoutingReady)
        assertNull(field(f.session, "runtimeWatch"))
        val retained = f.evidence()
        callback(watch)(watch, 2, RuntimeHostEvidence(100, true, true, "12:34:56:78:90:AB", false))
        assertSame(retained, f.evidence())
        f.startWatch()
        respond(f.boundary.latestWatch(), vendor = false, sequence = 1, ear = false)
        assertEquals(false, f.evidence().earPlaybackReady)
    }

    @Test fun aLateQueryCannotOverwriteANewerWatchEvent() {
        val f = Fixture()
        f.refreshOnWorker()
        respond(f.boundary.latestWatch(), vendor = true, sequence = 1)
        assertEquals(true, f.evidence().vendorIdReady)
        val event = f.evidence()
        // The query was started earlier and is still inside sendBroadcast.
        respond(f.boundary.query(), vendor = false)
        f.finishQuery()
        assertSame("late query must not replace the newer event", event, f.evidence())
        assertEquals(true, f.evidence().vendorIdReady)
    }

    @Test fun anOldWatchCallbackAlreadyInFlightCannotUpdateAReplacementSession() {
        val f = Fixture()
        val oldWatch = f.startWatch()
        val oldIntent = f.boundary.latestWatch()
        val oldCallback = callback(oldWatch)
        respond(oldIntent, vendor = false, sequence = 1)
        assertEquals(false, f.evidence().vendorIdReady)
        synchronized(f.state.pendingControls) { f.state.advanceControlSession() }
        val newWatch = f.startWatch()
        assertNotSame(oldWatch, newWatch)
        respond(f.boundary.latestWatch(), vendor = true, sequence = 1)
        val accepted = f.evidence()
        assertEquals("the current watch must deliver before stale-event checks", true, accepted.vendorIdReady)
        // The real session closure is invoked after the watch's decode/closed check,
        // modeling a Binder callback which was already admitted before close().
        oldCallback(oldWatch, 100, RuntimeHostEvidence(100, false, false, ""))
        assertSame(accepted, f.evidence())
        // The old ResultReceiver also remains closed at the transport boundary.
        respond(oldIntent, vendor = false, sequence = 101)
        assertSame(accepted, f.evidence())
    }

    @Test fun aSessionChangeRejectsTheOldCallbackBeforeItsWatchIsReplaced() {
        val f = Fixture()
        val watch = f.startWatch()
        respond(f.boundary.latestWatch(), vendor = true, sequence = 1)
        val accepted = f.evidence()
        assertEquals("the current watch must deliver before stale-event checks", true, accepted.vendorIdReady)
        synchronized(f.state.pendingControls) { f.state.advanceControlSession() }
        callback(watch)(watch, 2, RuntimeHostEvidence(100, false, false, ""))
        assertSame("session guard must reject before the next subscription", accepted, f.evidence())
    }

    @Test fun duplicateAndOlderEventsCannotChangeTheLiveSession() {
        val f = Fixture()
        f.startWatch()
        val intent = f.boundary.latestWatch()
        respond(intent, vendor = true, sequence = 2)
        val accepted = f.evidence()
        assertEquals("the current watch must deliver before stale-event checks", true, accepted.vendorIdReady)
        respond(intent, vendor = false, sequence = 2)
        respond(intent, vendor = false, sequence = 1)
        assertSame(accepted, f.evidence())
        respond(intent, vendor = false, sequence = 3)
        assertNotSame(accepted, f.evidence())
        assertEquals(false, f.evidence().vendorIdReady)
    }

    @Test fun aPermissionRevocationAtTheEventBoundaryClearsRuntimeEvidence() {
        val f = Fixture()
        f.startWatch()
        val intent = f.boundary.latestWatch()
        respond(intent, vendor = true, sequence = 1)
        assertEquals(true, f.evidence().vendorIdReady)
        assertTrue("the accepted event supplied a local address", f.state.localMac.isNotEmpty())
        f.boundary.permission = false
        respond(intent, vendor = true, sequence = 2)
        assertNull(f.evidence().vendorIdReady)
        assertNull(f.evidence().preciseRoutingReady)
        assertNull(field(f.session, "runtimeWatch"))
        assertEquals("", f.state.localMac)
    }

    @Suppress("DEPRECATION")
    private fun respond(intent: Intent, vendor: Boolean, sequence: Long? = null, ear: Boolean? = null) {
        val receiver = intent.getParcelableExtra<ResultReceiver>("reply")!!
        val data = Bundle().apply {
            putBoolean("vendor_ready", vendor)
            putBoolean("route_ready", vendor)
            putString("local_address", if (vendor) "12:34:56:78:90:AB" else "")
            ear?.let { putBoolean("ear_playback_ready", it) }
            if (sequence != null) {
                putString("watch", intent.getStringExtra("watch"))
                putLong("sequence", sequence)
            }
        }
        receiver.send(RuntimeHostBridge.SCHEMA, data)
    }

    @Suppress("UNCHECKED_CAST")
    private fun callback(watch: RuntimeHostBridge.Watch) = field(watch, "changed") as
        (RuntimeHostBridge.Watch, Long, RuntimeHostEvidence) -> Unit

    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(target)

    private fun call(target: Any, name: String): Any? = try {
        target.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(target)
    } catch (error: InvocationTargetException) { throw error.targetException }
}
