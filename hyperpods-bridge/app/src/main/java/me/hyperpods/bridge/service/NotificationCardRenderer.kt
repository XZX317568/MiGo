package me.hyperpods.bridge.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.MainActivity
import me.hyperpods.bridge.ui.QuickSettingsActivity

/**
 * 前台服务的常驻通知（2026-11-13 B1a / D-18）。
 *
 * 前台服务被 Android 强制要求有一条通知，但它现在只负责说「我在跑」：标题与正文是固定资源
 * [R.string.notification_title] / [R.string.notification_text]，不含电量、模式名、连接态，
 * 也没有自定义 View、没有展开面、没有按钮。要控耳机请打开 App 或系统蓝牙详情页（D-16：
 * 通知不再承担控制入口；重连由 App 内的入口承载）。
 *
 * 这样做的另一半原因是诚实：只要通知报的是实时电量/模式，它就永远有「显示滞后于真值」的
 * 风险，而通知栏恰恰是最没法标注「约 / 上次记录 / 未读取」的地方。
 */
internal class NotificationCardRenderer(private val context: Context) {

    /**
     * 点开通知的落点：能开原生耳机卡就开原生卡，否则回 App（[me.hyperpods.bridge.ui.MainActivity]）。
     * 会话与地址要进 PendingIntent 的 identity（同一个 request code + FLAG_UPDATE_CURRENT 下，
     * 系统按 data 区分「谁的意图」），否则换一台设备后点开的还是上一台。
     */
    internal fun contentIntent(card: NotificationCardState): PendingIntent = PendingIntent.getActivity(
        context, 5_000,
        Intent(context, if (card.opensNativeCard) QuickSettingsActivity::class.java else MainActivity::class.java)
            .setData(Uri.Builder().scheme("hyperpods-notification").authority("open")
                .appendPath(card.sessionId.toString()).appendPath(card.address).build())
            .apply {
                if (card.address.isNotBlank()) putExtra(QuickSettingsActivity.EXTRA_EXPECTED_ADDRESS, card.address)
            },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /**
     * 重发判据。通知内容已固定，看得见的只有正文那两句资源文案和「点开去哪」：
     *  · 两条文案取自资源 —— 语言/字形切换后必须重画，否则旧语言的缓存会一直挂着；
     *  · 落点由 sessionId + address + 是否开原生卡决定（[contentIntent] 的三个输入）。
     * 电量、模式、连接态都不参与 —— 旧实现用 batteryAgeSignature 把电量时间戳也算进去，
     * 结果每收到一包电量就重画一张一模一样的通知（B1a/D-18 要求重发判据不得再依赖电量）。
     */
    internal fun repaintSignature(card: NotificationCardState): List<String> = listOf(
        context.getString(R.string.notification_title),
        context.getString(R.string.notification_text),
        card.sessionId.toString(), card.address, card.opensNativeCard.toString())

    fun build(card: NotificationCardState, channel: String): Notification =
        NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notification_title))
            .setContentText(context.getString(R.string.notification_text))
            .setContentIntent(contentIntent(card))
            // 常驻 + 静默 + 不重复响铃：可被划掉就等于「服务在跑」的可见证据消失（M07）。
            // B1a 只砍内容，这三个 flag 一个不动（pm 裁决第一批第 1 条）。
            .setOnlyAlertOnce(true).setSilent(true).setOngoing(true)
            .build()
}
