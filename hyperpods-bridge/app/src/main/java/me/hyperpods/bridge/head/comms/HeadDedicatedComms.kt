package me.hyperpods.bridge.head.comms

import android.content.Context
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Telephony
import me.hyperpods.bridge.head.HeadSettings
import me.hyperpods.bridge.head.HeadReplyAuthorization
import me.hyperpods.bridge.head.HeadReplyOrigin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** App-side registry. Raw account/session/address identities remain inside the owning application. */
internal object HeadDedicatedComms {
    private data class Connection(val id: String, val pkg: String, val host: IHeadCommsHost, val death: IBinder.DeathRecipient,
                                  @Volatile var capabilities: Int = 0, var configured: Boolean = false,
                                  var callGeneration: Long = 0, var messageGeneration: Long = 0, var pageGeneration: Long = 0,
                                  @Volatile var modernCallStatus: HeadModernCallStatus? = null) {
        fun generation(kind: Int) = if (kind == HeadCommsProtocol.CALL) callGeneration else messageGeneration
        fun retireAdmissions() { ++callGeneration; ++messageGeneration; ++pageGeneration }
    }
    private val connections = ConcurrentHashMap<String, Connection>()
    private val endpoints = ConcurrentHashMap<String, Endpoint>()
    private val admissionLock = Any()
    private val main = Handler(Looper.getMainLooper())
    private var context: Context? = null

    fun attach(app: Context) { context = app.applicationContext }
    fun register(app: Context, pkg: String, host: IHeadCommsHost): String {
        attach(app)
        val id = UUID.randomUUID().toString()
        val death = IBinder.DeathRecipient { disconnect(id) }
        val binder = host.asBinder()
        synchronized(admissionLock) { connections[id] = Connection(id, pkg, host, death) }
        runCatching { binder.linkToDeath(death, 0) }.onFailure {
            disconnect(id)
            throw it
        }
        if (!binder.isBinderAlive) {
            disconnect(id)
            throw android.os.DeadObjectException()
        }
        return id
    }
    fun checkCaller(app: Context, connection: String) {
        val owner = connections[connection] ?: throw SecurityException("Expired communications connection")
        HeadCommsProtocol.checkHost(app, owner.pkg)
    }
    fun refresh() = HeadCommunicationHub.onMain {
        val app = context ?: return@onMain
        connections.values.toList().forEach { connection ->
            configure(app, connection)
        }
        endpoints.values.filter { !it.allowed() }.toList().forEach { remove(it.connection.id, it.token) }
    }
    fun available(connectionId: String, target: String, kind: Int, requiresUnlock: Boolean) {
        val connection = connections[connectionId] ?: return
        if (target.length !in 1..100 || kind !in setOf(HeadCommsProtocol.CALL, HeadCommsProtocol.MESSAGE)) return
        val key = "$connectionId:$target"
        val generation = synchronized(admissionLock) {
            if (connections[connectionId] !== connection || endpoints.containsKey(key)) return
            connection.generation(kind)
        }
        val endpoint = Endpoint(connection, target, kind, requiresUnlock)
        // Settings and PackageManager reads may cross Binder; keep them outside the lock.
        if (!endpoint.allowed()) return
        synchronized(admissionLock) {
            if (connections[connectionId] !== connection || connection.generation(kind) != generation ||
                !endpoint.supportedBy(connection.capabilities) || endpoints.containsKey(key)) return
            endpoints[key] = endpoint
        }
        if (kind == HeadCommsProtocol.CALL) HeadCommunicationHub.offer(endpoint)
    }
    /** Registration cannot reverse-call the SMS main thread while its button waits on this Binder. */
    fun offerPageReply(connectionId: String, target: String, recipientLabel: String, simSlot: Int): Boolean {
        val connection = connections[connectionId] ?: return false
        if (connection.pkg != "com.android.mms" || target.length !in 1..100 ||
            !HeadCommsProtocol.validPageMetadata(recipientLabel, simSlot)) return false
        val key = "$connectionId:$target"
        val generation = synchronized(admissionLock) {
            if (connections[connectionId] !== connection || endpoints.containsKey(key)) return false
            connection.messageGeneration to connection.pageGeneration
        }
        val endpoint = Endpoint(connection, target, HeadCommsProtocol.MESSAGE, true,
            HeadReplyOrigin.AUTHENTICATED_PAGE, recipientLabel, simSlot)
        if (!endpoint.allowed()) return false
        synchronized(admissionLock) {
            if (connections[connectionId] !== connection ||
                generation != (connection.messageGeneration to connection.pageGeneration) ||
                !endpoint.supportedBy(connection.capabilities) || endpoints.containsKey(key)) return false
            endpoints[key] = endpoint
        }
        // Always post, even for an in-process test Binder, to preserve the real one-way handoff.
        main.post {
            if (endpoints[key] === endpoint && endpoint.isValid()) HeadCommunicationHub.offer(endpoint)
            else endpoint.cancelInteraction()
        }
        return true
    }
    fun remove(connection: String, token: String) = HeadCommunicationHub.onMain {
        endpoints.remove("$connection:$token")?.let {
            it.retirePreparation()
            it.closed = true
            HeadCommunicationHub.remove(it.id)
            if (it.kind == HeadTargetKind.MESSAGE && it.replyOrigin == HeadReplyOrigin.NOTIFICATION)
                HeadGestureNotificationListener.revokeDedicated(it.packageName, token)
        }
    }
    fun disconnect(id: String) {
        val (connection, retired) = synchronized(admissionLock) {
            val connection = connections.remove(id) ?: return
            connection.retireAdmissions()
            connection to endpoints.values.filter { it.connection === connection }.onEach { it.revoke() }
        }
        HeadCommunicationHub.onMain {
            runCatching { connection.host.asBinder().unlinkToDeath(connection.death, 0) }
            retired.forEach { remove(id, it.token) }
        }
    }
    fun clear() { connections.keys.toList().forEach(::disconnect) }
    fun message(pkg: String, token: String?): HeadInteractionTarget? = token?.let { value ->
        endpoints.values.singleOrNull { it.packageName == pkg && it.token == value && it.kind == HeadTargetKind.MESSAGE &&
            it.replyOrigin == HeadReplyOrigin.NOTIFICATION && !it.closed && it.allowed() }
    }
    fun connected(pkg: String): Boolean = connections.values.any { it.pkg == pkg && it.host.asBinder().isBinderAlive }
    fun capabilities(connection: String, installed: Int) {
        val host = connections[connection] ?: return
        val bits = installed and (HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_REPLY or
            HeadCommsProtocol.CAP_DEDICATED_REPLY or HeadCommsProtocol.CAP_ORDINARY_CALLS or HeadCommsProtocol.CAP_MODERN_CALLS or
            HeadCommsProtocol.CAP_PAGE_REPLY)
        val retired = synchronized(admissionLock) {
            if (connections[connection] !== host) return
            val lost = host.capabilities and bits.inv()
            if (lost and HeadCommsProtocol.CAP_CALLS != 0) ++host.callGeneration
            if (lost and HeadCommsProtocol.CAP_REPLY != 0) ++host.messageGeneration
            if (lost and HeadCommsProtocol.PAGE_REPLY_CAPABILITIES != 0) ++host.pageGeneration
            host.capabilities = bits
            // Include endpoints admitted before the loss; reject in-flight pre-loss checks.
            endpoints.values.filter { it.connection === host && !it.supportedBy(bits) }.onEach { it.revoke() }
        }
        HeadCommunicationHub.onMain {
            if (connections[connection] !== host) return@onMain
            // A late-loading adapter changes capabilities, not user settings. Reconfiguring the
            // host here would cancel every draft/call, including those owned by other adapters.
            if (!host.configured) context?.let { configure(it, host) }
            retired.forEach { it.cancelInteraction() }
            endpoints.values.filter { it.connection === host && !it.allowed() }.toList()
                .forEach { it.cancelInteraction() }
        }
    }
    private fun configure(app: Context, connection: Connection) {
        val settings = HeadSettings(app)
        val config = settings.read().apply {
            putInt(HeadCommsProtocol.PAGE_REPLY_CONTRACT, 1)
            putBoolean("messages_selected", connection.pkg in settings.apps &&
                (connection.pkg != "com.android.mms" || Telephony.Sms.getDefaultSmsPackage(app) == connection.pkg))
        }
        val retired = synchronized(admissionLock) {
            if (connections[connection.id] !== connection) return
            connection.retireAdmissions()
            endpoints.values.filter { it.connection === connection }.onEach { it.revoke() }
        }
        runCatching { connection.host.configure(config) }
            .onSuccess { connection.configured = true }.onFailure { disconnect(connection.id) }
        retired.forEach { it.cancelInteraction() }
    }
    fun hasCapability(pkg: String, capability: Int): Boolean = connections.values.any {
        it.pkg == pkg && it.host.asBinder().isBinderAlive && (it.capabilities and capability) == capability
    }
    fun modernCallState(connectionId: String, phase: Int, reason: Int) {
        synchronized(admissionLock) {
            val connection = connections[connectionId] ?: return
            require(connection.pkg == "com.tencent.mm") { "WeChat connection required" }
            connection.modernCallStatus = HeadModernCallStatus.advance(connection.modernCallStatus, phase, reason)
        }
    }
    private fun Connection.modernReady(): Boolean {
        val required = HeadCommsProtocol.CAP_CALLS or HeadCommsProtocol.CAP_MODERN_CALLS
        return modernCallStatus?.ready == true && capabilities and required == required
    }
    fun modernCallsReady(): Boolean = connections.values.any {
        it.pkg == "com.tencent.mm" && it.host.asBinder().isBinderAlive && it.modernReady()
    }
    fun modernCallStatus(): HeadModernCallStatus? {
        val hosts = connections.values.filter { it.pkg == "com.tencent.mm" && it.host.asBinder().isBinderAlive }
        return hosts.firstOrNull { it.modernReady() }?.modernCallStatus
            ?: hosts.mapNotNull { it.modernCallStatus }.maxByOrNull { it.phase }
    }

    private class Endpoint(val connection: Connection, val token: String, private val type: Int,
                           override val requiresUnlock: Boolean,
                           override val replyOrigin: HeadReplyOrigin = HeadReplyOrigin.NOTIFICATION,
                           private val recipientLabel: String = "",
                           override val simSlot: Int = -1) : HeadInteractionTarget {
        @Volatile var closed = false
        private var cancellationSent = false
        private val gate = HeadActionGate()
        private val preparation = HeadReplyPreparation()
        private var preparationTimeout: Runnable? = null
        fun retirePreparation() {
            preparation.cancel()
            preparationTimeout?.let(main::removeCallbacks)
            preparationTimeout = null
        }
        override val id = "dedicated:${connection.id}:$token"
        override val packageName = connection.pkg
        override val sourceLabel = when (packageName) { "com.tencent.mm" -> "微信"; "com.tencent.mobileqq" -> "QQ"; else -> "短信" }
        override val title = if (replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE) recipientLabel else "$sourceLabel 来电"
        override val body = ""
        override val kind = if (type == HeadCommsProtocol.CALL) HeadTargetKind.CALL else HeadTargetKind.MESSAGE
        override val canReply = kind == HeadTargetKind.MESSAGE
        private val requiredCapabilities = when {
            replyOrigin == HeadReplyOrigin.AUTHENTICATED_PAGE -> HeadCommsProtocol.PAGE_REPLY_CAPABILITIES
            kind == HeadTargetKind.CALL -> HeadCommsProtocol.CAP_CALLS
            else -> HeadCommsProtocol.CAP_REPLY
        }
        fun supportedBy(bits: Int) = bits and requiredCapabilities == requiredCapabilities
        fun revoke() {
            closed = true
            gate.invalidate()
            preparation.cancel()
        }
        fun allowed(): Boolean {
            val app = context ?: return false
            val settings = HeadSettings(app)
            return settings.enabled && HeadCommsProtocol.supported(app, packageName) &&
                supportedBy(connection.capabilities) &&
                (if (kind == HeadTargetKind.CALL) settings.calls else settings.notifications && packageName in settings.apps &&
                    (packageName != "com.android.mms" || Telephony.Sms.getDefaultSmsPackage(app) == packageName))
        }
        override fun isValid(): Boolean = !closed && gate.available() && allowed() &&
            connections[connection.id] === connection && runCatching { connection.host.isValid(token) }.getOrDefault(false)
        override fun prepareReply(callback: (HeadReplyAuthorization) -> Unit) = HeadCommunicationHub.onMain {
            if (kind != HeadTargetKind.MESSAGE || !isValid() || !preparation.begin()) {
                callback(HeadReplyAuthorization.EXPIRED); return@onMain
            }
            fun finish(value: HeadReplyAuthorization) {
                val authorization = if (value != HeadReplyAuthorization.ALLOWED || isValid()) value else HeadReplyAuthorization.EXPIRED
                if (!preparation.complete(authorization)) return
                preparationTimeout?.let(main::removeCallbacks)
                preparationTimeout = null
                callback(authorization)
                if (authorization != HeadReplyAuthorization.ALLOWED) cancelInteraction()
            }
            preparationTimeout = Runnable { finish(HeadReplyAuthorization.TIMEOUT) }
            main.postDelayed(preparationTimeout!!, 8_000L)
            val result = object : IHeadCommsAuthorization.Stub() {
                override fun completed(authorization: Int) {
                    val app = context ?: return
                    HeadCommsProtocol.checkHost(app, packageName)
                    HeadCommunicationHub.onMain { finish(HeadReplyAuthorization.fromWire(authorization)) }
                }
            }
            runCatching { connection.host.prepareReply(token, result) }
                .onFailure { finish(HeadReplyAuthorization.UNAVAILABLE) }
        }
        override fun cancelInteraction() {
            // Registry removal may precede cancellation; the captured host handle is still valid.
            if (cancellationSent) return
            cancellationSent = true
            retirePreparation()
            closed = true
            gate.invalidate()
            runCatching { connection.host.cancel(token) }
            remove(connection.id, token)
        }
        override fun perform(action: HeadTargetAction, text: String?, callback: (HeadActionOutcome) -> Unit) = HeadCommunicationHub.onMain {
            val code = when (action) { HeadTargetAction.ACCEPT -> HeadCommsProtocol.ACCEPT
                HeadTargetAction.REJECT -> HeadCommsProtocol.REJECT; HeadTargetAction.REPLY -> HeadCommsProtocol.REPLY }
            if (!isValid() || (canReply != (action == HeadTargetAction.REPLY)) ||
                (action == HeadTargetAction.REPLY && !preparation.authorized()) || !gate.claim()) {
                callback(HeadActionOutcome.FAILED); return@onMain
            }
            var pending = true
            fun finish(outcome: HeadActionOutcome) {
                if (!pending) return
                pending = false
                callback(outcome)
            }
            val timeout = Runnable {
                cancelInteraction() // The remote request may still be queued; never leave it live.
                finish(HeadActionOutcome.UNKNOWN)
            }
            main.postDelayed(timeout, 8_000L)
            val result = object : IHeadCommsResult.Stub() {
                override fun completed(outcome: Int) {
                    val app = context ?: return
                    HeadCommsProtocol.checkHost(app, packageName)
                    HeadCommunicationHub.onMain {
                        main.removeCallbacks(timeout)
                        finish(when (outcome) { HeadCommsProtocol.SUBMITTED -> HeadActionOutcome.SUBMITTED
                            HeadCommsProtocol.CONFIRMED -> HeadActionOutcome.CONFIRMED
                            HeadCommsProtocol.FAILED -> HeadActionOutcome.FAILED; else -> HeadActionOutcome.UNKNOWN })
                    }
                }
            }
            runCatching { connection.host.perform(token, code, text, result) }.onFailure {
                main.removeCallbacks(timeout)
                cancelInteraction()
                finish(HeadActionOutcome.UNKNOWN)
            }
        }
    }
}
