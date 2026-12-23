package me.hyperpods.bridge.xposed

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.protocol.DeviceSupportChannel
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
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsControllerLifecycleReplayTest {
    class HostActivity : Activity() {
        private val services by lazy { object : android.content.ContextWrapper(super.getApplicationContext()) {
            override fun startForegroundService(intent: Intent) = intent.component
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int) = true
            override fun unbindService(connection: ServiceConnection) = Unit
        } }
        override fun getApplicationContext(): android.content.Context = services
    }
    private val owner = Robolectric.buildActivity(HostActivity::class.java)
    private lateinit var activity: Activity
    private val timers = ArrayDeque<Runnable>()
    private val workers = ArrayDeque<Runnable>()
    private val deliveries = ArrayDeque<Runnable>()
    private val reader = NativeUiSnapshotReader({ task, _ -> timers.add(task) },
        { workers.add(it) }, { deliveries.add(it) })
    private val api = Api()
    private var sequence = 0L

    // Real AncController has mActivity and view fields, but no direct device address.
    open class Host(val mActivity: Activity) {
        private fun cell(label: Int) = LinearLayout(mActivity).apply {
            addView(android.widget.ImageView(mActivity))
            addView(TextView(mActivity).apply { setText(label) })
        }
        val mAncOff = cell(R.string.mode_off)
        val mAncOn = cell(R.string.mode_anc)
        val mAncTransparent = cell(R.string.mode_transparency)
        val row = LinearLayout(mActivity).apply {
            addView(mAncOff); addView(mAncOn); addView(mAncTransparent)
        }
    }
    class ConflictingHost(activity: Activity) : Host(activity) { val mAddress = OTHER }
    class InitializingHost(val mActivity: Activity) {
        var mAncOff: View? = null
        var mAncOn: View? = null
        var mAncTransparent: View? = null
    }

    private fun set(name: String, value: Any?) = SettingsInjector::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(SettingsInjector, value)
    private fun get(name: String): Any? = SettingsInjector::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(SettingsInjector)
    private fun observe(host: Any) = SettingsInjector::class.java.getDeclaredMethod("observeController", Any::class.java)
        .apply { isAccessible = true }.invoke(SettingsInjector, host)
    private fun worker(action: () -> Unit) {
        val task = java.util.concurrent.FutureTask { action() }
        Thread(task, "native-controller-worker").apply { start(); join(5000); check(!isAlive) }
        task.get()
    }
    private fun attach(host: Host) { activity.setContentView(host.row); shadowOf(Looper.getMainLooper()).idle() }
    private fun connect() {
        set("bindingActive", true)
        (get("connection") as ServiceConnection).onServiceConnected(null, api.asBinder())
    }
    private fun drain() {
        var count = 0
        while (timers.isNotEmpty()) {
            check(count++ < 10)
            timers.removeFirst().run()
            while (workers.isNotEmpty()) Thread(workers.removeFirst(), "controller-read").apply { start(); join(5000); check(!isAlive) }
            while (deliveries.isNotEmpty()) deliveries.removeFirst().run()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    private fun publish(session: Long = 1, model: String = "A3049") {
        val now = SystemClock.elapsedRealtime()
        RuntimeEnvironment.getApplication().sendBroadcast(Intent(DeviceSupportChannel.ACTION)
            .putExtra("address", ADDRESS).putExtra("model", model).putExtra("session", session)
            .putExtra("active", true).putExtra("publisher", 99L).putExtra("sequence", ++sequence)
            .putExtra("sent", now).putExtra("lease_at", now), DeviceSupportChannel.PERMISSION)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(session, DeviceSupport.lease(ADDRESS)?.session)
    }
    private fun adaptive(host: Host): View? = descendants(host.row).firstOrNull {
        it.tag == "hyperpods_native_adaptive_v2"
    }
    private fun descendants(v: View): List<View> = listOf(v) + if (v is ViewGroup)
        (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
    private fun assertReady(host: Host) {
        assertNotNull("real controller receives Adaptive", adaptive(host))
        assertEquals(NoiseMode.TRANSPARENCY, SettingsInjector.currentDisplayNoiseMode())
        assertEquals("passive admission/render never writes", 0, api.writes)
        assertEquals(3, get("lastUiAncCode"))
    }

    @Before fun setup() {
        SupportLeaseFixture.resetHost()
        // Each Robolectric application owns a fresh receiver table; Kotlin objects may survive it.
        DeviceSupport::class.java.getDeclaredField("installed").apply { isAccessible = true }.setBoolean(DeviceSupport, false)
        DeviceSupport::class.java.getDeclaredField("lastActive").apply { isAccessible = true }.set(DeviceSupport, null)
        activity = owner.setup().get()
        SystemEnhancementGateFixture.enable(activity)
        activity.intent = Intent().putExtra("address", ADDRESS)
        set("snapshotReader", reader)
        SettingsInjector.trackPageActivity(activity)
    }
    @After fun close() {
        SettingsInjector.releasePageForActivity(activity)
        set("snapshotReader", NativeUiSnapshotReader.shared)
        owner.close()
    }

    @Test fun activityOnlyControllerRendersFromTheProductionObservationEntry() {
        publish()
        val host = Host(activity); attach(host); observe(host)
        connect(); drain(); assertReady(host)
    }
    @Test fun workerObservationCannotMutatePageOwnershipBeforeMainDrains() {
        publish()
        val host = Host(activity); attach(host)
        val before = (get("pageControllers") as Map<*, *>).toMap()
        worker { observe(host) }
        assertNull("worker must not publish a controller", get("lastControllerRef"))
        assertEquals("worker must not change page maps", before, (get("pageControllers") as Map<*, *>).toMap())
        shadowOf(Looper.getMainLooper()).idle()
        connect(); drain(); assertReady(host)
    }
    @Test fun queuedOldControllerCannotWithdrawTheAttachedReplacement() {
        publish()
        val old = Host(activity); attach(old); observe(old); connect(); drain(); assertReady(old)
        val next = Host(activity)
        activity.setContentView(next.row)
        worker { observe(old) }
        observe(next)
        shadowOf(Looper.getMainLooper()).idle(); drain()
        assertReady(next); assertNull(adaptive(old))
    }
    @Test fun twoQueuedObservationsSurviveWithdrawalAndKeepTheAttachedCandidate() {
        publish()
        val old = Host(activity)
        val next = Host(activity); attach(next)
        worker { observe(old); observe(next) }
        shadowOf(Looper.getMainLooper()).idle()
        connect(); drain(); assertReady(next); assertNull(adaptive(old))
    }
    @Test fun nativeParcelableAndAddressExtrasMustAgree() {
        val device = android.bluetooth.BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDRESS)
        activity.intent = Intent().putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra("BLUETOOTHADDRESS", ADDRESS)
        publish()
        val host = Host(activity); attach(host); observe(host); connect(); drain(); assertReady(host)
        activity.intent.putExtra("BLUETOOTHADDRESS", OTHER)
        val conflict = Host(activity); attach(conflict); observe(conflict)
        publish(); drain(); assertNull(adaptive(conflict)); assertEquals(0, api.writes)
    }
    @Test fun lateSupportRecoversAfterSnapshotAndFiniteLifecycleRetries() {
        val host = Host(activity); attach(host); observe(host)
        connect(); drain()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertNull(adaptive(host))
        publish(); drain(); assertReady(host)
    }
    @Test fun lateSnapshotRecoversAfterSupport() {
        val host = Host(activity); attach(host); observe(host)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        publish(); assertNull(adaptive(host))
        connect(); drain(); assertReady(host)
    }
    @Test fun constructorBeforePageResumeRetainsItsCandidateUntilThePageOwnsIt() {
        SettingsInjector.releasePageForActivity(activity)
        val host = Host(activity); attach(host); observe(host)
        publish()
        assertNull(adaptive(host))
        assertNull(get("lastControllerRef"))
        SettingsInjector.trackPageActivity(activity)
        connect(); drain(); assertReady(host)
    }
    @Test fun backgroundConstructorBeforeViewInitializationRecoversOnNativeUpdate() {
        SettingsInjector.releasePageForActivity(activity)
        val candidate = InitializingHost(activity)
        worker { observe(candidate) }
        shadowOf(Looper.getMainLooper()).idle()
        publish()
        assertNull(get("lastControllerRef"))
        SettingsInjector.trackPageActivity(activity)
        connect(); drain()
        assertEquals(-1, get("lastUiAncCode"))
        val host = Host(activity); attach(host)
        candidate.mAncOff = host.mAncOff
        candidate.mAncOn = host.mAncOn
        candidate.mAncTransparent = host.mAncTransparent
        worker { observe(candidate) }
        shadowOf(Looper.getMainLooper()).idle(); drain(); assertReady(host)
    }
    @Test fun oldActivityCallbackCannotTakeOverTheResumedPage() {
        publish()
        val old = Host(activity); attach(old); observe(old); connect(); drain(); assertReady(old)
        val nextOwner = Robolectric.buildActivity(HostActivity::class.java)
        val nextActivity = nextOwner.setup().get().apply { intent = Intent().putExtra("address", ADDRESS) }
        try {
            val next = Host(nextActivity)
            nextActivity.setContentView(next.row)
            shadowOf(Looper.getMainLooper()).idle()
            observe(next)
            assertNull(adaptive(next))
            SettingsInjector.trackPageActivity(nextActivity)
            drain(); assertReady(next); assertNull(adaptive(old))
            worker { observe(old) }
            SettingsInjector.releasePageForActivity(activity)
            publish(); drain()
            assertReady(next); assertNull(adaptive(old))
            old.mAncOff.performClick(); assertEquals(0, api.writes)
        } finally {
            SettingsInjector.releasePageForActivity(nextActivity)
            nextOwner.close()
        }
    }
    @Test fun conflictingOrAmbiguousTargetsKeepNativeRows() {
        publish()
        val conflict = ConflictingHost(activity); attach(conflict); observe(conflict)
        connect(); drain(); assertNull(adaptive(conflict))
        activity.intent.putExtra("other", OTHER)
        val ambiguous = Host(activity); attach(ambiguous); observe(ambiguous)
        publish(); drain(); assertNull(adaptive(ambiguous)); assertEquals(0, api.writes)
    }
    @Test fun replacementAndDetachedControllersCannotReauthorizeOnNewSession() {
        publish()
        val old = Host(activity); attach(old); observe(old); connect(); drain(); assertReady(old)
        val next = Host(activity); attach(next); observe(next)
        api.session = 2
        publish(session = 2); drain(); assertReady(next)
        observe(old)
        SettingsInjector::class.java.getDeclaredMethod("injectAdaptiveFromController", Any::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(SettingsInjector, old, true)
        assertNull(adaptive(old)); assertReady(next)
        old.mAncOff.performClick(); assertEquals(0, api.writes)
    }
    @Test fun releasedPageIgnoresSupportAndQueuedSnapshots() {
        val host = Host(activity); attach(host); observe(host); connect()
        SettingsInjector.releasePageForActivity(activity)
        publish(); drain(); assertNull(adaptive(host)); assertEquals(0, api.writes)
    }
    @Test fun proOneKeepsThreeNativeModes() {
        api.model = "A2084"; publish(model = api.model)
        val host = Host(activity); attach(host); observe(host); connect(); drain()
        assertNull(adaptive(host)); assertEquals(3, host.row.childCount); assertEquals(0, api.writes)
    }
    @Test fun mismatchedSnapshotCannotGrantTheCurrentController() {
        publish(session = 2)
        val host = Host(activity); attach(host); observe(host); connect(); drain()
        assertNull(adaptive(host)); assertEquals(0, api.writes)
        api.session = 2
        (get("snapshotSubscription") as NativeUiSnapshotReader.Subscription).request()
        drain(); assertReady(host)
    }

    private class Api : IAirPodsControl.Default() {
        var session = 1L
        var model = "A3049"
        var writes = 0
        private val binder = Binder().apply { attachInterface(this@Api, NativeUiSnapshotTransaction.DESCRIPTOR) }
        override fun asBinder() = binder
        override fun getUiSnapshot() = ControlUiSnapshotCodec.encode(ControlUiSnapshot(session,
            SystemClock.elapsedRealtime(), ADDRESS, true, 0,
            mapOf("model_number" to model, "status" to "ready"),
            intValues = mapOf("noise_mode" to NoiseMode.TRANSPARENCY, "adaptive_strength" to 50),
            toggles = mapOf("allow_off" to true)))
        override fun setNoiseMode(mode: Int): Int { writes++; return 0 }
        override fun setAdaptiveAncStrength(value: Int): Int { writes++; return 0 }
        override fun requestConnect(): Int { writes++; return 0 }
    }
    companion object {
        private const val ADDRESS = "00:11:22:33:44:55"
        private const val OTHER = "00:11:22:33:44:66"
    }
}
