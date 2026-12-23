# MiGo (HyperPods Bridge)

[English](README_EN.md) · [兼容性](COMPATIBILITY.md) · [参与贡献](CONTRIBUTING.md) · [更新记录](CHANGELOG.md)

在小米手机上查看和控制 AirPods，也方便与 iPhone／iPad 共用耳机。

**100% 免费开源（[GPLv3](LICENSE)），全部功能均免费开放，仅手动更新联网，无广告、无内购、无收款，也不需要任何授权码。**

## 适合你吗？（只需下载 1 个统一 APK）

安装前先按「手机品牌 × 是否有 Root」对照自己能用多少：

| 你的手机 | 实际可用范围 | 建议 |
|---|---|---|
| **小米 / Redmi / POCO + 已 Root（LSPosed）** | **完整主线体验**：App 控制 + 系统蓝牙详情页注入 + 融合中心卡片 + 超级岛/开盖弹窗 + 官方 2×2 电池组件 + 多设备切回（目前仅实测 Turbo 4 Pro + HyperOS 4 + A3049） | **最推荐**，安装后按引导开启 LSPosed 作用域 |
| **非小米 + 已 Root（LSPosed）** | **部分增强（未实测）**：App 控制 + 部分通用蓝牙进程能力；**没有**小米设置页注入、融合中心、超级岛、官方 2×2 组件 | 欢迎作为社区测试者试用并反馈 |
| **小米 / Redmi / POCO + 无 Root** | **仅基础 App（未实测）**：无系统注入和官方组件；普通蓝牙连接、电量/模式/开盖弹窗取决于系统是否放行 AACP | 可试用，勿按完整系统融合预期 |
| **非小米 + 无 Root** | **仅基础 App（未实测，兼容性最低）**：同样取决于 ROM 是否放行 AACP，无系统增强 | 不作为主推人群；建议先看[兼容性](COMPATIBILITY.md) |

## 哪些能用？

连接耳机后，在 App 查看左右耳和充电盒上报的电量，或切换耳机支持的聆听模式。与 iPhone／iPad 共用时，可按需要把播放切回手机。充电盒播放声音仍是实验功能。公开版不含微信原生来电适配（`wechat_owned`）。

本人实测验证组合为 **Redmi Turbo 4 Pro + HyperOS 4 + AirPods Pro 2（A3049）**。源码已按苹果官方规格预适配 AirPods 1–5 与 AirPods Pro 1–3（共 10 款 / 29 个型号，不含 Max/Beats）。预适配不代表每项功能都经过真机验证。非常欢迎持有其他机型或型号的社区开发者实测、反馈与提交 PR！

普通蓝牙连接与系统增强是两回事。系统设置页和蓝牙进程的增强依赖兼容的 Xposed 框架（如 LSPosed），可能影响系统稳定性。请先了解如何停用模块，再选择是否启用。公开版使用系统图标和原创图形，未附带 Apple 配对照片。

## 本地验证

准备 JDK 21、PowerShell 7、Android SDK 35（Build Tools 35.0.0）、NDK 27.0.12077973 和 CMake 3.22.1，设置 `JAVA_HOME` 与 `ANDROID_HOME`。从本 README 所在目录打开 `pwsh`，在 Linux、macOS 或 Windows 运行：

```powershell
cd hyperpods-bridge
if (!$IsWindows) { chmod +x gradlew }
. ./tools/_gradle.ps1
Invoke-HyperPodsGradle -Root $PWD.Path -Tasks @(':app:testDebugUnitTest', ':app:lintDebug', ':app:assembleDebug')
```

返回 `0` 表示成功。调试包位于 `app/build/outputs/apk/debug/`。首次构建需要下载依赖，无需手机或发布签名。

## 隐私与权限

手动更新：点按检查才访问 MiGo 官方 GitHub Releases，点按立即更新才下载到应用私有目录。验证包名、版本类型、签名和更高版本代码后，由你发起并在系统界面确认安装。不自动上传诊断，不定时联网。BLE 电量观察会在前台自动执行有限 BLE 观察，可能需要精确位置权限。请勿在 Issue 上传完整诊断日志。

| 用途 | Android 权限 |
| --- | --- |
| 手动检查与下载更新、请求系统安装 | `INTERNET`、`REQUEST_INSTALL_PACKAGES` |
| 蓝牙连接与附近设备发现 | `BLUETOOTH`、`BLUETOOTH_ADMIN`、`BLUETOOTH_CONNECT`、`BLUETOOTH_SCAN`、`ACCESS_FINE_LOCATION`、`ACCESS_COARSE_LOCATION` |
| 后台连接与通知 | `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_CONNECTED_DEVICE`、`POST_NOTIFICATIONS`、`RECEIVE_BOOT_COMPLETED` |
| 音频控制与浮窗 | `MODIFY_AUDIO_SETTINGS`、`SYSTEM_ALERT_WINDOW` |

独立社区项目，与 Apple、小米均无隶属关系。详见[第三方声明](NOTICE.md)。
