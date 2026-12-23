package me.hyperpods.bridge.service

/**
 * 「谁可以 bind 控制服务」的判据（**OI-E6**）。
 *
 * 背景：[AirPodsControlService] 在 manifest 里是 `exported="true"` 且**故意不带 bind 权限** ——
 * 因为被注入的 HyperOS 设置页要在**设置进程**里 bind 它，而设置进程拿不到我们自定义的权限。
 * 代价是：设备上**任何 App** 都能 bind 并下发控制命令（切降噪模式、触发查找发声…）。
 * 真正生效的判据在 `binder.onTransact()`（见 retractions R16：`onBind` 里 `getCallingUid()`
 * 返回的是本进程 uid，判调用方无效）。
 *
 * 允许的调用方（每条都有实证来源）：
 *  - **本应用自己**：`MainActivity.bindService`、`BootReceiver`
 *  - **uid 1000 = system / 设置进程**：注入的 `com.android.settings`
 *  - **uid 1002 = bluetooth**：蓝牙侧注入进程
 *  - **uid 0 = root**：adb/调试
 *  - **[extraTrustedUids]**：由服务在运行期解析出来的"融合设备中心的 uid"（实机 10183）。
 *    为什么不能写死：`com.milink.service` 与 `com.milink.crossdeviceservice` 共用同一个 uid，
 *    不同 ROM/版本会变；而且它**没有**我们自己 App 的签名，也就无法用签名权限兜住。
 *    这条通道只被用来切聆听模式（`CirculateInjector` 的点击中转）。
 *
 * 刻意**不 import 任何 Android 类**：判据是纯函数，JVM 单测可直接覆盖，不需要设备。
 */
internal object ControlCallerPolicy {

    /** root / system（设置进程）/ bluetooth。 */
    private val PRIVILEGED_UIDS = setOf(0, 1000, 1002)

    /**
     * @param callerUid `Binder.getCallingUid()` 的结果
     * @param selfUid `Process.myUid()`
     * @param extraTrustedUids 运行期解析出来的额外可信 uid（融合设备中心）
     */
    fun isTrusted(
        callerUid: Int,
        selfUid: Int,
        extraTrustedUids: Set<Int> = emptySet()
    ): Boolean = callerUid == selfUid ||
        callerUid in PRIVILEGED_UIDS ||
        callerUid in extraTrustedUids

    /**
     * 拒绝之后**必须做什么**（2026-10-20 审查 S2-2）。
     *
     * 这是判据的另一半，单独写出来是因为踩过一次：`onTransact` 里 `return false` 而不往
     * reply 里写任何东西时，调用方代理是
     * `transact → readException()（空 Parcel 读 int = 0，当作"没有异常"）→ readInt()（也是 0）`，
     * 而 `AirPodsResult.OK == 0` —— **被拒绝在调用方看来是成功**。
     *
     * 所以拒绝必须走 [REFUSAL_REPORTED_VIA] 那条：把异常写进 reply 并 `return true`，
     * 让 `readException()` 真的抛出来。`ControlCallerPolicyTest` 与
     * `InternalControlBoundaryTest` 都会断言这条契约没有被改回去。
     */
    const val REFUSAL_REPORTED_VIA = "Parcel.writeException"

    /** 拒绝时写进 reply 的异常类型名（日志与测试共用同一个字符串）。 */
    const val REFUSAL_EXCEPTION_TYPE = "SecurityException"
}
