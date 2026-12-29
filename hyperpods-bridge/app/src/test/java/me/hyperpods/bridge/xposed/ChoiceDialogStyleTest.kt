package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 单选选择器的**形态守卫**（2026-10-19 用户口径）。
 *
 * 用户看到设置页里"一页三个开关、还只能开一个"（图一）后说：「一点也不美观，我看见有很多像图一这种的」。
 * 那批页面原本是 `NativePreferenceNavigator.showOptions()` 用 `CheckBoxPreference` 堆出来的——
 * **互斥选项画成开关**，既误导也不好点。现在统一改成 MIUIX 原生单选弹窗（蓝字 + 右侧勾 + 底部取消），
 * 就是系统「按压·单击」那种长相。这个测试钉住"别再回去用开关页"。
 */
class ChoiceDialogStyleTest {

    private fun injectorSource(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/java/me/hyperpods/bridge/xposed/NativeChoiceEditors.kt")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("NativeChoiceEditors.kt not found")
    }

    @Test
    fun `single choice uses the native radio dialog`() {
        val text = injectorSource()
        assertTrue(
            "单选必须走原生单选弹窗",
            text.contains("setSingleChoiceItems(labels.toTypedArray(), current)")
        )
        assertTrue(
            "要带取消按钮（阶段 3：经资源 inject_cancel）",
            text.contains(".setNegativeButton(ModuleStrings.resolve(ctx, \"inject_cancel\"), null)")
        )
    }

    /**
     * 打开单选弹窗时那个勾是**对当前值的断言**。读失败（Binder 抛异常）或服务还没读到真值（返回 -1）时，
     * 原先把第一项画成已选 —— 用户看到的是"我现在就是自动"，其实谁也不知道。改成一项都不勾。
     */
    @Test
    fun `an unknown current value never fabricates a checked item`() {
        val text = injectorSource()
        assertTrue(
            "历史/本机值也必须先做范围校验，未知时传 -1",
            text.contains("setting?.intValue()?.takeIf { it in 0 until size } ?: -1")
        )
        assertEquals("两条单选路径都走同一个显示值入口", 2, Regex("val current = choiceIndex\\(setting, ").findAll(text).count())
        assertTrue("显示值来自同地址 setting，不再只读 confirmedInt",
            text.contains("host.settingValues()?.setting(id)"))
        assertFalse("历史/本机值不能继续被 confirmedInt 挡掉", text.contains("confirmedInt(settingId)"))
        assertFalse(
            "读失败不许把越界/未知值夹成第 0 项",
            text.contains(".coerceIn(0, labels.size - 1)")
        )
    }

    @Test
    fun `history and phone-side values are labelled while confirmed stays plain`() {
        val text = injectorSource()
        assertTrue("来源标注沿用共享设置状态字符串",
            text.contains("setting.statusKey") && text.contains("ModuleStrings.resolve(ctx, source)"))
        assertTrue("未知值不伪造来源", text.contains("setting.phase == SharedSettingUi.Phase.UNKNOWN"))
        assertTrue("volume_swipe 只接受本会话已确认开启的父开关",
            text.contains("confirmedBoolean(\"volume_swipe\") != true"))
        assertFalse("未读选择器不得用默认索引预选", text.contains("defaultIndex"))
    }

    @Test
    fun `no injected switch page is used for choice or press-and-hold`() {
        val text = injectorSource()
        assertFalse(
            "不得再用开关堆出来的选项页（mic / 按住时长 等）",
            text.contains("navigator.showOptions(key")
        )
        assertFalse(
            "按住左右也不得再用开关页",
            text.contains("navigator.showOptions(\"hold_")
        )
    }
}
