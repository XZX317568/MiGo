package me.hyperpods.bridge.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import me.hyperpods.bridge.BridgeApp

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        // 一次性重试（见下方 scheduleRetry）：只重试一次，失败就交给「打开 App」这条路。
        if (intent?.action == ACTION_RETRY) {
            startInternal(context, "retry", reschedule = false)
            return
        }
        val trigger = BootTriggers.of(intent?.action) ?: return
        Log.i(BridgeApp.TAG, "${trigger.name} — starting control service")
        startInternal(context, trigger.name, reschedule = true)
    }

    /**
     * 用**同 UID、非导出**的内部服务拉起协议后端（它经 onTransact 鉴权后才初始化）。
     *
     * 2026-10-21 审查：降级路径（`startService` 被后台启动限制/厂商策略拒绝，只剩
     * `startForegroundService`）下**没有任何同 UID 事务**来惰性初始化后端 —— 通知会写
     * 「未连接」而耳机其实连着（已由 `NotificationPhase.NOT_STARTED` 如实改成
     * 「控制桥接未启动」），而且没有周期自愈。这里补一次预约重试。
     */
    private fun startInternal(context: Context, label: String, reschedule: Boolean) {
        try {
            context.startService(Intent(context, InternalControlService::class.java))
            Log.i(BridgeApp.TAG, "$label: internal control service started")
        } catch (t: Throwable) {
            // Background-start restrictions or a vendor policy can refuse the plain service start.
            // Bring back at least the foreground service (notification + widget writer) and say so;
            // the protocol still activates on the next Settings/App bind.
            Log.w(BridgeApp.TAG, "$label activation refused: ${t.javaClass.simpleName}")
            runCatching {
                context.startForegroundService(Intent(context, AirPodsControlService::class.java))
            }.onFailure { failure ->
                Log.w(BridgeApp.TAG, "foreground fallback failed: ${failure.javaClass.simpleName}")
            }
            if (reschedule) scheduleRetry(context)
        }
    }

    /** 开机后几十秒内系统通常就允许 startService 了：预约一次性重试，失败不再递归。 */
    private fun scheduleRetry(context: Context) {
        runCatching {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(
                context,
                RETRY_REQUEST,
                Intent(context, BootReceiver::class.java).setAction(ACTION_RETRY),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.set(AlarmManager.ELAPSED_REALTIME, android.os.SystemClock.elapsedRealtime() + RETRY_AFTER_MS, pi)
            Log.i(BridgeApp.TAG, "boot activation retry scheduled in ${RETRY_AFTER_MS}ms")
        }.onFailure { Log.w(BridgeApp.TAG, "boot retry not scheduled: " + it.message) }
    }

    companion object {
        /** 只有本进程会发的显式重试动作（不进 manifest 的 filter）。 */
        const val ACTION_RETRY = "me.hyperpods.bridge.action.BOOT_ACTIVATION_RETRY"
        private const val RETRY_REQUEST = 7_301
        private const val RETRY_AFTER_MS = 90_000L
    }
}
