package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 双设备开着、又没在放音乐时，App 会把 passive_control 推给蓝牙进程。
 * 这枚状态以前是没有过期的布尔：App 被冻结后再也不刷新，看门狗就永远不重连 A2DP。
 * 对端持有音频那条已经有 10 分钟 TTL，被动控制必须走同一条。
 */
class PeerAudioHoldTest {
    private val ttl = 10 * 60_000L

    @Test
    fun nothingStampedDoesNotSuppress() {
        assertFalse(PeerAudioHold.suppressesA2dpReclaim(0L, 0L, nowMs = 1_000L, ttlMs = ttl))
    }

    @Test
    fun freshPeerHoldSuppresses() {
        assertTrue(PeerAudioHold.suppressesA2dpReclaim(1_000L, 0L, nowMs = 1_000L + ttl - 1, ttlMs = ttl))
    }

    @Test
    fun peerHoldExpiresOnTheTtlBoundary() {
        assertFalse(
            "age == ttl 必须失效，与原先 peerHoldsAudioAtMs 的 < TTL 一致",
            PeerAudioHold.suppressesA2dpReclaim(1_000L, 0L, nowMs = 1_000L + ttl, ttlMs = ttl)
        )
    }

    @Test
    fun freshPassiveHoldSuppressesEvenAfterPeerExpired() {
        assertTrue(
            PeerAudioHold.suppressesA2dpReclaim(
                peerAtMs = 0L,
                passiveAtMs = 5_000L,
                nowMs = 5_000L + ttl - 1,
                ttlMs = ttl,
            )
        )
    }

    @Test
    fun passiveHoldExpiresSoAFrozenAppCannotPinTheWatchdog() {
        assertFalse(
            PeerAudioHold.suppressesA2dpReclaim(
                peerAtMs = 0L,
                passiveAtMs = 5_000L,
                nowMs = 5_000L + ttl,
                ttlMs = ttl,
            )
        )
    }

    @Test
    fun clearingPassiveDropsItImmediately() {
        assertEquals(0L, PeerAudioHold.stamp(asserted = false, nowMs = 9_000L))
        assertFalse(PeerAudioHold.suppressesA2dpReclaim(0L, PeerAudioHold.stamp(false, 9_000L), 9_000L, ttl))
    }

    @Test
    fun aLaterBroadcastRefreshesTheWindow() {
        val first = PeerAudioHold.stamp(true, 1_000L)
        val heartbeat = PeerAudioHold.stamp(true, 1_000L + ttl - 1)
        assertFalse(
            "不刷新的话，到点就失效",
            PeerAudioHold.suppressesA2dpReclaim(0L, first, nowMs = 1_000L + ttl, ttlMs = ttl)
        )
        assertTrue(
            "活着的 App 再广播一次，窗口从新戳重新算",
            PeerAudioHold.suppressesA2dpReclaim(0L, heartbeat, nowMs = 1_000L + ttl, ttlMs = ttl)
        )
    }

    @Test
    fun clockGoingBackwardsDoesNotStick() {
        assertFalse(PeerAudioHold.suppressesA2dpReclaim(10_000L, 0L, nowMs = 9_000L, ttlMs = ttl))
    }

    @Test
    fun nonPositiveTtlNeverSuppresses() {
        assertFalse(PeerAudioHold.suppressesA2dpReclaim(1L, 1L, nowMs = 1L, ttlMs = 0L))
    }

    @Test
    fun bridgeStampsPassiveAndDoesNotTreatItAsForever() {
        val bridge = source("src/main/java/me/hyperpods/bridge/xposed/BluetoothA2dpBridge.kt")
        assertTrue(bridge.contains("PeerAudioHold.suppressesA2dpReclaim("))
        assertTrue(bridge.contains("passiveControlAtMs = PeerAudioHold.stamp("))
        assertTrue(bridge.contains("ttlMs = PEER_AUDIO_TTL_MS"))
        assertFalse(
            "不能再写 if (passiveControl) return true",
            bridge.contains("if (passiveControl) return true")
        )
        assertFalse(bridge.contains("var passiveControl ="))
        val recent = bridge.substringAfter("fun peerHoldsAudioRecently")
            .substringBefore("fun localProfilesUp")
        assertFalse(
            "10 秒锐窗口只看对端戳，不能把被动控制算进去（那会吞掉开盖弹窗）",
            recent.contains("passiveControl")
        )
    }

    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile ||
                File(dir, "app/src/main/AndroidManifest.xml").isFile
            ) {
                val nested = File(dir, relative)
                if (nested.isFile) return nested.readText()
                val underApp = File(dir, "app/$relative")
                if (underApp.isFile) return underApp.readText()
            }
            dir = dir.parentFile
        }
        throw AssertionError("找不到 $relative")
    }
}
