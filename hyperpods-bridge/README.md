<picture>
  <source media="(prefers-reduced-motion: reduce)" srcset="../assets/migo-zh-still.webp">
  <img src="../assets/migo-zh.webp" width="100%" alt="打开 MiGo，左右拖动自适应滑块。进入小米融合设备中心，直接在 AirPods 卡片上切换通透、降噪和自适应。另有系统蓝牙页、桌面电池小组件和超级岛电量演示。">
</picture>

<div align="center">

**[下载 APK](https://github.com/XZX317568/MiGo/releases/latest)** · [兼容性](../COMPATIBILITY.md) · [更新记录](../CHANGELOG.md) · [English](README_EN.md)

</div>

# MiGo · 把 AirPods 放进 Android 与小米系统里

MiGo 是一款免费开源的 AirPods 伴侣。独立 App **免 Root** 就能查看左右耳与充电盒电量，并在系统允许时调节耳机设置；启用 **Root + LSPosed** 后，还能直接把控制放进 **HyperOS 原生系统入口**。

相比只做一个独立设置页，MiGo 重点打磨了五处体验：**一根滑块调自适应音频**、**系统蓝牙设置**、**融合设备中心卡片**、**超级岛电量**和**官方 2×2 电池小组件**。

## 五处核心体验

> **自适应音频滑块**（App 与小米蓝牙设置同款；能否调节视系统支持或 Root + LSPosed 而定）
>
> 选中「自适应」后，模式槽平滑展开成滑块——向左滑听到更多环境声，向右滑加强降噪。

以下四项需要 **Root + LSPosed**，仅适用于运行兼容版 HyperOS 的小米、Redmi 和 POCO 手机：

- **蓝牙设置**：打开 **设置 → 蓝牙 → AirPods**，直接调整降噪、自适应音频和左右耳手势，不用再跳进 MiGo。
- **融合设备中心**：在 AirPods 卡片上查看左右耳和充电盒电量，轻点「通透」「自适应」或「降噪」当场切换。
- **超级岛电量**：在 **MiGo → 系统显示** 里关闭「开盖弹窗」，打开「超级岛电量」。下次开盖，仅在顶部胶囊显示左右耳电量。
- **官方 2×2 电池小组件**：直接在桌面添加小米官方电池小组件，同时查看手机、左右耳和充电盒的电量，不用另装组件。

## 哪些功能需要 Root？

独立 App 和系统增强共用一个 APK（Android 10+）。部分手机能听歌，但不允许第三方 App 改设置。

| 功能 | App（免 Root） | Root + LSPosed |
| :--- | :---: | :---: |
| 耳机与充电盒电量 | ✓ | ✓ |
| 聆听模式与自适应音频 | 需系统支持 | ✓ |
| 声音、手势与入耳检测 | 需系统支持 | ✓ |
| 播放提示音找耳机 | 需系统支持 | ✓ |
| 蓝牙增强与双连 | — | 需设备支持 |
| 蓝牙设置与融合设备中心 | — | 仅限兼容的 HyperOS |
| 超级岛与电池小组件 | — | 仅限兼容的 HyperOS |

**实测组合**：Redmi Turbo 4 Pro · HyperOS 4 · AirPods Pro 2（USB-C，A3049）。

可用功能取决于耳机型号和固件。[查看各型号的实测情况](../COMPATIBILITY.md) · [反馈你的机型](../CONTRIBUTING.md)。能识别型号不等于所有功能均已验证，蓝牙增强仍需更多机型实测。

## App 里还能调什么

- **手势**：分别设置左右耳的长按动作，调整按压速度，或开启轻扫调节音量。
- **声音与佩戴**：设置三段均衡器、麦克风、单耳降噪、自动入耳检测和对话感知。
- **查找耳机**：先摘下两只耳机，再选择左耳或右耳播放提示音。检测到佩戴时不会响铃。仅限附近查找，不提供地图定位。
- **双设备连接**（需 Root + LSPosed）：AirPods 同时连接安卓手机和 iPhone 或 iPad 时，可以查看哪台设备正在使用耳机，并手动切回安卓手机。重连时，MiGo 会读取耳机上的最新设置。自动切换受设备和系统限制，仍待完整实测。

## 安装与连接

1. 在 [Releases](https://github.com/XZX317568/MiGo/releases/latest) 的 **Assets** 下下载 `.apk` 文件并安装。
2. 在手机的蓝牙设置里配对并连接 AirPods。打开 MiGo，按提示选择手机环境并允许蓝牙连接。
3. 先看左右耳的电量。若缺少充电盒读数，请在手机旁打开盒盖。看到聆听模式选项后，切换一次，确认耳机有响应。

<details>
<summary><strong>启用蓝牙增强或小米系统增强（Root + LSPosed）</strong></summary>

在 LSPosed 管理器中启用 MiGo，按引导勾选手机上可用的推荐作用域。非小米手机只需选择蓝牙相关项。

| 作用域 | 用途 |
| --- | --- |
| `com.android.bluetooth`、`com.xiaomi.bluetooth`（如有） | 通用蓝牙增强、兼容设备的双连和音频控制 |
| `com.android.settings` | 小米蓝牙详情页里的耳机控制 |
| `com.milink.service` | 小米融合设备中心卡片 |
| `com.miui.securitycenter` | 官方桌面电池小组件 |

保存手头的工作，重启手机，再到 **MiGo → 帮助与设置 → 检测与修复** 查看哪些功能已启用。模块会影响系统进程。如果出现异常，请先停用模块并重启手机，再试用独立 App。

</details>

## 遇到问题

打开 **MiGo → 帮助与设置 → 检测与修复**，检查蓝牙连接、权限和系统增强是否正常。

[反馈问题](../CONTRIBUTING.md)时，请附上手机型号、系统版本、耳机型号编号和复现步骤，并注明问题出在 App 还是系统设置里。[查看已有问题](https://github.com/XZX317568/MiGo/issues)

<details>
<summary><strong>隐私、权限与手动更新</strong></summary>

全部功能均免费开放。只有你在「关于 MiGo」中手动检查或下载更新时，MiGo 才会访问 GitHub Releases。安装前，应用会核对包名、构建类型、签名和版本，再交由系统确认。诊断报告会脱敏，分享前仍请检查内容。不要公开序列号、蓝牙地址、自定义设备名、通知或原始系统日志。

授予精确位置权限后，App 进入前台会自动执行有限 BLE 观察，补充充电盒等广播电量；退到后台停止观察。蓝牙连接服务与 BLE 扫描是两件事。

| 用途 | Android 权限 |
| --- | --- |
| 已配对设备、连接与前台蓝牙观察 | `BLUETOOTH`、`BLUETOOTH_ADMIN`、`BLUETOOTH_CONNECT`、`BLUETOOTH_SCAN`、`ACCESS_FINE_LOCATION`、`ACCESS_COARSE_LOCATION` |
| 维持连接、开机恢复和低电量通知 | `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_CONNECTED_DEVICE`、`RECEIVE_BOOT_COMPLETED`、`POST_NOTIFICATIONS` |
| 查找时的音频路由、可选开盖弹窗 | `MODIFY_AUDIO_SETTINGS`、`SYSTEM_ALERT_WINDOW` |
| 手动检查更新、下载和请求安装 | `INTERNET`、`REQUEST_INSTALL_PACKAGES` |

</details>

## 本地验证

<details>
<summary><strong>架构、构建环境与测试命令</strong></summary>

![独立 App 和可选的小米系统入口共用 MiGo 的连接服务](../assets/migo-architecture.svg)

准备 JDK 21、PowerShell 7、Android SDK 35、Build Tools 35.0.0、NDK 27.0.12077973 和 CMake 3.22.1，设置 `JAVA_HOME` 和 `ANDROID_HOME`。在仓库根目录运行：

```powershell
cd hyperpods-bridge
if (!$IsWindows) { chmod +x gradlew }
. ./tools/_gradle.ps1
Invoke-HyperPodsGradle -Root $PWD.Path -Tasks @(':app:testDebugUnitTest', ':app:lintDebug', ':app:assembleDebug')
```

调试包在 `hyperpods-bridge/app/build/outputs/apk/debug/`。公开构建使用系统资源和原创图形，不含 Apple 配对图片或微信原生来电适配。参见[贡献指南](../CONTRIBUTING.md)。

</details>

MiGo 基于 [GPLv3](../LICENSE) 开源。部分协议实现衍生自 [LibrePods](https://github.com/librepods-org/librepods)，详见[第三方声明](../NOTICE.md)。MiGo 是独立社区项目，与 Apple 或小米无隶属或背书关系。相关商标归各自权利人所有。
