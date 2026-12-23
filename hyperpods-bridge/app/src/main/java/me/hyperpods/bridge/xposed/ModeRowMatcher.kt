package me.hyperpods.bridge.xposed

/**
 * Recognises the system noise-mode row without relying on view ids.
 *
 * HyperOS 4's AirPods detail page has almost no ids — a device dump taken on 2026-10-03 showed
 * only three (`action_mode_bar_stub`, `content`, `main`), and the 关闭 / 降噪 / 通透 cells have
 * none. So the old id-based anchoring could never work there, no matter which names it looked for.
 * The labels are still on screen as text, so match on those instead.
 *
 * Kept as a pure object (and unit-tested) because the failure mode is purely textual: matching on
 * one hit would happily bind whatever row happens to contain the word "关闭".
 */
internal object ModeRowMatcher {

    /**
     * Labels the native mode row can carry, in Chinese and English.
     *
     * 2026-10-21：改为直接取自 [NoiseRowLabels.knownLabels] —— 这里**曾经**是另一份手抄清单，
     * 少「噪声消除」「自适应」「ANC」等写法，于是宿主换写法时这一排就认不出来（不接管、也没日志）。
     * 文案表只留一份，`.lowercase()` 比较两边都用同一种处理。
     */
    val KNOWN: List<String> = NoiseRowLabels.knownLabels


    /**
     * How many known labels [text] is.
     *
     * **Exact match only.** Substring matching looked tempting but is actively harmful here: this
     * very module adds a row titled 「允许关闭降噪」 whose summary reads 让「关闭」也能在聆听模式里被选中,
     * which contains 关闭降噪 *and* 关闭 — that single preference scored 2 by itself and would
     * have been mistaken for the mode row, getting a 自适应 cell injected into it and its switch
     * hijacked. A real label cell reads exactly 「降噪」; anything longer is prose, not a label.
     */
    fun hits(text: String): Int {
        val t = text.trim()
        if (t.isEmpty()) return 0
        return if (KNOWN.any { t.equals(it, ignoreCase = true) }) 1 else 0
    }

    /** A row must show at least this many known labels before we touch it. */
    const val MIN_HITS: Int = 2

    fun score(texts: List<String>): Int = texts.sumOf { hits(it) }

    fun looksLikeModeRow(texts: List<String>): Boolean = score(texts) >= MIN_HITS
}