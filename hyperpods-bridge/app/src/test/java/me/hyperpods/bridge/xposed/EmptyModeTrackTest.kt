package me.hyperpods.bridge.xposed

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261022-emptytrack1：断连后不许在原位留下空胶囊（真机 2026-10-22 观测）。 */
class EmptyModeTrackTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val src: String
        get() = File(
            module(),
            "src/main/java/me/hyperpods/bridge/xposed/NativeAdaptiveStrength.kt"
        ).readText()

    /** wrapper 的可见性必须跟内部控件走：宿主行已 GONE，wrapper 不能再占位。 */
    @Test
    fun theWrapperFollowsTheWidgetVisibility() {
        val refresh = src.substringAfter("fun refresh() {").substringBefore("fun routeTouch")
        assertTrue("宿主行要藏", refresh.contains("val row = nativeRow") &&
            refresh.contains("if (row != null && row.visibility != View.GONE) row.visibility = View.GONE"))
        assertTrue("判据取自控件自身可见性",
            refresh.contains("val wanted = if (view?.visibility == View.VISIBLE) View.VISIBLE else View.GONE"))
        assertTrue("wrapper 要跟着藏",
            refresh.contains("wrapper?.let { if (it.visibility != wanted) it.visibility = wanted }"))
    }
}