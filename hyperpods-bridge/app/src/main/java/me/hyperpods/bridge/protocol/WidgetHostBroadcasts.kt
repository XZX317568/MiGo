package me.hyperpods.bridge.protocol

import android.content.Context
import android.content.Intent
import android.util.Log

/** Copy one snapshot to every host; a failed destination must not prevent the other send. */
object WidgetHostBroadcasts {
    fun send(context: Context, snapshot: Intent) {
        for (host in WidgetHosts.ALL) {
            try {
                context.sendBroadcast(Intent(snapshot).setPackage(host.packageName))
            } catch (t: Throwable) {
                Log.w("HyperPods/WidgetFeed", "${host.packageName}: ${t.javaClass.simpleName}")
            }
        }
    }
}
