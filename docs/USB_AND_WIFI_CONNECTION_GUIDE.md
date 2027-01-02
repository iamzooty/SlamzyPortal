# SLAMZY PORTAL — USB-C & Wi-Fi Connection Guide

**USB-C is strictly the primary transport** in SLAMZY PORTAL. All transports carry the exact same 30-byte `PortalProtocol` framing, `SessionAuth` HMAC-SHA256 challenge-response handshake, `NODE_CAPABILITIES` / `DISPLAY_PROFILE` / `DISPLAY_CONFIG_ACK` negotiation, dynamic `STREAM_CONFIG_UPDATE`, heartbeat monitoring, and input/media multiplexing.

---

## 1. Transport Priority Order

`TransportPriority` enforces strict wired-first selection and preempts Wi-Fi whenever a USB-C link becomes available (`TransportPriority.shouldPreempt`):

1. **`USB_AOA`** — USB-C Bulk / Android Open Accessory 2.0 *(Priority 1 — Primary plug-and-play)*
2. **`USB_ETHERNET`** — USB-C Ethernet (`CDC-ECM` / `RNDIS`) *(Priority 2 — High-throughput USB network)*
3. **`USB_ADB`** — USB-C ADB-over-USB Tunnel *(Priority 3 — Direct phone-to-phone OTG or PC `adb forward`)*
4. **`WIFI_NSD`** — Local Wi-Fi / Hotspot (`_slamzyportal._tcp` + UDP `38404`) *(Priority 4 — Optional fallback only)*

---

## 2. USB-C Primary Modes (Phone-to-Phone OTG & Bridged)

> **Cable Requirement**: Use a quality USB-C data cable (or USB-C OTG adapter + data cable). Charge-only cables have no `D+/D-` or SuperSpeed data pairs and will not enumerate.
>
> **USB Role Tip**: If Android connects in reverse power/data direction, swipe down the Host phone's USB Preferences notification and set **"USB controlled by: This device"** so the Host phone acts as USB Host.

### Mode 1: USB-C AOA 2.0 (`USB_AOA` — Primary Default)
- **Requirements**: Standard USB-C OTG data connection between Host and Node. **No root, no Shizuku, and no ADB required on the Host device.**
- **How it works**:
  1. `UsbAoaHostTransport` enumerates the Node via `UsbManager`, executes AOA 2.0 `controlTransfer` (`51`/`52`/`53`) with accessory identity `Manufacturer="SlamzyPortal"`, `Model="SlamzyPortalDisplay"`, and binds to the bulk `255/255/0` interface using 16,000-byte chunks (safe under Linux `f_accessory` 16,384-byte `BULK_BUFFER_SIZE`).
  2. On the Node, `NodeAoaTransport` opens `/dev/usb_accessory` **once** with `O_RDWR` (sharing the single FD for read and write so `f_accessory` never hits `EBUSY`), or falls back to FunctionFS (`/dev/usb-ffs/slamzy/ep1` + `ep2`) or a pre-granted `UsbManager.openAccessory` handle without showing any interactive prompt on the Node.
  3. `NodeSessionCoordinator` re-emits `AUTH_CHALLENGE` every `1200 ms` on `USB_AOA` until `AUTH_RESPONSE` arrives to avoid USB permission-grant race deadlocks.
- **Note for MediaTek / OEM ConfigFS Gadgets**: Some OEM kernels restrict `/dev/usb_accessory` or ConfigFS switching when SELinux/USB HAL locks the gadget role. If AOA cannot bind on a given phone pair, `Auto USB-C Primary` automatically proceeds to `USB_ETHERNET` or `USB_ADB`.

### Mode 2: USB-C Ethernet (`USB_ETHERNET` — `CDC-ECM` / `RNDIS`)
- **Requirements**: USB Tethering (`RNDIS` or `CDC-ECM`) enabled over the USB-C link (either via Android USB Tethering settings or `RootCommandAllowlist.SetUsbFunction("rndis,adb")` on rooted Node).
- **How it works**:
  1. `NodeUnifiedTcpTransport` listens concurrently on `0.0.0.0:38400` and inspects `NetworkInterface.getByInetAddress(socket.localAddress)` for `rndis*`, `usb*`, `ncm*`, or `eth*`, classifying the accepted channel as `TransportMode.USB_ETHERNET`.
  2. `UsbEthernetHostTransport` detects USB/Ethernet `ConnectivityManager` `LinkProperties` + `NetworkInterface` routes and probes gateway/subnet peer IPs concurrently with fast 500 ms connect timeouts—zero manual IP typing needed.

### Mode 3: USB-C ADB-over-USB (`USB_ADB` — Direct Phone-to-Phone & PC-Bridged)
`UsbAdbHostTransport` supports **both**:
1. **Direct Phone-to-Phone ADB-over-USB (`DirectUsbAdbChannel`) — Zero PC Required**:
   - Enable **USB Debugging** on the Compute Node (`slamzy-node`).
   - Connect Host -> Node over USB-C OTG.
   - `UsbAdbHostTransport` speaks the native ADB bulk protocol (`A_CNXN`, `A_AUTH`, `A_OPEN("tcp:38402")`) directly over Android's `UsbManager` bulk endpoints, using an asynchronous flow-control queue decoupled from `usbReadLoop` so `A_OKAY` acknowledgments are never stalled by video bursts.
   - **One-Time ADB RSA Key Trust**: On the first direct Host-to-Node ADB connection, Android on the Node displays an **"Allow USB debugging?"** RSA key trust prompt for the Host app's generated RSA keypair (`Always allow from this computer` -> **Allow**).
   - **Optional Zero-Prompt Pre-Provisioning via `/data/misc/adb/adb_keys`** (for pure headless setups where you don't even want a one-time ADB RSA tap):
     After `HostMainActivity` generates its ADB RSA keypair (or using an authorized workstation key), you can pre-seed the Host's public ADB key into `/data/misc/adb/adb_keys` on the rooted Node with `0640` permissions (`system:shell` / `adb_keys` SELinux context) and restart `adbd` (`stop adbd && start adbd`).
2. **PC-Bridged `adb forward` (Workstation Testing)**:
   ```bash
   adb -s <NODE_SERIAL> forward tcp:38402 tcp:38402
   ```
   - `NodeAdbTcpTransport` listens on `127.0.0.1:38402`, and `UsbAdbHostTransport` checks `127.0.0.1:38402` fast-path before direct USB ADB bulk enumeration.
   - **Security**: Even over `USB_ADB`, `slamzy-node` enforces full `SessionAuth` HMAC-SHA256 verification and `RootCommandAllowlist`; arbitrary shell execution is never exposed over the portal protocol.

---

## 3. Optional Wi-Fi Secondary Fallback (`WIFI_NSD` / `_slamzyportal._tcp`)

- **Dual Discovery (`NsdManager` + UDP `38404` Broadcast)**:
  - `NodeDaemonService` advertises `_slamzyportal._tcp` (port `38400`) via `NsdManager`, while `SlamzyDaemonMain` runs `WifiDiscoveryResponder` on UDP port `38404`.
  - `WifiNsdHostTransport` acquires a `WifiManager.MulticastLock`, runs IPv4-filtered `NsdManager` resolution **in parallel** with `SLAMZY_DISCOVER` UDP probes sent to every `InterfaceAddress.broadcast` across `wlan*`, `ap*`, and `swlan*` interfaces.
  - This ensures reliable automatic discovery on **both**:
    - **Local Wi-Fi LAN subnets** (both phones on the same router/AP), and
    - **Host-as-Hotspot (`ap0` / `swlan0`)** topologies (where `255.255.255.255` would otherwise route out cellular `rmnet*` instead of the hotspot subnet).
  - An optional **Manual Node Wi-Fi IP** field is also available in `HostMainActivity` if AP isolation blocks broadcast/multicast.

- **Persistent / Every-Time Competitive Gaming Warning**:
  > **Wi-Fi Not Advised for Competitive Gaming**
  >
  > Local Wi-Fi (`_slamzyportal._tcp`) is a secondary fallback. Your Compute Node needs its Wi-Fi radio for online multiplayer game traffic, and wireless contention adds latency and jitter. Connect via USB-C for competitive gaming.

  By policy (`WifiGamingWarningPolicy.ALLOW_SUPPRESSION = false`), `slamzy-host` shows this warning **every time** Wi-Fi is selected, fallback activates, or a Wi-Fi stream starts—along with a persistent warning banner in `HostMainActivity` and a persistent `WIFI` badge in `HostStreamActivity`'s HUD pill. There is intentionally no "Don't show again" checkbox.
