package me.hyperpods.bridge.head.comms

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Process
import android.telecom.TelecomManager
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import me.hyperpods.bridge.protocol.VoiceAssistantLauncher
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Root setup is explicitly invoked by the feature setup flow, never by an exported component. */
object HeadCallPermission {
    data class Status(val permissionGranted: Boolean, val serviceBound: Boolean, val reason: String)
    private val worker = Executors.newSingleThreadExecutor()
    private class Preparation(val app: Context) {
        val callbacks = mutableListOf<(Status) -> Unit>()
    }
    private val workLock = Any()
    private var pendingPreparation: Preparation? = null
    private const val PREFS = "head_calls_permission_private"
    private const val ORIGINAL = "original_mode"
    private const val OP = "MANAGE_ONGOING_CALLS"
    // Android UserHandle.PER_USER_RANGE; shell USER_CURRENT can be another profile.
    private const val UID_USER_RANGE = 100_000
    internal data class RestoreState(val inProgress: Boolean = false, val result: Boolean? = null)
    private val restoreCount = AtomicInteger()
    private val restoreUpdates = MutableLiveData(RestoreState())
    internal val restoreState: LiveData<RestoreState> = restoreUpdates
    internal val isRestoring: Boolean get() = restoreCount.get() > 0

    fun hasPendingRestore(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(ORIGINAL)

    fun status(context: Context): Status {
        val granted = Build.VERSION.SDK_INT >= 31 && runCatching {
            context.getSystemService(TelecomManager::class.java)?.hasManageOngoingCallsPermission() == true
        }.getOrDefault(false)
        val bound = HeadCommunicationHub.inCallServiceConnected
        val reason = when {
            Build.VERSION.SDK_INT < 31 -> "系统版本不支持非拨号器通话管理"
            !granted -> "通话管理权限尚未就绪"
            !bound -> "权限已就绪，等待系统绑定通话服务"
            else -> "通话服务已就绪"
        }
        return Status(granted, bound, reason)
    }

    fun prepare(context: Context, callback: (Status) -> Unit) {
        val app = context.applicationContext
        synchronized(workLock) {
            pendingPreparation?.takeIf { it.app === app }?.let {
                it.callbacks += callback
                return
            }
            val preparation = Preparation(app).apply { callbacks += callback }
            pendingPreparation = preparation
            worker.execute {
                val result = runCatching { prepareBlocking(app) }.getOrElse {
                    status(app).copy(reason = "通话权限检查未完成，请重试")
                }
                val callbacks = synchronized(workLock) {
                    if (pendingPreparation === preparation) pendingPreparation = null
                    preparation.callbacks.toList()
                }
                HeadCommunicationHub.onMain {
                    // A new successful grant supersedes the last failed recovery attempt.
                    // Keep any currently queued recovery visible until its own completion.
                    if (result.permissionGranted) restoreUpdates.value = RestoreState(inProgress = isRestoring)
                    callbacks.forEach { it(result) }
                }
            }
        }
    }

    private fun prepareBlocking(context: Context): Status {
        val existing = status(context)
        if (existing.permissionGranted || Build.VERSION.SDK_INT < 31) return existing
        val pkg = context.packageName
        if (!pkg.matches(Regex("[A-Za-z0-9_.]+"))) return existing.copy(reason = "应用标识无效")
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val target = appOpTarget(pkg)
        val previous = readMode(target) ?: return existing.copy(reason = "无法读取原通话权限状态；未更改权限")
        val original = prefs.getString(ORIGINAL, null)
        // A later external policy becomes the baseline for this explicit grant. If our
        // allow is still active, keep its original baseline while Telecom catches up.
        if (original == null || previous != "allow") {
            if (!prefs.edit().putString(ORIGINAL, previous).commit()) {
                // commit() updates RAM before disk: a retry must not trust a failed save.
                prefs.edit().apply {
                    if (original == null) remove(ORIGINAL) else putString(ORIGINAL, original)
                }.commit()
                return existing.copy(reason = "无法保存权限恢复记录；未更改权限")
            }
        }
        val result = VoiceAssistantLauncher.suExec("cmd appops set $target $OP allow")
        val actual = status(context)
        return if (result.startsWith("code=0\n") && actual.permissionGranted) actual
        else actual.copy(reason = "Root 配置未取得实际通话权限；请查看 Root 授权状态")
    }

    /** Restores only this feature's AppOp. Does not change the default dialer. */
    fun restore(context: Context, callback: (Boolean) -> Unit) {
        val app = context.applicationContext
        restoreCount.incrementAndGet()
        HeadCommunicationHub.onMain { restoreUpdates.value = RestoreState(inProgress = isRestoring) }
        synchronized(workLock) {
            // A later explicit setup must run after this recovery, not join the older grant.
            pendingPreparation = null
            worker.execute {
                val restored = runCatching { restoreBlocking(app) }.getOrDefault(false)
                restoreCount.decrementAndGet()
                HeadCommunicationHub.onMain {
                    restoreUpdates.value = RestoreState(isRestoring, restored)
                    callback(restored)
                }
            }
        }
    }

    private fun restoreBlocking(app: Context): Boolean {
        val settings = me.hyperpods.bridge.head.HeadSettings(app)
        if (!HeadCallRecoveryPolicy.mayRestore(true, settings.enabled, settings.calls)) return false
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val original = prefs.getString(ORIGINAL, null)
        val pkg = app.packageName
        return when {
            original == null -> true
            original !in HeadAppOpMode.valid || !pkg.matches(Regex("[A-Za-z0-9_.]+")) -> false
            else -> {
                val target = appOpTarget(pkg)
                val current = readMode(target)
                when {
                    current == null -> false
                    // A later external policy takes ownership; discard our stale restoration claim.
                    current != "allow" && current != original -> clearRecoveryRecord(prefs, original)
                    current == original -> clearRecoveryRecord(prefs, original)
                    else -> {
                        val result = VoiceAssistantLauncher.suExec("cmd appops set $target $OP $original")
                        result.startsWith("code=0\n") && readMode(target) == original && clearRecoveryRecord(prefs, original)
                    }
                }
            }
        }
    }

    private fun clearRecoveryRecord(prefs: SharedPreferences, original: String): Boolean {
        if (prefs.edit().remove(ORIGINAL).commit()) return true
        // Failed commits still change RAM. Keep the record so the offered retry can
        // read the current permission again and finish clearing the durable record.
        prefs.edit().putString(ORIGINAL, original).commit()
        return false
    }

    private fun appOpTarget(pkg: String): String =
        "--user ${Process.myUid() / UID_USER_RANGE} $pkg"

    private fun readMode(target: String): String? = HeadAppOpMode.parse(
        VoiceAssistantLauncher.suExec("cmd appops get $target $OP")
    )
}
