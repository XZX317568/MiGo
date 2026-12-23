package me.hyperpods.bridge.xposed

import android.content.Intent
import android.os.SystemClock
import java.util.UUID

/** A real lid opening may show battery without granting permission to take audio. */
internal object LidSheetPresentation {
    private const val EXTRA = "hyperpods.lidPresentationToken"
    /** Only a cryptographically verified opening may be displayed over media playback. */
    data class Grant(val verified: Boolean)
    private val scope = ThreadLocal<Grant>()
    private var token: String? = null
    private var pending: Grant? = null
    private var until = 0L

    fun active(): Boolean = scope.get() != null
    fun verified(): Boolean = scope.get()?.verified == true

    @JvmOverloads
    fun <T> withOpening(verified: Boolean = false, block: () -> T): T {
        val previous = scope.get()
        scope.set(Grant(verified))
        try { return block() } finally {
            if (previous == null) scope.remove() else scope.set(previous)
        }
    }

    /** Service -> Activity crosses a parcel boundary, so the grant follows this launch only. */
    @Synchronized fun authorizeLaunch(intent: Intent) {
        val grant = scope.get() ?: return
        token = UUID.randomUUID().toString()
        pending = grant
        until = SystemClock.elapsedRealtime() + 5_000L
        intent.putExtra(EXTRA, token)
    }

    @Synchronized fun consume(intent: Intent?): Grant? {
        val value = intent?.getStringExtra(EXTRA) ?: return null
        if (value != token || SystemClock.elapsedRealtime() > until) return null
        val grant = pending
        token = null
        pending = null
        until = 0L
        return grant
    }
}
