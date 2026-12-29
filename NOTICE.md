# 第三方组件、衍生代码与商标声明（NOTICE）

本文件随发布件一同分发，用于说明 **HyperPods Bridge** 里有哪些别人的东西、各自什么许可。

## 1. 本项目自身的许可

HyperPods Bridge 以 **GNU General Public License v3.0** 发布，全文见同目录 [LICENSE](LICENSE)。

- **版权人/年份**：`Copyright (C) 2026 蛋炒饭`（`LICENSE` 末尾也有同一行）。
- 为什么是 GPLv3：本模块内嵌了 **LibrePods** 与 **SEEMOO AirGuard** 的衍生代码（第 2 节），这些衍生代码要求相应作品按 GPLv3 分发。
- 分发 APK 时请同时提供匹配版本的完整对应源码、构建脚本、许可证和版权声明。以下 app/ 路径均相对 hyperpods-bridge/。

## 2. 上游衍生代码（GPLv3）

### 2.1 LibrePods

上游：<https://github.com/librepods-org/librepods>（GPLv3）。

**保留上游版权头、逐文件衍生**的源码：

| 文件 | 用途 |
|---|---|
| `app/src/main/java/me/hyperpods/bridge/protocol/bluetooth/AACPManager.kt` | AACP 控制命令编解码 |
| `app/src/main/java/me/hyperpods/bridge/protocol/bluetooth/ATTManager.kt` | 历史全局 ATT 管理器，未用于本轮通透调音；独立实验实现见 `protocol/transparency` |
| `app/src/main/java/me/hyperpods/bridge/protocol/bluetooth/BluetoothConnectionManager.kt` | L2CAP 连接管理 |
| `app/src/main/java/me/hyperpods/bridge/protocol/transparency/TransparencySettings.kt` | 非医疗通透调音的完整值编解码与字段保留；衍生自 LibrePods `data/Transparency.kt`，保留 GPL-3.0-or-later 来源头 |
| `app/src/main/java/me/hyperpods/bridge/protocol/data/Capability.kt` | 能力位映射 |
| `app/src/main/java/me/hyperpods/bridge/protocol/data/ControlCommandRepository.kt` | 控制命令标识表 |
| `app/src/main/java/me/hyperpods/bridge/protocol/data/CustomEq.kt` | 自定义均衡器数据 |
| `app/src/main/java/me/hyperpods/bridge/protocol/data/Packets.kt` | 报文定义 |
| `app/src/main/java/me/hyperpods/bridge/protocol/data/StemAction.kt` | 耳机柄动作 |
| `app/src/main/java/me/hyperpods/bridge/protocol/utils/BluetoothCryptography.kt` | 蓝牙侧加解密辅助 |
| `app/src/main/java/me/hyperpods/bridge/protocol/VerifiedLidState.kt` | 配对身份解析（`ah` 函数） |
| `app/src/main/java/me/hyperpods/bridge/protocol/ProtocolSession.kt` | AACP 会话主实现 |
| `app/src/main/java/me/hyperpods/bridge/protocol/HeadGestureDetector.kt` / `HeadTracking.kt` | LibrePods 头部动作识别移植、传感器报文解析与会话隔离 |
| `app/src/main/cpp/l2c_fcr_hook.cpp` / `.h` | native L2CAP 挂钩（Apple VendorID） |

独立通透调音通道与界面还参考上游 `bluetooth/ATTManager.kt`、`services/AirPodsService.kt` 和 `presentation/screens/TransparencySettingsScreen.kt`。本轮采用独立连接、串行请求和会话清理，不复用历史全局 ATT socket；A3049 实际效果待验收。

此外协议实现参考了上游 `librepods/docs/`（`control_commands.md`、`opcodes.md`、`AAP Definitions.md`）
与 [aln](https://github.com/kavishdevar/aln) 的 AAP 定义。**这些衍生与移植使整个模块按 GPLv3 分发。**

### 2.2 SEEMOO AirGuard

上游：SEEMOO Lab 的 **AirGuard**（GPL）。本模块 `protocol/FindMyCaseSound.kt` 的「播放声音」
报文（GATT play-sound 协议）**基于 AirGuard 的实现**，保留上游来源说明；相关 payload 为本项目
自行整理的实验性变体（见该文件注释），因此该功能在 README 里标注为实验性。

### 2.3 Beats 协议资料

本轮型号编号与共享 AACP 控制格式参考 CAPod（GPL-3.0，Copyright darken / CAPod contributors）及 MagicPodsCore（GPL-3.0，Copyright Aleksandr Maslov / Andrei Litvintsev）。核对版本分别为 `b6c3208eaca66b291377598b0b4202b95450983a` 与 `04af4bdeb5cbdc7cb6eeba9b0acf2076cc6d3c16`。未将其图片或整套应用打包；Beats 功能允许列表与本项目电池/界面接线独立实现。相关来源：<https://github.com/d4rken-org/capod>、<https://github.com/steam3d/MagicPodsCore>。

## 3. 其它第三方代码

原生小爱接口桥接 `app/src/main/java/me/hyperpods/bridge/head/voice/` 参考本机 Mika 的
`XiaoAiBridgeHooks` / `NativeXiaoAiAsrHooks`（Apache-2.0），仅移入原生播报、识音和完成回调的适配方式；
保留来源头，许可证全文随源码位于同目录 `MIKA-LICENSE.txt`。HyperPods 的运行不依赖安装 Mika。

| 组件 | 位置 | 许可 | 说明 |
|---|---|---|---|
| XZ Embedded（xz 解压器） | `app/src/main/cpp/xz/` | **0BSD**（文件头 SPDX 标注） | 用于 native 侧解压，作者 Lasse Collin / Igor Pavlov |
| Xposed API (`de.robv.android.xposed:api:82`) | 仅 `compileOnly` | Apache-2.0 | **不打包**，运行时由 LSPosed 提供 |
| libxposed API (`io.github.libxposed:api:101.0.0`) | 仅 `compileOnly` | Apache-2.0 | **不打包**，运行时由框架提供 |
| AndroidX（core-ktx / appcompat / preference-ktx / activity-ktx） | Gradle 依赖 | Apache-2.0 | **随包分发** |
| Material Components (`com.google.android.material`) | Gradle 依赖 | Apache-2.0 | **随包分发** |
| Kotlin 标准库 / kotlinx-coroutines | Gradle 依赖 | Apache-2.0 | **随包分发** |

> `compileOnly` 的依赖不进入 APK；其余 `implementation` 依赖按 Apache-2.0 **随包分发**，
> 其许可全文与 NOTICE 可在各自上游仓库取得（本仓库不分发它们的源码，只分发编译产物）。

## 4. 商标声明

- **AirPods / AirPods Pro / AirPods Max / AirPods 图形** 是 **Apple Inc.** 的商标。
- **HyperOS / MIUI / 小米** 是**小米公司**的商标。
- 本项目与 Apple Inc.、小米公司**均无任何关联，未获其授权、赞助或背书**。
- 公开版不分发 Apple 配对图片、ROM 图标或微信原生来电适配（`app/src/main/cpp/wechat_owned/` 及其 `native_profile.hpp`、内置 ShadowHook）。公开版使用 Android 框架图标、原创几何图形与系统字体标签，替换表见 `hyperpods-bridge/tools/public-artwork-policy.json`。
- 公开版 `app/src/main/assets/support/` 仅保留作者个人微信/支付宝赞赏码，用于自愿赞赏；全部功能均免费开源，不绑定任何付费或解锁逻辑。

## 5. 免责

本模块通过 Xposed 框架在系统进程内注入，**会改变系统设置页与蓝牙进程的行为**。
使用前请确认你能承担由此带来的风险（包括但不限于：系统页异常、蓝牙连接异常、需要恢复出厂设置）。
作者不对任何设备损坏或数据丢失负责。
