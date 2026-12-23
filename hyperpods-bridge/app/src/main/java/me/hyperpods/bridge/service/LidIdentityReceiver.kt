package me.hyperpods.bridge.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import me.hyperpods.bridge.protocol.LidIdentity

/** The manifest requires the sender's BLUETOOTH_PRIVILEGED permission. No connection is started. */
class LidIdentityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != LidIdentity.ACTION_REQUEST) return
        me.hyperpods.bridge.protocol.DeviceSupportChannel.replay(context)
        LidIdentity.republish(context)
    }
}
