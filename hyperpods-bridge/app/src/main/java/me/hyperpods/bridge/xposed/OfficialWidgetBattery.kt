package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.protocol.BatteryFeedContract
import me.hyperpods.bridge.protocol.DeviceSupportChannel
import me.hyperpods.bridge.protocol.OfficialHeadsetLevel
import me.hyperpods.bridge.protocol.WidgetBatteryFreshness
import java.util.concurrent.ConcurrentHashMap

/**
 * 手机管家「设备电量」真正读的是蓝牙进程里的 AdapterServiceBinder.getBatteryLevel。
 * AirPods 不报 HFP 电量，所以小组件一直是 -1。
 *
 * 这里只改这个方法的返回值，不写 metadata、不 connectGatt。别的设备原样返回。
 */
object OfficialWidgetBattery {

    private const val TAG = "HyperPods/OfficialBatt"
    private const val BINDER = "com.android.bluetooth.btservice.AdapterServiceBinder"

    private data class Slot(val level: Int, val at: Long, val support: DeviceSupportRegistry.Lease,
        val publication: DeviceSupportRegistry.FeedPublication?)

    private val slots = ConcurrentHashMap<String, Slot>()

    @Volatile private var receiverInstalled = false

    /** 钩子是否已装过（幂等闸：入口只会调一次，防御重复 hook 保留）。 */
    @Volatile private var installed = false
    @Volatile private var hookState = "not-run"

    /**
     * 唯一入口：`java_init.list` → [HyperPodsModule]（经典 XposedEntry 已于 2026-11-22 移除）。
     *
     * 2026-10-22 审查发现：本机 LSPosed 2.1.1 走 `java_init.list` → [HyperPodsModule]，
     * 经典入口从没跑过（模块日志里 `HyperPods/Xposed: L2CAP + A2DP/HFP + Xiaomi guard`
     * 一行都没有，而守卫自己的日志在）。这个钩子因此直接挂在本入口下，
     * 不再依赖任何第二条路径。
     */
    @Synchronized
    fun installWithClassLoader(packageName: String, classLoader: ClassLoader?) {
        if (!BluetoothHooks.isProfileHost(packageName)) {
            return
        }

        if (installed) return
        if (classLoader == null) {
            // 不置 installed：这个 classloader 拿不到就等下一次（Application.onCreate 之后通常就有）。
            XposedBridge.log(TAG + ": no classloader for " + packageName)
            return
        }
        // Mark installed only after the binder hook succeeds; failed classloader attempts must retry.
        if (!hookBinder(classLoader)) return
        installed = true
        scheduleReceiver()
    }

    // 蓝牙进程自己持有 BLUETOOTH_CONNECT；lint 看不见进程身份，只能在这里说明。
    @Suppress("MissingPermission")
    private fun hookBinder(classLoader: ClassLoader): Boolean {
        try {
            val source = XposedHelpers.findClass("android.content.AttributionSource", classLoader)
            XposedHelpers.findAndHookMethod(
                BINDER,
                classLoader,
                "getBatteryLevel",
                BluetoothDevice::class.java,
                source,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val device = param.args.getOrNull(0) as? BluetoothDevice ?: return
                        val ours = levelFor(device.address) ?: return
                        val current = param.result as? Int ?: -1
                        if (current in 0..100) return
                        param.result = ours
                        Log.i(TAG, "getBatteryLevel tail=" + device.address.takeLast(5) + " " + current + " -> " + ours)
                    }
                },
            )
            hookState = "hooked"
            val msg = "hooked AdapterServiceBinder.getBatteryLevel"
            XposedBridge.log(TAG + ": " + msg)
            Log.i(TAG, msg)
            return true
        } catch (t: Throwable) {
            hookState = "failed"
            val msg = "hook failed: " + t.javaClass.simpleName + " " + t.message
            XposedBridge.log(TAG + ": " + msg)
            Log.e(TAG, msg, t)
            return false
        }
    }

    private fun scheduleReceiver() {
        try {
            XposedHelpers.findAndHookMethod(
                "android.app.Application",
                null,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching {
                            val app = param.thisObject as? Context ?: return
                            register(app)
                        }.onFailure { Log.w(TAG, "Application.onCreate hook failed: ${it.javaClass.simpleName}") }
                    }
                },
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Application.onCreate hook failed", t)
        }
        val handler = try {
            Handler(Looper.getMainLooper())
        } catch (t: Throwable) {
            Log.e(TAG, "no main looper", t)
            null
        }
        currentApp()?.let { register(it) }
        if (handler != null) {
            for (delay in longArrayOf(1000, 3000, 8000)) {
                handler.postDelayed({ currentApp()?.let { register(it) } }, delay)
            }
        }
    }

    private fun currentApp(): Context? = try {
        val at = Class.forName("android.app.ActivityThread")
        at.getMethod("currentApplication").invoke(null) as? Context
    } catch (_: Throwable) {
        null
    }

    /** 守卫装完时日志已经通了，这时再登记接收器，失败也能看见。 */
    fun onProcessReady() {
        val msg = "process ready hook=" + hookState
        XposedBridge.log(TAG + ": " + msg)
        Log.i(TAG, msg)
        currentApp()?.let { register(it) }
        try {
            Handler(Looper.getMainLooper()).post {
                val app = currentApp()
                if (app != null) register(app) else XposedBridge.log(TAG + ": still no application")
            }
        } catch (t: Throwable) {
            XposedBridge.log(TAG + ": post failed: " + t.javaClass.simpleName)
        }
    }

    /** 快连 helper 起来时手里有蓝牙进程的 Context，比自己猜 Application 稳。 */
    fun attach(context: Context) {
        // com.xiaomi.bluetooth does not host AdapterServiceBinder; skip unused receiver registration.
        if (context.packageName == "com.xiaomi.bluetooth") return
        val msg = "attach hook=" + hookState + " pkg=" + context.packageName
        XposedBridge.log(TAG + ": " + msg)
        Log.i(TAG, msg)
        register(context)
    }

    private fun register(context: Context) {
        DeviceSupport.install(context)
        if (receiverInstalled) return
        synchronized(this) {
            if (receiverInstalled) return
            try {
                val app = context.applicationContext ?: context
                val filter = IntentFilter(BatteryFeedContract.ACTION)
                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(
                        receiver,
                        filter,
                        BatteryFeedContract.PERMISSION,
                        null,
                        Context.RECEIVER_EXPORTED,
                    )
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    app.registerReceiver(receiver, filter, BatteryFeedContract.PERMISSION, null)
                }
                receiverInstalled = true
                DeviceSupport.onChanged { slots.entries.removeAll { !DeviceSupport.isCurrentDisplay(it.value.support) } }
                val msg = "battery receiver in " + app.packageName
                XposedBridge.log(TAG + ": " + msg)
                Log.i(TAG, msg)
            } catch (t: Throwable) {
                XposedBridge.log(TAG + ": receiver failed: " + t)
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent?) {
            if (intent?.action != BatteryFeedContract.ACTION) return
            val address = intent.getStringExtra(BatteryFeedContract.EXTRA_ADDRESS)?.trim().orEmpty()
            if (address.isEmpty()) return
            val key = address.uppercase()
            if (intent.getBooleanExtra(BatteryFeedContract.EXTRA_CLEAR, false)) {
                val slot = slots[key]
                if (!DeviceSupport.matchesFeedClear(intent, key, slot?.support, slot?.publication)) return
                if (slot != null) slots.remove(key, slot)
                Log.i(TAG, "cleared " + address.takeLast(5))
                return
            }
            // 控制租约在 → 原路径；探针已让出 → 读数租约（型号 + 读数时刻，10 分钟）。
            val support = DeviceSupport.acceptDisplayFeed(intent, key) ?: return
            val left = intent.getIntExtra(BatteryFeedContract.EXTRA_LEFT, -1)
            val right = intent.getIntExtra(BatteryFeedContract.EXTRA_RIGHT, -1)
            val shown = OfficialHeadsetLevel.percent(left, right)
            val now = SystemClock.elapsedRealtime()
            // Older senders without the field retain their original receipt-time contract.
            val readingAt = intent.getLongExtra(BatteryFeedContract.EXTRA_READING_AT, now)
            if (shown !in 0..100 || !WidgetBatteryFreshness.isFresh(readingAt, now)) {
                if (slots.remove(key) != null) noteSlotsChanged(address, -1)
                return
            }
            val prev = slots[key]?.level
            slots[key] = Slot(shown, readingAt, support, DeviceSupport.feedPublication(intent))
            Log.i(TAG, "cached " + address.takeLast(5) + " L=" + left + " R=" + right + " shown=" + shown)
            if (prev != shown) noteSlotsChanged(address, shown)
        }
    }

    private fun levelFor(address: String?): Int? {
        if (address.isNullOrEmpty()) return null
        val slot = slots[address.uppercase()] ?: return null
        if (!DeviceSupport.isCurrentDisplay(slot.support) || !WidgetBatteryFreshness.isFresh(slot.at, SystemClock.elapsedRealtime())) {
            slots.remove(address.uppercase())
            return null
        }
        return slot.level
    }

    /**
     * 这里**不发** notifyChange：本对象跑在蓝牙进程（uid 1002），对手机管家的
     * `com.miui.securitycenter.widgetProvider` 没有通知权限，调了也只会被 ContentService 拒掉，
     * 而 catch 只打一行 Log.d —— 读日志的人会以为蓝牙侧也在驱动刷新（假通路）。
     *
     * 真正让桌面重查的是**手机管家进程**里那只接收器（见 SecurityCenterBatteryHook.notifyWidget）；
     * 本对象的数据是 `getBatteryLevel` 拉取式的，本来就不需要主动通知。
     */
    private fun noteSlotsChanged(address: String, shown: Int) {
        Log.i(TAG, "slot changed " + address.takeLast(5) + " shown=" + shown + " (refresh driven by securitycenter)")
    }
}
