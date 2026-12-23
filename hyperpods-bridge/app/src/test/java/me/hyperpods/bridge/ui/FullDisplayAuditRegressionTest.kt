package me.hyperpods.bridge.ui

import me.hyperpods.bridge.xposed.FeatureUiInjector
import me.hyperpods.bridge.xposed.HUB_ADAPTIVE_SELECTED_COLOR
import me.hyperpods.bridge.xposed.HUB_ADAPTIVE_UNSELECTED_DARK
import me.hyperpods.bridge.xposed.HUB_ADAPTIVE_UNSELECTED_LIGHT
import me.hyperpods.bridge.xposed.hubAdaptiveUnselectedColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.pow

/**
 * 全界面显示总验收（20261220-fullcheck1）6 个 P1 + 8 个 P2 + P2-01 旧说明清理的离线单元测试守卫。
 * 随默认 `:app:testDebugUnitTest` 门禁执行，含 WCAG 2.1 对比度实算与结构合同验证。
 */
class FullDisplayAuditRegressionTest {

    private fun appDir(): File {
        val candidates = listOf(File("app"), File("."))
        return candidates.firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("无法定位 app 模块目录，当前工作目录: ${File(".").absolutePath}")
    }

    private fun bridgeRoot(): File {
        val app = appDir()
        return if (File(app, "../README.md").isFile) File(app, "..").canonicalFile else app.canonicalFile
    }

    private fun readSource(relativePath: String): String {
        val file = File(appDir(), relativePath)
        assertTrue("缺少源文件: ${file.path}", file.isFile)
        return file.readText().replace("\r\n", "\n")
    }

    private fun colorEntries(relativePath: String): Map<String, Int> {
        val file = File(appDir(), relativePath)
        assertTrue("缺少颜色资源文件: ${file.path}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("color")
        val rawMap = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val element = nodes.item(i) as Element
            rawMap[element.getAttribute("name")] = element.textContent.trim()
        }
        val map = LinkedHashMap<String, Int>()
        fun resolve(name: String, depth: Int = 0): Int? {
            if (depth > 8) return null
            val raw = rawMap[name] ?: return null
            return when {
                raw.startsWith("#") -> parseHexColor(raw)
                raw.startsWith("@color/") -> resolve(raw.removePrefix("@color/"), depth + 1)
                else -> null
            }
        }
        for (name in rawMap.keys) {
            resolve(name)?.let { map[name] = it }
        }
        return map
    }

    private fun stringEntries(relativePath: String): Map<String, String> {
        val file = File(appDir(), relativePath)
        assertTrue("缺少字符串资源文件: ${file.path}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val element = nodes.item(i) as Element
            map[element.getAttribute("name")] = element.textContent
        }
        return map
    }

    private fun parseHexColor(hex: String): Int {
        val raw = hex.removePrefix("#")
        val value = raw.toLong(16)
        return if (raw.length == 6) (0xFF000000L or value).toInt() else value.toInt()
    }

    private fun compositeOver(fg: Int, bg: Int): Int {
        val alpha = ((fg ushr 24) and 0xFF) / 255.0
        val fr = (fg ushr 16) and 0xFF
        val fgG = (fg ushr 8) and 0xFF
        val fb = fg and 0xFF
        val br = (bg ushr 16) and 0xFF
        val bgG = (bg ushr 8) and 0xFF
        val bb = bg and 0xFF
        val r = (fr * alpha + br * (1.0 - alpha)).toInt().coerceIn(0, 255)
        val g = (fgG * alpha + bgG * (1.0 - alpha)).toInt().coerceIn(0, 255)
        val b = (fb * alpha + bb * (1.0 - alpha)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun relativeLuminance(argb: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = channel((argb ushr 16) and 0xFF)
        val g = channel((argb ushr 8) and 0xFF)
        val b = channel(argb and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun contrastRatio(fg: Int, bg: Int): Double {
        val resolvedFg = compositeOver(fg, bg)
        val l1 = relativeLuminance(resolvedFg)
        val l2 = relativeLuminance(bg)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    @Test
    fun buildMarkUpdatedToOnboardClean2() {
        assertEquals("20261223-slimopt1", FeatureUiInjector.BUILD_MARK)
    }

    @Test
    fun p1_1_presentationNoRootHintExcludedFromCardSectionText() {
        val main = readSource("src/main/java/me/hyperpods/bridge/ui/MainActivity.kt")
        val fn = main.substringAfter("private fun applySectionVisibility(")
            .substringBefore("private fun refreshHeader()")
        assertTrue(
            "P1-1: applySectionVisibility 必须排除 presentationNoRootHint，防止卡片重算将其翻回 VISIBLE",
            fn.contains("child.id != R.id.presentationNoRootHint")
        )
    }

    @Test
    fun p1_2_onboardingChoiceButtonAndRecheckMeetWcagContrastInLightAndDark() {
        val onboarding = readSource("src/main/java/me/hyperpods/bridge/ui/OnboardingView.kt")
        val styleChoice = onboarding.substringAfter("private fun styleChoiceButton(")
            .substringBefore("internal fun showFeature(")
        assertTrue("P1-2: 选中按钮边框与文字必须使用 hp_text_tint",
            styleChoice.contains("R.color.hp_text_tint") && !styleChoice.contains("R.color.hp_enhancement_primary"))
        val secondaryBlock = onboarding.substringAfter("tag = \"onboarding-secondary\"")
            .substringBefore("private var step = -1")
        assertTrue("P1-2: 次要按钮应使用 hp_action_text",
            onboarding.contains("setTextColor(context.getColorStateList(if (primary) android.R.color.white else R.color.hp_action_text))"))
        assertTrue("P1-2: secondary tag retained", secondaryBlock.isNotEmpty())

        val light = colorEntries("src/main/res/values/colors.xml")
        val dark = colorEntries("src/main/res/values-night/colors.xml")
        val lightTint = requireNotNull(light["hp_text_tint"])
        val lightCard = requireNotNull(light["hp_card_bg"])
        val lightGrouped = requireNotNull(light["hp_grouped_bg"])
        val darkTint = requireNotNull(dark["hp_text_tint"])
        val darkCard = requireNotNull(dark["hp_card_bg"])
        val darkGrouped = requireNotNull(dark["hp_grouped_bg"])

        assertTrue("浅色选中文字在卡片上对比度需 >= 4.5:1", contrastRatio(lightTint, lightCard) >= 4.5)
        assertTrue("深色选中文字在卡片上对比度需 >= 4.5:1", contrastRatio(darkTint, darkCard) >= 4.5)
        assertTrue("浅色复查文字在分组底上对比度需 >= 4.5:1", contrastRatio(lightTint, lightGrouped) >= 4.5)
        assertTrue("深色复查文字在分组底上对比度需 >= 4.5:1", contrastRatio(darkTint, darkGrouped) >= 4.5)
    }

    @Test
    fun p1_3_hubAdaptiveIconAdaptsToLightAndDarkModes() {
        assertEquals(0xff3482ff.toInt(), HUB_ADAPTIVE_SELECTED_COLOR)
        assertEquals(0xffffffff.toInt(), HUB_ADAPTIVE_UNSELECTED_DARK)
        assertEquals(0x99000000.toInt(), HUB_ADAPTIVE_UNSELECTED_LIGHT)
        assertEquals(HUB_ADAPTIVE_UNSELECTED_DARK, hubAdaptiveUnselectedColor(night = true))
        assertEquals(HUB_ADAPTIVE_UNSELECTED_LIGHT, hubAdaptiveUnselectedColor(night = false))
        assertTrue(
            "浅色未选中自适应图标在白底上对比度需 >= 4.5:1",
            contrastRatio(HUB_ADAPTIVE_UNSELECTED_LIGHT, 0xFFFFFFFF.toInt()) >= 4.5
        )
        val injector = readSource("src/main/java/me/hyperpods/bridge/xposed/CirculateInjector.kt")
        assertTrue("融合中心应按宿主 NightMode.isNight(context) 传入深浅色",
            injector.contains("loadHubAdaptiveIcon(moduleContext, night = NightMode.isNight(context))"))
    }

    @Test
    fun p1_4_sliderBlockUpdatesTalkBackOnProgressAndUsesContentContext() {
        val factory = readSource("src/main/java/me/hyperpods/bridge/xposed/NativeDialogFactory.kt")
        val block = factory.substringAfter("fun buildSliderBlock(")
        val listener = block.substringAfter("override fun onProgressChanged(")
            .substringBefore("override fun onStartTrackingTouch(")
        assertTrue("P1-4: 拖动时必须同步更新 contentDescription",
            listener.contains("seek.contentDescription = UiCopy.percent(progress)"))
        assertTrue("P1-4: API>=30 拖动时必须同步更新 stateDescription",
            listener.contains("android.os.Build.VERSION.SDK_INT >= 30") &&
                listener.contains("seek.stateDescription = UiCopy.percent(progress)"))

        val audio = readSource("src/main/java/me/hyperpods/bridge/xposed/NativeAudioEditors.kt")
        val sliderDialog = audio.substringAfter("private fun showSliderDialog(")
            .substringBefore("fun showChimeVolumeDialog(")
        assertTrue("P1-4: showSliderDialog 应先建 builder 再传 builder.contentContext(ctx)",
            sliderDialog.contains("val builder = HpDialogBuilder.of(ctx)") &&
                sliderDialog.contains("buildSliderBlock(builder.contentContext(ctx), spec.initial)"))
    }

    @Test
    fun p1_5_eqGraphDrawsUnavailableMessageWithStaticLayout() {
        val eq = readSource("src/main/java/me/hyperpods/bridge/ui/IosEqGraph.kt")
        assertTrue("P1-5: unavailableMessage 必须改用 StaticLayout.Builder 居中换行",
            eq.contains("StaticLayout.Builder.obtain(") &&
                eq.contains("Layout.Alignment.ALIGN_CENTER"))
    }

    @Test
    fun p1_6_lidPopupAutoSizesPercentDeepensLightSecondaryAndLocalizesA11y() {
        val lid = readSource("src/main/java/me/hyperpods/bridge/ui/LidPopupWindow.kt")
        val colors = colorEntries("src/main/res/values/colors.xml")
        assertTrue("P1-6: 浅色 secondary 需使用语义色 R.color.hp_label2（#68686E）",
            lid.contains("R.color.hp_label2") && colors["hp_label2"] == 0xFF68686E.toInt())
        assertTrue("P1-6: 浅色 secondary 在白底对比度需 >= 4.5:1",
            contrastRatio(0xFF68686E.toInt(), 0xFFFFFFFF.toInt()) >= 4.5)
        assertTrue("P1-6: 电量 TextView 必须启用 uniform auto-size 10..15sp",
            lid.contains("TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 10, 15, 1, TypedValue.COMPLEX_UNIT_SP)"))
        assertTrue("P1-6: 读屏必须使用本地化资源而非硬编码中文逗号",
            lid.contains("R.string.lid_popup_battery_a11y") && !lid.contains("\"\$label，\""))

        val zh = stringEntries("src/main/res/values/strings.xml")
        val en = stringEntries("src/main/res/values-en/strings.xml")
        assertEquals("%1\$s，%2\$s", zh["lid_popup_battery_a11y"])
        assertEquals("%1\$s, %2\$s", en["lid_popup_battery_a11y"])
    }

    @Test
    fun p2_1_to_p2_8_and_readme_displayPolishContracts() {
        // P2-1: SystemEnhancementsView 分隔线不双缩进 + showHubSetup 安全边距与 detach dismiss
        val enh = readSource("src/main/java/me/hyperpods/bridge/ui/SystemEnhancementsView.kt")
        assertFalse("P2-1: setupRow 不应再重复叠加 horizontalPadding",
            enh.contains("startOffset = (horizontalPadding + iconSize + iconGap).toFloat()"))
        assertTrue("P2-1: setupRow 分隔线仅偏移 iconSize + iconGap",
            enh.contains("startOffset = (iconSize + iconGap).toFloat()"))
        assertTrue("P2-1: setupCompatibilityFooter 分隔线 startOffset 为 0f",
            enh.contains("IosDivider.draw(this, canvas, dividerPaint, startOffset = 0f)"))
        assertTrue("P2-1: showHubSetup 弹窗应有 16dp 安全边距并在 detach 时 dismiss",
            enh.contains("hub-setup-container") && enh.contains("hubSetupDialog?.dismiss()"))

        // P2-2: DiagnosticSupportActivity 脱敏报告按钮等高与按宽度防孤字切竖排
        val diag = readSource("src/main/java/me/hyperpods/bridge/ui/DiagnosticSupportActivity.kt")
        val report = diag.substringAfter("private fun renderReport(")
        assertTrue("P2-2: 横排三按钮高应为 MATCH_PARENT 且按文字宽度自动切竖排",
            report.contains("LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)") &&
                report.contains("btn.paint.measureText("))

        // P2-3: PreferenceTransferActivity 预览键值行大字号切竖排 + 主按钮色 hp_enhancement_primary
        val transfer = readSource("src/main/java/me/hyperpods/bridge/ui/PreferenceTransferActivity.kt")
        assertTrue("P2-3: 预览键值行应在窄屏或大字号切竖排",
            transfer.contains("resources.configuration.screenWidthDp < 360 || resources.configuration.fontScale > 1.2f") &&
                transfer.contains("orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL"))
        assertTrue("P2-3: 主按钮应使用 hp_enhancement_primary",
            transfer.contains("if (primary) R.color.hp_enhancement_primary else R.color.hp_segment_bg"))

        // P2-4: 单选/多选弹窗统一 expandSingleChoiceLines，且避免每帧分配 ArrayList
        val choiceEditors = readSource("src/main/java/me/hyperpods/bridge/xposed/NativeChoiceEditors.kt")
        val gestureEditors = readSource("src/main/java/me/hyperpods/bridge/xposed/NativeGestureEditors.kt")
        val dialogFactory = readSource("src/main/java/me/hyperpods/bridge/xposed/NativeDialogFactory.kt")
        assertEquals(2, Regex("""\.expandSingleChoiceLines\(\)""").findAll(choiceEditors).count())
        assertTrue("P2-4: NativeGestureEditors 四处选择弹窗均应调用 expandSingleChoiceLines()",
            Regex("""\.expandSingleChoiceLines\(\)""").findAll(gestureEditors).count() >= 4)
        val expandBody = dialogFactory.substringAfter("fun expandSingleChoiceLines()")
            .substringBefore("fun fitPlatformShortChoiceList()")
        assertFalse("P2-4: expandSingleChoiceLines 不应在回调中重复分配 ArrayList",
            expandBody.contains("ArrayList<TextView>"))

        // P2-5: NativeHeadGestureEditor 搜索框配色/高度 + 去掉 title 重复监听；HeadGestureSettingsView 用 hp_action_text
        val nativeHead = readSource("src/main/java/me/hyperpods/bridge/xposed/NativeHeadGestureEditor.kt")
        assertTrue("P2-5: 搜索框应显式设置文字色、提示色与 48dp 最小高度",
            nativeHead.contains("setTextColor(primary)") &&
                nativeHead.contains("setHintTextColor(secondary)") &&
                nativeHead.contains("minHeight = dp(context, 48)"))
        assertFalse("P2-5: 导航行 title 不应再挂冗余点击监听",
            nativeHead.contains("val title = text(str(key)).apply { setOnClickListener"))
        val appHead = readSource("src/main/java/me/hyperpods/bridge/ui/HeadGestureSettingsView.kt")
        assertTrue("P2-5: HeadGestureSettingsView 动作行应使用 hp_action_text",
            appHead.contains("context.getColorStateList(R.color.hp_action_text)"))

        // P2-6: NativeAudioEditors 均衡器开关行整行点击 + 48dp + 读屏名
        val audio = readSource("src/main/java/me/hyperpods/bridge/xposed/NativeAudioEditors.kt")
        assertTrue("P2-6: 均衡器开关需设 contentDescription 且整行 48dp 可点",
            audio.contains("minimumHeight = dp(dialogCtx, 48)") &&
                audio.contains("contentDescription = swLabel.text") &&
                audio.contains("swRow.setOnClickListener { sw.performClick() }"))

        // P2-7: IosRow 弹窗改用 androidx.appcompat.app.AlertDialog.Builder
        val iosRow = readSource("src/main/java/me/hyperpods/bridge/ui/IosRow.kt")
        assertFalse("P2-7: IosRow 不应再残留平台 android.app.AlertDialog.Builder",
            iosRow.contains("android.app.AlertDialog.Builder"))
        assertTrue("P2-7: IosRow 应使用 AppCompat AlertDialog.Builder",
            iosRow.contains("androidx.appcompat.app.AlertDialog.Builder(context)"))

        // P2-8: layout-w840dp 顶栏高度自适应 + HubTwoModeRow 走 ModuleStrings.resolve
        val wideLayout = readSource("src/main/res/layout-w840dp/activity_main.xml")
        assertTrue("P2-8: layout-w840dp 顶栏应为 wrap_content + minHeight",
            wideLayout.contains("android:layout_height=\"wrap_content\"") &&
                wideLayout.contains("android:minHeight=\"@dimen/hp_nav_height\""))
        val twoMode = readSource("src/main/java/me/hyperpods/bridge/xposed/HubTwoModeRow.kt")
        assertTrue("P2-8: HubTwoModeRow 应经由 ModuleStrings.resolve 解析双语标签",
            twoMode.contains("ModuleStrings.resolve(context, \"mode_off\")") &&
                twoMode.contains("ModuleStrings.resolve(context, \"mode_anc\")"))

        // P2-01: README / README_EN 移除过时手动点击「刷新附近电量」按钮表述，保留全部免费口径
        val readmeZh = File(bridgeRoot(), "README.md").readText()
        val readmeEn = File(bridgeRoot(), "README_EN.md").readText()
        assertFalse("P2-01: 中文 README 不应再保留过时的手动点击“刷新附近电量”表述",
            readmeZh.contains("刷新附近电量"))
        assertTrue("P2-01: 中文 README 应如实说明前台自动 BLE 观察与精确位置权限且全部免费",
            readmeZh.contains("自动执行有限 BLE 观察") &&
                readmeZh.contains("精确位置权限") &&
                readmeZh.contains("全部功能均免费开放"))
        assertFalse("P2-01: 英文 README 不应再保留过时的 tap the restored refresh action 表述",
            readmeEn.contains("tap the restored refresh action"))
        assertTrue("P2-01: 英文 README 应如实说明前台自动 BLE 观察与精确位置权限且全部免费",
            readmeEn.contains("automatically runs bounded BLE observation") &&
                readmeEn.contains("precise Location permission") &&
                readmeEn.contains("All features are free"))
    }
}
