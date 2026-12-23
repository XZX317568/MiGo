package me.hyperpods.bridge.protocol

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import me.hyperpods.bridge.ModuleContract

/**
 * Hands the paired identity key (IRK) to the Xiaomi fast-connect host process.
 *
 * Only that host scans Apple advertisements around the clock, so it owns the lid
 * signal and the native dialog; the key is the one thing it cannot learn by itself.
 * Nothing else crosses the process boundary, and the key is never logged or stored
 * by the receiver.
 */
internal object LidIdentity {
    const val ACTION = "me.hyperpods.bridge.action.LID_IDENTITY"
    const val ACTION_REQUEST = "me.hyperpods.bridge.action.REQUEST_LID_IDENTITY"
    /** Checked on the RECEIVER: only this app, holding its own signature permission, may send a key. */
    const val SENDER_PERMISSION = ModuleContract.A2DP_CONTROL_PERMISSION
    const val EXTRA_ADDRESS = "address"
    const val EXTRA_KEY = "key"
    const val EXTRA_REVOKED = "revoked"
    const val HOST = "com.xiaomi.bluetooth"

    fun hex(key: ByteArray): String = key.joinToString("") { "%02x".format(it) }

    fun key(value: String?): ByteArray? {
        if (value == null || value.length != 32) return null
        val out = ByteArray(16)
        for (index in 0 until 16) {
            val high = Character.digit(value[index * 2], 16)
            val low = Character.digit(value[index * 2 + 1], 16)
            if (high < 0 || low < 0) return null
            out[index] = ((high shl 4) or low).toByte()
        }
        return out
    }

    fun publish(context: Context, target: String, key: ByteArray) {
        remember(context, target, key)
        send(context, target, key)
    }

    /** Selecting another pair retires the old opening identity before its new handshake. */
    fun forgetOtherTarget(context: Context, selected: String) {
        val target = prefs(context).getString(EXTRA_ADDRESS, null) ?: return
        if (!target.equals(selected, true)) forget(context, target)
    }

    private fun forget(context: Context, target: String) {
        prefs(context).edit().clear().apply()
        try {
            context.sendBroadcast(Intent(ACTION).setPackage(HOST)
                .putExtra(EXTRA_ADDRESS, target).putExtra(EXTRA_REVOKED, true),
                Manifest.permission.BLUETOOTH_PRIVILEGED)
        } catch (t: Exception) {
            Log.w(TAG, "paired identity revocation not delivered: ${t.javaClass.simpleName}")
        }
    }

    /** App-only verification for a selected, still-bonded target. Never expose the raw key. */
    fun forBleObservation(context: Context, target: String): BleObservationIdentity? {
        val stored = prefs(context)
        val storedTarget = stored.getString(EXTRA_ADDRESS, null)
        val identityKey = key(stored.getString(EXTRA_KEY, null))
        return try {
            BleObservationIdentity.fromPairedTarget(target, storedTarget,
                bonded = bondState(context, target) == true, identityKey = identityKey)
        } finally { identityKey?.fill(0) }
    }

    /** Ask only after the host's reply receiver is ready; explicit delivery also wakes a cold App. */
    fun requestReplay(context: Context) {
        try {
            context.sendBroadcast(
                Intent(ACTION_REQUEST).setClassName(
                    ModuleContract.APPLICATION_ID, "me.hyperpods.bridge.service.LidIdentityReceiver"
                ),
                SENDER_PERMISSION
            )
            Log.i(TAG, "paired identity replay requested by the fast-connect host")
        } catch (t: Exception) {
            Log.w(TAG, "paired identity replay request failed: ${t.javaClass.simpleName}")
        }
    }

    /**
     * The host keeps the key in memory only, so a host restart (Bluetooth toggled, reboot)
     * loses it until the next replay. Re-offer on App start and on the host's protected request,
     * without opening a control connection or waiting for the earbuds to reconnect.
     */
    fun republish(context: Context) {
        val stored = prefs(context)
        val target = stored.getString(EXTRA_ADDRESS, null) ?: return
        val key = key(stored.getString(EXTRA_KEY, null)) ?: return
        when (bondState(context, target)) {
            // Bluetooth off or permission revoked: the answer is unknown, so keep the key and
            // try again on the next start instead of throwing away a possibly good identity.
            null -> return
            false -> {
                // The device this key belonged to is gone (unpaired, reset, another pair). Replaying
                // it would keep the host from trusting a genuinely new key, so drop it instead.
                forget(context, target)
                Log.i(TAG, "stored identity dropped: the paired device is gone")
            }
            true -> send(context, target, key)
        }
    }

    /** @return null when the answer cannot be determined (Bluetooth off, permission revoked). */
    private fun bondState(context: Context, address: String): Boolean? = runCatching {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return@runCatching null
        // Without BLUETOOTH_CONNECT the bond state cannot be read at all; the answer is unknown,
        // so the stored key is kept for the next start instead of being thrown away.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return@runCatching null
        }
        // An unavailable Bluetooth service may report BOND_NONE for an existing pairing.
        // App startup during boot/Bluetooth-off must not erase the only recoverable identity.
        if (!adapter.isEnabled) return@runCatching null
        when (adapter.getRemoteDevice(address).bondState) {
            BluetoothDevice.BOND_BONDED -> true
            BluetoothDevice.BOND_NONE -> false
            else -> null
        }
    }.getOrNull()

    private fun remember(context: Context, target: String, key: ByteArray) {
        prefs(context).edit().putString(EXTRA_ADDRESS, target).putString(EXTRA_KEY, hex(key)).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences("hyperpods_lid_identity", Context.MODE_PRIVATE)

    private fun send(context: Context, target: String, key: ByteArray) {
        try {
            context.sendBroadcast(
                Intent(ACTION).setPackage(HOST)
                    .putExtra(EXTRA_ADDRESS, target)
                    .putExtra(EXTRA_KEY, hex(key)),
                // The same package name on a ROM without Xiaomi's host is not identity.
                // The real host already needs this platform permission for replay requests.
                Manifest.permission.BLUETOOTH_PRIVILEGED
            )
            Log.i(TAG, "paired identity published to the fast-connect host")
        } catch (t: Exception) {
            Log.w(TAG, "paired identity not published: ${t.javaClass.simpleName}")
        }
    }

    private const val TAG = "HyperPods/LidIdentity"
}
