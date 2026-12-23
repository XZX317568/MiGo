package me.hyperpods.bridge.ui

import android.content.Context
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.LinkState
import me.hyperpods.bridge.service.HostWiringHealth

/** 状态点三色：绿 = 确认正常；橙 = 需要用户处理；灰 = 未知 / 不适用 / 不是故障。 */
internal enum class StatusTone { OK, ATTENTION, NEUTRAL }

/** 「连接与排障」一行状态的详情文字与状态点。行名由布局给，不在这里。 */
internal data class StatusLine(val text: CharSequence, val tone: StatusTone)

/**
 * 「连接与排障」三行状态（耳机连接 / 运行环境 / 系统增强）的**唯一**计算入口（20261028-labui1）。
 *
 * 以前 MainActivity.refresh() 先写一遍状态行（带「宿主: …」后缀），约 60ms 后合并扇出又让
 * IosRow 按另一条路径重写一遍（不带后缀）—— 两个写者，后缀几乎一出现就被盖掉（复核 L7 名存实亡）。
 * 现在只有 IosRow 在扇出时调这里；文字和颜色出自同一次读，不会一个说正常一个亮橙。
 */
internal object LabStatus {

    fun resolve(context: Context, feature: String?): StatusLine? = when (feature) {
        "lab_status" -> link(context)
        "daily_readiness" -> readiness(context)
        "host_wiring" -> hostWiring(context)
        else -> null
    }

    /**
     * 耳机连接：主句与 App 头图同一口径（[AppStatusCopy]），服务给的最近一条事件放第二行。
     * 颜色只看结构化的连接态 —— 服务的 statusMessage 是中英混写的事件日志
     * （「Set mode=2 (sent)」「AACP connect timeout」…），按文字猜好坏迟早猜错。
     * 所以「已连接」配绿点、下一行写「最近：切换失败 …」并不矛盾：连接是真的，失败是那次操作的。
     */
    private fun link(context: Context): StatusLine {
        val connected = HpControlBus.isConnected
        val bound = HpControlBus.isBound
        val bridgeStarted = HpControlBus.read(true) { it.isBridgeStarted }
        val readState = if (bridgeStarted) HpControlBus.readForDisplay<Int?>(null, { it.linkState }) { it.linkState } else null
        val state = LinkStateReadPolicy.resolve(bridgeStarted, readState, bound, LinkState.OFFLINE.code())
        val head = AppStatusCopy.statusRes(connected, bridgeStarted, state)
            ?.let { context.getString(it) } ?: context.getString(R.string.app_status_connected)
        val recent = recentEvent(head, HpControlBus.readForDisplay("", { it.textValues["status"].orEmpty() }) { it.getStatusMessage() })
            ?.let { context.getString(R.string.lab_recent_fmt, it) }
        return StatusLine(appendLine(head, recent), linkTone(connected))
    }

    private fun readiness(context: Context): StatusLine {
        // describe 与 evaluate 读的是同一份 2 秒备忘，所以文字和颜色来自同一组事实。
        val summary = DailyReadiness.evaluate(DailyReadiness.facts(context))
        return StatusLine(DailyReadiness.describe(context), readinessTone(summary))
    }

    private fun hostWiring(context: Context): StatusLine {
        val base = HostWiringStatus.presentation(context)
        // OI-K176/L7：注入侧上报的 detail 只在这一页展示；gated/空串不展示（gated 是状态哨兵）。
        val detail = runCatching {
            context.getSharedPreferences(HostWiringHealth.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(HostWiringHealth.KEY_DETAIL, "")
        }.getOrNull()
        val shown = HostWiringHealth.detailForDisplay(detail.orEmpty())
            ?.let { context.getString(R.string.lab_host_detail_fmt, it) }
        return StatusLine(appendLine(base.text, shown), base.tone)
    }

    // ── 纯函数（单测钉住）────────────────────────────────────────────────

    /** 绿点只给服务确认的连接；没连上不是故障（耳机在盒里很正常），所以是灰而不是橙。 */
    internal fun linkTone(connected: Boolean): StatusTone =
        if (connected) StatusTone.OK else StatusTone.NEUTRAL

    internal fun readinessTone(summary: ReadinessSummary): StatusTone =
        when {
            summary.issues.isNotEmpty() -> StatusTone.ATTENTION
            summary.ready -> StatusTone.OK
            else -> StatusTone.NEUTRAL
        }

    /** 最近事件：空的、或与主句重复（「未连接 / 最近：未连接」）就不写。 */
    internal fun recentEvent(head: CharSequence, message: String?): String? =
        message?.trim()?.takeIf { it.isNotEmpty() && it != head.toString().trim() }

    internal fun appendLine(base: CharSequence, extra: CharSequence?): CharSequence =
        if (extra.isNullOrBlank()) base else "$base\n$extra"
}
