package me.hyperpods.bridge.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.MutableLiveData
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.AirPodsModels

/** Retain the explicit request across configuration changes, not a View, Binder or Activity. */
internal class ConnectionRecoveryModel : ViewModel() {
    val recovery = ConnectionRecovery()
    @Volatile var requestGeneration = 0L
    var requestAddress: String? = null
    var requestError: String? = null
    var baselineSessionId: Long? = null
        private set
    var dispatchAccepted = false
        private set
    private var selectionConfirmed = false
    val dispatchResult = MutableLiveData<DispatchResult>()
    var handledDispatchGeneration = -1L

    data class DispatchResult(val generation: Long, val result: Result<Int>)

    fun begin(address: String?, nowMs: Long): Boolean {
        if (!recovery.request(nowMs, if (address == null) ConnectionRecovery.TIMEOUT_MS else SELECTION_TIMEOUT_MS)) return false
        requestGeneration++
        requestAddress = address
        requestError = null
        baselineSessionId = null
        dispatchAccepted = false
        selectionConfirmed = false
        return true
    }

    /** Called on the main thread. Results survive Activity recreation, but not a newer request. */
    fun completeDispatch(generation: Long, baseline: Long?, result: Result<Int>) {
        if (generation != requestGeneration || !recovery.pending) return
        baselineSessionId = baseline
        dispatchAccepted = result.getOrNull() == 0
        dispatchResult.value = DispatchResult(generation, result)
    }

    fun canDispatch(generation: Long, nowMs: Long): Boolean = generation == requestGeneration &&
        (recovery.remainingMs(nowMs) ?: 0L) > 0L

    // A refused dispatch never replaced the active device. Its error belongs to the picker only.
    fun selectionOwnsRecovery(pickerVisible: Boolean): Boolean = requestAddress != null &&
        (pickerVisible || dispatchAccepted || dispatchResult.value?.generation != requestGeneration)

    fun currentSelectionSnapshot(snapshot: ControlUiSnapshot?): ControlUiSnapshot? {
        val address = requestAddress ?: return null
        val baseline = baselineSessionId ?: return null
        return snapshot?.takeIf { dispatchAccepted && it.sessionId != baseline &&
            it.deviceAddress.equals(address, ignoreCase = true) }
    }

    fun selectionReady(snapshot: ControlUiSnapshot?): Boolean = currentSelectionSnapshot(snapshot)?.let {
        it.connected && AirPodsModels.isKnown(it.textValues[ControlUiSnapshot.MODEL_NUMBER].orEmpty())
    } == true

    /** A completed request owns its live connection, not a later disconnect or target. */
    fun observeSelection(snapshot: ControlUiSnapshot?): Boolean {
        val ready = selectionReady(snapshot)
        if (ready) {
            selectionConfirmed = true
            requestError = null
        } else if (selectionConfirmed && snapshot != null && (!snapshot.connected ||
            (snapshot.deviceAddress.isNotBlank() &&
                !snapshot.deviceAddress.equals(requestAddress, ignoreCase = true)))) {
            requestAddress = null
            requestError = null
            baselineSessionId = null
            dispatchAccepted = false
            selectionConfirmed = false
            recovery.clear()
        }
        return ready
    }

    /** Retire only this local request; an already running audio session keeps its owner. */
    fun cancel() {
        requestGeneration++
        recovery.clear()
        requestAddress = null
        requestError = null
        baselineSessionId = null
        dispatchAccepted = false
        selectionConfirmed = false
    }

    override fun onCleared() = cancel()

    companion object {
        // Cover the service's 12s socket and subsequent 20s live identity deadlines.
        const val SELECTION_TIMEOUT_MS = 32_000L
    }
}
