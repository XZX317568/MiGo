package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.utils.FastBleCrypto

/** Identity evidence for one bonded target; never printed, exported or persisted here. */
internal class BleObservationIdentity private constructor(
    private val target: String,
    private val key: ByteArray
) {
    private val verifier = FastBleCrypto.ScopedRpaVerifier(key)
    private var destroyed = false
    fun verifies(targetAddress: String, advertisedAddress: String): Boolean =
        !destroyed && target == normalizeAddress(targetAddress) && runCatching {
            verifier.verifies(advertisedAddress)
        }.getOrDefault(false)

    fun destroy() { destroyed = true; key.fill(0); verifier.destroy() }

    companion object {
        fun fromPairedTarget(selected: String, stored: String?, bonded: Boolean,
            identityKey: ByteArray?): BleObservationIdentity? {
            val address = normalizeAddress(selected) ?: return null
            if (!bonded || address != normalizeAddress(stored) || identityKey?.size != 16) return null
            return BleObservationIdentity(address, identityKey.copyOf())
        }

        fun normalizeAddress(value: String?): String? =
            FastBleCrypto.normalizeTrimmedMac(value, rejectZero = false)
    }
}

/** Clear-text Apple proximity battery layout, adapted from LibrePods BLEManager (GPL-3.0-or-later).
 * Source: third_party/librepods/android/.../bluetooth/BLEManager.kt, parseProximityMessage.
 * These are approximate ten-percent readings, not the precise AACP battery report.
 */
internal object BleProximityBattery {
    data class Slot(val level: Int = -1, val charging: Boolean = false)
    data class Reading(val left: Slot, val right: Slot, val case: Slot) {
        val hasReading get() = left.level in 0..100 || right.level in 0..100 || case.level in 0..100
    }

    fun parse(data: ByteArray): Reading? {
        VerifiedLidState.proximity(data) ?: return null
        val primaryLeft = data[5].toInt() and 0x20 != 0
        val buds = data[6].toInt() and 0xff
        val flags = (data[7].toInt() and 0xff) ushr 4
        fun slot(nibble: Int, charging: Boolean): Slot {
            val level = when (nibble) {
                in 0..9 -> nibble * 10
                in 10..14 -> 100
                else -> -1
            }
            return Slot(level, level >= 0 && charging)
        }
        val first = slot(buds and 15, flags and 1 != 0)
        val second = slot(buds ushr 4, flags and 2 != 0)
        return Reading(
            if (primaryLeft) first else second,
            if (primaryLeft) second else first,
            slot(data[7].toInt() and 15, flags and 4 != 0)
        )
    }
}

/** Observation only: has no connection, session-admission, model-capability or control fields. */
internal data class VerifiedBleBattery(
    val targetAddress: String,
    val observedAtElapsedMs: Long,
    val battery: BleProximityBattery.Reading
) {
    fun isFreshFor(target: String?, nowElapsedMs: Long): Boolean =
        targetAddress == BleObservationIdentity.normalizeAddress(target) &&
            BatteryFreshness.isFresh(observedAtElapsedMs, nowElapsedMs, clockToleranceMs = 0)
}

internal object BleObservationAdmission {
    /** Old/batched advertisements cannot extend a new scan or make old readings look current. */
    const val MAX_CALLBACK_AGE_MS = 5_000L

    fun accept(target: String, identity: BleObservationIdentity?, address: String,
        data: ByteArray, capturedAtMs: Long, startedAtMs: Long, nowMs: Long,
        previousAtMs: Long): VerifiedBleBattery? {
        if (capturedAtMs <= 0 || capturedAtMs < startedAtMs || capturedAtMs <= previousAtMs ||
            nowMs - capturedAtMs !in 0..MAX_CALLBACK_AGE_MS) return null
        if (identity?.verifies(target, address) != true) return null
        val battery = BleProximityBattery.parse(data)?.takeIf { it.hasReading } ?: return null
        return VerifiedBleBattery(BleObservationIdentity.normalizeAddress(target) ?: return null,
            capturedAtMs, battery)
    }
}

/** App-process cache for the service's shared snapshot, not an alternative control backend. */
internal object AppBleBatteryStore {
    private var reading: VerifiedBleBattery? = null
    private var owner: Any? = null
    @Volatile var onChanged: (() -> Unit)? = null
    @Volatile var onLidObserved: ((target: String, lidOpen: Boolean, observedAtMs: Long) -> Unit)? = null

    @Synchronized fun update(state: BleObservationState) {
        val next = state.reading
        val previous = reading
        if (next == null) {
            // Leaving/closing an old page must not withdraw another observer's evidence.
            if (owner === state.observerId) clear()
        } else if (previous == null || previous.targetAddress != next.targetAddress ||
            next.observedAtElapsedMs > previous.observedAtElapsedMs ||
            (owner === state.observerId && next.observedAtElapsedMs == previous.observedAtElapsedMs)) {
            // Only a newer same-device sample can transfer ownership, never a delayed replay.
            owner = state.observerId
            if (previous != next) { reading = next; onChanged?.invoke() }
        }
        val target = state.targetAddress
        val lidOpen = state.lidOpen
        val lidAt = state.lidObservedAtElapsedMs
        if (target != null && lidOpen != null && lidAt > 0L) {
            onLidObserved?.invoke(target, lidOpen, lidAt)
        }
    }

    /** The service calls this only after determining that there is no fresh AACP report.
     * A current AACP report with unknown individual slots remains authoritative as a whole.
     */
    @Synchronized fun fallback(target: String?, nowElapsedMs: Long,
        hasFreshAacpReport: Boolean): VerifiedBleBattery? =
        if (hasFreshAacpReport) null else reading?.takeIf { it.isFreshFor(target, nowElapsedMs) }

    /** Explicit device selection or revoked access invalidates the cache regardless of owner. */
    @Synchronized fun clear() {
        owner = null
        if (reading != null) { reading = null; onChanged?.invoke() }
    }
}
