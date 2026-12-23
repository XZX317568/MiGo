package me.hyperpods.bridge.ui

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.AirPodsModels
import java.util.Locale

/** A bonded-device candidate is an address to verify, never proof of a supported model. */
data class PairedAirPodsDevice(
    val name: String,
    val address: String,
    val modelNumber: String = "",
    val current: Boolean = false
) {
    val previouslyVerified: Boolean get() = AirPodsModels.isKnown(modelNumber)
}

internal object PairedAirPodsOrdering {
    fun sorted(devices: List<PairedAirPodsDevice>): List<PairedAirPodsDevice> =
        devices.sortedWith(compareByDescending<PairedAirPodsDevice> { it.current }
            .thenByDescending { it.previouslyVerified }
            .thenBy { it.name.lowercase(Locale.ROOT) }.thenBy { it.address })

    /** Two octets normally distinguish same-name devices; expand on a real collision. */
    fun addressSuffix(device: PairedAirPodsDevice, devices: List<PairedAirPodsDevice>): String {
        val suffix = device.address.takeLast(5)
        val collides = devices.any { it.address != device.address && it.address.takeLast(5) == suffix }
        return if (collides) device.address else suffix
    }
}

internal class PairedAirPodsView(context: Context) : LinearLayout(context) {
    var onSelect: ((PairedAirPodsDevice) -> Unit)? = null
    var onReload: (() -> Unit)? = null
    var onSettings: (() -> Unit)? = null
    private val status = TextView(context, null, 0, R.style.HpText_SectionFooter).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val help = TextView(context, null, 0, R.style.HpText_SectionFooter).apply {
        setText(R.string.paired_airpods_help)
    }
    var needsPermission = false
        private set
    private val devices = IosCard(context)
    private val refresh = IosOptionRow(context).apply {
        bindAction(context.getString(R.string.paired_airpods_refresh))
        onSelected = { onReload?.invoke(); true }
        visibility = GONE
    }
    private var busy = false
    private var candidates: List<PairedAirPodsDevice> = emptyList()

    init {
        orientation = VERTICAL
        addView(status, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(devices, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = resources.getDimensionPixelSize(R.dimen.hp_page_margin)
        })
        addView(IosCard(context).apply {
            addView(refresh)
            addView(IosOptionRow(context).apply {
                bindAction(context.getString(R.string.paired_airpods_settings))
                onSelected = { onSettings?.invoke(); true }
            })
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(help)
        devices.visibility = GONE
        showMessage(context.getString(R.string.paired_airpods_loading))
    }

    fun showPermissionRequired(openSettings: Boolean) {
        if (!needsPermission) {
            needsPermission = true
            candidates = emptyList()
            renderDevices()
            setBusy(false)
        }
        val label = context.getString(if (openSettings) R.string.connection_permission_open_settings
            else R.string.connection_grant_permission)
        if (refresh.contentDescription != label) refresh.bindAction(label)
        refresh.visibility = VISIBLE
        showMessage(context.getString(R.string.connect_permission_required))
    }

    fun showLoading() {
        if (needsPermission) refresh.bindAction(context.getString(R.string.paired_airpods_refresh))
        needsPermission = false
        refresh.visibility = GONE
        setBusy(true)
        showMessage(context.getString(R.string.paired_airpods_loading))
    }

    fun showDevices(candidates: List<PairedAirPodsDevice>) {
        if (needsPermission) return
        this.candidates = candidates.toList()
        refresh.visibility = if (candidates.isEmpty()) VISIBLE else GONE
        renderDevices()
        showMessage(context.getString(if (candidates.isEmpty()) R.string.paired_airpods_empty else R.string.paired_airpods_select))
    }

    /** Bond history stays useful; only the latest observation owns "current". */
    fun showConnection(snapshot: ControlUiSnapshot?) {
        val observed = candidates.map { device ->
            val current = snapshot != null && snapshot.deviceAddress.equals(device.address, true) &&
                (snapshot.connected || snapshot.linkState == 1)
            val liveName = snapshot?.textValues?.get(ControlUiSnapshot.DEVICE_NAME)
                ?.takeIf { current && snapshot.connected && it.isNotBlank() }
            val liveModel = snapshot?.textValues?.get(ControlUiSnapshot.MODEL_NUMBER)
                ?.takeIf { current && snapshot?.connected == true && AirPodsModels.isKnown(it) }
            device.copy(name = liveName ?: device.name, current = current, modelNumber = liveModel ?: device.modelNumber)
        }
        if (observed == candidates) return
        candidates = observed
        renderDevices()
    }

    private fun renderDevices() {
        // A removed row must no longer accept a deferred tap or reveal its old address.
        for (index in 0 until devices.childCount) devices.getChildAt(index).apply {
            isEnabled = false
            setOnLongClickListener(null)
            (this as IosOptionRow).onSelected = null
        }
        devices.removeAllViews()
        PairedAirPodsOrdering.sorted(candidates)
            .forEach { device ->
                devices.addView(IosOptionRow(context).apply {
                    val model = if (device.previouslyVerified) AirPodsModels.of(device.modelNumber).name else ""
                    val state = context.getString(when {
                        device.current -> R.string.paired_device_current
                        device.previouslyVerified -> R.string.paired_device_verified
                        else -> R.string.paired_device_unverified
                    })
                    val suffix = context.getString(R.string.paired_device_suffix,
                        PairedAirPodsOrdering.addressSuffix(device, candidates))
                    bind(device.name.ifBlank { model.ifBlank { context.getString(R.string.paired_airpods_unnamed) } },
                        device.current, listOfNotNull(suffix, state,
                            model.takeIf { it.isNotBlank() && device.name.isNotBlank() && it != device.name })
                            .joinToString(" · "))
                    tag = device.address
                    onSelected = { onSelect?.invoke(device); false }
                    setOnLongClickListener {
                        android.widget.Toast.makeText(context, device.address, android.widget.Toast.LENGTH_LONG).show()
                        true
                    }
                })
            }
        devices.visibility = if (candidates.isEmpty()) View.GONE else View.VISIBLE
        setBusy(busy)
    }

    fun showMessage(message: String) {
        // Repeated snapshots must not repeat the same spoken status.
        help.visibility = if (candidates.isNotEmpty()) VISIBLE else GONE
        if (status.text.toString() != message) status.text = message
    }

    fun setBusy(value: Boolean) {
        busy = value
        refresh.isEnabled = !value
        refresh.alpha = if (value) .35f else 1f
        // Keep bonded AirPods selectable even when a background connection check is running
        // (for example, when the earbuds are in a bag or closed case away from the phone).
        for (i in 0 until devices.childCount) devices.getChildAt(i).apply {
            isEnabled = true
            alpha = 1f
        }
    }
}
