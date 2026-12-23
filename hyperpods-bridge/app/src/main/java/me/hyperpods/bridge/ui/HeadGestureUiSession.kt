package me.hyperpods.bridge.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import me.hyperpods.bridge.IAirPodsControl
import java.util.UUID

/** Both surfaces read service-owned settings, including when no headphones are connected. */
internal class HeadGestureUiSession(
    private val control: () -> IAirPodsControl?,
    private val changed: (Bundle?) -> Unit,
    private val failed: (Int?) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private var trialOwner: IAirPodsControl? = null
    private var trialToken: String? = null
    private var trialSeen = false
    val ownsTrial: Boolean get() = trialOwner != null
    var trialStatus: String? = null
        private set
    var state: Bundle? = null
        private set
    private val poll = Runnable { if (active) refresh() }
    private val trialTimeout = Runnable { stopTrial(); refresh() }

    fun start() {
        if (active) return
        active = true
        poll.run()
    }

    fun stop() {
        active = false
        handler.removeCallbacks(poll)
        stopTrial()
    }

    fun refresh() {
        state = runCatching { control()?.headGestureState }.getOrNull()?.takeIf { bundle ->
            CONFIG_KEYS.all(bundle::containsKey)
        }
        val requested = trialToken
        // The service also reports ordinary call/message and lock-screen events.
        // Only capture feedback acknowledged for this surface's current trial.
        if (requested != null && (state?.getString("trial_token") == requested ||
                state?.getString("trial_request_token") == requested)) {
            trialStatus = state?.getString("interaction_status")?.takeIf(String::isNotBlank)
        }
        if (requested != null && state?.getString("trial_token") == requested) trialSeen = true
        else if (requested != null && (trialSeen || state?.getString("trial_request_token") == requested)) {
            trialOwner = null
            trialToken = null
            trialSeen = false
            handler.removeCallbacks(trialTimeout)
        }
        changed(state)
        // Explicit events and actions already read fresh state. Keep one fallback poll,
        // measured from this read, including a stop/restart during the render callback.
        handler.removeCallbacks(poll)
        if (active) handler.postDelayed(poll, 1_000)
    }

    fun configure(patch: Bundle): Boolean = execute { it.configureHeadGestures(patch) }

    fun toggle(key: String, value: Boolean): Boolean = configure(Bundle().apply { putBoolean(key, value) })

    fun prepare(): Boolean = execute { it.prepareHeadGestures() }

    fun openScopeManager(): Boolean {
        stopTrial()
        return execute { it.openHeadGestureScopeManager() }
    }

    fun startTrial(): Boolean {
        stopTrial()
        val api = control()
        val token = UUID.randomUUID().toString()
        val result = runCatching { api?.setHeadGestureTrial(token, true) }.getOrNull()
        if (result == 0) {
            trialOwner = api
            trialToken = token
            trialSeen = false
            handler.postDelayed(trialTimeout, 30_000)
        } else failed(result)
        refresh()
        return result == 0
    }

    fun stopTrial() {
        handler.removeCallbacks(trialTimeout)
        val owner = trialOwner
        val token = trialToken
        trialOwner = null
        trialToken = null
        trialSeen = false
        trialStatus = null
        if (owner != null && token != null) runCatching { owner.setHeadGestureTrial(token, false) }
    }

    private fun execute(action: (IAirPodsControl) -> Int): Boolean {
        val api = control()
        val result = runCatching { if (api == null) null else action(api) }.getOrNull()
        if (result != 0) failed(result)
        refresh()
        return result == 0
    }

    companion object {
        val CONFIG_KEYS = listOf("enabled", "calls", "notifications", "reversed", "lock_mode", "apps")
        val STATUS_KEYS = listOf("headset_status", "voice_status", "notification_status", "call_status", "adapter_status")
    }
}

internal data class HeadGestureApp(val packageName: String, val label: String)

/** Retain configured packages even if an app has no launcher or has since been uninstalled. */
internal fun headGestureApps(context: Context, selected: Collection<String>): List<HeadGestureApp> {
    val pm = context.packageManager
    val labels = linkedMapOf<String, String>()
    runCatching {
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
    }.getOrDefault(emptyList()).forEach { result ->
        val name = result.activityInfo?.packageName ?: return@forEach
        labels[name] = runCatching { result.loadLabel(pm).toString() }.getOrDefault(name)
    }
    selected.forEach { name ->
        if (name !in labels) labels[name] = runCatching {
            pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString()
        }.getOrDefault(name)
    }
    return labels.map { HeadGestureApp(it.key, it.value) }
        .sortedWith(compareBy<HeadGestureApp> { it.packageName !in selected }.thenBy { it.label })
}
