package me.hyperpods.bridge.service

import me.hyperpods.bridge.protocol.WidgetPatchSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class PublicWidgetLabelsTest {
    @Test fun allOfficialWidgetSlotsHaveAPlainLabelInBothThemes() {
        val labels = WidgetPatchSpec.ICONS.map { it.first }.distinct().associateWith(PublicWidgetLabels::labelFor)
        assertEquals(6, labels.size)
        for ((asset, label) in labels) {
            val expected = when {
                "left" in asset -> "L"
                "right" in asset -> "R"
                else -> "CASE"
            }
            assertEquals(expected, label)
        }
    }

    @Test(expected = IllegalStateException::class)
    fun unknownAssetsCannotSilentlyBecomeCaseLabels() {
        PublicWidgetLabels.labelFor("widgetpatch/unknown.webp")
    }
}
