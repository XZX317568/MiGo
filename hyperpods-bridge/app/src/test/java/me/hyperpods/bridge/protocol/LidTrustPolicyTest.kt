package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The graded trust rule that replaced "an unresolved address is always dropped".
 *
 * The interesting cases are the stale-key ones: the host holds an identity key that no longer
 * resolves, and the paired model still opens its lid a hand's width away.
 */
class LidTrustPolicyTest {

    @Test
    fun aResolvedAddressIsThePairedDeviceEvenWithoutAModelMatch() {
        assertEquals(LidTrust.VERIFIED, LidTrustPolicy.decide(resolved = true, modelMatches = false, rssi = -50))
    }

    @Test
    fun anUnresolvedAddressOfThePairedModelAtTheProximityFloorIsAccepted() {
        assertEquals(LidTrust.PROVISIONAL, LidTrustPolicy.decide(resolved = false, modelMatches = true, rssi = -55))
    }

    @Test
    fun oneDecibelWeakerThanTheProximityFloorIsRejected() {
        assertEquals(LidTrust.REJECTED, LidTrustPolicy.decide(resolved = false, modelMatches = true, rssi = -56))
    }

    @Test
    fun anotherModelIsRejectedEvenAtPointBlankRange() {
        assertEquals(LidTrust.REJECTED, LidTrustPolicy.decide(resolved = false, modelMatches = false, rssi = -40))
    }

    @Test
    fun theHostsOwnRssiFloorWinsOverResolving() {
        assertEquals(LidTrust.REJECTED, LidTrustPolicy.decide(resolved = true, modelMatches = true, rssi = -61))
    }

    @Test
    fun exactlyAtTheHostsFloorStillTrustsAResolvedAddress() {
        // -60 是宿主自己的下限，不是近距离下限：只有解析成功的地址能撑住它。
        assertEquals(LidTrust.VERIFIED, LidTrustPolicy.decide(resolved = true, modelMatches = true, rssi = -60))
    }
}
