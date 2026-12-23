package me.hyperpods.bridge

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * 20261021-acceptcoverage1：**最终验收清单必须真的覆盖台账里的真机项**。
 *
 * 为什么值得一个测试：连续几十轮的报告都写着"真机项已进最终验收清单"，而 2026-10-22 实测发现
 * `docs/final-acceptance.md` 里**一条台账编号都没有** —— 那份文档只有 13 条通用操作。
 * 现在该文档末尾由 `tools/gen-acceptance.ps1` 生成一张表；这个测试保证"台账变了但没重跑生成器"会立刻红。
 *
 * 文档在模块目录之外，干净检出时可能不存在：跳过，不当失败。
 */
class FinalAcceptanceCoverageTest {

    private fun docs(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val candidate = File(File(dir, "docs"), "open-items.md")
            if (candidate.isFile) return File(dir, "docs")
            dir = dir.parentFile
        }
        return null
    }

    private val begin = "<!-- BEGIN LEDGER-ITEMS"
    private val end = "<!-- END LEDGER-ITEMS -->"

    private fun wantedItems(lines: List<String>): Set<String> {
        var headers = emptyList<String>()
        val result = linkedSetOf<String>()
        for (line in lines) {
            if (!line.startsWith("|")) continue
            val cells = line.trim().trim('|').split(Regex("(?<!\\\\)\\|(?=(?:[^`]*`[^`]*`)*[^`]*$)")).map { it.trim() }
            if (cells[0] in setOf("ID", "编号")) { headers = cells; continue }
            if (cells[0].contains("~~")) continue // Retired ledger history can retain extra old columns.
            val id = cells[0].replace(Regex("[*`~]"), "").trim()
            if (!Regex("OI-[A-Z]+\\d+[a-z]*").matches(id)) continue
            assertEquals("台账列数与表头不符：$id", headers.size, cells.size)
            val statusColumn = headers.indexOf("状态")
            assertTrue("台账缺状态列：$id", statusColumn >= 0)
            val status = cells[statusColumn].replace(Regex("[*`]"), "").trim()
            if (Regex("^(closed|wontfix)\\b").containsMatchIn(status)) continue
            val blocker = cells.getOrNull(headers.indexOf("阻塞于")).orEmpty()
            if (Regex("blocked:设备|decision:用户|blocked:人").containsMatchIn("$status $blocker")) {
                assertTrue("台账重复编号：$id", result.add(id))
            }
        }
        return result
    }

    @Test fun statusIsTakenFromEachTablesHeaderNotTheLastCell() {
        val fixture = """
            | ID | 事项 | 现状与证据 | 阻塞于 | 状态 |
            | OI-C2 | 真实读数 | readback | `blocked:设备` | `open` |
            | OI-C3 | 历史已验 | old | `blocked:设备` | `closed` |
            | OI-E5 | 签名执行 | ready | `blocked:人` | `open` |
            | ~~OI-H13~~ | 已解决 | old | — | `closed` | 原条件 | 用户 | `decision:用户` |
            | ID | 主题 | 状态 | 出处 |
            | OI-K46b | 无关行点击 | `blocked:设备` | report.md |
            | OI-K53 | 取舍 | `wontfix` | decision:用户 是旧记录 |
            | OI-I1 | 仓库地址 | `decision:用户` | report.md |
        """.trimIndent()
        assertEquals(setOf("OI-C2", "OI-E5", "OI-K46b", "OI-I1"), wantedItems(fixture.lines()))
    }

    @Test fun inlineCodePipesStayInsideTheirColumn() {
        assertEquals(setOf("OI-C9a"), wantedItems(listOf(
            "| ID | 事项 | 现状与证据 | 阻塞于 | 状态 |",
            "| **OI-C9a** | `signature|privileged` | evidence | `blocked:设备` | `open` |"
        )))
    }

    @Test
    fun theAcceptanceChecklistCoversEveryDeviceItem() {
        val dir = docs() ?: return
        val wanted = wantedItems(File(dir, "open-items.md").readLines())
        assertTrue("台账里应该有真机项", wanted.isNotEmpty())

        val accept = File(dir, "final-acceptance.md")
        assertTrue("final-acceptance.md 不存在", accept.isFile)
        val text = accept.readText()
        assertTrue("验收文档缺自动生成段落（跑 tools/gen-acceptance.ps1）", text.contains(begin))
        val section = text.substring(text.indexOf(begin), text.indexOf(end))
        val listed = Regex("^\\| (OI-[A-Z]+\\d+[a-z]*) \\|", RegexOption.MULTILINE)
            .findAll(section).map { it.groupValues[1] }.toSet()

        val missing = (wanted - listed).sorted()
        val stale = (listed - wanted).sorted()
        assertTrue("这些真机项没进验收清单（跑 tools/gen-acceptance.ps1）：$missing", missing.isEmpty())
        assertTrue("验收清单里有已经不 blocked 的条目（跑 tools/gen-acceptance.ps1）：$stale", stale.isEmpty())
    }
}
