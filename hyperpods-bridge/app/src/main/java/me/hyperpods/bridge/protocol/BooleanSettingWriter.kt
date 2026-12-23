package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult

/**
 * setBoolFeature 的写入生命周期,纯逻辑:连接 / 是否设备回读为准 / 发送 / 记忆全部注入,可脱 Android 单测。
 *
 * 修的是「先存 prefs 再发送」——旧实现发送失败也把开关记成成功。现在:
 *   · readbackOwned(设备回读为准)且断连 → [AirPodsResult.ERR_NOT_CONNECTED],不发送、不记忆;
 *   · 已连接:发送失败 / 抛异常 → 不记忆,返回 [AirPodsResult.ERR_PROTOCOL],由调用方 notify 回退;
 *   · 只有发送成功才写入记忆;
 *   · 非 readbackOwned 的普通设置保留「断连也保存、连接后生效」的旧行为。
 */
internal class BooleanSettingWriter(
    private val save: (prefKey: String, enabled: Boolean) -> Unit,
    private val send: (cmdId: Int, wireValue: Int) -> Boolean
) {

    fun write(
        cmdId: Int,
        prefKey: String,
        readbackOwned: Boolean,
        enabled: Boolean,
        connected: Boolean
    ): Int {
        if (!connected) {
            // 设备回读为准:没连接就没有回读,不猜、不改 host 记忆。
            if (readbackOwned) return AirPodsResult.ERR_NOT_CONNECTED
            save(prefKey, enabled)
            return AirPodsResult.OK
        }
        val wire = if (enabled) ON else OFF
        val ok = try {
            send(cmdId, wire)
        } catch (_: Throwable) {
            false
        }
        if (!ok) return AirPodsResult.ERR_PROTOCOL
        save(prefKey, enabled)
        return AirPodsResult.OK
    }

    companion object {
        /** 线上取值:开 / 关(AACP BOOLEAN)。 */
        const val ON: Int = 0x01
        const val OFF: Int = 0x02
    }
}

/**
 * 长按聆听模式掩码的纯策略(bit0 关闭 / bit1 降噪 / bit2 通透 / bit3 自适应)。
 *
 * 「关闭聆听模式」被禁(allow_off=false)时「关闭」位不该再参与长按循环;硬件 0x34 已是总闸,
 * 无需额外主动写 mask,这里只在软件侧过滤,并保持至少两位。
 */
internal object LongPressMaskPolicy {
    const val OFF_BIT = 0x01
    const val ALL_BITS = 0x0F
    const val MIN_MODES = 2

    /** allow_off=false 时排除「关闭」位;其余位原样保留。 */
    fun gate(mask: Int, allowOff: Boolean, supportedMask: Int = ALL_BITS): Int {
        val m = mask and ALL_BITS and supportedMask
        return if (allowOff) m else m and OFF_BIT.inv()
    }

    /** 过滤后仍至少两位才可发送 / 可循环。 */
    fun isUsable(mask: Int): Boolean = Integer.bitCount(mask and ALL_BITS) >= MIN_MODES
}

/** Long-press mode sets are synchronous device configuration, never offline intents. */
internal class ListeningMaskWriter(
    private val send: (Int) -> Boolean,
    private val save: (Int) -> Unit
) {
    fun write(mask: Int, allowOff: Boolean, supportedMask: Int, connected: Boolean): Int {
        if (!connected) return AirPodsResult.ERR_NOT_CONNECTED
        val effective = LongPressMaskPolicy.gate(mask, allowOff, supportedMask)
        if (!LongPressMaskPolicy.isUsable(effective)) return AirPodsResult.ERR_INVALID_ARG
        val ok = try { send(effective) } catch (_: Exception) { false }
        if (!ok) return AirPodsResult.ERR_PROTOCOL
        save(effective)
        return AirPodsResult.OK
    }
}

/**
 * [ChoiceFeature]（按下速度 / 按住时长 / 轻扫等待时间 / 旋钮方向）的写入生命周期，纯逻辑、可脱 Android 单测。
 *
 * 修的是与 [BooleanSettingWriter] 同型的「**先存 prefs 再发送**」——旧实现（`ProtocolSession.setChoiceFeature`）
 * 在发送**之前**就把新 index 写进 prefs，于是：
 *   · 发送失败时返回 `ERR_PROTOCOL`（界面会弹「设置失败」），**但 prefs 已经是新值** →
 *     注入页摘要 / 内联单选读 prefs 回显，显示的是"已改成新的那一档"，与刚弹出的失败提示自相矛盾；
 *   · 更糟的是断连重连后的握手回放按 `prefs.contains` 补发，会把这条**"失败"的值真的写进耳机**。
 *
 * 现在：发送成功才 `save`；失败/抛异常不落盘、返回 [AirPodsResult.ERR_PROTOCOL]。
 * 断连保留「先存、连接后生效」的旧行为（choice 类不是设备回读为准的设置）——与旧实现一致。
 *
 * [connected] 取的是**进入本函数那一刻**的连接态，之后 [send] 期间连接变了也不重判——
 * 与调用方 `setChoiceFeature` 的既有语义一致。
 */
internal class ChoiceSettingWriter(
    private val save: (prefKey: String, index: Int) -> Unit,
    private val send: (cmdId: Byte, wireValue: Int) -> Boolean
) {
    fun write(cmdId: Byte, prefKey: String, index: Int, wireValue: Int, connected: Boolean): Int {
        if (!connected) {
            save(prefKey, index)
            return AirPodsResult.OK
        }
        val ok = try {
            send(cmdId, wireValue)
        } catch (_: Throwable) {
            false
        }
        if (!ok) return AirPodsResult.ERR_PROTOCOL
        save(prefKey, index)
        return AirPodsResult.OK
    }
}
