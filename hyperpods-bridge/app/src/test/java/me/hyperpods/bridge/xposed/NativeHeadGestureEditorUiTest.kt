package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NativeHeadGestureEditorUiTest {
    private fun source(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val f = File(dir, "src/main/java/me/hyperpods/bridge/xposed/NativeHeadGestureEditor.kt")
            if (f.isFile) return f.readText()
            dir = dir.parentFile
        }
        error("Missing NativeHeadGestureEditor.kt")
    }

    @Test fun homeUsesGroupedCardsDividersAndDimsInactiveUses() {
        val text = source()
        listOf(
            "sectionHeader(\"head_uses\")",
            "sectionHeader(\"head_tools\")",
            "enableHint = caption(\"head_enable_off_hint\")",
            "usesCard?.alpha = if (!ready || !masterOn) 0.48f else 1f",
            "dividerInto(this)",
            "R.drawable.hp_ios_chevron",
            "roundedBox(cardColor, 16)"
        ).forEach { assertTrue("Missing UI polish token: $it", text.contains(it)) }
        assertFalse("Old redundant 24f chevron text must be removed", text.contains("textSize = 24f"))
        assertFalse("Enabling head gestures must not jump away to Page.SETUP", text.contains("open(Page.SETUP)"))
        assertFalse("Setup page must not duplicate head_connection_status header above row",
            text.contains("sectionHeader(\"head_connection_status\")"))
    }
}
