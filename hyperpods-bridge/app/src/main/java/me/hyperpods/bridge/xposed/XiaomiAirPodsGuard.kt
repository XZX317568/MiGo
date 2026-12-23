package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothSocket
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal Xiaomi interference guard for HyperPods.
 *
 * LibrePods **Xiaomi Fix** is NOT a good full port here:
 * - It turns off Xiaomi's AirPods adapter / AirCore so **LibrePods** owns everything.
 * - HyperPods still relies on **system HFP** for 「手机信号」and system Settings UI.
 * - Disabling `AIRPODS_ADAPTER_JAR_ENABLE` / blocking AirCore HFP handlers causes
 *   「已连接但无手机信号」on HyperOS.
 *
 * We block competing AACP connects only for a live lease or a verified target being connected.
 * Unknown targets, disconnects, HFP and feature flags retain native behavior. The separate
 * fast-connect repair only selects the native dialog and replays real profile state.
 */
object XiaomiAirPodsGuard {

    private const val TAG = "HyperPods/XiaomiGuard"

    private val classLoaderWatched = AtomicBoolean(false)
    private val socketHookInstalled = AtomicBoolean(false)
    private val hookedKeys = Collections.synchronizedSet(mutableSetOf<String>())

    /** 「vendor 抢 AACP」被拦的累计次数（见 [noteBlockedAacpSocket]）。 */
    private val blockedAacpCount = java.util.concurrent.atomic.AtomicLong(0)
    /** 上一次「汇总行」的时间（uptime）；0 = 还没打过汇总。 */
    private val blockedAacpSummaryAt = java.util.concurrent.atomic.AtomicLong(0)
    private const val BLOCKED_AACP_SUMMARY_MS = 60_000L

    fun install(packageName: String, classLoader: ClassLoader) {
        log("AACP guard + native fast-connect presentation (no feature-flag / HFP kill) in $packageName")
        // AdapterServiceBinder.getBatteryLevel 仅存在于 AOSP 蓝牙主进程，不在 com.xiaomi.bluetooth 中。
        if (BluetoothHooks.isProfileHost(packageName)) {
            OfficialWidgetBattery.onProcessReady()
        }
        try {
            hookControlSocket(packageName)
            // 弹窗由插件服务用显式 Intent 直接拉起 Activity，helper 方法拦不住 ——
            // 现在两层兜住：ContextImpl.startActivity*（前移点，Service 的 Context 路径）
            // + Activity 层 onCreate/onResume finish（兜底）。传进程 ClassLoader 才能反射到 @hide 类。
            FastConnectSheetGuard.install(classLoader)
            // HFP stays owned by the system. Popup suppression does not veto profile requests.
            if (classLoaderWatched.compareAndSet(false, true)) {
                watchClassLoads()
            }
            // Opportunistic: if AirCore classes already loaded under this CL.
            for (cn in listOf(
                "com.android.bluetooth.ble.app.airpods.AirCoreManager",
                "com.xiaomi.bluetooth.airpods.AirCoreManager",
                NativeFastConnectRepair.HELPER,
                NativeFastConnectBatteryDisplay.MODEL,
                NativeIslandArt.HOST,
                NativeFastConnectBatteryDisplay.CONTROLLER
            )) {
                try {
                    onClassLoaded(XposedHelpers.findClass(cn, classLoader))
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            log("install failed: $t")
        }
    }

    private fun hookControlSocket(packageName: String) {
        if (!socketHookInstalled.compareAndSet(false, true)) return
        try {
            XposedHelpers.findAndHookMethod(BluetoothSocket::class.java, "connect", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val type = runCatching { XposedHelpers.getIntField(param.thisObject, "mType") }.getOrNull() ?: return
                    val port = runCatching { XposedHelpers.getIntField(param.thisObject, "mPort") }.getOrNull() ?: return
                    val address = runCatching { (param.thisObject as? BluetoothSocket)?.remoteDevice?.address }.getOrNull()
                    if (!blocksVendorAacpSocket(packageName, type, port, address, DeviceSupport::ownsAacpChannel)) return
                    // Let the vendor's existing IOException cleanup run. Returning success
                    // here would hand AirCore a socket that was never connected.
                    noteBlockedAacpSocket(packageName, type, port)
                    param.throwable = IOException("AACP control channel is managed by HyperPods")
                }
            })
            log("BluetoothSocket.connect AACP guard installed in $packageName")
        } catch (t: Throwable) {
            socketHookInstalled.set(false)
            log("socket guard failed: ${t.message}")
        }
    }

    private fun watchClassLoads() {
        try {
            XposedHelpers.findAndHookMethod(
                ClassLoader::class.java,
                "loadClass",
                String::class.java,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val name = param.args[0] as? String ?: return
                        if (!isTarget(name)) return
                        val cls = param.result as? Class<*> ?: return
                        onClassLoaded(cls)
                    }
                }
            )
        } catch (_: Throwable) {
            try {
                XposedHelpers.findAndHookMethod(
                    ClassLoader::class.java,
                    "loadClass",
                    String::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val name = param.args[0] as? String ?: return
                            if (!isTarget(name)) return
                            val cls = param.result as? Class<*> ?: return
                            onClassLoaded(cls)
                        }
                    }
                )
            } catch (t: Throwable) {
                log("ClassLoader watch failed: ${t.message}")
            }
        }
    }

    private fun isTarget(name: String): Boolean {
        val simple = name.substringAfterLast('.')
        return simple == "AirCoreManager" ||
            name == NativeFastConnectRepair.HELPER ||
            name == NativeFastConnectBatteryDisplay.MODEL ||
            name == NativeIslandArt.HOST ||
            name == NativeFastConnectBatteryDisplay.CONTROLLER ||
            name == FastConnectFalseFailGuard.CONTROLLER ||
            name.contains("AirCoreManager")
    }

    private fun onClassLoaded(clazz: Class<*>) {
        val key = "class:${clazz.name}@${System.identityHashCode(clazz.classLoader)}"
        if (!hookedKeys.add(key)) return
        val simple = clazz.simpleName
        when {
            clazz.name == NativeIslandArt.HOST -> {
                runCatching { NativePeerIsland.install(clazz) }
                    .onFailure { log("peer island hook failed: ${it.message}") }
                try {
                    NativeIslandArt.install(clazz)
                } catch (t: Throwable) {
                    hookedKeys.remove(key)
                    log("native island art hook failed: ${t.message}")
                }
            }
            clazz.name == NativeFastConnectBatteryDisplay.MODEL ||
                clazz.name == NativeFastConnectBatteryDisplay.CONTROLLER -> {
                try {
                    NativeFastConnectBatteryDisplay.install(clazz)
                } catch (t: Throwable) {
                    hookedKeys.remove(key)
                    log("native sheet battery display hook failed: ${t.message}")
                }
                if (clazz.name == NativeFastConnectBatteryDisplay.CONTROLLER) {
                    // 与电量显示分开装：一条失败不能让另一条失效。
                    try {
                        FastConnectFalseFailGuard.install(clazz)
                    } catch (t: Throwable) {
                        log("false-fail guard failed: ${t.message}")
                    }
                }
            }
            clazz.name == NativeFastConnectRepair.HELPER -> {
                try {
                    NativeFastConnectRepair.install(clazz)
                } catch (t: Throwable) {
                    hookedKeys.remove(key)
                    log("native fast-connect repair failed: ${t.message}")
                }
            }
            simple.contains("AirCoreManager") || clazz.name.contains("AirCoreManager") -> {
                // Disconnect messages also clean up vendor profile state. Leave them
                // intact; the socket hook prevents competing AACP channels at creation.
            }
            // Port-only vendor messages cannot identify a remote accessory. Let the host run;
            // BluetoothSocket.connect is the address-aware interception point.
        }
    }

    /**
     * 「vendor 想开 AACP 通道、被我们拦下」的日志：**第一次打完整堆栈，之后每分钟最多一行汇总**。
     *
     * 为什么（2026-10-18）：这条在真机上会反复触发（vendor 的 AirCore 隔一阵就试一次），
     * 逐条打完整调用栈一晚上能刷出几千行，把真正有用的证据挤掉（OI-K38 同类教训）。
     * 但只打一行又会丢掉"首次是谁、从哪个线程戳的"—— 所以保留首次的完整堆栈，后续只留计数。
     * **判定逻辑（[blocksVendorAacpSocket] + 抛 IOException）一字未动，本函数只负责日志。**
     */
    private fun noteBlockedAacpSocket(packageName: String, type: Int, port: Int) {
        val n = blockedAacpCount.incrementAndGet()
        val now = android.os.SystemClock.elapsedRealtime()
        if (n == 1L) {
            // 首次必须带完整堆栈：这是唯一能回答"谁在什么时机抢 AACP"的证据。
            log(
                "blocked vendor AACP socket in $packageName type=$type port=$port\n" +
                    Throwable().stackTraceToString()
            )
            blockedAacpSummaryAt.set(now)
            return
        }
        val last = blockedAacpSummaryAt.get()
        if (last != 0L && now - last < BLOCKED_AACP_SUMMARY_MS) return
        if (!blockedAacpSummaryAt.compareAndSet(last, now)) return
        // 之后只允许一行（只走 Log.i 一条；不再走 XposedBridge.log 的第二条），带累计次数。
        Log.i(TAG, "blocked vendor AACP socket in $packageName ×$n 次（累计；首次已打完整堆栈）")
    }

    private fun log(msg: String) {
        XposedBridge.log("$TAG: $msg")
        Log.i(TAG, msg)
    }
}
