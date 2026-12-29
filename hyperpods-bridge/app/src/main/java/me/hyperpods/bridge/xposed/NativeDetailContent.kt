package me.hyperpods.bridge.xposed

/**
 * One instance per host page. Keep the directory and its model visibility independent
 * of the expensive Preference objects. Only an explicit open (including restore)
 * materializes rows; a lookup, a snapshot or a width change never does.
 */
internal class NativeDetailContent {
    private val pending = linkedMapOf<String, LinkedHashMap<String, (Any) -> Unit>>()
    private val keys = mutableSetOf<String>()
    private val hidden = mutableSetOf<String>()
    private val building = mutableSetOf<String>()

    fun defer(page: String, key: String, create: (Any) -> Unit) {
        check(keys.add(key)) { "Duplicate preference: $key" }
        pending.getOrPut(page) { linkedMapOf() }[key] = create
    }

    fun isPending(key: String) = key in keys

    /** The renderer applies the very same capability decisions to real and future rows. */
    fun setVisibility(key: String, visible: Boolean): Boolean {
        if (key !in keys) return false
        if (visible) hidden.remove(key) else hidden.add(key)
        return true
    }

    fun hasVisibleRows(page: String): Boolean =
        pending[page]?.keys?.any { it in ROW_LAYOUT && it !in hidden } == true

    fun populate(page: String, screen: Any) {
        val tasks = pending[page] ?: return
        if (!building.add(page)) return
        try {
            // Groups are registered before rows. On failure retry only unfinished work.
            val it = tasks.entries.iterator()
            while (it.hasNext()) {
                val (key, create) = it.next()
                create(screen)
                it.remove()
                keys.remove(key)
                hidden.remove(key)
            }
            pending.remove(page)
        } finally {
            building.remove(page)
        }
    }

    fun expandFlat(screen: Any) = pending.keys.toList().forEach { populate(it, screen) }

    fun clear() {
        pending.clear()
        keys.clear()
        hidden.clear()
    }

    companion object {
        private val pageBySection = PAGE_CONTENTS.flatMap { (page, sections) ->
            sections.map { it to page }
        }.toMap()

        fun pageFor(section: String): String? = pageBySection[section]

        // Host rows are adopted into these cards before the first layout.
        fun needsHostGroup(section: String): Boolean =
            pageFor(section) == "tone" || section == SEC_CONNECT || section == SEC_FIND
    }
}
