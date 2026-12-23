package me.hyperpods.bridge.xposed

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261022-iconsteady1：稳态不许被记成"画不上"（真机日志实测的自相矛盾）。 */
class BatteryIconSteadyStateTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val icons: String
        get() = File(
            module(),
            "src/main/java/me/hyperpods/bridge/xposed/NativeBatteryIcons.kt"
        ).readText()

    /** 已经处于目标状态的槽位必须计入"画好了"，否则稳态会走到失败分支。 */
    @Test
    fun anAlreadyCorrectSlotCountsAsPainted() {
        assertTrue(icons.contains("val painted = applyResource(view, res)"))
        assertTrue(icons.contains("if (painted || applied[view]?.resource == res) count++"))
        assertTrue("注释要写清为什么（真机日志）", icons.contains("only 0/2 slots painted"))
    }
}