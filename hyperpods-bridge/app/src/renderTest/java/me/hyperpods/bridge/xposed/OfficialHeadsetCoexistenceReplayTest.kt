package me.hyperpods.bridge.xposed

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import me.hyperpods.bridge.protocol.BatteryFeedContract
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.protocol.WidgetBatteryFreshness
import me.hyperpods.bridge.protocol.WidgetChargeContract
import me.hyperpods.bridge.protocol.WidgetLayoutContract
import me.hyperpods.bridge.ui.AppleDeviceArt
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowBluetoothAdapter

/**

 * k():204-232, m():259-267, q():297-314, query case5:434-457.
 * Only the native headset-producing branch is transcribed; GATT peripheral reads are omitted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [OfficialHeadsetCoexistenceReplayTest.NativeAdapter::class])
@LooperMode(LooperMode.Mode.PAUSED)
class OfficialHeadsetCoexistenceReplayTest {
    @Implements(BluetoothAdapter::class)
    class NativeAdapter : ShadowBluetoothAdapter() {
        @Implementation fun getUuids(): Array<ParcelUuid> = arrayOf(uuid("1112"), uuid("111f"))
    }

    class NativeProvider : ContentProvider() {
        var queryCalls = 0
        var lastNative: Cursor? = null
        var wearable: String? = "61"
        var wearableType = 2
        var gamepad = 32
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            args: Array<out String>?, order: String?): Cursor {
            queryCalls++
            val adapter = BluetoothAdapter.getDefaultAdapter()
            @Suppress("UNCHECKED_CAST")
            val local = adapter.javaClass.getMethod("getUuids").invoke(adapter) as Array<ParcelUuid>
            var headset = -1
            for (device in adapter.bondedDevices) {
                val connected = device.javaClass.getMethod("isConnected").invoke(device) == true
                val remote = device.uuids ?: emptyArray()
                val nativeHeadset = (uuid("1112") in local && uuid("1108") in remote) ||
                    (uuid("111f") in local && uuid("111e") in remote) ||
                    (uuid("111e") in local && uuid("111f") in remote)
                if (nativeHeadset) {
                    val battery = if (connected) device.javaClass.getMethod("getBatteryLevel").invoke(device) as Int else -1
                    if (connected && battery != -1) headset = battery
                }
            }
            return MatrixCursor(COLUMNS).apply {
                addRow(arrayOf(wearable, wearableType, headset, gamepad, 43))
                lastNative = this
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    private data class Registration(val receiver: BroadcastReceiver, val filter: IntentFilter)
    private class Host(base: Context) : ContextWrapper(base) {
        val registrations = mutableListOf<Registration>()
        override fun getApplicationContext(): Context = this
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
            registrations += Registration(requireNotNull(receiver), filter)
            return super.registerReceiver(receiver, filter)
        }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter,
            permission: String?, scheduler: Handler?, flags: Int): Intent? {
            registrations += Registration(requireNotNull(receiver), filter)
            return super.registerReceiver(receiver, filter, permission, scheduler, flags)
        }
    }

    private lateinit var context: Host
    private lateinit var provider: NativeProvider
    private lateinit var adapter: BluetoothAdapter
    private lateinit var target: BluetoothDevice
    private lateinit var other: BluetoothDevice
    private lateinit var lease: DeviceSupportRegistry.Lease
    private val queryMethod get() = NativeProvider::class.java.getDeclaredMethod("query", Uri::class.java,
        Array<String>::class.java, String::class.java, Array<String>::class.java, String::class.java)

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        context = Host(app)
        SystemEnhancementGateFixture.enable(context)
        set("feed", null); set("peripherals", null); set("lastSlots", null)
        set("lastGameKind", -1); set("lastWearKind", -1); set("lastHeadsetIsRight", -1)
        set("receiverInstalled", false)
        set("cursorReadingAtMs", 0L)
        set("nativeReceiverInstalled", false); set("nativeSlotYielded", false)
        adapter = BluetoothAdapter.getDefaultAdapter()
        target = adapter.getRemoteDevice(TARGET).also { configure(it, true, 80, "111e") }
        other = adapter.getRemoteDevice(OTHER).also { configure(it, true, 19, "111e") }
        shadowOf(adapter).setBondedDevices(linkedSetOf(target, other))
        provider = NativeProvider().apply { attachInfo(this@OfficialHeadsetCoexistenceReplayTest.context, ProviderInfo()) }
        lease = SupportLeaseFixture.grant(TARGET)
        feed()
        assertNotNull("signed fresh feed is admitted before checking its native target", field("feed"))
        XposedBridge.hooks.clear()
        XposedBridge.hookMethod(queryMethod, field("queryHook") as XC_MethodHook)
    }

    @After fun cleanup() {
        context.registrations.forEach { runCatching { context.unregisterReceiver(it.receiver) } }
        set("feed", null); set("peripherals", null); set("lastSlots", null); set("receiverInstalled", false)
        set("nativeReceiverInstalled", false); set("nativeSlotYielded", false)
        XposedBridge.hooks.clear()
    }

    @Test fun stampedCursorKeepsTheOriginalDeadlineAcrossBothPathsAndControlExpiry() {
        configure(other, false, 19, "111e")
        provider.wearable = null; provider.wearableType = -1; provider.gamepad = -1
        val at = SystemClock.elapsedRealtime()
        val chargeCount = chargeBroadcasts()
        stamped(at, 1)
        val until = query().use {
            assertTrue(requireNotNull(provider.lastNative).isClosed)
            assertSplitRow(it)
            assertDisplay(it, 0, 1, 2, 1)
        }
        assertEquals(1, provider.queryCalls)
        assertRemaining(600L, until)
        advance(31_000L)
        assertNull(DeviceSupport.enhancedLease(TARGET))
        assertNotNull(DeviceSupport.feedLease(TARGET))
        queryHooked().use {
            assertSplitRow(it)
            assertRemaining(569L, assertDisplay(it, 0, 1, 2, 1))
        }
        assertEquals("cached peripherals should skip the provider", 1, provider.queryCalls)
        val notifications = widgetNotifications()
        stamped(at, 1)
        stamped(at, 2)
        assertEquals(notifications, widgetNotifications())
        advance(61_000L)
        queryHooked().use {
            assertSplitRow(it)
            assertRemaining(508L, assertDisplay(it, 0, 1, 2, 1))
        }
        assertEquals("slow query after the peripheral cache expires", 2, provider.queryCalls)
        assertEquals(chargeCount, chargeBroadcasts())
        advance(WidgetBatteryFreshness.TTL_MS - 92_000L)
        assertNull(field("feed"))
        assertLayout(0, 0, 0)
        assertNative(80)
    }

    @Test fun equalLevelsWithNewSamplesRefreshOnceBeforeTheDisplayedDeadline() {
        configure(other, false, 19, "111e")
        stamped(SystemClock.elapsedRealtime(), 1)
        query().use { assertRemaining(600L, assertDisplay(it, 0, 0, 0, 1)) }
        val before = widgetNotifications()
        advance(40_000L)
        stamped(SystemClock.elapsedRealtime(), 2)
        advance(40_000L)
        stamped(SystemClock.elapsedRealtime(), 3)
        assertEquals(before, widgetNotifications())
        advance(WidgetBatteryFreshness.TTL_MS - 80_000L - 60_000L)
        assertEquals(before + 1, widgetNotifications())
        queryHooked().use { assertRemaining(140L, assertDisplay(it, 0, 0, 0, 1)) }
        advance(81_000L)
        stamped(SystemClock.elapsedRealtime(), 4)
        assertEquals("late update inside the final minute", before + 2, widgetNotifications())
        queryHooked().use { assertRemaining(600L, assertDisplay(it, 0, 0, 0, 1)) }
    }

    @Test fun proactiveQueryOfTheNewSampleSuppressesThePendingRefresh() {
        configure(other, false, 19, "111e")
        stamped(SystemClock.elapsedRealtime(), 1)
        query().use { assertRemaining(600L, assertDisplay(it, 0, 0, 0, 1)) }
        val before = widgetNotifications()
        advance(45_000L)
        stamped(SystemClock.elapsedRealtime(), 2)
        queryHooked().use { assertRemaining(600L, assertDisplay(it, 0, 0, 0, 1)) }
        advance(WidgetBatteryFreshness.TTL_MS - 45_000L)
        assertEquals(before, widgetNotifications())
        assertNotNull(field("feed"))
    }

    @Test fun stampedOwnershipRespectsRealPeripheralsCompetitionAndExactClear() {
        configure(other, false, 19, "111e")
        val at = SystemClock.elapsedRealtime()
        stamped(at, 1, left = -1)
        query().use {
            assertOtherSlots(it)
            assertEquals(40, value(it, "headsetBattery"))
            assertDisplay(it, 1, 0, 0, 1)
        }
        configure(other, true, 19, "111e")
        assertNative(19)
        assertLayout(0, 0, 0)
        configure(other, false, 19, "111e")
        provider.wearable = null; provider.wearableType = -1
        stamped(at, 2, left = -1, right = -1)
        query().use {
            assertEquals(32, value(it, "gamingControllerBattery"))
            assertEquals(55, value(it, "wearableBattery"))
            assertDisplay(it, 0, 0, 2, 0)
        }
        stamped(at, 1, clear = true)
        query().use { assertDisplay(it, 0, 0, 2, 0) }
        stamped(at, 2, clear = true)
        assertNull(field("feed"))
        assertLayout(0, 0, 0)
        assertNative(80)
    }

    @Test fun legacyHasNoIndependentDeadlineAndPausedQueriesKeepNativeColumns() {
        configure(other, false, 19, "111e")
        query().use {
            assertEquals(88, value(it, "headsetBattery"))
            assertEquals(0, value(it, "hpDisplayUntilSec"))
        }
        stamped(SystemClock.elapsedRealtime(), 1)
        query().use { assertDisplay(it, 0, 0, 0, 1) }
        SystemEnhancementGateFixture.setPaused(true)
        try { assertNative(80) } finally { SystemEnhancementGateFixture.setPaused(false) }
    }

    @Test fun slowPathPreservesTheOtherHeadsetsNativeReading() {
        query().use { result ->
            assertSame(provider.lastNative, result)
            assertEquals(19, value(result, "headsetBattery"))
            assertOtherSlots(result)
        }
    }

    @Test fun fastPathCannotReplaceTheOtherHeadsetsNativeReading() {
        seedCache()
        query().use { result ->
            assertEquals(1, provider.queryCalls)
            assertSame(provider.lastNative, result)
            assertEquals(19, value(result, "headsetBattery"))
            assertOtherSlots(result)
        }
    }

    @Test fun theSameAirPodsNativeReadingStillAllowsTheFreshDetailedOverlay() {
        shadowOf(adapter).setBondedDevices(linkedSetOf(target))
        query().use { result ->
            assertNotSame(provider.lastNative, result)
            assertEquals(88, value(result, "headsetBattery"))
            assertTrue(requireNotNull(provider.lastNative).isClosed)
            assertOtherSlots(result)
        }
    }

    @Test fun disconnectedOrNonHeadsetPeripheralsDoNotSuppressTheOverlay() {
        for ((connected, role) in listOf(false to "111e", true to "1812")) {
            configure(other, connected, 19, role)
            set("peripherals", null)
            query().use { result -> assertEquals(88, value(result, "headsetBattery")); assertOtherSlots(result) }
        }
    }

    @Test fun unknownNativeHeadsetBatteryDoesNotClaimTheNativeSlot() {
        configure(other, true, -1, "111e")
        query().use { result -> assertEquals(88, value(result, "headsetBattery")) }
    }

    @Test fun anotherHeadsetWithdrawsOnlyOurLayoutAndRestoresAfterDisconnect() {
        configure(other, false, 19, "111e")
        query().close()
        assertNotNull(field("lastSlots"))
        configure(other, true, 19, "111e")
        query().use { assertEquals(19, value(it, "headsetBattery")) }
        assertNull(field("lastSlots"))
        assertNotNull("fresh AirPods report survives coexistence", field("feed"))
        val layout = shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents
            .last { it.action == WidgetLayoutContract.ACTION }
        assertEquals(0, layout.getIntExtra(WidgetLayoutContract.EXTRA_HAS_HEADSET, -1))
        configure(other, false, 19, "111e")
        query().use { assertEquals(88, value(it, "headsetBattery")) }
        assertNotNull(field("lastSlots"))
    }

    @Test fun layoutResendAndFreshFeedCannotReclaimACompetingHeadset() {
        configure(other, false, 19, "111e"); query().close()
        configure(other, true, 19, "111e")
        receiver().onReceive(context, Intent(WidgetLayoutContract.ACTION_REQUEST))
        assertNull(field("lastSlots"))
        feed()
        assertNull(field("lastSlots"))
        query().use { assertEquals(19, value(it, "headsetBattery")) }
    }

    @Test fun nativeConnectionEventRevokesOwnedLayoutBeforeTheNextQueryAndRecovers() {
        configure(other, false, 19, "111e"); query().close()
        assertNotNull(field("lastSlots"))
        val observer = context.registrations.single {
            it.filter.hasAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        }.receiver
        configure(other, true, 19, "111e")
        observer.onReceive(context, Intent(BluetoothDevice.ACTION_ACL_CONNECTED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, other))
        assertNull(field("lastSlots"))
        assertNull(field("peripherals"))
        assertNotNull(field("feed"))
        query().use { assertEquals(19, value(it, "headsetBattery")) }
        configure(other, false, 19, "111e")
        observer.onReceive(context, Intent(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, other))
        query().use { assertEquals(88, value(it, "headsetBattery")) }
        assertNotNull(field("lastSlots"))
    }

    @Test fun caseOnlyUsesAFreeWearableOnBothCursorPathsAndHostResend() {
        configure(target, true, -1, "111e")
        configure(other, false, 19, "111e")
        provider.wearable = null; provider.wearableType = -1; provider.gamepad = -1
        for (caseLevel in listOf(50, 0)) {
            set("peripherals", null)
            feed(-1, -1, caseLevel)
            assertNotNull("case-only is a real report", field("feed"))
            val before = provider.queryCalls
            query().use {
                assertNotSame(provider.lastNative, it)
                assertEquals(-1, value(it, "headsetBattery"))
                assertEquals(caseLevel, value(it, "wearableBattery"))
                assertEquals(3, value(it, "wearableType"))
                assertEquals(-1, value(it, "gamingControllerBattery"))
                assertEquals(43, value(it, "keyBoardBattery"))
            }
            assertEquals(before + 1, provider.queryCalls)
            query().use { assertEquals(caseLevel, value(it, "wearableBattery")) }
            assertEquals("second query uses the actual fast hook", before + 1, provider.queryCalls)
            assertLayout(0, 2, 0)
            receiver().onReceive(context, Intent(WidgetLayoutContract.ACTION_REQUEST))
            assertLayout(0, 2, 0)
        }
    }

    @Test fun caseOnlyUsesAFreeGamepadWithoutReplacingTheWatch() {
        configure(target, true, -1, "111e")
        configure(other, false, 19, "111e")
        provider.gamepad = -1
        feed(-1, -1, 50)
        query().use {
            assertEquals(-1, value(it, "headsetBattery"))
            assertEquals(61, value(it, "wearableBattery"))
            assertEquals(2, value(it, "wearableType"))
            assertEquals(50, value(it, "gamingControllerBattery"))
            assertEquals(43, value(it, "keyBoardBattery"))
        }
        assertLayout(2, 0, 0)
    }

    @Test fun caseOnlyWithdrawsOwnedLayoutWhenRealPeripheralsFillEveryFreeSlot() {
        configure(target, true, -1, "111e")
        configure(other, false, 19, "111e")
        provider.wearable = null; provider.gamepad = -1
        feed(-1, -1, 50); query().close()
        assertNotNull(field("lastSlots"))
        provider.wearable = "61"; provider.gamepad = 32
        set("peripherals", null)
        query().use {
            assertSame(provider.lastNative, it)
            assertEquals(-1, value(it, "headsetBattery"))
            assertOtherSlots(it)
        }
        assertNull(field("lastSlots"))
        assertNotNull("sample survives until a slot becomes free", field("feed"))
        assertLayout(0, 0, 0)
        feed(-1, -1, -1)
        assertNull("all three unknown values withdraw the sample", field("feed"))
    }

    @Test fun caseOnlyYieldsToAnotherNativeHeadsetAndReturnsAfterDisconnect() {
        configure(target, true, -1, "111e")
        configure(other, false, 19, "111e")
        provider.wearable = null; provider.gamepad = -1
        feed(-1, -1, 50); query().close()
        configure(other, true, 19, "111e")
        query().use {
            assertSame(provider.lastNative, it)
            assertEquals(19, value(it, "headsetBattery"))
        }
        assertNull(field("lastSlots"))
        assertNotNull(field("feed"))
        assertLayout(0, 0, 0)
        configure(other, false, 19, "111e")
        query().use {
            assertEquals(-1, value(it, "headsetBattery"))
            assertEquals(50, value(it, "wearableBattery"))
        }
        assertLayout(0, 2, 0)
    }

    @Test fun earPresenceChangesAreSentImmediatelyEvenWhenCaseOwnershipDoesNotChange() {
        configure(target, true, -1, "111e")
        configure(other, false, 19, "111e")
        provider.wearable = null; provider.gamepad = -1
        for (left in listOf(88, -1, 88)) {
            feed(left, -1, 50)
            query().use { assertEquals(left, value(it, "headsetBattery")) }
            assertLayout(0, 2, if (left >= 0) 1 else 0)
        }
    }

    private fun assertLayout(game: Int, wear: Int, hasHeadset: Int) {
        val copies = shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents
            .filter { it.action == WidgetLayoutContract.ACTION }.takeLast(2)
        assertEquals(setOf("com.miui.home", "com.miui.personalassistant"), copies.map { it.`package` }.toSet())
        for (layout in copies) {
            assertEquals(game, layout.getIntExtra(WidgetLayoutContract.EXTRA_SLOT_G, -1))
            assertEquals(wear, layout.getIntExtra(WidgetLayoutContract.EXTRA_SLOT_W, -1))
            assertEquals(hasHeadset, layout.getIntExtra(WidgetLayoutContract.EXTRA_HAS_HEADSET, -1))
        }
    }

    private fun query(): Cursor {
        assertNotNull("real provider context", provider.context)
        assertTrue("real query hook registered", XposedBridge.hooks.containsKey(queryMethod))
        assertTrue("system enhancement gate", SystemEnhancementGate.isEnabled(context))
        assertTrue("current signed lease", DeviceSupport.isCurrentEnhanced(lease))
        return queryHooked()
    }

    // Exercise the same before/after callbacks even after control expires or the gate closes.
    private fun queryHooked(): Cursor = XposedBridge.invokeHooked(queryMethod, provider,
        Uri.parse(BatteryFeedContract.WIDGET_URI), null, null, null, null) as Cursor

    private fun assertNative(headset: Int) {
        queryHooked().use {
            assertSame(provider.lastNative, it)
            assertArrayEquals(COLUMNS, it.columnNames)
            assertEquals(headset, value(it, "headsetBattery"))
        }
    }

    private fun assertSplitRow(cursor: Cursor) {
        assertEquals(88, value(cursor, "headsetBattery"))
        assertEquals(40, value(cursor, "gamingControllerBattery"))
        assertEquals(55, value(cursor, "wearableBattery"))
        assertEquals(3, value(cursor, "wearableType"))
        assertEquals(43, value(cursor, "keyBoardBattery"))
    }

    private fun assertDisplay(cursor: Cursor, slot0: Int, game: Int, wear: Int, hasHeadset: Int): Int {
        val display = listOf("hpDisplayArtId", "hpDisplayUntilSec", "hpSlot0", "hpSlotG", "hpSlotW", "hpHasHeadset")
        assertArrayEquals(COLUMNS + display, cursor.columnNames)
        assertTrue(cursor.moveToFirst())
        for (name in display) assertEquals(name, Cursor.FIELD_TYPE_INTEGER, cursor.getType(cursor.getColumnIndexOrThrow(name)))
        assertEquals(AppleDeviceArt.id(lease.model), value(cursor, "hpDisplayArtId"))
        assertEquals(slot0, value(cursor, "hpSlot0"))
        assertEquals(game, value(cursor, "hpSlotG"))
        assertEquals(wear, value(cursor, "hpSlotW"))
        assertEquals(hasHeadset, value(cursor, "hpHasHeadset"))
        return value(cursor, "hpDisplayUntilSec").also { assertTrue(it > System.currentTimeMillis() / 1000L) }
    }

    // idleFor advances elapsedRealtime, not java.lang.System's wall clock. Compare the
    // remaining seconds at each query. The clock may cross a second while we read the row.
    private fun assertRemaining(seconds: Long, until: Int) {
        val actual = until.toLong() - System.currentTimeMillis() / 1000L
        assertTrue("expected $seconds seconds left, got $actual", actual in (seconds - 1)..seconds)
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun widgetNotifications() = shadowOf(context.contentResolver).notifiedUris
        .count { it.uri.toString() == BatteryFeedContract.WIDGET_URI }
    private fun chargeBroadcasts() = shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents
        .count { it.action == WidgetChargeContract.ACTION }

    private fun stamped(at: Long, sequence: Long, left: Int = 88, right: Int = 40, clear: Boolean = false) {
        val intent = Intent(BatteryFeedContract.ACTION)
            .putExtra(BatteryFeedContract.EXTRA_ADDRESS, lease.address)
            .putExtra("support_session", lease.session)
            .putExtra(DeviceSupportChannel.EXTRA_FEED_PUBLISHER, lease.publisher)
            .putExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, sequence)
        if (clear) intent.putExtra(BatteryFeedContract.EXTRA_CLEAR, true)
        else intent.putExtra(DeviceSupportChannel.EXTRA_FEED_MODEL, lease.model)
            .putExtra(DeviceSupportChannel.EXTRA_FEED_READING_AT, at)
            .putExtra(DeviceSupportChannel.EXTRA_FEED_SENT, SystemClock.elapsedRealtime())
            .putExtra(BatteryFeedContract.EXTRA_READING_AT, at)
            .putExtra(BatteryFeedContract.EXTRA_LEFT, left)
            .putExtra(BatteryFeedContract.EXTRA_RIGHT, right)
            .putExtra(BatteryFeedContract.EXTRA_CASE, 55)
        receiver().onReceive(context, intent)
    }
    private fun configure(device: BluetoothDevice, connected: Boolean, battery: Int, role: String) {
        shadowOf(device).setConnected(connected)
        shadowOf(device).setBatteryLevel(battery)
        shadowOf(device).setUuids(arrayOf(uuid(role)))
    }
    private fun feed(left: Int = 88, right: Int = 40, caseLevel: Int = 55) =
        receiver().onReceive(context, Intent(BatteryFeedContract.ACTION)
        .putExtra(BatteryFeedContract.EXTRA_ADDRESS, lease.address)
        .putExtra("support_publisher", lease.publisher).putExtra("support_session", lease.session)
        .putExtra(BatteryFeedContract.EXTRA_READING_AT, SystemClock.elapsedRealtime())
        .putExtra(BatteryFeedContract.EXTRA_LEFT, left).putExtra(BatteryFeedContract.EXTRA_RIGHT, right)
        .putExtra(BatteryFeedContract.EXTRA_CASE, caseLevel))
    private fun seedCache() {
        val type = Class.forName("me.hyperpods.bridge.xposed.SecurityCenterBatteryHook\$Peripherals")
        val constructor = type.getDeclaredConstructor(String::class.java, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            .apply { isAccessible = true }
        set("peripherals", constructor.newInstance("61", 2, 32, 43, SystemClock.elapsedRealtime()))
    }
    private fun receiver() = field("receiver") as BroadcastReceiver
    private fun field(name: String): Any? = SecurityCenterBatteryHook::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(null)
    private fun set(name: String, value: Any?) = SecurityCenterBatteryHook::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(null, value)
    private fun value(cursor: Cursor, name: String): Int {
        assertTrue(cursor.moveToFirst())
        return cursor.getInt(cursor.getColumnIndexOrThrow(name))
    }
    private fun assertOtherSlots(cursor: Cursor) {
        assertEquals(61, value(cursor, "wearableBattery")); assertEquals(2, value(cursor, "wearableType"))
        assertEquals(32, value(cursor, "gamingControllerBattery")); assertEquals(43, value(cursor, "keyBoardBattery"))
    }
    companion object {
        const val TARGET = "AA:BB:CC:DD:EE:FF"
        const val OTHER = "11:22:33:44:55:66"
        val COLUMNS = arrayOf("wearableBattery", "wearableType", "headsetBattery", "gamingControllerBattery", "keyBoardBattery")
        fun uuid(short: String) = ParcelUuid.fromString("0000$short-0000-1000-8000-00805f9b34fb")
    }
}
