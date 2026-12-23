package me.hyperpods.bridge.head.voice

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import me.hyperpods.bridge.BuildConfig

internal object HeadVoiceProtocol {
    const val HOST = "com.miui.voiceassist"
    const val VERSION = "8.2.65.4714"
    const val VERSION_CODE = 508002065L
    const val SERVICE = "me.hyperpods.bridge.head.voice.HeadVoiceBridgeService"
    const val SPEECH_FINISHED = 1
    const val RECOGNITION = 2
    const val INTERRUPTED = 3
    const val LISTENING_STARTED = 4
    const val MAX_TEXT = 4000

    fun hostReason(context: Context): String? = runCatching {
        val info = context.packageManager.getPackageInfo(HOST, 0)
        if (info.longVersionCode == VERSION_CODE && info.versionName == VERSION) null
        else "小爱 ${info.versionName ?: "未知版本"} 尚未适配；当前支持 $VERSION"
    }.getOrElse { "未安装原生小爱" }

    fun checkHost(context: Context) {
        val uid = Binder.getCallingUid()
        require(context.packageManager.getApplicationInfo(HOST, 0).uid == uid) { "XiaoAI UID required" }
        require(context.packageManager.getPackagesForUid(uid)?.contains(HOST) == true) { "XiaoAI package required" }
        require(hostReason(context) == null) { "Unsupported XiaoAI version" }
    }

    /** Pin the signing identity of the module package loaded into this process. */
    fun appSigners(context: Context): Set<String> {
        val info = context.packageManager.getPackageInfo(BuildConfig.APPLICATION_ID, PackageManager.GET_SIGNING_CERTIFICATES)
        return info.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
    }

    fun checkApp(context: Context, expectedSigners: Set<String>) {
        val uid = Binder.getCallingUid()
        require(context.packageManager.getApplicationInfo(BuildConfig.APPLICATION_ID, 0).uid == uid) { "HyperPods UID required" }
        require(expectedSigners.isNotEmpty() && appSigners(context) == expectedSigners) { "HyperPods signing identity changed" }
    }
}
