package me.hyperpods.bridge.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** OI-K176/L7：上报的 detail 只用于诊断，App 侧只在实验室页展示；哨兵值不得当文本显示。 */
class HostWiringDetailTest {

    @Test fun blankAndGatedAreNotShown() {
        assertNull(HostWiringHealth.detailForDisplay(""))
        assertNull(HostWiringHealth.detailForDisplay("   "))
        assertNull("gated 是状态哨兵，不是诊断文本", HostWiringHealth.detailForDisplay("gated"))
    }

    @Test fun realDetailIsKeptAndTruncated() {
        assertEquals("fragment=ok wear=ok", HostWiringHealth.detailForDisplay(" fragment=ok wear=ok "))
        assertEquals(HostWiringHealth.MAX_DETAIL, HostWiringHealth.detailForDisplay("x".repeat(500))!!.length)
    }

    /**
     * 20261028-labui1：展示从 MainActivity 挪到 LabStatus（状态行唯一的计算入口），并且挂在
     * 「系统增强」那一行 —— detail 说的是注入链，不是耳机连接。旧位置一出现就被扇出盖掉。
     */
    @Test fun theLabPageActuallyShowsIt() {
        val status = File("src/main/java/me/hyperpods/bridge/ui/LabStatus.kt").readText()
        val hostRow = status.substringAfter("private fun hostWiring(").substringBefore("// ── 纯函数")
        assertTrue("实验室页只写不读就会退回复核 L7", hostRow.contains("HostWiringHealth.detailForDisplay"))
        assertTrue("detail 前缀要走资源（以前写死「宿主: 」，英文界面也是中文）", hostRow.contains("R.string.lab_host_detail_fmt"))
        val activity = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertTrue("MainActivity 不能再留第二个写者", !activity.contains("HostWiringHealth.detailForDisplay"))
    }
}