<picture>
  <source media="(prefers-reduced-motion: reduce)" srcset="../assets/migo-en-still.webp">
  <img src="../assets/migo-en.webp" width="100%" alt="Open MiGo, drag the Adaptive Audio slider, then switch between Transparency, Noise Cancellation and Adaptive Audio on the AirPods card in Device Hub. Also shown: Bluetooth settings, the Battery widget and Super Island.">
</picture>

<div align="center">

**[Download APK](https://github.com/XZX317568/MiGo/releases/latest)** · [Compatibility](../COMPATIBILITY.md) · [Changelog](../CHANGELOG.md) · [中文](README.md)

</div>

# MiGo · AirPods controls built into Android and HyperOS

MiGo is a free, open-source companion for AirPods. The standalone app works **without root** to read earbud and case batteries and manage supported controls. With **root and LSPosed**, MiGo also puts those controls inside **native HyperOS system surfaces**.

Instead of stopping at a standalone settings screen, MiGo focuses on five experiences: the **Adaptive Audio slider**, **native Bluetooth settings**, the **Device Hub card**, **Super Island battery**, and Xiaomi’s **official 2×2 Battery widget**.

## Five signature experiences

> **Adaptive Audio slider** (MiGo & HyperOS Bluetooth settings; OS or root + LSPosed)
>
> Select **Adaptive** and the mode bar expands into a slider. Drag left to let in more of your surroundings, or right to block out more noise.

The four integrations below require **root and LSPosed** on a Xiaomi, Redmi or POCO phone running a compatible version of HyperOS:

- **Bluetooth settings:** Go to **Settings → Bluetooth → AirPods** to change noise control, Adaptive Audio and per-ear gestures without opening MiGo.
- **Device Hub:** Check the battery level of each earbud and the case on the AirPods card, and tap **Transparency**, **Adaptive** or **Noise Cancellation** to switch on the spot.
- **Super Island:** In **MiGo → System Display**, turn off the lid-open pop-up and turn on **Battery in Super Island**. The next time you open the case, both earbud levels appear in the pill at the top of the screen.
- **Official 2×2 Battery widget:** See your phone, both earbuds and the case together in Xiaomi’s native home screen widget—no custom widget to install.

## Which features need root?

One APK includes the app and system integrations for Android 10 and later. Some phones can play audio through AirPods but don’t let apps change their settings.

| Feature | App (no root) | Root + LSPosed |
| :--- | :---: | :---: |
| Earbud and case batteries | ✓ | ✓ |
| Listening modes and Adaptive Audio | Depends on OS | ✓ |
| Sound, gestures and ear detection | Depends on OS | ✓ |
| Find an earbud by sound | Depends on OS | ✓ |
| Bluetooth enhancements and dual connections | — | Device dependent |
| Bluetooth settings and Device Hub | — | HyperOS only |
| Super Island and Battery widget | — | HyperOS only |

**Tested on:** Redmi Turbo 4 Pro · HyperOS 4 · AirPods Pro 2 (USB-C, A3049).

Features vary by AirPods model and firmware. [See which models we’ve tested](../COMPATIBILITY.md) · [Report your device](../CONTRIBUTING.md). Recognizing a model doesn’t mean we’ve verified every feature. Bluetooth enhancements still need testing on more phones.

## Also in the app

- **Gestures:** Set a press-and-hold action for each earbud, adjust press speed or enable volume swipes.
- **Sound and wear:** Adjust the three-band EQ, choose a microphone and configure single-ear noise cancellation, Automatic Ear Detection and Conversation Awareness.
- **Find an earbud:** Take both earbuds out of your ears before playing a tone on the left or right. MiGo blocks the tone if it detects that you’re wearing an earbud. This helps you find a nearby earbud, not track it on a map.
- **Dual connections** (root and LSPosed): Connect your AirPods to an Android phone and an iPhone or iPad at the same time. Check which device is using them and switch back to Android manually. MiGo reads the latest settings from your AirPods on reconnect. Automatic switching depends on your devices and OS and hasn’t been fully tested.

## Install and connect

1. Download and install the `.apk` under **Assets** on the [Releases page](https://github.com/XZX317568/MiGo/releases/latest).
2. Pair and connect your AirPods in Android’s Bluetooth settings. Open MiGo, choose your setup and allow Bluetooth access.
3. Check both earbud levels. If the case battery is missing, open the case near your phone. If listening modes are available, switch modes and confirm the change on your AirPods.

<details>
<summary><strong>Enable Bluetooth or HyperOS integration (root + LSPosed)</strong></summary>

Enable MiGo in LSPosed Manager and select the recommended scopes available on your phone. On non-Xiaomi phones, select only the Bluetooth scopes.

| Scope | Purpose |
| --- | --- |
| `com.android.bluetooth`, `com.xiaomi.bluetooth` where present | Bluetooth enhancements, dual connections and audio controls on supported setups |
| `com.android.settings` | AirPods controls in Xiaomi Bluetooth settings |
| `com.milink.service` | AirPods card in Xiaomi Device Hub |
| `com.miui.securitycenter` | Official Battery widget |

Save your work and reboot the phone. In **MiGo → Help & Settings → Check & Repair**, check each integration separately. System integration changes the behavior of system processes. If something goes wrong, disable the module, reboot and try the app on its own.

</details>

## Troubleshooting

Open **MiGo → Help & Settings → Check & Repair** to check Bluetooth, permissions and system integration.

When [reporting a problem](../CONTRIBUTING.md), include your phone model, OS version, AirPods model number, steps to reproduce the issue and whether it happened in MiGo or in system settings. [Browse existing issues](https://github.com/XZX317568/MiGo/issues)

<details>
<summary><strong>Privacy, permissions and manual updates</strong></summary>

All features are free. MiGo contacts GitHub Releases only when you check for or download an update in About MiGo. MiGo checks the package, build type, signing certificate and version before asking Android to confirm installation. Review redacted reports before sharing. Never post serial numbers, Bluetooth addresses, custom device names, notifications or raw logs.

With precise Location permission, the app automatically runs bounded BLE observation in the foreground to supplement readings such as the case battery. Observation stops in the background. Keeping a connection alive is separate from scanning.

| Purpose | Android permissions |
| --- | --- |
| Paired devices, connection and foreground observation | `BLUETOOTH`, `BLUETOOTH_ADMIN`, `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` |
| Connection service, boot recovery and low battery notifications | `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `RECEIVE_BOOT_COMPLETED`, `POST_NOTIFICATIONS` |
| Audio routing for find tones and optional case popup | `MODIFY_AUDIO_SETTINGS`, `SYSTEM_ALERT_WINDOW` |
| Manual updates and installer requests | `INTERNET`, `REQUEST_INSTALL_PACKAGES` |

</details>

## Build and test

<details>
<summary><strong>Architecture, build environment and tests</strong></summary>

![The standalone app and optional HyperOS integration share the MiGo connection service](../assets/migo-architecture.svg)

Install JDK 21, PowerShell 7, Android SDK 35, Build Tools 35.0.0, NDK 27.0.12077973 and CMake 3.22.1. Set `JAVA_HOME` and `ANDROID_HOME`. Run from the repository root:

```powershell
cd hyperpods-bridge
if (!$IsWindows) { chmod +x gradlew }
. ./tools/_gradle.ps1
Invoke-HyperPodsGradle -Root $PWD.Path -Tasks @(':app:testDebugUnitTest', ':app:lintDebug', ':app:assembleDebug')
```

Debug APKs land in `hyperpods-bridge/app/build/outputs/apk/debug/`. The public build uses system resources and original artwork. It excludes Apple pairing images and the native WeChat call integration. See [Contributing](../CONTRIBUTING.md).

</details>

MiGo is licensed under [GPLv3](../LICENSE). Parts of the protocol implementation derive from [LibrePods](https://github.com/librepods-org/librepods). See the [third-party notices](../NOTICE.md). MiGo is an independent community project, not affiliated with or endorsed by Apple or Xiaomi. Trademarks belong to their respective owners.
