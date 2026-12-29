package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class NativeHoldSidePageTest {
    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(dir, rel)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        error("Missing source: $rel")
    }

    @Test fun holdSidePageMatchesAppModeOrderIconsAndCopy() {
        val page = source("src/main/java/me/hyperpods/bridge/xposed/NativeHoldSidePage.kt")
        val specs = listOf(
            "ModeSpec(BIT_OFF, \"mode_off_ios\", \"mode_off_ios_sub\", R.drawable.ic_mode_off)",
            "ModeSpec(BIT_TRANS, \"mode_transparency_ios\", \"mode_transparency_ios_sub\", R.drawable.hp_ios_mode_transparency)",
            "ModeSpec(BIT_ADAPTIVE, \"mode_adaptive_ios\", \"mode_adaptive_ios_sub\", R.drawable.hp_ios_mode_adaptive)",
            "ModeSpec(BIT_ANC, \"mode_anc_ios\", \"mode_anc_ios_sub\", R.drawable.hp_ios_mode_anc)"
        )
        var last = -1
        for (spec in specs) {
            val index = page.indexOf(spec)
            assertTrue("Missing or out-of-order mode spec: $spec", index > last)
            last = index
        }
        assertTrue(page.contains("moduleContext(ctx)"))
        assertTrue(page.contains("drawable.setTint(if (night) ICON_BLUE_NIGHT else ICON_BLUE_DAY)"))
    }

    @Test fun holdSidePagePreservesScopedGestureAndMaskSafetyGuards() {
        val page = source("src/main/java/me/hyperpods/bridge/xposed/NativeHoldSidePage.kt")
        listOf(
            "HoldActionValue.from(opening, !left)",
            "ScopedGestureEdit.Side(",
            "ScopedGestureEdit.Actions(",
            "ScopedGestureEdit.Modes(",
            "SharedListeningMaskSnapshot.from(",
            "SharedListeningMaskEditCodec.encode(",
            "HoldCycleOffPolicy.allowed(",
            "LongPressMaskPolicy.gate(",
            "LongPressMaskPolicy.isUsable(",
            "draftScope != gate.session",
            "latestOpening != opening",
            "footer_hold_pick_one_more",
            "inject_hold_need_two",
            "hold_single_default_peer_hint",
            "host.nativeEditGuard(ctx, c)()"
        ).forEach { assertTrue("Missing safety guard: $it", page.contains(it)) }
        assertFalse("Must never fabricate an unread mask", page.contains("0x0E"))
    }

    @Test fun sessionAndNavigatorRouteHoldEntriesToNativeChoicePageWithDialogFallback() {
        val session = source("src/main/java/me/hyperpods/bridge/xposed/NativeFeaturePageSession.kt")
        assertTrue(session.contains("internal val holdSidePage = NativeHoldSidePage(this)"))
        assertTrue(session.contains("KEY_CONTROLS_GESTURES -> openHoldPage(ctx, screen, NativeHoldSidePage.Mode.LEFT)"))
        assertTrue(session.contains("KEY_HOLD_RIGHT -> openHoldPage(ctx, screen, NativeHoldSidePage.Mode.RIGHT)"))
        assertFalse(session.contains("KEY_HOLD_MODES ->"))
        assertTrue(session.contains("navigator.registerPage(\"hold_true\")"))
        assertTrue(session.contains("navigator.registerPage(\"hold_false\")"))
        assertFalse(session.contains("navigator.registerPage(\"hold_modes\")"))
        assertTrue(session.contains("gestureEditors.showPressHoldSide(ctx, screen, mode == NativeHoldSidePage.Mode.LEFT)"))

        val prefs = source("src/main/java/me/hyperpods/bridge/xposed/NativeFeaturePreferences.kt")
        assertTrue(prefs.contains("listOf(KEY_TAKEOVER, KEY_HOLD_MODES)"))

        val navigator = source("src/main/java/me/hyperpods/bridge/xposed/NativePreferenceNavigator.kt")
        val method = navigator.substringAfter("fun showChoicePage(").substringBefore("fun refreshCurrent()")
        assertTrue(method.contains("miuix.preference.CheckBoxPreference"))
        assertTrue(method.contains("miuix.preference.CommentPreference"))
        assertTrue(method.contains("setIcon"))
        assertTrue(method.contains("setIfChanged(pref, \"Summary\""))
        assertTrue(method.contains("refreshCurrent()"))
        assertTrue("Change listener must return false so ticks reflect confirmed state", method.contains("false"))
    }
}
