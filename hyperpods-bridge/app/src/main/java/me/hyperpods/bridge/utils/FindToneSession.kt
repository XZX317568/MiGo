package me.hyperpods.bridge.utils

/**
 * 寻物音会话的生命周期状态机（纯逻辑，可脱离 Android 单测）。
 *
 * 每一次「开始播放」都推进一个单调递增的**代令牌**（[begin]）。所有异步事件（路由回调、
 * 设备增删回调、可能的旧 coroutine）都必须携带它所属会话的令牌；只有当前令牌会被接受，
 * 于是一首 track 的旧回调永远不会影响新的 track，也不会把尚未确认的新 track 提前解除静音。
 *
 * 资源释放的所有权也由这里收敛：只有当会话确实处于活动状态时 [end] 才返回 true，
 * 调用方据此保证「一个 track 只被 release 一次」，避免 stop 与旧回调竞争导致的 double release。
 *
 * 单线程（`synchronized`）使用的假设由 [AudioPlayer] 负责，本类只描述状态与令牌语义。
 */
internal class FindToneSession {

    enum class Phase { IDLE, PENDING, PLAYING }

    var phase: Phase = Phase.IDLE
        private set

    /** 当前代令牌；0 表示从未开始过任何会话。 */
    var token: Long = 0L
        private set

    /** 是否存在尚未结束的会话（PENDING 或 PLAYING）。 */
    fun isActive(): Boolean = phase != Phase.IDLE

    /** 开启一次新会话，返回新的代令牌；旧令牌随即失效。 */
    fun begin(): Long {
        token += 1
        phase = Phase.PENDING
        return token
    }

    /** 某个回调携带的令牌是否仍属于当前会话（0 永远不是当前令牌）。 */
    fun isCurrent(candidate: Long): Boolean = candidate != 0L && candidate == token

    /**
     * 原子 identity guard：仅当回调携带的底层对象仍是当前 track（[sameTrack]）**且**令牌仍是
     * 当前会话令牌时才接受。
     *
     * 调用方必须在**持有同一把锁**的前提下，把「调用本方法」与「随后的处理」当成一步完成，
     * 否则就会出现 TOCTOU：旧回调先通过校验、再被新会话抢占锁，从而误伤新 track。
     */
    fun accepts(candidate: Long, sameTrack: Boolean): Boolean = sameTrack && isCurrent(candidate)

    /** 代令牌有效且会话仍在等待路由确认时，推进到 PLAYING；返回是否发生了转换。 */
    fun markPlaying(candidate: Long): Boolean {
        if (!isCurrent(candidate) || phase != Phase.PENDING) return false
        phase = Phase.PLAYING
        return true
    }

    /**
     * 结束当前会话：令牌失效，状态回到 IDLE。
     *
     * @return true 表示此前确实存在活动会话（调用方需要执行一次资源释放）；
     *         false 表示本就空闲（调用方无需、也不应再释放）。
     */
    fun end(): Boolean {
        val wasActive = phase != Phase.IDLE
        phase = Phase.IDLE
        token += 1
        return wasActive
    }
}