package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-22：经典 Xposed 入口（`assets/xposed_init` + `xposed/XposedEntry.kt`）已删除，
 * 真机只跑 `java_init.list` → `HyperPodsModule` 这一条。这里钉住：
 * 旧入口文件不再回来、java_init.list 只指认一个模块类、主源码不再出现经典
 * `IXposedHookLoadPackage` 接口，且 scope.list 声明的每个宿主包名都在入口里有字面量分发
 * （漏一个 = 该宿主静默无注入）。
 */
class SingleXposedEntryTest {

    @Test
    fun theClassicEntryFilesAreGone() {
        assertFalse("assets/xposed_init must stay deleted",
            file("app/src/main/assets/xposed_init").exists())
        assertFalse("XposedEntry.kt must stay deleted",
            file("app/src/main/java/me/hyperpods/bridge/xposed/XposedEntry.kt").exists())
    }

    @Test
    fun javaInitListNamesExactlyOneModule() {
        val entries = file("app/src/main/resources/META-INF/xposed/java_init.list")
            .readLines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(listOf("me.hyperpods.bridge.xposed.HyperPodsModule"), entries)
    }

    @Test
    fun noMainSourceUsesTheClassicLoadPackageInterface() {
        val offenders = file("app/src/main/java").walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .filter { it.readText().contains("IXposedHookLoadPackage") }
            .map { it.name }
            .toList()
        assertEquals("classic IXposedHookLoadPackage must not come back: $offenders",
            emptyList<String>(), offenders)
    }

    @Test
    fun everyScopedPackageHasADispatchLiteralInTheModule() {
        val scope = file("app/src/main/resources/META-INF/xposed/scope.list")
            .readLines().map { it.trim() }.filter { it.isNotEmpty() }
        assertTrue("scope.list must not be empty", scope.isNotEmpty())
        val module = file("app/src/main/java/me/hyperpods/bridge/xposed/HyperPodsModule.kt").readText()
        for (pkg in scope) {
            assertTrue("scoped host $pkg has no dispatch literal in HyperPodsModule.kt",
                module.contains("\"$pkg\""))
        }
    }

    private fun file(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val nested = File(dir, relative)
            if (nested.parentFile?.isDirectory == true) return nested
            dir = dir.parentFile
        }
        return File(relative)
    }
}
