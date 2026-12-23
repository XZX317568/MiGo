package me.hyperpods.bridge.protocol

import android.content.Context
import android.content.Intent
import android.util.Log
import me.hyperpods.bridge.backend.FindRouteLease

/** Targeted state with the current session lease; the receiver authenticates the sender's signature. */
internal object WearRouteState {
    const val ACTION = "me.hyperpods.bridge.action.WEAR_MEDIA_ROUTE"
    const val SELECT = "select"
    const val FIND_ROUTE = "find_route"
    const val HEADSET_CALL = "headset_call"
    const val FIND_ID = "find_id"
    fun publish(context: Context, address: String, enabled: Boolean, worn: Boolean, peer: Boolean,
        select: Boolean = false, inCase: Boolean = false, bothOut: Boolean = false,
        headsetCall: Boolean = false) {
        val support = DeviceSupportChannel.token(address) ?: return
        for (pkg in listOf("com.android.bluetooth", "com.google.android.bluetooth")) {
            if (DeviceSupportChannel.token(support.address) != support) return
            try {
                context.sendBroadcast(support.attachTo(Intent(ACTION).setPackage(pkg)
                    .putExtra("address", support.address).putExtra("enabled", enabled)
                    .putExtra("worn", worn).putExtra("peer", peer).putExtra(SELECT, select)
                    .putExtra(HEADSET_CALL, headsetCall)
                    .putExtra("inCase", inCase).putExtra("bothOut", bothOut)))
            } catch (failure: Exception) {
                Log.w("HyperPods/WearRoute", "wear route state not delivered to $pkg", failure)
            }
        }
    }

    /** Temporarily allow/select A2DP active output for Find tone playback, then release on stop. */
    fun publishFindRoute(context: Context, lease: FindRouteLease): Boolean {
        val support = DeviceSupportChannel.token(lease.address)?.takeIf { it.session == lease.sessionId } ?: return false
        var delivered = false
        for (pkg in listOf("com.android.bluetooth", "com.google.android.bluetooth")) {
            if (DeviceSupportChannel.token(support.address) != support) return delivered
            try {
                context.sendBroadcast(support.attachTo(Intent(ACTION).setPackage(pkg)
                    .putExtra("address", support.address).putExtra(FIND_ROUTE, lease.action.name)
                    .putExtra(FIND_ID, lease.id.toString())))
                delivered = true
            } catch (failure: Exception) {
                Log.w("HyperPods/WearRoute", "find route state not delivered to $pkg", failure)
            }
        }
        return delivered
    }
}
