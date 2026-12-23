package me.hyperpods.bridge.xposed

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.xposed.HostViewQuery.findFirstTextView
import me.hyperpods.bridge.xposed.SettingsInjector.log
import me.hyperpods.bridge.xposed.SettingsInjector.reportHostResourceMiss

/** Stateless mode-row drawing / cloning helpers moved verbatim from SettingsInjector (2026-11-22, 5A-2). */
internal object NativeModeRowPainter {
    internal fun resetRowAlpha(parent: ViewGroup) {
        for (i in 0 until parent.childCount) {
            resetViewAlpha(parent.getChildAt(i))
        }
    }

    internal fun resetViewAlpha(v: View) {
        v.alpha = 1f
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) resetViewAlpha(v.getChildAt(i))
        }
    }

    internal fun resolvePluginColor(ctx: Context, name: String, fallback: Int): Int {
        for (pkg in listOf(
            ctx.packageName,
            "com.xiaomi.settings.headsetplugin.java",
            "com.android.settings"
        )) {
            try {
                val res = ctx.packageManager.getResourcesForApplication(pkg)
                val id = res.getIdentifier(name, "color", pkg)
                if (id != 0) return res.getColor(id, null)
            } catch (_: Throwable) {
            }
        }
        try {
            val id = ctx.resources.getIdentifier(name, "color", ctx.packageName)
            if (id != 0) return ctx.getColor(id)
        } catch (_: Throwable) {
        }
        reportHostResourceMiss("color", name)
        return fallback
    }

    /**
     * Integer resource from the HyperOS headset plugin, e.g. `headset_set_dimens` /
     * `headset_unset_dimens` — the two icon-box heights `AncController.updateImageParament`
     * feeds into `lp.height` for the selected / unselected state.
     */
    internal fun resolvePluginInteger(ctx: Context, name: String, fallback: Int): Int {
        for (pkg in listOf(
            ctx.packageName,
            "com.xiaomi.settings.headsetplugin.java",
            "com.android.settings"
        )) {
            try {
                val res = ctx.packageManager.getResourcesForApplication(pkg)
                val id = res.getIdentifier(name, "integer", pkg)
                if (id != 0) return res.getInteger(id)
            } catch (_: Throwable) {
            }
        }
        reportHostResourceMiss("integer", name)
        return fallback
    }

    internal fun setSystemDrawable(iv: ImageView, ctx: Context, name: String): Boolean {
        NativeModeDrawables.loadHost(ctx, name)?.let {
            iv.setImageDrawable(it)
            return true
        }
        reportHostResourceMiss("drawable-system", name)
        return false
    }

    @SuppressLint("SetTextI18n")
    internal fun cloneNativeModeItem(ctx: Context, template: View, parent: ViewGroup): View {
        // Deep structural clone of one mode cell (usually vertical LinearLayout: icon + label)
        return try {
            val copy = deepCloneView(template, ctx)
            applyAdaptiveLabel(copy, ctx)
            // LayoutParams: match template width/weight for equal share
            val srcLp = template.layoutParams
            copy.layoutParams = when {
                srcLp is LinearLayout.LayoutParams -> {
                    LinearLayout.LayoutParams(srcLp).apply {
                        // keep weight; if 0 and width 0, set weight 1
                        if (width == 0 && weight == 0f) weight = 1f
                    }
                }
                parent is LinearLayout -> {
                    LinearLayout.LayoutParams(0, srcLp?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                srcLp != null -> ViewGroup.LayoutParams(srcLp.width, srcLp.height)
                else -> ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            copy.isClickable = true
            copy.isFocusable = true
            copy.visibility = View.VISIBLE
            copy
        } catch (t: Throwable) {
            log("deepClone fail, fallback: $t")
            createFallbackItem(ctx, template, parent)
        }
    }

    internal fun deepCloneView(src: View, ctx: Context): View {
        when (src) {
            is TextView -> {
                return TextView(ctx).also { dst ->
                    copyViewBasics(src, dst)
                    dst.text = src.text
                    dst.setTextSize(TypedValue.COMPLEX_UNIT_PX, src.textSize)
                    dst.setTextColor(src.currentTextColor)
                    dst.gravity = src.gravity
                    dst.typeface = src.typeface
                    dst.maxLines = src.maxLines
                    dst.ellipsize = src.ellipsize
                }
            }
            is ImageView -> {
                return ImageView(ctx).also { dst ->
                    copyViewBasics(src, dst)
                    dst.scaleType = src.scaleType
                    dst.setImageDrawable(src.drawable?.constantState?.newDrawable()?.mutate())
                    dst.imageTintList = src.imageTintList
                    dst.imageAlpha = src.imageAlpha
                }
            }
            is LinearLayout -> {
                return LinearLayout(ctx).also { dst ->
                    copyViewBasics(src, dst)
                    dst.orientation = src.orientation
                    dst.gravity = src.gravity
                    dst.weightSum = src.weightSum
                    dst.showDividers = src.showDividers
                    dst.dividerDrawable = src.dividerDrawable
                    dst.dividerPadding = src.dividerPadding
                    for (i in 0 until src.childCount) {
                        val child = src.getChildAt(i)
                        val childCopy = deepCloneView(child, ctx)
                        val lp = child.layoutParams
                        dst.addView(
                            childCopy,
                            when (lp) {
                                is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(lp)
                                else -> ViewGroup.LayoutParams(
                                    lp?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
                                    lp?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT
                                )
                            }
                        )
                    }
                }
            }
            is ViewGroup -> {
                // Generic group -LinearLayout vertical container preserving children
                return LinearLayout(ctx).also { dst ->
                    copyViewBasics(src, dst)
                    dst.orientation = LinearLayout.VERTICAL
                    dst.gravity = Gravity.CENTER
                    for (i in 0 until src.childCount) {
                        val child = src.getChildAt(i)
                        val childCopy = deepCloneView(child, ctx)
                        val lp = child.layoutParams
                        dst.addView(
                            childCopy,
                            ViewGroup.LayoutParams(
                                lp?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
                                lp?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                        )
                    }
                }
            }
            else -> {
                return View(ctx).also { copyViewBasics(src, it) }
            }
        }
    }

    internal fun copyViewBasics(src: View, dst: View) {
        dst.setPadding(src.paddingLeft, src.paddingTop, src.paddingRight, src.paddingBottom)
        dst.background = src.background?.constantState?.newDrawable()?.mutate()
        dst.minimumWidth = src.minimumWidth
        dst.minimumHeight = src.minimumHeight
        dst.visibility = View.VISIBLE
        dst.isEnabled = true
        dst.alpha = 1f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            dst.layoutDirection = src.layoutDirection
        }
    }

    @SuppressLint("SetTextI18n")
    internal fun applyAdaptiveLabel(root: View, ctx: Context) {
        val label = resolveAdaptiveLabel(ctx)
        val tv = findFirstTextView(root)
        if (tv != null) {
            tv.text = label
            return
        }
        // No text -add a label under icon if group
        if (root is ViewGroup) {
            val text = TextView(ctx).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
            root.addView(
                text,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    internal fun resolveAdaptiveLabel(ctx: Context): String {
        // Prefer system plugin string if present
        for (name in listOf("miheadset_adaptive", "anc_adaptive")) {
            try {
                val pkg = ctx.packageName
                // Plugin resources may be in split; try host + common plugin package
                for (p in listOf(pkg, "com.xiaomi.settings.headsetplugin.java", "com.android.settings")) {
                    val id = ctx.packageManager.getResourcesForApplication(p)
                        .getIdentifier(name, "string", p)
                    if (id != 0) {
                        val s = ctx.packageManager.getResourcesForApplication(p).getString(id)
                        if (s.isNotBlank()) return s
                    }
                }
            } catch (_: Throwable) {
            }
            try {
                val id = ctx.resources.getIdentifier(name, "string", ctx.packageName)
                if (id != 0) {
                    val s = ctx.getString(id)
                    if (s.isNotBlank()) return s
                }
            } catch (_: Throwable) {
            }
        }
        // Device is zh-CN HyperOS -自适应
        reportHostResourceMiss("string", "miheadset_adaptive|anc_adaptive")
        return ModuleStrings.resolve(ctx, "inject_a11y_adaptive")
    }

    // 2026-10-10 与 FeatureUiInjector.dp 等价的 dp→px 换算，替代手算 n*density
    internal fun dp(ctx: Context, n: Int): Int =
        (n * ctx.resources.displayMetrics.density).toInt()

    @SuppressLint("SetTextI18n")
    internal fun createFallbackItem(ctx: Context, template: View, parent: ViewGroup): View {
        return TextView(ctx).apply {
            text = resolveAdaptiveLabel(ctx)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            // 2026-10-10 间距改用 dp()，替换手算 (n * density)
            setPadding(
                dp(ctx, 4),
                dp(ctx, 8),
                dp(ctx, 4),
                dp(ctx, 8)
            )
            isClickable = true
            isFocusable = true
            background = template.background?.constantState?.newDrawable()?.mutate()
            layoutParams = when {
                template.layoutParams is LinearLayout.LayoutParams -> {
                    val src = template.layoutParams as LinearLayout.LayoutParams
                    LinearLayout.LayoutParams(0, src.height, 1f)
                }
                parent is LinearLayout -> LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                else -> ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
        }
    }

    /**
     * Same source of truth as the App: [Off] -> Transparency -> Adaptive -> ANC.
     * Off visibility is managed separately; hidden cells consume no layout width.
     */
    internal fun reorderToAppleLayout(
        parent: ViewGroup,
        off: View?,
        on: View?,
        transparent: View?,
        adaptive: View?
    ) {
        if (off == null || on == null || transparent == null || adaptive == null) return
        val views = mapOf(NoiseMode.OFF to off, NoiseMode.TRANSPARENCY to transparent,
            NoiseMode.ADAPTIVE to adaptive, NoiseMode.NOISE_CANCELLATION to on)
        val list = me.hyperpods.bridge.ui.noiseSegmentModes(withOff = true, withAdaptive = true)
            .map { views.getValue(it) }
        if (!list.all { it.parent === parent }) return

        val currentIndices = list.map { parent.indexOfChild(it) }
        val targetIndices = listOf(0, 1, 2, 3)
        if (currentIndices == targetIndices && parent.childCount == 4) return

        log("reordering mode row from $currentIndices to App layout [Off, Transparent, Adaptive, On]")
        if (parent.childCount == 4) {
            parent.removeAllViews()
            for (v in list) {
                parent.addView(v)
            }
        } else {
            val minIndex = currentIndices.minOrNull() ?: 0
            list.forEach { parent.removeView(it) }
            list.forEachIndexed { idx, v ->
                parent.addView(v, (minIndex + idx).coerceAtMost(parent.childCount))
            }
        }
    }

}
