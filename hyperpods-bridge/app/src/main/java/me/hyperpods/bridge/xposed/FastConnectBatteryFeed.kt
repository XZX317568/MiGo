package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.util.Log
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.protocol.FastConnectBattery
import me.hyperpods.bridge.protocol.OpeningEarReport
import me.hyperpods.bridge.ModuleContract
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import org.json.JSONObject

/**
 * Feeds the App's real battery into the ROM's own publisher.
 *
 * `MiuiAirPodsFastConnectHelper$BLEBatteryHelper.notifyAndSaveBattery(left, right, case, charge,
 * inEar)` is the ROM's single battery funnel: it caches `<addr>-state` in its own `AirpodsModel`
 * prefs, re-publishes the headset data provider (`updateAirpodsState`) and, while the sheet is up
 * and the device reports connected, pushes the numbers into the sheet's client. On this build the
 * ROM never reaches it for AirPods — its BLE decoder answers only vendor sentinels (15/10/8) and
 * is rejected as "not contains valid battery" — so the numbers must arrive from outside. They come
 * from the one process holding a live AACP session: this module's App ([FastConnectBattery]).
 *
 * Nothing is drawn here and no ROM invariant is replaced: the sheet contents, the island
 * notification, the provider cache and the connect state all stay the ROM's own code.
 */
internal object FastConnectBatteryFeed {
    private const val TAG = "HyperPods/FastConnectBatt"
    private const val RECEIVER = "hyperpods.fastConnectBatteryReceiver"
    /** 注册时用的 Context。注销不能靠调用方再传一次：onDestroy 时那个 Service 可能已经取不到了。 */
    private const val RECEIVER_CONTEXT = "hyperpods.fastConnectBatteryCtx"
    /** The ROM's connect-state value for "connected" (its `-connectState` pref and its replays). */
    private const val CONNECTED = 2
    /** The ROM reads this pref set from the fast-connect service context. */
    private const val PREFS = "AirpodsModel"
    private const val SHEET_CALLBACK = "deviceBatteryStateUpdateCallBackForAirPods"
    private const val FUNNEL = "notifyAndSaveBattery"
    private const val SUPPORT_LISTENER = "hyperpods.fastConnectBatterySupport"
    private const val RESTORE_PREFS = "hyperpods_fast_connect_restore"
    private val fieldNames = listOf("mLeftBattery", "mRightBattery", "mCaseBattery", "mPreCaseBattery",
        "mChargeStatus", "mInEarStatus", "mSavedIdModel")
    private val islandFieldNames = listOf("mLeftBattery", "mRightBattery", "mCaseBattery",
        "mChargeStatus", "mSavedIdModel")
    private class Change(val owner: WeakReference<Any>, val context: Context, val address: String,
        val support: DeviceSupportRegistry.Lease, val before: Map<String, Any?>, val beforeState: String?) {
        var written: Map<String, Any?> = emptyMap()
        var writtenState: String? = null
        var client: WeakReference<Any>? = null
    }
    private val changes = WeakHashMap<Any, Change>()

    /** A fresh sheet cannot consume broadcasts sent before it existed. No polling or old cache. */
    fun requestSnapshot(helper: Any) = safely {
        if (XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods") == null) return@safely
        if (!XposedHelpers.getBooleanField(helper, "mIsShowFastConnectDialog")) return@safely
        val address = NativeFastConnectRepair.target(helper)?.address ?: return@safely
        requestSnapshot(helper, address, support = DeviceSupport.enhancedLease(address))
    }

    /** An opening does not need a sheet client to request the current session's valid battery. */
    fun requestSnapshot(helper: Any, address: String, openingAt: Long = 0L, deadline: Long = 0L,
                        cancel: Boolean = false, support: DeviceSupportRegistry.Lease? = null) = safely {
        val context = NativeFastConnectRepair.context(helper) ?: return@safely
        val origin = support?.takeIf { it.address.equals(address, true) } ?: return@safely
        if (!cancel && !DeviceSupport.isCurrentEnhanced(origin)) return@safely
        val token = me.hyperpods.bridge.protocol.DeviceSupportChannel.Token(origin.address, origin.publisher, origin.session)
        context.sendBroadcast(
            Intent(FastConnectBattery.ACTION_REQUEST).setPackage(ModuleContract.APPLICATION_ID)
                .putExtra(FastConnectBattery.EXTRA_ADDRESS, address)
                .putExtra(FastConnectBattery.EXTRA_OPENING_AT, openingAt)
                .putExtra(FastConnectBattery.EXTRA_DEADLINE, deadline)
                .putExtra(FastConnectBattery.EXTRA_CANCEL, cancel).also(token::attachTo),
            FastConnectBattery.SENDER_PERMISSION
        )
        Log.i(TAG, "battery snapshot ${if (cancel) "cancelled" else "requested"} device=…${address.takeLast(5)} opening=$openingAt")
    }

    fun install(helper: Any, context: Context, handler: Handler) {
        DeviceSupport.install(context)
        if (XposedHelpers.getAdditionalInstanceField(helper, RECEIVER) != null) return
        restorePersisted(context)
        val weak = WeakReference(helper)
        val remove = DeviceSupport.onChanged { weak.get()?.let { current ->
            handler.post { restoreRevoked(current) }
        } }
        XposedHelpers.setAdditionalInstanceField(helper, SUPPORT_LISTENER, remove)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) = safely {
                // This receiver runs on the helper handler and already requires our signature.
                if (intent?.action == OpeningEarReport.ACTION) {
                    if (intent.`package` == OpeningEarReport.HOST && context.packageName == OpeningEarReport.HOST &&
                        XposedHelpers.getAdditionalInstanceField(helper, RECEIVER) === this) {
                        OpeningEarReport.read(intent)?.let { AirPodsLidTrigger.onOpeningEarReport(helper, it) }
                    }
                    return@safely
                }
                if (intent?.action != FastConnectBattery.ACTION) return@safely
                val reading = reading(intent) ?: return@safely
                val support = DeviceSupport.enhancedLease(reading.address) ?: return@safely
                if (!DeviceSupport.matches(intent, support)) return@safely
                val number = intent.getStringExtra(FastConnectBattery.EXTRA_MODEL_NUMBER).orEmpty()
                if (number != support.model) return@safely
                handler.post { safely delivery@{
                    if (!DeviceSupport.isCurrentEnhanced(support)) return@delivery
                    NativeDeviceArt.remember(reading.address, number)
                    deliver(helper, context, reading)
                } }
            }
        }
        val filter = IntentFilter(FastConnectBattery.ACTION)
        filter.addAction(OpeningEarReport.ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, FastConnectBattery.SENDER_PERMISSION, handler,
                Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter, FastConnectBattery.SENDER_PERMISSION, handler)
        }
        XposedHelpers.setAdditionalInstanceField(helper, RECEIVER, receiver)
        XposedHelpers.setAdditionalInstanceField(helper, RECEIVER_CONTEXT, context)
        NativeLidTrace.record(context, "installed")
        Log.i(TAG, "battery channel ready build=${FeatureUiInjector.BUILD_MARK} host=${context.packageName}")
    }

    /**
     * 注销电量通道。
     *
     * 注册时的 Context 存在附加字段里，**不再由调用方传**：`onDestroy` 那一刻
     * `mFastConnectService` 的弱引用可能已经取不到（调用方原来用 `service?.let` 整体跳过），
     * 于是接收器泄漏、附加字段不清 —— 同一个 helper 再 `init` 时 install() 因字段还在直接 return，
     * 电量通道在这个实例上就永久不再安装了。
     */
    fun uninstall(helper: Any) {
        (XposedHelpers.removeAdditionalInstanceField(helper, SUPPORT_LISTENER) as? (() -> Unit))?.invoke()
        restoreRevoked(helper, force = true)
        val receiver = XposedHelpers.removeAdditionalInstanceField(helper, RECEIVER) as? BroadcastReceiver
        val context = XposedHelpers.removeAdditionalInstanceField(helper, RECEIVER_CONTEXT) as? Context
            ?: receiverContextFallback(helper)
        if (receiver == null) return
        if (context != null) {
            runCatching { context.unregisterReceiver(receiver) }
        } else {
            Log.w(TAG, "battery channel: no context to unregister from")
        }
    }

    /** 兜底：附加字段丢了就再问一次 helper 的 Service 弱引用（可能已经为空）。 */
    private fun receiverContextFallback(helper: Any): Context? {
        val ref = runCatching { XposedHelpers.getObjectField(helper, "mFastConnectService") }.getOrNull()
        return (ref as? java.lang.ref.WeakReference<*>)?.get() as? Context
    }

    private class Reading(val address: String, val left: Int, val right: Int, val caseBattery: Int,
                          val charge: Int, val publishedAt: Long, val readingAt: Long)

    private fun reading(intent: Intent): Reading? {
        val left = intent.getIntExtra(FastConnectBattery.EXTRA_LEFT, FastConnectBattery.UNKNOWN)
        val right = intent.getIntExtra(FastConnectBattery.EXTRA_RIGHT, FastConnectBattery.UNKNOWN)
        val caseBattery = intent.getIntExtra(FastConnectBattery.EXTRA_CASE, FastConnectBattery.UNKNOWN)
        if (!FastConnectBattery.hasReading(left, right, caseBattery)) return null
        return Reading(
            intent.getStringExtra(FastConnectBattery.EXTRA_ADDRESS).orEmpty(),
            left, right, caseBattery,
            intent.getIntExtra(FastConnectBattery.EXTRA_CHARGE, 0) and CHARGE_MASK,
            intent.getLongExtra(FastConnectBattery.EXTRA_PUBLISHED_AT, 0L),
            intent.getLongExtra(FastConnectBattery.EXTRA_READING_AT, 0L)
        )
    }

    private fun deliver(helper: Any, context: Context, reading: Reading) = safely {
        val support = DeviceSupport.enhancedLease(reading.address) ?: return@safely
        restoreRevoked(helper)
        val record = record(helper, reading.address)
        if (record == null) {
            Log.i(TAG, "battery feed dropped: no fast-connect record for this device")
            return@safely
        }
        val battery = XposedHelpers.getObjectField(record, "mBLEBatteryHelper")
        val device = deviceOf(battery)
        val address = device?.address ?: return@safely
        if (!address.equals(reading.address, true)) return@safely
        val inEar = inEarOf(battery)
        // The ROM's funnel owns the bookkeeping: `<addr>-state`, the headsetdata provider and the
        // island notification. It pushes to the sheet by itself only when its own `-connectState`
        // pref reads 2, so the sheet is fed here as well; both writes carry the same numbers.
        if (battery != null) capture(helper, battery, context, address, support)
        if (battery != null && funnel(battery, context, address, reading)) {
            val written = fields(battery, islandFieldNames)
            AirPodsLidTrigger.onBatteryDelivered(helper, reading.address, device, reading.publishedAt,
                reading.readingAt, reading.left, reading.right) {
                // A partial report may wait briefly. Never present it over newer native data,
                // a replaced record, or a different control session. Wear and previous-case
                // bookkeeping can change independently without invalidating these levels.
                DeviceSupport.isCurrentEnhanced(support) &&
                    deviceOf(battery)?.address.equals(reading.address, true) &&
                    record(helper, address)?.let { XposedHelpers.getObjectField(it, "mBLEBatteryHelper") } === battery &&
                    fields(battery, islandFieldNames) == written
            }
        }
        sheet(helper, context, device, address, reading, inEar)
        if (battery != null) rememberWritten(helper, battery)
    }

    private fun deviceOf(battery: Any?): BluetoothDevice? {
        if (battery == null) return null
        return runCatching { XposedHelpers.getObjectField(battery, "mDevice") }.getOrNull() as? BluetoothDevice
    }

    /** The ROM's own funnel; see the class comment for what it does with the numbers. */
    private fun funnel(battery: Any, context: Context, address: String, reading: Reading): Boolean = try {
        restoreModelId(battery, context, address)
        XposedHelpers.callMethod(
            battery, FUNNEL,
            reading.left, reading.right, reading.caseBattery, reading.charge, inEarOf(battery)
        )
        Log.i(
            TAG,
            "battery fed left=${reading.left} right=${reading.right} case=${reading.caseBattery} " +
                "charge=${reading.charge} device=…${address.takeLast(5)}"
        )
        true
    } catch (t: Throwable) {
        Log.w(TAG, "native battery funnel failed", t)
        false
    }

    /**
     * Direct feed into the open sheet's client. It only runs while the sheet is up and the device
     * really is connected, so it can never paint a battery row onto a sheet the ROM still shows as
     * "connecting" — and the layout itself stays the ROM's (`deviceBatteryStateUpdate`).
     */
    private fun sheet(
        helper: Any,
        context: Context,
        device: BluetoothDevice?,
        address: String,
        reading: Reading,
        inEar: Int
    ) = safely {
        if (!DeviceSupport.isActive(address) || !NativeFastConnectRepair.target(helper)?.address.equals(address, true)) return@safely
        if (!XposedHelpers.getBooleanField(helper, "mIsShowFastConnectDialog")) return@safely
        if (!connected(helper, context, device, address)) return@safely
        XposedHelpers.callMethod(
            helper, SHEET_CALLBACK, address, true,
            (inEar shl 4) or reading.charge, reading.left, reading.right, reading.caseBattery
        )
        Log.i(TAG, "battery fed to the open sheet device=…${address.takeLast(5)}")
    }

    /**
     * "Connected" is asked of the same sources the sheet's own state replay uses: the live HFP and
     * A2DP profiles first, then the ROM's `-connectState` cache.
     */
    private fun connected(helper: Any, context: Context, device: BluetoothDevice?, address: String): Boolean {
        return (device != null && liveProfile(helper, context, device)) || connectState(context, address) == CONNECTED
    }

    /** Unlike the sheet, early battery display may not rely on a cached connection. */
    internal fun liveProfile(helper: Any, context: Context, device: BluetoothDevice): Boolean {
        val hfp = runCatching {
            XposedHelpers.callMethod(context, "getHFPConnectState", device) as? Int
        }.getOrNull()
        val a2dp = runCatching {
            XposedHelpers.callMethod(helper, "isA2dpAlreadyConnected", device) as? Boolean
        }.getOrNull()
        return FastConnectStateSync.connectionState(hfp ?: 0, a2dp == true) == CONNECTED
    }

    private fun inEarOf(battery: Any?): Int =
        if (battery == null) 0
        else runCatching { XposedHelpers.getIntField(battery, "mInEarStatus") }.getOrDefault(0)

    /** A record and its battery helper must both identify the published address. */
    private fun record(helper: Any, address: String): Any? {
        byAddress(helper, address)?.let { return it }
        val device = NativeFastConnectRepair.target(helper)?.takeIf { it.address.equals(address, true) } ?: return null
        return runCatching { XposedHelpers.callMethod(helper, "getDevRecord", device) }.getOrNull()
    }

    private fun byAddress(helper: Any, address: String): Any? {
        if (address.isEmpty()) return null
        // 两处反射都要包住：字段/方法改名时异常会直接窜出去，把 record() 后面两条回退
        // （弹窗目标、唯一记录）整段跳过 —— 电量回灌只剩一行 W 日志。
        return runCatching {
            val adapter = XposedHelpers.getObjectField(helper, "mBluetoothAdapter") as? BluetoothAdapter
            val device = adapter?.getRemoteDevice(address) ?: return@runCatching null
            XposedHelpers.callMethod(helper, "getDevRecord", device)
        }.getOrNull()
    }

    private fun connectState(context: Context, address: String): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("$address-connectState", "")?.toIntOrNull() ?: -1

    /**
     * `mSavedIdModel` is the model id the ROM itself stores as `<addr>-type`; a record built by a
     * BLE scan can leave it empty, and the funnel puts it in the state word it publishes.
     */
    private fun restoreModelId(battery: Any, context: Context, address: String) {
        val current = runCatching {
            XposedHelpers.getObjectField(battery, "mSavedIdModel") as? String
        }.getOrNull()
        if (!current.isNullOrEmpty()) return
        val type = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("$address-type", "") ?: ""
        if (type.isEmpty()) return
        XposedHelpers.setObjectField(battery, "mSavedIdModel", type)
        Log.i(TAG, "battery feed: restored model id $type")
    }

    private fun fields(battery: Any, names: List<String> = fieldNames): Map<String, Any?> = names.mapNotNull { name ->
        runCatching { name to XposedHelpers.getObjectField(battery, name) }.getOrNull()
    }.toMap()

    @Synchronized private fun capture(helper: Any, battery: Any, context: Context, address: String,
        support: DeviceSupportRegistry.Lease) {
        if (changes.containsKey(battery)) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        changes[battery] = Change(WeakReference(helper), context.applicationContext ?: context, address,
            support, fields(battery), prefs.getString("$address-state", null))
    }

    @Synchronized private fun rememberWritten(helper: Any, battery: Any) {
        val change = changes[battery] ?: return
        change.written = fields(battery)
        change.writtenState = change.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("${change.address}-state", null)
        (runCatching { XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods") }.getOrNull())
            ?.let { change.client = WeakReference(it) }
        val saved = JSONObject().put("before", change.beforeState ?: JSONObject.NULL)
            .put("written", change.writtenState ?: JSONObject.NULL).toString()
        val restorePrefs = change.context.getSharedPreferences(RESTORE_PREFS, Context.MODE_PRIVATE)
        if (restorePrefs.getString(change.address, null) != saved) {
            restorePrefs.edit().putString(change.address, saved).apply()
        }
    }

    /** Restore only values still equal to our last write; newer native reports win. */
    @Synchronized private fun restoreRevoked(helper: Any, force: Boolean = false) {
        val entries = changes.entries.filter { it.value.owner.get() === helper &&
            (force || !DeviceSupport.isCurrentEnhanced(it.value.support)) }.map { it.key to it.value }
        for ((battery, change) in entries) {
            changes.remove(battery)
            val current = fields(battery)
            for ((field, before) in change.before) {
                if (change.written.containsKey(field) && current[field] == change.written[field])
                    runCatching { XposedHelpers.setObjectField(battery, field, before) }
            }
            val restored = restoreState(change.context, change.address, change.beforeState, change.writtenState)
            if (restored && current == change.written && change.client?.get() != null &&
                change.client?.get() === runCatching { XposedHelpers.getObjectField(helper, "mClientCallBackForAirPods") }.getOrNull() &&
                change.address.equals(runCatching { NativeFastConnectRepair.target(helper)?.address }.getOrNull(), true)) {
                safely {
                    fun before(name: String, fallback: Int) = change.before[name] as? Int ?: fallback
                    XposedHelpers.callMethod(helper, SHEET_CALLBACK, change.address, true,
                        (before("mInEarStatus", 0) shl 4) or before("mChargeStatus", 0),
                        before("mLeftBattery", -1), before("mRightBattery", -1), before("mCaseBattery", -1))
                }
            }
        }
    }

    private fun restorePersisted(context: Context) {
        context.getSharedPreferences(RESTORE_PREFS, Context.MODE_PRIVATE).all.forEach { (address, value) ->
            if (DeviceSupportRegistry.address(address) == null) return@forEach
            if (changes.values.any { it.address == address && DeviceSupport.isCurrentEnhanced(it.support) }) return@forEach
            runCatching {
                val saved = JSONObject(value as String)
                restoreState(context, address, if (saved.isNull("before")) null else saved.getString("before"),
                    if (saved.isNull("written")) null else saved.getString("written"))
            }.onFailure { Log.w(TAG, "battery restore record unavailable", it) }
        }
    }

    private fun restoreState(context: Context, address: String, before: String?, written: String?): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "$address-state"
        val restore = prefs.getString(key, null) == written
        if (restore) {
            prefs.edit().also { if (before == null) it.remove(key) else it.putString(key, before) }.apply()
            runCatching { context.contentResolver.call(android.net.Uri.parse(
                "content://com.android.bluetooth.ble.app.headsetdata.provider/airpodsstate"),
                "updateAirpodsState", null, null) }
        }
        context.getSharedPreferences(RESTORE_PREFS, Context.MODE_PRIVATE).edit().remove(address).apply()
        return restore
    }

    private fun safely(block: () -> Unit) = NativeFastConnectRepair.safely(block)

    private const val CHARGE_MASK = FastConnectBattery.CHARGE_LEFT or
        FastConnectBattery.CHARGE_RIGHT or FastConnectBattery.CHARGE_CASE
}
