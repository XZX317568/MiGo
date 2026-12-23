package me.hyperpods.bridge.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** OI-K167/复核：宿主接线「上报 → 落盘 → 自检页显示」整条链的源码守卫。 */
class HostWiringGuardTest {

    private val main = File("src/main")

    private fun text(rel: String) = File(main, rel).readText()

    /** AIDL 方法只能追加：这里钉完整有序列表，任何插到中间的新方法都会红。 */
    private val goldenOrder = listOf(
        "isServiceReady",
        "isConnected",
        "isCaseConnected",
        "getStatusMessage",
        "getDeviceName",
        "getModelNumber",
        "setDeviceName",
        "getBatteryLeft",
        "getBatteryRight",
        "getBatteryCase",
        "getNoiseMode",
        "setNoiseMode",
        "isEarDetectionEnabled",
        "setEarDetectionEnabled",
        "isConversationalAwarenessEnabled",
        "setConversationalAwarenessEnabled",
        "isAdaptiveVolumeEnabled",
        "setAdaptiveVolumeEnabled",
        "getAdaptiveAncStrength",
        "setAdaptiveAncStrength",
        "isCustomEqEnabled",
        "setCustomEqEnabled",
        "getCustomEqLow",
        "getCustomEqMid",
        "getCustomEqHigh",
        "setCustomEq",
        "getMicMode",
        "setMicMode",
        "isInCaseToneEnabled",
        "setInCaseToneEnabled",
        "getInCaseToneVolume",
        "setInCaseToneVolume",
        "getLongPressNoiseModes",
        "setLongPressNoiseModes",
        "getPressHoldLeft",
        "setPressHoldLeft",
        "getPressHoldRight",
        "setPressHoldRight",
        "getStemPressAction",
        "setStemPressAction",
        "isMultiDeviceEnabled",
        "setMultiDeviceEnabled",
        "isAutomaticConnectionEnabled",
        "setAutomaticConnectionEnabled",
        "takeOverAudio",
        "playCaseFindSound",
        "stopCaseFindSound",
        "getExtendedConfigJson",
        "setExtendedConfigJson",
        "getToggle",
        "setToggle",
        "listToggleIds",
        "getChoice",
        "setChoice",
        "listChoiceIds",
        "isHearingAidEnabled",
        "setHearingAidEnabled",
        "registerCallback",
        "unregisterCallback",
        "requestConnect",
        "settleUiNoiseMode",
        "getFirmwareVersion",
        "getSerialNumber",
        "getModelName",
        "getConnectedDeviceAddress",
        "runDiagnosticProbe",
        "getToneVolume",
        "setToneVolume",
        "getLinkState",
        "notifyUiSurface",
        "getForegroundState",
        "setNoiseModeIntent",
        "notifyUiSurfaceOwned",
        "reportHostWiring",
        "isBridgeStarted",
        "getUiSnapshot",
        "returnAudio",
        "requestConnectDevice",
        "getHeadGestureState",
        "configureHeadGestures",
        "prepareHeadGestures",
        "setHeadGestureTrial",
        "openHeadGestureScopeManager"
    )

    @Test fun aidlMethodOrderIsAppendOnly() {
        val names = Regex("""^\s*(?:boolean|int|void|Bundle|String(?:\[\])?)\s+(\w+)\s*\(""", RegexOption.MULTILINE)
            .findAll(text("aidl/me/hyperpods/bridge/IAirPodsControl.aidl"))
            .map { it.groupValues[1] }
            .toList()
        assertEquals("AIDL 既有事务码顺序必须原样保留，新方法只能追加在末尾", goldenOrder, names)
    }

    @Test fun bothEntriesUseTheSameNativeRetry() {
        val classic = text("java/me/hyperpods/bridge/xposed/BluetoothHooks.kt")
        assertTrue(classic.contains("internal fun installVendorHookWithRetry(attempt: Int = 0)"))
        val modern = text("java/me/hyperpods/bridge/xposed/HyperPodsModule.kt")
        assertTrue("真机入口也必须走有界重试（复核 M1）", modern.contains("BluetoothHooks.installVendorHookWithRetry()"))
        assertTrue("只能有一条重试链", classic.contains("compareAndSet(false, true)"))
    }

    @Test fun fragmentWiringNeedsRealHooks() {
        val feature = text("java/me/hyperpods/bridge/xposed/FeatureUiInjector.kt")
        assertTrue("零钩住不能返回 true（复核 M3）", feature.contains("return hookedTotal > 0"))
        assertTrue(feature.contains("HostWiringHealth.wired(fragmentWired, pageInjected)"))
    }

    @Test fun serviceStoresTheReportNextToForegroundHealth() {
        val svc = text("java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        val store = text("java/me/hyperpods/bridge/service/HostCapabilityEvidence.kt")
        assertTrue(svc.contains("override fun reportHostWiring(wired: Boolean, detail: String?): Boolean"))
        assertTrue("带时间的接线与legacy展示共用存储边界", svc.contains("HostCapabilityEvidence.recordSettings("))
        assertTrue("旧客户端也经过同一撤销边界", svc.contains("HostCapabilityEvidence.recordLegacy("))
        assertTrue("返回值用于判真落盘（L3）；实际交错见HostEvidenceCommitReplayTest", store.contains("editor.commit()"))
        assertTrue(store.contains("HostWiringHealth.PREFS_NAME"))
    }

    @Test fun injectorReportsFromBothLifecyclePathsAndOnBind() {
        val settings = SourceTree.unit(SourceUnit.SETTINGS_INJECTOR)
        assertTrue("插件锚点恢复时要报", settings.contains("runCatching { reportHostWiringToService(ctx.applicationContext) }"))
        assertTrue("不依赖锚点的 Activity.onResume 也要报（复核 M2）", settings.contains("host wiring report fail"))
        assertTrue("绑定成功后补报（复核 L2）", settings.contains("reportHostWiringToService(boundContext?.applicationContext)"))
        assertTrue("闸门关闭要报 gated（复核 M4）", settings.contains("\"gated\""))
        assertTrue(settings.contains("HostWiringReportPolicy.shouldSend"))
        assertTrue(settings.contains("reportHostWiringToService(ctx = ctx, okOverride = true)"))
    }

    @Test fun appShowsTheRowIncludingTheGatedState() {
        assertTrue(text("res/layout/page_lab.xml").contains("DiagnosticsView"))
        assertTrue(text("java/me/hyperpods/bridge/ui/DiagnosticsModel.kt").contains("HostWiringStatus.presentation(context)"))
        assertTrue(text("java/me/hyperpods/bridge/ui/AppFeature.kt").contains("\"host_wiring\""))
        // 20261028-labui1：状态行唯一入口是 LabStatus（文字与状态点同一次读），IosRow 扇出时调它。
        assertTrue(text("java/me/hyperpods/bridge/ui/LabStatus.kt").contains("\"host_wiring\" -> hostWiring(context)"))
        assertTrue(text("java/me/hyperpods/bridge/ui/LabStatus.kt").contains("HostWiringStatus.presentation(context)"))
        assertTrue(text("java/me/hyperpods/bridge/ui/IosRow.kt").contains("Kind.STATUS -> LabStatus.resolve(context, rowFeatureName())"))
        assertTrue(text("res/values/strings.xml").contains("host_wiring_gated"))
        assertTrue("STALE 不能把已知红洗成灰（复核 L4）", text("java/me/hyperpods/bridge/ui/HostWiringStatus.kt").contains("host_wiring_stale_bad_fmt"))
        assertTrue("OTA 后旧记录要失效（复核 L5）", text("java/me/hyperpods/bridge/service/HostCapabilityEvidence.kt").contains("HostWiringHealth.KEY_FINGERPRINT"))
    }
}
