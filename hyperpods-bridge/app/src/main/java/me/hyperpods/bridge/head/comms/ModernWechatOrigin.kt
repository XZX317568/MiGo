package me.hyperpods.bridge.head.comms

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal class ModernWechatOriginClaim(
    val handle: Long, val accountGeneration: Long, val accountUsername: String
) {
    override fun toString(): String = "ModernWechatOriginClaim"
}

internal interface ModernWechatOriginNative {
    fun claim(receiver: Any, token: Long): ModernWechatOriginClaim?
    fun finish(receiver: Any, token: Long, handle: Long, bound: Boolean): Boolean
}

internal object ModernWechatOriginApi : ModernWechatOriginNative {
    @JvmStatic external fun nClaim(receiver: Any, token: Long,
        claimClass: Class<ModernWechatOriginClaim>): ModernWechatOriginClaim?
    @JvmStatic external fun nFinish(receiver: Any, token: Long, handle: Long, bound: Boolean): Boolean
    override fun claim(receiver: Any, token: Long) =
        nClaim(receiver, token, ModernWechatOriginClaim::class.java)
    override fun finish(receiver: Any, token: Long, handle: Long, bound: Boolean) =
        nFinish(receiver, token, handle, bound)
}

/** Scalars validate the captured object; they are never used to find an object. */
internal class ModernWechatOriginCall(
    val token: Long, val member: Int, val type: Int, val room: Long, val key: Long,
    val caller: String, val subcall: Boolean, val muted: Boolean
) {
    override fun toString(): String = "ModernWechatOriginCall"
    companion object {
        fun parse(args: Array<out Any?>): ModernWechatOriginCall? = runCatching {
            if (args.size != 9 || args[6] !is Array<*>) return@runCatching null
            val caller = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(args[5] as ByteArray)).toString()
            ModernWechatOriginCall(args[0] as Long, args[1] as Int, args[2] as Int,
                args[3] as Long, args[4] as Long, caller, args[7] as Boolean, args[8] as Boolean)
        }.getOrNull()
    }
}

internal interface ModernWechatOriginLinks {
    fun invitationMatches(invitation: Any, call: ModernWechatOriginCall): Boolean
    /** Reads the actual B argument, never a static/current-core getter. */
    fun coreFromRender(renderer: Any, listener: Any, invitation: Any): Any?
}

internal class ReflectiveModernWechatOriginLinks(loader: ClassLoader) : ModernWechatOriginLinks {
    private val core = loader.loadClass("vs5.w0")
    private val invitation = loader.loadClass("vs5.g")
    private val listener = loader.loadClass("vs5.b0")
    private val renders = setOf(loader.loadClass("nt5.c0"), loader.loadClass("nt5.d0"))
    private val invitationFields = listOf("a", "b", "c", "d", "e").map {
        invitation.getDeclaredField(it).apply { isAccessible = true }
    }
    private val roomTypeValue = loader.loadClass("fv4.t").getDeclaredField("d").apply { isAccessible = true }
    private val owner = listener.getDeclaredField("b").apply {
        require(java.lang.reflect.Modifier.isFinal(modifiers)); isAccessible = true
    }
    private val assigned = listener.getDeclaredField("a").apply { isAccessible = true }
    private val coreListener = core.getDeclaredField("H").apply { isAccessible = true }
    private val coreRenderer = core.getDeclaredField("p").apply { isAccessible = true }
    private val coreInvitation = core.getDeclaredField("L").apply { isAccessible = true }

    override fun invitationMatches(invitation: Any, call: ModernWechatOriginCall): Boolean = runCatching {
        invitation.javaClass == this.invitation &&
            invitationFields[0].getInt(invitation) == call.member &&
            roomTypeValue.getInt(invitationFields[1].get(invitation)) == call.type &&
            invitationFields[2].getLong(invitation) == call.room &&
            invitationFields[3].getLong(invitation) == call.key &&
            invitationFields[4].get(invitation) == call.caller
    }.getOrDefault(false)

    override fun coreFromRender(renderer: Any, listener: Any, invitation: Any): Any? = runCatching {
        if (listener.javaClass != this.listener || renderer.javaClass !in renders) return@runCatching null
        val captured = owner.get(listener) ?: return@runCatching null
        captured.takeIf { it.javaClass == core && assigned.get(listener) === it &&
            coreListener.get(it) === listener && coreRenderer.get(it) === renderer &&
            coreInvitation.get(it) === invitation }
    }.getOrNull()
}

/** Only synchronous frames; no work is posted and no process-global identity lookup exists. */
internal class ModernWechatOriginTracker(
    private val native: ModernWechatOriginNative,
    private val links: ModernWechatOriginLinks,
    private val bind: (ModernWechatOriginClaim, ModernWechatOriginCall, Any, Any) -> Boolean,
    private val retire: (Long) -> Unit
) {
    internal class Frame internal constructor(
        internal val previous: Frame?, internal val receiver: Any,
        internal val call: ModernWechatOriginCall?, internal val claim: ModernWechatOriginClaim?
    ) {
        internal var invitation: Any? = null
        internal var renderer: Any? = null
        internal var listener: Any? = null
        internal var core: Any? = null
        internal var failed = false
        internal var ended = false
    }
    private val current = ThreadLocal<Frame?>()
    @Volatile private var closed = false

    fun enter(receiver: Any, args: Array<out Any?>): Frame {
        val call = ModernWechatOriginCall.parse(args)
        val claim = if (!closed && call?.subcall == true && !call.muted)
            runCatching { native.claim(receiver, call.token) }.getOrNull() else null
        return Frame(current.get(), receiver, call, claim).also { current.set(it) }
    }

    fun constructed(invitation: Any, threw: Boolean) {
        val frame = current.get() ?: return
        if (frame.claim == null || frame.call == null || frame.failed || frame.ended) return
        if (closed || threw || frame.invitation != null || frame.renderer != null ||
            !links.invitationMatches(invitation, frame.call)) frame.failed = true
        else frame.invitation = invitation
    }

    fun rendered(renderer: Any, listener: Any, threw: Boolean) {
        val frame = current.get() ?: return
        if (frame.claim == null || frame.failed || frame.ended) return
        val invitation = frame.invitation
        if (closed || threw || invitation == null || frame.renderer != null) {
            frame.failed = true
            return
        }
        val core = links.coreFromRender(renderer, listener, invitation)
        if (core == null) frame.failed = true else {
            frame.core = core
            frame.renderer = renderer
            frame.listener = listener
        }
    }

    fun leave(frame: Frame, threw: Boolean) {
        if (frame.ended) return
        frame.ended = true
        val top = current.get()
        if (top !== frame) {
            frame.failed = true
            // Poison any open nested frame rather than repairing it into an outer origin.
            var nested = top
            while (nested != null && nested !== frame) {
                nested.failed = true
                nested = nested.previous
            }
        }
        val claim = frame.claim ?: run {
            if (top === frame) restore(frame.previous)
            return
        }
        var bound = false
        try {
            val call = frame.call
            val invitation = frame.invitation
            val core = frame.core
            val renderer = frame.renderer
            val listener = frame.listener
            if (!closed && !threw && !frame.failed && top === frame &&
                claim.handle != 0L && claim.accountUsername.isNotEmpty() && call != null &&
                invitation != null && core != null && renderer != null && listener != null &&
                links.invitationMatches(invitation, call) &&
                links.coreFromRender(renderer, listener, invitation) === core) {
                bound = bind(claim, call, core, invitation)
            }
        } catch (_: Throwable) {
            bound = false
        } finally {
            val accepted = runCatching {
                native.finish(frame.receiver, frame.call!!.token, claim.handle, bound)
            }.getOrDefault(false)
            if (!bound || !accepted) runCatching { retire(claim.handle) }
            if (top === frame) restore(frame.previous)
        }
    }

    private fun restore(previous: Frame?) {
        var active = previous
        while (active?.ended == true) active = active.previous
        if (active == null) current.remove() else current.set(active)
    }

    fun close() { closed = true }
}
