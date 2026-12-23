package plugin.settings.java.tws

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import java.lang.ref.WeakReference

/** Native names/shape come from official-art1; this host supplies no admission or repair logic. */
open class MiuiHeadsetBattery(device: BluetoothDevice, context: Context, root: View, handler: Handler) {
    @JvmField val mDevice = device
    @JvmField val mContext = WeakReference(context)
    @JvmField val mRootView = WeakReference(root)
    @JvmField val mHandler = WeakReference(handler)
    @JvmField val INVALID_BATTERY = 255
    @JvmField var mLeftBattery = 255
    @JvmField var mRightBattery = 255
    @JvmField var mBoxBattery = 255

    // Fields, not Kotlin accessors: production hooks every eligible declared instance method.
    @JvmField var replayValues: List<TextView> = emptyList()
    @JvmField var replayIcons: List<ImageView> = emptyList()
    @JvmField var replayCharging: () -> List<String> = { listOf("false", "false", "false") }
    @JvmField val replayEvents = mutableListOf<BatteryReplayEvent>()
    @JvmField val replayPending = mutableListOf<Runnable>()
}

class MiuiHeadsetBatteryAirPods(device: BluetoothDevice, context: Context, root: View, handler: Handler) :
    MiuiHeadsetBattery(device, context, root, handler) {
    fun onBatteryChanged(left: Int, right: Int, box: Int) {
        replayEvents.add(BatteryReplayEvent("battery-entry", mRootView.get(),
            listOf(mLeftBattery, mRightBattery, mBoxBattery), SystemClock.uptimeMillis()))
        if (mLeftBattery != left || mRightBattery != right || mBoxBattery != box) {
            mLeftBattery = left
            mRightBattery = right
            mBoxBattery = box
            updateUi()
        }
        // Captured before the real Xposed after callback, including the native unchanged branch.
        replayEvents.add(BatteryReplayEvent("battery-return", mRootView.get(),
            listOf(mLeftBattery, mRightBattery, mBoxBattery), SystemClock.uptimeMillis()))
    }

    private fun updateUi() {
        replayEvents.add(BatteryReplayEvent("render-request", mRootView.get(),
            listOf(mLeftBattery, mRightBattery, mBoxBattery), SystemClock.uptimeMillis()))
        val handler = mHandler.get() ?: return
        val task = Runnable {
            replayEvents.add(BatteryReplayEvent("render-apply", mRootView.get(),
                listOf(mLeftBattery, mRightBattery, mBoxBattery), SystemClock.uptimeMillis()))
            listOf(mLeftBattery, mRightBattery, mBoxBattery).forEachIndexed { index, level ->
                if (level == INVALID_BATTERY) replayValues[index].text = "-"
                else if (level in 0..100) replayValues[index].text = "$level%"
            }
            replayCharging().forEachIndexed { index, charging ->
                replayIcons[index].setImageResource(if (charging == "true")
                    android.R.drawable.ic_lock_idle_charging else android.R.drawable.ic_lock_idle_low_battery)
            }
        }
        replayPending.add(task)
        handler.postDelayed(task, 10L) // The captured native renderer is asynchronous, not synchronous.
    }
}

/** Observation only; it never invokes a production method or changes a lease/scheduler field. */
data class BatteryReplayEvent(val stage: String, val root: View?, val fields: List<Int>, val uptime: Long)
