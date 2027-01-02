package me.hyperpods.bridge.protocol

internal enum class BleObservationReason {
    NONE, TIMEOUT, LEFT_FOREGROUND, CANCELLED, TARGET_CHANGED, NO_TARGET,
    PERMISSION, BLUETOOTH_OFF, LOCATION_OFF, UNSUPPORTED, NOT_PAIRED,
    RATE_LIMITED, SCAN_FAILED, CLOSED
}

internal data class BleObservationState(
    val targetAddress: String? = null,
    val scanning: Boolean = false,
    val reason: BleObservationReason = BleObservationReason.NONE,
    val identityAvailable: Boolean = false,
    val nearbyDetected: Boolean = false,
    val reading: VerifiedBleBattery? = null,
    val retryAfterMs: Long = 0,
    val lidOpen: Boolean? = null,
    val lidObservedAtElapsedMs: Long = 0L,
    /** Opaque process-local observer identity; state copies retain ownership across scan runs. */
    val observerId: Any = Any()
)

internal fun interface BleObservationCancellation { fun cancel() }

/** Adapter callbacks and public methods are serialized on the owner's UI thread. */
internal interface BleObservationScheduler {
    fun nowMs(): Long
    fun after(delayMs: Long, task: () -> Unit): BleObservationCancellation
}

internal interface BleObservationScanner {
    interface Listener {
        fun result(address: String, manufacturerData: ByteArray, capturedAtElapsedMs: Long)
        fun failed(reason: BleObservationReason = BleObservationReason.SCAN_FAILED)
    }
    fun start(listener: Listener): BleObservationCancellation
}

/** One bounded scan for a foreground entry or user refresh; no worker, alarm or retry loop. */
internal class ForegroundBleObservationController(
    private val scanner: BleObservationScanner,
    private val scheduler: BleObservationScheduler,
    private val access: (String) -> BleObservationReason?,
    private val identity: (String) -> BleObservationIdentity?,
    private val changed: (BleObservationState) -> Unit
) {
    private class Run(val target: String, val startedAtMs: Long,
        val identity: BleObservationIdentity?) {
        var scan: BleObservationCancellation? = null
        var timeout: BleObservationCancellation? = null
        var accessCheck: BleObservationCancellation? = null
        var lastReadingAtMs = 0L
        var lastLidAtMs = 0L
        var lastLidEmitAtMs = 0L
        var lastLidOpen: Boolean? = null
    }
    private var run: Run? = null
    private var foreground = false
    private var closed = false
    private var lastStartMs: Long? = null
    private val observerId = Any()
    private var state = BleObservationState(observerId = observerId)

    fun snapshot(): BleObservationState = state.copy(
        reading = state.reading?.takeIf { it.isFreshFor(state.targetAddress, scheduler.nowMs()) },
        retryAfterMs = remainingCooldown()
    )

    fun setTarget(address: String?) {
        if (closed) return
        val normalized = BleObservationIdentity.normalizeAddress(address)
        if (state.targetAddress == normalized) return
        stopResources()
        state = BleObservationState(targetAddress = normalized, observerId = observerId,
            reason = if (normalized == null) BleObservationReason.NO_TARGET else BleObservationReason.TARGET_CHANGED)
        publish()
    }

    fun setForeground(visible: Boolean) {
        if (closed || visible == foreground) return
        foreground = visible
        if (visible) start() else stop(BleObservationReason.LEFT_FOREGROUND)
    }

    fun refresh() { if (foreground && !closed) start() }
    fun cancel() { if (!closed) stop(BleObservationReason.CANCELLED) }

    fun recheckAccess() {
        if (closed) return
        val target = state.targetAddress ?: return
        access(target)?.let { stop(it, clearReading = true); return }
        if (run == null && state.reason in RECOVERABLE_ACCESS_REASONS) {
            // Permission/settings return must expose Refresh again without starting a scan.
            // Keep cancellation, timeout and scanner failures until the user acts.
            state = state.copy(reason = BleObservationReason.NONE)
            publish()
        }
    }

    fun close() {
        if (closed) return
        foreground = false
        closed = true
        stop(BleObservationReason.CLOSED, clearReading = true)
    }

    private fun start() {
        if (run != null) return // Refresh never extends the active scan's deadline.
        val target = state.targetAddress ?: kotlin.run {
            stop(BleObservationReason.NO_TARGET, clearReading = true); return
        }
        access(target)?.let { stop(it, clearReading = true); return }
        if (remainingCooldown() > 0L) { stop(BleObservationReason.RATE_LIMITED); return }
        val now = scheduler.nowMs()
        val active = Run(target, now, runCatching { identity(target) }.getOrNull())
        run = active
        lastStartMs = now
        state = snapshot().copy(scanning = true, reason = BleObservationReason.NONE,
            identityAvailable = active.identity != null, nearbyDetected = false)
        active.timeout = scheduler.after(SCAN_WINDOW_MS) {
            if (run === active) stop(BleObservationReason.TIMEOUT)
        }
        scheduleAccessCheck(active)
        publish()
        // Consumers may leave the page in response to a state change.
        if (run !== active) return
        try {
            val handle = scanner.start(object : BleObservationScanner.Listener {
                override fun result(address: String, manufacturerData: ByteArray, capturedAtElapsedMs: Long) {
                    observe(active, address, manufacturerData, capturedAtElapsedMs)
                }
                override fun failed(reason: BleObservationReason) {
                    if (run === active) stop(reason)
                }
            })
            if (run === active) active.scan = handle else handle.cancel()
        } catch (_: SecurityException) {
            if (run === active) stop(BleObservationReason.PERMISSION, clearReading = true)
        } catch (_: Exception) {
            if (run === active) stop(BleObservationReason.SCAN_FAILED)
        }
    }

    private fun observe(active: Run, address: String, data: ByteArray, capturedAtMs: Long) {
        if (run !== active || !foreground || state.targetAddress != active.target) return
        val now = scheduler.nowMs()
        if (now - active.startedAtMs >= SCAN_WINDOW_MS) { stop(BleObservationReason.TIMEOUT); return }
        if (capturedAtMs < active.startedAtMs || now - capturedAtMs !in 0..BleObservationAdmission.MAX_CALLBACK_AGE_MS) return
        val proximity = VerifiedLidState.proximity(data) ?: return
        val verified = active.identity?.verifies(active.target, address) == true
        val lidEdge = verified && capturedAtMs > active.lastLidAtMs && proximity.lidOpen != active.lastLidOpen
        val lidRepeatClosed = verified && !proximity.lidOpen && capturedAtMs > active.lastLidAtMs &&
            capturedAtMs - active.lastLidEmitAtMs >= 1_000L
        val lidChanged = lidEdge || lidRepeatClosed
        val reading = BleObservationAdmission.accept(active.target, active.identity, address, data,
            capturedAtMs, active.startedAtMs, now, active.lastReadingAtMs)
        val wouldPublishNearby = reading == null && !state.nearbyDetected && !verified
        if (reading == null && !wouldPublishNearby && !lidChanged) return
        // Only run cross-process Bluetooth/bond access checks for packets that would actually publish.
        access(active.target)?.let { stop(it, clearReading = true); return }
        if (verified && capturedAtMs > active.lastLidAtMs) {
            active.lastLidAtMs = capturedAtMs
            active.lastLidOpen = proximity.lidOpen
        }
        if (reading != null || lidChanged) {
            if (reading != null) active.lastReadingAtMs = reading.observedAtElapsedMs
            if (lidChanged) active.lastLidEmitAtMs = capturedAtMs
            state = state.copy(
                reading = reading ?: state.reading,
                lidOpen = if (verified) proximity.lidOpen else state.lidOpen,
                lidObservedAtElapsedMs = if (verified) capturedAtMs else state.lidObservedAtElapsedMs
            )
            publish()
        } else {
            state = state.copy(nearbyDetected = true)
            publish()
        }
    }

    private fun scheduleAccessCheck(active: Run) {
        active.accessCheck = scheduler.after(ACCESS_CHECK_MS) {
            if (run !== active) return@after
            recheckAccess()
            if (run === active) scheduleAccessCheck(active)
        }
    }

    private fun stop(reason: BleObservationReason, clearReading: Boolean = false) {
        stopResources()
        state = snapshot().copy(scanning = false, reason = reason,
            reading = if (clearReading) null else snapshot().reading,
            lidOpen = if (clearReading) null else state.lidOpen,
            lidObservedAtElapsedMs = if (clearReading) 0L else state.lidObservedAtElapsedMs)
        publish()
    }

    private fun stopResources() {
        val active = run ?: return
        run = null // Re-entrant and late adapter callbacks are inert before closing the adapter.
        active.timeout?.cancel()
        active.accessCheck?.cancel()
        runCatching { active.scan?.cancel() }
        active.identity?.destroy()
    }

    private fun remainingCooldown(): Long = lastStartMs?.let {
        (MIN_START_INTERVAL_MS - (scheduler.nowMs() - it)).coerceAtLeast(0)
    } ?: 0

    private fun publish() { changed(snapshot()) }

    companion object {
        const val SCAN_WINDOW_MS = 12_000L
        const val MIN_START_INTERVAL_MS = 10_000L
        private const val ACCESS_CHECK_MS = 1_000L
        private val RECOVERABLE_ACCESS_REASONS = setOf(BleObservationReason.PERMISSION,
            BleObservationReason.BLUETOOTH_OFF, BleObservationReason.LOCATION_OFF,
            BleObservationReason.NOT_PAIRED)
    }
}
