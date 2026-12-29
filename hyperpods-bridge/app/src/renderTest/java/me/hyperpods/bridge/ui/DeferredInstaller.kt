package me.hyperpods.bridge.ui

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/** No installer or grant action is linked into the first release. */
internal object DeferredInstaller {
    fun authorized(context: Context) = context.packageManager.canRequestPackageInstalls()

    fun request(activity: Activity, apk: File, installTapped: Boolean) {
        val intent = if (!installTapped || !authorized(activity)) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", activity.packageName, null))
        } else {
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".updates", apk)
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        // Never offer an APK to an arbitrary third-party ACTION_VIEW handler.
        @Suppress("DEPRECATION")
        val handler = activity.packageManager.queryIntentActivities(intent,
            PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY)
            .firstOrNull { it.activityInfo?.exported == true &&
                it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
            ?.activityInfo ?: throw UpdateFailure(UpdateIssue.INSTALLER)
        intent.component = ComponentName(handler.packageName, handler.name)
        activity.startActivity(intent)
    }
}
