package me.hyperpods.bridge.ui

import me.hyperpods.bridge.IAirPodsControl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [HpControlBus] 的两条硬边界（约束在 bus 层，不是只靠行级置灰 —— 延迟写 / 动态页会绕过视图）：
 *   · 写：**未绑定或未连接**都必须被拒（-1），而且绝不能触达到 api —— 否则就是「提示成功其实没写」；
 *   · [HpControlBus.supportsCapability]：除了型号 / 能力名，还要**耳机连着**才认 ——
 *     否则老服务报着上一次的型号会让不该显示的行漏出来。
 *
 * 假实现**继承 AIDL 生成的 [IAirPodsControl.Default]**（一个纯 Java 类，方法只返回字面量、
 * `asBinder()` 返回 null），不碰 `Stub`/`Binder`、不走反射 —— 在 JUnit + Android stub 下不会触发
 * 「Stub!」初始化异常，只覆盖本测试关心的两个方法。
 */
class HpControlBusTest {

    @After
    fun tearDown() {
        HpControlBus.attach(null)
    }

    private class FakeAirPodsControl(
        private val model: String,
        private val connected: Boolean
    ) : IAirPodsControl.Default() {
        override fun getModelNumber(): String = model
        override fun isConnected(): Boolean = connected
    }

    private fun fakeApi(model: String, connected: Boolean = true): IAirPodsControl =
        FakeAirPodsControl(model, connected)

    // ── 未绑定：写被拒 ───────────────────────────────────────────────────────

    @Test
    fun writeIsRejectedWhileUnboundAndNeverReachesTheApi() {
        HpControlBus.attach(null)
        assertFalse("未绑定就不该是 bound", HpControlBus.isBound)
        var reached = false
        val code = HpControlBus.write {
            reached = true
            0
        }
        assertEquals("未绑定写入必须被拒（-1）", -1, code)
        assertFalse("未绑定时 block 绝不能跑到 api 上", reached)
    }

    @Test
    fun supportsCapabilityIsFalseWhileUnbound() {
        HpControlBus.attach(null)
        for (name in listOf("HRM", "PPE", "LISTENING_MODE", "")) {
            assertFalse("未绑定时 '$name' 必须 false", HpControlBus.supportsCapability(name))
        }
    }

    // ── 已绑定但断连：写被拒、能力不认 ───────────────────────────────────────

    @Test
    fun writeIsRejectedWhileDisconnectedEvenWhenBound() {
        HpControlBus.attach(fakeApi("A3063", connected = false))
        assertTrue("服务还绑着", HpControlBus.isBound)
        assertFalse("但耳机断着", HpControlBus.isConnected)
        var reached = false
        val code = HpControlBus.write {
            reached = true
            0
        }
        assertEquals("绑着但没连 → 写必须被拒（-1）", -1, code)
        assertFalse("断连时不得触达 api 的写方法", reached)
    }

    @Test
    fun supportsCapabilityIsFalseWhileDisconnectedEvenIfTheModelIsKnown() {
        // 老服务可能还报着上一次的型号 —— 不检查连接就会漏显示。
        HpControlBus.attach(fakeApi("A3063", connected = false))
        for (name in listOf("HRM", "PPE", "ADAPTIVE_AUDIO")) {
            assertFalse("耳机没连上时 '$name' 必须 false", HpControlBus.supportsCapability(name))
        }
    }

    // ── 已绑定且连接：写放行，能力跟着型号 ───────────────────────────────────

    @Test
    fun writeGoesThroughWhenBoundAndConnected() {
        HpControlBus.attach(fakeApi("A3063", connected = true))
        var reached = false
        val code = HpControlBus.write {
            reached = true
            0
        }
        assertEquals("连上就该把写交给 api", 0, code)
        assertTrue("block 必须被执行", reached)
    }

    @Test
    fun supportsCapabilityFollowsTheModel() {
        HpControlBus.attach(fakeApi("A3063")) // AirPods Pro 3
        assertTrue(HpControlBus.supportsCapability("HRM"))
        assertTrue(HpControlBus.supportsCapability("PPE"))
        assertTrue(HpControlBus.supportsCapability("ADAPTIVE_AUDIO"))

        HpControlBus.attach(fakeApi("A2931")) // AirPods Pro 2：没有心率 / 听力保护
        assertFalse(HpControlBus.supportsCapability("HRM"))
        assertFalse(HpControlBus.supportsCapability("PPE"))
        assertTrue(HpControlBus.supportsCapability("LISTENING_MODE"))
    }

    @Test
    fun isModelKnownRequiresConnectionAndARecognisedModel() {
        HpControlBus.attach(null)
        assertFalse("未绑定 → 不算认得的型号", HpControlBus.isModelKnown())

        HpControlBus.attach(fakeApi("A3063")) // 连着 + 认得
        assertTrue(HpControlBus.isModelKnown())
        HpControlBus.attach(fakeApi("A1523")) // AirPods 1：认得，虽然能力为空
        assertTrue("已知但能力为空的 AirPods 1 也算认得", HpControlBus.isModelKnown())

        HpControlBus.attach(fakeApi("A0000"))
        assertFalse("没见过的号 → 不认得", HpControlBus.isModelKnown())
        HpControlBus.attach(fakeApi(""))
        assertFalse("型号还没到 → 不认得", HpControlBus.isModelKnown())

        // 这一条是关键：老服务在断连时可能还报着上一次的型号 —— 不检查连接会漏显示通用行。
        HpControlBus.attach(fakeApi("A3063", connected = false))
        assertFalse("断连时哪怕报着已知型号也不认", HpControlBus.isModelKnown())
    }

    // ── 连接状态的短缓存：一屏扇出只读一次 ───────────────────────────────────

    private class CountingControl(private val connected: Boolean) : IAirPodsControl.Default() {
        var connectedReads = 0
            private set

        override fun isConnected(): Boolean {
            connectedReads++
            return connected
        }
    }

    @Test
    fun oneFanOutReadsTheConnectionStateOnlyOnce() {
        HpControlBus.monotonicMs = { 1_000L }
        val api = CountingControl(connected = true)
        HpControlBus.attach(api)
        val base = api.connectedReads
        repeat(20) { assertTrue(HpControlBus.isConnected) }
        assertEquals("同一时间窗内只该多读一次（40+ 行不该各来一次跨进程调用）", base + 1, api.connectedReads)
    }

    @Test
    fun theCachedConnectionStateExpiresWithTheTtl() {
        var now = 1_000L
        HpControlBus.monotonicMs = { now }
        val api = CountingControl(connected = true)
        HpControlBus.attach(api)
        val base = api.connectedReads
        assertTrue(HpControlBus.isConnected)
        now += ConnectedReadCache.TTL_MS + 1L
        assertTrue(HpControlBus.isConnected)
        assertEquals("过了 TTL 必须重新读", base + 2, api.connectedReads)
    }

    @Test
    fun aNewBindingNeverServesThePreviousSessionsConnectionState() {
        HpControlBus.monotonicMs = { 1_000L }
        HpControlBus.attach(CountingControl(connected = true))
        assertTrue(HpControlBus.isConnected)
        HpControlBus.attach(CountingControl(connected = false))
        assertFalse("重新绑定必须立刻看到新状态（缓存要失效）", HpControlBus.isConnected)
    }

    @Test
    fun supportsCapabilityFailsClosedForUnknownModelOrName() {
        HpControlBus.attach(fakeApi("A3063"))
        assertFalse("空能力名 → false", HpControlBus.supportsCapability(""))
        assertFalse("非法能力名 → false", HpControlBus.supportsCapability("bogus"))
        assertFalse("大小写不对 → false", HpControlBus.supportsCapability("hrm"))

        HpControlBus.attach(fakeApi(""))       // 型号还没到（AACP INFORMATION 未至）
        assertFalse("型号还没到 → false", HpControlBus.supportsCapability("HRM"))
        HpControlBus.attach(fakeApi("A0000"))  // 从没见过的号
        assertFalse("未知型号 → false", HpControlBus.supportsCapability("HRM"))
    }
}