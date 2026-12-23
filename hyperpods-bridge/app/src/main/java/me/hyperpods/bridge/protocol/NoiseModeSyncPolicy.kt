package me.hyperpods.bridge.protocol

/**
 * Whether a LISTENING_MODE notification may replace the user's listening-mode intent.
 *
 * AirPods keep re-announcing their idle mode — Noise Cancellation — while nothing is worn.
 * Adopting it flipped the settings page to 降噪 every time the wearer took the buds out, and
 * latched 降噪 as the preferred mode. With known wear state, only a stably worn bud or an
 * acknowledgement of our request can authorize a new intent. Raw reports still update the
 * physical observation and UI. The booleans are stable wear, not a single `0x00` byte: a bud
 * sitting in the case still reports `0x00` when its charging bit flickers off.
 */
internal object NoiseModeSyncPolicy {

    fun shouldAdoptHeadsetMode(
        mapped: Int,
        @Suppress("UNUSED_PARAMETER") currentMode: Int,
        preferredMode: Int,
        matchedOwnRequest: Boolean,
        earStateKnown: Boolean,
        leftInEar: Boolean,
        rightInEar: Boolean
    ): Boolean {
        // Our own request was just acknowledged (including a tap made while both buds are out).
        if (matchedOwnRequest) return true
        // Matching the last physical mode does not authorize intent: it can still be the
        // temporary Transparency left over from Conversation Awareness after the buds came out.
        // A session starts on OFF and only learns the wear state from the first ear-detection
        // report, which can arrive after the first mode notification. Until then only a report
        // that agrees with what the wearer last chose is safe to adopt as intent.
        // All raw reports still remain available as physical observations.
        if (!earStateKnown) return mapped == preferredMode
        return leftInEar || rightInEar
    }

    /*
     * 已删除（2026-10-16 挑刺第 12 轮）：原先那个「哪一档该高亮」的判据函数。
     *
     * 它曾是「有单测、但生产代码零调用」的孤儿，而且是线上真正实现的**过粗复制品**：
     * 只看「实际模式 == 通透 且 偏好 != 通透」，**少了 `conversationActive` 这道门**
     * （线上是 [NoiseModeStateMachine.displayMode]：`temporaryTransparency && desiredMode !=
     * TRANSPARENCY`，而 `temporaryTransparency` 只在真的检测到说话时才置起）。
     * 于是接线它会把**用户在耳机上自己按出的通透**也一起藏掉 —— 接线即引入回归。
     *
     * UI 高亮的唯一正确来源是 [NoiseModeStateMachine.displayMode]，别再引入第二个判据。
     * 上游 LibrePods 也没有对应函数，删除不影响对照。
     */
}
