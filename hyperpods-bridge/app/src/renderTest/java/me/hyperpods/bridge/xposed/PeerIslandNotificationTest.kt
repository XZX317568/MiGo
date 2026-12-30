package me.hyperpods.bridge.xposed

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import java.io.File
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.PeerAudioBridge
import me.hyperpods.bridge.service.InternalControlService
import me.hyperpods.bridge.service.PeerIslandPublisher
import me.hyperpods.bridge.ui.AppleDeviceArt
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * Executes the production publisher and the receiver registered by NativePeerIsland.attach.
 * Only the cross-package broadcast transport is recorded; Android notification/PI/clock objects
 * are real Robolectric classes. The ROM's visual animation and timeout scheduler remain device
 * acceptance checks; this verifies each renewed notification's actual payload and Android lease.
 *
 * Install in app/src/renderTest/java/me/hyperpods/bridge/xposed/PeerIslandNotificationTest.kt.
 * Run through tools/_gradle.ps1 with -PhpUiRender and --tests "*PeerIslandNotificationTest".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class PeerIslandNotificationTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private lateinit var host: HostContext
    private lateinit var sender: SenderContext
    private lateinit var publisher: PeerIslandPublisher
    private var refreshes = 0
    private var support: me.hyperpods.bridge.protocol.DeviceSupportChannel.Token? = null
    private val notifications = mutableListOf<Notification>()

    data class Registration(val receiver: BroadcastReceiver, val filter: IntentFilter,
        val permission: String?, val scheduler: Handler?, val flags: Int)

    class HostContext(base: Context, private val runtimePackage: String = "com.xiaomi.bluetooth") : ContextWrapper(base) {
        val registrations = mutableListOf<Registration>()
        override fun getPackageName() = runtimePackage
        override fun getApplicationContext(): Context = this
        override fun createPackageContext(packageName: String, flags: Int): Context {
            require(packageName == BuildConfig.APPLICATION_ID)
            return baseContext
        }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter,
            permission: String?, scheduler: Handler?, flags: Int): Intent? {
            registrations += Registration(requireNotNull(receiver), filter, permission, scheduler, flags)
            return null
        }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter,
            permission: String?, scheduler: Handler?): Intent? =
            registerReceiver(receiver, filter, permission, scheduler, 0)
    }

    class SenderContext(base: Context, private val transport: (Intent) -> Unit) : ContextWrapper(base) {
        val sent = mutableListOf<Intent>()
        override fun getPackageName() = BuildConfig.APPLICATION_ID
        override fun getApplicationContext(): Context = this
        override fun sendBroadcast(intent: Intent) {
            val copy = Intent(intent)
            sent += copy
            transport(copy)
        }
    }

    class HostObject(@JvmField val mContext: Context)

    @Before fun setUp() {
        me.hyperpods.bridge.SystemHostFixture.install(app, PeerIslandPublisher.NOTIFICATION_HOST)
        resetNativeState()
        manager.cancelAll()
        notifications.clear()
        SystemEnhancementGateFixture.enable(app)
        PeerIslandSettingFixture.install(app)
        host = HostContext(app)
        // Invoke the production attachment entry, avoiding a synthetic ROM constructor.
        attach(host)
        idle()
        sender = SenderContext(app, ::deliver)
        refreshes = 0
        publisher = PeerIslandPublisher(sender, { support }) { refreshes++ }
    }

    @After fun tearDown() {
        if (::publisher.isInitialized) { publisher.stop(); idle() }
        manager.cancelAll()
        resetNativeState()
    }

    @Test fun receiverRegistrationUsesSignaturePermissionAndVersionedFlags() {
        assertEquals("com.android.bluetooth", PeerAudioBridge.HOST)
        assertEquals("com.xiaomi.bluetooth", host.packageName)
        val registration = host.registrations.single { it.filter.hasAction(PeerIslandPublisher.ACTION) }
        assertEquals(PeerIslandPublisher.ACTION, registration.filter.getAction(0))
        assertEquals(ModuleContract.A2DP_CONTROL_PERMISSION, registration.permission)
        assertEquals(if (Build.VERSION.SDK_INT >= 33) Context.RECEIVER_EXPORTED else 0, registration.flags)
        assertSame(Looper.getMainLooper(), requireNotNull(registration.scheduler).looper)
    }

    @Test fun thirtySecondHeartbeatsRenewPastTwoMinutesWithoutRepeatExpansion() {
        publish(snapshot())
        assertEquals(1, sender.sent.size)
        assertFalse(params(notifications.single()).getBoolean("islandFirstFloat"))
        advance(29_999)
        assertEquals("An unchanged payload is not resent before 30 seconds", 1, sender.sent.size)
        advance(1)
        assertEquals(2, sender.sent.size)
        advance(120_000)
        assertEquals("First publication plus renewals at 30/60/90/120/150 seconds", 6, sender.sent.size)
        assertEquals("renewal runs every 30s instead of 1Hz polling", 5, refreshes)
        assertEquals(6, notifications.size)
        sender.sent.zipWithNext().forEach { (previous, next) ->
            assertEquals(30_000L, next.getLongExtra("sent", -1) - previous.getLongExtra("sent", -1))
        }
        notifications.forEach { notification ->
            val v2 = params(notification)
            assertFalse(v2.getBoolean("islandFirstFloat"))
            assertFalse(v2.getBoolean("enableFloat"))
            assertEquals(2, v2.getInt("timeout"))
            assertEquals(120, v2.getJSONObject("param_island").getInt("islandTimeout"))
            assertEquals(5, v2.getJSONObject("param_island").getInt("expandedTime"))
            assertEquals(120_000L, notification.timeoutAfter)
            assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        }
        val channel = manager.getNotificationChannel("hyperpods_peer_occupancy")
        assertNotNull(channel)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        assertNotNull(currentNotification())
    }

    @Test fun androidStackIsRejectedWithoutBlockingTheXiaomiNotificationHost() {
        resetNativeState()
        PeerIslandSettingFixture.install(app)
        host.registrations.clear()
        val audioStack = HostContext(app, "com.android.bluetooth")
        attach(audioStack)
        assertTrue("The audio stack does not own the ROM island notification", audioStack.registrations.isEmpty())
        assertEquals(false, nativeField("registered"))
        attach(host)
        assertEquals(1, host.registrations.count { it.filter.hasAction(PeerIslandPublisher.ACTION) })
        publish(snapshot())
        assertNotNull(currentNotification())
    }

    @Test fun nativeActionKeepsAnImmutableExplicitSessionScopedForegroundCommand() {
        publish(snapshot())
        val original = returnIntent(sender.sent.last())
        val originalShadow = shadowOf(original)
        assertTrue(originalShadow.isForegroundService)
        assertTrue(originalShadow.isImmutable)
        assertEquals(BuildConfig.APPLICATION_ID, original.creatorPackage)
        val command = originalShadow.savedIntent
        assertEquals(ComponentName(BuildConfig.APPLICATION_ID, InternalControlService::class.java.name), command.component)
        assertEquals(PeerIslandPublisher.RETURN_ACTION, command.action)
        assertEquals("hyperpods://peer-return/${me.hyperpods.bridge.service.NotificationCommandScope.publisher}/$ADDRESS/41/7", command.dataString)
        assertEquals(ADDRESS, command.getStringExtra("address"))
        assertEquals(41L, command.getLongExtra("session", -1))
        assertEquals(7L, command.getLongExtra("generation", -1))
        assertTrue(command.getBooleanExtra(InternalControlService.EXTRA_REQUIRE_FOREGROUND, false))
        val firstNotification = requireNotNull(currentNotification())
        val actionKey = params(firstNotification).getJSONArray("actions").getJSONObject(0).getString("action")
        assertEquals("hyperpods.reclaim", actionKey)
        @Suppress("DEPRECATION") val bundled = firstNotification.extras.getBundle("miui.focus.actions")
            ?.getParcelable<Notification.Action>(actionKey)
        assertEquals(original, bundled?.actionIntent)
        assertEquals(original, firstNotification.actions.single().actionIntent)

        publish(snapshot(session = 42, generation = 8))
        val next = returnIntent(sender.sent.last())
        assertNotEquals(original, next)
        assertEquals("hyperpods://peer-return/${me.hyperpods.bridge.service.NotificationCommandScope.publisher}/$ADDRESS/42/8", shadowOf(next).savedIntent.dataString)
        assertEquals("Old capability must retain its original session", 41L,
            originalShadow.savedIntent.getLongExtra("session", -1))
        assertFalse(params(requireNotNull(currentNotification())).getBoolean("islandFirstFloat"))
    }

    @Test fun chineseStatesUpdateImmediatelyAndRemoveUnsafeActions() = assertStateText(chinese = true)

    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun englishStatesUpdateImmediatelyAndRemoveUnsafeActions() = assertStateText(chinese = false)

    @Test fun aLocalCallAfterConfirmedReturnAgreesWithTheAppAndHub() = assertCallPrecedence(chinese = true)

    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun anEnglishLocalCallAfterConfirmedReturnAgreesWithTheAppAndHub() = assertCallPrecedence(chinese = false)

    private fun assertCallPrecedence(chinese: Boolean) {
        // refreshPeerCallState sets localCall immediately. It cancels a requesting
        // return, but a recently confirmed phase remains until its normal cleanup.
        val value = snapshot(phase = "confirmed", localCall = true)
        assertEquals(me.hyperpods.bridge.ui.PeerAudioPresentation.State.LOCAL_CALL,
            me.hyperpods.bridge.ui.PeerAudioPresentation.from(value).state)
        publish(value)
        val notification = requireNotNull(currentNotification())
        assertEquals(if (chinese) "本机通话中" else "Call on this phone",
            notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val v2 = params(notification)
        val compact = if (chinese) "通话中" else "On call"
        assertEquals(compact, v2.getString("ticker"))
        assertEquals(compact, v2.getJSONObject("param_island").getJSONObject("bigIslandArea")
            .getJSONObject("textInfo").getString("title"))
        assertFalse(v2.has("actions"))
        assertTrue(notification.actions.isNullOrEmpty())
    }

    @Test fun disconnectedHiddenClearAndStopWithdrawAndCancelHeartbeats() {
        publish(snapshot())
        publish(snapshot(connected = false))
        assertNull(currentNotification())
        assertTrue(sender.sent.last().getBooleanExtra("clear", false))
        val afterDisconnect = sender.sent.size
        advance(31_000)
        assertEquals(afterDisconnect, sender.sent.size)

        publish(snapshot())
        assertFalse(params(requireNotNull(currentNotification())).getBoolean("islandFirstFloat"))
        publish(snapshot(visible = false))
        assertNull(currentNotification())
        publish(snapshot())
        publisher.clear(); idle()
        assertNull(currentNotification())
        publish(snapshot())
        publisher.stop(); idle()
        assertNull(currentNotification())
        val afterStop = sender.sent.size
        publish(snapshot(session = 99))
        advance(150_000)
        assertEquals(afterStop, sender.sent.size)
    }

    private fun assertStateText(chinese: Boolean) {
        var previousCompact: Bitmap? = null
        fun check(value: ControlUiSnapshot, zh: String, en: String, compactZh: String, compactEn: String,
            actionable: Boolean, earphoneName: String = "AirPods Pro") {
            val previousCount = sender.sent.size
            publish(value)
            assertEquals(previousCount + 1, sender.sent.size)
            val notification = requireNotNull(currentNotification())
            val content = if (chinese) zh else en
            val compact = if (chinese) compactZh else compactEn
            assertEquals(content, notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(earphoneName, notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            val v2 = params(notification)
            val islandText = v2.getJSONObject("param_island").getJSONObject("bigIslandArea").getJSONObject("textInfo")
            assertEquals(compact, islandText.getString("title"))
            assertFalse("Long names and detailed status belong only in the expanded card", islandText.has("content"))
            assertEquals(compact, v2.getString("ticker"))
            assertEquals(earphoneName, v2.getJSONObject("iconTextInfo").getString("title"))
            assertEquals(content, v2.getJSONObject("iconTextInfo").getString("content"))
            val (compactBitmap, productBitmap) = pictures(notification)
            previousCompact?.let { assertTrue("Status updates keep the same compact glyph", it.sameAs(compactBitmap)) }
            previousCompact?.recycle()
            previousCompact = compactBitmap
            val expectedProduct = AppleDeviceArt.bitmap(app, AppleDeviceArt.of("A3047")!!.product, 160)
            assertTrue("Expanded card retains the current model artwork", expectedProduct.sameAs(productBitmap))
            expectedProduct.recycle()
            productBitmap.recycle()
            assertEquals(actionable, v2.has("actions"))
            assertEquals(actionable, notification.extras.containsKey("miui.focus.actions"))
            assertEquals(actionable, !notification.actions.isNullOrEmpty())
            if (actionable) assertEquals(if (chinese) "切回本机" else "Switch back",
                v2.getJSONArray("actions").getJSONObject(0).getString("actionTitle"))
        }
        check(snapshot(), "已移到 iPhone", "Moved to iPhone", "占用", "In use", true)
        check(snapshot(name = ""), "其他设备正在使用", "In use on another device", "占用", "In use", true)
        val longEarphoneName = "我的 AirPods Pro 第二代 USB-C 耳机"
        val longPeerName = "客厅里的 MacBook Pro 工作电脑"
        check(snapshot(name = longPeerName, earphoneName = longEarphoneName), "已移到 $longPeerName",
            "Moved to $longPeerName", "占用", "In use", true, longEarphoneName)
        // Deliberately leave canReturn=true: the receiver independently removes actions.
        check(snapshot(occupancy = "remote_call"), "iPhone正在通话", "Call on iPhone", "通话中", "On call", false)
        check(snapshot(localCall = true), "本机通话中", "Call on this phone", "通话中", "On call", false)
        check(snapshot(unavailable = true), "手机音频状态暂不可用", "Phone audio status unavailable",
            "暂不可用", "Unavailable", false)
        check(snapshot(phase = "requesting"), "正在切回…", "Switching back…", "切回中", "Switching", false)
        check(snapshot(phase = "confirmed"), "已切回本机", "Switched back to this phone", "已切回", "Returned", false)
        check(snapshot(phase = "failed"), "未能切回", "Couldn’t switch back", "切回失败", "Try again", true)
        assertTrue(notifications.all { !params(it).getBoolean("islandFirstFloat") })
        previousCompact?.recycle()
    }

    @Test @Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h800dp-notnight-mdpi")
    fun compactIconIsWhiteAndTransparentInLightTheme() = renderCompactArt("light")

    @Test @Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun compactIconIsWhiteAndTransparentInDarkTheme() = renderCompactArt("dark")

    @Test fun productNamesMatchEveryPackagedModel() {
        for ((number, spec) in AppleDeviceArt.byNumber) {
            assertEquals(number, app.resources.getResourceEntryName(spec.product), spec.productName)
        }
        assertNull(AppleDeviceArt.notificationProduct(app.resources, "AirPods Pro", 160))
        assertNull(AppleDeviceArt.notificationProduct(app.resources, null, 160))
    }

    @Test fun usbCPro2IgnoresOldHookIdNowOccupiedByPowerbeatsLeft() {
        val wrong = AppleDeviceArt.bitmap(app, R.drawable.pair_powerbeatspro_left, 160)
        val expected = AppleDeviceArt.bitmap(app, R.drawable.pair_pro2, 160)
        // Simulate a resident hook whose numeric product field belongs to the old APK.
        withProduct("A3049", { it.copy(product = R.drawable.pair_powerbeatspro_left) }) {
            publish(snapshot(model = "A3049", name = ""))
            val posted = requireNotNull(currentNotification())
            val (glyph, actual) = pictures(posted)
            assertFalse(wrong.sameAs(actual))
            assertTrue(expected.sameAs(actual))
            assertFalse(glyph.sameAs(actual))
            assertEquals(R.drawable.ic_notification, posted.smallIcon.resId)
            assertEquals(1, posted.actions.size)
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { dir ->
                File(dir).mkdirs()
                for ((name, image) in mapOf("collision" to wrong, "PIC-A3049" to actual, "compact" to glyph)) {
                    File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
        }
    }

    @Test fun lightningPro2UsesTheSamePairDespiteMisleadingAlias() {
        publish(snapshot(model = "A2698", earphoneName = "AirPods 3"))
        val actual = pictures(requireNotNull(currentNotification())).second
        assertTrue(AppleDeviceArt.bitmap(app, R.drawable.pair_pro2, 160).sameAs(actual))
    }

    @Test fun airPods3DoesNotBorrowTheProTitleArtwork() {
        publish(snapshot(model = "A2565"))
        val actual = pictures(requireNotNull(currentNotification())).second
        assertTrue(AppleDeviceArt.bitmap(app, R.drawable.pair_airpods3, 160).sameAs(actual))
    }

    @Test fun missingProductKeepsNeutralGlyphAndReturnAction() {
        withProduct("A3049", { it.copy(productName = "pair_unavailable") }) {
            publish(snapshot(model = "A3049"))
            val posted = requireNotNull(currentNotification())
            val (glyph, actual) = pictures(posted)
            assertTrue(glyph.sameAs(actual))
            assertEquals(1, posted.actions.size)
        }
    }

    private fun withProduct(number: String, change: (AppleDeviceArt.Spec) -> AppleDeviceArt.Spec, test: () -> Unit) {
        val entries = AppleDeviceArt.byNumber as MutableMap
        val original = entries.getValue(number)
        entries[number] = change(original)
        try { test() } finally { entries[number] = original }
    }

    /** Read the actual posted notification, including each of the ROM's picture references. */
    private fun pictures(notification: Notification): Pair<Bitmap, Bitmap> {
        val v2 = params(notification)
        val island = v2.getJSONObject("param_island")
        val compactKey = island.getJSONObject("bigIslandArea").getJSONObject("imageTextInfoLeft")
            .getJSONObject("picInfo").getString("pic")
        assertEquals(compactKey, island.getJSONObject("smallIslandArea").getJSONObject("picInfo").getString("pic"))
        assertEquals(compactKey, v2.getString("tickerPic"))
        val productKey = v2.getJSONObject("iconTextInfo").getJSONObject("animIconInfo").getString("src")
        assertNotEquals("Small surfaces must not shrink the product-and-case picture", productKey, compactKey)
        val bundle = requireNotNull(notification.extras.getBundle("miui.focus.pics"))
        fun bitmap(key: String): Bitmap {
            @Suppress("DEPRECATION") val icon = requireNotNull(bundle.getParcelable<Icon>(key))
            val drawable = requireNotNull(icon.loadDrawable(app))
            val image = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, 160, 160)
            drawable.draw(Canvas(image))
            return image
        }
        return bitmap(compactKey) to bitmap(productKey)
    }

    private fun renderCompactArt(theme: String) {
        publish(snapshot())
        val (glyph, product) = pictures(requireNotNull(currentNotification()))
        var left = glyph.width
        var top = glyph.height
        var right = -1
        var bottom = -1
        for (y in 0 until glyph.height) for (x in 0 until glyph.width) {
            val pixel = glyph.getPixel(x, y)
            if (Color.alpha(pixel) > 0) {
                assertEquals("The compact glyph cannot inherit the App's blue tint", 0xFFFFFF, pixel and 0xFFFFFF)
                left = minOf(left, x); right = maxOf(right, x)
                top = minOf(top, y); bottom = maxOf(bottom, y)
            }
        }
        assertTrue("Glyph is present with a transparent outer margin", left in 8..30 && top in 8..30)
        assertTrue(right in 129..151 && bottom in 129..151)
        assertTrue(kotlin.math.abs(left + right - 159) <= 2)
        assertTrue(kotlin.math.abs(top + bottom - 159) <= 2)
        assertFalse(product.sameAs(glyph))
        val output = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it, "peer-icon-$theme") }
        if (output != null) {
            output.mkdirs()
            fun save(bitmap: Bitmap, name: String) {
                File(output, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            save(glyph, "compact-transparent.png")
            save(product, "expanded-product.png")
            // A labelled size proof from the production bitmaps, not a reproduction of the ROM UI.
            val proof = Bitmap.createBitmap(680, 390, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(proof)
            canvas.drawColor(Color.rgb(238, 240, 244))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            paint.color = Color.rgb(30, 32, 38); paint.textSize = 18f
            canvas.drawText("Compact bitmap size proof / $theme", 24f, 30f, paint)
            paint.textSize = 15f
            canvas.drawText("Before: product artwork", 24f, 62f, paint)
            canvas.drawText("After: cross-device glyph", 348f, 62f, paint)
            for ((row, size) in listOf(20, 24, 28).withIndex()) {
                val y = 78 + row * 66
                for ((column, image) in listOf(product, glyph).withIndex()) {
                    val x = 24 + column * 324
                    paint.color = Color.BLACK
                    canvas.drawRoundRect(RectF(x.toFloat(), y.toFloat(), x + 228f, y + 44f), 22f, 22f, paint)
                    val iconTop = y + (44 - size) / 2
                    canvas.drawBitmap(image, null, Rect(x + 16, iconTop, x + 16 + size, iconTop + size), paint)
                    paint.color = Color.WHITE; paint.textSize = 16f
                    canvas.drawText("占用", x + 16f + size + 10, y + 28f, paint)
                    paint.color = Color.rgb(70, 74, 82); paint.textSize = 13f
                    canvas.drawText("${size}px", x + 240f, y + 28f, paint)
                }
            }
            paint.color = Color.BLACK
            canvas.drawRoundRect(RectF(24f, 288f, 120f, 384f), 24f, 24f, paint)
            canvas.drawBitmap(glyph, null, Rect(36, 300, 108, 372), paint)
            paint.color = Color.rgb(70, 74, 82); paint.textSize = 14f
            canvas.drawText("3x detail of the 24px glyph", 140f, 338f, paint)
            save(proof, "size-proof.png")
            proof.recycle()
        }
        glyph.recycle()
        product.recycle()
    }

    @Test fun unavailablePublisherStateRemovesActionsAndHostRejectsAStalePendingIntent() {
        publish(snapshot())
        val stale = returnIntent(sender.sent.last())
        publish(snapshot(unavailable = true, phase = "confirmed"))
        assertEquals("UNAVAILABLE", me.hyperpods.bridge.ui.PeerAudioPresentation.from(
            snapshot(unavailable = true, phase = "confirmed")).state.name)
        val update = sender.sent.last()
        assertTrue(update.getBooleanExtra("local_audio_unavailable", false))
        assertFalse(update.hasExtra("return"))
        deliver(Intent(update).putExtra("return", stale)); idle()
        val notification = requireNotNull(currentNotification())
        assertFalse(params(notification).has("actions"))
        assertTrue(notification.actions.isNullOrEmpty())
        publish(snapshot())
        assertNotNull(returnIntent(sender.sent.last()))
    }

    @Test fun disablingWithdrawsImmediatelyAndLatePacketsAndRenewalsStayHidden() {
        publish(snapshot())
        val inFlight = Intent(sender.sent.last())
        val preference = me.hyperpods.bridge.service.PeerIslandPreferences
        preference.setEnabled(app, false); idle()
        assertNull(currentNotification())
        assertTrue(sender.sent.last().getBooleanExtra("clear", false))
        val count = sender.sent.size
        val refreshCount = refreshes
        deliver(inFlight); idle()
        assertNull("already queued packets must obey the current preference", currentNotification())
        publish(snapshot()); advance(31_000)
        assertNull(currentNotification())
        assertEquals(count, sender.sent.size)
        assertEquals("disabled island must not keep its one-second refresh", refreshCount, refreshes)
        assertTrue(me.hyperpods.bridge.service.LidIslandPreferences.enabled(app))
        assertFalse(me.hyperpods.bridge.service.LidPopupPreferences.enabled(app))
        assertNull(shadowOf(app as Application).nextStartedService)

        preference.setEnabled(app, true); idle()
        assertNull("enabling does not restore a cached old publication", currentNotification())
        publish(snapshot(session = 42, generation = 8))
        assertNotNull(currentNotification())
        assertEquals("$ADDRESS/42/8", sender.sent.last().getStringExtra("key"))
    }

    @Test fun hostObservesPreferenceWithoutAnAlivePublisher() {
        publish(snapshot())
        val packet = Intent(sender.sent.last())
        publisher.stop(); idle()
        // A host may outlive its App service. Exercise its actual provider observer.
        deliver(packet); idle()
        assertNotNull(currentNotification())
        me.hyperpods.bridge.service.PeerIslandPreferences.setEnabled(app, false); idle()
        assertNull(currentNotification())
        deliver(packet); idle()
        assertNull(currentNotification())
    }

    @Test fun hostColdStartReadsTheDisabledPreferenceBeforeShowingAnInFlightPacket() {
        publish(snapshot())
        val packet = Intent(sender.sent.last())
        me.hyperpods.bridge.service.PeerIslandPreferences.setEnabled(app, false); idle()
        resetNativeState()
        host.registrations.clear()
        PeerIslandSettingFixture.install(app)
        attach(host)
        deliver(packet); idle()
        assertNull(currentNotification())
    }

    private fun snapshot(session: Long = 41, generation: Long = 7, name: String = "iPhone",
        occupancy: String = "remote_media", phase: String = "idle", localCall: Boolean = false,
        connected: Boolean = true, visible: Boolean = true, earphoneName: String = "AirPods Pro",
        unavailable: Boolean = false, model: String = "A3047") = ControlUiSnapshot(
        sessionId = session, capturedAtElapsedMs = SystemClock.elapsedRealtime(), deviceAddress = ADDRESS,
        connected = connected, linkState = 0,
        textValues = mapOf("device_name" to earphoneName, "model_number" to model,
            "peer_generation" to generation.toString(), "peer_name" to name,
            "peer_occupancy" to occupancy, "peer_phase" to phase),
        booleanValues = mapOf("peer_visible" to visible, "peer_can_return" to true, "peer_local_call" to localCall,
            "peer_local_audio_unavailable" to unavailable))

    private fun deliver(intent: Intent) {
        assertEquals(PeerIslandPublisher.ACTION, intent.action)
        assertEquals("com.xiaomi.bluetooth", intent.`package`)
        val registration = host.registrations.single { it.filter.hasAction(PeerIslandPublisher.ACTION) }
        requireNotNull(registration.scheduler).post {
            registration.receiver.onReceive(host, Intent(intent))
            if (!intent.getBooleanExtra("clear", false)) registration.scheduler.post {
                currentNotification()?.let { notifications += it }
            }
        }
    }

    private fun publish(value: ControlUiSnapshot) {
        val lease = SupportLeaseFixture.grant(ADDRESS, value.sessionId, value.textValues.getValue("model_number"), support?.publisher)
        support = me.hyperpods.bridge.protocol.DeviceSupportChannel.Token(lease.address, lease.publisher, lease.session)
        publisher.update(value); idle()
    }
    private fun attach(context: Context) {
        NativePeerIsland::class.java.getDeclaredMethod("attach", Any::class.java).apply {
            isAccessible = true
        }.invoke(NativePeerIsland, HostObject(context))
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun advance(ms: Long) {
        var remaining = ms
        while (remaining > 0) {
            support?.let { SupportLeaseFixture.grant(it.address, it.session, "A3047", it.publisher) }
            val step = minOf(remaining, 10_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
            remaining -= step
        }
    }
    private fun currentNotification(): Notification? = shadowOf(manager).getNotification("hyperpods.peer_occupancy", 0x48504F)
    private fun params(notification: Notification) = JSONObject(notification.extras.getString("miui.focus.param")!!).getJSONObject("param_v2")
    @Suppress("DEPRECATION") private fun returnIntent(intent: Intent) = requireNotNull(intent.getParcelableExtra<PendingIntent>("return"))
    private fun nativeField(name: String): Any? = NativePeerIsland::class.java.getDeclaredField(name).apply { isAccessible = true }.get(NativePeerIsland)
    private fun resetNativeState() {
        PeerIslandSettingFixture.resetHost()
        mapOf("registered" to false, "currentKey" to "", "lastMessage" to 0L).forEach { (name, value) ->
            NativePeerIsland::class.java.getDeclaredField(name).apply { isAccessible = true }.set(NativePeerIsland, value)
        }
    }

    companion object { private const val ADDRESS = "AA:BB:CC:DD:EE:FF" }
}
