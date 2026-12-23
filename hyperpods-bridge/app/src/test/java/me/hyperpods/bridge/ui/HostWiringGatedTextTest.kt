package me.hyperpods.bridge.ui

import me.hyperpods.bridge.R
import org.junit.Assert.assertEquals
import org.junit.Test

/** M2：App 已解锁时，gated 不许把用户指去「激活」。 */
class HostWiringGatedTextTest {

    @Test fun unlockedButGatedSaysCannotReadAuthorization() {
        assertEquals(R.string.host_wiring_gated_stale, HostWiringStatus.gatedTextRes(appUnlocked = true))
    }

    @Test fun actuallyLockedPointsAtActivation() {
        assertEquals(R.string.host_wiring_gated, HostWiringStatus.gatedTextRes(appUnlocked = false))
    }
}