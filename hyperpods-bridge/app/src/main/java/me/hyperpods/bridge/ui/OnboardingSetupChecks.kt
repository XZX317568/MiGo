package me.hyperpods.bridge.ui

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.AirPodsModels

/** An observation is not a permission request, a connection attempt, or permission to advance. */
internal object OnboardingSetupChecks {
    enum class Item(val required: Boolean = true, val shownInGuide: Boolean = true) {
        BLUETOOTH_PERMISSION, BLUETOOTH_POWER, PAIRED_TARGET, CONTROL_CONNECTION,
        PHONE_MODEL(required = false, shownInGuide = false),
        SYSTEM_VERSION(required = false, shownInGuide = false),
        HEADPHONE_MODEL(required = false, shownInGuide = false),
        NOTIFICATIONS(required = false),
        BLE_LOCATION(required = false, shownInGuide = false)
    }

    enum class Status { NOT_CHECKED, VERIFIED, NEEDS_SETUP, UNKNOWN, OUTSIDE_RELEASE }
    enum class Hint { NONE, CHECK_PERMISSION, CHECK_BLUETOOTH, CHOOSE_TARGET, SYSTEM_ONLY,
        DISCONNECTED, CONTROL_UNCONFIRMED, IDENTITY_REJECTED, COMPARE_SYSTEM_VERSION }

    data class Row(val item: Item, val status: Status, val hint: Hint = Hint.NONE,
        val value: String? = null, val skipped: Boolean = false) {
        val canAdvance get() = !item.required || status == Status.VERIFIED || skipped
    }

    data class Report(val rows: List<Row>) {
        operator fun get(item: Item): Row = rows.first { it.item == item }
        val canContinue get() = rows.all { it.canAdvance }
        val firstBlocking get() = rows.firstOrNull { !it.canAdvance }?.item
    }

    data class Phone(val manufacturer: String = "", val model: String = "", val device: String = "",
        val display: String = "", val incremental: String = "")

    data class Facts(val bluetoothGranted: Boolean? = null, val bluetoothOn: Boolean? = null,
        val pairedWithTarget: Boolean? = null, val targetAddress: String? = null,
        val snapshot: ControlUiSnapshot? = null, val phone: Phone = Phone(),
        val notificationsEnabled: Boolean? = null,
        val bleLocationGranted: Boolean? = null)

    private const val RELEASE_BUILD = "OS4.0.2.0.XOLCNXM"
    private val allItems = Item.entries.toSet()

    /** Supply MainActivity's existing permission check and already-read, selection-scoped snapshot. */
    @SuppressLint("MissingPermission")
    fun read(context: Context, bluetoothGranted: Boolean?, snapshot: ControlUiSnapshot?,
        selectedAddress: String? = null, nowElapsedMs: Long = SystemClock.elapsedRealtime()): Facts {
        val current = snapshot?.takeIf { DiagnosticSupportReader.isFresh(it, nowElapsedMs) }
        val address = selectedAddress?.trim()?.takeIf { it.isNotEmpty() }
            ?: current?.deviceAddress?.trim()?.takeIf { it.isNotEmpty() }
        val adapter = if (bluetoothGranted == true) runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter
        }.getOrNull() else null
        val on = when (runCatching { adapter?.state }.getOrNull()) {
            BluetoothAdapter.STATE_ON -> true
            BluetoothAdapter.STATE_OFF -> false
            else -> null
        }
        // Only compare the requested/current address. Other bonded devices are not evidence of AirPods.
        val bonded = if (on == true) runCatching { adapter?.bondedDevices?.let { devices ->
            when {
                devices.isEmpty() -> false
                address == null -> null
                else -> devices.any { it.address.equals(address, ignoreCase = true) }
            }
        } }.getOrNull() else null
        val notifications = runCatching {
            context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled()
        }.getOrNull()
        val bleLocation = runCatching {
            me.hyperpods.bridge.protocol.AndroidBleObservation.requiredPermissions().all {
                androidx.core.content.ContextCompat.checkSelfPermission(context, it) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            }
        }.getOrNull()
        return Facts(bluetoothGranted, on, bonded, address, current,
            Phone(Build.MANUFACTURER, Build.MODEL, Build.DEVICE, Build.DISPLAY, Build.VERSION.INCREMENTAL),
            notifications, bleLocation)
    }

    private fun currentSnapshot(facts: Facts?, now: Long): ControlUiSnapshot? {
        if (facts == null || facts.bluetoothGranted != true || facts.bluetoothOn != true ||
            facts.pairedWithTarget == false || facts.targetAddress.isNullOrBlank()) return null
        return facts.snapshot?.takeIf { it.deviceAddress.equals(facts.targetAddress, true) &&
            DiagnosticSupportReader.isFresh(it, now) }
    }

    /** Re-evaluate from current facts on return; only checked/skipped item ids belong in saved state. */
    fun evaluate(facts: Facts?, nowElapsedMs: Long, checked: Set<Item> = allItems,
        skipped: Set<Item> = emptySet()): Report {
        val current = currentSnapshot(facts, nowElapsedMs)
        return Report(Item.entries.map { item ->
            val row = if (facts == null || item !in checked) Row(item, Status.NOT_CHECKED)
            else when (item) {
                Item.BLUETOOTH_PERMISSION -> Row(item, observed(facts.bluetoothGranted))
                Item.NOTIFICATIONS -> Row(item, observed(facts.notificationsEnabled))
                Item.BLE_LOCATION -> Row(item, observed(facts.bleLocationGranted))
                Item.PHONE_MODEL -> phoneModel(item, facts.phone)
                Item.SYSTEM_VERSION -> systemVersion(item, facts.phone)
                else -> when {
                    facts.bluetoothGranted != true -> Row(item, Status.UNKNOWN, Hint.CHECK_PERMISSION)
                    item == Item.BLUETOOTH_POWER -> Row(item, observed(facts.bluetoothOn))
                    facts.bluetoothOn != true -> Row(item, Status.UNKNOWN, Hint.CHECK_BLUETOOTH)
                    item == Item.PAIRED_TARGET -> {
                        val bond = facts.pairedWithTarget.takeUnless { it == true && facts.targetAddress.isNullOrBlank() }
                        Row(item, observed(bond), if (bond == null && facts.targetAddress.isNullOrBlank())
                            Hint.CHOOSE_TARGET else Hint.NONE)
                    }
                    current == null -> Row(item, Status.UNKNOWN, if (facts.targetAddress.isNullOrBlank())
                        Hint.CHOOSE_TARGET else Hint.CONTROL_UNCONFIRMED)
                    current.intValues["identity_result"] == AirPodsResult.ERR_UNSUPPORTED ->
                        Row(item, Status.OUTSIDE_RELEASE, Hint.IDENTITY_REJECTED)
                    item == Item.CONTROL_CONNECTION -> control(item, current, nowElapsedMs)
                    else -> headsetModel(item, current)
                }
            }
            row.copy(skipped = item in skipped)
        })
    }

    private fun observed(value: Boolean?): Status = when (value) {
        true -> Status.VERIFIED
        false -> Status.NEEDS_SETUP
        null -> Status.UNKNOWN
    }

    private fun control(item: Item, snapshot: ControlUiSnapshot, now: Long): Row {
        if (!snapshot.connected) return when (snapshot.linkState) {
            1 -> Row(item, Status.NEEDS_SETUP, Hint.SYSTEM_ONLY)
            2 -> Row(item, Status.NEEDS_SETUP, Hint.DISCONNECTED)
            else -> Row(item, Status.UNKNOWN, Hint.CONTROL_UNCONFIRMED)
        }
        val capability = DiagnosticSupportReader.capabilities(snapshot, now)
            .first { it.capability == SupportCapability.CONTROL }.availability
        return when (capability) {
            SupportAvailability.AVAILABLE -> Row(item, Status.VERIFIED)
            SupportAvailability.UNAVAILABLE -> Row(item, Status.NEEDS_SETUP, Hint.CONTROL_UNCONFIRMED)
            SupportAvailability.UNVERIFIED -> Row(item, Status.UNKNOWN, Hint.CONTROL_UNCONFIRMED)
        }
    }

    private fun headsetModel(item: Item, snapshot: ControlUiSnapshot): Row {
        if (!snapshot.connected) return Row(item, Status.UNKNOWN)
        val model = DiagnosticExport.safeModel(snapshot.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty())
        val status = when {
            model == "A3049" -> Status.VERIFIED
            AirPodsModels.isKnown(model) -> Status.OUTSIDE_RELEASE
            else -> Status.UNKNOWN
        }
        return Row(item, status, value = model.takeUnless { it == "unknown" })
    }

    private fun phoneModel(item: Item, phone: Phone): Row {
        val maker = metadata(phone.manufacturer)
        val device = metadata(phone.device)
        val model = metadata(phone.model)
        val status = when {
            maker == null -> Status.UNKNOWN
            !maker.equals("Xiaomi", true) && !maker.equals("Redmi", true) -> Status.OUTSIDE_RELEASE
            device != null -> if (device.equals("onyx", true)) Status.VERIFIED else Status.OUTSIDE_RELEASE
            model.equals("25053RT47C", true) || model.equals("Redmi Turbo 4 Pro", true) -> Status.VERIFIED
            else -> Status.UNKNOWN
        }
        return Row(item, status, value = listOfNotNull(maker, model).joinToString(" ").takeIf { it.isNotBlank() })
    }

    private fun systemVersion(item: Item, phone: Phone): Row {
        // Generic Android releases/build IDs do not identify a HyperOS version.
        val exact = listOf(phone.incremental, phone.display).any { it.trim().equals(RELEASE_BUILD, true) }
        return if (exact) Row(item, Status.VERIFIED, value = RELEASE_BUILD)
        else Row(item, Status.UNKNOWN, Hint.COMPARE_SYSTEM_VERSION,
            metadata(phone.display) ?: metadata(phone.incremental))
    }

    private fun metadata(text: String): String? = DiagnosticExport.safeMetadata(text)
        .takeUnless { it.equals("unknown", true) }
}
