# SLAMZY PORTAL — Compatibility & Verification Report

This report tracks automated verification baselines and physical-device validation for **SLAMZY PORTAL** (reference Node target: **TECNO KJ5 / SPARK 20**, Android 13 SDK 33, `arm64-v8a`, MediaTek Helio G85, Magisk root; Host target: unrooted Android 10+ with USB-C OTG).

---

## 1. Automated Verification Coverage (CI `.github/workflows/build.yml`)

| Suite / Step | What It Verifies |
|---|---|
| NDK `26.3.11579264` cross-compile | Compiles `tools/uinput_helper/slamzy_uinput.c` with `aarch64-linux-android29-clang -O2 -Wall -Wextra -Werror -fPIE -pie` -> `libslamzy_uinput.so` (`AArch64` ELF verified via `file` & `readelf -h`) |
| `:slamzy-core:test` | 30-byte `PortalProtocol` framing/fragmentation/reassembly, `ControlPayloads` (`NODE_CAPABILITIES`, `STREAM_CONFIG_UPDATE`, `NODE_ACTION`), `SessionAuth` HMAC replay protection, `RootCommandAllowlist` (forbidding `wm size`/`wm density` and shell metacharacters), `DisplayNegotiator` (144 Hz / 165 Hz+ probing, no 30/60/120 cap, Node panel Hz decoupling, native aspect preservation), `TransportPriority` (`USB_AOA > USB_ETHERNET > USB_ADB > WIFI_NSD`), `WiFiGamingNoticeTracker` (non-suppressible), `PointerLifecycleTracker`, `SessionRestoreModel` |
| `:slamzy-host:testDebugUnitTest` | `DisplayProfiler` refresh-rate & `VideoCapabilities` probing, `AspectRatioSurfaceView` / `DisplayScalerMath` aspect-fit viewport alignment, `HostTransportOrchestrator` handshake & live `DISPLAY_CONFIG_ACK` updates, `HostInputMapper` coordinate mapping, Wi-Fi notice policy |
| `:slamzy-node:testDebugUnitTest` | `HeadlessSessionGuard`, `NodeSessionCoordinator` multi-transport multiplexing (`channel.mode`), `InputInjector` helper lookup & dimension updates, `RootManager` & `DeviceController` safe `SurfaceControl` blanking & restoration |
| APK Packaging Verification | Confirms `lib/arm64-v8a/libslamzy_uinput.so` is bundled inside `slamzy-node/build/outputs/apk/debug/slamzy-node-debug.apk` (`useLegacyPackaging = true`, `extractNativeLibs = true`) |

---

## 2. Test Environment Metadata (Physical Hardware Sign-Off)

| Field | Compute Device (`slamzy-node`) | Host Device (`slamzy-host`) |
|---|---|---|
| Device Model & SoC | `TECNO KJ5 / SPARK 20 (MediaTek Helio G85)` | `[FILL IN]` |
| Android Version / API | `Android 13 / SDK 33 (arm64-v8a)` | `[Android 10–15 / SDK 29–35]` |
| Root Mechanism | `Magisk (uid=0 verified)` | `None (Unrooted)` |
| USB-C Cable / OTG Adapter | `[USB Data Cable / OTG Adapter]` | `[OTG Host Capable]` |
| Build Commit / CI Run | `[CI Run URL / SHA]` | `[CI Run URL / SHA]` |

---

## 3. Physical-Device Verification Matrix

### A. Headless Zero-Touch Node & Native Input (`slamzy-node`)
| Check ID | Verification Item | Expected Outcome | Status | Notes |
|---|---|---|---|---|
| `NODE-01` | Boot / launch headless supervision | `BootAndUsbReceiver` -> `NodeDaemonService` (`connectedDevice`) -> `SlamzyDaemonMain` (`uid=0`); zero interactive buttons or `MediaProjection` prompts | `[ ] PASS / [ ] FAIL` | |
| `NODE-02` | Native `arm64-v8a` `/dev/uinput` helper | `libslamzy_uinput.so` executes cleanly from `nativeLibraryDir` against `/dev/uinput` (or `InputManagerGlobal` fallback) | `[ ] PASS / [ ] FAIL` | |
| `NODE-03` | Zero `wm size` shrinkage | `adb shell wm size` remains unmodified (`Physical size` untouched) before, during, and after streaming | `[ ] PASS / [ ] FAIL` | |
| `NODE-04` | Root allowlist & clean teardown | Rejects non-allowlisted root requests; restores `SurfaceControl` power mode & charging on disconnect/unplug | `[ ] PASS / [ ] FAIL` | |

### B. USB-C Primary Modes & Wi-Fi Fallback (`slamzy-host` <-> `slamzy-node`)
| Check ID | Verification Item | Expected Outcome | Status | Measured Latency |
|---|---|---|---|---|
| `TRN-01` | **USB-C AOA 2.0 (`USB_AOA`)** | Plug-and-play Host <-> Node over OTG; single `O_RDWR` `/dev/usb_accessory` open; streams & injects input | `[ ] PASS / [ ] FAIL` | `[ ] ms` |
| `TRN-02` | **USB-C Ethernet (`USB_ETHERNET`)** | Auto-detects `rndis*`/`usb*`/`ncm*`/`eth*` on TCP `38400` without manual IP entry | `[ ] PASS / [ ] FAIL` | `[ ] ms` |
| `TRN-03` | **USB-C ADB Tunnel (`USB_ADB`)** | Direct phone-to-phone ADB-over-USB (`DirectUsbAdbChannel`) and/or `adb forward tcp:38402` passes HMAC auth & streams | `[ ] PASS / [ ] FAIL` | `[ ] ms` |
| `TRN-04` | **Wi-Fi Fallback (`_slamzyportal._tcp` + UDP `38404`)** | Auto-discovers on LAN & `ap0` hotspot; shows competitive-gaming notice **every time** selected/started + persistent HUD `WIFI` badge | `[ ] PASS / [ ] FAIL` | `[ ] ms` |
| `TRN-05` | **USB Priority Preemption** | Wired USB-C takes priority over Wi-Fi; reconnect/disconnect tears down cleanly | `[ ] PASS / [ ] FAIL` | |

### C. Dynamic Refresh-Rate, Hardware Video & Audio Streaming
| Check ID | Verification Item | Expected Outcome | Status | Measured FPS / Bitrate |
|---|---|---|---|---|
| `VID-01` | **Host Refresh Probing & Node Decoupling** | `HostMainActivity` displays probed Host max refresh (e.g. `120 / 144 / 165 Hz`) and negotiates up to Node encoder limit (`c2.mtk.*`), decoupled from Node `90 Hz` panel | `[ ] PASS / [ ] FAIL` | `[ ] FPS / [ ] Mbps` |
| `VID-02` | **Native Aspect Ratio (`Mirror` & `Virtual Display`)** | Portrait/landscape rotation updates `DISPLAY_CONFIG_ACK` & `ViewportRect` dynamically with zero stretching or double-shrinking | `[ ] PASS / [ ] FAIL` | `[ ] FPS / [ ] Mbps` |
| `VID-03` | **Live `NodeSettingsBottomSheet` Reconfig** | Changing resolution scale, FPS, bitrate, or requesting `Keyframe` mid-session applies cleanly without dropping session | `[ ] PASS / [ ] FAIL` | |
| `AUD-01` | **`REMOTE_SUBMIX` -> `AudioTrack`** | Internal game audio plays synchronized on Host; live audio toggle works cleanly | `[ ] PASS / [ ] FAIL` | |

### D. Input Injection & State Restoration
| Check ID | Verification Item | Expected Outcome | Status | Notes |
|---|---|---|---|---|
| `INP-01` | Multi-touch (2–10 fingers) | Accurate 1:1 `ViewportRect` touch mapping in portrait & landscape | `[ ] PASS / [ ] FAIL` | |
| `INP-02` | Hardware Keyboard & Gamepad | Key events, analog sticks, triggers, D-pad, and buttons inject accurately | `[ ] PASS / [ ] FAIL` | |
| `INP-03` | Abrupt Cable-Yank Cleanup | `PointerLifecycleTracker` + `libslamzy_uinput.so` release all held touches/keys/buttons; Node screen & charging restore | `[ ] PASS / [ ] FAIL` | |

---

## 4. Reference Hardware Notes (TECNO KJ5 / MediaTek Helio G85)
- **MediaTek Encoders**: `VideoEncoderPipeline` prioritizes `c2.mtk.hevc.encoder` / `c2.mtk.avc.encoder` (`OMX.MTK.*` fallback) with 16-pixel macroblock alignment, `KEY_REPEAT_PREVIOUS_FRAME_AFTER`, and CBR/VBR/low-latency fallback tiers.
- **Physical Panel vs Virtual Capture**: TECNO KJ5's physical display runs at up to `90 Hz`, whereas `SurfaceControl.createDisplay` / virtual display capture is not clamped to `90 Hz` and negotiates up to the MediaTek encoder's `VideoCapabilities` limit at the chosen resolution.
- **Audio Policy**: `REMOTE_SUBMIX` captures internal app audio when permitted by app/OEM policy and degrades gracefully (`audioAvailable = false`) otherwise.
