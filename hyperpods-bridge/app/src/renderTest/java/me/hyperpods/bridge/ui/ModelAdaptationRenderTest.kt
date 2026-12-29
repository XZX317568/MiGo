package me.hyperpods.bridge.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.Capability
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ModelAdaptationRenderTest {
    @After fun reset() { HpControlBus.attach(null); RuntimeEnvironment.setFontScale(1f) }

    class Fixture : MainActivity() {
        var number = "A3049"
        var connected = true
        var writes = 0
        val toggleWrites = mutableListOf<Pair<String, Boolean>>()
        private val api = object : IAirPodsControl.Default() {
            override fun getUiSnapshot(): Bundle {
                val fields = linkedMapOf(
                    "device_name" to deviceName, "model_number" to number,
                    "display_device_name" to deviceName, "display_model_number" to number)
                // A rendered control is writable only after the same fixture has reported its value.
                for (id in listOf("allow_off", "hrm")) {
                    fields["setting_${id}_state"] = "confirmed"
                    fields["setting_${id}_confirmed"] = getToggle(id).toString()
                }
                return me.hyperpods.bridge.backend.ControlUiSnapshotCodec.encode(
                    me.hyperpods.bridge.backend.ControlUiSnapshot(1, android.os.SystemClock.elapsedRealtime(),
                        connectedDeviceAddress, connected, if (connected) 0 else 2, textValues = fields))
            }
            override fun isConnected() = connected
            override fun isCaseConnected() = false
            override fun getModelNumber() = number
            override fun getDeviceName() = AirPodsModels.of(number).name
            override fun getModelName() = AirPodsModels.of(number).name
            override fun getConnectedDeviceAddress() = "00:11:22:33:44:55"
            override fun getStatusMessage() = ""
            override fun getNoiseMode() = NoiseMode.NOISE_CANCELLATION
            override fun getToggle(id: String) = toggleWrites.lastOrNull { it.first == id }?.second ?: (id == "allow_off")
            override fun setExtendedConfigJson(json: String): Int {
                val edit = (me.hyperpods.bridge.backend.ScopedBooleanEditCodec.decode(json) as
                    me.hyperpods.bridge.backend.ScopedBooleanEditCodec.Decoded.Edit).value
                if (edit.address != connectedDeviceAddress || edit.sessionId != 1L) return -10
                return setToggle(edit.id, edit.target)
            }
            override fun setToggle(id: String, value: Boolean): Int {
                writes++
                toggleWrites += id to value
                return 0
            }
            override fun getFirmwareVersion() = ""
            override fun getSerialNumber() = ""
            override fun getChoice(id: String) = 0
            override fun setChoice(id: String, index: Int): Int {
                writes++
                return 0
            }
        }
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge); super.onCreate(savedInstanceState)
        }
        override fun previewControl() = api
        override fun requestAppState(requestId: String) = Unit
    }

    @Test fun airPodsLight() = render("light", 400, 1f)

    @Test fun disconnectedHomeLight() = disconnectedHome("light")
    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun disconnectedHomeDark() = disconnectedHome("dark")

    private fun disconnectedHome(name: String) {
        val controller = Robolectric.buildActivity(Fixture::class.java)
        controller.get().apply { connected = false; number = "" }
        controller.setup()
        val activity = controller.get()
        try {
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val header = activity.findViewById<View>(R.id.homeHeader)
            val image = header.findViewById<android.widget.ImageView>(R.id.heroProductImage)
            if (BuildConfig.PUBLIC_ARTWORK) {
                assertEquals(View.GONE, image.visibility)
                assertEquals(View.VISIBLE, header.findViewById<View>(R.id.heroLeftBadge).visibility)
            } else {
                assertEquals(R.drawable.pair_pro2_left, image.tag)
                assertNotNull(image.drawable)
            }
            for (id in listOf(R.id.tvBatteryLeft, R.id.tvBatteryRight, R.id.tvBatteryCase)) {
                assertEquals(activity.getString(R.string.app_battery_unknown),
                    activity.findViewById<android.widget.TextView>(id).text.toString())
            }
            capture(page(activity), "disconnected-home-$name", 400, 1350)
            // XML must already show the picture, before any service/model callback.
            val fresh = activity.layoutInflater.inflate(R.layout.page_home, null)
                .findViewById<android.widget.ImageView>(R.id.heroProductImage)
            if (BuildConfig.PUBLIC_ARTWORK) assertEquals(View.GONE, fresh.visibility)
            else assertEquals(R.drawable.pair_pro2_left, shadowOf(fresh.drawable).createdFromResId)
            // Placeholder has no authority to identify a model, and does not stick after identity arrives.
            assertNull(AppleDeviceArt.of(""))
            assertEquals(0, AppleDeviceArt.id(""))
            ModelHeroBinding.bind(header, "A3184")
            if (BuildConfig.PUBLIC_ARTWORK) assertEquals(View.GONE, image.visibility)
            else assertEquals(R.drawable.pair_pro2_left, image.tag)
            assertNull(AppleDeviceArt.of("A3184"))
            assertEquals(View.VISIBLE, header.findViewById<View>(R.id.heroRightColumn).visibility)
            ModelHeroBinding.bind(header, "A3053")
            if (BuildConfig.PUBLIC_ARTWORK) assertEquals(View.GONE, image.visibility)
            else assertEquals(R.drawable.pair_airpods4_left, image.tag)
            assertEquals(View.VISIBLE, header.findViewById<View>(R.id.heroRightColumn).visibility)
            ModelHeroBinding.bind(header, "")
            if (BuildConfig.PUBLIC_ARTWORK) assertEquals(View.GONE, image.visibility)
            else assertEquals(R.drawable.pair_pro2_left, image.tag)
            assertNull(AppleDeviceArt.of(""))
        } finally { controller.close() }
    }
    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun airPodsDark() = render("dark", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun airPodsLargeText() = render("large-text", 320, 1.8f)

    private fun render(name: String, width: Int, scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val controller = Robolectric.buildActivity(Fixture::class.java)
        // Reuse the existing theme/font scenarios for Pro 3 health controls as well as Pro 2.
        controller.get().number = if (name == "light") "A3049" else "A3063"
        controller.setup()
        val a = controller.get()
        try {
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val header = a.findViewById<View>(R.id.homeHeader)
            assertNotNull(header)
            assertEquals(View.VISIBLE, header.findViewById<View>(R.id.heroCaseColumn).visibility)
            assertEquals(View.VISIBLE, header.findViewById<View>(R.id.heroRightColumn).visibility)
            capture(page(a), "airpods-home-$name", width, if (width == 320) 1900 else 1350)
            a.openPage("connect")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val connection = page(a)
            assertTrue(descendants(connection).filterIsInstance<IosRow>().any {
                it.titleText().toString() == a.getString(R.string.paired_airpods_title) && shown(it, connection)
            })
            capture(connection, "airpods-connect-$name", width, if (width == 320) 1050 else 750)
            a.openPage("gestures")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val controls = page(a)
            val visible = descendants(controls).filterIsInstance<IosRow>().filter { shown(it, controls) }
            assertFalse(visible.any { it.titleText().toString() == a.getString(R.string.row_crown_rotation) })
            assertTrue(visible.any { it.titleText().toString() == a.getString(R.string.row_volume_swipe) })
            capture(controls, "airpods-controls-$name", width, if (width == 320) 1800 else 1350)
            a.openPage("battery")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val battery = page(a)
            assertFalse("健康实验不再占用电池页",
                descendants(battery).filterIsInstance<IosRow>().any { rowFeatureKey(it) == "hrm" })
            capture(battery, "airpods-battery-$name", width, if (width == 320) 1800 else 1350)
            a.openPage("experiments")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            val experiments = page(a)
            assertFeature(a, experiments, "hrm", Capability.HRM)
            capture(experiments, "airpods-experiments-$name", width, if (width == 320) 1800 else 1350)
            assertEquals(0, a.writes)

        } finally { controller.close() }
    }

    @Test fun allElevenConfigurationsUseTheirActualPagesAndCapabilities() {
        val numbers = listOf("A1523", "A2032", "A2565", "A3053", "A3056", "A3531", "A3439",
            "A2084", "A2931", "A3049", "A3063")
        val ordinary = setOf("A1523", "A2032", "A2565", "A3053")
        // Three contact sheets contain actual Activity home pages, not separately rebound hero art.
        for ((sheetIndex, batch) in numbers.chunked(4).withIndex()) {
            val overview = Bitmap.createBitmap(400 * batch.size, 1390, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(overview)
                canvas.drawColor(android.graphics.Color.rgb(242, 242, 247))
                val label = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = android.graphics.Color.BLACK; textSize = 16f
                }
                for ((column, number) in batch.withIndex()) {
                    HpControlBus.attach(null)
                    val controller = Robolectric.buildActivity(Fixture::class.java)
                    controller.get().number = number
                    controller.setup()
                    val a = controller.get()
                    try {
                        settle()
                        val home = page(a)
                        val mode = home.findViewById<IosSegmented>(R.id.segNoise)
                        assertEquals("$number noise controls", number !in ordinary, shown(mode, home))
                        assertEquals("$number noise enablement", number !in ordinary, mode.isEnabled)
                        if (number !in ordinary) {
                            val texts = descendants(mode).filterIsInstance<android.widget.TextView>()
                                .filter { shown(it, home) }.map { it.text.toString() }
                            assertTrue(texts.contains(a.getString(R.string.mode_anc)))
                            assertTrue(texts.contains(a.getString(R.string.mode_transparency)))
                            assertEquals("Pro 1 must omit Adaptive", number != "A2084",
                                texts.contains(a.getString(R.string.mode_adaptive)))
                        }
                        val hero = home.findViewById<View>(R.id.homeHeader)
                        val heroImage = hero.findViewById<android.widget.ImageView>(R.id.heroProductImage)
                        if (BuildConfig.PUBLIC_ARTWORK) {
                            assertEquals("public build omits private product art for $number", View.GONE, heroImage.visibility)
                            assertEquals("public build keeps an explicit battery label", View.VISIBLE,
                                hero.findViewById<View>(R.id.heroLeftBadge).visibility)
                        } else assertEquals(AppleDeviceArt.of(number)!!.left, heroImage.tag)
                        for (id in listOf(R.id.heroLeftColumn, R.id.heroRightColumn, R.id.heroCaseColumn)) {
                            assertTrue("$number has three battery slots", shown(hero.findViewById(id), home))
                        }
                        assertSupportedPage(home)
                        home.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(1350, View.MeasureSpec.EXACTLY))
                        home.layout(0, 0, 400, 1350)
                        canvas.save()
                        canvas.translate(column * 400f, 0f)
                        canvas.drawText("$number  ${AirPodsModels.of(number).name}", 16f, 25f, label)
                        canvas.translate(0f, 40f)
                        home.draw(canvas)
                        canvas.restore()

                        open(a, "connect").let { connection ->
                            val picker = feature(connection, "choose_paired_airpods")
                            assertTrue("$number retains explicit device selection", shown(picker, connection))
                        }
                        open(a, "sounds").let { sounds ->
                            assertFeature(a, sounds, "adaptive_volume", Capability.ADAPTIVE_VOLUME)
                            assertFeature(a, sounds, "conversation", Capability.CONVERSATION_AWARENESS)
                            assertFeature(a, sounds, "sleep_detection", Capability.SLEEP_DETECTION)
                            assertFeature(a, sounds, "in_case_tone", Capability.CASE_SPEAKER)
                        }
                        open(a, "gestures").let { controls ->
                            for (key in listOf("press_hold_left", "press_hold_right", "stem_single", "stem_double", "stem_triple")) {
                                assertFeature(a, controls, key, Capability.STEM_CONFIG)
                            }
                            assertFeature(a, controls, "volume_swipe", Capability.SWIPE_FOR_VOLUME)
                            assertFeature(a, controls, "volume_swipe_interval", Capability.SWIPE_FOR_VOLUME)
                        }
                        open(a, "a11y").let { hearing ->
                            assertFeature(a, hearing, "one_bud_anc", Capability.ONE_BUD_ANC)
                            assertFeature(a, hearing, "hearing_assist", Capability.HEARING_ASSIST)
                            assertEquals("$number hearing protection navigation", number == "A3063",
                                shown(hearing.findViewById(R.id.rowHearingProtection), hearing))
                            for (id in listOf(R.id.a11yOptPress0, R.id.a11yOptPress1, R.id.a11yOptPress2,
                                R.id.a11yOptHold0, R.id.a11yOptHold1, R.id.a11yOptHold2)) {
                                assertEquals("$number press speed option $id",
                                    AirPodsModels.supports(number, Capability.PRESS_SPEED), shown(hearing.findViewById(id), hearing))
                            }
                        }
                        open(a, "battery").let { battery ->
                            assertFeature(a, battery, "dynamic_end_of_charge", Capability.OPTIMIZED_CHARGING)
                        }
                        open(a, "experiments").let { experiments ->
                            assertEquals("$number hearing aid navigation", number in setOf("A2931", "A3049", "A3063"),
                                shown(experiments.findViewById(R.id.rowHearingAid), experiments))
                            val hrm = feature(experiments, "hrm")
                            assertEquals("only Pro 3 has the original AACP heart-rate control", number == "A3063", shown(hrm, experiments))
                            assertEquals("page navigation must not write device settings", 0, a.writes)
                            if (number == "A3063") {
                                assertTrue(hrm.isEnabled)
                                assertTrue(hrm.performClick())
                                awaitSwitchWriter()
                                settle()
                                assertEquals(listOf("hrm" to true), a.toggleWrites)
                                assertEquals(1, a.writes)
                            }
                        }
                        val more = open(a, "more")
                        for (retired in listOf("heart_rate_sensor", "wired_audio", "crown_rotation")) {
                            a.openPage(retired)
                            settle()
                            assertSame("$retired cannot restore a retired route", more, page(a))
                        }
                    } finally { controller.close() }
                }
                System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { directory ->
                    val out = File(File(directory).apply { mkdirs() }, "airpods-generations-${sheetIndex + 1}.png")
                    assertFalse("evidence must not overwrite an earlier run: $out", out.exists())
                    out.outputStream().use { assertTrue(overview.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                }
            } finally { overview.recycle() }
        }
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)

    private fun open(a: Fixture, key: String): View {
        a.openPage(key)
        settle()
        return page(a).also { assertSupportedPage(it) }
    }

    // rowFeatureName intentionally exposes only Named channels; generic toggle/choice IDs
    // still need to be located in the actual inflated row without changing production API.
    private val featureField = IosRow::class.java.getDeclaredField("feature").apply { isAccessible = true }

    private fun rowFeatureKey(row: IosRow): String? = when (val feature = featureField.get(row) as? AppFeature) {
        is AppFeature.Named -> feature.name
        is AppFeature.Toggle -> feature.id
        is AppFeature.Choice -> feature.id
        null -> null
    }

    private fun feature(root: View, key: String): IosRow = descendants(root).filterIsInstance<IosRow>()
        .single { rowFeatureKey(it) == key }

    private fun assertFeature(a: Fixture, root: View, key: String, capability: Capability) {
        assertEquals("${a.number}/$key visibility", AirPodsModels.supports(a.number, capability), shown(feature(root, key), root))
    }

    private fun assertSupportedPage(root: View) {
        val retired = setOf("heart_rate_sensor", "wired_audio", "crown_rotation")
        for (row in descendants(root).filterIsInstance<IosRow>()) {
            assertFalse("retired feature ${rowFeatureKey(row)}", rowFeatureKey(row) in retired)
            assertFalse("retired accessory title ${row.titleText()}",
                Regex("(?i)AirPods Max|Beats|EarPods").containsMatchIn(row.titleText()))
        }
        for (card in descendants(root).filterIsInstance<IosCard>().filter { shown(it, root) }) {
            assertTrue("capability filtering must not leave an empty card",
                descendants(card).any { it !is ViewGroup && shown(it, root) })
        }
    }

    @Test fun modelHeroFollowsThePublicArtworkPolicy() {
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val header = controller.get().findViewById<View>(R.id.homeHeader)
            val numbers = listOf("A1523", "A2032", "A2565", "A3053", "A3056", "A3531", "A3439",
                "A2084", "A2931", "A3049", "A3063")
            val bitmap = Bitmap.createBitmap(1000, 1280, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.rgb(242, 242, 247))
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.BLACK; textSize = 14f
            }
            for ((i, number) in numbers.withIndex()) {
                ModelHeroBinding.bind(header, number)
                val image = header.findViewById<android.widget.ImageView>(R.id.heroProductImage)
                val art = AppleDeviceArt.of(number)
                val expected = if (AppleDeviceArt.singleBattery(number)) art?.product ?: R.drawable.pair_pro2
                    else art?.left ?: R.drawable.pair_pro2_left
                if (BuildConfig.PUBLIC_ARTWORK) {
                    assertEquals("public build omits private product art for $number", View.GONE, image.visibility)
                    assertEquals(View.VISIBLE, header.findViewById<View>(R.id.heroLeftBadge).visibility)
                } else {
                    assertNotNull(number, image.drawable)
                    assertEquals(number, expected, image.tag)
                }
                canvas.save()
                canvas.translate((i % 4 * 250).toFloat(), (i / 4 * 320).toFloat())
                header.measure(View.MeasureSpec.makeMeasureSpec(250, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(285, View.MeasureSpec.EXACTLY))
                header.layout(0, 0, 250, 285)
                header.draw(canvas)
                canvas.drawText(number + "  " + AirPodsModels.of(number).name, 8f, 307f, paint)
                canvas.restore()
            }
            System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { directory ->
                val out = File(directory, "official-art-gallery.png")
                assertFalse(out.exists())
                out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            bitmap.recycle()
        } finally { controller.close() }
    }

    private fun page(a: MainActivity) = a.findViewById<ViewGroup>(R.id.pageContainer).getChildAt(0)
    private fun descendants(v: View): List<View> = listOf(v) +
        if (v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
    private fun shown(v: View, root: View): Boolean = v.visibility == View.VISIBLE &&
        (v === root || ((v.parent as? View)?.let { shown(it, root) } == true))

    private fun capture(v: View, name: String, width: Int, height: Int) {
        v.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, width, height)
        val out = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val file = File(out, "$name.png")
        assertFalse(file.exists())
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try { v.draw(Canvas(bitmap)); file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
}
