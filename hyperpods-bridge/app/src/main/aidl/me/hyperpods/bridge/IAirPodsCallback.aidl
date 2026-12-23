package me.hyperpods.bridge;

/**
 * State push from AirPodsControlService to Settings UI / clients.
 *
 * ★ `oneway`（挑刺第 17 轮，S2）：这是一条**单向**状态推送，调用方不需要等结果。
 * 服务端在**主线程**上逐个回调（`dispatchState` → `pushTo`），若声明成同步调用，
 * 客户端进程被 MIUI 冻结时 `transact` 会一直不返回 → **服务主线程停摆**（ANR 面：
 * `modeTick`/`onBind`/`chargingTick` 全排在后面）。
 * 加 `oneway` 后 `transact` 立即返回（不等待远端），冻结的客户端再也堵不住服务。
 *
 * 为什么安全：两个客户端实现（`SettingsInjector` / `MainActivity`）在回调体里**只做**
 * 易失写 + 投递到自己的 handler，本就不依赖"同步完成"的语义。
 *
 * 注意：`oneway` 不改变方法签名与 transaction 码，仍是**追加/就地**兼容的（Binder 按声明顺序编号）。
 */
interface IAirPodsCallback {
    oneway void onStateChanged(
        boolean connected,
        int noiseMode,
        int batteryLeft,
        int batteryRight,
        int batteryCase,
        boolean earDetectionEnabled,
        boolean conversationalAwarenessEnabled,
        String deviceName,
        String statusMessage
    );

    /**
     * 连接真值三态（追加在末尾，不改上面方法的顺序）。
     * 取值同 [IAirPodsControl.getLinkState]：0/1/2 = 控制在线 / 仅系统连接 / 真未连接。
     *
     * 单独一条回调而不是塞进 `onStateChanged` 的参数列表 —— 那会改变已声明方法的签名，
     * 老进程与新服务混跑时会错位。
     */
    oneway void onLinkState(int state);
}
