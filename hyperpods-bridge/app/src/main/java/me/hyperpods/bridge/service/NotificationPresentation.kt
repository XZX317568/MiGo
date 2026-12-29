package me.hyperpods.bridge.service

import androidx.annotation.StringRes
import me.hyperpods.bridge.R

/**
 * 前台通知说什么 —— 纯函数，无 Context、无 Binder。
 *
 * 为什么要单独抽出来：通知栏是 App 关着时**唯一**还看得见的一面。以前它只会画
 * 「已连接 · 降噪 · 左 99% · 右 98%」，于是用户点通知上的模式动作之后**什么都不变**：
 * 切换在 120ms 宽限 + 1200ms 冷却里进行，失败要等 4 秒超时，而通知文案全程一个字不动 ——
 * 用户看到的就是"点了没反应"，只能反复点。成功、失败、正在连接都必须写在通知上。
 *
 * 规则（顺序有意义）：
 *  0a. 控制桥接从未启动（后端未初始化）→ 「控制桥接未启动 · 点此打开」—— 这时连"未连接"都无从谈起
 *  0. 没连上、但**系统蓝牙链路还在** → 「已连接 · 控制待命」（不许写「未连接」，那是假话）
 *  1. 没连上且刚请求过重连 → 「正在连接耳机…」
 *  2. 没连上 → 「未连接 · 点此打开 HyperPods」
 *  3. 上一次切换失败/未确认 → 「切换失败 · 仍是 X」
 *  4. 有目标模式 → 「正在切到 X…」
 *  5. 已知当前模式 → 「已连接 · X · 左 a · 右 b」
 *  6. 其余 → 「已连接 · 左 a · 右 b」
 *
 * 电量未知（-1）一律渲染成「—」，**不许**渲染成「-1%」：通知栏不能说错数。
 */
internal enum class NotificationPhase {
    /** 用户没有在途动作。 */
    IDLE,

    /** 模式点击已经受理，正在等耳机确认。 */
    MODE_PENDING,

    /** 上一次模式切换没能确认（发送失败 / 回读超时）。 */
    MODE_FAILED,

    /** 用户刚点了重连，链路还没起来。 */
    CONNECTING,

    /**
     * **系统蓝牙链路在，但控制通道按策略待命**（多设备下没在播放/没打开界面时的正常状态）。
     *
     * 这个态是 2026-10-18 connect1 加的：以前这种状态被写成「未连接 · 点此打开 HyperPods」，
     * 而耳机其实连得好好的、音乐也照常放 —— 那是假信息。现在如实写「已连接 · 控制待命」，
     * 并给出「接管控制」动作。
     */
    SYSTEM_ONLY,

    /**
     * **控制桥接还没起来**（协议后端从未被初始化）。
     *
     * 2026-10-21 审查：`BootReceiver` 的降级路径（`startService` 被系统拦掉、只剩
     * `startForegroundService`）下，没有任何一次同 UID Binder 事务来**惰性初始化**后端，
     * 而通知按 `connected=false` 写「未连接 · 点此打开 HyperPods」—— 耳机其实连得好好的。
     * 这是本项目最忌讳的假信息，所以单列一态如实说"桥接没起来"，而不是说"没连上"。
     */
    NOT_STARTED,

    /** The bridge has started, but the current target's system link is unreadable. */
    LINK_UNREAD
}

internal data class NotificationFacts(
    val connected: Boolean,
    val phase: NotificationPhase,
    /** 已经渲染好的当前模式名（未知时为空串；本类不碰资源）。 */
    val currentModeName: String,
    /** 已经渲染好的目标模式名（没有在途切换时为空串）。 */
    val targetModeName: String,
    val left: Int,
    val right: Int
)

internal data class NotificationLine(@StringRes val textRes: Int, val args: List<Any> = emptyList())

internal object NotificationPresentation {

    /**
     * 服务侧那一串 `when` 的纯函数版（T1）：把 SYSTEM_ONLY/CONNECTING/IDLE/MODE_FAILED/MODE_PENDING
     * 的优先级钉在 JVM 测试里，别只活在 `notificationLine()` 里。
     */
    fun phaseOf(
        systemOnlyLink: Boolean,
        connected: Boolean,
        nowMs: Long,
        connectingUntilMs: Long,
        modeFailureUntilMs: Long,
        pendingMode: Int?,
        systemLinkObserved: Boolean = true
    ): NotificationPhase = when {
        // 「系统连着、控制待命」优先于任何"未连接/正在连"的措辞：它是事实，而且不是故障。
        systemOnlyLink && nowMs >= connectingUntilMs -> NotificationPhase.SYSTEM_ONLY
        !connected && nowMs < connectingUntilMs -> NotificationPhase.CONNECTING
        !connected && !systemLinkObserved -> NotificationPhase.LINK_UNREAD
        !connected -> NotificationPhase.IDLE
        nowMs < modeFailureUntilMs -> NotificationPhase.MODE_FAILED
        pendingMode != null -> NotificationPhase.MODE_PENDING
        else -> NotificationPhase.IDLE
    }

    fun present(facts: NotificationFacts): NotificationLine {
        if (!facts.connected) {
            // 顺序有意义：先认「桥接没起来」，再认「系统还连着」，再认「正在连」，最后才是真的没连。
            return when {
                facts.phase == NotificationPhase.NOT_STARTED ->
                    NotificationLine(R.string.notification_text_not_started)
                facts.phase == NotificationPhase.SYSTEM_ONLY ->
                    NotificationLine(R.string.notification_text_system_only)
                facts.phase == NotificationPhase.CONNECTING ->
                    NotificationLine(R.string.notification_text_connecting)
                facts.phase == NotificationPhase.LINK_UNREAD ->
                    NotificationLine(R.string.app_status_unknown)
                else ->
                    NotificationLine(R.string.notification_text_disconnected)
            }
        }
        if (facts.phase == NotificationPhase.MODE_FAILED) {
            return if (facts.currentModeName.isNotEmpty()) {
                NotificationLine(R.string.notification_text_mode_failed, listOf(facts.currentModeName))
            } else {
                NotificationLine(R.string.notification_text_mode_failed_unknown)
            }
        }
        // 没有目标模式名就不许写「正在切到…」—— 那会是一条什么都说不清的状态。
        if (facts.phase == NotificationPhase.MODE_PENDING && facts.targetModeName.isNotEmpty()) {
            return NotificationLine(R.string.notification_text_mode_pending, listOf(facts.targetModeName))
        }
        val battery = battery(facts.left, facts.right)
        return if (facts.currentModeName.isNotEmpty()) {
            NotificationLine(
                R.string.notification_text_connected_mode,
                listOf(facts.currentModeName, battery[0], battery[1])
            )
        } else {
            NotificationLine(R.string.notification_text_connected, battery)
        }
    }

    /** 左、右两格的文案；未知电量是「—」。 */
    fun battery(left: Int, right: Int): List<String> = listOf(level(left), level(right))

    // 未知只认 <0：0% 是**真实读数**（协议层 `coerceIn(0,100)` 会真落 0），
    // 原来的 `in 1..100` 把"没电了"写成"不知道"，也让 0% 不再触发低电量提醒。
    private fun level(value: Int): String = if (value in 0..100) "$value%" else UNKNOWN_BATTERY

    private const val UNKNOWN_BATTERY = "—"
}
