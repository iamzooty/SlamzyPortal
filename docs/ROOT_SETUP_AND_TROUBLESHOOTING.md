# SLAMZY PORTAL V0.1 — Root Setup & Troubleshooting Guide

This guide covers configuring the rooted **Compute (`slamzy-node`)** device (Android 10+) and recovering from common root, `/dev/uinput`, `MediaProjection`, and display-scaling edge cases.

---

## 1. Root Verification (Magisk / KernelSU / APatch)

`slamzy-node` does **not** rely on merely checking whether a `su` binary exists on `$PATH`. During onboarding (`NodeOnboardingChecker`), it probes:
1. **Real privileged execution**: runs `id` through `su` via `RootCommandAllowlist` (`VerifyRootIdentity`) and requires `uid=0(root)` in output.
2. **Independent capability checks**:
   - `/dev/uinput` node presence and access
   - `slamzy_uinput` helper binary availability
   - Display control (`wm size` / `wm density`)
   - Backlight & charging sysfs interface availability (optional / hardware-dependent)

### Recommended Root Managers
- **Magisk**: Grant superuser permission when prompted on first launch. Ensure `slamzy-node` (`com.slamzy.portal.node`) is **not** on the DenyList.
- **KernelSU**: Open the KernelSU Manager app -> Superuser tab -> enable root access for `SLAMZY PORTAL Node` (`com.slamzy.portal.node`).
- **APatch**: Grant root authorization to `com.slamzy.portal.node` in APatch Manager.

---

## 2. Deploying the Standalone `slamzy_uinput` Helper

Gradle builds `slamzy-node` with **zero NDK requirement**. Virtual touch, keyboard, and gamepad injection on `/dev/uinput` is handled by the standalone C helper `tools/uinput_helper/slamzy_uinput.c`, which reads little-endian binary frames over stdin (`0x01 CMD_CREATE_DEVICE`, `0x02 CMD_INPUT_EVENT`, `0x03 CMD_DESTROY_DEVICE`, `0xFF CMD_SHUTDOWN`).

### Compiling `slamzy_uinput`
On a build machine with the Android NDK toolchain (or `clang` / `gcc` for local testing):
```bash
# ARM64 Android Compute device (static binary, API 29+)
aarch64-linux-android29-clang -O2 -Wall -Wextra -static \
  tools/uinput_helper/slamzy_uinput.c -o slamzy_uinput
```

### Installing onto the Rooted Compute Device
```bash
adb push slamzy_uinput /data/local/tmp/slamzy_uinput
adb shell su -c "mkdir -p /data/local/slamzy && mv /data/local/tmp/slamzy_uinput /data/local/slamzy/slamzy_uinput && chmod 0755 /data/local/slamzy/slamzy_uinput"
```
You can also place the binary inside `slamzy-node`'s app-private directory if preferred (`/data/user/0/com.slamzy.portal.node/files/slamzy_uinput`); `InputInjector` checks standard helper locations and invokes it under `su`.

---

## 3. Troubleshooting `/dev/uinput` & SELinux

### Symptom: `open /dev/uinput failed: Permission denied` or `No such file or directory`
1. Verify the kernel exposes `/dev/uinput` (or `/dev/input/uinput`):
   ```bash
   adb shell su -c "ls -l /dev/uinput /dev/input/uinput"
   ```
2. Verify root identity is genuinely `uid=0`:
   ```bash
   adb shell su -c "id"
   ```
3. **SELinux denials**: Check `dmesg` or `logcat` for `avc: denied` targeting `uinput_device` or `uhid_device`.
   - On kernels with permissive or Magisk/KernelSU policy rules, `su` domains usually allow `uinput_device` ioctls (`UI_SET_EVBIT`, `UI_DEV_CREATE`).
   - If your ROM blocks `uinput` even from `su`, allow it via your root manager's `supolicy` / `ksud` policy or test temporarily with `setenforce 0` (testing only) to confirm SELinux is the blocker.
4. **Virtual device still attached after crash**: Running `CMD_SHUTDOWN` (`0xFF`) or closing stdin causes `slamzy_uinput` to execute `UI_DEV_DESTROY` and exit. Killing any leftover process immediately closes the fd and prompts the kernel to destroy the virtual input node:
   ```bash
   adb shell su -c "pkill -f slamzy_uinput"
   ```

---

## 4. Android 14+ `MediaProjection` Per-Session Consent

- Starting in Android 14 (API 34), `MediaProjection` consent tokens **cannot be reused** across sessions, and `startForeground(..., ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)` **must** be called before `MediaProjectionManager.getMediaProjection(resultCode, data)`.
- `slamzy-node` enforces fresh consent per session via `ProjectionSessionGuard` and registers `MediaProjection.Callback.onStop()` prior to `createVirtualDisplay()`.
- **If screen capture stops unexpectedly**:
  1. Confirm the notification permission (`POST_NOTIFICATIONS`) is granted so the foreground projection service is not blocked.
  2. Check that battery optimization ("Unrestricted") is enabled for `slamzy-node` so the OS does not kill the foreground capture service during long sessions.
  3. Re-grant the system `MediaProjection` dialog on the next session start.

---

## 5. Display Scaling, Screen Blanking & State Restoration Recovery

`slamzy-node` captures your baseline `wm size`, `wm density`, screen brightness, and power settings via `SessionRestoreModel` before modifying anything, and restores them idempotently on normal stop, `MediaProjection.Callback.onStop()`, heartbeat timeout, or disconnect. Screen dimming/blanking only activates **after** the stream is confirmed stable.

If a hard battery pull or kernel panic leaves your Compute device with scaled resolution, custom density, or a dimmed screen, recover manually over ADB:

```bash
# Restore original display resolution and DPI
adb shell wm size reset
adb shell wm density reset

# Restore screen brightness and wake display
adb shell settings put system screen_brightness_mode 1
adb shell settings put system screen_brightness 128
adb shell input keyevent KEYCODE_WAKEUP
```

If experimental charging control was toggled and not restored on an unexpected power loss, rebooting the device or writing `1` back to the detected battery charging sysfs control restores normal charging immediately.
