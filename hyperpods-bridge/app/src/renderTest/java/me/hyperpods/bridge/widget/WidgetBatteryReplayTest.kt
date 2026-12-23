package me.hyperpods.bridge.widget

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import me.hyperpods.bridge.protocol.*
import me.hyperpods.bridge.xposed.OfficialWidgetBattery
import me.hyperpods.bridge.xposed.SecurityCenterBatteryHook
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class WidgetBatteryReplayTest {
    private class RecordingContext(base: Context) : ContextWrapper(base) {
        val sent = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun sendBroadcast(intent: Intent) { sent += Intent(intent) }
        override fun sendBroadcast(intent: Intent, receiverPermission: String?) { sent += Intent(intent) }
    }
    private class WidgetHost(private val ctx: Context) { fun getContext(): Context = ctx }
    private val context get() = RuntimeEnvironment.getApplication() as Context
    private lateinit var support: DeviceSupportChannel.Token
    private fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun receiver(owner: Any) = field(owner, "receiver").get(owner) as BroadcastReceiver
    private fun feed(owner: Any) = field(owner, "feed").get(owner)
    private fun report(at: Long, left: Int = 0, right: Int = 74, caseLevel: Int = 50) =
        Intent(BatteryFeedContract.ACTION)
        .putExtra(BatteryFeedContract.EXTRA_ADDRESS, "00:11:22:33:44:55")
        .putExtra(BatteryFeedContract.EXTRA_LEFT, left)
        .putExtra(BatteryFeedContract.EXTRA_RIGHT, right)
        .putExtra(BatteryFeedContract.EXTRA_CASE, caseLevel)
        .putExtra(BatteryFeedContract.EXTRA_READING_AT, at)
        .putExtra("support_publisher", support.publisher).putExtra("support_session", support.session)
    private fun btLevel(): Int? = OfficialWidgetBattery.javaClass.getDeclaredMethod("levelFor", String::class.java)
        .apply { isAccessible = true }.invoke(OfficialWidgetBattery, "00:11:22:33:44:55") as Int?

    @Before fun clear() {
        me.hyperpods.bridge.SystemHostFixture.installBatteryHosts(context)
        // Other replay fixtures reset entitlement listeners while Kotlin process objects
        // survive. Recreate this host's subscriptions together with its install markers.
        field(me.hyperpods.bridge.xposed.DeviceSupport, "installed")
            .setBoolean(me.hyperpods.bridge.xposed.DeviceSupport, false)
        (field(me.hyperpods.bridge.xposed.DeviceSupport, "listeners")
            .get(me.hyperpods.bridge.xposed.DeviceSupport) as MutableCollection<*>).clear()
        (field(me.hyperpods.bridge.xposed.SystemEnhancementGate, "listeners")
            .get(me.hyperpods.bridge.xposed.SystemEnhancementGate) as MutableCollection<*>).clear()
        field(SecurityCenterBatteryHook, "receiverInstalled").setBoolean(SecurityCenterBatteryHook, false)
        field(SecurityCenterBatteryHook, "gateListenersInstalled").setBoolean(SecurityCenterBatteryHook, false)
        field(OfficialWidgetBattery, "receiverInstalled").setBoolean(OfficialWidgetBattery, false)
        me.hyperpods.bridge.xposed.SystemEnhancementGateFixture.enable(context)
        SecurityCenterBatteryHook.javaClass.getDeclaredMethod("withdrawFeed", Context::class.java)
            .apply { isAccessible = true }.invoke(SecurityCenterBatteryHook, context)
        (field(OfficialWidgetBattery, "slots").get(OfficialWidgetBattery) as MutableMap<*, *>).clear()
        me.hyperpods.bridge.xposed.SupportLeaseFixture.resetPublisher(context)
        (field(SecurityCenterBatteryFeed, "publications").get(SecurityCenterBatteryFeed) as MutableMap<*, *>).clear()
        field(SecurityCenterBatteryFeed, "lastKey").set(SecurityCenterBatteryFeed, "")
        field(SecurityCenterBatteryFeed, "lastAt").setLong(SecurityCenterBatteryFeed, 0L)
        me.hyperpods.bridge.xposed.SupportLeaseFixture.resetHost()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        DeviceSupportChannel.publish(context, "00:11:22:33:44:55", "A3049", 7, true)
        support = requireNotNull(DeviceSupportChannel.token("00:11:22:33:44:55"))
        renew()
        SecurityCenterBatteryFeed.clear(context, "00:11:22:33:44:55", support)
        val intent = report(0).putExtra(BatteryFeedContract.EXTRA_CLEAR, true)
        receiver(SecurityCenterBatteryHook).onReceive(context, intent)
        receiver(OfficialWidgetBattery).onReceive(context, intent)
    }

    @Test fun theSenderCarriesTheOriginalReadingTimeToEveryHost() {
        val ctx = RecordingContext(context)
        val at = SystemClock.elapsedRealtime()
        SecurityCenterBatteryFeed.publish(ctx, "00:11:22:33:44:55", 0, 74, 50, at, support)
        assertEquals(4, ctx.sent.size)
        assertTrue(ctx.sent.all { it.getLongExtra(BatteryFeedContract.EXTRA_READING_AT, -1) == at })
        assertTrue(ctx.sent.all { it.getIntExtra(BatteryFeedContract.EXTRA_LEFT, -1) == 0 })
    }

    @Test fun aReadOnlyFeedLeaseOutlivesTheControlLease() {
        val ctx = RecordingContext(context)
        val first = SystemClock.elapsedRealtime()
        receiver(SecurityCenterBatteryHook).onReceive(ctx, report(first))
        receiver(OfficialWidgetBattery).onReceive(ctx, report(first))
        assertNotNull(feed(SecurityCenterBatteryHook))
        // 控制租约只有 30 秒；探针收尾后桌面仍要显示 10 分钟内的真实读数。
        // 不能走 advance()：它每 10 秒续一次控制租约，正好把要测的东西续上了。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30_001L))
        assertNull("control authority is gone", me.hyperpods.bridge.xposed.DeviceSupport
            .enhancedLease("00:11:22:33:44:55"))
        val at = SystemClock.elapsedRealtime()
        SecurityCenterBatteryFeed.publish(ctx, "00:11:22:33:44:55", 55, 66, 44,
            readingAtMs = at, model = "A3049")
        val delivery = ctx.sent.last {
            it.action == BatteryFeedContract.ACTION &&
                !it.getBooleanExtra(BatteryFeedContract.EXTRA_CLEAR, false)
        }
        receiver(SecurityCenterBatteryHook).onReceive(ctx, delivery)
        receiver(OfficialWidgetBattery).onReceive(ctx, delivery)
        assertNotNull("a display feed must still be accepted without a control lease",
            feed(SecurityCenterBatteryHook))
        assertEquals(55, btLevel()?.toInt())
        advance(WidgetBatteryFreshness.TTL_MS - 1)
        assertNotNull("the reading TTL, not the control lease, bounds the display", feed(SecurityCenterBatteryHook))
        advance(1)
        assertNull(feed(SecurityCenterBatteryHook))
        assertNull(btLevel())
    }

    private fun batteryDelivery(ctx: RecordingContext, clear: Boolean = false): Intent = ctx.sent.last {
        it.action == BatteryFeedContract.ACTION && it.getBooleanExtra(BatteryFeedContract.EXTRA_CLEAR, false) == clear
    }
    private fun deliver(ctx: Context, intent: Intent, bluetoothFirst: Boolean = false) {
        val targets = if (bluetoothFirst) listOf(OfficialWidgetBattery, SecurityCenterBatteryHook)
            else listOf(SecurityCenterBatteryHook, OfficialWidgetBattery)
        targets.forEach { receiver(it).onReceive(ctx, Intent(intent)) }
    }
    private fun ownLayout(ctx: Context) {
        SecurityCenterBatteryHook.javaClass.getDeclaredMethod("publishLayout", Context::class.java,
            OfficialHeadsetSlotLayout.Slots::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            .invoke(SecurityCenterBatteryHook, ctx, OfficialHeadsetSlotLayout.resolve(55, 66, 44, null, -1, -1), true)
    }

    @Test fun aStampedControlPublicationKeepsItsIndependentDisplayLeaseAfterThirtySeconds() {
        val ctx = RecordingContext(context)
        SecurityCenterBatteryFeed.publish(ctx, support.address, 55, 66, 44,
            SystemClock.elapsedRealtime(), support, "A3049", sessionId = support.session)
        deliver(ctx, batteryDelivery(ctx))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30_001))
        assertNull(me.hyperpods.bridge.xposed.DeviceSupport.enhancedLease(support.address))
        assertNotNull("control expiry cannot discard a stamped ten-minute reading", feed(SecurityCenterBatteryHook))
        assertEquals(55, btLevel()?.toInt())
    }

    @Test fun aReadOnlyPublicationClearReachesBothReceiversInEitherOrder() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30_001))
        for (bluetoothFirst in listOf(false, true)) {
            val ctx = RecordingContext(context)
            SecurityCenterBatteryFeed.publish(ctx, support.address, 55, 66, 44,
                SystemClock.elapsedRealtime(), model = "A3049", force = true, sessionId = support.session)
            val published = batteryDelivery(ctx)
            assertFalse("read-only provenance must not grant control", published.hasExtra("support_publisher"))
            assertEquals(support.session, published.getLongExtra("support_session", -1))
            deliver(ctx, published, bluetoothFirst)
            ownLayout(ctx)
            assertNotNull(feed(SecurityCenterBatteryHook))
            assertEquals(55, btLevel()?.toInt())
            ctx.sent.clear()
            SecurityCenterBatteryFeed.clear(ctx, support.address, sessionId = support.session)
            val clear = batteryDelivery(ctx, clear = true)
            assertEquals(published.getLongExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, -1),
                clear.getLongExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, -2))
            deliver(ctx, clear, bluetoothFirst)
            assertNull(feed(SecurityCenterBatteryHook))
            assertNull(btLevel())
            assertNull(field(SecurityCenterBatteryHook, "lastSlots").get(SecurityCenterBatteryHook))
            deliver(ctx, published, bluetoothFirst)
            assertNull("a cleared publication cannot be replayed back into either cache", feed(SecurityCenterBatteryHook))
            assertNull(btLevel())
        }
    }

    @Test fun aControlPublicationFollowedByReadOnlyPublicationStillClearsBothReceivers() {
        for (bluetoothFirst in listOf(false, true)) {
            renew()
            val ctx = RecordingContext(context)
            SecurityCenterBatteryFeed.publish(ctx, support.address, 82, 79, 60,
                SystemClock.elapsedRealtime(), support, "A3049", force = true, sessionId = support.session)
            val controlReport = batteryDelivery(ctx)
            val controlSeq = controlReport.getLongExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, -1)
            assertTrue("control publication carries a feed sequence", controlSeq >= 0)
            deliver(ctx, controlReport, bluetoothFirst)
            assertEquals(79, btLevel()?.toInt())
            // Control lease expires after 30s; read-only publication advances sequence to N+1.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30_001))
            assertNull(me.hyperpods.bridge.xposed.DeviceSupport.enhancedLease(support.address))
            ctx.sent.clear()
            SecurityCenterBatteryFeed.publish(ctx, support.address, 55, 66, 44,
                SystemClock.elapsedRealtime(), model = "A3049", force = true, sessionId = support.session)
            val readOnlyReport = batteryDelivery(ctx)
            val readOnlySeq = readOnlyReport.getLongExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, -1)
            assertTrue("read-only continuation advances sequence beyond control publication", readOnlySeq > controlSeq)
            assertFalse("read-only continuation does not carry control publisher", readOnlyReport.hasExtra("support_publisher"))
            deliver(ctx, readOnlyReport, bluetoothFirst)
            ownLayout(ctx)
            assertNotNull(feed(SecurityCenterBatteryHook))
            assertEquals(55, btLevel()?.toInt())
            // Clear must stamp the latest N+1 sequence so both receivers accept it despite the expired control lease.
            ctx.sent.clear()
            SecurityCenterBatteryFeed.clear(ctx, support.address, sessionId = support.session)
            val clear = batteryDelivery(ctx, clear = true)
            assertEquals(readOnlySeq, clear.getLongExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, -2))
            deliver(ctx, clear, bluetoothFirst)
            assertNull(feed(SecurityCenterBatteryHook))
            assertNull(btLevel())
            assertNull(field(SecurityCenterBatteryHook, "lastSlots").get(SecurityCenterBatteryHook))
            deliver(ctx, controlReport, bluetoothFirst)
            deliver(ctx, readOnlyReport, bluetoothFirst)
            assertNull("neither N nor N+1 may resurrect after clear", feed(SecurityCenterBatteryHook))
            assertNull(btLevel())
        }
    }

    @Test fun anOldSequenceClearAndUnstampedClearCannotDeleteANewerPublication() {
        val ctx = RecordingContext(context)
        SecurityCenterBatteryFeed.publish(ctx, support.address, 11, 22, 33,
            SystemClock.elapsedRealtime(), support, "A3049", sessionId = support.session)
        val oldReport = batteryDelivery(ctx)
        SecurityCenterBatteryFeed.clear(ctx, support.address, support, sessionId = support.session)
        val oldClear = batteryDelivery(ctx, clear = true)
        SecurityCenterBatteryFeed.publish(ctx, support.address, 55, 66, 44,
            SystemClock.elapsedRealtime(), support, "A3049", force = true, sessionId = support.session)
        val current = batteryDelivery(ctx)
        deliver(ctx, current)
        ownLayout(ctx)
        val layout = field(SecurityCenterBatteryHook, "lastSlots").get(SecurityCenterBatteryHook)
        for (invalid in listOf(oldClear,
            report(0).putExtra(BatteryFeedContract.EXTRA_CLEAR, true),
            Intent(oldClear).apply { removeExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE) })) {
            deliver(ctx, invalid, bluetoothFirst = true)
            assertNotNull(feed(SecurityCenterBatteryHook))
            assertEquals(55, btLevel()?.toInt())
            assertSame("a rejected clear must preserve the official 2x2 layout", layout,
                field(SecurityCenterBatteryHook, "lastSlots").get(SecurityCenterBatteryHook))
        }
        deliver(ctx, oldReport)
        assertEquals(55, btLevel()?.toInt())
        SecurityCenterBatteryFeed.clear(ctx, support.address, support, sessionId = support.session)
        deliver(ctx, batteryDelivery(ctx, clear = true))
        assertNull(feed(SecurityCenterBatteryHook))
        assertNull(btLevel())
    }

    @Test fun aSameAddressReconnectRejectsOldReadOnlyPublishAndDelayedClear() {
        val ctx = RecordingContext(context)
        val oldSupport = support
        SecurityCenterBatteryFeed.publish(ctx, support.address, 11, 22, 33,
            SystemClock.elapsedRealtime(), support, "A3049", sessionId = support.session)
        val oldReport = batteryDelivery(ctx)
        SecurityCenterBatteryFeed.clear(ctx, support.address, support, sessionId = support.session)
        val oldClear = batteryDelivery(ctx, clear = true)
        DeviceSupportChannel.publish(context, support.address, "A3049", support.session + 1, true)
        support = requireNotNull(DeviceSupportChannel.token(support.address))
        renew()
        SecurityCenterBatteryFeed.publish(ctx, support.address, 55, 66, 44,
            SystemClock.elapsedRealtime(), support, "A3049", sessionId = support.session)
        val current = batteryDelivery(ctx)
        deliver(ctx, current)
        ownLayout(ctx)
        val layout = field(SecurityCenterBatteryHook, "lastSlots").get(SecurityCenterBatteryHook)
        deliver(ctx, oldClear)
        deliver(ctx, oldReport, bluetoothFirst = true)
        assertEquals(55, btLevel()?.toInt())
        assertSame(layout, field(SecurityCenterBatteryHook, "lastSlots").get(SecurityCenterBatteryHook))
        val count = ctx.sent.size
        SecurityCenterBatteryFeed.publish(ctx, support.address, 99, 99, 99,
            SystemClock.elapsedRealtime(), model = "A3049", sessionId = oldSupport.session)
        SecurityCenterBatteryFeed.clear(ctx, support.address, sessionId = oldSupport.session)
        assertEquals("old queued read-only work cannot impersonate the replacement session", count, ctx.sent.size)
        SecurityCenterBatteryFeed.clear(ctx, support.address, sessionId = support.session)
        deliver(ctx, batteryDelivery(ctx, clear = true), bluetoothFirst = true)
        assertNull(feed(SecurityCenterBatteryHook))
        assertNull(btLevel())
    }

    @Test fun publishAndClearSerializePublicationOwnershipWithAllFourHostSends() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val clearing = java.util.concurrent.CountDownLatch(1)
        val sent = java.util.Collections.synchronizedList(mutableListOf<Intent>())
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val ctx = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun sendBroadcast(intent: Intent) {
                sent += Intent(intent)
                if (sent.size == 1) { entered.countDown(); assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            }
        }
        val at = SystemClock.elapsedRealtime()
        val publisher = Thread { runCatching {
            SecurityCenterBatteryFeed.publish(ctx, support.address, 55, 66, 44, at,
                support, "A3049", sessionId = support.session)
        }.onFailure(error::set) }.apply { start() }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val clearer = Thread { runCatching {
            clearing.countDown()
            SecurityCenterBatteryFeed.clear(ctx, support.address, sessionId = support.session)
        }.onFailure(error::set) }.apply { start() }
        assertTrue(clearing.await(5, java.util.concurrent.TimeUnit.SECONDS))
        release.countDown()
        publisher.join(5_000); clearer.join(5_000)
        assertFalse(publisher.isAlive); assertFalse(clearer.isAlive)
        error.get()?.let { throw it }
        assertEquals(8, sent.size)
        assertTrue(sent.take(4).none { it.getBooleanExtra(BatteryFeedContract.EXTRA_CLEAR, false) })
        assertTrue(sent.drop(4).all { it.getBooleanExtra(BatteryFeedContract.EXTRA_CLEAR, false) })
        val publication = sent.first().getLongExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, -1)
        assertTrue(publication >= 0)
        assertTrue(sent.all { it.getLongExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, -2) == publication })
    }

    @Test fun repeatingOneReportCannotExtendEitherReceiverCache() {
        val at = SystemClock.elapsedRealtime()
        val intent = report(at)
        val ctx = RecordingContext(context)
        receiver(SecurityCenterBatteryHook).onReceive(ctx, intent)
        receiver(OfficialWidgetBattery).onReceive(ctx, intent)
        assertNotNull(feed(SecurityCenterBatteryHook))
        assertEquals(0, btLevel()?.toInt())
        advance(WidgetBatteryFreshness.TTL_MS - 1)
        receiver(SecurityCenterBatteryHook).onReceive(ctx, intent)
        receiver(OfficialWidgetBattery).onReceive(ctx, intent)
        assertEquals(at, field(feed(SecurityCenterBatteryHook)!!, "atElapsed").getLong(feed(SecurityCenterBatteryHook)))
        advance(1)
        assertNull("receiver must expire even without a provider query or App push", feed(SecurityCenterBatteryHook))
        assertNull(btLevel())
        val charge = both(ctx, WidgetChargeContract.ACTION)
        assertEquals(0, charge.getIntExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, -1))
        assertEquals(0L, charge.getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))
        assertEquals(0, charge.getIntExtra(WidgetChargeContract.EXTRA_VALID_UNTIL_SEC, -1))
        assertEquals(0, charge.getIntExtra(WidgetChargeContract.EXTRA_ART_ID, -1))
        val layout = both(ctx, WidgetLayoutContract.ACTION)
        assertEquals(0, layout.getIntExtra(WidgetLayoutContract.EXTRA_HAS_HEADSET, -1))
    }

    @Test fun caseOnlyExpiresOnBothHostsWithoutBecomingAnEarLevel() {
        for (caseLevel in listOf(50, 0)) {
            val at = SystemClock.elapsedRealtime()
            val intent = report(at, -1, -1, caseLevel)
            val ctx = RecordingContext(context)
            receiver(SecurityCenterBatteryHook).onReceive(ctx, intent)
            receiver(OfficialWidgetBattery).onReceive(ctx, intent)
            assertNotNull(feed(SecurityCenterBatteryHook))
            assertNull("a case value cannot stand in for an ear", btLevel())
            advance(WidgetBatteryFreshness.TTL_MS - 1)
            receiver(SecurityCenterBatteryHook).onReceive(ctx, intent)
            assertNotNull(feed(SecurityCenterBatteryHook))
            advance(1)
            assertNull(feed(SecurityCenterBatteryHook))
            val layout = both(ctx, WidgetLayoutContract.ACTION)
            assertEquals(0, layout.getIntExtra(WidgetLayoutContract.EXTRA_HAS_HEADSET, -1))
            assertEquals(0, layout.getIntExtra(WidgetLayoutContract.EXTRA_SLOT_W, -1))
            val charge = both(ctx, WidgetChargeContract.ACTION)
            assertEquals(0, charge.getIntExtra(WidgetChargeContract.EXTRA_CHARGE_CASE, -1))
            assertEquals(0L, charge.getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))
            assertEquals(0, charge.getIntExtra(WidgetChargeContract.EXTRA_VALID_UNTIL_SEC, -1))
            assertEquals(0, charge.getIntExtra(WidgetChargeContract.EXTRA_ART_ID, -1))
        }
    }

    @Test fun aNewReportWithTheSameNumbersReplacesTheOldExpiry() {
        val first = SystemClock.elapsedRealtime()
        receiver(SecurityCenterBatteryHook).onReceive(context, report(first))
        advance(Duration.ofMinutes(2).toMillis())
        val newer = SystemClock.elapsedRealtime()
        receiver(SecurityCenterBatteryHook).onReceive(context, report(newer))
        advance(Duration.ofMinutes(8).toMillis())
        assertNotNull("the previous report's timeout cannot clear a new report", feed(SecurityCenterBatteryHook))
        advance(Duration.ofMinutes(2).toMillis())
        assertNull(feed(SecurityCenterBatteryHook))
    }

    @Test fun staleAndFutureReportsAreWithdrawnOnReceipt() {
        val now = SystemClock.elapsedRealtime()
        for (at in listOf(0L, now + 1)) {
            receiver(SecurityCenterBatteryHook).onReceive(context, report(at))
            receiver(OfficialWidgetBattery).onReceive(context, report(at))
            assertNull(feed(SecurityCenterBatteryHook))
            assertNull(btLevel())
        }
    }

    @Test fun repeatedUnknownReportsDoNotKeepTriggeringTheSlowProviderQuery() {
        val at = SystemClock.elapsedRealtime()
        receiver(SecurityCenterBatteryHook).onReceive(context, report(at))
        receiver(SecurityCenterBatteryHook).onReceive(context, report(at, -1, -1, -1))
        val resolver = shadowOf(context.contentResolver)
        val count = resolver.notifiedUris.size
        receiver(SecurityCenterBatteryHook).onReceive(context, report(at, -1, -1, -1))
        receiver(SecurityCenterBatteryHook).onReceive(context, report(0))
        assertEquals(count, resolver.notifiedUris.size)
    }

    private fun both(ctx: RecordingContext, action: String): Intent {
        val copies = ctx.sent.filter { it.action == action }.takeLast(2)
        assertEquals(setOf("com.miui.home", "com.miui.personalassistant"), copies.map { it.`package` }.toSet())
        fun extras(intent: Intent) = intent.extras!!.keySet().associateWith { intent.extras!!.get(it) }
        assertEquals(extras(copies[0]), extras(copies[1]))
        return copies[0]
    }
    private fun renew() = me.hyperpods.bridge.xposed.SupportLeaseFixture.grant(
        support.address, support.session, publisher = support.publisher)
    private fun advance(ms: Long) {
        var remaining = ms
        while (remaining > 0) {
            renew()
            val step = minOf(remaining, 10_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
            remaining -= step
        }
    }

    @Test fun staleSessionAndUnknownDeviceCannotOverwriteCurrentBattery() {
        val at = SystemClock.elapsedRealtime()
        receiver(OfficialWidgetBattery).onReceive(context, report(at))
        assertEquals(0, btLevel()?.toInt())
        val stale = report(at, 99, 99).putExtra("support_session", support.session - 1)
        receiver(OfficialWidgetBattery).onReceive(context, stale)
        receiver(SecurityCenterBatteryHook).onReceive(context, stale)
        assertEquals(0, btLevel()?.toInt())
        val unknown = report(at, 99, 99).putExtra(BatteryFeedContract.EXTRA_ADDRESS, "11:22:33:44:55:66")
        receiver(OfficialWidgetBattery).onReceive(context, unknown)
        assertEquals(0, btLevel()?.toInt())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30_000))
        assertNull("lease expiration invalidates cached levels even while sample is fresh", btLevel())
    }

    @Test fun slotOwnershipAndExplicitResendReachBothHostsWithoutRenewingReadingTime() {
        val ctx = RecordingContext(context)
        val at = SystemClock.elapsedRealtime()
        receiver(SecurityCenterBatteryHook).onReceive(ctx, report(at))
        val publish = SecurityCenterBatteryHook.javaClass.getDeclaredMethod("publishLayout",
            Context::class.java, OfficialHeadsetSlotLayout.Slots::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val cases = listOf(
            OfficialHeadsetSlotLayout.resolve(0, 74, 50, null, -1, -1),
            OfficialHeadsetSlotLayout.resolve(-1, 0, 50, null, -1, -1),
            OfficialHeadsetSlotLayout.resolve(20, 90, 50, "60", 0, -1),
            OfficialHeadsetSlotLayout.resolve(20, 90, 50, null, -1, 80),
            OfficialHeadsetSlotLayout.resolve(20, 90, 50, "60", 0, 80))
        for (slots in cases) {
            ctx.sent.clear()
            publish.invoke(SecurityCenterBatteryHook, ctx, slots, true)
            assertEquals(2, ctx.sent.size)
            val first = both(ctx, WidgetLayoutContract.ACTION)
            assertEquals(slots.gameKind.code, first.getIntExtra(WidgetLayoutContract.EXTRA_SLOT_G, -1))
            assertEquals(slots.wearKind.code, first.getIntExtra(WidgetLayoutContract.EXTRA_SLOT_W, -1))
            assertEquals(if (slots.headsetIsRight) 1 else 0, first.getIntExtra(WidgetLayoutContract.EXTRA_SLOT_0, -1))
            assertEquals(1, first.getIntExtra(WidgetLayoutContract.EXTRA_HAS_HEADSET, -1))
            ctx.sent.clear()
            receiver(SecurityCenterBatteryHook).onReceive(ctx, Intent(WidgetLayoutContract.ACTION_REQUEST))
            assertEquals(2, ctx.sent.size)
            assertEquals(first.extras!!.toString(), both(ctx, WidgetLayoutContract.ACTION).extras!!.toString())
            assertEquals(at, field(feed(SecurityCenterBatteryHook)!!, "atElapsed").getLong(feed(SecurityCenterBatteryHook)))
        }
        ctx.sent.clear()
        receiver(SecurityCenterBatteryHook).onReceive(ctx, report(0).putExtra(BatteryFeedContract.EXTRA_CLEAR, true))
        assertEquals(0, both(ctx, WidgetLayoutContract.ACTION).getIntExtra(WidgetLayoutContract.EXTRA_HAS_HEADSET, -1))
        assertEquals(0L, both(ctx, WidgetChargeContract.ACTION).getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))
        assertEquals(0, both(ctx, WidgetChargeContract.ACTION).getIntExtra(WidgetChargeContract.EXTRA_VALID_UNTIL_SEC, -1))
        assertEquals(0, both(ctx, WidgetChargeContract.ACTION).getIntExtra(WidgetChargeContract.EXTRA_ART_ID, -1))
    }

    @Test fun failedHomeBroadcastDoesNotBlockAppVault() {
        val sent = mutableListOf<Intent>()
        val ctx = object : ContextWrapper(context) {
            override fun sendBroadcast(intent: Intent) {
                if (intent.`package` == "com.miui.home") throw IllegalStateException("host send failed")
                sent += intent
            }
        }
        WidgetHostBroadcasts.send(ctx, Intent(WidgetChargeContract.ACTION).putExtra("chargeRight", 1))
        assertEquals("com.miui.personalassistant", sent.single().`package`)
        assertEquals(1, sent.single().getIntExtra("chargeRight", 0))
    }

    @Test fun accessRevocationWithdrawsOwnedSlotsAndReactivationRequestsFreshState() {
        val ctx = RecordingContext(context)
        field(SecurityCenterBatteryHook, "receiverInstalled").setBoolean(SecurityCenterBatteryHook, false)
        SecurityCenterBatteryHook.javaClass.getDeclaredMethod("ensureReceiver", Any::class.java)
            .apply { isAccessible = true }.invoke(SecurityCenterBatteryHook, WidgetHost(ctx))
        field(OfficialWidgetBattery, "receiverInstalled").setBoolean(OfficialWidgetBattery, false)
        OfficialWidgetBattery.attach(ctx)
        val peripheralsType = SecurityCenterBatteryHook.javaClass.declaredClasses.single { it.simpleName == "Peripherals" }
        val cached = peripheralsType.declaredConstructors.single { it.parameterCount == 5 }.apply { isAccessible = true }
            .newInstance("63", 0, 80, 70, SystemClock.elapsedRealtime())
        field(SecurityCenterBatteryHook, "peripherals").set(SecurityCenterBatteryHook, cached)
        val at = SystemClock.elapsedRealtime()
        receiver(SecurityCenterBatteryHook).onReceive(ctx, report(at))
        receiver(OfficialWidgetBattery).onReceive(ctx, report(at))
        assertNotNull(feed(SecurityCenterBatteryHook))
        assertEquals(0, btLevel()?.toInt())
        ctx.sent.clear()
        me.hyperpods.bridge.xposed.SystemEnhancementGateFixture.setPaused(true)
        me.hyperpods.bridge.xposed.SystemEnhancementGate::class.java.getDeclaredMethod("changed")
            .apply { isAccessible = true }.invoke(me.hyperpods.bridge.xposed.SystemEnhancementGate)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(feed(SecurityCenterBatteryHook))
        assertTrue((field(OfficialWidgetBattery, "slots").get(OfficialWidgetBattery) as Map<*, *>).isEmpty())
        assertEquals(0, both(ctx, WidgetLayoutContract.ACTION).getIntExtra(WidgetLayoutContract.EXTRA_HAS_HEADSET, -1))
        assertEquals(0L, both(ctx, WidgetChargeContract.ACTION).getLongExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, -1))
        assertEquals(0, both(ctx, WidgetChargeContract.ACTION).getIntExtra(WidgetChargeContract.EXTRA_VALID_UNTIL_SEC, -1))
        assertEquals(0, both(ctx, WidgetChargeContract.ACTION).getIntExtra(WidgetChargeContract.EXTRA_ART_ID, -1))
        assertSame("wearable, gamepad and keyboard cache remains owned by the host", cached,
            field(SecurityCenterBatteryHook, "peripherals").get(SecurityCenterBatteryHook))
        receiver(SecurityCenterBatteryHook).onReceive(ctx, report(at))
        receiver(OfficialWidgetBattery).onReceive(ctx, report(at))
        assertNull(feed(SecurityCenterBatteryHook))
        assertNull(btLevel())

        ctx.sent.clear()
        me.hyperpods.bridge.xposed.SystemEnhancementGateFixture.setPaused(false)
        me.hyperpods.bridge.xposed.SystemEnhancementGate::class.java.getDeclaredMethod("changed")
            .apply { isAccessible = true }.invoke(me.hyperpods.bridge.xposed.SystemEnhancementGate)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ctx.sent.any { it.action == "me.hyperpods.bridge.REQUEST_STATE" })
        assertNull("activation does not revive withdrawn samples", feed(SecurityCenterBatteryHook))
        receiver(SecurityCenterBatteryHook).onReceive(ctx, report(SystemClock.elapsedRealtime()))
        receiver(OfficialWidgetBattery).onReceive(ctx, report(SystemClock.elapsedRealtime()))
        assertNotNull(feed(SecurityCenterBatteryHook))
        assertEquals(0, btLevel()?.toInt())
    }

}
