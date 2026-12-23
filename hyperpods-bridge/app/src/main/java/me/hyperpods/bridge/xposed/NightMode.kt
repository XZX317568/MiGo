package me.hyperpods.bridge.xposed

import android.content.Context
import android.provider.Settings

/**
 * 系统级深色状态判定 —— 全模块单一来源（2026-10-10）。
 *
 * 不能用插件 View 的 context.resources.configuration.uiMode：那个上下文在深色下会误报浅色
 * （SettingsInjector 因此深色下不给原生「关闭/降噪」选中盘套外环）。
 * 优先 UiModeManager，退回 Settings.System / Secure 的老键。
 */
internal object NightMode {
    fun isNight(ctx: Context): Boolean {
        try {
            val um = ctx.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager
            when (um?.nightMode) {
                android.app.UiModeManager.MODE_NIGHT_YES -> return true
                android.app.UiModeManager.MODE_NIGHT_NO -> return false
            }
        } catch (_: Throwable) {
        }
        return try {
            val cr = ctx.contentResolver
            if (Settings.System.getInt(cr, "dark_mode_enable", -1) == 1) {
                true
            } else {
                Settings.Secure.getInt(cr, "ui_night_mode", -1) == 2
            }
        } catch (_: Throwable) {
            false
        }
    }
}
