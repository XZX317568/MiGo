package me.hyperpods.bridge.xposed

import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 注入侧的内存守卫（OI-K28）：注入代码常驻在 `com.android.settings` 进程里，
 * 任何**强引用**到 Activity / Fragment / PreferenceScreen 的静态字段都会把整棵视图树
 * 钉在进程上，页面退出后也不释放。这里钉住"只能是弱引用"这件事。
 */
class InjectionMemoryTest {

    @Test
    fun theInjectedActivityIsHeldWeakly() {
        val src = SourceTree.unit(SourceUnit.SETTINGS_INJECTOR)
        assertTrue(
            "pageActivity 必须存成 WeakReference",
            src.contains("java.lang.ref.WeakReference<android.app.Activity>")
        )
        assertTrue(
            "pageActivity 必须是只读 getter（写着 = 就会变回强引用）",
            src.contains("private val pageActivity: android.app.Activity?")
        )
    }

    @Test
    fun theInjectedFragmentAndPreferenceScreenAreHeldWeakly() {
        val fields = NativeFeaturePageSession::class.java.declaredFields.associateBy { it.name }
        for (name in listOf("activeFragmentRef", "activeScreenRef")) {
            org.junit.Assert.assertEquals(name, java.lang.ref.WeakReference::class.java, fields.getValue(name).type)
        }
        org.junit.Assert.assertFalse("页面对象只能经弱引用 getter 取得", fields.containsKey("activeFragment"))
        org.junit.Assert.assertFalse("页面树不能另存强引用", fields.containsKey("activeScreen"))
    }
}
