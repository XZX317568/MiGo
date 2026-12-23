package me.hyperpods.bridge.head.comms

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony

/** Installed-version and live-hook diagnostics; connection does not establish physical acceptance. */
object HeadCommunicationReadiness {
    data class AppStatus(
        val packageName: String,
        val installedVersion: String?,
        val versionCode: Long?,
        val replyReason: String,
        val callReason: String,
        val dedicatedAdapterReady: Boolean = false
    )

    fun apps(context: Context): List<AppStatus> {
        val sms = Telephony.Sms.getDefaultSmsPackage(context)
        return listOfNotNull("com.tencent.mm", "com.tencent.mobileqq", sms).distinct().map { pkg ->
            val info = try {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(pkg, 0)
            } catch (_: PackageManager.NameNotFoundException) { null }
            if (info == null) return@map AppStatus(pkg, null, null, "未安装或应用不可见", "未安装或应用不可见")
            val version = info.versionName.orEmpty()
            val supported = HeadCommsProtocol.supported(pkg, info)
            val replyHook = supported && HeadDedicatedComms.hasCapability(pkg, HeadCommsProtocol.CAP_REPLY)
            val dedicatedReplyHook = supported && HeadDedicatedComms.hasCapability(pkg,
                HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_DEDICATED_REPLY)
            val pageReplyHook = supported && HeadDedicatedComms.hasCapability(pkg, HeadCommsProtocol.PAGE_REPLY_CAPABILITIES)
            val callHook = supported && HeadDedicatedComms.hasCapability(pkg, HeadCommsProtocol.CAP_CALLS)
            val ordinaryCallHook = supported && HeadDedicatedComms.hasCapability(pkg,
                HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_ORDINARY_CALLS)
            val modernCallHook = supported && HeadDedicatedComms.modernCallsReady()
            val modernCallReason = if (modernCallHook)
                "现代语音／视频来电桥接已连接；实际接听／拒绝待验"
            else "现代通话路径未就绪：" + (HeadDedicatedComms.modernCallStatus()?.unavailableReason() ?: "原生适配未加载")
            val directReplyRestriction = if (dedicatedReplyHook)
                HeadSystemAppLock.read(pkg, info.applicationInfo?.uid ?: -1).reason else null
            val systemReplyNote = "；通知实际提供的快捷回复仍沿用应用原有验证"
            val unavailable = when {
                !supported -> "版本未核实，专用适配已暂停；通知提供的系统快捷回复仍可使用"
                !HeadDedicatedComms.connected(pkg) -> "专用桥接未连接；检查 LSPosed 作用域并在应用空闲时重载"
                else -> "此进程的专用接口未成功安装；需检查实际加载入口"
            }
            when (pkg) {
                "com.tencent.mm" -> AppStatus(pkg, version, info.longVersionCode,
                    if (directReplyRestriction != null) directReplyRestriction + systemReplyNote
                    else if (dedicatedReplyHook) "普通消息回复桥接已连接；以本条通知真实会话为准，实际发送待验" else unavailable,
                    if (ordinaryCallHook) "普通语音／视频来电桥接已连接；需原来电页面可操作，实际接听／拒绝待验；$modernCallReason"
                    else if (supported) "普通来电适配未加载：检查微信主进程与 LSPosed 作用域；$modernCallReason"
                    else unavailable,
                    dedicatedReplyHook || ordinaryCallHook || modernCallHook)
                "com.tencent.mobileqq" -> AppStatus(pkg, version, info.longVersionCode,
                    if (directReplyRestriction != null) directReplyRestriction + systemReplyNote
                    else if (dedicatedReplyHook) "QQ 专用文本回复已连接；缺少通知快捷回复时使用，原应用授权与实际发送待验"
                    else if (replyHook) "QQ 通知快捷回复校验已连接；专用文本回复接口未就绪，缺少快捷回复时仅播报"
                    else if (supported) "QQ 快捷回复校验未就绪；检查 LSPosed 作用域和 QQ 主进程加载，当前通知仅播报"
                    else "版本未核实，QQ 账号校验与口述回复已暂停；当前通知仅播报",
                    if (supported) "QQ 来电动作已暂停：原生延迟回调和通话引擎尚未验证来电代次绑定与旧动作撤销" else unavailable,
                    dedicatedReplyHook || callHook)
                else -> AppStatus(pkg, version, info.longVersionCode,
                    if (directReplyRestriction != null) directReplyRestriction + systemReplyNote
                    else if (dedicatedReplyHook) "定向回复已连接，普通短信发送待验；" +
                        (if (pageReplyHook) "私密短信可从新通知完成原应用验证后，在匹配会话主动发起口述，实际发送待验"
                        else "私密短信页面入口未就绪，需完整页面适配加载") + "；RCS／米信仅报告已提交"
                    else unavailable,
                    "短信应用不提供来电操作", dedicatedReplyHook)
            }
        }
    }
}
