package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 1A：设置页电量卡的"这一拍要不要走视图树"判据。
 *
 * 为什么值得单独钉：这个判据一旦写错，症状是**卡片上的数字永远不更新**（便宜路径永远命中），
 * 而单测和门禁都不会红 —— 只有真机才看得出来。
 *
 * 这些测试驱动的是 [BatteryTickCache] 的**真实状态迁移**（写 → 被宿主改写 → 再判），
 * 不是查源码字符串。第一版用无状态判据 + 源码字符串守卫，负向自测时把注入器改成
 * "两边都读实时文本"，测试照样绿 —— 所以改成了现在这个形状。
 */
class BatteryTickCacheTest {

    private fun cache() = BatteryTickCache()

    private fun decide(
        c: BatteryTickCache,
        live: List<String?>,
        attached: List<Boolean> = List(live.size) { true },
        rootChanged: Boolean = false
    ) = c.decide(liveTexts = live, attached = attached, rootChanged = rootChanged)

    @Test
    fun theFirstPassIsAlwaysFull() {
        // 还没记过任何东西：必须走完整路径，否则卡片第一次就是空的。
        assertEquals(BatteryTickCache.Pass.FULL, decide(cache(), listOf("82%", "79%", "-")))
    }

    @Test
    fun unchangedTextsTakeTheCheapPass() {
        val c = cache()
        c.remember(listOf("82%", "79%", "55%"))
        assertEquals(BatteryTickCache.Pass.CHEAP, decide(c, listOf("82%", "79%", "55%")))
    }

    @Test
    fun aHostRewriteForcesAFullPass() {
        // HyperOS 4 会把我们写进去的 "82%" 改回 "-" 或 10% 级旧值 —— 这正是必须重修的时刻。
        val c = cache()
        c.remember(listOf("82%", "79%", "55%"))
        assertEquals(BatteryTickCache.Pass.FULL, decide(c, listOf("80%", "79%", "55%")))
    }

    @Test
    fun aHostRewriteBackToPlaceholderAlsoForcesAFullPass() {
        val c = cache()
        c.remember(listOf("82%", "79%", "55%"))
        assertEquals(BatteryTickCache.Pass.FULL, decide(c, listOf("-", "79%", "55%")))
    }

    @Test
    fun aRebuiltPageForcesAFullPass() {
        val c = cache()
        c.remember(listOf("82%"))
        assertEquals(BatteryTickCache.Pass.FULL, decide(c, listOf("82%"), rootChanged = true))
    }

    @Test
    fun aDetachedCachedViewForcesAFullPass() {
        // 卡片重建后旧视图可能还活着、文本也没变 —— 但它已经不在屏幕上了。
        val c = cache()
        c.remember(listOf("82%"))
        assertEquals(
            BatteryTickCache.Pass.FULL,
            decide(c, listOf("82%"), attached = listOf(false))
        )
    }

    @Test
    fun aDifferentViewCountForcesAFullPass() {
        // 单耳入盒 / 摘一只：池子大小变了，说明卡片结构变了。
        val c = cache()
        c.remember(listOf("82%", "79%"))
        assertEquals(BatteryTickCache.Pass.FULL, decide(c, listOf("82%")))
    }

    @Test
    fun theHeartbeatForcesAFullPassEvenWhenNothingChanged() {
        // 兜底：宿主可能在**同一棵根**里换掉子视图，文本和窗口状态都看不出来。
        // 没有这条，那种情况下卡片会一直停在旧数字上。
        val c = cache()
        c.remember(listOf("82%"))
        // 心跳计数从 0 开始：走满 FULL_PASS_EVERY_TICKS 次便宜拍之后，下一拍必须强制完整路径。
        repeat(BatteryTickCache.FULL_PASS_EVERY_TICKS) {
            assertEquals("第 ${it + 1} 拍还没到心跳，应当是便宜路径", BatteryTickCache.Pass.CHEAP, decide(c, listOf("82%")))
            c.noteCheapTick()
        }
        assertEquals(BatteryTickCache.FULL_PASS_EVERY_TICKS, c.ticks())
        assertEquals(
            "到了心跳间隔必须强制完整路径",
            BatteryTickCache.Pass.FULL,
            decide(c, listOf("82%"))
        )
    }

    @Test
    fun cheapTicksDoNotOverwriteWhatWeRemember() {
        // 反例守卫：如果便宜拍把 stored 改成"现在的文本"，
        // 宿主下一次改写就永远比不出来 —— 卡片再也不修，而门禁全绿。
        val c = cache()
        c.remember(listOf("82%"))
        repeat(BatteryTickCache.FULL_PASS_EVERY_TICKS - 1) {
            assertEquals(BatteryTickCache.Pass.CHEAP, decide(c, listOf("82%")))
            c.noteCheapTick()
        }
        // 宿主把数字改回去了：必须被发现。
        assertEquals(BatteryTickCache.Pass.FULL, decide(c, listOf("80%")))
    }

    @Test
    fun rememberResetsTheHeartbeatCounter() {
        val c = cache()
        c.remember(listOf("82%"))
        repeat(5) { c.noteCheapTick() }
        assertEquals(5, c.ticks())
        c.remember(listOf("82%"))
        assertEquals("完整路径走完必须把心跳计数清零", 0, c.ticks())
    }

    @Test
    fun forgetDropsEverything() {
        val c = cache()
        c.remember(listOf("82%", "79%"))
        c.forget()
        assertEquals(0, c.storedSize())
        assertEquals(BatteryTickCache.Pass.FULL, decide(c, listOf("82%", "79%")))
    }

    @Test
    fun theHeartbeatIntervalIsBounded() {
        val c = cache()
        c.remember(listOf("82%"))
        var elapsed = 0L
        do {
            elapsed += BatteryPollPolicy.VISIBLE_MS
            if (decide(c, listOf("82%")) == BatteryTickCache.Pass.FULL) break
            c.noteCheapTick()
            assertTrue("silent child replacement must be discovered within ten seconds", elapsed < 10_000L)
        } while (true)
        assertEquals(10_000L, elapsed)
    }

    // ── 接线守卫：判据写对了但注入器没用它，等于没做 ──────────────────────

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private val injector: String
        get() = File(module(), "src/main/java/me/hyperpods/bridge/xposed/BatteryUiInjector.kt").readText()

    @Test
    fun theInjectorActuallyConsultsTheCache() {
        assertTrue("注入器必须问判据，而不是自己再写一套", injector.contains("tick.decide("))
        assertTrue(injector.contains("BatteryTickCache.Pass.CHEAP"))
        assertTrue("完整路径结束后必须记账", injector.contains("tick.remember("))
        assertTrue("便宜拍必须推进心跳计数", injector.contains("tick.noteCheapTick()"))
    }

    @Test
    fun hostRepaintAndFirstPaintForceAFullPass() {
        // 宿主重绘后我们的数字可能已被擦掉：这条路径不许被便宜拍跳过。
        //
        // 判据写成「同时含 applyPreciseBattery( 与 forceFull = true 的行」而不是正则匹配整个调用：
        // 实参里还有 lastRoot?.get() 这种带括号的表达式，跨括号的正则很脆（第一版就写错了，
        // 3 处 forceFull 一个都没数到）。
        val forced = injector.lineSequence()
            .filter { it.contains("applyPreciseBattery(") && it.contains("forceFull = true") }
            .count()
        assertTrue("至少 3 处调用要 forceFull（宿主重绘 / 首帧补写 / 服务连上），实际 $forced", forced >= 3)
        // 而且**轮询那一拍**不许带 forceFull —— 否则优化等于没做。
        // 2026-11-12 起轮询拆成"后台读 + 主线程画"，宿主重绘钩子也走同一个合并入口：
        // 完整路径请求记为 forceFullRequested，由下一拍绘制合并消费；轮询本身不置位。
        val paintedLine = injector.lineSequence()
            .firstOrNull { it.contains("applyPreciseBatteryPainted(ctrl, read, ctx, display") }
        assertTrue("轮询那一拍必须走判据，不能强制完整路径",
            paintedLine != null && !paintedLine.contains("forceFull = true"))
        assertTrue("强制完整路径的请求必须由标记合并，而不是绕过后台读取",
            injector.contains("if (forceFull) forceFullRequested = true"))
    }

    @Test
    fun theCheapPathStillRepaintsChargingState() {
        // 插拔充电盒时视图树可能一点没变（宿主只改图标，文本我们本来就写好了）。
        // "跳过遍历"不许把充电位重绘一起跳过。
        assertTrue(injector.contains("repaintIfChargingChanged("))
        val cheapBranch = injector.lineSequence()
            .dropWhile { !it.contains("BatteryTickCache.Pass.CHEAP") }
            .take(4)
            .joinToString("\n")
        assertTrue(
            "便宜路径必须仍然调 repaintIfChargingChanged：\n$cheapBranch",
            cheapBranch.contains("repaintIfChargingChanged")
        )
    }
}
