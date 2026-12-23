# MiGo (HyperPods Bridge)

[简体中文](README.md) · [Compatibility](COMPATIBILITY.md) · [Contributing](CONTRIBUTING.md) · [Changes](CHANGELOG.md)

Check and control AirPods on a Xiaomi phone, even when you also use them with an iPhone or iPad.

**100% free and open source ([GPLv3](LICENSE)). All features are free. Internet access only for manual updates. No ads, in-app purchases, payments or activation codes.**

## Is MiGo right for your phone? (One unified APK)

Check your combination of brand and Root access before installing:

| Your device | What works | Recommendation |
|---|---|---|
| **Xiaomi / Redmi / POCO + Root (LSPosed)** | **Full experience**: App controls + Settings Bluetooth injection + Device Hub card + Island / open-case popup + official 2×2 battery widget + multipoint switch (only Redmi Turbo 4 Pro + HyperOS 4 + A3049 tested so far) | **Recommended**; enable the LSPosed scope after install |
| **Non-Xiaomi + Root (LSPosed)** | **Partial enhancements (untested)**: App controls + generic Bluetooth hooks; **no** Xiaomi Settings injection, Device Hub, Island or official 2×2 widget | Welcome to test and report back |
| **Xiaomi / Redmi / POCO + No Root** | **Basic App only (untested)**: no system injection or official widget; Bluetooth AACP controls depend on whether your ROM allows them | Try as a companion app, without expecting system integration |
| **Non-Xiaomi + No Root** | **Basic App only (untested, lowest compatibility)**: depends entirely on ROM AACP support, no system enhancements | Not the primary target; check [Compatibility](COMPATIBILITY.md) first |

## What to expect

See the battery levels reported by each bud and the case, change supported listening modes and switch playback back to your phone. Playing a sound on the case is experimental. Public builds omit the WeChat native call bridge (`wechat_owned`).

The author tested **Redmi Turbo 4 Pro + HyperOS 4 + AirPods Pro 2 (A3049)**. The source maps AirPods 1–5 and AirPods Pro 1–3 against Apple specifications (10 variants / 29 model numbers, excluding Max and Beats). A mapping is not a hardware test. Reports and pull requests from people with other phones and earbuds are especially welcome.

System integration goes beyond normal Bluetooth pairing. It requires a compatible Xposed framework such as LSPosed and changes Settings and Bluetooth processes. Learn how to disable the module before enabling it. Public builds use system icons and original graphics instead of Apple pairing photos.

## Build and test

Install JDK 21, PowerShell 7, Android SDK 35 with Build Tools 35.0.0, NDK 27.0.12077973 and CMake 3.22.1. Set `JAVA_HOME` and `ANDROID_HOME`. Open `pwsh` in the directory containing this README on Linux, macOS or Windows:

```powershell
cd hyperpods-bridge
if (!$IsWindows) { chmod +x gradlew }
. ./tools/_gradle.ps1
Invoke-HyperPodsGradle -Root $PWD.Path -Tasks @(':app:testDebugUnitTest', ':app:lintDebug', ':app:assembleDebug')
```

A return value of `0` means success. Find the debug APK in `app/build/outputs/apk/debug/`. The first build downloads dependencies. No phone or release credentials are needed.

## Privacy

`INTERNET` is only for user-initiated checks and downloads from official MiGo GitHub Releases. The APK stays private. After checking the package, build type, signing certificates and higher version code, MiGo uses `REQUEST_INSTALL_PACKAGES` only when you choose to install. Android asks for confirmation. No scheduled checks or automatic diagnostic uploads. Battery observation automatically runs bounded BLE observation in the foreground and can require precise Location permission. Foreground service, notifications, boot, audio and overlay permissions support connection status and controls. Never post full diagnostic logs.

Independent project, unaffiliated with Apple or Xiaomi. See [third-party notices](NOTICE.md).
