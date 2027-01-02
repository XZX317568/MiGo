package me.hyperpods.bridge.xposed

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real proxy/Parcel calls, with the service suspended independently of the host main Looper. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class,
    qualifiers = "zh-rCN-w360dp-h640dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class CirculateMainThreadBinderTest {
    private val address = "00:11:22:33:44:55"
    private val nextAddress = "66:77:88:99:AA:BB"
    private lateinit var activity: Activity
    private lateinit var root: LinearLayout
    private val main = Handler(Looper.getMainLooper())
    private val reads = Executors.newSingleThreadExecutor()
    private val gates = mutableListOf<Gate>()
    private val owners = mutableListOf<Any>()
    private val component = ComponentName("me.hyperpods.bridge", "Control")

    private class Gate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        fun block() {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "test gate was not released" }
            returned.countDown()
        }
    }

    private inner class Remote : Binder() {
        val api = IAirPodsControl.Stub.asInterface(this)
        var snapshotGate: Gate? = null
        var writeGate: Gate? = null
        var registrationGate: Gate? = null
        var wiringGate: Gate? = null
        @Volatile var device = address
        @Volatile var session = 7L
        @Volatile var mode = 3
        var writeResult = AirPodsResult.OK
        @Volatile var operation: me.hyperpods.bridge.backend.SharedModeOperation? = null
        val mainCalls = AtomicInteger()
        val unregisters = AtomicInteger()
        val commands = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())
        override fun queryLocalInterface(descriptor: String): android.os.IInterface? = null
        private fun code(name: String) = IAirPodsControl.Stub::class.java.getDeclaredField("TRANSACTION_$name")
            .apply { isAccessible = true }.getInt(null)
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (Looper.myLooper() == Looper.getMainLooper()) mainCalls.incrementAndGet()
            data.enforceInterface(NativeUiSnapshotTransaction.DESCRIPTOR)
            val out = requireNotNull(reply)
            when (code) {
                NativeUiSnapshotTransaction.CODE -> {
                    // Freeze the observation before blocking, so a late old result is genuine.
                    val snapshot = ControlUiSnapshot(session, 1L, device, true, 0,
                        textValues = mapOf("model_number" to "A3049"), intValues = mapOf("noise_mode" to mode))
                    val value = ControlUiSnapshotCodec.encode(operation?.append(snapshot) ?: snapshot)
                    snapshotGate?.also { snapshotGate = null }?.block()
                    out.writeNoException(); out.writeInt(1); value.writeToParcel(out, 0)
                }
                code("setExtendedConfigJson") -> {
                    val command = JSONObject(requireNotNull(data.readString()))
                    writeGate?.also { writeGate = null }?.block()
                    commands.add(command)
                    out.writeNoException(); out.writeInt(writeResult)
                }
                code("registerCallback") -> {
                    data.readStrongBinder()
                    registrationGate?.also { registrationGate = null }?.block()
                    out.writeNoException()
                }
                code("unregisterCallback") -> { unregisters.incrementAndGet(); data.readStrongBinder(); out.writeNoException() }
                code("reportHostWiring") -> {
                    data.readInt(); data.readString()
                    wiringGate?.also { wiringGate = null }?.block()
                    out.writeNoException(); out.writeInt(1)
                }
                else -> return false
            }
            return true
        }
    }
    private class Host(base: Context) : ContextWrapper(base) {
        val connections = mutableListOf<ServiceConnection>()
        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            connections.add(connection); return true
        }
        override fun unbindService(connection: ServiceConnection) = Unit
    }
    private class Properties(private val address: String) {
        fun getString(key: String, default: String) = if (key == "bluetooth_mac") address else default
    }
    private class Device(@JvmField val deviceProperties: Properties)
    private fun field(name: String) = CirculateInjector::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun call(name: String, vararg args: Any?) = CirculateInjector::class.java.declaredMethods
        .single { it.name == name }.apply { isAccessible = true }.invoke(CirculateInjector, *args)
    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun target(view: View, api: IAirPodsControl, address: String = this.address) {
        val owner = xe.t(view, Device(Properties(address)))
        // Bind only the ROM identity; standalone artwork IPC is outside this injector's scope.
        owners.add(owner); NativeHubArt.refresh(view, owner, null)
        assertEquals(address, NativeHubArt.targetAddress(view))
    }
    private fun attach(view: View = root): Any? {
        assertTrue("test card must be visible: attached=${view.isAttachedToWindow} shown=${view.isShown} window=${view.windowVisibility}",
            view.isAttachedToWindow && view.isShown && view.windowVisibility == View.VISIBLE)
        assertTrue(SystemEnhancementGate.isEnabled(view.context))
        assertNotNull(DeviceSupport.enhancedLease(NativeHubArt.targetAddress(view)))
        return call("attachTo", view, view.context, "blocked-binder-replay")
    }
    private fun cells(view: View = root) = HubNoiseRow.modeCells(view as LinearLayout)
    private fun showWindow() {
        // A MiLink Service addView window is visible independently of an Activity's lifecycle.
        val info = View::class.java.getDeclaredField("mAttachInfo").apply { isAccessible = true }.get(root)
        info.javaClass.getDeclaredField("mWindowVisibility").apply { isAccessible = true }.setInt(info, View.VISIBLE)
    }
    private fun settle(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (!condition() && System.nanoTime() < until) { idle(100); Thread.sleep(5) }
        idle()
        val trace = NativeHubTrace::class.java.getDeclaredField("seen").apply { isAccessible = true }.get(NativeHubTrace)
        assertTrue("background delivery did not settle: $trace", condition())
    }

    @Before fun setup() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        activity = controller.get()
        root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(activity).apply { text = "音量" })
            addView(TextView(activity).apply { text = "噪声控制" })
            listOf("通透", "降噪", "关闭").forEach { label ->
                addView(TextView(activity).apply { text = label; isClickable = true })
            }
            addView(TextView(activity).apply { text = "更多设置"; isClickable = true })
        }
        activity.setContentView(root)
        controller.visible()
        SystemEnhancementGateFixture.enable(activity)
        SupportLeaseFixture.resetHost(); SupportLeaseFixture.grant(address)
        field("control").set(null, null); field("activeBinding").set(null, null)
        field("pushRegistered").setBoolean(null, false)
        field("callbackRegisteredOn").set(null, null); field("lastWiringReport").set(null, null)
        field("peerSnapshotReader").set(null, NativeUiSnapshotReader(
            { task, ms -> main.postDelayed(task, ms); Unit }, { reads.execute(it) }, { main.post(it); Unit }))
        idle(1600)
        activity.window.decorView.visibility = View.VISIBLE
        showWindow()
        assertTrue(SystemEnhancementGate.enabled())
    }
    @After fun cleanup() {
        gates.forEach { it.release.countDown() }
        reads.shutdown(); assertTrue(reads.awaitTermination(5, TimeUnit.SECONDS))
        call("withdraw", root)
        activity.setContentView(View(activity)); activity.finish()
        idle(200)
        field("control").set(null, null); field("activeBinding").set(null, null)
        field("peerSnapshotReader").set(null, NativeUiSnapshotReader.shared)
        field("handler").get(null).let { (it as Handler).removeCallbacksAndMessages(null) }
    }

    /** The watchdog releases a red implementation instead of hanging the entire test JVM. */
    private fun remainsResponsive(gate: Gate, action: () -> Unit) {
        gates.add(gate)
        val next = CountDownLatch(1)
        val releasedEarly = AtomicBoolean(false)
        val watchdog = Thread {
            if (gate.entered.await(3, TimeUnit.SECONDS) && !next.await(750, TimeUnit.MILLISECONDS)) {
                releasedEarly.set(true); gate.release.countDown()
            }
        }.apply { start() }
        main.post(action); main.post { next.countDown() }
        idle(100)
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (gate.entered.count != 0L && System.nanoTime() < until) { idle(80); Thread.sleep(5) }
        assertTrue("the fake Binder boundary must actually be exercised", gate.entered.await(3, TimeUnit.SECONDS))
        watchdog.join(4000)
        assertFalse("host main Looper waited for Binder before executing its next task", releasedEarly.get())
        assertEquals(0L, next.count)
        assertEquals("Binder must still be blocked when the next main task ran", 1L, gate.release.count)
    }
    private fun admit(remote: Remote) {
        field("control").set(null, remote.api); target(root, remote.api)
        assertNotNull(DeviceSupport.enhancedLease(address))
        val probe = reads.submit<ControlUiSnapshot> { NativeUiSnapshotTransaction.read(remote.api) }.get(3, TimeUnit.SECONDS)
        assertEquals(address, probe.deviceAddress)
        attach(); settle { cells().map { it.first } == listOf("通透", "自适应", "降噪") }
    }

    @Test fun windowAdmissionDoesNotWaitForSnapshotAndClosedWindowRejectsLateCapture() {
        val remote = Remote(); field("control").set(null, remote.api); target(root, remote.api)
        val gate = Gate(); remote.snapshotGate = gate
        remainsResponsive(gate) { attach() }
        assertEquals(listOf("通透", "降噪", "关闭"), cells().map { it.first })
        activity.setContentView(View(activity)); call("withdraw", root)
        gate.release.countDown(); settle { gate.returned.count == 0L }
        assertEquals("a closed card must retain its native row", listOf("通透", "降噪", "关闭"), cells().map { it.first })
        assertEquals(0, remote.mainCalls.get())
    }

    @Test fun heartbeatDoesNotWaitAndOldSnapshotCannotPaintAnotherDevice() {
        val remote = Remote(); admit(remote)
        remote.mode = 1
        val gate = Gate(); remote.snapshotGate = gate
        remainsResponsive(gate) { call("mirrorAllRoots") }
        call("withdraw", root)
        SupportLeaseFixture.grant(nextAddress, session = 8)
        remote.device = nextAddress; remote.session = 8; remote.mode = 2
        target(root, remote.api, nextAddress); attach()
        gate.release.countDown()
        settle { cells().first().second.isSelected }
        assertFalse("old ANC capture cannot select the new headset's ANC cell", cells().last().second.isSelected)
        assertEquals(0, remote.mainCalls.get())
    }

    @Test fun blockedModeWriteIsPendingAndLateFailureCannotChangeReopenedCard() {
        val remote = Remote(); admit(remote)
        val gate = Gate(); remote.writeGate = gate; remote.writeResult = AirPodsResult.ERR_PROTOCOL
        remainsResponsive(gate) { cells().last().second.performClick() }
        assertNotNull("a blocked send is pending, not success", androidx.core.view.ViewCompat.getStateDescription(cells().last().second))
        call("withdraw", root)
        activity.setContentView(View(activity)); activity.setContentView(root)
        showWindow()
        remote.mode = 2; attach(); settle { cells().first().second.isSelected }
        val reopened = cells().first().second
        gate.release.countDown(); settle { remote.commands.size == 1 }
        assertTrue(reopened.isSelected); assertFalse(cells().last().second.isSelected)
        assertNull(androidx.core.view.ViewCompat.getStateDescription(reopened))
        assertEquals(0, remote.mainCalls.get())
    }

    @Test fun callbackRegistrationDoesNotWaitAndRetiredResultCannotRegisterNewChannel() {
        val host = Host(activity); val remote = Remote()
        call("ensureControl", host)
        val connection = host.connections.single()
        val gate = Gate(); remote.registrationGate = gate
        remainsResponsive(gate) { connection.onServiceConnected(component, remote) }
        connection.onBindingDied(component)
        val fresh = Remote(); call("ensureControl", host)
        host.connections.last().onServiceConnected(component, fresh)
        gate.release.countDown()
        settle { field("pushRegistered").getBoolean(null) }
        assertSame(fresh.api.asBinder(), (field("callbackRegisteredOn").get(null) as IAirPodsControl).asBinder())
        assertEquals(0, remote.mainCalls.get()); assertEquals(0, fresh.mainCalls.get())
    }

    @Test fun wiringReportDoesNotWaitForBinder() {
        val remote = Remote(); field("control").set(null, remote.api); target(root, remote.api)
        val gate = Gate(); remote.wiringGate = gate
        remainsResponsive(gate) { attach() }
        gate.release.countDown(); settle { gate.returned.count == 0L }
        assertEquals(0, remote.mainCalls.get())
    }

    @Test fun normalClickStillSendsExactlyOneScopedCommand() {
        val remote = Remote(); admit(remote)
        cells().last().second.performClick()
        settle { remote.commands.size == 1 }
        val edit = remote.commands.single()
        assertEquals("hyperpods.mode.v1", edit.getString("schema"))
        assertEquals(address, edit.getString("address")); assertEquals(7L, edit.getLong("session"))
        assertEquals(1, edit.getInt("mode")); assertFalse(edit.getBoolean("retry"))
        assertTrue(edit.getString("token").isNotBlank())
        idle(2200); assertEquals(1, remote.commands.size)
        assertEquals(0, remote.mainCalls.get())
    }

    @Test fun blockedClickCaptureCannotRenewItsCommandIntoAnotherHeadset() {
        val remote = Remote(); admit(remote)
        val gate = Gate(); remote.snapshotGate = gate
        remainsResponsive(gate) { cells().last().second.performClick() }
        call("withdraw", root)
        SupportLeaseFixture.grant(nextAddress, session = 8)
        remote.device = nextAddress; remote.session = 8; remote.mode = 2
        target(root, remote.api, nextAddress); attach()
        gate.release.countDown()
        settle { cells().first().second.isSelected }
        assertTrue("a stale capture must not dispatch a renewed scoped command", remote.commands.isEmpty())
        assertEquals(0, remote.mainCalls.get())
    }

    @Test fun unknownWriteOutcomeExpiresFeedbackWithoutRetryingOrClaimingSuccess() {
        val remote = Remote(); admit(remote)
        val gate = Gate(); remote.writeGate = gate
        remainsResponsive(gate) { cells().last().second.performClick() }
        val reading = Gate(); remote.snapshotGate = reading
        remainsResponsive(reading) { call("mirrorAllRoots") }
        idle(8100)
        assertNull("a stuck write must not leave permanent pending feedback",
            androidx.core.view.ViewCompat.getStateDescription(cells().last().second))
        assertTrue("a timeout is not permission to retry an unknown write outcome", remote.commands.isEmpty())
        assertTrue("even a blocked read channel must restore the last authenticated physical mode", cells()[1].second.isSelected)
        assertFalse(cells().last().second.isSelected)
        reading.release.countDown(); gate.release.countDown()
        settle { remote.commands.size == 1 && cells()[1].second.isSelected }
        assertTrue(cells()[1].second.isSelected)
        idle(3000); assertEquals(1, remote.commands.size)
        assertEquals(0, remote.mainCalls.get())
    }

    @Test fun aBlockedRegistrationBoundsTheQueueAndNeverRunsRejectedWorkOnMain() {
        val host = Host(activity); val remote = Remote()
        call("ensureControl", host)
        val connection = host.connections.single()
        val gate = Gate(); remote.registrationGate = gate
        remainsResponsive(gate) { connection.onServiceConnected(component, remote) }
        val peers = List(20) { Remote() }
        peers.forEach { connection.onServiceConnected(component, it) }
        val executor = field("binderExecutor").get(null) as java.util.concurrent.ThreadPoolExecutor
        assertEquals(1, executor.poolSize)
        assertEquals(8, executor.queue.size)
        assertFalse("queue rejection cannot pretend push registration succeeded", field("pushRegistered").getBoolean(null))
        val next = AtomicBoolean(false)
        main.post { next.set(true) }; idle(); assertTrue(next.get())
        gate.release.countDown()
        settle { remote.unregisters.get() == 1 && executor.queue.isEmpty() && executor.activeCount == 0 }
        assertEquals(0, remote.mainCalls.get()); peers.forEach { assertEquals(0, it.mainCalls.get()) }
    }

    @Test fun samePhysicalBinderReconnectDoesNotUnregisterItsNewProxy() {
        val host = Host(activity); val remote = Remote()
        call("ensureControl", host)
        val connection = host.connections.single()
        val gate = Gate(); remote.registrationGate = gate
        remainsResponsive(gate) { connection.onServiceConnected(component, remote) }
        connection.onServiceDisconnected(component)
        connection.onServiceConnected(component, remote) // A new AIDL proxy, same callback slot.
        gate.release.countDown()
        settle { field("pushRegistered").getBoolean(null) }
        assertEquals("the new proxy must keep the shared physical registration", 0, remote.unregisters.get())
        assertEquals(0, remote.mainCalls.get())
    }

    @Test fun olderSharedOperationCannotUndoANewerTapWaitingBehindABlockedWrite() {
        val remote = Remote(); admit(remote)
        val gate = Gate(); remote.writeGate = gate
        remainsResponsive(gate) { cells().last().second.performClick() }
        cells()[1].second.performClick()
        remote.operation = me.hyperpods.bridge.backend.SharedModeOperation(1, "older-flight", 1,
            "sent", 7, address)
        call("mirrorAllRoots")
        settle {
            val read = (field("admissionReads").get(null) as Map<*, *>)[root]
            val snapshot = read?.javaClass?.getDeclaredMethod("getSnapshot")?.apply { isAccessible = true }
                ?.invoke(read) as? ControlUiSnapshot
            me.hyperpods.bridge.backend.SharedModeOperation.from(snapshot)?.token == "older-flight"
        }
        assertTrue("the latest tap remains selected while its dispatch is pending", cells()[1].second.isSelected)
        assertFalse(cells().last().second.isSelected)
        assertNotNull(androidx.core.view.ViewCompat.getStateDescription(cells()[1].second))
        gate.release.countDown(); settle { remote.commands.size == 2 }
        assertEquals(listOf(1, 3), remote.commands.map { it.getInt("mode") })
        assertEquals(0, remote.mainCalls.get())
    }
}
