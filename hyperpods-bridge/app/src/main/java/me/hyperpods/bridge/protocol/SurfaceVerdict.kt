package me.hyperpods.bridge.protocol

/**
 * 跨面对照用的语义结论（T1）：同一个物理状态下，通知/App/组件/磁贴必须落到同一个格子。
 * 具体文案仍由各面自己的纯函数决定；这里只保证「说不说得一致」。
 */
internal enum class SurfaceVerdict {
    /** 控制通道从没起来（只有通知与 App 能表达）。 */
    BRIDGE_NOT_STARTED,
    /** 控制通道在线。 */
    CONTROL_READY,
    /** 系统链路在、控制待命。 */
    STANDBY,
    /** 真未连接。 */
    OFFLINE,
    /**
     * 快照过期，界面上的数据不再可信。
     *
     * **只对「读快照」的两面（组件/磁贴）有效**：通知与 App 读的是服务实时状态，
     * 不会返回 EXPIRED；跨面矩阵测试只在这一行比较组件/磁贴。
     */
    EXPIRED
}