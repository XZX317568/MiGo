package me.hyperpods.bridge.head.comms

import org.junit.Assert.*
import org.junit.Test

class HeadAppOpModeTest {
    @Test fun parsesActualModesWithoutTreatingErrorsAsDefaults() {
        assertEquals("allow", HeadAppOpMode.parse("code=0\nMANAGE_ONGOING_CALLS: allow; time=+1s"))
        assertEquals("ignore", HeadAppOpMode.parse("code=0\nMANAGE_ONGOING_CALLS: ignore"))
        assertEquals("default", HeadAppOpMode.parse("code=0\nNo operations."))
        assertEquals("default", HeadAppOpMode.parse("code=0\nNo operations.\nDefault mode: default"))
        assertNull(HeadAppOpMode.parse("code=1\nNo operations."))
        assertNull(HeadAppOpMode.parse("su_failed:denied"))
        assertNull(HeadAppOpMode.parse("code=0\nError: Unknown operation MANAGE_ONGOING_CALLS"))
        assertNull(HeadAppOpMode.parse("code=0\nRECORD_AUDIO: allow"))
    }
}
