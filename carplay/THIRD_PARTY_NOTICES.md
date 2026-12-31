# Third-Party Notices — MG4Play (`:carplay`)

MG4Play is distributed under the GNU Affero General Public License v3.0 (AGPL-3.0).
It incorporates and links against the following open-source components:

## xcertplay / DiPlay-MG4 (AirPlay, iAP2 & Bonjour CarPlay protocol core)
- **Upstream projects**:
  - `shilapi/xcertplay`
  - `fatihdonmezdev/DiPlay-MG4`
- **License**: GNU General Public License v3.0 (GPL-3.0), combined with AGPL-3.0 under AGPL-3.0 Section 13.
- **Scope used in MG4Play**: Pure CarPlay protocol implementation (AirPlay RTSP/HomeKit pairing/MFi-SAP/media framing, iAP2 link/CSM/identification/wireless & wired control/vehicle status/location, Bonjour discovery/announcement, touch/audio buffering helpers, and microphone uplink helpers).
- **MG4Play modifications**: Repackaged under `com.mg4play.carplay.protocol.*`, integrated directly with MG4's native `/dev/socket/MFISocket` hardware MFi 3.0 coprocessor, MG4's MediaTek low-latency H.264 decoder, SAIC native CarPlay DSP audio buses (`50`/`52`/`53`), MG4 `EVHardware` telemetry, and `com.allgo.rui` / `MG4Dash` IPC bridges. All third-party vehicle/BYD, ADB, external I2C/CH341, VPN, and offline-key components were omitted.

## Bouncy Castle Crypto APIs (`org.bouncycastle:bcprov-jdk18on`)
- **License**: MIT-style Bouncy Castle License (https://www.bouncycastle.org/licence.html)
- **Purpose**: X25519, Ed25519, ChaCha20-Poly1305, HKDF-SHA512, and SRP-6a primitives for AirPlay pairing and stream encryption on Android 9+.

## JmDNS (`org.jmdns:jmdns`)
- **License**: Apache License 2.0
- **Purpose**: Per-interface mDNS/DNS-SD (`_airplay._tcp`, `_carplay-ctrl._tcp`) announcement and discovery over IPv4 and IPv6 link-local interfaces (`ap0`, `usb0`).

## Concentus (`io.github.jaredmdobson:concentus`)
- **License**: BSD 3-Clause License (Opus reference implementation port)
- **Purpose**: Pure-Java Opus voice encoder for Siri and telephony microphone uplink when Android 9 lacks a platform `MediaCodec` Opus encoder.
