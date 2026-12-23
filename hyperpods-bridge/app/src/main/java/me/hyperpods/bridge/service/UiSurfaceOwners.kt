package me.hyperpods.bridge.service

/** Tracks cross-process UI visibility against callback lifetimes rather than caller goodwill. */
internal class UiSurfaceOwners {
    private data class Owner(val uid: Int)

    private val owners = LinkedHashMap<Any, Owner>()
    private val explicitVisible = LinkedHashSet<Any>()
    private val legacyVisibleUids = LinkedHashSet<Int>()

    @Synchronized
    fun register(owner: Any, uid: Int) {
        val previous = owners[owner]
        if (previous != null && previous.uid != uid) {
            explicitVisible.remove(owner)
            if (owners.values.none { it.uid == previous.uid && it !== previous }) {
                legacyVisibleUids.remove(previous.uid)
            }
        }
        owners[owner] = Owner(uid)
    }

    @Synchronized
    fun setVisible(owner: Any, uid: Int, visible: Boolean): Boolean {
        if (owners[owner]?.uid != uid) return false
        if (visible) explicitVisible.add(owner) else explicitVisible.remove(owner)
        return true
    }

    /** The legacy API is scoped to registered callback owners from that caller process. */
    @Synchronized
    fun setLegacyVisible(uid: Int, visible: Boolean): Boolean {
        if (owners.values.none { it.uid == uid }) return false
        if (visible) legacyVisibleUids.add(uid) else legacyVisibleUids.remove(uid)
        return true
    }

    @Synchronized
    fun remove(owner: Any): Boolean {
        val removed = owners.remove(owner) ?: return false
        explicitVisible.remove(owner)
        if (owners.values.none { it.uid == removed.uid }) legacyVisibleUids.remove(removed.uid)
        return true
    }

    @Synchronized
    fun clear() {
        owners.clear()
        explicitVisible.clear()
        legacyVisibleUids.clear()
    }

    @Synchronized
    fun isVisible(): Boolean = explicitVisible.isNotEmpty() || legacyVisibleUids.isNotEmpty()
}
