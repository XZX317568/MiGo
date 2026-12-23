package me.hyperpods.bridge.protocol

/** Additional result columns only. Keep the ROM query projection and its first five columns intact. */
internal object WidgetDisplayContract {
    val columns = listOf("hpDisplayArtId", "hpDisplayUntilSec", "hpSlot0", "hpSlotG", "hpSlotW", "hpHasHeadset")
    private val empty = List(columns.size) { 0 }

    /** A query never starts a new lease. A legacy, unstamped report is also capped by its control lease. */
    fun values(
        slots: OfficialHeadsetSlotLayout.Slots, artId: Int, readingAtMs: Long, nowMs: Long,
        wallNowMs: Long, leaseRemainingMs: Long = Long.MAX_VALUE
    ): List<Int> {
        val remaining = minOf(WidgetBatteryFreshness.remainingMs(readingAtMs, nowMs), leaseRemainingMs)
        val headset = slots.headset in 0..100
        if (remaining <= 0L || artId !in 1..WidgetPatchSpec.OFFICIAL_ART_COUNT ||
            (!headset && slots.gameKind == OfficialHeadsetSlotLayout.Kind.NONE &&
                slots.wearKind == OfficialHeadsetSlotLayout.Kind.NONE)) return empty
        val until = WidgetChargeContract.validUntilSec(wallNowMs + remaining)
        if (until <= wallNowMs / 1000L) return empty
        return listOf(artId, until, if (headset && slots.headsetIsRight) 1 else 0,
            slots.gameKind.code, slots.wearKind.code, if (headset) 1 else 0)
    }
}
