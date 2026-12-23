package me.hyperpods.bridge.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.MainActivity

/**
 * 手机管家「设备电量」1:1 视觉：
 * 白胶囊 + 4 细环槽 + 线框图标 + 绿弧进度。
 *
 * 槽位：左耳 / 右耳 / 充电盒 / 空位
 * 空槽用静态灰环（不用 ProgressBar=0，避免部分 ROM 画成满绿圈）
 */
class AirPodsBatteryWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action == ACTION_MIUI_UPDATE || action == ACTION_REFRESH) {
            val ids = intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)
                ?: AppWidgetManager.getInstance(context)
                    .getAppWidgetIds(ComponentName(context, AirPodsBatteryWidgetProvider::class.java))
            if (ids != null && ids.isNotEmpty()) {
                onUpdate(context, AppWidgetManager.getInstance(context), ids)
            } else {
                refreshAll(context)
            }
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        updateWidgets(context, appWidgetManager, appWidgetIds)
    }

    companion object {
        private const val TAG = "HyperPods/Widget"
        const val ACTION_REFRESH = "me.hyperpods.bridge.widget.REFRESH_BATTERY"
        /** 过期重画的 PendingIntent requestCode（与小部件点击的 0 区分开）。 */
        private const val STALE_REQUEST_CODE = 9_101
        const val ACTION_MIUI_UPDATE = "miui.appwidget.action.APPWIDGET_UPDATE"

        fun refreshAll(context: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(context)
                val cn = ComponentName(context, AirPodsBatteryWidgetProvider::class.java)
                val ids = mgr.getAppWidgetIds(cn)
                updateWidgets(context, mgr, ids)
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
                context, AirPodsBatteryWidgetProvider::class.java, ACTION_REFRESH,
                STALE_REQUEST_CODE, snapshot.updatedMs.takeIf { canDisplay(snapshot) } ?: 0L
            )
        }

        private fun canDisplay(snap: BatterySnapshotStore.Snapshot): Boolean =
            WidgetPresentation.hasSupportedIdentity(snap.modelNumber, snap.deviceAddress) &&
                snap.connected && WidgetPresentation.snapshotIsFresh(snap)

        private fun buildViews(context: Context, snap: BatterySnapshotStore.Snapshot): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_airpods_battery)
            // The service writes admitted sessions. Legacy files must also identify a supported,
            // address-bound device before their still-fresh battery levels or artwork are shown.
            val showLevels = canDisplay(snap)
            val art = me.hyperpods.bridge.ui.AppleDeviceArt.of(snap.modelNumber.takeIf { showLevels })
            val picture = me.hyperpods.bridge.ui.AppleDeviceArt.bitmap(context, art?.left, 96)
            views.setImageViewBitmap(R.id.widget_icon_left, picture)
            views.setImageViewBitmap(R.id.widget_icon_right,
                me.hyperpods.bridge.ui.AppleDeviceArt.bitmap(context, art?.right, 96))
            views.setImageViewBitmap(R.id.widget_icon_case,
                me.hyperpods.bridge.ui.AppleDeviceArt.bitmap(context, art?.case ?: art?.product, 96))
            views.setContentDescription(R.id.widget_icon_left, context.getString(R.string.widget_label_left))

            bindSlot(
                views,
                emptyId = R.id.widget_empty_left,
                ringId = R.id.widget_ring_left,
                iconId = R.id.widget_icon_left,
                level = snap.left,
                active = showLevels && snap.left in 0..100
            )
            bindSlot(
                views,
                emptyId = R.id.widget_empty_right,
                ringId = R.id.widget_ring_right,
                iconId = R.id.widget_icon_right,
                level = snap.right,
                active = showLevels && snap.right in 0..100
            )
            bindSlot(
                views,
                emptyId = R.id.widget_empty_case,
                ringId = R.id.widget_ring_case,
                iconId = R.id.widget_icon_case,
                level = snap.caseBatt,
                active = showLevels && snap.caseBatt in 0..100
            )
            // 第四格固定空环
            bindSlot(
                views,
                emptyId = R.id.widget_empty_extra,
                ringId = R.id.widget_ring_extra,
                iconId = R.id.widget_icon_extra,
                level = -1,
                active = false
            )
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(android.R.id.background, open)
            return views
        }

        private fun bindSlot(
            views: RemoteViews,
            emptyId: Int,
            ringId: Int,
            iconId: Int,
            level: Int,
            active: Boolean
        ) {
            if (!active) {
                // 2026-10-22 对齐小米原生「设备电量」小组件：未连接的槽位**仍然显示环和图标**，
                // 只是没有绿弧（全灰）。原生截图里三个槽位都是环+图标，空槽也长这样；
                // 原来这里把图标设成 INVISIBLE、环设成 GONE，视觉上就变成"四个空心圆点"，
                // 既不像原生、也看不出左右/盒的区别。
                views.setViewVisibility(emptyId, View.VISIBLE)
                views.setViewVisibility(ringId, View.GONE)
                views.setViewVisibility(iconId, View.VISIBLE)
                return
            }
            // 有设备：灰底 + 绿弧 + 图标
            views.setViewVisibility(emptyId, View.GONE)
            views.setViewVisibility(ringId, View.VISIBLE)
            views.setViewVisibility(iconId, View.VISIBLE)
            // 电量 0 仍显示极短弧，避免完全看不见绿环
            val progress = when {
                level <= 0 -> 3
                level >= 100 -> 100
                else -> level
            }
            views.setProgressBar(ringId, 100, progress, false)
        }
    }
}
