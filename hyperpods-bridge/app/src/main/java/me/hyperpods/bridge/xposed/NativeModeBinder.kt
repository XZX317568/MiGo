package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.NoiseMode
import java.util.Locale

/**
 * Decides which cell of the system's noise-mode row each child view owns.
 *
 * Bind by exact label identity, never child position: Settings now uses the App's order,
 * so repeated injection can see native cells in a different order from HyperOS's original.
 *
 * 2026-10-21：这里原来有一份**自己的**文案白名单，比 [NoiseRowLabels] 少「噪声消除」「anc」「adaptive」
 * 等写法。宿主换一种写法时，这一格就被判成 SKIP（不接点击），而 `SettingsInjector` 那边照样打
 * "adaptive added" 成功行 —— 用户点了没反应，日志里还看不出为什么。现在统一走
 * [NoiseRowLabels.modeFor]：文案只有**一份**表，不会再漂移。
 */
internal object NativeModeBinder {

    /** "Leave this child alone." */
    const val SKIP: Int = -1

    /** How many native mode cells there are: 关闭 / 降噪 / 通透. */
    const val NATIVE_MODE_COUNT: Int = 3

    /**
     * @param labels shallow text from each child in its current order
     * @return per child view: index into the native mode list, or [SKIP]
     */
    fun plan(labels: List<String>): IntArray = labels.map { text ->
        when (NoiseRowLabels.modeFor(text)) {
            NoiseMode.OFF -> 0
            NoiseMode.NOISE_CANCELLATION -> 1
            NoiseMode.TRANSPARENCY -> 2
            // 自适应格是**我们**注入的，不归原生那一排；认不出就一律不接管。
            else -> SKIP
        }
    }.toIntArray()

    /** 命中了几个原生格 —— 调用方据此判断"这一排是不是真的都在"，而不是只要有几个就注入。 */
    fun hits(plan: IntArray): Int = plan.count { it != SKIP }
}
