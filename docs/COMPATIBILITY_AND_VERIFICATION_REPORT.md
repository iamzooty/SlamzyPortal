# SLAMZY PORTAL V0.1 — Compatibility & Hardware Verification Report

This document tracks the physical-device validation matrix required for **SLAMZY PORTAL V0.1** sign-off. Automated unit, protocol, security, and APK assembly checks run in GitHub Actions (`.github/workflows/build.yml`); the checks below require physical Android 10+ Host and rooted Compute hardware.

---

## 1. Test Environment Metadata

| Field | Compute Device (`slamzy-node`) | Host Device (`slamzy-host`) |
|---|---|---|
| Device Model & SoC | `[FILL IN]` | `[FILL IN]` |
| Android Version / API | `[Android 10–15 / API 29–35]` | `[Android 10–15 / API 29–35]` |
| Root Mechanism | `[Magisk / KernelSU / APatch]` | `None (Unrooted)` |
| USB-C Cable / Adapter | `[USB 3.x / USB 2.0 Data Cable]` | `[OTG Host Capable]` |
| Build Commit / CI Run | `[CI Run URL / SHA]` | `[CI Run URL / SHA]` |

---

## 2. Physical-Device Verification Matrix

### A. Onboarding, Root & Privilege Safety (`slamzy-node`)
| Check ID | Verification Item | Expected Outcome | Status | Notes |
|---|---|---|---|---|
| `NODE-01` | Real `uid=0` root verification | Onboarding executes `id` under `su` and confirms `uid=0` (not `su` existence alone) | `[ ] PASS / [ ] FAIL` | |
| `NODE-02` | `/dev/uinput` & `slamzy_uinput` probe | `/dev/uinput` accessible; `slamzy_uinput` creates Touch/Keyboard/Gamepad devices | `[ ] PASS / [ ] FAIL` | |
| `NODE-03` | Fresh `MediaProjection` per session | Consent dialog requested on every start; no token reuse; `onStop()` cleans session | `[ ] PASS / [ ] FAIL` | |
| `NODE-04` | Root allowlist enforcement | Rejects unauthenticated or non-allowlisted root requests; zero remote shell access | `[ ] PASS / [ ] FAIL` | |

### B. USB-C Primary Modes & Wi-Fi Fallback (`slamzy-host` <-> `slamzy-node`)
| Check ID | Verification Item | Expected Outcome | Status | Measured Latency |
|---|---|---|---|---|
| `TRN-01` | **USB-C AOA 2.0 (`USB_AOA`)** | Plug-and-play Host <-> Node connection without Host root/ADB; streams & injects input | `[ ] PASS / [ ] FAIL` | `[ ] ms` |
| `TRN-02` | **USB-C Ethernet (`USB_ETHERNET`)** | Auto-detects `rndis*`/`usb*`/`eth*` peer without manual IP entry; HMAC auth passes | `[ ] PASS / [ ] FAIL` | `[ ] ms` |
| `TRN-03` | **USB-C ADB Tunnel (`USB_ADB`)** | Connects via `adb forward tcp:38402 tcp:38402`; full `SessionAuth` HMAC passes | `[ ] PASS / [ ] FAIL` | `[ ] ms` |
| `TRN-04` | **Wi-Fi Fallback (`_slamzyportal._tcp`)** | Auto-discovers via NSD; displays competitive gaming warning **every time** selected/used | `[ ] PASS / [ ] FAIL` | `[ ] ms` |
| `TRN-05` | **USB Priority Preemption** | Connecting USB-C takes priority over Wi-Fi; heartbeat reconnect recovers gracefully | `[ ] PASS / [ ] FAIL` | |

### C. Hardware Video & Audio Streaming
| Check ID | Verification Item | Expected Outcome | Status | Measured FPS / Bitrate |
|---|---|---|---|---|
| `VID-01` | **720p @ 60 FPS (H.264)** | Smooth `MediaCodec` encode -> `SurfaceView` decode; zero green frames or stalls | `[ ] PASS / [ ] FAIL` | `[ ] FPS / [ ] Mbps` |
| `VID-02` | **1080p @ 60 FPS (H.264 / H.265)** | Crisp 1080p output matching negotiated `DISPLAY_PROFILE`; aspect ratio preserved | `[ ] PASS / [ ] FAIL` | `[ ] FPS / [ ] Mbps` |
| `VID-03` | **1080p @ 90 / 120 FPS** *(if supported)* | Sustains high-refresh profile on capable hardware; falls back cleanly if capped | `[ ] PASS / [ ] FAIL / [ ] N/A` | `[ ] FPS / [ ] Mbps` |
| `AUD-01` | **`AudioPlaybackCapture` -> `AudioTrack`** | Internal game audio plays synchronized on Host; mute/disable toggle works cleanly | `[ ] PASS / [ ] FAIL` | |

### D. Root Input Injection (`/dev/uinput`) & Gamepad Playtesting
| Check ID | Verification Item | Expected Outcome | Status | Notes |
|---|---|---|---|---|
| `INP-01` | Multi-touch (2–10 fingers) | Accurate display-relative coordinates in landscape/portrait; smooth pinch/aim | `[ ] PASS / [ ] FAIL` | |
| `INP-02` | Hardware Keyboard | Key press/release and modifiers inject cleanly without stuck keys | `[ ] PASS / [ ] FAIL` | |
| `INP-03` | Gamepad Analog Sticks & Triggers | Left/right sticks (`AXIS_X/Y/Z/RZ`), triggers (`LTRIGGER/RTRIGGER`), D-pad hat, face buttons | `[ ] PASS / [ ] FAIL` | |
| `INP-04` | Disconnect / Cable Yank Cleanup | Zero stuck touch pointers, keys, or gamepad buttons after abrupt USB unplug | `[ ] PASS / [ ] FAIL` | |

### E. Display Scaling, Power Controls & Full State Restoration
| Check ID | Verification Item | Expected Outcome | Status | Notes |
|---|---|---|---|---|
| `DEV-01` | Optional `wm size` / `wm density` scaling | Applies Host-matched scaling and restores exact original size/DPI on exit/crash | `[ ] PASS / [ ] FAIL` | |
| `DEV-02` | Screen dimming / blanking stability | Activates **only** after stream is stable; restores original brightness on stop/unplug | `[ ] PASS / [ ] FAIL` | |
| `DEV-03` | Experimental charging control *(if supported)* | Capability-detected; restores original charging state on disconnect | `[ ] PASS / [ ] FAIL / [ ] N/A` | |
| `DEV-04` | Floating Telemetry HUD | Displays FPS, Mbps, transport, RTT ms, resolution, and functional Disconnect button | `[ ] PASS / [ ] FAIL` | |

---

## 3. Known Hardware Caveats to Record During Testing
- Some vendor kernels restrict `AudioPlaybackCapture` for DRM-protected or `ALLOW_CAPTURE_BY_NONE` apps (expected Android OS security behavior).
- Certain devices disable ConfigFS AOA endpoints when SELinux is enforcing unless configured via system USB gadget HAL; `USB_ETHERNET` and `USB_ADB` provide immediate USB-C alternatives for testing.
- Experimental charging control sysfs nodes vary by PMIC (`input_suspend`, `charging_enabled`, `battery_charging_enabled`); capability detection automatically disables the toggle when unsupported.
