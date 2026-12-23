package me.hyperpods.bridge.xposed

/** Presentation guards must not disable the system's normal HFP control plane. */
internal object FastConnectInterruptionPolicy {
    fun shouldSuppress(mediaActive: Boolean): Boolean = mediaActive

    /**
     * Existing playback, a locally-known connected profile, or a just-yielded peer hold needs no
     * connection prompt.
     *
     * 三个入参的**来源**（2026-10-18 去竞态批次，签名保持不变）：
     *  - [mediaActive]：`AudioManager.isMusicActive`，本进程直接问；
     *  - [profilesConnected]：`BluetoothA2dpBridge.localProfilesUp()` —— 本进程收到的
     *    A2DP/HFP `CONNECTION_STATE_CHANGED` 事实，不再读适配器全局状态（多设备时后者会把
     *    别的设备的连接算进来）；
     *  - [peerHoldsAudio]：`BluetoothA2dpBridge.peerHoldsAudioRecently()` 的 **10 秒锐窗口**。
     *    10 分钟 TTL 的 `peerHoldsAudioActive()` 只给重连看门狗用 —— 让出之后长期仍属正常状态，
     *    拿它当弹窗判据会把用户真正需要的开盖弹窗一起吞掉（误拦比不拦更糟，见 R17）。
     *
     * 任何一项**未知**都由调用方传 false：本判据宁可少拦（退回 ROM 原生行为），也不拿未知
     * 冒充"已连着"。真没连上时的开盖弹窗必须照旧出现。
     */
    fun shouldSuppressSheet(
        mediaActive: Boolean,
        profilesConnected: Boolean,
        peerHoldsAudio: Boolean = false
    ): Boolean = mediaActive || profilesConnected || peerHoldsAudio

    /** Only for our automatic watchdog, never for BluetoothHeadset/HeadsetService requests. */
    fun shouldDeferAutomaticHfpRetry(mediaActive: Boolean, audioModeNormal: Boolean): Boolean =
        mediaActive && audioModeNormal
}
