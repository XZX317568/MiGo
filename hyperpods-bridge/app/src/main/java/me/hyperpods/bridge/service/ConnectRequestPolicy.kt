package me.hyperpods.bridge.service

import me.hyperpods.bridge.AirPodsResult

/**
 * 「重连」请求能不能发出去（connection-review M2/K181）：三种可静态判定的失败要先有出口，
 * 别再让 `requestConnect()` 恒返回 0、然后靠 15 秒窗口到期才退回「未连接」。
 */
internal object ConnectRequestPolicy {
    fun normalizeAddress(address: String?): String? =
        me.hyperpods.bridge.protocol.utils.FastBleCrypto.normalizeTrimmedMac(address, rejectZero = true)

    fun checkSelected(
        bluetoothGranted: Boolean,
        adapterEnabled: Boolean,
        address: String?,
        bondedAddresses: Set<String>?
    ): Int = when {
        !bluetoothGranted -> AirPodsResult.ERR_PERMISSION
        normalizeAddress(address) == null -> AirPodsResult.ERR_INVALID_ARG
        !adapterEnabled || bondedAddresses == null -> AirPodsResult.ERR_NOT_READY
        bondedAddresses.none { it.equals(normalizeAddress(address), ignoreCase = true) } -> AirPodsResult.ERR_NOT_CONNECTED
        else -> AirPodsResult.OK
    }

    fun check(bluetoothGranted: Boolean, adapterEnabled: Boolean, bondedCount: Int): Int = when {
        !bluetoothGranted -> AirPodsResult.ERR_PERMISSION
        !adapterEnabled -> AirPodsResult.ERR_NOT_READY
        bondedCount <= 0 -> AirPodsResult.ERR_NOT_CONNECTED
        else -> AirPodsResult.OK
    }
}
