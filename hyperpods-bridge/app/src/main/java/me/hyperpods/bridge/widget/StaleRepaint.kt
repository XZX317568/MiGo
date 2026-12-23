package me.hyperpods.bridge.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 让磁贴自己"过期重画"一次（2026-10-21 审查）。
 *
 * **缺陷原形**：陈旧判定（[WidgetPresentation.showLevels] 的 20 分钟阈值）只在**重绘时**执行，
 * 而系统最小定时重绘是 `updatePeriodMillis` 的 30 分钟 —— 比阈值还长。于是服务进程被 ROM 猝杀后
 * （没有断连事件、没有新 dispatchState），旧电量会被当成当前值再显示最多 30 分钟，其中至少 10 分钟
 * 必然已过期。重建 launcher 进程时它也会复用上次的 RemoteViews，同样绕开判定。
 *
 * 做法：每次重画都按同一份快照预约一次性闹钟，覆盖首次添加时服务尚未推送的情况。
 * 到点发一条 REFRESH 广播让 provider 重画；无数据或已过期就取消旧预约，不再续约。
 * 不追求精确：`AlarmManager.set` 允许被系统批量延迟，磁贴晚几分钟翻成"无数据"是可接受的。
 */
internal object StaleRepaint {

    private const val TAG = "HyperPods/Widget"
    private const val GRACE_MS = 60_000L

    fun schedule(
        context: Context,
        provider: Class<*>,
        action: String,
        requestCode: Int,
        updatedMs: Long
    ) {
        runCatching {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(
                context,
                requestCode,
                Intent(context, provider).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (WidgetPresentation.snapshotIsFresh(updatedMs)) {
                val at = updatedMs + WidgetPresentation.STALE_AFTER_MS + GRACE_MS
                am.set(AlarmManager.RTC, at, pi)
            } else {
                am.cancel(pi)
            }
        }.onFailure { Log.w(TAG, "stale repaint not scheduled: " + it.message) }
    }
}
