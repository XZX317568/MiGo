package me.hyperpods.bridge.head.comms

import android.Manifest
import android.app.Notification
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import android.provider.Telephony
import android.telephony.SubscriptionManager
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.ConcurrentHashMap

/** com.android.mms 18.0.0.40. Identity comes from n.y's real thread object, never display text. */
internal class NativeSmsAdapter(private val runtime: NativeCommsRuntime) {
    private val loader = runtime.loader
    @Volatile private var ready = false
    private val context = runtime.context
    private val operations = ConcurrentHashMap<String, Operation>()
    private val scope = ThreadLocal<Operation>()
    private val marker = "me.hyperpods.head.sms_operation"
    private val service = "com.android.mms.ui.NoConfirmationSendService"
    private class Operation(val target: SendTarget, val result: (Int) -> Unit) {
        @Volatile var uri: Uri? = null
        @Volatile var sendAddress: String? = null
        @Volatile var entered = false
        @Volatile var finished = false
    }

    fun install() {
        XposedHelpers.findAndHookMethod("com.android.mms.transaction.n", loader, "y", Int::class.javaPrimitiveType,
            Notification::class.java, Int::class.javaPrimitiveType, "td.b", Long::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!ready || !runtime.messagesEnabled || Telephony.Sms.getDefaultSmsPackage(context) != context.packageName) return
                    runCatching {
                        val thread = param.args[3] ?: return
                        if (XposedHelpers.getBooleanField(thread, "e")) return // Preserve the app's private-conversation authentication.
                        val contact = XposedHelpers.getObjectField(thread, "b") ?: return
                        val address = XposedHelpers.getObjectField(contact, "c") as? String ?: return
                        val threadId = XposedHelpers.getLongField(thread, "a")
                        val slot = param.args[2] as Int
                        val messageId = param.args[4] as Long
                        val subscription = subscriptionId(slot) ?: return
                        if (threadId <= 0 || messageId <= 0 || address.isBlank() || address.any { it in ";?" }) return
                        runtime.capture(param.args[1] as Notification, SmsTarget(thread, contact, threadId,
                            messageId, address, slot, subscription))
                    }
                }
            })
        XposedHelpers.findAndHookMethod(service, loader, "onHandleIntent", Intent::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val intent = param.args[0] as? Intent ?: return
                val id = intent.getStringExtra(marker) ?: return
                if (!id.startsWith(runtime.instance + ":")) return
                val operation = operations[id]
                if (operation == null) {
                    param.result = null // Only this feature's cancelled, unsubmitted operation is suppressed.
                    return
                }
                if (operation.entered || operation.finished) { param.result = null; return }
                // Never hold the operation monitor while a worker waits for the UI thread.
                // Page identity and the final gate decision run together on that UI thread.
                val entered = if (operation.target.pageReply != null) SmsPageCommit.decide(runtime.main,
                    { operation.target.valid() && runtime.directReplyAllowed() },
                    { commit(operation) })
                else synchronized(operation) {
                    operation.target.valid() && runtime.directReplyAllowed() && commit(operation)
                }
                if (!entered) {
                    if (!operation.entered) finish(id, operation, HeadCommsProtocol.FAILED)
                    param.result = null
                    return
                }
                scope.set(operation)
                param.setObjectExtra(marker, id)
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                val id = param.getObjectExtra(marker) as? String ?: return
                val operation = scope.get()
                scope.remove()
                if (operation == null) return
                if (param.hasThrowable()) finish(id, operation, HeadCommsProtocol.UNKNOWN)
                else if (operation.uri == null) finish(id, operation, HeadCommsProtocol.SUBMITTED)
                else runtime.main.postDelayed({ finish(id, operation, HeadCommsProtocol.SUBMITTED) }, 5_000L)
            }
        })
        // The service may normalize the verified raw address. Bind its actual single-recipient sender.
        XposedHelpers.findAndHookMethod(service, loader, "b", String::class.java, Int::class.javaPrimitiveType,
            String::class.java, Boolean::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    scope.get()?.let { operation ->
                        if (param.args[1] == operation.target.slot) operation.sendAddress = param.args[0] as? String
                    }
                }
            })
        // Capture only the insertion occurring inside our actual service invocation, never scan the inbox/outbox.
        listOf("b", "c").forEach { method ->
            XposedHelpers.findAndHookMethod("g5.o0", loader, method, android.content.Context::class.java, Uri::class.java,
                String::class.java, String::class.java, java.lang.Long::class.java, Boolean::class.javaPrimitiveType,
                Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        scope.get()?.let { operation ->
                            if (!param.hasThrowable() && param.args[2] == operation.sendAddress) operation.uri = param.result as? Uri
                        }
                    }
                })
        }
        XposedHelpers.findAndHookMethod("com.android.mms.transaction.SmsReceiverService", loader, "h",
            android.content.Context::class.java, Uri::class.java, Int::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.result != true || param.hasThrowable()) return
                    val uri = param.args[1] as? Uri ?: return
                    operations.entries.filter { it.value.uri == uri }.forEach { (id, operation) ->
                        finish(id, operation, HeadCommsProtocol.CONFIRMED)
                    }
                }
            })
        ready = true
    }

    // Lint checks HyperPods' manifest, but this code executes with the SMS host's Context/UID.
    // The host permission is checked below; runCatching also handles revocation before the API call.
    @android.annotation.SuppressLint("MissingPermission")
    internal fun subscriptionId(slot: Int): Int? = runCatching {
        // Runs in the SMS host. Recheck its revocable permission at capture and before sending.
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return null
        if (slot < 0 || XposedHelpers.callStaticMethod(XposedHelpers.findClass("g5.o0", loader), "R", slot) != true) return null
        context.getSystemService(SubscriptionManager::class.java)?.getActiveSubscriptionInfoForSimSlotIndex(slot)?.subscriptionId
    }.getOrNull()

    private fun commit(operation: Operation): Boolean = synchronized(operation) {
        if (operation.entered || operation.finished || !runtime.tryCommit(operation.target)) false
        else { operation.entered = true; true }
    }

    private fun finish(id: String, operation: Operation, outcome: Int) {
        synchronized(operation) {
            if (operation.finished) return
            operation.finished = true
            operations.remove(id, operation)
        }
        operation.result(outcome)
    }

    private abstract inner class SendTarget(val address: String, val slot: Int,
        val subscription: Int, page: NativeCommsRuntime.PageReply? = null) :
        NativeCommsRuntime.Target(HeadCommsProtocol.MESSAGE, requiresUnlock = page != null, pageReply = page) {
        fun subscriptionCurrent() = ready && runtime.messagesEnabled &&
            Telephony.Sms.getDefaultSmsPackage(context) == context.packageName && subscriptionId(slot) == subscription
        final override fun perform(action: Int, text: String?, result: (Int) -> Unit) {
            if (action != HeadCommsProtocol.REPLY || text.isNullOrBlank() || !valid() ||
                !runtime.owns(this) || !runtime.directReplyAllowed()) {
                result(HeadCommsProtocol.FAILED); return
            }
            val operationId = runtime.instance + ":" + id
            val operation = Operation(this, result)
            operations[operationId] = operation
            val slotKey = XposedHelpers.getStaticObjectField(XposedHelpers.findClass("g5.o0", loader), "a") as String
            val intent = Intent("com.android.mms.intent.action.SENDTO_NO_CONFIRMATION", Uri.fromParts("smsto", address, null))
                .setComponent(ComponentName(context.packageName, service))
                .putExtra(Intent.EXTRA_TEXT, text).putExtra(slotKey, slot).putExtra(marker, operationId)
            try {
                if (context.startService(intent) == null) finish(operationId, operation, HeadCommsProtocol.FAILED)
                else runtime.main.postDelayed({ finish(operationId, operation, HeadCommsProtocol.UNKNOWN) }, 6_500L)
            } catch (_: SecurityException) { finish(operationId, operation, HeadCommsProtocol.FAILED) }
              catch (_: RuntimeException) { finish(operationId, operation, HeadCommsProtocol.UNKNOWN) }
        }
        override fun cancelled() {
            operations.entries.filter { it.value.target === this }.forEach { (id, operation) ->
                synchronized(operation) {
                    if (!operation.entered) finish(id, operation, HeadCommsProtocol.FAILED)
                }
            }
        }
    }

    private inner class SmsTarget(private val thread: Any, private val contact: Any, private val threadId: Long,
        private val messageId: Long, address: String, slot: Int, subscription: Int) : SendTarget(address, slot, subscription) {
        override fun valid(): Boolean = runCatching {
            subscriptionCurrent() && messageId > 0 &&
                !XposedHelpers.getBooleanField(thread, "e") && XposedHelpers.getLongField(thread, "a") == threadId &&
                XposedHelpers.getObjectField(thread, "b") === contact && XposedHelpers.getObjectField(contact, "c") == address
        }.getOrDefault(false)
    }

    fun pageTarget(address: String, slot: Int, subscription: Int, recipientLabel: String,
        currentPage: () -> Boolean, cancelledPage: () -> Unit): NativeCommsRuntime.Target =
        object : SendTarget(address, slot, subscription, NativeCommsRuntime.PageReply(recipientLabel, slot)) {
            override fun valid(): Boolean = Looper.myLooper() == Looper.getMainLooper() && runCatching {
                subscription >= 0 && currentPage() && subscriptionCurrent()
            }.getOrDefault(false)
            override fun cancelled() {
                super.cancelled()
                cancelledPage()
            }
        }
}
