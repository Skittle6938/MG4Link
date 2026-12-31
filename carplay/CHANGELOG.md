# MG4Play 0.1.0-beta1

- **Native MG4 Apple CarPlay replacement (`com.allgo.carplay.service`, `versionCode = 2000`):** installs as an in-place platform-signed update over stock AllGo CarPlay so the MG4 launcher, `com.allgo.rui`, `RemoteUIMediaBrowserService`, steering-wheel controls, and `MG4Dash` recognize MG4Play natively (reversible via `pm uninstall-updates com.allgo.carplay.service`).
- **Wireless & wired CarPlay:** dual-stack AirPlay server on port `7001`, per-interface Bonjour advertisement, Bluetooth RFCOMM iAP2 wireless bootstrap with automatic MG4 SoftAP readiness (IPv4 on SWI68/69/131, IPv6 link-local on SWI132/133), and native wired `usb0` IPv6 support.
- **Hardware Apple MFi 3.0 authentication:** native `/dev/socket/MFISocket` client verified on MG4 hardware (ECDSA-P256 signature verification).
- **MG4-optimized video & audio:** full-screen immersive `1920×720` (`300 mm` Retina UI scale; up to `1920×1080` on 1080p screens) with MediaTek `OMX.MTK.VIDEO.DECODER.AVC` zero-reorder decoding (`enableDecNoReorder=1`), multi-touch HID forwarding, and direct SAIC DSP audio routing (`50` Media / `52` Nav / `53` Phone / Siri / Alert) without Bluetooth A2DP workarounds.
- **EV telemetry & Now Playing:** Apple Maps EV battery/range reporting via iAP2 (`0xA101`) and Now Playing metadata/state sync to `RemoteUIMediaBrowserService` (`0x5001`).
- **Symmetric MG4Link coexistence:** shared session lease with `MG4Link` (`com.allgo.app.androidauto`) so Android Auto and CarPlay coexist cleanly on the same MG4.
