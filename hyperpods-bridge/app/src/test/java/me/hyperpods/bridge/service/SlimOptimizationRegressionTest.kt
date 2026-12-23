package me.hyperpods.bridge.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Structural guards for Batch 3 (20261223-slimopt1) dependency, locale, and native memory trimming. */
class SlimOptimizationRegressionTest {

    private fun read(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(dir, rel)
            if (candidate.isFile) return candidate.readText()
            val nested = File(dir, "app/$rel")
            if (nested.isFile) return nested.readText()
            dir = dir.parentFile
        }
        error("Could not find $rel from ${System.getProperty("user.dir")}")
    }

    @Test
    fun gradleDropsUnusedCoroutinesKeepsR8OffAndFiltersLocales() {
        val gradle = read("build.gradle.kts")
        assertFalse("Unused kotlinx-coroutines-android dependency must stay removed",
            gradle.contains("kotlinx-coroutines-android"))
        val renderBlock = gradle.substringAfter("""if (project.hasProperty("hpUiRender")) {""")
        assertTrue("androidx.preference must be scoped only to -PhpUiRender tests",
            renderBlock.contains("""implementation("androidx.preference:preference-ktx""") &&
                !gradle.substringBefore("""if (project.hasProperty("hpUiRender")) {""")
                    .contains("androidx.preference:preference-ktx"))
        assertTrue("Locale filter trims unused framework locales",
            gradle.contains("resourceConfigurations += listOf("))
        assertTrue("R8 must remain disabled per redline",
            gradle.contains("isMinifyEnabled = false"))
    }

    @Test
    fun bluetoothNativeHookUsesBatchSymbolScanAndCachedProcessCheck() {
        val cpp = read("src/main/cpp/l2c_fcr_hook.cpp")
        assertTrue(cpp.contains("static void findSymbols("))
        assertTrue(cpp.contains("static std::atomic<int> cached(-1);"))
        assertTrue(cpp.contains("std::vector<uint8_t>().swap(file);"))
        assertFalse("Compressed debugdata must not be duplicated into a second vector",
            cpp.contains("std::vector<uint8_t> compressed("))
    }
}
