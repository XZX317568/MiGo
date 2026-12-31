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

从自己的分支向 `main` 提 PR，一次解决一个问题。写清对应 Issue、改动原因、测试结果和未验证范围。请勿提交 APK 或签名配置。保留上游版权头并注明新增依赖来源与许可。

## 发布前元数据检查

在 `hyperpods-bridge` 的 PowerShell 7 中，传入待发 tag、GitHub 的预发布标记及**全部 APK 文件名**；失败返回非零。此入口只校验元数据，不读 APK，不鉴别实际包名或签名，也不发布。

```powershell
# 本次故障样本：必须失败（preview 被误标为正式）
./tools/check-release.ps1 -Tag v0.3.0-preview -Prerelease false -ApkName MiGo-0.3.0-preview.apk
# 正确预览与上一正式版：均通过
./tools/check-release.ps1 -Tag v0.3.0-preview -Prerelease true -ApkName MiGo-0.3.0-preview.apk
./tools/check-release.ps1 -Tag v0.2.0 -Prerelease false -ApkName MiGo-0.2.0.apk
./tools/check-release-test.ps1
```

正式版只接受一个 `MiGo-X.Y.Z.apk`；预览只接受一个对应的 `MiGo-X.Y.Z-preview.apk` 或 `MiGo-X.Y.Z-preview-debug.apk`，必须显式预发布。debug 预览与正式包不是覆盖升级关系，不要引导旧客户端覆盖安装；改文件名不能改变真实包名、构建类型或签名。Android CI 离线回归这些输入，但发布前仍须对本次待发元数据运行检查。

现有更新回放也在 Android CI 的正常构建**之后**单独运行，不向正常 APK 加测试资源。需要本地复跑时：

```powershell
. ./tools/_gradle.ps1
Invoke-HyperPodsGradle -Root $PWD.Path -Tasks @('-PhpUiRender', ':app:testDebugUnitTest', '--tests', 'me.hyperpods.bridge.ui.UpdateChannelReplayTest', '--tests', 'me.hyperpods.bridge.ui.UpdateReplayTest', '--max-workers=2')
```

回放使用固定 HTTP/Android 边界，不访问真实 Releases 或设备；首次准备 Gradle/Robolectric 公开依赖仍需可用的依赖缓存或下载。
