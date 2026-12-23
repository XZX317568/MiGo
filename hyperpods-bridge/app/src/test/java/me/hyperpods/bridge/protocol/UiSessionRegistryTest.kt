package me.hyperpods.bridge.protocol

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * [UiSessionRegistry] 的进程内登记表语义。
 *
 * 它是 [ControlConnectionPolicy] 的"用户在不在看界面"输入：进页面 +1、离页面 -1，
 * 任何一边漏调用都不能把状态永久卡成"在用"（那会让控制通道一直自动重连、反复唤醒耳机），
 * 也不能压成负数（那会让真正在前台时反而被判成后台）。因为它是**单例对象**，
 * 这组用例必须自己在 @Before/@After 里 resetForTest，否则会把状态泄漏给别的套件。
 */
class UiSessionRegistryTest {

    @Before
    fun resetBeforeTest() {
        UiSessionRegistry.resetForTest()
    }

    @After
    fun resetAfterTest() {
        UiSessionRegistry.resetForTest()
    }

    @Test
    fun `初始没有任何界面在前台`() {
        assertFalse(
            "初始必须是'后台'：否则控制通道一启动就以为用户在等结果，会立刻唤醒耳机",
            UiSessionRegistry.isAnySurfaceVisible()
        )
    }

    @Test
    fun `进页面加一，离页面减一`() {
        UiSessionRegistry.onSurfaceVisible()
        assertTrue("打开页面后必须立刻算'在用'（电量/模式马上要显示）", UiSessionRegistry.isAnySurfaceVisible())

        UiSessionRegistry.onSurfaceHidden()
        assertFalse(
            "离开页面后必须回到'后台'：否则空闲待命永远不生效，控制通道会被持续拉回",
            UiSessionRegistry.isAnySurfaceVisible()
        )
    }

    @Test
    fun `多个界面同时可见时，关掉一个仍然在用`() {
        // 例如：App 页面 + 系统设置注入页同时挂在前台栈里。
        UiSessionRegistry.onSurfaceVisible()
        UiSessionRegistry.onSurfaceVisible()
        assertTrue(UiSessionRegistry.isAnySurfaceVisible())

        UiSessionRegistry.onSurfaceHidden()
        assertTrue(
            "还有另一个界面在前台，不能被误判为后台而去空闲待命（用户会看到电量突然不刷新）",
            UiSessionRegistry.isAnySurfaceVisible()
        )

        UiSessionRegistry.onSurfaceHidden()
        assertFalse("最后一个界面离开后才算后台", UiSessionRegistry.isAnySurfaceVisible())
    }

    @Test
    fun `多余的 hidden 不会把计数压成负数，之后仍能正常配对`() {
        repeat(5) { UiSessionRegistry.onSurfaceHidden() }
        assertFalse(
            "下限夹 0：漏调 onPause（进程被杀/异常生命周期）不能把状态卡成负数或'在用'",
            UiSessionRegistry.isAnySurfaceVisible()
        )

        UiSessionRegistry.onSurfaceVisible()
        assertTrue(
            "计数从 0 重新算：之前多减的那些不能把真正在前台的这次吃掉",
            UiSessionRegistry.isAnySurfaceVisible()
        )

        repeat(6) { UiSessionRegistry.onSurfaceHidden() }
        assertFalse("再次多减仍然夹 0", UiSessionRegistry.isAnySurfaceVisible())

        UiSessionRegistry.onSurfaceVisible()
        assertTrue("多减之后再进页面仍必须正常工作（不能永久卡死）", UiSessionRegistry.isAnySurfaceVisible())
    }

    @Test
    fun `resetForTest 把状态清回初始`() {
        UiSessionRegistry.onSurfaceVisible()
        UiSessionRegistry.onSurfaceVisible()
        assertTrue(UiSessionRegistry.isAnySurfaceVisible())

        UiSessionRegistry.resetForTest()
        assertFalse(
            "resetForTest 只给单测用：必须能把单例状态清干净，保证套件之间互不污染",
            UiSessionRegistry.isAnySurfaceVisible()
        )
    }

    @Test
    fun `并发成对调用最终归零，不会把计数弄丢`() {
        val threads = (1..8).map {
            Thread {
                repeat(200) {
                    UiSessionRegistry.onSurfaceVisible()
                    UiSessionRegistry.onSurfaceHidden()
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(5_000L) }

        assertFalse(
            "8 个线程各 200 次成对 +1/-1 最终必须回到 0：计数泄漏会让控制通道永远以为'界面在前台'" +
                "而反复唤醒耳机（AtomicInteger 的意义就在这里）",
            UiSessionRegistry.isAnySurfaceVisible()
        )
    }

    @Test
    fun `观察者立即得到现状且只接收整体可见性变化`() {
        val observed = mutableListOf<Boolean>()
        val subscription = UiSessionRegistry.observeVisibility {
            observed += UiSessionRegistry.isAnySurfaceVisible()
        }
        UiSessionRegistry.onSurfaceVisible()
        UiSessionRegistry.onSurfaceVisible()
        UiSessionRegistry.onSurfaceHidden()
        UiSessionRegistry.onSurfaceHidden()
        UiSessionRegistry.onSurfaceHidden()
        assertEquals(listOf(false, true, false), observed)

        subscription.close()
        UiSessionRegistry.onSurfaceVisible()
        assertEquals("停止观察后不再唤醒旧连接循环", listOf(false, true, false), observed)
    }

    @Test
    fun `服务稍晚开始观察仍能看到已经打开的页面`() {
        UiSessionRegistry.onSurfaceVisible()
        val observed = mutableListOf<Boolean>()
        val subscription = UiSessionRegistry.observeVisibility {
            observed += UiSessionRegistry.isAnySurfaceVisible()
        }
        assertEquals(listOf(true), observed)
        subscription.close()
    }
}
