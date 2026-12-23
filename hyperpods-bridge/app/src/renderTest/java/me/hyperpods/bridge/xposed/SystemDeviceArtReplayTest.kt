package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.XposedBridge
import java.io.File
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.AppleDeviceArt
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SystemDeviceArtReplayTest {
    companion object { private var hubApi: IAirPodsControl? = null }

    // Paid host fixtures establish a real support record; individual tests still revoke it.
    @Before fun supportedHostProcess() {
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 1)
        SupportLeaseFixture.resetHost()
        DeviceSupport::class.java.getDeclaredField("installed").apply { isAccessible = true }
            .setBoolean(DeviceSupport, false)
        DeviceSupport::class.java.getDeclaredField("lastActive").apply { isAccessible = true }
            .set(DeviceSupport, null)
        resetRecordedHubHooks()
        SystemEnhancementGateFixture.enable(context)
        SupportLeaseFixture.grant("00:11:22:33:44:55")
    }
    @After fun restoreGateMode() {
        hubApi = null
    }

    /** A replay process owns its hook callbacks. Other suites deliberately clear the recorder. */
    private fun resetRecordedHubHooks() {
        val registrations = HookRegistration::class.java.getDeclaredField("registrations")
            .apply { isAccessible = true }.get(HookRegistration)
        @Suppress("UNCHECKED_CAST")
        val installed = SuccessfulRegistration::class.java.getDeclaredField("installed")
            .apply { isAccessible = true }.get(registrations) as MutableSet<Pair<String, java.lang.reflect.Member>>
        installed.filter { it.first == "HyperPods/HubArt" }.forEach { key ->
            XposedBridge.hooks.remove(key.second)
            installed.remove(key)
        }
        val listener = NativeHubArt::class.java.getDeclaredField("supportListener").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (listener.get(NativeHubArt) as? (() -> Unit))?.invoke()
        listener.set(NativeHubArt, null)
        val handler = NativeHubArt::class.java.getDeclaredField("handler").apply { isAccessible = true }
            .get(NativeHubArt) as android.os.Handler
        @Suppress("UNCHECKED_CAST")
        val ticks = NativeHubArt::class.java.getDeclaredField("ticks").apply { isAccessible = true }
            .get(NativeHubArt) as MutableMap<android.view.View, Runnable>
        ticks.values.forEach(handler::removeCallbacks)
        ticks.clear()
        (NativeHubArt::class.java.getDeclaredField("targets").apply { isAccessible = true }
            .get(NativeHubArt) as MutableMap<*, *>).clear()
    }

    private fun assertReady(api: Api) {
        val support = DeviceSupport.enhancedLease(api.address)
        assertNotNull("fixture has current enhanced authority", support)
        assertNotNull("fixture exposes one matching local Binder snapshot", DeviceSupport.snapshot(api, support))
    }
    private val context: Context get() = RuntimeEnvironment.getApplication()
    class Icon(@JvmField var iconResName: String = "host.mp4", @JvmField var iconType: Int = 0,
        @JvmField var iconFormat: String = "mp4", @JvmField var category: String = "raw")
    class Area(@JvmField var iconParams: Icon? = Icon(), @JvmField val textParams: String = "74%")
    class Params(@JvmField val left: Area = Area(), @JvmField val right: Area = Area())
    class IslandHost {
        var state = -1
        var last: Params? = null
        fun getParamsForAirPods(ctx: Context): Params = Params()
        fun showConnectToastForAirPods(value: Int, device: BluetoothDevice, wear: Int) {
            state = value
            last = XposedHelpers.callMethod(this, "getParamsForAirPods", RuntimeEnvironment.getApplication()) as Params
            if (wear == -99) throw IllegalStateException("host failure")
        }
    }
    class Properties(var mac: String) {
        fun getString(key: String, default: String): String = if (key == "bluetooth_mac") mac else default
    }
    class Device(@JvmField val deviceProperties: Properties)
    private class Api : IAirPodsControl.Default() {
        var number = "A3049"
        var address = "00:11:22:33:44:55"
        var connected = true
        var session = 7L
        var snapshotReads = 0
        var duringRead: (() -> Unit)? = null
        private val binder by lazy { android.os.Binder().apply {
            attachInterface(this@Api, "me.hyperpods.bridge.IAirPodsControl")
        } }
        override fun asBinder() = binder
        override fun getUiSnapshot(): android.os.Bundle {
            snapshotReads++
            duringRead?.also { duringRead = null }?.invoke()
            return me.hyperpods.bridge.backend.ControlUiSnapshotCodec.encode(
                me.hyperpods.bridge.backend.ControlUiSnapshot(session, android.os.SystemClock.elapsedRealtime(),
                    address, connected, 0, mapOf("model_number" to number)))
        }
        override fun isConnected() = connected
        override fun getModelNumber() = number
        override fun getConnectedDeviceAddress() = address
    }

    private fun setEnhancementPaused(paused: Boolean) {
        SystemEnhancementGateFixture.setPaused(paused)
        SystemEnhancementGate::class.java.getDeclaredMethod("changed").apply { isAccessible = true }
            .invoke(SystemEnhancementGate)
    }

    @Test fun islandHookKeepsConnectedStateAndTextsAndBindsOnlyItsDevice() {
        setEnhancementPaused(false)
        NativeIslandArt.install(IslandHost::class.java)
        val host = IslandHost()
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("00:11:22:33:44:55")
        NativeDeviceArt.remember(device.address, "A3049")
        XposedHelpers.callMethod(host, "showConnectToastForAirPods", 2, device, 0)
        assertEquals(2, host.state) // original state-2 path executed, never cancelled
        for (area in listOf(host.last!!.left, host.last!!.right)) {
            assertEquals("74%", area.textParams)
            assertEquals("host.mp4", area.iconParams!!.iconResName)
            assertEquals("mp4", area.iconParams!!.iconFormat)
            assertEquals("raw", area.iconParams!!.category)
        }
        XposedHelpers.callMethod(host, "showConnectToastForAirPods", 1, device, 0)
        if (BuildConfig.PUBLIC_ARTWORK) assertHostIcons(host.last!!)
        else {
            assertTrue(host.last!!.left.iconParams!!.iconResName.contains("/${R.drawable.pair_pro2}"))
            assertEquals("png", host.last!!.left.iconParams!!.iconFormat)
            assertEquals("drawable", host.last!!.right.iconParams!!.category)
        }
        SupportLeaseFixture.grant(device.address, model = "A1523")
        NativeDeviceArt.remember(device.address, "A1523")
        XposedHelpers.callMethod(host, "showConnectToastForAirPods", 1, device, 0)
        if (BuildConfig.PUBLIC_ARTWORK) assertHostIcons(host.last!!)
        else assertTrue(host.last!!.left.iconParams!!.iconResName.endsWith("/${R.drawable.pair_airpods1}"))
        val other = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("00:11:22:33:44:66")
        XposedHelpers.callMethod(host, "showConnectToastForAirPods", 1, other, 0)
        assertEquals("host.mp4", host.last!!.left.iconParams!!.iconResName)
        runCatching { XposedHelpers.callMethod(host, "showConnectToastForAirPods", 1, device, -99) }
        val outside = XposedHelpers.callMethod(host, "getParamsForAirPods", context) as Params
        assertEquals("host.mp4", outside.left.iconParams!!.iconResName) // exceptional exit cleared target
        setEnhancementPaused(true)
        XposedHelpers.callMethod(host, "showConnectToastForAirPods", 1, device, 0)
        assertEquals("host.mp4", host.last!!.left.iconParams!!.iconResName)
    }

    @Test fun allIslandResourcesResolveAndUnknownAndAbsentAreasStayHostOwned() {
        for ((number, spec) in AppleDeviceArt.byNumber) {
            val params = Params()
            val leftIcon = params.left.iconParams
            val rightIcon = params.right.iconParams
            NativeIslandArt.replace(params, number)
            if (BuildConfig.PUBLIC_ARTWORK) {
                assertHostIcons(params)
                assertSame("public mode retains the host object for $number", leftIcon, params.left.iconParams)
                assertSame(rightIcon, params.right.iconParams)
                continue
            }
            val uri = android.net.Uri.parse(params.left.iconParams!!.iconResName)
            assertEquals(me.hyperpods.bridge.BuildConfig.APPLICATION_ID, uri.authority)
            // Same resource id that SystemUI's android.resource URI resolves from the installed APK.
            val resource = uri.lastPathSegment!!.toInt()
            val drawable = context.getDrawable(resource)
            assertNotNull("resource URI resolves for $number", drawable)
            assertEquals(spec.product.toString(), uri.lastPathSegment)
            assertEquals(if (spec.jpeg) "jpg" else "png", params.left.iconParams!!.iconFormat)
            assertEquals("drawable", params.left.iconParams!!.category)
            val bitmap = BitmapFactory.decodeResource(context.resources, resource)
            assertNotNull(number, bitmap)
            assertTrue("resolved artwork actually paints $number", (0 until bitmap.height).any { y ->
                (0 until bitmap.width).any { x -> Color.alpha(bitmap.getPixel(x, y)) > 0 }
            })
            bitmap.recycle()
        }
        for (number in listOf("A9999", "A3184", "A2096", "A3178", "A2968")) {
            val unsupported = Params()
            NativeIslandArt.replace(unsupported, number)
            assertEquals(number, "host.mp4", unsupported.left.iconParams!!.iconResName)
        }
        val single = Params(right = Area(null, "Connected"))
        NativeIslandArt.replace(single, "A1523")
        assertNull(single.right.iconParams)
        assertEquals("Connected", single.right.textParams)
        if (BuildConfig.PUBLIC_ARTWORK) {
            assertEquals("host.mp4", single.left.iconParams!!.iconResName)
            assertEquals("mp4", single.left.iconParams!!.iconFormat)
            assertEquals("raw", single.left.iconParams!!.category)
            assertEquals(0, single.left.iconParams!!.iconType)
        } else assertEquals("png", single.left.iconParams!!.iconFormat)
    }

    private fun assertHostIcons(params: Params) {
        for (area in listOf(params.left, params.right)) {
            val icon = requireNotNull(area.iconParams)
            assertEquals("host.mp4", icon.iconResName)
            assertEquals(0, icon.iconType)
            assertEquals("mp4", icon.iconFormat)
            assertEquals("raw", icon.category)
            assertEquals("74%", area.textParams)
        }
    }

    @Test fun recycledHubRestoresHostPictureAndTintWithoutTouchingBattery() {
        val root = LinearLayout(context)
        val product = ImageView(context).apply {
            id = R.id.heroProductImage
            setImageDrawable(ColorDrawable(Color.RED))
            imageTintList = ColorStateList.valueOf(Color.BLUE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        root.addView(product)
        val baseline = product.drawable
        NativeDeviceArt.apply(root, "A3049", setOf("heroProductImage"))
        NativeDeviceArt.apply(root, "A1523", setOf("heroProductImage"))
        NativeDeviceArt.restore(root, setOf("heroProductImage"))
        assertSame(baseline, product.drawable)
        assertEquals(Color.BLUE, product.imageTintList!!.defaultColor)
        assertEquals(ImageView.ScaleType.CENTER_INSIDE, product.scaleType)
        NativeDeviceArt.apply(root, "A3049", setOf("heroProductImage"))
        val updated = ColorDrawable(Color.GREEN)
        product.setImageDrawable(updated)
        NativeDeviceArt.restore(root, setOf("heroProductImage"))
        assertSame(updated, product.drawable) // do not restore over a new host device
    }

    @Test fun hubProductionHooksFollowAddressAndModelAndRecoverHostRepaint() {
        // Use a resource alias for the ROM's verified headset_icon entry.
        val root = LinearLayout(context)
        val product = ImageView(context).apply { id = R.id.headset_icon; setImageDrawable(ColorDrawable(Color.RED)) }
        val battery = TextView(context).apply { text = "L 74%   R 62%" }
        root.addView(product); root.addView(battery)
        val original = product.drawable
        val api = Api()
        hubApi = api
        val owner = xe.t(root, Device(Properties(api.address)))
        setEnhancementPaused(false)
        assertReady(api)
        NativeHubArt.install(javaClass.classLoader!!, { hubApi }, {})
        XposedHelpers.callMethod(owner, "v", LayoutInflater.from(context))
        assertNotSame(original, product.drawable)
        api.session = 6
        XposedHelpers.callMethod(owner, "h0", Any())
        assertSame("old same-address snapshot restores host artwork", original, product.drawable)
        api.session = 7
        XposedHelpers.callMethod(owner, "h0", Any())
        assertNotSame(original, product.drawable)
        api.number = "A1523"
        SupportLeaseFixture.grant(api.address, model = api.number)
        XposedHelpers.callMethod(owner, "h0", Any())
        assertFalse(product.drawable is ColorDrawable)
        api.number = "A3184"
        XposedHelpers.callMethod(owner, "h0", Any())
        assertSame(original, product.drawable)
        api.number = "A1523"
        XposedHelpers.callMethod(owner, "h0", Any())
        val iconView = com.miui.circulate.world.headset.ui.HeadsetInfoView(context)
        root.addView(iconView)
        product.setImageDrawable(ColorDrawable(Color.GREEN))
        XposedBridge.invokeHooked(iconView.javaClass.getDeclaredMethod(
            "setHeadsetInfo", Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType), iconView, false, 3)
        assertFalse(product.drawable is ColorDrawable)
        val hostOther = ColorDrawable(Color.YELLOW)
        product.setImageDrawable(hostOther)
        XposedHelpers.callMethod(owner, "a0", Any(), Device(Properties("00:11:22:33:44:66")))
        assertSame(hostOther, product.drawable)
        XposedHelpers.callMethod(owner, "a0", Any(), Device(Properties(api.address)))
        assertFalse(product.drawable is ColorDrawable)
        api.connected = false
        XposedHelpers.callMethod(owner, "h0", Any())
        assertSame(hostOther, product.drawable)
        assertEquals("L 74%   R 62%", battery.text.toString())
        assertNull(NativeHubArt.address(Device(Properties("not-a-bluetooth-address"))))
        assertNull(NativeHubArt.address(Any()))
    }

    @Test fun renderRepresentativeSystemSlots() {
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(25,25,28)) }
        for (number in listOf("A1523", "A3056", "A3049", "A3063", "A2084")) {
            val row = LinearLayout(context)
            val image = ImageView(context).apply { id = R.id.headset_icon }
            row.addView(image, LinearLayout.LayoutParams(144, 144))
            row.addView(TextView(context).apply { text = "$number   ·   74%"; textSize = 18f; setTextColor(Color.WHITE) })
            NativeDeviceArt.apply(row, number, setOf("headset_icon"))
            root.addView(row)
        }
        val width = 440; val height = 760
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        val output = System.getenv("HP_RENDER_EVIDENCE_DIR") ?: return
        val file = File(output, "system-art-slots.png")
        file.parentFile!!.mkdirs(); assertFalse(file.exists())
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try { root.draw(Canvas(bitmap)); file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }

    @Test fun deviceListHolderNeverBorrowsAnotherDevicesPicture() {
        val root = LinearLayout(context)
        val image = ImageView(context).apply { id = R.id.ivItem; setImageDrawable(ColorDrawable(Color.RED)) }
        root.addView(image)
        val api = Api()
        hubApi = api
        setEnhancementPaused(false)
        assertReady(api)
        NativeHubArt.install(javaClass.classLoader!!, { hubApi }, {})
        val holder = com.miui.circulate.world.view.ball.a0.b(root)
        val model = com.miui.circulate.world.ui.devicelist.v(Device(Properties(api.address)))
        XposedHelpers.callMethod(holder, "f", model, "", emptySet<String>())
        assertFalse(image.drawable is ColorDrawable)
        api.number = "A1523"
        SupportLeaseFixture.grant(api.address, model = api.number)
        XposedHelpers.callMethod(holder, "f", model, "", emptySet<String>())
        assertFalse(image.drawable is ColorDrawable)
        val host = ColorDrawable(Color.YELLOW)
        image.setImageDrawable(host)
        model.b = Device(Properties("00:11:22:33:44:66"))
        XposedHelpers.callMethod(holder, "f", model, "", emptySet<String>())
        assertSame(host, image.drawable)
        model.b = Device(Properties(api.address))
        XposedHelpers.callMethod(holder, "f", model, "", emptySet<String>())
        assertFalse(image.drawable is ColorDrawable)
        XposedHelpers.callMethod(holder, "f", Any(), "", emptySet<String>())
        assertSame(host, image.drawable)
    }

    private fun withWidgetClock(test: () -> Unit) {
        val clock = me.hyperpods.bridge.widget.WidgetPresentation.clock
        // A paused monotonic clock must not age against real bitmap loading time.
        me.hyperpods.bridge.widget.WidgetPresentation.clock = java.time.Clock.fixed(clock.instant(), clock.zone)
        try { test() } finally { me.hyperpods.bridge.widget.WidgetPresentation.clock = clock }
    }

    @Test fun standaloneWidgetUsesSnapshotModelAndExpiresItsPicture() = withWidgetClock {
        val now = me.hyperpods.bridge.widget.WidgetPresentation.clock.millis()
        me.hyperpods.bridge.widget.BatterySnapshotStore.write(context, true, 74, 62, 81, "Pods", "",
            updatedMs = now, modelNumber = "A3049", deviceAddress = "00:11:22:33:44:55")
        val snapshot = me.hyperpods.bridge.widget.BatterySnapshotStore.read(context)
        assertEquals("A3049", snapshot.modelNumber)
        assertEquals("00:11:22:33:44:55", snapshot.deviceAddress)
        val manager = android.appwidget.AppWidgetManager.getInstance(context)
        val shadow = org.robolectric.Shadows.shadowOf(manager)
        val id = shadow.createWidget(me.hyperpods.bridge.widget.AirPodsBatteryWidgetProvider::class.java,
            R.layout.widget_airpods_battery)
        val provider = me.hyperpods.bridge.widget.AirPodsBatteryWidgetProvider()
        fun update(): View {
            provider.onUpdate(context, manager, intArrayOf(id))
            return shadow.getViewFor(id)
        }
        var view = update()
        assertTrue(view.findViewById<ImageView>(R.id.widget_icon_left).drawable is android.graphics.drawable.BitmapDrawable)
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_ring_right).visibility)
        me.hyperpods.bridge.widget.BatterySnapshotStore.write(context, true, 74, -1, -1, "Max", "",
            updatedMs = now, modelNumber = "A3184", deviceAddress = "00:11:22:33:44:55")
        view = update()
        assertEquals(View.GONE, view.findViewById<View>(R.id.widget_ring_left).visibility)
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_icon_right).visibility)
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_icon_case).visibility)
        assertEquals(context.getString(R.string.widget_label_left),
            view.findViewById<View>(R.id.widget_icon_left).contentDescription)
        me.hyperpods.bridge.widget.BatterySnapshotStore.write(context, true, 0, 62, 81, "Pods", "",
            updatedMs = now, modelNumber = "A3049", deviceAddress = "00:11:22:33:44:55")
        view = update()
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_icon_right).visibility)
        assertEquals(3, view.findViewById<android.widget.ProgressBar>(R.id.widget_ring_left).progress)
        me.hyperpods.bridge.widget.BatterySnapshotStore.write(context, true, 74, -1, -1, "Max", "",
            updatedMs = 1, modelNumber = "A3184")
        view = update()
        assertEquals(View.GONE, view.findViewById<View>(R.id.widget_ring_left).visibility)
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_icon_right).visibility)
        // Old JSON has no verified identity: retain storage compatibility but never render its readings.
        File(context.filesDir, "hyperpods_widget_battery.json").writeText(
            """{"connected":true,"left":74,"updated_ms":$now}""")
        assertEquals("", me.hyperpods.bridge.widget.BatterySnapshotStore.read(context).modelNumber)
        assertEquals("", me.hyperpods.bridge.widget.BatterySnapshotStore.read(context).deviceAddress)
        assertEquals(View.GONE, update().findViewById<View>(R.id.widget_ring_left).visibility)
    }

    @Test fun ballHookBindsControllerDeviceAndNeverTouchesNeighbouringIcons() {
        val api = Api()
        hubApi = api
        setEnhancementPaused(false)
        assertReady(api)
        NativeHubArt.install(javaClass.classLoader!!, { hubApi }, {})
        val ball = com.miui.circulate.world.view.ball.Ball2(context)
        val neighbour = ImageView(context).apply { id = R.id.ivItem; setImageDrawable(ColorDrawable(Color.BLUE)) }
        ball.addView(neighbour)
        val untouched = neighbour.drawable
        val host = ColorDrawable(Color.YELLOW)
        ball.mIcon.setImageDrawable(host)
        val model = com.miui.circulate.world.ui.devicelist.c(Device(Properties(api.address)))
        val owner = ue.z(ball, model)
        XposedHelpers.callMethod(owner, "s0")
        val pro = ball.mIcon.drawable
        assertFalse(pro is ColorDrawable)
        val expectedPro = AppleDeviceArt.drawable(context, R.drawable.pair_pro2)!!
        assertEquals(expectedPro.intrinsicWidth, pro.intrinsicWidth)
        assertEquals(expectedPro.intrinsicHeight, pro.intrinsicHeight)
        assertSame(untouched, neighbour.drawable)
        api.number = "A1523"
        SupportLeaseFixture.grant(api.address, model = api.number)
        XposedHelpers.callMethod(owner, "s0")
        assertNotSame(pro, ball.mIcon.drawable)
        assertEquals(AppleDeviceArt.drawable(context, R.drawable.pair_airpods1)!!.intrinsicHeight,
            ball.mIcon.drawable.intrinsicHeight)
        model.info = Device(Properties("00:11:22:33:44:66"))
        XposedHelpers.callMethod(owner, "s0")
        assertSame(host, ball.mIcon.drawable)
        model.info = Device(Properties(api.address))
        XposedHelpers.callMethod(owner, "s0")
        XposedHelpers.callMethod(ball, "setIcon", android.R.drawable.ic_dialog_info)
        assertEquals(expectedPro.javaClass, ball.mIcon.drawable.javaClass)
        assertSame(untouched, neighbour.drawable)
        val refreshedHost = ColorDrawable(Color.GREEN)
        ball.mIcon.setImageDrawable(refreshedHost)
        XposedHelpers.callMethod(owner, "s0")
        setEnhancementPaused(true)
        XposedHelpers.callMethod(owner, "s0")
        assertSame(refreshedHost, ball.mIcon.drawable)
        setEnhancementPaused(false)
        XposedHelpers.callMethod(owner, "s0")
        api.connected = false
        XposedHelpers.callMethod(owner, "s0")
        assertSame(refreshedHost, ball.mIcon.drawable)
        owner.k = null
        XposedHelpers.callMethod(owner, "s0")
        assertSame(untouched, neighbour.drawable)
    }

    private class AttachedHub(val parent: android.widget.FrameLayout, val root: LinearLayout,
        val image: ImageView, val battery: TextView, val api: Api, val owner: Any,
        val original: android.graphics.drawable.Drawable) {
        var binds = 0
    }

    private fun withAttachedHub(list: Boolean = false, block: (AttachedHub) -> Unit) {
        val controller = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().visible()
        try {
            val activity = controller.get()
            val parent = android.widget.FrameLayout(activity)
            val root = LinearLayout(activity)
            val image = ImageView(activity).apply {
                id = if (list) R.id.ivItem else R.id.headset_icon
                setImageDrawable(ColorDrawable(Color.RED))
            }
            val battery = TextView(activity).apply { text = "L 74%   R 62%" }
            root.addView(image); root.addView(battery); parent.addView(root)
            activity.setContentView(parent)
            idleArt()
            val api = Api()
            hubApi = api
            setEnhancementPaused(false)
            assertReady(api)
            val owner = if (list) com.miui.circulate.world.view.ball.a0.b(root)
                else xe.t(root, Device(Properties(api.address)))
            val fixture = AttachedHub(parent, root, image, battery, api, owner, image.drawable)
            NativeHubArt.install(javaClass.classLoader!!, { hubApi }, { fixture.binds++ })
            if (list) XposedHelpers.callMethod(owner, "f",
                com.miui.circulate.world.ui.devicelist.v(Device(Properties(api.address))), "", emptySet<String>())
            else XposedHelpers.callMethod(owner, "v", LayoutInflater.from(activity))
            idleArt()
            assertTrue(root.isAttachedToWindow && root.isShown)
            assertEquals(View.VISIBLE, root.windowVisibility)
            assertFalse(image.drawable is ColorDrawable)
            block(fixture)
        } finally { controller.close(); idleArt() }
    }

    private fun idleArt(ms: Long = 0) = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        .idleFor(java.time.Duration.ofMillis(ms))

    private fun notifySupportChanged() {
        DeviceSupport::class.java.getDeclaredMethod("notifyChanged", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(DeviceSupport, false)
        idleArt()
    }

    private fun attachmentListenerCount(view: View): Int {
        val info = View::class.java.getDeclaredField("mListenerInfo").apply { isAccessible = true }.get(view)
        return (info.javaClass.getDeclaredField("mOnAttachStateChangeListeners").apply { isAccessible = true }
            .get(info) as? Collection<*>)?.size ?: 0
    }

    @Test @LooperMode(LooperMode.Mode.PAUSED)
    fun hiddenHubArtworkStopsPeriodicReadsAndResumesOneRepairLoop() = withAttachedHub { h ->
        val before = h.api.snapshotReads
        h.parent.visibility = View.GONE
        h.root.viewTreeObserver.dispatchOnGlobalLayout()
        idleArt(15_000)
        println("HUB_ART_HIDDEN seconds=15 reads=${h.api.snapshotReads - before}")
        assertEquals("attached but hidden cards must not query on their timer", before, h.api.snapshotReads)
        h.image.setImageDrawable(ColorDrawable(Color.GREEN))
        h.parent.visibility = View.VISIBLE
        h.root.viewTreeObserver.dispatchOnGlobalLayout()
        idleArt()
        assertEquals(before + 1, h.api.snapshotReads)
        assertFalse(h.image.drawable is ColorDrawable)
        repeat(20) { h.root.viewTreeObserver.dispatchOnGlobalLayout() }
        idleArt()
        assertEquals(before + 1, h.api.snapshotReads)
        idleArt(5_000)
        assertEquals("one original five-second repair loop", before + 2, h.api.snapshotReads)
        assertEquals("L 74%   R 62%", h.battery.text.toString())
    }

    @Test @LooperMode(LooperMode.Mode.PAUSED)
    fun supportRenewalKeepsRepairWithoutWaitingForAnotherHostCallback() = withAttachedHub { h ->
        SupportLeaseFixture.grant(h.api.address)
        notifySupportChanged()
        val reads = h.api.snapshotReads
        h.image.setImageDrawable(ColorDrawable(Color.GREEN))
        idleArt(5_000)
        assertEquals("renewing authority must retain one periodic repair", reads + 1, h.api.snapshotReads)
        assertFalse(h.image.drawable is ColorDrawable)
    }

    @Test @LooperMode(LooperMode.Mode.PAUSED)
    fun hiddenSupportRenewalWaitsForVisibilityWithoutBindingOrReading() = withAttachedHub { h ->
        h.parent.visibility = View.GONE
        h.root.viewTreeObserver.dispatchOnGlobalLayout()
        val reads = h.api.snapshotReads
        hubApi = null
        SupportLeaseFixture.grant(h.api.address)
        notifySupportChanged()
        idleArt(5_000)
        assertEquals(0, h.binds)
        assertEquals(reads, h.api.snapshotReads)
        assertSame(h.original, h.image.drawable)
        hubApi = h.api
        h.parent.visibility = View.VISIBLE
        h.root.viewTreeObserver.dispatchOnGlobalLayout()
        idleArt()
        assertEquals(reads + 1, h.api.snapshotReads)
        assertFalse(h.image.drawable is ColorDrawable)
        idleArt(5_000)
        assertEquals(reads + 2, h.api.snapshotReads)
    }

    @Test @LooperMode(LooperMode.Mode.PAUSED)
    fun repeatedHubLeaseReplacementDoesNotAccumulateAttachmentListeners() = withAttachedHub { h ->
        val listeners = attachmentListenerCount(h.root)
        assertTrue(listeners > 0)
        repeat(12) {
            SupportLeaseFixture.grant(h.api.address)
            notifySupportChanged()
            XposedHelpers.callMethod(h.owner, "h0", Any())
            idleArt()
        }
        println("HUB_ART_LISTENERS renewals=12 before=$listeners after=${attachmentListenerCount(h.root)}")
        assertEquals("replaced timers must retire their view listeners too", listeners, attachmentListenerCount(h.root))
    }

    @Test @LooperMode(LooperMode.Mode.PAUSED)
    fun revokedArtworkDoesNotReadOrRestartUntilAccessIsRestored() = withAttachedHub { h ->
        val reads = h.api.snapshotReads
        setEnhancementPaused(true)
        idleArt()
        assertSame(h.original, h.image.drawable)
        XposedHelpers.callMethod(h.owner, "h0", Any())
        idleArt(5_000)
        assertEquals("revocation restores host art without querying the service", reads, h.api.snapshotReads)
        assertEquals(0, attachmentListenerCount(h.root))
        setEnhancementPaused(false)
        idleArt()
        assertFalse(h.image.drawable is ColorDrawable)
        val restored = h.api.snapshotReads
        idleArt(5_000)
        assertEquals(restored + 1, h.api.snapshotReads)
    }

    @Test @LooperMode(LooperMode.Mode.PAUSED)
    fun revocationDuringCaptureCannotRepaintOrRestartTheRetiredWatcher() = withAttachedHub { h ->
        val reads = h.api.snapshotReads
        h.api.duringRead = { setEnhancementPaused(true) }
        idleArt(5_000)
        assertEquals(reads + 1, h.api.snapshotReads)
        assertSame(h.original, h.image.drawable)
        assertEquals(0, attachmentListenerCount(h.root))
        idleArt(10_000)
        assertEquals(reads + 1, h.api.snapshotReads)
        setEnhancementPaused(false)
        idleArt()
        assertFalse(h.image.drawable is ColorDrawable)
        assertEquals(1, attachmentListenerCount(h.root))
    }

    @Test @LooperMode(LooperMode.Mode.PAUSED)
    fun recyclingAHolderToAnotherKindRetiresItsWatcherImmediately() = withAttachedHub(list = true) { h ->
        XposedHelpers.callMethod(h.owner, "f", Any(), "", emptySet<String>())
        assertSame(h.original, h.image.drawable)
        assertEquals("a foreign holder must retain no module attachment listener", 0, attachmentListenerCount(h.root))
        val reads = h.api.snapshotReads
        h.parent.removeView(h.root)
        h.parent.addView(h.root)
        idleArt(10_000)
        assertEquals(reads, h.api.snapshotReads)
    }

    @Test @LooperMode(LooperMode.Mode.PAUSED)
    fun detachedHubReattachesWithOneCurrentWatcherAndNoHiddenBinding() = withAttachedHub { h ->
        h.parent.removeView(h.root)
        val reads = h.api.snapshotReads
        hubApi = null
        idleArt(5_000)
        assertEquals(reads, h.api.snapshotReads)
        assertEquals(0, h.binds)
        hubApi = h.api
        h.parent.addView(h.root)
        idleArt()
        assertEquals(reads + 1, h.api.snapshotReads)
        idleArt(5_000)
        assertEquals(reads + 2, h.api.snapshotReads)
    }
}
