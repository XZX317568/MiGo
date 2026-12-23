package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.view.ContextThemeWrapper
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.ui.PeerAudioCardView
import me.hyperpods.bridge.ui.PeerAudioPresentation

/** One Milink card lifetime. Snapshot events supply state; the service alone confirms return. */
internal class NativeHubPeerAudio(
    root: View,
    private val support: DeviceSupportRegistry.Lease,
    private val owns: (View) -> Boolean,
    private val control: () -> IAirPodsControl?,
    private val reader: NativeUiSnapshotReader = NativeUiSnapshotReader.shared,
    private val background: (Runnable) -> Unit = { worker.execute(it) },
    private val deliver: (Runnable) -> Unit = { main.post(it); Unit }
) {
    private val rootRef = WeakReference(root)
    private var cardRef: WeakReference<PeerAudioCardView>? = null
    private var subscription: NativeUiSnapshotReader.Subscription? = null
    @Volatile private var channel: IAirPodsControl? = null
    private var snapshot: ControlUiSnapshot? = null
    private var dispatching: PeerAudioPresentation.Target? = null
    @Volatile private var bindingEpoch = 0L
    @Volatile private var closed = false
    private var observer: WeakReference<ViewTreeObserver>? = null
    private val layout = ViewTreeObserver.OnGlobalLayoutListener {
        // Visibility and recycled targets invalidate pending work without an offscreen timer.
        safely {
            if (currentRoot() == null) suspendBinding()
            else if (subscription == null) refresh()
        }
    }
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            safely { observeLayout(v); refresh() }
        }
        override fun onViewDetachedFromWindow(v: View) {
            safely { removeLayout(); suspendBinding() }
        }
    }

    init {
        root.addOnAttachStateChangeListener(attachment)
        if (root.isAttachedToWindow) observeLayout(root)
    }

    /** Called by existing visible-card recovery and state callbacks; adds no periodic work. */
    fun refresh() {
        if (closed) return
        if (currentRoot() == null) {
            suspendBinding()
            return
        }
        val api = control()
        if (api == null) {
            suspendBinding()
            return
        }
        if (channel !== api || subscription == null) {
            suspendBinding()
            channel = api
            val epoch = bindingEpoch
            subscription = reader.subscribe(api) { value ->
                if (!closed && epoch == bindingEpoch && channel === api && currentRoot() != null) {
                    // The host's shared binding can change before this card receives its next refresh.
                    if (control() === api) accept(value)
                    else refresh()
                }
            }
        } else subscription?.request()
    }

    private fun currentRoot(): View? = rootRef.get()?.takeIf {
        !closed && it.isAttachedToWindow && it.isShown && it.windowVisibility == View.VISIBLE &&
            owns(it) && DeviceSupport.isCurrentEnhanced(support)
    }

    private fun matches(value: ControlUiSnapshot?): Boolean =
        value != null && value.connected && value.sessionId == support.session &&
            value.deviceAddress.equals(support.address, true) &&
            value.textValues["model_number"] == support.model &&
            PeerAudioPresentation.access(value.booleanValues).active

    private fun accept(value: ControlUiSnapshot?) {
        if (!matches(value)) {
            snapshot = null
            removeCard()
            return
        }
        snapshot = value
        val state = PeerAudioPresentation.from(value)
        if (state.target != dispatching) dispatching = null
        paint()
    }

    private fun paint() {
        val root = currentRoot() ?: return
        val state = PeerAudioPresentation.from(snapshot)
        if (state.state == PeerAudioPresentation.State.HIDDEN) {
            removeCard()
            return
        }
        val (parent, before) = HubNoiseRow.insertionPoint(root) ?: return
        var card = cardRef?.get()
        if (card == null || card.parent !== parent) {
            removeCard()
            card = PeerAudioCardView(moduleContext(root.context)).apply {
                tag = TAG
                applyNativeHubStyle(NightMode.isNight(root.context))
                onReturn = { target -> safely { returnAudio(target) } }
            }
            val margins = before.layoutParams as? ViewGroup.MarginLayoutParams
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = margins?.marginStart ?: 0
                marginEnd = margins?.marginEnd ?: 0
                topMargin = (8 * root.resources.displayMetrics.density).toInt()
                bottomMargin = topMargin
            }
            parent.addView(card, parent.indexOfChild(before), params)
            cardRef = WeakReference(card)
        } else {
            card.applyNativeHubStyle(NightMode.isNight(root.context))
        }
        card.showSnapshot(snapshot, dispatching)
    }

    private fun returnAudio(target: PeerAudioPresentation.Target) {
        if (dispatching != null || currentRoot() == null ||
            !PeerAudioPresentation.canSubmit(target, snapshot)) return
        val api = channel ?: return
        if (control() !== api) return
        dispatching = target
        paint()
        subscription?.changed()
        val epoch = bindingEpoch
        background(Runnable {
            // A queued command is bound to this card, this session and this occupancy generation.
            if (!validDispatch(epoch)) return@Runnable
            val latest = runCatching { NativeUiSnapshotTransaction.read(api) }.getOrNull()
            val result = if (validDispatch(epoch) && matches(latest) &&
                PeerAudioPresentation.canSubmit(target, latest)) {
                runCatching { api.returnAudio(target.address, target.sessionId, target.generation) }
                    .getOrDefault(AirPodsResult.ERR_NOT_READY)
            } else AirPodsResult.ERR_NOT_READY
            deliver(Runnable { safely complete@{
                if (!validDispatch(epoch) || channel !== api || currentRoot() == null ||
                    dispatching !== target) return@complete
                dispatching = null
                if (result != AirPodsResult.OK) {
                    // A rejected tap (including cooldown) is immediately retryable.
                    val ctx = cardRef?.get()?.context
                    if (ctx != null && result != AirPodsResult.ERR_BUSY) {
                        val message = when (result) {
                            AirPodsResult.ERR_ENHANCEMENT_NOT_ENABLED -> ctx.getString(R.string.peer_audio_access_required)
                            AirPodsResult.ERR_NOT_READY, AirPodsResult.ERR_NOT_CONNECTED ->
                                ctx.getString(R.string.peer_audio_stale)
                            else -> ctx.getString(R.string.toast_set_failed, result)
                        }
                        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
                    }
                    paint()
                }
                // On OK keep the disabled button painted until a fresh post-dispatch read.
                // That read may already be idle again if cancellation skipped REQUESTING.
                subscription?.changed()
                subscription?.request()
            } })
        })
    }

    private fun validDispatch(epoch: Long): Boolean {
        fun currentBinding() = !closed && bindingEpoch == epoch && channel != null &&
            control() === channel && DeviceSupport.isCurrentEnhanced(support)
        if (!currentBinding()) return false
        if (Looper.myLooper() == Looper.getMainLooper()) return currentRoot() != null
        // Target lookup traverses the host's View tree. Read it on the UI thread even when a
        // queued command resumes before the next layout; Binder work remains on this worker.
        val check = FutureTask { currentBinding() && currentRoot() != null }
        deliver(check)
        return runCatching { check.get(1, TimeUnit.SECONDS) }.getOrElse {
            check.cancel(false)
            false
        }
    }

    private fun suspendBinding() {
        bindingEpoch++
        subscription?.close()
        subscription = null
        channel = null
        snapshot = null
        dispatching = null
        removeCard()
    }

    private fun removeCard() {
        cardRef?.get()?.let {
            it.onReturn = null
            (it.parent as? ViewGroup)?.removeView(it)
        }
        cardRef = null
    }

    fun close() {
        if (closed) return
        closed = true
        suspendBinding()
        removeLayout()
        rootRef.get()?.removeOnAttachStateChangeListener(attachment)
    }

    private fun observeLayout(root: View) {
        removeLayout()
        observer = WeakReference(root.viewTreeObserver.also { it.addOnGlobalLayoutListener(layout) })
    }

    private fun removeLayout() {
        observer?.get()?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layout)
        observer = null
    }

    private fun safely(action: () -> Unit) {
        runCatching(action).onFailure {
            android.util.Log.w("HyperPods/HubPeer", "peer card: ${it.javaClass.simpleName}")
        }
    }

    private fun moduleContext(host: Context): Context {
        val base = host.createPackageContext(ModuleContract.APPLICATION_ID, 0)
        val config = Configuration(host.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (NightMode.isNight(host)) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return ContextThemeWrapper(base.createConfigurationContext(config), R.style.Theme_HyperPodsBridge)
    }

    companion object {
        const val TAG = "hyperpods_hub_peer_audio"
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private val worker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "HyperPods-hub-return").apply { isDaemon = true }
        }
    }
}
