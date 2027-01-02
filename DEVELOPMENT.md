# MiGo 开发指南

## 只从公开仓主线开发

唯一开发基线是公开仓 **`XZX317568/MiGo` 的 `origin/main`**。不要从旧本地 `main`、`Lab` 或历史私有仓整树覆盖，也不要用历史一次性导出脚本覆盖公开仓。

## 目录与职责速查

以下路径相对 `hyperpods-bridge/`；`K/` 指 `app/src/main/java/me/hyperpods/bridge/` 下的包目录，不是独立 Gradle 模块。

| 路径 | 改动落点 |
| --- | --- |
| `K/protocol/` | AACP 帧、耳机控制会话、设置读回与链路状态 |
| `K/service/` | 连接服务、Binder/AIDL 控制入口、生命周期与后台恢复 |
| `K/backend/` | 协议后端接口、控制与电量快照，供服务和界面共享 |
| `K/ui/` | 独立 App 页面、共享控件、手动版本检查 |
| `K/xposed/` | LSPosed 宿主 Hook、HyperOS 原生页面与系统入口注入 |
| `K/widget/` | 桌面电量/模式小组件与快照存储 |
| `K/preferences/` | 本地偏好存储、导入与导出 |
| `app/src/main/res/` | `res/` 布局、双语文案、样式与图形资源 |
| `tools/_gradle.ps1` | 统一 Gradle 入口，处理 Windows 路径、SDK 与本次构建进程清理 |
| `app/src/test/` | 默认 JVM 单测、文案/资源断言与架构守卫 |
| `app/src/renderTest/` | 显式开启的 Robolectric UI/原生页面离线回放及资源夹具 |

## 日常开发四步

1. **切分支**：`git fetch origin` 后执行 `git switch -c <主题分支> origin/main`，从最新主线开始。
2. **最小改动**：先补能复现问题的反例，确认红灯后修到绿灯；只改本单必需文件。
3. **跑验证**：先跑相关测试，再跑下面的常规门禁；改 UI/原生页面时另跑渲染回放。
4. **提 PR**：向 `main` 提单主题 PR，写清改动和证据；不混改无关文件，不提交 APK、签名材料或临时日志。

## 验证分两层，CI 绿灯不等于回放全过

准备 JDK 21、PowerShell 7、Android SDK 35、Build Tools 35.0.0、NDK 27.0.12077973、CMake 3.22.1 和 ffmpeg；配置 `JAVA_HOME`、`ANDROID_HOME`。以下均在公开仓根目录执行。

**常规 CI 门禁**（与 `.github/workflows/android-ci.yml` 一致，不带 `-PhpUiRender`）：

```powershell
pwsh -NoProfile -Command '
  [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false); $OutputEncoding = [Console]::OutputEncoding;
  if (!$IsWindows) { chmod +x ./hyperpods-bridge/gradlew };
  . ./hyperpods-bridge/tools/_gradle.ps1;
  exit (Invoke-HyperPodsGradle -Root (Join-Path $PWD.Path "hyperpods-bridge") -Tasks @(
    ":app:testDebugUnitTest", ":app:lintDebug", ":app:assembleDebug", "--max-workers=2"))
'
```

**UI / 原生页面回放**（显式传入 `-PhpUiRender`，默认 GitHub Android CI 不包含）：

```powershell
pwsh -NoProfile -Command '
  [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false); $OutputEncoding = [Console]::OutputEncoding;
  if (!$IsWindows) { chmod +x ./hyperpods-bridge/gradlew };
  . ./hyperpods-bridge/tools/_gradle.ps1;
  exit (Invoke-HyperPodsGradle -Root (Join-Path $PWD.Path "hyperpods-bridge") -Tasks @(
    "-PhpUiRender", ":app:testDebugUnitTest", "--max-workers=2"))
'
```

Windows 用 `pwsh` 与 `;`，不用 `&&`；保持 UTF-8 无 BOM。**同时只跑一个 Gradle 进程**；不要手敲 `gradlew` 绕过 `_gradle.ps1`。任务失败立即查看本次日志，不以另一层验证的绿灯替代。

## 硬约束与证据口径

- **Release 不混淆**：`app/build.gradle.kts` 故意保持 `isMinifyEnabled = false`（资源收缩也关闭），避免 Xposed 按类名/方法名反射静默失效。
- **AIDL 只追加**：`app/src/main/aidl/` 的新方法只能追加到末尾，不能删除、重排或改动既有槽位；`ArchitectureAndAgentGuardTest` 钉住八个接口的有序签名。
- **构建标记唯一来源**：`K/xposed/FeatureUiInjector.kt` 的 `BUILD_MARK`，当前为 `20261230-guidefix4`。`ArchitectureAndAgentGuardTest` 检查 `YYYYMMDD-slug` 格式；`ui/FrontendAuditRegressionTest`、`ui/FullDisplayAuditRegressionTest` 均钉住当前值（均在 `app/src/test/java/me/hyperpods/bridge/`）。改标记须同步相关守卫，不能只改构建脚本。
- **更新只查元数据**：`K/ui/UpdateSession.kt`、`UpdateClient.kt` 与 `UpdateSheet.kt` 当前只检查 GitHub Releases 元数据，不提供应用内下载与安装；`app/src/main/res/values/strings.xml:625` 明示暂不提供下载。安装包需到 Releases 页面手动获取。
- **实测不外推**：仅实测 Redmi Turbo 4 Pro + HyperOS 4 + AirPods Pro 2（A3049）；免 Root、非小米 Root 和其他机型均待社区实测。报告分别标注离线测试、渲染回放和真机证据，并注明机型/系统/耳机型号；详见 [兼容性](COMPATIBILITY.md)。

## 避免盲改的两个现状

- **`allow_off` 未读不等于禁用**：A3049 的 `0x34` 可能不回报；未读时仍允许显式 Off。只有确认 `false` 才隐藏/禁用 Off；显式 Off 请求由当前物理会话的 `OffModePermission` / `ProtocolSession.ensureOffModeForSession` 恢复允许状态，不要改成读取失败默认 `false`（参见 `OffSegmentPolicyTest`、`OffCellAvailabilityTest`）。
- **既有回放失败定位提示**：`hyperpods-bridge/app/src/renderTest/java/me/hyperpods/bridge/xposed/NativeFeaturePageReplayTest.kt:430`（手势卡条目顺序）与 `:1037`（已发送状态摘要）仍有断言。仅供排查，是否复现以本次回放为准；它们不在默认 CI 内。
