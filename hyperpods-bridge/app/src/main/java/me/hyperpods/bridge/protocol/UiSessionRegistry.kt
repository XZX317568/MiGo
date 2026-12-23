package me.hyperpods.bridge.protocol

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 「本模块自己的界面现在开着吗」—— 极小的进程内登记表。
 *
 * 为什么需要它：控制通道能不能自动重开，除了"系统链路在不在"，还要区分"用户正在看"
 * 和"用户在干别的"。前者应该立刻把控制通道拉回来（用户就在等电量/模式），后者应该
 * 安静待命、别去惊动耳机。
 *
 * 约定：**进页面 +1，离页面 -1**，成对调用（onResume/onPause、页面可见/不可见）。
 * 计数下限夹在 0，任何一边漏调用都不会把状态永久卡成"在用"。
 * 不持有任何 Context/View —— 注入侧进程与 App 进程各自独立计数，语义都是"我这个进程里
 * 有界面在前台"，这正是需要的粒度。
 */
internal object UiSessionRegistry {
    private val visible = AtomicInteger(0)
    private val observers = CopyOnWriteArraySet<() -> Unit>()

    fun onSurfaceVisible() {
        if (visible.incrementAndGet() == 1) notifyVisibilityChanged()
    }

    fun onSurfaceHidden() {
        if (visible.getAndUpdate { if (it > 0) it - 1 else 0 } == 1) notifyVisibilityChanged()
    }

    fun isAnySurfaceVisible(): Boolean = visible.get() > 0

    /** The observer reads current visibility, rather than receiving a delayed, stale edge. */
    fun observeVisibility(observer: () -> Unit): AutoCloseable {
        observers.add(observer)
        observer()
        return AutoCloseable { observers.remove(observer) }
    }

    private fun notifyVisibilityChanged() {
        observers.forEach { it() }
    }

    /** 只给单测用：把状态清回初始。 */
    fun resetForTest() {
        visible.set(0)
        observers.clear()
    }
}
