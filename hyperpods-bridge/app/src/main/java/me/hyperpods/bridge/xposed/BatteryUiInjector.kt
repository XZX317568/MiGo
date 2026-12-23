package me.hyperpods.bridge.xposed

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.service.AirPodsControlService
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean


/**
 * HyperOS AirPods battery card only snaps to 10% steps (battery10…battery100 icons).
 * LibrePods/AACP reports precise 0–100%. This injector:
 *  1) Hooks [MiuiHeadsetBatteryAirPods.onBatteryChanged] after the system updates
 *  2) Overwrites left/right/case **TextViews** with precise percentages from HyperPods service
 *
 * Icons may stay on the nearest 10% drawable (system asset set); the **numbers** become exact.
 *
 * HyperOS 4 dropped every layout id the card used to expose, so the numbers are located by
 * the 左耳 / 右耳 / 充电盒 labels instead: whichever value view shares a label's column
 * belongs to that slot. Each owned column reflects the current snapshot: a precise percentage
 * when known, or "-" when that component no longer has a reading.
 */
object BatteryUiInjector {

    private const val TAG = "HyperPods/Battery"

    /** 充电位广播的签名级权限（挑刺第 15 轮）；声明见 AndroidManifest.xml。 */
    private const val CHARGING_PERMISSION = ModuleContract.CHARGING_STATE_PERMISSION

    /**
     * 官方 AirPods 电量卡**自己会画充电图标**，开关就在状态上下文里（离线反编译实测）：
     * `plugin.settings.java.tws.MiuiHeadsetBatteryAirPods$2.run()` 走
     * `JavaActivity.getAirPodsHeadsetStateContext().getChargingState()` 拿到三个字符串，
     * 再用 `"true".equals(charging[slot])` 决定 `updateBatteryIcon(level, id, charging)` 里的充电位，
     * 于是 UI 自己去选官方的 `batteryXX` / `batteryXX_charge` 图标。
     * HyperOS 4 上系统那份充电位恒为 0（AirCore 拿不到 AirPods 充电态），所以这里补上真实值，
     * **不自绘任何图形**。
     * 注意：AirPods 这一支的电量字段是**普通 int（0..100）**，不是基类 `MiuiHeadsetBattery`
     * 那种"低 7 位电量 + 第 8 位充电"的打包值（打包值会 >100 而被判为无效）。
     */
    private const val CHARGE_STR_TRUE = "true"
    private const val CHARGE_STR_FALSE = "false"
    private const val CLS_AIRPODS = HostAnchors.TWS_AIRPODS
    private const val CLS_AIRPODS_SINGLE = HostAnchors.TWS_AIRPODS_SINGLE
    /** 官方电量卡的状态上下文：`getChargingState()` 就是官方图标的充电开关来源。 */
    private const val CLS_STATE_CONTEXT = HostAnchors.HEADSET_STATE
    private const val CLS_BASE = HostAnchors.TWS_BASE
    private const val SERVICE_CLASS = "me.hyperpods.bridge.service.AirPodsControlService"
    private const val SERVICE_ACTION = "me.hyperpods.bridge.action.BIND_CONTROL"

    /** Slot indexes into the (left, right, case) triple. */
    private const val SLOT_LEFT = 0
    private const val SLOT_RIGHT = 1
    private const val SLOT_CASE = 2

    /** A value view further than this from every column label is not part of the card. */
    private const val LABEL_MATCH_TOLERANCE_PX = 200

    /** Re-assert shortly after a paint: the card repaints a few times while the page settles. */
    private const val REFILL_DELAY_MS = 200L
    // 页面状态、宿主重绘和 TextWatcher 修复正常路径；可见轮询只是低频恢复兜底。

    /** Compact status line every N safety polls (~150s). */
    private const val HEARTBEAT_TICKS = 30

    /** Do not rebuild the card more often than this, however chatty the repaint hooks are. */
    private const val APPLY_MIN_GAP_MS = 32L

    /** 同一句图标重画日志的最小间隔（宿主每拍把图标改回时，日志最多每 5 秒一行）。 */
    internal const val ICON_LOG_REPEAT_MS = 5_000L

    /** Re-binding a service that died is retried on this cooldown. */
    private const val REBIND_COOLDOWN_MS = 3000L

    private const val MAX_CONTROLLERS = 6

    /**
     * HyperOS 3 layouts use the plain ids, HyperOS 4 added a parallel "new*" id set.
     * Writing to ids that are not present in the inflated layout is a no-op.
     */
    private val LEFT_IDS = listOf(
        "batteryLeftInfo", "batteryleft", "leftBattery",
        "newBatteryLeftInfo", "newBatteryleft", "newLeftBattery"
    )
    private val RIGHT_IDS = listOf(
        "batteryRightInfo", "batteryright", "rightBattery",
        "newBatteryRightInfo", "newBatteryright", "newRightBattery"
    )
    private val CASE_IDS = listOf(
        "batteryBoxInfo", "batterybox", "newBatteryBoxInfo", "newBatterybox",
        // HyperOS 4 airpods layout: the placeholder TextView itself
        "textViewHeadsetBox"
    )

    /** Guard: our own re-render must not re-enter the battery hooks. */
    private val inRender = AtomicBoolean(false)
    private var lastOverlayLog: String? = null
    private var dumpedLabels = false
    private var loggedNotReady = false

    /**
     * 充电状态（由 App 通过广播送来，见 AirPodsControlService.ACTION_CHARGING_STATE）。
     * 只用来给官方图标的充电位赋值，不再自绘任何图形。
     */
    @Volatile private var chargingLeft = false
    @Volatile private var chargingRight = false
    @Volatile private var chargingCase = false
    /**
     * 最后一次收到充电位广播的单调时刻（0 = 从未收到）。
     *
     * 这三个布尔原来**只增不减**：控制服务/App 被杀之后不会再有广播，而断开时本该由
     * `chargingOrFalse` 发 false 的那一条也不会来了 —— 于是 `getChargingState()` 永远返回
     * "true"，宿主一直给电量画充电闪电。加时间戳，过期就回落 false。
     */
    @Volatile private var chargingAtMs = 0L
    private val chargingPresentation = ChargingPresentation()
    /** 状态上下文字段写不进去的名字（每个只记一次，别每拍刷屏）。 */
    private val chargingFieldFailures = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var chargingReceiverRegistered = false
    /** 注册失败的 (异常类型+消息) 只记一次：低频安全轮询也会重试。 */
    private val chargingReceiverFailures = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * 2026-10-20 审查 S3：接收器实例要**持有到字段**，否则 `releasePage` 里根本没法注销它。
     * 原来它是 `ensureChargingReceiver` 里的局部变量 —— 注册进系统的 Context 会强引用它，
     * 但页面释放路径拿不到它的引用，于是**每次进出页面都多挂一个**（本文件的
     * `releasePage` 里其它东西全都注销了，唯独漏了这一个）。
     */
    private var chargingReceiver: BroadcastReceiver? = null

    /** 注册充电接收器用的那个 Context —— 注销必须用**同一个**，不能拿 boundContext 碰运气。 */
    private var chargingReceiverContext: Context? = null
    private var lastChgBits: String? = null
    /** 已经交给官方渲染过的充电位，用于"充电状态一变就立刻重绘一次"。 */
    private var lastRenderedChg: String? = null
    private var chargeHookInstalled = false
    private var loggedNoStateCtx = false
    private var stateCtxRef: WeakReference<Any>? = null
    private var lastSkipReason: String? = null
    private var pollTicks = 0
    private var lastApplyAt: Long? = null
    private var lastRebindAt = 0L

    /** Every controller instance the hooks have seen: the live card may be a newer one. */
    private val controllers = ArrayList<WeakReference<Any>>()
    private val rootSupports = WeakHashMap<View, DeviceSupportRegistry.Lease>()
    private val controllerSupports = WeakHashMap<Any, DeviceSupportRegistry.Lease>()
    private val stateSupports = WeakHashMap<Any, DeviceSupportRegistry.Lease>()
    /** Exact previously-written context per controller; weak and usable only for clearing on hide. */
    private val nativeChargingContexts = WeakHashMap<Any, WeakReference<Any>>()
    private data class FieldRestore(val before: Any?, var written: Any?)
    private val fields = WeakHashMap<Any, MutableMap<String, FieldRestore>>()
    private var removeSupportListener: (() -> Unit)? = null
    private data class ReadOwner(
        val api: IAirPodsControl, val generation: Long, val root: WeakReference<View>,
        val support: DeviceSupportRegistry.Lease
    )
    private var pageGeneration = 0L
    private var paintedOwner: ReadOwner? = null
    private fun current(read: ReadOwner): Boolean {
        val root = read.root.get() ?: return false
        return !pagePaused && control === read.api && pageGeneration == read.generation &&
            lastRoot?.get() === root && root.isAttachedToWindow && root.isShown &&
            root.windowVisibility == View.VISIBLE && rootSupports[root] == read.support && DeviceSupport.isCurrentEnhanced(read.support)
    }
    private fun allowed(support: DeviceSupportRegistry.Lease?): Boolean =
        paintedOwner?.let { it.support == support && current(it) } == true
    private fun invalidateRead() {
        pageGeneration++
        paintedOwner = null
        forceFullRequested = false
        lastServiceBatteryKey = null
        lastServiceBatteryRoot = null
    }
    private fun writeHostField(owner: Any, name: String, value: Any?) {
        val previous = XposedHelpers.getObjectField(owner, name)
        fields.getOrPut(owner) { linkedMapOf() }.getOrPut(name) { FieldRestore(previous, previous) }.written = value
        XposedHelpers.setObjectField(owner, name, value)
    }
    private fun restorePresentation() {
        rootSupports.keys.toList().forEach { HostViewRestore.restore(it) }
        fields.toMap().forEach { (owner, saved) -> saved.forEach { (name, state) -> runCatching {
            if (XposedHelpers.getObjectField(owner, name) == state.written)
                XposedHelpers.setObjectField(owner, name, state.before)
        } } }
        fields.clear(); rootSupports.clear(); stateSupports.clear(); controllerSupports.clear()
        nativeChargingContexts.clear()
    }


    /** Value views we filled and instrumented, so a reset can name the code that did it. */
    private val watchers = WeakHashMap<TextView, TextWatcher>()

    /** Resolve the package that owns this injected build; never cross-bind an older install. */
    private val servicePackages = listOf(ModuleContract.APPLICATION_ID)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val chargingExpiry = Runnable { if (!chargingFresh()) repaintCachedCharging() }
    private val nativeIcons = NativeBatteryIcons()
    private var lastIconFailure: String? = null

    /** 图标重画日志的去重：同一句 [ICON_LOG_REPEAT_MS] 内只打一次（宿主每拍改回时也不会刷屏）。 */
    private var lastIconLog: String? = null
    private var lastIconLogAt = 0L

    /** 「poll tick failed」同一原因的去重（持续异常时原来每秒 5 行，双写进 LSPosed 持久日志）。 */
    private var lastPollFailLog: String? = null
    private var lastPollFailLogAt = 0L

    @Volatile
    private var control: IAirPodsControl? = null

    @Volatile
    private var bound = false
    private var boundContext: Context? = null

    /*
     * 挑刺第 16 轮：删掉了 `lastBatteryCtrl: WeakReference<Any>?` 字段。
     *
     * 它的注释写着「Last battery controller instance for periodic refresh」，但**全项目从未给它赋过非 null
     * 值**（唯一的写点是 `= null`），三处读取因此恒得 null。而真正在用的是 `controllers` 这张表
     * （`rememberController` 在 :325 填充），并且 `candidateRoots(hint, ctrl)` 已经把
     * `controllers` → `lastRoot` → decor view 全部列为候选（见 :996-1012）。
     * `startPolling` 的注释也自述「which is why the loop no longer needs a cached root」——
     * 也就是说这个字段**早已被 controllers 取代**，只剩三处误导性的读取。
     *
     * 所以：三处读取改为直接传 `null`（= 与改动前**完全等价**的行为），让"CachedController 不存在"
     * 这件事从"看起来有、其实恒 null"变成明说。
     *
     * ⚠️ 刻意**不**改成传 `controllers` 里最新的那个 controller：`applyPreciseBattery` 会把 ctrl 交给
     * `renderWithSystem()`，而后者对非 null 会真的调 `updateUi()` —— 那是**改变正常运行路径行为**的改动，
     * 需真机验证（本工程无 androidTest）。留待真机那轮再评估。
     */

    @Volatile
    private var lastRoot: WeakReference<View>? = null

    private var pollRunnable: Runnable? = null
    private var overlayPending: Runnable? = null
    private var reassertPending: Runnable? = null
    private var firstFillDone = false
    private var pagePaused = false
    private val visibilityWake = PageVisibilityWake(
        refresh = { root -> if (!pagePaused) schedulePreciseOverlay(null, root, root.context) },
        hidden = { clearNativeChargingOnHide(); invalidateRead(); stopUiRepair() })

    private fun rememberRoot(root: View) {
        val previous = lastRoot?.get()
        lastRoot = WeakReference(root)
        if (previous !== root) {
            overlayPending?.let(mainHandler::removeCallbacks)
            overlayPending = null
            // A replacement card root starts its own visibility window and must not
            // inherit the previous root's 32ms repaint throttle, even when both roots
            // stay attached and visible during the handoff.
            lastApplyAt = null
        }
        visibilityWake.observe(root)
    }

    private fun stopUiRepair() {
        pollRunnable?.let(mainHandler::removeCallbacks)
        overlayPending?.let(mainHandler::removeCallbacks)
        reassertPending?.let(mainHandler::removeCallbacks)
        hostTextRepairPending?.let(mainHandler::removeCallbacks)
        pollRunnable = null; overlayPending = null; reassertPending = null
        hostTextRepairPending = null
        pendingTextRepairs.clear()
        // A newly visible page must not inherit the previous visibility window's throttle.
        // null is explicit eligibility, including at uptime zero; ordinary repaints keep the gap.
        lastApplyAt = null
    }

    /** Keep bindings and evidence; stop only UI repair work while the host page is hidden. */
    fun onPagePaused() {
        pagePaused = true
        clearNativeChargingOnHide()
        invalidateRead()
        visibilityWake.pause()
        stopUiRepair()
    }

    fun onPageResumed() {
        pagePaused = false
        visibilityWake.resume()
    }

    /**
     * qigsaw 插件的 ClassLoader（宿主 loader 看不见 `plugin.settings.java.tws.*`）。
     * 由 [SettingsInjector] 在确认某个 loader 能解析插件类时回填。
     */
    @Volatile
    private var pluginCl: ClassLoader? = null

    /**
     * 插件 ClassLoader 一到手就挂电量卡片钩子。
     *
     * 实测（2026-10-03 22:29）：只拿 `lpparam.classLoader` 去 findClass，三个类全部
     * `找不到 …ClassNotFoundException`，重试 8 次也一样 —— 不能把周期轮询当作插件类加载策略。
     * 功能页能被注入，说明插件 loader 是能拿到的（走 Activity/Fragment 那条路），
     * 这里就复用同一条发现路径。
     */
    fun onPluginClassLoader(cl: ClassLoader) {
        if (pluginCl == null) {
            pluginCl = cl
            log("battery: plugin classloader acquired (${cl.javaClass.name})")
        }
        runCatching { hookBatteryClasses(cl) }
    }

    fun installWithClassLoader(packageName: String, classLoader: ClassLoader) {
        if (packageName != "com.android.settings") return
        hookBatteryClasses(pluginCl ?: classLoader)
        retryLater(classLoader, 0)
        // Late plugin load (qigsaw)
        try {
            HookRegistration.findAndHookMethod("BatteryUiInjector",
                ClassLoader::class.java,
                "loadClass",
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val name = param.args[0] as? String ?: return
                        if (name == CLS_AIRPODS || name == CLS_BASE || name == CLS_AIRPODS_SINGLE) {
                            val loaded = param.result as? Class<*> ?: return
                            hookBatteryClasses(loaded.classLoader ?: classLoader)
                        }
                    }
                }
            )
        } catch (_: Throwable) {
        }
        log("BatteryUiInjector installed (label-anchored v4)")
    }

    /**
     * qigsaw loads the AirPods plugin classes whenever it feels like it, and neither the install
     * moment nor a `ClassLoader.loadClass` hook is guaranteed to see them — a plugin ClassLoader
     * that overrides `loadClass` without calling `super` is invisible to that hook entirely.
     * Measured: on 2026-10-03 the card silently stopped appearing and no "hooking" line was ever
     * logged, while the same class names hooked fine in July.
     *
     * So keep retrying for a few seconds after install. `hookedClasses` makes repeats free.
     */
    private fun retryLater(cl: ClassLoader, attempt: Int) {
        if (attempt > 8) return
        mainHandler.postDelayed({
            // 只要插件 loader 已经出现就必须用它：宿主 loader 永远解析不到这些类，
            // 拿它重试 8 次只是把同一句 "找不到" 抄 8 遍（2026-10-03 实测）。
            runCatching { hookBatteryClasses(pluginCl ?: cl) }
            retryLater(cl, attempt + 1)
        }, 300L * (attempt + 1))
    }

    /**
     * Classes already hooked, per classloader.
     *
     * qigsaw hands out a fresh ClassLoader every time it re-loads a plugin, and each one would
     * otherwise get the same methods hooked again — Xposed stacks callbacks, so the paint work
     * would multiply on every entry into the Bluetooth page.
     */
    private val hookedClasses = HashSet<String>()

    /**
     * 已经报过"找不到"的类名 —— 每个类名只报一次。
     *
     * 旧版在 8 次延迟重试里逐次打印，一个进程就能刷出上千行；2026-10-04 那晚它把 logcat
     * 冲到看不出别的模块在干什么（复盘时连着被误导两次）。诊断只需要"第一次"，
     * 之后重复打印纯属把证据挤出去。
     */
    private val reportedMissing = HashSet<String>()

    /**
     * 把 `getChargingState()` 挂到官方状态上下文类上（**按插件 ClassLoader 找类，不依赖 ctrl→Activity 那条链**）。
     * 官方 AirPods 电量卡用它决定 `updateBatteryIcon(level, id, charging)` 的充电位，
     * 从而自己选 `batteryXX_charge`；这里恒返回我们收到的真实充电位。
     */
    /** 老 ROM 的 AirPods 助手类族是否存在；不存在只报一次，不再逐类刷错误。 */
    private fun legacyNamespacePresent(cl: ClassLoader): Boolean {
        val ok = runCatching { XposedHelpers.findClass(CLS_BASE, cl); true }.getOrDefault(false)
        if (!ok) {
            val key = "namespace@${System.identityHashCode(cl)}"
            if (synchronized(reportedMissing) { reportedMissing.add(key) }) {
                log(
                    "本 ROM 的 Settings 没有 plugin.settings.java.*（HyperOS 4 是 com.android.settings.bluetooth.tws.*）" +
                        "：跳过原生 AirPods hook，电量与充电位由 label-anchored 绘制负责"
                )
            }
        }
        return ok
    }

    private fun hookChargingState(cl: ClassLoader) {
        val key = "$CLS_STATE_CONTEXT#getChargingState@${System.identityHashCode(cl)}"
        if (!synchronized(hookedClasses) { hookedClasses.add(key) }) return
        try {
            val clazz = XposedHelpers.findClass(CLS_STATE_CONTEXT, cl)
            XposedBridge.hookAllMethods(
                clazz,
                "getChargingState",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!allowed(stateSupports[param.thisObject])) return
                        param.result = arrayOf(
                            chargeStr(chargingOn(chargingLeft)),
                            chargeStr(chargingOn(chargingRight)),
                            chargeStr(chargingOn(chargingCase))
                        )
                    }
                }
            )
            chargeHookInstalled = true
            log("getChargingState hooked: ${clazz.name}")
        } catch (t: Throwable) {
            synchronized(hookedClasses) { hookedClasses.remove(key) }
            if (synchronized(reportedMissing) { reportedMissing.add(key) }) {
                log("getChargingState hook 失败：${t.javaClass.simpleName} ${t.message}")
            }
        }
    }

    private fun hookBatteryClasses(cl: ClassLoader) {
        // ⚠ 2026-10-20 纠正（审查 S2-8 是误报，见 docs/audit-2026-10-20/retraction-s2-8.md）：
        // 下面这段原来的注释写「本机 HyperOS 4 的 Settings 里**没有** plugin.settings.java.* 这一族类
        // （实测 12 个 dex 里连字符串都不存在）」—— **那句话只对 Settings 主 APK 成立**。
        // 真实情况（2026-10-20 实测）：电量页是 **qigsaw 动态加载的插件**，那批类在
        //   /data/user_de/0/com.android.settings/app_qigsaw/1.5/java/1.85@1/java-master.apk 的 classes2.dex 里
        // 完好存在 —— AirPodsHeadsetStateContext / getChargingState / mIsLeftCharging /
        // plugin.settings.java.R 全都在。
        //
        // 所以：**这个函数的 cl 必须是插件 ClassLoader**（pluginCl / 通过 loadClass hook 拿到的那个）。
        // 若错误地传了宿主 loader，legacyNamespacePresent 会得出"类族不存在"的结论并把后面整批 hook 跳掉 ——
        // 那才是"充电角标没人渲染"的真正原因（如果真发生过的话）。
        // 宿主 loader 拿不到这些类不是"类名过时"，只是"问错了人"。
        if (!legacyNamespacePresent(cl)) return
        hookChargingState(cl)
        for (cn in listOf(CLS_AIRPODS, CLS_AIRPODS_SINGLE, CLS_BASE)) {
            val key = "$cn@${System.identityHashCode(cl)}"
            val firstTime = synchronized(hookedClasses) { hookedClasses.add(key) }
            if (!firstTime) continue
            val clazz = try {
                XposedHelpers.findClass(cn, cl)
            } catch (t: Throwable) {
                // Was a silent `continue`, so "the card never appears" looked identical to
                // "there is nothing to inject into". Say which class is missing and why ——
                // 但每个类名只说一次（见 reportedMissing）。
                if (synchronized(reportedMissing) { reportedMissing.add(cn) }) {
                    log("找不到 $cn：${t.javaClass.simpleName} ${t.message}")
                }
                synchronized(hookedClasses) { hookedClasses.remove(key) }
                continue
            }
            log("hooking $cn")
            // 列成员本身也会抛（某个方法签名引用了插件缺失的类 → NoClassDefFoundError）。
            // 原来在 try 外：key 已经在上面占位，抛出后这个类在本进程**永远不会再挂**。
            val methods = try {
                clazz.declaredMethods
            } catch (t: Throwable) {
                log("列不出 $cn 的方法：${t.javaClass.simpleName} ${t.message}")
                synchronized(hookedClasses) { hookedClasses.remove(key) }
                continue
            }
            for (method in methods) {
                if (method.isSynthetic || method.isBridge) continue
                if (java.lang.reflect.Modifier.isStatic(method.modifiers)) continue
                val name = method.name
                if (name == "toString" || name == "hashCode" || name == "equals") continue
                val named = name == "onBatteryChanged" || name == "updateUi" ||
                    name == "initBatteryDefault"

                try {
                    HookRegistration.hookMethod("BatteryUiInjector", method, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            // Nothing in here may escape: this runs inside the Settings process, and
                            // an exception leaving a hook callback takes the whole Settings app with it.
                            try {
                                rememberController(param.thisObject)
                                if (!DeviceSupport.isCurrentEnhanced(controllerSupports[param.thisObject])) return
                                val root = findRootView(param.thisObject)
                                if (root != null) rememberRoot(root)
                                // Our own renderWithSystem() re-render must not re-schedule itself.
                                if (inRender.get()) return
                                val ctx = findContext(param.thisObject) ?: root?.context
                                if (ctx != null) {
                                    ensureService(ctx.applicationContext)
                                    // Re-assert after ANY card repaint, not only after the three
                                    // methods we used to know: the reset path on HyperOS 4 is not
                                    // one of them, and repairing one tick later is a visible flash.
                                    schedulePreciseOverlay(param.thisObject, root, ctx)
                                }
                            } catch (t: Throwable) {
                                log("battery hook cb fail: ${t.javaClass.simpleName} ${t.message}")
                            }
                        }
                    })
                    if (named) log("hooked $cn.${method.name}(${method.parameterTypes.size})")
                } catch (t: Throwable) {
                    if (named) log("hook fail $cn.${method.name}: $t")
                }
            }
        }
    }

    private fun schedulePreciseOverlay(ctrl: Any?, root: View?, ctx: Context) {
        // A controller can repaint before attachment or Activity.onResume. Retain an event
        // listener so that an early hidden pass does not lose the first visible paint.
        if (root != null) rememberRoot(root)
        if (pagePaused || nextPollDelayMs(ctx) == 0L) return
        // Paint on the next loop turn: the card must not sit on the system's "-" while a poll
        // is still pending. The first paint re-asserts once afterwards, because the card
        // repaints a few times while the page settles and the last write is the one that stays.
        startPolling(ctx)
        if (overlayPending != null) return
        val now = SystemClock.uptimeMillis()
        val previous = lastApplyAt
        if (previous != null && now - previous < APPLY_MIN_GAP_MS) return
        lastApplyAt = now
        val r = Runnable {
            overlayPending = null
            // Posted to the main Looper: an exception here would crash the Settings process.
            try {
                // 宿主刚重绘过 —— 我们的数字可能被它擦掉了，必须走完整路径，不许被便宜拍跳过。
                applyPreciseBattery(ctrl, root, ctx, forceFull = true)
                if (!firstFillDone) {
                    firstFillDone = true
                    scheduleReassert(ctx)
                }
            } catch (t: Throwable) {
                log("applyPreciseBattery fail: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        overlayPending = r
        mainHandler.post(r)
    }

    /** Single follow-up pass after the first paint, for the card's own settle repaints. */
    private fun scheduleReassert(ctx: Context) {
        if (reassertPending != null) return
        val r = Runnable {
            reassertPending = null
            try {
                // 原先传的 ctrl 恒为 null（那个字段从未被赋值，见字段处说明）；根视图由 lastRoot 等兜底。
                // 首帧后的补写必须完整跑，不能因为"文本看起来没变"就跳过。
                applyPreciseBattery(null, lastRoot?.get(), ctx, forceFull = true)
            } catch (t: Throwable) {
                log("reassert fail: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        reassertPending = r
        mainHandler.postDelayed(r, REFILL_DELAY_MS)
    }

    /** 后台读取阶段的单线程：保证同一时刻最多一个轮询读取在途。 */
    private val pollReader = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "HyperPods-batt-read").apply { isDaemon = true }
    }
    @Volatile private var pollReadInFlight = false

    private fun startPolling(ctx: Context) {
        // Keep exactly one safety poll; host hooks and TextWatcher repairs are event-driven.
        if (pollRunnable != null || pagePaused || nextPollDelayMs(ctx) == 0L) return
        val r = object : Runnable {
            override fun run() {
                if (pollRunnable !== this) return
                if (pagePaused || nextPollDelayMs(ctx) == 0L) {
                    pollRunnable = null
                    return
                }
                pollTicks++
                // 根视图每拍重新解析:卡片在页面重建时会重新 inflate，早先捕获的根就是一棵已脱窗的树。
                // 候选顺序由 candidateRoots(hint, ctrl) 给出（hint=lastRoot → controllers → decor view），
                // 所以这里不需要缓存 controller（挑刺第 16 轮：原先那个缓存字段从未被赋值过）。
                val root = lastRoot?.get()
                // 2026-11-12：这一拍原先在主线程做 5 次同步 Binder（isConnected / 地址 /
                // 型号 / 两次快照），服务忙时每次 5ms 上下，5 拍/秒会把动画帧切开。
                // 读取放到后台单线程，画仍回主线程；现在仅在可见时低频兜底。
                pollReadAsync(ctx, root)
                val delay = nextPollDelayMs(ctx)
                if (!pagePaused && delay > 0L) mainHandler.postDelayed(this, delay)
                else pollRunnable = null
            }
        }
        pollRunnable = r
        mainHandler.postDelayed(r, BatteryPollPolicy.VISIBLE_MS)
    }

    private fun reportPollFailure(t: Throwable) {
        // The re-post in startPolling runs regardless, so a throwing tick can no longer kill
        // the refresh for the rest of the page's life.
        val msg = "poll tick failed: $t"
        val at = SystemClock.uptimeMillis()
        if (RepeatLogGate.shouldLog(msg, lastPollFailLog, at, lastPollFailLogAt, ICON_LOG_REPEAT_MS)) {
            lastPollFailLog = msg
            lastPollFailLogAt = at
            log(msg)
        }
    }

    /**
     * 主线程取出当前句柄后，把轮询需要的全部 Binder 读取放到 [pollReader]，结果回主线程。
     * 页面在读取期间失效（换会话 / root 没了 / 暂停）就由画那一步的重新校验丢弃。
     */
    @Volatile private var forceFullRequested = false

    private fun pollReadAsync(ctx: Context, rootHint: View?, ctrl: Any? = null, forceFull: Boolean = false) {
        // An in-flight read is not lost work: the newest request is merged into its result.
        if (pagePaused) return
        if (forceFull) forceFullRequested = true
        if (pollReadInFlight) return
        if (!SystemEnhancementGate.isEnabled(ctx)) {
            skipOnce("entitlement-locked")
            return
        }
        val boundRoot = attachedRoot(rootHint, ctrl) ?: return
        if (!boundRoot.isShown || boundRoot.windowVisibility != View.VISIBLE) {
            forceFullRequested = false
            return
        }
        val c = control ?: run { skipOnce("no-service"); ensureService(ctx.applicationContext); return }
        val support = rootSupports[boundRoot] ?: return
        if (ctrl != null && controllerSupports[ctrl] != support) return
        val read = ReadOwner(c, pageGeneration, WeakReference(boundRoot), support)
        pollReadInFlight = true
        pollReader.execute {
            val snapshot = runCatching { DeviceSupport.snapshot(c, support) }.getOrNull()
            mainHandler.post {
                pollReadInFlight = false
                if (!current(read) || lastRoot?.get() !== boundRoot ||
                    !boundRoot.isAttachedToWindow || !boundRoot.isShown) {
                    if (forceFullRequested) {
                        val currentRoot = lastRoot?.get()
                        if (!pagePaused && currentRoot != null &&
                            currentRoot.isAttachedToWindow && currentRoot.isShown &&
                            currentRoot.windowVisibility == View.VISIBLE) {
                            pollReadAsync(currentRoot.context, currentRoot, null, forceFull = true)
                        } else {
                            forceFullRequested = false
                        }
                    }
                    return@post
                }
                if (snapshot == null) {
                    withdrawCharging()
                    latestServiceBatterySnapshot = null
                    paintedOwner = null
                    return@post
                }
                try {
                    val full = forceFullRequested
                    forceFullRequested = false
                    val display = batteryForDisplay(snapshot)
                    rootSupports[boundRoot]?.takeIf {
                        it == read.support && DeviceSupport.isCurrentEnhanced(it)
                    }?.let { cacheBatterySnapshot(it, display) }
                    paintedOwner = read
                    applyPreciseBatteryPainted(ctrl, read, ctx, display, forceFull = full)
                } catch (t: Throwable) {
                    reportPollFailure(t)
                }
            }
        }
    }

    /**
     * A hidden or locked page has no periodic work. Resume/repaint/state events restart it.
     */
    private fun nextPollDelayMs(ctx: Context): Long {
        val screenOn = try {
            (ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)
                ?.isInteractive != false
        } catch (_: Throwable) {
            true
        }
        val root = lastRoot?.get()
        val visible = root != null && root.isAttachedToWindow && root.isShown &&
            root.windowVisibility == View.VISIBLE
        return BatteryPollPolicy.nextDelayMs(visible && screenOn)
    }

    /**
     * 上一拍填过的电量控件池（弱引用，卡片重建后自然失效）与它们当时的文本。
     *
     * 阶段 1A（2026-10-25）：安全轮询原先每一拍都要走两遍视图树
     * （`collectValueTextViews` + `collectLabelTextViews`）外加每个值控件一次 `getLocationOnScreen`。
     * 绝大多数拍其实什么都没变 —— 宿主没改写我们的数字、卡片也没重建。
     * 那种情况下只要比一下这几个控件现在的文本，就能确定"这一拍可以跳过全部遍历"。
     * 判据在 [BatteryTickPolicy]（纯函数，单测覆盖）。
     */
    private val tickCache = ArrayList<java.lang.ref.WeakReference<TextView>>()
    private val tickCacheRoot: java.lang.ref.WeakReference<View>? get() = tickRootRef
    private var tickRootRef: java.lang.ref.WeakReference<View>? = null
    /** 判据与状态都在这里（可单测），注入器只负责把视图状态喂进去。 */
    private val tick = BatteryTickCache()
    private var renderedLevels: IntArray? = null
    private val expectedBatteryText = WeakHashMap<TextView, String>()
    private var hostTextRepairPending: Runnable? = null
    private data class TextRepair(val owner: ReadOwner, val expected: String)
    private val pendingTextRepairs = WeakHashMap<TextView, TextRepair>()
    private data class BatteryEventKey(
        val support: DeviceSupportRegistry.Lease,
        val fresh: Boolean,
        val sequence: String,
        val readingAt: String,
        val left: Int,
        val right: Int,
        val case: Int,
        val leftCharging: Boolean,
        val rightCharging: Boolean,
        val caseCharging: Boolean
    )
    private var lastServiceBatteryKey: BatteryEventKey? = null
    private var lastServiceBatteryRoot: WeakReference<View>? = null
    private var latestServiceBatterySnapshot: me.hyperpods.bridge.backend.ControlUiSnapshot? = null

    /**
     * Paint from the Settings page's already-captured service snapshot. A changed battery or
     * charging report never waits for the safety poll and never triggers another Binder read.
     */
    internal fun onServiceSnapshot(
        api: IAirPodsControl,
        snapshot: me.hyperpods.bridge.backend.ControlUiSnapshot
    ) {
        if (Looper.myLooper() !== Looper.getMainLooper()) {
            mainHandler.post { onServiceSnapshot(api, snapshot) }
            return
        }
        val boundApi = control ?: return
        // Settings and the battery card bind separately: their AIDL proxies can differ while
        // still addressing the same physical Binder. A replaced Binder must remain isolated.
        if (pagePaused || boundApi.asBinder() !== api.asBinder()) return
        val root = lastRoot?.get()?.takeIf {
            it.isAttachedToWindow && it.isShown && it.windowVisibility == View.VISIBLE && rootSupports[it] != null
        } ?: return
        val support = rootSupports[root] ?: return
        if (!snapshot.connected) {
            // Same Binder alone is not enough: a late old-session offline frame must not
            // revoke a replacement session's charging state.
            if (snapshot.sessionId < support.session || snapshot.deviceAddress.isNotBlank() &&
                !support.address.equals(snapshot.deviceAddress, true)) return
            withdrawCharging()
            invalidateRead()
            latestServiceBatterySnapshot = null
            return
        }
        if (!support.address.equals(snapshot.deviceAddress, true) ||
            support.session != snapshot.sessionId ||
            snapshot.textValues["model_number"] != support.model ||
            !DeviceSupport.isCurrentEnhanced(support)) return

        val display = batteryForDisplay(snapshot)
        cacheBatterySnapshot(support, display)
        val key = batteryEventKey(support, display)
        if (lastServiceBatteryKey == key && lastServiceBatteryRoot?.get() === root) return

        // A late periodic capture cannot overwrite this newer service-pushed battery state.
        invalidateRead()
        val read = ReadOwner(boundApi, pageGeneration, WeakReference(root), support)
        if (!current(read)) return
        try {
            paintedOwner = read
            applyPreciseBatteryPainted(null, read, root.context, display, forceFull = true)
            lastServiceBatteryKey = key
            lastServiceBatteryRoot = WeakReference(root)
        } catch (t: Throwable) {
            reportPollFailure(t)
        }
    }

    private fun cacheBatterySnapshot(
        support: DeviceSupportRegistry.Lease,
        display: me.hyperpods.bridge.backend.ControlUiSnapshot
    ) {
        latestServiceBatterySnapshot = display
        if (chargingPresentation.accept(support,
                display.textValues["battery_sequence"]?.toLongOrNull() ?: -1L,
                display.textValues["battery_reading_at"]?.toLongOrNull() ?: 0L,
                display.booleanValues["notification_battery_fresh"] == true,
                display.booleanValues["battery_left_charging"] == true,
                display.booleanValues["battery_right_charging"] == true,
                display.booleanValues["battery_case_charging"] == true,
                SystemClock.elapsedRealtime())) syncChargingCache()
    }

    private fun syncChargingCache() {
        chargingLeft = chargingPresentation.left
        chargingRight = chargingPresentation.right
        chargingCase = chargingPresentation.case
        chargingAtMs = chargingPresentation.at
        mainHandler.removeCallbacks(chargingExpiry)
        val remaining = chargingPresentation.remainingMs(SystemClock.elapsedRealtime())
        if (remaining > 0L) mainHandler.postDelayed(chargingExpiry, remaining)
    }

    private fun withdrawCharging() {
        chargingPresentation.withdraw(SystemClock.elapsedRealtime())
        syncChargingCache()
        lastServiceBatteryKey = null
        repaintCachedCharging()
    }

    /** Expiry/failure is a presentation event even when the repeated snapshot is unchanged. */
    private fun repaintCachedCharging() {
        val read = paintedOwner?.takeIf(::current) ?: return
        val root = read.root.get() ?: return
        val levels = renderedLevels ?: return
        synchronized(controllers) { controllers.mapNotNull { it.get() } }.forEach { ctrl ->
            if (allowed(controllerSupports[ctrl]) && findRootView(ctrl) === root) {
                syncNativeCharging(ctrl)
                renderWithSystem(ctrl)
            }
        }
        applyNativeIcons(root, levels[0], levels[1], levels[2])
        lastRenderedChg = chgBits()
    }

    /**
     * Revoke the exact display we wrote before dropping its read authority. This path can
     * only write false, never resolve a new state context, and never re-authorize a read.
     * A replaced root, binding, controller or support owner is not ours to clear.
     */
    private fun clearNativeChargingOnHide() {
        val read = paintedOwner ?: return
        val root = read.root.get() ?: return
        if (!pagePaused && root.isAttachedToWindow && root.isShown &&
            root.windowVisibility == View.VISIBLE) return
        fun stillOwned() = paintedOwner === read && control === read.api &&
            pageGeneration == read.generation && lastRoot?.get() === root &&
            rootSupports[root] == read.support && DeviceSupport.isCurrentEnhanced(read.support)
        if (!stillOwned()) return
        synchronized(controllers) { controllers.mapNotNull { it.get() } }.forEach { ctrl ->
            if (!stillOwned()) return
            if (controllerSupports[ctrl] != read.support || findRootView(ctrl) !== root) return@forEach
            val state = nativeChargingContexts[ctrl]?.get() ?: return@forEach
            if (stateSupports[state] != read.support) return@forEach
            writeNativeCharging(state, false, false, false)
            renderWithSystem(ctrl)
        }
        // Native updateUi may synchronously replace the page; never continue into that owner.
        if (!stillOwned()) return
        renderedLevels?.let { levels ->
            applyNativeIcons(root, levels[0], levels[1], levels[2], booleanArrayOf(false, false, false))
        }
        lastRenderedChg = "000"
    }

    /** Keep stale percentages from outliving their authoritative reading. */
    private fun batteryForDisplay(snapshot: me.hyperpods.bridge.backend.ControlUiSnapshot):
        me.hyperpods.bridge.backend.ControlUiSnapshot {
        val readingAt = snapshot.textValues["battery_reading_at"]?.toLongOrNull() ?: 0L
        val fresh = snapshot.connected && snapshot.booleanValues["notification_battery_fresh"] == true &&
            me.hyperpods.bridge.protocol.BatteryFreshness.isFresh(readingAt,
                android.os.SystemClock.elapsedRealtime())
        fun level(slot: String) =
            snapshot.intValues["battery_$slot"]?.takeIf { fresh && it in 0..100 } ?: -1
        return snapshot.copy(
            intValues = snapshot.intValues + mapOf("battery_left" to level("left"),
                "battery_right" to level("right"), "battery_case" to level("case")),
            booleanValues = snapshot.booleanValues + mapOf("notification_battery_fresh" to fresh,
                "battery_left_charging" to
                (fresh && snapshot.booleanValues["battery_left_charging"] == true),
                "battery_right_charging" to
                    (fresh && snapshot.booleanValues["battery_right_charging"] == true),
                "battery_case_charging" to
                    (fresh && snapshot.booleanValues["battery_case_charging"] == true))
        )
    }

    private fun applyPreciseBattery(
        ctrl: Any?,
        rootHint: View?,
        ctx: Context,
        forceFull: Boolean = false
    ) {
        // 阶段 2D 授权闸门：未解锁 = 不供数（原生 10% 级显示保持，不写我们的精确值）。
        if (!SystemEnhancementGate.isEnabled(ctx)) {
            skipOnce("entitlement-locked")
            return
        }
        if (control == null) {
            // Silent bails are what made "the numbers never came back" undiagnosable: say why
            // a tick did nothing, once per reason.
            skipOnce("no-service")
            ensureService(ctx.applicationContext)
            return
        }
        // 2026-11-12：宿主每次重绘钩子都会走这里；同步读 5 次 Binder 会压在动画帧上。
        // 与轮询共用同一个后台读取 + 合并入口（在途时合并为一次，不排队）。
        if (forceFull) forceFullRequested = true
        pollReadAsync(ctx, rootHint, ctrl, forceFull)
    }

    /**
     * 绘制阶段：只做视图工作，Binder 读取已由调用方完成。
     * [snapshot] 由后台验证；[read] 保留同一次读取的绑定、页面、根视图和租约。
     */
    private fun applyPreciseBatteryPainted(
        ctrl: Any?,
        read: ReadOwner,
        ctx: Context,
        snapshot: me.hyperpods.bridge.backend.ControlUiSnapshot,
        forceFull: Boolean = false
    ) {
        if (!current(read)) return
        val root = read.root.get() ?: return
        val support = read.support
        if (ctrl != null && controllerSupports[ctrl] != support) return
        HostViewRestore.capture(root)
        NativeDeviceArt.settings(root, ctrl, read.api, verified = support)
        val left: Int
        val right: Int
        val caseB: Int
        left = snapshot.intValues["battery_left"] ?: -1
        right = snapshot.intValues["battery_right"] ?: -1
        caseB = snapshot.intValues["battery_case"] ?: -1
        if (left < 0 && right < 0 && caseB < 0) {
            if (!loggedNotReady) {
                loggedNotReady = true
                log("precise battery not ready yet")
            }
        } else loggedNotReady = false

        skipOnce(null)

        ensureChargingReceiver(ctx.applicationContext)
        // Polling deliberately has no controller. The old updateUi(null) path only changed
        // text: charging bits reached Settings, but no icon was repainted. Reuse host assets
        // directly, and also repair a later asynchronous host repaint on the next tick.
        applyNativeIcons(root, left, right, caseB)

        // 阶段 1A：先判断这一拍要不要走完整路径。缓存命中时直接返回 ——
        // 省掉的是**两遍视图树 + 每个值控件的 getLocationOnScreen**，不是拍数
        // 宿主回写文本由 watcher 即时补绘；这项低频拍只负责子视图无回调替换的兜底。
        val previousLevels = renderedLevels
        val levelsChanged = previousLevels == null || previousLevels[0] != left ||
            previousLevels[1] != right || previousLevels[2] != caseB
        if (tickPass(root, forceFull || levelsChanged) == BatteryTickCache.Pass.CHEAP) {
            repaintIfChargingChanged(ctrl, left, right, caseB)
            return
        }

        var views = collectBatteryViews(root)
        val needsRepair = views.values.any { isPlaceholder(it) }

        // Repair as soon as a placeholder is on screen again; otherwise only the periodic
        // heartbeat does the heavier full pass. Asking the system to updateUi on every tick is
        // part of what made the numbers flicker: it repaints its own "-" before we overwrite it.
        if (needsRepair || levelsChanged || forceFull || pollTicks % HEARTBEAT_TICKS == 0) {
            // 电量写进官方控制器（普通 int），充电位写进状态上下文，官方 updateUi 自己选图标。
            // Polls have no controller argument. Update only this attached card's owned fields,
            // so a later native repaint cannot resurrect its last known percentage.
            val fieldOwner = ctrl ?: synchronized(controllers) {
                controllers.asReversed().firstNotNullOfOrNull { weak ->
                    weak.get()?.takeIf { controllerSupports[it] == support && findRootView(it) === root }
                }
            }
            pushBatteryLevels(fieldOwner, left, right, caseB)
            syncNativeCharging(fieldOwner)
            if (ctrl != null) lastRenderedChg = chgBits()
            // The card visibility/icons belong to the system controller: ask it to render
            // FIRST (it writes its own "-" / 10%-step text), then overwrite with our numbers
            // so the system cannot wipe them again.
            if (renderWithSystem(ctrl)) {
                // updateUi may replace slots without changing their count. Collect the
                // actual post-render tree once, then share it across both text paths.
                views = collectBatteryViews(root)
            }

            // Prefer exact id names used by the airpods layout (both HyperOS 3 and 4 sets)
            val hits = StringBuilder()
            for (n in LEFT_IDS) hits.append(setBatteryText(views.named, n, left)).append(' ')
            for (n in RIGHT_IDS) hits.append(setBatteryText(views.named, n, right)).append(' ')
            for (n in CASE_IDS) hits.append(setBatteryText(views.named, n, caseB)).append(' ')

            val summary = "overlay L=$left R=$right C=$caseB 充电位=${chgBits()} | " + hits
            if (summary != lastOverlayLog) {
                lastOverlayLog = summary
                log(summary)
            }
        }

        // 完整路径同时对齐无 ID 的电量标签；宿主后续回写由 watcher 补绘。
        // 文本写入有 setIfChanged 去重，避免相同值再次使整行失效。
        try {
            overlayPercentLabels(root, views.values, left, right, caseB, views.labels)
        } catch (_: Throwable) {
        }

        // 完整路径走完了：把这一拍看到的视图与文本记下来，接下来的便宜拍就拿它们比。
        rememberTickCache(root, views.values)
        renderedLevels = intArrayOf(left, right, caseB)
        repaintIfChargingChanged(ctrl, left, right, caseB)
    }

    /**
     * 这一拍要不要走完整路径。
     *
     * 缓存里有几个控件、它们现在还在不在窗口上、文本有没有被宿主改回去 —— 三个条件任一不满足
     * 就必须走完整路径。判据本身在 [BatteryTickPolicy]，这里只负责把视图状态喂进去。
     */
    private fun tickPass(root: View, forceFull: Boolean): BatteryTickCache.Pass {
        val rootChanged = forceFull || tickCacheRoot?.get() !== root
        if (rootChanged) {
            // 页面重建：缓存整张作废，免得拿旧视图的文本去比新视图。
            forgetTickCache()
        }
        val live = ArrayList<String?>(tickCache.size)
        val attached = ArrayList<Boolean>(tickCache.size)
        for (i in tickCache.indices) {
            val tv = tickCache[i].get()
            if (tv == null) {
                // 控件被回收：缓存里这一条已经无意义，直接判完整路径。
                forgetTickCache()
                return BatteryTickCache.Pass.FULL
            }
            live.add(tv.text?.toString())
            attached.add(tv.isAttachedToWindow)
        }
        val pass = tick.decide(liveTexts = live, attached = attached, rootChanged = rootChanged)
        if (pass == BatteryTickCache.Pass.CHEAP) {
            tick.noteCheapTick()
        }
        // 走完整路径时**不在这里**重建缓存：真正的写入还没发生。
        // 由 rememberTickCache() 在完整路径结束后按"实际写进去的文本"记账 ——
        // 在这里记就会记成"宿主刚改完的样子"，下一拍永远判 CHEAP。
        return pass
    }

    /** 完整路径结束后，把这一拍真正填过的控件与**写进去的文本**记下来。 */
    private fun rememberTickCache(root: View, values: List<TextView>) {
        // Rebuilt slots may not be laid out yet. An empty pool must not suppress
        // the next visible pass while their first layout is still pending.
        if (values.isEmpty()) { forgetTickCache(); return }
        tickRootRef = java.lang.ref.WeakReference(root)
        tickCache.clear()
        val written = ArrayList<String?>(values.size)
        for (tv in values) {
            tickCache.add(java.lang.ref.WeakReference(tv))
            written.add(tv.text?.toString())
        }
        tick.remember(written)
    }

    private fun forgetTickCache() {
        tickCache.clear()
        tickRootRef = null
        renderedLevels = null
        tick.forget()
    }

    /**
     * 充电位一变就立刻让官方重绘一次，不等待低频完整路径，
     * 而充电状态是异步广播过来的，插上/取出盒子时不该等。
     *
     * 便宜拍也要调它：插拔充电盒时视图树可能一点没变（宿主只改了图标，文本我们本来就写好了），
     * 那种情况下"跳过遍历"不能连充电位重绘一起跳过。
     */
    private fun repaintIfChargingChanged(ctrl: Any?, left: Int, right: Int, caseB: Int) {
        val chgNow = chgBits()
        if (chgNow == lastRenderedChg) return
        val previouslyRendered = lastRenderedChg
        lastRenderedChg = chgNow
        if (ctrl == null) {
            // Polls/pushes omit ctrl; a bit transition still has to repair the real native
            // state context, not just the private cache. The initial all-false paint is cheap.
            if (previouslyRendered != null || chgNow != "000") repaintCachedCharging()
            return
        }
        pushBatteryLevels(ctrl, left, right, caseB)
        syncNativeCharging(ctrl)
        renderWithSystem(ctrl)
        log("充电位变化 → 官方图标重绘 L/R/C=$chgNow hook=$chargeHookInstalled")
    }

    /** Both the service keepalive and its original battery observation must remain fresh. */
    private fun chargingFresh(): Boolean =
        chargingPresentation.remainingMs(SystemClock.elapsedRealtime()) > 0L

    private fun chargingOn(slot: Boolean): Boolean = slot && chargingFresh()

    /** 充电位 L/R/C（1 = 正在充电）。 */
    private fun chgBits(): String =
        "${if (chargingOn(chargingLeft)) 1 else 0}${if (chargingOn(chargingRight)) 1 else 0}" +
            "${if (chargingOn(chargingCase)) 1 else 0}"

    private fun chargeStr(on: Boolean): String = if (on) CHARGE_STR_TRUE else CHARGE_STR_FALSE

    private fun applyNativeIcons(root: View, left: Int, right: Int, caseB: Int,
        charging: BooleanArray = booleanArrayOf(
            chargingOn(chargingLeft), chargingOn(chargingRight), chargingOn(chargingCase))) {
        val loaders = listOfNotNull(root.context.classLoader, pluginCl).distinct()
        var failure: Throwable? = null
        for (loader in loaders) {
            try {
                val changed = nativeIcons.apply(root, loader, intArrayOf(left, right, caseB), charging)
                // 只在**真的换了图**时记一行（稳态下 changed 恒等于已知槽数，见 NativeBatteryIcons.lastRepainted）。
                val repainted = nativeIcons.lastRepainted
                if (repainted > 0) logIconRepaint("native battery icons repainted=$repainted/$changed L/R/C=" +
                    charging.joinToString("") { if (it) "1" else "0" })
                // 只有**三个槽都画上**才算本轮没有失败：原来 `changed > 0` 就算成功、无条件清失败位，
                // 于是"三槽只中一槽"（单耳卡 / 卡片未 inflate）会打 updated=1 并把失败位抹掉，
                // 剩下两槽永远不画、也永远没人知道。
                val wanted = listOf(left, right, caseB).count { it in 0..100 }
                if (changed >= wanted && wanted > 0) {
                    lastIconFailure = null
                } else if (wanted > 0) {
                    noteIconFailure("only $changed/$wanted slots painted")
                }
                return
            } catch (t: Throwable) { failure = t }
        }
        val reason = "${failure?.javaClass?.simpleName}: ${failure?.message}"
        noteIconFailure(reason)
    }

    /** 重画日志：内容变了立刻打；同一句在 [ICON_LOG_REPEAT_MS] 内不重复。 */
    private fun logIconRepaint(msg: String) {
        val now = SystemClock.uptimeMillis()
        if (!RepeatLogGate.shouldLog(msg, lastIconLog, now, lastIconLogAt, ICON_LOG_REPEAT_MS)) return
        lastIconLog = msg
        lastIconLogAt = now
        log(msg)
    }

    /** 失败位只在**原因变化**时记一行，避免每拍刷屏。 */
    private fun noteIconFailure(reason: String) {
        if (reason == lastIconFailure) return
        lastIconFailure = reason
        log("native battery icons unavailable: $reason")
    }

    /** AirPods fields are plain percentages; unknown uses the host's own sentinel (255 on this ROM). */
    private fun pushBatteryLevels(ctrl: Any?, left: Int, right: Int, caseB: Int) {
        if (ctrl == null || !allowed(controllerSupports[ctrl])) return
        for ((field, level) in listOf("mLeftBattery" to left, "mRightBattery" to right, "mBoxBattery" to caseB)) {
            try {
                val nativeLevel = if (level in 0..100) level else XposedHelpers.getIntField(ctrl, "INVALID_BATTERY")
                writeHostField(ctrl, field, nativeLevel)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 官方 AirPods 电量卡的状态上下文（`JavaActivity.getAirPodsHeadsetStateContext()`）。
     * 控制器只持有 Activity 的弱引用，路径是 ctrl.mContext → Activity → StateContext。
     */
    private fun stateContext(ctrl: Any?): Any? {
        if (ctrl == null) return null
        val support = controllerSupports[ctrl]?.takeIf(::allowed) ?: return null
        stateCtxRef?.get()?.takeIf { stateSupports[it] == support }?.let { return it }
        val act = try {
            val wr = XposedHelpers.getObjectField(ctrl, "mContext") as? WeakReference<*>
            wr?.get()
        } catch (_: Throwable) {
            null
        } ?: return null
        val sc = try {
            XposedHelpers.callMethod(act, "getAirPodsHeadsetStateContext")
        } catch (_: Throwable) {
            null
        } ?: return null
        stateSupports[sc] = support
        stateCtxRef = WeakReference(sc)
        return sc
    }

    /**
     * 尽力而为地把真实充电位也写进状态上下文字段（真正的开关是 [hookChargingState] 挂的
     * `getChargingState()`；字段写入是双保险，拿不到实例就跳过，不再尝试挂 hook）。
     */
    private fun syncNativeCharging(ctrl: Any?) {
        val sc = stateContext(ctrl) ?: run {
            // 轮询/兜底路径传进来的就是 null：那时打「状态上下文拿不到」只会误导
            // （hook 其实早就装好了）。只有真拿到了 ctrl 却解析不出上下文才值得记一行。
            if (ctrl != null && !loggedNoStateCtx) {
                loggedNoStateCtx = true
                log("状态上下文拿不到（hook 已装=${chargeHookInstalled}）")
            }
            return
        }
        if (ctrl != null) nativeChargingContexts[ctrl] = WeakReference(sc)
        writeNativeCharging(sc, chargingOn(chargingLeft), chargingOn(chargingRight), chargingOn(chargingCase))
    }

    private fun writeNativeCharging(sc: Any, left: Boolean, right: Boolean, case: Boolean) {
        val fields = listOf(
            "mIsLeftCharging" to left,
            "mIsRightCharging" to right,
            "mIsBoxCharging" to case
        )
        for ((name, on) in fields) {
            try {
                writeHostField(sc, name, chargeStr(on))
            } catch (t: Throwable) {
                // 字段名换了就写不进去 —— 真正兜底的是 getChargingState hook，但这条失效必须留痕。
                if (chargingFieldFailures.add(name)) {
                    log("充电位字段 $name 写不进去（以 getChargingState hook 为准）：${t.javaClass.simpleName}")
                }
            }
        }
    }

    internal fun onChargingState(i: Intent) {
        val support = DeviceSupport.enhancedLease(i.getStringExtra(AirPodsControlService.EXTRA_DEVICE_ADDRESS)) ?: return
        if (!DeviceSupport.isCurrentEnhanced(support) || !DeviceSupport.matches(i, support) ||
            i.getStringExtra(AirPodsControlService.EXTRA_MODEL_NUMBER) != support.model ||
            support !in rootSupports.values) return
        val now = SystemClock.elapsedRealtime()
        val readingAt = i.getLongExtra(AirPodsControlService.EXTRA_CHARGING_READING_AT, 0L)
        if (!chargingPresentation.accept(support,
                i.getLongExtra(AirPodsControlService.EXTRA_BATTERY_SEQUENCE, -1L), readingAt,
                me.hyperpods.bridge.protocol.BatteryFreshness.isFresh(readingAt, now),
                i.getBooleanExtra(AirPodsControlService.EXTRA_CHARGING_LEFT, false),
                i.getBooleanExtra(AirPodsControlService.EXTRA_CHARGING_RIGHT, false),
                i.getBooleanExtra(AirPodsControlService.EXTRA_CHARGING_CASE, false), now,
                i.getLongExtra(AirPodsControlService.EXTRA_CHARGING_PUBLISHED_AT, 0L))) return
        syncChargingCache()
        // A charging-only publication must not relabel an older cached battery snapshot.
        // Repaint the already-authorized controller and native icon slots without another read.
        repaintCachedCharging()
        val bits = chgBits()
        if (bits != lastChgBits) { lastChgBits = bits; log("充电位 L/R/C=$bits") }
    }

    /** 注册充电状态广播接收（只注册一次；注册失败要能重试）。 */
    private fun ensureChargingReceiver(ctx: Context) {
        if (chargingReceiverRegistered) return
        try {
            val filter = IntentFilter(
                me.hyperpods.bridge.service.AirPodsControlService.ACTION_CHARGING_STATE
            )
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    if (i != null) onChargingState(i)
                }
            }
            // 挑刺第 15 轮：加**签名级权限**（同 OI-K8 族）。此前是 RECEIVER_EXPORTED 无权限，
            // 任意 0 权限 App 发一条同名 CHARGING_STATE 就能伪造系统卡的充电位。
            // 用 signature 级由 OS 按签名校验 —— 本接收器在**设置进程**（uid 1000），
            // 合法发送方却是本 App（App uid），所以**绝不能**自己比 uid（见 retractions R17）。
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, CHARGING_PERMISSION, null, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, filter, CHARGING_PERMISSION, null)
            }
            chargingReceiver = receiver
            chargingReceiverContext = ctx
            chargingReceiverRegistered = true
            // 注册完成后主动要一次：App 的充电广播是按状态变化发的，页面刚打开时那份可能已经过去了。
            // 包名不能写死：release 变体的 applicationId 没有 .debug 后缀，写死会让请求被直接丢弃。
            try {
                ctx.sendBroadcast(
                    Intent(me.hyperpods.bridge.service.AirPodsControlService.ACTION_REQUEST_STATE)
                        .setPackage(me.hyperpods.bridge.BuildConfig.APPLICATION_ID)
                )
            } catch (_: Throwable) {
            }
            log("charging receiver registered")
        } catch (t: Throwable) {
            // 每次安全轮询都会重试，失败日志不能每次打：否则会刷爆诊断输出。
            if (chargingReceiverFailures.add(t.javaClass.simpleName + ":" + t.message)) {
                log("charging receiver failed: $t")
            }
        }
    }

    /** Let the system re-render the card from the fields we just wrote. */
    private fun renderWithSystem(ctrl: Any?): Boolean {
        if (ctrl == null) return false
        if (!inRender.compareAndSet(false, true)) return false
        try {
            XposedHelpers.callMethod(ctrl, "updateUi")
        } catch (_: Throwable) {
        } finally {
            inRender.set(false)
        }
        // A host exception can follow a partial rebuild, so recollect after any attempt.
        return true
    }

    /** Writes the precise level and returns a short diagnostic string. */
    private fun setBatteryText(named: Map<String, View>, idName: String, level: Int): String {
        val v = named[idName] ?: return idName + "=miss"
        val tv = when (v) {
            is TextView -> v
            // A container id may wrap the row label ("左耳") + the value ("-"): only ever
            // reuse a child that already looks like a battery value, never the label.
            is ViewGroup -> findBatteryValueText(v)
            else -> null
        } ?: return idName + "=novalue(" + v.javaClass.simpleName + ")"
        setIfChanged(tv, batteryText(level))
        return idName + "=\"" + tv.text + "\""
    }

    private fun batteryText(level: Int): String = if (level in 0..100) "$level%" else "-"

    /** 1–3 digits and nothing else — the old inline `Regex("\\d{1,3}")` allocated per call. */
    private fun isPlainNumber(t: String): Boolean {
        if (t.isEmpty() || t.length > 3) return false
        for (i in t.indices) {
            val c = t[i]
            if (c < '0' || c > '9') return false
        }
        return true
    }

    private fun findBatteryValueText(v: ViewGroup): TextView? {
        for (i in 0 until v.childCount) {
            val child = v.getChildAt(i)
            if (child is TextView) {
                val t = child.text?.toString().orEmpty().trim()
                if (t == "-" || t == "--" || t.contains('%') || isPlainNumber(t)) {
                    return child
                }
            }
            if (child is ViewGroup) findBatteryValueText(child)?.let { return it }
        }
        return null
    }

    /** Re-writing the same text still invalidates the row; skip those writes. */
    private fun setIfChanged(tv: TextView, value: String) {
        expectedBatteryText[tv] = value
        if (tv.text?.toString() != value) tv.text = value
        watchReverts(tv)
    }

    /** Find the exact authorized card root for a battery value, not a neighboring settings row. */
    private fun ownedBatteryRoot(view: View): View? {
        var candidate: View? = view
        while (candidate != null) {
            val support = rootSupports[candidate]
            if (support != null && DeviceSupport.isCurrentEnhanced(support)) return candidate
            candidate = candidate.parent as? View
        }
        return null
    }

    /** Coalesce host writes into one main-loop repair, without Binder reads or tree traversal. */
    private fun queueHostTextRepair(view: TextView) {
        if (pagePaused) return
        val root = ownedBatteryRoot(view) ?: return
        val owner = paintedOwner?.takeIf { current(it) && it.root.get() === root } ?: return
        val wanted = expectedBatteryText[view] ?: return
        if (view.text?.toString() == wanted) return
        pendingTextRepairs[view] = TextRepair(owner, wanted)
        if (hostTextRepairPending != null) return
        val task = Runnable {
            hostTextRepairPending = null
            val repairs = pendingTextRepairs.entries.map { it.key to it.value }
            pendingTextRepairs.clear()
            repairs.forEach { (target, repair) ->
                if (!current(repair.owner) || expectedBatteryText[target] != repair.expected)
                    return@forEach
                val ownedRoot = repair.owner.root.get() ?: return@forEach
                if (ownedRoot.windowVisibility != View.VISIBLE) return@forEach
                var parent: View? = target
                while (parent != null && parent !== ownedRoot) parent = parent.parent as? View
                if (parent === ownedRoot) setIfChanged(target, repair.expected)
            }
        }
        hostTextRepairPending = task
        // Posting avoids TextWatcher recursion and repairs before the next scheduled frame.
        mainHandler.post(task)
    }

    private fun batteryEventKey(
        support: DeviceSupportRegistry.Lease,
        display: me.hyperpods.bridge.backend.ControlUiSnapshot
    ) = BatteryEventKey(support,
        display.booleanValues["notification_battery_fresh"] == true,
        display.textValues["battery_sequence"].orEmpty(),
        display.textValues["battery_reading_at"].orEmpty(),
        display.intValues["battery_left"] ?: -1,
        display.intValues["battery_right"] ?: -1,
        display.intValues["battery_case"] ?: -1,
        display.booleanValues["battery_left_charging"] == true,
        display.booleanValues["battery_right_charging"] == true,
        display.booleanValues["battery_case_charging"] == true)

    /**
     * 已经报告过「被写回 -」的控件名（每个控件只报一次调用栈）。
     *
     * 为什么要节流：宿主重置文案是按它自己的节奏来的（合盖 / 摘耳机 / 轮询都会触发），
     * 一次戴上取下就可能几十次，而每次都要抛异常取栈 + 写 logcat。
     * 下面 watchReverts 里那段注释记录过教训：不加节流，几分钟就能把 logcat 缓冲冲掉，
     * 别的诊断全被挤走。
     */
    private val resetReported = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** 两次重置报告之间的最小间隔（全局）—— 只用来确认“谁在写”，不需要每次都知道。 */
    @Volatile private var lastResetReportAt = 0L

    private const val RESET_REPORT_MIN_INTERVAL_MS = 30_000L

    /**
     * 「要不要现在报告这次重置」的判据（2026-10-21 修，审查 xposed.md S4-1）。
     *
     * 同一控件只报一次；全局 30 秒内不重复。
     * **它与取栈刻意分成两个函数**：`callerStack()` 要 new 一个 Throwable 取栈，不便宜，
     * watcher 可能在密集宿主重绘期间被反复调用 —— 不能每次都取栈。
     */
    private fun shouldReportReset(viewName: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastResetReportAt != 0L && now - lastResetReportAt < RESET_REPORT_MIN_INTERVAL_MS) return false
        if (!synchronized(resetReported) { resetReported.add(viewName) }) return false
        lastResetReportAt = now
        return true
    }

    /**
     * 把一次重置（连同调用栈）打进日志。
     *
     * 栈由调用方传进来，**不是**在这里取：`callerStack()` 遇到 `me.hyperpods` 帧就 break
     * （它要停在「我们的调度帧」之前）。若在本函数里取栈，栈顶第一个非 watcher 帧就是本函数自己
     * → 立刻 break → 只能打出空串。所以必须在 afterTextChanged 里取。
     */
    private fun reportReset(viewName: String, stack: String) {
        log("value view " + viewName + " was reset to '-' by:" + stack)
    }

    /**
     * HyperOS 4 puts the card's "-" back on its own schedule. The watcher names the code that
     * does it, which is the difference between hiding the flash with a faster poll and hooking
     * the reset itself.
     */
    private fun watchReverts(tv: TextView) {
        // 每条视图只挂一个 watcher；重复宿主绘制不会累加监听器或诊断日志：
        // 否则每拍都要 remove+add 一次监听器，还会把 "watching value view" 刷满 logcat
        // （2026-10-03 实测几分钟就把缓冲区冲掉，其他诊断全被挤走）。
        if (synchronized(watchers) { watchers.containsKey(tv) }) return
        // The watcher itself does not reference the view, so a WeakHashMap lets the view (and the
        // listener attached to it) go when the page is rebuilt. Keying by identityHashCode — what
        // this used to do — both collides and, worse, let a second watcher pile onto the same view
        // after releasePage cleared the key set.
        // 2026-10-21 修（审查 xposed.md S4-1）：**这个监听器原来是空实现** ——
        // afterTextChanged 里算出 t 之后只有一句 return，既不报告、也不调 callerStack()，
        // 而下面第 804 行却打印「watching value view … for resets」，让人以为它会告诉你
        // 谁把 "-" 写回来了。callerStack() 因此成了全仓零调用的死代码。
        //
        // 现在让它真的干活：一旦文案被宿主改回 "-"，就把调用栈打出来 ——
        // 这正是上面 KDoc 说的「区分『用更快的轮询遮住闪烁』和『直接 hook 那次重置』」。
        // The WeakHashMap must not retain a view through its listener value.
        val weakView = WeakReference(tv)
        val viewName = idNameOf(tv)
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val view = weakView.get() ?: return
                val t = s?.toString()?.trim().orEmpty()
                if (expectedBatteryText[view] == t) return
                // Reassert any host value change (including stale 10%-step values) before the
                // next poll. Logging remains limited to the old placeholder diagnostic path.
                queueHostTextRepair(view)
                if ((t == "-" || t == "--") && shouldReportReset(viewName))
                    reportReset(viewName, callerStack())
            }
        }
        val stale = synchronized(watchers) { watchers.put(tv, watcher) }
        if (stale != null) {
            try {
                tv.removeTextChangedListener(stale)
            } catch (_: Throwable) {
            }
        }
        try {
            tv.addTextChangedListener(watcher)
            log("watching value view " + idNameOf(tv) + " for resets")
        } catch (_: Throwable) {
        }
    }

    /** Who is rewriting the card, with the platform frames filtered out. */
    private fun callerStack(): String {
        val sb = StringBuilder()
        var kept = 0
        for (f in Throwable().stackTrace) {
            val cn = f.className
            // The watcher itself is the top frame; skipping it is what makes the rest readable.
            if (cn.contains("watchReverts")) continue
            if (cn.startsWith("me.hyperpods")) break
            if (cn.startsWith("java.") || cn.startsWith("javax.") || cn.startsWith("kotlin.")) continue
            if (cn.startsWith("android.text.") || cn.startsWith("android.view.") ||
                cn.startsWith("android.widget.")
            ) continue
            sb.append("\n      at ").append(cn).append('.').append(f.methodName)
                .append(':').append(f.lineNumber)
            if (++kept >= 6) break
        }
        return sb.toString()
    }

    /**
     * Fill the battery card's "-" placeholders. Each placeholder is matched to the column
     * label (左耳 / 右耳 / 充电盒) that shares its horizontal position, so a partially filled
     * card (say the right bud is still "-") is repaired without touching the columns the
     * system already answered.
     */
    private fun overlayPercentLabels(
        root: View,
        values: List<TextView>,
        left: Int,
        right: Int,
        caseB: Int,
        labels: List<TextView>
    ) {
        // 兜底根是**整页 decor** 时不许跑：那会把整页里所有「纯数字 / NN%」的 TextView 都当成
        // 电量格，只要它落在某个中文标签 200px 内就会被改写成 "NN%"。宁可这条腿不生效。
        if (root === SettingsInjector.currentDecorView()) {
            if (lastSkipReason != "decor-root") {
                lastSkipReason = "decor-root"
                log("overlay 跳过：根视图是整页 decor，不是电池卡子树")
            }
            return
        }
        dumpLabels(root, values)
        if (values.isEmpty()) return
        val before = values.joinToString("/") { it.text?.toString().orEmpty() }

        val wanted = intArrayOf(left, right, caseB)

        // Labels and values live in *different* parents (one LinearLayout per column), so
        // parent-relative left/right is identical for all three columns: compare real screen
        // positions instead. The matching lives in BatterySlotMatcher, because the rule that
        // matters ("an unknown component still owns its column, so old text becomes -") is
        // unit-tested without a view hierarchy.
        val anchorLeft = ArrayList<Int>()
        val anchorRight = ArrayList<Int>()
        val anchorSlot = ArrayList<Int>()
        for (a in labels) {
            val slot = slotForLabel(a.text?.toString().orEmpty().trim())
            if (slot < 0) continue
            val loc = IntArray(2)
            a.getLocationOnScreen(loc)
            anchorLeft.add(loc[0])
            anchorRight.add(loc[0] + a.width)
            anchorSlot.add(slot)
        }

        val placeholders = ArrayList<TextView>()
        val placeholderX = ArrayList<Int>()
        for (tv in values) {
            // 不只看占位符：填好数字之后它们不再是 "-"，若在此过滤掉，系统写回的 10% 级旧值
            // 就再也没有机会被改回精确值（实测：第一轮 applied=false 有日志，之后连日志都没有了）。
            placeholders.add(tv)
            placeholderX.add(screenCenterX(tv))
        }

        val plan = BatterySlotMatcher.plan(
            placeholderX.toIntArray(),
            anchorLeft.toIntArray(),
            anchorRight.toIntArray(),
            anchorSlot.toIntArray(),
            wanted,
            LABEL_MATCH_TOLERANCE_PX
        )
        var assigned = 0
        for (i in placeholders.indices) {
            val slot = plan[i]
            if (slot < 0) continue
            setIfChanged(placeholders[i], batteryText(wanted[slot]))
            assigned++
        }

        val after = values.joinToString("/") { it.text?.toString().orEmpty() }
        if (before != after) {
            log("labels $before -> $after (labels=${anchorSlot.size} assigned=$assigned pool=${values.size})")
        } else if (assigned == 0 && wanted.isNotEmpty()) {
            // 一行都没改、也一行都不打的话，"数字永远不出现"就没法查：这里留一条原因。
            // anchorSlot 为空 = 一个「左/右/充电盒」标签都没认出来（英文界面或标签未 inflate）。
            log("labels unchanged: assigned=0 pool=${values.size} anchors=${anchorSlot.size} " +
                "(no Chinese anchors — English labels are not matched)")
        }
    }

    private fun slotForLabel(text: String): Int = when {
        text.contains("左") -> SLOT_LEFT
        text.contains("右") -> SLOT_RIGHT
        text.contains("充") || text.contains("盒") -> SLOT_CASE
        else -> -1
    }

    private fun isPlaceholder(tv: TextView): Boolean {
        val t = tv.text?.toString().orEmpty().trim()
        return t == "-" || t == "--"
    }

    /** 左耳 / 右耳 / 充电盒 label TextViews of the AirPods battery card. */
    private fun collectLabelTextViews(v: View, out: MutableList<TextView>) {
        collectLabelTextViews(v, out, 0, WalkBudget())
    }

    private fun collectLabelTextViews(v: View, out: MutableList<TextView>, depth: Int, budget: WalkBudget) {
        if (depth > WALK_MAX_DEPTH || budget.exhausted()) return
        if (v is TextView) {
            val t = v.text?.toString().orEmpty().trim()
            if (v.visibility == View.VISIBLE && v.isAttachedToWindow &&
                v.width > 0 && v.height > 0 &&
                (t == "左耳" || t == "右耳" || t == "充电盒" || t == "左" || t == "右")
            ) {
                out.add(v)
            }
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                collectLabelTextViews(v.getChildAt(i), out, depth + 1, budget)
            }
        }
    }

    /** One-off: what does the battery card actually contain? */
    private fun dumpLabels(root: View, labels: List<TextView>) {
        if (dumpedLabels) return
        try {
            val sb = StringBuilder("battery card labels: ").append(labels.size)
            val loc = IntArray(2)
            for (tv in labels) {
                tv.getLocationOnScreen(loc)
                val p = tv.parent as? View
                sb.append('\n').append("  \"").append(tv.text).append("\" @")
                    .append(loc[0]).append(',').append(loc[1])
                    .append(' ').append(tv.width).append('x').append(tv.height)
                    .append(" id=").append(idNameOf(tv))
                    .append(" parent=").append(p?.javaClass?.simpleName).append(':').append(idNameOf(p))
            }
            // 这份 dump 的唯一用途就是「卡片里到底有什么」——原来建完 StringBuilder 从不输出，
            // 还把 dumpedLabels 先置上了，于是唯一的诊断永远是空的。
            log(sb.toString())
            dumpedLabels = true
        } catch (t: Throwable) {
            log("dumpLabels fail: $t")
        }
    }

    private fun idNameOf(v: View?): String {        if (v == null) return "-"
        val id = v.id
        if (id == View.NO_ID || id == 0) return "-"
        return try {
            v.resources.getResourceEntryName(id)
        } catch (_: Throwable) {
            "?"
        }
    }

    /**
     * Battery value TextViews: "-" / "--" placeholders or a bare "NN" / "NN%".
     * Unlaid-out / hidden stubs must be skipped (the profile has a 0x0 "-" view at the very
     * top), and long labels that merely mention a percentage ("当前 0%（…）") must not be
     * mistaken for a slot.
     */
    /**
     * Does this label look like a battery reading: "-", "--", "80", "100%"?
     *
     * Character scan instead of a Regex: this runs for every visible TextView visited during a
     * full safety pass, and `matches(Regex(…))` allocated a fresh Pattern each time.
     */
    private fun isValueText(t: String): Boolean {
        if (t.isEmpty()) return false
        if (t == "-" || t == "--") return true
        val body = if (t.endsWith('%')) t.substring(0, t.length - 1) else t
        if (body.isEmpty() || body.length > 3) return false
        for (i in body.indices) {
            val c = body[i]
            if (c < '0' || c > '9') return false
        }
        return true
    }

    /** Depth/visit budget for the tree walks below: these run on a timer on the main thread. */
    private const val WALK_MAX_DEPTH = 40
    private const val WALK_MAX_NODES = 4000

    private class WalkBudget {
        var nodes = 0
        fun exhausted(): Boolean = ++nodes > WALK_MAX_NODES
    }

    private data class BatteryViews(
        val values: MutableList<TextView> = ArrayList(),
        val labels: MutableList<TextView> = ArrayList(),
        val named: MutableMap<String, View> = LinkedHashMap()
    )
    /** One bounded traversal supplies every lookup in this full paint. */
    private fun collectBatteryViews(root: View): BatteryViews {
        val result = BatteryViews()
        val budget = WalkBudget()
        fun visit(view: View, depth: Int) {
            if (depth > WALK_MAX_DEPTH || budget.exhausted()) return
            val name = idNameOf(view)
            if (name != "-" && name != "?") result.named.putIfAbsent(name, view)
            if (view is TextView && view.visibility == View.VISIBLE && view.isAttachedToWindow &&
                view.width > 0 && view.height > 0) {
                val text = view.text?.toString().orEmpty().trim()
                if (isValueText(text)) result.values.add(view)
                if (text == "左耳" || text == "右耳" || text == "充电盒" || text == "左" || text == "右")
                    result.labels.add(view)
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
        }
        visit(root, 0)
        return result
    }

    private fun collectValueTextViews(v: View, out: MutableList<TextView>) {
        collectValueTextViews(v, out, 0, WalkBudget())
    }

    private fun collectValueTextViews(v: View, out: MutableList<TextView>, depth: Int, budget: WalkBudget) {
        if (depth > WALK_MAX_DEPTH || budget.exhausted()) return
        if (v is TextView) {
            val t = v.text?.toString().orEmpty().trim()
            if (v.visibility == View.VISIBLE && v.isAttachedToWindow &&
                v.width > 0 && v.height > 0 && isValueText(t)
            ) {
                out.add(v)
            }
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                collectValueTextViews(v.getChildAt(i), out, depth + 1, budget)
            }
        }
    }

    private fun screenCenterX(v: View): Int {
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return loc[0] + v.width / 2
    }

    private fun findViewByIdName(root: View, idName: String): View? {
        return findViewByIdNameRec(root, idName)
    }

    private fun findViewByIdNameRec(v: View, idName: String): View? =
        findViewByIdNameRec(v, idName, 0, WalkBudget())

    private fun findViewByIdNameRec(v: View, idName: String, depth: Int, budget: WalkBudget): View? {
        if (depth > WALK_MAX_DEPTH || budget.exhausted()) return null
        try {
            val id = v.id
            if (id != View.NO_ID && id != 0) {
                val name = try {
                    v.resources.getResourceEntryName(id)
                } catch (_: Throwable) {
                    null
                }
                if (name == idName) return v
            }
        } catch (_: Throwable) {
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findViewByIdNameRec(v.getChildAt(i), idName, depth + 1, budget)
                    ?.let { return it }
            }
        }
        return null
    }

    private fun findRootView(obj: Any): View? {
        try {
            val wr = XposedHelpers.getObjectField(obj, "mRootView")
            when (wr) {
                is View -> return wr
                is java.lang.ref.WeakReference<*> -> return wr.get() as? View
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun rememberController(obj: Any?) {
        if (obj == null) return
        findContext(obj)?.let { ctx ->
            DeviceSupport.install(ctx)
            if (removeSupportListener == null) removeSupportListener = DeviceSupport.onChanged {
                if (rootSupports.values.any { !DeviceSupport.isCurrentEnhanced(it) }) releasePage()
            }
        }
        val support = DeviceSupport.enhancedLease(DeviceSupport.target(obj)) ?: return
        val previous = controllerSupports[obj]
        if (previous != null && previous != support) {
            releasePage()
            rememberController(obj)
            return
        }
        controllerSupports[obj] = support
        findRootView(obj)?.let { rootSupports[it] = support }
        findContext(obj)?.applicationContext?.let(::ensureService)
        synchronized(controllers) {
            val it = controllers.iterator()
            while (it.hasNext()) {
                val seen = it.next().get()
                if (seen == null || seen === obj) it.remove()
            }
            controllers.add(WeakReference(obj))
            while (controllers.size > MAX_CONTROLLERS) controllers.removeAt(0)
        }
    }

    /**
     * Every tree the card may currently live in: the caller's hint, each controller instance the
     * hooks have seen (newest first), the last root we painted, and finally the page's decor view.
     *
     * The page throws the card's view tree away whenever it is rebuilt, and a controller captured
     * earlier then points at that dead tree — writing there is silent, which is exactly the
     * "battery shows once and then goes back to -" report. The decor view is the one reference
     * that always tracks what is really on screen.
     */
    private fun candidateRoots(hint: View?, ctrl: Any?): List<View> {
        val out = ArrayList<View>(6)
        fun add(v: View?) {
            if (v == null) return
            for (seen in out) if (seen === v) return
            if (!DeviceSupport.isCurrentEnhanced(rootSupports[v])) return
            out.add(v)
        }
        add(hint)
        add(ctrl?.let { findRootView(it) })
        synchronized(controllers) {
            for (i in controllers.indices.reversed()) {
                add(controllers[i].get()?.let { findRootView(it) })
            }
        }
        add(lastRoot?.get())
        add(SettingsInjector.currentDecorView())
        return out
    }

    /** The first candidate that is actually on screen, so writes cannot land on a dead tree. */
    private fun attachedRoot(hint: View?, ctrl: Any?): View? {
        for (v in candidateRoots(hint, ctrl)) {
            if (v.isAttachedToWindow) {
                rememberRoot(v)
                return v
            }
        }
        return null
    }

    private fun findContext(obj: Any): Context? {
        try {
            val wr = XposedHelpers.getObjectField(obj, "mContext")
            when (wr) {
                is Context -> return wr
                is java.lang.ref.WeakReference<*> -> return wr.get() as? Context
            }
        } catch (_: Throwable) {
        }
        return null
    }

    fun releasePage() {
        invalidateRead()
        pagePaused = false
        visibilityWake.clear()
        visibilityWake.resume()
        restorePresentation()
        removeSupportListener?.invoke(); removeSupportListener = null
        nativeIcons.clear()
        lastIconFailure = null
        lastIconLog = null
        lastIconLogAt = 0L
        lastPollFailLog = null
        lastPollFailLogAt = 0L
        // 下次进页面要立刻绑，不能被上一页的冷却挡住。
        lastRebindAt = 0L
        overlayPending?.let { mainHandler.removeCallbacks(it) }
        pollRunnable?.let { mainHandler.removeCallbacks(it) }
        reassertPending?.let { mainHandler.removeCallbacks(it) }
        hostTextRepairPending?.let { mainHandler.removeCallbacks(it) }
        overlayPending = null
        pollRunnable = null
        reassertPending = null
        hostTextRepairPending = null
        pendingTextRepairs.clear()
        firstFillDone = false
        lastOverlayLog = null
        dumpedLabels = false
        // 页面关掉就清掉充电位：下次进来会重新问服务要一次（ACTION_REQUEST_STATE），
        // 不能让上一次页面的"在充电"跟着走。
        chargingLeft = false
        chargingRight = false
        chargingCase = false
        chargingAtMs = 0L
        chargingPresentation.reset()
        lastRenderedChg = null
        lastChgBits = null
        stateCtxRef = null
        mainHandler.removeCallbacks(chargingExpiry)
        latestServiceBatterySnapshot = null
        lastServiceBatteryKey = null
        lastServiceBatteryRoot = null
        chargingFieldFailures.clear()
        loggedNotReady = false
        lastSkipReason = null
        pollTicks = 0
        lastApplyAt = null
        forgetTickCache()
        synchronized(controllers) { controllers.clear() }
        // Detach the listeners for real — clearing the key set left them attached to the views, so
        // the next visit added a second watcher to every surviving view.
        synchronized(watchers) {
            for ((tv, w) in watchers) {
                try {
                    tv.removeTextChangedListener(w)
                } catch (_: Throwable) {
                }
            }
            watchers.clear()
        }
        expectedBatteryText.clear()
        lastRoot = null
        // 2026-10-20 审查 S3：充电状态接收器也要注销。原来这里把控制器/监听器/轮询/服务绑定
        // 全都清了，唯独漏了它 —— 而它是注册在**设置进程**的 Context 上的动态接收器：
        // 每次进出页面都会多挂一个，每个都把整张卡片的字段状态闭包住。
        runCatching {
            val r = chargingReceiver
            val c = chargingReceiverContext
            if (r != null && c != null) c.unregisterReceiver(r)
        }
        chargingReceiver = null
        chargingReceiverContext = null
        chargingReceiverRegistered = false
        val context = boundContext
        boundContext = null
        if (bound && context != null) runCatching { context.unbindService(connection) }
        control = null
        bound = false
        connection = newConnection()
    }

    private fun ensureService(appContext: Context?) {
        if (appContext == null) return
        val now = SystemClock.uptimeMillis()
        // 每拍都会问到这里：冷却期内既不重试、也不把刚发出、还在等 onServiceConnected 的绑定判死（见 BindRetryPolicy）。
        val action = BindRetryPolicy.decide(bound, control != null, now, lastRebindAt, REBIND_COOLDOWN_MS)
        if (action == BindRetryPolicy.Action.READY || action == BindRetryPolicy.Action.WAIT) return
        lastRebindAt = now
        if (action == BindRetryPolicy.Action.REBIND) {
            // The binding is registered but the service is gone (process killed, OOM). The old
            // "if (bound) return" then left the injector stuck on a dead binding: every poll
            // bailed out silently until the page was reopened.
            val stale = boundContext
            withdrawCharging()
            latestServiceBatterySnapshot = null
            boundContext = null
            bound = false
            control = null
            if (stale != null) runCatching { stale.unbindService(connection) }
            invalidateRead()
            connection = newConnection()
            log("control lost, rebinding")
        }
        for (pkg in servicePackages) {
            try {
                val intent = Intent(SERVICE_ACTION).setComponent(ComponentName(pkg, SERVICE_CLASS))
                appContext.startForegroundService(intent)
            } catch (_: Throwable) {
            }
            try {
                val intent = Intent(SERVICE_ACTION).setComponent(ComponentName(pkg, SERVICE_CLASS))
                if (appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
                    boundContext = appContext
                    bound = true
                    log("bind $pkg ok")
                    return
                }
            } catch (t: Throwable) {
                log("bind $pkg: $t")
            }
        }
    }

    private var connection: ServiceConnection = newConnection()
    private fun newConnection(): ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (connection !== this || boundContext == null) return
            // A replacement Binder is not evidence that an old charging observation is current.
            withdrawCharging()
            latestServiceBatterySnapshot = null
            invalidateRead()
            control = IAirPodsControl.Stub.asInterface(service)
            bound = true
            log("control connected")
            // Page binding must not create a new control channel or switch audio.
            // Refresh UI once connected
            mainHandler.post {
                if (connection !== this || boundContext == null || pagePaused) return@post
                // 与 schedulePreciseOverlay / scheduleReassert / 轮询拍同一写法：投递到主 Looper 的
                // Runnable 抛出就是设置闪退。原来四处里只有这一处没包。
                try {
                    val root = lastRoot?.get()
                    val ctx = root?.context
                    // ctrl 传 null（原先那个缓存字段恒为 null）;根视图候选链会兜到 controllers / decor view。
                    if (ctx != null) applyPreciseBattery(null, root, ctx, forceFull = true)
                } catch (t: Throwable) {
                    log("first fill after bind failed: ${t.javaClass.simpleName} ${t.message}")
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (connection !== this) return
            withdrawCharging()
            latestServiceBatterySnapshot = null
            invalidateRead()
            control = null
        }
        override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName?) = onServiceDisconnected(name)
    }

    /** Logs at most once per skip reason; the silent returns hid every failure mode. */
    private fun skipOnce(reason: String?) {
        if (reason == lastSkipReason) return
        lastSkipReason = reason
        if (reason != null) log("poll skip: $reason")
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        XposedBridge.log("$TAG: $msg")
    }
}
