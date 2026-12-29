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
        assertTrue(main.contains("NavBarGlassView.fadeProgress"))
        assertFalse("navBar must stay transparent over navGlassBackdrop",
            main.contains("findViewById<View>(R.id.navBar).setBackgroundColor("))
    }

    @Test
    fun nativeNavigatorUsesLowCostSwapSnapshotsDiffedUpdatesAndFindCache() {
        val nav = read("src/main/java/me/hyperpods/bridge/xposed/NativePreferenceNavigator.kt")
        assertTrue(nav.contains("Bitmap.Config.RGB_565"))
        assertTrue(nav.contains("sliding.width * 0.5f"))
        assertTrue(nav.contains("findCache[name]"))
        assertTrue(nav.contains("if (isHome || restoreWideLayout != null)"))
        assertTrue(nav.contains("NativePreferenceAccess.setIfChanged(pref, \"Checked\""))
        assertTrue(nav.contains("if (!nightNow() || cardGroupDiagCount >= 2)"))
        val draw = nav.substringAfter("private fun correctListWash()").substringBefore("private fun nightNow()")
        assertTrue(draw.contains("washNotes.clear()") && draw.contains("washProtected.clear()"))
        val clear = nav.substringAfter("private fun clearListOverlay()").substringBefore("private fun dumpContentViews()")
        assertTrue(clear.indexOf("watchListWash()") in 0 until clear.indexOf("if (!Log.isLoggable"))
        assertTrue(clear.indexOf("if (!Log.isLoggable") < clear.indexOf("postDelayed"))
        assertTrue(nav.contains("if (!nightNow()) {") && nav.contains("releaseWashDrawWatch()"))
        assertTrue(nav.contains("clearTransientPressedState("))
        assertTrue(nav.contains("optimizeStaticHeaderCards()"))
        assertTrue(nav.contains("headerCardRestores.asReversed()"))
        val header = nav.substringAfter("private fun optimizeStaticHeaderCards()").substringBefore("private fun isClassOrSuper")
        assertTrue(header.contains("closed || headerCardsChecked"))
        assertTrue(header.contains("view.hasTransientState()"))
        assertFalse(header.contains("setMaxCardElevation"))
        assertFalse(header.contains("android.widget.ImageView"))
        val strength = read("src/main/java/me/hyperpods/bridge/xposed/NativeAdaptiveStrength.kt")
        val mayHandle = strength.substringAfter("internal fun mayHandleTouch(").substringBefore("override fun active()")
        assertTrue("mayHandleTouch must hit-test ACTION_DOWN before calling authorized()",
            mayHandle.contains("getLocationOnScreen(location)"))
        assertTrue("NativeAdaptiveStrength.refresh must skip unchanged state snapshots",
            strength.contains("RenderSignature") && strength.contains("signature != lastRenderSignature"))
        assertTrue("A partial drag refresh must not suppress the next full render",
            strength.contains("if (view.isDraggingStrength) null else signature"))
        val drawables = read("src/main/java/me/hyperpods/bridge/xposed/NativeModeDrawables.kt")
        assertTrue("NativeModeDrawables must cache resolved drawables",
            drawables.contains("cache[key]"))
        val segmented = read("src/main/java/me/hyperpods/bridge/ui/IosSegmented.kt")
        assertTrue("IosSegmented must avoid redundant setImageDrawable and setTextColor",
            segmented.contains("s.lastIconSelected != selected") && segmented.contains("s.label.currentTextColor != nextColor"))
        val cellRow = read("src/main/java/me/hyperpods/bridge/ui/AnimatedCellRow.kt")
        assertTrue("AnimatedCellRow.setCellWidths must skip no-op requestLayout",
            cellRow.contains("prev.contentEquals(widths)"))
    }

    @Test fun settingsCreatesOnlyTheFinalModeCellsAndSkipsMountedFallbacks() {
        val base = "src/main/java/me/hyperpods/bridge/"
        val row = read(base + "ui/IosSegmented.kt")
        val host = read(base + "xposed/NativeAdaptiveStrength.kt")
        val injector = read(base + "xposed/SettingsInjector.kt")
        assertTrue(row.contains("if (!forSettings) rebuildSegments("))
        assertTrue(row.contains("if (segments.isNotEmpty()) rebuildSegments("))
        assertTrue(row.contains("if (hostAppearance == null) setImageResource(iconRes)"))
        assertTrue(host.contains("IosSegmented.forSettings(ctx)"))
        assertTrue(host.indexOf("view.useHostAppearance(") < host.indexOf("view.useExternalSource("))
        assertTrue(host.contains("nativeRow === row && row.parent === frame"))
        assertTrue(host.contains("widget?.parent === frame && frame.isAttachedToWindow"))
        val fallback = injector.substringAfter("private fun injectAdaptiveFromRoot(")
        val skip = fallback.indexOf("if (adaptiveStrength.mountedIn(root)) return")
        assertTrue(skip >= 0 && skip < fallback.indexOf("findModeRowByText(root)"))
        assertTrue(injector.contains("adaptiveStrength.mountedFor(parent) && lastUiAncCode == ui"))
    }
}
