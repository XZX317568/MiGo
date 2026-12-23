package me.hyperpods.bridge.ui

internal class PageScrollState(initialY: Int = 0) {
    class Restore internal constructor(val y: Int)

    var y = initialY.coerceAtLeast(0)
        private set
    private var pending: Restore? = null

    fun capture(actualY: Int) {
        if (pending == null) y = actualY.coerceAtLeast(0)
    }

    fun beginRestore(): Restore = Restore(y).also { pending = it }

    fun isCurrent(restore: Restore): Boolean = pending === restore

    /**
     * 放弃这次恢复（视图已不在容器里 / 页面被换掉 / activity 已销毁）。
     *
     * 原来这种情形只是 `return@doOnPreDraw` 什么都不做：`pending` 永久非空，而 [capture] 在
     * `pending != null` 时**直接忽略**，于是该页的滚动位置从此被冻结在旧值（没有任何日志）。
     */
    fun abandon(restore: Restore): Boolean {
        if (!isCurrent(restore)) return false
        pending = null
        return true
    }

    fun complete(restore: Restore, actualY: Int): Boolean {
        if (!isCurrent(restore)) return false
        pending = null
        y = actualY.coerceAtLeast(0)
        return true
    }
}
