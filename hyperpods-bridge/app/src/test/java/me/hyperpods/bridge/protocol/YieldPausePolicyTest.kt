package me.hyperpods.bridge.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** K179：只有音频源明确是对端才发暂停；未知/NONE/本机都不动手。 */
class YieldPausePolicyTest {

    private val local = "02:AC:ED:00:00:01"
    private val peer = "02:AC:ED:00:00:02"

    @Test fun peerSourceIsEvidence() {
        assertTrue(YieldPausePolicy.shouldPause(peer, true, local, setOf(peer)))
    }

    @Test fun localSourceIsNotEvidence() {
        assertFalse(YieldPausePolicy.shouldPause(local, true, local, setOf(peer)))
    }

    @Test fun unknownOrNoneIsNotEvidence() {
        assertFalse(YieldPausePolicy.shouldPause(null, false, local, setOf(peer)))
        assertFalse(YieldPausePolicy.shouldPause(peer, false, local, setOf(peer)))
    }

    @Test fun unknownMacOrUnknownPeerIsNotEvidence() {
        assertFalse(YieldPausePolicy.shouldPause("", true, local, setOf(peer)))
        assertFalse(YieldPausePolicy.shouldPause(peer, true, local, emptySet()))
    }

    @Test fun macComparisonIgnoresCaseSpacesAndSeparators() {
        assertTrue(YieldPausePolicy.shouldPause(" 02:ac:ed:00:00:02 ", true, local, setOf("02:AC:ED:00:00:02")))
        // 复核 L4：不同包的格式可能没冒号/有大写；只比十六进制字符。
        assertTrue(YieldPausePolicy.shouldPause("02-AC-ED-00-00-02", true, local, setOf("02aced000002")))
    }
}