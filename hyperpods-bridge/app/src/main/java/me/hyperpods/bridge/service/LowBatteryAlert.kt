package me.hyperpods.bridge.service

import me.hyperpods.bridge.R

/**
 * 低电量提醒的判定 —— 纯函数，便于单测。
 *
 * 目标很窄：一只耳机掉到 20% 以下时提示**一次**，之后不再随着 19%、18% 反复骚扰；
 * 充上电、或者电量回到 25% 以上才把这条提醒收掉。断连就清空（新会话重新判）。
 *
 * [next] 是状态机而不是布尔判断：传入上一次"已经提示过"的集合，返回这一次应该
 * 还在提示的集合。这样「提示一次」和「后来电回来了要收掉」是同一个函数的两面，
 * 不需要在服务里再散着记三个布尔。
 */
internal object LowBatteryAlert {

    /** 左右耳标识，同时用作服务里已提示集合的元素。顺序固定：左在前。 */
    const val LEFT = 0
    const val RIGHT = 1

    val BUDS = listOf(LEFT, RIGHT)

    /** 掉到这个数或以下开始提示。 */
    const val NOTIFY_AT_OR_BELOW = 20

    /** 已经提示过的，要回到这个数**以上**才收掉（滞回，避免在阈值上抖动）。 */
    const val KEEP_UNTIL_ABOVE = 25

    /**
     * @param shown 上一次的结果
     * @param levelLeft/levelRight 电量百分比，-1 = 未知
     */
    /**
     * 一次求值的结果：**两套集合**。
     *
     * 为什么不能只用一套：原先"充电中/读数未知"直接从集合里 `continue` 掉，于是
     * 「提示过 → 放回充电盒 → 取出来 18%」会重新判成一条**新的**低电量提醒，同一条通知
     * 反复弹（与本类注释承诺的"只提示一次"直接矛盾）。
     *  · [notified]：**粘性**的"已经提示过"，只在电量回到 [KEEP_UNTIL_ABOVE] 以上或断连时清除；
     *  · [visible]：这一刻真该显示通知的那几只（充电中/读数未知只是不显示，不抹掉已提示状态）。
     */
    data class State(val notified: Set<Int>, val visible: Set<Int>) {
        val show: Boolean get() = visible.isNotEmpty()
    }

    /**
     * @param shown 上一次的 [State.notified]
     * @param levelLeft/levelRight 电量百分比，-1 = 未知
     */
    fun next(
        shown: Set<Int>,
        levelLeft: Int,
        levelRight: Int,
        chargingLeft: Boolean,
        chargingRight: Boolean,
        connected: Boolean
    ): State {
        // 断连时一律收掉：上一会话的电量不能变成这一会话的结论。
        if (!connected) return State(emptySet(), emptySet())
        val notified = linkedSetOf<Int>()
        val visible = linkedSetOf<Int>()
        for (bud in BUDS) {
            val level = if (bud == LEFT) levelLeft else levelRight
            val charging = if (bud == LEFT) chargingLeft else chargingRight
            val known = level in 0..100
            val wasNotified = bud in shown
            val stillNotified = when {
                // 恢复阈值也适用于充电中；低电量区间的短暂充电仍保留去重。
                !known -> wasNotified
                level > KEEP_UNTIL_ABOVE -> false
                charging -> wasNotified
                wasNotified -> true
                else -> level <= NOTIFY_AT_OR_BELOW
            }
            if (!stillNotified) continue
            notified += bud
            if (known && !charging) visible += bud
        }
        return State(notified, visible)
    }

    fun budNameRes(bud: Int): Int =
        if (bud == LEFT) R.string.notification_low_battery_left else R.string.notification_low_battery_right
}
