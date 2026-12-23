package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.ui.noiseSegmentModes
import org.junit.Assert.*
import org.junit.Test

class NativeModeBinderTest {
    @Test fun originalHostOrderBindsItsOwnModes() {
        assertArrayEquals(intArrayOf(0, 1, 2), NativeModeBinder.plan(listOf("关闭", "降噪", "通透")))
    }

    @Test fun reorderedAppLayoutBindsIdentityNotPosition() {
        assertArrayEquals(intArrayOf(0, 2, -1, 1),
            NativeModeBinder.plan(listOf("关闭", "通透", "自适应", "降噪")))
    }

    @Test fun threeVisibleModesStillBindCorrectly() {
        assertArrayEquals(intArrayOf(2, -1, 1), NativeModeBinder.plan(listOf("通透", "自适应", "降噪")))
    }

    @Test fun repeatedInjectionCannotSwapAncAndTransparency() {
        val reordered = listOf("关闭", "通透", "自适应", "降噪")
        repeat(5) { assertArrayEquals(intArrayOf(0, 2, -1, 1), NativeModeBinder.plan(reordered)) }
    }

    @Test fun unknownChildrenNeverStealAMode() {
        assertArrayEquals(intArrayOf(-1, 2, -1, 1),
            NativeModeBinder.plan(listOf("允许关闭降噪", "通透模式", "", "主动降噪")))
    }

    @Test fun englishLabelsAndWhitespaceKeepIdentity() {
        assertArrayEquals(intArrayOf(2, -1, 1, 0),
            NativeModeBinder.plan(listOf(" Transparency ", "Adaptive", "Noise Cancellation", "Off")))
    }

    @Test fun emptyAndAdaptiveOnlyRowsAreSkipped() {
        assertArrayEquals(IntArray(0), NativeModeBinder.plan(emptyList()))
        assertArrayEquals(intArrayOf(-1), NativeModeBinder.plan(listOf("自适应")))
    }

    @Test fun everyCellPermutationBindsItsOriginalIdentity() {
        val labels = listOf("关闭", "降噪", "通透", "自适应")
        fun permutations(xs: List<String>): List<List<String>> = if (xs.isEmpty()) listOf(emptyList())
            else xs.flatMap { first -> permutations(xs - first).map { listOf(first) + it } }
        permutations(labels).forEach { row ->
            assertArrayEquals(row.toString(), row.map { labels.indexOf(it).takeIf { n -> n < 3 } ?: -1 }.toIntArray(),
                NativeModeBinder.plan(row))
        }
    }

    @Test fun sharedAppOrderPlacesAdaptiveBetweenTransparencyAndAnc() {
        assertEquals(listOf(NoiseMode.TRANSPARENCY, NoiseMode.ADAPTIVE, NoiseMode.NOISE_CANCELLATION),
            noiseSegmentModes(withOff = false, withAdaptive = true))
        assertEquals(listOf(NoiseMode.OFF, NoiseMode.TRANSPARENCY, NoiseMode.ADAPTIVE, NoiseMode.NOISE_CANCELLATION),
            noiseSegmentModes(withOff = true, withAdaptive = true))
    }
}
