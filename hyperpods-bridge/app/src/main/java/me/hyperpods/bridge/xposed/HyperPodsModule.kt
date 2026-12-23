package me.hyperpods.bridge.xposed

import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam

class HyperPodsModule : XposedModule() {
    @Volatile private var currentProcess: String = ""

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        currentProcess = param.processName.orEmpty()
        Log.i(TAG, "loaded $currentProcess")
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        when (param.packageName) {
            "com.miui.voiceassist" -> me.hyperpods.bridge.head.voice.NativeHeadVoiceHook.install(
                param.packageName, param.defaultClassLoader)
            "com.tencent.mm" -> {
                val moduleApks = runCatching {
                    val info = moduleApplicationInfo
                    listOfNotNull(info.sourceDir) + info.splitSourceDirs.orEmpty()
                }.getOrDefault(emptyList())
                me.hyperpods.bridge.head.comms.ModernWechatLibrary.process.capture(moduleApks)
                me.hyperpods.bridge.head.comms.NativeHeadCommunicationHook.install(
                    param.packageName, param.defaultClassLoader)
            }
            "com.tencent.mobileqq", "com.android.mms" ->
                me.hyperpods.bridge.head.comms.NativeHeadCommunicationHook.install(
                    param.packageName, param.defaultClassLoader)
            // 手机管家「设备电量」：改 WidgetProvider.query 的返回值（耳机槽）。
            // 唯一入口 —— 经典 XposedEntry 已于 2026-11-22 移除，这里独揽全部宿主分发。
            // WidgetProvider 仅运行在 com.miui.securitycenter.remote，跳过主进程及 :ui/:cache 进程。
            "com.miui.securitycenter" -> {
                if (!HookProcessFilter.shouldHookSecurityCenter(currentProcess)) {
                    Log.d(TAG, "skip security center hook in process=$currentProcess")
                    return
                }
                try {
                    SecurityCenterBatteryHook.installWithClassLoader(param.defaultClassLoader)
                } catch (t: Throwable) {
                    Log.e(TAG, "security center battery hook failed", t)
                }
            }
            "com.android.settings" -> {
                if (!HookProcessFilter.shouldHookSettings(currentProcess)) {
                    Log.d(TAG, "skip settings hook in process=$currentProcess")
                    return
                }
                try {
                    SettingsInjector.installWithClassLoader(
                        param.packageName,
                        param.defaultClassLoader
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "inject failed", t)
                }
            }
            // 融合设备中心（小米互联）：接管原生耳机卡片的噪声三格；宿主这一版不再画
            // 那一段时，用宿主自己的格子补一行（不加浮动入口）。
            "com.milink.service" -> {
                if (!HookProcessFilter.shouldHookCirculate(currentProcess)) {
                    Log.d(TAG, "skip circulate hook in process=$currentProcess")
                    return
                }
                try {
                    CirculateInjector.install(param.defaultClassLoader)
                } catch (t: Throwable) {
                    Log.e(TAG, "circulate inject failed", t)
                }
            }
            "com.android.bluetooth", "com.google.android.bluetooth", "com.xiaomi.bluetooth" -> {
                // 官方「设备电量」读 AdapterServiceBinder.getBatteryLevel（仅存在于 AOSP 蓝牙主进程）。
                if (HookProcessFilter.shouldHookOfficialWidgetBattery(param.packageName, currentProcess)) {
                    try {
                        OfficialWidgetBattery.installWithClassLoader(
                            param.packageName,
                            param.defaultClassLoader
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "official widget battery failed", t)
                    }
                }
                Log.i(TAG, "bluetooth process=$currentProcess pkg=${param.packageName} — load native + A2DP bridge + Xiaomi guard")
                try {
                    if (BluetoothHooks.isProfileHost(param.packageName) &&
                        HookProcessFilter.shouldLoadBluetoothNative(param.packageName, currentProcess)
                    ) loadBluetoothNative(param)
                    else Log.i(TAG, "auxiliary Bluetooth process ($currentProcess) — native VendorID not applicable")
                } catch (t: Throwable) {
                    Log.e(TAG, "bluetooth native load failed", t)
                }
                try {
                    // libxposed API path — build a synthetic LoadPackageParam is not available;
                    // register bridge via Application context from ActivityThread.
                    BluetoothA2dpBridge.installFromModule()
                } catch (t: Throwable) {
                    Log.e(TAG, "A2DP bridge failed", t)
                }
                try {
                    XiaomiAirPodsGuard.install(param.packageName, param.defaultClassLoader)
                } catch (t: Throwable) {
                    Log.e(TAG, "Xiaomi AirPods guard failed", t)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun loadBluetoothNative(param: PackageLoadedParam) {
        if (!param.isFirstPackage) return
        val abi = android.os.Build.SUPPORTED_ABIS.first()
        val soName = "libl2c_fcr_hook.so"
        val candidates = buildList {
            try {
                val info = moduleApplicationInfo
                add("${info.sourceDir}!/lib/$abi/$soName")
                info.splitSourceDirs?.forEach { add("$it!/lib/$abi/$soName") }
            } catch (_: Throwable) {
            }
        }
        var loaded = false
        for (path in candidates) {
            try {
                System.load(path)
                Log.i(TAG, "loaded native from $path")
                loaded = true
                break
            } catch (t: Throwable) {
                Log.w(TAG, "load $path: ${t.message}")
            }
        }
        if (!loaded) {
            try {
                System.loadLibrary("l2c_fcr_hook")
                loaded = true
                Log.i(TAG, "loadLibrary OK")
            } catch (t: Throwable) {
                Log.e(TAG, "could not load $soName: ${t.message}")
            }
        }
        if (loaded) {
            // The single entry path owns authenticated preference and pause admission.
            val enable = runCatching { BluetoothHooks.readVendorPref() }.getOrNull()
            // Keep preference, installation and asynchronous provider recovery isolated.
            try {
                BluetoothHooks.applyVendorPreference(enable)
            } catch (t: Throwable) {
                Log.e(TAG, "setSdpHook($enable): ${t.javaClass.simpleName} ${t.message}")
            }
            try {
                // OI-C10（复核 M1）：真机生效的是**这条**入口（java_init.list → HyperPodsModule，
                // 也是唯一入口；经典 XposedEntry 已于 2026-11-22 移除）。
                BluetoothHooks.installVendorHookWithRetry()
                Log.i(TAG, "VendorID preference=$enable; native hook retry chain started")
            } catch (t: Throwable) {
                Log.e(TAG, "installVendorHookWithRetry: ${t.javaClass.simpleName} ${t.message}")
            }
            // prefs 读不到时再异步问一次 App 的只读 provider（OI-K26）。
            // 这条才是真机上生效的入口；它不依赖 native，所以上面失败也照常执行。
            try {
                BluetoothHooks.applyVendorPrefFromAppAsync(enable)
            } catch (t: Throwable) {
                Log.e(TAG, "applyVendorPrefFromAppAsync: ${t.javaClass.simpleName} ${t.message}")
            }
        }
    }

    companion object {
        private const val TAG = "HyperPods/Xposed"
    }
}
