package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * 布局里的自定义 View **必须解析得到真实存在的类**。
 *
 * 为什么（2026-10-11，真机首测抓到）：全部 17 个布局把自定义 View 的包名写成 `com.hyperpods.bridge.ui.*`，
 * 而类实际在 `me.hyperpods.bridge.ui` —— App 一启动就崩：
 * `InflateException: page_home line #52 … ClassNotFoundException: com.hyperpods.bridge.ui.IosBatteryView`。
 * 134 处全是错的，**138 项单测一个都没拦住**（当时的测试只查资源/ID/功能名，不查布局标签能不能解析）。
 * 预览台是独立 HTML，也自然不会暴露。**这条测试就是补这个洞。**
 */
class LayoutCustomViewTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val kotlinSources: String by lazy {
        File(moduleDir(), "src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { it.readText() }
    }

    @Test
    fun everyCustomViewTagResolvesToARealClass() {
        val layouts = File(moduleDir(), "src/main/res/layout").listFiles { f -> f.extension == "xml" }!!
        assertTrue("布局一个都没找到，测试本身失效了", layouts.size >= 10)

        val missing = ArrayList<String>()
        var checked = 0
        for (f in layouts) {
            // 只认以 me.hyperpods.bridge.ui. 开头的自定义 View 标签
            Regex("<(me\\.hyperpods\\.bridge\\.ui\\.[A-Za-z0-9_]+)").findAll(f.readText()).forEach { m ->
                checked++
                val fqcn = m.groupValues[1]
                val simple = fqcn.substringAfterLast('.')
                val pkg = fqcn.substringBeforeLast('.')
                if (!Regex("package\\s+" + Regex.escape(pkg) + "\\b").containsMatchIn(kotlinSources) ||
                    !Regex("class\\s+" + Regex.escape(simple) + "\\b").containsMatchIn(kotlinSources)
                ) missing += f.name + " → " + fqcn
            }
        }
        assertTrue("一个自定义 View 标签都没解析到，测试本身失效了", checked >= 20)
        assertEquals("这些布局标签在代码里找不到对应的类（App 会在 inflate 时崩）", emptyList<String>(), missing)
    }

    @Test
    fun noLayoutUsesTheOldComPackage() {
        val bad = ArrayList<String>()
        File(moduleDir(), "src/main/res").walkTopDown().filter { it.isFile && it.extension == "xml" }.forEach { f ->
            if (f.readText().contains("com.hyperpods.bridge")) bad += f.name
        }
        assertEquals("资源里还留着 com.hyperpods.bridge（2026-10-11 那次崩机的根源）", emptyList<String>(), bad)
    }

    // ── 2026-10-11：官方化那一轮新增的属性与图标，同样都是"写错不报错"的东西 ─────────

    /**
     * 布局里引用的 `@drawable/…` 必须真的存在。
     *
     * 与 [everyStringAndDimenReferenceExists]（那条在 AppUiResourceTest 里查 @string/@dimen）同一个洞：
     * 写错一个 `@drawable/hp_ios_ic_a11yy` **不会**让单测红，只会让 App 启动时 inflate 崩
     * （`Resources$NotFoundException`）。本轮一次性加了 6 个新图标（5 个主页导航行图标 +
     * 音量行那条 hp_ios_ic_volume）与两张头图，所以补上这条。
     */
    @Test
    fun everyDrawableReferenceInLayoutsExists() {
        val res = File(moduleDir(), "src/main/res")
        // drawable / drawable-night / drawable-nodpi / drawable-xxhdpi … 都算数
        val have = res.walkTopDown()
            .filter { it.isFile && it.parentFile!!.name.startsWith("drawable") }
            .map { it.nameWithoutExtension }
            .toSet()
        assertTrue("一个 drawable 都没找到，测试本身失效了", have.size >= 10)

        val missing = ArrayList<String>()
        var checked = 0
        for (f in File(res, "layout").listFiles { x -> x.extension == "xml" }!!) {
            for (m in Regex("""@drawable/([A-Za-z0-9_]+)""").findAll(f.readText())) {
                checked++
                if (m.groupValues[1] !in have) missing += "${f.name}: @drawable/${m.groupValues[1]}"
            }
        }
        assertTrue("一个 drawable 引用都没扫到，测试本身失效了", checked >= 10)
        assertEquals(
            "布局引用了不存在的 drawable（真机会在 inflate 时崩，单测不查就没人发现）：",
            emptyList<String>(), missing
        )
    }

    /**
     * 本轮 IosRow 新加的声明式属性必须在 `attrs.xml` 里声明、且布局真的在用。
     *
     * `app:hpIcon` / `app:hpVisibleWhenMode` / `app:hpShowValue` 是"加了一行 XML 就多一个行为"
     * 的那套接口（见 attrs.xml 顶部说明）—— 属性名写错**不会**编译报错，
     * aapt 只会在打包时报"unknown attribute"或干脆忽略，于是那一行悄悄变回默认样子。
     * `hpKind` 的 volume 枚举同理（枚举值写错就是解析成 0=nav）。
     */
    @Test
    fun newRowAttributesAreDeclaredAndActuallyUsed() {
        val attrs = File(moduleDir(), "src/main/res/values/attrs.xml").readText()
        for (attr in listOf("hpIcon", "hpVisibleWhenMode", "hpShowValue")) {
            assertTrue("attrs.xml 里没有声明 IosRow 的 $attr —— 布局里写了也解析不到", attrs.contains("\"$attr\""))
        }
        for (kind in listOf("volume")) {
            assertTrue(
                "attrs.xml 的 hpKind 里没有枚举项 $kind（hpKind=\"$kind\" 会被解析成默认值）",
                Regex("<enum name=\"" + kind + "\"").containsMatchIn(attrs)
            )
        }

        val layouts = File(moduleDir(), "src/main/res/layout").listFiles { x -> x.extension == "xml" }!!
            .joinToString("\n") { it.readText() }
        // Mode-gated strength now lives in IosSegmented, not a separate IosRow.
        for (attr in listOf("app:hpIcon=", "app:hpShowValue=")) {
            assertTrue("没有一个布局在用 $attr —— 属性声明了却没人用，多半是写错了作用域", layouts.contains(attr))
        }
        for (kind in listOf("volume")) {
            assertTrue("没有一个布局在用 app:hpKind=\"$kind\"", layouts.contains("app:hpKind=\"$kind\""))
        }
    }

    /** User-selected source: iPhone ProxCard pairing images, not shop photos or drawn substitutes. */
    @Test
    fun homeHeroUsesTheOfficialProductRenders() {
        val home = File(moduleDir(), "src/main/res/layout/page_home.xml").readText()
        assertTrue(home.contains("@+id/heroProductImage"))
        assertTrue(home.contains("android:src=\"@drawable/pair_pro2_left\""))
        assertTrue(home.contains("@+id/heroRightImage"))
        assertTrue(home.contains("@+id/heroCaseImage"))
        assertFalse(home.contains("@drawable/hp_enhancement_bluetooth"))
        assertFalse(home.contains("@drawable/airpods_pro_"))
        val art = AppleDeviceArt.byNumber
        // Exactly the supported earbuds have artwork; retired IDs remain absent.
        val pending = setOf("A2096", "A3184", "A3454", "A3157", "A3476", "A3477", "A3058")
        val known = me.hyperpods.bridge.protocol.AirPodsModels.all.flatMap { it.modelNumbers }.toSet()
        assertEquals(known, art.keys)
        assertEquals(29, art.size)
        assertEquals((1..11).toSet(), AppleDeviceArt.byId.keys)
        for (number in pending) {
            assertNull(number, AppleDeviceArt.of(number))
            assertEquals(0, AppleDeviceArt.id(number))
        }
        assertTrue(art.values.all { it.product != 0 && !it.jpeg })
        assertTrue(art.values.filter { it.singleBattery }.all { it.case == null })
        assertTrue(art.values.filter { it.hasCaseBattery }.all { it.case != null })
        // Apple's ProxCard package uses the same front-view Pro 2 case for both connectors.
        assertEquals(art["A2931"]!!.case, art["A3049"]!!.case)
        assertNotEquals(art["A3053"]!!.case, art["A3056"]!!.case)
        assertNull(AppleDeviceArt.of("Unknown AirPods Pro 2"))
        assertEquals(art["A3049"], AppleDeviceArt.of(" a3049 "))
    }

    /**
     * 头图上两耳电量必须**左右并排、各自正对自己那只耳机**，不许退回"上下堆叠"。
     *
     * 为什么（2026-10-11，用户当场反馈）：两耳读数原来是一上一下堆在耳机图下面，用户的原话是
     * 「电池为什么是上下分布，耳机不应该左右分布来确保知道是左右吗」。官方 iPad 主页截图
     * （`docs/apple-ref/ipad-01-home-top.jpg`）本来就是：左耳图→左耳电量→Ⓛ 93%、
     * 右耳图→右耳电量→Ⓡ 100%，我们照它改。
     *
     * 同时钉住两件事：①两耳电量**都画**（旧版右耳那条带 `visibility="gone"`，相同就藏起来 ——
     * 那正是"看不出左右"的根源）；②头图的电量图形用官方实测的大尺寸（36×15），不是列表那枚 24×12。
     */
    @Test
    fun homeHeroBatteriesSitUnderTheirOwnBudSideBySide() {
        val home = File(moduleDir(), "src/main/res/layout/page_home.xml").readText()
        // 阶段 2C 起主页头图之后、rowName 之前还有授权横幅卡片（默认 gone，按授权状态显隐）；
        // hero 的截取终点改成横幅卡片，别把横幅的 visibility 扫进头图断言里。
        val hero = home.substringAfter("android:id=\"@+id/homeHeader\"").substringBefore("@+id/batteryObservationAge")
        assertTrue("头图区块没解析到（解析口径变了？长度 ${hero.length}）", hero.length > 800)

        val order = listOf(
            "heroProductImage", "batteryLeft", "tvBatteryLeft",
            "heroRightColumn", "batteryRight", "tvBatteryRight"
        )
        assertTrue("头图里缺元素：${order.filterNot { hero.contains(it) }}", order.all { hero.contains(it) })
        val idx = order.map { hero.indexOf(it) }
        assertEquals(
            "头图元素顺序应当是「产品图→左耳电量→左耳读数→右耳列→右耳电量→右耳读数」：$order → $idx",
            idx.sorted(), idx
        )
        val hidden = Regex("""android:id="@\+id/(\w+)"[^>]*android:visibility="gone"""")
            .findAll(hero).map { it.groupValues[1] }.toSet()
        val badges = setOf("heroLeftBadge", "heroRightBadge", "heroCaseBadge")
        val artImages = setOf("heroProductImage", "heroRightImage", "heroCaseImage")
        // Both source sets inflate the same neutral XML before ModelHeroBinding selects a branch.
        assertEquals("Keep every readout visible; defer only artwork and badges to binding",
            badges + artImages, hidden)
        assertTrue(
            "两耳与充电盒的电量图形/读数不得隐藏：$hidden",
            hidden.none { it in setOf("batteryLeft", "tvBatteryLeft", "batteryRight", "tvBatteryRight",
                "batteryCase", "tvBatteryCase") }
        )
        val leftBadge = hero.indexOf("@string/app_battery_left")
        val rightBadge = hero.indexOf("@string/app_battery_right")
        assertTrue("Ⓛ 徽章不在左耳那一组里（$leftBadge 不在 ${idx[1]}..${idx[2]}）", leftBadge in idx[1]..idx[2])
        assertTrue("Ⓡ 徽章不在右耳那一组里（$rightBadge 不在 ${idx[3]}..${idx[5]}）", rightBadge in idx[3]..idx[5])
        assertEquals(
            "头图三枚电量图形都该用 @dimen/hp_hero_battery_width/height（官方头图上画得更大）",
            3, Regex("app:hpBatteryWidth=").findAll(hero).count()
        )
    }
}
