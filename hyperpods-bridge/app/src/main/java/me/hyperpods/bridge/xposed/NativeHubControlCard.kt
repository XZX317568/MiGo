package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.lang.ref.WeakReference
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.ui.AppleDeviceArt

/** A native body inside the existing STATUS_BAR_SUB_PANEL, never another window or Activity. */
internal class NativeHubControlCard(context: Context, private val module: Context,
    slider: SeekBar, more: View, noiseCells: List<Pair<String, View>>) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()
    private val title = text(20f, Color.WHITE).apply { tag = "hub_device_name"; maxLines = 2 }
    private val batteries = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val batteryLabels = ArrayList<TextView>()
    private val batterySlots = ArrayList<View>()
    private val chargingIcons = ArrayList<ImageView>()
    private val heroLeft = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val heroRight = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val hero = LinearLayout(context).apply {
        tag = "hub_product_pair"; orientation = HORIZONTAL
        addView(heroLeft, LayoutParams(0, -1, 1f)); addView(heroRight, LayoutParams(0, -1, 1f))
    }
    private val noiseCells = noiseCells.map { it.second }
    private val cellBackgrounds = java.util.WeakHashMap<View, GradientDrawable>()
    private val noiseIcons = java.util.WeakHashMap<View, android.graphics.drawable.Drawable>()
    val volumeFace = HubVolumeFace(context, module)
    val spatialCells: List<View>
    private var productName: String? = null
    // The View retains its mount while attached. The process registry itself holds only weak refs.
    var mount: NativeHubCardMount? = null

    init {
        tag = TAG; orientation = VERTICAL
        setPadding(dp(16), dp(24), dp(16), dp(22))
        addView(title, LayoutParams(-1, -2).apply { marginStart = dp(8); marginEnd = dp(8) })
        for ((index, name) in listOf("左耳", "右耳", "充电盒").withIndex()) {
            val slot = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; tag = "hub_battery_$index" }
            val icon = ImageView(context).apply {
                setImageDrawable(drawable(if (index == 2) "hp_hub_battery_case" else "hp_hub_battery_bud"))
                imageTintList = ColorStateList.valueOf(0xB3FFFFFF.toInt())
                if (index == 1) scaleX = -1f
                contentDescription = name
            }
            slot.addView(icon, LayoutParams(dp(if (index == 2) 14 else 9), dp(14)))
            val label = text(14f, 0xB3FFFFFF.toInt())
            slot.addView(label, LayoutParams(-2, -2).apply { marginStart = dp(3) })
            val charging = ImageView(context).apply { setImageDrawable(drawable("hp_hub_charging")); visibility = GONE }
            slot.addView(charging, LayoutParams(dp(10), dp(14)))
            slot.setPadding(0, 0, dp(9), 0); chargingIcons += charging
            batteries.addView(slot); batteryLabels += label; batterySlots += slot
        }
        addView(batteries, LayoutParams(-1, -2).apply { marginStart = dp(8); topMargin = dp(4) })
        val heroArea = FrameLayout(context).apply {
            addView(hero, FrameLayout.LayoutParams(dp(128), dp(96), Gravity.CENTER))
        }
        addView(heroArea, LayoutParams(-1, dp(176)))
        val volume = LinearLayout(context).apply {
            orientation = VERTICAL; tag = "hub_volume"; background = capsule(22, 0x550F1619)
            setPadding(dp(16), dp(15), dp(16), dp(10))
            addView(text(17f, 0xDDFFFFFF.toInt()).apply { text = local("音量", "Volume") }, LayoutParams(-1, -2))
            val track = FrameLayout(context)
            detach(slider)
            track.addView(slider, FrameLayout.LayoutParams(-1, -1))
            track.addView(volumeFace, FrameLayout.LayoutParams(-1, -1))
            addView(track, LayoutParams(-1, dp(42)).apply { topMargin = dp(5) })
        }
        addView(volume, LayoutParams(-1, -2))
        if (noiseCells.isNotEmpty()) {
            val bar = section(local("噪声控制", "Noise control"), "hub_noise_section")
            for ((_, cell) in noiseCells) { detach(cell); styleCell(cell); bar.addView(cell, LayoutParams(0, dp(50), 1f)) }
        }
        val spatial = section(local("空间音频", "Spatial audio"), "hub_spatial_section")
        spatialCells = listOf(local("沉浸声", "Immersive"), local("头部追踪", "Head tracking"), local("关闭", "Off"))
            .mapIndexed { i, label -> newCell(label, listOf("hp_hub_spatial_immersive", "hp_hub_spatial_tracking", "hp_hub_spatial_off")[i]) }
        spatialCells.forEach { spatial.addView(it, LayoutParams(0, dp(50), 1f)) }
        detach(more)
        more.background = capsule(22, 0x550F1619)
        more.setPadding(dp(12), 0, dp(12), 0)
        walk(more).filterIsInstance<TextView>().forEach { it.textSize = 18f; it.setTextColor(Color.WHITE); it.gravity = Gravity.CENTER }
        val moreRow = FrameLayout(context).apply {
            tag = "hub_more_settings" // Our grouping tag must not overwrite the host's device data.
            addView(more, FrameLayout.LayoutParams(-1, -1))
        }
        addView(moreRow, LayoutParams(-1, dp(50)).apply { topMargin = dp(24); marginStart = dp(10); marginEnd = dp(10) })
    }
    fun show(snapshot: ControlUiSnapshot) {
        val number = snapshot.textValues[ControlUiSnapshot.MODEL_NUMBER]
        val name = snapshot.textValues[ControlUiSnapshot.DEVICE_NAME]?.takeIf { it.isNotBlank() }
            ?: snapshot.textValues[ControlUiSnapshot.MODEL_NAME]?.takeIf { it.isNotBlank() } ?: number.orEmpty()
        if (title.text.toString() != name) title.text = name
        val single = AppleDeviceArt.singleBattery(number)
        batterySlots[1].visibility = if (single) GONE else VISIBLE
        batterySlots[2].visibility = if (AppleDeviceArt.hasCaseBattery(number)) VISIBLE else GONE
        for ((i, key) in listOf("battery_left", "battery_right", "battery_case").withIndex()) {
            val percent = snapshot.intValues[key]?.takeIf { it in 0..100 }?.let { "$it%" } ?: "–"
            val charging = snapshot.booleanValues["${key}_charging"] == true
            if (batteryLabels[i].text.toString() != percent) batteryLabels[i].text = percent
            chargingIcons[i].visibility = if (charging) VISIBLE else GONE
            batteryLabels[i].contentDescription = "$percent${if (charging) local("，充电中", ", charging") else ""}"
        }
        val art = AppleDeviceArt.of(number)
        if (productName != art?.productName || heroLeft.drawable == null) {
            // The catalogue's product PNG contains a CASE as well as buds. Use its real component
            // resources, never crop an imagined region or let that composite bring the case back.
            val left = art?.productName?.let { module.resources.getIdentifier(it + "_left", "drawable", BuildConfig.APPLICATION_ID) }
            val right = art?.productName?.let { module.resources.getIdentifier(it + "_right", "drawable", BuildConfig.APPLICATION_ID) }
            heroLeft.setImageDrawable(left?.takeIf { it != 0 }?.let { AppleDeviceArt.drawable(context, it) })
            heroRight.setImageDrawable(right?.takeIf { it != 0 }?.let { AppleDeviceArt.drawable(context, it) })
            productName = art?.productName
        }
        hero.contentDescription = snapshot.textValues[ControlUiSnapshot.MODEL_NAME] ?: number
        noiseCells.forEach(::styleCell)
    }
    private fun section(label: String, name: String): LinearLayout {
        val section = LinearLayout(context).apply { orientation = VERTICAL; tag = name }
        section.addView(text(13f, 0x99FFFFFF.toInt()).apply { text = label }, LayoutParams(-1, -2).apply {
            marginStart = dp(10); bottomMargin = dp(9)
        })
        val bar = LinearLayout(context).apply {
            orientation = HORIZONTAL; background = capsule(29, 0x550F1619); setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        section.addView(bar, LayoutParams(-1, -2))
        addView(section, LayoutParams(-1, -2).apply { topMargin = dp(14) })
        return bar
    }
    private fun newCell(label: String, icon: String): View = LinearLayout(context).apply {
        orientation = VERTICAL; gravity = Gravity.CENTER
        addView(ImageView(context).apply { setImageDrawable(drawable(icon)); isDuplicateParentStateEnabled = true }, LayoutParams(dp(28), dp(28)))
        addView(text(12f, Color.WHITE).apply { text = label; gravity = Gravity.CENTER }, LayoutParams(-1, -2))
        styleCell(this)
    }
    private fun styleCell(cell: View) {
        val background = cellBackgrounds.getOrPut(cell) { GradientDrawable().apply {
            cornerRadius = dp(26).toFloat(); color = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(0xC7ECEEEE.toInt(), Color.TRANSPARENT))
        } }
        if (cell.background !== background) cell.background = background
        cell.setPadding(0, dp(3), 0, dp(3))
        if (cell is LinearLayout) cell.gravity = Gravity.CENTER
        val colors = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()), intArrayOf(BLUE, Color.WHITE))
        walk(cell).forEach { child ->
            if (child !== cell) child.isDuplicateParentStateEnabled = true
            if (child is TextView) { child.textSize = 12f; child.setTextColor(colors); child.gravity = Gravity.CENTER; child.includeFontPadding = false }
            if (child is ImageView) {
                child.imageTintList = colors
                child.layoutParams?.takeIf { it.width != dp(28) || it.height != dp(28) }?.let { it.width = dp(28); it.height = dp(28); child.layoutParams = it }
            }
        }
        val mode = walk(cell).filterIsInstance<TextView>().firstNotNullOfOrNull { NoiseRowLabels.modeFor(it.text?.toString()) }
        // Spatial "Off" is not a noise icon target. Only the three owned noise cells are repaired.
        if (cell in noiseCells && mode != null) repairNoiseIcon(cell, mode)
    }
    fun repairNoiseIcon(cell: View, mode: Int): Boolean {
        val name = when (mode) {
            me.hyperpods.bridge.NoiseMode.TRANSPARENCY -> "hp_hub_transparency"
            me.hyperpods.bridge.NoiseMode.ADAPTIVE -> "hp_hub_adaptive_selector"
            me.hyperpods.bridge.NoiseMode.NOISE_CANCELLATION -> "hp_hub_anc"
            else -> return false
        }
        val image = walk(cell).filterIsInstance<ImageView>().firstOrNull() ?: return false
        val icon = noiseIcons.getOrPut(cell) { requireNotNull(drawable(name)).mutate() }
        if (image.drawable !== icon) image.setImageDrawable(icon)
        image.isSelected = cell.isSelected
        return true
    }
    private fun text(size: Float, color: Int) = TextView(context).apply {
        textSize = size; setTextColor(color); includeFontPadding = false; typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private fun capsule(radius: Int, color: Int) = GradientDrawable().apply { cornerRadius = dp(radius).toFloat(); setColor(color) }
    private fun drawable(name: String) = module.getDrawable(module.resources.getIdentifier(name, "drawable", BuildConfig.APPLICATION_ID))
    private fun local(zh: String, en: String) = if (resources.configuration.locales[0].language == "zh") zh else en

    companion object {
        const val TAG = "hyperpods_hub_control_card"
        const val BLUE: Int = 0xFF3482FF.toInt()
        fun repairOwnedNoiseIcon(cell: View, mode: Int): Boolean {
            var parent: View? = cell.parent as? View
            while (parent != null) {
                if (parent is NativeHubControlCard) return parent.repairNoiseIcon(cell, mode)
                parent = parent.parent as? View
            }
            return false
        }
        fun selectCell(cell: View, selected: Boolean) { walk(cell).forEach { it.isSelected = selected; it.isActivated = selected } }
        fun walk(view: View): List<View> = listOf(view) + if (view is ViewGroup)
            (0 until view.childCount).flatMap { walk(view.getChildAt(it)) } else emptyList()
        private fun detach(view: View) { (view.parent as? ViewGroup)?.removeView(view) }
    }
}

/** Saves the host's real callbacks and slots, and restores them only to the same unrebuilt card. */
internal class NativeHubCardMount private constructor(root: View, parent: ViewGroup, body: NativeHubControlCard,
    private val originals: List<View>, private val slots: List<Slot>, private val owns: (View) -> Boolean,
    private val restoreContent: () -> Unit) {
    private val rootRef = WeakReference(root)
    private val parentRef = WeakReference(parent)
    private val bodyRef = WeakReference(body)
    private var volume: HubMediaVolume? = null
    private var spatial: HubSpatialAudio? = null
    private var closed = false
    private fun initialize(root: View, slider: SeekBar, engine: HubSpatialEngine) {
        val body = requireNotNull(bodyRef.get())
        volume = HubMediaVolume(root, slider, body.volumeFace)
        spatial = HubSpatialAudio(root, body.spatialCells, engine) { rootRef.get()?.let(owns) == true }
    }
    fun current() = !closed && bodyRef.get()?.parent === parentRef.get()
    fun show(snapshot: ControlUiSnapshot) {
        if (closed || rootRef.get()?.let(owns) != true) return
        bodyRef.get()?.show(snapshot); volume?.refresh(); spatial?.refresh()
    }
    fun close(restore: Boolean = true) {
        if (closed) return
        closed = true
        runCatching { volume?.close() }.onFailure { android.util.Log.w("HyperPods/HubCard", "Volume cleanup failed", it) }
        runCatching { spatial?.close() }.onFailure { android.util.Log.w("HyperPods/HubCard", "Spatial cleanup failed", it) }
        volume = null; spatial = null
        val body = bodyRef.get()
        val parent = parentRef.get()
        val canRestore = restore && body?.parent === parent && parent != null &&
            (0 until parent.childCount).all { parent.getChildAt(it) === body || parent.getChildAt(it).tag == NativeHubPeerAudio.TAG }
        if (canRestore) { slots.forEach { it.restore() }; restoreContent() }
        (body?.parent as? ViewGroup)?.removeView(body)
        if (canRestore) originals.forEachIndexed { i, v ->
            // Slider and More Settings were restored out of the body first. Put those same
            // objects back in their original order too, not just the still-detached branches.
            if (v.parent === parent && parent!!.indexOfChild(v) != i) parent.removeView(v)
            if (v.parent == null) parent!!.addView(v, i.coerceAtMost(parent.childCount))
        }
        body?.mount = null
    }
    private class Slot(val view: View) {
        val parent = view.parent as? ViewGroup
        val index = parent?.indexOfChild(view) ?: 0
        val params = view.layoutParams
        fun restore() { (view.parent as? ViewGroup)?.removeView(view); parent?.addView(view, index.coerceAtMost(parent.childCount), params) }
    }
    companion object {
        fun create(root: View, snapshot: ControlUiSnapshot, cells: List<Pair<String, View>>, owns: (View) -> Boolean,
            engine: HubSpatialEngine? = null): NativeHubCardMount? {
            val (parent, moreBranch) = HubNoiseRow.insertionPoint(root) ?: return null
            // Existing small/partial cards keep their old entry contract; this is the expanded body.
            val all = NativeHubControlCard.walk(parent)
            val slider = all.filterIsInstance<SeekBar>().singleOrNull() ?: return null
            val knownTitle = all.filterIsInstance<TextView>().any {
                runCatching { it.resources.getResourceEntryName(it.id) }.getOrNull() == "headset_device_name"
            }
            val product = all.filterIsInstance<ImageView>().any {
                runCatching { it.resources.getResourceEntryName(it.id) }.getOrNull() in setOf("device_item", "headset_icon")
            }
            if (!knownTitle || !product) return null
            val originals = (0 until parent.childCount).map { parent.getChildAt(it) }.filter { it.tag != NativeHubPeerAudio.TAG }
            val slots = (listOf(slider, moreBranch) + cells.map { it.second }).map(::Slot)
            val restoreContent = HostViewRestore.checkpoint(originals.flatMap(NativeHubControlCard::walk))
            var body: NativeHubControlCard? = null
            var mount: NativeHubCardMount? = null
            try {
                val module = if (root.context.packageName == BuildConfig.APPLICATION_ID) root.context
                    else root.context.createPackageContext(BuildConfig.APPLICATION_ID, 0)
                body = NativeHubControlCard(root.context, module, slider, moreBranch, cells)
                // Only this card's old find-sound views are disarmed; protocol and other pages remain.
                originals.flatMap { NativeHubControlCard.walk(it) }.filterIsInstance<TextView>().filter {
                    it.text?.toString()?.trim() in setOf("响铃查找", "Ring to find", "Find by sound")
                }.forEach { label ->
                    var v: View = label
                    while (!v.isClickable && v.parent is View && v.parent !== parent) v = v.parent as View
                    NativeHubControlCard.walk(v).forEach { it.setOnClickListener(null); it.setOnLongClickListener(null) }
                }
                originals.forEach { if (it.parent === parent) parent.removeView(it) }
                parent.addView(body, 0, ViewGroup.LayoutParams(-1, -2))
                mount = NativeHubCardMount(root, parent, body, originals, slots, owns, restoreContent)
                mount.initialize(root, slider, engine ?: AndroidHubSpatialEngine(root.context, snapshot.deviceAddress))
                body.mount = mount; mount.show(snapshot)
                return mount
            } catch (e: Exception) {
                if (mount != null) mount.close()
                else {
                    slots.forEach { it.restore() }; restoreContent()
                    (body?.parent as? ViewGroup)?.removeView(body)
                    originals.forEachIndexed { i, view ->
                        if (view.parent === parent && parent.indexOfChild(view) != i) parent.removeView(view)
                        if (view.parent == null) parent.addView(view, i.coerceAtMost(parent.childCount))
                    }
                }
                android.util.Log.w("HyperPods/HubCard", "Native control card mount rolled back", e)
                return null
            }
        }
    }
}
