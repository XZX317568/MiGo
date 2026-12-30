package me.hyperpods.bridge.ui

/** A separate, persisted first-run decision: asking for a permission never completes the guide. */
internal object OnboardingProgress {
    const val KEY = "first_run_guide_progress"
    /** Written only when the user actually finishes or skips the first-run guide. */
    const val KEY_COMPLETED = "first_run_guide_completed"
    const val WELCOME = 0
    const val CONNECT = 1
    const val ENHANCEMENTS = 2
    const val COMPLETE = 3 // Already shipped: never assign this value to a page.
    const val FIRST_FEATURE = 10
    const val SUMMARY = 16
    val pages = listOf(WELCOME, CONNECT, SUMMARY)

    fun initial(stored: Int?, existingInstallation: Boolean): Int = when (stored) {
        null -> if (existingInstallation) COMPLETE else WELCOME
        ENHANCEMENTS -> CONNECT // The former system overview had no individual setup decisions.
        COMPLETE -> COMPLETE
        in FIRST_FEATURE until SUMMARY -> SUMMARY // Legacy per-feature steps fold into summary.
        in pages -> stored ?: WELCOME
        else -> WELCOME
    }

    /**
     * A stored COMPLETE is only trusted when this build recorded an explicit completion, or the
     * profile carries evidence of prior use (legacy installs). Some OEM clear/install paths can
     * leave a bare COMPLETE value behind; treating it as "never shown" shows the guide again.
     */
    fun effective(stored: Int?, completedConfirmed: Boolean, legacyUsed: Boolean): Int {
        if (stored == COMPLETE) return if (completedConfirmed || legacyUsed) COMPLETE else WELCOME
        return initial(stored, legacyUsed)
    }

    fun needsGuide(progress: Int): Boolean = progress in pages
    fun next(step: Int): Int = pages[(pages.indexOf(step) + 1).coerceIn(pages.indices)]
    fun previous(step: Int): Int = pages[(pages.indexOf(step) - 1).coerceIn(pages.indices)]
    fun feature(step: Int) = OnboardingFeatureControls.Feature.entries.getOrNull(step - FIRST_FEATURE)
}
