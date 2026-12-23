package me.hyperpods.bridge.utils

/**
 * 「查找耳机」寻物音的安全路由策略（纯逻辑，可脱离 Android 单测）。
 *
 * 该类刻意不引用任何 android.* 类型：权限、系统音频设备、路由回调等全部由 [AudioPlayer]
 * 翻译成本类接受的原始输入（地址字符串、设备类型枚举、布尔事件）。于是本类可以在普通
 * JUnit（无 Robolectric）里被完整覆盖 —— 路由判定是这套「安全发声」逻辑里最需要被回归的部分。
 *
 * 安全不变量：
 *  - 目标必须是标准蓝牙 MAC 地址；空地址、耳机名等一律不接受（绝不做名字猜测）。
 *  - 只接受 Bluetooth A2DP / BLE 输出设备；扬声器、有线、SCO 等一律不参与路由。
 *  - 只有实际路由设备与「构建期选定的目标设备」同 type、同 id、地址匹配时，才允许解除静音。
 */
internal object FindToneRoutePolicy {

    /** 只关心这几类输出；[OTHER] 代表所有不该被选中的路由（扬声器 / 有线 / SCO …）。 */
    enum class OutputType { BLUETOOTH_A2DP, BLE_HEADSET, OTHER }

    /** 音频输出设备的裸描述（不含任何 Android 类型），用于纯逻辑下的选路与复核。 */
    data class OutputDevice(val type: OutputType, val address: String?, val id: Int)

    /** 路由复核后可执行的动作。 */
    enum class RouteAction { WAIT, UNMUTE, STOP }

    private val BLUETOOTH_MAC = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    /** 蓝牙隐私占位 / 缺省地址：无权限或未配对时系统会给出这种假地址，必须拒绝。 */
    private val PLACEHOLDER_MACS = setOf("00:00:00:00:00:00", "02:00:00:00:00:00")

    /**
     * 目标地址必须是标准蓝牙 MAC（大小写不限、允许首尾空白）；空串 / 空白 / 名字一律非法。
     * 另外拒绝全零与 `02:00:00:00:00:00` 这类隐私占位地址（它们并不指向真实耳机）。
     */
    fun isValidTargetAddress(address: String?): Boolean {
        val value = address?.trim().orEmpty()
        if (!BLUETOOTH_MAC.matches(value)) return false
        return value.lowercase() !in PLACEHOLDER_MACS
    }

    /** 音量必须为有限浮点且落在 0f..1f；NaN / Inf / 越界都视为无效参数。 */
    fun isValidVolume(volume: Float): Boolean =
        volume.isFinite() && volume in 0f..1f

    /** 把音量收敛进 [0,1]；NaN / Inf 收敛为 0f（用于构建 PCM 时的兜底）。 */
    fun clampVolume(volume: Float): Float = when {
        volume.isNaN() -> 0f
        volume < 0f -> 0f
        volume > 1f -> 1f
        else -> volume
    }

    /** 是否是我们允许的目标输出类型（蓝牙 A2DP / BLE）。 */
    fun isBluetoothOutput(type: OutputType): Boolean =
        type == OutputType.BLUETOOTH_A2DP || type == OutputType.BLE_HEADSET

    /**
     * 从系统输出设备里挑选「地址精确匹配」的目标设备。
     *
     * - 先校验目标地址本身合法，否则直接 null（不接受无地址或名字猜测）。
     * - 只在蓝牙 A2DP / BLE 输出里按地址匹配（忽略大小写与首尾空白）。
     * - A2DP 优先于 BLE，其余类型（[OutputType.OTHER]）即便地址相同也不选中。
     */
    fun selectTarget(devices: List<OutputDevice>, targetAddress: String): OutputDevice? {
        if (!isValidTargetAddress(targetAddress)) return null
        val want = targetAddress.trim()
        val matching = devices.filter { isBluetoothOutput(it.type) && sameAddress(it.address, want) }
        return matching.firstOrNull { it.type == OutputType.BLUETOOTH_A2DP } ?: matching.firstOrNull()
    }

    /**
     * 实际路由是否命中目标。**契约自足**：本函数独立保证「只有 Bluetooth A2DP / BLE +
     * 合法且非占位的真实地址」才可能命中，不依赖调用方是否先做过 selectTarget / 地址校验。
     *
     *  - expected 类型非蓝牙（如 [OutputType.OTHER]）或目标地址非法 -> 直接拒绝；
     *  - actual 缺失 / 类型非蓝牙 / 与 expected 的 type、id 不一致 / 地址不匹配 -> 拒绝。
     */
    fun routeMatches(actual: OutputDevice?, expected: OutputDevice): Boolean {
        if (!isBluetoothOutput(expected.type)) return false
        if (!isValidTargetAddress(expected.address)) return false
        if (actual == null) return false
        if (!isBluetoothOutput(actual.type)) return false
        if (actual.type != expected.type) return false
        if (actual.id != expected.id) return false
        return sameAddress(actual.address, expected.address)
    }

    /**
     * 依据「是否已确认」与「实际路由是否命中」决定下一步动作。
     *
     *  - 未确认 + 命中 -> [RouteAction.UNMUTE]（首次解除静音）
     *  - 未确认 + 未知 / 暂未切到目标 -> [RouteAction.WAIT]（此时音轨严格静音 0f，继续等路由切换完成或超时）
     *  - 已确认 + 命中 -> [RouteAction.WAIT]（维持播放）
     *  - 已确认 + 未知 / 未命中 -> [RouteAction.STOP]（路由丢失或漂移，立即静音停止）
     */
    fun decideRoute(confirmed: Boolean, actualMatches: Boolean?): RouteAction = when (actualMatches) {
        true -> if (confirmed) RouteAction.WAIT else RouteAction.UNMUTE
        false -> if (confirmed) RouteAction.STOP else RouteAction.WAIT
        null -> if (confirmed) RouteAction.STOP else RouteAction.WAIT
    }

    /** 地址忽略大小写比较；任一侧为空都判为不等（避免「无地址」被当成匹配）。 */
    fun sameAddress(a: String?, b: String?): Boolean {
        val x = a?.trim().orEmpty()
        val y = b?.trim().orEmpty()
        return x.isNotEmpty() && y.isNotEmpty() && x.equals(y, ignoreCase = true)
    }
}