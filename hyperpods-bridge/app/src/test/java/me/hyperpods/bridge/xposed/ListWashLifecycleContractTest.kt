package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ListWashLifecycleContractTest {
    private fun source(): String {
        var directory: File? = File(System.getProperty("user.dir") ?: ".")
        val path = "src/main/java/me/hyperpods/bridge/xposed/NativePreferenceNavigator.kt"
        while (directory != null) {
            val candidate = File(directory, path)
            if (candidate.isFile) return candidate.readText()
            directory = directory.parentFile
        }
        error(path)
    }

    @Test fun firstHomeConfigurationStartsWashWatchWithoutNavigationRestore() {
        val configure = source().substringAfter("fun configure(").substringBefore("private fun adoptHostRow(")
        assertTrue(configure.contains("clearListOverlay()"))
    }

    @Test fun watchUsesFrameworkTypesInsteadOfModuleAndroidxClasses() {
        val watch = source().substringAfter("private fun watchListWash()")
            .substringBefore("private fun correctListWash()")
        assertTrue(watch.contains("as? ViewGroup"))
        assertTrue(watch.contains("ViewTreeObserver.OnPreDrawListener"))
        assertFalse(watch.contains("RecyclerView"))
        assertFalse(watch.contains("OnGlobalLayoutListener"))
        assertTrue(watch.contains("checkListWashSafely()"))
        assertTrue(watch.contains("override fun onViewDetachedFromWindow"))
        assertTrue(watch.contains("override fun onViewAttachedToWindow"))
        assertTrue(source().substringAfter("fun close()").contains("releaseWashWatch()"))
    }

    @Test fun healthyRowsAreNotClonedOnEveryDraw() {
        val restore = source().substringAfter("private fun restoreWashedCard(")
            .substringBefore("private fun paintWashed(")
        assertTrue(restore.indexOf("ListWashPolicy.restoredCard") < restore.indexOf("newDrawable()"))
    }
}
