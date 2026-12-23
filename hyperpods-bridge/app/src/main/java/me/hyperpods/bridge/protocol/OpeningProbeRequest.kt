package me.hyperpods.bridge.protocol

import android.content.Intent
import me.hyperpods.bridge.ModuleContract

internal object OpeningProbeRequest {
    const val ACTION = "me.hyperpods.bridge.action.OPENING_PROBE"

    fun intent(address: String, openingAt: Long, cancel: Boolean): Intent =
        Intent(ACTION).setPackage(ModuleContract.APPLICATION_ID)
            .putExtra(FastConnectBattery.EXTRA_ADDRESS, address)
            .putExtra(FastConnectBattery.EXTRA_OPENING_AT, openingAt)
            .putExtra(FastConnectBattery.EXTRA_CANCEL, cancel)
}
