package me.hyperpods.bridge.head.comms

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import me.hyperpods.bridge.BuildConfig

/** Version-specific internal contracts. QQ RemoteInput also requires the pinned account guard. */
internal object HeadCommsProtocol {
    const val SERVICE = "me.hyperpods.bridge.head.comms.HeadCommsBridgeService"
    const val TOKEN = "me.hyperpods.head.reply_token"
    const val CAR_REPLY_READY = "me.hyperpods.head.car_reply_ready"
    const val REPLY_GUARD_ONLY = "me.hyperpods.head.reply_guard_only"
    const val REPLY_OPERATION = "me.hyperpods.head.reply_operation"
    const val CALL = 1
    const val MESSAGE = 2
    const val ACCEPT = 1
    const val REJECT = 2
    const val REPLY = 3
    const val SUBMITTED = 0
    const val CONFIRMED = 1
    const val FAILED = 2
    const val UNKNOWN = 3
    const val AUTH_ALLOWED = 0
    const val AUTH_APP_UNLOCK_REQUIRED = 1
    const val AUTH_UNAVAILABLE = 2
    const val AUTH_EXPIRED = 3
    const val AUTH_POLICY_DENIED = 4
    const val AUTH_TIMEOUT = 5
    const val AUTH_DIFFERENT_USER = 6
    const val AUTH_QQ_UNLOCK_REQUIRED = 7
    const val AUTH_GROUP_UNAVAILABLE = 8
    const val CAP_CALLS = 1
    const val CAP_REPLY = 2
    // Extra diagnostic capability: a dedicated text sender is installed, beyond a RemoteInput guard.
    const val CAP_DEDICATED_REPLY = 4
    // Diagnostic scope of CAP_CALLS: ordinary Flutter only; does not imply modern VoIPMP support.
    const val CAP_ORDINARY_CALLS = 8
    // Separate from ordinary calls; readiness also requires this connection's completed native state.
    const val CAP_MODERN_CALLS = 16
    const val CAP_PAGE_REPLY = 32
    const val PAGE_REPLY_CAPABILITIES = CAP_REPLY or CAP_DEDICATED_REPLY or CAP_PAGE_REPLY
    const val PAGE_REPLY_CONTRACT = "page_reply_contract"
    fun validPageMetadata(label: String, simSlot: Int): Boolean =
        label.isNotBlank() && label.length <= 256 && simSlot >= 0 &&
            label.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
    val versions = mapOf("com.tencent.mm" to ("8.0.77" to 3160L),
        "com.tencent.mobileqq" to ("9.3.55" to 15900L), "com.android.mms" to ("18.0.0.40" to 180000040L))

    fun supported(context: Context, pkg: String): Boolean = runCatching {
        val expected = versions[pkg] ?: return false
        val actual = context.packageManager.getPackageInfo(pkg, 0)
        actual.versionName == expected.first && actual.longVersionCode == expected.second
    }.getOrDefault(false)

    fun supported(pkg: String, info: android.content.pm.PackageInfo): Boolean {
        val expected = versions[pkg] ?: return false
        return info.versionName == expected.first && info.longVersionCode == expected.second
    }

    fun checkHost(context: Context, pkg: String) {
        require(pkg in versions && supported(context, pkg)) { "Unsupported communications host" }
        val uid = Binder.getCallingUid()
        require(context.packageManager.getApplicationInfo(pkg, 0).uid == uid &&
            context.packageManager.getPackagesForUid(uid)?.contains(pkg) == true) { "Host UID required" }
    }

    fun appSigners(context: Context): Set<String> = context.packageManager
        .getPackageInfo(BuildConfig.APPLICATION_ID, PackageManager.GET_SIGNING_CERTIFICATES)
        .signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()

    fun checkApp(context: Context, expectedSigners: Set<String>) {
        require(context.packageManager.getApplicationInfo(BuildConfig.APPLICATION_ID, 0).uid == Binder.getCallingUid() &&
            expectedSigners.isNotEmpty() && appSigners(context) == expectedSigners) { "HyperPods signing identity required" }
    }
}
