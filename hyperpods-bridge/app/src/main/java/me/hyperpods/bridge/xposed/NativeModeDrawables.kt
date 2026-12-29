package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.util.Log
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R

/** Resolve native artwork from this paint's selection, never from an older hidden View. */
internal class NativeModeDrawables(private val host: Context, private val module: Context,
    private val nightModeOverride: Boolean? = null) {
    private val reportedMissing = mutableSetOf<String>()
    private val cache = HashMap<Triple<Int, Boolean, Boolean>, Drawable>()

    fun icon(mode: Int, selected: Boolean): Drawable? {
        val night = nightModeOverride ?: NightMode.isNight(host)
        val key = Triple(mode, selected, night)
        // A rebuilt segment may still own the previous drawable callback.
        cache[key]?.takeIf { it.callback == null }?.let { return it }
        val loaded = resolveIcon(mode, selected, night) ?: return null
        cache[key] = loaded
        return loaded
    }

    private fun resolveIcon(mode: Int, selected: Boolean, night: Boolean): Drawable? {
        if (mode == NoiseMode.ADAPTIVE) return module.getDrawable(
            if (selected) R.drawable.ic_mode_adaptive_on else R.drawable.ic_mode_adaptive_off)
        val stem = when (mode) {
            NoiseMode.OFF -> "closeanc"
            NoiseMode.NOISE_CANCELLATION -> "openanc"
            NoiseMode.TRANSPARENCY -> "transparent"
            else -> return null
        }
        if (night && !selected && mode == NoiseMode.TRANSPARENCY)
            return module.getDrawable(R.drawable.ic_native_transparent_off_night)
        val name = stem + if (selected) "_on" else "_off"
        val drawable = loadHost(host, name, night) ?: run {
            if (reportedMissing.add(name)) Log.w("HyperPods/Mode", "Native drawable missing: $name")
            return null
        }
        // Match the existing native row: night off/ANC assets lack transparency's halo.
        return if (night && selected && mode != NoiseMode.TRANSPARENCY)
            SelectedModeRingDrawable(drawable, 0xFF0073DD.toInt()) else drawable
    }

    companion object {
        fun loadHost(host: Context, name: String, night: Boolean = NightMode.isNight(host)): Drawable? {
            val packages = listOf(host.packageName to host.packageName,
                "com.xiaomi.settings.headsetplugin" to "com.xiaomi.settings.headsetplugin.java",
                "com.android.settings" to "com.android.settings")
            fun configured(base: Resources): Resources {
                val mode = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                if (base.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == mode) return base
                val config = Configuration(base.configuration).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
                }
                // Keep the plugin's merged assets; a package context can lose the split.
                @Suppress("DEPRECATION")
                return Resources(base.assets, base.displayMetrics, config)
            }
            fun load(resources: Resources, pkg: String): Drawable? = runCatching {
                val id = resources.getIdentifier(name, "drawable", pkg)
                if (id == 0) null else configured(resources).getDrawable(id, null)?.mutate()
            }.getOrNull()
            // Plugin/merged resources may exist only in the actual view context.
            for ((_, namespace) in packages) load(host.resources, namespace)?.let { return it }
            for ((application, namespace) in packages) {
                val resources = runCatching { host.packageManager.getResourcesForApplication(application) }.getOrNull() ?: continue
                load(resources, namespace)?.let { return it }
            }
            return null
        }
    }
}
