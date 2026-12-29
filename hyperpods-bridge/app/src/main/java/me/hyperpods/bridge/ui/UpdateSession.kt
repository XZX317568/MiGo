package me.hyperpods.bridge.ui

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import me.hyperpods.bridge.BuildConfig
import java.util.concurrent.Executor
import java.util.concurrent.Executors

internal enum class UpdatePhase { IDLE, CHECKING, EMPTY, CURRENT, AVAILABLE, FAILED }

internal data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val release: UpdateRelease? = null,
    val issue: UpdateIssue? = null,
)

internal fun UpdateClient.checkRelease(): UpdateState {
    val release = latest() ?: return UpdateState(UpdatePhase.EMPTY)
    return when {
        UpdateReleases.compare(release.tag, BuildConfig.VERSION_NAME) <= 0 -> UpdateState(UpdatePhase.CURRENT, release)
        release.unavailable != null -> UpdateState(UpdatePhase.FAILED, release, release.unavailable)
        else -> UpdateState(UpdatePhase.AVAILABLE, release)
    }
}

/** One explicit check at a time, shared across sheet recreation. Never reads staged files. */
internal class UpdateSession(
    private val io: Executor = Executors.newSingleThreadExecutor(),
    private val client: () -> UpdateClient = { UpdateClient() },
) {
    companion object {
        private var instance: UpdateSession? = null
        fun get(): UpdateSession = instance ?: UpdateSession().also { instance = it }
    }

    private val main = Handler(Looper.getMainLooper())
    private val live = MutableLiveData(UpdateState())
    val state: LiveData<UpdateState> get() = live
    val current get() = checkNotNull(live.value)

    fun check() {
        if (BuildConfig.APPLICATION_ID.endsWith(".preview") || current.phase == UpdatePhase.CHECKING) return
        live.value = UpdateState(UpdatePhase.CHECKING)
        io.execute {
            val result = try {
                client().checkRelease()
            } catch (e: Exception) {
                UpdateState(UpdatePhase.FAILED, issue = (e as? UpdateFailure)?.issue ?: UpdateIssue.NETWORK)
            }
            main.post { live.value = result }
        }
    }
}
