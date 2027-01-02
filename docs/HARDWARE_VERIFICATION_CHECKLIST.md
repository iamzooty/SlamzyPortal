# SLAMZY PORTAL — Physical Hardware Verification Checklist

Use this step-by-step checklist to validate **SLAMZY PORTAL** end-to-end on your physical **Host phone** (unrooted Android 10+ with USB-C OTG) and **Compute Node phone** (TECNO KJ5 / SPARK 20, Android 13 SDK 33, `arm64-v8a`, Magisk root).

---

## Step 1: Install CI-Built APKs & One-Time Node Setup
1. Download the latest CI-built APKs from GitHub Release `v0.1-latest` (zero local SDK/JDK/NDK needed):
   ```bash
   gh release download v0.1-latest --repo iamzooty/SlamzyPortal --pattern "*.apk" --clobber
   adb -s <NODE_SERIAL> install -r slamzy-node-debug.apk
   adb -s <HOST_SERIAL> install -r slamzy-host-debug.apk
   ```
2. **One-time Magisk root grant on TECNO KJ5 (Node)**:
   - Open **SLAMZY PORTAL Node** once and tap **Grant** on the Magisk superuser prompt.
   - Verify the passive diagnostics screen shows:
     - `Foreground Svc : RUNNING (connectedDevice)`
     - `Root uid=0     : VERIFIED`
     - `uid=0 Daemon   : RUNNING (SlamzyDaemonMain)`
     - `NSD Broadcast  : ACTIVE (_slamzyportal._tcp)`
     - `libslamzy_uinput.so` path detected and `/dev/uinput` accessible.
   - **Check Zero-Touch Headless Behavior**: Close `NodeMainActivity` (or reboot the TECNO KJ5). Confirm `NodeDaemonService` + `SlamzyDaemonMain` restart automatically on boot/USB attach with **no** `MediaProjection` dialog and **no** interactive buttons required on the Node.
   - **Record baseline screen size**:
     ```bash
     adb -s <NODE_SERIAL> shell wm size
     ```
     *(Keep this output; it must remain identical throughout and after all tests.)*

---

## Step 2: USB-C OTG Primary Transport Verification
Connect the Host phone to the TECNO KJ5 using a USB-C OTG data cable (ensure Host USB Preferences = **"This device"** if prompted).

1. **USB-C AOA 2.0 (`USB_AOA`)**:
   - On `slamzy-host`, keep **Auto USB-C Primary** (or select **USB-C AOA 2.0**), tap **Connect & Start Display**, and accept the Host USB permission prompt if shown.
   - **Verify**: Zero prompts appear on the Node; video + audio start streaming; HUD pill reports `USB_AOA`.
2. **USB-C Ethernet (`USB_ETHERNET` — ECM/RNDIS)**:
   - Enable USB Tethering on the link (so `rndis*` / `usb*` / `ncm*` / `eth*` is active), select **USB-C Ethernet** (or **Auto USB-C Primary** without AOA), and connect.
   - **Verify**: Host auto-discovers the Node on TCP `38400` with zero manual IP entry; HUD pill reports `USB_ETHERNET`.
3. **USB-C ADB-over-USB (`USB_ADB`)**:
   - Enable **USB Debugging** on the Node.
   - **Direct Phone-to-Phone OTG Test** (no PC connected): Select **USB-C ADB Tunnel** in `slamzy-host` and tap **Connect & Start Display**.
     - On first connection, accept the one-time **"Allow USB debugging?"** RSA trust prompt on the Node (or pre-seed `/data/misc/adb/adb_keys` for zero-prompt headless operation).
     - **Verify**: Connects directly over USB bulk endpoints (`DirectUsbAdbChannel`) and streams cleanly; HUD pill reports `USB_ADB`.
   - *(Optional Workstation Test)*: Run `adb -s <NODE_SERIAL> forward tcp:38402 tcp:38402` and verify fast-path `127.0.0.1:38402` connection.

---

## Step 3: Wi-Fi Fallback, Hotspot (`ap0`) & Competitive-Gaming Notice
Unplug the USB-C cable and test **Local Wi-Fi Fallback (`_slamzyportal._tcp`)**:

1. **Every-Time Competitive Gaming Warning**:
   - Tap **Local Wi-Fi Fallback** in `slamzy-host`.
   - **Verify**: The **"Wi-Fi Not Advised for Competitive Gaming"** modal dialog appears immediately with **"Use USB-C Instead"** and **"Proceed on Wi-Fi Anyway"** (no "Don't show again" option), and the persistent warning banner stays visible on `HostMainActivity`.
   - Tap **Local Wi-Fi Fallback** a second time or start the connection again—verify the notice is shown **every time** Wi-Fi is selected or used.
2. **LAN Subnet Discovery**:
   - Put both phones on the same Wi-Fi network, select **Local Wi-Fi Fallback**, and connect without typing an IP.
   - **Verify**: Auto-discovers via `_slamzyportal._tcp` / UDP `38404` and displays a persistent **`WIFI`** warning badge in the `HostStreamActivity` HUD pill.
3. **Host-as-Hotspot (`ap0` / `swlan0`) Discovery**:
   - Enable Mobile Hotspot on the Host phone, connect the TECNO KJ5 to that hotspot, leave the manual IP blank, and tap **Connect & Start Display**.
   - **Verify**: Host UDP `38404` per-interface broadcast probes (`ap*` / `swlan*`) + NSD discover the Node automatically and start streaming.
4. **USB-C Priority Preemption**:
   - Disconnect Wi-Fi, plug the USB-C OTG cable back in, and select **Auto USB-C Primary**.
   - **Verify**: Wired USB-C connects immediately and takes priority over Wi-Fi.

---

## Step 4: Dynamic Refresh-Rate, Virtual Capture Decoupling & Native Aspect Ratio
1. **Host Refresh Rate Probing**:
   - On `HostMainActivity`, inspect the **Host Display & Hardware Decoder** card.
   - **Verify**: It reports your Host phone's true maximum refresh rate (e.g., `120 Hz`, `144 Hz`, `165 Hz+`—never artificially capped at 60/120 Hz) alongside hardware decoder capabilities and the **Virtual / Mirror Capture Decoupling** explanation.
2. **Target FPS & Virtual Decoupling**:
   - Leave **Target FPS: Auto Max** enabled (or test custom FPS slider) and start streaming over USB-C.
   - **Verify**: In the top-right HUD pill (`FPS | Mbps | Transport | RTT ms | WxH | Loss%`), confirm negotiated FPS is not clamped to 30/60 FPS or the TECNO KJ5's physical `90 Hz` panel if both Host display and MediaTek encoder support higher rates at the chosen resolution.
3. **Native Aspect Ratio & Zero Screen Shrinkage**:
   - Test both **Portrait** and **Landscape** (launch a landscape game on Node or rotate Node).
   - **Verify**:
     - `HostStreamActivity` letterboxes cleanly to the Node's exact native aspect ratio with zero stretching and zero double-shrinking.
     - Run `adb -s <NODE_SERIAL> shell wm size` during and after the session and confirm **zero** resolution/density mutation (`Physical size` unchanged, no `Override size`).

---

## Step 5: Multi-Touch, Keyboard/Gamepad Input & Abrupt Cable-Yank Cleanup
1. **Touch Registration**:
   - Tap UI corners, swipe, and use **2–5+ simultaneous fingers** (e.g. dual-stick aim + fire in a game) in both portrait and landscape.
   - **Verify**: Touches align 1:1 with the rendered `AspectRatioSurfaceView` (even with black letterbox bars present) with zero offset or lag.
2. **Keyboard / Gamepad** *(if peripheral attached to Host)*:
   - Test typing keys and analog sticks/triggers/buttons; verify accurate injection on Node.
3. **Abrupt Unplug Recovery**:
   - While holding 2 fingers on the Host screen, unplug the USB-C cable.
   - **Verify**: No stuck touch pointers remain on the TECNO KJ5; Node physical screen & charging restore cleanly.

---

## Step 6: Host-Controlled Remote Node Settings (Pre-Session & Live)
1. **Pre-Session Settings (`HostMainActivity`)**:
   - Test changing **Resolution Scale** (`100% Native`, `1080p Cap`, `720p Cap`, `75%`, `50%`), **Codec** (`Auto`, `H.265`, `H.264`), **Capture Mode** (`Mirror` vs `Virtual Display`), **Audio**, **Blank Node Physical Screen**, and **Disable Node Battery Charging**.
   - **Verify**: Node screen blanks *only after* the stream stabilizes (when enabled) and wakes immediately when disconnected.
2. **Live In-Stream Settings (`NodeSettingsBottomSheet`)**:
   - Tap **Settings** on the `HostStreamActivity` HUD pill.
   - Test quick actions (**Keyframe**, **Blank Screen**, **Wake Screen**), toggle **Audio** / **Resolution** / **FPS** / **Bitrate**, and tap **Apply Live Settings**.
   - **Verify**: `STREAM_CONFIG_UPDATE` reconfigures the stream live without dropping the session, and **Exit** cleanly stops streaming and restores the Node.
