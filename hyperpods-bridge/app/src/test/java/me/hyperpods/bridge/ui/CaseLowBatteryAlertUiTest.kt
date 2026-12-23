package me.hyperpods.bridge.ui

import java.io.File
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.Capability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 「充电盒低电量提醒」在 App 侧的合同：本地开关，不碰耳机。
 *
 * 三条不能破的性质：
 *  1. 断连 / 型号未知时**仍然可见、可点**（它写的是本机偏好，不是设备配置）；
 *  2. 它不经过 Binder —— 读/写都走 [me.hyperpods.bridge.service.CaseBatteryAlertPreferences]；
 *  3. 文案是用户批准的原话，逐字不变。
 *
 * 真实渲染、字体放大与点击写偏好见 `src/renderTest/.../BatteryPageRenderTest.kt`
 * （需要 `-PhpUiRender`，普通单测不引 Robolectric）。
 */
class CaseLowBatteryAlertUiTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=${System.getProperty("user.dir")}）")
    }

    private fun read(rel: String): String = File(moduleDir(), rel).readText()

    private val layout: String get() = read("src/main/res/layout/page_battery.xml")
    private val iosRow: String get() = read("src/main/java/me/hyperpods/bridge/ui/IosRow.kt")
    private val featureTable: String get() = read("src/main/java/me/hyperpods/bridge/ui/AppFeatureTable.kt")
    private val strings: String get() = read("src/main/res/values/strings_case_alert.xml")

    @Test
    fun theSwitchIsANamedLocalFeature() {
        val parsed = AppFeature.parse("switch:case_low_battery_alert")
        assertEquals(AppFeature.Named("case_low_battery_alert"), parsed)
        assertTrue("本地开关也必须登记进 SWITCHES，否则布局那一行是死的",
            "case_low_battery_alert" in AppFeature.SWITCHES)
        assertTrue("必须登记进 LOCAL_SWITCHES，否则断连/型号未知会被置灰或收起",
            "case_low_battery_alert" in AppFeature.LOCAL_SWITCHES)
    }

    @Test
    fun theLocalSwitchDoesNotCountAsADeviceWrite() {
        assertFalse(DeviceConfigGate.writesDevice("SWITCH", "case_low_battery_alert"))
        assertTrue("其他开关仍是设备写入，别被这条豁免放宽",
            DeviceConfigGate.writesDevice("SWITCH", "ear_detection"))
        assertTrue(DeviceConfigGate.writesDevice("CHOICE", "press_hold_left"))
        assertTrue(DeviceConfigGate.writesDevice("SLIDER", "chime_volume"))
        assertTrue(DeviceConfigGate.writesDevice("ACTION", "find_pods"))
    }

    @Test
    fun theLocalSwitchIsUsableWhileDisconnectedAndModelUnknown() {
        assertTrue("断连时也要能改这条提醒", DeviceConfigGate.enabled(
            kindName = "SWITCH",
            featureName = "case_low_battery_alert",
            connected = false,
            caseConnected = false,
            requiresCase = false,
            requiresConnected = false,
            enabledByGate = true
        ))
        assertFalse("设备开关在断连时仍必须置灰", DeviceConfigGate.enabled(
            kindName = "SWITCH",
            featureName = "ear_detection",
            connected = false,
            caseConnected = false,
            requiresCase = false,
            requiresConnected = false,
            enabledByGate = true
        ))
        assertTrue("型号未知时本地开关仍要显示", AppRowVisibility.visible(
            kindName = "SWITCH",
            featureName = "case_low_battery_alert",
            capabilityName = null,
            modelKnown = false,
            capabilitySupported = false
        ))
        assertFalse("型号未知时设备开关照旧收起", AppRowVisibility.visible(
            kindName = "SWITCH",
            featureName = "ear_detection",
            capabilityName = null,
            modelKnown = false,
            capabilitySupported = false
        ))
    }

    @Test fun aKnownModelWithoutACaseBatteryDoesNotOfferACaseReminder() {
        for (model in AirPodsModels.all) for (number in model.modelNumbers) {
            assertEquals(number, model.hasCaseBattery, AppRowVisibility.visible(
                "SWITCH", "case_low_battery_alert", null, true, false, number))
        }
        for (number in listOf("", "unknown-model", "A2096")) {
            assertTrue("未知或断连仍保留本地提醒：$number", AppRowVisibility.visible(
                "SWITCH", "case_low_battery_alert", null, false, false, number))
        }
        val visibility = iosRow.substringAfter("private fun refreshVisibility() {")
            .substringBefore("private fun visibleWhenModeMatches()")
        val modelLookup = visibility.substringAfter("val modelNumber = when {").substringBefore("else -> null")
        assertTrue(modelLookup.contains("\"case_low_battery_alert\""))
        assertTrue(modelLookup.contains("HpControlBus.visibleModelNumber()"))
        assertTrue(iosRow.contains("modelNumber = modelNumber"))
        val native = read("src/main/java/me/hyperpods/bridge/xposed/NativeFeatureStateRenderer.kt")
        assertTrue(native.contains("show(KEY_CASE_ALERT, !known || me.hyperpods.bridge.protocol.AirPodsModels.of(number).hasCaseBattery)"))
    }

    @Test fun theBatteryReminderRemainsAccessibleForKnownAndUnknownDevices() {
        for (model in AirPodsModels.all) for (number in model.modelNumbers) {
            assertTrue(number, AppFeatureTable.batteryPageSupported(true, number) { Capability.valueOf(it) in model.capabilities })
        }
        assertTrue(AppFeatureTable.batteryPageSupported(false, "") { false })
        assertTrue("未知/断连仍可进本机提醒", AppFeatureTable.batteryPageSupported(false, "A2096") { false })
        assertTrue(iosRow.contains("AppFeatureTable.batteryPageSupported("))
        assertTrue(SourceTree.unit(SourceUnit.MAIN_ACTIVITY).contains("AppFeatureTable.batteryPageSupported("))
    }

    @Test
    fun readAndWriteGoToTheLocalPreferences() {
        assertTrue("读：必须走本地偏好",
            iosRow.contains("\"case_low_battery_alert\" -> CaseBatteryAlertPreferences.enabled(context)"))
        assertTrue("写：必须写本地偏好并返回 OK",
            iosRow.contains("CaseBatteryAlertPreferences.setEnabled(context, value)")
        )
        assertFalse("本地开关绝不能顺手发一条 Binder 命令",
            iosRow.contains("\"case_low_battery_alert\" -> HpControlBus"))
        assertTrue("状态机必须共享一个豁免名单",
            featureTable.contains("\"SWITCH\" -> featureName in AppFeature.LOCAL_SWITCHES"))
    }

    @Test
    fun theBatteryPageCarriesTheRowWithoutDeviceGates() {
        assertTrue("电池与健康页必须有这一行",
            layout.contains("app:hpFeature=\"switch:case_low_battery_alert\""))
        assertTrue(layout.contains("app:hpTitle=\"@string/row_case_low_battery_alert\""))
        assertTrue(layout.contains("app:hpSubtitle=\"@string/row_case_low_battery_alert_sub\""))
        val row = layout.substringAfter("switch:case_low_battery_alert").substringBefore("/>")
        assertFalse("本地开关不要求连接", row.contains("hpRequiresConnected"))
        assertFalse("本地开关不要求充电盒在场", row.contains("hpRequiresCase"))
    }

    @Test
    fun theCopyIsExactlyWhatTheUserApproved() {
        val title = Regex("""<string name="row_case_low_battery_alert">([^<]+)</string>""")
            .find(strings)?.groupValues?.get(1)
        val subtitle = Regex("""<string name="row_case_low_battery_alert_sub">([^<]+)</string>""")
            .find(strings)?.groupValues?.get(1)
        assertNotNull("缺标题资源", title)
        assertNotNull("缺副标题资源", subtitle)
        assertEquals("充电盒低电量提醒", title)
        assertEquals("电量不高于 20% 时静默提醒", subtitle)
        assertNull("不要另造一份同义文案", Regex("""<string name="row_case_low_battery_alert_(alt|detail)">""")
            .find(strings))
    }
}
