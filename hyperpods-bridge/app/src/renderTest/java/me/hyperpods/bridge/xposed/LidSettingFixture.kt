package me.hyperpods.bridge.xposed

import android.content.Context
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.Executor

/** Drive the real asynchronous preference channel without a timer or Binder replacement. */
internal object LidSettingFixture {
    val tasks = ArrayDeque<Runnable>()
    fun reset() {
        LidPopupSetting.resetForTest()
        LidPopupSetting.refreshExecutorForTest = Executor { tasks.addLast(it) }
        drain()
    }
    fun warm(context: Context) {
        LidPopupSetting.enabled(context)
        drain()
    }
    fun drain() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            if (tasks.isEmpty()) return
            tasks.removeFirst().run()
        }
        error("Preference callback loop")
    }
}
