package me.hyperpods.bridge.head

import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Explicit App-owned manager request. It never edits scope or infers hook readiness. */
internal class HeadScopeSetup(
    private val runRoot: (String) -> String,
    private val worker: Executor = sharedWorker
) {
    enum class Status { IDLE, OPENING, REQUESTED, UNAVAILABLE, FAILED }
    @Volatile var status = Status.IDLE
        private set

    @Synchronized fun open() {
        if (status == Status.OPENING) return
        status = Status.OPENING
        try {
            worker.execute {
                val result = runCatching { runRoot(COMMAND) }.getOrNull()
                status = when {
                    result == null -> Status.FAILED
                    result.startsWith("code=23\n") -> Status.UNAVAILABLE
                    result.startsWith("code=0\n") && result.lineSequence().any {
                        it.trim().startsWith("Broadcast completed:")
                    } -> Status.REQUESTED
                    else -> Status.FAILED
                }
            }
        } catch (_: RuntimeException) { status = Status.FAILED }
    }

    companion object {
        private val sharedWorker = Executors.newSingleThreadExecutor()
        // LSPosed 2.1.1 (7790) module action.sh, Android >=29 (our minimum SDK).
        // Fixed command: no package names, notification text or caller input is interpolated.
        internal const val COMMAND = "if [ ! -f /data/adb/modules/zygisk_lsposed/module.prop ] || " +
            "[ -f /data/adb/modules/zygisk_lsposed/disable ] || " +
            "[ -f /data/adb/modules/zygisk_lsposed/remove ]; then echo hyperpods_lsposed_unavailable; exit 23; fi; " +
            "am broadcast -a android.telephony.action.SECRET_CODE -d android_secret_code://5776733 android"
    }
}
