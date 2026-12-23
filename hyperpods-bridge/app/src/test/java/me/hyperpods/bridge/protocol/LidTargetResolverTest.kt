package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Which device a lid opening is about — including the case that used to disable the trigger
 * outright once a second pair of AirPods had ever been seen by the host.
 */
class LidTargetResolverTest {

    private val one = listOf("02:AC:ED:00:00:01")

    @Test
    fun nothingKnownAndNoSheetStaysUnresolved() {
        assertNull(LidTargetResolver.resolve(emptyList(), null))
    }

    @Test
    fun theOpenSheetsTargetWinsOverKnownModels() {
        assertEquals("02:AC:ED:00:00:02", LidTargetResolver.resolve(one, "02:AC:ED:00:00:02"))
    }

    @Test
    fun aSingleKnownModelResolvesWithoutASheet() {
        assertEquals("02:AC:ED:00:00:01", LidTargetResolver.resolve(one, null))
    }

    @Test
    fun twoKnownModelsDoNotGuess() {
        assertNull(LidTargetResolver.resolve(listOf("02:AC:ED:00:00:01", "02:AC:ED:00:00:02"), null))
    }

    @Test
    fun twoKnownModelsResolveThroughTheOpenSheet() {
        assertEquals(
            "02:AC:ED:00:00:02",
            LidTargetResolver.resolve(listOf("02:AC:ED:00:00:01", "02:AC:ED:00:00:02"), "02:AC:ED:00:00:02")
        )
    }

    @Test
    fun anEmptySheetTargetIsNotAnAddress() {
        assertEquals("02:AC:ED:00:00:01", LidTargetResolver.resolve(one, ""))
    }
}
