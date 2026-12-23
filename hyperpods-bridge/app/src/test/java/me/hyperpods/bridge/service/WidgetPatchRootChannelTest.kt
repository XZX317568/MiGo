package me.hyperpods.bridge.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 一键补丁的**root 通道契约**（2026-10-22 真机踩出来的四条，全部只能用源码结构钉住）。
 *
 * 为什么用源码扫描：`OfficialWidgetPatcher` 只跟 `su` 与桌面私有目录打交道，
 * 没有 androidTest / 无 Robolectric，JVM 侧跑不起来 —— 与 `BatteryDisplayHonestyTest` 同一手法。
 */
class WidgetPatchRootChannelTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun patcher(): String =
        File(module(), "src/main/java/me/hyperpods/bridge/service/OfficialWidgetPatcher.kt").readText()

    /** App 进程在自己的 mount namespace 里看不到 `/data/user_de/0/com.miui.home` → 必须 `su -M`。 */
    @Test
    fun rootShellMustEnterTheGlobalMountNamespace() {
        val src = patcher()
        assertTrue("没带 --mount-master 的 su 在 App 进程里连目录都看不见", src.contains("listOf(\"su\", \"-M\", \"-c\")"))
        assertTrue("没有 -M 的 su 要能退回", src.contains("listOf(\"su\", \"-c\")"))
        assertFalse("不许出现裸的 su -c（会踩 mount namespace）", src.contains("ProcessBuilder(\"su\", \"-c\""))
    }

    /** 命令串里出现引号 / 通配会被当成字面量：真机报过 `find: '/data/…': No such file`。 */
    @Test
    fun suCommandsCarryNoShellQuoting() {
        // 只看代码、不看注释 —— 注释里正刻意写着那段踩坑历史。
        val code = patcher().lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")
        for (bad in listOf("\"cat '", "\"ls '", "\"cp '", "\"find '")) {
            assertFalse("命令串里不许带 shell 引号：$bad", code.contains(bad))
        }
    }

    /** 备份文件也叫 `widget_*`，一起打补丁就把官方原包回滚点毁了。 */
    @Test
    fun backupsAndThumbnailsAreNotPatchedAsWidgets() {
        val root = me.hyperpods.bridge.protocol.WidgetPatchSpec.FIND_ROOT
        val files = OfficialWidgetPatcher.candidatePaths("$root/widget_current\n$root/widget_current.bak_hyperpods\n$root/widget_current.preview")
        org.junit.Assert.assertEquals(listOf("$root/widget_current"), files)
    }

    /** 按钮和广播可能并发：临时文件同名，两路交叉会把半个 zip 写进桌面。 */
    @Test
    fun concurrentRunsAreSerialised() {
        val src = patcher()
        assertTrue("run() 必须串行化", src.contains("@Synchronized"))
    }

}
