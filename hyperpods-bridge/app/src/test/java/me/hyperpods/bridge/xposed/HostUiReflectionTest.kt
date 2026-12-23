package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class HostUiReflectionTest {
    open class Context
    class Activity : Context()
    class Category(val context: Context, val style: Int)
    class Single(val context: Context)
    class Unrelated(val value: String)
    open class FieldOnly {
        private var mUpdatesContinuously = true
        fun continuous() = mUpdatesContinuously
    }
    class HostFork : FieldOnly()
    class Setter {
        var current = true
        fun setUpdatesContinuously(value: Boolean) { current = value }
    }
    @Test fun contextSubclassUsesMultiArgumentHostConstructor() {
        val context = Activity()
        val category = HostUiReflection.newWithContext(Category::class.java, context) as Category
        assertSame(context, category.context)
        assertEquals(0, category.style)
        assertSame(context, (HostUiReflection.newWithContext(Single::class.java, context) as Single).context)
    }

    open class SingleExpand {
        var state = 0
        protected fun setExpandState(value: Int) { state = value }
    }
    class InheritedExpand : SingleExpand()
    class DoubleExpand {
        var arguments: List<Any> = emptyList()
        fun setExpandState(value: Int, animate: Boolean) { arguments = listOf(value, animate) }
    }
    class TripleExpand {
        var arguments: List<Any> = emptyList()
        fun setExpandState(value: Int, animate: Boolean, force: Boolean) {
            arguments = listOf(value, animate, force)
        }
    }

    @Test fun inheritedNonPublicSingleExpandMethodIsSupported() {
        val bar = InheritedExpand()
        HostUiReflection.setExpandState(bar, 1)
        assertEquals(1, bar.state)
        HostUiReflection.setExpandState(bar, 0)
        assertEquals(0, bar.state)
    }

    @Test fun expandedTitleDisablesAnimationForAvailableOverload() {
        val two = DoubleExpand()
        HostUiReflection.setExpandState(two, 1)
        assertEquals(listOf(1, false), two.arguments)
        val three = TripleExpand()
        HostUiReflection.setExpandState(three, 0)
        assertEquals(listOf(0, false, false), three.arguments)
    }

    @Test(expected = NoSuchMethodException::class) fun absentExpandApiFailsExplicitly() {
        HostUiReflection.setExpandState(Any(), 1)
    }

    /**
     * 2026-10-21：异常类型从 `NoSuchMethodError`（Error，`catch (Exception)` 拦不住）改成
     * `NoSuchMethodException`（checked），与本文件另外两处抛的口径一致。
     */
    @Test(expected = NoSuchMethodException::class) fun incompatibleConstructorFailsExplicitly() {
        HostUiReflection.newWithContext(Unrelated::class.java, Activity())
    }

    @Test fun setterAndInheritedPrivateFieldBothConfigureReleaseOnly() {
        val setter = Setter()
        HostUiReflection.setBoolean(setter, "setUpdatesContinuously", "mUpdatesContinuously", false)
        assertFalse(setter.current)
        val fork = HostFork()
        HostUiReflection.setBoolean(fork, "setUpdatesContinuously", "mUpdatesContinuously", false)
        assertFalse(fork.continuous())
    }

    @Test(expected = NoSuchFieldException::class) fun missingHostApiIsReported() {
        HostUiReflection.setBoolean(Any(), "setUpdatesContinuously", "mUpdatesContinuously", false)
    }
}
