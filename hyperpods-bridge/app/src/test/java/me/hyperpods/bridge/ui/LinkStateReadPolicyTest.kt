package me.hyperpods.bridge.ui

import me.hyperpods.bridge.protocol.LinkState
import org.junit.Assert.assertEquals
import org.junit.Test

/** 复核 L4：读失败/没有 control 时不能把旧的「已连接」当当前值。 */
class LinkStateReadPolicyTest {

    @Test fun aStartedBridgeUsesTheFreshRead() {
        assertEquals(LinkState.SYSTEM_ONLY.code(), LinkStateReadPolicy.resolve(true, 1, true, 0))
    }

    @Test fun noControlMeansOfflineNotCached() {
        assertEquals(
            LinkState.OFFLINE.code(),
            LinkStateReadPolicy.resolve(bridgeStarted = true, readState = null, hasControl = false, cachedState = 0)
        )
    }

    @Test fun aTransientBinderErrorKeepsTheLastKnownState() {
        assertEquals(1, LinkStateReadPolicy.resolve(true, null, true, 1))
    }

    @Test fun aStoppedBridgeIsNotReportedAsConnected() {
        assertEquals(0, LinkStateReadPolicy.resolve(false, null, false, 0))
    }
}