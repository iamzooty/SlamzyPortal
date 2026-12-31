# SLAMZY PORTAL V0.1 — USB-C & Wi-Fi Connection Guide

**USB-C is the unambiguous primary default transport** in SLAMZY PORTAL V0.1. Every transport shares the exact same `PortalProtocol` framing, `SessionAuth` HMAC-SHA256 challenge-response handshake, `DISPLAY_PROFILE` negotiation, heartbeat/reconnect state machine, and input/media multiplexing.

---

## 1. Transport Priority Order

`TransportPriority` always prefers wired USB-C transports in strict order and automatically preempts Wi-Fi if a USB-C link becomes available:

1. **`USB_AOA`** — USB Bulk / Android Open Accessory 2.0 *(Primary universal plug-and-play)*
2. **`USB_ETHERNET`** — USB Ethernet (`CDC-ECM` / `RNDIS`) *(Secondary auto-detected USB)*
3. **`USB_ADB`** — ADB-over-USB Tunnel *(Testable fallback USB mode)*
4. **`WIFI_NSD`** — Local Wi-Fi (`_slamzyportal._tcp` via `NsdManager`) *(Optional secondary fallback)*

---

## 2. USB-C Primary Modes

### Mode 1: USB Bulk / AOA 2.0 (`USB_AOA` — Primary Default)
- **Requirements**: Standard USB-C data cable (OTG/host capability on the Host phone). **No root, no Shizuku, and no ADB required on the Host device.**
- **How it works**:
  1. Connect the **Host** device to the **Compute (`slamzy-node`)** device over USB-C.
  2. `UsbAoaHostTransport` enumerates connected USB devices via `UsbManager`, executes the AOA 2.0 `controlTransfer` (51/52/53) handshake with SlamzyPortal accessory strings (`Manufacturer="SlamzyPortal"`, `Model="SlamzyPortalDisplay"`), and requests explicit user USB permission.
  3. On `slamzy-node`, `UsbAoaGadgetTransport` binds to the AOA/ConfigFS gadget endpoint and completes `SessionAuth` HMAC verification.
- **Troubleshooting**:
  - Ensure the USB-C cable supports data lines (charge-only cables will not enumerate).
  - If the Host phone treats the Compute phone as a sink/power bank instead of USB Host, switch the USB role in Android's USB Preferences notification to **"This device" (USB Host)**.

### Mode 2: USB Ethernet (`USB_ETHERNET` — `CDC-ECM` / `RNDIS`)
- **Requirements**: Kernel/ROM support for USB Tethering (`RNDIS` or `CDC-ECM`) on either device.
- **How it works**:
  1. Enable USB Tethering over the USB-C cable so a `rndis*`, `usb*`, or `eth*` network interface comes up.
  2. `UsbEthernetHostTransport` auto-discovers the USB interface via `NetworkInterface` and `ConnectivityManager` (`LinkProperties.routes` / `linkAddresses`) and connects to `slamzy-node` on TCP port `38400` without manual IP entry.
  3. Full `SessionAuth` HMAC challenge-response runs before streaming starts.

### Mode 3: ADB-over-USB (`USB_ADB` — Selectable Testable USB Mode)
- **Requirements**: USB Debugging enabled on `slamzy-node`, connected to a machine or OTG ADB host running `adb forward`.
- **How it works**:
  1. Forward the dedicated ADB tunnel port (`38402`):
     ```bash
     adb -s <NODE_SERIAL> forward tcp:38402 tcp:38402
     ```
     *(If testing Host -> Node via a workstation bridge or dual-port setup, forward Host port `38402` to Node port `38402`.)*
  2. Select **USB-C ADB Tunnel** in `slamzy-host` and start `UsbAdbServerTransport` on `slamzy-node` (`127.0.0.1:38402`).
  3. **Security**: Even over `USB_ADB`, `slamzy-node` enforces full `SessionAuth` HMAC-SHA256 challenge-response and `RootCommandAllowlist` validation. Arbitrary shell execution is never exposed.

---

## 3. Optional Local Wi-Fi Fallback (`WIFI_NSD` / `_slamzyportal._tcp`)

- **Discovery**: `slamzy-node` advertises `_slamzyportal._tcp` via Android `NsdManager` (`WifiNsdServerTransport`), and `slamzy-host` discovers it automatically (`WifiNsdHostTransport`) on TCP control port `38400` / media UDP port `38401`.
- **Important Competitive Multiplayer Gaming Notice**:
  > **Wi-Fi Not Advised for Competitive Gaming**
  >
  > Your Compute (`slamzy-node`) device needs its Wi-Fi radio to maintain low-latency online multiplayer game traffic. Sharing the wireless radio for high-bitrate 60/120 FPS screen video + audio + real-time input adds wireless contention, latency spikes, and frame jitter.
  >
  > Both `slamzy-host` and `slamzy-node` display this warning **every time Wi-Fi is selected or used**, recommending USB-C instead.
- If a USB-C cable is plugged in while a Wi-Fi session is active, `TransportPriority.shouldPreempt` treats USB-C as higher priority so you can switch back immediately.
