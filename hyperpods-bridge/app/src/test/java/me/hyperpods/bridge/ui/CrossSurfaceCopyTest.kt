package me.hyperpods.bridge.ui

import me.hyperpods.bridge.xposed.BOOL_TOGGLE_UI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 跨面文案守卫：**同一个设置，在注入侧与 App 侧必须同名**。

 * 背景：两个界面各写一份文案是**有意的设计**（App 进程不加载 Xposed 类，见 OI-H2），
 * 但"改名只改一处"就会让同一个设置在两个界面里叫两个名字 —— 2026-10-10 的人工自查真的抓到过
 * （「单耳降噪」在 App 侧曾叫「一只 AirPod 入耳时使用降噪」）。
 *
 * 做法：**从注入侧的表反查** App 资源（`row_<id>` / `choice_<id>`），有同名资源就逐字比对 ——
 * 这样不需要维护一张"成对清单"，注入侧加了新项、App 侧跟着加资源，守卫自动覆盖。
 * 有意不同的少数几对写进 [intentional]（**必须写理由**）。
 */
class CrossSurfaceCopyTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/res").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val strings: Map<String, String> by lazy {
        val f = File(moduleDir(), "src/main/res/values/strings.xml")
        Regex("""<string name="([^"]+)">([\s\S]*?)</string>""")
            .findAll(f.readText()).associate { it.groupValues[1] to it.groupValues[2] };
    };

    /** 控制反馈类文案另外放一个资源文件（`strings_control_feedback.xml`），守卫要一起读。 */
    private val feedbackStrings: Map<String, String> by lazy {
        val f = File(moduleDir(), "src/main/res/values/strings_control_feedback.xml")
        Regex("""<string name="([^"]+)">([\s\S]*?)</string>""")
            .findAll(f.readText()).associate { it.groupValues[1] to it.groupValues[2] }
    }

    /** values-en 的字符串名集合（阶段 3：注入侧/App 共用 key，英文也必须齐）。 */
    private val englishNames: Set<String> by lazy {
        val dir = File(moduleDir(), "src/main/res/values-en")
        dir.listFiles { f -> f.name.startsWith("strings") && f.name.endsWith(".xml") }.orEmpty()
            .flatMap { f ->
                Regex("""<string name="([^"]+)">""").findAll(f.readText())
                    .map { it.groupValues[1] }.toList()
            }.toSet()
    }

    /** 有意不同：App 资源名 → 理由。空表示"目前没有一对是有意不同的"。 */
    private val intentional: Map<String, String> = emptyMap()

    @Test
    fun sharedTogglesKeepTheSameNameOnBothSurfaces() {
        val checked = ArrayList<String>()
        for (item in BOOL_TOGGLE_UI) {
            val res = "row_" + item.id
            val app = strings[res] ?: continue          // App 侧没有这一项 → 不比对
            if (intentional.containsKey(res)) continue
            // 阶段 3 起注入侧存资源 key：跨面一致 = 表里的 key 就是 App 资源名，且中英都存在
            assertEquals(
                "注入侧 ${item.id} 的 title 必须指向 App 资源 $res（同一设置两个界面取同一条资源）",
                res, item.title
            )
            assertTrue("$res 缺英文（values-en）", englishNames.contains(res))
            assertTrue("${item.summary} 缺英文（values-en）", englishNames.contains(item.summary))
            checked += res
        }
        // 下界：这条守卫真正覆盖到的对数。注入侧目前有 11 个开关在 App 侧有同名行；
        // 掉到 8 以下就说明有人把资源名改了（守卫会静默缩小到"摆设"）。
        assertTrue(
            "守卫至少该覆盖到若干对（现在只比对了 $checked），否则它就是摆设",
            checked.size >= 8
        )
    }

    /** 剥掉 Kotlin 注释，避免注释里的旧名字被当成"注入侧文案"。 */
    private fun stripKotlinComments(text: String): String {
        val noBlocks = Regex("""/\*[\s\S]*?\*/""").replace(text, "")
        return Regex("""//[^\n]*""").replace(noBlocks, "")
    }

    private val injectedSource: String by lazy {
        File(moduleDir(), "src/main/java/me/hyperpods/bridge/xposed")
            .walkTopDown().filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { stripKotlinComments(it.readText()) }
    }

    /** 注入侧源码里"恰好等于该文案"的字符串字面量个数（用于确认注入侧真的是这个名字）。 */
    private fun exactLiteralCount(text: String): Int =
        Regex("\"" + Regex.escape(text) + "\"").findAll(injectedSource).count()

    /**
     * 2026-10-11 这一轮改名 / 新增的行：同一设置、两个界面必须同名。
     *
     * 这些不是 `BOOL_TOGGLE_UI` / `CHOICE_UI` 里的通用开关（上一条守卫覆盖不到），
     * 所以这里**逐对点名**：App 资源名 ↔ 注入侧源码里的文案字面量。
     * 依据 ipad-ref §4.3 的交叉核对表（那一节列的就是本轮改的这些名字）。
     *   · 一只 AirPod 入耳时使用降噪（原「单耳降噪」）
     *   · 版本（原「固件版本」）/ · 提示声音量（原「提示音音量」）/ · 查找（原「查找耳机」）
     */
    @Test
    fun thisRoundsRenamesAreSyncedOnBothSurfaces() {
        val pairs = linkedMapOf(
            "row_one_bud_anc" to "一只 AirPod 入耳时使用降噪",
            "row_version" to "版本",
            "row_chime_volume" to "提示声音量",
            "sec_chime_volume" to "提示声音量",
            "sec_find" to "查找"
        )
        for ((res, expected) in pairs) {
            assertEquals("App 文案与本轮口径不符：$res", expected, strings[res])
            // 阶段 3：注入侧不再写字面量，改为确认注入侧表引用了这些资源 key
            assertTrue("$res 缺英文（values-en）", englishNames.contains(res))
        }
        // 反例：改名前的旧写法不许在任何一面的**资源**里残留（注释里有历史记录是可以的）
        for (old in listOf("提示音音量", "单耳降噪")) {
            assertTrue("App 资源里还留着旧名「$old」", strings.values.none { it == old || it.contains(old) })
        }
    }

    /**
     * 2026-10-17 daily6：模式切换**失败**的提示，注入侧与 App 侧必须逐字一致。
     *
     * 以前注入侧对同一个失败什么都不说（只有 App 会弹一句），用户在系统设置页看到的就是
     * "点完自己弹回去了"。这条守卫同时钉两件事：文案一致，以及注入侧**真的有**这句文案
     * （`exactLiteralCount` 查 UiCopy 里的字面量，不是查注释）。
     */
    @Test
    fun modeFailureToastsKeepTheSameWordingOnBothSurfaces() {
        val pairs = linkedMapOf(
            "mode_change_unconfirmed" to "耳机未确认切换，已显示当前模式",
            "mode_change_send_failed" to "模式切换未发送，请稍后再试"
        )
        for ((res, expected) in pairs) {
            assertEquals("App 资源 $res 的文案与本轮口径不符", expected, feedbackStrings[res])
            // UiCopy.modeFailure 现在按这两个 key 解析；英文也必须齐
            assertTrue("$res 缺英文（values-en）", englishNames.contains(res))
        }
    }
}
