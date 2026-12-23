package me.hyperpods.bridge;

import android.os.Bundle;

import me.hyperpods.bridge.IAirPodsCallback;

/**
 * Stable IPC for HyperOS settings injection and other clients.
 * Noise modes align with LibrePods listening modes where possible:
 *   0 = Off, 1 = Noise Cancellation, 2 = Transparency, 3 = Adaptive
 * Battery: 0-100, or -1 if unknown / disconnected.
 * Return codes: 0 = ok, negative = error (see AirPodsResult).
 */
interface IAirPodsControl {
    boolean isServiceReady();
    boolean isConnected();

    /**
     * Charging case is present/reporting (AACP battery CASE not DISCONNECTED).
     * Case-related features must check this — same idea as Apple: no case link → no case features.
     */
    boolean isCaseConnected();

    /** Latest human-readable status (find-case progress, handoff, errors). */
    String getStatusMessage();

    String getDeviceName();
    /**
     * modelNumber from the AACP INFORMATION packet, e.g. "A2931". Empty until one arrives.
     * The UI uses it to hide settings the connected buds do not support.
     */
    String getModelNumber();
    /**
     * Rename AirPods (AACP 0x1A RENAME) and set Bluetooth alias.
     * Empty / too long → ERR_INVALID_ARG.
     */
    int setDeviceName(String name);

    int getBatteryLeft();
    int getBatteryRight();
    int getBatteryCase();

    int getNoiseMode();
    int setNoiseMode(int mode);

    boolean isEarDetectionEnabled();
    int setEarDetectionEnabled(boolean enabled);

    boolean isConversationalAwarenessEnabled();
    int setConversationalAwarenessEnabled(boolean enabled);

    /** Adaptive Volume (AACP 0x26) — 自动调节媒体音量. */
    boolean isAdaptiveVolumeEnabled();
    int setAdaptiveVolumeEnabled(boolean enabled);

    /**
     * Adaptive Audio strength (AACP AUTO_ANC_STRENGTH 0x2E).
     * UI scale 0..100: 0 = more ambient, 100 = stronger adaptive ANC.
     */
    int getAdaptiveAncStrength();
    int setAdaptiveAncStrength(int strength);

    /**
     * Custom EQ (AACP CUSTOM_EQ 0x63).
     * Recommended (off) vs Custom (on); bands low/mid/high each 0..100.
     */
    boolean isCustomEqEnabled();
    int setCustomEqEnabled(boolean enabled);
    int getCustomEqLow();
    int getCustomEqMid();
    int getCustomEqHigh();
    int setCustomEq(int low, int mid, int high);

    /**
     * Microphone mode (AACP 0x01 MIC_MODE).
     * 0 = Automatic, 1 = Always right, 2 = Always left.
     * -1 = no local setting or device readback has been recorded yet.
     */
    int getMicMode();
    int setMicMode(int mode);

    /**
     * In-case tone (AACP 0x31 IN_CASE_TONE_CONFIG) — chime when buds dock in case.
     * 0x01 on / 0x02 off.
     */
    boolean isInCaseToneEnabled();
    int setInCaseToneEnabled(boolean enabled);

    /**
     * Dock-chime loudness 0..100 (AACP IN_CASE_TONE_VOLUME 0x40).
     * Distinct from the earbud tone volume 0x1F; this one is only pushed when a case link exists.
     */
    int getInCaseToneVolume();
    int setInCaseToneVolume(int volume);
    /**
     * Long-press stem noise-mode cycle (AACP 0x1A LISTENING_MODE_CONFIGS).
     * Bitmask: bit0=Off(0x01), bit1=ANC(0x02), bit2=Transparency(0x04), bit3=Adaptive(0x08).
     * At least two modes required.
     */
    int getLongPressNoiseModes();
    int setLongPressNoiseModes(int mask);

    /**
     * Stem press-and-hold action per bud (AACP 0x16 CLICK_HOLD_MODE).
     * action: 0 = 聆听模式 (noise control cycle), 1 = 手机助理 (小爱 / system assistant).
     */
    int getPressHoldLeft();
    int setPressHoldLeft(int action);
    int getPressHoldRight();
    int setPressHoldRight(int action);

    /**
     * Stem single / double / triple press action (host-handled via STEM_CONFIG 0x39).
     * pressType: 0 = single, 1 = double, 2 = triple
     * action: 0=播放/暂停 1=下一曲 2=上一曲 3=手机助理 4=聆听模式切换
     */
    int getStemPressAction(int pressType);
    int setStemPressAction(int pressType, int action);

    /**
     * Multi-device (phone + iPad etc.). Needs VendorID spoof (act as Apple).
     * When enabled: AUTOMATIC_CONNECTION + ownership/TiPi handoff.
     */
    boolean isMultiDeviceEnabled();
    int setMultiDeviceEnabled(boolean enabled);

    /** AACP 0x20 — AirPods auto-connect to this device when in range. */
    boolean isAutomaticConnectionEnabled();
    int setAutomaticConnectionEnabled(boolean enabled);

    /** Claim audio ownership from the other connected device (e.g. iPad). */
    int takeOverAudio();

    /**
     * Find AirPods Pro 2 / AirPods 4 charging case: BLE Find My play-sound
     * (case speaker). Nearby only; not iCloud Find My network.
     */
    int playCaseFindSound();
    int stopCaseFindSound();

    /** Opaque JSON for extended LibrePods settings (Phase 3). */
    String getExtendedConfigJson();
    int setExtendedConfigJson(String json);

    /**
     * Table-driven single-byte on/off AACP settings (software mute, sleep detection, auto answer,
     * one-bud ANC, Siri multitone, hearing assist — all 0x01 on / 0x02 off on the wire).
     * Ids are the stable strings of BoolFeature; an unknown id is rejected, never guessed.
     */
    boolean getToggle(String id);
    int setToggle(String id, boolean enabled);
    /** Ids currently exposed, so the UI can render them without hard-coding the list twice. */
    String[] listToggleIds();

    /**
     * Single-byte settings with a small fixed value list instead of on/off (double-click interval,
     * press-and-hold interval, volume-swipe interval). Values are addressed by index into the
     * feature's own value list — see ChoiceFeature.
     */
    int getChoice(String id);
    int setChoice(String id, int index);
    String[] listChoiceIds();

    /**
     * Hearing Aid (AACP 0x2C). Two bytes on the wire — enrolled then enabled — driven together
     * because the settings UI never offers one without the other.
     */
    boolean isHearingAidEnabled();
    int setHearingAidEnabled(boolean enabled);

    void registerCallback(IAirPodsCallback cb);
    void unregisterCallback(IAirPodsCallback cb);

    /** Ask service to (re)connect AACP if possible. */
    int requestConnect();

    /**
     * Call when the system AirPods settings page opens.
     * Clears temporary Conversation Awareness → Transparency UI state and restores
     * the user-selected listening mode for display (firmware often already restored
     * acoustics without a LISTENING_MODE packet).
     */
    void settleUiNoiseMode();

    // ── 只读设备信息（Apple 在 AirPods 页底部显示 型号 / 固件版本 / 序列号）────────────────
    // ⚠ 新方法一律**追加在接口末尾**：AIDL 按声明顺序分配 Binder TRANSACTION_* 码，
    // 往中间插会让其后所有方法的事务码整体位移 —— 万一出现"客户端跑的是旧 dex、服务端已是新 APK"
    // （LSPosed 缓存旧 dex 实测发生过），旧客户端会把 getBatteryLeft() 打到 getSerialNumber() 上，
    // Parcel 层不报错，只是**静默返回错数据**。
    /**
     * Firmware version from the AACP INFORMATION packet, e.g. "6A321"（Apple 在 AirPods 页底部
     * 显示「固件版本」）。Empty until an INFORMATION packet arrives.
     */
    String getFirmwareVersion();
    /** Serial number from the AACP INFORMATION packet; empty until one arrives. */
    String getSerialNumber();
    /**
     * Human-readable marketing name for the connected model, e.g. "AirPods Pro 2"
     * (Apple 的「关于」页里的「型号名称」行). Derived from the AACP model number;
     * unknown model numbers fall back to the raw model number string.
     */
    String getModelName();

    /**
     * 当前 AACP 会话**实时连接**的耳机蓝牙地址（大写 MAC）。
     *
     * 未连接 / 地址未知一律返回**空串** —— 绝不返回名字、绝不返回「已配对但未连接」的设备地址，
     * 调用方（查找提示音的选路）据此判断「有没有确认的目标设备」。
     *
     * 依旧遵守上面的铁律：**新方法只能追加在末尾**，往中间插会整体位移 Binder 事务码。
     */
    String getConnectedDeviceAddress();

    /** Internal diagnostics only; the service requires its own UID. */
    int runDiagnosticProbe(String name, int value);

    /**
     * 提示声音量 0..100 (AACP CHIME_VOLUME 0x1F) —— 无障碍页的「提示声音量」。
     * 与 getInCaseToneVolume(0x40)是两个独立设置。返回本地最近一次记录的值(写入保存或设备回读)。
     */
    int getToneVolume();
    int setToneVolume(int volume);

    /**
     * 连接真值三态（2026-10-18 connect1）—— **追加在末尾**，不改上面任何方法的顺序。
     *
     * 0 = CONTROL_READY：控制通道在线（电量/模式都是真值）；
     * 1 = SYSTEM_ONLY：系统蓝牙链路在，控制通道按策略待命；**这不是"未连接"**；
     * 2 = OFFLINE：系统链路也不在，才是真正的未连接。
     *
     * 为什么需要它：以前界面只有 `isConnected()` 一个布尔，AACP 一断就写「未连接」，
     * 而系统 ACL 明明连着、音乐也照常从耳机出 —— 用户看到的就是"它自己断连了"。
     */
    int getLinkState();

    /**
     * 「本模块的界面现在开着」上报（connect1）。
     *
     * 为什么必须走 Binder：注入页跑在 `com.android.settings` 进程（uid 1000），而控制会话在
     * 本 App 进程 —— 进程内计数**跨不过去**（R17 的同款坑：判据看着对，实际永远不生效）。
     * `visible=true` 表示"用户正在看"，控制通道可以立刻拉回来；`false` 表示离开。
     *
     * 只影响"要不要开控制通道"，**不影响媒体路由**（多设备下仍不抢音频）。
     */
    void notifyUiSurface(boolean visible);

    /**
     * 前台服务健康（2026-10-21 OI-K85）—— **追加在末尾**。
     *
     * 0 = 正常（或未知）；1 = 最近一次 `startForeground` 失败、且之后没再成功过。
     *
     * 为什么需要它：`startAsForeground()` 失败时服务其实**不在前台**（随时会被系统回收，
     * 后续控制表现为偶发「没反应」），而代理侧仍拿得到可用的 binder、`isServiceReady()` 也
     * 返回 true —— 注入页因此会一直以为一切正常。有了这条，设置页在待命态可以区别
     * 「控制通道在待命」与「常驻服务根本没起来」。
     */
    int getForegroundState();

    /**
     * Mode intent with a service-owned token. A fresh click uses retry=false and a new token;
     * a bounded retry reuses that token with retry=true. Appended for Binder compatibility.
     */
    int setNoiseModeIntent(int mode, String token, boolean retry);

    /** Visibility owned by a registered callback; death/unregister clears it automatically. */
    void notifyUiSurfaceOwned(IAirPodsCallback owner, boolean visible);

    /**
     * 注入侧上报「宿主接线健康」（OI-K167）—— **追加在末尾**。
     *
     * wired=true：设置页注入链真的接上了（FeatureUiInjector 的 fragment / wear 钩子）；
     * wired=false：进程跑起来了但一个钩子都没挂上（宿主改类名 / LSPosed 给旧插件 dex）。
     * 注入进程在 JavaActivity 恢复时上报一次（60 秒节流）；App 自检页按「新鲜度 + wired」显示，
     * 读不到就说「尚未检测到」，不拿旧记录假装正常。detail 只用于诊断，App 不展示原文。
     *
     * **返回值（复核 M4）**：true = 服务确认已落盘；false = 旧服务（void 的兼容代理恒读成 false）
     * 或本次未落盘。调用方必须把 false 当作「还没报成、稍后重试」，不得记节流/打成功日志 ——
     * 这是新旧 APK 混用时唯一的真假成功判据。
     */
    boolean reportHostWiring(boolean wired, String detail);

    /**
     * 控制后端是否已经启动（复核 M2）—— **追加在末尾**。
     *
     * App 的状态行走 getLinkState()，而那个调用会惰性初始化后端，于是 App 永远观察不到
     * 「桥接没启动」，只能写「未连接」，与通知的「控制桥接未启动」并存。
     * 这条只读，不触发初始化；App 在刷新头图时先问它，再决定要不要读 linkState。
     * 旧服务没有这条方法时调用方会收到 RemoteException，应把「读不到」当成未知而不是「已启动」。
     */
    boolean isBridgeStarted();

    /** Read-only UI state. Appended: every existing transaction number stays unchanged. */
    Bundle getUiSnapshot();
    /** Scoped island command. OK means accepted; completion is reported in the UI snapshot. */
    int returnAudio(String address, long sessionId, long occupancyGeneration);
    /** Select a bonded address for model verification; selection does not grant control. */
    int requestConnectDevice(String address);

    /** Private head-gesture configuration/readiness. No message body or draft is returned. */
    Bundle getHeadGestureState();
    int configureHeadGestures(in Bundle settings);
    /** Explicit setup action; permission and native voice results are reported in state. */
    int prepareHeadGestures();
    /** A 30-second recognition-only trial; cancellation requires the same caller and token. */
    int setHeadGestureTrial(String token, boolean enabled);
    /** Explicit manager launch request; completion in scope_setup_status is not scope approval. */
    int openHeadGestureScopeManager();
}
