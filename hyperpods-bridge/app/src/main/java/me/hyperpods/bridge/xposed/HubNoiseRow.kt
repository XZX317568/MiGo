package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 宿主不再画「噪声控制」时，补回原来那一条：标题在上，深色圆角条里三等分。
 *
 * 圆角条的底色、圆角和左右边距都从「更多设置」按钮抄来，不另配一套颜色。
 * 格子由调用方提供（真机用宿主的 HeadsetSelectItemView，测试用假格子）。
 * 任何一个格子造不出来，整行都不插入。
 */
internal object HubNoiseRow {
    internal class Placed(val section: ViewGroup, val created: Boolean)

    fun place(
        root: View,
        sectionTitle: String,
        moreSettings: String,
        volumeLabel: String,
        labels: List<String>,
        tag: String,
        onMiss: (String) -> Unit = {},
        cellFactory: (Context, String) -> View?,
    ): Placed? {
        val target = target(root, moreSettings) ?: run {
            val anchorPresent = findText(root) { matchesMoreSettings(it, moreSettings) } != null
            onMiss(if (anchorPresent) "insertion-container" else "anchor")
            return null
        }
        val card = target.card
        card.findViewWithTag<View>(tag)?.let { existing ->
            if (existing.parent != null) return Placed(existing as ViewGroup, created = false)
        }
        val anchor = target.anchor
        val index = card.indexOfChild(target.branch)
        if (index < 0) {
            onMiss("insertion-container")
            return null
        }

        val context = card.context
        val night = NightMode.isNight(context)
        val radius = cornerRadiusOf(anchor)
        val cells = ArrayList<View>(labels.size)
        for (label in labels) {
            val cell = cellFactory(context, label) ?: run {
                onMiss("host-cell:$label")
                return null
            }
            if (cell.background == null) {
                cell.background = selectedCapsule(radius, night)
                tintLabelsForCapsule(cell, night)
            }
            cell.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            cells += cell
        }

        val horizontal = horizontalMargins(anchor)
        val section = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            this.tag = tag
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (anchor.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
            }
        }
        val volume = findText(card) { isVolumeLabel(it.text?.toString(), volumeLabel) }
        section.addView(
            TextView(context).apply {
                text = sectionTitle
                if (volume != null) {
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, volume.textSize)
                    setTextColor(volume.currentTextColor)
                    typeface = volume.typeface
                } else {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(if (NightMode.isNight(context)) DARK_FALLBACK_SECTION_TEXT else LIGHT_FALLBACK_SECTION_TEXT)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = horizontal.first
                    marginEnd = horizontal.second
                    bottomMargin = dp(context, 6)
                }
            }
        )
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = anchor.background?.constantState?.newDrawable(context.resources)?.mutate()
            val inset = dp(context, 3)
            setPadding(inset, inset, inset, inset)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = horizontal.first
                marginEnd = horizontal.second
            }
        }
        for (cell in cells) bar.addView(cell)
        section.addView(bar)
        card.addView(section, index)
        return Placed(section, created = true)
    }

    /** 宿主自己的「噪声控制」出现在补行之外时，摘掉补行。 */
    fun yieldToHost(root: View, tag: String): Boolean {
        if (findHostSectionTitle(root, tag) == null) return false
        return remove(root, tag)
    }

    fun findHostSectionTitle(root: View, tag: String): View? {
        val card = target(root, null)?.card ?: return null
        fun find(view: View): View? {
            if (view.tag == tag || !visible(view)) return null
            if (view is TextView && NoiseRowLabels.isSectionTitle(view.text?.toString())) {
                val group = view.parent as? ViewGroup
                if (group != null && complete(modeCells(group, tag))) return view
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        return find(card)
    }

    fun isHeadsetCard(root: View): Boolean = target(root, null) != null ||
        findText(root) { isVolumeLabel(it.text?.toString()) } != null

    /** Hidden/preloaded siblings never count as usable cells. Keep legacy 3-cell rows remappable. */
    fun complete(cells: List<Pair<String, View>>): Boolean {
        val modes = cells.mapNotNull { NoiseRowLabels.modeFor(it.first) }.toSet()
        return cells.map { it.second }.distinct().size == 3 &&
            (modes == setOf(1, 2, 3) || modes == setOf(0, 1, 2))
    }

    fun modeCells(container: ViewGroup, excludedTag: String? = null): List<Pair<String, View>> {
        val found = LinkedHashMap<View, String>()
        fun walk(v: View) {
            if (!visible(v) || (excludedTag != null && v.tag == excludedTag)) return
            if (v is TextView) {
                val label = v.text?.toString()?.trim() ?: return
                if (NoiseRowLabels.modeFor(label) == null) return
                var cur: View = v
                while (cur.parent !== container && !cur.isClickable) {
                    cur = cur.parent as? View ?: return
                }
                if (cur !== container) found[cur] = label
            } else if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(container)
        return found.entries.map { it.value to it.key }
    }

    fun remove(root: View, tag: String): Boolean {
        val ours = target(root, null)?.card?.findViewWithTag<View>(tag) ?: return false
        val parent = ours.parent as? ViewGroup ?: return false
        parent.removeView(ours)
        return true
    }

    /** Reuse the same exact-card/unique-anchor validation for the peer-audio action. */
    internal fun insertionPoint(root: View): Pair<ViewGroup, View>? =
        target(root, null)?.let { it.card to it.branch }

    private class Target(val card: ViewGroup, val anchor: View, val branch: View)

    private fun target(root: View, moreSettings: String?): Target? {
        fun walk(v: View): Target? {
            if (!visible(v)) return null
            if (v is TextView && matchesMoreSettings(v, moreSettings)) {
                var anchor: View = v
                while (!anchor.isClickable && anchor !== root) {
                    anchor = anchor.parent as? View ?: break
                }
                var branch = anchor
                var card = branch.parent as? ViewGroup ?: return null
                while (card.childCount <= 1 && card !== root) {
                    branch = card
                    card = card.parent as? ViewGroup ?: return null
                }
                // Do not borrow an unrelated card's More Settings row.
                if (countAnchors(card, moreSettings) == 1 &&
                    (findText(card) { isVolumeLabel(it.text?.toString()) } != null ||
                    card.javaClass.name.contains("headset", true) ||
                    findText(card) { NoiseRowLabels.isSectionTitle(it.text?.toString()) } != null)) {
                    return Target(card, anchor, branch)
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))?.let { return it }
            return null
        }
        return walk(root)
    }

    private fun countAnchors(root: View, label: String?): Int {
        if (!visible(root)) return 0
        if (root is TextView && matchesMoreSettings(root, label)) return 1
        if (root !is ViewGroup) return 0
        return (0 until root.childCount).sumOf { countAnchors(root.getChildAt(it), label) }
    }

    private fun matchesMoreSettings(view: TextView, expected: String? = null): Boolean =
        isMoreSettingsLabel(view.text?.toString(), expected) || idNameOf(view).contains("more_setting")

    private fun isMoreSettingsLabel(text: String?, expected: String? = null): Boolean {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (!expected.isNullOrBlank() && trimmed.equals(expected.trim(), ignoreCase = true)) return true
        return MORE_SETTINGS_LABELS.any { trimmed.equals(it, ignoreCase = true) }
    }

    private fun isVolumeLabel(text: String?, expected: String? = null): Boolean {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (!expected.isNullOrBlank() && trimmed.equals(expected.trim(), ignoreCase = true)) return true
        return VOLUME_LABELS.any { trimmed.equals(it, ignoreCase = true) }
    }

    private fun visible(view: View): Boolean {
        var v: View? = view
        while (v != null) {
            if (v.visibility != View.VISIBLE || v.alpha <= 0f) return false
            v = v.parent as? View
        }
        return true
    }

    private fun findExactLabel(root: View, label: String): TextView? =
        findText(root) { it.text?.toString()?.trim() == label }

    private fun findText(root: View, predicate: (TextView) -> Boolean): TextView? {
        if (!visible(root)) return null
        if (root is TextView && predicate(root)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findText(root.getChildAt(i), predicate)?.let { return it }
            }
        }
        return null
    }

    private fun idNameOf(view: View): String = runCatching {
        if (view.id == View.NO_ID) "" else view.resources.getResourceEntryName(view.id)
    }.getOrDefault("")

    private fun horizontalMargins(anchor: View): Pair<Int, Int> {
        val src = anchor.layoutParams as? ViewGroup.MarginLayoutParams ?: return 0 to 0
        val start = if (src.marginStart != 0) src.marginStart else src.leftMargin
        val end = if (src.marginEnd != 0) src.marginEnd else src.rightMargin
        return start to end
    }

    internal fun cornerRadiusOf(view: View): Float {
        val bg = view.background as? GradientDrawable ?: return 0f
        if (bg.cornerRadius > 0f) return bg.cornerRadius
        val radii = bg.cornerRadii ?: return 0f
        return radii.maxOrNull() ?: 0f
    }

    private fun selectedCapsule(radius: Float, night: Boolean): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = radius
            color = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
                intArrayOf(if (night) SELECTED_PILL_DARK else SELECTED_PILL_LIGHT, android.graphics.Color.TRANSPARENT)
            )
        }

    /** 浅色/深色胶囊上选中项使用对应蓝，未选中保持宿主原色。 */
    private fun tintLabelsForCapsule(cell: View, night: Boolean) {
        val selectedColor = if (night) SELECTED_BLUE_DARK else SELECTED_BLUE_LIGHT
        fun walk(view: View) {
            if (view is TextView && !view.text.isNullOrBlank()) {
                val normal = view.currentTextColor
                view.isDuplicateParentStateEnabled = true
                view.setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
                        intArrayOf(selectedColor, normal)
                    )
                )
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(cell)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private const val SELECTED_PILL_LIGHT = 0xFFE8E8ED.toInt()
    private const val SELECTED_PILL_DARK = 0xFF32343A.toInt()
    private const val SELECTED_BLUE_LIGHT = 0xFF3482FF.toInt()
    private const val SELECTED_BLUE_DARK = 0xFF5CA3FF.toInt()
    private const val DARK_FALLBACK_SECTION_TEXT = 0x8AFFFFFF.toInt()
    private const val LIGHT_FALLBACK_SECTION_TEXT = 0x8A000000.toInt()
    private val MORE_SETTINGS_LABELS = setOf("更多设置", "More settings", "More Settings")
    private val VOLUME_LABELS = setOf("音量", "Volume")
}
