package me.hyperpods.bridge.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.RemoteViews
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.Capability
import me.hyperpods.bridge.protocol.ModeCycle
import me.hyperpods.bridge.service.InternalControlService

/**
 * 1×1 聆听模式磁贴：显示当前模式，点一下切到下一个（降噪 → 通透 → 自适应 → 降噪）。
 *
 * 点击用 `PendingIntent.getService` 把目标模式交给 [InternalControlService] 的 `noise` extra ——
 * 和通知栏那三个模式动作**同一条同 UID 命令通道**。这样不用在小部件里自己起服务
 * （后台起服务会被系统拦），目标模式在渲染时就已算好写进 PendingIntent；
 * 保留旧宿主的更新入口；当前清单和服务不再注册或刷新 App 小部件。
 */
class AirPodsModeWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action == ACTION_MIUI_UPDATE || action == ACTION_REFRESH) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)
                ?: manager.getAppWidgetIds(ComponentName(context, AirPodsModeWidgetProvider::class.java))
            if (ids != null && ids.isNotEmpty()) {
                onUpdate(context, manager, ids)
            } else {
                refreshAll(context)
            }
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updateWidgets(context, appWidgetManager, appWidgetIds)
    }

    companion object {
        private const val TAG = "HyperPods/ModeWidget"
        const val ACTION_REFRESH = "me.hyperpods.bridge.widget.REFRESH_MODE"
        /** 过期重画的 PendingIntent requestCode（与磁贴点击的 200+mode 区分开）。 */
        private const val STALE_REQUEST_CODE = 9_102
        const val ACTION_MIUI_UPDATE = "miui.appwidget.action.APPWIDGET_UPDATE"

        fun refreshAll(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, AirPodsModeWidgetProvider::class.java))
                updateWidgets(context, manager, ids)
            } catch (t: Throwable) {
                Log.w(TAG, "refreshAll: ${t.message}")
            }
        }

        private fun updateWidgets(context: Context, manager: AppWidgetManager, ids: IntArray) {
            if (ids.isEmpty()) return
            val snapshot = BatterySnapshotStore.read(context)
            val views = buildViews(context, snapshot)
            for (id in ids) manager.updateAppWidget(id, views)
            StaleRepaint.schedule(
                context, AirPodsModeWidgetProvider::class.java, ACTION_REFRESH,
                STALE_REQUEST_CODE, snapshot.updatedMs.takeIf { hasFreshIdentity(snapshot) } ?: 0L
            )
        }

        internal fun buildViews(context: Context): RemoteViews =
            buildViews(context, BatterySnapshotStore.read(context))

        private fun hasFreshIdentity(snapshot: BatterySnapshotStore.Snapshot): Boolean =
            WidgetPresentation.hasSupportedIdentity(snapshot.modelNumber, snapshot.deviceAddress) &&
                WidgetPresentation.snapshotIsFresh(snapshot)

        private fun buildViews(context: Context, snapshot: BatterySnapshotStore.Snapshot): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_airpods_mode)
            // Age and connection are separate facts: a fresh snapshot may truthfully say
            // "system connected, control standby". Stale snapshots authorize no mode action.
            val fresh = hasFreshIdentity(snapshot)
            val model = AirPodsModels.of(snapshot.modelNumber)
            val supportsModes = model.supports(Capability.LISTENING_MODE)
            val usable = fresh && snapshot.connected && model.supportsNoiseMode(snapshot.mode)
            val mode = if (usable) snapshot.mode else -1
            // 第三态：控制通道**在线**、只是还没收到 LISTENING_MODE 回读（confirmedMode 初值就是 -1）。
            // 原来这种状态只能落到「待命」或「未连接」二选一 —— 明明连着，磁贴却写没连上。
            val reading = fresh && snapshot.connected && supportsModes && !usable
            views.setImageViewResource(R.id.widget_mode_icon, iconOf(mode))
            // RemoteViews are inflated by a framework launcher, not an AppCompat Factory2.
            // Tint this desktop instance only; shared mode artwork and state remain untouched.
            views.setInt(R.id.widget_mode_icon, "setColorFilter", context.getColor(R.color.widget_mode_foreground))
            views.setTextViewText(
                R.id.widget_mode_label,
                context.getString(
                    when {
                        usable -> labelOf(mode)
                        reading -> R.string.widget_mode_reading
                        fresh && !supportsModes -> R.string.widget_mode_unavailable
                        // 系统蓝牙还连着、而且快照是新的 → 只是控制通道没开。过期的 systemLinkUp 不能再叫待命。
                        WidgetPresentation.showStandby(fresh, snapshot.systemLinkUp) ->
                            R.string.widget_mode_standby
                        else -> R.string.widget_mode_disconnected
                    }
                )
            )
            // 点一下 = 切到下一个模式。**只有知道当前模式时才"切下一个"**：
            // 原来 mode=-1 也照样调 ModeCycle.next(-1)（恒等于 ANC），等于替用户猜了一个模式；
            // 现在这种情况点击改成打开面板，让用户自己选。
            // 另外，客户端从来没人回读失败的写入（InternalControlService 只记日志），
            // 所以"点了没生效"时磁贴不会自己变 —— 这也是把不确定的点击导去面板的原因。
            val adaptiveOk = snapshot.supportsAdaptive && model.supports(Capability.ADAPTIVE_AUDIO)
            val next = if (usable) ModeCycle.next(mode, adaptiveOk, snapshot.modelNumber) else mode
            val openControl = !fresh || !snapshot.connected || !usable
            views.setOnClickPendingIntent(
                android.R.id.background,
                // 不知道当前模式时，点磁贴 = 打开 App 自己选：给 InternalControlService 发一条
                // `noise=-1` 只会在那边被范围判据丢掉（用户点了毫无反应），发个"猜的"模式更糟。
                if (usable) modeIntent(context, next, openControl, snapshot.updatedMs) else openAppIntent(context)
            )
            return views
        }

        internal fun iconOf(mode: Int): Int = ModeVisuals.iconRes(mode)

        internal fun labelOf(mode: Int): Int = ModeVisuals.labelRes(mode)

        /** 不知道模式时的点击目标：打开 App（与通知的 5000、磁贴的 200+mode 都区分开）。 */
        private const val OPEN_REQUEST = 5_200

        private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context,
            OPEN_REQUEST,
            Intent(context, me.hyperpods.bridge.ui.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        /** Request code is per mode, otherwise PendingIntent would keep the first mode's extras. */
        private fun modeIntent(context: Context, mode: Int, openControl: Boolean, updatedMs: Long): PendingIntent {
            val intent = Intent(context, InternalControlService::class.java).putExtra("noise", mode)
                .putExtra(InternalControlService.EXTRA_WIDGET_SNAPSHOT_MS, updatedMs)
                // 与磁贴同一条前台生命周期：失败文案才有地方写（复核 L6），也避免后台启动被系统掐掉。
                .putExtra(InternalControlService.EXTRA_REQUIRE_FOREGROUND, true)
            if (openControl) intent.putExtra("request_connect", true)
            return PendingIntent.getService(
                context,
                200 + mode,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }
}
