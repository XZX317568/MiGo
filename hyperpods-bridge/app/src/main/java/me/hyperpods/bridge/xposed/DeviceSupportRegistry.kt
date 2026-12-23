package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.protocol.DeviceSupportChannel

/** Identity is durable; authority is one current session and expires on a monotonic clock. */
internal class DeviceSupportRegistry(private val supportedModel: (String) -> Boolean) {
    companion object {
        const val LEASE_MS = 30_000L
        fun address(value: String?): String? =
            me.hyperpods.bridge.protocol.utils.FastBleCrypto.normalizeExactMac(value, rejectZero = true)
    }
    data class Lease(val address: String, val model: String, val publisher: Long, val session: Long)
    /** Read-only desktop feed: model + reading age, independent of the 30 s control lease. */
    data class FeedPublication(val publisher: Long, val sequence: Long, val session: Long)
    data class Feed(val address: String, val model: String, val readingAt: Long,
        val publisher: Long, val sequence: Long, val session: Long = -1L) {
        val publication get() = FeedPublication(publisher, sequence, session)
    }
    /** Durable pairing evidence only. It grants neither online control nor presentation. */
    data class RememberedIdentity(val address: String, val model: String, val generation: Long)
    private data class Identity(val model: String, val session: Long, val generation: Long)
    private var identityGeneration = 0L
    private val identities = mutableMapOf<String, Identity>()
    private val sessions = mutableMapOf<String, Long>()
    private val invalidatedSessions = mutableSetOf<String>()
    private val feedStates = mutableMapOf<String, Feed>()
    /** One revocation per address makes dual-receiver clear idempotent and rejects replay. */
    private val clearedFeedStates = mutableMapOf<String, FeedPublication>()
    private var publisher = -1L
    private var sequence = -1L
    private var activeAddress: String? = null
    private var leaseAt = -1L
    private data class ConnectionReservation(val address: String, val model: String, val attempt: Long, val at: Long)
    private var connectionReservation: ConnectionReservation? = null
    private var connectionAttempt = -1L

    @Synchronized fun receive(address: String?, model: String?, session: Long, active: Boolean,
        invalidated: Boolean, publisher: Long, sequence: Long, sentAt: Long, now: Long,
        leaseAt: Long = sentAt): Boolean {
        val key = address(address) ?: return false
        if (publisher < 0 || sequence < 0 || sentAt < 0 || sentAt > now || now - sentAt >= LEASE_MS) return false
        if (publisher < this.publisher || publisher == this.publisher && sequence <= this.sequence) return false
        if (session < 0 || !invalidated && (model == null || !supportedModel(model))) return false
        if (active && (leaseAt < 0 || leaseAt > sentAt || now - leaseAt >= LEASE_MS)) return false
        if (publisher == this.publisher) {
            val previous = sessions[key]
            if (previous != null && (session < previous ||
                !invalidated && key in invalidatedSessions && session == previous)) return false
        }
        acceptPublication(publisher, sequence)
        sessions[key] = session
        if (invalidated) {
            identities.remove(key)
            invalidatedSessions.add(key)
            if (activeAddress == key) activeAddress = null
            if (connectionReservation?.address == key) connectionReservation = null
        } else {
            invalidatedSessions.remove(key)
            val generation = identities[key]?.takeIf { it.model == model }?.generation ?: ++identityGeneration
            identities[key] = Identity(model!!, session, generation)
            if (active) {
                activeAddress = key
                this.leaseAt = leaseAt
                if (connectionReservation?.address == key) connectionReservation = null
            } else if (activeAddress == key) activeAddress = null
        }
        return true
    }

    /** Socket exclusion only: this never admits identity, presentation, settings or audio. */
    @Synchronized fun receiveConnection(
        address: String?, model: String?, attempt: Long, active: Boolean,
        publisher: Long, sequence: Long, sentAt: Long, now: Long, leaseAt: Long = sentAt
    ): Boolean {
        val key = address(address) ?: return false
        val limit = DeviceSupportChannel.CONNECTION_RESERVATION_MS
        if (publisher < 0 || sequence < 0 || attempt < 0 || model == null || !supportedModel(model) ||
            sentAt < 0 || sentAt > now || now - sentAt >= limit) return false
        if (publisher < this.publisher || publisher == this.publisher && sequence <= this.sequence) return false
        if (active && (leaseAt < 0 || leaseAt > sentAt || now - leaseAt >= limit)) return false
        if (publisher == this.publisher) {
            if (attempt < connectionAttempt) return false
            val previous = connectionReservation
            if (attempt == connectionAttempt && previous != null &&
                (previous.address != key || previous.model != model)) return false
            if (active && attempt == connectionAttempt) {
                if (previous == null || previous.at != leaseAt) return false
            }
        }
        acceptPublication(publisher, sequence)
        connectionAttempt = attempt
        connectionReservation = if (active) ConnectionReservation(key, model, attempt, leaseAt) else null
        return true
    }

    private fun acceptPublication(publisher: Long, sequence: Long) {
        if (publisher != this.publisher) {
            activeAddress = null; leaseAt = -1
            sessions.clear(); invalidatedSessions.clear()
            connectionReservation = null; connectionAttempt = -1
            feedStates.clear(); clearedFeedStates.clear()
        }
        this.publisher = publisher
        this.sequence = sequence
    }

    @Synchronized fun isConnectionReserved(address: String?, now: Long): Boolean {
        val current = connectionReservation ?: return false
        return current.address == address(address) && now >= current.at &&
            now - current.at < DeviceSupportChannel.CONNECTION_RESERVATION_MS
    }
    /** A reservation only correlates messages. It never makes the device active. */
    @Synchronized fun matchesOpeningReport(
        reading: me.hyperpods.bridge.protocol.OpeningEarReport.Reading,
        opening: RememberedIdentity, openedAt: Long, now: Long
    ): Boolean {
        val attempt = connectionReservation ?: return false
        return openedAt > 0 && attempt.at >= openedAt && reading.at >= attempt.at &&
            now - reading.at in 0..1_500L && now - openedAt in 0 until 15_000L &&
            reading.left in 0..100 && reading.right in 0..100 &&
            reading.publisher == publisher && reading.attempt == attempt.attempt &&
            opening.address == reading.address && opening.model == attempt.model &&
            remembered(reading.address) == opening && activeAddress(now) == null &&
            isConnectionReserved(reading.address, now)
    }

    /** One read across reservation-to-admitted transitions on the host receiver thread. */
    @Synchronized fun ownsAacpChannel(address: String?, now: Long): Boolean =
        isActive(address, now) || isConnectionReserved(address, now)
    @Synchronized fun restore(address: String, model: String) {
        val key = address(address) ?: return
        if (supportedModel(model)) identities[key] = Identity(model, -1, ++identityGeneration)
    }
    @Synchronized fun model(address: String?): String? = address(address)?.let { identities[it]?.model }
    @Synchronized fun remembered(address: String?): RememberedIdentity? = address(address)?.let { key ->
        identities[key]?.let { RememberedIdentity(key, it.model, it.generation) }
    }
    @Synchronized fun isActive(address: String?, now: Long): Boolean = address(address)?.let {
        it == activeAddress && identities.containsKey(it) && leaseAt >= 0 && now >= leaseAt && now - leaseAt < LEASE_MS
    } == true
    @Synchronized fun activeAddress(now: Long): String? = activeAddress?.takeIf { isActive(it, now) }
    @Synchronized fun lease(now: Long): Lease? = activeAddress(now)?.let {
        Lease(it, identities.getValue(it).model, publisher, identities.getValue(it).session)
    }
    @Synchronized fun remaining(now: Long): Long = if (activeAddress(now) == null) 0 else LEASE_MS - (now - leaseAt)
    @Synchronized fun identities(): Map<String, String> = identities.mapValues { it.value.model }

    /**
     * 接收一枚「读数租约」：签名广播由系统按签名校验发送方，这里只校验型号白名单、
     * 读数新鲜度（桌面 10 分钟 TTL）与 publisher/sequence 单调性（拒绝漏收重放）。
     * 它不设置 activeAddress，因此不影响控制、注入、弹窗与音频路由。
     */
    @Synchronized fun acceptFeed(address: String?, model: String?, readingAtMs: Long,
        publisher: Long, sequence: Long, sentAt: Long, now: Long, session: Long = -1L): Boolean {
        val key = address(address) ?: return false
        val supported = model?.takeIf(supportedModel) ?: return false
        if (identities[key]?.model != supported || key in invalidatedSessions) return false
        if (publisher < 0 || sequence < 0 || session < -1L) return false
        if (publisher < this.publisher) return false
        if (publisher == this.publisher && session >= 0L && session < (sessions[key] ?: -1L)) return false
        if (sentAt < 0 || sentAt > now || now - sentAt >= LEASE_MS) return false
        if (!me.hyperpods.bridge.protocol.WidgetBatteryFreshness.isFresh(readingAtMs, now)) return false
        val cleared = clearedFeedStates[key]
        if (cleared != null && (publisher < cleared.publisher ||
                publisher == cleared.publisher && sequence <= cleared.sequence)) return false
        val previous = feedStates[key]
        if (previous != null) {
            if (publisher < previous.publisher) return false
            if (publisher == previous.publisher && sequence < previous.sequence) return false
            // 同一个 publisher/sequence 是同一包的重复投递（两个宿主进程/两个接收器）：幂等接受。
            if (publisher == previous.publisher && sequence == previous.sequence &&
                (previous.readingAt != readingAtMs || previous.model != supported || previous.session != session)) return false
        }
        feedStates[key] = Feed(key, supported, readingAtMs, publisher, sequence, session)
        return true
    }

    /** 只读展示用的租约：型号与已验证身份一致、且读数仍在 TTL 内。 */
    @Synchronized fun feedLease(address: String?, now: Long): Lease? = address(address)?.let { key ->
        val feed = feedStates[key] ?: return null
        if (!me.hyperpods.bridge.protocol.WidgetBatteryFreshness.isFresh(feed.readingAt, now)) return null
        val identity = identities[key] ?: return null
        if (identity.model != feed.model || feed.publisher < publisher ||
            feed.publisher == publisher && feed.session >= 0L && feed.session != identity.session) return null
        Lease(key, feed.model, feed.publisher, -1L)
    }

    /** Administrative/test reset; broadcast consumers must use the exact publication operation. */
    @Synchronized fun clearFeed(address: String?) { address(address)?.let { feedStates.remove(it) } }

    /** No wildcard fields: an old session/sequence can never revoke a replacement report. */
    @Synchronized fun clearFeedIfCurrent(address: String?, publisher: Long = -1L,
        sequence: Long = -1L, session: Long = -1L): Boolean {
        val key = address(address) ?: return false
        if (publisher < 0L || sequence < 0L || session < -1L) return false
        val requested = FeedPublication(publisher, sequence, session)
        val current = feedStates[key]
        if (current == null) return clearedFeedStates[key] == requested
        if (current.publication != requested) return false
        feedStates.remove(key)
        clearedFeedStates[key] = requested
        return true
    }
    @Synchronized fun hasFeedPublication(address: String?): Boolean = address(address)?.let {
        it in feedStates || it in clearedFeedStates
    } == true
    @Synchronized fun clearFeeds() { feedStates.clear(); clearedFeedStates.clear() }
    @Synchronized fun feedIdentities(): Map<String, Feed> = feedStates.toMap()
}
