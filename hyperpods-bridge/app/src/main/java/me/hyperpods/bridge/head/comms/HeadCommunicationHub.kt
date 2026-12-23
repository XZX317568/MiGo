package me.hyperpods.bridge.head.comms

import android.os.Handler
import android.os.Looper
import me.hyperpods.bridge.head.HeadReplyAuthorization
import me.hyperpods.bridge.head.HeadReplyOrigin

enum class HeadTargetKind { CALL, MESSAGE, NOTICE }
enum class HeadTargetAction { ACCEPT, REJECT, REPLY }
enum class HeadActionOutcome { SUBMITTED, CONFIRMED, FAILED, UNKNOWN }

/** Content lives only in the app process. Neither this object nor targets are persisted. */
interface HeadInteractionTarget {
    val id: String
    val packageName: String
    val sourceLabel: String
    val title: String
    val body: String
    val kind: HeadTargetKind
    val canReply: Boolean
    val requiresUnlock: Boolean
    val replyOrigin: HeadReplyOrigin get() = HeadReplyOrigin.NOTIFICATION
    val simSlot: Int get() = -1
    /** Actual RemoteInput retains the original PendingIntent authentication contract. */
    fun prepareReply(callback: (HeadReplyAuthorization) -> Unit) { callback(HeadReplyAuthorization.ALLOWED) }
    fun isValid(): Boolean
    fun perform(action: HeadTargetAction, text: String?, callback: (HeadActionOutcome) -> Unit)
    /** Revoke pending owned work. After native commit, preserve its result observer; never undo it. */
    fun cancelInteraction() = Unit
}

sealed interface HeadTargetEvent {
    data class Available(val target: HeadInteractionTarget) : HeadTargetEvent
    data class Removed(val id: String) : HeadTargetEvent
}

/** Main-thread rendezvous for Android services and the existing App control service. */
object HeadCommunicationHub {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = linkedSetOf<(HeadTargetEvent) -> Unit>()
    private val current = linkedMapOf<String, HeadInteractionTarget>()
    @Volatile var notificationListenerConnected: Boolean = false
        internal set
    @Volatile var inCallServiceConnected: Boolean = false
        internal set
    @Volatile var notificationMonitoringEnabled: Boolean = false
        private set

    /** The coordinator calls this when the feature/notification switch changes. */
    fun setNotificationMonitoring(enabled: Boolean) = onMain {
        notificationMonitoringEnabled = enabled
        if (!enabled) HeadGestureNotificationListener.clearCurrent()
        else HeadGestureNotificationListener.retainSelectedCurrent()
    }

    fun subscribe(listener: (HeadTargetEvent) -> Unit): () -> Unit {
        onMain {
            listeners.add(listener)
            current.values.filter { it.replyOrigin != HeadReplyOrigin.AUTHENTICATED_PAGE && it.isValid() }.toList().forEach {
                listener(HeadTargetEvent.Available(it))
            }
        }
        return { onMain {
            listeners.remove(listener)
            if (listeners.isEmpty()) current.values.filter { it.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE }
                .toList().forEach { it.cancelInteraction(); remove(it.id) }
        } }
    }

    /** Enabling/changing settings may occur while a concrete incoming Call is already ringing. */
    fun replayRingingCalls() = onMain {
        current.values.filter { it.kind == HeadTargetKind.CALL && it.isValid() }.toList().forEach { target ->
            listeners.toList().forEach { it(HeadTargetEvent.Available(target)) }
        }
    }

    internal fun offer(target: HeadInteractionTarget) = onMain {
        if (target.replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE && listeners.isEmpty()) {
            target.cancelInteraction()
            return@onMain
        }
        current[target.id] = target
        listeners.toList().forEach { it(HeadTargetEvent.Available(target)) }
    }

    internal fun remove(id: String) = onMain {
        if (current.remove(id) != null) listeners.toList().forEach { it(HeadTargetEvent.Removed(id)) }
    }

    internal fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }
}
