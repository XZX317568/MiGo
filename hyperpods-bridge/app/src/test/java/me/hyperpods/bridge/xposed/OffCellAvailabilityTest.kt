package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.ui.offSegmentVisible

/** 20261021-offcell1：确认不允许「关闭」时才隐藏该格；读不到保持可见（OI-K82）。 */
class OffCellAvailabilityTest {

    @Test
    fun theOffCellIsHiddenOnlyWhenTheHeadsetSaysSo() {
        assertFalse(offSegmentVisible(false))
        assertTrue(offSegmentVisible(true))
        assertTrue(offSegmentVisible(null))
    }

    /** Missing entries stay unknown. Actual Settings paint/thread/lifetime replay lives in
     * SettingsUiSnapshotReplayTest, replacing the former 2-second-cache source assertions. */
    @Test
    fun missingSnapshotEntriesKeepOffVisible() {
        val snapshot = ControlUiSnapshot(1, 0, "", false, 2)
        assertFalse(snapshot.toggles.containsKey("allow_off"))
        assertTrue(offSegmentVisible(snapshot.toggles["allow_off"]))
    }
}
