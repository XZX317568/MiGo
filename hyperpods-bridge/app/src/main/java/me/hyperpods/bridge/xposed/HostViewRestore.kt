package me.hyperpods.bridge.xposed

import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import de.robv.android.xposed.XposedHelpers
import java.util.WeakHashMap

/** Save host content before taking over a live card; revocation returns those same views. */
internal object HostViewRestore {
    private class State(view: View, restoreChildOrder: Boolean) {
        private val ref = java.lang.ref.WeakReference(view)
        fun view(): View? = ref.get()
        val visible = view.visibility
        val selected = view.isSelected
        val activated = view.isActivated
        val duplicateParentState = view.isDuplicateParentStateEnabled
        val clickable = view.isClickable
        val longClickable = view.isLongClickable
        val enabled = view.isEnabled
        val alpha = view.alpha
        val background = view.background
        val padding = intArrayOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        // These are geometry snapshots, never replacements for the host's live parameters.
        // RecyclerView and vendor subclasses keep holder/bookkeeping state in that live object.
        val params = view.layoutParams?.let { original -> when (original) {
            is android.widget.LinearLayout.LayoutParams -> android.widget.LinearLayout.LayoutParams(original)
            is android.widget.FrameLayout.LayoutParams -> android.widget.FrameLayout.LayoutParams(original)
            is android.widget.RelativeLayout.LayoutParams -> android.widget.RelativeLayout.LayoutParams(original)
            is ViewGroup.MarginLayoutParams -> ViewGroup.MarginLayoutParams(original)
            else -> ViewGroup.LayoutParams(original)
        } }
        val text = (view as? TextView)?.text
        val colors = (view as? TextView)?.textColors
        val textSize = (view as? TextView)?.textSize
        val textGravity = (view as? TextView)?.gravity
        val fontPadding = (view as? TextView)?.includeFontPadding
        val groupGravity = (view as? LinearLayout)?.gravity
        val children = (view as? ViewGroup)?.takeIf { restoreChildOrder }?.let { group ->
            (0 until group.childCount).map { java.lang.ref.WeakReference(group.getChildAt(it)) }
        }
        val drawable = (view as? ImageView)?.drawable
        val tint = (view as? ImageView)?.imageTintList
        val listener = runCatching {
            val info = XposedHelpers.getObjectField(view, "mListenerInfo") ?: return@runCatching null
            XposedHelpers.getObjectField(info, "mOnClickListener") as? View.OnClickListener
        }.getOrNull()
        val longListener = runCatching {
            val info = XposedHelpers.getObjectField(view, "mListenerInfo") ?: return@runCatching null
            XposedHelpers.getObjectField(info, "mOnLongClickListener") as? View.OnLongClickListener
        }.getOrNull()
        fun restore() {
            val view = ref.get() ?: return
            view.visibility = visible; view.isSelected = selected; view.isEnabled = enabled; view.alpha = alpha
            view.isActivated = activated
            view.isDuplicateParentStateEnabled = duplicateParentState
            view.background = background
            view.setPadding(padding[0], padding[1], padding[2], padding[3])
            restoreLayout(view)
            if (view is ViewGroup) children?.forEachIndexed { index, weak ->
                val child = weak.get() ?: return@forEachIndexed
                if (child.parent === view && view.indexOfChild(child) != index) {
                    view.removeView(child); view.addView(child, minOf(index, view.childCount))
                }
            }
            if (view is TextView) {
                view.text = text
                if (textGravity != null) view.gravity = textGravity
                if (fontPadding != null) view.includeFontPadding = fontPadding
                if (colors != null) view.setTextColor(colors)
                if (textSize != null) view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textSize)
            }
            if (view is LinearLayout && groupGravity != null) view.gravity = groupGravity
            if (view is ImageView) { view.setImageDrawable(drawable); view.imageTintList = tint }
            view.setOnClickListener(listener)
            view.setOnLongClickListener(longListener)
            view.isClickable = clickable; view.isLongClickable = longClickable
        }
        private fun restoreLayout(view: View) {
            val saved = params ?: return
            val current = view.layoutParams ?: return
            current.width = saved.width
            current.height = saved.height
            if (current is ViewGroup.MarginLayoutParams && saved is ViewGroup.MarginLayoutParams) {
                current.setMargins(saved.leftMargin, saved.topMargin, saved.rightMargin, saved.bottomMargin)
                // MIN_VALUE is the framework's undefined relative-margin value.
                current.marginStart = if (saved.isMarginRelative) saved.marginStart else Int.MIN_VALUE
                current.marginEnd = if (saved.isMarginRelative) saved.marginEnd else Int.MIN_VALUE
            }
            when {
                current is android.widget.LinearLayout.LayoutParams && saved is android.widget.LinearLayout.LayoutParams -> {
                    current.weight = saved.weight
                    current.gravity = saved.gravity
                }
                current is android.widget.FrameLayout.LayoutParams && saved is android.widget.FrameLayout.LayoutParams ->
                    current.gravity = saved.gravity
                current is android.widget.RelativeLayout.LayoutParams && saved is android.widget.RelativeLayout.LayoutParams -> {
                    saved.rules.forEachIndexed { verb, anchor -> current.addRule(verb, anchor) }
                    current.alignWithParent = saved.alignWithParent
                }
            }
            view.layoutParams = current
        }
    }
    private val saved = WeakHashMap<View, List<State>>()
    /** A mount transaction's private checkpoint; does not consume a caller's page restoration. */
    internal fun checkpoint(views: List<View>): () -> Unit {
        val states = views.distinct().map { State(it, false) }
        return { states.forEach { it.restore() } }
    }
    fun capture(root: View, restoreChildOrder: Boolean = false) {
        if (root !in saved) saved[root] = descendants(root).map {
            // Only a caller that reorders this root owns its order. Descendant lists
            // remain under their adapter's control, even when the root opts in.
            State(it, restoreChildOrder && it === root)
        }
    }
    /** A rebuilt native card has new host controls. Never replace a saved original's contract. */
    fun captureFresh(root: View) {
        capture(root)
        val original = saved[root] ?: return
        val known = original.mapNotNull { it.view() }.toSet()
        saved[root] = original + descendants(root).filter { it !in known }.map { State(it, false) }
    }
    fun restore(root: View) {
        val states = saved.remove(root) ?: return
        states.forEach { it.restore() }
    }
    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
