package me.hyperpods.bridge.head.comms

/** Pure policy for the pinned QQ 9.3.55 text path; no account or message content is retained here. */
internal object NativeQqPolicy {
    enum class Decision { ALLOWED, UNKNOWN, DENIED }
    enum class Role { MEMBER, ADMIN, OWNER, STRANGER, UNSPECIFIED, UNKNOWN }
    enum class Status { KENABLE, KDISABLE, KDELETE, UNKNOWN }
    enum class Update { GETALL, REFRESHALL, MODIFIED, REMOVE, NOTHINGCHANGE }

    data class Detail(
        val groupCode: Long,
        val role: Role,
        val exitReason: Int,
        val allStamp: Int,
        val meStamp: Int,
    )

    data class Simple(val groupCode: Long, val status: Status, val role: Role)

    /** The original peerUid remains the send target; this value is only the group policy key. */
    fun groupCode(peerUid: String, peerUin: Long): Long? {
        if (peerUid.isEmpty() || peerUid.any { it !in '0'..'9' }) return null
        val code = peerUid.toLongOrNull()?.takeIf { it > 0L } ?: return null
        return code.takeIf { peerUin == 0L || peerUin == it }
    }

    /** Kotlin String.length, like the original Java UI check, counts UTF-16 code units. */
    fun textAllowed(text: String?, limit: Int?): Boolean =
        !text.isNullOrBlank() && limit != null && limit > 0 && text.length <= limit

    private fun Role.member() = this == Role.MEMBER || this == Role.ADMIN || this == Role.OWNER

    fun groupDecision(detail: Detail?, simple: Simple?, serverSeconds: Long?): Decision {
        if (detail?.groupCode?.let { it <= 0L } == true || simple?.groupCode?.let { it <= 0L } == true ||
            (detail != null && simple != null && detail.groupCode != simple.groupCode)) return Decision.UNKNOWN
        if (detail?.exitReason?.let { it != 0 } == true || simple?.status == Status.KDELETE ||
            (simple?.status in setOf(Status.KENABLE, Status.KDISABLE) &&
                (simple?.role == Role.STRANGER || simple?.role == Role.UNSPECIFIED))) return Decision.DENIED
        if (detail == null || simple == null || detail.groupCode <= 0L ||
            detail.groupCode != simple.groupCode || serverSeconds == null) return Decision.UNKNOWN
        if (simple.status != Status.KENABLE && simple.status != Status.KDISABLE) return Decision.UNKNOWN
        if (detail.role == Role.UNKNOWN || simple.role == Role.UNKNOWN || detail.role != simple.role)
            return Decision.UNKNOWN
        if (!detail.role.member()) return Decision.DENIED
        val administrator = detail.role == Role.ADMIN || detail.role == Role.OWNER
        // QQ promotes signed int timestamps to long and compares server seconds with a +3s margin.
        val gagged = (detail.allStamp != 0 && !administrator) ||
            (detail.meStamp != 0 && serverSeconds < detail.meStamp.toLong() + 3L)
        return if (gagged) Decision.DENIED else Decision.ALLOWED
    }

    /**
     * One target and one registered receiver/session epoch. The adapter verifies those identities
     * before every call. Methods are synchronized so an incoming policy event invalidates a grant
     * before the adapter posts any UI/main-thread work. A new interaction gets a new instance.
     */
    class GroupEvidence(val groupCode: Long, private val deadlineMillis: Long) {
        class Query internal constructor(
            internal val serial: Long,
            internal val simpleRevision: Long,
            internal val detailRevision: Long,
        )

        private var simple: Simple? = null
        private var detail: Detail? = null
        private var detailConfirmed = false
        private var simpleRevision = 0L
        private var detailRevision = 0L
        private var serial = 0L
        private var queryCount = 0
        private var pending: Query? = null
        private var terminal = groupCode <= 0L
        private var authorized = false

        /** Caller invokes this from an evaluation, never recursively from a detail event. */
        @Synchronized fun beginQuery(now: Long): Query? {
            if (terminal || authorized || now >= deadlineMillis || pending != null || queryCount >= 2) return null
            queryCount++
            detailConfirmed = false
            return Query(++serial, simpleRevision, detailRevision).also { pending = it }
        }

        /** Null, empty, malformed and conflicting duplicate results are missing evidence. */
        @Synchronized fun queryResult(query: Query, values: List<Detail>?, now: Long) {
            if (terminal || pending !== query) return
            pending = null
            if (now >= deadlineMillis) { detailConfirmed = false; return }
            val matching = values?.filter { it.groupCode == groupCode }.orEmpty()
            val candidate = matching.firstOrNull()
            if (candidate == null || matching.size != 1) { detailConfirmed = false; return }
            // A simple-state change invalidates the in-flight snapshot even if its fields later revert.
            // A detail event from the query itself may arrive first; accept only identical policy data.
            if (query.simpleRevision != simpleRevision ||
                (query.detailRevision != detailRevision && candidate != detail)) {
                detailConfirmed = false
                return
            }
            if (candidate != detail) {
                detail = candidate
                detailRevision++
            }
            detailConfirmed = true
            rejectExplicitPolicy()
        }

        /** The adapter passes only parsed minimal fields and never stores the returned group list. */
        @Synchronized fun listUpdate(update: Update, values: List<Simple>?) {
            if (terminal) return
            if (update == Update.NOTHINGCHANGE) return
            val matching = values?.filter { it.groupCode == groupCode }.orEmpty()
            if (update == Update.REMOVE) {
                if (matching.isNotEmpty()) remove()
                return
            }
            if (update == Update.MODIFIED && matching.isEmpty() && values != null) return
            val first = matching.firstOrNull()
            val next = first?.takeIf { matching.all { value -> value == first } }
            if (next == simple) return
            // Initial membership may arrive after the detail query was issued. It does not make
            // that query stale; a change/removal of an already observed value does.
            if (simple != null) {
                simpleRevision++
                detailConfirmed = false
            }
            simple = next
            changedAfterAuthorization()
            rejectExplicitPolicy()
        }

        /** Same-field events are harmless; changed events never revive an authorized interaction. */
        @Synchronized fun detailChanged(value: Detail) {
            if (terminal || value.groupCode != groupCode || value == detail) return
            detail = value
            detailRevision++
            detailConfirmed = false
            changedAfterAuthorization()
            rejectExplicitPolicy()
        }

        @Synchronized fun remove() {
            terminal = true
            authorized = false
            detailConfirmed = false
            pending = null
            simple = null
            detail = null
        }

        @Synchronized fun cancel() = remove()

        @Synchronized fun decision(serverSeconds: Long?, now: Long): Decision {
            if (terminal) return Decision.DENIED
            if (now >= deadlineMillis) return Decision.UNKNOWN
            val decision = groupDecision(detail, simple, serverSeconds)
            if (decision == Decision.DENIED) {
                remove()
                return Decision.DENIED
            }
            return if (detailConfirmed) decision else Decision.UNKNOWN
        }

        @Synchronized fun authorize(serverSeconds: Long?, now: Long): Decision =
            decision(serverSeconds, now).also { if (it == Decision.ALLOWED) authorized = true }

        @Synchronized fun authorizationValid(serverSeconds: Long?, now: Long): Boolean =
            authorized && decision(serverSeconds, now) == Decision.ALLOWED

        private fun changedAfterAuthorization() { if (authorized) remove() }

        private fun rejectExplicitPolicy() {
            if (detail?.exitReason?.let { it != 0 } == true || simple?.status == Status.KDELETE ||
                (simple?.status in setOf(Status.KENABLE, Status.KDISABLE) &&
                    (simple?.role == Role.STRANGER || simple?.role == Role.UNSPECIFIED))) remove()
        }
    }

    enum class Outcome { SUBMITTED, CONFIRMED, FAILED, UNKNOWN }

    /** One own msgId only. The adapter filters account/session/Contact/msgId before these methods. */
    class SendOutcome {
        private var submitted = false
        private var terminal: Outcome? = null

        /** Add-phase callback zero means submitted, not confirmed or delivered. */
        @Synchronized fun operationResult(code: Int): Outcome {
            terminal?.let { return it }
            if (code == 0) submitted = true else terminal = Outcome.FAILED
            return terminal ?: Outcome.SUBMITTED
        }

        /** Pending records establish submission; only QQ status 2/3 confirms application send. */
        @Synchronized fun sendStatus(status: Int): Outcome? {
            terminal?.let { return it }
            when (status) {
                0 -> terminal = Outcome.FAILED
                1 -> submitted = true
                2, 3 -> terminal = Outcome.CONFIRMED
                else -> return null
            }
            return terminal ?: Outcome.SUBMITTED
        }

        @Synchronized fun sendError(): Outcome {
            if (terminal == null) terminal = Outcome.FAILED
            return terminal!!
        }

        /** A lost host/session cannot determine what happened; it never authorizes a retry. */
        @Synchronized fun finishUnknown(): Outcome {
            if (terminal == null) terminal = Outcome.UNKNOWN
            return terminal!!
        }

        /** At an observation deadline preserve positive submission evidence, never invent confirmation. */
        @Synchronized fun finishTimeout(): Outcome {
            if (terminal == null) terminal = if (submitted) Outcome.SUBMITTED else Outcome.UNKNOWN
            return terminal!!
        }
    }
}
