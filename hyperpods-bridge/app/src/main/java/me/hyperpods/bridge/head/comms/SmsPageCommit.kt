package me.hyperpods.bridge.head.comms

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A timed-out worker cannot leave a send-authorizing action in the SMS main queue. */
internal object SmsPageCommit {
    fun decide(main: Handler, checkPage: () -> Boolean, commit: () -> Boolean): Boolean {
        val boundary = Any()
        val done = CountDownLatch(1)
        val deadline = SystemClock.elapsedRealtime() + 1_000L
        var pending = true
        var accepted = false
        val action = Runnable {
            try {
                val current = runCatching(checkPage).getOrDefault(false)
                synchronized(boundary) {
                    if (pending && current && SystemClock.elapsedRealtime() < deadline)
                        accepted = runCatching(commit).getOrDefault(false)
                    pending = false
                }
            } finally { done.countDown() }
        }
        if (Looper.myLooper() == main.looper) action.run()
        else if (main.post(action)) {
            try { done.await(1, TimeUnit.SECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        return synchronized(boundary) {
            pending = false
            main.removeCallbacks(action)
            accepted
        }
    }
}
