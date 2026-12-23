package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoiseModeSyncPolicyTest {

    private fun adopt(
        mapped: Int,
        current: Int = NoiseMode.TRANSPARENCY,
        preferred: Int = NoiseMode.TRANSPARENCY,
        own: Boolean = false,
        earStateKnown: Boolean = true,
        leftInEar: Boolean = false,
        rightInEar: Boolean = false
    ) = NoiseModeSyncPolicy.shouldAdoptHeadsetMode(
        mapped, current, preferred, own, earStateKnown, leftInEar, rightInEar
    )

    /** The reported symptom: both buds out, headset announces ANC, page jumps to 降噪. */
    @Test
    fun ancAnnouncedWithBothBudsOutIsNotAdopted() {
        assertFalse(adopt(NoiseMode.NOISE_CANCELLATION))
    }

    @Test
    fun headsetIsFollowedAgainAsSoonAsOneBudIsBackIn() {
        assertTrue(adopt(NoiseMode.NOISE_CANCELLATION, leftInEar = true))
        assertTrue(adopt(NoiseMode.NOISE_CANCELLATION, rightInEar = true))
    }

    /** Tapping a mode from the phone while the buds sit on the table still has to work. */
    @Test
    fun theWearersOwnTapIsAdoptedWithBothBudsOut() {
        assertTrue(adopt(NoiseMode.TRANSPARENCY, own = true))
        assertTrue(adopt(NoiseMode.NOISE_CANCELLATION, own = true))
    }

    /** A session starts on OFF and hears the headset before the first ear-detection report. */
    @Test
    fun beforeTheWearStateArrivesOnlyThePreferredModeIsTaken() {
        assertTrue(
            adopt(NoiseMode.NOISE_CANCELLATION, current = NoiseMode.OFF,
                preferred = NoiseMode.NOISE_CANCELLATION, earStateKnown = false)
        )
        assertFalse(
            adopt(NoiseMode.NOISE_CANCELLATION, current = NoiseMode.OFF,
                preferred = NoiseMode.TRANSPARENCY, earStateKnown = false)
        )
    }

    @Test
    fun matchingThePhysicalModeDoesNotBypassTheWearGate() {
        assertFalse(adopt(NoiseMode.TRANSPARENCY, current = NoiseMode.TRANSPARENCY))
        assertFalse(adopt(NoiseMode.TRANSPARENCY, current = NoiseMode.TRANSPARENCY,
            preferred = NoiseMode.NOISE_CANCELLATION))
        assertFalse(adopt(NoiseMode.TRANSPARENCY, current = NoiseMode.TRANSPARENCY,
            preferred = NoiseMode.NOISE_CANCELLATION, earStateKnown = false))
        assertTrue(adopt(NoiseMode.TRANSPARENCY, current = NoiseMode.TRANSPARENCY,
            preferred = NoiseMode.NOISE_CANCELLATION, leftInEar = true))
    }

    @Test
    fun conversationTailWhileOutKeepsIntentAndPhysicalReadbackSeparate() {
        val state = NoiseModeStateMachine()
        state.setInitial(NoiseMode.NOISE_CANCELLATION)
        state.onReport(NoiseMode.NOISE_CANCELLATION, 0L)
        state.onConversationDetection(true)
        assertEquals(NoiseModeStateMachine.Report.TEMPORARY_TRANSPARENCY,
            state.onReport(NoiseMode.TRANSPARENCY, 10L))
        state.onConversationDetection(false)

        val adoptIntent = adopt(NoiseMode.TRANSPARENCY, current = NoiseMode.TRANSPARENCY,
            preferred = NoiseMode.NOISE_CANCELLATION)
        assertEquals(NoiseModeStateMachine.Report.STALE,
            state.onReport(NoiseMode.TRANSPARENCY, 20L, adoptIntent))
        assertEquals(NoiseMode.NOISE_CANCELLATION, state.desiredMode)
        assertEquals(NoiseMode.TRANSPARENCY, state.confirmedMode)
        assertEquals(NoiseMode.TRANSPARENCY, state.displayMode())
    }

    /** One bud stays in: that is the normal case and must keep following the headset. */
    @Test
    fun oneBudInKeepsFollowingTheHeadset() {
        assertTrue(adopt(NoiseMode.ADAPTIVE, leftInEar = true, rightInEar = false))
        assertTrue(adopt(NoiseMode.OFF, leftInEar = false, rightInEar = true))
    }

    // ---- rowMode 已于挑刺第 12 轮删除（连同它的 4 条断言）----
    //
    // 它是「有单测、生产代码零调用」的孤儿，且是 `NoiseModeStateMachine.displayMode()` 的**过粗
    // 复制品**：少了 `conversationActive` 这道门，接线会把用户在耳机上自己按出的通透也藏掉。
    // UI 高亮的唯一正确来源是 `displayMode()`，这里不再引入第二个判据。

    /**
     * **替代守卫**：不得再出现「第二个 UI 高亮判据」。
     *
     * 判据只看**声明或调用**（`fun <名字>(` 或 `.<名字>(`），**不匹配纯注释里的提及** ——
     * 说明"某函数已删除"的注释是正当的，不该被这条守卫误伤（第一版就踩了这个坑）。
     */
    @Test
    fun noSecondUiHighlightJudgementIsReintroduced() {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".")
        while (dir != null && !java.io.File(dir, "src/main/AndroidManifest.xml").isFile) {
            dir = dir.parentFile
        }
        val module = requireNotNull(dir) { "找不到模块根目录" }
        val re = Regex("""(fun\s+rowMode\s*\(|\.rowMode\s*\()""")
        val main = java.io.File(module, "src/main/java/me/hyperpods/bridge")
        val hits = main.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { re.containsMatchIn(it.readText()) }
            .map { it.name }
            .toList()
        assertTrue(
            "那个「哪一档该高亮」的判据已删除：它是 displayMode() 的过粗复制品（少 conversationActive 门），" +
                "接线会藏掉用户在耳机上自己按出的通透。UI 高亮只该由 NoiseModeStateMachine.displayMode() " +
                "决定。若确有新需求，请改 displayMode 而不是新增第二个判据。误加位置：$hits",
            hits.isEmpty(),
        )
    }
}
