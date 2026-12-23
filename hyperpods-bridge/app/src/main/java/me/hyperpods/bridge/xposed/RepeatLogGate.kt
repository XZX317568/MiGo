package me.hyperpods.bridge.xposed

/**
 * 宿主进程里"每拍都可能触发"的日志闸：内容变了立刻放行；同一句话在窗口内只放一次。
 *
 * 为什么需要：注入代码跑在 com.android.settings 的主线程上，轮询 200 ms 一拍；
 * 本模块的 log() 同时写 logcat 与 XposedBridge.log（后者是 LSPosed 的**持久日志文件**）。
 * 一句每拍都打的日志一小时就是上万行，既耗电又把真正的证据挤掉。
 * 只按"内容去重"不够 —— 宿主每拍把图标改回时，每次都是同一句"重画了"，那仍是有用证据，
 * 所以同一句隔 [windowMs] 还是会再打一次，证明它仍在发生。
 */
internal object RepeatLogGate {
    fun shouldLog(msg: String, lastMsg: String?, nowMs: Long, lastAtMs: Long, windowMs: Long): Boolean {
        if (msg != lastMsg) return true
        val elapsed = nowMs - lastAtMs
        // 时钟回拨 / 未初始化（elapsed < 0）按"该打"处理：宁可多一行，不能把证据永久压住。
        return elapsed < 0 || elapsed >= windowMs
    }
}
