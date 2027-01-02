# SLAMZY PORTAL

**SLAMZY PORTAL** turns an ordinary, unrooted Android device (**Host**, `slamzy-host`) into a low-latency external display, audio output, and multi-touch/keyboard/gamepad controller for a headless rooted Android Compute device (**Node**, `slamzy-node`, reference target: TECNO KJ5 / SPARK 20, Android 13 SDK 33, `arm64-v8a`, Magisk root). **USB-C is strictly the primary transport**, with local Wi-Fi (`_slamzyportal._tcp`) as an optional secondary fallback.

---

## Architecture Overview

```text
+--------------------------------------------+       USB-C Primary (AOA 2.0 / ECM-RNDIS / ADB)       +--------------------------------------------+
|           slamzy-node (Rooted)             | <=====================================================> |           slamzy-host (Unrooted)           |
|   Headless Compute Node (Android 10+)      |       or Wi-Fi Fallback (_slamzyportal._tcp + :38404)   |     Display & Controller (Android 10+)     |
|                                            |                                                         |                                            |
|  BootAndUsbReceiver -> NodeDaemonService   |                                                         |  HostMainActivity (Material 3 Controls)    |
|    -> SlamzyDaemonMain (uid=0 app_process) |                                                         |  HostStreamActivity (Aspect-Fit Fullscreen)|
|  - HeadlessDisplayCapturer                 | -------- Video (H.264/H.265 MediaTek HW NALs) ------> |  - DisplayProfiler + VideoDecoderSurface   |
|    (SurfaceControl.createDisplay / Virtual)| -------- Audio (48 kHz Stereo PCM16) -----------------> |  - AudioOutputPlayer (AudioTrack)          |
|  - InputInjector (libslamzy_uinput.so ->   | <------- Multi-Touch / Keyboard / Gamepad Events ------ |  - HostInputCaptureView & Mapper           |
|    /dev/uinput + InputManagerGlobal)       | <======= Control / Auth / Settings / Telemetry =======> |  - NodeSettingsBottomSheet & HUD Pill      |
+--------------------------------------------+                                                         +--------------------------------------------+
                      |                                                                                                      |
                      +----------------------------------- Shared Kotlin Module: :slamzy-core -------------------------------+
                                    (PortalProtocol, SessionAuth HMAC, TransportPriority, WiFiGamingNotice,
                                     DisplayNegotiator, PointerLifecycleTracker, RootCommandAllowlist, SessionRestoreModel)
```

### Clean-Slate Module Breakdown
- **`:slamzy-core`** (`com.slamzy.portal.core`): Pure Kotlin/JVM module containing:
  - 30-byte binary framing & fragmentation (`PortalProtocol`, `FrameFragmenter`, `FrameReassembler`, `ControlPayloads`).
  - HMAC-SHA256 challenge-response authentication (`SessionAuth`) and strict command allowlisting (`RootCommandAllowlist` — `wm size` / `wm density` mutations forbidden).
  - Strict transport priority (`USB_AOA > USB_ETHERNET > USB_ADB > WIFI_NSD`) and non-suppressible Wi-Fi competitive-gaming warning policy (`WiFiGamingNotice`, `WiFiGamingNoticeTracker`).
  - Dynamic display/FPS negotiation (`DisplayNegotiator`, `DisplayScalerMath`) and stuck-input / device-restoration tracking (`PointerLifecycleTracker`, `SessionRestoreModel`).
- **`:slamzy-node`** (`com.slamzy.portal.node`): Headless zero-touch Compute Node application (Android 10+, `arm64-v8a`, Magisk/KernelSU/APatch root).
  - Auto-starts on `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, and `USB_ACCESSORY_ATTACHED` via `BootAndUsbReceiver` (`directBootAware=true`) -> `NodeDaemonService` (`foregroundServiceType="connectedDevice"`) -> `SlamzyDaemonMain` (`uid=0` `app_process64`).
  - Captures via `HeadlessDisplayCapturer` (`SurfaceControl.createDisplay("slamzy-mirror", true)` or `DisplayManagerGlobal` virtual display) with **zero `MediaProjection` consent dialogs** and **zero `wm size` shrinkage**.
  - Encodes via `VideoEncoderPipeline` preferring MediaTek Codec2 (`c2.mtk.*` > `OMX.MTK.*` > other HW encoders) and injects multi-touch/key/gamepad events via bundled `lib/arm64-v8a/libslamzy_uinput.so` (`/dev/uinput`) with `InputManagerGlobal` fallback.
  - `NodeMainActivity` is strictly passive diagnostics (zero interactive Start/Stop/Accept/MediaProjection buttons).
- **`:slamzy-host`** (`com.slamzy.portal.host`): Material 3 Host display & controller application (Android 10+, **unrooted** — no root or Shizuku required).
  - Probes the Host panel's true maximum refresh rate (`Display.getSupportedModes()`, supporting 144 Hz, 165 Hz+) and hardware decoder frame-rate capabilities via `DisplayProfiler`.
  - Preserves native Node aspect ratio cleanly across `AspectRatioSurfaceView` and `HostInputCaptureView` using identical `ViewportRect` bounds.
  - Manages all Node stream settings remotely (pre-session in `HostMainActivity` and live mid-session via `NodeSettingsBottomSheet` / `STREAM_CONFIG_UPDATE` & `NODE_ACTION`).

---

## Headless Zero-Touch Node Operation

After installing `slamzy-node-debug.apk` and granting Magisk root once:
1. **Zero interactive prompts on Node**: No tapping Accept, no `MediaProjection` system cast dialog, and no Start/Stop stream buttons on the Compute phone.
2. **Direct-boot & USB-attach supervision**: `NodeDaemonService` registers `_slamzyportal._tcp` via `NsdManager`, auto-grants `POST_NOTIFICATIONS` / `RECORD_AUDIO` via `RootManager`, cleans up any stale `SlamzyDaemonMain` instance, and launches `SlamzyDaemonMain` (`uid=0`) with in-process `HiddenApiBypass` (zero global Android settings mutations).
3. **Host-driven control**: Resolution scale, target FPS, codec, bitrate, audio toggle, Node screen blanking (`SurfaceControl.setDisplayPowerMode`), thermal charging bypass, and capture mode (`Mirror` vs `Virtual Display`) are configured entirely from `slamzy-host`.

---

## Dynamic Refresh-Rate & Virtual Capture Decoupling

SLAMZY PORTAL **never hardcodes a 30 / 60 / 120 FPS ceiling** and **never shrinks either screen** with `wm size`:
- **How Virtual / Mirror Capture Decouples from the Node Panel**: `HeadlessDisplayCapturer` attaches `SurfaceControl.createDisplay` (or a `DisplayManagerGlobal` virtual display) directly to the `VideoEncoderPipeline`'s `MediaCodec` `InputSurface` `BufferQueue`. Capture cadence is driven by SurfaceFlinger composition and the hardware video encoder—**not** capped to the Node phone's physical LCD refresh rate (e.g., `90 Hz` on TECNO KJ5).
- **Dynamic Negotiation**: `DisplayProfiler` probes the Host display's maximum supported refresh rate (e.g., `120 Hz`, `144 Hz`, `165 Hz+`) and Host decoder `VideoCapabilities.getSupportedFrameRatesFor(w, h)`. `DisplayNegotiator` intersects those limits with the Node hardware encoder's `VideoCapabilities.getSupportedFrameRatesFor(w, h)` at the negotiated 16-pixel-aligned native-aspect resolution.
- **Native Aspect Preservation**: Orientation-aware codec bounds and uniform scaling preserve exact Node aspect ratio (`ViewportRect`) on both the Node encoder and Host `AspectRatioSurfaceView` + `HostInputCaptureView`.

---

## USB-C Primary & Wi-Fi Secondary Fallback

1. **`USB_AOA`** (Priority 1): Plug-and-play USB-C OTG Bulk / Android Open Accessory 2.0 (`/dev/usb_accessory` opened once with `O_RDWR`, FunctionFS fallback, 16,000-byte bulk chunks).
2. **`USB_ETHERNET`** (Priority 2): Auto-detected USB Tethering (`CDC-ECM` / `RNDIS`, `rndis*`/`usb*`/`ncm*`/`eth*`) on TCP `38400`.
3. **`USB_ADB`** (Priority 3): Supports both direct phone-to-phone ADB-over-USB bulk tunneling (`DirectUsbAdbChannel`, requiring only a one-time ADB RSA key trust prompt or `/data/misc/adb/adb_keys` provisioning) and PC-bridged `adb forward tcp:38402 tcp:38402`.
4. **`WIFI_NSD`** (Priority 4 — Fallback Only): `_slamzyportal._tcp` mDNS + UDP `38404` broadcast discovery across both Host-as-hotspot (`ap0`/`swlan0`) and local Wi-Fi subnets, plus optional manual IP override. Whenever Wi-Fi is selected, fallback activates, or a Wi-Fi session runs, `slamzy-host` displays a **persistent/every-time notice** advising that Wi-Fi is not recommended for competitive multiplayer gaming.

---

## CI Build, Native `arm64-v8a` Cross-Compile & Zero Local SDK Setup

Zero local Android SDK, JDK, or NDK downloads are required on your workstation (only `adb` / `gh` CLI for installing and pulling releases).

`.github/workflows/build.yml` runs automatically on `push`, `pull_request`, and `workflow_dispatch`:
1. Sets up Temurin JDK 17, Android SDK 34 (`platforms;android-34`, `build-tools;34.0.0`), NDK `26.3.11579264`, and Gradle 8.7.
2. Cross-compiles `tools/uinput_helper/slamzy_uinput.c` with `aarch64-linux-android29-clang -O2 -Wall -Wextra -Werror -fPIE -pie` into `slamzy-node/src/main/jniLibs/arm64-v8a/libslamzy_uinput.so` and verifies `AArch64` ELF architecture.
3. Runs `:slamzy-core:test`, `:slamzy-host:testDebugUnitTest`, `:slamzy-node:testDebugUnitTest`, and assembles `:slamzy-host:assembleDebug` and `:slamzy-node:assembleDebug`.
4. Verifies `lib/arm64-v8a/libslamzy_uinput.so` is packaged inside `slamzy-node-debug.apk`.
5. Uploads workflow artifacts (`slamzy-host-debug-apk`, `slamzy-node-debug-apk`) and publishes both APKs to GitHub Release `v0.1-latest` on `main`.

### Downloading & Installing from GitHub Release (`v0.1-latest`)
```bash
# Download latest CI-built APKs using gh CLI
gh release download v0.1-latest --repo iamzooty/SlamzyPortal --pattern "*.apk" --clobber

# Install on Compute Node (rooted TECNO KJ5 / Android 10+) and Host (unrooted Android 10+)
adb -s <NODE_SERIAL> install -r slamzy-node-debug.apk
adb -s <HOST_SERIAL> install -r slamzy-host-debug.apk
```

---

## Documentation Index
- [`docs/ROOT_SETUP_AND_TROUBLESHOOTING.md`](docs/ROOT_SETUP_AND_TROUBLESHOOTING.md) — Headless `SlamzyDaemonMain` (`uid=0`) setup, Magisk/KernelSU/APatch root, bundled `libslamzy_uinput.so` + `/dev/uinput` troubleshooting, `SurfaceControl` blanking & state recovery.
- [`docs/USB_AND_WIFI_CONNECTION_GUIDE.md`](docs/USB_AND_WIFI_CONNECTION_GUIDE.md) — USB-C primary transports (AOA 2.0, ECM/RNDIS, direct phone-to-phone ADB-over-USB) and Wi-Fi fallback (`ap0` hotspot & subnet discovery + competitive-gaming warning).
- [`docs/HARDWARE_VERIFICATION_CHECKLIST.md`](docs/HARDWARE_VERIFICATION_CHECKLIST.md) — Step-by-step physical Host + TECNO KJ5 verification checklist.
- [`docs/COMPATIBILITY_AND_VERIFICATION_REPORT.md`](docs/COMPATIBILITY_AND_VERIFICATION_REPORT.md) — Compatibility matrix, test baselines, and physical-device sign-off log.
