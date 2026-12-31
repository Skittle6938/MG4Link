# MG4Link & MG4Play

**Wireless Android Auto ([MG4Link](#does-it-work-on-my-car)) and Apple CarPlay ([MG4Play](carplay/README.md))** for the MG4's screen.
MG4Link replaces the car's own Android Auto, connects by itself when you get in, and gives Google Maps
your MG4's battery so Maps can plan your charging stops.

> Latest stable version: **2.3.2** ([releases](https://github.com/Skittle6938/MG4Link/releases)).
> New features come out first as betas: turn on *Settings → About → Receive betas* to get them.
> This page describes the latest beta.

For Apple CarPlay, see **[MG4Play](carplay/README.md)** (beta, separate APK in this repository — safe to install alongside MG4Link).

## Does it work on my car?

MG4Link supports **two wireless Android Auto methods without any dongle**:

1. **Car's Wi-Fi hotspot** *(default, fully automatic)* — the phone joins the car's hotspot by itself every trip.
2. **[Phone's Wi-Fi hotspot](#connect-via-phones-hotspot)** *(works on all firmwares)* — the car joins your phone's hotspot and connects to Android Auto's built-in head unit server (`:5277`). It also shares your phone's internet connection with the car.

| Firmware | Car's hotspot | Phone's hotspot (no dongle) | Notes / Alternatives |
| --- | :---: | :---: | --- |
| **SWI68** [R59](https://github.com/Skittle6938/MG4Link/issues/118), [R63](https://github.com/Skittle6938/MG4Link/issues/76#issuecomment-7229247881), [R67](https://github.com/Skittle6938/MG4Link/issues/6#issuecomment-6629174304), [R71](https://github.com/Skittle6938/MG4Link/issues/35) | ✅ | ✅ | Confirmed working (both routes can stay active; first to connect wins) |
| **SWI69** R45 | ✅ | ✅ | Confirmed working (both routes can stay active; first to connect wins) |
| **SWI132** [R43](https://github.com/Skittle6938/MG4Link/issues/30#issuecomment-7047467554) | ✅ | ✅ | Confirmed working (both routes can stay active; first to connect wins) |
| **SWI68 R46**, **SWI69 R21**, **SWI132 R29** | ❌ *(Bluetooth limit)* | ✅ *(on by default)* | Update available: **SWI68 R59+**, **SWI69 R45+**, **SWI132 R43+**. USB cable or dongle also works. |
| **SWI131 R05**, **SWI165 R11** | ❌ *(Bluetooth limit)* | ✅ *(on by default)* | No known firmware update. USB cable or dongle also works. |
| **SWI133** *(R32+, e.g. R43)* | ❌ *(hotspot blocked)* | ✅ | Enable *Connect via phone's hotspot*, or use a USB cable or dongle. |

> [!NOTE]
> On the five Bluetooth-limited firmwares above (`SWI68 R46`, `SWI69 R21`, `SWI131 R05`, `SWI132 R29`,
> `SWI165 R11`), MG4Link automatically enables **Phone's hotspot** mode and shows the setup steps on
> first launch. If a newer firmware is available for your car, see the
> [video guides below](#updating-an-older-infotainment-firmware) or ask your dealer. A **USB cable**
> or a **USB wireless Android Auto dongle** (see [Tips](#tips)) works on every firmware.

### Updating an older infotainment firmware

Ciro “Kankunen” Cunato’s videos show how to update the infotainment firmware yourself with a USB
stick, and how to find developer mode again afterwards.

1. [Update the MG4 firmware using a USB stick](https://youtu.be/Vxz-bg7UuNo)
2. [Find and re-enable developer mode](https://youtu.be/vcSrf5ON90U)

## Install

1. Download `MG4Link_<version>.apk` from the [Releases](https://github.com/Skittle6938/MG4Link/releases)
   page and copy it to a USB stick.
2. Plug the stick into the car and open the car's **Files** app. If it is not on the car's app
   screen (first install):
   1. Open **Bluetooth Settings** and tap the car's name.
   2. On the keyboard, hold the **comma** key until the keyboard settings appear.
   3. Choose **Android Keyboard Settings → Languages**.
   4. Search for **file** with the search box at the top: this opens **Files**.
3. Select the USB stick, tap the APK and confirm. It installs as an update of the car's Android
   Auto.
4. Pair your phone with the car over Bluetooth if it is not already, then open MG4Link.

To check that a download is genuine, see [Checking a download](#checking-a-download).
**Coming from 2.0.x** (`com.drivehub.diauto.mg4`, files named `DiAuto-MG4_<version>.apk`): install
the new APK once by hand. At first start it takes over the old settings, then removes the old app.

## First start

- The phone needs Android Auto, with Bluetooth and Wi-Fi on. The first time, accept Android Auto's
  prompts on the phone.
- A short **tutorial** shows the gestures and the main features. It can be skipped, and shown
  again from *Settings → About*.
- Some options only show when *Advanced options* is turned on: the switch at the bottom left of the
  settings. This page marks them *(advanced)*.

<p align="center"><img src="docs/screenshots/tutorial_1.png" width="800" alt="MG4Link first-start tutorial"></p>

## Gestures over Android Auto

| Gesture | What it does |
| --- | --- |
| One finger from the **left or right** edge, swipe towards the centre | Back to the car's home screen while Android Auto stays connected. A diagonal swipe also works. |
| Two fingers from the **left** edge, slide right | Menu with **Disconnect** and **Settings** |
| Two fingers from the **right** edge, slide left | Toggles full screen (the default) and the car's top strip, also in *Settings → Display → Full screen*. The height changes at once, without reconnecting. |
| Two fingers from the **top** edge, slide down | Back to the car's home screen while Android Auto stays connected, when **Car pull-down over Android Auto** is off. In MG4 Dash, the same gesture opens Android Auto again. |
| One finger from the very **top** edge, slide down | With [MG4 Dash](https://github.com/Skittle6938/MG4Dash) and its shortcuts menu on (full screen), and **Car pull-down over Android Auto** off: opens MG4 Dash's shortcuts menu over Android Auto. Without MG4 Dash, nothing changes. |
| Three fingers **down** | Disconnects Android Auto and goes back to MG4Link's home screen |

<p align="center">
  <img src="docs/screenshots/tutorial_2b.png" width="49%" alt="Two fingers from the left edge open the menu">
  <img src="docs/screenshots/tutorial_3b.png" width="49%" alt="Two fingers from the right edge switch to full screen">
</p>

## What it does

### Android Auto, wireless and automatic
- Once your phone is paired with the car over Bluetooth, it joins the car's own Wi-Fi hotspot and
  Android Auto starts by itself every trip. A USB cable works too: a phone already plugged in when
  the car starts connects over USB, ahead of wireless.
- *Settings → Connection → Wireless Android Auto* is on by default; off, only the USB cable
  connects. With it on, *Start with the car* sets what happens when you get in:
  - **Yes**: the phone connects and Android Auto takes the screen.
  - **In the background**: the phone connects without taking the screen, and Android Auto shows up
    at once as the Android Auto source in other launchers such as MG4 Dash. Open it with the car's
    Android Auto button.
  - **No**: nothing connects wirelessly until you open MG4Link.

  A phone plugged in over USB always connects, and takes the screen unless *In the background* is
  chosen.
- Several phones can be listed in order of priority in *Settings → Connection*: when more than one
  is linked over Bluetooth, the first of the list goes wireless. A phone on USB always comes first.
- Two drivers, two phones: turn on *Settings → Connection → Settings for each phone*. Each phone then
  keeps its own wireless Android Auto, *Start with the car* and display settings, its charging
  margins for Google Maps, and its extra map and advanced guidance. Choose whose settings you change
  at the top of *Connection*, *Display* and *Google Maps*.
- Calls go through the car's hands-free, and the car's call window no longer covers Android Auto.
  On SWI68 it comes back only with *Car pull-down over Android Auto* on.
- MG4Link installs as an **update of the car's original Android Auto app** (AllGo). The car's
  launcher sees it as its Android Auto: the Android Auto tile works and the media card shows the
  song, artist and cover.
- Steering wheel keys work as with the original: previous / next, play / pause, voice assistant
  (Google Assistant / Gemini) and the phone key.

<p align="center"><img src="docs/screenshots/settings_connection.png" width="800" alt="Settings, Connection tab"></p>

### The car's Wi-Fi
- The car has a single Wi-Fi radio. During wireless Android Auto it is the hotspot your phone joins,
  so the car's own Wi-Fi connection (to your home network, for example) is off and Android Auto gets
  the whole radio. That connection comes back once Android Auto has ended, after 10 s
  (*Settings → Connection → Car Wi-Fi back after*, 10 s to 5 min, advanced). At a car start with no
  phone linked, MG4Link switches it on, so the car joins the Wi-Fi networks it knows.
- The hotspot only comes up once your phone is linked over Bluetooth. Its 5 GHz channel is chosen
  automatically, or by you (advanced). *Keep the car's Wi-Fi (experimental, advanced)* keeps the car
  connected to a 5 GHz network on channel 36 to 48 during wireless Android Auto, the hotspot sharing
  its channel.
- **Internet in the car from the phone.** Many MG4s have their own 4G connection, but not in every
  country, and it comes with a monthly data allowance after which it stops. With Android Auto on
  the **USB cable**, the car's Wi-Fi is free, so the car can join your phone's hotspot:
  1. Turn on your phone's Wi-Fi hotspot.
  2. Once, in the car's *Settings → Wi-Fi*, connect to that hotspot (the car remembers it).
  3. From then on, plug the phone in: Android Auto starts over USB and the car joins the hotspot by
     itself. When the cable is unplugged, the car's Wi-Fi goes off again, ready for wireless
     Android Auto next time.

  The option is *Settings → Connection → Internet over the car's Wi-Fi (USB)*, on by default.
  Sharing the phone's internet over Bluetooth is not possible on the MG4: its Bluetooth stack has
  no network profile.

#### Connect via phone's hotspot
If your head unit firmware cannot run wireless Android Auto through the car's own hotspot
(`SWI68 R46`, `SWI69 R21`, `SWI131 R05`, `SWI132 R29`, `SWI165 R11`), or if **SWI133**'s hotspot
blocks your phone, MG4Link can connect to Android Auto's built-in **head unit server** over your
phone's own Wi-Fi hotspot instead (`:5277`), with no USB dongle needed.

On cars that also support the car's hotspot, both routes stay ready while waiting: whichever
connects first is used, and MG4Link shuts down the unused Wi-Fi side to avoid audio dropouts
(unless *Keep the car's Wi-Fi* is enabled on a shared 5 GHz channel 36–48). Because the car stays
connected to your phone's hotspot over its own Wi-Fi, the car also gets your phone's internet
connection during wireless Android Auto — unlike the car-hotspot route.

1. On your phone, open **Android Auto settings**, tap **Version** 10 times to turn on Developer
   settings, then go back to the main Android Auto settings page, open the **`⋮` menu at the top
   right**, and tap **Start head unit server**.
2. Turn on your phone's **Wi-Fi hotspot** (**5 GHz recommended** for stable audio and video; you can automate this with a routine when Bluetooth connects to the car) and connect the car's Wi-Fi to it once so the car remembers it.
3. In MG4Link, turn on *Settings → Connection → Connect via phone's hotspot* (enabled by default on
   those five firmwares; under *Advanced options* on other cars; tap the **`i`** button next to it
   for the steps). Once MG4Link has connected over your phone's hotspot once, it remembers that
   network and switches the car's Wi-Fi to it automatically when in range (even if your home Wi-Fi
   is also nearby).

The server stays running between normal trips and reconnects automatically. After restarting your
phone — or after an abrupt Wi-Fi drop — you may need to stop and start the head unit server again
from Android Auto's `⋮` menu.

### Google Maps as an EV trip planner
All these features need *Settings → Google Maps → Range in Google Maps*, on by default.
- MG4Link sends Maps the battery level, range, consumption and the **real fast-charging power of your
  MG4 version** (Standard 51 kWh, Comfort / Luxury / XPower 64 kWh, Extended Range 77 kWh). Maps
  then shows the battery at arrival and adds charging stops to long routes.
- **Maps' own battery forecast:** while it guides, Maps sends back the battery it expects at the
  destination and at each charging stop. MG4Link shows it on the
  [extra map](#extra-map-on-the-instrument-cluster-or-in-another-app) and passes it, with each stop,
  to other apps such as MG4 Dash.
- **Your own charging margins:** in *Settings → Google Maps*, type the minimum battery you want
  when arriving at each charger (5 to 60 %) and the battery you want left at your destination (5 to
  90 %). Maps plans its charging stops with them instead of Google's defaults: on a test route, a
  30 % minimum moved the arrival at the second charger from 13 % to 30 %, and 40 % at the
  destination gave 41 % instead of 31 %. The charger minimum applies at once to the route under way,
  the destination target from the next route. *Automatic* leaves Google's own choice.
- **Battery preheating before a charging stop**, *Settings → Google Maps → Preheat the battery
  before a charger* (off by default): when the next stop on the Maps route is a charger (a charging
  stop Maps added, a charger you added, or your destination), MG4Link turns battery heating on a set
  time before you arrive (30 min by default, 5 to 60 min) and turns it off again if the route
  changes. It uses the battery heating switch exactly as the car's own apps do, on every MG4
  firmware MG4Link recognises.
- **Which battery:** MG4Link recognises the 51, 64 or 77 kWh battery from its voltage at rest, once
  per car, and shares it with MG4 Dash: a battery chosen by hand in one app is taken over by the
  other.
- **Battery health:** measured while you drive, from three drops of 15 % of charge (about 45 % in
  all, over one or more trips). Until then Maps is told 95 %.
- **Set them yourself** in *Settings → Car* (advanced): the battery (Comfort can only be chosen by
  hand), the usable capacity and the health, each with a button to go back to automatic. The
  default capacities are those of the [appendix](#appendix-mg4-battery-capacities).
- **Consumption model for Maps:** instead of the car's average consumption, Maps gets a description
  of the car: rolling and air resistance, outside temperature and climate power, refreshed every
  30 s. Google's servers then work out each part of the route with the expected speed, traffic and
  climb. The figures are estimates, corrected for your car by the
  [consumption learning](#consumption-learning).
- The battery level and the car's own range are also offered to the other Android Auto apps that
  ask for them.

<p align="center"><img src="docs/screenshots/settings_maps.png" width="800" alt="Settings, Google Maps tab"></p>

### Extra map: on the instrument cluster or in another app
*Settings → Google Maps → Extra map* (on by default) asks the phone for a second, smaller map with
the guidance only, as Android Auto does for cars with a navigation display in the cluster. Google
Maps, Waze, ABRP and other navigation apps draw it. It takes effect from the next connection.
- **On the instrument cluster**, on cars whose cluster can show a picture (not the MG4 Standard):
  the map shows on the cluster's navigation page, with rounded corners and a soft edge, and the
  car's own guidance text no longer shows under it.
- **In another app**, such as MG4 Dash: the app lends MG4Link a tile on its home screen and the map
  is drawn at exactly the tile's size. Its theme follows MG4Link's day and night, or can be forced
  (advanced).
- **Battery at arrival** (off by default): a small drop in the map's corner shows the battery
  expected at the next stop. It is Maps' own forecast when Maps has sent one, otherwise MG4Link's
  estimate from the model it sends Maps.
- *Extra map size* (advanced) sets the size Maps draws the map at. A new size reconnects Android
  Auto for a few seconds.

**Advanced guidance on the cluster** (off by default, same tab, only on cars whose cluster can show
a picture): instead of the car's own arrows, the cluster shows the next turn, Maps' next charging
stop with the battery on arrival and on leaving, the charging time, and the destination, as text
on the cluster's dark background. When few stops are left, the text gets bigger. The cluster shows
either the extra map or the advanced guidance: turning one on turns the other off.

### Consumption learning

The battery figure Google Maps shows at arrival depends on the description of your car that MG4Link
sends it. *Settings → Google Maps → Learning for Google Maps* (on by default) compares Maps' forecast
with the battery you really have at arrival on each guided trip, and corrects that description little
by little. The first 5 trips are only observed: nothing changes for Maps before that. On fast roads it
also follows your own pace against Google's during the trip.

With Waze or another navigation app, which sends no forecast, MG4Link works out the battery at
arrival itself (the extra map's drop, MG4Dash's guidance), from the average speed to the destination.
*Learning for other apps* (on by default) compares that figure with the battery you really have at
arrival and corrects it, after 5 observed trips too. It has its own six coefficients, learned the
same way as for Maps, and a speed mix: one factor for each band of average speed (under 60, 60 to
100, over 100 km/h), because a route that mixes town and fast roads uses more than its average
speed shows. It is kept apart from the learning for Maps: these trips never change what Maps is
sent.

Each learning has its own safety margin, added to the consumption it forecasts (2 % by default, up
to 5 %), and shows what it found under *Details*.

**Share your learning.** With exports from many cars we can set a better starting point for each MG4
version. After a few trips, tap *Details → Export* (advanced settings), scan the QR code with your
phone and paste the text in
[issue #113](https://github.com/Skittle6938/MG4Link/issues/113).
The export holds no position, trip or name.

### Live data to ABRP
*Settings → Car → Live data to ABRP* (off by default) sends the charge, power, speed and position to
A Better Routeplanner over the car's own mobile connection, about every 10 s while driving, so ABRP
plans from the real battery level. It needs the token from the ABRP app (your car's settings, *Live
data*, *Generic*) and uses the car's mobile data.

<p align="center"><img src="docs/screenshots/settings_car.png" width="800" alt="Settings, Car tab"></p>

### Sound
- Navigation prompts and the assistant get their own channel, so they are heard over the radio or
  your music (*Separate audio streams*, on by default). The phone sends them at 48 kHz, as to the
  car's own Android Auto (*High-quality voice*, advanced).
- Music plays over Android Auto by default. *Music over Bluetooth* keeps the music on the car's
  Bluetooth and the rest on Android Auto.
- *Uncompressed music (PCM)* (advanced, without *Music over Bluetooth*): on by default, except on a
  2.4 GHz hotspot. Turn it off if the music stutters: AAC compression uses about 1.5 Mb/s less Wi-Fi.
- *Music audio buffer* (advanced, 1 s by default): longer gives fewer dropouts, shorter makes play
  and pause answer faster.

<p align="center"><img src="docs/screenshots/settings_sound.png" width="800" alt="Settings, Sound tab"></p>

### App voice commands
Only some apps drive the phone's assistant by voice (MG4 Dash sending a destination to Google Maps,
for example): most drivers need none of this. The settings are in *Settings → Sound → App voice
commands*, at the bottom (advanced). *Off* ignores those commands and hides the voices; otherwise
choose the speech engine:
- **Google voice** (Speech Services by Google), recommended: use the copy already on your head unit,
  or install it through Aptoide or another compatible store.
- **Pico TTS**, optional: install it from the same settings screen or download the
  [standalone APK](https://github.com/Skittle6938/MG4Link/releases/tag/pico-tts-1.0). It works for
  simple commands, but the phone's assistant can mishear destinations (#100).

### Screens and updates
- A home screen and settings in six tabs (Connection, Display, Sound, Car, Google Maps, About) with
  large buttons, in the car's language (8 languages).
- *Settings → Display → Night mode*: like the car (dark with the lights on and at night, or with MG4Dash's own theme when it is installed), by the sun
  (sunset to sunrise), or always light or always dark.
- *Interface size* (Small, Normal, Large) sets the size of Android Auto's text and buttons.
- Updates come from this repository, from the app (*Settings → About*, betas optional). The update
  window shows how much data will be downloaded, and advises using a Wi-Fi network or USB if you
  can. A downloaded update is installed only if it is signed with the same key as the installed
  app.

<p align="center"><img src="docs/screenshots/settings_display.png" width="800" alt="Settings, Display tab"></p>

### Backing up the configuration
*Settings → About → Back up the configuration* writes one dated file (`mg4link_backup_<date>.json`)
to a USB stick plugged into the car: all the settings, each phone's own settings, and what MG4Link
learned of the car (both consumption learnings and the battery measurements). *Restore a backup*
puts it back, for example after installing MG4Link again or resetting its settings, and lets you
choose the settings, the learning, or both. Recorded trips are not in it. The file also holds the
known phones and, if you entered one, your ABRP token: keep the stick to yourself.

### Privacy
No account, no advertising, no analytics. MG4Link goes online for update checks and for ABRP if
you turn it on (it sends the car's position and charge). Crash reports stay on the car. Logs can
be copied to a USB stick from the settings. See [PRIVACY.md](PRIVACY.md) for the details.

## Tips

- **The phone never tries to connect wirelessly** after installing MG4Link (no "Connecting to
  Android Auto" on the phone, the car keeps waiting): the phone may still remember the car as it was
  before, without wireless Android Auto. Remove the pairing on both sides (the car in the phone's
  Bluetooth list, the phone in the car's), then pair again from the car's screen.
- **The phone's own Wi-Fi hotspot is on:** the phone can't join the car's, so the car-hotspot route
  can't start, and MG4Link says so. Turn the hotspot off, use the USB cable, or enable
  [Connect via phone's hotspot](#connect-via-phones-hotspot).
- **Android Auto connects but no picture appears:** choose 720p in *Settings → Display → Video
  resolution* (advanced).
- **With a wireless Android Auto dongle:** *Settings → Connection → Give the Android Auto dongle
  priority (experimental, advanced)* makes the car wait before connecting the phone over Bluetooth,
  so the dongle reaches it first.
- **Google Assistant / Gemini closes right away** (the listening animation shows, then stops before
  you speak): unlock the phone and try again. On some phones Gemini cancels at once while the phone
  is locked, even with *Use Gemini without unlocking* on. Keeping the phone unlocked in the car (for
  example with Android's *Extend Unlock* / Smart Lock and the car as a trusted Bluetooth device)
  avoids it.

## Reporting a problem

Open an [issue](https://github.com/Skittle6938/MG4Link/issues) and add:
- *Settings → About → Compatibility report* (advanced): a short summary of your setup (car
  firmware, Android, MG4Link settings), with no personal data. A QR code lets you copy it with your
  phone.
- The log: plug in a USB stick, then *Settings → About → Logs → Export* right after the problem.
  Logs are recorded by default in betas (about 0.6 MB per hour of driving, 20 MB at most); in a
  stable version, first turn on *Settings → About → Record logs* (advanced), then make the problem
  happen again. The log is meant to be shared: it holds no position, address, destination, contact
  or password, and phone and Wi-Fi names are hidden. It does show when you drove, the speed and the
  battery level.

<p align="center"><img src="docs/screenshots/settings_about.png" width="800" alt="Settings, About tab"></p>

## Going back to the car's Android Auto

*Settings → About → Go back to the car's Android Auto (AllGo)*, then restart the screen by holding
the **Home** button for 20 s. This removes MG4Link and its settings; the original app was never
deleted and comes back as it was. The same can be done in Android's settings (*Apps → Android Auto →
Uninstall updates*).

To keep your settings and what MG4Link learned, back them up to a USB stick first (*Settings →
About → Back up the configuration*): they can be restored after installing MG4Link again.

## For app developers

- Apps signed like MG4Link (platform key), such as MG4 Dash, can say a sentence to the phone's
  assistant (Gemini) over Android Auto, for example to start a navigation. MG4Link speaks it
  into the phone instead of the car's microphone, and nothing is heard in the car. Broadcast
  `com.allgo.app.androidauto.ASSISTANT_COMMAND` (permission
  `com.allgo.app.androidauto.permission.ASSISTANT_COMMAND`) with:
  - `phrase`: the sentence, as is ("Play my driving playlist on YouTube Music"), or instead
    `label` (a place) or `lat` and `lon`, said as "Navigate to …";
  - `lang`: the language of the voice, for example `fr` (the car's language by default; the
    phone's assistant should be set to the same one);
  - `speakReply`: `true` to hear the assistant's answer in the car, `false` (default) to drop it.

  An Android Auto session must be running, with Google voice or Pico TTS installed (see
  [App voice commands](#app-voice-commands)).
- The same apps can learn whether an Android Auto session is running (#78): MG4Link broadcasts
  `com.allgo.app.androidauto.SESSION_STATE` on every change, to holders of
  `com.allgo.app.androidauto.permission.SESSION_STATE`, with `connected` (boolean) and `transport`
  (`wireless`, `usb`, or empty). Send `com.allgo.app.androidauto.QUERY_SESSION_STATE` to ask: as an
  ordered broadcast the answer is in the result extras, otherwise `SESSION_STATE` is sent again.
  MG4Link holds that permission itself, so a receiver may also demand it from the sender.
- Any app installed on the head unit, whatever its signing key, can show the extra map in a tile of
  its own, a home-screen map for example (#82, #107): declare
  `<uses-permission android:name="com.allgo.app.androidauto.permission.PROJECTION_TILE" />` so that
  MG4Link's settings offer the tile, then bind to the service with action
  `com.allgo.app.androidauto.PROJECTION_TILE` (no permission needed, whatever the order the apps
  were installed in) and lend it the Surface of a `SurfaceView`, with its exact size in pixels.
  With the extra map on and shown in the tile, the phone draws the map at exactly that size and
  MG4Link copies it pixel for pixel: the app shows the surface as it is, nothing is cut or
  stretched. A new size takes one reconnection of a few seconds, three at most in ten minutes. One
  tile at a time: the last app to attach gets the map, and only that app can give it back. Without
  the map, nothing is drawn and MG4Link tells the app why. The calls are described in
  `aap/ProjectionTileService.kt`.
- An app that draws its own pages on the instrument cluster can ask MG4Link to leave it free (#116):
  broadcast `com.allgo.app.androidauto.CLUSTER_YIELD` to the package `com.allgo.app.androidauto`
  (no permission needed) with the boolean `hidden`: `true` when its page shows, `false` when it
  goes. MG4Link shows nothing of its own there meanwhile. The string `page` limits the request to one
  page: `media` for the music, `navigation` for the map and guidance, including the guidance sent to
  the car's own page; without it, both. A request lasts 60 s: repeat it every 30 s or so while the
  page stays.
- The battery level (%) and the car's range (km) are offered on Android Auto's standard fuel sensor,
  the one behind the Car App Library's `CarInfo` energy level (permission `CAR_FUEL`), when the
  phone asks for it.
- Any app installed on the head unit can follow the guidance, whatever its signing key: MG4Link
  broadcasts `com.andrerinas.headunitrevived.NAVIGATION_UPDATE` about every second to the apps that
  declare
  `<uses-permission android:name="com.andrerinas.headunitrevived.permission.NAVIGATION_UPDATE" />`,
  with the extras listed in `contract/…/HeadUnitIntent.kt`:
  - `arrival_battery_percent`: the battery left at the next stop, the extra map's figure (#92):
    Maps' own forecast when there is one, otherwise MG4Link's estimate, or -1 without either.
  - `route_stops`: the stops Google Maps plans to the destination, as JSON: each leg's distance and
    time, the battery on arrival and, at a charge Maps plans, the battery to leave with and the
    charging time. Empty until Maps sends its battery forecast, about once a minute while guiding.

## Build

The car build is signed with the head unit's platform key (`android.uid.system`, needed for the
car's battery and climate data). The keys are not in this repository: the MG4 firmware trusts
the public AOSP test platform key, `platform.pk8` and `platform.x509.pem` from
[build/target/product/security](https://android.googlesource.com/platform/build/+/refs/heads/main/target/product/security/)
in AOSP. Keep them in `tools/` (ignored by git) or point `MG4_PLATFORM_KEYS_DIR` at them.

```powershell
$env:MG4_PLATFORM_KEYS_DIR = "C:\path\to\platform-keys"  # platform.pk8 + platform.x509.pem
powershell -File scripts\build_mg4.ps1
```

A phone / tablet build, without the car's data: `powershell -File scripts\build_phone.ps1`. In
Android Studio, open the project and pick **carDebug** or **phoneDebug**.

The Android Auto protocol classes are generated from `app/src/main/proto` at each build; Gradle
downloads `protoc` itself.

Tests: `gradlew testCarDebugUnitTest :evhardware:testDebugUnitTest`. Besides the usual examples,
property tests check each past bug's rule on thousands of random inputs (fixed seed, so a failure
replays).

See [CHANGELOG.md](CHANGELOG.md) for what changed in each version and
[docs/MG4_TESTING.md](docs/MG4_TESTING.md) for the in-car checklist.

### Checking a download

Releases built by the [Release workflow](.github/workflows/release.yml) come straight from the
tagged source on GitHub's servers and carry a signed build provenance. With the
[GitHub CLI](https://cli.github.com/):

```sh
gh attestation verify MG4Link_<version>.apk --repo Skittle6938/MG4Link
```

A passing check names the commit the APK was built from. The `.sha256` file next to the APK
only shows that the download is complete.

To test release packaging, run the **Release** workflow manually and download its signed APK
artifact. Pushing a matching version tag runs the separate publishing job.

## Appendix: MG4 battery capacities

The most likely values for a new battery, measured from 100 % until the car stops, at the battery
(without charging losses):

- **51 kWh LFP: about 50 kWh**
  - Between the 49.5 kWh measured in tests and the 50.8 kWh reported by owners.
  - From 100 % to 0 % shown: about 49 kWh.
- **64 kWh NMC: about 62.5 kWh**
  - Between the official 61.7 kWh and the 63.2 kWh measured by Green NCAP.
  - From 100 % to 0 % shown: about 61 kWh.
- **77 kWh NMC: about 74.5 kWh**
  - The official 74.4 kWh are probably reached or slightly exceeded, as on the 64 kWh.
  - From 100 % to 0 % shown: about 72.5 kWh.

For range, rely on the "0 % shown" values. These are the ones MG4Link uses by default.

## Credits and license

Community fork of [DiAuto](https://github.com/shihabal3amri/DiAuto) (AGPL-3.0), via
[merthankaraman/DiAuto-MG4](https://github.com/merthankaraman/DiAuto-MG4), maintained separately
for the MG4 (SWI69 head unit) with its own version line. MG4 data comes from the vendored
[EVHardware](https://github.com/malys/EVHardware) library (PolyForm Noncommercial 1.0.0, copied
through [fatihdonmezdev/MG4ABRP](https://github.com/fatihdonmezdev/MG4ABRP)).

AGPL-3.0, like DiAuto. See [LICENSE](LICENSE) and [docs/THIRD_PARTY.md](docs/THIRD_PARTY.md).
