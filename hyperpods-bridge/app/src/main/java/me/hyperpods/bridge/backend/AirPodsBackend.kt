package me.hyperpods.bridge.backend

/**
 * Protocol backend abstraction.
 *
 * 当前唯一实现是 `ProtocolAirPodsBackend`（LibrePods 衍生的 AACP）。
 * 早期曾有一个离线开发用的 `StubAirPodsBackend`，2026-10-16 挑刺第 12 轮已删除 ——
 * 它是**死代码**（`AirPodsControlService.chooseBackend()` 从不返回它），且里面的硬编码假型号
 * 曾让 `OI-C9c` 担心"用户会看到假信息"（该风险实际不可达）。

 */
interface AirPodsBackend {
    fun isReady(): Boolean
    fun isConnected(): Boolean

    /** Captured by the state owner, not assembled from Binder getters. */
    fun uiSnapshot(): ControlUiSnapshot

    fun setHeadTrackingListener(listener: ((me.hyperpods.bridge.protocol.HeadTrackingSample) -> Unit)?) {}
    fun startHeadTracking(address: String, sessionId: Long): Boolean = false
    fun stopHeadTracking(address: String, sessionId: Long) {}
    fun headTrackingState(): me.hyperpods.bridge.protocol.HeadTrackingState =
        me.hyperpods.bridge.protocol.HeadTrackingState()

    /**
     * 系统蓝牙链路（ACL）是否还连着我们这台耳机。
     *
     * **只用于如实显示**，不参与任何鉴权判定：控制通道（AACP）断掉不等于耳机断开。
     * 多设备模式下本模块刻意"系统链路在但没在用就先不开控制通道"，此时界面必须写
     * 「系统已连接 · 控制待命」而不是「未连接」。
     */
    fun systemLinkUp(): Boolean = false

    /** Null means this target has no valid system-link observation and control is not ready. */
    fun observedLinkState(): Int? =
        me.hyperpods.bridge.protocol.LinkTruth.of(isConnected(), systemLinkUp()).code()

    /** 最近一次控制链路掉线原因（[me.hyperpods.bridge.protocol.LinkDropReason] 的 ordinal）。 */
    fun linkDropReasonCode(): Int = 0

    /** 恢复状态机已经尝试重连几次。 */
    fun controlRecoveryAttempts(): Int = 0

    /** 空闲恢复已主动停手（不再唤醒耳机）。 */
    fun controlRecoveryStopped(): Boolean = false

    /** 被「让出 / 用户断开 / 停止」取消过，等用户动作。 */
    fun controlBlockedByUser(): Boolean = false

    /**
     * 跨进程的「本模块界面是否在前台」上报（注入页在 settings 进程，进程内计数传不过来）。
     * 只影响控制通道什么时候开，不影响媒体路由。
     */
    fun notifyUiSurface(visible: Boolean) {}

    /**
     * 请求一次「只读电量」的短窗口（连上耳机 / 亮屏时由服务触发）。
     *
     * 为什么要它：官方「设备电量」小组件读 AACP 电量，而控制通道是按需打开的 ——
     * 不播放、不开页面时没有电量，小组件只能空着。读到电量后通道会自动让出。
     */
    fun requestBatteryProbe(address: String? = null): Boolean = false

    /** Authenticated offline opening; not a control request or an admission token. */
    fun onOpeningProbe(address: String, openingAt: Long, cancel: Boolean) {}

    /** Verified BLE proximity lid state from foreground observation; never grants control admission. */
    fun onVerifiedLidState(address: String, lidOpen: Boolean, observedAtMs: Long) {}

    /** Trusted lid event only; never changes the selected device or authorizes audio takeover. */
    fun requestOpeningBattery(address: String, openingAt: Long, deadline: Long,
        support: me.hyperpods.bridge.protocol.DeviceSupportChannel.Token? = null): Boolean = false
    fun cancelOpeningBattery(address: String, openingAt: Long,
        support: me.hyperpods.bridge.protocol.DeviceSupportChannel.Token? = null) {}

    /** Case battery reporting / case link present. */
    fun isCaseConnected(): Boolean
    fun statusMessage(): String
    fun deviceName(): String
    fun setDeviceName(name: String): Int
    fun batteryLeft(): Int
    fun batteryRight(): Int
    fun batteryCase(): Int

    /** 最近一次真正解析成功的电池报文时刻（单调时钟）；0 = 从未收到。 */
    fun lastBatteryReadingAtMs(): Long = 0L
    /** Fresh, session-scoped report used only by the App's battery rings. */
    fun appBatterySnapshot(): AppBatterySnapshot = AppBatterySnapshot()

    /** Real explicit CASE report only; not shared display/cache battery state. */
    fun caseBatteryObservation(): CaseBatteryObservation? = null

    /**
     * 充电状态（AACP 电池包里各分量的 status == CHARGING）。
     * 设置页的"闪电"图标需要它：OS4 上系统自己的 AirCore 拿不到这些值（实测全 0），
     * 所以由模块把真实充电状态传给设置页自己画。
     */
    fun batteryLeftCharging(): Boolean
    fun batteryRightCharging(): Boolean
    fun batteryCaseCharging(): Boolean
    fun noiseMode(): Int
    fun confirmedNoiseMode(): Int
    fun listeningModeReadback(): me.hyperpods.bridge.protocol.ListeningModeReadback =
        me.hyperpods.bridge.protocol.ListeningModeReadback()
    fun setNoiseMode(mode: Int): Int
    /** Deferred intents are tied to the physical session that accepted the click. */
    fun setNoiseModeForSession(mode: Int, sessionId: Long, address: String): Int = me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
    fun ensureOffModeForSession(sessionId: Long, address: String): Int = me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
    fun earDetectionEnabled(): Boolean
    fun setEarDetectionEnabled(enabled: Boolean): Int
    fun conversationalAwarenessEnabled(): Boolean
    fun setConversationalAwarenessEnabled(enabled: Boolean): Int
    fun adaptiveVolumeEnabled(): Boolean
    fun setAdaptiveVolumeEnabled(enabled: Boolean): Int
    /**
     * Adaptive Audio strength UI 0..100 (AACP AUTO_ANC_STRENGTH).
     * 0 = more ambient, 100 = stronger adaptive ANC.
     */
    fun adaptiveAncStrength(): Int
    fun adaptiveStrengthReadback(): me.hyperpods.bridge.protocol.AdaptiveStrengthReadback =
        me.hyperpods.bridge.protocol.AdaptiveStrengthReadback()
    fun setAdaptiveAncStrength(strength: Int): Int
    /** Delayed notification actions may only write to their accepting Adaptive session. */
    fun setAdaptiveAncStrengthScoped(strength: Int, sessionId: Long, address: String): Int =
        me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
    /** Custom EQ (AACP 0x63). */
    fun customEqEnabled(): Boolean
    fun setCustomEqEnabled(enabled: Boolean): Int
    fun customEqLow(): Int
    fun customEqMid(): Int
    fun customEqHigh(): Int
    fun setCustomEq(low: Int, mid: Int, high: Int): Int
    /** 0=auto 1=always right 2=always left; -1 when no local setting or readback exists. */
    fun micMode(): Int
    fun setMicMode(mode: Int): Int
    fun inCaseToneEnabled(): Boolean
    fun setInCaseToneEnabled(enabled: Boolean): Int
    /** Dock-chime loudness 0..100 (AACP 0x40). Distinct from the earbud tone volume 0x1F. */
    fun inCaseToneVolume(): Int
    fun setInCaseToneVolume(volume: Int): Int
    /** Earbud tone volume 0..100 (AACP CHIME_VOLUME 0x1F); ~/无障碍页「提示声音量」. */
    fun toneVolume(): Int
    fun setToneVolume(volume: Int): Int
    /** Table-driven single-byte on/off AACP settings; see BoolFeature. */
    fun boolFeature(id: String): Boolean
    fun setBoolFeature(id: String, enabled: Boolean): Int
    fun boolFeatureIds(): List<String>

    /** Table-driven single-byte settings with a fixed value list; see ChoiceFeature. */
    fun choiceFeature(id: String): Int
    fun setChoiceFeature(id: String, index: Int): Int
    fun choiceFeatureIds(): List<String>

    /** Hearing Aid (AACP 0x2C): enrolled + enabled as one switch. */
    fun hearingAidEnabled(): Boolean
    fun setHearingAidEnabled(enabled: Boolean): Int

    /** Send one not-yet-UI'd command by name/hex id; used to probe undocumented value ranges. */
    fun probeCommand(name: String, value: Int): Int

    /** modelNumber from the INFORMATION packet; empty until it arrives. */
    fun modelNumber(): String
    /** Firmware version from the INFORMATION packet; empty until it arrives. */
    fun firmwareVersion(): String
    /** Serial number from the INFORMATION packet; empty until it arrives. */
    fun serialNumber(): String
    /** Bitmask: Off=0x01 ANC=0x02 Transparency=0x04 Adaptive=0x08 */
    fun longPressNoiseModes(): Int
    fun setLongPressNoiseModes(mask: Int): Int
    /** 0 = listening-mode cycle, 1 = phone assistant (XiaoAI etc.) */
    fun pressHoldLeft(): Int
    fun setPressHoldLeft(action: Int): Int
    fun pressHoldRight(): Int
    fun setPressHoldRight(action: Int): Int
    /**
     * pressType 0/1/2 = single/double/triple;
     * action 0..4 = playPause/next/prev/assistant/cycleNoise
     */
    fun stemPressAction(pressType: Int): Int
    fun setStemPressAction(pressType: Int, action: Int): Int
    fun multiDeviceEnabled(): Boolean
    fun setMultiDeviceEnabled(enabled: Boolean): Int

    /**
     * 一行状态快照（只读诊断）：\`adb shell dumpsys activity service <pkg>/.service.AirPodsControlService\`。
     * 默认实现给非协议后端（预览等）返回固定串，避免每个实现都要写。
     */
    fun stateDigest(reason: String): String = "unavailable"
    /** Last connection-stage events for the existing read-only service dump. */
    fun connectionTrace(): List<String> = emptyList()
    fun automaticConnectionEnabled(): Boolean
    fun setAutomaticConnectionEnabled(enabled: Boolean): Int
    fun takeOverAudio(): Int
    fun returnAudio(address: String, sessionId: Long, generation: Long): Int = me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
    fun refreshPeerCallState() {}
    fun playCaseFindSound(): Int
    fun stopCaseFindSound(): Int
    fun extendedConfigJson(): String
    fun setExtendedConfigJson(json: String): Int
    fun requestConnect(): Int
    fun requestConnectDevice(address: String): Int = me.hyperpods.bridge.AirPodsResult.ERR_UNSUPPORTED
    /**
     * 当前会话**实时连接**的耳机蓝牙地址（大写 MAC）；未连接 / 未知一律空串。
     * 不做名字猜测，也不返回「已配对但未连接」的设备地址。
     */
    fun connectedDeviceAddress(): String
    fun onStart()
    fun onStop()
    fun setOnStateChanged(listener: () -> Unit)

    /**
     * Settings page opened: drop temporary CA transparency and restore preferred mode for UI.
     */
    fun settleUiNoiseMode()
}
