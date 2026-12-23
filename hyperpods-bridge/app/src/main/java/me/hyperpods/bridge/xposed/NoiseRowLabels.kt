package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.NoiseMode

/**
 * 原生卡片里那几格的文案 → 我们的模式值（纯逻辑，可单测）。
 *
 * 为什么用文案匹配：宿主（`com.milink.service`）的格子没有可用的公开 id，资源 id 名也混淆过；
 * 而这几格的字**恰恰是用户看到的**。代价是换语言会失效 —— 英文也一起认；匹配不到就**不接管**
 * （原生行为保持不变），由 `CirculateInjector` 打一行 `native entry: no anchor`。
 *
 * **必须是整格精确匹配**（2026-10-19 真机教训）：
 * 卡片上还有别的功能的行（例如"关闭 <某功能>"）。早期写法用 `contains("关闭")`，
 * 结果把整行也接管成"关闭聆听模式"。
 * 现在改为**纯白名单**：只认下面这几个人们认识的短标签，其它一律返回 null（不接管）。
 * 白名单天然拒绝"关闭 + 别的词"，也不需要把那些词写成字面量（注入侧禁止出现未支持功能的文案）。
 */
internal object NoiseRowLabels {

    fun modeFor(rawLabel: String?): Int? {
        val label = rawLabel?.trim().orEmpty()
        if (label.isEmpty()) return null
        exactModeFor(label)?.let { return it }
        // 有些 ROM 的格子里除了标题还有一行状态（「降噪」+「已开启」→「降噪已开启」）：
        // 注入侧的 plan 读到的是拼接文本，而外观路径只读第一个 TextView —— 两份判据不一致时，
        // 这一格会"外观是模式格、点击却不接管"（可点不动的死格）。
        // 这里只剥掉**已知的状态后缀**再整格精确匹配；绝不做任意 includes，否则「关闭<某功能>」
        // 又会被误认成「关闭」（2026-10-19 的真机教训）。
        for (suffix in STATUS_SUFFIXES) {
            if (label.length > suffix.length && label.endsWith(suffix, ignoreCase = true)) {
                exactModeFor(label.dropLast(suffix.length).trim())?.let { return it }
            }
        }
        return null
    }

    /** 格子里可能追加的状态词（只认这些，别的一律不剥）。 */
    private val STATUS_SUFFIXES = listOf("已开启", "已关闭", "已启用", "已停用", "开启", "关闭")

    private fun exactModeFor(label: String): Int? = when (label) {
            "关闭", "关闭降噪" -> NoiseMode.OFF
            "通透", "通透模式" -> NoiseMode.TRANSPARENCY
            "自适应", "自适应音频" -> NoiseMode.ADAPTIVE
            "降噪", "主动降噪", "噪声消除" -> NoiseMode.NOISE_CANCELLATION
            else -> when (label.lowercase()) {
                "off" -> NoiseMode.OFF
                "transparency" -> NoiseMode.TRANSPARENCY
                "adaptive" -> NoiseMode.ADAPTIVE
                "anc", "noise cancellation" -> NoiseMode.NOISE_CANCELLATION
                else -> null
            }
        }

    /**
     * 所有被承认的文案（大小写原样）。**唯一来源**：`ModeRowMatcher` 与 `NativeModeBinder`
     * 都从这里取，不再各自手抄一份 —— 手抄过两份，一份少「噪声消除」一份少「anc」，
     * 结果宿主换个写法就既不接管也不报错。
     */
    val knownLabels: List<String> = listOf(
        "关闭", "关闭降噪", "off",
        "通透", "通透模式", "transparency",
        "自适应", "自适应音频", "adaptive",
        "降噪", "主动降噪", "噪声消除", "anc", "noise cancellation"
    )

    /** 小节标题也可能是"噪声控制"/"噪声控制方式"，用于找那一排按钮的容器。 */
    fun isSectionTitle(rawLabel: String?): Boolean {
        val label = rawLabel?.trim() ?: return false
        val lower = label.lowercase()
        return label == "噪声控制" || label.startsWith("噪声控制") ||
            lower.contains("noise control") || lower == "noise"
    }
}
