package me.hyperpods.bridge.protocol

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import me.hyperpods.bridge.ModuleContract

/**
 * Hands the real L/R/Case battery to the Xiaomi fast-connect host process.
 *
 * Why the host cannot do this itself: this module keeps the Apple control channel
 * (L2CAP PSM 4097) for the App, so the vendor Bluetooth stack never receives the AirPods
 * battery notification. Its two native attempts both end empty —
 * `MiuiAirPodsFastConnectHelper$BLEBatteryHelper.decodeBattery` reports only vendor sentinel
 * statuses (15/10/8) from the BLE advertisement, and `notifyAndSaveBattery` throws that away as
 * "not contains valid battery" (the sheet is left with no `-state`, so the provider answers "-").
 *
 * The numbers therefore have to arrive from outside, from the one process that holds a live AACP
 * session. The host side ([me.hyperpods.bridge.xposed.FastConnectBatteryFeed]) feeds them into the
 * ROM's own [notifyAndSaveBattery] funnel — the sheet, the island notification and the headset
 * data provider all stay the ROM's code.
 */
internal object FastConnectBattery {
    const val ACTION = "me.hyperpods.bridge.action.FAST_CONNECT_BATTERY"
    const val ACTION_REQUEST = "me.hyperpods.bridge.action.REQUEST_FAST_CONNECT_BATTERY"
    /** Checked on the RECEIVER: only this app, holding its own signature permission, may publish. */
    const val SENDER_PERMISSION = ModuleContract.A2DP_CONTROL_PERMISSION
    const val HOST = "com.xiaomi.bluetooth"

    /**
     * 快连宿主**不唯一**：模块的 scope 同时声明了 `com.android.bluetooth`（AOSP 栈）与
     * `com.xiaomi.bluetooth`（小米插件）。原来只发前者 —— 定向广播发错包名时 `sendBroadcast`
     * **不会报错**，`publish()` 照旧返回 SENT 并刷新去重时间戳：电量永不显示，而两侧日志都像成功。
     * 对已安装的系统宿主分别发送；不向占用相同包名的普通应用暴露设备信息。
     */
    val HOSTS = listOf(HOST, "com.android.bluetooth")

    const val EXTRA_ADDRESS = "address"
    const val EXTRA_LEFT = "left"
    const val EXTRA_RIGHT = "right"
    const val EXTRA_CASE = "case"
    /** Bitmask of the charging slots; the host keeps it as the low nibble of the ROM's state word. */
    const val EXTRA_CHARGE = "charge"
    const val EXTRA_MODEL_NUMBER = "model_number"
    /** Reject a broadcast queued before the opening; payload still comes from the live session. */
    const val EXTRA_PUBLISHED_AT = "published_at_elapsed"
    const val EXTRA_READING_AT = "reading_at_elapsed"
    const val EXTRA_OPENING_AT = "opening_at_elapsed"
    const val EXTRA_DEADLINE = "deadline_elapsed"
    const val EXTRA_CANCEL = "cancel_opening"

    /** The ROM's own "unknown": its provider answers "-" for it and hides that row. */
    const val UNKNOWN = -1
    const val FULL = 100

    /** Slot bits, matching the ROM's `mChargeStatus` / `state` low nibble. */
    const val CHARGE_LEFT = 1
    const val CHARGE_RIGHT = 1 shl 1
    const val CHARGE_CASE = 1 shl 2

    /**
     * The ROM drops a report whose three slots are all unknown
     * (`notifyAndSaveBattery:data is not contains valid battery.`). A case-only reading — both
     * buds inside and unreadable — is legitimate and must go through.
     */
    fun hasReading(left: Int, right: Int, caseLevel: Int): Boolean =
        left in 0..FULL || right in 0..FULL || caseLevel in 0..FULL

    fun level(value: Int): Int = if (value in 0..FULL) value else UNKNOWN

    fun chargeMask(leftCharging: Boolean, rightCharging: Boolean, caseCharging: Boolean): Int =
        (if (leftCharging) CHARGE_LEFT else 0) or
            (if (rightCharging) CHARGE_RIGHT else 0) or
            (if (caseCharging) CHARGE_CASE else 0)

    private var lastSignature: String? = null
    private var lastModelNumber: String = ""
    private var lastSentAtMs = 0L
    private var lastReadingAtMs = 0L
    private var lastSupport: DeviceSupportChannel.Token? = null

    /**
     * Publishes one reading and says what happened to it (see [BatteryPublishDecision]).
     *
     * The decision — duplicate inside the keep-alive window, unusable reading, or send — is made by
     * [FastConnectBatteryPolicy] on the **monotonic** clock, so a wall-clock jump can neither
     * silence the channel nor flood the host with repeats.
     */
    @Synchronized
    fun publish(
        context: Context,
        address: String?,
        left: Int,
        right: Int,
        caseLevel: Int,
        leftCharging: Boolean,
        rightCharging: Boolean,
        caseCharging: Boolean,
        force: Boolean = false,
        modelNumber: String = "",
        readingAtMs: Long = 0L,
        support: DeviceSupportChannel.Token? = null
    ): BatteryPublishDecision {
        val target = address?.takeIf { it.isNotEmpty() } ?: return BatteryPublishDecision.INVALID
        if (support == null || !support.address.equals(target, true) ||
            DeviceSupportChannel.token(target) != support || !AirPodsModels.isKnown(modelNumber))
            return BatteryPublishDecision.INVALID
        val leftLevel = level(left)
        val rightLevel = level(right)
        val caseBattery = level(caseLevel)
        val charge = chargeMask(leftCharging, rightCharging, caseCharging)
        val now = SystemClock.elapsedRealtime()
        // A lease renewal or forced sheet refresh cannot renew the sample. Legacy callers omit its timestamp.
        if (readingAtMs != 0L && !BatteryFreshness.isFresh(readingAtMs, now)) return BatteryPublishDecision.INVALID
        val decision = FastConnectBatteryPolicy.decide(
            target, leftLevel, rightLevel, caseBattery, charge,
            if (force || support != lastSupport || modelNumber != lastModelNumber || readingAtMs > lastReadingAtMs) null else lastSignature, lastSentAtMs, now
        )
        if (decision != BatteryPublishDecision.SENT) return decision
        val hosts = HOSTS.filter { me.hyperpods.bridge.SystemHostIdentity.uid(context, it) >= 0 }
        if (hosts.isEmpty()) return BatteryPublishDecision.FAILED
        return try {
            for (host in hosts) context.sendBroadcast(
                support.attachTo(Intent(ACTION).setPackage(host))
                    .putExtra(EXTRA_ADDRESS, target)
                    .putExtra(EXTRA_LEFT, leftLevel)
                    .putExtra(EXTRA_RIGHT, rightLevel)
                    .putExtra(EXTRA_CASE, caseBattery)
                    .putExtra(EXTRA_CHARGE, charge)
                    .putExtra(EXTRA_MODEL_NUMBER, modelNumber)
                    .putExtra(EXTRA_PUBLISHED_AT, now)
                    .putExtra(EXTRA_READING_AT, readingAtMs)
            )
            lastSignature = FastConnectBatteryPolicy.signature(target, leftLevel, rightLevel, caseBattery, charge)
            lastModelNumber = modelNumber
            lastSentAtMs = now
            lastReadingAtMs = readingAtMs
            lastSupport = support
            Log.i(TAG, "battery published left=$leftLevel right=$rightLevel case=$caseBattery charge=$charge hosts=${hosts.size}")
            BatteryPublishDecision.SENT
        } catch (t: Exception) {
            Log.w(TAG, "battery not published: ${t.javaClass.simpleName}")
            BatteryPublishDecision.FAILED
        }
    }

    /** A new AACP session knows nothing about what the host still holds from the last one. */
    @Synchronized
    fun forget() {
        lastSignature = null
        lastSentAtMs = 0L
        lastModelNumber = ""
        lastReadingAtMs = 0L
        lastSupport = null
    }

    private const val TAG = "HyperPods/FastConnectBatt"
}
