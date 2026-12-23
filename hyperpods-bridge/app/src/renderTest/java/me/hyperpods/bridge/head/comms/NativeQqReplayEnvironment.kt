package me.hyperpods.bridge.head.comms

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import com.tencent.common.app.BaseApplicationImpl
import com.tencent.mobileqq.gesturelock.BaseGesturePWDUtil
import com.tencent.mobileqq.aio.input.edit.AIOEditText
import com.tencent.mobileqq.msf.core.NetConnInfoCenter
import com.tencent.qphone.base.util.QLog
import com.tencent.qqnt.replay.Patched
import de.robv.android.xposed.XposedBridge
import me.hyperpods.bridge.BuildConfig
import miui.security.ISecurityManager
import mqq.app.AppRuntime
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBinder
import java.time.Duration

/** Real candidate objects with fake host ABI and the existing system-security service shadow. */
internal class NativeQqReplayEnvironment(withAdapter: Boolean = false, runtimeHooksFirst: Boolean = false) {
    val app: Application = RuntimeEnvironment.getApplication()
    val context = object : ContextWrapper(app) { override fun getPackageName() = "com.tencent.mobileqq" }
    val owner = AppRuntime()
    val kernel get() = owner.kernel
    val runtime: NativeCommsRuntime
    val host: IHeadCommsHost
    val account: NativeQqAccount
    val authorization: NativeQqAuthorization
    val binding: NativeQqAccount.Binding
    val group get() = binding.nativeGroup as com.tencent.qqnt.kernel.nativeinterface.IKernelGroupService.CppProxy
    val nativeMsg get() = binding.nativeMsg as com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService.CppProxy
    var systemPass = true
    var systemPassQueries = 0

    init {
        XposedBridge.hooks.clear(); XposedBridge.logs.clear()
        Patched.`$redirector_` = null
        BaseApplicationImpl.owner = owner
        BaseGesturePWDUtil.mode = 20; BaseGesturePWDUtil.state = 0
        BaseGesturePWDUtil.locked = false; BaseGesturePWDUtil.foreground = true
        AIOEditText.limit = 4000; NetConnInfoCenter.seconds = 100L; QLog.recorded.clear()
        installPackage(BuildConfig.APPLICATION_ID, 12001, true)
        installPackage(context.packageName, 12002, false)
        ShadowBinder.setCallingUid(12001)
        HeadSecurityServiceShadow.security = Binder()
        ISecurityManager.Stub.expectedBinder = HeadSecurityServiceShadow.security
        ISecurityManager.Stub.service = object : ISecurityManager {
            override fun getApplicationAccessControlEnabled(packageName: String) = true
            override fun checkAccessControlPass(packageName: String, activityIntent: Intent?): Boolean {
                check(packageName == context.packageName && activityIntent == null)
                systemPassQueries++; return systemPass
            }
        }
        runtime = NativeCommsRuntime(context, javaClass.classLoader!!)
        runtime.capabilities = HeadCommsProtocol.CAP_REPLY
        host = field(runtime, "host")
        val connection: ServiceConnection = field(runtime, "connection")
        connection.onServiceConnected(ComponentName(app, HeadCommsBridgeService::class.java), object : IHeadCommsBridge.Stub() {
            override fun registerHost(packageName: String, host: IHeadCommsHost) = "qq-replay-connection"
            override fun available(connection: String, target: String, kind: Int, requiresUnlock: Boolean) = Unit
            override fun removed(connection: String, target: String) = Unit
            override fun unregisterHost(connection: String) = Unit
            override fun offerPageReply(connection: String, target: String, recipientLabel: String, simSlot: Int) = false
            override fun modernCallState(connection: String, phase: Int, reason: Int) = Unit
            override fun capabilities(connection: String, installedCapabilities: Int) = Unit
        })
        host.configure(Bundle().apply {
            putBoolean("enabled", true); putBoolean("notifications", true); putBoolean("messages_selected", true)
        })
        idle()
        if (withAdapter) {
            if (runtimeHooksFirst) runtime.hookNotifications()
            val adapter = NativeQqReplyAdapter(runtime)
            adapter.install()
            account = field(adapter, "account")
            authorization = field(adapter, "authorization")
            if (!runtimeHooksFirst) runtime.hookNotifications()
        } else {
            account = NativeQqAccount(runtime).also { it.install() }
            authorization = NativeQqAuthorization(runtime, account).also { it.install() }
        }
        binding = requireNotNull(account.capture(owner)) { "Fake QQ ABI cannot capture the original candidate binding" }
    }

    private fun installPackage(pkg: String, uid: Int, signed: Boolean) {
        val info = PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; this.uid = uid }
            HeadCommsProtocol.versions[pkg]?.let { (name, code) -> versionName = name; setLongVersionCode(code) }
            if (signed) signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("00112233"))) }
        }
        shadowOf(app.packageManager).installPackage(info)
    }

    fun target(id: String): NativeCommsRuntime.Target? = targets()[id]
    private fun targets(): Map<String, NativeCommsRuntime.Target> = field(runtime, "targets")
    fun idle() { shadowOf(Looper.getMainLooper()).idle() }
    fun advance(milliseconds: Long) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds)) }
    fun close() {
        targets().keys.toList().forEach(runtime::remove)
        idle()
        runtime.main.removeCallbacksAndMessages(null)
        XposedBridge.hooks.clear(); XposedBridge.logs.clear()
        ShadowBinder.reset(); HeadSecurityServiceShadow.resetSecurity()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(instance: Any, name: String): T = instance.javaClass.getDeclaredField(name).let {
        it.isAccessible = true; it.get(instance) as T
    }
}
