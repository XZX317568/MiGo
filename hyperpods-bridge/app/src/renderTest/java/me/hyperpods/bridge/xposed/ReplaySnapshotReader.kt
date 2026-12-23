package me.hyperpods.bridge.xposed

import android.os.Handler
import android.os.Looper

/** Deterministic Handler time with a genuine off-main worker, no sleeping/polling in tests. */
internal object ReplaySnapshotReader {
    fun create(): NativeUiSnapshotReader {
        val main = Handler(Looper.getMainLooper())
        return NativeUiSnapshotReader({ task, ms -> main.postDelayed(task, ms); Unit },
            { task -> main.post { Thread(task, "replay-ui-read").apply { start(); join(5_000); check(!isAlive) } }; Unit },
            { main.post(it); Unit })
    }
}
