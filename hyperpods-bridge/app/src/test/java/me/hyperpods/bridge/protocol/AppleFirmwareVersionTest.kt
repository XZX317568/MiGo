package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppleFirmwareVersionTest {
    @Test fun packedBuildsUseApplesShortLabel() {
        assertEquals("9A348", AppleFirmwareVersion.format("9442752"))
        assertEquals("9B47", AppleFirmwareVersion.format("9503472"))
        assertEquals("7B21", AppleFirmwareVersion.format("7405904"))
    }

    @Test fun majorVersionIsBcdAndSuffixUsesTheLowNibble() {
        assertEquals("10B47", AppleFirmwareVersion.format(0x10102F0.toString()))
        assertEquals("9B47a", AppleFirmwareVersion.format(0x9102F1.toString()))
        assertEquals("9B47o", AppleFirmwareVersion.format(0x9102FF.toString()))
    }

    @Test fun existingLabelsAndInternalVersionsStayIntact() {
        for (value in listOf("6A321", "8A123", "9A456", "9B47a", "6.1.0")) {
            assertEquals(value, AppleFirmwareVersion.format(value))
        }
        assertEquals("9B47", AppleFirmwareVersion.format(" 9503472 "))
    }

    @Test fun malformedOrOutOfRangeValuesRemainReadable() {
        for (value in listOf("", "unknown", "9B?", "-9503472", "+9503472", "9503472.0",
            "1048575", "268435456", "999999999999999999", 0xA102F0.toString())) {
            assertEquals(value, AppleFirmwareVersion.format(value))
        }
    }

    @Test fun informationPrefersShortLabelThenPackedBuildOverInternalVersion() {
        assertEquals("9B47", AppleFirmwareVersion.select("9.1.47", "9.1.47.0", "9503472"))
        assertEquals("8A123", AppleFirmwareVersion.select("9503472", "8A123", "9.1.47"))
        assertEquals("9.1.47", AppleFirmwareVersion.select("", "9.1.47", "unknown"))
        assertNull(AppleFirmwareVersion.select("", " ", ""))
    }
}
