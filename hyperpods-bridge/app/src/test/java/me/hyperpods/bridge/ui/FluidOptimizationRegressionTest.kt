package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Structural guards for Batch 2 (20261223-fluidopt1) host & App smoothness optimizations. */
class FluidOptimizationRegressionTest {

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
    fun hostViewQueryCachesBothHitsAndMisses() {
        val src = read("src/main/java/me/hyperpods/bridge/xposed/HostViewQuery.kt")
        assertTrue(src.contains("fieldCache"))
        assertTrue(src.contains("byName[name] = MISSING"))
    }

    @Test
    fun settingsTouchHookUsesFastPreFilterBeforeAuthorized() {
        val src = read("src/main/java/me/hyperpods/bridge/xposed/SettingsInjector.kt")
        assertTrue(src.contains("adaptiveStrength.mayHandleTouch(ev) &&"))
    }

    @Test
    fun listWashChecksMOverlayBeforeCallingGetOverlayAndAvoidsSubtreeDfs() {
        val src = read("src/main/java/me/hyperpods/bridge/xposed/NativePreferenceNavigator.kt")
        assertTrue(src.contains("""declaredMember(view, "mOverlay")"""))
        assertTrue(src.contains("private fun isDescendantOrSelf("))
        assertFalse(src.contains("private fun containsView("))
    }

    @Test
    fun headGestureSettingsFiltersAppsInPlaceAndPreservesIconsOnRefresh() {
        val src = read("src/main/java/me/hyperpods/bridge/ui/HeadGestureSettingsView.kt")
        assertTrue(src.contains("row.setCheckedOnly("))
        assertTrue(src.contains("if (row.visibility != want) row.visibility = want"))
    }

    @Test
    fun iosCardAndMainActivityAvoidHotPathAllocationsAndLayoutListeners() {
        val card = read("src/main/java/me/hyperpods/bridge/ui/IosCard.kt")
        assertTrue(card.contains("hasVisibleLeafContent(this)"))
        val main = read("src/main/java/me/hyperpods/bridge/ui/MainActivity.kt")
        assertTrue(main.contains("removeOnGlobalLayoutListener"))
        assertTrue(main.contains("if (key == lastNavFitKey"))
        assertTrue(main.contains("var hairlineShown ="))
    }
}
