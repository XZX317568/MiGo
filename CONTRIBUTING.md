# 贡献指南

**有另一款耳机？** 不必先写代码。请在 Issue 填写手机型号、系统版本、耳机型号编号与固件、是否启用系统增强，以及复现步骤、预期和实际结果。分别记录 App 和系统设置页的表现。请勿附上序列号、蓝牙地址、通知内容、密钥或原始转储。

## 新增或校准型号

1. 先核对 Apple 规格并附来源。在 `hyperpods-bridge/app/src/main/java/me/hyperpods/bridge/protocol/` 查看 `AirPodsModel.kt` 的编号和能力，核对 `ModelFeaturePolicy.kt` 的功能条件、`ModelBatteryTopology.kt` 的电池映射。不要从同代其他型号推断未知能力。
2. 在 `app/src/test/java/` 补一组支持和不支持的样例。真机上分别检查连接、左右耳与盒电量、模式切换后的回读以及断开重连。把能重复观察到的结果写入 [兼容性表](COMPATIBILITY.md)，未测项保留为待验证。
3. 按 [README](README.md#本地验证) 准备环境，在仓库根目录的 PowerShell 7 中运行：

```powershell
cd hyperpods-bridge
if (!$IsWindows) { chmod +x gradlew }
. ./tools/_gradle.ps1
Invoke-HyperPodsGradle -Root $PWD.Path -Tasks @(':app:testDebugUnitTest', ':app:lintDebug', ':app:assembleDebug')
```

从自己的分支向 `main` 提 PR，一次解决一个问题。写清对应 Issue、改动原因、测试结果和未验证范围。请勿提交 APK、签名配置、Apple 配对图或系统提取的图形。保留上游版权头并注明新增依赖来源与许可。
