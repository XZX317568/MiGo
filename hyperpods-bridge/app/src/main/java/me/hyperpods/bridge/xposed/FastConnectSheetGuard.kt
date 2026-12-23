package me.hyperpods.bridge.xposed

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 快连弹窗的最后一道闸：**在拉起 Activity 的调用点前移拦截 + Activity 本身兜底**。
 *
 * 2026-10-18 sheet1：弹窗由 `com.xiaomi.bluetooth` 主进程里某个**插件服务**用显式 Intent
 * （action `com.android.bluetooth.FAST_CONNECT_DEVICE_AIRPODS`）直接 startActivity，
 * 绕过了我们原先挂的 `showFastConnectDialog` / `startConnectActivity` 两个 helper 方法。
 *
 * 2026-10-18 晚（本版）：真机日志进一步显示调用方是 **Service 的 Context**
 * （`HookStartActivity: className=…MiuiFastConnectActivity` + `caller=com.xiaomi.bluetooth`，
 * 走的是 `ContextImpl.startActivity`）—— 没有 Activity 参与，于是上一版只挂
 * `Activity.startActivity*` 的那一层**根本不会被经过**，弹窗仍然按期出现。现在三层并挂：
 *  1. `ContextImpl.startActivity / startActivityAsUser`（真正的前移点：Service 的 Context 拉起）；
 *  2. `Activity.startActivity*`（覆盖"由某个 Activity 代为拉起"的路径）；
 *  3. `Activity.onCreate/onResume` 发现自己是它 → 立刻 `finish()`（兜住任何漏网路径）。
 * 每一层单独 try/catch：挂不上打一行 `sheet-hook=miss <api>`，**绝不静默**；挂上打 `sheet-hook=ok`。
 *
 * 普通连接提示何时拦（与 NativeFastConnectRepair 同一条纯策略，见 [FastConnectInterruptionPolicy.shouldSuppressSheet]）：
 * **正在放声音**、**本进程知道耳机还连着**、或**刚刚（10 秒内）把音频让给对端**。
 * 后两条是本次"去竞态"的改动：
 *  - 连着与否改用 [BluetoothA2dpBridge.localProfilesUp]（本进程收到的 A2DP/HFP 广播事实），
 *    不再读适配器的全局状态 —— 真机那次"让出音频"时 A2DP 明明还连着，全局状态来不及反映；
 *  - "让出"改用 [BluetoothA2dpBridge.peerHoldsAudioRecently] 的 10 秒锐窗口：
 *    10 分钟 TTL 的 peerHoldsAudioActive() 只留给 A2DP 重连看门狗，拿它当弹窗判据会把
 *    让出之后用户真正需要的开盖弹窗一起吞掉。
 * 三项全未知 → 不拦：真没连上时的开盖弹窗必须照旧出现。
 * 主动开盖另走一次性展示授权：已验证身份可在媒体播放中查看电量，未验证仍保护播放；
 * 两种授权都保护通话，并且都不能授权自动连接或抢音频。
 *
 * 残留风险（如实记录，不声称"竞态已消除"）：如果"让出"发生在本进程还没收到任何 profile
 * 状态广播之前（进程刚起、或广播被系统延迟/丢弃），localProfilesUp 仍是未知 = false，
 * 这一拍仍可能漏过；Activity 层 finish 兜底仍然是最后一道网。
 */
internal object FastConnectSheetGuard {
    private const val TAG = "HyperPods/SheetGuard"
    private const val ACTIVITY = "com.android.bluetooth.ble.app.fastconnect.MiuiFastConnectActivity"
    /** 拦下时每层各自 60 秒一行的节流窗（真机取证靠它证明"哪一层"生效，互不顶掉）。 */
    private const val LOG_THROTTLE_MS = 60_000L
    private val installed = AtomicBoolean(false)
    private val lastLogAt = ConcurrentHashMap<String, Long>()

    fun install(classLoader: ClassLoader? = null) {
        if (!installed.compareAndSet(false, true)) return
        try {
            installActivityLayer()
            // 前移的拦截点：Service 的 Context 用显式 Intent 拉起 Activity 时只经过这里。
            installContextLayer(classLoader)
            Log.i(TAG, "fast-connect sheet guard installed (activity+context)")
        } catch (t: Throwable) {
            // 2026-10-20 审查 S3：**必须把幂等闸复位**，否则一次偶发失败（类还没加载、
            // Activity 还没初始化…）就把这个进程的守卫**永久**判死，而且只留一行
            // "install failed" —— 属于本项目的静默失效族。
            // 正确写法在同仓 BluetoothA2dpBridge.kt:501（localStateRecorderInstalled.set(false)）。
            // 复位之后下一次调用（Activity 重建时会再进）能重新尝试。
            installed.set(false)
            Log.i(TAG, "sheet guard install failed: ${t.javaClass.simpleName}（闸已复位，下次可重试）")
        }
    }

    /** 第二层：由某个 Activity 代为 `startActivity` 的情况（sheet1 起就在，保留）。 */
    private fun installActivityLayer() {
        for (name in listOf("startActivity", "startActivityForResult")) {
            try {
                val unhooks = XposedBridge.hookAllMethods(Activity::class.java, name, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        runCatching {
                            if (!isSheetLaunch(param.args.firstOrNull() as? Intent)) return
                            val context = param.thisObject as? Context ?: return
                            DeviceSupport.install(context)
                            val address = DeviceSupport.address(param.args.firstOrNull() as? Intent)
                            val disabled = LidPopupSetting.suppressKnownTarget(context, address)
                            if (!disabled && !DeviceSupport.isActive(address)) return
                            if (!disabled && !suppressNow(context)) {
                                LidSheetPresentation.authorizeLaunch(param.args.firstOrNull() as? Intent ?: return)
                                return
                            }
                            param.result = null
                            logThrottled("activity", "sheet Activity.$name suppressed")
                        }.onFailure { Log.w(TAG, "Activity.$name guard failed: ${it.javaClass.simpleName}") }
                    }
                })
                if (unhooks.isEmpty()) {
                    Log.i(TAG, "sheet-hook=miss Activity.$name")
                } else {
                    Log.i(TAG, "sheet-hook=ok Activity.$name (${unhooks.size})")
                }
            } catch (t: Throwable) {
                Log.i(TAG, "sheet-hook=miss Activity.$name (${t.javaClass.simpleName})")
            }
        }
        try {
            XposedBridge.hookAllMethods(Activity::class.java, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = finishIfSuppressed(param)
            })
            XposedBridge.hookAllMethods(Activity::class.java, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = finishIfSuppressed(param)
            })
            Log.i(TAG, "sheet-hook=ok Activity.onCreate/onResume (finish backstop)")
        } catch (t: Throwable) {
            Log.i(TAG, "sheet-hook=miss Activity.onCreate/onResume (${t.javaClass.simpleName})")
        }
    }

    /**
     * 第一层（本版新增）：`ContextImpl.startActivity / startActivityAsUser`。
     *
     * `ContextImpl` 是 @hide 类，编译期拿不到类型 → 用字符串 + 调用方 ClassLoader 反射找。
     * 四个 overload 逐个 try/catch：不同 ROM / Android 版本可能只保留其中一部分，
     * 挂不上各打一行 `sheet-hook=miss …`（不静默）；Activity 层的兜底仍然在。
     */
    private fun installContextLayer(classLoader: ClassLoader?) {
        val contextImpl = try {
            XposedHelpers.findClass("android.app.ContextImpl", classLoader)
        } catch (t: Throwable) {
            // 类都找不到：两个方法名各打一行 miss —— 让人一眼看出这层没装上，别以为拦截生效了。
            val why = t.javaClass.simpleName
            Log.i(TAG, "sheet-hook=miss ContextImpl.startActivity (class not found: $why)")
            Log.i(TAG, "sheet-hook=miss ContextImpl.startActivityAsUser (class not found: $why)")
            return
        }
        hookContextStart(contextImpl, "startActivity", arrayOf<Class<*>>(Intent::class.java))
        hookContextStart(contextImpl, "startActivity", arrayOf<Class<*>>(Intent::class.java, Bundle::class.java))
        hookContextStart(
            contextImpl,
            "startActivityAsUser",
            arrayOf<Class<*>>(Intent::class.java, UserHandle::class.java)
        )
        hookContextStart(
            contextImpl,
            "startActivityAsUser",
            arrayOf<Class<*>>(Intent::class.java, Bundle::class.java, UserHandle::class.java)
        )
    }

    private fun hookContextStart(clazz: Class<*>, name: String, types: Array<Class<*>>) {
        val signature = types.joinToString(", ") { it.simpleName }
        try {
            XposedHelpers.findAndHookMethod(clazz, name, *types, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!isSheetLaunch(param.args.firstOrNull() as? Intent)) return
                        // ContextImpl 继承 Context：thisObject 可以直接当 Context 用（取 AudioManager）。
                        val context = param.thisObject as? Context ?: return
                        DeviceSupport.install(context)
                        val address = DeviceSupport.address(param.args.firstOrNull() as? Intent)
                        val disabled = LidPopupSetting.suppressKnownTarget(context, address)
                        if (!disabled && !DeviceSupport.isActive(address)) return
                        if (!disabled && !suppressNow(context)) {
                            LidSheetPresentation.authorizeLaunch(param.args.firstOrNull() as? Intent ?: return)
                            return
                        }
                        param.result = null
                        logThrottled("context", "sheet ContextImpl.$name suppressed")
                    }.onFailure { Log.w(TAG, "ContextImpl.$name guard failed: ${it.javaClass.simpleName}") }
                }
            })
            Log.i(TAG, "sheet-hook=ok ContextImpl.$name ($signature)")
        } catch (t: Throwable) {
            Log.i(TAG, "sheet-hook=miss ContextImpl.$name ($signature) (${t.javaClass.simpleName})")
        }
    }

    /** 精确匹配那个 Activity 的显式 Intent；别的 startActivity 一概不碰（零额外开销）。 */
    private fun isSheetLaunch(intent: Intent?): Boolean =
        intent?.component?.className == ACTIVITY

    private fun finishIfSuppressed(param: XC_MethodHook.MethodHookParam) {
        runCatching {
            val activity = param.thisObject as? Activity ?: return
            if (!activity.javaClass.name.endsWith("MiuiFastConnectActivity")) return
            DeviceSupport.install(activity)
            val address = DeviceSupport.address(activity.intent)
            val disabled = LidPopupSetting.suppressKnownTarget(activity, address)
            if (!disabled && !DeviceSupport.isActive(address)) return
            val grant = XposedHelpers.getAdditionalInstanceField(activity, "hyperpods.lidPresentation") as? LidSheetPresentation.Grant ?:
                LidSheetPresentation.consume(activity.intent).also {
                    if (it != null) XposedHelpers.setAdditionalInstanceField(activity, "hyperpods.lidPresentation", it)
                }
            // A stored grant belongs to this Activity only and survives its onCreate -> onResume.
            // Recheck presentation conditions on arrival/resume; both authorized and ordinary
            // launches must close if a call started after launch.
            val suppressed = if (disabled || !LidPopupSetting.enabled(activity)) true else if (grant != null) {
                NativeFastConnectRepair.openingBlockReason(activity, grant.verified) != null
            } else suppressNow(activity)
            if (!suppressed) return
            runCatching { activity.finish() }
            logThrottled("finish", "sheet activity finished on arrival")
        }.onFailure { Log.w(TAG, "finishIfSuppressed failed: ${it.javaClass.simpleName}") }
    }

    /**
     * 这一刻该不该拦。三个入参都是**本进程能直接看到的事实**，任何一项取不到都按 false 处理。
     *  - 播放或通话中：[NativeFastConnectRepair.playbackOrCall]；
     *  - 已知连着：[BluetoothA2dpBridge.localProfilesUp]（本进程广播记录；无记录 = false）；
     *  - 刚让出：[BluetoothA2dpBridge.peerHoldsAudioRecently]（10 秒锐窗口）。
     */
    internal fun suppressNow(context: Context?): Boolean {
        if (!LidPopupSetting.enabled(context)) return true
        if (context == null) return true
        if (LidSheetPresentation.active()) {
            return NativeFastConnectRepair.openingBlockReason(context, LidSheetPresentation.verified()) != null
        }
        val playbackOrCall = NativeFastConnectRepair.playbackOrCall(context)
        val profilesConnected = BluetoothA2dpBridge.localProfilesUp()
        val peerHoldsRecent = BluetoothA2dpBridge.peerHoldsAudioRecently()
        val suppress = FastConnectInterruptionPolicy.shouldSuppressSheet(
            playbackOrCall,
            profilesConnected,
            peerHoldsRecent
        )
        if (suppress) {
            // 真机取证：记录是哪条判据成立（三项全 false 时不会走到这里）。
            logThrottled(
                "facts",
                "sheet suppressed playbackOrCall=$playbackOrCall profiles=$profilesConnected peerRecent=$peerHoldsRecent"
            )
        }
        return suppress
    }

    /** 按 layer 分别节流：每层都有自己的时间戳，一层刷屏不会把另一层的证据顶掉。 */
    private fun logThrottled(layer: String, what: String) {
        val now = SystemClock.elapsedRealtime()
        val last = lastLogAt[layer] ?: 0L
        if (last != 0L && now - last < LOG_THROTTLE_MS) return
        lastLogAt[layer] = now
        Log.i(TAG, what)
    }
}
