package me.hyperpods.bridge.ui

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import me.hyperpods.bridge.BuildConfig
import java.io.File

class UpdateFileProvider : FileProvider()

internal data class UpdateIdentity(
    val name: String,
    val debug: Boolean,
    val signers: Set<Signature>,
    val code: Long,
    val version: String,
)

internal object UpdatePackage {
    private fun PackageInfo.identity(): UpdateIdentity {
        val flags = applicationInfo?.flags ?: throw UpdateFailure(UpdateIssue.INVALID)
        return UpdateIdentity(packageName, flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            signingInfo?.apkContentsSigners?.toSet().orEmpty(), longVersionCode, versionName.orEmpty())
    }

    fun verify(installed: UpdateIdentity, archive: UpdateIdentity, version: String) {
        if (installed.name != BuildConfig.APPLICATION_ID || archive.name != installed.name)
            throw UpdateFailure(UpdateIssue.PACKAGE)
        if (installed.debug != BuildConfig.DEBUG || archive.debug != installed.debug)
            throw UpdateFailure(UpdateIssue.WRONG_CHANNEL)
        if (installed.signers.isEmpty() || archive.signers != installed.signers)
            throw UpdateFailure(UpdateIssue.SIGNATURE)
        if (archive.code <= installed.code || archive.version.substringBefore('+') != version)
            throw UpdateFailure(UpdateIssue.VERSION)
    }

    @Suppress("DEPRECATION")
    fun inspect(context: Context, apk: File, release: UpdateRelease) {
        val pm = context.packageManager
        // API 29 only calls collectCertificates when the legacy flag is also set.
        // Always compare the complete current signing set, never the rotation history.
        val legacy = if (Build.VERSION.SDK_INT == 29) PackageManager.GET_SIGNATURES else 0
        val archive = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES or legacy)
            ?: throw UpdateFailure(UpdateIssue.INVALID)
        val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        verify(installed.identity(), archive.identity(), release.version)
    }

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
