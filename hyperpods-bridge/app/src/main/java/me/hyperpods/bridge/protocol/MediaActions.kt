package me.hyperpods.bridge.protocol

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent

/**
 * LibrePods-style MediaController for multipoint + ear detection + stem.
 *
 * Key multipoint rules (from LibrePods MediaController.kt):
 * - On ownership loss: pause + [pausedForOtherDevice]=true + [recentlyLostOwnership] ~3s
 * - While pausedForOtherDevice: if user starts music → takeOver
 * - On rising music (not recentlyLostOwnership) → takeOver
 * - sendPlay after takeOver with replayWhenPaused / force delays handled by ProtocolSession
 */
internal object PauseGate {
    /** 摘耳必须 force：稳定播放时 userPlayedTheMedia 一定是 true，不强制就发不出暂停。 */
    fun shouldPause(musicActive: Boolean, userPlayedTheMedia: Boolean, force: Boolean): Boolean =
        musicActive && (force || !userPlayedTheMedia)
}

class MediaActions(context: Context) {

    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    internal var earControl: EarPlaybackControl = HostEarPlaybackControl(context.applicationContext)
    /** Supplied by the current session; free identity/capability, never enhanced access. */
    var earPlaybackTarget: (() -> String?)? = null
    private data class EarPause(val token: String, val address: String, val resumeOnWear: Boolean,
        var confirmed: Boolean = false, var resumeRequested: Boolean = false,
        var observedStopped: Boolean = false)
    private var earPause: EarPause? = null

    /** We paused for ear-out (resume only if we paused). */
    @Volatile var iPausedTheMedia = false
        private set

    /** User actively started media (LibrePods userPlayedTheMedia). */
    @Volatile var userPlayedTheMedia = false

    /** Yielded to peer — next local play should reclaim. */
    @Volatile var pausedForOtherDevice = false

    /** Brief window after ownership loss: do not auto takeOver. */
    @Volatile var recentlyLostOwnership = false

    @Volatile var pausedWhileTakingOver = false

    @Volatile private var lastSelfActionAt = 0L
    /** 忽略窗里区分「我们刚发的播放键」和「用户在我们暂停之后点了继续」。 */
    @Volatile private var lastSelfActionWasPlay = false
    /** 仅来自耳机柄显式续播（sendPlayPause）的自发播放键才可在忽略窗内认作主动抢回意图。 */
    @Volatile private var lastSelfActionWasStemPlay = false
    /** 回调去抖：锚点固定在上一次被处理的回调上（见 [PlaybackDebounce]）。 */
    private val playbackDebounce = PlaybackDebounce(PLAYBACK_DEBOUNCE_MS)
    // A takeover worker can observe an actual stop before Android delivers (or drops) the callback.
    @Volatile private var lastKnownIsMusicActive: Boolean? = null
    /** Observe every playback edge for ear-pause ownership, even inside takeover debounce. */
    private var lastObservedIsMusicActive: Boolean? = null
    @Volatile private var lastPlayWithReplay = false
    @Volatile private var lastPlayTime = 0L
    @Volatile private var started = false
    private var takeoverPlaybackEpoch = 0L
    private var takeoverPlaybackAuthorized = false
    private var takeoverPlaybackStarted = false
    // Short videos can leave B active while A pauses and resumes. Keep only the
    // previous public snapshot and one missing player, never app names or raw IDs.
    private var activePlayers = emptySet<AudioPlaybackConfiguration>()
    private var missingPlayer: AudioPlaybackConfiguration? = null
    private var missingSinceMs = 0L
    private var reclaimPlayer: AudioPlaybackConfiguration? = null
    private var takeoverPlayer: AudioPlaybackConfiguration? = null
    private var musicReclaimEpoch = 0L
    private var musicReclaimDeadlineMs = 0L
    private var musicReclaimNotBeforeMs = 0L
    private var pendingMusicReclaim: Runnable? = null
    private var wearDeferredEpoch: Long? = null
    private var wearDeferredWasActive: Boolean? = null
    private var musicReclaimFromSelfPlay = false
    var wearAllowsReclaim: (() -> Boolean)? = null

    /** The session rechecks this epoch under its own lock before accepting a playback edge. */
    var onMusicTakeOver: ((Long) -> Unit)? = null
    /**
     * True while the headset reports that *another* host owns the audio. Set by
     * [ProtocolSession]. A peer report alone never grants permission to reclaim;
     * a fresh local playback edge is still required.
     */
    var peerOwnsAudio: (() -> Boolean)? = null
    /**
     * True only when the headset itself reports that the *peer* is playing
     * (`peerAudio.occupancy` = remote_media/remote_call). Set by [ProtocolSession].
     *
     * Distinct from [peerOwnsAudio], which also goes true from its `!aacp.owns` fallback while
     * this phone is playing normally. An automatic reclaim is only meaningful when the peer
     * actually holds the audio; with no such evidence there is nothing to take back, and the
     * attempt would only flash the "returning" island and restart A2DP for nothing.
     */
    var peerOccupiesAudio: (() -> Boolean)? = null
    /**
     * Gate for the *automatic* reclaim (no user play press). Set by [ProtocolSession] so that
     * right after we yielded to the peer we stay quiet for a few seconds: grabbing the audio
     * back while the peer is mid-handoff knocked the iPad's first play press out (fast
     * switching looked like "iPad cannot take the audio back").
     */
    var autoReclaimAllowed: (() -> Boolean)? = null
    /** Unlike the quiet window, a disabled policy must drop the edge, not postpone it. */
    internal var autoReclaimEnabled: (() -> Boolean)? = null
    internal var reclaimCooldownMs: (() -> Long)? = null

    /** Optional: push media streaming state to AACP (LibrePods sendMediaInformataion). */
    var onMediaStreamingChanged: ((Boolean) -> Unit)? = null
    /** Passive connection-worker wakeup, independent from ownership and playback commands. */
    @Volatile var onPlaybackActivityChanged: ((Boolean) -> Unit)? = null
    /**
     * 播放从停到开，且不是我们自己刚发出的播放键。会话用来抑制后续的摘耳暂停，
     * 直到有一只耳机再次稳定戴上。
     */
    var onUserResumedAfterOurPause: (() -> Unit)? = null
    /** Cancel the session's delayed plays/ownership hold; invoked outside the media monitor. */
    var onPlaybackPaused: (() -> Unit)? = null

    private val clearPausedForOtherDevice = Runnable {
        pausedForOtherDevice = false
        Log.d(TAG, "cleared pausedForOtherDevice")
    }

    private val clearRecentlyLost = Runnable {
        recentlyLostOwnership = false
        Log.d(TAG, "cleared recentlyLostOwnership")
    }

    /**
     * 暂停键发出后补读真实播放态：播放器可能已经停了，但 Android 不一定再送 callback
     * （实测会被合并/丢弃）。不把「上一拍记录」修成 false，用户下一次点播放就没有
     * 上升沿可认 —— 表现就是「让出/摘耳暂停后按继续，耳机不把音频抢回来」。
     *
     * 2026-10-27 真机教训：只在**让出**后补读不够。真机上出现过一次"我们发的暂停生效了、
     * 但回调没到"，基线永久停在 true，之后 3 次真实 pause/start 全被当成"没变化"，
     * 抢占判定再也没触发（OI-K165）。所以现在**每一次真正发出暂停键**都会预约补读，
     * 覆盖整个 3 秒静默窗（约 10 拍 × 300ms），而不是 0.9 秒。
     *
     * 只在**确实已经不在播**时才修，绝不凭空造上升沿；停播/非媒体回调、接受接管
     * 或撤销路径会清掉探针，重复的仍在播放回调则保留补读。
     */
    private var pauseProbesLeft = 0
    /** 只有真的预约过探针才去碰 Handler —— 夹具会用 allocateInstance 绕过构造器（main 为 null）。 */
    private var pauseProbePending = false
    private val probePauseEffect = object : Runnable {
        override fun run() = synchronized(this@MediaActions) {
            if (!started || !pauseProbePending) return@synchronized
            pauseProbePending = false
            if (isCommunicationBlocked()) {
                pauseProbesLeft = 0
                clearEarPause()
                return@synchronized
            }
            val active = try {
                audioManager.isMusicActive
            } catch (_: Throwable) {
                return@synchronized
            }
            if (!active) {
                lastKnownIsMusicActive = false
                lastObservedIsMusicActive = false
                earPause?.observedStopped = true
                pauseProbesLeft = 0
                pauseProbePending = false
                Log.d(TAG, "pause observed without callback → repaired baseline")
                return@synchronized
            }
            if (pauseProbesLeft > 0) {
                pauseProbesLeft--
                pauseProbePending = true
                main.postDelayed(this, PAUSE_VERIFY_INTERVAL_MS)
            }
        }
    }

    private val cb = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (!started) return
            val now = SystemClock.uptimeMillis()
            val isActive = audioManager.isMusicActive
            // Even a call, our own pause, or a suppressed reclaim may change connection demand.
            // The session deduplicates this hint and re-reads live state before doing any work.
            onPlaybackActivityChanged?.invoke(isActive)

            // A call/meeting owns the route. Revoke, rather than defer, old media intent:
            // ending the call must not suddenly reclaim for an earlier play press.
            if (isCommunicationBlocked()) {
                cancelTakeoverReplay()
                clearEarPause()
                lastKnownIsMusicActive = isActive
                notifyPlaybackPaused()
                return
            }

            // A user can tap Continue immediately after our pause. Record both edges before
            // the 300ms takeover debounce; no later callback is guaranteed to repeat them.
            noteUserResumedPlayback(
                isActive,
                fromOurKey = now - lastSelfActionAt < SELF_ACTION_IGNORE_MS && lastSelfActionWasPlay,
            )

            val players = if (isActive) configs.orEmpty().filterTo(mutableSetOf(), ::isMediaPlayer) else emptySet()
            val resumed = observePlayers(players, now)
            if (observeTakeoverPlayback(isActive, players = players)) notifyPlaybackPaused()

            // Retry only a first play that has never become active. Once playback succeeds,
            // a later pause belongs to the user/player and revokes every delayed play.
            val retry = synchronized(this@MediaActions) {
                if (!isActive && takeoverPlaybackAuthorized && !takeoverPlaybackStarted &&
                    lastPlayWithReplay && now - lastPlayTime < 2500L
                ) {
                    lastPlayWithReplay = false
                    takeoverPlaybackEpoch
                } else null
            }
            if (retry != null && sendTakeoverPlay(retry)) {
                Log.d(TAG, "paused shortly after play-with-replay → retry")
                return
            }

            // A pause revokes a deferred reclaim even inside the duplicate-callback window.
            val hasMusicOrMovie = configs.isNullOrEmpty() || players.isNotEmpty()
            val musicActive = isActive && hasMusicOrMovie
            if (!musicActive) cancelMusicReclaim()
            // A real per-player restart can arrive inside the global duplicate window.
            if (!playbackDebounce.accept(now) && lastKnownIsMusicActive == musicActive && resumed == null) return

            if (lastSelfActionWasPlay && now - lastSelfActionAt < SELF_ACTION_IGNORE_MS) {
                // A stem Continue is normally our own action and must not trigger the
                // ordinary ear-resume path.  When the headset still reports a remote
                // occupant, however, this is the user's explicit reclaim intent: preserve
                // the self-action suppression but hand the real rising edge to the same
                // generation-scoped takeover lane used by non-self playback.
                val wasActive = lastKnownIsMusicActive
                lastKnownIsMusicActive = musicActive
                if (lastSelfActionWasStemPlay) {
                    val peerBusy = try {
                        peerOccupiesAudio?.invoke() == true || peerOwnsAudio?.invoke() == true
                    } catch (_: Throwable) { false }
                    if (!pausedWhileTakingOver && musicActive && wasActive != true && peerBusy) {
                        lastSelfActionWasStemPlay = false
                        requestMusicReclaim(wasActive, now, fromSelfPlay = true)
                    }
                }
                return
            }

            // DIAGNOSTIC (2026-09-30): why does "tap play to reclaim audio" not always take over?
            // Logs every active-state callback together with the gates that can swallow a takeover.
            if (isActive) {
                Log.i(
                    TAG,
                    "playback cb active=$isActive music=$hasMusicOrMovie " +
                        "lastKnown=$lastKnownIsMusicActive pausedForOther=$pausedForOtherDevice " +
                        "recentlyLost=$recentlyLostOwnership takingOver=$pausedWhileTakingOver " +
                        "selfAge=${now - lastSelfActionAt} " +
                        "peerOwns=${try { peerOwnsAudio?.invoke() } catch (_: Throwable) { null }}"
                )
            }

            if (pausedForOtherDevice) {
                main.removeCallbacks(clearPausedForOtherDevice)
                main.postDelayed(clearPausedForOtherDevice, PAUSED_FOR_OTHER_CLEAR_MS)
            }

            // User changed media — update streaming flag
            if (!pausedForOtherDevice && !iPausedTheMedia) {
                try {
                    onMediaStreamingChanged?.invoke(musicActive)
                } catch (_: Throwable) {
                }
                main.postDelayed({
                    userPlayedTheMedia = audioManager.isMusicActive
                    if (audioManager.isMusicActive) pausedForOtherDevice = false
                }, 7)
            }

            // Publish the edge before starting the worker: its newer PAUSED readback must win.
            val wasActive = lastKnownIsMusicActive
            lastKnownIsMusicActive = musicActive
            if (!pausedWhileTakingOver && musicActive) {
                if (wasActive != true) requestMusicReclaim(wasActive, now)
                else if (resumed != null && peerOccupiesAudio?.invoke() == true) {
                    // Only the resumed player's previous state was inactive. Keep the
                    // aggregate baseline true, including during the yield quiet window.
                    requestMusicReclaim(false, now, player = resumed)
                }
            }
        }
    }

    /** Accept only A+B -> B -> the same A+B. An unrelated preload or a route
     * replacement breaks the sequence. A pause can precede the remote audio report.
     * The platform re-creates configuration objects, so compare them by value.
     */
    @Synchronized
    private fun observePlayers(current: Set<AudioPlaybackConfiguration>, now: Long): AudioPlaybackConfiguration? {
        val previous = activePlayers
        if (current == previous) return null
        activePlayers = current
        if (reclaimPlayer?.let { it !in current } == true) cancelMusicReclaim()
        val missing = missingPlayer
        missingPlayer = null
        if (current.isEmpty() || previous.isEmpty()) return null
        if (missing != null && now - missingSinceMs in 0..MUSIC_RECLAIM_MAX_AGE_MS &&
            current.size == previous.size + 1 && current.containsAll(previous) && missing in current) {
            return missing
        }
        if (previous.size == current.size + 1 && previous.containsAll(current)) {
            missingPlayer = previous.first { it !in current }
            missingSinceMs = now
        }
        return null
    }

    @Synchronized
    internal fun resetPlayerObservation() {
        activePlayers = emptySet()
        missingPlayer = null
        if (reclaimPlayer != null) cancelMusicReclaim()
    }

    /** Save one real edge across the yield window; repeated active reports do not renew it. */
    private fun requestMusicReclaim(wasActive: Boolean?, now: Long, fromSelfPlay: Boolean = false,
        player: AudioPlaybackConfiguration? = null) {
        val enabled = try { autoReclaimEnabled?.invoke() ?: true } catch (_: Exception) { false }
        if (!enabled) return
        val settleOk = try { autoReclaimAllowed?.invoke() ?: true } catch (_: Throwable) { true }
        // Never call the session while holding the media monitor. Its cooldown uses
        // elapsed time, so only carry the remaining duration over to the main looper.
        val cooldownMs = reclaimCooldownMs?.invoke() ?: 0L
        val epoch: Long
        val delayMs: Long
        synchronized(this) {
            cancelMusicReclaim()
            epoch = musicReclaimEpoch
            reclaimPlayer = player
            musicReclaimFromSelfPlay = fromSelfPlay
            musicReclaimDeadlineMs = now + MUSIC_RECLAIM_MAX_AGE_MS
            delayMs = when {
                musicReclaimNotBeforeMs > now -> musicReclaimNotBeforeMs - now
                !settleOk || recentlyLostOwnership -> RECENTLY_LOST_MS + 1L
                else -> 0L
            }.coerceAtLeast(cooldownMs)
            if (delayMs > 0L) {
                val task = Runnable { deliverMusicReclaim(epoch, wasActive) }
                pendingMusicReclaim = task
                main.postDelayed(task, delayMs)
            }
        }
        if (delayMs == 0L) deliverMusicReclaim(epoch, wasActive)
    }

    /** No callback into ProtocolSession while holding the media monitor (lock order). */
    private fun deliverMusicReclaim(epoch: Long, wasActive: Boolean?) {
        try {
            if (!isMusicReclaimCurrent(epoch)) return
            // Headset-reported occupancy: does the peer actually hold the audio? Without it an
            // automatic reclaim has nothing to take back (see ReclaimDecision).
            val peerOccupies = try {
                peerOccupiesAudio?.invoke() == true ||
                    (musicReclaimFromSelfPlay && peerOwnsAudio?.invoke() == true)
            } catch (_: Throwable) { false }
            val settleOk = try { autoReclaimAllowed?.invoke() ?: true } catch (_: Throwable) { true }
            val configs = try { audioManager.activePlaybackConfigurations } catch (_: Throwable) { null }
            val allowed = ReclaimDecision.shouldAutoReclaim(
                isActive = isMusicActive(),
                hasMusicOrMovie = hasMusicOrMovie(configs),
                pausedWhileTakingOver = pausedWhileTakingOver,
                // This is the saved edge, not a new edge invented from an unchanged callback.
                lastKnownIsMusicActive = wasActive,
                peerOccupiesAudio = peerOccupies,
                autoReclaimAllowed = settleOk,
            )
            if (allowed && isMusicReclaimCurrent(epoch)) {
                if (wearAllowsReclaim?.invoke() == false) {
                    synchronized(this) {
                        if (isMusicReclaimCurrent(epoch)) {
                            wearDeferredEpoch = epoch
                            wearDeferredWasActive = wasActive
                            // The same uninterrupted playback remains the intent. Pause/yield/
                            // stop/session replacement still revoke it through cancelMusicReclaim.
                            musicReclaimDeadlineMs = Long.MAX_VALUE
                            Log.i(TAG, "local playback waiting for stable wear")
                        }
                    }
                    return
                }
                pausedForOtherDevice = false
                userPlayedTheMedia = true
                onMusicTakeOver?.invoke(epoch)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "onMusicTakeOver", t)
        } finally {
            synchronized(this) {
                if (musicReclaimEpoch == epoch && wearDeferredEpoch != epoch) cancelMusicReclaim()
            }
        }
    }

    /** Resume a saved real playback edge, never manufacture an edge from wearing alone. */
    fun resumeReclaimAfterWear() {
        val saved = synchronized(this) {
            val epoch = wearDeferredEpoch ?: return
            if (!isMusicReclaimCurrent(epoch)) { cancelMusicReclaim(); return }
            val wasActive = wearDeferredWasActive
            wearDeferredEpoch = null
            musicReclaimDeadlineMs = SystemClock.uptimeMillis() + MUSIC_RECLAIM_MAX_AGE_MS
            epoch to wasActive
        }
        deliverMusicReclaim(saved.first, saved.second)
    }

    /** Rechecked by the session while its device/session lock excludes replacement and close. */
    @Synchronized
    fun isMusicReclaimCurrent(epoch: Long): Boolean =
        started && musicReclaimEpoch == epoch && SystemClock.uptimeMillis() < musicReclaimDeadlineMs &&
            !pausedWhileTakingOver && !isCommunicationBlocked() && isMusicActive() &&
            stillActive(reclaimPlayer)

    private fun stillActive(player: AudioPlaybackConfiguration?): Boolean {
        if (player == null) return true
        return try {
            audioManager.activePlaybackConfigurations.any { it == player && isMediaPlayer(it) }
        } catch (_: RuntimeException) { false }
    }

    /** Explicit self-play provenance belongs to this live edge, not a stale ownership fallback. */
    @Synchronized
    fun isSelfPlayMusicReclaimCurrent(epoch: Long): Boolean =
        musicReclaimFromSelfPlay && isMusicReclaimCurrent(epoch)

    @Synchronized
    private fun cancelMusicReclaim(cancelPauseProbe: Boolean = true) {
        reclaimPlayer = null
        wearDeferredEpoch = null
        wearDeferredWasActive = null
        musicReclaimFromSelfPlay = false
        if (cancelPauseProbe) cancelPauseObservation()
        pendingMusicReclaim?.let { main.removeCallbacks(it) }
        pendingMusicReclaim = null
        musicReclaimDeadlineMs = 0L
        musicReclaimEpoch++
    }

    private fun noteUserResumedPlayback(isActive: Boolean, fromOurKey: Boolean) {
        val resumed = synchronized(this) {
            // A session can report PAUSED while its audio track is still fading out.
            // An unrelated config callback during that fade is not a user Continue.
            if (!isActive) earPause?.observedStopped = true
            val resumed = EarWearPolicy.userResumedPlayback(
                pausedByUs = earPause?.observedStopped == true,
                musicActive = isActive,
                wasActive = lastObservedIsMusicActive,
                fromOurKey = fromOurKey,
            )
            lastObservedIsMusicActive = isActive
            if (resumed) {
                Log.d(TAG, "ear=cancel reason=playback_restarted")
                clearEarPause()
            }
            resumed
        }
        // Never call into the session while holding the media monitor: the pause path
        // takes the session lock first, then this monitor.
        if (resumed) notifyUserResumedAfterEarPause()
    }

    private fun notifyUserResumedAfterEarPause() {
        try {
            onUserResumedAfterOurPause?.invoke()
        } catch (t: Throwable) {
            Log.w(TAG, "onUserResumedAfterOurPause", t)
        }
    }

    private fun notifyPlaybackPaused() {
        try {
            onPlaybackPaused?.invoke()
        } catch (t: Throwable) {
            Log.w(TAG, "onPlaybackPaused", t)
        }
    }

    /** Transfer the exact player across admission, including a queued control reconnect. */
    @Synchronized
    internal fun beginAutomaticTakeoverPlayback(): Long {
        val player = reclaimPlayer ?: takeoverPlayer
        cancelTakeoverReplay()
        val epoch = beginTakeoverPlayback()
        takeoverPlayer = player
        return epoch
    }

    /** Each takeover owns one revocable playback intent, separate from ear-resume permission. */
    @Synchronized
    fun beginTakeoverPlayback(): Long {
        cancelMusicReclaim()
        takeoverPlayer = null
        takeoverPlaybackEpoch++
        takeoverPlaybackAuthorized = true
        takeoverPlaybackStarted = audioManager.isMusicActive
        lastPlayWithReplay = false
        return takeoverPlaybackEpoch
    }

    private fun observeTakeoverPlayback(active: Boolean, readback: Boolean = false,
        players: Set<AudioPlaybackConfiguration>? = null): Boolean = synchronized(this) {
        if (!takeoverPlaybackAuthorized) return@synchronized false
        val player = takeoverPlayer
        if (active && player != null && (if (players != null) player !in players else !stillActive(player))) {
            // Revoke the old attempt, retaining the just-observed pause for a new tap.
            val paused = missingPlayer
            cancelTakeoverReplay()
            if (paused == player) missingPlayer = paused
            return@synchronized true
        }
        if (active) {
            takeoverPlaybackStarted = true
            lastPlayWithReplay = false
            false
        } else if (takeoverPlaybackStarted) {
            // Only a live read of this epoch can repair a missing PAUSED callback. Normal
            // callbacks update the baseline after dispatch so they still publish the stop.
            if (readback) {
                lastKnownIsMusicActive = false
                lastObservedIsMusicActive = false
            }
            cancelTakeoverReplay()
            true
        } else false
    }

    fun isTakeoverPlaybackCurrent(epoch: Long): Boolean {
        if (isCommunicationBlocked()) {
            cancelTakeoverReplay()
            notifyPlaybackPaused()
            return false
        }
        var paused = false
        val current = synchronized(this) {
            if (!takeoverPlaybackAuthorized || epoch != takeoverPlaybackEpoch) false
            else {
                paused = observeTakeoverPlayback(audioManager.isMusicActive, readback = true)
                takeoverPlaybackAuthorized && epoch == takeoverPlaybackEpoch
            }
        }
        if (paused) notifyPlaybackPaused()
        return current
    }

    /** Returns false when a pause or session boundary revoked this takeover. */
    fun sendTakeoverPlay(epoch: Long, replayWhenPaused: Boolean = false): Boolean {
        if (isCommunicationBlocked()) {
            cancelTakeoverReplay()
            notifyPlaybackPaused()
            return false
        }
        var paused = false
        val current = synchronized(this) {
            if (!takeoverPlaybackAuthorized || epoch != takeoverPlaybackEpoch) false
            else {
                val active = audioManager.isMusicActive
                paused = observeTakeoverPlayback(active, readback = true)
                if (!takeoverPlaybackAuthorized) false
                else {
                    if (!active) sendPlay(replayWhenPaused = replayWhenPaused, force = true)
                    true
                }
            }
        }
        if (paused) notifyPlaybackPaused()
        return current
    }

    fun start() {
        if (started) return
        started = true
        try {
            audioManager.registerAudioPlaybackCallback(cb, main)
            lastKnownIsMusicActive = audioManager.isMusicActive
            lastObservedIsMusicActive = lastKnownIsMusicActive
            playbackDebounce.reset()
            Log.i(TAG, "MediaController started")
        } catch (t: Throwable) {
            Log.w(TAG, "register callback", t)
            started = false
        }
    }

    fun stop() {
        resetPlayerObservation()
        clearEarPause()
        cancelTakeoverReplay()
        if (!started) return
        started = false
        try {
            audioManager.unregisterAudioPlaybackCallback(cb)
        } catch (_: Throwable) {
        }
        main.removeCallbacks(clearPausedForOtherDevice)
        main.removeCallbacks(clearRecentlyLost)
        pausedWhileTakingOver = false
    }

    /** A disabled ear feature or a different control session owns no old resume permission. */
    @Synchronized
    fun clearEarPause() {
        iPausedTheMedia = false
        val saved = earPause
        earPause = null
        saved?.let { earControl.cancel(it.token, it.address) }
    }

    /** Turning multipoint off must not stop observing the user's ear-pause continuation. */
    fun clearMultipointState() {
        resetPlayerObservation()
        cancelTakeoverReplay()
        musicReclaimNotBeforeMs = 0L
        pausedForOtherDevice = false
        recentlyLostOwnership = false
        main.removeCallbacks(clearPausedForOtherDevice)
        main.removeCallbacks(clearRecentlyLost)
    }

    /** A disconnected/replaced control session cannot retry its delayed playback. */
    @Synchronized
    fun cancelTakeoverReplay() {
        // Completing a return does not stop the active players. Their next callback
        // may be the pause itself. Only a session change clears the whole snapshot.
        missingPlayer = null
        takeoverPlayer = null
        cancelMusicReclaim()
        lastSelfActionWasStemPlay = false
        lastPlayWithReplay = false
        pausedWhileTakingOver = false
        takeoverPlaybackAuthorized = false
        takeoverPlaybackStarted = false
        takeoverPlaybackEpoch++
    }

    /**
     * LibrePods ownership lost path.
     *
     * @param pause 只在**确认对端在放**时为 true；没有音频源证据就只让出、不按暂停
     *   （connection-review M1：以前无条件 sendPause，会把本机正在放的音乐按掉）。
     */
    @JvmOverloads
    fun onYieldedToPeer(pause: Boolean = true) {
        synchronized(this) {
            // Duplicate peer reports revoke old playback intent, but the outstanding pause
            // still needs its bounded readback when Android omits the inactive callback.
            cancelMusicReclaim(cancelPauseProbe = false)
            lastSelfActionWasStemPlay = false
            musicReclaimNotBeforeMs = SystemClock.uptimeMillis() + RECENTLY_LOST_MS + 1L
        }
        recentlyLostOwnership = true
        main.removeCallbacks(clearRecentlyLost)
        main.postDelayed(clearRecentlyLost, RECENTLY_LOST_MS)
        // Yield is not an in-flight takeover. The next genuine local playback must be
        // able to reclaim; the recent-loss/self-action windows suppress our own pause.
        pausedWhileTakingOver = false
        lastPlayWithReplay = false
        if (pause) {
            pausedForOtherDevice = sendPause(force = true)
        } else {
            // 没暂停就别说「已为对端暂停」：状态位也要如实。
            pausedForOtherDevice = false
        }
        userPlayedTheMedia = false
        clearEarPause()
    }

    /**
     * 同一连接仍已让出时的重复报告仍然是**当前没有所有权的新证据**：
     * 旧让出之前存下的那次播放必须作废，静默窗也要从这一拍重新起算。
     * 与 [onYieldedToPeer] 的差别是这里不重发暂停键、不动暂停旗标。
     */
    @Synchronized
    fun onYieldedAgain() {
        cancelMusicReclaim(cancelPauseProbe = false)
        lastSelfActionWasStemPlay = false
        musicReclaimNotBeforeMs = SystemClock.uptimeMillis() + RECENTLY_LOST_MS + 1L
    }

    /** A current host owns the exact player and confirms its pause before granting resume. */
    @JvmOverloads
    fun pauseIfPlaying(resumeOnWear: Boolean = true): Boolean {
        // Session callback is outside our monitor, matching the session -> media lock order.
        val address = earPlaybackTarget?.invoke() ?: return false
        val request = synchronized(this) {
            val blocked = isCommunicationBlocked()
            if (blocked || !isMusicActive()) {
                Log.d(TAG, "ear=pause_skipped reason=" + if (blocked) "call" else "inactive")
                clearEarPause()
                return false
            }
            clearEarPause()
            cancelTakeoverReplay()
            userPlayedTheMedia = false
            lastSelfActionWasPlay = false
            lastSelfActionWasStemPlay = false
            lastSelfActionAt = SystemClock.uptimeMillis()
            EarPause(java.util.UUID.randomUUID().toString(), address, resumeOnWear).also { earPause = it }
        }
        observeRequestedPause()
        earControl.pause(request.token, address) { accepted ->
            val resume = synchronized(this) {
                if (earPause !== request) return@synchronized false
                if (!accepted || isCommunicationBlocked()) {
                    Log.d(TAG, "ear=pause_denied reason=" + if (!accepted) "no_confirmation" else "call")
                    clearEarPause()
                    return@synchronized false
                }
                request.confirmed = true
                iPausedTheMedia = request.resumeOnWear
                if (!request.resumeOnWear) {
                    Log.d(TAG, "ear=cancel reason=both_out")
                    clearEarPause()
                    return@synchronized false
                }
                // Capture a real stop even if Android coalesces the subsequent stop/start
                // callbacks. If the track is still active, leave the existing probes armed.
                if (runCatching { audioManager.isMusicActive }.getOrNull() == false) {
                    request.observedStopped = true
                    lastObservedIsMusicActive = false
                }
                request.resumeRequested
            }
            if (resume) playIfWePaused()
        }
        notifyPlaybackPaused()
        return true
    }

    fun playIfWePaused() {
        val target = earPlaybackTarget?.invoke()
        synchronized(this) {
            val saved = earPause ?: run {
                Log.d(TAG, "ear=resume_skipped reason=no_pause")
                return
            }
            val reason = when {
                isCommunicationBlocked() -> "call"
                !saved.address.equals(target, true) -> "target_changed"
                !saved.resumeOnWear -> "both_out"
                else -> null
            }
            if (reason != null) {
                Log.d(TAG, "ear=resume_skipped reason=$reason")
                clearEarPause()
                return
            }
            if (!saved.confirmed) {
                Log.d(TAG, "ear=resume_pending reason=await_pause")
                saved.resumeRequested = true
                return
            }
            // Consume before sending. The host rechecks player, route and every revocation.
            earPause = null
            iPausedTheMedia = false
            userPlayedTheMedia = false
            lastSelfActionWasPlay = true
            lastSelfActionWasStemPlay = false
            lastSelfActionAt = SystemClock.uptimeMillis()
            earControl.resume(saved.token, saved.address)
        }
    }

    fun sendPlayPause() {
        if (audioManager.isMusicActive) sendPause(force = true)
        else {
            val resumed = synchronized(this) {
                // The stem's live inactive reading also repairs a coalesced/missing pause
                // callback. Keep the real edge rather than the last active callback baseline.
                lastKnownIsMusicActive = false
                lastObservedIsMusicActive = false
                // This explicit Continue has a live inactive reading even before the reply.
                val resumed = iPausedTheMedia || earPause != null
                clearEarPause()
                resumed
            }
            // A stem press is an explicit Continue, even though its ensuing framework
            // callback will correctly be classified as our own MEDIA_PLAY key.
            if (resumed) notifyUserResumedAfterEarPause()
            dispatchPlay(replayWhenPaused = false, force = true, fromStem = true)
        }
    }

    fun playPause() = sendPlayPause()

    fun nextTrack() { clearEarPause(); dispatch(KeyEvent.KEYCODE_MEDIA_NEXT) }
    fun previousTrack() { clearEarPause(); dispatch(KeyEvent.KEYCODE_MEDIA_PREVIOUS) }

    fun isMusicActive(): Boolean = try {
        audioManager.isMusicActive
    } catch (_: Throwable) {
        false
    }

    /** A positive call observation is separate from an unavailable mode query. */
    fun isCommunicationActive(): Boolean = communicationActiveOrNull() == true

    internal fun communicationActiveOrNull(): Boolean? =
        me.hyperpods.bridge.utils.CommunicationAudio.active(audioManager)

    /** Automatic media requires a positively observed normal audio mode. */
    internal fun isCommunicationBlocked(): Boolean = communicationActiveOrNull() != false

    /**
     * 只读镜像：给 [StateDigest] 的一行状态日志用。
     *
     * ⚠ 不回调进 [ProtocolSession]（锁顺序约定：媒体监视器内不回调会话）。
     * 只读字段，不改变任何行为。
     */
    @Synchronized
    internal fun mediaState(): MediaState {
        val now = SystemClock.uptimeMillis()
        return MediaState(
            musicActive = isMusicActive(),
            lastKnownActive = lastKnownIsMusicActive,
            pausedForOtherDevice = pausedForOtherDevice,
            recentlyLostOwnership = recentlyLostOwnership,
            pausedWhileTakingOver = pausedWhileTakingOver,
            pendingReclaim = pendingMusicReclaim != null,
            notBeforeInMs = (musicReclaimNotBeforeMs - now).coerceAtLeast(0L),
            deadlineInMs = (musicReclaimDeadlineMs - now).coerceAtLeast(0L),
        )
    }

    fun sendPause(force: Boolean = false, resumeOnWear: Boolean = false): Boolean {
        if (resumeOnWear) return pauseIfPlaying(true)
        val sent = synchronized(this) {
            val active = audioManager.isMusicActive
            Log.d(
                TAG,
                "sendPause force=$force active=$active userPlayed=$userPlayedTheMedia ear=$resumeOnWear"
            )
            cancelTakeoverReplay()
            clearEarPause()
            if (!PauseGate.shouldPause(active, userPlayedTheMedia, force)) false
            else {
                // Android can coalesce the pause and Continue callbacks. Anchor the expected
                // pause here so the next non-self active report still releases our pause token.
                lastObservedIsMusicActive = false
                userPlayedTheMedia = false
                lastSelfActionWasPlay = false
                lastSelfActionWasStemPlay = false
                lastSelfActionAt = SystemClock.uptimeMillis()
                dispatch(KeyEvent.KEYCODE_MEDIA_PAUSE)
                // 2026-10-27（OI-K165）：暂停键发出后开始补读真实播放态。真机上出现过
                // "暂停生效了、回调没到"，基线永久停在 true，之后真实播放不再被认作上升沿。
                // 只在已 start（真实生命周期、Handler 可用）时预约；夹具用 allocateInstance
                // 绕过构造器时 started=false —— 那里不允许碰 Handler。
                observeRequestedPause()
                true
            }
        }
        // Also revoke an in-flight takeover whose first delayed play has not run yet.
        notifyPlaybackPaused()
        return sent
    }

    /** A host MediaController pause uses the same readback, without sending a media key.
     * Called when requesting the pause; acknowledgements must never restart this window.
     */
    @Synchronized
    internal fun observeRequestedPause() {
        if (!started || isCommunicationBlocked()) return
        pauseProbesLeft = PAUSE_VERIFY_PROBES - 1
        main.removeCallbacks(probePauseEffect)
        pauseProbePending = true
        main.postDelayed(probePauseEffect, PAUSE_VERIFY_INTERVAL_MS)
    }

    @Synchronized
    internal fun cancelPauseObservation() {
        pauseProbesLeft = 0
        if (!pauseProbePending) return
        pauseProbePending = false
        main.removeCallbacks(probePauseEffect)
    }

    @Synchronized
    fun sendPlay(replayWhenPaused: Boolean = false, force: Boolean = false) {
        dispatchPlay(replayWhenPaused, force, fromStem = false)
    }

    @Synchronized
    private fun dispatchPlay(replayWhenPaused: Boolean, force: Boolean, fromStem: Boolean) {
        Log.d(TAG, "sendPlay replay=$replayWhenPaused force=$force stem=$fromStem iPaused=$iPausedTheMedia")
        if (replayWhenPaused) {
            if (!takeoverPlaybackAuthorized) beginTakeoverPlayback()
            if (audioManager.isMusicActive) takeoverPlaybackStarted = true
            lastPlayWithReplay = !takeoverPlaybackStarted
            lastPlayTime = SystemClock.uptimeMillis()
        }
        if (iPausedTheMedia || force) {
            // Consume before dispatch. A synchronous player callback must not leave this
            // token reusable when another bud later enters the ear.
            clearEarPause()
            userPlayedTheMedia = false
            lastSelfActionWasPlay = true
            lastSelfActionWasStemPlay = fromStem
            lastSelfActionAt = SystemClock.uptimeMillis()
            dispatch(KeyEvent.KEYCODE_MEDIA_PLAY)
        }
        if (pausedWhileTakingOver) {
            pausedWhileTakingOver = false
        }
    }

    /** Alias used by older call sites. */
    fun forcePlay() = sendPlay(force = true)

    private fun hasMusicOrMovie(configs: List<AudioPlaybackConfiguration>?): Boolean =
        if (configs.isNullOrEmpty()) isMusicActive() else configs.any(::isMediaPlayer)

    // The callback and live readback must both exclude notifications and navigation prompts.
    private fun isMediaPlayer(config: AudioPlaybackConfiguration): Boolean {
        val usage = try { config.audioAttributes?.usage } catch (_: RuntimeException) { null }
        return usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
    }

    private fun dispatch(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
    }

    companion object {
        private const val TAG = "HyperPods/Media"
        private const val SELF_ACTION_IGNORE_MS = 800L
        private const val PLAYBACK_DEBOUNCE_MS = 300L
        private const val PAUSED_FOR_OTHER_CLEAR_MS = 500L
        private const val RECENTLY_LOST_MS = 3000L
        private const val MUSIC_RECLAIM_MAX_AGE_MS = 5000L
        /** 暂停键发出后补读播放态的间隔 / 最多几拍（约 10 拍 × 300ms ≈ 3 秒，覆盖整个静默窗）。 */
        private const val PAUSE_VERIFY_INTERVAL_MS = 300L
        private const val PAUSE_VERIFY_PROBES = 10
    }
}
