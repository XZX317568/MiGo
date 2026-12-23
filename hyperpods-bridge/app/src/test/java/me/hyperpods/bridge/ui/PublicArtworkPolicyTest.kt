package me.hyperpods.bridge.ui

import java.io.File
import me.hyperpods.bridge.BuildConfig
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class PublicArtworkPolicyTest {
    private fun module(): File {
        var directory: File? = File(System.getProperty("user.dir") ?: ".")
        while (directory != null) {
            if (File(directory, "src/main/AndroidManifest.xml").isFile) return directory
            directory = directory.parentFile
        }
        error("App module missing")
    }

    @Test fun publicBuildReadsFilteredInputsAndCarriesTheirPolicy() {
        assumeTrue(BuildConfig.PUBLIC_ARTWORK)
        val directory = module()
        val generated = File(directory, "build/generated/publicArtwork")
        assertEquals(File(directory.parentFile, "tools/public-artwork-policy.json").readText(),
            File(generated, "assets/public-artwork.json").readText())
        assertFalse(File(generated, "assets/widgetpatch").exists())
        assertTrue(File(generated, "res").isDirectory)
        assertFalse(File(generated, "res").walkTopDown().any {
            it.isFile && it.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp")
        })
        for (name in listOf("pair_pro2", "pair_pro2_left", "pair_pro2_right", "pair_pro2_case")) {
            assertTrue(File(generated, "res/drawable-nodpi/$name.xml").readText().contains("@android:drawable/"))
        }
    }
}
