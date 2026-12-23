package me.hyperpods.bridge.xposed

/**
 * 设置页电量卡怎么（重新）绑定控制服务。纯判据，便于 JVM 单测。
 *
 * 它在电量轮询的**每一拍**被问一次（可见时 200 ms）。原来的写法有两个缺口：
 *  · 绑不上（服务被禁用 / 更新窗口 / 系统拦自启）时没有冷却：每拍都 startForegroundService
 *    + bindService 各两次（debug 与正式两个包名），一秒二十来次跨进程调用打到 system_server；
 *  · 刚 bindService 成功、`onServiceConnected` 还没回来的那几十毫秒里，下一拍看到
 *    "已绑定但没有接口"就当成服务死了，把在途的绑定拆掉重来（真机日志
 *    `bind → control lost → bind` 三连，每次进页面都有）。
 * 现在：任何一次绑定尝试之后都等满冷却期，才允许再试或判定为"绑了却死了"。
 */
internal object BindRetryPolicy {
    enum class Action { READY, WAIT, BIND, REBIND }

    fun decide(bound: Boolean, hasControl: Boolean, nowMs: Long, lastAttemptMs: Long, cooldownMs: Long): Action {
        if (bound && hasControl) return Action.READY
        // 0 = 本页还没试过；时钟回拨按"已过冷却"处理，免得永远不重试。
        val elapsed = nowMs - lastAttemptMs
        val coolingDown = lastAttemptMs != 0L && elapsed in 0 until cooldownMs
        if (coolingDown) return Action.WAIT
        return if (bound) Action.REBIND else Action.BIND
    }
}
