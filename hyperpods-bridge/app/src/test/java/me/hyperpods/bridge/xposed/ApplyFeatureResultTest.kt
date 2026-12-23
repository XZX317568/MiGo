package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Result-code contracts; actual listener rejection and rollback run in NativeFeaturePageReplayTest. */
class ApplyFeatureResultTest {

    @Test
    fun `only AirPodsResult OK counts as accepted`() {
        assertTrue("OK(0) 是唯一「指令已发出」的返回码", FeatureUiInjector.applyFeatureAccepted(AirPodsResult.OK))
        assertFalse("ERR_PROTOCOL", FeatureUiInjector.applyFeatureAccepted(AirPodsResult.ERR_PROTOCOL))
        assertFalse("ERR_NOT_CONNECTED", FeatureUiInjector.applyFeatureAccepted(AirPodsResult.ERR_NOT_CONNECTED))
        assertFalse("ERR_INVALID_ARG", FeatureUiInjector.applyFeatureAccepted(AirPodsResult.ERR_INVALID_ARG))
        assertFalse("未知负码", FeatureUiInjector.applyFeatureAccepted(-99))
    }

    @Test
    fun `eq reset keeps the first failure`() {
        assertEquals(AirPodsResult.ERR_PROTOCOL, FeatureUiInjector.eqResetCode(AirPodsResult.ERR_PROTOCOL, AirPodsResult.OK))
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, FeatureUiInjector.eqResetCode(AirPodsResult.OK, AirPodsResult.ERR_NOT_CONNECTED))
        assertEquals(AirPodsResult.OK, FeatureUiInjector.eqResetCode(AirPodsResult.OK, AirPodsResult.OK))
    }

}
