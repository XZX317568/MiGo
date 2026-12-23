package me.hyperpods.bridge.xposed

import android.app.KeyguardManager
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import me.hyperpods.bridge.protocol.LidIdentity

/**
 * Keep Xiaomi's UI and profile handling; repair only presentation, callback delivery and the
 * connect the sheet expects a user to ask for by hand.
 */
internal object NativeFastConnectRepair {
    const val HELPER = "com.android.bluetooth.ble.app.fastconnect.airpods.MiuiAirPodsFastConnectHelper"
    private const val TAG = "HyperPods/FastConnect"
    private const val TARGET = "hyperpods.fastConnectTarget"
    private const val RECEIVER = "hyperpods.lidIdentityReceiver"
    private const val SCREEN_RECEIVER = "hyperpods.screenReceiver"
    private const val SUPPORT_LISTENER = "hyperpods.supportListener"

    fun install(type: Class<*>) {
        // 上半段这 8 条钩子是一批：原来**没有逐条隔离也没有回滚**，ROM 改名/删掉其中任一
        // 被钩方法时（findMethodExact 抛 NoSuchMethodError），异常中止后面几条 —— 末尾的
        // AirPodsLidTrigger.install 也就永远不装（开盖弹窗整条链失效）。
        // 这里把这一批包住，让后面的关键步骤**仍然照常安装**。
        try {

        hook(type, "init", Looper::class.java, callback = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) = safely {
                if (!param.hasThrowable()) {
                    registerSupportListener(param.thisObject)
                    registerIdentityReceiver(param.thisObject)
                    registerScreenReceiver(param.thisObject)
                    registerBatteryReceiver(param.thisObject)
                    val helper = param.thisObject
                    val service = context(helper)
                    val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler
                    if (service != null && handler != null) LidPopupSetting.install(helper, service, handler)
                }
            }
        })
        hook(type, "onDestroy", callback = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) = safely {
                // Each channel is released on its own: one that never registered must not skip
                // the others, or every host restart would leave another receiver behind.
                val helper = param.thisObject
                (XposedHelpers.removeAdditionalInstanceField(helper, SUPPORT_LISTENER) as? (() -> Unit))?.invoke()
                AirPodsLidTrigger.onHostDestroyed(helper)
                LidPopupSetting.uninstall(helper)
                val service = context(helper)
                unregister(helper, RECEIVER, service)
                unregister(helper, SCREEN_RECEIVER, service)
                // 电量通道的注销**不依赖 service 是否还取得到**：注册时用的 Context 存在附加字段里。
                runCatching { FastConnectBatteryFeed.uninstall(helper) }
                    .onFailure { Log.w(TAG, "battery channel uninstall failed", it) }
            }
        })
        hook(type, "startConnectActivity", BluetoothDevice::class.java, Int::class.javaPrimitiveType!!,
            callback = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = safely {
                    if (LidPopupSetting.suppressKnownTarget(context(param.thisObject),
                            DeviceSupport.target(param.args[0]))) {
                        logSuppressed("startConnectActivity: popup disabled")
                        param.result = false
                        return@safely
                    }
                    if (!DeviceSupport.enhancedOwns(param.args[0])) return@safely
                    // 已验证的主动开盖可在播放中展示；普通连接提示仍保持防打扰。
                    if (suppressPresentation(context(param.thisObject))) {
                        logSuppressed("startConnectActivity")
                        param.result = false
                        return@safely
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) = safely {
                    if (!param.hasThrowable() && param.result == true && DeviceSupport.enhancedOwns(param.args[0])) {
                        XposedHelpers.setAdditionalInstanceField(param.thisObject, TARGET, param.args[0])
                    }
                }
            })
        hook(type, "showFastConnectDialog", Int::class.javaPrimitiveType!!, BluetoothDevice::class.java,
            callback = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = safely {
                    if (LidPopupSetting.suppressKnownTarget(context(param.thisObject),
                            DeviceSupport.target(param.args[1]))) {
                        logSuppressed("showFastConnectDialog: popup disabled")
                        param.result = null
                        return@safely
                    }
                    if (!DeviceSupport.enhancedOwns(param.args[1])) return@safely
                    if (!suppressPresentation(context(param.thisObject))) return@safely
                    logSuppressed("showFastConnectDialog")
                    param.result = null
                }
            })
        // Also covers a manually opened sheet which queries its target before registering.
        hook(type, "getDeviceStatus", BluetoothDevice::class.java,
            callback = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = safely {
                    if (!param.hasThrowable() && param.result != null && DeviceSupport.enhancedOwns(param.args[0]) &&
                        XposedHelpers.getAdditionalInstanceField(param.thisObject, TARGET) != param.args[0]) {
                        XposedHelpers.setAdditionalInstanceField(param.thisObject, TARGET, param.args[0])
                        postReplay(param.thisObject)
                    }
                }
            })
        hook(type, "showIslandNotification", Int::class.javaPrimitiveType!!, BluetoothDevice::class.java,
            callback = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = safely {
                    if (!DeviceSupport.enhancedOwns(param.args[1])) return@safely
                    val state = param.args[0] as? Int ?: return@safely
                    // State 2 also clears the ROM's pending connection-failure timer. Keep that
                    // success bookkeeping; LidIslandPresentation gates the final battery render.
                    // Only cancel a redundant connecting hint here.
                    if (state != 1) return@safely
                    val helper = param.thisObject
                    val context = context(helper) ?: return@safely
                    if (mediaActive(context)) {
                        param.result = null
                        logSuppressed("showIslandNotification(state=$state)")
                        return@safely
                    }
                    val device = param.args[1] as? BluetoothDevice ?: return@safely
                    if (!LidPopupSetting.enabled(context)) return@safely
                    val power = context.getSystemService(PowerManager::class.java)
                    val keyguard = context.getSystemService(KeyguardManager::class.java)
                    if (!FastConnectStateSync.shouldPromoteConnectingHint(
                            state, isBonded(device),
                            power?.isInteractive == true, keyguard?.isKeyguardLocked == false,
                            XposedHelpers.getBooleanField(helper, "mIsShowFastConnectDialog"),
                            XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods") != null
                        )) return@safely
                    // This native entry point retains HFP policy, orientation and Bluetooth checks.
                    XposedHelpers.callMethod(helper, "showFastConnectDialog", 1, device)
                    if (XposedHelpers.getBooleanField(helper, "mIsShowFastConnectDialog")) {
                        Log.i(TAG, "connecting hint promoted to native dialog")
                        param.result = null
                    }
                }
            })

        hook(type, "handleHfpConnect", Int::class.javaPrimitiveType!!, BluetoothDevice::class.java,
            callback = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = safely {
                    // Run after native profile/cache bookkeeping; never fabricate another HFP event.
                    if (!param.hasThrowable()) postReplay(param.thisObject)
                }
            })
        hook(type, "processIntent", Context::class.java, Intent::class.java,
            callback = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = safely {
                    if (!param.hasThrowable() && (param.args[1] as? Intent)?.action ==
                        "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED") postReplay(param.thisObject)
                }
            })

        } catch (t: Throwable) {
            Log.w(TAG, "native fast-connect: part of the hooks failed (${t.javaClass.simpleName}); " +
                "continuing with the client accessor and the lid trigger")
        }

        // The ROM's handler registers the client through this accessor, but only restarts BLE.
        // A client which arrives after STATE_CONNECTED otherwise waits for battery data forever.
        try {
            val setter = type.declaredMethods.singleOrNull {
                it.name == "access\$302" && it.parameterTypes.size == 2 && it.parameterTypes[0] == type
            } ?: error("Native fast-connect callback setter unavailable")
            HookRegistration.hookMethod(TAG, setter, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = safely {
                    if (param.hasThrowable()) return@safely
                    AirPodsLidTrigger.onClientChanged(param.args[0], param.args[1])
                    if (param.args[1] != null) {
                        postReplay(param.args[0])
                        AirPodsLidTrigger.onClientReady(param.args[0])
                    }
                }
            })
            Log.i(TAG, "fast-connect client accessor hooked")
        } catch (t: Throwable) {
            Log.w(TAG, "fast-connect client accessor unavailable: ${t.javaClass.simpleName}")
        }
        // 开盖弹窗的主链路：无论上面哪一步失败都要装。
        try {
            AirPodsLidTrigger.install(type)
        } catch (t: Throwable) {
            Log.w(TAG, "airpods lid trigger install failed: ${t.javaClass.simpleName}")
        }
        Log.i(TAG, "native dialog/state repair installed build=${FeatureUiInjector.BUILD_MARK}")
    }

    /**
     * The host scans Apple advertisements and shows the dialog, but it can neither derive
     * nor verify the paired identity key. This app learns that key over AACP and publishes it
     * over a channel only a holder of our signature permission can send on.
     */
    private fun registerSupportListener(helper: Any) {
        val service = context(helper) ?: return
        DeviceSupport.install(service)
        if (XposedHelpers.getAdditionalInstanceField(helper, SUPPORT_LISTENER) != null) return
        val weak = WeakReference(helper)
        val remove = DeviceSupport.onChanged {
            weak.get()?.let { current ->
                AirPodsLidTrigger.onSupportChanged(current)
                if (!DeviceSupport.isIdentityActive(target(current)?.address)) {
                    XposedHelpers.removeAdditionalInstanceField(current, TARGET)
                }
            }
        }
        XposedHelpers.setAdditionalInstanceField(helper, SUPPORT_LISTENER, remove)
    }

    private fun registerIdentityReceiver(helper: Any) {
        if (XposedHelpers.getAdditionalInstanceField(helper, RECEIVER) != null) return
        val context = context(helper) ?: return
        val app = context.applicationContext ?: context
        val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) = safely {
                if (intent?.action != LidIdentity.ACTION) return@safely
                val target = intent.getStringExtra(LidIdentity.EXTRA_ADDRESS) ?: return@safely
                if (intent.getBooleanExtra(LidIdentity.EXTRA_REVOKED, false)) {
                    AirPodsLidTrigger.revokeIdentity(helper, target)
                    return@safely
                }
                val key = LidIdentity.key(intent.getStringExtra(LidIdentity.EXTRA_KEY)) ?: return@safely
                if (DeviceSupport.isSupported(target)) AirPodsLidTrigger.adoptIdentity(target, key)
            }
        }
        val filter = IntentFilter(LidIdentity.ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, LidIdentity.SENDER_PERMISSION, handler,
                Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, filter, LidIdentity.SENDER_PERMISSION, handler)
        }
        XposedHelpers.setAdditionalInstanceField(helper, RECEIVER, receiver)
        XposedHelpers.setAdditionalInstanceField(helper, "$RECEIVER.context", app)
        Log.i(TAG, "lid identity channel ready build=${FeatureUiInjector.BUILD_MARK}")
        LidIdentity.requestReplay(app)
    }

    /**
     * The ROM shows the dialog again once the screen is unlocked (MSG_SCREEN_UNLOCKED). An
     * opening seen behind a dark screen has to wait the same way; this is that doorbell.
     */
    private fun registerScreenReceiver(helper: Any) {
        if (XposedHelpers.getAdditionalInstanceField(helper, SCREEN_RECEIVER) != null) return
        val context = context(helper) ?: return
        val app = context.applicationContext ?: context
        val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) = safely {
                val action = intent?.action
                if (action != Intent.ACTION_SCREEN_ON && action != Intent.ACTION_USER_PRESENT) return@safely
                AirPodsLidTrigger.onScreenAvailable(helper)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, filter, null, handler)
        }
        XposedHelpers.setAdditionalInstanceField(helper, SCREEN_RECEIVER, receiver)
        XposedHelpers.setAdditionalInstanceField(helper, "$SCREEN_RECEIVER.context", app)
        Log.i(TAG, "screen unlock channel ready build=${FeatureUiInjector.BUILD_MARK}")
    }

    /**
     * The host can neither derive nor hold the battery: this module keeps the Apple control
     * channel for the App, so the App is the only place a real reading exists. See
     * [FastConnectBatteryFeed] for what the host does with it.
     */
    private fun registerBatteryReceiver(helper: Any) {
        val context = context(helper) ?: return
        val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return
        FastConnectBatteryFeed.install(helper, context, handler)
        OfficialWidgetBattery.attach(context)
    }

    /** Removes and unregisters one per-instance receiver; missing or unknown state is not fatal. */
    private fun unregister(helper: Any, field: String, service: Context?) {
        val registeredContext = XposedHelpers.removeAdditionalInstanceField(helper, "$field.context") as? Context
        val receiver = XposedHelpers.removeAdditionalInstanceField(helper, field) as? BroadcastReceiver
            ?: return
        (registeredContext ?: service)?.let { runCatching { it.unregisterReceiver(receiver) } }
    }

    private fun hook(type: Class<*>, name: String, vararg args: Class<*>, callback: XC_MethodHook) {
        HookRegistration.findAndHookMethod(TAG, type, name, *args, callback)
    }

    /**
     * 这一拍该不该拦 ROM 的快连 UI（弹窗 / 岛提示）。
     *
     * 2026-10-18 补：以前只判"正在放声音"，于是**没在放声音时**超级岛照样弹「正在连接」，
     * 而且那一弹往往伴随一次真实的 profile 重连 → 声音断一下。现在改用与弹窗同一条判据：
     * 正在放声音 **或** 耳机本来就还连着 **或** 音频已让给别的设备 —— 三者任一成立就不打扰。
     */
    internal fun mediaActive(context: Context?): Boolean = runCatching {
        val audio = context?.getSystemService(android.media.AudioManager::class.java)
        if (audio != null && audio.mode != android.media.AudioManager.MODE_NORMAL) return@runCatching true
        val music = audio?.isMusicActive == true
        // 阶段 1C（2026-10-25）：**判据不变，只加诊断**。
        //
        // 用户报「正常使用时超级岛会突然显示正在连接」，但明确说"目前还没出现，出现时我告诉你"。
        // 代码审查发现一处**可疑但不确证**的地方：
        //   - FastConnectInterruptionPolicy 的注释说 profilesConnected 的来源是
        //     `BluetoothA2dpBridge.localProfilesUp()`（本进程事实），
        //   - 而这里实际传的是 `profilesConnected(context)` —— 读 adapter 的**全局**状态。
        //
        // 全局状态在"换主耳 / 摘一只"那一两秒会瞬变为 false，而音乐也可能同时停住 →
        // 判据不成立 → 岛弹「正在连接」，用户却觉得"一直连着"。**这个机制与症状吻合。**
        //
        // 但**不许**为了一个没复现的症状去改这条已经稳定的路径：
        // 换成本进程事实会让"真没连上时开盖弹窗"更容易被吞掉（误拦比不拦更糟，见 R17），
        // 而这条路径没有真机证据支撑。所以本批只做两件事：
        //   ① 把三个入参各自的值记进日志（只在变化时一行），下次复现时能直接定性；
        //   ② 把这段矛盾写进台账，等真机复现再决定改不改。
        val globalProfiles = profilesConnected(context)
        val localProfiles = BluetoothA2dpBridge.localProfilesUp()
        val peerHolds = BluetoothA2dpBridge.peerHoldsAudioActive()
        noteSuppressionInputs(music, globalProfiles, localProfiles, peerHolds)
        FastConnectInterruptionPolicy.shouldSuppressSheet(music, globalProfiles, peerHolds)
    }.getOrDefault(false)

    /** A verified opening is a request to see battery, not a redundant connection hint. */
    internal fun suppressPresentation(context: Context?): Boolean =
        if (!LidPopupSetting.enabled(context)) true
        else if (LidSheetPresentation.active()) {
            openingBlockReason(context, LidSheetPresentation.verified()) != null
        } else mediaActive(context)

    /** Presentation only: this never grants permission to connect or take audio. */
    internal fun openingBlockReason(context: Context?, verified: Boolean): String? = runCatching {
        val audio = context?.getSystemService(android.media.AudioManager::class.java)
        when {
            audio != null && audio.mode != android.media.AudioManager.MODE_NORMAL -> "call_or_communication"
            audio?.isMusicActive == true && !verified -> "unverified_playback"
            else -> null
        }
    }.getOrNull()

    internal fun playbackOrCall(context: Context?): Boolean = runCatching {
        val audio = context?.getSystemService(android.media.AudioManager::class.java)
        audio?.isMusicActive == true || (audio != null && audio.mode != android.media.AudioManager.MODE_NORMAL)
    }.getOrDefault(false)

    /** Do not reuse the watchdog's passive-control veto for a real case-opening request. */
    internal fun lidConnectionBlocked(context: Context?): Boolean {
        val playingOrCalling = playbackOrCall(context)
        val profiles = profilesConnected(context)
        val peer = BluetoothA2dpBridge.peerAudioReportedActive()
        if (playingOrCalling || profiles || peer) {
            Log.i(TAG, "lid connect blocked: playbackOrCall=$playingOrCalling profiles=$profiles reportedPeer=$peer")
        }
        return playingOrCalling || profiles || peer
    }

    /**
     * 判据三个入参各是什么，只在**值变化**时记一行（不刷屏）。
     *
     * 为什么需要：如果用户下次报「超级岛又弹了」，只看这一行就能回答
     * 「当时是 music=false + globalProfiles=false，而 localProfiles=true」——
     * 那就证实了全局状态与本地事实不一致是根因，可以直接改判据。没有这一行，就只能靠猜。
     */
    private var lastInputsSignature: String? = null

    private fun noteSuppressionInputs(
        music: Boolean,
        globalProfiles: Boolean,
        localProfiles: Boolean,
        peerHolds: Boolean
    ) {
        val signature = "m=" + music + " g=" + globalProfiles + " l=" + localProfiles + " p=" + peerHolds
        if (signature == lastInputsSignature) return
        lastInputsSignature = signature
        val disagree = if (globalProfiles != localProfiles) "  <- global/local disagree" else ""
        Log.i(TAG, "fast-connect inputs: " + signature + disagree)
    }

    /** A2DP/HFP 此刻任一还连着（宿主进程里能直接问适配器）。 */
    @android.annotation.SuppressLint("MissingPermission")
    private fun profilesConnected(context: Context?): Boolean = try {
        val adapter = context?.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
        adapter != null && (
            adapter.getProfileConnectionState(android.bluetooth.BluetoothProfile.A2DP) ==
                android.bluetooth.BluetoothAdapter.STATE_CONNECTED ||
                adapter.getProfileConnectionState(android.bluetooth.BluetoothProfile.HEADSET) ==
                android.bluetooth.BluetoothAdapter.STATE_CONNECTED
            )
    } catch (_: Throwable) {
        false
    }

    // No generic "connect" substring hook: it also matched disconnect/callback methods
    // and used another device's global profile state to veto legitimate requests.

    private var lastSuppressedLogAt = 0L

    private fun logSuppressed(where: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSuppressedLogAt < 60_000L) return
        lastSuppressedLogAt = now
        Log.i(TAG, "fast-connect $where cancelled: interruption policy matched")
    }

    internal fun context(helper: Any): Context? =
        (XposedHelpers.getObjectField(helper, "mFastConnectService") as? WeakReference<*>)?.get() as? Context

    private fun isBonded(device: BluetoothDevice): Boolean = try {
        device.bondState == BluetoothDevice.BOND_BONDED
    } catch (_: SecurityException) {
        // If host Bluetooth permission is unavailable, leave the native flow unchanged.
        false
    }

    /** Replays the real profile state on the native client, so a dialog never sticks on "connecting". */
    internal fun replayState(helper: Any) = safely {
        val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return@safely
        val lease = DeviceSupport.enhancedLease(runCatching { target(helper)?.address }.getOrNull()) ?: return@safely
        handler.post {
            if (!DeviceSupport.isCurrentEnhanced(lease)) return@post
            safely { FastConnectStateSync.replay(Host(helper, lease)) }
            if (DeviceSupport.isCurrentEnhanced(lease)) FastConnectBatteryFeed.requestSnapshot(helper)
        }
    }

    private fun postReplay(helper: Any) = replayState(helper)

    private class Host(private val helper: Any, private val lease: DeviceSupportRegistry.Lease) : FastConnectStateSync.Host {
        private val service get() = context(helper)
        private fun target(): BluetoothDevice? = NativeFastConnectRepair.target(helper)
        override fun hasClient() = XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods") != null
        override fun currentAddress(): String? {
            val device = target() ?: return null
            if (!DeviceSupport.isCurrentEnhanced(lease) || !device.address.equals(lease.address, true) || !isBonded(device)) return null
            // Do not send AirPods callbacks for other accessories handled by the same service.
            if (XposedHelpers.callMethod(helper, "getDevRecord", device) == null) return null
            return device.address
        }
        override fun state(address: String): Int? {
            val context = service ?: return null
            val device = target() ?: return null
            if (!DeviceSupport.isCurrentEnhanced(lease) || !device.address.equals(address, true)) return null
            val hfp = XposedHelpers.callMethod(context, "getHFPConnectState", device) as? Int ?: return null
            val a2dp = XposedHelpers.callMethod(helper, "isA2dpAlreadyConnected", device) as? Boolean ?: return null
            return FastConnectStateSync.connectionState(hfp, a2dp)
        }
        override fun model(address: String): String =
            lease.model.takeIf { DeviceSupport.isCurrentEnhanced(lease) && lease.address.equals(address, true) }.orEmpty()
        override fun notifyState(address: String, state: Int, model: String) {
            if (!DeviceSupport.isCurrentEnhanced(lease) || !lease.address.equals(address, true)) return
            XposedHelpers.callMethod(helper, "deviceConnectionStateCallBackForAirPods", address, state, model)
            Log.i(TAG, "native dialog state replay state=$state")
        }
    }

    internal fun hasClient(helper: Any): Boolean =
        XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods") != null

    /** The device the sheet was opened for; the fast-connect records are keyed by it. */
    internal fun target(helper: Any): BluetoothDevice? =
        XposedHelpers.getAdditionalInstanceField(helper, TARGET) as? BluetoothDevice

    /**
     * Uses the same CachedBluetoothDevice.connect(true) action as the ROM's connect button.
     * Its UI wrapper requires a registered client, reports idle as a failed attempt, and stops
     * BLE scanning for 5 seconds. A lid opening needs none of those side effects: connect in
     * parallel with loading and keep receiving closing advertisements throughout the attempt.
     */
    internal fun startConnect(helper: Any, address: String, runIfCurrent: ((() -> Unit) -> Unit) = { it() }) = safely {
        val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return@safely
        val lease = DeviceSupport.enhancedLease(address) ?: return@safely
        handler.post { safely { if (DeviceSupport.isCurrentEnhanced(lease)) runIfCurrent {
            if (DeviceSupport.isCurrentEnhanced(lease)) startConnectOnHostThread(helper, address)
        } } }
    }

    /** Only the live opening coordinator can authorize this path without a visible sheet. */
    internal fun startLidConnect(helper: Any, address: String, runIfCurrent: ((() -> BluetoothDevice?) -> Unit)) = safely {
        val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return@safely
        // The opening owner rechecks IRK/identity generation, target, close/destroy and deadline
        // under its lock. Requiring an online lease here would prevent disconnected recovery.
        handler.post { safely { runIfCurrent {
            var requested: BluetoothDevice? = null
            connectPairedDevice(helper, address) { requested = it }
            requested
        } } }
    }

    @android.annotation.SuppressLint("MissingPermission") // Executed in the privileged Bluetooth host.
    private fun startConnectOnHostThread(helper: Any, address: String) = safely {
        if (!XposedHelpers.getBooleanField(helper, "mIsShowFastConnectDialog")) {
            Log.i(TAG, "lid opening connect dropped: no fast-connect sheet")
            return@safely
        }
        connectNativeDevice(helper, address)
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun connectNativeDevice(helper: Any, address: String) = safely {
        if (!DeviceSupport.isIdentityActive(address)) return@safely
        connectPairedDevice(helper, address)
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun connectPairedDevice(helper: Any, address: String,
        onRequested: (BluetoothDevice) -> Unit = {}) = safely {
        val context = context(helper) ?: return@safely
        NativeLidTrace.record(context, "lid_connect_check")
        if (lidConnectionBlocked(context)) {
            NativeLidTrace.record(context, "lid_connect_skipped", "reason=guard")
            Log.i(TAG, "lid opening connect skipped: playback, call, profiles or peer hold")
            return@safely
        }
        val adapter = context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            ?: return@safely
        val device = adapter.getRemoteDevice(address)
        if (!isBonded(device)) return@safely
        val cached = XposedHelpers.callMethod(context, "getCachedDevice", device)
        if (cached == null) {
            Log.i(TAG, "lid opening connect unavailable: paired device absent from native cache")
            return@safely
        }
        val state = XposedHelpers.callMethod(context, "getDeviceConnectState", cached) as? Int
            ?: return@safely
        if (state != FastConnectStateSync.IDLE) {
            // The pods or the user may have started connecting while the sheet was loading.
            NativeLidTrace.record(context, "lid_connect_skipped", "state=$state")
            replayState(helper)
            return@safely
        }
        adapter.cancelDiscovery() // Classic inquiry only; leave the BLE lid scanner running.
        NativeLidTrace.record(context, "lid_connect_request")
        val accepted = XposedHelpers.callMethod(cached, "connect", true)
        if (accepted == false) {
            NativeLidTrace.record(context, "lid_connect_declined")
            return@safely
        }
        // The inspected ROM returns void. This is progress, never proof of a connection.
        onRequested(device)
        NativeLidTrace.record(context, "lid_connect_returned")
        Log.i(TAG, "lid opening connect requested for ${address.takeLast(5)} (native cache; lid scan retained)")
    }

    internal inline fun safely(block: () -> Unit) {
        try { block() } catch (t: Throwable) { Log.w(TAG, "native dialog repair: ${t.javaClass.simpleName}: ${t.message}") }
    }
}
