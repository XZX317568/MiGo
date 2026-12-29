package me.hyperpods.bridge.ui

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.R
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.service.AirPodsControlService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConnectionRecoveryRenderTest {
    @Test fun disconnectedHomeShowsTheRealRecoverySurface() = render("disconnected", ConnectionRecovery.State.DISCONNECTED)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
    fun compactDisconnectedHomeShowsQuietPill() = render("disconnected-320", ConnectionRecovery.State.DISCONNECTED, 320)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
    fun compactHomeFitsBothActions() = render("retry-320", ConnectionRecovery.State.RETRY, 320)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun standbyHomeUsesDarkColors() = render("standby-dark", ConnectionRecovery.State.STANDBY)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
    fun smallPhoneAndLargeTextKeepEveryActionReadable() = render("small-large-text", ConnectionRecovery.State.PERMISSION, 320, 1.3f)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h800dp-mdpi")
    fun permanentPermissionDenialUsesAReadableSettingsAction() = renderPermissionSettingsFallback()

    @Test fun requestFeedbackDisablesOnlyThePrimaryAction() = render("connecting", ConnectionRecovery.State.CONNECTING)

    @Test fun timeoutKeepsAnActionableRecoverySurface() = render("retry", ConnectionRecovery.State.RETRY)

    @Test fun unknownLinkObservationShowsUnknownInsteadOfDisconnected() =
        render("unknown", ConnectionRecovery.State.UNKNOWN)

    @Test fun healthyHomeHasNoExtraRecoveryCard() = render("connected", ConnectionRecovery.State.HIDDEN)

    private fun render(name: String, state: ConnectionRecovery.State, width: Int = 400, fontScale: Float = 1f) {
        RuntimeEnvironment.setFontScale(fontScale)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS)
        if (state == ConnectionRecovery.State.PERMISSION) {
            shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        }
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        val intent = Intent(RuntimeEnvironment.getApplication(), RenderActivity::class.java)
            .putExtra("connected", state == ConnectionRecovery.State.HIDDEN)
            .putExtra("standby", state == ConnectionRecovery.State.STANDBY)
            .putExtra("linkState", if (state == ConnectionRecovery.State.UNKNOWN)
                LinkStateReadPolicy.UNKNOWN else if (state == ConnectionRecovery.State.STANDBY) 1
                else if (state == ConnectionRecovery.State.HIDDEN) 0 else 2)
        val controller = Robolectric.buildActivity(RenderActivity::class.java, intent).setup()
        val activity = controller.get()
        val shell = activity.findViewById<View>(R.id.appRoot)
        val card = activity.findViewById<ConnectionRecoveryView>(R.id.connectionRecovery)
        if (state == ConnectionRecovery.State.CONNECTING || state == ConnectionRecovery.State.RETRY) {
            val request = androidx.lifecycle.ViewModelProvider(activity)[ConnectionRecoveryModel::class.java].recovery
            if (state == ConnectionRecovery.State.CONNECTING) request.request(android.os.SystemClock.elapsedRealtime())
            else request.failed()
            MainActivity::class.java.getDeclaredMethod("refresh").apply { isAccessible = true }.invoke(activity)
        }
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(state, ConnectionRecoveryView::class.java.getDeclaredField("displayedState")
            .apply { isAccessible = true }.get(card))
        var requests = 0
        var settings = 0
        card.onConnect = { requests++ }
        card.onBluetoothSettings = { settings++ }
        shell.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        shell.layout(0, 0, width, 800)
        if (state == ConnectionRecovery.State.DISCONNECTED || state == ConnectionRecovery.State.HIDDEN) {
            val metersVisible = state == ConnectionRecovery.State.HIDDEN || me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK
            for (id in listOf(R.id.batteryLeft, R.id.batteryRight, R.id.batteryCase,
                R.id.tvBatteryLeft, R.id.tvBatteryRight, R.id.tvBatteryCase)) {
                assertEquals(metersVisible, shell.findViewById<View>(id).isShown)
            }
        }
        if (state == ConnectionRecovery.State.HIDDEN) {
            assertEquals(View.GONE, card.visibility)
        } else {
            assertEquals(View.VISIBLE, card.visibility)
            assertTrue(card.width > 0 && card.height > 0)
            val text = textViews(card).filter { it.isShown }
            val quietSingleAction = state == ConnectionRecovery.State.DISCONNECTED ||
                state == ConnectionRecovery.State.CONNECTING
            if (state == ConnectionRecovery.State.DISCONNECTED) {
                assertEquals("No duplicate title, instructions, or secondary button on quiet Home", 1, text.size)
                assertEquals(activity.getString(R.string.connection_connect), text.single().text.toString())
                assertFalse(textViews(shell).any { it.isShown && it.text.contains("未连接") })
            }
            if (state == ConnectionRecovery.State.CONNECTING) {
                assertEquals("Quiet connecting Home shows only the disabled primary pill", 1, text.size)
                assertEquals(activity.getString(R.string.connection_connecting_action), text.single().text.toString())
            }
            if (state == ConnectionRecovery.State.RETRY) {
                assertTrue(text.any { it.text == activity.getString(R.string.connection_retry_detail) })
            }
            text.forEach { label ->
                val layout = label.layout ?: throw AssertionError("Text was not laid out: ${label.text}")
                assertEquals("Text is clipped: ${label.text}", label.text.length,
                    layout.getLineEnd(layout.lineCount - 1))
                assertTrue("Text height is clipped: ${label.text}",
                    layout.height <= label.height - label.compoundPaddingTop - label.compoundPaddingBottom)
            }
            val actions = text.filterIsInstance<android.widget.Button>()
            val settingsButton = ConnectionRecoveryView::class.java.getDeclaredField("settings")
                .apply { isAccessible = true }.get(card) as android.widget.Button
            assertEquals(if (quietSingleAction) 1 else 2, actions.size)
            actions.forEach {
                assertTrue("Touch targets must remain 48dp high", it.height >= 48)
                assertNull(it.stateListAnimator)
                assertEquals(0f, it.elevation, 0f)
                val row = it.parent as View
                assertTrue("Action must stay within its container width", it.left >= 0 && it.right <= row.width)
            }
            if (quietSingleAction) {
                assertEquals(View.GONE, settingsButton.visibility)
                assertTrue(settingsButton.isEnabled)
                val row = actions[0].parent as View
                assertTrue("Quiet Home pill stays compact instead of stretching full width",
                    actions[0].width in 1 until row.width)
                assertTrue("Quiet Home pill is centered horizontally",
                    kotlin.math.abs(actions[0].left - (row.width - actions[0].right)) <= 1)
                assertEquals(state != ConnectionRecovery.State.CONNECTING, actions[0].isEnabled)
                assertEquals(if (state == ConnectionRecovery.State.CONNECTING) 0.5f else 1f, actions[0].alpha, 0.01f)
                actions[0].performClick()
                assertEquals(0, settings)
                assertEquals(if (state == ConnectionRecovery.State.CONNECTING) 0 else 1, requests)
            } else {
                assertEquals(View.VISIBLE, settingsButton.visibility)
                assertSame(settingsButton, actions[1])
                assertEquals(activity.getString(R.string.connection_bluetooth_settings), actions[1].text.toString())
                if (fontScale == 1f) {
                    assertEquals(actions[0].top, actions[1].top)
                    assertTrue(actions[0].right < actions[1].left)
                } else {
                    val sideBySide = actions[0].top == actions[1].top && actions[0].right < actions[1].left
                    val stacked = actions[0].bottom < actions[1].top
                    assertTrue("Recovery actions must not overlap", sideBySide || stacked)
                }
                assertTrue(actions[0].isEnabled)
                assertTrue(actions[1].isEnabled)
                actions[0].performClick()
                actions[1].performClick()
                assertEquals(1, settings)
                assertEquals(1, requests)
            }
        }
        val bitmap = Bitmap.createBitmap(width, 800, Bitmap.Config.ARGB_8888)
        shell.draw(Canvas(bitmap))
        val evidence = System.getenv("HP_RENDER_EVIDENCE_DIR")
        val out = (evidence?.let { File(it, "connection-recovery") }
            ?: File("build/render-evidence/ConnectionRecoveryRenderTest")).apply { mkdirs() }
        val image = File(out, "$name.png")
        if (evidence != null) assertFalse("Do not replace render evidence", image.exists())
        image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        controller.close()
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        RuntimeEnvironment.setFontScale(1f)
    }

    private fun renderPermissionSettingsFallback() {
        RuntimeEnvironment.setFontScale(1.8f)
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        RuntimeEnvironment.getApplication().getSharedPreferences("hyperpods_settings", 0).edit()
            .putBoolean("asked_bluetooth_permission", true).commit()
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        val controller = Robolectric.buildActivity(PermissionFallbackActivity::class.java).setup()
        val activity = controller.get()
        val shell = activity.findViewById<View>(R.id.appRoot)
        val card = activity.findViewById<ConnectionRecoveryView>(R.id.connectionRecovery)
        shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
        assertEquals("前往应用设置", textViews(card).filterIsInstance<android.widget.Button>().first().text.toString())
        shell.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        shell.layout(0, 0, 320, 800)
        val actions = textViews(card).filterIsInstance<android.widget.Button>()
        assertEquals(2, actions.size)
        assertTrue("大字体时按钮应纵向占满卡片宽度，避免窄列折字",
            actions.all { it.width >= card.width - card.paddingLeft - card.paddingRight - 1 })
        textViews(card).filter { it.isShown }.forEach { label ->
            val layout = label.layout ?: throw AssertionError("Text was not laid out: ${label.text}")
            assertEquals(label.text.toString(), label.text.length, layout.getLineEnd(layout.lineCount - 1))
            assertTrue(layout.height <= label.height - label.compoundPaddingTop - label.compoundPaddingBottom)
        }
        val bitmap = Bitmap.createBitmap(320, 800, Bitmap.Config.ARGB_8888)
        shell.draw(Canvas(bitmap))
        val evidence = System.getenv("HP_RENDER_EVIDENCE_DIR")
        val out = evidence?.let { File(it, "connection-recovery/permission-settings.png") }
            ?: File("build/render-evidence/ConnectionRecoveryRenderTest/permission-settings.png")
        if (evidence != null) assertFalse("Do not replace render evidence", out.exists())
        out.parentFile.mkdirs()
        out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        controller.close()
    }

    private fun textViews(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is android.view.ViewGroup -> (0 until view.childCount).flatMap { textViews(view.getChildAt(it)) }
        else -> emptyList()
    }

    /** The actual Activity lifecycle and visibility wiring, with only IPC supplied by a fixture. */
    open class RenderActivity : MainActivity() {
        override fun onCreate(savedInstanceState: android.os.Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }
        private val fixture by lazy { object : IAirPodsControl.Default() {
            override fun isConnected() = intent.getBooleanExtra("connected", false)
            override fun isCaseConnected() = isConnected
            override fun isBridgeStarted() = true
            override fun getLinkState() = intent.getIntExtra("linkState",
                if (isConnected) 0 else if (intent.getBooleanExtra("standby", false)) 1 else 2)
            override fun getDeviceName() = "AirPods Pro"
            override fun getModelNumber() = "A3049"
            override fun getModelName() = "AirPods Pro 2"
            override fun getFirmwareVersion() = ""
            override fun getSerialNumber() = ""
            override fun getConnectedDeviceAddress() = if (isConnected) "00:00:00:00:00:01" else ""
            override fun getNoiseMode() = 1
            override fun getBatteryLeft() = if (isConnected) 93 else -1
            override fun getBatteryRight() = if (isConnected) 96 else -1
            override fun getBatteryCase() = if (isConnected) 68 else -1
            override fun getStatusMessage() = ""
        } }
        override fun previewControl(): IAirPodsControl = fixture
        override fun requestAppState(requestId: String) {
            if (!fixture.isConnected) return
            sendBroadcast(Intent(AirPodsControlService.ACTION_STATE_CHANGED).setPackage(packageName)
                .putExtra(AirPodsControlService.EXTRA_DEVICE_ADDRESS, fixture.connectedDeviceAddress)
                .putExtra(AirPodsControlService.EXTRA_APP_STATE_REQUEST, requestId)
                .putExtra(AirPodsControlService.EXTRA_BATTERY_SESSION, 1L)
                .putExtra(AirPodsControlService.EXTRA_BATTERY_SEQUENCE, 1L)
                .putExtra(AirPodsControlService.EXTRA_BATTERY_LEFT, fixture.batteryLeft)
                .putExtra(AirPodsControlService.EXTRA_BATTERY_RIGHT, fixture.batteryRight)
                .putExtra(AirPodsControlService.EXTRA_BATTERY_CASE, fixture.batteryCase))
        }
    }

    class PermissionFallbackActivity : RenderActivity() {
        override fun shouldShowBluetoothPermissionRationale(permission: String) = false
    }
}
