package me.hyperpods.bridge.xposed

import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import de.robv.android.xposed.XposedHelpers

/** A short detail page has no scrollable content, so it needs no elastic edge drag.
 * Keep nested scrolling (including the title bar) and touch dispatch owned by the host.
 * Settings strips getTarget/getSpringBackMode although the plugin copy retains them.
 * Both copies retain the backing fields and setter; read state, write through the host API. */
internal class NativeShortPageSpring private constructor(
    private val scroll: ViewGroup,
    private val spring: ViewGroup,
    private val isDetail: () -> Boolean
) : AutoCloseable {
    private var originalMode: Int? = null
    private var observer: ViewTreeObserver? = null
    private var closed = false
    private var failureLogged = false
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { refresh() }
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) { bind(); refresh() }
        override fun onViewDetachedFromWindow(view: View) { unbind() }
    }

    init {
        scroll.addOnAttachStateChangeListener(attachListener)
        bind()
    }

    private fun bind() {
        if (closed) return
        val next = scroll.viewTreeObserver
        if (next === observer) return
        unbind()
        next.addOnGlobalLayoutListener(layoutListener)
        observer = next
    }

    private fun unbind() {
        observer?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layoutListener)
        observer = null
    }

    fun refresh() {
        if (closed) return
        runCatching {
            if (!isDetail()) { restore(); return }
            val content = scroll.getChildAt(0) ?: return
            // A screen swap or inset change must finish layout before deciding its range.
            if (scroll.height <= 0 || scroll.isLayoutRequested || content.isLayoutRequested) return
            if (XposedHelpers.getObjectField(spring, "mTarget") !== scroll) { restore(); return }
            val range = XposedHelpers.callMethod(scroll, "getScrollRange") as Int
            if (range == 0) {
                if (originalMode == null) {
                    val mode = XposedHelpers.getIntField(spring, "mSpringBackMode")
                    XposedHelpers.callMethod(spring, "setSpringBackMode", 0)
                    originalMode = mode
                    Log.i(TAG, "short detail spring paused range=$range host=${scroll.javaClass.name}")
                }
            } else restore()
        }.onFailure { logFailure(it) }
    }

    private fun restore() {
        val mode = originalMode ?: return
        XposedHelpers.callMethod(spring, "setSpringBackMode", mode)
        originalMode = null
        Log.i(TAG, "detail spring restored mode=$mode")
    }

    private fun logFailure(error: Throwable) {
        if (!failureLogged) {
            failureLogged = true
            Log.w(TAG, "short detail spring unavailable host=${scroll.javaClass.name}", error)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        unbind()
        scroll.removeOnAttachStateChangeListener(attachListener)
        runCatching { restore() }.onFailure { logFailure(it) }
    }

    companion object {
        private const val TAG = "HyperPods/Nav"
        fun attach(scroll: ViewGroup, isDetail: () -> Boolean): NativeShortPageSpring? {
            // Do not walk past the nearest spring and change an unrelated enclosing screen.
            var parent = scroll.parent
            while (parent is ViewGroup) {
                var type: Class<*>? = parent.javaClass
                while (type != null) {
                    if (type.name == "miuix.springback.view.SpringBackLayout") {
                        val spring = parent
                        return runCatching {
                            if (XposedHelpers.getObjectField(spring, "mTarget") !== scroll) return null
                            XposedHelpers.getIntField(spring, "mSpringBackMode")
                            NativeShortPageSpring(scroll, spring, isDetail)
                        }.onFailure { Log.w(TAG, "short detail spring adapter unavailable", it) }.getOrNull()
                    }
                    type = type.superclass
                }
                parent = parent.parent
            }
            return null
        }
    }
}
