package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.utils.FastBleCrypto

/** Proximity layout and RPA byte order follow LibrePods BLEManager/BluetoothCryptography (GPL-3.0). */
internal object VerifiedLidState {
    /** One Apple proximity advertisement: the model it belongs to and whether that case is open. */
    data class Proximity(val model: Int, val lidOpen: Boolean, val lidOpenCounter: Int?)

    fun proximity(data: ByteArray): Proximity? = lidOpen(data)?.let {
        // LibrePods accepts lid state from an in-case bud (status bit 6). Preserve the
        // established lid-bit path, but only use that source's counter as new evidence.
        val counter = (data[8].toInt() and 7).takeIf { data[5].toInt() and 0x40 != 0 }
        Proximity(((data[3].toInt() and 255) shl 8) or (data[4].toInt() and 255), it, counter)
    }

    fun identityKey(packet: ByteArray): ByteArray? {
        if (packet.size < 7 || packet[0] != 4.toByte() || packet[1] != 0.toByte() ||
            packet[2] != 4.toByte() || packet[3] != 0.toByte() ||
            packet[4] != 0x31.toByte() || packet[5] != 0.toByte()
        ) return null
        var offset = 7
        var found: ByteArray? = null
        repeat(packet[6].toInt() and 255) {
            if (offset + 4 > packet.size) return null
            val type = packet[offset].toInt() and 255
            val size = packet[offset + 2].toInt() and 255
            offset += 4
            if (offset + size > packet.size) return null
            if (type == 1) {
                if (size != 16 || found != null) return null
                found = packet.copyOfRange(offset, offset + size)
            }
            offset += size
        }
        return if (offset == packet.size) found else null
    }

    fun verifies(address: String, key: ByteArray): Boolean =
        FastBleCrypto.verifiesRpaStateless(address, key, requireRpaPrefix = true)

    fun lidOpen(data: ByteArray): Boolean? {
        // Apple proximity: type 07, payload length 19h, paired marker 01, then the status fields.
        // Some Xiaomi ScanRecord versions repeat the complete manufacturer block; read the first.
        if (data.size < 27 || data[0] != 7.toByte() || data[1] != 0x19.toByte() || data[2] != 1.toByte()) return null
        return (data[8].toInt() and 8) == 0
    }
}

/**
 * One notification per real opening, using lid edges and the verified in-case opening counter.
 *
 * The caller supplies one paired identity per tracker. Verified RPAs share the most recent
 * lid state, so a fresh closed -> open edge survives address rotation. Unverified addresses
 * retain separate histories and cannot close/rearm the verified device. A first open with
 * no fresh closing evidence still requires [quietMs] of silence; rotating an already-open
 * case must not create repeated popups. Silence alone never closes a known address.
 */
internal class LidOpeningTracker(
    private val cooldownMs: Long = 6000,
    private val addressLimit: Int = 24,
    private val quietMs: Long = 25_000,
) {
    private val seen = LinkedHashMap<String, Boolean>()
    private var lastShow: Long? = null
    /** 最近一次"任何地址"的广播时间：首次见面必须离它足够远。 */
    private var lastAnyAt = 0L
    private var lastVerifiedOpen: Boolean? = null
    private var lastVerifiedAt = 0L
    private var lastVerifiedCounter: Int? = null
    private var lastVerifiedScanNs = 0L
    private val scanTimes = LinkedHashMap<String, Long>()

    /** Call before applying either closing or opening effects; a queued older scan is inert. */
    @Synchronized
    fun acceptScan(address: String, verified: Boolean, timestampNanos: Long): Boolean {
        if (timestampNanos <= 0L) return true // Absent on old fixtures; Android supplies elapsed realtime.
        if (verified) {
            if (timestampNanos <= lastVerifiedScanNs) return false
            lastVerifiedScanNs = timestampNanos
        } else {
            if (scanTimes[address]?.let { timestampNanos <= it } == true) return false
            scanTimes.remove(address)
            scanTimes[address] = timestampNanos
            while (scanTimes.size > addressLimit) scanTimes.remove(scanTimes.keys.first())
        }
        return true
    }

    /** Only the caller's accepted closing edge of its own sheet bypasses popup throttling. */
    @Synchronized fun rearmAfterOwnedClose() { lastShow = null }

    @Synchronized
    @JvmOverloads
    fun observe(address: String, open: Boolean, now: Long, trustedFirstSight: Boolean = false,
                lidOpenCounter: Int? = null): Boolean {
        // Verified RPAs belong to the same paired identity, even when closing and opening
        // use different addresses. Unverified neighbours must never supply that closed edge.
        val key = if (trustedFirstSight) "verified:$address" else address
        val previous = seen.remove(key)
        seen[key] = open
        while (seen.size > addressLimit) seen.remove(seen.keys.first())
        val previousVerifiedOpen = lastVerifiedOpen
        val verifiedEdge = trustedFirstSight && previousVerifiedOpen == false &&
            now - lastVerifiedAt in 0..quietMs
        val counter = lidOpenCounter?.takeIf { trustedFirstSight && it in 0..7 }
        // Any different 3-bit value includes 7 -> 0 and missed intermediate openings.
        // Equal counters deduplicate verified RPAs even after a quiet interval.
        val counterChanged = counter != null && lastVerifiedCounter != null && counter != lastVerifiedCounter
        val sameCounter = counter != null && counter == lastVerifiedCounter
        val repeatedVerifiedOpen = sameCounter && lastVerifiedOpen == true
        if (trustedFirstSight) {
            lastVerifiedOpen = open
            lastVerifiedAt = now
            if (counter != null) lastVerifiedCounter = counter
        }
        val sinceAny = if (lastAnyAt == 0L) Long.MAX_VALUE else now - lastAnyAt
        lastAnyAt = now
        val opening = open && !repeatedVerifiedOpen && (counterChanged || verifiedEdge || when (previous) {
            null -> trustedFirstSight && !sameCounter && sinceAny >= quietMs
            // A cached close on this RPA may precede another verified RPA's opening.
            false -> !trustedFirstSight || previousVerifiedOpen != true
            true -> false
        })
        if (!opening) return false
        if (!counterChanged && lastShow?.let { now - it < cooldownMs } == true) return false
        lastShow = now
        return true
    }
}
