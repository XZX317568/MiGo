package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PauseGateTest {
    @Test
    fun earRemovalPausesEvenWhenTheUserWasListening() {
        assertTrue(PauseGate.shouldPause(musicActive = true, userPlayedTheMedia = true, force = true))
    }

    @Test
    fun automaticPauseDoesNotStealActiveListening() {
        assertFalse(PauseGate.shouldPause(musicActive = true, userPlayedTheMedia = true, force = false))
    }

    @Test
    fun nothingPlayingIsNotAPause() {
        assertFalse(PauseGate.shouldPause(musicActive = false, userPlayedTheMedia = false, force = true))
    }
}