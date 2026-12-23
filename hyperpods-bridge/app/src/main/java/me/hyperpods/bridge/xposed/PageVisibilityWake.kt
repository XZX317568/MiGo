package me.hyperpods.bridge.xposed

import android.view.View
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference

/** Restarts page work on visibility edges without keeping a hidden-page timer alive. */
internal class PageVisibilityWake(
    private val refresh: (View) -> Unit,
    private val hidden: () -> Unit
) {
    // Process-owned observers must not retain a page through a weak-key registry's value.
    private var rootRef: WeakReference<View>? = null
    private val root: View? get() = rootRef?.get()
    private var observer: WeakReference<ViewTreeObserver>? = null
    private var pending: Runnable? = null
    private var paused = false
    private var visible = false
    private val layout = ViewTreeObserver.OnGlobalLayoutListener { syncVisibility() }
    private val focus = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
        if (hasFocus) { syncVisibility(); request() }
    }
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            if (view !== root) return
            observeTree(view)
            syncVisibility()
        }
        override fun onViewDetachedFromWindow(view: View) {
            if (view !== root) return
            cancel()
            visible = false
            removeTreeObserver()
            hidden()
        }
    }

    fun observe(view: View) {
        if (view === root) return
        clear()
        rootRef = WeakReference(view)
        view.addOnAttachStateChangeListener(attachment)
        if (view.isAttachedToWindow) {
            observeTree(view)
            syncVisibility()
        }
    }

    fun pause() {
        paused = true
        cancel()
    }

    fun resume() {
        paused = false
        syncVisibility()
        request()
    }

    private fun syncVisibility() {
        val view = root ?: return
        val now = view.isAttachedToWindow && view.isShown && view.windowVisibility == View.VISIBLE
        if (visible == now) return
        visible = now
        if (now) request() else { cancel(); hidden() }
    }

    private fun request() {
        val view = root ?: return
        if (paused || pending != null || !view.isAttachedToWindow || !view.isShown ||
            view.windowVisibility != View.VISIBLE) return
        val task = Runnable {
            pending = null
            if (!paused && root === view && view.isAttachedToWindow && view.isShown &&
                view.windowVisibility == View.VISIBLE) refresh(view)
        }
        pending = task
        view.post(task)
    }

    private fun observeTree(view: View) {
        removeTreeObserver()
        observer = WeakReference(view.viewTreeObserver.also {
            it.addOnWindowFocusChangeListener(focus)
            it.addOnGlobalLayoutListener(layout)
        })
    }

    private fun removeTreeObserver() {
        observer?.get()?.takeIf { it.isAlive }?.let {
            it.removeOnWindowFocusChangeListener(focus)
            it.removeOnGlobalLayoutListener(layout)
        }
        observer = null
    }

    private fun cancel() {
        pending?.let { root?.removeCallbacks(it) }
        pending = null
    }

    fun clear() {
        cancel()
        root?.removeOnAttachStateChangeListener(attachment)
        removeTreeObserver()
        rootRef = null
        visible = false
    }
}
