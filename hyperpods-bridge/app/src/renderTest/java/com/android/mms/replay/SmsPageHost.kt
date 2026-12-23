package com.android.mms.replay

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Method

/** Synthetic native bodies and input facts. Production hooks own all admission and send decisions. */
object SmsPageHost {
    val intType = Int::class.javaPrimitiveType!!
    val longType = Long::class.javaPrimitiveType!!
    var notificationId = 42
    var messageId = 91L
    var notificationContext: Context? = null
    var contentIntent: Intent? = null
    var actionIntents = mutableListOf<Intent>()
    var notification: Notification? = null
    var contentOverload = 5
    var publication: ((NotificationManager, Int, Notification) -> Unit)? = null
    var beforePublish: ((Notification) -> Unit)? = null
    var publishSlot: Int? = null
    var publishThread: td.b? = null
    var authRequest = true
    var authOverload = 2
    var authRequestCode = 100
    var authIntent: (Intent) -> Unit = {}
    var thread = x3.h(41, x3.a("5550101"))
    var threadAtView = false
    var initializeAtActivityCreated = true
    var initialSlot = 0
    var nativeSlot = 1
    var yReturnsEarly = false
    var foreignLayout = false
    var lastNavigation: Intent? = null
    var navigatorPage: com.android.mms.ui.u2? = null

    fun reset() {
        notificationId = 42; messageId = 91; notificationContext = null
        contentIntent = null; actionIntents.clear(); notification = null
        contentOverload = 5; publication = null; beforePublish = null; publishSlot = null; publishThread = null
        authRequest = true; authOverload = 2; authRequestCode = 100; authIntent = {}
        thread = x3.h(41, x3.a("5550101")); threadAtView = false; initializeAtActivityCreated = true; initialSlot = 0
        nativeSlot = 1; yReturnsEarly = false; foreignLayout = false
        lastNavigation = null; navigatorPage = null; g5.o0.slotOverrides.clear()
    }
    fun method(type: Class<*>, name: String, vararg types: Class<*>) =
        type.getDeclaredMethod(name, *types).also { it.isAccessible = true }
    fun call(method: Method, receiver: Any?, vararg args: Any?): Any? =
        XposedBridge.invokeHooked(method, receiver, *args)
    fun wrap(method: Method, receiver: Any, args: Array<Any?> = emptyArray(), body: (Array<out Any?>) -> Any?): Any? =
        XposedBridge.invokeHookedWithOriginal(method, receiver, args) { _, actual -> body(actual) }
    fun launch(activity: Activity, intent: Intent, twoArgs: Boolean = false) {
        val method = if (twoArgs) activity.javaClass.getMethod("startActivity", Intent::class.java, Bundle::class.java)
            else activity.javaClass.getMethod("startActivity", Intent::class.java)
        if (twoArgs) call(method, activity, intent, null) else call(method, activity, intent)
    }
    @JvmStatic fun build(context: Context, source: td.a, slot: Int) {
        notificationContext = context
        val intent = call(method(td.a::class.java, "a", Context::class.java, td.b::class.java), source, context, source) as Intent
        contentIntent = intent
        val pi = if (contentOverload == 5) call(method(PendingIntent::class.java, "getActivity", Context::class.java,
            intType, Intent::class.java, intType, Bundle::class.java), null, context, notificationId, intent, 0x0c000000, null)
        else call(method(PendingIntent::class.java, "getActivity", Context::class.java, intType, Intent::class.java, intType),
            null, context, notificationId, intent, 0x0c000000)
        repeat(3) { index ->
            val action = Intent(intent).removeExtraForReplay("me.hyperpods.head.sms_source")
            actionIntents += action
            call(method(PendingIntent::class.java, "getActivity", Context::class.java, intType, Intent::class.java, intType),
                null, context, notificationId + 100 + index, action, 0x0c000000)
        }
        val note = Notification.Builder(context, "sms-replay").setContentTitle("synthetic private")
            .setContentIntent(pi as PendingIntent).build()
        notification = note
        beforePublish?.invoke(note)
        call(method(com.android.mms.transaction.n::class.java, "y", intType, Notification::class.java,
            intType, td.b::class.java, longType), null, notificationId, note, publishSlot ?: slot, publishThread ?: source, messageId)
    }
    @JvmStatic fun publish(id: Int, note: Notification) {
        val ctx = notificationContext ?: return // Ordinary legacy replay does not publish.
        val manager = ctx.getSystemService(NotificationManager::class.java)
        publication?.let { it(manager, id, note); return }
        call(method(NotificationManager::class.java, "notify", String::class.java, intType, Notification::class.java),
            manager, null, id, note)
    }
    private fun Intent.removeExtraForReplay(key: String): Intent = apply { removeExtra(key) }
}
