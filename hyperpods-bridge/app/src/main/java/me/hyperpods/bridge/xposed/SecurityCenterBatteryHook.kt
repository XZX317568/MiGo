package me.hyperpods.bridge.xposed

import android.app.AndroidAppHelper
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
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
import me.hyperpods.bridge.protocol.OfficialHeadsetSlotLayout
import me.hyperpods.bridge.protocol.WidgetDisplayContract
import me.hyperpods.bridge.protocol.WidgetLayoutContract
import me.hyperpods.bridge.protocol.WidgetBatteryFreshness
import me.hyperpods.bridge.protocol.WidgetChargeContract

/**
 * 手机管家「设备电量」原生小组件接入。
 *
 * 真机上的 MAML（2026-10-22 从桌面组件包读出，2x1 05ac30fa / 2x2 f45ca1ae）约定：
 *  · headsetBattery            → 类型 3，官方图标是一对耳机，level > 0 才画
 *  · gamingControllerBattery   → 类型 5，游戏手柄
 *  · wearableBattery + type    → 类型 1 手环 / 2 手表
 *  · 排序是「耳机、摄影手柄、游戏手柄、穿戴、手机」，没有左/右/充电仓三个耳机槽
 *
 * 按 OfficialHeadsetSlotLayout 分配左耳、右耳与盒子，只借用空槽，真手柄/真穿戴不覆盖。
 * 已打补丁的 MAML 按槽位归属广播画单耳/盒子图标。
 *
 * 数据通路：
 *   AACP（App 进程）→ SecurityCenterBatteryFeed → 本进程接收器 → feed 缓存
 *   → query 时改 Cursor → notifyChange 让 MAML 重查
 *
 * 快路径：WidgetProvider 自己的 query 会对每台已连接设备 connectGatt，超时 1 秒。
 * 电量一变就 notifyChange 的话，这条会变成手机管家卡顿。
 * 所以第一次仍走原查询（拿到手表/手柄的真值并缓存），之后 90 秒内直接用缓存拼 Cursor，
 * 不再进原来的 GATT 扫描。缓存过期才再跑一次原查询。
 *
 * 不接 Metadata 反射写（原 BatteryMetadataBridge，2026-11-22 已删；当年卡顿的另一条嫌疑）。
 */
object SecurityCenterBatteryHook {

    private const val TAG = "HyperPods/SecBatt"

    private const val AUTHORITY_PATH = BatteryFeedContract.WIDGET_PATH

    /** 断连时 App 会发 clear。这个 TTL 只兜「App 被杀、没来得及发 clear」。 */
    private const val FEED_TTL_MS = WidgetBatteryFreshness.TTL_MS

    /**
     * 手表/手柄缓存多久后必须再跑一次原查询。
     * 太短 = 电量刷新又撞上 connectGatt；太长 = 摘掉手表后小组件还留着旧电量。
     */
    private const val PERIPHERAL_TTL_MS = 90_000L

    /** 槽位归属广播的补发间隔（桌面重载时那一包会丢，靠补发自愈）。 */
    private const val LAYOUT_RESEND_MS = 5_000L

    /** 查询发现没有新鲜读数时，向 App 要一次补发的限流（查询很频繁，不能每次都广播）。 */
    private const val FRESH_REQUEST_THROTTLE_MS = 30_000L

    private const val COL_HEADSET = "headsetBattery"
    private const val COL_WEARABLE = "wearableBattery"
    private const val COL_WEARABLE_TYPE = "wearableType"
    private const val COL_GAMEPAD = "gamingControllerBattery"
    private const val COL_KEYBOARD = "keyBoardBattery"

    private val COLUMNS = arrayOf(
        COL_WEARABLE,
        COL_WEARABLE_TYPE,
        COL_HEADSET,
        COL_GAMEPAD,
        COL_KEYBOARD,
    ) + WidgetDisplayContract.columns

    /** App 进程推过来的最近一组电量。 */
    private data class Feed(val left: Int, val right: Int, val caseB: Int, val atElapsed: Long,
        val support: DeviceSupportRegistry.Lease,
        val publication: DeviceSupportRegistry.FeedPublication?)

    /** 原查询里手表/手柄/键盘的值；仅在当前 AirPods 不与其他原生耳机争槽时覆盖耳机槽。 */
    private data class Peripherals(
        val wearable: String?,
        val wearableType: Int,
        val gamepad: Int,
        val keyboard: Int,
        val atElapsed: Long,
    )

    @Volatile private var feed: Feed? = null
    private val expiryHandler by lazy { Handler(Looper.getMainLooper()) }
    private var expiryTask: Runnable? = null
    // Layout 重发不代表桌面读过新期限。只记录实际交出的带章 Cursor 的读数时刻。
    @Volatile private var cursorReadingAtMs = 0L
    private const val DISPLAY_REFRESH_LEAD_MS = 60_000L
    private var displayRefreshTask: Runnable? = null
    @Volatile private var peripherals: Peripherals? = null

    @Volatile private var installed = false

    /** 授权/增强闸门的重绘订阅只装一次；晚到的开闸也要正触一次查询。 */
    @Volatile private var gateListenersInstalled = false
    /** 订阅时的宿主 Context（闸门回调时不再依赖 currentApplication 一定存在）。 */
    @Volatile private var gateCtx: Context? = null
    /** 见 [FRESH_REQUEST_THROTTLE_MS]。 */
    @Volatile private var lastFreshRequestAtMs = 0L

    /**
     * 最近一次算出来的槽位归属：App 请求重发时直接用它，不必等下一次查询。
     *
     * **必须带时间戳**：耳机断开（feed 过期/被 clear）之后这份归属就是过期的，而 MAML 的
     * `#hpSlotG==1` 直接决定第 2 格画右耳还是充电盒 —— 重发过期归属会让桌面继续画一个
     * 已经摘下的耳机。用与电量同一把尺子（[FEED_TTL_MS]）判定。
     */
    @Volatile private var lastSlots: OfficialHeadsetSlotLayout.Slots? = null
    @Volatile private var lastSlotsAtMs = 0L

    /** 上一次发给桌面的槽位归属（避免每次查询都广播）。 */
    @Volatile private var lastGameKind = -1
    @Volatile private var lastWearKind = -1
    @Volatile private var lastHeadsetIsRight = -1
    @Volatile private var lastLayoutAtMs = 0L

    /** 是否已经记过一条「这个 URI 不是我们的」（只记一次，别刷日志）。 */
    private val loggedForeignUri = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Bundle 版 query 重载是否真的挂上了。本 ROM 通常没有，日志不要把它说成失败。 */
    @Volatile private var bundleOverloadHooked = false

    /** 接收器是否已在手机管家进程注册（只注册一次；注册失败下次查询会重试）。 */
    @Volatile private var receiverInstalled = false
    @Volatile private var nativeReceiverInstalled = false
    @Volatile private var nativeSlotYielded = false

    /** beforeHook 走了快路径时，afterHook 不能再改 Cursor，也不能关掉我们刚交出去的那份。 */
    private val tookFastPath = ThreadLocal.withInitial { false }

    private val queryHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            tookFastPath.set(false)
            try {
                // 阶段 2D 授权闸门：未解锁 = 不改 Cursor（WidgetProvider 拿官方原样结果）。
                val providerCtx = param.thisObject?.let(::providerContext) ?: return
                if (!SystemEnhancementGate.isEnabled(providerCtx)) {
                    Log.d(TAG, "entitlement gate closed — widget cursor stays official")
                    return
                }
                val uri = param.args.getOrNull(0) as? Uri ?: return
                if (!isWidgetUri(uri)) return
                WidgetHostEvidenceReporter.queried(providerCtx, installed)
                ensureReceiver(param.thisObject)
                if (freshReport() == null) requestFreshStateIfStale(providerCtx)
                if (yieldToNativeHeadset(providerCtx)) return
                val report = freshReport()
                val cached = peripherals
                if (report != null && cached != null && peripheralFresh(cached)) {
                    val slots = OfficialHeadsetSlotLayout.resolve(
                        report.left,
                        report.right,
                        report.caseB,
                        cached.wearable,
                        cached.wearableType,
                        cached.gamepad,
                    )
                    if (hasOwnedReading(slots)) {
                        // ⚠ 先置标记再交出结果：反过来的话，交出之后 publishLayout 抛异常会让
                        // catch 打出一句名不副实的 "fast path skipped"，而结果其实已经换掉了，
                        // afterHook 还会再拿这个 MatrixCursor 走一遍 patchCursor。
                        val matrix = cursor(cached, slots, report) ?: return
                        tookFastPath.set(true)
                        param.result = matrix
                        // 快路径也必须告诉桌面槽位归属 —— 只发慢路径的话，绝大多数查询走快路径，
                        // 桌面永远收不到，图标就退回官方那套（真机 2026-10-22 踩到）。
                        publishLayout(param.thisObject, slots, skipYieldCheck = true)
                        Log.d(TAG, "fast path headset=${slots.headset} wearable=${slots.wearable}")
                    } else {
                        withdrawLayout(providerCtx)
                    }
                }
            } catch (t: Throwable) {
                // 结果已经交出去就不能再把标记清掉，否则 afterHook 会关掉那份 Cursor。
                if (tookFastPath.get() != true) {
                    Log.w(TAG, "fast path skipped: ${t.javaClass.simpleName}")
                }
            }
        }

        override fun afterHookedMethod(param: MethodHookParam) {
            runCatching {
                if (tookFastPath.get() == true) {
                    tookFastPath.set(false)
                    return
                }
                // 阶段 2D：慢路径同样过闸（beforeHook 早退后这里仍会执行）。
                val providerCtx = param.thisObject?.let(::providerContext) ?: return
                if (!SystemEnhancementGate.isEnabled(providerCtx)) return
                patchCursor(param)
            }.onFailure { Log.w(TAG, "query afterHook failed: ${it.javaClass.simpleName}") }
        }
    }

    fun installWithClassLoader(classLoader: ClassLoader?) {
        if (classLoader == null || installed) return
        val clz = try {
            XposedHelpers.findClass("com.miui.securitycenter.WidgetProvider", classLoader)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: WidgetProvider NOT found: ${t.javaClass.simpleName} ${t.message}")
            Log.e(TAG, "WidgetProvider not found", t)
            return
        }

        try {
            XposedHelpers.findAndHookMethod(
                clz,
                "query",
                Uri::class.java,
                Array<String>::class.java,
                String::class.java,
                Array<String>::class.java,
                String::class.java,
                queryHook,
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: install failed (query): $t")
            Log.e(TAG, "install failed (query)", t)
            return
        }

        try {
            XposedHelpers.findAndHookMethod(
                clz,
                "query",
                Uri::class.java,
                Array<String>::class.java,
                android.os.Bundle::class.java,
                android.os.CancellationSignal::class.java,
                queryHook,
            )
            bundleOverloadHooked = true
        } catch (t: Throwable) {
            // 本 ROM 的 WidgetProvider 只有 5 参重载，没有 Bundle 版。这是探测结果，不是失败。
            bundleOverloadHooked = false
            XposedBridge.log(
                "$TAG: query(Bundle overload) NOT hooked (absent on this ROM, 5-arg only): " +
                    t.javaClass.simpleName
            )
            Log.d(TAG, "no query(Bundle) overload: ${t.message}")
        }

        try {
            XposedHelpers.findAndHookMethod(
                clz,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        ensureReceiver(param.thisObject)
                    }
                },
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: provider onCreate NOT hooked: ${t.javaClass.simpleName}")
        }

        installed = true
        installGateListeners()
        XposedBridge.log(
            "$TAG: hooked WidgetProvider.query build=${FeatureUiInjector.BUILD_MARK} bundleOverload=$bundleOverloadHooked"
        )
        Log.i(TAG, "hooked WidgetProvider.query build=${FeatureUiInjector.BUILD_MARK} bundleOverload=$bundleOverloadHooked")
    }

    /**
     * 在手机管家进程注册接收器。权限沿用签名级 [BatteryFeedContract.PERMISSION]，
     * 由 OS 按签名校验发送方 —— 这里不能自己比 uid（发送方是 App 进程、接收方在
     * 手机管家进程，跨进程比 uid 必然误伤，见 retractions R17）。
     */
    private fun ensureReceiver(provider: Any) {
        val ctx = providerContext(provider) ?: return
        ensureNativeHeadsetObserver(ctx.applicationContext ?: ctx)
        if (receiverInstalled) return
        DeviceSupport.install(ctx)
        synchronized(this) {
            if (receiverInstalled) return
            try {
                val app = ctx.applicationContext ?: ctx
                val filter = IntentFilter(BatteryFeedContract.ACTION)
                filter.addAction(WidgetLayoutContract.ACTION_REQUEST)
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
                    app.registerReceiver(
                        receiver,
                        filter,
                        BatteryFeedContract.PERMISSION,
                        null,
                    )
                }
                receiverInstalled = true
                DeviceSupport.onChanged {
                    // 只处理「正在显示的这台被撤权」这一种；feed 已经是 null 时不发补发请求，
                    // 否则会和 App 的 REQUEST_STATE→replay 叠成广播回环。
                    val showing = feed
                    if (showing != null && !DeviceSupport.isCurrentDisplay(showing.support)) {
                        withdrawFeed(app)
                        notifyWidget(app)
                        requestFreshStateIfStale(app)
                    }
                }
                installGateListeners(app)
                val proc = try {
                    android.app.Application.getProcessName()
                } catch (_: Throwable) {
                    "?"
                }
                XposedBridge.log(
                    "$TAG: registered battery feed receiver in ${app.packageName} proc=$proc"
                )
                Log.i(TAG, "feed receiver registered in ${app.packageName} proc=$proc")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: feed receiver register failed: $t")
                Log.w(TAG, "feed receiver register failed", t)
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent?) {
            // 有任何 feed 流量就说明进程活着：闸门订阅在这里兜底装一次（不依赖 query）。
            installGateListeners(ctx)
            if (intent?.action == WidgetLayoutContract.ACTION_REQUEST) {
                if (yieldToNativeHeadset(ctx)) return
                // App 刚重建了桌面：立刻补发，不等下一次查询（否则第 2 格会画成官方手柄图标）。
                val slots = lastSlots
                val age = SystemClock.elapsedRealtime() - lastSlotsAtMs
                // 过期归属宁可不发：发了就是让桌面画一个已经摘下的耳机/盒子。
                if (!DeviceSupport.isCurrentDisplay(feed?.support) || slots == null || lastSlotsAtMs <= 0L || age !in 0 until FEED_TTL_MS) {
                    lastSlots = null
                    Log.i(TAG, "layout resend skipped: no fresh slots (age=" + age + "ms)")
                } else {
                    publishLayout(ctx, slots, force = true)
                    Log.i(TAG, "layout resent on app request G=" + slots.gameKind.code + " W=" + slots.wearKind.code)
                }
                return
            }
            if (intent?.action != BatteryFeedContract.ACTION) return
            val address = intent.getStringExtra(BatteryFeedContract.EXTRA_ADDRESS)
            if (address.isNullOrEmpty()) return
            if (intent.getBooleanExtra(BatteryFeedContract.EXTRA_CLEAR, false)) {
                // Validate the same exact publication as the Bluetooth host, not just its address.
                val showingFeed = feed
                if (!DeviceSupport.matchesFeedClear(intent, address,
                        showingFeed?.support, showingFeed?.publication)) return
                // 只撤「这条地址」：换目标时旧地址的 clear 不能把新设备的槽位一起抹掉。
                val showing = feed?.support?.address
                if (showing != null && !showing.equals(address, true)) {
                    Log.d(TAG, "feed clear for another address ignored addr=$address showing=$showing")
                    return
                }
                if (feed == null && lastSlots == null) return
                withdrawFeed(ctx)
                Log.i(TAG, "feed cleared by app addr=$address")
                notifyWidget(ctx)
                return
            }
            // 控制租约在 → 原路径；控制已让出（探针收尾）→ 读数租约（型号 + 读数时刻，10 分钟）。
            // 带章包以租约验证的采样时刻为准，补发缺少普通时间字段也不能从接收时重新计时。
            val stampedAt = if (DeviceSupport.hasFeedStamp(intent)) {
                val at = intent.getLongExtra(DeviceSupportChannel.EXTRA_FEED_READING_AT, 0L)
                if (intent.getLongExtra(BatteryFeedContract.EXTRA_READING_AT, at) != at) return
                at
            } else null
            val support = DeviceSupport.acceptDisplayFeed(intent, address) ?: return
            val left = intent.getIntExtra(BatteryFeedContract.EXTRA_LEFT, -1)
            val right = intent.getIntExtra(BatteryFeedContract.EXTRA_RIGHT, -1)
            val caseB = intent.getIntExtra(BatteryFeedContract.EXTRA_CASE, -1)
            val now = SystemClock.elapsedRealtime()
            val readingAt = stampedAt ?: intent.getLongExtra(BatteryFeedContract.EXTRA_READING_AT, now)
            if (!WidgetBatteryFreshness.isFresh(readingAt, now)) {
                val hadState = feed != null || lastSlots != null
                withdrawFeed(ctx)
                if (hadState) notifyWidget(ctx)
                return
            }
            val prev = feed?.takeIf { WidgetBatteryFreshness.isFresh(it.atElapsed, now) }
            val next = Feed(left, right, caseB, readingAt, support, DeviceSupport.feedPublication(intent)).takeIf {
                left in 0..100 || right in 0..100 || caseB in 0..100
            }
            val prevSlots = prev?.let { displayedSlots(it) }
            val nextSlots = next?.let { displayedSlots(it) }
            val prevNativeSlotYielded = nativeSlotYielded
            feed = next
            if (next == null) withdrawFeed(ctx)
            else {
                scheduleExpiry(ctx, next)
                yieldToNativeHeadset(ctx)
            }
            Log.i(TAG, "feed L=$left R=$right C=$caseB slots=$nextSlots addr=$address")
            // Compare every rendered value AND ownership, not just the left-priority headset.
            if (prevSlots != nextSlots || prevNativeSlotYielded != nativeSlotYielded) notifyWidget(ctx)
            else if (next != null && next.publication != null && !nativeSlotYielded &&
                nextSlots != null && hasOwnedReading(nextSlots)) {
                // 首次带章、换设备或期限缩短都不能等到旧期限再查。
                if (prev == null || prev.support != next.support || prev.publication == null ||
                    next.atElapsed < prev.atElapsed) {
                    notifyWidget(ctx)
                } else if (next.atElapsed > prev.atElapsed) {
                    refreshDisplayBeforeExpiry(ctx, next)
                }
            }
        }
    }

    /** 合并同值新采样。桌面已主动读到新期限时无需再触发 GATT 查询。 */
    private fun refreshDisplayBeforeExpiry(ctx: Context, next: Feed) {
        val shown = cursorReadingAtMs
        if (shown <= 0L || shown >= next.atElapsed) return
        val delay = WidgetBatteryFreshness.remainingMs(shown, SystemClock.elapsedRealtime()) - DISPLAY_REFRESH_LEAD_MS
        displayRefreshTask?.let { expiryHandler.removeCallbacks(it) }
        displayRefreshTask = null
        if (delay <= 0L) {
            notifyWidget(ctx)
            return
        }
        val task = Runnable {
            displayRefreshTask = null
            val latest = freshReport() ?: return@Runnable
            if (!nativeSlotYielded && cursorReadingAtMs == shown && latest.atElapsed > shown) notifyWidget(ctx)
        }
        displayRefreshTask = task
        expiryHandler.postDelayed(task, delay)
    }

    /** A dead App cannot send clear; the receiver must withdraw its own cached overlay. */
    private fun scheduleExpiry(ctx: Context, expected: Feed) {
        expiryTask?.let { expiryHandler.removeCallbacks(it) }
        val task = Runnable {
            if (feed !== expected) return@Runnable
            withdrawFeed(ctx)
            notifyWidget(ctx)
        }
        expiryTask = task
        expiryHandler.postDelayed(task,
            WidgetBatteryFreshness.remainingMs(expected.atElapsed, SystemClock.elapsedRealtime()))
    }

    private fun withdrawFeed(ctx: Context) {
        expiryTask?.let { expiryHandler.removeCallbacks(it) }
        expiryTask = null
        feed = null
        nativeSlotYielded = false
        withdrawLayout(ctx, force = true)
    }

    /** Keep the fresh report so the overlay can resume when the competing device disconnects. */
    private fun withdrawLayout(ctx: Context, force: Boolean = false) {
        if (!force && lastSlots == null && lastGameKind < 0 && lastWearKind < 0 && lastHeadsetIsRight < 0) return
        displayRefreshTask?.let { expiryHandler.removeCallbacks(it) }
        displayRefreshTask = null
        cursorReadingAtMs = 0L
        lastSlots = null
        lastSlotsAtMs = 0L
        lastGameKind = -1
        lastWearKind = -1
        lastHeadsetIsRight = -1
        lastLayoutAtMs = 0L
        // Also reset the variables held by an already loaded MAML, including older patches.
        me.hyperpods.bridge.protocol.WidgetHostBroadcasts.send(ctx, Intent(WidgetLayoutContract.ACTION)
            .putExtra(WidgetLayoutContract.EXTRA_SLOT_G, 0)
            .putExtra(WidgetLayoutContract.EXTRA_SLOT_W, 0)
            .putExtra(WidgetLayoutContract.EXTRA_SLOT_0, 0)
            .putExtra(WidgetLayoutContract.EXTRA_HAS_HEADSET, 0))
        me.hyperpods.bridge.protocol.WidgetHostBroadcasts.send(ctx, Intent(WidgetChargeContract.ACTION)
            .putExtra(WidgetChargeContract.EXTRA_CHARGE_LEFT, 0)
            .putExtra(WidgetChargeContract.EXTRA_CHARGE_RIGHT, 0)
            .putExtra(WidgetChargeContract.EXTRA_CHARGE_CASE, 0)
            .putExtra(WidgetChargeContract.EXTRA_VALID_UNTIL, 0L)
            .putExtra(WidgetChargeContract.EXTRA_VALID_UNTIL_SEC, 0)
            .putExtra(WidgetChargeContract.EXTRA_ART_ID, 0))
    }

    private fun yieldToNativeHeadset(ctx: Context): Boolean {
        val current = feed ?: return false
        val yielded = NativeHeadsetSlotOwner.competing(ctx, current.support.address)
        if (yielded != nativeSlotYielded) peripherals = null
        nativeSlotYielded = yielded
        if (yielded) withdrawLayout(ctx)
        return yielded
    }

    /** Platform protected events invalidate the 90-second peripheral cache without a polling loop. */
    private fun ensureNativeHeadsetObserver(ctx: Context) {
        if (nativeReceiverInstalled) return
        synchronized(this) {
            if (nativeReceiverInstalled) return
            runCatching {
                val filter = IntentFilter(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED).apply {
                    addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED)
                    addAction(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                    addAction(android.bluetooth.BluetoothDevice.ACTION_UUID)
                    addAction("android.bluetooth.device.action.BATTERY_LEVEL_CHANGED")
                }
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (feed == null) return
                        val before = nativeSlotYielded
                        yieldToNativeHeadset(context)
                        if (before != nativeSlotYielded) notifyWidget(context)
                    }
                }, filter)
                nativeReceiverInstalled = true
            }.onFailure { Log.d(TAG, "native headset observation unavailable: ${it.javaClass.simpleName}") }
        }
    }

    /** Reopening access asks the existing service for current facts, without reconnecting. */
    private fun requestFreshState(ctx: Context) {
        runCatching { ctx.sendBroadcast(Intent("me.hyperpods.bridge.REQUEST_STATE")
            .setPackage(me.hyperpods.bridge.ModuleContract.APPLICATION_ID),
            me.hyperpods.bridge.ModuleContract.A2DP_CONTROL_PERMISSION) }
    }

    /**
     * 查询来了却没有新鲜读数：请 App 把它保留的那份补发一次（30 秒限流）。
     * 这条补的是「接收器注册晚于第一包广播 → 桌面要空到下一次值变化」的窗口。
     */
    private fun requestFreshStateIfStale(ctx: Context) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFreshRequestAtMs in 0..FRESH_REQUEST_THROTTLE_MS) return
        lastFreshRequestAtMs = now
        Log.d(TAG, "no fresh feed; asking the app to republish")
        requestFreshState(ctx)
    }

    private fun hostContext(): Context? = try {
        AndroidAppHelper.currentApplication()
    } catch (_: Throwable) {
        null
    }

    /**
     * 冷进程里两个闸门都默认关闭，开闸之后槽位值可以一个字都没变 ——
     * 只靠「值变了才 notify」会让桌面一直停在官方 Cursor 上。订阅只装一次。
     */
    private fun installGateListeners(ctx: Context? = null) {
        if (ctx != null) gateCtx = ctx.applicationContext ?: ctx
        if (gateListenersInstalled) return
        synchronized(this) {
            if (gateListenersInstalled) return
            gateListenersInstalled = true
            SystemEnhancementGate.onChanged { onGateChanged() }
        }
    }

    /** 授权/增强开闸：有新鲜读数就正触一次重查，没有就问 App 要。 */
    private fun onGateChanged() {
        val ctx = gateCtx ?: hostContext() ?: return
        val report = freshReport()
        if (report == null) {
            withdrawFeed(ctx)
            notifyWidget(ctx)
            // 闸门翻转是低频事件，不走查询期限流 —— 否则刚在撤回时请求过的那一次会把开闸吞掉。
            requestFreshState(ctx)
            return
        }
        notifyWidget(ctx)
        publishLayout(ctx, displayedSlots(report), force = true)
    }

    /** 让 MAML 的 ContentProviderBinder 重新查一次。查的时候才改写 Cursor。 */
    private fun notifyWidget(ctx: Context) {
        try {
            ctx.contentResolver.notifyChange(Uri.parse(BatteryFeedContract.WIDGET_URI), null)
            Log.d(TAG, "notifyChange ${BatteryFeedContract.WIDGET_PATH}")
        } catch (t: Throwable) {
            Log.d(TAG, "notifyChange failed: ${t.javaClass.simpleName}")
        }
    }

    private fun providerContext(provider: Any): Context? {
        (provider as? android.content.ContentProvider)?.context?.let { return it }
        try {
            (XposedHelpers.callMethod(provider, "getContext") as? Context)?.let { return it }
        } catch (_: Throwable) {
        }
        return try {
            AndroidAppHelper.currentApplication()
        } catch (_: Throwable) {
            null
        }
    }

    private fun patchCursor(param: XC_MethodHook.MethodHookParam) {
        try {
            val uri = param.args.getOrNull(0) as? Uri ?: return
            if (!isWidgetUri(uri)) return
            ensureReceiver(param.thisObject)
            val ctx = providerContext(param.thisObject) ?: return
            if (yieldToNativeHeadset(ctx)) return

            val original = param.result as? Cursor
            // 原方法返回 null（provider 出错/无数据）时**不要**更新周边缓存：
            // 否则之后 90 秒的快路径会用一份「全空」的周边数据覆盖 Cursor，
            // 把官方本来有的手表/手柄/键盘一起抹掉。
            if (original == null) {
                Log.d(TAG, "query returned null; keep cached peripherals")
                return
            }
            val captured = capture(original)
            peripherals = captured

            val report = freshReport()
            if (report == null) {
                Log.d(TAG, "no fresh battery report; leave official cursor")
                requestFreshStateIfStale(ctx)
                return
            }
            // 用户要求左右耳分开：左耳→耳机槽，右耳→空着的穿戴槽（有真手表时不动它）。
            val slots = OfficialHeadsetSlotLayout.resolve(
                report.left,
                report.right,
                report.caseB,
                captured.wearable,
                captured.wearableType,
                captured.gamepad,
            )
            if (!hasOwnedReading(slots)) {
                withdrawLayout(ctx)
                Log.d(TAG, "no free slot for battery report; leave official cursor")
                return
            }

            val matrix = cursor(captured, slots, report) ?: return
            original?.close()
            param.result = matrix
            publishLayout(param.thisObject, slots, skipYieldCheck = true)
            val msg =
                "slots headset=${slots.headset} wearable=${slots.wearable}/${slots.wearableType} " +
                    "(real wearable=${captured.wearable}/${captured.wearableType}) " +
                    "gamepad=${captured.gamepad} keyboard=${captured.keyboard}"
            Log.i(TAG, msg)
            XposedBridge.log("$TAG: $msg")
        } catch (t: Throwable) {
            Log.w(TAG, "patchCursor: ${t.message}")
        }
    }

    /**
     * 告诉桌面「哪个槽里是谁」。只在归属变化时发一次（查询很频繁，不能每次都广播）。
     * 发送方是手机管家进程（uid 1000，系统），桌面侧不需要额外权限。
     */
    private fun publishLayout(
        provider: Any,
        slots: OfficialHeadsetSlotLayout.Slots,
        skipYieldCheck: Boolean = false
    ) {
        providerContext(provider)?.let { publishLayoutInternal(it, slots, force = false, skipYieldCheck = skipYieldCheck) }
    }

    private fun publishLayout(ctx: Context, slots: OfficialHeadsetSlotLayout.Slots, force: Boolean) {
        publishLayoutInternal(ctx, slots, force = force, skipYieldCheck = false)
    }

    private fun publishLayoutInternal(
        ctx: Context,
        slots: OfficialHeadsetSlotLayout.Slots,
        force: Boolean,
        skipYieldCheck: Boolean
    ) {
        if (!DeviceSupport.isCurrentDisplay(feed?.support)) return
        if (!skipYieldCheck && yieldToNativeHeadset(ctx)) return
        val g = slots.gameKind.code
        val w = slots.wearKind.code
        val slot0 = if (slots.headsetIsRight) 1 else 0
        val hasHeadset = slots.headset in 0..100
        val hadHeadset = lastSlots?.headset?.let { it in 0..100 } == true
        lastSlots = slots
        val now = SystemClock.elapsedRealtime()
        lastSlotsAtMs = feed?.atElapsed ?: 0L
        // 归属变化立刻发；没变也每 5 秒补一次 —— 桌面重启/换壁纸会重新加载 MAML，
        // 那一刻没收到的变量就永远丢了（真机踩到过：图标退回官方样式）。
        val changed = g != lastGameKind || w != lastWearKind || slot0 != lastHeadsetIsRight ||
            hasHeadset != hadHeadset
        if (!force && !changed && now - lastLayoutAtMs < LAYOUT_RESEND_MS) return
        lastGameKind = g
        lastWearKind = w
        lastHeadsetIsRight = slot0
        lastLayoutAtMs = now
        try {
            me.hyperpods.bridge.protocol.WidgetHostBroadcasts.send(ctx,
                android.content.Intent(WidgetLayoutContract.ACTION)
                    .putExtra(WidgetLayoutContract.EXTRA_SLOT_G, g)
                    .putExtra(WidgetLayoutContract.EXTRA_SLOT_W, w)
                    .putExtra(WidgetLayoutContract.EXTRA_SLOT_0, slot0)
                    .putExtra(WidgetLayoutContract.EXTRA_HAS_HEADSET, if (hasHeadset) 1 else 0)
            )
            Log.i(TAG, "layout slots G=" + g + " W=" + w + " slot0=" + slot0)
        } catch (t: Throwable) {
            Log.d(TAG, "layout broadcast: " + t.javaClass.simpleName)
        }
    }

    private fun isWidgetUri(uri: Uri): Boolean {
        val path = uri.path ?: uri.toString()
        val hit = path.contains(AUTHORITY_PATH)
        // 判据失配（ROM 改了 provider 路径）时原来全链路静默：钩子日志写着 hooked，小组件永远不动。
        // 只记第一条，避免高频查询刷日志。
        if (!hit && loggedForeignUri.compareAndSet(false, true)) {
            Log.w(TAG, "query uri not ours: $uri (expected to contain $AUTHORITY_PATH)")
        }
        return hit
    }

    /** Take one fresh report so ears and case always come from the same reading. */
    private fun freshReport(): Feed? {
        val cached = feed?.takeIf { DeviceSupport.isCurrentDisplay(it.support) } ?: return null
        val age = SystemClock.elapsedRealtime() - cached.atElapsed
        if (!WidgetBatteryFreshness.isFresh(cached.atElapsed, SystemClock.elapsedRealtime())) {
            // Keep the scheduled expiry responsible for clearing layout/charging and notifying.
            Log.d(TAG, "feed stale age=${age}ms")
            return null
        }
        return cached
    }

    private fun hasOwnedReading(slots: OfficialHeadsetSlotLayout.Slots): Boolean =
        slots.headset in 0..100 || slots.gameKind != OfficialHeadsetSlotLayout.Kind.NONE ||
            slots.wearKind != OfficialHeadsetSlotLayout.Kind.NONE

    /** Same resolver and peripheral inputs as the Cursor fast path; timestamps are not UI state. */
    private fun displayedSlots(report: Feed): OfficialHeadsetSlotLayout.Slots {
        val cached = peripherals?.takeIf { peripheralFresh(it) }
        return OfficialHeadsetSlotLayout.resolve(
            report.left, report.right, report.caseB,
            cached?.wearable, cached?.wearableType ?: -1, cached?.gamepad ?: -1)
    }

    private fun peripheralFresh(cached: Peripherals): Boolean {
        val age = SystemClock.elapsedRealtime() - cached.atElapsed
        return age in 0..PERIPHERAL_TTL_MS
    }

    private fun capture(original: Cursor?): Peripherals {
        val now = SystemClock.elapsedRealtime()
        if (original == null || !original.moveToFirst()) {
            return Peripherals(null, -1, -1, -1, now)
        }
        return Peripherals(
            stringCol(original, COL_WEARABLE),
            intCol(original, COL_WEARABLE_TYPE),
            intCol(original, COL_GAMEPAD),
            intCol(original, COL_KEYBOARD),
            now,
        )
    }

    private fun cursor(peri: Peripherals, slots: OfficialHeadsetSlotLayout.Slots, report: Feed): MatrixCursor? {
        // 旧包没有可验证的剩余控制租期，只保留原五列与 Layout，不授予独立展示期限。
        val display = WidgetDisplayContract.values(
            slots, me.hyperpods.bridge.ui.AppleDeviceArt.id(report.support.model),
            report.atElapsed, SystemClock.elapsedRealtime(), System.currentTimeMillis(),
            leaseRemainingMs = if (report.publication != null) Long.MAX_VALUE else 0L,
        )
        if (nativeSlotYielded || freshReport() !== report) return null
        val matrix = MatrixCursor(COLUMNS)
        matrix.addRow(
            arrayOf<Any?>(
                slots.wearable,
                slots.wearableType,
                slots.headset,
                slots.gamepad,
                peri.keyboard,
                *display.toTypedArray(),
            ),
        )
        cursorReadingAtMs = if (report.publication != null) report.atElapsed else 0L
        return matrix
    }

    private fun intCol(cursor: Cursor, name: String): Int {
        val i = cursor.getColumnIndex(name)
        if (i < 0 || cursor.isNull(i)) return -1
        return when (cursor.getType(i)) {
            Cursor.FIELD_TYPE_INTEGER -> cursor.getInt(i)
            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i).toInt()
            Cursor.FIELD_TYPE_STRING -> cursor.getString(i)?.toIntOrNull() ?: -1
            else -> -1
        }
    }

    private fun stringCol(cursor: Cursor, name: String): String? {
        val i = cursor.getColumnIndex(name)
        if (i < 0 || cursor.isNull(i)) return null
        val s = cursor.getString(i)?.trim().orEmpty()
        if (s.isEmpty() || s.equals("null", ignoreCase = true)) return null
        return s
    }
}
