<div align="center">

<img src="../assets/logo.svg" width="108" height="108" alt="MiGo Logo" />

# MiGo

**Native-grade AirPods integration for Xiaomi HyperOS, seamlessly shared with your iPhone & iPad**

[![Release](https://img.shields.io/github/v/release/XZX317568/MiGo?style=flat-square&color=285DF4&label=Latest%20Release)](https://github.com/XZX317568/MiGo/releases/latest)
[![License: GPLv3](https://img.shields.io/badge/License-GPLv3-16A34A?style=flat-square)](../LICENSE)
[![Android 10+](https://img.shields.io/badge/Android-10%2B%20(API%2029--35)-0EA5E9?style=flat-square)](../COMPATIBILITY.md)
[![HyperOS + LSPosed](https://img.shields.io/badge/Primary%20Target-HyperOS%20%2B%20LSPosed-7C3AED?style=flat-square)](#quick-start)

**[Download APK](https://github.com/XZX317568/MiGo/releases/latest)** · **[简体中文](README.md)** · **[Compatibility](../COMPATIBILITY.md)** · **[Changelog](../CHANGELOG.md)** · **[Contributing](../CONTRIBUTING.md)**

<br/>

<img src="../assets/migo-overview.svg" width="100%" alt="MiGo visual overview: standalone app controls, HyperOS native integration, and 0-100 health diagnostics" />

</div>

---

## Why MiGo?

Using a **Xiaomi / Redmi phone** alongside an **iPhone / iPad + AirPods** usually breaks down in the details: missing per-bud and case battery readouts, no Adaptive Audio intensity slider, stale Android settings overwriting what you just changed on iPad, and awkward audio handoffs between ecosystems.

**MiGo (formerly HyperPods Bridge)** solves both layers in **one unified APK**:
1. **Polished standalone control panel**: Follows Apple's AirPods settings hierarchy while strictly mirroring real earbuds readback — never pushing stale cached preferences on reconnect to overwrite changes made on your iPhone or iPad.
2. **HyperOS system-level integration** (requires compatible Root + LSPosed): Injects live battery, listening modes, and one-tap cross-device reclaim directly into **HyperOS Bluetooth Details, Xiaomi Fusion Device Hub, Super Island, and the official Xiaomi 2×2 Battery widget**.

> **100% free and open source ([GPLv3](../LICENSE))**: All features are free. No ads, no in-app purchases, no donation popups, and no license codes. Zero telemetry and zero background update polling — **internet access is only used when you manually check for updates**.

---

## Key Features

| Area | Capabilities & Design Details |
|---|---|
| **Per-Bud & Case Battery** | Real-time left bud, right bud, and case battery levels, charging state, and freshness timestamps. Entering the foreground automatically runs bounded BLE observation to supplement broadcast battery (never continuous background scanning); unknown values stay blank instead of faking `0%`. |
| **Listening Modes & Adaptive Audio** | Model-appropriate **Off / Transparency / Adaptive / Noise Cancellation**, plus an inline **0–100 Adaptive Audio slider** (`0` = more ambient sound, `100` = stronger noise reduction). |
| **Apple Dual-Ecosystem Sharing** | Enables seamless dual connection with iPhone / iPad via Apple VendorID enhancement. The home screen, Device Hub card, and cross-device Super Island show remote audio ownership and support **one-tap reclaim** plus automatic local-playback takeover (with active call protection). |
| **Audio, EQ & Ear Detection** | Automatic Ear Detection (pause on removal / resume on wear, scoped strictly to media playing on your AirPods), Conversation Awareness, Personalized Volume, 3-band graphic EQ, Microphone selection, Pause on Sleep, and Case Sound Effects. |
| **Gestures & Accessibility** | Left/Right press-and-hold actions (listening mode cycle or voice assistant), single/double/triple stem press, volume swipe, press speed & hold duration, and Noise Cancellation with one AirPod. |
| **Safe Per-Bud Find My** | High-frequency chime routed independently to Left or Right bud, guarded by an **A2DP routing lease** and **fresh in-ear protection** (refuses to chime if worn in-ear to protect hearing), auto-stopping after 30s. |
| **HyperOS System Fusion** | 26+ native MIUIX controls injected into System Bluetooth Details, Xiaomi Fusion Device Hub (Milink) quick controls, open-case Super Island / custom popup, and live data feed to Xiaomi's official **2×2 Battery widget**. |
| **0–100 Health Diagnostics** | One-tap audit covering Bluetooth handshake, permissions, foreground service, all 5 LSPosed host hooks, and widget binding. Includes offline JSON preference transfer and **redacted diagnostic export** (auto-strips MACs, serial numbers, and IRKs). |

---

## Architecture

<div align="center">
<img src="../assets/migo-architecture.svg" width="100%" alt="MiGo architecture: AirPods protocol layer, unified APK core service, and 5 HyperOS system hosts" />
</div>

---

## Is MiGo Right for Your Phone? (One Unified APK)

Check your **brand × Root (LSPosed)** matrix before installing:

| Your Environment | What Works | Recommendation |
|---|---|---|
| **Xiaomi / Redmi / POCO + Root (LSPosed)** | **Full flagship experience**: Standalone App + Settings Bluetooth Details injection + Fusion Device Hub card + Super Island / open-case popup + official 2×2 Battery widget + multipoint reclaim & ear detection | **Recommended** — enable the LSPosed scopes below and reboot |
| **Non-Xiaomi Android + Root (LSPosed)** | **Generic Root enhancements (community testing needed)**: Standalone App + generic Bluetooth hooks; **no** HyperOS Settings injection, Device Hub, Super Island, or Xiaomi 2×2 widget | Welcome to test and report back |
| **Xiaomi / Redmi / POCO + No Root** | **Basic App channel (community testing needed)**: No system UI injection or official widget; Classic AACP controls depend on whether your ROM allows unpatched L2CAP | Works as a lightweight companion if ROM permits |
| **Non-Xiaomi Android + No Root** | **Basic App channel (community testing needed)**: Depends entirely on ROM support for Classic AACP L2CAP, with no system enhancements | Check [Compatibility](../COMPATIBILITY.md) first |

> **Hardware testing note**: The author's daily-driver test device is **Redmi Turbo 4 Pro + HyperOS 4 + AirPods Pro 2 (USB-C, A3049)**. The codebase maps **AirPods 1–5** and **AirPods Pro 1–3** (10 variants / 29 model numbers, excluding Max and Beats) based on Apple specifications. Playing a sound on the charging case remains a hidden experimental feature, and public builds omit the WeChat native call bridge (`wechat_owned`). Hardware reports and PRs from other devices are very welcome — see [Contributing](../CONTRIBUTING.md).

---

## Quick Start

1. **Download & Install**: Grab the latest `MiGo-0.2.0.apk` from **[GitHub Releases](https://github.com/XZX317568/MiGo/releases/latest)**, install it, and pair your AirPods in Android Bluetooth Settings.
2. **First-Run Setup**: Open MiGo, select your device profile (**No Root / Generic Root / Xiaomi Enhanced**), and grant Bluetooth & Notification permissions (onboarding never prompts `su` automatically).
3. **System Integration (Root + LSPosed users)**:
   Open **LSPosed Manager** → enable **MiGo** → check these 5 system scopes:
   - `com.android.settings` (System Settings: native Bluetooth Details UI injection)
   - `com.android.bluetooth` & `com.xiaomi.bluetooth` (Bluetooth stack: L2CAP FCR patch, Apple VendorID dual-device support, Android 13+ ear-detection media hooks)
   - `com.milink.service` (Xiaomi Fusion Device Hub: native earbud card controls & reclaim)
   - `com.miui.securitycenter` (Xiaomi Security Center: official 2×2 Battery desktop widget data feed)
4. **Reboot & Verify**: **Reboot once** after selecting scopes, then open **Help & Settings → Diagnostics & Repair** in MiGo to confirm the **0–100 Health Score** shows all hooks active.

---

## Build & Test Locally

Install **JDK 21**, **PowerShell 7 (`pwsh`)**, **Android SDK 35** (Build Tools `35.0.0`), **NDK `27.0.12077973`**, and **CMake `3.22.1`**, with `JAVA_HOME` and `ANDROID_HOME` configured. From the repository root in `pwsh` (Windows / Linux / macOS):

```powershell
if (!$IsWindows) { chmod +x gradlew }
. ./tools/_gradle.ps1
Invoke-HyperPodsGradle -Root $PWD.Path -Tasks @(':app:testDebugUnitTest', ':app:lintDebug', ':app:assembleDebug')
```

Exit code `0` confirms unit tests, lint, and debug APK build all pass (`hyperpods-bridge/app/build/outputs/apk/debug/`). Public builds use system icons and original vector graphics — no private artwork or release keystore is required.

---

## Privacy & Permissions

- **Zero background networking (manual updates only)**: `cleartextTrafficPermitted="false"` is enforced globally, and no code outside the manual updater performs network calls. MiGo contacts official GitHub Releases only when you tap **Check for Updates**, downloads to private app storage only on explicit confirmation, and verifies **package name, build type, signing certificate digest, and monotonically increasing version code** before handing off to Android's package installer.
- **Bounded foreground BLE observation**: Battery observation automatically runs bounded BLE observation in the foreground (with timeout protection, stopping immediately in the background) and can require precise Location permission on Android.
- **Redacted diagnostics**: Exported reports use a strict allowlist that strips Bluetooth MAC addresses, serial numbers, IRKs, custom earbud names, and notification text. Never attach raw unredacted system logs to public issues.

| Purpose | Requested Android Permissions |
|---|---|
| Manual official update check, APK download, and system installer handoff | `INTERNET`, `REQUEST_INSTALL_PACKAGES` |
| Classic Bluetooth connection, bonded device lookup, and bounded foreground BLE observation | `BLUETOOTH`, `BLUETOOTH_ADMIN`, `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` |
| Persistent connection foreground service, boot restoration, and low-battery alerts | `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED` |
| Safe Find My audio routing protection and optional custom open-case popup | `MODIFY_AUDIO_SETTINGS`, `SYSTEM_ALERT_WINDOW` |

---

## Acknowledgments & Disclaimer

- Portions of the protocol implementation are derived from [LibrePods](https://github.com/kavishdevar/librepods) (GPLv3). See [NOTICE.md](../NOTICE.md) for full attribution and third-party licenses.
- MiGo is an independent open-source project and is not affiliated with Apple Inc. or Xiaomi Corporation. AirPods, iPhone, iPad, and HyperOS are trademarks of their respective owners.
