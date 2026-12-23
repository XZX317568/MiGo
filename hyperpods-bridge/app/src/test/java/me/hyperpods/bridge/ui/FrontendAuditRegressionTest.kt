package me.hyperpods.bridge.ui

import me.hyperpods.bridge.xposed.FeatureUiInjector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 夜间前端终审（20261219-nightall1）7 个 P1 + 3 个体验修复的离线快速回归守卫。
 * 随默认 `:app:testDebugUnitTest` 门禁执行，不依赖 Robolectric 即可钉住所有核心合同。
 */
class FrontendAuditRegressionTest {

    private fun appDir(): File {
        val candidates = listOf(File("app"), File("."))
        return candidates.firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("无法定位 app 模块目录，当前工作目录: ${File(".").absolutePath}")
    }

    private fun readSource(relativePath: String): String {
        val file = File(appDir(), relativePath)
        assertTrue("缺少源文件: ${file.path}", file.isFile)
        return file.readText().replace("\r\n", "\n")
    }

    private fun stringEntries(relativePath: String): Map<String, String> {
        val file = File(appDir(), relativePath)
        assertTrue("缺少资源文件: ${file.path}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val element = nodes.item(i) as Element
            map[element.getAttribute("name")] = element.textContent
        }
        return map
    }

    @Test
    fun buildMarkUpdatedToOnboardClean2() {
        assertEquals("20261223-slimopt1", FeatureUiInjector.BUILD_MARK)
    }

    @Test
    fun f01EarPlaybackSetupActionMatchesDiagnosticsEntryInBothLocales() {
        val zh = stringEntries("src/main/res/values/strings_review.xml")
        val en = stringEntries("src/main/res/values-en/strings_review.xml")
        val zhAction = requireNotNull(zh["ear_playback_setup_action"])
        val enAction = requireNotNull(en["ear_playback_setup_action"])
        assertEquals("检测与修复", zhAction)
        assertEquals("Diagnostics and recovery", enAction)
        assertFalse("中文入口文案不能误导成权限检查", zhAction.contains("权限"))
        assertFalse("英文入口文案不能误导成权限检查", enAction.contains("permission", ignoreCase = true))
    }

    @Test
    fun f02DisabledEnhancementReasonDoesNotPromiseUnsupportedCompatibility() {
        val zh = stringEntries("src/main/res/values/strings_diagnostic_support.xml")
        val en = stringEntries("src/main/res/values-en/strings_diagnostic_support.xml")
        val zhReason = requireNotNull(zh["support_reason_enhancement_not_enabled"])
        val enReason = requireNotNull(en["support_reason_enhancement_not_enabled"])
        assertFalse("未启用时不能把系统增强写成无条件本机支持", zhReason.contains("本机支持"))
        assertTrue("中文需提示仍待确认兼容性", zhReason.contains("尚未启用") && zhReason.contains("兼容性"))
        assertFalse("英文未启用时不能宣称 Your phone supports", enReason.contains("Your phone supports", ignoreCase = true))
        assertTrue("英文需提示仍待确认兼容性", enReason.contains("not enabled", ignoreCase = true) && enReason.contains("compatibility", ignoreCase = true))
    }

    @Test
    fun f04f05f07IosRowShowsPendingImmediatelyDeduplicatesA11yAndExplainsUnsupportedError() {
        val source = readSource("src/main/java/me/hyperpods/bridge/ui/IosRow.kt")
        assertTrue(
            "F-04: commitBool 写入发送中状态后应立刻更新可见副标题",
            source.contains("switchSource = context.getString(R.string.setting_value_pending_short)\n        applySwitchSubtitle(switchSource)")
        )
        assertTrue(
            "F-05: contentDescription 不应与 stateDescription 重复朗读 switchSource",
            source.contains("val subtitle = subtitleView?.text?.takeUnless { switchSource != null && it.toString() == switchSource }")
        )
        assertTrue(
            "F-05: stateDescription 需在已读取时朗读开关与状态",
            source.contains("else \"\$checkedState，\$source\"")
        )
        assertTrue(
            "F-07: ERR_UNSUPPORTED 应提示服务未就绪/不支持而非裸错误码",
            source.contains("if (code == AirPodsResult.ERR_UNSUPPORTED) {") &&
                source.contains("toast(R.string.scoped_control_service_unsupported)")
        )
    }

    @Test
    fun f06RootProbeButtonIsSecondaryPillAndSyncsProbingAcrossOnboardingAndDiagnostics() {
        val onboarding = readSource("src/main/java/me/hyperpods/bridge/ui/OnboardingView.kt")
        val diagnostics = readSource("src/main/java/me/hyperpods/bridge/ui/DiagnosticsView.kt")
        val main = readSource("src/main/java/me/hyperpods/bridge/ui/MainActivity.kt")
        assertTrue("OnboardingView 应将 root 探测按钮渲染为次级按钮而非带箭头跳转行", onboarding.contains("tierProbeButton = tierAction(R.string.tier_probe_root_action)"))
        assertFalse("OnboardingView 不应再把 root 探测按钮做成 rowAction", onboarding.contains("tierProbeButton = rowAction(R.string.tier_probe_root_action)"))
        assertTrue("OnboardingView.renderTierCard 需支持 probing 忙碌态", onboarding.contains("fun renderTierCard(probing: Boolean? = null)"))
        assertTrue("DiagnosticsView 应展示评分环与精简能力行", diagnostics.contains("diag-score-ring") && diagnostics.contains("fun refreshCapabilityRows("))
        assertTrue("MainActivity 需维护 rootProbeInFlight 并同步状态", main.contains("private var rootProbeInFlight = false") && main.contains("onboardingView?.renderTierCard(probing = false)"))
    }

    @Test
    fun f08DiagnosticSupportStacksRowsOnNarrowOrLargeText() {
        val source = readSource("src/main/java/me/hyperpods/bridge/ui/DiagnosticSupportActivity.kt")
        assertTrue("需定义窄屏或大字号判定", source.contains("resources.configuration.screenWidthDp < 360 || resources.configuration.fontScale > 1.2f"))
        assertTrue("infoRow 需按窄屏/大字号切纵向布局", source.contains("val stacked = isNarrowOrLargeText()"))
        assertTrue("statusPill 需支持纵向堆叠间距", source.contains("private fun statusPill(availability: SupportAvailability, stacked: Boolean = false)"))
    }

    @Test
    fun f09NavBarAllowsVerticalGrowthAndExpandsBackTouchTarget() {
        val layout = readSource("src/main/res/layout/activity_main.xml")
        val scaffold = readSource("src/main/java/me/hyperpods/bridge/ui/IosSubpageScaffold.kt")
        val main = readSource("src/main/java/me/hyperpods/bridge/ui/MainActivity.kt")
        assertTrue("activity_main navBar 应允许随字号增高", layout.contains("android:layout_height=\"wrap_content\"") && layout.contains("android:minHeight=\"@dimen/hp_nav_height\""))
        assertTrue("IosSubpageScaffold navBar 应允许增高并扩展返回热区", scaffold.contains("minimumHeight = dimen(R.dimen.hp_nav_height)") && scaffold.contains("expandBackTouchTarget(navBar, backButton)"))
        assertTrue("MainActivity 应调用 expandBackTouchTarget 保证 48dp 返回热区", main.contains("IosSubpageScaffold.expandBackTouchTarget(bar, btnBack)"))
    }

    @Test
    fun f10QuickSettingsActivityUsesTranslucentNoTitleTheme() {
        val manifest = readSource("src/main/AndroidManifest.xml")
        val quickSettingsBlock = manifest.substringAfter("android:name=\".ui.QuickSettingsActivity\"").substringBefore("/>")
        assertTrue("QuickSettingsActivity 应使用无标题透明主题避免弹出空壳白框", quickSettingsBlock.contains("@android:style/Theme.Translucent.NoTitleBar"))
        assertFalse("QuickSettingsActivity 不应再使用 Light.Dialog 主题", quickSettingsBlock.contains("Theme.DeviceDefault.Light.Dialog"))
    }

    @Test
    fun f11HubNoiseRowAndCirculateInjectorSupportBilingualLabelsAndLightDarkContrast() {
        val zh = stringEntries("src/main/res/values/strings.xml")
        val en = stringEntries("src/main/res/values-en/strings.xml")
        assertEquals("通透", zh["hub_mode_transparency"])
        assertEquals("Transparency", en["hub_mode_transparency"])

        val hubRow = readSource("src/main/java/me/hyperpods/bridge/xposed/HubNoiseRow.kt")
        assertTrue("HubNoiseRow 应区分深浅色降噪标题颜色", hubRow.contains("NightMode.isNight(context)") && hubRow.contains("LIGHT_FALLBACK_SECTION_TEXT"))
        assertTrue("HubNoiseRow 应支持英文 More settings / Volume 锚点", hubRow.contains("More settings") && hubRow.contains("\"Volume\""))

        val circulate = readSource("src/main/java/me/hyperpods/bridge/xposed/CirculateInjector.kt")
        assertTrue("CirculateInjector 应经由 NoiseRowLabels.modeFor 识别中英文模式标签", circulate.contains("NoiseRowLabels.modeFor("))
        assertTrue("CirculateInjector 应使用双语 hub_mode_transparency", circulate.contains("\"hub_mode_transparency\""))
    }
}
