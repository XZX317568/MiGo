package me.hyperpods.bridge.ui

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.service.AirPodsControlService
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

/** Permission readiness follows the actual service; copy is selected by Android Resources. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class BluetoothPermissionSurfaceReplayTest {
    class PermissionActivity : MainActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }
        override fun previewControl(): IAirPodsControl? = null
        override fun requestAppState(requestId: String) = Unit
        override fun startService(service: Intent): ComponentName? = service.component
        override fun startForegroundService(service: Intent): ComponentName? = service.component
        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int) = true
        override fun unbindService(connection: ServiceConnection) = Unit
    }

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit().clear().commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS,
            app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        HpControlBus.attach(null)
        DailyReadiness.invalidate()
    }

    @After fun cleanup() {
        HpControlBus.attach(null)
        DailyReadiness.invalidate()
    }

    @Test @Config(sdk = [29, 30])
    fun legacyPermissionDiagnosticsFollowTheActualServiceAndFreshAuthorization() {
        val app = RuntimeEnvironment.getApplication()
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val binder = AirPodsControlService::class.java.getDeclaredField("binder").apply {
            isAccessible = true
        }.get(service) as IAirPodsControl
        assertEquals(AirPodsResult.ERR_PERMISSION, binder.requestConnect())
        assertEquals(AirPodsResult.ERR_PERMISSION, binder.requestConnectDevice("00:11:22:33:44:55"))

        fun bluetooth() = DiagnosticReader.read(app).single { it.kind == DiagnosticKind.BLUETOOTH }
        val missing = bluetooth()
        assertEquals("A service-rejected permission cannot be shown as healthy", DiagnosticLevel.ISSUE, missing.level)
        assertEquals(R.string.diag_bluetooth_permission, missing.detail)
        assertEquals(DiagnosticAction.BLUETOOTH, missing.action)
        assertEquals(false, DailyReadiness.facts(app).bluetoothGranted)
        assertTrue(ReadinessItem.BLUETOOTH in DailyReadiness.evaluate(DailyReadiness.facts(app)).issues)

        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        DailyReadiness.invalidate()
        assertEquals(DiagnosticLevel.OK, bluetooth().level)
        assertEquals(true, DailyReadiness.facts(app).bluetoothGranted)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        DailyReadiness.invalidate()
        assertEquals(DiagnosticLevel.ISSUE, bluetooth().level)
        assertEquals(false, DailyReadiness.facts(app).bluetoothGranted)
    }

    @Test fun modernPermissionDiagnosticsDoNotRequireLocationAndNoticeNearbyRevocation() {
        val app = RuntimeEnvironment.getApplication()
        fun bluetooth() = DiagnosticReader.read(app).single { it.kind == DiagnosticKind.BLUETOOTH }
        assertEquals(DiagnosticLevel.OK, bluetooth().level)
        assertEquals(true, DailyReadiness.facts(app).bluetoothGranted)
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        DailyReadiness.invalidate()
        assertEquals(DiagnosticLevel.ISSUE, bluetooth().level)
        assertEquals(R.string.diag_bluetooth_scan_limited, bluetooth().detail)
        assertEquals(true, DailyReadiness.facts(app).bluetoothGranted)
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val binder = AirPodsControlService::class.java.getDeclaredField("binder").apply {
            isAccessible = true
        }.get(service) as IAirPodsControl
        // No device is paired: both Binder entrypoints reach their normal paired-target checks.
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, binder.requestConnect())
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, binder.requestConnectDevice("00:11:22:33:44:55"))
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        assertEquals(AirPodsResult.ERR_PERMISSION, binder.requestConnect())
        assertEquals(AirPodsResult.ERR_PERMISSION, binder.requestConnectDevice("00:11:22:33:44:55"))
    }

    @Test @Config(sdk = [30, 35])
    fun diagnosticPermissionCopyNamesThePermissionOnThisAndroidVersion() {
        val app = RuntimeEnvironment.getApplication()
        for (locale in listOf(Locale.SIMPLIFIED_CHINESE, Locale.US)) {
            val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
                setLocale(locale)
            })
            val modern = Build.VERSION.SDK_INT >= 31
            val expected = if (locale.language == "zh") {
                if (modern) "需要附近设备权限才能连接耳机。" else "此系统需要位置权限才能连接耳机。"
            } else {
                if (modern) "Nearby devices permission is needed to connect."
                else "This Android version needs Location permission to connect."
            }
            assertEquals(expected, context.getString(R.string.diag_bluetooth_permission))
        }
    }

    @Test @Config(sdk = [30, 35], qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chinesePermissionResourcesReachTheRealRecoveryAndOnboardingPages() = permissionPages(false)

    @Test @Config(sdk = [30, 35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun englishPermissionResourcesReachTheRealRecoveryAndOnboardingPages() = permissionPages(true)

    private fun permissionPages(english: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val modern = Build.VERSION.SDK_INT >= 31
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        val expectedDetail = when {
            english && modern -> "Grant the Nearby devices permission to connect and read battery levels."
            english -> "This Android version needs Location permission to discover and connect to Bluetooth earbuds and read battery levels."
            modern -> "授予附近设备权限后，即可连接耳机并读取电量。"
            else -> "此系统需要位置权限来发现与连接蓝牙耳机，授予后即可读取电量。"
        }
        val expectedSettings = when {
            english && modern -> "Allow Nearby devices access in MiGo settings."
            english -> "Allow Location access in MiGo settings."
            modern -> "请在 MiGo 设置中允许访问附近的设备。"
            else -> "请在 MiGo 设置中允许访问位置。"
        }
        val expectedGuide = when {
            english && modern -> "Nearby devices access connects and controls your AirPods. You can keep browsing without it."
            english -> "This Android version uses Location permission to discover and connect to AirPods. You can keep browsing without it."
            modern -> "「附近的设备」权限用于连接与控制 AirPods。暂不授权也可以继续浏览。"
            else -> "此系统的位置权限用于发现与连接 AirPods。暂不授权也可以继续浏览。"
        }
        assertEquals(expectedDetail, app.getString(R.string.connection_permission_detail))
        assertEquals(expectedSettings, app.getString(R.string.connection_permission_settings_detail))
        assertEquals(expectedGuide, app.getString(R.string.onboarding_permission_detail))
        val label = "${if (english) "en" else "zh"}-api${Build.VERSION.SDK_INT}"
        val prefs = app.getSharedPreferences("hyperpods_settings", 0)
        prefs.edit().putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        val fixture = PermissionActivity::class.java
        val home = Robolectric.buildActivity(fixture, Intent(app, fixture)).setup()
        try {
            val activity = home.get()
            val root = activity.findViewById<ViewGroup>(R.id.appRoot)
            layout(root)
            val recovery = activity.findViewById<View>(R.id.connectionRecovery)
            assertEquals(View.VISIBLE, recovery.visibility)
            assertTrue(descendants(recovery).filterIsInstance<TextView>().any { it.text.toString() == expectedDetail })
            capture(root, "$label-recovery")
        } finally { home.close() }

        prefs.edit().putInt(OnboardingProgress.KEY, OnboardingProgress.CONNECT).commit()
        val guide = Robolectric.buildActivity(fixture, Intent(app, fixture)).setup()
        try {
            val activity = guide.get()
            val root = activity.findViewById<ViewGroup>(R.id.appRoot)
            layout(root)
            val btStatus = root.findViewWithTag<TextView>("setup-check-status-BLUETOOTH_PERMISSION")
            val expectedShort = app.getString(
                if (modern) R.string.setup_choice_bt_desc else R.string.setup_choice_bt_desc_legacy
            )
            assertTrue(btStatus.isShown)
            assertEquals(expectedShort, btStatus.text.toString())
            val permissionDetail = root.findViewWithTag<TextView>("setup-bluetooth-permission-detail")
            assertEquals(View.GONE, permissionDetail.visibility)
            assertEquals(expectedGuide, permissionDetail.text.toString())
            val helpText = root.findViewWithTag<TextView>("setup-check-help-BLUETOOTH_PERMISSION")
            assertEquals(View.GONE, helpText.visibility)
            assertEquals(app.getString(R.string.setup_how_0), helpText.text.toString())
            assertNull("Copy inspection must not ask for permission", shadowOf(activity).lastRequestedPermission)
            capture(root, "$label-onboarding")
        } finally { guide.close() }
    }

    private fun layout(root: View) {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 400, 800)
            root.viewTreeObserver.dispatchOnGlobalLayout()
        }
    }

    private fun capture(root: View, name: String) {
        val folder = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val output = File(folder, "$name.png")
        assertFalse("Keep earlier render evidence", output.exists())
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(bitmap))
            output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
