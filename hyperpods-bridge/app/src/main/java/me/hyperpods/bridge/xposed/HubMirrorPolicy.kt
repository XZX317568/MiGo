package me.hyperpods.bridge.xposed

/**
 * 融合设备中心「噪声控制」卡片的高亮镜像节奏（阶段 1B，2026-10-25）。
 *
 * ## 原来的问题
 *
 * 卡片高亮要跟着**别处**的模式变化（设置页注入 / App / 耳机按键）一起更新，而宿主自己
 * 不会刷新它 —— 所以原来每 **1200 ms** 在 `com.milink.service` 的**主线程**上做一次
 * `api.noiseMode`（同步 Binder 到我们自己的服务进程，服务侧还要 `withBackend` 取租约）。
 *
 * 这有两个毛病：
 * 1. **主线程上有周期性跨进程调用** —— 宿主进程被拖住时卡片跟着卡（用户报的"手机变卡"）
 * 2. **1.2 秒的延迟** —— 在别处切了模式，这张卡片最多要等 1.2 秒才跟上
 *
 * ## 现在的做法
 *
 * 注册 `IAirPodsCallback` 让服务**推**过来（服务本来就有这条通道，设置页在用）。
 * 推到了就立刻镜像，延迟从 1.2 秒降到一次回调。
 *
 * 但推送**不能只靠**：服务侧 `registerCallback` 走的是 `withBackend`，后端没起来时
 * 拿不到快照；进程被杀、绑定丢失时推送也会断。所以保留一条**慢心跳**兜底：
 * 注册了推送 → 30 秒一次；没注册上 → 还是 1.2 秒（与改动前完全一致，不引入回归）。
 *
 * 这里只放**节奏判据**（纯函数），Binder 与视图操作留在注入器里。
 */
internal object HubMirrorPolicy {

    /** 没拿到推送通道：维持改动前的 1.2 秒（不许比原来更慢，否则用户会觉得"更不跟手"）。 */
    const val POLL_WITHOUT_PUSH_MS = 1200L

    /** 推送通道已建立：心跳只负责"推送断了要能自己发现"；真实变化由推送立即送达。 */
    const val POLL_WITH_PUSH_MS = 30_000L

    /** 用户刚点过卡片：这段时间内不按服务状态回拉高亮（避免把用户刚点的又拽回去）。 */
    const val TAP_GRACE_MS = 1500L

    /**
     * 注册尝试之后，推送通道处于什么状态。
     *
     * **刻意做成纯函数并且是唯一的状态来源**：第一版在注入器里写 if/else 各赋一次，
     * 负向自测时把 else 分支改成"假装成功"，测试没抓到（守卫只查源码字符串）。
     * 现在状态从 [fromAttempt] 派生，注入器只做赋值，变异必然改变这里的行为。
     */
    data class PushState(val registered: Boolean, val callbackBound: Boolean) {
        companion object {
            val NONE = PushState(registered = false, callbackBound = false)
        }
    }

    /** 注册成功 → 通道可用；失败 → 回到 [PushState.NONE]（心跳回到 1.2 秒）。 */
    fun fromAttempt(ok: Boolean): PushState =
        if (ok) PushState(registered = true, callbackBound = true) else PushState.NONE

    /**
     * 下一拍隔多久。
     *
     * @param pushRegistered 推送回调是否已注册成功
     */
    fun pollIntervalMs(pushRegistered: Boolean): Long =
        if (pushRegistered) POLL_WITH_PUSH_MS else POLL_WITHOUT_PUSH_MS

    /**
     * 这一拍要不要真的去读 Binder。
     *
     * 心跳拍**总是**读：它的意义就是"推送断了要能自己发现"。省掉的是拍数（5 秒一次），
     * 不是兜底本身 —— 把兜底也省掉，推送一断卡片就永远停在旧高亮上。
     */
    fun needsBinderRead(): Boolean = true

    /**
     * 收到推送时要不要立刻镜像。
     *
     * @param modeFromPush 推送里的模式值（-1 / 越界 = 这条推送没带有效模式）
     * @param lastMirrored 这张卡片上一次镜像过的模式
     * @param sinceTapMs 距用户上一次点卡片过了多少毫秒
     */
    fun shouldMirrorOnPush(modeFromPush: Int, lastMirrored: Int?, sinceTapMs: Long): Boolean {
        if (modeFromPush !in 0..3) return false
        // 用户刚点完，服务状态可能还没回来：别把高亮拽回去。
        if (sinceTapMs < TAP_GRACE_MS) return false
        return lastMirrored != modeFromPush
    }

    /** 镜像要落到哪一组格子上。 */
    enum class MirrorTarget { HOST, FALLBACK, NONE }

    /**
     * 镜像目标（20261028-hubmirror1）。
     *
     * 当前宿主不再画「噪声控制」，卡片里那一排是我们补的（hubrow2）。找宿主标题时会**刻意跳过**
     * 补行（否则 attach 会先删再补），而镜像原来只认宿主标题 → 补行场景下推送与心跳全部
     * 提前 return：在设置页 / App / 耳机柄上切了模式，卡片高亮不跟；点击失败后也没人把高亮纠正回来。
     *
     * 判据与 attach 一致：宿主自己画了就用宿主那组，否则用我们补的那组。
     */
    fun mirrorTarget(hostRowPresent: Boolean, fallbackRowPresent: Boolean): MirrorTarget = when {
        hostRowPresent -> MirrorTarget.HOST
        fallbackRowPresent -> MirrorTarget.FALLBACK
        else -> MirrorTarget.NONE
    }
}
