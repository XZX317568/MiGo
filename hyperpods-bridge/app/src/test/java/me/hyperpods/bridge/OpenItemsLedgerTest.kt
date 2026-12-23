package me.hyperpods.bridge

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 缺陷台账（`docs/open-items.md`）自身的**自洽守卫**。
 *
 * 为什么值得一个测试：台账是"现在还剩什么"的唯一入口（CLAUDE.md §4 写明的）。它的状态列
 * 一旦与自己的"修法/阻塞原因"列矛盾，后来人（包括未来的我）就会把"等真机/等用户决定"的条目
 * 当成可立刻动手的 bug —— 2026-10-21 实际就出现过：17 行写 `open`，而它们自己的修法列全是
 * `blocked:设备` / `decision:用户`。
 *
 * 台账在模块目录之外，干净检出时可能不存在：那就跳过，不当成失败。
 */
class OpenItemsLedgerTest {

    private fun ledger(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(File(dir, "docs"), "open-items.md")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        return null
    }

    /**
     * 修法列写着"已实修/已修"的行，状态列不能再停在 `open` 或 `decision:用户` ——
     * 那意味着"已经做完了但还在等别人"。2026-10-22 实际出现过：`OI-K82` 修完仍标着
     * `decision:用户`（要不要跟随 allow_off 隐藏？），于是它既进了"待你决定"清单、
     * 又不在真机验收清单里 —— 两边都不做它。
     */
    @Test
    fun aFixedRowIsNotLeftPending() {
        val file = ledger() ?: return
        val offenders = file.readLines()
            .filter { it.startsWith("| OI-") || it.startsWith("| **OI-") }
            .filter { row ->
                val cells = row.split("|")
                val status = cells.getOrNull(cells.size - 2).orEmpty().trim()
                val fix = cells.getOrNull(cells.size - 3).orEmpty()
                fix.contains("已实修") && (status == "`open`" || status.contains("decision:用户"))
            }
            .map { it.split("|")[1].replace("*", "").trim() }
        assertTrue("这些行写着已实修，状态却还是 open/decision:用户：$offenders", offenders.isEmpty())
    }

    @Test
    fun everyOpenRowIsActuallyActionable() {
        val file = ledger() ?: return
        val rows = file.readLines().filter { it.startsWith("| **OI-") }
        assertTrue("台账里应该有条目", rows.isNotEmpty())
        val offenders = rows.filter { it.trimEnd().endsWith("| `open` |") }.filter { row ->
            val cells = row.split("|")
            val fix = cells.getOrNull(4).orEmpty()
            fix.contains("blocked:设备") || fix.contains("decision:用户")
        }.map { it.split("|")[1].trim() }
        assertTrue(
            "这些条目自己写着等真机/等用户决定，状态列却是 open（台账自相矛盾）：$offenders",
            offenders.isEmpty()
        )
    }
}