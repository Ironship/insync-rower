# InSync Rower — a custom BLE client

An independent Android app for connecting over Bluetooth Low Energy to the
**INSYNC InPocket 1.0 PRO** e-bike, built as a replacement for the failing,
unsupported `com.gpstuner.hnf` (INSYNC Bike) app.

<p align="center">
  <img src="docs/cockpit.png" alt="InSync Rower cockpit showing speed, battery, assist level, lights and live telemetry" width="300" />
  <img src="docs/range-map.png" alt="InSync Rower offline range map with coloured assist-level zones" width="300" />
</p>

Ready-to-install APKs: **[Releases](https://github.com/Ironship/insync-rower/releases)**.
The current release is **v2.14** (phone 2.14 / versionCode 25, watch 1.8 / versionCode 9),
published as debug-signed APKs. Requires Android 8.0+ on the phone and Wear OS 3+ on the watch.

## Status

| Item | State |
|---|---|
| Protocol analysis | **done** — full write-up in [docs/PROTOCOL.md](docs/PROTOCOL.md) |
| Android app | **v2.14** — Jetpack Compose + Material 3 (dynamic system color) |
| Connection + encryption handshake | **verified live** |
| Cockpit: speed, battery, voltage, power, cadence | **verified live** |
| Range (controller) + "by ride" (BMS × Wh/km) | implemented; "by ride" improves on each ride and is now learned per assist level |
| BMS: health, cycles, temperature, capacity | **verified live** |
| Controls: assist level + lights + Eco/Sport | **verified live** |
| Background session (foreground service, auto-reconnect) | implemented since v1.7 |
| Offline range map | implemented since v2.9; automatic region download and refresh since v2.11–v2.14 |
| Wear OS app | standalone watch app since v1.8; installs and runs on Pixel Watch 3, bike connection still awaiting a live watch test |

The app is used with a real bike. Raw frames can be inspected in the collapsible
"Diagnostics" section at the bottom of the phone cockpit.

The connection is owned by a foreground service (`BikeService`), so the session
survives locking the screen. A persistent notification shows speed, battery and
range and has a **Disconnect** button. After losing the link, the app reconnects
on its own. If Android kills the process, it restores the connect request with
the bike address (`START_REDELIVER_INTENT`). **Disconnect** stops the session
and its restoration; a forced app stop or device restart is not restored. After
Bluetooth permission is granted in system settings, grant it again in the app.
A connection attempt without reaching READY is aborted after 20 s (handshake
after 8 s) and retried by the service. Control commands are sent only in the
READY state. The cockpit disables controls while disconnected and shows "-"
instead of speed when there is no reading. You can stop the session with
**Disconnect** during a reconnect. Assist-level buttons scroll horizontally on
narrow screens. The assist level is read from telemetry `0x3206`, and the level
count from `0x320c` (5 is assumed for InPocket until that read arrives). Controls
wait for a recognized PAS level — connecting alone does not set assist to 0 or 3.

## Offline range map

The bottom navigation has a **Map** tab. It shows your position (dot with a
halo), an optional start address, and the bike's range as an area reachable by
road, taking terrain elevation into account. Range is split into zones by
assist level: the longest zone (level 1) has a green outline, followed by lime,
yellow and orange up to the red outline of level 5. The active assist level
from the cockpit is highlighted with a thicker border and stronger fill; zones
shrink as the battery drops (BMS data; without BMS, the controller percentage
is converted using the learned pack capacity).

The map and routing work offline. A region about 9–25 km in radius around the
needed area (depending on estimated range) is downloaded automatically when
the map needs it: roads from OpenStreetMap (Overpass), elevations from AWS
Terrain Tiles (Terrarium), OpenFreeMap vector tiles and the MapLibre style. The
saved style and tiles refresh automatically when the pack is older than 7 days.
When you choose a different start point (GPS or address) or leave the
downloaded region, the app fetches a new region on its own; the previous map
stays visible while downloading. Once downloaded, the map, GPS position and
range calculation work without internet; a Retry button appears only after a
download error.

At the top of the tab you can enter an address (Nominatim / OpenStreetMap
search, requires internet) and pick it as the start point — the map downloads
the region around it and computes range from there. **Back to GPS** switches
back to your current location.

Energy model: consumption learned while riding (`Wh/km`, or 9 Wh/km until there
is data) plus climbing cost of about 38 Wh per 100 m (rider + bike mass about
100 kg, efficiency 0.72, no regen) and a 10% energy reserve. Assist levels
have approximate consumption multipliers of 0.55 / 0.72 / 0.92 / 1.18 / 1.50
relative to the base model; once an assist level has been used on a ride, its
learned `Wh/km` replaces the multiplier. The area is computed with Dijkstra
over the road graph under an energy limit, and zone polygons are built from the
reachable-road mask (160 m grid + smoothing); areas in km² are computed from
the resulting polygons.

## The bike: Bafang CAN over the PairLink bridge

Established from decompiling the original app **and** an 8-minute capture of a
real ride. The bike has a Bafang drive with a CAN bus tunneled over BLE (the
`com.pairlink.lib` library). Both channels are encrypted with **AES-128-ECB**:
a fixed key (handshake) and a dynamic key (data). Full details — services,
characteristics, handshake, command register, scalings — are in
[docs/PROTOCOL.md](docs/PROTOCOL.md).

### What is known about the bike

Everything below is broadcast by the bike on the CAN bus, decoded from an
8-minute ride log (`tools/snoop_decode.py`, then decrypted with the session key).

The **motor controller** identifies itself as `CR S10R.250.FC 3.0`, serial
`***REDACTED***` — a Bafang "S" series controller for a hub motor, **250 W**, version 3.0.
The motor itself has no node on the bus, so its model code does not appear in
the log; it is a **Bafang rear hub motor** in a **36 V** system.

**Battery** (BMS data, node `0x04`):

| Parameter | Value |
|---|---|
| Cell layout | **10S5P** — 10 series × 5 parallel = 50 cells |
| Voltage | nominal 36 V (10 × 3.6 V), full ~42 V |
| Design capacity | **10 000 mAh ≈ 360 Wh** |
| Learned capacity | 10 467 mAh (healthy pack) |
| Health (SOH) / cycles | **100% / 18 cycles** |
| Reading at 85% | 40.6 V pack, ~4.06 V per cell, 18–19 °C |
| Cells | ~2000 mAh each — almost certainly 18650 format |

**Other:** speed limit **25 km/h**, **5 assist levels**, **20" wheels**
(1589 mm circumference — matching the InPocket folding bike).

### Compatibility with other bikes

The app speaks one protocol: **Bafang CAN over the PairLink Bluetooth bridge**.
It will work with other bikes in the same family — those advertising the same
BLE service (`49d554a6-…`; the scan list labels them as "BIKE"). The encryption
key in the library is shared by all PairLink modules, so the handshake succeeds
with any of them. Some bikes may require a PIN (frame number) before accepting
commands — this particular unit does not enforce one for assist and lights.

**It will not work with:** Bosch, Shimano STEPS, Yamaha, Brose, TranzX, Ananda,
or older UART-based Bafangs (BBS01/02/HD). The original app supported nine
protocol families; only one is implemented here.

**Security note:** the same mechanism means anyone with this app (or the
original) can connect to a powered bike in range — there is no pairing and the
key is shared. It cannot start the motor without pedaling or steal the bike,
but it can change assist level or lights. The original app has a PIN lock
(`APPController_SetPIN`); this app does not use one.

### Encryption

Both channels use plain **AES-128-ECB**: the CONTROL channel (handshake) with
the fixed key and PKCS#7 padding; data channels with the dynamic key from the
handshake and zero padding. The app computes this with standard AES from
`javax.crypto` (`com.pairlink.lib.NativeHelper`) — **no native code at all**,
so it works on every architecture, including 32-bit Wear OS.

Previously the original INSYNC app's native library was used. It was replaced
by pure Java after recovering the fixed key from its code (interoperability
with our own bike). `CryptoTest` checks bit-for-bit compatibility against
frames from a real ride log.

## Watch app (Pixel Watch 3, Wear OS)

> **State:** installs and runs on Pixel Watch 3 (Wear OS, Android 16). The watch
> runs in 32-bit mode (`armeabi-v7a`) — which is why encryption is pure Java
> with no native library. App version: **1.8**. Connecting to the bike from the
> watch is still awaiting its first live test.

A separate `wear` app — the same core (protocol, encryption, background
service) with its own Wear Compose screen. **Standalone:** the watch connects
to the bike without a phone (the bike accepts one client at a time — either
watch or phone).

- speed, battery %, range, assist level,
- the **crown changes the assist level**, a button toggles the lights, **Disconnect**,
- a list of bikes to choose from after scanning.

### Installing on the watch (without the Play Store)

1. On the watch: **Settings → System → About → Versions** — tap *Build number* 7×
   (this unlocks *Developer options*).
2. **Settings → Developer options → ADB debugging** = on and
   **Wireless debugging** = on (watch and computer on the same Wi-Fi network).
3. In *Wireless debugging*, choose **Pair new device** — the watch shows a code
   and an `IP:PORT` address.
4. On the computer:
   ```bash
   adb pair IP:PORT_PAIRING        # enter the code shown on the watch
   adb connect IP:PORT             # port from the main Wireless debugging screen
   adb -s IP:PORT install -r wear/build/outputs/apk/release/wear-release.apk
   ```
5. "InSync Rower" appears in the watch app list. On the first **Find bike**, the
   watch asks for nearby-devices permission (Android 12+) or location (Android
   11; system location must also be on to scan BLE).

`adb -s` is needed when the phone is connected too — otherwise adb does not
know which device to install to.

## Building

Requires only the Android SDK (platform 36, build-tools 35) and JDK 17 —
everything goes through the Gradle wrapper:

```bash
./gradlew :app:assembleDebug      # phone
./gradlew :wear:assembleDebug     # watch
```

Outputs: `app/build/outputs/apk/debug/app-debug.apk`,
`wear/build/outputs/apk/debug/wear-debug.apk`.

Protocol logic tests (byte order, dynamic key, scalings):

```bash
./gradlew testDebugUnitTest
```

## Installing

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The app asks for Bluetooth permission. **Find bike** → choose the bike from the
list → connection and handshake happen automatically.

You can also wait for the phone, install, push a test log and collect the
verification result in one command:

```bash
bash tools/deploy.sh
```

## Verifying the protocol without riding

The app can replay a whole session from a saved log — through the same Java AES
implementation it uses live. This checks the handshake, dynamic key and
telemetry parser against real data without getting on the bike.

1. Export frames from a log:
   `python tools/snoop_decode.py capture/btsnoop_hci.log --csv capture/frames.csv`
2. Push them to the phone:
   `adb push capture/frames.csv /sdcard/Android/data/pl.oleg.insync/files/frames.csv`
3. In the app: **Replay saved log** (or just launch the app — it does this
   automatically if the file exists). The result reports whether encryption
   works, whether the dynamic key was built, how many CAN frames were
   recognized, and the speed/battery ranges.

The result also goes to logcat under the tag `INSYNC` (`adb logcat -s INSYNC:I`).

## Project structure

```
core/   shared core (Android library)
  java/com/pairlink/lib/NativeHelper.java   AES-128-ECB encryption (javax.crypto)
  java/pl/oleg/insync/
    BafangProtocol.kt                        framing, handshake, parser, commands
    BikeConnection.kt                        BLE GATT + queue + encryption
    BikeService.kt                           foreground service, auto-reconnect
    RangeEstimator.kt                        "by ride" range (Wh/km × BMS)
    UiState.kt                               observable screen state
  src/test/                                  protocol and encryption tests
app/    phone
  java/pl/oleg/insync/MainActivity.kt        scanning, permissions, service binding
  java/pl/oleg/insync/ui/CockpitScreen.kt    cockpit — Compose + Material 3
  java/pl/oleg/insync/ui/Theme.kt            dynamic color (Material You)
  java/pl/oleg/insync/ui/MapScreen.kt        offline range map UI
  java/pl/oleg/insync/map/                   MapLibre, road graph, regions, routing
wear/   watch (Wear OS)
  java/pl/oleg/insync/wear/WearActivity.kt   watch screen — Wear Compose, crown input
docs/PROTOCOL.md                             full protocol analysis
tools/                                       analysis tools (log decoder, etc.)
```

The `decompiled/` and `capture/` directories (decompiled original app,
downloaded APKs, private ride log) are intentionally outside the repository —
see `.gitignore`.

## Security

The bike controller is not a toy. The app sends **only commands observed in the
original app and understood** (assist level, lights) — no guessing or fuzzing
of the controller. Reading telemetry is harmless.
