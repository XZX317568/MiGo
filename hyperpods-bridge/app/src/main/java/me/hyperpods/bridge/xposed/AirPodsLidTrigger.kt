package me.hyperpods.bridge.xposed

import android.app.KeyguardManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanResult
import android.content.SharedPreferences
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.protocol.CustomLidPopupContract
import me.hyperpods.bridge.protocol.FastConnectBattery
import me.hyperpods.bridge.protocol.LidConnectRequest
import me.hyperpods.bridge.protocol.LidEventState
import me.hyperpods.bridge.protocol.OpeningEarReport
import me.hyperpods.bridge.protocol.LidOpeningTracker
import me.hyperpods.bridge.protocol.LidTrust
import me.hyperpods.bridge.protocol.LidTrustPolicy
import me.hyperpods.bridge.protocol.VerifiedLidState
import me.hyperpods.bridge.protocol.utils.FastBleCrypto

/**
 * Connects a nearby opening and presents battery through the user's chosen ROM surface.
 *
 * Xiaomi's host scans Apple advertisements around the clock and its scan callback is the
 * only always-on lid source on this ROM. The host shows the dialog on HFP state changes,
 * so a case the phone is not already reconnecting needs this independent opening trigger.
 * Connection retains its own guards; presentation uses the native battery island by default
 * or the existing popup path when enabled.
 */
internal object AirPodsLidTrigger {
    private const val TAG = "HyperPods/LidPopup"
    private const val MODEL_PREFS = "AirpodsModel"
    private const val TARGET = "hyperpods.fastConnectTarget"
    /** One diagnostic line a minute is enough to tell "no key" from "stale key" in a capture. */
    private const val LOG_THROTTLE_MS = 60_000L
    /** An opening seen while the screen is off waits this long for the phone to be looked at. */
    private const val PENDING_WINDOW_MS = 90_000
    /** Queued connection work and a not-yet-registered sheet's close intent have bounded lives. */
    private const val CONNECT_WINDOW_MS = 15_000L
    private const val BATTERY_RETRY_MS = 500L
    /** Only incomplete ear readings wait; complete readings never pay this delay. */
    private const val BATTERY_SETTLE_MS = 600L
    private const val SIGNAL_LIMIT = 24

    @Volatile private var tracker = LidOpeningTracker()
    private val connectRequest = LidConnectRequest(CONNECT_WINDOW_MS)
    private var lastRejectedLogAt = 0L
    private var lastProvisionalLogAt = 0L
    @Volatile private var identity: ByteArray? = null
    @Volatile private var identityTarget: String? = null
    private var identityVerifier: FastBleCrypto.ScopedRpaVerifier? = null
    private val events = LidEventState()
    private var activeTarget: String? = null
    private var openingLease: DeviceSupportRegistry.Lease? = null
    private var openingIdentity: DeviceSupportRegistry.RememberedIdentity? = null
    private var openingKey: ByteArray? = null
    private var connectEvent: LidEventState.Event? = null
    private var openingEvent: LidEventState.Event? = null
    private var openingAt = 0L
    private var openingStartedOffline = false
    private var presentationGeneration = 0L
    private var islandAttempt: LidEventState.Event? = null
    private class BatteryIsland(val event: LidEventState.Event, val startedAt: Long, val deadline: Long,
        val support: DeviceSupportRegistry.Lease) {
        var latest: BatteryDelivery? = null
        var settleAt = 0L
        var cancelSettle: (() -> Unit)? = null
    }
    private class BatteryDelivery(val device: BluetoothDevice, val readingAt: Long,
        val current: () -> Boolean)
    private var batteryIsland: BatteryIsland? = null
    private var cancelIslandTimeout: (() -> Unit)? = null
    private var cancelCustom: (() -> Unit)? = null
    /** Only a sheet actually launched by this opening may be dismissed by its closing edge. */
    private class NativeSheet(val event: LidEventState.Event, var client: Any?, var closing: Boolean = false,
                              val deadline: Long = SystemClock.elapsedRealtime() + CONNECT_WINDOW_MS)
    private var nativeSheet: NativeSheet? = null
    private val signals = LinkedHashMap<String, Int>()

    fun install(type: Class<*>) {
        HookRegistration.findAndHookMethod(TAG, type, "saveScanResult", ScanResult::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = NativeFastConnectRepair.safely {
                    val result = param.args[0] as? ScanResult ?: return@safely
                    onScanResult(param.thisObject, result)
                }
            })
    }

    /** The paired identity key this app learned over AACP; the host cannot derive it alone. */
    @Synchronized fun adoptIdentity(target: String, key: ByteArray) {
        if (key.size != 16 || !DeviceSupport.isSupported(target)) return
        val changed = identityTarget != target || identity?.contentEquals(key) != true
        if (changed) {
            // The recovery reply can arrive after a same-target provisional opening. Learning
            // its first key must not revoke the sheet's pending connect/close or rearm a duplicate.
            // A scan that was rejected as first-sight has no opening to preserve: reset its
            // silence history so the next verified scan can finally show this same opening.
            val firstKeyForOpening = identity == null && identityTarget == null &&
                (events.hasOpeningFor(target) ||
                    nativeSheet?.event?.address?.equals(target, ignoreCase = true) == true)
            if (!firstKeyForOpening) {
                tracker = LidOpeningTracker()
                cancelOpening()
            }
        }
        identityTarget = target
        if (changed) {
            val copy = key.copyOf()
            identityVerifier?.destroy()
            identityVerifier = FastBleCrypto.ScopedRpaVerifier(copy)
            identity = copy
        }
        Log.i(TAG, "paired identity adopted for ${shorten(target)}: the trigger now resolves random addresses")
    }

    /** Signed App selection/unpair events revoke queued work before another session exists. */
    @Synchronized internal fun revokeIdentity(helper: Any, target: String) {
        if (!identityTarget.equals(target, true)) return
        withdrawNativeSheet(helper)
        identityVerifier?.destroy()
        identityVerifier = null
        identity = null
        identityTarget = null
        cancelOpening()
        tracker = LidOpeningTracker()
        activeTarget = null
    }

    @Synchronized private fun onScanResult(helper: Any, result: ScanResult) = NativeFastConnectRepair.safely {
        val data = result.scanRecord?.getManufacturerSpecificData(76) ?: return@safely
        val proximity = VerifiedLidState.proximity(data) ?: return@safely
        val address = result.device.address
        val key = identity
        val target = targetAddress(helper) ?: return@safely
        val lease = DeviceSupport.identityLease(target)
        val remembered = DeviceSupport.rememberedIdentity(target) ?: return@safely
        val verifier = identityVerifier
        val resolved = identityTarget == target && key != null &&
            (verifier?.verifies(address) ?: VerifiedLidState.verifies(address, key))
        // Reconnecting a paired headset cannot require its as-yet-unopened control channel.
        // Offline, only the exact paired IRK can identify an opening; model/proximity cannot.
        if (lease == null && !resolved) return@safely
        if (activeTarget != target || (openingLease != null && openingLease != lease)) {
            cancelOpening()
            tracker = LidOpeningTracker()
            activeTarget = target
        }
        logSignal(address, proximity, result.rssi, resolved)
        val now = SystemClock.elapsedRealtime()
        // A stale identity key must not lock the sheet: an unresolved address of the paired model
        // at arm's length is still an opening. See [LidTrustPolicy] for why that is graded.
        val trust = LidTrustPolicy.decide(
            resolved = resolved,
            modelMatches = !resolved && result.rssi >= LidTrustPolicy.PROXIMITY_FLOOR &&
                advertisesModel(helper, target, proximity.model),
            rssi = result.rssi
        )
        if (trust == LidTrust.REJECTED) {
            logRejected(address, resolved, key != null, result.rssi, now)
            return@safely
        }
        if (trust == LidTrust.PROVISIONAL) logProvisional(address, resolved, result.rssi, now)
        if (!tracker.acceptScan(address, trust == LidTrust.VERIFIED, result.timestampNanos)) return@safely
        if (!proximity.lidOpen && events.close(helper, address, trust == LidTrust.VERIFIED)) {
            LidConnectingIsland.cancel(helper)
            tracker.rearmAfterOwnedClose()
            connectRequest.cancel()
            connectEvent = null
            openingEvent = null
            presentationGeneration++
            cancelBatteryIsland()
            cancelCustom?.invoke()
            cancelCustom = null
            nativeSheet?.takeIf { it.event.owner === helper }?.let {
                it.closing = true
                val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler
                handler?.post { NativeFastConnectRepair.safely { deliverPendingClose(helper) } }
            }
        }
        // 只有**身份验证通过**的地址才能把"首次见面"算成开盖：随机的未验证地址可能是任何人，
        // 也可能是壳体一直开着、地址轮换后的同一副耳机（那正是"没开盖也弹窗"的来源）。
        // 未验证的地址仍可凭"同一地址 关→开"的边沿触发，那是真实状态变化。
        if (!tracker.observe(address, proximity.lidOpen, now, trustedFirstSight = trust == LidTrust.VERIFIED,
                lidOpenCounter = proximity.lidOpenCounter)) return@safely
        Log.i(TAG, "lid opening ${if (trust == LidTrust.VERIFIED) "verified" else "provisional"}: rssi=${result.rssi}")
        val previousSheet = nativeSheet
        cancelOpening()
        val event = events.open(helper, target, address, trust == LidTrust.VERIFIED)
        openingLease = lease
        openingIdentity = remembered
        openingKey = if (resolved) key else null
        openingEvent = event
        openingAt = now
        openingStartedOffline = lease == null
        // A quick reopen can reuse our still-visible sheet, but never adopt a manual/replaced one.
        if (previousSheet?.event?.owner === helper && previousSheet.event.address.equals(target, true) &&
            previousSheet.client === XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods") &&
            XposedHelpers.getBooleanField(helper, "mIsShowFastConnectDialog")) {
            nativeSheet = NativeSheet(event, previousSheet.client)
        }
        connectRequest.cancel()
        connectEvent = null
        present(helper, event)
    }

    /**
     * 把开盖事件交给 App（App 那边还要按权限/亮屏/锁屏/节流再判一次）。
     *
     * 返回 true 表示正在等待实际显示结果；失败由结果回调退回原生面板。
     * 读开关走只读 provider（[me.hyperpods.bridge.service.ExposedPrefs] 白名单）：
     * 蓝牙进程读不到 App 私有 prefs（OI-K26 的教训）。
     */
    private fun handOffToCustomPopup(helper: Any, event: LidEventState.Event, handler: Handler): Boolean {
        val pkg = customPopupPackage(helper) ?: return false
        return requestCustomPopup(helper, event, handler, pkg)
    }

    private fun requestCustomPopup(helper: Any, event: LidEventState.Event, handler: Handler, pkg: String): Boolean {
        val ctx = NativeFastConnectRepair.context(helper) ?: return false
        val lease = openingLease?.takeIf { DeviceSupport.isCurrentIdentity(it) && it.address.equals(event.address, true) }
            ?: return false
        val support = me.hyperpods.bridge.protocol.DeviceSupportChannel.Token(lease.address, lease.publisher, lease.session)
        if (!LidPopupSetting.enabled(ctx)) return false
        val generation = presentationGeneration
        val deadline = SystemClock.elapsedRealtime() + CustomLidPopupContract.REQUEST_MS
        var completed = false // All completions run on the host handler.
        val timeout = Runnable {
            synchronized(this) {
                if (!completed) {
                    completed = true
                    if (valid(event, helper)) presentNativeNow(helper, event, generation)
                }
            }
        }
        val cancel: () -> Unit = {
            completed = true
            handler.removeCallbacks(timeout)
            runCatching { ctx.sendBroadcast(support.attachTo(android.content.Intent(CustomLidPopupContract.ACTION_CANCEL)
                .setPackage(pkg).putExtra(CustomLidPopupContract.EXTRA_ID, event.requestId)
                .putExtra(CustomLidPopupContract.EXTRA_ADDRESS, event.address))) }
        }
        return try {
                cancelCustom = cancel
                ctx.sendOrderedBroadcast(
                    support.attachTo(android.content.Intent(CustomLidPopupContract.ACTION)
                        .setPackage(pkg)
                        .putExtra(CustomLidPopupContract.EXTRA_ID, event.requestId)
                        .putExtra(CustomLidPopupContract.EXTRA_ADDRESS, event.address)
                        .putExtra(CustomLidPopupContract.EXTRA_DEADLINE, deadline)),
                    null,
                    object : android.content.BroadcastReceiver() {
                        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                            synchronized(this@AirPodsLidTrigger) {
                                if (completed) return
                                completed = true
                                handler.removeCallbacks(timeout)
                                if (resultCode != CustomLidPopupContract.SHOWN && valid(event, helper)) {
                                    if (cancelCustom === cancel) cancelCustom = null
                                    presentNativeNow(helper, event, generation)
                                }
                            }
                        }
                    }, handler, 0, null, null
                )
                // Unknown results may fall back only after any accepted overlay has expired.
                handler.postDelayed(timeout, CustomLidPopupContract.REQUEST_MS +
                    me.hyperpods.bridge.protocol.CustomLidPopupPolicy.VISIBLE_MS + 100L)
                true
            } catch (t: Throwable) {
                if (cancelCustom === cancel) cancelCustom = null
                Log.w(TAG, "custom popup send failed: " + t.javaClass.simpleName)
                false
            }
    }

    private fun customPopupPackage(helper: Any): String? {
        val ctx = NativeFastConnectRepair.context(helper) ?: return null
        // Avoid blocking the Bluetooth callback thread with synchronous ContentProvider IPC
        // when LidPopupSetting already holds a fresh read confirming custom popup is off.
        if (LidPopupSetting.cachedEnabled(ctx) == false) return null
        for (pkg in BluetoothHooks.MODULE_PACKAGES) {
            val uri = android.net.Uri.parse(
                "content://" + pkg + ".vendor/" + CustomLidPopupContract.PREF_KEY
            )
            try {
                ctx.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) return pkg.takeIf { cursor.getString(0).toBoolean() }
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    /**
     * The ROM defers its own dialog until the phone is unlocked (MSG_SCREEN_UNLOCKED), because
     * an activity cannot be launched from the background onto a locked screen. An opening seen
     * behind a dark screen is therefore kept, not dropped.
     */
    @Synchronized internal fun onScreenAvailable(helper: Any) = NativeFastConnectRepair.safely {
        if (!screenUsable(helper)) return@safely
        val event = events.resume(helper, targetAddress(helper), SystemClock.elapsedRealtime()) ?: return@safely
        Log.i(TAG, "deferred lid opening resumed on unlock")
        present(helper, event)
    }

    /** Native dialog first; the activity entry point only as a fallback when it declined. */
    private fun present(helper: Any, event: LidEventState.Event) = NativeFastConnectRepair.safely {
        if (!valid(event, helper)) return@safely
        if (openingStartedOffline && SystemClock.elapsedRealtime() - openingAt > CONNECT_WINDOW_MS) return@safely
        val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return@safely
        if (openingLease == null &&
            !NativeFastConnectRepair.lidConnectionBlocked(NativeFastConnectRepair.context(helper))) {
            // Connection is independent of popup preference and screen visibility.
            requestOpeningConnect(helper, event)
        }
        if (!screenUsable(helper)) {
            events.defer(event, SystemClock.elapsedRealtime() + PENDING_WINDOW_MS)
            Log.i(TAG, "lid opening deferred: the screen is off or locked")
            return@safely
        }
        // A fresh session will resume this same opening through onSupportChanged.
        // Historical identity never authorizes custom/native presentation or battery reads.
        if (openingLease == null) return@safely
        if (!LidPopupSetting.enabled(NativeFastConnectRepair.context(helper))) {
            val generation = presentationGeneration
            handler.post { synchronized(this) {
                if (generation == presentationGeneration && valid(event, helper)) presentWithoutSheet(helper, event)
            } }
            return@safely
        }
        if (handOffToCustomPopup(helper, event, handler)) {
            handler.post { synchronized(this) {
                if (valid(event, helper) && screenUsable(helper) &&
                    !NativeFastConnectRepair.lidConnectionBlocked(NativeFastConnectRepair.context(helper))) {
                    requestOpeningConnect(helper, event)
                }
            } }
            return@safely
        }
        presentNative(helper, event, handler)
    }

    private fun presentNative(helper: Any, event: LidEventState.Event, handler: Handler) {
        if (!DeviceSupport.isCurrentEnhanced(openingLease)) return
        val generation = presentationGeneration
        handler.post {
            synchronized(this) {
                presentNativeNow(helper, event, generation)
            }
        }
    }

    private fun presentNativeNow(helper: Any, event: LidEventState.Event, generation: Long) = NativeFastConnectRepair.safely {
        if (generation == presentationGeneration && valid(event, helper) &&
            DeviceSupport.isCurrentEnhanced(openingLease) && LidPopupSetting.enabled(NativeFastConnectRepair.context(helper))) {
            presentOnHostThread(helper, event.address, event)
        }
    }

    private fun presentOnHostThread(helper: Any, address: String, event: LidEventState.Event) = NativeFastConnectRepair.safely {
        val context = NativeFastConnectRepair.context(helper) ?: return@safely
        if (!valid(event, helper) || !DeviceSupport.isCurrentEnhanced(openingLease) ||
            !LidPopupSetting.enabled(context)) return@safely
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return@safely
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            null
        } ?: return@safely
        if (!isBonded(device)) return@safely
        if (!screenUsable(helper)) {
            Log.i(TAG, "lid opening ignored: screen is locked or off")
            return@safely
        }
        if (XposedHelpers.getBooleanField(helper, "mIsShowFastConnectDialog")) {
            Log.i(TAG, "lid opening ignored: a fast-connect dialog is already shown")
            return@safely
        }
        XposedHelpers.setAdditionalInstanceField(helper, TARGET, device)
        XposedHelpers.callMethod(helper, "createDevRecord", device)
        val connectAllowed = !NativeFastConnectRepair.lidConnectionBlocked(context)
        if (connectAllowed) requestOpeningConnect(helper, event)
        var shown = false
        LidSheetPresentation.withOpening(event.verified) {
            XposedHelpers.callMethod(helper, "showFastConnectDialog", 1, device)
            shown = XposedHelpers.getBooleanField(helper, "mIsShowFastConnectDialog")
            if (!shown) {
                val hfp = XposedHelpers.callMethod(context, "getHFPConnectState", device) as? Int ?: 0
                val a2dp = XposedHelpers.callMethod(helper, "isA2dpAlreadyConnected", device) == true
                // Native flags: bonded=1, connected=2. Proximity alone never claims connected.
                val flags = if (FastConnectStateSync.connectionState(hfp, a2dp) == 2) 3 else 1
                shown = XposedHelpers.callMethod(helper, "startConnectActivity", device, flags) == true
            }
        }
        // 已验证开盖可覆盖媒体播放；通话和未验证开盖的播放保护仍在，连接授权不变。
        val blockReason = NativeFastConnectRepair.openingBlockReason(context, event.verified)
        val suppressed = blockReason != null
        Log.i(
            TAG,
            "native dialog opened=$shown suppressed=$suppressed for ${shorten(address)} " +
                "verified=${event.verified} reason=${blockReason ?: "none"}"
        )
        if (!shown) return@safely
        nativeSheet = NativeSheet(event, XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods"))
        NativeFastConnectRepair.replayState(helper)
        if (!connectAllowed) {
            connectRequest.take(SystemClock.elapsedRealtime()) // Revoke an older sheet's pending request.
            Log.i(TAG, "lid opening presentation only: no automatic connect")
            return@safely
        }
    }

    /** The opening itself authorizes the native connect action; no fake dialog/client state. */
    private fun requestOpeningConnect(helper: Any, event: LidEventState.Event) {
        if (connectEvent == event) return
        connectEvent = event
        connectRequest.remember(event.address, SystemClock.elapsedRealtime())
        deliverPendingConnect(helper)
    }

    /** Only the receiver on this helper's handler calls here. No battery/sheet cache writes. */
    @Synchronized internal fun onOpeningEarReport(helper: Any, reading: OpeningEarReport.Reading) =
        NativeFastConnectRepair.safely {
            val event = openingEvent ?: return@safely
            val paired = openingIdentity ?: return@safely
            if (!openingStartedOffline || !event.verified || event.owner !== helper ||
                !event.address.equals(reading.address, true) || openingLease != null ||
                islandAttempt == event || !valid(event, helper)) return@safely
            val context = NativeFastConnectRepair.context(helper) ?: return@safely
            val generation = presentationGeneration
            val openedAt = openingAt
            val device = context.getSystemService(BluetoothManager::class.java)?.adapter
                ?.getRemoteDevice(event.address) ?: return@safely
            fun current(): Boolean = openingEvent === event && generation == presentationGeneration &&
                openingLease == null && islandAttempt != event && valid(event, helper) &&
                DeviceSupport.matchesOpeningReport(reading, paired, openedAt) &&
                LidPopupSetting.islandEnabled(context) && !LidPopupSetting.enabled(context) &&
                screenUsable(helper) && isBonded(device) &&
                NativeFastConnectRepair.openingBlockReason(context, event.verified) == null &&
                !BluetoothA2dpBridge.peerAudioReportedActive() &&
                FastConnectBatteryFeed.liveProfile(helper, context, device)

            if (!current()) return@safely
            val wear = XposedHelpers.callMethod(helper, "getWearType", event.address) as? Int ?: return@safely
            if (wear !in 1..2) return@safely
            val api = XposedHelpers.findClass(
                "com.android.bluetooth.ble.app.fastconnect.MiuiBluetoothNotificationApi", helper.javaClass.classLoader)
            val prepared = NativeIslandArt.withOpeningEars(reading, ::current) {
                XposedHelpers.callStaticMethod(api, "showConnectToastForAirPods", 2, device, wear)
            }
            // A void API can silently decline (e.g. when video resources are missing). Keep the
            // admitted flow available unless the host actually built both percentage labels.
            if (prepared && openingEvent === event && generation == presentationGeneration) {
                LidConnectingIsland.battery(event.address)
                islandAttempt = event
            }
            NativeLidTrace.record(context, if (prepared) "early_params" else "early_fallback",
                "elapsedMs=${SystemClock.elapsedRealtime() - openedAt} sampleMs=${reading.at - openedAt}")
        }

    private fun presentWithoutSheet(helper: Any, event: LidEventState.Event) = NativeFastConnectRepair.safely {
        val context = NativeFastConnectRepair.context(helper) ?: return@safely
        if (!valid(event, helper) || !screenUsable(helper) || LidPopupSetting.enabled(context)) return@safely
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return@safely
        val device = adapter.getRemoteDevice(event.address)
        if (!isBonded(device)) return@safely
        XposedHelpers.setAdditionalInstanceField(helper, TARGET, device)
        XposedHelpers.callMethod(helper, "createDevRecord", device)
        if (!NativeFastConnectRepair.lidConnectionBlocked(context)) requestOpeningConnect(helper, event)
        if (!LidPopupSetting.islandEnabled(context) || islandAttempt == event ||
            NativeFastConnectRepair.openingBlockReason(context, event.verified) != null) return@safely
        val support = openingLease?.takeIf(DeviceSupport::isCurrentIdentity) ?: return@safely
        val now = SystemClock.elapsedRealtime()
        // Existing online openings retain their unlock-deferred presentation window.
        // A disconnected opening cannot renew its connection budget through late admission.
        val deadline = (if (openingStartedOffline) openingAt else now) + CONNECT_WINDOW_MS
        if (now > deadline) return@safely
        islandAttempt = event
        val pending = BatteryIsland(event, now, deadline, support)
        batteryIsland = pending
        NativeLidTrace.record(context, "opening", "budgetMs=${deadline - now}")
        val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return@safely
        val timeout = Runnable { synchronized(this) {
            if (batteryIsland === pending) {
                Log.i(TAG, "lid battery island timed out device=${shorten(event.address)}")
                cancelBatteryIsland()
            }
        } }
        // Native connection is asynchronous. Keep the same request identity while waiting
        // for its profile/socket to become usable; never create a second opening or connect.
        val retry = object : Runnable {
            override fun run() = synchronized(this@AirPodsLidTrigger) {
                if (batteryIsland !== pending) return@synchronized
                if (!valid(event, helper) || SystemClock.elapsedRealtime() >= pending.deadline ||
                    !LidPopupSetting.islandEnabled(context) || LidPopupSetting.enabled(context) ||
                    !screenUsable(helper) || NativeFastConnectRepair.openingBlockReason(context, event.verified) != null) {
                    cancelBatteryIsland()
                    return@synchronized
                }
                FastConnectBatteryFeed.requestSnapshot(helper, event.address, pending.startedAt, pending.deadline,
                    support = pending.support)
                if (batteryIsland === pending) handler.postDelayed(this, BATTERY_RETRY_MS)
            }
        }
        cancelIslandTimeout = { handler.removeCallbacks(timeout); handler.removeCallbacks(retry) }
        handler.postDelayed(timeout, pending.deadline - now)
        Log.i(TAG, "lid battery island waiting device=${shorten(event.address)} budget=${CONNECT_WINDOW_MS}ms")
        FastConnectBatteryFeed.requestSnapshot(helper, event.address, now, pending.deadline, support = pending.support)
        if (batteryIsland === pending) handler.postDelayed(retry, BATTERY_RETRY_MS)
    }

    /** Called only after the native battery funnel succeeded, never from an arbitrary tick. */
    @Synchronized internal fun onBatteryDelivered(helper: Any, publishedAddress: String,
        device: BluetoothDevice?, publishedAt: Long, readingAt: Long, left: Int, right: Int,
        current: () -> Boolean) = NativeFastConnectRepair.safely {
        val pending = batteryIsland ?: return@safely
        val event = pending.event
        val now = SystemClock.elapsedRealtime()
        if (!valid(event, helper) || now > pending.deadline) { cancelBatteryIsland(); return@safely }
        // Existing feed aliases remain available to the sheet, but cannot authorize an island.
        if (!event.address.equals(publishedAddress, true) ||
            device == null || !event.address.equals(device.address, true) ||
            publishedAt < pending.startedAt || publishedAt > now) return@safely
        if (!me.hyperpods.bridge.protocol.BatteryFreshness.isFresh(readingAt, now)) return@safely
        NativeFastConnectRepair.context(helper)?.let {
            NativeLidTrace.record(it, "battery_feed", "left=$left right=$right ageMs=${now - readingAt}")
        }
        if (left !in 0..100 && right !in 0..100) {
            // The case remains available to the sheet/provider. It cannot consume an ear island
            // or leave a previously seen ear scheduled after both ears became unknown.
            pending.latest = null
            return@safely
        }
        val delivery = BatteryDelivery(device, readingAt, current)
        pending.latest = delivery
        val complete = me.hyperpods.bridge.protocol.AirPodsModels.of(pending.support.model).singleBattery ||
            left in 0..100 && right in 0..100
        if (complete || pending.settleAt != 0L && now >= pending.settleAt) {
            presentBatteryIsland(pending, delivery)
        } else if (pending.settleAt == 0L) {
            val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return@safely
            pending.settleAt = minOf(now + BATTERY_SETTLE_MS, pending.deadline)
            val settle = Runnable { synchronized(this) {
                if (batteryIsland === pending) pending.latest?.let { presentBatteryIsland(pending, it) }
            } }
            pending.cancelSettle = { handler.removeCallbacks(settle) }
            handler.postDelayed(settle, pending.settleAt - now)
        }
    }

    /** Recheck both opening authority and the ROM values at the delayed presentation boundary. */
    private fun presentBatteryIsland(pending: BatteryIsland, delivery: BatteryDelivery) = NativeFastConnectRepair.safely {
        if (batteryIsland !== pending || pending.latest !== delivery) return@safely
        val event = pending.event
        val helper = event.owner
        val now = SystemClock.elapsedRealtime()
        if (!valid(event, helper) || now >= pending.deadline) { cancelBatteryIsland(); return@safely }
        if (!me.hyperpods.bridge.protocol.BatteryFreshness.isFresh(delivery.readingAt, now) ||
            !runCatching(delivery.current).getOrDefault(false)) return@safely
        val context = NativeFastConnectRepair.context(helper) ?: return@safely
        cancelBatteryIsland() // One attempt, including unavailable ROM APIs and late suppression.
        if (!LidPopupSetting.islandEnabled(context) || LidPopupSetting.enabled(context) || !screenUsable(helper) ||
            NativeFastConnectRepair.openingBlockReason(context, event.verified) != null) return@safely
        val api = XposedHelpers.findClass(
            "com.android.bluetooth.ble.app.fastconnect.MiuiBluetoothNotificationApi", helper.javaClass.classLoader)
        val wearType = XposedHelpers.callMethod(helper, "getWearType", event.address) as? Int ?: return@safely
        val generation = presentationGeneration
        NativeLidTrace.record(context, "request", "wearType=$wearType ageMs=${now - delivery.readingAt}")
        LidConnectingIsland.battery(event.address)
        LidIslandPresentation.withOpening(pending.support, {
            generation == presentationGeneration && valid(event, helper) &&
                SystemClock.elapsedRealtime() < pending.deadline &&
                runCatching(delivery.current).getOrDefault(false)
        }) {
            XposedHelpers.callStaticMethod(api, "showConnectToastForAirPods", 2, delivery.device, wearType)
        }
        NativeLidTrace.record(context, "request_returned")
        // The ROM wrapper returns void and may decline: this is a request, not proof of rendering.
        Log.i(TAG, "native battery island requested once for ${shorten(event.address)}")
    }

    @Synchronized internal fun onPopupPreferenceChanged(helper: Any, enabled: Boolean) {
        if (enabled && openingEvent?.owner === helper) LidConnectingIsland.cancel(helper)
        presentationGeneration++
        cancelCustom?.invoke(); cancelCustom = null
        cancelBatteryIsland()
        if (enabled) return // A setting change never resurrects a queued opening's popup.
        nativeSheet?.takeIf { it.event.owner === helper }?.closing = true
        val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return
        handler.post { synchronized(this) {
            deliverPendingClose(helper)
            openingEvent?.takeIf { valid(it, helper) && SystemClock.elapsedRealtime() - openingAt <= CONNECT_WINDOW_MS }
                ?.let { presentWithoutSheet(helper, it) }
        } }
    }

    @Synchronized internal fun onIslandPreferenceChanged(helper: Any, enabled: Boolean) {
        if (!enabled && openingEvent?.owner === helper) LidConnectingIsland.cancel(helper)
        if (!enabled && batteryIsland?.event?.owner === helper) cancelBatteryIsland()
        // Enabling applies to the next opening; it does not replay an already consumed event.
    }

    /** Initial asynchronous settings load may finish after the first genuine opening. */
    @Synchronized internal fun onPreferencesReady(helper: Any) {
        val event = openingEvent ?: return
        if (valid(event, helper) && SystemClock.elapsedRealtime() - openingAt <= CONNECT_WINDOW_MS)
            present(helper, event)
    }

    private fun cancelBatteryIsland() {
        batteryIsland?.let { pending ->
            pending.cancelSettle?.invoke()
            FastConnectBatteryFeed.requestSnapshot(pending.event.owner, pending.event.address,
                pending.startedAt, pending.deadline, cancel = true, support = pending.support)
        }
        batteryIsland = null
        cancelIslandTimeout?.invoke(); cancelIslandTimeout = null
    }

    /** A late client receives any pending close; connection work remains one-shot. */
    internal fun onClientReady(helper: Any) = NativeFastConnectRepair.safely {
        onClientChanged(helper, XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods"))
        val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return@safely
        handler.post { NativeFastConnectRepair.safely {
            deliverPendingClose(helper)
            deliverPendingConnect(helper)
        } }
    }

    /** A replacement/manual sheet must never inherit an older opening's pending dismissal. */
    @Synchronized internal fun onClientChanged(helper: Any, client: Any?) {
        val sheet = nativeSheet ?: return
        if (sheet.event.owner !== helper) return
        if (sheet.client == null && SystemClock.elapsedRealtime() > sheet.deadline) nativeSheet = null
        else if (sheet.client != null && sheet.client !== client) nativeSheet = null
        else if (client != null) sheet.client = client
    }

    @Synchronized private fun deliverPendingClose(helper: Any) = NativeFastConnectRepair.safely {
        val sheet = nativeSheet ?: return@safely
        if (!sheet.closing || sheet.event.owner !== helper) return@safely
        if (sheet.client == null && SystemClock.elapsedRealtime() > sheet.deadline) {
            nativeSheet = null
            return@safely
        }
        if (!sheet.event.address.equals(targetAddress(helper), true)) {
            nativeSheet = null
            return@safely
        }
        val client = XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods") ?: return@safely
        if (sheet.client != null && sheet.client !== client) {
            nativeSheet = null
            return@safely
        }
        // ROM checks the displayed address and performs its own dismissal/animation/cleanup.
        // No profile state, connection or media routing is changed here.
        XposedHelpers.callMethod(helper, "closeDialogCallBackForAirPods", sheet.event.address)
        nativeSheet = null
        Log.i(TAG, "lid closed: native dialog dismiss requested for ${shorten(sheet.event.address)}")
    }

    /**
     * Starts native connection work once for this opening. The queued action rechecks the
     * event, sheet and live device state, so closing or an already-started connect cannot race it.
     */
    @Synchronized private fun deliverPendingConnect(helper: Any) = NativeFastConnectRepair.safely {
        val event = connectEvent ?: return@safely
        if (!valid(event, helper)) { connectRequest.cancel(); return@safely }
        val address = connectRequest.take(SystemClock.elapsedRealtime()) ?: return@safely
        val deadline = (if (openingStartedOffline) openingAt else SystemClock.elapsedRealtime()) + CONNECT_WINDOW_MS
        NativeFastConnectRepair.startLidConnect(helper, address) { connect ->
            synchronized(this) {
                if (!valid(event, helper) || SystemClock.elapsedRealtime() >= deadline) return@synchronized
                val context = NativeFastConnectRepair.context(helper)
                val generation = presentationGeneration
                fun eligible(): Boolean = context != null && openingStartedOffline && openingLease == null &&
                    event.verified && openingEvent === event && generation == presentationGeneration &&
                    islandAttempt != event && context.packageName == FastConnectBattery.HOST &&
                    screenUsable(helper) && LidPopupSetting.islandEnabled(context) && !LidPopupSetting.enabled(context) &&
                    !NativeFastConnectRepair.playbackOrCall(context) && !BluetoothA2dpBridge.peerAudioReportedActive() &&
                    !XposedHelpers.getBooleanField(helper, "mIsShowFastConnectDialog")
                // The connection itself must not depend on optional presentation/settings reads.
                val hint = if (runCatching { eligible() }.getOrDefault(false))
                    LidConnectingIsland.arm(address, openingAt, deadline, helper) else null
                val device = connect()
                if (hint != null && context != null && openingEvent === event) {
                    if (device != null && valid(event, helper) && isBonded(device) && eligible()) {
                        LidConnectingIsland.requested(hint, helper, context, device)
                    } else LidConnectingIsland.cancel(helper)
                }
            }
        }
    }

    /** Re-check presentation eligibility without requiring an unconnected earbud to hold a lease. */
    @Synchronized internal fun failureStillRelevant(helper: Any, device: BluetoothDevice): Boolean {
        val event = openingEvent ?: return false
        val context = NativeFastConnectRepair.context(helper) ?: return false
        return openingStartedOffline && event.verified && event.owner === helper &&
            event.address.equals(device.address, true) && valid(event, helper) && isBonded(device) &&
            screenUsable(helper) && LidPopupSetting.islandEnabled(context) && !LidPopupSetting.enabled(context) &&
            !NativeFastConnectRepair.playbackOrCall(context) && !BluetoothA2dpBridge.peerAudioReportedActive() &&
            !XposedHelpers.getBooleanField(helper, "mIsShowFastConnectDialog")
    }

    private fun valid(event: LidEventState.Event, helper: Any): Boolean {
        val lease = openingLease
        val admitted = if (lease != null) {
            DeviceSupport.isCurrentIdentity(lease) && lease.address.equals(event.address, true)
        } else {
            event.verified && openingKey != null && openingKey === identity &&
                identityTarget.equals(event.address, true) &&
                DeviceSupport.isCurrentRemembered(openingIdentity) &&
                openingIdentity?.address.equals(event.address, true) &&
                DeviceSupport.identityAddress().let { it == null || it.equals(event.address, true) }
        }
        return admitted && events.valid(event, helper, targetAddress(helper))
    }

    private fun cancelOpening() {
        LidConnectingIsland.cancel(openingEvent?.owner)
        events.cancel(); connectRequest.cancel(); connectEvent = null
        openingLease = null
        openingIdentity = null; openingKey = null
        openingStartedOffline = false
        openingEvent = null; presentationGeneration++; islandAttempt = null
        cancelBatteryIsland()
        nativeSheet = null
        cancelCustom?.invoke(); cancelCustom = null
    }

    @Synchronized internal fun onHostDestroyed(helper: Any) {
        if (nativeSheet?.event?.owner === helper) nativeSheet = null
        if (events.destroy(helper)) {
            LidConnectingIsland.cancel(helper)
            connectRequest.cancel(); connectEvent = null
            openingLease = null
            openingIdentity = null; openingKey = null
            openingStartedOffline = false
            openingEvent = null; presentationGeneration++; islandAttempt = null
            cancelBatteryIsland()
            cancelCustom?.invoke(); cancelCustom = null
        }
    }

    /** The host holds Bluetooth permission; only a revoked grant could turn this into an exception. */
    private fun isBonded(device: BluetoothDevice): Boolean = try {
        device.bondState == BluetoothDevice.BOND_BONDED
    } catch (_: SecurityException) {
        false
    }

    private fun screenUsable(helper: Any): Boolean {
        val context = NativeFastConnectRepair.context(helper) ?: return false
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return power?.isInteractive == true && keyguard?.isKeyguardLocked != true
    }

    /**
     * One line per lid-bit change, so a capture shows which advertisement carried an opening
     * without flooding the log with the two advertisements a second the host already handles.
     * @return true when this advertisement changed the recorded lid bit of its address
     */
    private fun logSignal(
        address: String,
        proximity: VerifiedLidState.Proximity,
        rssi: Int,
        resolved: Boolean,
    ): Boolean {
        val open = if (proximity.lidOpen) 1 else 0
        synchronized(signals) {
            if (signals[address] == open) return false
            signals[address] = open
            while (signals.size > SIGNAL_LIMIT) signals.remove(signals.keys.first())
        }
        Log.i(TAG, "lid signal resolved=$resolved model=${proximity.model.toString(16)} " +
            "open=${proximity.lidOpen} rssi=$rssi for ${shorten(address)}")
        return true
    }

    /** An explicit target cannot borrow another headset's live or remembered identity. */
    private fun targetAddress(helper: Any): String? {
        val captured = XposedHelpers.getAdditionalInstanceField(helper, TARGET) as? BluetoothDevice
        val address = runCatching { captured?.address }.getOrNull()
        // An explicit host target must never borrow another device's admission.
        fun eligible(candidate: String?): Boolean =
            DeviceSupport.isIdentityActive(candidate) ||
                (identity != null && identityTarget.equals(candidate, true) &&
                    DeviceSupport.isSupported(candidate) &&
                    DeviceSupport.identityAddress().let { it == null || it.equals(candidate, true) })
        if (captured != null) return address?.takeIf(::eligible)
        return DeviceSupport.identityAddress() ?: identityTarget?.takeIf(::eligible)
    }

    @Synchronized internal fun onSupportChanged(helper: Any) {
        if (DeviceSupport.isCurrentIdentity(openingLease)) {
            if (!DeviceSupport.isCurrentEnhanced(openingLease)) {
                withdrawNativeSheet(helper)
                LidConnectingIsland.cancel(helper)
                cancelBatteryIsland()
            }
            return
        }
        val event = openingEvent
        if (openingLease == null && event != null && valid(event, helper)) {
            val admitted = DeviceSupport.identityLease(event.address)
            if (admitted != null) {
                // Promote only the first live session of this verified opening. Once admitted,
                // normal session replacement/expiry rules again revoke all queued work.
                openingLease = admitted
                if (SystemClock.elapsedRealtime() - openingAt <= CONNECT_WINDOW_MS) present(helper, event)
            }
            return
        }
        withdrawNativeSheet(helper)
        cancelOpening()
        tracker = LidOpeningTracker()
        activeTarget = null
        if (!DeviceSupport.isSupported(identityTarget)) {
            identityVerifier?.destroy(); identityVerifier = null; identity = null; identityTarget = null
        }
    }

    private fun withdrawNativeSheet(helper: Any) {
        // Dismiss only the sheet this opening launched, while its original client and target
        // still match. A manually opened or replaced host sheet is never touched.
        nativeSheet?.takeIf { it.event.owner === helper }?.let { sheet ->
            NativeFastConnectRepair.safely {
                val client = XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods")
                val captured = XposedHelpers.getAdditionalInstanceField(helper, TARGET) as? BluetoothDevice
                if (sheet.client != null && sheet.client === client &&
                    sheet.event.address.equals(captured?.address, true)) {
                    XposedHelpers.callMethod(helper, "closeDialogCallBackForAirPods", sheet.event.address)
                }
            }
        }
        nativeSheet = null
    }

    /** One line a minute per kind, so a capture can tell "no key" from "stale key". */
    private fun logRejected(address: String, resolved: Boolean, hasKey: Boolean, rssi: Int, now: Long) {
        if (now - lastRejectedLogAt < LOG_THROTTLE_MS) return
        lastRejectedLogAt = now
        val reason = when {
            rssi < LidTrustPolicy.RSSI_FLOOR -> "too weak ($rssi dBm)"
            hasKey && !resolved -> "advertised address does not resolve with the paired identity"
            else -> "advertised model is not the paired device's model"
        }
        Log.i(TAG, "lid opening ignored for ${shorten(address)}: $reason")
    }

    private fun logProvisional(address: String, resolved: Boolean, rssi: Int, now: Long) {
        if (now - lastProvisionalLogAt < LOG_THROTTLE_MS) return
        lastProvisionalLogAt = now
        val why = if (resolved) "verified" else "identity did not resolve; using model + proximity"
        Log.i(TAG, "lid opening provisional for ${shorten(address)}: $why rssi=$rssi")
    }

    private fun advertisesModel(helper: Any, target: String, model: Int): Boolean {
        val stored = prefs(helper)?.getString("$target-type", "") ?: return false
        return stored.toIntOrNull(16) == model
    }

    private fun prefs(helper: Any): SharedPreferences? =
        NativeFastConnectRepair.context(helper)?.getSharedPreferences(MODEL_PREFS, 0)

    private fun shorten(address: String): String = address.takeLast(5)
}
