package me.hyperpods.bridge.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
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
}
