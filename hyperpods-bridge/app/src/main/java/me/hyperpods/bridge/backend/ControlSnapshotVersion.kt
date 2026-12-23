package me.hyperpods.bridge.backend

/** Orders captures from one service lifetime; it is not a headset acknowledgement. */
data class ControlSnapshotVersion(val owner: String, val sequence: Long) {
    init { require(owner.isNotBlank() && sequence > 0) }
}

/** One instance per Binder binding. Existing read/gesture tickets remain authoritative. */
internal class ControlSnapshotOrder {
    private var latest: ControlSnapshotVersion? = null

    fun accept(version: ControlSnapshotVersion?): Boolean {
        val previous = latest
        if (previous != null && (version == null || version.owner != previous.owner ||
                version.sequence < previous.sequence)) return false
        latest = version
        return true
    }

    fun clear() { latest = null }
}
