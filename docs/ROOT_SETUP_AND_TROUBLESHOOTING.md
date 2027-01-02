# SLAMZY PORTAL — Root Setup & Troubleshooting Guide

This guide covers configuring the headless rooted **Compute Node (`slamzy-node`)** device (reference target: TECNO KJ5 / SPARK 20, Android 13 SDK 33, `arm64-v8a`, MediaTek Helio G85, Magisk root) and troubleshooting root, `/dev/uinput`, `SurfaceControl`, and audio/display edge cases.

---

## 1. Headless Zero-Touch Root Architecture

After installing `slamzy-node-debug.apk` and granting root once, `slamzy-node` operates **completely headlessly and zero-touch**:
- `BootAndUsbReceiver` (`directBootAware=true`) triggers on `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, and `USB_ACCESSORY_ATTACHED`.
- `NodeDaemonService` runs as a `connectedDevice` foreground service, registers `_slamzyportal._tcp` via `NsdManager`, auto-grants `POST_NOTIFICATIONS` and `RECORD_AUDIO` via `RootManager`, terminates any stale daemon instance (`KillDaemonProcess`), and spawns `SlamzyDaemonMain` as `uid=0` using `/system/bin/app_process64`.
- `SlamzyDaemonMain` initializes `Looper.prepareMainLooper()`, `ActivityThread.systemMain().systemContext`, and in-process `HiddenApiBypass` (without mutating global Android `hidden_api_policy` settings).
- `HeadlessDisplayCapturer` creates a `SurfaceControl.createDisplay("slamzy-mirror", true)` (or `DisplayManagerGlobal` virtual display) directly wired to `VideoEncoderPipeline` (`c2.mtk.*` / `OMX.MTK.*`) — **zero `MediaProjection` consent dialogs** and **zero `wm size` / `wm density` display mutations**.

### Granting Root (Magisk / KernelSU / APatch)
During onboarding and daemon startup, `RootManager` validates genuine `uid=0` execution via `RootCommandAllowlist` (`id -u` returning `0`), rather than only checking for a `su` binary.

- **Magisk (Recommended for TECNO KJ5)**:
  1. Launch `SLAMZY PORTAL Node` once after installation (or let `BootAndUsbReceiver` trigger on USB attach/boot) and tap **Grant** on the Magisk superuser prompt for `com.slamzy.portal.node`.
  2. Verify `com.slamzy.portal.node` is **not** added to Magisk DenyList / Zygisk enforce-denylist targets.
  3. Recommended: Disable battery optimization ("Unrestricted") for `SLAMZY PORTAL Node` in Android Settings so MediaTek/HiOS power management does not throttle `NodeDaemonService`.
- **KernelSU / APatch**:
  - Enable root authorization for `com.slamzy.portal.node` in KernelSU Manager or APatch Manager.

---

## 2. Bundled `arm64-v8a` `/dev/uinput` Helper (`libslamzy_uinput.so`)

You do **not** need to compile or push `slamzy_uinput` manually when using CI-built `slamzy-node-debug.apk`:
- GitHub Actions CI cross-compiles `tools/uinput_helper/slamzy_uinput.c` using Android NDK `26.3.11579264` (`aarch64-linux-android29-clang -O2 -Wall -Wextra -Werror -fPIE -pie`) into `slamzy-node/src/main/jniLibs/arm64-v8a/libslamzy_uinput.so`.
- `slamzy-node` sets `useLegacyPackaging = true` and `android:extractNativeLibs="true"`, extracting `libslamzy_uinput.so` automatically into `<nativeLibraryDir>/libslamzy_uinput.so` with executable permissions.
- `InputInjector` inside the `uid=0` `SlamzyDaemonMain` process executes `<nativeLibraryDir>/libslamzy_uinput.so` directly (with `/data/local/tmp/slamzy_uinput` checked as an override fallback) to create virtual Linux `/dev/uinput` Touch (`ABS_MT_SLOT` 0..9, `INPUT_PROP_DIRECT`), Keyboard, and Gamepad devices.
- If `/dev/uinput` is blocked by a custom kernel or SELinux policy, `InputInjector` automatically falls back to `InputManagerGlobal.injectInputEvent` inside the `uid=0` daemon.

### Verifying `libslamzy_uinput.so` and Daemon Status on Device
```bash
adb -s <NODE_SERIAL> shell su -c "id"
adb -s <NODE_SERIAL> shell su -c "ls -l /dev/uinput"
adb -s <NODE_SERIAL> shell "ls -l /data/app/*/com.slamzy.portal.node*/lib/arm64/libslamzy_uinput.so"
adb -s <NODE_SERIAL> shell "ps -ef | grep slamzy_node_daemon"
```

---

## 3. Troubleshooting `/dev/uinput` & SELinux

### Symptom: `uinputReady=false` or `InputManagerGlobal` fallback active in `NodeMainActivity`
1. Confirm the kernel exposes `/dev/uinput`:
   ```bash
   adb -s <NODE_SERIAL> shell su -c "ls -l /dev/uinput /dev/input/uinput"
   ```
2. Verify `SlamzyDaemonMain` is running as `uid=0` (`slamzy_node_daemon` in `ps -ef`).
3. Check kernel/SELinux audit logs for `avc: denied` on `uinput_device` or `uhid_device`:
   ```bash
   adb -s <NODE_SERIAL> shell su -c "dmesg | grep -i uinput"
   ```
   - Magisk `su` usually permits `uinput` ioctls (`UI_SET_EVBIT`, `UI_DEV_CREATE`). If a strict kernel policy blocks `uinput`, add a `supolicy` rule in your root manager or rely on the built-in `InputManagerGlobal` fallback.
4. Confirm clean virtual device teardown if testing manually:
   ```bash
   adb -s <NODE_SERIAL> shell su -c "pkill -f libslamzy_uinput"
   ```

---

## 4. Screen Blanking, Charging Bypass & Recovery

- **Zero Screen Shrinkage**: `slamzy-node` never executes `wm size` or `wm density`. Your Node phone's physical display geometry remains untouched at all times.
- **Physical Screen Blanking**: When enabled from `slamzy-host` (`blankNodeScreen`), `DeviceController` uses `SurfaceControl.setDisplayPowerMode(POWER_MODE_OFF=0)` (with backlight sysfs fallback) **only after** `VideoEncoderPipeline` confirms `streamStable == true`, and restores `POWER_MODE_NORMAL=2` via `SessionRestoreModel` on disconnect, cable yank, or daemon shutdown.
- **Thermal Charging Bypass**: When `disableNodeCharging` is enabled from `slamzy-host`, `DeviceController` writes to allowlisted PMIC sysfs nodes (`/sys/class/power_supply/(battery|mtk-master-charger|charger)/...`) or falls back to `dumpsys battery unplug` / `dumpsys battery reset` on MediaTek devices without writable charging sysfs.

### Manual Recovery After Unexpected Power Loss / Hard Crash
If an abrupt battery loss or kernel panic leaves the Node display blanked or charging unplugged:
```bash
# Wake physical display power mode & restore brightness
adb -s <NODE_SERIAL> shell su -c "service call SurfaceFlinger 1000 i32 2"
adb -s <NODE_SERIAL> shell input keyevent KEYCODE_WAKEUP

# Reset battery charging state if dumpsys battery unplug was active
adb -s <NODE_SERIAL> shell su -c "dumpsys battery reset"
```

---

## 5. Audio Capture (`REMOTE_SUBMIX`) Notes
- `AudioCapturePipeline` uses `AudioRecord(MediaRecorder.AudioSource.REMOTE_SUBMIX)` inside the `uid=0` daemon (`48 kHz` stereo PCM16).
- While active, internal game audio routes cleanly to `slamzy-host` and mutes the Node phone's local speaker.
- If an app or OEM policy restricts `REMOTE_SUBMIX`, audio degrades gracefully (`audioAvailable = false`) while video and input continue unaffected; you can also toggle audio live from `NodeSettingsBottomSheet` on the Host.
