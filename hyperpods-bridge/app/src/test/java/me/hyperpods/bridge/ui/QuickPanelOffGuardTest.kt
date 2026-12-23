package me.hyperpods.bridge.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** review-01：旧快捷入口仅兼容跳转原生卡片，不再自行绘制或控制模式。 */
class QuickPanelOffGuardTest {

    private val src: String by lazy {
        File("src/main/java/me/hyperpods/bridge/ui/QuickSettingsActivity.kt").readText()
    }

    @Test fun oldShortcutOnlyOpensTheNativeCard() {
        assertTrue(src.contains("NativeHubLauncher.intent(this)"))
        assertTrue(src.contains("startActivity(target)"))
        assertTrue(src.contains("finish()"))
        assertFalse(src.contains("setContentView("))
        assertFalse(src.contains("setNoiseMode("))
        assertFalse(src.contains("getIntExtra("))
    }

    @Test fun panelNeverRestoresThePermissionItself() {
        assertFalse("面板不许自己改 allow_off", src.contains("setBoolFeature(\"allow_off\""))
        assertFalse(src.contains("OffModePermission.ensure"))
    }
}
