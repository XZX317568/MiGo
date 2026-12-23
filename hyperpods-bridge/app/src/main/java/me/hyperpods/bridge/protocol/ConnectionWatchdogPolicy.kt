package me.hyperpods.bridge.protocol

/**
 * 连接循环意外结束后要不要重启（connection-review L5）。
 *
 * 以前循环崩溃只把 `running` 复位，没有任何看门狗：空闲期死掉要等用户打开页面/点重连才恢复。
 * 现在由会话自己按次数有界重启；连续崩到上限就**如实停下**并留下可见状态，不无限重启。
 */
internal object ConnectionWatchdogPolicy {
    const val MAX_RESTARTS = 3
    const val RESTART_DELAY_MS = 5_000L

    sealed class Decision {
        data class Restart(val attempt: Int) : Decision()
        object GiveUp : Decision()
    }

    fun next(desiredRunning: Boolean, restartsDone: Int): Decision? = when {
        !desiredRunning -> null
        restartsDone < MAX_RESTARTS -> Decision.Restart(restartsDone + 1)
        else -> Decision.GiveUp
    }
}