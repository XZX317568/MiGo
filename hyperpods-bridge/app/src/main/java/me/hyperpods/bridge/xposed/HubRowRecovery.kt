package me.hyperpods.bridge.xposed

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference

/** One coalesced recovery loop per window. Neither the queue nor the listeners retain the window. */
internal class HubRowRecovery(
    root: View,
    private val recognized: (View) -> Boolean,
    private val attempt: (View) -> Unit,
    private val detached: (View) -> Unit,
) : Runnable, View.OnAttachStateChangeListener, ViewTreeObserver.OnGlobalLayoutListener {
    private val rootRef = WeakReference(root)
    private val handler = Handler(Looper.getMainLooper())
    private var observer: WeakReference<ViewTreeObserver>? = null
    private var pending = false
    private var dueAt = 0L
    private var headsetSeen = false
    private var attempts = 0
    private var lastAttempt: Long? = null
    private var visible = false
    private val focus = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus -> request(immediate = hasFocus) }

    init {
        root.addOnAttachStateChangeListener(this)
        if (root.isAttachedToWindow) onViewAttachedToWindow(root)
    }

    override fun onViewAttachedToWindow(v: View) {
        removeObserver()
        observer = WeakReference(v.viewTreeObserver.also {
            it.addOnGlobalLayoutListener(this)
            it.addOnWindowFocusChangeListener(focus)
        })
        request()
    }

    override fun onViewDetachedFromWindow(v: View) {
        stopPending()
        removeObserver()
        detached(v)
    }

    private fun stopPending() {
        handler.removeCallbacks(this)
        pending = false
        visible = false
    }

    private fun removeObserver() {
        observer?.get()?.takeIf { it.isAlive }?.let {
            it.removeOnGlobalLayoutListener(this)
            it.removeOnWindowFocusChangeListener(focus)
        }
        observer = null
    }

    override fun onGlobalLayout() = request()

    private fun isVisible(root: View): Boolean =
        root.isAttachedToWindow && root.isShown && root.windowVisibility == View.VISIBLE

    private fun request(immediate: Boolean = false) {
        val root = rootRef.get() ?: return
        if (!isVisible(root)) { stopPending(); return }
        val entering = !visible
        visible = true
        val interval = if (attempts < FAST_ATTEMPTS) FAST_MS else RECOVERY_MS
        val delay = if (entering || immediate) 0 else
            lastAttempt?.let { (it + interval - SystemClock.uptimeMillis()).coerceAtLeast(0) } ?: 0
        val due = SystemClock.uptimeMillis() + delay
        if (pending && dueAt <= due) return
        if (pending) handler.removeCallbacks(this)
        pending = true
        dueAt = due
        handler.postDelayed(this, delay)
    }

    override fun run() {
        pending = false
        val root = rootRef.get() ?: return
        if (!isVisible(root)) { stopPending(); return }
        lastAttempt = SystemClock.uptimeMillis()
        attempts = (attempts + 1).coerceAtMost(FAST_ATTEMPTS)
        try {
            attempt(root)
        } finally {
            // A recognized headset card must recover even without another layout (e.g. late entitlement).
            headsetSeen = headsetSeen || recognized(root)
            if (headsetSeen && !pending && isVisible(root)) {
                pending = true
                dueAt = SystemClock.uptimeMillis() + RECOVERY_MS
                handler.postDelayed(this, RECOVERY_MS)
            }
        }
    }

    private companion object {
        const val FAST_ATTEMPTS = 40
        const val FAST_MS = 250L
        const val RECOVERY_MS = 5_000L
    }
}
