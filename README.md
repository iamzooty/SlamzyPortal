# SLAMZY PORTAL V0.1

**SLAMZY PORTAL** turns an ordinary, unrooted Android device (**Host**, `slamzy-host`) into a low-latency external display, audio output, and multi-touch/keyboard/gamepad controller for a rooted Android Compute device (**Node**, `slamzy-node`), with **USB-C as the unambiguous primary default transport** and local Wi-Fi (`_slamzyportal._tcp`) as an optional secondary fallback.

---

## Architecture Overview

```text
+-----------------------------------+            USB-C Primary (AOA 2.0 / ECM-RNDIS / ADB)
|         slamzy-node (Rooted)      | <===================================================> +-----------------------------------+
|  Compute Device (Android 10+)     |            or Wi-Fi Fallback (_slamzyportal._tcp)    |      slamzy-host (Unrooted)       |
|                                   |                                                       |  Display/Controller (Android 10+) |
|  - MediaProjection + MediaCodec   | -------- Video (H.264/H.265 NALs) ------------------> |  - MediaCodec -> SurfaceView      |
|  - AudioPlaybackCapture           | -------- Audio (48kHz Stereo PCM16) ----------------> |  - AudioTrack Low-Latency Output  |
|  - Root Controller + /dev/uinput  | <------- Multi-touch / Key / Gamepad Events --------- |  - HostInputCaptureView & Mapper  |
|  - Display & Power Restoration    | <======= Control / Auth / Heartbeat / Telemetry ====> |  - DisplayProfiler & Telemetry HUD|
+-----------------------------------+                                                       +-----------------------------------+
                 |                                                                                           |
                 +----------------------------- Shared Kotlin Module: :slamzy-core --------------------------+
                              (PortalProtocol, SessionAuth HMAC, TransportPriority,
                               DisplayNegotiator, PointerLifecycleTracker, SessionRestoreModel)
```

### Module Breakdown
- **`:slamzy-core`** (`com.slamzy.portal.core`): Pure Kotlin/JVM module containing the wire framing (`PortalProtocol`, `FrameFragmenter`, `FrameReassembler`), HMAC challenge-response authentication (`SessionAuth`), root operation allowlist (`RootCommandAllowlist`), transport priority (`USB_AOA > USB_ETHERNET > USB_ADB > WIFI_NSD`), mandatory Wi-Fi gaming notice tracker (`WiFiGamingNoticeTracker`), display negotiation (`DisplayNegotiator`), input coordinate normalization & stuck-input cleanup (`PointerLifecycleTracker`), heartbeat/reconnect state machine, and ordered device restoration (`SessionRestoreModel`).
- **`:slamzy-node`** (`com.slamzy.portal.node`): Compute-side Android application (Android 10+, rooted). Centralizes all privileged calls behind `RootManager` and `RootCommandAllowlist`, streams screen/audio via `MediaProjectionCaptureService`, injects input through `/dev/uinput` (`slamzy_uinput`), and guarantees idempotent restoration on exit or disconnect.
- **`:slamzy-host`** (`com.slamzy.portal.host`): Host-side Android application (Android 10+, no root, Shizuku, or ADB required for primary AOA 2.0 / USB Ethernet plug-and-play operation). Profiles display capabilities, decodes video directly to a `SurfaceView`, plays synchronized PCM audio, captures multi-touch/keyboard/gamepad inputs, and prioritizes USB-C transports.

---

## Lightweight Stack (Zero NDK / Zero Compose)

To keep APK sizes minimal and avoid large SDK/NDK downloads:
- **UI**: Native Android XML Views (`findViewById`, `LinearLayout`, `FrameLayout`, `ScrollView`) with AppCompat only—**zero Jetpack Compose** and **zero DataBinding/ViewBinding**.
- **Native Code**: **Zero NDK build dependency in Gradle** (`no externalNativeBuild`, `no ndkVersion`). The optional `/dev/uinput` C bridge lives standalone in `tools/uinput_helper/slamzy_uinput.c`.
- **Dependencies**: Kotlin stdlib, `kotlinx-coroutines`, `androidx.core:core-ktx`, `androidx.appcompat:appcompat`, `junit`, and `kotlinx-coroutines-test`.
- **Zero Cloud / Zero Accounts**: Fully local peer-to-peer operation over USB-C or local LAN.

---

## Building & Downloading APKs via GitHub Actions (Recommended)

This repository intentionally omits `gradle-wrapper.jar` so there are **zero binary wrapper artifacts** or local Gradle/SDK downloads required in constrained environments.

1. Push or trigger the **Slamzy Portal CI** workflow (`.github/workflows/build.yml`) via GitHub Actions (`push`, `pull_request`, or `workflow_dispatch`).
2. The workflow configures:
   - Temurin JDK 17 (`actions/setup-java@v4`)
   - Android SDK 34 (`android-actions/setup-android@v3` with `platforms;android-34` and `build-tools;34.0.0`)
   - Gradle 8.7 (`gradle/actions/setup-gradle@v4`)
3. CI runs:
   ```bash
   gradle :slamzy-core:test :slamzy-host:testDebugUnitTest :slamzy-node:testDebugUnitTest :slamzy-host:assembleDebug :slamzy-node:assembleDebug --no-daemon --stacktrace
   ```
4. Once complete, open the workflow run summary in GitHub Actions and download the two artifacts:
   - **`slamzy-host-debug-apk`** -> `slamzy-host-debug.apk`
   - **`slamzy-node-debug-apk`** -> `slamzy-node-debug.apk`

### Building Locally (If JDK 17, Android SDK 34, and Gradle 8.7 Are Installed)
If you already have a full local Android Studio / Gradle 8.7 environment:
```bash
gradle :slamzy-core:test :slamzy-host:testDebugUnitTest :slamzy-node:testDebugUnitTest :slamzy-host:assembleDebug :slamzy-node:assembleDebug
```

---

## Installing the APKs via ADB

Install `slamzy-node-debug.apk` on your rooted Android Compute device and `slamzy-host-debug.apk` on your Android Host device:

```bash
# On the Compute device (Node)
adb -s <NODE_SERIAL> install -r slamzy-node-debug.apk

# On the Host device (Host)
adb -s <HOST_SERIAL> install -r slamzy-host-debug.apk
```

For `/dev/uinput` hardware input injection on the Compute device, also deploy the compiled standalone `slamzy_uinput` binary—see [`docs/ROOT_SETUP_AND_TROUBLESHOOTING.md`](docs/ROOT_SETUP_AND_TROUBLESHOOTING.md).

---

## Documentation Index
- [`docs/ROOT_SETUP_AND_TROUBLESHOOTING.md`](docs/ROOT_SETUP_AND_TROUBLESHOOTING.md) — Root verification (Magisk/KernelSU/APatch), `slamzy_uinput` deployment, SELinux & `/dev/uinput` permissions, Android 14+ `MediaProjection`, and display/blanking recovery.
- [`docs/USB_AND_WIFI_CONNECTION_GUIDE.md`](docs/USB_AND_WIFI_CONNECTION_GUIDE.md) — USB-C primary transport setup (AOA 2.0, CDC-ECM/RNDIS, ADB-over-USB) and optional Wi-Fi (`_slamzyportal._tcp`) fallback.
- [`docs/COMPATIBILITY_AND_VERIFICATION_REPORT.md`](docs/COMPATIBILITY_AND_VERIFICATION_REPORT.md) — Hardware sign-off matrix for physical-device testing and latency benchmarking.
