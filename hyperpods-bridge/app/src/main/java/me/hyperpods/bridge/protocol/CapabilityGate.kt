package me.hyperpods.bridge.protocol

/**
 * 能力闸门：把「型号号 + 能力名（字符串）」判成「这个能力到底能不能用」。
 *
 * 纯策略（不碰 Binder / Android），因为界面里 40+ 行的可见性全压在这一个判断上，而它有两个
 * 以前会「失败就放开」的输入 —— 现在都改成**失败就收起**，与用户「只展示真实可用的能力」的口径一致：
 *
 *   · 型号空 / 未知（AACP INFORMATION 还没到，或从没见过的号）→ false：没证据还说支持，等于骗人；
 *   · 能力名空 / 拼错 / 大小写不对 → false：一个错名字宁可少显示一行，也不让它静默匹配上。
 *
 * 已知型号 → 用 [AirPodsModels] 里那份手抄自 LibrePods/iOS 的集合，**不多推一个能力**。
 */
object CapabilityGate {

    /** 型号 + 能力名 → 可用与否。任一侧空 / 未知 / 非法都返回 false。 */
    fun supports(modelNumber: String, capabilityName: String): Boolean {
        val capability = capabilityOf(capabilityName) ?: return false
        return AirPodsModels.of(modelNumber).supports(capability)
    }

    /**
     * 能力名 → 枚举；空 / 拼错 / 大小写不对 → null（调用方一律当作「不支持」）。
     *
     * 只容忍首尾空白（字符串表里偶尔带空格），**不做大小写折叠** —— 让「非法名」可预测地落成
     * false，而不是靠猜把它救回来（枚举名本身就大写，界面传的就是这个）。
     */
    fun capabilityOf(name: String): Capability? =
        runCatching { Capability.valueOf(name.trim()) }.getOrNull()
}