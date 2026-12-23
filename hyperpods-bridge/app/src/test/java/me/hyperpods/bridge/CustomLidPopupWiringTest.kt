package me.hyperpods.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 20261022-lidpopup1：开盖自定义弹窗的接线守卫。
 *
 * 这条链跨三个进程，最典型的坏法是「看着接好了、其实没人收」：
 *  · 蓝牙进程读不到 App 私有 prefs → 必须走只读 provider 白名单；
 *  · 广播若用我们自己的签名权限当**发送方**门槛，蓝牙进程拿不到，弹窗永远不出现（R17）；
 *  · 卡片没授权悬浮窗时不能吞掉原生面板，否则用户点了半天没反应。
 */
class CustomLidPopupWiringTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String = File(module(), "src/main/" + rel).readText()

    @Test
    fun theTriggerHandsOffAndChecksThePreference() {
        val trigger = src("java/me/hyperpods/bridge/xposed/AirPodsLidTrigger.kt")
        assertTrue("开盖时要先尝试自定义卡片", trigger.contains("handOffToCustomPopup("))
        assertTrue("交给卡片时不要继续弹原生面板", trigger.contains("return@safely"))
        assertTrue("要发契约里的 action", trigger.contains("CustomLidPopupContract.ACTION"))
        assertTrue("开关要走只读 provider", trigger.contains("CustomLidPopupContract.PREF_KEY"))
        assertTrue("要查白名单 authority", trigger.contains(".vendor/"))
    }

    @Test
    fun theReceiverUsesABluetoothPermissionNotOurSignature() {
        val contract = src("java/me/hyperpods/bridge/protocol/CustomLidPopupContract.kt")
        assertTrue(
            "发送方是蓝牙进程：必须要求它持有的 BLUETOOTH_PRIVILEGED",
            contract.contains("android.permission.BLUETOOTH_PRIVILEGED")
        )
        val service = src("java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        assertTrue("服务要注册接收器", service.contains("registerLidPopupReceiver()"))
        assertTrue("必须用发送方权限闸门", service.contains("CustomLidPopupContract.SENDER_PERMISSION"))
        assertTrue("要在 onDestroy 注销", service.contains("lidPopupReceiver?.let"))
        assertTrue("要真的判一次再弹", service.contains("CustomLidPopupPolicy.shouldShow("))
    }

    @Test
    fun theSwitchIsExposedAcrossProcesses() {
        val exposed = src("java/me/hyperpods/bridge/service/ExposedPrefs.kt")
        assertTrue("白名单要有旧键别名", exposed.contains("\"custom_lid_popup\""))
        assertTrue("新键必须引用权威偏好而不是另存默认值", exposed.contains("LidPopupPreferences.FEATURE_ID to false"))
        val contract = src("java/me/hyperpods/bridge/protocol/CustomLidPopupContract.kt")
        assertTrue("蓝牙路由与 UI 只读同一个键", contract.contains("PREF_KEY = LidPopupPreferences.FEATURE_ID"))
        val provider = src("java/me/hyperpods/bridge/service/VendorPrefProvider.kt")
        assertTrue("旧 URI 也必须解析权威值", provider.contains("ExposedPrefs.value(ctx, key)"))
    }

    @Test
    fun theManifestDeclaresThePopupWindow() {
        val manifest = src("AndroidManifest.xml")
        assertTrue("悬浮窗需要这个权限", manifest.contains("android.permission.SYSTEM_ALERT_WINDOW"))
        assertTrue("保留手动预览入口", manifest.contains(".ui.LidPopupActivity"))
        assertTrue("预览入口不进最近任务", manifest.contains("android:excludeFromRecents=\"true\""))
    }

    /**
     * 卡片必须挂在**悬浮窗**上。
     *
     * 2026-10-22 真机教训：一开始用透明 Activity，日志打了「已显示」，屏幕上什么都没有 ——
     * `Abort background activity starts from 10298`。后台起 Activity 在 Android 17 上被拦。
     */
    @Test
    fun theCardIsAnOverlayWindowNotAnActivity() {
        val overlay = src("java/me/hyperpods/bridge/ui/LidPopupWindow.kt")
        assertTrue("要用 WindowManager", overlay.contains("WindowManager"))
        assertTrue("要用 TYPE_APPLICATION_OVERLAY", overlay.contains("TYPE_APPLICATION_OVERLAY"))
        assertTrue("要真的 addView", overlay.contains("addView(view, params)"))
        assertTrue("到点要自己撤掉", overlay.contains("removeCallbacks(dismiss)"))
        val service = src("java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        assertTrue("服务要调悬浮窗", service.contains("LidPopupWindow.show("))
        assertTrue("服务销毁时要撤窗", service.contains("LidPopupWindow.hide()"))
    }

    @Test fun actualDisplayResultControlsAcknowledgementAndThrottle() {
        val service = src("java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        assertTrue(service.contains("resultCode = if (onLidPopupRequest(intent)) CustomLidPopupContract.SHOWN else 0"))
        assertTrue(service.contains("if (shown) {") && service.contains("lastLidPopupShownMs = android.os.SystemClock.elapsedRealtime()"))
        val trigger = src("java/me/hyperpods/bridge/xposed/AirPodsLidTrigger.kt")
        assertTrue(trigger.contains("sendOrderedBroadcast("))
        assertTrue(trigger.contains("resultCode != CustomLidPopupContract.SHOWN && valid(event, helper)"))
        assertTrue(trigger.contains("CustomLidPopupContract.ACTION_CANCEL"))
    }

    @Test fun productPictureOnlyUsesFreshSnapshotForTheRequestedDevice() {
        val service = src("java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        val request = service.substringAfter("private fun onLidPopupRequest(").substringBefore("private fun ")
        assertTrue("请求必须携带原始地址和会话授权", request.contains("val support = popupToken(intent) ?: return false"))
        assertTrue("型号、电量和地址来自同一次原子快照", request.contains("withBackendSnapshot<ControlUiSnapshot?>(null) { it.uiSnapshot() }"))
        assertTrue("快照必须属于请求发起时的授权", request.contains("if (supportFor(snapshot) != support) return false"))
        assertTrue("显示前再次核实该地址仍持有原授权", request.contains("DeviceSupportChannel.token(requested) != support"))
        assertTrue("展示数据必须由已核实快照生成", request.contains("val snap = batteryDisplay(snapshot)"))
        assertFalse("不能退回旧磁盘电量快照", request.contains("BatterySnapshotStore.read("))
        assertFalse("不能拼接可能跨会话的独立地址读取", request.contains("connectedDeviceAddress()"))

        val support = service.substringAfter("private fun supportFor(snapshot:").substringBefore("private fun ")
        assertTrue("必须已连接且型号在白名单", support.contains("!snapshot.connected || !AirPodsModels.isKnown("))
        assertTrue("快照地址和会话必须匹配当前授权", support.contains("DeviceSupportChannel.token(snapshot.deviceAddress)?.takeIf { it.session == snapshot.sessionId }"))
        val display = service.substringAfter("private fun batteryDisplay(").substringBefore("private fun ")
        assertTrue("展示必须经同一采样新鲜度判据", display.contains("val fresh = ready && batteryReadingFresh(snapshot)"))
        val freshness = service.substringAfter("private fun batteryReadingFresh(").substringBefore("private fun ")
        assertTrue("新鲜度使用实际电量回读时间", freshness.contains("BatteryFreshness.isFresh(") && freshness.contains("batteryReadingAt(snapshot), android.os.SystemClock.elapsedRealtime()"))
        assertTrue("过期或缺失电量显示未知", display.contains("takeIf { fresh && it in 0..100 } ?: -1"))
    }
}
