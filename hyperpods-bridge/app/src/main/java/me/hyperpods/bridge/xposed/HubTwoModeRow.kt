package me.hyperpods.bridge.xposed

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import java.util.WeakHashMap

/** A reversible two-mode presentation of an already identified, complete native mode row. */
internal object HubTwoModeRow {
    private data class Original(val label: String, val visibility: Int, val icon: Drawable?, val mode: Int)
    private val originals = WeakHashMap<View, Original>()

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    private fun label(view: View) = descendants(view).filterIsInstance<TextView>()
        .firstOrNull { NoiseRowLabels.modeFor(it.text?.toString()) != null }
    private fun image(view: View) = descendants(view).filterIsInstance<ImageView>().firstOrNull()
    private fun localizedLabel(context: Context, mode: Int): String? = when (mode) {
        0 -> ModuleStrings.resolve(context, "mode_off").takeUnless { it == "mode_off" } ?: "关闭"
        1 -> ModuleStrings.resolve(context, "mode_anc").takeUnless { it == "mode_anc" } ?: "降噪"
        else -> null
    }

    fun has(root: View): Boolean = descendants(root).any { originals.containsKey(it) }
    fun forcedLabel(view: View): String? = originals[view]?.let { localizedLabel(view.context, it.mode) }
    fun cells(root: View): List<Pair<String, View>> = descendants(root).mapNotNull { view ->
        forcedLabel(view)?.takeIf { view.visibility == View.VISIBLE }?.let { it to view }
    }

    fun restore(root: View) {
        for (view in descendants(root)) {
            val old = originals.remove(view) ?: continue
            label(view)?.text = old.label
            view.visibility = old.visibility
            image(view)?.setImageDrawable(old.icon)
        }
    }

    fun apply(cells: List<Pair<String, View>>, offIcon: Drawable?): List<Pair<String, View>> {
        val off = cells.firstOrNull { NoiseRowLabels.modeFor(it.first) == 0 }
            ?: cells.firstOrNull { NoiseRowLabels.modeFor(it.first) == 2 } ?: return emptyList()
        val anc = cells.firstOrNull { NoiseRowLabels.modeFor(it.first) == 1 } ?: return emptyList()
        val offText = localizedLabel(off.second.context, 0) ?: "关闭"
        val ancText = localizedLabel(anc.second.context, 1) ?: "降噪"
        for ((text, view) in cells) {
            val mode = when (view) { off.second -> 0; anc.second -> 1; else -> -1 }
            originals[view] = Original(text, view.visibility, image(view)?.drawable, mode)
            if (mode < 0) view.visibility = View.GONE else {
                label(view)?.text = if (mode == 0) offText else ancText
                if (mode == 0) image(view)?.setImageDrawable(offIcon)
            }
        }
        return listOf(offText to off.second, ancText to anc.second)
    }
}
