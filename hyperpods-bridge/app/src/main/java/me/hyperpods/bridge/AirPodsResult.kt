package me.hyperpods.bridge

/**
 * AIDL integer result codes for [IAirPodsControl] setters.
 */
object AirPodsResult {
    const val OK = 0
    const val ERR_NOT_CONNECTED = -1
    const val ERR_NOT_READY = -2
    const val ERR_INVALID_ARG = -3
    const val ERR_PROTOCOL = -4
    const val ERR_UNSUPPORTED = -5
    const val ERR_BACKEND_MISSING = -6
    /** Case-related API called while charging case is not reporting / not linked. */
    const val ERR_CASE_NOT_CONNECTED = -7
    /** Missing runtime Bluetooth permission (requestConnect 的静态可判失败之一，K181). */
    const val ERR_PERMISSION = -8
    /** 刚切过、冷却中（800ms）：不是成功，也不是硬失败（复核 L2）。 */
    const val ERR_BUSY = -9
    /** This phone has not enabled enhanced features; unrelated to Bluetooth or model support. */
    const val ERR_ENHANCEMENT_NOT_ENABLED = -10
    /** A newer explicit device selection replaced this request before it reached the backend. */
    const val ERR_SUPERSEDED = -11
}

/**
 * Listening / noise control modes (must stay stable for IPC clients).
 */
object NoiseMode {
    const val OFF = 0
    const val NOISE_CANCELLATION = 1
    const val TRANSPARENCY = 2
    const val ADAPTIVE = 3
}
