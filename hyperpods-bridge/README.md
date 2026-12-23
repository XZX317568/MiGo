<div align="center">

<img src="../assets/logo.svg" width="108" height="108" alt="MiGo Logo" />

# MiGo

**让 AirPods 在小米澎湃 OS 上拥有原生级融合体验，并无缝与 iPhone／iPad 共用**

[![Release](https://img.shields.io/github/v/release/XZX317568/MiGo?style=flat-square&color=285DF4&label=下载正式版)](https://github.com/XZX317568/MiGo/releases/latest)
[![License: GPLv3](https://img.shields.io/badge/开源许可-GPLv3-16A34A?style=flat-square)](../LICENSE)
[![Android 10+](https://img.shields.io/badge/Android-10%2B%20(API%2029--35)-0EA5E9?style=flat-square)](../COMPATIBILITY.md)
[![HyperOS + LSPosed](https://img.shields.io/badge/主线融合-HyperOS%20%2B%20LSPosed-7C3AED?style=flat-square)](#系统增强配置root--lsposed)

**[立即下载 APK](https://github.com/XZX317568/MiGo/releases/latest)** · **[English](README_EN.md)** · **[型号兼容性](../COMPATIBILITY.md)** · **[更新记录](../CHANGELOG.md)** · **[参与贡献](../CONTRIBUTING.md)**

<br/>

<img src="../assets/migo-overview.svg" width="100%" alt="MiGo 界面总览：独立 App 控制、HyperOS 原生融合与 0-100 健康分排障" />

</div>

---

## 为什么做 MiGo？

同时使用 **小米／Redmi 手机** 与 **iPhone／iPad + AirPods** 时，最头疼的往往不是“连不上蓝牙”，而是割裂感：看不到精确的左右耳和充电盒电量、切不了自适应音频强度、在苹果设备上改了设置回连安卓被旧配置覆盖、两台设备来回抢音频却没法顺手切回来。

**MiGo（原内部代号 HyperPods Bridge）** 用 **1 个统一安装包** 解决两件事：
1. **精致的独立 App 控制面板**：还原熟悉的苹果 AirPods 设置层级，所有共享设置严格跟随耳机真实回读，绝不在重连时乱写旧缓存覆盖你在 iPad／iPhone 上的修改。
2. **HyperOS 系统级无感融合**（需兼容 Root + LSPosed）：把电量、聆听模式、跨设备切回直接注入到**澎湃 OS 系统蓝牙详情页、融合设备中心、原生超级岛和小米官方桌面 2×2 电池小组件**里，像小米自家旗舰耳机一样自然。

> **100% 免费开源（[GPLv3](../LICENSE)）**：全部功能均免费开放。无广告、无内购、无打赏弹窗、不需要任何授权码；零遥测、零后台定时唤醒，**仅在你手动点击「检查更新」时联网**。

---

## 核心功能一览

| 模块 | 支持的能力与设计细节 |
|---|---|
| **分体电量与低电提醒** | 实时读取左耳、右耳、充电盒电量与充电状态及新鲜度；前台进入时自动执行有限 BLE 观察补充广播电量（绝不全天候后台扫蓝牙耗电）；未知值诚实留空不伪造 `0%`。 |
| **聆听模式与自适应强度** | 按耳机代际提供 **关闭 / 通透 / 自适应 / 降噪**；选中自适应时支持内联无级拖动 **0–100 自适应音频强度**（`0` = 更多环境声，`100` = 更强降噪）。 |
| **跨苹果设备共用与切回** | 启用双设备（Apple VendorID 增强）后可与 iPhone／iPad 双连；首页、融合中心卡片及跨设备超级岛实时提示远端占用，支持**一键切回手机**及本机播放自动接管（通话期间自动避让不抢麦）。 |
| **声音、EQ 与摘戴暂停** | 自动人耳检测（摘下暂停／戴上恢复，仅控制本副耳机正在播放的媒体）、对话感知、个性化音量、三段曲线均衡器（EQ）、麦克风单选、入睡暂停与充电盒提示音。 |
| **手势与无障碍** | 左右耳按住动作（多选切换聆听模式或唤醒语音助手）、单击／双击／三击按压动作、轻扫调节音量、按下速度与按住时长、单耳降噪。 |
| **安全左右耳查找** | 左右耳分声道高频提示音查找；内置 **A2DP 路由租约**与**新鲜在耳保护**（检测到佩戴在耳时拒绝响铃保护听力），30 秒自动停止。 |
| **澎湃 OS 原生界面融合** | 系统蓝牙详情页 26+ 项原生 MIUIX 控件注入、小米融合设备中心（Milink）卡片直切模式、开盖电量超级岛／自定义弹窗、小米官方桌面 **2×2「电池」小组件**实时供数。 |
| **0–100 健康分检测** | 一键诊断蓝牙握手、权限、前台服务、5 项系统宿主接线与官方组件状态；支持离线 JSON 转移本机偏好，以及自动剥离 MAC／序列号／IRK 的**脱敏诊断报告导出**。 |

---

## 架构与工作原理

<div align="center">
<img src="../assets/migo-architecture.svg" width="100%" alt="MiGo 架构图：AirPods 协议层、统一 APK 核心服务与 HyperOS 5 大系统宿主" />
</div>

---

## 适合你的手机吗？（只需下载 1 个统一 APK）

安装前可按 **「手机品牌 × 是否有 Root（LSPosed）」** 对照预期体验：

| 你的运行环境 | 实际可用范围 | 推荐度 |
|---|---|---|
| **小米 / Redmi / POCO + 已 Root（LSPosed）** | **完整主线体验**：独立 App + 系统蓝牙详情页注入 + 融合设备中心卡片 + 超级岛／开盖弹窗 + 官方 2×2 电池组件 + 多设备切回与摘戴暂停 | **最推荐**（安装后按引导勾选 LSPosed 作用域并重启） |
| **非小米 Android + 已 Root（LSPosed）** | **通用增强（待社区实测）**：独立 App + 通用蓝牙进程钩子；**不含**澎湃设置页注入、融合中心、超级岛与小米 2×2 电池组件 | 欢迎作为社区先行者试用反馈 |
| **小米 / Redmi / POCO + 无 Root** | **基础 App 通道（待社区实测）**：无系统界面注入与官方组件；基础连接、电量与模式控制取决于系统 ROM 是否放行 Classic AACP | 可作为轻量伴侣 App 试用 |
| **非小米 Android + 无 Root** | **基础 App 通道（待社区实测）**：完全取决于当前 ROM 对 Classic AACP L2CAP 的放行情况，无系统级增强 | 建议先阅读[兼容性表](../COMPATIBILITY.md) |

> **硬件实测说明**：作者本人主力实测环境为 **Redmi Turbo 4 Pro + HyperOS 4 + AirPods Pro 2（USB-C，A3049）**。代码已按苹果官方硬件规格预适配 **AirPods 1–5** 与 **AirPods Pro 1–3**（共 10 款、29 个型号编号，不含 Max／Beats；充电盒发声仍作为隐藏实验项，公开版不含 `wechat_owned` 微信原生来电模块）。非常欢迎持有其他机型或耳机型号的朋友提交[兼容性实测反馈或 PR](../CONTRIBUTING.md)！

---

## 快速上手指南

1. **下载安装**：前往 **[GitHub Releases](https://github.com/XZX317568/MiGo/releases/latest)** 下载最新的 `MiGo-0.2.0.apk` 并安装，先在系统蓝牙中正常配对你的 AirPods。
2. **首次引导**：打开 MiGo，在第 2 步按本机实际情况选择环境档位（**无 Root / 通用 Root / 小米增强**），并按提示授予蓝牙连接与通知权限（引导全程不主动弹 `su` 申请 Root）。
3. **系统增强配置（Root + LSPosed 用户）**：
   打开 **LSPosed 管理器** → 启用 **MiGo** 模块 → 勾选以下系统宿主作用域：
   - `com.android.settings`（系统设置：蓝牙详情页原生控制与电量注入）
   - `com.android.bluetooth` 与 `com.xiaomi.bluetooth`（蓝牙栈：L2CAP FCR 补丁、VendorID 双设备与 Android 13+ 自动摘戴播放控制）
   - `com.milink.service`（小米融合设备中心：原生耳机卡片模式切换与跨设备切回）
   - `com.miui.securitycenter`（手机管家：小米官方桌面 2×2「电池」小组件耳机电量供数）
4. **重启生效与体检**：勾选作用域后**重启一次手机**让系统宿主加载模块，随后打开 MiGo 进入 **帮助与设置 → 检测与修复**，查看 **0–100 健康分圆环**确认各项增强全部就绪。

---

## 本地构建与验证

准备 **JDK 21**、**PowerShell 7 (`pwsh`)**、**Android SDK 35**（Build Tools `35.0.0`）、**NDK `27.0.12077973`** 和 **CMake `3.22.1`**，配置好 `JAVA_HOME` 与 `ANDROID_HOME`。在仓库根目录打开 `pwsh`（支持 Windows / Linux / macOS）：

```powershell
if (!$IsWindows) { chmod +x gradlew }
. ./tools/_gradle.ps1
Invoke-HyperPodsGradle -Root $PWD.Path -Tasks @(':app:testDebugUnitTest', ':app:lintDebug', ':app:assembleDebug')
```

退出码为 `0` 即代表单测、Lint 与构建全部通过，生成的调试安装包位于 `hyperpods-bridge/app/build/outputs/apk/debug/`（公开版默认启用系统图标与原创几何图形，无需任何私有图片或签名密钥即可完整编译）。

---

## 隐私承诺与权限清单

- **零后台联网（手动更新机制）**：MiGo 配置了严格的 `cleartextTrafficPermitted="false"`，全工程除手动更新模块外无任何网络调用。仅当你在「关于 MiGo」中主动点击检查更新时才访问官方 GitHub Releases，仅点击立即更新时才下载到应用私有目录，并在严格核验**包名、构建类型、签名证书指纹与递增版本号**后交由系统安装器确认。
- **有限前台 BLE 观察**：仅在已补齐系统精确位置权限且打开 App 进入前台时，才会自动执行有限 BLE 观察以补充充电盒／广播电量（带超时保护，退到后台立即停止，绝不常驻扫描）。
- **脱敏诊断**：导出的排障报告采用严格字段白名单，自动剔除蓝牙 MAC 地址、设备序列号、IRK 密钥、自定义耳机名与通知正文；提交 Issue 时请勿附上未脱敏的原始系统日志。

| 权限用途 | 申请的 Android 权限 |
|---|---|
| 手动检查与下载官方更新、拉起系统安装确认 | `INTERNET`、`REQUEST_INSTALL_PACKAGES` |
| 经典蓝牙连接、配对设备识别与前台有限 BLE 观察 | `BLUETOOTH`、`BLUETOOTH_ADMIN`、`BLUETOOTH_CONNECT`、`BLUETOOTH_SCAN`、`ACCESS_FINE_LOCATION`、`ACCESS_COARSE_LOCATION` |
| 耳机连接常驻前台服务、开机恢复与低电提醒通知 | `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_CONNECTED_DEVICE`、`POST_NOTIFICATIONS`、`RECEIVE_BOOT_COMPLETED` |
| 查找耳机音量路由保护与可选自定义开盖弹窗 | `MODIFY_AUDIO_SETTINGS`、`SYSTEM_ALERT_WINDOW` |

---

## 致谢与声明

- 本项目协议层部分实现衍生自开源项目 [LibrePods](https://github.com/kavishdevar/librepods)（GPLv3），完整衍生说明与第三方开源组件许可见 [NOTICE.md](../NOTICE.md)。
- MiGo 是独立的开源社区项目，与 Apple Inc. 及小米集团（Xiaomi）均无任何隶属或官方合作关系。AirPods、iPhone、iPad、HyperOS 等名称均为其各自权利人的商标。
