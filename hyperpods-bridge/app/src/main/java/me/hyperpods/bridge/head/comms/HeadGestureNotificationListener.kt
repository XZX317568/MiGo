package me.hyperpods.bridge.head.comms

import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import me.hyperpods.bridge.head.HeadSettings
import me.hyperpods.bridge.head.HeadReplyAuthorization
import java.util.UUID

/** Uses only the action attached to this exact notification revision. Never cancels the notification. */
class HeadGestureNotificationListener : NotificationListenerService() {
    private val current = linkedMapOf<String, NotificationTarget>()
    private val labelCache = LinkedHashMap<String, String>(16, 0.75f, true)
    @Volatile private var cachedApps: Set<String>? = null
    private var prefsRegistered = false
    private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "apps") cachedApps = null
    }

    private fun selectedApps(): Set<String> {
        if (!prefsRegistered) {
            runCatching {
                getSharedPreferences("head_gestures", Context.MODE_PRIVATE)
                    .registerOnSharedPreferenceChangeListener(prefsListener)
                prefsRegistered = true
            }
        }
        return cachedApps ?: HeadSettings(this).apps.also { cachedApps = it }
    }

    private fun labelFor(pkg: String): String {
        labelCache[pkg]?.let { return it }
        val resolved = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        if (labelCache.size >= 64) {
            val oldest = labelCache.keys.firstOrNull()
            if (oldest != null) labelCache.remove(oldest)
        }
        labelCache[pkg] = resolved
        return resolved
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = this
        cachedApps = null
        HeadCommunicationHub.notificationListenerConnected = true
        // Do not announce a historical inbox when permission is granted or the listener reconnects.
    }

    override fun onListenerDisconnected() {
        clear()
        cachedApps = null
        if (connected === this) connected = null
        HeadCommunicationHub.notificationListenerConnected = false
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        clear()
        cachedApps = null
        if (prefsRegistered) {
            runCatching {
                getSharedPreferences("head_gestures", Context.MODE_PRIVATE)
                    .unregisterOnSharedPreferenceChangeListener(prefsListener)
            }
            prefsRegistered = false
        }
        if (connected === this) connected = null
        HeadCommunicationHub.notificationListenerConnected = false
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = HeadCommunicationHub.onMain {
        current.remove(sbn.key)?.close()
        if (!HeadCommunicationHub.notificationMonitoringEnabled || sbn.packageName == packageName ||
            sbn.packageName !in selectedApps()) return@onMain
        val notification = sbn.notification
        if (sbn.isOngoing ||
            (notification.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT)) != 0) {
            return@onMain
        }
        val target = runCatching { NotificationTarget(sbn) }.getOrNull() ?: return@onMain
        current[sbn.key] = target
        HeadCommunicationHub.offer(target)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) = HeadCommunicationHub.onMain {
        // An old queued removal cannot revoke a replacement that has a different post time.
        current[sbn.key]?.takeIf { it.postTime == sbn.postTime }?.let {
            current.remove(sbn.key)
            it.close()
        }
    }

    private fun clear() = HeadCommunicationHub.onMain {
        val old = current.values.toList()
        current.clear()
        old.forEach { it.close() }
    }

    private fun retainSelected() = HeadCommunicationHub.onMain {
        cachedApps = null
        val selected = selectedApps()
        current.entries.filter { it.value.packageName !in selected }.toList().forEach { (key, target) ->
            current.remove(key)
            target.close()
        }
    }

    private inner class NotificationTarget(sbn: StatusBarNotification) : HeadInteractionTarget {
        private val key = sbn.key
        val postTime = sbn.postTime
        private val gate = HeadActionGate()
        private var closed = false
        override val id = "notification:${UUID.randomUUID()}"
        override val packageName = sbn.packageName
        private val sourceUid = sbn.uid
        override val sourceLabel = labelFor(packageName)
        override val title: String
        override val body: String
        private val replyEndpoint: ReplyEndpoint?
        val dedicatedToken: String?
        private val dedicatedCapability: HeadInteractionTarget?
        // QQ's verified receiver has no account binding. An upgrade must not silently remove this guard.
        private val requiresDedicatedGuard = packageName == "com.tencent.mobileqq"
        private val dedicatedReply: HeadInteractionTarget?
        override val kind: HeadTargetKind

        init {
            // Keep Notification strictly local to construction so large icons/RemoteViews/extras can be GC'd.
            val notification = sbn.notification
            title = readTitle(notification)
            body = readBody(notification)
            replyEndpoint = findReplyEndpoint(notification, packageName)
            dedicatedToken = notification.extras.getString(HeadCommsProtocol.TOKEN)
            dedicatedCapability = HeadDedicatedComms.message(packageName, dedicatedToken)
            dedicatedReply = if (replyEndpoint == null && !notification.extras.getBoolean(HeadCommsProtocol.REPLY_GUARD_ONLY))
                dedicatedCapability else null
            kind = if (replyEndpoint != null || dedicatedReply != null || notification.category == Notification.CATEGORY_MESSAGE) {
                HeadTargetKind.MESSAGE
            } else HeadTargetKind.NOTICE
        }
        override val canReply: Boolean get() = (replyEndpoint != null || dedicatedReply != null) &&
            (!requiresDedicatedGuard || dedicatedCapability != null) &&
            (dedicatedReply == null || HeadSystemAppLock.read(packageName, sourceUid).canPrepareReply) &&
            (dedicatedCapability?.isValid() != false) && title.isNotBlank() && body.isNotBlank()
        override val requiresUnlock: Boolean
            get() = replyEndpoint?.requiresUnlock == true || dedicatedReply?.requiresUnlock == true

        override fun isValid(): Boolean = HeadCommunicationHub.notificationMonitoringEnabled &&
            connected === this@HeadGestureNotificationListener && packageName in selectedApps() &&
            current[key] === this && gate.available()

        private fun exactRevision(): Notification? = runCatching {
            getActiveNotifications(arrayOf(key))?.singleOrNull()
                ?.takeIf { it.postTime == postTime && it.packageName == packageName && it.uid == sourceUid }
                ?.notification?.takeIf { readTitle(it) == title && readBody(it) == body }
        }.getOrNull()

        private fun exactReplyRevision(): Notification? = exactRevision()?.takeIf {
                val latest = findReplyEndpoint(it, packageName)
                val sameReply = if (replyEndpoint == null) latest == null &&
                    !it.extras.getBoolean(HeadCommsProtocol.REPLY_GUARD_ONLY) else latest != null &&
                    latest.intent == replyEndpoint.intent && latest.input.resultKey == replyEndpoint.input.resultKey &&
                    latest.requiresUnlock == replyEndpoint.requiresUnlock
                sameReply && (dedicatedCapability == null || it.extras.getString(HeadCommsProtocol.TOKEN) == dedicatedToken &&
                    HeadDedicatedComms.message(packageName, dedicatedToken) === dedicatedCapability)
        }

        override fun prepareReply(callback: (HeadReplyAuthorization) -> Unit) = HeadCommunicationHub.onMain {
            fun exact(): Boolean = isValid() && canReply && exactReplyRevision() != null
            if (!exact()) { callback(HeadReplyAuthorization.EXPIRED); return@onMain }
            val target = dedicatedReply
            if (target == null) callback(HeadReplyAuthorization.ALLOWED)
            else target.prepareReply { authorization ->
                HeadCommunicationHub.onMain {
                    callback(if (authorization != HeadReplyAuthorization.ALLOWED || exact()) authorization else HeadReplyAuthorization.EXPIRED)
                }
            }
        }

        override fun perform(action: HeadTargetAction, text: String?, callback: (HeadActionOutcome) -> Unit) =
            HeadCommunicationHub.onMain {
                val offered = replyEndpoint
                if (action != HeadTargetAction.REPLY || text.isNullOrBlank() || !canReply || !isValid()) {
                    callback(HeadActionOutcome.FAILED)
                    return@onMain
                }
                if (requiresUnlock && getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) {
                    callback(HeadActionOutcome.FAILED)
                    return@onMain
                }
                // Re-read the actual current revision before using the captured PendingIntent.
                val exactRevision = exactReplyRevision()
                if (exactRevision == null) {
                    callback(HeadActionOutcome.FAILED); return@onMain
                }
                if (dedicatedReply != null) {
                    if (exactRevision?.extras?.getString(HeadCommsProtocol.TOKEN) != dedicatedToken ||
                        HeadDedicatedComms.message(packageName, dedicatedToken) !== dedicatedReply || !gate.claim()) {
                        callback(HeadActionOutcome.FAILED); return@onMain
                    }
                    dedicatedReply.perform(action, text) { outcome ->
                        if (current[key] === this) current.remove(key)
                        close(cancelDedicated = false); callback(outcome)
                    }
                    return@onMain
                }
                if (offered == null) { callback(HeadActionOutcome.FAILED); return@onMain }
                // Apps can update a PendingIntent in place, and two revisions can share a millisecond.
                // Require the same displayed target/content as the readback as well as the endpoint.
                val latest = runCatching {
                    exactRevision?.let { findReplyEndpoint(it, packageName) }
                }.getOrNull()
                val matchingAction = latest != null && latest.intent == offered.intent &&
                    latest.input.resultKey == offered.input.resultKey && latest.requiresUnlock == offered.requiresUnlock &&
                    (dedicatedCapability == null || exactRevision?.extras?.getString(HeadCommsProtocol.TOKEN) == dedicatedToken)
                if (!matchingAction || !gate.claim()) {
                    callback(HeadActionOutcome.FAILED)
                    return@onMain
                }
                val inputs = arrayOf(offered.input)
                val values = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
                val fillIn = Intent()
                if (dedicatedCapability != null) fillIn.putExtra(HeadCommsProtocol.REPLY_OPERATION, dedicatedToken)
                RemoteInput.addResultsToIntent(inputs, fillIn, values)
                RemoteInput.setResultsSource(fillIn, RemoteInput.SOURCE_FREE_FORM_INPUT)
                val outcome = try {
                    offered.intent.send(this@HeadGestureNotificationListener, 0, fillIn)
                    HeadActionOutcome.SUBMITTED
                } catch (_: PendingIntent.CanceledException) {
                    HeadActionOutcome.FAILED
                } catch (_: SecurityException) {
                    HeadActionOutcome.FAILED
                } catch (_: RuntimeException) {
                    HeadActionOutcome.UNKNOWN
                }
                // Consumed even on UNKNOWN. A new application notification may offer a new target.
                current.remove(key)
                close(cancelDedicated = outcome == HeadActionOutcome.FAILED)
                callback(outcome)
            }

        fun close(cancelDedicated: Boolean = true) {
            if (closed) return
            closed = true
            gate.invalidate()
            if (cancelDedicated) dedicatedCapability?.cancelInteraction()
            HeadCommunicationHub.remove(id)
        }
        override fun cancelInteraction() {
            if (current[key] === this) current.remove(key)
            close()
        }
    }

    companion object {
        private data class ReplyEndpoint(val intent: PendingIntent, val input: RemoteInput, val requiresUnlock: Boolean)

        private fun readTitle(notification: Notification): String =
            notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()

        private fun readBody(notification: Notification): String =
            notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.takeIf { it.isNotBlank() }
                ?: notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()

        @Suppress("DEPRECATION")
        private fun findReplyEndpoint(notification: Notification, packageName: String): ReplyEndpoint? {
            notification.actions?.forEach { action ->
                val intent = action.actionIntent
                val input = action.remoteInputs?.firstOrNull { it.allowFreeFormInput }
                if (intent != null && intent.creatorPackage == packageName && input != null &&
                    action.semanticAction in setOf(Notification.Action.SEMANTIC_ACTION_REPLY, Notification.Action.SEMANTIC_ACTION_NONE)) {
                    return ReplyEndpoint(intent, input, Build.VERSION.SDK_INT >= 31 && action.isAuthenticationRequired)
                }
            }
            // WeChat 8.0.77 exposes its real reply PendingIntent through Android's car extension.
            // Read only the offered interface; do not manufacture an internal receiver invocation.
            if (packageName == "com.tencent.mm" && !notification.extras.getBoolean(HeadCommsProtocol.CAR_REPLY_READY)) return null
            val conversation = Notification.CarExtender(notification).unreadConversation ?: return null
            val intent = conversation.replyPendingIntent ?: return null
            val input = conversation.remoteInput ?: return null
            return if (intent.creatorPackage == packageName && input.allowFreeFormInput) ReplyEndpoint(intent, input, false) else null
        }

        private var connected: HeadGestureNotificationListener? = null
        internal fun clearCurrent() { connected?.clear() }
        internal fun retainSelectedCurrent() { connected?.retainSelected() }
        internal fun revokeDedicated(pkg: String, token: String) = HeadCommunicationHub.onMain {
            connected?.let { listener ->
                listener.current.entries.filter { it.value.packageName == pkg && it.value.dedicatedToken == token }
                    .toList().forEach { (key, target) -> listener.current.remove(key); target.close() }
            }
        }

        fun hasAccess(context: Context): Boolean {
            val wanted = ComponentName(context, HeadGestureNotificationListener::class.java)
            return Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                .orEmpty().split(':').mapNotNull(ComponentName::unflattenFromString).any { it == wanted }
        }

        fun requestReconnect(context: Context) {
            if (hasAccess(context)) requestRebind(ComponentName(context, HeadGestureNotificationListener::class.java))
        }
    }
}
