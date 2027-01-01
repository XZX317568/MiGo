/* Head sensor decoding derived from LibrePods (GPL-3.0-or-later).
 * Copyright (C) 2025 LibrePods contributors
 * https://github.com/librepods-org/librepods
 */
package me.hyperpods.bridge.protocol

import kotlin.math.abs

/** Captured under the physical AACP session's monitor. Audio flags are live evidence. */
data class HeadTrackingState(
    val address: String = "",
    val sessionId: Long = 0,
    val ready: Boolean = false,
    val worn: Boolean = false,
    val localAudio: Boolean = false,
    val peerBusy: Boolean = false,
    val support: Boolean = false,
    /** Changes on removal of either worn bud, including a transition from two buds to one. */
    val wearGeneration: Long = 0,
)

data class HeadTrackingSample(
    val address: String,
    val sessionId: Long,
    val timestampMs: Long,
    val horizontal: Int,
    val vertical: Int,
    val wearGeneration: Long = 0,
    internal val lastCalibrationAtMs: Long? = null,
)

enum class HeadGesture { NOD, SHAKE }

/** The supported 0x17 sensor envelopes carry signed LE16 acceleration at 51/53.
 * These are not the three orientation fields at 43/45/47. Calibration values are never emitted as samples.
 */
internal object HeadTrackingPacketParser {
    private val prefix = byteArrayOf(4, 0, 4, 0, 0x17, 0, 0, 0, 0x10, 0)

    fun parse(
        packet: ByteArray,
        state: HeadTrackingState,
        nowMs: Long,
        onCalibration: () -> Unit = {},
    ): HeadTrackingSample? {
        if (packet.size < 12 || !prefix.indices.all { packet[it] == prefix[it] }) return null
        val length = (packet[10].toInt() and 255) or ((packet[11].toInt() and 255) shl 8)
        if (length !in 0x44..0x45 || packet.size != length + 12) return null
        fun signedLe(offset: Int) = ((packet[offset].toInt() and 255) or
            ((packet[offset + 1].toInt() and 255) shl 8)).toShort().toInt()
        val horizontal = signedLe(51)
        val vertical = signedLe(53)
        if (abs(horizontal) > 6000 || abs(vertical) > 6000) {
            onCalibration()
            return null
        }
        return HeadTrackingSample(state.address, state.sessionId, nowMs, horizontal, vertical,
            state.wearGeneration)
    }
}

/** All calls use the ProtocolSession monitor. It never owns a socket or claims audio. */
internal class HeadTrackingController(
    private val sendStart: () -> Boolean,
    private val sendStop: () -> Boolean,
) {
    private var observed: HeadTrackingState? = null
    private var wornMask = 0
    private var wearGeneration = 0L
    private var active: HeadTrackingState? = null
    private var lastCalibrationAtMs: Long? = null
    private var pendingStopRetry = false
    private var lastStopAttemptAtMs: Long = Long.MIN_VALUE
    val isActive: Boolean get() = active != null
    var listener: ((HeadTrackingSample) -> Unit)? = null
        set(value) {
            if (value == null) invalidate()
            field = value
        }

    fun observe(state: HeadTrackingState, mask: Int): HeadTrackingState {
        val previous = observed
        if (previous != null && (!sameSession(previous, state) || (wornMask and mask) != wornMask))
            wearGeneration++
        wornMask = mask
        val current = state.copy(wearGeneration = wearGeneration)
        observed = current
        active?.let { if (!eligible(current) || !sameTracking(it, current)) invalidate() }
        return current
    }

    fun start(state: HeadTrackingState): Boolean {
        if (!eligible(state)) return false
        if (active?.let { sameTracking(it, state) } == true) return true
        invalidate()
        if (!sendStart()) return false
        active = state
        pendingStopRetry = false
        return true
    }

    fun stop(address: String, sessionId: Long) {
        val current = active ?: return
        if (current.sessionId == sessionId && current.address.equals(address, true)) invalidate()
    }

    fun invalidate() {
        if (active == null) return
        // Revoke before the wire operation, including when the stream-stop write fails.
        active = null
        lastCalibrationAtMs = null
        pendingStopRetry = !sendStop()
        lastStopAttemptAtMs = Long.MIN_VALUE
    }

    fun receive(packet: ByteArray, state: HeadTrackingState, nowMs: Long) {
        val current = active
        if (current == null) {
            // Self-heal an orphaned headset IMU stream only after an earlier stop write failed.
            if (pendingStopRetry && state.ready) {
                if (lastStopAttemptAtMs == Long.MIN_VALUE) {
                    lastStopAttemptAtMs = nowMs
                } else if (nowMs - lastStopAttemptAtMs >= 2_000L) {
                    lastStopAttemptAtMs = nowMs
                    pendingStopRetry = !sendStop()
                }
            }
            return
        }
        if (!eligible(state) || !sameTracking(current, state)) { invalidate(); return }
        val sample = HeadTrackingPacketParser.parse(packet, state, nowMs) {
            lastCalibrationAtMs = maxOf(lastCalibrationAtMs ?: nowMs, nowMs)
        } ?: return
        // Keep the timestamp until the stream ends: the listener can discard this sample.
        listener?.invoke(sample.copy(lastCalibrationAtMs = lastCalibrationAtMs))
    }

    private fun eligible(state: HeadTrackingState) = state.address.isNotBlank() &&
        state.ready && state.worn && state.support && !state.peerBusy

    private fun sameSession(a: HeadTrackingState, b: HeadTrackingState) =
        a.sessionId == b.sessionId && a.address.equals(b.address, true)

    private fun sameTracking(a: HeadTrackingState, b: HeadTrackingState) =
        sameSession(a, b) && a.wearGeneration == b.wearGeneration
}
