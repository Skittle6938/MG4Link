# MG4Play

**Wireless and wired Apple CarPlay for the MG4's screen**, built inside the same repository as
[MG4Link](../README.md) as a **separate APK** (`com.allgo.carplay.service`).

> [!IMPORTANT]
> **Early beta — real iPhone testers welcome.**
> Core hardware functions (Apple MFi 3.0 authentication, full-screen `1920×720` MediaTek video,
> multi-touch, SAIC DSP audio buses `50`/`52`/`53`, cabin microphone, Opus/AAC-LC codecs, RUI
> and MG4Dash media card integration) have been validated on a real MG4 (`mt2712_saic_eh32`) using
> a protocol simulator. **Real iPhone wired and wireless road testing is still needed** before a
> stable release.

## Separate APK, safe alongside MG4Link

- MG4Play is distributed as **`MG4Play_<version>.apk`** under `carplay-v*` releases
  ([Releases](https://github.com/Skittle6938/MG4Link/releases)).
- MG4Link's `v*` releases and in-car OTA updater ignore `carplay-v*` tags automatically.
- You can install **MG4Link only**, **MG4Play only**, or **both** on the same MG4: both apps share
  a session lease so Android Auto and CarPlay never fight over the screen or hotspot.

## Install

1. Download `MG4Play_<version>.apk` from the latest `carplay-v*` pre-release on the
   [Releases](https://github.com/Skittle6938/MG4Link/releases) page and copy it to a USB stick.
2. Plug the stick into the car, open **Files**, select `MG4Play_<version>.apk` and confirm.
   It installs as an update over the car's stock AllGo CarPlay app (`versionCode = 2000`), so the
   MG4 launcher, `com.allgo.rui`, steering-wheel buttons, and
   [MG4Dash](https://github.com/Skittle6938/MG4Dash) recognise it natively.
3. Pair your iPhone with the car over Bluetooth (or plug it in with a USB cable), then open
   **CarPlay**.

### Roll back to stock CarPlay

If anything goes wrong, you can restore the car's original AllGo CarPlay at any time over ADB:

```bash
adb shell pm uninstall-updates com.allgo.carplay.service
```

## What it does

- **Native Apple MFi 3.0 authentication:** uses the MG4's built-in `/dev/socket/MFISocket`
  hardware chip (verified ECDSA-P256).
- **Wireless & wired CarPlay:**
  - Dual-stack AirPlay server on port **`7001`** (avoids MG4's port `7000` firewall rule).
  - Automatic SoftAP handling: **IPv4** on SWI68 / SWI69 / SWI131, **IPv6 link-local** on
    SWI132 / SWI133.
  - Wired native `usb0` IPv6 support for USB-connected iPhones (`0x05AC`).
- **Full-screen MG4 display:**
  - Native immersive **`1920×720`** (1:1 with the MG4's 10.25" 8:3 panel, `300 mm` Retina UI
    scale) — zero black bars and no aspect-ratio stretching.
  - Supports up to **`1920×1080`** on 1080p screens.
  - Hardware MediaTek `OMX.MTK.VIDEO.DECODER.AVC` zero-reorder decoding (`enableDecNoReorder=1`).
- **Native SAIC DSP audio & microphone:**
  - Routes Media (`50`), Navigation (`52`, mixed/ducked), Telephony (`53`), Siri, and Alerts
    directly through the car's DSP — no Bluetooth A2DP workaround.
  - Cabin microphone uplink for phone calls (LPCM / Opus 16 kHz) and Siri (48 kHz).
  - Supports LPCM, Opus, and AAC-LC (48 kHz stereo).
- **Car integration:**
  - **Now Playing** metadata and play state published to `RemoteUIMediaBrowserService` (stock
    launcher and MG4Dash media card).
  - **Apple Maps EV telemetry** (battery SoC and range via iAP2 `0xA101`).
  - Multi-touch HID forwarding and `requestUI` return-to-car support.

## Checking a download

Every published APK is built on GitHub Actions with build provenance attestation:

```bash
sha256sum -c MG4Play_<version>.apk.sha256
gh attestation verify MG4Play_<version>.apk --repo Skittle6938/MG4Link
```

## Credits

The AirPlay, iAP2 and Bonjour CarPlay protocol core is derived from
[shilapi/xcertplay](https://github.com/shilapi/xcertplay) and
[fatihdonmezdev/DiPlay-MG4](https://github.com/fatihdonmezdev/DiPlay-MG4) (GPL-3.0). See
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for full details and MG4Play modifications.

## Changelog & licences

- Changes: [carplay/CHANGELOG.md](CHANGELOG.md)
- Third-party notices: [carplay/THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)
- Licence: [LICENSE](../LICENSE)
