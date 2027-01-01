package me.hyperpods.bridge.protocol

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CompatibilityTableTest {
    @Test
    fun repositoryTableMatchesRuntimeRegistry() {
        val expected = AirPodsModels.all.flatMap { model ->
            model.modelNumbers.map { number ->
                assertSame("Registry lookup for $number", model, AirPodsModels.of(number))
                number.uppercase() to model.name
            }
        }.toMap()
        val problems = compatibilityProblems(compatibilityFile(workingDirectory()).readText(), expected)
        assertEquals(problems.joinToString("\n", prefix = "COMPATIBILITY.md:\n"), emptyList<String>(), problems)
    }

    @Test
    fun findsTableFromAppGradleProjectOrRepositoryRoot() {
        val file = compatibilityFile(workingDirectory())
        val root = requireNotNull(file.parentFile)
        for (relative in listOf(".", "hyperpods-bridge", "hyperpods-bridge/app")) {
            assertEquals(file, compatibilityFile(root.resolve(relative)))
        }
    }

    @Test
    fun formattingOrderAndNumbersOutsideTheModelColumnDoNotMatter() {
        val markdown = """
            A9999 in prose is not a model in the table.

            | Other | Table |
            | --- | --- |
            | AirPods A9999 | A9999 |

            验证情况 | 款式 | **型号编号**
            :--- | ---: | ---
            仅 A9999 实测 | **AirPods 4（降噪版）** | __A4002__、
              A4001
            待实测 A9998 \| A9997 | AirPods 5<br />— 无线充电盒版 | A5001,<br /> A5002
            待实测 | **AirPods Pro 1** | A1001
        """.trimIndent()
        val expected = mapOf(
            "A1001" to "AirPods Pro",
            "A4001" to "AirPods 4 (降噪)", "A4002" to "AirPods 4 (降噪)",
            "A5001" to "AirPods 5 (无线充电盒)", "A5002" to "AirPods 5 (无线充电盒)",
        )
        assertEquals(emptyList<String>(), compatibilityProblems(markdown, expected))
    }

    @Test
    fun reportsMissingExtraAndRepeatedNumbersAndStyles() {
        val markdown = """
            | 款式 | 型号编号 | 验证情况 |
            | --- | --- | --- |
            | AirPods 1 | A1001、**A1001**、A9999 | A1002 |
            | AirPods 1 | A1001 | 待实测 |
            | AirPods 3 | A3001 | 待实测 |
        """.trimIndent()
        assertEquals(
            listOf(
                "line 3: duplicate model A1001 (first on line 3)",
                "line 3: unexpected model A9999 in AirPods 1",
                "line 4: duplicate style AirPods 1 (first on line 3)",
                "line 4: duplicate model A1001 (first on line 3)",
                "line 5: unexpected style AirPods 3",
                "line 5: unexpected model A3001 in AirPods 3",
                "missing style AirPods 2",
                "missing model A1002 from AirPods 1",
                "missing model A2001 from AirPods 2",
            ),
            compatibilityProblems(markdown, sampleRegistry),
        )
    }

    @Test
    fun reportsBothSidesOfASwapWithUnchangedTotals() {
        val markdown = """
            | 款式 | 型号编号 |
            | --- | --- |
            | AirPods 1 | A1001、A2001 |
            | AirPods 2 | A1002 |
        """.trimIndent()
        assertEquals(
            listOf(
                "line 3: A2001 is in AirPods 1; registry: AirPods 2",
                "line 4: A1002 is in AirPods 2; registry: AirPods 1",
            ),
            compatibilityProblems(markdown, sampleRegistry),
        )
    }

    @Test
    fun reportsMissingTableAndModelCellWithoutNumbers() {
        assertEquals(
            listOf("missing compatibility table with 款式 and 型号编号 columns"),
            compatibilityProblems("A1001、A1002、A2001", sampleRegistry),
        )
        val markdown = """
            | 款式 | 型号编号 | 验证情况 |
            | --- | --- | --- |
            | AirPods 1 | — | A1001、A1002 |
            | AirPods 2 | A2001 | 待实测 |
        """.trimIndent()
        assertEquals(
            listOf(
                "line 3: no model numbers for AirPods 1",
                "missing model A1001 from AirPods 1",
                "missing model A1002 from AirPods 1",
            ),
            compatibilityProblems(markdown, sampleRegistry),
        )
    }

    private val sampleRegistry = mapOf(
        "A1001" to "AirPods 1", "A1002" to "AirPods 1", "A2001" to "AirPods 2",
    )

    private fun workingDirectory() = File(System.getProperty("user.dir") ?: ".")

    private fun compatibilityFile(start: File): File {
        // Find the checkout independently of the document so a missing file fails at the right path.
        val root = generateSequence(start.canonicalFile) { it.parentFile }.firstOrNull {
            it.resolve("hyperpods-bridge/app/src/main/AndroidManifest.xml").isFile
        } ?: throw AssertionError("Cannot locate the MiGo repository from $start")
        return root.resolve("COMPATIBILITY.md")
    }
}

private fun compatibilityProblems(markdown: String, expected: Map<String, String>): List<String> {
    val lines = markdown.lines()
    val headerIndex = (0 until lines.lastIndex).firstOrNull { i ->
        val headers = tableCells(lines[i]).map(::styleKey)
        val separators = tableCells(lines[i + 1])
        "款式" in headers && "型号编号" in headers &&
            separators.size == headers.size && separators.all(tableDivider::matches)
    } ?: return listOf("missing compatibility table with 款式 and 型号编号 columns")

    val headers = tableCells(lines[headerIndex]).map(::styleKey)
    val styleColumn = headers.indexOf("款式")
    val numberColumn = headers.indexOf("型号编号")
    val problems = mutableListOf<String>()
    val expectedStyles = expected.values.associateBy(::styleKey)
    val seenStyles = mutableMapOf<String, Int>()
    val seenNumbers = mutableMapOf<String, Int>()
    var i = headerIndex + 2
    while (i < lines.size && '|' in lines[i]) {
        val line = i + 1
        var row = lines[i++]
        // A wrapped cell can leave columns incomplete or end the line on a list separator.
        while ((tableCells(row).size < headers.size || row.trimEnd().lastOrNull() in listSeparators) &&
            i < lines.size &&
            lines[i].isNotBlank() && !lines[i].trimStart().startsWith('|')
        ) {
            row += " " + lines[i++].trim()
        }
        val cells = tableCells(row)
        if (cells.size != headers.size) {
            problems += "line $line: wrong number of table cells"
            continue
        }
        val rawStyle = cells[styleColumn]
        val key = styleKey(rawStyle)
        val style = expectedStyles[key] ?: rawStyle
        val firstStyle = seenStyles.putIfAbsent(key, line)
        if (firstStyle != null) problems += "line $line: duplicate style $style (first on line $firstStyle)"
        if (key !in expectedStyles) problems += "line $line: unexpected style $style"

        val numberCell = underscoreBold.replace(cells[numberColumn], "$1")
        val numbers = modelNumber.findAll(numberCell).map { it.value.uppercase() }.toList()
        if (numbers.isEmpty()) problems += "line $line: no model numbers for $style"
        for (number in numbers) {
            val firstNumber = seenNumbers.putIfAbsent(number, line)
            if (firstNumber != null) problems += "line $line: duplicate model $number (first on line $firstNumber)"
            val registered = expected[number]
            when {
                registered == null -> problems += "line $line: unexpected model $number in $style"
                key != styleKey(registered) -> problems += "line $line: $number is in $style; registry: $registered"
            }
        }
    }
    for ((key, style) in expectedStyles) {
        if (key !in seenStyles) problems += "missing style $style"
    }
    for ((number, style) in expected) {
        if (number !in seenNumbers) problems += "missing model $number from $style"
    }
    return problems
}

private val listSeparators = setOf(',', '、', '，', ';', '；')
private val lineBreak = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
private val tableDivider = Regex(":?-{3,}:?")
private val underscoreBold = Regex("__([^_]+)__")
private val modelNumber = Regex("(?<![a-z0-9_])a[0-9]+(?![a-z0-9_])", RegexOption.IGNORE_CASE)
private val cellSeparator = Regex("(?<!\\\\)\\|")
private fun tableCells(row: String): List<String> =
    row.trim().removePrefix("|").removeSuffix("|").split(cellSeparator).map(String::trim)

// The document names first-gen Pro explicitly and adds 版 to the two variant labels.
private fun styleKey(label: String): String {
    val key = lineBreak.replace(label, "").lowercase().filter(Char::isLetterOrDigit)
    return when (key) {
        "airpodspro" -> "airpodspro1"
        "airpods4降噪版" -> "airpods4降噪"
        "airpods5无线充电盒版" -> "airpods5无线充电盒"
        else -> key
    }
}
