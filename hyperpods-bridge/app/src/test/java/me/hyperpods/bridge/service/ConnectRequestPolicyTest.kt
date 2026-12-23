package me.hyperpods.bridge.service

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.assertEquals
import org.junit.Test

/** K181：重连请求的可判失败要先有出口，而不是恒返回 0。 */
class ConnectRequestPolicyTest {

    @Test fun selectedDeviceMustBeAnExactBondedAddress() {
        val target = "AA:BB:CC:DD:EE:01"
        assertEquals(AirPodsResult.OK, ConnectRequestPolicy.checkSelected(true, true, " aa:bb:cc:dd:ee:01 ", setOf(target)))
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, ConnectRequestPolicy.checkSelected(true, true, target, setOf("AA:BB:CC:DD:EE:02")))
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, ConnectRequestPolicy.checkSelected(true, true, target, emptySet()))
    }

    @Test fun selectedDeviceCannotBypassPermissionOrUnavailableAdapter() {
        val target = "AA:BB:CC:DD:EE:01"
        assertEquals(AirPodsResult.ERR_PERMISSION, ConnectRequestPolicy.checkSelected(false, true, target, setOf(target)))
        assertEquals(AirPodsResult.ERR_NOT_READY, ConnectRequestPolicy.checkSelected(true, false, target, setOf(target)))
        assertEquals(AirPodsResult.ERR_NOT_READY, ConnectRequestPolicy.checkSelected(true, true, target, null))
    }

    @Test fun malformedAndMissingAddressesAreRejected() {
        listOf(null, "", "AirPods", "AA:BB:CC:DD:EE", "GG:BB:CC:DD:EE:FF", "00:00:00:00:00:00").forEach {
            assertEquals(AirPodsResult.ERR_INVALID_ARG, ConnectRequestPolicy.checkSelected(true, true, it, emptySet()))
        }
    }

    @Test fun happyPathPasses() {
        assertEquals(AirPodsResult.OK, ConnectRequestPolicy.check(true, true, 3))
    }

    @Test fun missingPermissionIsReported() {
        assertEquals(AirPodsResult.ERR_PERMISSION, ConnectRequestPolicy.check(false, true, 3))
    }

    @Test fun bluetoothOffIsReported() {
        assertEquals(AirPodsResult.ERR_NOT_READY, ConnectRequestPolicy.check(true, false, 3))
    }

    @Test fun noBondedDeviceIsReported() {
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, ConnectRequestPolicy.check(true, true, 0))
    }
}
