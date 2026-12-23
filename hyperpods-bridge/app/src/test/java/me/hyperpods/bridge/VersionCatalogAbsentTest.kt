package me.hyperpods.bridge

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * gradle/libs.versions.toml 从未被构建读取，里面的 AGP / Kotlin 版本还和真实工程不符。
 * 2026-10-21 用户确认删掉。这个测试防止它被当成预留的版本目录再放回来，
 * 或者 NOTICE 又把它写进「源码包实际包含」的清单。
 */
class VersionCatalogAbsentTest {

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "gradle").isDirectory) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到仓库根目录")
    }

    @Test
    fun theUnusedCatalogIsGone() {
        assertFalse(File(repoRoot(), "gradle/libs.versions.toml").exists())
    }

    @Test
    fun noticeDoesNotListTheCatalogAsShippedSource() {
        val notice = File(repoRoot(), "NOTICE.md").readText()
        val included = notice.substringAfter("它实际包含").substringBefore("不包含")
        assertFalse(
            "「它实际包含」这段不能再点名 libs.versions.toml",
            included.contains("libs.versions.toml")
        )
        assertTrue(
            "删除这件事要在 NOTICE 里留一句，避免别人按旧快照以为漏了文件",
            notice.contains("libs.versions.toml")
        )
    }
}
