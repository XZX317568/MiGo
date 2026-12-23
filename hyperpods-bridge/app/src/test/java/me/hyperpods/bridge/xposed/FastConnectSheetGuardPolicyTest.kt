package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 快连弹窗判据的**纯函数**用例 + 源码接线钉住（2026-10-18 去竞态批次）。
 *
 * 为什么把"纯策略"和"源码接线"放同一套：本项目没有 androidTest / 无 Robolectric，
 * 真机上真正决定行为的恰恰是"判据从哪里取数"——只测纯函数会漏掉"入参接错了"这类回归
 * （本项目最老的坑就是"看着有、其实没接上"）。
 */
class FastConnectSheetGuardPolicyTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return File(dir, rel).readText()
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private val guard: String
        get() = source("src/main/java/me/hyperpods/bridge/xposed/FastConnectSheetGuard.kt")

    private val bridge: String
        get() = source("src/main/java/me/hyperpods/bridge/xposed/BluetoothA2dpBridge.kt")

    /** 与生产调用同一个三参纯函数；没给的项按"未知 = false"传。 */
    private fun suppress(
        mediaActive: Boolean = false,
        profilesConnected: Boolean = false,
        peerHoldsAudio: Boolean = false
    ): Boolean = FastConnectInterruptionPolicy.shouldSuppressSheet(
        mediaActive,
        profilesConnected,
        peerHoldsAudio
    )

    @Test
    fun playbackSuppressesTheSheet() {
        assertTrue("正在放声音 → 不弹", suppress(mediaActive = true))
    }

    @Test
    fun locallyKnownA2dpConnectedSuppressesTheSheet() {
        assertTrue(
            "本进程知道 A2DP 还连着 → 不弹（都已连着还问「要不要连接」纯属打扰）",
            suppress(profilesConnected = true)
        )
    }

    @Test
    fun onlyHfpConnectedAlsoSuppressesTheSheet() {
        // localProfilesUp() 把 A2DP / HFP 任一都算「连着」：只剩 HFP 时弹「要不要连接」同样没意义，
        // 而且那一弹往往伴随一次真实 profile 重连（断音）。纯策略层只看到 profilesConnected=true。
        assertTrue("只有 HFP 连着 → 也拦", suppress(profilesConnected = true))
    }

    @Test
    fun justYieldedAudioSuppressesTheSheet() {
        assertTrue(
            "刚把音频让给对端（10 秒锐窗口）→ 不弹，别怂恿用户抢回来",
            suppress(peerHoldsAudio = true)
        )
    }

    @Test
    fun unknownStateDoesNotSuppress() {
        assertFalse(
            "三项事实都未知 → 不拦（未知 ≠ 已连上；误拦会吞掉真正需要的开盖弹窗，见 R17）",
            suppress()
        )
    }

    @Test
    fun trulyDisconnectedDoesNotSuppress() {
        assertFalse(
            "真没连上、没在放、没让出 → 开盖弹窗必须照旧出现",
            suppress(mediaActive = false, profilesConnected = false, peerHoldsAudio = false)
        )
    }

    @Test
    fun everyFactAloneIsEnoughAndTheyCombineAsOr() {
        assertTrue("播放中单独成立就拦", suppress(mediaActive = true))
        assertTrue("本进程已连单独成立就拦", suppress(profilesConnected = true))
        assertTrue("刚让出单独成立就拦", suppress(peerHoldsAudio = true))
        assertTrue("任意两条同时成立也拦", suppress(true, false, true))
        assertTrue("三条同时成立当然拦", suppress(true, true, true))
        assertFalse("一条都不成立就不拦", suppress(false, false, false))
    }

    @Test
    fun guardTakesFactsFromInProcessStateNotFromTheAdapter() {
        assertTrue(
            "「已连着」必须用本进程事实 BluetoothA2dpBridge.localProfilesUp()",
            guard.contains("BluetoothA2dpBridge.localProfilesUp()")
        )
        assertTrue(
            "「刚让出」必须用 10 秒锐窗口 BluetoothA2dpBridge.peerHoldsAudioRecently()",
            guard.contains("BluetoothA2dpBridge.peerHoldsAudioRecently()")
        )
        assertFalse(
            "10 分钟 TTL 的 peerHoldsAudioActive 只给重连看门狗，不能当弹窗判据",
            guard.contains("BluetoothA2dpBridge.peerHoldsAudioActive()")
        )
        assertFalse(
            "不要再读适配器全局状态（多设备时会把别的设备的连接算进来）",
            guard.contains("getProfileConnectionState")
        )
    }

    @Test
    fun contextImplStartActivityIsHookedWithNonSilentMissLogs() {
        assertTrue(
            "要挂 ContextImpl 的 startActivity（Service 的 Context 用显式 Intent 拉起的路径）",
            guard.contains("\"startActivity\"")
        )
        assertTrue("要挂 startActivityAsUser", guard.contains("\"startActivityAsUser\""))
        assertTrue(
            "挂不上必须打 miss（不许静默）",
            guard.contains("sheet-hook=miss ContextImpl.startActivity")
        )
        assertTrue("四个 overload 逐个 try/catch", guard.contains("hookContextStart("))
        assertTrue(
            "Activity.startActivityForResult 层仍保留",
            guard.contains("\"startActivityForResult\"")
        )
        assertTrue("onCreate/onResume finish 兜底仍在", guard.contains("activity.finish()"))
    }

    @Test
    fun bridgeExposesLocalFactsAndKeepsTheLongTtlAccessorForTheWatchdog() {
        assertTrue(
            "要暴露本进程事实函数",
            bridge.contains("internal fun localProfilesUp(addr: String? = null): Boolean")
        )
        assertTrue(
            "要暴露 10 秒锐窗口",
            bridge.contains("internal fun peerHoldsAudioRecently(windowMs: Long = 10_000L): Boolean")
        )
        assertTrue(
            "无记录必须返回 false（未知不冒充已连）",
            bridge.contains("return localUpProfiles[key]?.isNotEmpty() == true")
        )
        assertTrue(
            "看门狗用的 10 分钟 TTL 访问器保留",
            bridge.contains("internal fun peerHoldsAudioActive(): Boolean")
        )
        assertTrue(
            "非 AOSP 栈进程（快连守卫所在进程）也要装本地状态记录器",
            bridge.contains("registerLocalProfileState(app)")
        )
    }

    @Test
    fun blockedAacpSocketLogsTheStackOnceThenOneAggregatedLinePerMinute() {
        val xiaomi = source("src/main/java/me/hyperpods/bridge/xposed/XiaomiAirPodsGuard.kt")
        assertTrue(
            "拦截点改走带节流的记录函数",
            xiaomi.contains("noteBlockedAacpSocket(packageName, type, port)")
        )
        assertTrue("首次必须带完整堆栈", xiaomi.contains("Throwable().stackTraceToString()"))
        assertTrue("之后每分钟最多一行", xiaomi.contains("BLOCKED_AACP_SUMMARY_MS"))
        assertTrue("汇总行要带累计次数", xiaomi.contains("×\$n"))
    }
}
