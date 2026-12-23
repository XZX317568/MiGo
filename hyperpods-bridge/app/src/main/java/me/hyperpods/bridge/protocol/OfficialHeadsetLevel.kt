package me.hyperpods.bridge.protocol

/**
 * 手机管家「设备电量」原生小组件只有一个耳机槽（headsetBattery，图标类型 3，一对耳机）。
 * 0 是真实的空电量；只有 -1 / 越界才是未知。MAML 的零电量显示由补丁适配。
 *
 * 手柄槽、穿戴槽是别的设备，不能拿来画右耳和充电仓 —— 那样官方图标会变成游戏手柄和手环。
 * 充电仓也不拿来冒充耳机：仓还有电、耳朵已经见底时，小组件会报一个虚高的数。
 */
object OfficialHeadsetLevel {

    /** 左右耳里较低的那只（0..100）；两耳都没有读数时 -1。 */
    fun percent(left: Int, right: Int): Int {
        var best = -1
        if (left in 0..100) best = left
        if (right in 0..100 && (best < 0 || right < best)) best = right
        return best
    }
}
