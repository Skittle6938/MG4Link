# MG4Play 0.1.0-beta7

- **AirPlay iAP2 tunnel resilience:** adds automatic retry when iOS rejects optional iAP2 identification components (`EV` vehicle status, `Location`, or `RouteGuidance`) instead of closing the in-session iAP2 tunnel, while keeping mandatory transport validation strict.
- **Wireless SSID lookup:** resolves the active SoftAP SSID directly from `Mg4SoftApManager` if the cached snapshot is not yet populated when an AirPlay iAP2 tunnel opens.

# MG4Play 0.1.0-beta6

- **Wireless CarPlay:** formats `AirPlay-Receiver-Device-ID` as Apple's unsigned decimal (`%llu`) for `_carplay-ctrl._tcp` connect invitations, waits for the preferred IP family (`ap0` IPv4 on SWI68/69/131/165, IPv6 on SWI132/133) with live `0x5703`/`0x4301` credentials, resolves Bluetooth MAC / device ID dynamically after boot, binds all secondary AirPlay sockets to the active interface, fixes Bonjour re-probing and multi-interface collisions, prefers connected iPhones across multiple bonded devices, omits empty passphrases on open SoftAP, and enables Android 9 TCP keepalive.
- **Wired USB CarPlay:** fixes the USB NCM interface number (`1` instead of `0`), accepts any-order/interleaved iAP2 identification and MFi authentication, chunks `/dev/ipodout0` writes to 4 KB for `usb_f_iap.ko`, fixes `Iap2LinkEngine` window/ACK/resync bugs, retries invalid `mfid` certificate/signature responses, prevents Bluetooth/USB collisions, and allows reconnecting without replugging.
- **Protocol, audio, media & controls:** fixes `BplistCodec` integer/uint64 encoding and decoding, restores steering-wheel and MG4Dash media button dispatch (`ICarPlayService.dispatchKeyEvent`), fixes fast taps and multi-touch pointer tracking, supports concurrent `type=100` audio streams with SAIC DSP focus/ducking and `disableBluetooth` handling, eliminates the phantom idle cluster media overlay, and replays initial Now Playing metadata and Session 12 artwork.
- **MG4Link coexistence & log privacy:** honours `silent_yield` during CarPlay/Android Auto switches without tearing down the shared 5 GHz SoftAP, refreshes `PHASE_CONNECTING` leases, and removes/redacts unintended `MG4L.ChargeLog`/`Weather` lines, USB serials, and decimal BT MAC bytes from exported logs.

# MG4Play 0.1.0-beta5

- **Wireless CarPlay:** binds the AirPlay TCP listener directly to the SoftAP interface IPv4 (`ap0`) instead of a boot-time wildcard socket, advertises a single reachable IP family in `0x4301` (IPv4-only on SWI68/69/131/165, IPv6-only on SWI132/133), includes the real SoftAP BSSID and detected Wi-Fi security type in `0x5703`, increases the SoftAP bring-up wait to 15 s, and adds non-secret `0x4300`/ARP client diagnostics.
- **Wired USB CarPlay:** opens `/dev/ipodout0` immediately for iAP2 + MFi authentication before resolving `usb0` IPv6 on `0x4300`, forces a `setup → up` cycle on `allgo.usb.interface` even when already `up`, detects an iPhone already plugged in at startup, and waits for Bonjour announcement before probing `_carplay-ctrl._tcp`.
- **USB flash drive log export:** adds Android 9 removable-storage permissions (`WRITE_MEDIA_STORAGE` on car builds, `WRITE_EXTERNAL_STORAGE` maxSdk 28) and uses `StorageManager.storageVolumes` + `/mnt/media_rw/<uuid>` with direct write verification (`fd.sync()`).

# MG4Play 0.1.0-beta4

- **Wired USB CarPlay (all MG4 firmwares):** registers with `com.allgo.mirroring.control.service` on startup (without starting `iap2TransportService`) so `UsbCarPlayDevice` finishes role-switch and brings up `usb0` IPv6 routing cleanly, opens `/dev/ipodout0` directly for raw iAP2 + MFi handshake, and removes the conflicting `USB_DEVICE_ATTACHED` filter so stock `com.allgo.rui` handles plug/unplug and gray-port filtering.
- **Complete diagnostic log export:** fixes the `logcat` tag filter (now captures all `MG4Play*` tags and stock `UsbCarPlay` / `MirroringControl` / `RemoteUI` tags), keeps the last 2,000 matching lines without truncating noisy system buffers, routes AirPlay/BT/Wi-Fi/USB diagnostics into the persistent log, and strengthens redaction (`serialNumber`/`mSerialId`).
- **MG4Dash integration:** declares `mg4dash.shortcuts_pull` and `mg4dash.connect` meta-data so MG4Dash opens MG4Play even when no phone is connected (giving easy access to Connect, Settings and Export logs).

# MG4Play 0.1.0-beta3

- **Diagnostic logs & export (`Settings → About → Export logs`):** adds a bounded in-memory and rotating persistent log (`MG4PlayLogs/MG4Play_Log_*.txt`) capturing startup, MFi, Bluetooth/RFCOMM, SoftAP/Wi-Fi, AirPlay, iAP2, Bonjour, video/audio diagnostics, and uncaught crashes.
- **Easy sharing for testers:** tapping **Export** saves a single redacted `.txt` file (persistent log + filtered recent `logcat` + firmware/settings/state header) straight to a plugged-in USB key, falling back to `Downloads` or app storage when no USB key is present.
- **Privacy redaction:** automatically strips Wi-Fi passphrases/PSKs, personal device/phone names, MFi certificate serials, and MAC addresses before writing to Logcat, disk, or exported files.

# MG4Play 0.1.0-beta2

- **Secondary Apple Maps navigation (instrument cluster & MG4Dash tile):** adds CarPlay alt-screen (`stream 111`) support for both the MG4 instrument cluster (`SWI68/131/132/133`, including `CLUSTER_YIELD` compatibility with MG4Control and MG4Dash) and MG4Dash's home map tile (including single-screen `SWI69`), with selectable Map / Turn card / Map + guidance content.
- **Now Playing album artwork:** adds iAP2 File Transfer (`session 12`) cover art receiving so MG4Dash's media card and the instrument cluster media overlay display live CarPlay album art.
- **Single-radio 5 GHz Wi-Fi / SoftAP precautions:** pauses station `wlan0` and background scans before bringing up the car hotspot on a 5 GHz UNII-1 channel (`36–48`), matching MG4Link's MT6630 stability policy, and restores Wi-Fi client cleanly after disconnecting.
- **Touch gestures & Settings UI:** adds MG4Link-style dark automotive Settings (English & French, showing only supported options for your firmware) and touch gestures (return home from screen edges, MG4Dash shortcuts bar pull, fullscreen/nav-bar toggle, and quick menu).

# MG4Play 0.1.0-beta1

- **Native MG4 Apple CarPlay replacement (`com.allgo.carplay.service`, `versionCode = 2000`):** installs as an in-place platform-signed update over stock AllGo CarPlay so the MG4 launcher, `com.allgo.rui`, `RemoteUIMediaBrowserService`, steering-wheel controls, and `MG4Dash` recognize MG4Play natively (reversible via `pm uninstall-updates com.allgo.carplay.service`).
- **Wireless & wired CarPlay:** dual-stack AirPlay server on port `7001`, per-interface Bonjour advertisement, Bluetooth RFCOMM iAP2 wireless bootstrap with automatic MG4 SoftAP readiness (IPv4 on SWI68/69/131, IPv6 link-local on SWI132/133), and native wired `usb0` IPv6 support.
- **Hardware Apple MFi 3.0 authentication:** native `/dev/socket/MFISocket` client verified on MG4 hardware (ECDSA-P256 signature verification).
- **MG4-optimized video & audio:** full-screen immersive `1920×720` (`300 mm` Retina UI scale; up to `1920×1080` on 1080p screens) with MediaTek `OMX.MTK.VIDEO.DECODER.AVC` zero-reorder decoding (`enableDecNoReorder=1`), multi-touch HID forwarding, and direct SAIC DSP audio routing (`50` Media / `52` Nav / `53` Phone / Siri / Alert) without Bluetooth A2DP workarounds.
- **EV telemetry & Now Playing:** Apple Maps EV battery/range reporting via iAP2 (`0xA101`) and Now Playing metadata/state sync to `RemoteUIMediaBrowserService` (`0x5001`).
- **Symmetric MG4Link coexistence:** shared session lease with `MG4Link` (`com.allgo.app.androidauto`) so Android Auto and CarPlay coexist cleanly on the same MG4.
