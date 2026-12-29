package me.hyperpods.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NavBarGlassViewTest {
    private fun readSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f.readText()
            dir = dir.parentFile
        }
        error("Missing source: $rel")
    }

    @Test
    fun fadesSmoothlyFromZeroToOneWithoutHardJump() {
        assertEquals(0f, NavBarGlassView.fadeProgress(0, 84f), 0.0001f)
        assertEquals(0f, NavBarGlassView.fadeProgress(-20, 84f), 0.0001f)
        val mid = NavBarGlassView.fadeProgress(42, 84f)
        assertTrue("Expected smooth eased mid value, got $mid", mid in 0.5f..0.95f)
        assertEquals(1f, NavBarGlassView.fadeProgress(84, 84f), 0.0001f)
        assertEquals(1f, NavBarGlassView.fadeProgress(300, 84f), 0.0001f)
    }

    @Test
    fun navBarStaysTransparentSoGlassBackdropShowsScrolledContent() {
        val main = readSource("src/main/java/me/hyperpods/bridge/ui/MainActivity.kt")
        assertTrue(main.contains("findViewById<View>(R.id.navBar).background = null"))
        assertTrue(main.contains("navGlassBackdrop.baseTintColor = background"))
        assertFalse(main.contains("findViewById<View>(R.id.navBar).setBackgroundColor("))
    }
}
