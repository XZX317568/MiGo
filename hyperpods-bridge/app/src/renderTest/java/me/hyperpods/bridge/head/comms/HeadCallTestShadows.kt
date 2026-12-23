package me.hyperpods.bridge.head.comms

import android.os.Process
import android.telecom.TelecomManager
import me.hyperpods.bridge.head.comms.HeadCallTestState.Target
import me.hyperpods.bridge.protocol.VoiceAssistantLauncher
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowTelecomManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Permission suites share these shadows because Robolectric can retain a singleton's shadow.
 * Unqualified AppOp commands resolve to the foreground user, as Android's shell does.
 */
object HeadCallTestState {
    @Volatile var mode = "default"
    @Volatile var exposePermission = true
    val commands = mutableListOf<String>()
    @Volatile var grantEntered: CountDownLatch? = null
    @Volatile var releaseGrant: CountDownLatch? = null
    @Volatile var failNextRead = false
    data class Target(val userId: Int, val packageName: String)
    @Volatile var foregroundUser = 0
    @Volatile var targetModes: MutableMap<Target, String>? = null
    @Volatile var foregroundAfterRead: Int? = null

    fun resetUserScope() {
        foregroundUser = 0
        targetModes = null
        foregroundAfterRead = null
    }

    fun modeOf(target: Target): String = targetModes?.getValue(target) ?: mode

    fun setMode(target: Target, value: String) {
        val scoped = targetModes
        if (scoped == null) mode = value else {
            check(target in scoped) { "Unknown AppOp target: $target" }
            scoped[target] = value
        }
    }
}

@Implements(value = VoiceAssistantLauncher::class, isInAndroidSdk = false)
class HeadCallTestRoot {
    @Implementation fun suExec(command: String): String = with(HeadCallTestState) {
        commands += command
        val parts = command.split(' ')
        check(parts.size in 5..8 && parts[0] == "cmd" && parts[1] == "appops") {
            "Unexpected test command: $command"
        }
        val explicitUser = parts[3] == "--user"
        val packageIndex = if (explicitUser) 5 else 3
        val userId = if (explicitUser) parts[4].toInt() else foregroundUser
        check(userId >= 0 && parts[packageIndex + 1] == "MANAGE_ONGOING_CALLS") {
            "Unexpected AppOp target: $command"
        }
        val target = Target(userId, parts[packageIndex])
        when (parts[2]) {
            "get" -> {
                check(parts.size == packageIndex + 2)
                if (failNextRead) {
                    failNextRead = false
                    error("Test-only read failure")
                }
                val result = "code=0\nMANAGE_ONGOING_CALLS: ${modeOf(target)}"
                foregroundAfterRead?.let {
                    foregroundUser = it
                    foregroundAfterRead = null
                }
                result
            }
            "set" -> {
                check(parts.size == packageIndex + 3 && parts.last() in HeadAppOpMode.valid)
                if (parts.last() == "allow") {
                    grantEntered?.countDown()
                    check(releaseGrant?.await(5, TimeUnit.SECONDS) != false)
                }
                setMode(target, parts.last())
                "code=0\n"
            }
            else -> error("Unexpected test command: $command")
        }
    }
}

@Implements(TelecomManager::class)
class HeadCallTestTelecom : ShadowTelecomManager() {
    @Implementation fun hasManageOngoingCallsPermission(): Boolean = with(HeadCallTestState) {
        exposePermission && modeOf(Target(Process.myUid() / 100_000,
            RuntimeEnvironment.getApplication().packageName)) == "allow"
    }
}
