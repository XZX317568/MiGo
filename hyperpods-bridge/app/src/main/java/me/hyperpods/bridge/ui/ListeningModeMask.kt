package me.hyperpods.bridge.ui

/**
 * AACP `LISTENING_MODE_CONFIGS` 的位掩码 —— **按住时能在哪几种聆听模式之间切换**。
 *
 * 位值取自 AIDL 注释（`getLongPressNoiseModes`）：bit0=关闭(0x01)、bit1=降噪(0x02)、
 * bit2=通透(0x04)、bit3=自适应(0x08)；**至少两位**，否则"按住切换"就没有可切换的对象。
 *
 * 单独放一个纯 Kotlin 对象是为了能单测：位值写错不会编译报错，只会让"按住"在真机上少切一种模式。
 */
internal object ListeningModeMask {
    const val OFF = 0x01
    const val ANC = 0x02
    const val TRANSPARENCY = 0x04
    const val ADAPTIVE = 0x08

    /** 至少要选中两个。 */
    const val MIN_MODES = 2

    /**
     * 一次「按住 AirPods」页刷新的完整闸门上下文:allow_off / 支持的位掩码 / 实际显示的位。
     * 每次刷新 / 每次点击都重建一份(live),别把建页时那份捕获下来复用。
     */
    data class GateContext(
        /** 设备是否允许「关闭」在聆听模式里出现(界面 = 「禁用关闭聆听模式」取反)。 */
        val allowOff: Boolean,
        /** 当前型号支持、且界面按 allow_off 呈现的位掩码。 */
        val supportedMask: Int,
        /** 当前该显示哪几格(用于按型号收起"自适应")。 */
        val liveBits: List<Int>
    )

    fun has(mask: Int, bit: Int): Boolean = (mask and bit) != 0

    fun with(mask: Int, bit: Int, enabled: Boolean): Int =
        if (enabled) mask or bit else mask and bit.inv()

    fun count(mask: Int): Int = (mask and (OFF or ANC or TRANSPARENCY or ADAPTIVE)).countOneBits()

    /** 取消勾选后是否仍然合法（用于拒绝"把最后一个关掉"）。 */
    fun canDisable(mask: Int, bit: Int): Boolean {
        val remaining = count(mask) - if (has(mask, bit)) 1 else 0
        return remaining >= MIN_MODES
    }

    /** 把一串位合成掩码(界面按型号挑出真正支持的那几格)。 */
    fun supportedMask(bits: List<Int>): Int = bits.fold(0) { acc, b -> acc or b }

    /**
     * 读 / 写之前先把原始掩码过一道闸,与 protocol 侧 `LongPressMaskPolicy.gate` 同一口径:
     *   · 只留四个已知位;
     *   · [supportedMask] 之外的能力位(如没有 ADAPTIVE_AUDIO 的型号上的自适应)一律清掉;
     *   · [allowOff] 关掉(界面 = 「禁用关闭聆听模式」打开)时清掉「关闭」位。
     */
    fun gate(mask: Int, allowOff: Boolean, supportedMask: Int): Int {
        var m = mask and (OFF or ANC or TRANSPARENCY or ADAPTIVE) and supportedMask
        if (!allowOff) m = m and OFF.inv()
        return m
    }

    /** 计数只算「型号支持」的那几位 —— 隐藏的 Off / 不支持的自适应不参与"至少两位"。 */
    fun countSupported(mask: Int, supportedMask: Int): Int = count(mask and supportedMask)

    /** 过滤后是否仍可发送:至少两位,且不含型号不支持的位。 */
    fun isUsable(mask: Int, supportedMask: Int): Boolean =
        (mask and supportedMask) == mask && count(mask) >= MIN_MODES
}
