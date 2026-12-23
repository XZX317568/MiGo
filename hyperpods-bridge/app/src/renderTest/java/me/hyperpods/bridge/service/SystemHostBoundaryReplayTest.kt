package me.hyperpods.bridge.service

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.os.Looper
import java.time.Duration
import android.os.Parcel
import java.lang.reflect.Proxy
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.protocol.LidIdentity
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.protocol.FastConnectBattery
import me.hyperpods.bridge.protocol.SecurityCenterBatteryFeed
import me.hyperpods.bridge.protocol.BatteryFeedContract
import me.hyperpods.bridge.protocol.BatteryPublishDecision
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.ui.NativeHubLauncher
import me.hyperpods.bridge.widget.BatterySnapshotStore
import org.robolectric.util.ReflectionHelpers
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder

/** Real service Stub transactions with distinct installed package identities, no radio or real keys. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SystemHostBoundaryReplayTest {
    @After fun resetCaller() = ShadowBinder.reset()

    @Test fun anOrdinaryPackageUsingTheHubNameCannotReadTheUsersDeviceOrStartControl() {
        Fixture().use { f ->
            f.installHub(0)
            ShadowBinder.setCallingUid(HUB_UID)
            assertTrue(runCatching { f.readName() }.exceptionOrNull() is SecurityException)
            assertEquals(0, f.creates)
            assertFalse(f.api.isBridgeStarted)
        }
    }

    @Test fun theSystemHubRetainsItsExistingControlAndDataContract() {
        Fixture().use { f ->
            f.installHub(ApplicationInfo.FLAG_SYSTEM)
            ShadowBinder.setCallingUid(HUB_UID)
            assertEquals("Fixture AirPods", f.readName())
            assertEquals(1, f.creates)
        }
    }

    @Test fun anUpdatedSystemHubRetainsItsExistingControlAndDataContract() {
        Fixture().use { f ->
            f.installHub(ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)
            ShadowBinder.setCallingUid(HUB_UID)
            assertEquals("Fixture AirPods", f.readName())
            assertEquals(1, f.creates)
        }
    }

    @Test fun aPreviousHostUidCannotStayTrustedAfterAnOrdinaryPackageTakesItsPlace() {
        Fixture().use { f ->
            f.installHub(ApplicationInfo.FLAG_SYSTEM)
            ShadowBinder.setCallingUid(HUB_UID)
            assertEquals("Fixture AirPods", f.readName())
            // Model package removal/replacement while this already-bound service remains alive.
            shadowOf(f.service.packageManager).removePackage(HOST)
            f.installHub(0)
            assertTrue(runCatching { f.readName() }.exceptionOrNull() is SecurityException)
        }
    }

    @Test fun pairedIdentityBroadcastRequiresTheRealHostsPlatformReceiverPermission() {
        val app = RuntimeEnvironment.getApplication()
        val deliveries = mutableListOf<Pair<Intent, String?>>()
        val context = object : ContextWrapper(app) {
            override fun sendBroadcast(intent: Intent) { deliveries += Intent(intent) to null }
            override fun sendBroadcast(intent: Intent, receiverPermission: String?) {
                deliveries += Intent(intent) to receiverPermission
            }
        }
        val fixtureKey = ByteArray(16) { it.toByte() }
        LidIdentity.publish(context, "AA:BB:CC:DD:EE:10", fixtureKey)
        val delivered = deliveries.single()
        assertEquals(LidIdentity.HOST, delivered.first.`package`)
        assertEquals(Manifest.permission.BLUETOOTH_PRIVILEGED, delivered.second)
        assertEquals("AA:BB:CC:DD:EE:10", delivered.first.getStringExtra(LidIdentity.EXTRA_ADDRESS))
        assertArrayEquals(fixtureKey, LidIdentity.key(delivered.first.getStringExtra(LidIdentity.EXTRA_KEY)))
    }

    @Test fun coreUidReadsNeverResolveExtraHostPackages() {
        Fixture().use { f ->
            var lookups = 0
            val original = f.service.baseContext
            ReflectionHelpers.setField(f.service, "mBase", object : ContextWrapper(original) {
                override fun getPackageManager(): PackageManager {
                    lookups++
                    return original.packageManager
                }
            })
            for (uid in listOf(android.os.Process.myUid(), 0, 1000, 1002)) {
                ShadowBinder.setCallingUid(uid)
                assertEquals("Fixture AirPods", f.readName())
            }
            assertEquals("ordinary reads by already trusted core UIDs need no PM lookup", 0, lookups)
        }
    }

    @Test fun widgetReportsRequireCurrentSystemProvenanceAndKeepUpdatedHostsWorking() {
        val app = RuntimeEnvironment.getApplication()
        android.provider.Settings.Global.putInt(app.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT, 1)
        HostCapabilityEvidence.invalidate(app)
        val endpoint = HostEvidenceProvider().apply {
            attachInfo(app, ProviderInfo().apply { authority = "fixture.host-evidence" })
        }
        val report = Bundle().apply {
            putBoolean("wired", true)
            putLong("observed", SystemClock.elapsedRealtime())
            putString(HostEvidenceReport.MODULE_VERSION, HostEvidenceReport.MODULE_IDENTITY)
        }
        ShadowBinder.setCallingUid(HUB_UID)
        for (flags in listOf(0, ApplicationInfo.FLAG_SYSTEM, ApplicationInfo.FLAG_UPDATED_SYSTEM_APP, 0)) {
            install(app, "com.miui.securitycenter", flags)
            val result = runCatching { endpoint.call("report_widget", null, report) }
            if (flags == 0) assertTrue(result.exceptionOrNull() is SecurityException)
            else assertEquals(true, result.getOrThrow()?.getBoolean("stored"))
        }
    }

    @Test fun deviceAndBatteryPublishersSkipOrdinaryNamesAndRecheckAfterReplacement() {
        val app = RuntimeEnvironment.getApplication()
        me.hyperpods.bridge.xposed.SupportLeaseFixture.resetPublisher(app)
        FastConnectBattery.forget()
        val recorder = Recorder(app)
        val targets = listOf("com.android.bluetooth", "com.google.android.bluetooth", "com.xiaomi.bluetooth",
            "com.android.settings", "com.miui.securitycenter", "com.milink.service")
        targets.forEach { install(app, it, 0) }
        install(app, "com.android.bluetooth", ApplicationInfo.FLAG_SYSTEM)
        install(app, "com.xiaomi.bluetooth", ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)
        val address = "AA:BB:CC:DD:EE:20"
        DeviceSupportChannel.publish(recorder, address, "A3049", 11, true)
        val token = requireNotNull(DeviceSupportChannel.token(address))
        assertEquals(BatteryPublishDecision.SENT, FastConnectBattery.publish(recorder, address,
            20, 30, 40, false, false, false, modelNumber = "A3049", support = token))
        SecurityCenterBatteryFeed.publish(recorder, address, 20, 30, 40, support = token)
        val valid = setOf("com.android.bluetooth", "com.xiaomi.bluetooth")
        for (action in listOf(DeviceSupportChannel.ACTION, FastConnectBattery.ACTION, BatteryFeedContract.ACTION)) {
            assertEquals(action, valid, recorder.sent.filter { it.action == action }.map { it.`package` }.toSet())
        }
        assertTrue(recorder.sent.all { it.getStringExtra("address") == address })
        assertTrue("system hosts keep their receiver-side sender permission contract", recorder.permissions.all { it == null })

        // Same package/UID is now ordinary; replay, forced battery push and cleanup must recheck it.
        install(app, "com.xiaomi.bluetooth", 0)
        recorder.sent.clear()
        DeviceSupportChannel.replay(recorder)
        FastConnectBattery.publish(recorder, address, 20, 30, 40, false, false, false,
            force = true, modelNumber = "A3049", support = token)
        SecurityCenterBatteryFeed.clear(recorder, address, token)
        DeviceSupportChannel.invalidate(recorder, address)
        assertTrue(recorder.sent.isNotEmpty())
        assertTrue(recorder.sent.all { it.`package` == "com.android.bluetooth" })
    }

    @Test fun noTrustedBatteryHostDoesNotClaimSendOrConsumeTheNextValidPublication() {
        val app = RuntimeEnvironment.getApplication()
        me.hyperpods.bridge.xposed.SupportLeaseFixture.resetPublisher(app)
        FastConnectBattery.forget()
        val recorder = Recorder(app)
        FastConnectBattery.HOSTS.forEach { install(app, it, 0) }
        val address = "AA:BB:CC:DD:EE:21"
        DeviceSupportChannel.publish(recorder, address, "A3049", 12, true)
        val token = requireNotNull(DeviceSupportChannel.token(address))
        fun publish() = FastConnectBattery.publish(recorder, address, 20, 30, 40,
            false, false, false, modelNumber = "A3049", support = token)
        assertEquals(BatteryPublishDecision.FAILED, publish())
        assertTrue(recorder.sent.none { it.action == FastConnectBattery.ACTION })
        install(app, "com.xiaomi.bluetooth", ApplicationInfo.FLAG_SYSTEM)
        assertEquals(BatteryPublishDecision.SENT, publish())
        assertEquals(1, recorder.sent.count { it.action == FastConnectBattery.ACTION })
    }

    @Test fun chargingPublisherRequiresTheCurrentSystemSettingsHost() {
        val app = RuntimeEnvironment.getApplication()
        me.hyperpods.bridge.xposed.SupportLeaseFixture.resetPublisher(app)
        Fixture().use { f ->
            val address = "AA:BB:CC:DD:EE:22"
            val now = SystemClock.elapsedRealtime()
            DeviceSupportChannel.publish(app, address, "A3049", 13, true)
            val snapshot = ControlUiSnapshot(13, now, address, true, 0,
                mapOf("model_number" to "A3049", "battery_reading_at" to now.toString()),
                mapOf("battery_left_charging" to true))
            val publish = f.service.javaClass.getDeclaredMethod("publishChargingState", ControlUiSnapshot::class.java)
                .apply { isAccessible = true }
            fun count() = shadowOf(app).broadcastIntents.count { it.action == AirPodsControlService.ACTION_CHARGING_STATE }
            install(app, "com.android.settings", 0)
            val before = count()
            publish.invoke(f.service, snapshot)
            assertEquals(before, count())
            install(app, "com.android.settings", ApplicationInfo.FLAG_SYSTEM)
            publish.invoke(f.service, snapshot)
            assertEquals(before + 1, count())
            install(app, "com.android.settings", 0)
            publish.invoke(f.service, snapshot)
            assertEquals(before + 1, count())
        }
    }

    @Test fun changedHubUidRevokesThePreviousBinderCallerAndAcceptsTheCurrentOne() {
        Fixture().use { f ->
            f.installHub(ApplicationInfo.FLAG_SYSTEM)
            ShadowBinder.setCallingUid(HUB_UID)
            assertEquals("Fixture AirPods", f.readName())
            f.installHub(ApplicationInfo.FLAG_SYSTEM, HUB_UID + 1)
            assertTrue(runCatching { f.readName() }.exceptionOrNull() is SecurityException)
            ShadowBinder.setCallingUid(HUB_UID + 1)
            assertEquals("Fixture AirPods", f.readName())
        }
    }

    @Test fun aMissingHubRetainsTheExistingThirtySecondRecovery() {
        Fixture().use { f ->
            ShadowBinder.setCallingUid(HUB_UID)
            assertTrue(runCatching { f.readName() }.exceptionOrNull() is SecurityException)
            f.installHub(ApplicationInfo.FLAG_SYSTEM)
            assertTrue(runCatching { f.readName() }.exceptionOrNull() is SecurityException)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertEquals("Fixture AirPods", f.readName())
        }
    }

    @Test fun historicalHubReadinessCannotSendTheDeviceAddressToASameVersionOrdinaryReplacement() {
        val app = RuntimeEnvironment.getApplication()
        android.provider.Settings.Global.putInt(app.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT, 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        install(app, NativeHubLauncher.HOST, ApplicationInfo.FLAG_SYSTEM)
        val route = Intent("com.milink.service.deviceworld")
            .setClassName(NativeHubLauncher.HOST, NativeHubLauncher.ACTIVITY)
        val resolved = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = NativeHubLauncher.HOST; name = NativeHubLauncher.ACTIVITY
            }
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(route, resolved)
        assertTrue(NativeHubAvailability.record(app, true, SystemClock.elapsedRealtime()))
        BatterySnapshotStore.write(app, true, 20, 30, 40, "Fixture AirPods", "ready",
            modelNumber = "A3049", deviceAddress = "AA:BB:CC:DD:EE:23")
        assertEquals(1, NativeHubAvailability.state(app))
        assertEquals("AA:BB:CC:DD:EE:23", NativeHubLauncher.intent(app)
            ?.getStringExtra(NativeHubLauncher.EXTRA_DEVICE_ID))
        install(app, NativeHubLauncher.HOST, 0)
        assertEquals(0, NativeHubAvailability.state(app))
        assertNull(NativeHubLauncher.intent(app))
    }

    @Test fun islandAddressAndReturnCapabilityNeverGoToAnOrdinaryHostNameEvenOnClear() {
        val app = RuntimeEnvironment.getApplication()
        val recorder = Recorder(app)
        val address = "AA:BB:CC:DD:EE:24"
        val token = DeviceSupportChannel.Token(address, 101, 14)
        val publisher = PeerIslandPublisher(recorder, { token }) {}
        val snapshot = ControlUiSnapshot(14, SystemClock.elapsedRealtime(), address, true, 0,
            mapOf("model_number" to "A3049", "device_name" to "Fixture AirPods", "peer_generation" to "7"),
            mapOf("peer_visible" to true, "peer_can_return" to true))
        try {
            install(app, PeerIslandPublisher.NOTIFICATION_HOST, 0)
            publisher.update(snapshot)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(recorder.sent.isEmpty())
            install(app, PeerIslandPublisher.NOTIFICATION_HOST, ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)
            publisher.update(snapshot)
            shadowOf(Looper.getMainLooper()).idle()
            val broadcast = recorder.sent.single()
            assertEquals(address, broadcast.getStringExtra("address"))
            @Suppress("DEPRECATION")
            val action = broadcast.getParcelableExtra<android.app.PendingIntent>("return")
            assertNotNull(action)
            assertEquals(NotificationCommandScope.publisher,
                shadowOf(action!!).savedIntent.getStringExtra(NotificationCommandScope.EXTRA_PUBLISHER))
            install(app, PeerIslandPublisher.NOTIFICATION_HOST, 0)
            publisher.clear()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, recorder.sent.size)
        } finally { publisher.stop(); shadowOf(Looper.getMainLooper()).idle() }
    }

    @Test fun settingsAndWidgetReadinessCannotSurviveAnOrdinarySameVersionReplacement() {
        val app = RuntimeEnvironment.getApplication()
        android.provider.Settings.Global.putInt(app.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT, 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        for ((id, host) in listOf(HostCapabilityEvidence.SETTINGS to "com.android.settings",
                HostCapabilityEvidence.WIDGET to "com.miui.securitycenter")) {
            install(app, host, ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)
            val at = SystemClock.elapsedRealtime()
            assertTrue(if (id == HostCapabilityEvidence.SETTINGS)
                HostCapabilityEvidence.recordSettings(app, true, at, "fixture")
                else HostCapabilityEvidence.record(app, id, true, at))
            assertEquals(1, HostCapabilityEvidence.state(app, id))
            if (id == HostCapabilityEvidence.SETTINGS)
                assertEquals(HostWiringHealth.State.OK, me.hyperpods.bridge.ui.HostWiringStatus.state(app))
            install(app, host, 0)
            assertEquals(0, HostCapabilityEvidence.state(app, id))
            if (id == HostCapabilityEvidence.SETTINGS) {
                assertEquals(HostWiringHealth.State.NEVER, me.hyperpods.bridge.ui.HostWiringStatus.state(app))
                assertEquals(me.hyperpods.bridge.ui.StatusTone.NEUTRAL,
                    me.hyperpods.bridge.ui.HostWiringStatus.presentation(app).tone)
            }
        }
    }

    private fun install(context: Context, name: String, systemFlags: Int) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply {
                packageName = name; uid = HUB_UID; flags = systemFlags
            }
        })
    }

    private class Recorder(base: Context) : ContextWrapper(base) {
        val sent = mutableListOf<Intent>()
        val permissions = mutableListOf<String?>()
        override fun getApplicationContext(): Context = this
        override fun sendBroadcast(intent: Intent) { sent += Intent(intent); permissions += null }
        override fun sendBroadcast(intent: Intent, receiverPermission: String?) {
            sent += Intent(intent); permissions += receiverPermission
        }
    }

    private class Fixture : AutoCloseable {
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val api = service.javaClass.getDeclaredField("binder").apply { isAccessible = true }
            .get(service) as IAirPodsControl
        var creates = 0
        private val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            when (method.name) {
                "deviceName" -> "Fixture AirPods"
                "isConnected" -> true
                else -> throw AssertionError("unexpected backend call: ${method.name}")
            }
        } as AirPodsBackend
        private val gate = BackendLifecycleGate(create = { creates++; backend }, start = {}, stop = {})
        init {
            service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true }
                .set(service, gate)
        }
        fun installHub(systemFlags: Int, hostUid: Int = HUB_UID) {
            shadowOf(service.packageManager).installPackage(PackageInfo().apply {
                packageName = HOST
                applicationInfo = ApplicationInfo().apply {
                    packageName = HOST; uid = hostUid; flags = systemFlags
                }
            })
        }
        fun readName(): String? {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken("me.hyperpods.bridge.IAirPodsControl")
                assertTrue(api.asBinder().transact(IBinder.FIRST_CALL_TRANSACTION + 4, data, reply, 0))
                reply.readException()
                reply.readString()
            } finally { data.recycle(); reply.recycle() }
        }
        override fun close() { gate.close() }
    }

    companion object {
        private const val HOST = "com.milink.service"
        private const val HUB_UID = 12120
    }
}
