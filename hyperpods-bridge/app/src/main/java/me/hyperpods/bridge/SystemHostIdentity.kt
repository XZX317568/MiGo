package me.hyperpods.bridge

import android.content.Context
import android.content.pm.ApplicationInfo

/** Package names alone do not identify the system hosts on ROMs where those hosts are absent. */
internal object SystemHostIdentity {
    /** Resolve current installation every time; a previously trusted UID may later be reused. */
    fun uid(context: Context, packageName: String): Int = runCatching {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        if (info.flags and systemFlags != 0) info.uid else -1
    }.getOrDefault(-1)
}
