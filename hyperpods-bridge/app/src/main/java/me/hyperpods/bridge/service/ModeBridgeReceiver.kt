package me.hyperpods.bridge.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Retired addressless hub relay. Native controls use the admitted card's Binder session.
 * Keep this component and its constants for compatibility; direct calls are inert too.
 */
class ModeBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "noise bridge retired; ignoring legacy command")
    }

    companion object {
        private const val TAG = "HyperPods/ModeBridge"
        const val ACTION = "me.hyperpods.bridge.action.NOISE_FROM_HUB"
        const val EXTRA_NOISE = "noise_raw"
    }
}
