package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import android.os.SystemClock
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import me.hyperpods.bridge.protocol.FastConnectBattery
import me.hyperpods.bridge.protocol.OpeningProbeRequest

/** One opening, not one HFP broadcast. Only failure feedback can wait. */
internal object LidConnectingIsland {
    private const val RECHECK_MS = 2_500L
    private val releasing = ThreadLocal<Attempt>()

    class Attempt(val address: String, val openedAt: Long, val deadline: Long, owner: Any) {
        val helper = WeakReference(owner)
        @Volatile var hintHost: WeakReference<Any>? = null
        @Volatile var settled = false
        @Volatile var pending: Runnable? = null
        val claimed = AtomicBoolean(false)
        var probeSent = false // only accessed under the opening coordinator's lock
    }

    @Volatile private var active: Attempt? = null

    // Arm before connect(): a synchronous ROM hint also counts as this opening's one hint.
    fun arm(address: String, openedAt: Long, deadline: Long, helper: Any): Attempt =
        Attempt(address, openedAt, deadline, helper).also { active = it }

    private fun matches(attempt: Attempt, address: String?): Boolean = active === attempt &&
        attempt.address.equals(address, true) && SystemClock.elapsedRealtime() in attempt.openedAt until attempt.deadline

    fun owns(address: String?): Boolean = active?.let { matches(it, address) } == true

    /** null: unrelated native call. false: a duplicate, including a late hint after the battery. */
    fun claim(address: String?, host: Any): Boolean? {
        val attempt = active ?: return null
        if (!matches(attempt, address)) return null
        if (!attempt.claimed.compareAndSet(false, true)) return false
        attempt.hintHost = WeakReference(host)
        return true
    }

    fun requested(attempt: Attempt, helper: Any, context: Context, device: BluetoothDevice) {
        if (!matches(attempt, device.address)) return
        // Ask for one bounded read independently of whether the ROM supplies the label.
        NativeFastConnectRepair.safely {
            context.sendBroadcast(OpeningProbeRequest.intent(attempt.address, attempt.openedAt, false),
                FastConnectBattery.SENDER_PERMISSION)
            attempt.probeSent = true
            NativeLidTrace.record(context, "opening_probe_requested")
        }
        if (attempt.claimed.get() || FastConnectBatteryFeed.liveProfile(helper, context, device)) {
            attempt.claimed.set(true)
            return
        }
        val wear = XposedHelpers.callMethod(helper, "getWearType", attempt.address) as? Int ?: return
        if (wear !in 1..3 || !matches(attempt, device.address) || attempt.claimed.get()) return
        val api = XposedHelpers.findClass("com.android.bluetooth.ble.app.fastconnect.MiuiBluetoothNotificationApi",
            helper.javaClass.classLoader)
        NativeLidTrace.record(context, "connecting_request", "elapsedMs=${SystemClock.elapsedRealtime() - attempt.openedAt}")
        XposedHelpers.callStaticMethod(api, "showConnectToastForAirPods", 1, device, wear)
    }

    /** State 0 is a presentation request, not a link verdict. Only our opening's native
     * hint can own it. The helper still receives every ROM transition and timer callback. */
    fun deferFailure(host: Any, device: BluetoothDevice, wear: Int): Boolean {
        val attempt = active ?: return false
        if (!matches(attempt, device.address) || attempt.hintHost?.get() !== host || wear !in 1..3) return false
        if (releasing.get() === attempt) {
            releasing.remove() // one synchronous re-entry, never a second timer
            return false
        }
        synchronized(attempt) {
            if (active !== attempt) return false
            if (attempt.settled || attempt.pending != null) return true
            val helper = attempt.helper.get() ?: return false
            val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler ?: return false
            val delay = minOf(RECHECK_MS, attempt.deadline - SystemClock.elapsedRealtime())
            if (delay <= 0L) return false
            val task = Runnable { checkFailure(attempt, device, wear) }
            if (!handler.postDelayed(task, delay)) return false
            attempt.pending = task
            NativeFastConnectRepair.context(helper)?.let {
                NativeLidTrace.record(it, "failure_deferred", "delayMs=$delay")
            }
            return true
        }
    }

    // Use the opening coordinator's lock at delivery, never hold the attempt lock during
    // profile queries or while invoking the ROM. A closed/replaced event cannot be revived.
    private fun checkFailure(attempt: Attempt, device: BluetoothDevice, wear: Int) =
        synchronized(AirPodsLidTrigger) {
            NativeFastConnectRepair.safely {
                if (active !== attempt || attempt.settled) return@safely
                val helper = attempt.helper.get() ?: return@safely
                val context = NativeFastConnectRepair.context(helper) ?: return@safely
                val now = SystemClock.elapsedRealtime()
                if (now > attempt.deadline + 500L || !AirPodsLidTrigger.failureStillRelevant(helper, device)) {
                    settle(attempt)
                    NativeLidTrace.record(context, "failure_cancelled")
                    return@safely
                }
                val hfp = runCatching { XposedHelpers.callMethod(context, "getHFPConnectState", device) as? Int }.getOrNull()
                val a2dp = runCatching { XposedHelpers.callMethod(helper, "isA2dpAlreadyConnected", device) == true }.getOrDefault(false)
                val state = runCatching {
                    val cached = XposedHelpers.callMethod(context, "getCachedDevice", device) ?: return@runCatching null
                    XposedHelpers.callMethod(context, "getDeviceConnectState", cached) as? Int
                }.getOrNull()
                if (hfp == 2 || a2dp || state == 2 || DeviceSupport.isIdentityActive(attempt.address)) {
                    settle(attempt)
                    NativeLidTrace.record(context, "failure_recovered")
                    return@safely
                }
                val remaining = attempt.deadline - SystemClock.elapsedRealtime()
                if ((hfp == 1 || state == 1) && remaining > 0L) {
                    val handler = XposedHelpers.getObjectField(helper, "mHandler") as? Handler
                    val last = attempt.pending
                    if (last != null && handler?.postDelayed(last, remaining) == true) {
                        NativeLidTrace.record(context, "failure_retrying")
                        return@safely
                    }
                }
                if (active !== attempt || attempt.settled) return@safely
                val host = attempt.hintHost?.get() ?: return@safely
                settle(attempt)
                releasing.set(attempt)
                try {
                    NativeLidTrace.record(context, "failure_released")
                    XposedHelpers.callMethod(host, "showConnectToastForAirPods", 0, device, wear)
                } finally { releasing.remove() }
            }
        }

    private fun settle(attempt: Attempt) {
        val task = synchronized(attempt) {
            attempt.settled = true
            attempt.pending.also { attempt.pending = null }
        } ?: return
        runCatching {
            val helper = attempt.helper.get() ?: return@runCatching
            (XposedHelpers.getObjectField(helper, "mHandler") as? Handler)?.removeCallbacks(task)
        }
    }

    fun battery(address: String) {
        val attempt = active?.takeIf { matches(it, address) } ?: return
        attempt.claimed.set(true)
        settle(attempt)
    }

    fun cancel(helper: Any?) {
        val attempt = active ?: return
        active = null
        settle(attempt)
        if (!attempt.probeSent || helper == null || SystemClock.elapsedRealtime() >= attempt.deadline) return
        NativeFastConnectRepair.safely {
            val context = NativeFastConnectRepair.context(helper) ?: return@safely
            context.sendBroadcast(OpeningProbeRequest.intent(attempt.address, attempt.openedAt, true),
                FastConnectBattery.SENDER_PERMISSION)
        }
    }
}
