package me.hyperpods.bridge.service

import me.hyperpods.bridge.R

/**
 * 低电量提醒的判定 —— 纯函数，便于单测。
 *
 * 手机通知在 20%、10%、5% 三档更新；同一档内的电量抖动不重复提醒。
 * 充上电会隐藏通知但保留档位；电量回到 25% 以上或断连才重新开始提醒周期。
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
    const val NEXT_NOTIFY_AT_OR_BELOW = 10
    const val FINAL_NOTIFY_AT_OR_BELOW = 5

    /** 已经提示过的，要回到这个数**以上**才收掉（滞回，避免在阈值上抖动）。 */
    const val KEEP_UNTIL_ABOVE = 25

    /**
     * @param shown 上一次的结果
     * @param levelLeft/levelRight 电量百分比，-1 = 未知
     */
    /**
     * 一次求值：当前周期已提醒的耳机、当前可见的耳机，以及每只耳机已到达的提醒档。
     *
     * 为什么不能只用一套：原先"充电中/读数未知"直接从集合里 `continue` 掉，于是
     * 「提示过 → 放回充电盒 → 取出来 18%」会重新判成一条**新的**低电量提醒，同一条通知
     * 反复弹（与本类注释承诺的"只提示一次"直接矛盾）。
     *  · [notified]：只在电量回到 [KEEP_UNTIL_ABOVE] 以上或断连时清除；
     *  · [thresholds]：该耳机目前最高到达的通知档（20 / 10 / 5）；
     *  · [visible]：这一刻应显示通知的耳机（充电中/读数未知只隐藏，不抹掉档位）。
     */
    data class State(
        val notified: Set<Int>,
        val visible: Set<Int>,
        val thresholds: Map<Int, Int>
    ) {
        val show: Boolean get() = visible.isNotEmpty()
    }

    /**
     * @param shown 上一次的 [State.notified]
     * @param shownThresholds last notified threshold per bud; absent legacy records start at 20%
     * @param levelLeft/levelRight 电量百分比，-1 = 未知
     */
    fun next(
        shown: Set<Int>,
        levelLeft: Int,
        levelRight: Int,
        chargingLeft: Boolean,
        chargingRight: Boolean,
        connected: Boolean,
        shownThresholds: Map<Int, Int> = emptyMap()
    ): State {
        // 断连时一律收掉：上一会话的电量不能变成这一会话的结论。
        if (!connected) return State(emptySet(), emptySet(), emptyMap())
        val notified = linkedSetOf<Int>()
        val visible = linkedSetOf<Int>()
        val thresholds = linkedMapOf<Int, Int>()
        for (bud in BUDS) {
            val level = if (bud == LEFT) levelLeft else levelRight
            val charging = if (bud == LEFT) chargingLeft else chargingRight
            val known = level in 0..100
            val wasNotified = bud in shown
            val previousThreshold = if (wasNotified) {
                shownThresholds[bud]?.takeIf(::isThreshold) ?: NOTIFY_AT_OR_BELOW
            } else null
            val nextThreshold = when {
                !known -> previousThreshold
                level > KEEP_UNTIL_ABOVE -> null
                charging -> previousThreshold
                else -> thresholdAt(level)?.let { crossed ->
                    previousThreshold?.let { minOf(it, crossed) } ?: crossed
                } ?: previousThreshold
            }
            if (nextThreshold == null) continue
            notified += bud
            thresholds[bud] = nextThreshold
            if (known && !charging) visible += bud
        }
        return State(notified, visible, thresholds)
    }

    private fun thresholdAt(level: Int): Int? = when {
        level <= FINAL_NOTIFY_AT_OR_BELOW -> FINAL_NOTIFY_AT_OR_BELOW
        level <= NEXT_NOTIFY_AT_OR_BELOW -> NEXT_NOTIFY_AT_OR_BELOW
        level <= NOTIFY_AT_OR_BELOW -> NOTIFY_AT_OR_BELOW
        else -> null
    }

    private fun isThreshold(value: Int): Boolean = value == NOTIFY_AT_OR_BELOW ||
        value == NEXT_NOTIFY_AT_OR_BELOW || value == FINAL_NOTIFY_AT_OR_BELOW

    fun budNameRes(bud: Int): Int =
        if (bud == LEFT) R.string.notification_low_battery_left else R.string.notification_low_battery_right
}
