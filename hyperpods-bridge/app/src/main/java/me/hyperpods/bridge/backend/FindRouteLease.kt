package me.hyperpods.bridge.backend

import java.util.UUID
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.IAirPodsControl

/**
 * Temporary, revocable A2DP active-output lease for Find AirPods playback.
 * When earbuds are out of ear, WearAudioRouting releases A2DP active output to the phone;
 * requesting this lease temporarily restores A2DP active output without creating a manual override.
 */
data class FindRouteLease(
    val address: String, val sessionId: Long, val id: UUID, val action: Action
) {
    enum class Action { ACQUIRE, RENEW, RELEASE }
}

/** Keep the original binder and physical session even after a reconnect or a window change. */
internal class FindRouteHandle private constructor(
    private val control: IAirPodsControl, private val lease: FindRouteLease
) {
    private fun send(action: FindRouteLease.Action) = runCatching {
        control.setExtendedConfigJson(FindRouteLeaseCodec.encode(lease.copy(action = action))) == AirPodsResult.OK
    }.getOrDefault(false)

    fun renew() = send(FindRouteLease.Action.RENEW)
    fun release() = send(FindRouteLease.Action.RELEASE)

    companion object {
        fun acquire(control: IAirPodsControl, address: String, sessionId: Long): FindRouteHandle? {
            val lease = FindRouteLease(address.trim(), sessionId, UUID.randomUUID(), FindRouteLease.Action.ACQUIRE)
            return FindRouteHandle(control, lease).takeIf { it.send(lease.action) }
        }
    }
}

/** Serialize ownership checks with publication across concurrent binder calls. */
internal class FindRouteOwner {
    private var owner: FindRouteLease? = null

    @Synchronized fun apply(lease: FindRouteLease, publish: () -> Boolean): Boolean {
        if (lease.action != FindRouteLease.Action.ACQUIRE &&
            owner != lease.copy(action = FindRouteLease.Action.ACQUIRE)) return false
        if (!publish()) return false
        when (lease.action) {
            FindRouteLease.Action.ACQUIRE -> owner = lease
            FindRouteLease.Action.RENEW -> Unit
            FindRouteLease.Action.RELEASE -> owner = null
        }
        return true
    }
}

object FindRouteLeaseCodec {
    private const val SCHEMA = "hyperpods.find-route.v2"

    sealed interface Decoded {
        data class Lease(val value: FindRouteLease) : Decoded
        data object Unsupported : Decoded
        data object Invalid : Decoded
    }

    fun encode(lease: FindRouteLease): String =
        ScopedEditJson.envelope(SCHEMA, lease.address, lease.sessionId)
            .put("id", lease.id.toString()).put("action", lease.action.name).toString()

    fun decode(json: String): Decoded =
        ScopedEditJson.decode<Decoded>(json, SCHEMA, Decoded.Invalid, Decoded.Unsupported) { obj, address, session ->
            ScopedEditJson.requireFields(obj, "id", "action")
            val id = UUID.fromString(obj.get("id") as String)
            val action = FindRouteLease.Action.valueOf(obj.get("action") as String)
            Decoded.Lease(FindRouteLease(address, session, id, action))
        }
}
