package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class PairedAirPodsPickerTest {
    class Fixture : MainActivity() {
        @Volatile var selected: String? = null
        @Volatile var selectionOnMain = true
        var autoRequests = 0
        var connectDeviceResult = AirPodsResult.ERR_UNSUPPORTED
        val candidates = listOf(PairedAirPodsDevice("旅行耳机", "00:11:22:33:44:55"),
            PairedAirPodsDevice("旅行耳机", "00:11:22:33:44:66"))
        private val api = object : IAirPodsControl.Default() {
            override fun isConnected() = false
            // Match the service's complete non-null UI information contract;
            // generated AIDL Default returns null for unimplemented String getters.
            override fun getDeviceName() = ""
            override fun getModelNumber() = ""
            override fun getModelName() = ""
            override fun getFirmwareVersion() = ""
            override fun getSerialNumber() = ""
            override fun getConnectedDeviceAddress() = ""
            override fun getStatusMessage() = ""
            override fun requestConnect(): Int { autoRequests++; return 0 }
            override fun requestConnectDevice(address: String): Int {
                selectionOnMain = Looper.myLooper() == Looper.getMainLooper()
                selected = address
                return connectDeviceResult
            }
        }
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }
        override fun previewControl() = api
        override fun requestAppState(requestId: String) = Unit
        override fun pairedAirPodsCandidates() = candidates
    }

    @Before fun setup() {
        HpControlBus.attach(null)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    }

    @After fun reset() { HpControlBus.attach(null); RuntimeEnvironment.setFontScale(1f) }

    @Test fun renamedSameNameDevicesRequireExplicitAddressSelectionAndRemainUnconfirmed() {
        val controller = Robolectric.buildActivity(Fixture::class.java).setup()
        try {
            val activity = controller.get()
            activity.openPage("connect")
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            descendants(page(activity)).filterIsInstance<IosRow>().single {
                it.titleText().toString() == activity.getString(R.string.paired_airpods_title)
            }.performClick()
            await { descendants(page(activity)).any { it.tag == activity.candidates[1].address } }
            assertNull(activity.selected)
            assertEquals(0, activity.autoRequests)
            val labels = descendants(page(activity)).filterIsInstance<TextView>().map { it.text.toString() }
            assertEquals(2, labels.count { it == "旅行耳机" })
            activity.candidates.forEach { device ->
                assertTrue(labels.any { it.contains(device.address.takeLast(5)) })
                assertFalse("Full address stays secondary, available on long press", labels.contains(device.address))
            }
            descendants(page(activity)).single { it.tag == activity.candidates[1].address }.performClick()
            await { descendants(page(activity)).filterIsInstance<TextView>().any {
                it.text.toString() == activity.getString(R.string.paired_airpods_unsupported)
            } }
            assertEquals(activity.candidates[1].address, activity.selected)
            assertFalse(activity.selectionOnMain)
            assertFalse(HpControlBus.isModelKnown())
            assertEquals(0, activity.autoRequests)
        } finally { controller.close() }
    }

    @Test fun permissionAndEmptyStatesShowOneClearNextStep() {
        val app = RuntimeEnvironment.getApplication()
        val panel = PairedAirPodsView(android.view.ContextThemeWrapper(app, R.style.Theme_HyperPodsBridge))
        panel.showDevices(emptyList())
        capture(panel, "empty")
        panel.showPermissionRequired(false)
        capture(panel, "permission")
        panel.showPermissionRequired(true)
        capture(panel, "app-settings")
    }

    @Test fun pickerLightAndLargeText() = render("light")
    @Test @Config(qualifiers = "zh-rCN-w360dp-h800dp-night-mdpi")
    fun pickerDarkAndLargeText() = render("dark")

    private fun render(name: String) {
        RuntimeEnvironment.setFontScale(1.8f)
        val app = RuntimeEnvironment.getApplication()
        val panel = PairedAirPodsView(android.view.ContextThemeWrapper(app, R.style.Theme_HyperPodsBridge))
        panel.showDevices(listOf(PairedAirPodsDevice("同名的 AirPods", "00:11:22:33:44:55"),
            PairedAirPodsDevice("同名的 AirPods", "00:11:22:33:44:66")))
        capture(panel, name)
    }

    private fun capture(panel: PairedAirPodsView, name: String) {
        val app = RuntimeEnvironment.getApplication()
        val width = app.resources.displayMetrics.widthPixels
        panel.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        panel.layout(0, 0, width, panel.measuredHeight)
        for (text in descendants(panel).filterIsInstance<TextView>()) {
            val layout = text.layout ?: continue
            for (line in 0 until layout.lineCount) {
                assertEquals("No ellipsis: ${text.text}", 0, layout.getEllipsisCount(line))
                assertTrue("No clipping: ${text.text}", layout.getLineMax(line) <=
                    text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
            }
        }
        val directory = System.getenv("HP_RENDER_EVIDENCE_DIR") ?: return
        val file = File(directory, "paired-airpods-$name.png")
        file.parentFile!!.mkdirs()
        assertFalse(file.exists())
        val bitmap = Bitmap.createBitmap(width, panel.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(panel.context.getColor(R.color.hp_grouped_bg))
            panel.draw(canvas)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }

    private fun await(predicate: () -> Boolean) {
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            if (predicate()) return
            Thread.sleep(5)
        }
        assertTrue("Asynchronous picker result", predicate())
    }
    private fun page(activity: MainActivity) = activity.findViewById<ViewGroup>(R.id.pageContainer).let {
        it.getChildAt(it.childCount - 1)
    }
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
