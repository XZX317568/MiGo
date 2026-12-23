package me.hyperpods.bridge.protocol

/**
 * Which paired device a lid opening is about.
 *
 * The host keeps one `<addr>-type` entry per AirPods it has ever learned, and the sheet it opened
 * knows its own target. Reading the whole preference map on every advertisement (twice a second,
 * on the host's scan thread) was both wasteful and, when two pairs were known, silently disabled
 * the trigger: "exactly one candidate" is not a resolved target once a second pair has been seen.
 *
 * Resolution order: the sheet's own target first (it is the device on screen right now), then the
 * single known model. Anything else stays unresolved rather than guessing.
 */
internal object LidTargetResolver {
    /** Re-reading the host preferences is cheap, but not twice a second on the scan thread. */
    const val CACHE_TTL_MS = 60_000L

    /**
     * @param knownModels addresses that carry a `<addr>-type` entry in the host preferences
     * @param sheetTarget the address of the currently open fast-connect sheet, if any
     */
    fun resolve(knownModels: Collection<String>, sheetTarget: String?): String? =
        sheetTarget?.takeIf { it.isNotEmpty() } ?: knownModels.singleOrNull()
}
