package me.hyperpods.bridge.xposed

import org.junit.Assert.*
import org.junit.Test

/**
 * 现场基准（2026-11-11 19:45，`dumpsys bluetooth_manager`）：
 * 44.482 ACL 以 0x14 断开 → 44.484 栈重连 → 47.638 HFP 就绪。
 * 面板在 44.49 那一刻按失败渲染，这就是「第一次显示连接失败」。
 */
class FastConnectFalseFailPolicyTest {
    private fun defer(
        reason: Int? = FastConnectFalseFailPolicy.REASON_LOW_RESOURCES,
        retried: Boolean = true,
        connected: Boolean = true,
        since: Long = 2_400L
    ) = FastConnectFalseFailPolicy.shouldDeferFailure(reason, retried, connected, since)

    @Test fun lowResourcesThenRetriedAndConnectedIsNotAFailure() {
        // 19:45 现场原样：0x14 断开 2 秒后栈已重连并就绪。
        assertTrue(defer())
    }
    @Test fun unknownDropReasonNeverSuppresses() {
        // 没有原因就照原样画失败：宁可多显示一次，也不猜。
        assertFalse(defer(reason = null))
    }
    @Test fun userClosedLidIsARealEnd() {
        assertFalse(defer(reason = FastConnectFalseFailPolicy.REASON_USER_TERMINATED))
        assertFalse(defer(reason = FastConnectFalseFailPolicy.REASON_USER_TERMINATED_REMOTE))
    }
    @Test fun stackDidNotRetryMeansTheFailureStands() {
        // 只有 0x14、栈没再发起：真的没下文。
        assertFalse(defer(retried = false))
    }
    @Test fun retriedButStillNotConnectedIsUnknownNotSuccess() {
        // 栈重连了但此刻没连上：结果是未知，让 ROM 自己报。
        assertFalse(defer(connected = false))
    }
    @Test fun outsideTheWindowIsASeparateAttempt() {
        assertFalse(defer(since = FastConnectFalseFailPolicy.RECONNECT_WINDOW_MS + 1))
        assertTrue(defer(since = FastConnectFalseFailPolicy.RECONNECT_WINDOW_MS))
    }
    @Test fun negativeElapsedIsRejected() {
        assertFalse(defer(since = -1))
    }
    @Test fun onlyTransientReasonsQualify() {
        assertTrue(FastConnectFalseFailPolicy.isTransient(FastConnectFalseFailPolicy.REASON_LOW_RESOURCES))
        assertTrue(FastConnectFalseFailPolicy.isTransient(FastConnectFalseFailPolicy.REASON_PAGE_TIMEOUT))
        assertTrue(FastConnectFalseFailPolicy.isTransient(FastConnectFalseFailPolicy.REASON_LMP_TIMEOUT))
        assertFalse(FastConnectFalseFailPolicy.isTransient(FastConnectFalseFailPolicy.REASON_USER_TERMINATED))
        assertFalse(FastConnectFalseFailPolicy.isTransient(0))
        assertFalse(FastConnectFalseFailPolicy.isTransient(0x05))
    }
    @Test fun pageTimeoutThatLaterSucceedsIsAlsoTransient() {
        // 19:41 那次同样是先被拒再自愈；0x08 也要能压住。
        assertTrue(defer(reason = FastConnectFalseFailPolicy.REASON_PAGE_TIMEOUT))
    }
}
