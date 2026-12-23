package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

class NativeModeRowGeometryTest {
    @Test fun phoneRowKeepsCirclesInsideTheirCellsAndSeparatesCapsule() {
        val cells = NativeModeRowGeometry.cells(1196, 3, 1, 3.1875f)
        assertEquals(1196, cells.sumOf { it.width + it.left + it.right })
        assertTrue(cells.first().width >= 188)
        assertTrue(cells.last().width >= 188)
        assertTrue(cells[1].width in 580..640)
        assertTrue(cells[0].right + cells[1].left >= 24)
        assertTrue(cells[1].right + cells[2].left >= 24)
        assertTrue(kotlin.math.abs(cells[0].width - cells[2].width) <= 1)
    }

    @Test fun hiddenOffAndVisibleOffBothFitWithoutOverflow() {
        for (density in listOf(1f, 2f, 3.1875f)) for (count in listOf(3, 4)) {
            val total = (320 * density).toInt()
            val cells = NativeModeRowGeometry.cells(total, count, count - 2, density)
            assertEquals(total, cells.sumOf { it.width + it.left + it.right })
            assertTrue(cells.all { it.width >= 48 * density })
            assertTrue(cells[count - 2].width > 80 * density)
        }
    }

    @Test fun unselectedRowIsEvenAndRepeatedLayoutsDoNotAccumulateGaps() {
        val first = NativeModeRowGeometry.cells(1196, 3, -1, 3.1875f)
        repeat(10) { assertEquals(first, NativeModeRowGeometry.cells(1196, 3, -1, 3.1875f)) }
        assertTrue(first.maxOf { it.width } - first.minOf { it.width } <= 2)
    }

    @Test fun emptyAndNarrowRowsNeverProduceNegativeWidths() {
        assertTrue(NativeModeRowGeometry.cells(0, 0, -1, 3f).isEmpty())
        for (total in listOf(0, 2, 15, 48)) {
            val cells = NativeModeRowGeometry.cells(total, 4, 2, 3f)
            assertEquals(total, cells.sumOf { it.width + it.left + it.right })
            assertTrue(cells.all { it.width >= 0 })
        }
    }
}
