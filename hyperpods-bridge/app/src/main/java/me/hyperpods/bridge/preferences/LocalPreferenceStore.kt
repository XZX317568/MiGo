package me.hyperpods.bridge.preferences

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.head.HeadSettings
import me.hyperpods.bridge.service.CaseBatteryAlertPreferences
import me.hyperpods.bridge.service.LidIslandPreferences
import me.hyperpods.bridge.service.LidPopupPreferences
import me.hyperpods.bridge.service.PeerIslandPreferences

internal data class PreferenceDevice(val address: String, val name: String)
internal enum class PreferenceSection { PHONE, CASE_ALERT, HEAD, DEVICE }
internal enum class PreferenceWrite { SAVED, NOT_PERSISTED, SKIPPED }
internal data class PreferenceImportResult(
    val sections: Map<PreferenceSection, PreferenceWrite>,
    val deviceAddress: String?,
    val connectionPreferencesDeferred: Boolean,
    val headChanged: Boolean
)

/** In-process notification only. Opening the importer never creates a control service/backend. */
internal object LocalPreferenceChanges {
    var listener: ((PreferenceImportResult) -> Unit)? = null
    fun dispatch(result: PreferenceImportResult) { listener?.invoke(result) }
}

internal class LocalPreferenceStore(
    private val context: Context,
    private val commit: (SharedPreferences.Editor) -> Boolean = { it.commit() }
) {
    private val phone get() = context.getSharedPreferences("hyperpods_session", Context.MODE_PRIVATE)
    private fun profile(address: String) = context.getSharedPreferences(
        "hyperpods_session_device_${address.uppercase().replace(':', '_')}", Context.MODE_PRIVATE)

    fun snapshot(address: String? = null): LocalPreferenceTransfer {
        if (address != null) require(isBonded(address))
        val head = HeadSettings(context)
        // Resolve an upgrade's effective choice without running the protocol owner's migration.
        // A fresh install still has no choice to export; its default multipoint value is not consent.
        val choices = phone.all
        val multiDevice = choices["multi_device"] as Boolean? ?: true
        val automaticReturn = choices["automatic_audio_return"] as? Boolean ?: run {
            val legacy = choices.containsKey("multi_device") ||
                !(choices["device_mac"] as String?).isNullOrBlank()
            if (legacy) multiDevice else null
        }
        return LocalPreferenceTransfer(
            sourceVersion = BuildConfig.VERSION_NAME,
            phone = PhonePreferences(LidPopupPreferences.enabled(context), LidIslandPreferences.enabled(context),
                CaseBatteryAlertPreferences.enabled(context), multiDevice,
                automaticReturn, PeerIslandPreferences.enabled(context)),
            head = HeadPreferences(head.calls, head.notifications, head.reversed, head.lockMode, head.apps),
            device = address?.let { readDevice(it, choices) }
        ).also(LocalPreferenceCodec::validate)
    }

    /** Reading an old profile must not run migration or borrow another headset's values. */
    internal fun readDevice(address: String, phoneValues: Map<String, *> = phone.all): DevicePreferences? {
        // A single import can replace all four choices between two preference reads.
        val target = profile(address).all
        val legacy = phoneValues.takeIf {
            target["profile_initialized"] as Boolean? != true &&
                address.equals(it["device_mac"] as String?, ignoreCase = true)
        }
        fun value(key: String): Any? = if (target.containsKey(key)) target[key] else legacy?.get(key)
        val result = DevicePreferences(value("automatic_connection") as? Boolean,
            value("stem_single") as? Int, value("stem_double") as? Int, value("stem_triple") as? Int)
        return result.takeIf { it.values().isNotEmpty() }
    }

    /**
     * All parsing/validation and target checks precede writes. Each preference file is one commit;
     * failures are reported per section because Android preferences are not a multi-file transaction.
     */
    fun apply(value: LocalPreferenceTransfer, address: String?): PreferenceImportResult {
        LocalPreferenceCodec.validate(value)
        require(address == null || value.device != null && isBonded(address))
        val result = linkedMapOf<PreferenceSection, PreferenceWrite>()
        // 2026-11-11 continuousfix1：Editor 的构造与 commit 必须在同一个 SharedPreferences
        // monitor 内。旧写法先造 Editor 再提交，导入与首次迁移/失败回滚交错时会用旧快照覆盖
        // 已经报告成功的值。锁只包住一次文件提交，跨文件的部分成功语义保持不变。
        fun persist(
            section: PreferenceSection,
            preferences: () -> SharedPreferences,
            changes: SharedPreferences.Editor.() -> Unit
        ) {
            result[section] = if (runCatching {
                val target = preferences()
                synchronized(target) { commit(target.edit().apply(changes)) }
            }.getOrDefault(false))
                PreferenceWrite.SAVED else PreferenceWrite.NOT_PERSISTED
        }
        value.phone?.let {
            if (it.lidPopup != null || it.batteryIsland != null || it.multiDevice != null ||
                it.automaticAudioReturn != null || it.peerIsland != null) {
                persist(PreferenceSection.PHONE, { phone }) {
                    it.lidPopup?.let { v -> putBoolean(LidPopupPreferences.FEATURE_ID, v) }
                    it.batteryIsland?.let { v -> putBoolean(LidIslandPreferences.FEATURE_ID, v) }
                    it.peerIsland?.let { v -> putBoolean(PeerIslandPreferences.FEATURE_ID, v) }
                    it.automaticAudioReturn?.let { v -> putBoolean("automatic_audio_return", v) }
                    if (it.automaticAudioReturn == null && it.multiDevice != null &&
                        !phone.contains("automatic_audio_return")) {
                        // Capture the pre-import choice before multi_device becomes upgrade evidence.
                        // A new install stays manual; an actual legacy installation keeps its policy.
                        val legacy = phone.contains("multi_device") ||
                            !phone.getString("device_mac", "").isNullOrBlank()
                        putBoolean("automatic_audio_return",
                            legacy && phone.getBoolean("multi_device", true))
                    }
                    // Effective VendorID state changes only through normal connection setup.
                    it.multiDevice?.let { v -> putBoolean("multi_device", v)
                        .putBoolean(CONNECTION_PENDING, true) }
                }
                if (it.lidPopup != null) runCatching { context.contentResolver.notifyChange(LidPopupPreferences.uri, null) }
                if (it.batteryIsland != null) runCatching { context.contentResolver.notifyChange(LidIslandPreferences.uri, null) }
                if (it.peerIsland != null) runCatching { context.contentResolver.notifyChange(PeerIslandPreferences.uri, null) }
            }
            it.caseAlert?.let { alert ->
                persist(PreferenceSection.CASE_ALERT,
                    { context.getSharedPreferences("hyperpods_case_battery_alert", 0) }) {
                    putBoolean("enabled", alert)
                }
            }
        }
        value.head?.let {
            persist(PreferenceSection.HEAD, { context.getSharedPreferences("head_gestures", 0) }) {
                putBoolean("enabled", false)
                it.calls?.let { v -> putBoolean("calls", v) }
                it.notifications?.let { v -> putBoolean("notifications", v) }
                it.reversed?.let { v -> putBoolean("reversed", v) }
                it.lockMode?.let { v -> putInt("lock_mode", v) }
                it.apps?.let { v -> putStringSet("apps", v.toSet()) }
            }
        }
        value.device?.let { device ->
            if (address == null) result[PreferenceSection.DEVICE] = PreferenceWrite.SKIPPED
            else if (!isBonded(address)) result[PreferenceSection.DEVICE] = PreferenceWrite.NOT_PERSISTED
            else {
                persist(PreferenceSection.DEVICE, { profile(address) }) {
                    for ((key, setting) in device.values()) when (setting) {
                        is Boolean -> putBoolean(key, setting)
                        is Int -> putInt(key, setting)
                    }
                    if (device.automaticConnection != null) putBoolean(CONNECTION_PENDING, true)
                }
            }
        }
        return PreferenceImportResult(result, address,
            value.phone?.multiDevice != null || (address != null && value.device?.automaticConnection != null),
            value.head != null)
    }

    @SuppressLint("MissingPermission")
    fun pairedDevices(): List<PreferenceDevice> {
        check(hasPairingPermission(context))
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        return adapter.bondedDevices.orEmpty().filter { it.bondState == BluetoothDevice.BOND_BONDED }
            .map { PreferenceDevice(it.address.uppercase(), it.name.orEmpty()) }
            .sortedWith(compareBy({ it.name }, { it.address }))
    }

    private fun isBonded(address: String): Boolean = BluetoothAdapter.checkBluetoothAddress(address.uppercase()) &&
        runCatching { pairedDevices().any { it.address.equals(address, true) } }.getOrDefault(false)

    companion object {
        const val CONNECTION_PENDING = "local_transfer_connection_pending"
        fun hasPairingPermission(context: Context): Boolean = Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }
}
