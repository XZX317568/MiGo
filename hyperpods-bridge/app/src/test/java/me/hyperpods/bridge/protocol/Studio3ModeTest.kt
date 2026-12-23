package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.ui.noiseSegmentModes
import org.junit.Assert.*
import org.junit.Test

class Studio3ModeTest {
    @Test fun studio3AndOtherRetiredModelsHaveNoListeningModes() {
        for (number in listOf("A1914", "A2096", "A3184", "A3454")) {
            val model = AirPodsModels.of(number)
            assertSame(AirPodsModel.UNKNOWN, model)
            assertTrue((0..3).none(model::supportsNoiseMode))
        }
    }

    @Test fun existingModelMasksAreUnchanged() {
        for (model in AirPodsModels.all.filter { it.transparency }) {
            val expected = if (!model.supports(Capability.LISTENING_MODE)) 0
                else if (model.supports(Capability.ADAPTIVE_AUDIO)) 15 else 7
            assertEquals(model.name, expected, model.listeningModeMask())
        }
        assertEquals(0, AirPodsModel.UNKNOWN.listeningModeMask())
    }

    /**
     * 2026-11-13 B1b/D-16：磁贴的"下一个模式"计算（TileClick/TilePresentation）随磁贴删除，
     * 但**同一条规则仍活在桌面组件的点击路径里**（AirPodsModeWidgetProvider 也走 ModeCycle），
     * 所以这条守卫搬过去：型号必须来自快照，时间戳必须随命令一起发。
     */
    @Test fun widgetModeCommandKeepsTheModelFromTheSnapshot() {
        val widget = java.io.File("src/main/java/me/hyperpods/bridge/widget/AirPodsModeWidgetProvider.kt").readText()
        assertTrue("模式循环必须带上快照里的型号（不同型号的循环规则不同）",
            widget.contains("ModeCycle.next(mode, adaptiveOk, snapshot.modelNumber)"))
        assertTrue("命令必须带快照时间戳，服务端用它挡旧意图",
            widget.contains("InternalControlService.EXTRA_WIDGET_SNAPSHOT_MS, updatedMs"))
        // 旧调用契约不变：不带型号的老调用方仍按旧规则循环。
        assertEquals(2, ModeCycle.next(1, false))
        assertEquals(1, ModeCycle.next(2, false, "A2096"))
        assertEquals(3, ModeCycle.next(2, true, "A3049"))
    }
}
