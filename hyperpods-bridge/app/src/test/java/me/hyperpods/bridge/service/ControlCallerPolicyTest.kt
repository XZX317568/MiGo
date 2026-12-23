package me.hyperpods.bridge.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OI-E6：控制服务的调用方判据。
 *
 * uid 取值参考真机实测：本模块 `me.hyperpods.bridge.debug` = **10298**
 * （`dumpsys activity broadcasts` 里的 `me.hyperpods.bridge.debug/10298/u0`），
 * 设置进程 = 1000（system），蓝牙 = 1002，shell = 2000，普通第三方 App ≥ 10000。
 */
class ControlCallerPolicyTest {

    private val selfUid = 10298

    @Test
    fun `self is trusted`() {
        assertTrue(ControlCallerPolicy.isTrusted(selfUid, selfUid))
    }

    @Test
    fun `root system and bluetooth are trusted`() {
        assertTrue("root", ControlCallerPolicy.isTrusted(0, selfUid))
        assertTrue("system/设置进程", ControlCallerPolicy.isTrusted(1000, selfUid))
        assertTrue("bluetooth", ControlCallerPolicy.isTrusted(1002, selfUid))
    }

    @Test
    fun `other uids are refused`() {
        // shell(2000)、radio(1001)、media(1013)、以及任意普通 App（≥10000）与"另一个 App 恰好相邻的 uid"
        for (uid in listOf(2000, 1001, 1013, 10000, 10001, 10299, 10500, 20000)) {
            assertFalse("uid=$uid 不该被信任", ControlCallerPolicy.isTrusted(uid, selfUid))
        }
    }

    @Test
    fun `self uid is trusted even if it looks like a normal app`() {
        // 换一个"看起来像普通 App"的 selfUid，判据仍应放行自己
        assertTrue(ControlCallerPolicy.isTrusted(10500, 10500))
        assertFalse(ControlCallerPolicy.isTrusted(10500, 10501))
    }

    /**
     * 融合设备中心的 uid 是**运行期解析**后传进来的（实机 10183，和 `com.milink.crossdeviceservice`
     * 共用）。它没有我们的签名，无法用签名权限兜住；这条放行只被"原生卡片噪声按钮"中转使用。
     */
    @Test
    fun `hub uid is trusted only when resolved and passed in`() {
        val hubUid = 10183
        assertFalse("没解析出来之前不得放行", ControlCallerPolicy.isTrusted(hubUid, selfUid))
        assertTrue(
            "提供了解析结果后放行",
            ControlCallerPolicy.isTrusted(hubUid, selfUid, setOf(hubUid))
        )
        assertFalse("不影响其它普通 App", ControlCallerPolicy.isTrusted(10184, selfUid, setOf(hubUid)))
    }
}
