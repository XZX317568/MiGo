package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

/** 事实记录器本身不碰 Android API（广播注册除外），这里只验证记录与判定的语义。 */
class LinkDropEvidenceTest {
    private val addr = "02:AC:ED:00:00:01"

    @Test fun dropThenRetryThenConnectedIsStale() {
        LinkDropEvidence.noteDrop(addr, FastConnectFalseFailPolicy.REASON_LOW_RESOURCES)
        LinkDropEvidence.noteRetry(addr)
        LinkDropEvidence.noteConnected(addr)
        assertTrue(LinkDropEvidence.staleFailure(addr))
    }

    @Test fun dropWithoutRetryIsNotStale() {
        val a = "02:AC:ED:00:00:02"
        LinkDropEvidence.noteDrop(a, FastConnectFalseFailPolicy.REASON_LOW_RESOURCES)
        assertFalse(LinkDropEvidence.staleFailure(a))
    }

    @Test fun unknownReasonIsNeverStale() {
        val a = "02:AC:ED:00:00:03"
        LinkDropEvidence.noteDrop(a, null)
        LinkDropEvidence.noteRetry(a)
        LinkDropEvidence.noteConnected(a)
        assertFalse(LinkDropEvidence.staleFailure(a))
    }

    @Test fun userClosedLidIsNotStale() {
        val a = "02:AC:ED:00:00:04"
        LinkDropEvidence.noteDrop(a, FastConnectFalseFailPolicy.REASON_USER_TERMINATED)
        LinkDropEvidence.noteRetry(a)
        LinkDropEvidence.noteConnected(a)
        assertFalse(LinkDropEvidence.staleFailure(a))
    }

    @Test fun noRecordedFactsMeansNoSuppression() {
        assertFalse(LinkDropEvidence.staleFailure("02:AC:ED:00:00:05"))
    }

    @Test fun profileDisconnectedClearsConnectedFact() {
        val a = "02:AC:ED:00:00:06"
        LinkDropEvidence.noteDrop(a, FastConnectFalseFailPolicy.REASON_LOW_RESOURCES)
        LinkDropEvidence.noteRetry(a)
        LinkDropEvidence.noteConnected(a)
        assertTrue(LinkDropEvidence.staleFailure(a))
        LinkDropEvidence.noteProfileState(a, android.bluetooth.BluetoothProfile.A2DP,
            android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
        assertFalse(LinkDropEvidence.staleFailure(a))
    }

    @Test fun aSecondDropDoesNotInheritTheFirstRetry() {
        val a = "02:AC:ED:00:00:07"
        LinkDropEvidence.noteDrop(a, FastConnectFalseFailPolicy.REASON_LOW_RESOURCES)
        LinkDropEvidence.noteRetry(a)
        LinkDropEvidence.noteConnected(a)
        // 新一轮断开：上一轮的"栈重连过"不能借用。
        LinkDropEvidence.noteDrop(a, FastConnectFalseFailPolicy.REASON_LOW_RESOURCES)
        assertFalse(LinkDropEvidence.staleFailure(a))
    }

    @Test fun callerSuppliedConnectionStateOverridesTheRecordedOne() {
        val a = "02:AC:ED:00:00:08"
        LinkDropEvidence.noteDrop(a, FastConnectFalseFailPolicy.REASON_LOW_RESOURCES)
        LinkDropEvidence.noteRetry(a)
        // 记录里还没置"已连"，但调用方问到此刻确实连着。
        assertTrue(LinkDropEvidence.staleFailure(a, connectedNow = true))
        assertFalse(LinkDropEvidence.staleFailure(a, connectedNow = false))
    }
}
