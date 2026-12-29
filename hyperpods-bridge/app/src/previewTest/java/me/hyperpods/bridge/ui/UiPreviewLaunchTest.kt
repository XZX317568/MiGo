package me.hyperpods.bridge.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.ImageView
import java.time.Duration
import java.io.File
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class UiPreviewLaunchTest {
    @Test fun previewOpensWithTheVerifiedAirPodsPro2Sample() {
        assertTrue("preview package must coexist with MiGo", BuildConfig.APPLICATION_ID.endsWith(".preview"))
        val intent = android.content.Intent().putExtra("night", false)
        val owner = Robolectric.buildActivity(UiPreviewActivity::class.java, intent).setup().visible()
        val activity = owner.get()
        try {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            assertTrue(activity.getString(R.string.preview_app_name) in setOf("MiGo 试验版", "MiGo Preview"))
            assertEquals("A3049", activity.fixture.getModelNumber())
            assertEquals("AirPods Pro 2", activity.fixture.getModelName())
            assertTrue(activity.fixture.isConnected())
            assertEquals(93, activity.fixture.getBatteryLeft())
            assertEquals(100, activity.fixture.getBatteryRight())
            assertEquals(68, activity.fixture.getBatteryCase())
            for (id in listOf(R.id.heroProductImage, R.id.heroRightImage, R.id.heroCaseImage)) {
                val art = activity.findViewById<ImageView>(id)
                assertEquals(View.VISIBLE, art.visibility)
                assertTrue("Preview product art is missing for $id",
                    requireNotNull(art.drawable).intrinsicWidth > 0)
            }
            val snapshot = ControlUiSnapshotCodec.decode(activity.fixture.uiSnapshot)
            assertTrue(snapshot.connected)
            assertEquals("A3049", snapshot.textValues["model_number"])
            assertEquals("AirPods Pro", snapshot.textValues["display_device_name"])
            assertEquals("A3049", snapshot.textValues["display_model_number"])
            assertEquals(93, snapshot.intValues["battery_left"])
            assertEquals(100, snapshot.intValues["battery_right"])
            assertEquals(68, snapshot.intValues["battery_case"])
            assertTrue("fixture state must reach the App bus", HpControlBus.isConnected)
            assertEquals("93%", activity.findViewById<android.widget.TextView>(R.id.tvBatteryLeft).text.toString())
            val appInfo = activity.packageManager.getApplicationInfo(activity.packageName,
                android.content.pm.PackageManager.GET_META_DATA)
            assertTrue(appInfo.metaData == null || !appInfo.metaData.containsKey("xposedmodule"))
            @Suppress("DEPRECATION")
            val packageInfo = activity.packageManager.getPackageInfo(activity.packageName,
                android.content.pm.PackageManager.GET_PERMISSIONS)
            val permissions = packageInfo.requestedPermissions.orEmpty().toSet()
            for (permission in listOf("android.permission.BLUETOOTH_CONNECT", "android.permission.INTERNET",
                "android.permission.POST_NOTIFICATIONS", "android.permission.RECEIVE_BOOT_COMPLETED")) {
                assertTrue("Visual preview must not request $permission", permission !in permissions)
            }

            val root = activity.findViewById<View>(R.id.appRoot)
            val width = 390
            val height = 844
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            assertTrue(root.width > 0 && root.height > 0)
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            try {
                root.draw(Canvas(bitmap))
                val output = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it, "MiGoPreviewHome") }
                    ?: File("build/render-evidence/MiGoPreviewHome")
                output.mkdirs()
                File(output, "home.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
        } finally {
            owner.pause().stop().destroy()
        }
    }
}
