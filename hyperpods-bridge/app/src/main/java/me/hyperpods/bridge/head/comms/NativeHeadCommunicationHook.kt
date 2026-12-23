package me.hyperpods.bridge.head.comms

import android.app.Application
import android.content.Context
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean

/** Both entrypoints call this; exact-version hooks are installed once per relevant host process. */
object NativeHeadCommunicationHook {
    private val installed = AtomicBoolean(false)
    private val initialized = AtomicBoolean(false)
    @JvmStatic fun install(packageName: String, classLoader: ClassLoader) {
        if (packageName !in HeadCommsProtocol.versions || !installed.compareAndSet(false, true)) return
        fun attach(context: Context) {
            val process = Application.getProcessName()
            val relevant = when (packageName) {
                "com.tencent.mobileqq" -> process == packageName || process == "$packageName:video"
                else -> process == packageName
            }
            if (!relevant || !initialized.compareAndSet(false, true)) return
            if (!HeadCommsProtocol.supported(context, packageName)) {
                XposedBridge.log("HyperPods/HeadComms: version unsupported build=${BuildConfig.VERSION_NAME} process=$process")
                return
            }
            runCatching {
                val runtime = NativeCommsRuntime(context.applicationContext ?: context, classLoader)
                fun capability(bit: Int, install: () -> Unit) {
                    runCatching(install).onSuccess { runtime.capabilities = runtime.capabilities or bit }
                        .onFailure { XposedBridge.log("HyperPods/HeadComms: pinned capability unavailable ($bit) build=${BuildConfig.VERSION_NAME} process=$process") }
                }
                when (packageName) {
                    "com.android.mms" -> {
                        val sms = NativeSmsAdapter(runtime)
                        val ordinary = HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_DEDICATED_REPLY
                        capability(ordinary) { sms.install() }
                        if (runtime.capabilities and ordinary == ordinary)
                            capability(HeadCommsProtocol.CAP_PAGE_REPLY) { NativeSmsPageAdapter(runtime, sms).install() }
                    }
                    "com.tencent.mobileqq" -> {
                        // Call hooks remain unavailable: native AVActivity re-reads the global
                        // selected SessionInfo after launch, and NtrtcSession actions take only a peer UIN.
                        // See work/headgestures-comms/qq/CALL-CONTRACT-FINDINGS.md for the required proof.
                        if (process == packageName) capability(HeadCommsProtocol.CAP_REPLY) {
                            val guard = NativeQqReplyGuard(runtime)
                            guard.install()
                            if (guard.dedicatedReady) runtime.capabilities = runtime.capabilities or HeadCommsProtocol.CAP_DEDICATED_REPLY
                        }
                    }
                    "com.tencent.mm" -> {
                        val account = NativeWechatAccount(runtime)
                        account.install()
                        capability(HeadCommsProtocol.CAP_REPLY or HeadCommsProtocol.CAP_DEDICATED_REPLY) { NativeWechatReplyAdapter(runtime, account).install() }
                        capability(HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_ORDINARY_CALLS) {
                            NativeWechatOrdinaryCallAdapter(runtime, account).install()
                        }
                        // Loading and install acceptance never grant the modern call capability.
                        // The host starts only after configuration enables calls, then waits for
                        // the native session's READY state independently of ordinary call support.
                        runCatching {
                            val actual = context.packageManager.getPackageInfo(packageName, 0)
                            modernWechatHost(runtime, account, classLoader, ModernWechatInstallIdentity(
                                packageName, process, actual.versionName.orEmpty(), actual.longVersionCode
                            )).install()
                        }.onFailure {
                            runtime.reportModernCallState(ModernWechatNativeState.FAILED, 8)
                            XposedBridge.log("HyperPods/HeadComms: modern startup unavailable build=${BuildConfig.VERSION_NAME} process=$process")
                        }
                    }
                }
                runtime.hookNotifications()
                XposedBridge.log("HyperPods/HeadComms: hooks ready build=${BuildConfig.VERSION_NAME} process=$process capabilities=${runtime.capabilities}")
                runtime.bind()
            }.onFailure { XposedBridge.log("HyperPods/HeadComms: pinned host contract unavailable build=${BuildConfig.VERSION_NAME} process=$process") }
        }
        val app = runCatching { XposedHelpers.callStaticMethod(XposedHelpers.findClass("android.app.ActivityThread", null),
            "currentApplication") as? Application }.getOrNull()
        if (app != null) attach(app) else XposedHelpers.findAndHookMethod(Application::class.java, "attach", Context::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) { attach(param.args[0] as Context) }
            })
    }
}
