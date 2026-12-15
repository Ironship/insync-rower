# Protocol notes — findings from decompilation

Source: `com.gpstuner.hnf` version `1.2.24993.28942.24588`, APK pulled from a
Pixel 9 Pro XL (Android 16). Signature verified: `O=GPS Tuner Systems`, schemes
v2+v3, `SourceStamp: true` (Google Play marker) — an authentic copy.

## App type

Native Android (Java/Kotlin). **No Unity or Flutter.** Logic lives in
`classes.dex` (22 MB across three files), fully decompilable. The only large
native library is `libMapViewerDll.so` (11.6 MB) — the map renderer, unrelated
to Bluetooth. `libnative-lib.so` is 20 KB, so it does not contain the protocol.

This matters: the initial risk that packet framing was hidden in unreadable
native code **did not materialize**.

BLE library: `no.nordicsemi.android.ble` (Nordic Android BLE Library).

## The app supports several drive systems at once

It is not a client for a single bike. The code contains nine protocol families:

| Manager | Size | Drive system |
|---|---:|---|
| `GPSTProtocolDataManager` | 29.1 kB | GPS Tuner's own protocol (umbrella for many brands) |
| `AlexandriaDataManager` | 22.2 kB | Alexandria |
| `TranzXDataManager` | 18.0 kB | TranzX (JD Components) |
| `LoupDataManager` | 14.2 kB | Marquardt Loup |
| `ContiAC01_AC02DataManager` | 13.9 kB | Continental AC01/AC02 |
| `BafangDataManager` | 10.3 kB | Bafang |
| `SigmaDataManager` | 9.2 kB | Sigma |
| `GPSTProtocolRawDataManager` | 4.7 kB | raw GPST variant |
| `AnandaDataManager` | 3.7 kB | Ananda |
| `BafangSDKDataManager` | 1.5 kB | Bafang via SDK |
| `BroseSDKDataManager` | 1.5 kB | Brose via SDK |

Path: `sources/com/gpstuner/mapviewer/androidbase/bluetooth/data/ebike/`

Manufacturers embedded their names directly in UUID bytes — visible after
reversing the byte order (`tools/uuid_families.py`): `MarquardtLouBT`,
`Continental`, `Teasi Core`, `SHIMANO_BLE`. The largest family is
`da1a15xx.1axx-d532-4285-be94-b07a3e11a098` (52 UUIDs) plus its sibling
`.-af00-40c6-bcda-e093af5a45db` (29), both used by TranzX and GPST.

## How the app recognizes a bike

`DeviceType.create(BluetoothDevice, List<BLEGAPPRawInfo>, List<ParcelUuid>)`
in `enums/DeviceType.java:102`. Check order:

1. **By device name** — `CEBS` → Continental (variant from manufacturer data:
   `01ac` = AC01, `02ac` = AC02), `TEASI CORE`, `INspider`/`INpower` → Rotor sensor
2. **By manufacturer data in the advertisement** — Bafang (`5000401f`),
   Marquardt Loup
3. **By advertised service UUIDs**:
   - **TranzX** — exact name `E-BIKE` + service `0000180a` (Device Information)
   - **GPST** — any service UUID starting with `000080`
   - then Ananda, Sigma, Alexandria, Limotec

## Vendor code table (GPST path)

When the bike advertises UUID `000080.`, the specific brand comes from the
vendor code baked into that UUID (`DeviceType.create(String)`,
`DeviceType.java:201`):

| Code | Brand | Code | Brand |
|---|---|---|---|
| `a4`, `bc`, `be` | Bafang SDK | `af` | BlueBox BMZ |
| `a6` | Ansmann | `b201`, `bf` | Sigma |
| `a701` | TQ | `b501`, `b502` | Fantic |
| `a702` | Haibike | `b701` | KingMeter |
| `a8` | BlueBox Panasonic | `b8`, `b9`, `bd` | Brose SDK |
| **`a9`** | **BlueBox TranzX** | `ba` | Trek TQ |
| `aa` | Etrotek KingMeter | `bb01` | Sachs |
| `ab` | APT | `c0` | Ananda |
| `ac` | BlueBox Continental | `c1` | Alexandria |
| `ad` | Topology | `c2` | LMX |
| `ae` | Lishui (Neomouv) | | |

## What was not yet known at this stage

**Which of these systems the INSYNC InPocket 1.0 PRO uses.** That cannot be read
from the code, because the app has no hard-coded brand list —
`BTSettingsRangerBase.getKnownDevices()` reads paired devices from
SharedPreferences, so recognition happens only during scanning.

Good news: **a single BLE scan with the bike turned on is enough for
identification.** No ride or even a connection is needed — just the device name
and advertised service UUIDs, and the table above gives the answer. A full ride
capture is needed only to reconstruct the meaning of individual bytes.

## Next step

1. **Identification** (2 minutes next to the bike): device name + service UUIDs
2. **Full capture** (one session): meaning of bytes — speed, battery, assist
   level, control commands

Both can be done in one go: enabled HCI log + a session with the INSYNC app,
then `tools/pull_from_phone.ps1` and `tools/snoop_decode.py`.

---

# UPDATE — your bike identified (from a real log)

Log: 8 minutes, 15,797 ATT frames (10,366 notifications + 5,313 commands).
Identification came **not from advertising** (the Pixel masks addresses and
advertisements in this capture), but from the GATT table after connecting —
unambiguously.

## Drive: Bafang CAN, PairLink bridge over BLE

The vendor service `49d554a6-76b1-11e9-8f9e-2a86e4085a59` belongs to
`com.pairlink.lib.PlBleService`. It is not a simple serial protocol — it is a
**bike CAN bus tunneled over BLE**. Characteristics:

| Handle | UUID (.-76b1-11e9-.) | Role | Traffic in log |
|---|---|---|---|
| `0x0010` | `49d5571c` | CAN TX (phone→bike) | 5307 |
| `0x0012` | `49d5571d` | CAN RX (bike→phone) | 10360 |
| `0x0015` | `49d55ce4` | firmware (OTA) | - |
| `0x0017` | `49d55e56` | CONTROL / handshake | 12 |

A frame number is reported during pairing (value redacted here; probably AuthPIN —
`APPController_AuthPIN=165`; not part of the encryption key).

## Transport is encrypted: AES-128-ECB

Confirmed three ways:
- code: all traffic goes through `NativeHelper.bafangDecry/bafangEncry`
  (JNI to `libnative-lib.so`),
- strings in the `.so`: `AES`, `ECB`,
- measurement (`tools/entropy_check.py`): lengths are exclusively multiples of
  16; blocks repeat heavily (TX: 62 unique out of 5307) — an ECB signature, not
  CBC/CTR.

Two keys:
- **fixed** (`bafangDecry(., 1)`) — baked into `libnative-lib.so`, **assembled
  at runtime** (it does not sit as 16 contiguous bytes — brute-forcing windows
  of the `.so` did not find it). Used on the CONTROL channel and before the
  handshake.
- **dynamic** (`bafangDecry(., 0)`, `setDynamicKey`) — established in the
  handshake, used on data channels.

## Handshake — fully reconstructed from code

CONTROL channel (`0x0017`), always the fixed key:

1. Phone → bike: `[01, 44, 33, 11, 11]` (cmd `CAN_RAND1`, `dyncRand1`).
2. Bike → phone: response `b2=2`, giving 4 random bytes (offset 1) + 6 bytes
   (offset 5).
3. Phone builds the **dynamic key** (16 B) by interleaving:
   ```
   for i in 0..3:
     dyncRand[3i]   = dyncRand1[i]   # 44 33 11 11
     dyncRand[3i+1] = resp[1+i]
     dyncRand[3i+2] = resp[5+i]
   dyncRand[12..15] = 55 AA resp[9] resp[10]
   ```
4. `setDynamicKey(dyncRand)` → data now flows encrypted with the dynamic key.
5. Phone → bike: `[08]` (confirmation); bike `b2=9` = READY.

Conclusion: **with the fixed key, everything decrypts** — because the bike's
response from step 2 is in the log (encrypted with the fixed key), and the
dynamic key is computed from it.

## CAN frame after decryption

5-byte header, `byte[4]` = DLC (0–8), then data; the whole thing is padded to
a multiple of 16. Commands start with `aN = 0x13`.

Meanings (from `BafangCanConst.java`) — among others:
`APPSetPASLevel=137`, `APPSetHeadLight=163`, `APPSetBackLight=168`,
`APPController_PowerOnOff=176`, `APPController_AuthPIN=165`,
telemetry `EBoxInf.` (speed, current, cadence, battery, BMS, errors).

The actual PAS + lights command (from code, before encryption):
`{aN, CAN_SET_NAME(16), 109, 0, 4, (sport_eco<<4)|pas_num,
  PAS_NUM_CUR[pas_level], headlight_onoff, cls_single_mile}`

## What this means for the app

The encryption layer must be handled. The simplest and fully legal approach
(interoperability): **use the original `libnative-lib.so`** — it exports
`Java_com_pairlink_lib_NativeHelper_*`, weighs 17 KB; just keep the
`com.pairlink.lib.NativeHelper` class with five `native` methods and load the
`.so`.

Alternative (pure reimplementation of crypto) requires recovering the key from
ARM64 code — a lot of work without real advantage. (Later update: the fixed
key was recovered as `bafangOTAcontrol`, and `NativeHelper` now uses pure Java
AES — which also enables 32-bit Wear OS.)

---

# VERIFIED end-to-end (on a phone, against a real log)

The whole path was confirmed on a Pixel 9 Pro XL using the original `.so`,
replaying an 8-minute ride log (10,360 RX frames):

- **the `.so` library works outside the original app** (roundtrip self-test),
- **handshake**: fixed-decrypt CONTROL → response `02 .` → dynamic key,
- **13,642 CAN frames** decrypted, **6806** recognized telemetry frames,
- real readings: **speed up to 20.9 km/h**, **battery 85%**, **voltage up to 40.4 V**.

## Two fixes that turned out to be crucial

1. **`dyncRand1` is randomized per session, not fixed.** The app generates 4
   random bytes, sends them in the hello command (`01 xx xx xx xx` on CONTROL),
   and builds the dynamic key from those same bytes. The log shows different
   seeds (`43 6b 6f 0f`, `d1 d4 43 46`…). The key must be built from the seed
   that actually went out in hello. Live, we send our own seed and build from it
   — the bike receives it in hello and computes the same key.

2. **Data channels: `bafangDecryNoPadding` / `bafangEncryNoPadding`.** The padded
   variant (`bafangDecry`) tries to strip PKCS and returns `null`, because
   telemetry is a stream of CAN frames zero-padded to the block size, not PKCS.
   The handshake (CONTROL) uses the padded variant. `setDynamicKey` is called
   before every data-channel operation, like the original.

## Verified telemetry frame (examples from the log)

```
02 98 32 01 08 00 00 00 00 c1 0f 3a 28   speed/current/voltage (sub 0x01)
02 98 32 00 08 55 .                       battery 0x55=85% (sub 0x00)
02 98 32 06 01 15                          assist level (sub 0x06)
```
node=0x02, [1]=0x98, [2]=cmd=0x32, [3]=sub, [4]=DLC, [5..]=data.
Voltage: `d4|d5<<8` × 0.01 → `0x0fc1` = 40.33 V.

---

# Telemetry and BMS fields — verified against the log (v1.3)

Frame: `[node, b1, cmd, sub, DLC, d0..d7]`; group = `cmd<<8 | sub`. Node
`0x02` = controller, `0x04` = battery (BMS), `0x13` = app (command echo).
Offsets transcribed from `PlBleService.update_value` (`numArr[5]` = d0).

| Group | Field | Bytes | Scaling | Example from log |
|---|---|---|---|---|
| `0x3200` | battery % | d0 | - | `55` → 85% |
| | trip distance | d1,d2 | ×0.01 km | |
| | cadence | d3 | rpm | |
| | torque | d4,d5 | mV | |
| | **range (controller)** | d6,d7 | ×0.01 km | `a8 16` → 58 km (45/58/83 depending on PAS) |
| `0x3201` | speed | d0,d1 | ×0.01 km/h | |
| | current | d2,d3 | ×0.01 A | |
| | voltage | d4,d5 | ×0.01 V | `c1 0f` → 40.33 V |
| | controller / motor temp | d6 / d7 | °C | |
| `0x3203` | speed limit | d0,d1 | ×0.01 km/h | `c4 09` → 25 km/h |
| | wheel diameter | d2,d3 | inch (bits) | 20" |
| | wheel circumference | d4,d5 | mm | `35 06` → 1589 mm |
| `0x3206` | PAS level (raw) | d0 | PAS_NUM table | |
| `0x320c` | number of PAS levels | d0 | | `05` |
| `0x3400` | full (learned) capacity | d0,d1 | mAh | `e3 28` → 10,467 |
| | remaining capacity | d2,d3 | mAh | `f5 22` → 8,949 |
| | relative % / absolute % | d4 / d5 | % | 85 / 85 |
| | **SOH (health)** | d6 | % | `64` → 100% |
| `0x3401` | BMS current | d0,d1 | int16 ×0.01 A | `fb ff` → -0.05 A |
| | BMS voltage | d2,d3 | ×0.01 V | `dd 0f` → 40.61 V |
| | BMS temperature | d4 | value − 40 °C | `3a` → 18 °C |
| `0x6400` | series / parallel cells | d0 / d1 | | 10 / 5 (10S5P) |
| | design capacity | d2,d3 | mAh | `10 27` → 10,000 |
| `0x6401` | cycle counter | d0,d1 | | 18 |
| `0x6402.` | cell voltages 1–4, 5–8, … | pairs | mV | `de 0f` → 4.062 V |
| `0x0000.03` | controller model/serial | ASCII | | `CR S10R.250.FC 3.0`, *(serial redacted)* |

The full map of all field names (over 100) is in the original `can_info` table
of `PlBleService.can_info` (line 578) — each entry is `(id, "0xGGSSII name")`.

The on-screen gauge uses `remaining capacity / learned capacity` from the BMS,
rounded to percent. When those capacities are invalid, it uses the BMS relative
percentage, and only then the controller percentage (`0x3200`). The controller
percentage can be inaccurate; if the BMS itself reports a wrong remaining
capacity, a ride log is needed to verify readings against voltage/current — it
cannot be reliably corrected with a fixed curve.

## Range — two sources

1. **Controller** (`0x3200` d6d7) — a simple stepped estimate by assist level;
   this is the number the original app showed.
2. **By ride** (`RangeEstimator`) — real consumption in Wh/km (power = U×I
   integrated over time, distance from speed; EWMA every 100 m) divides the
   remaining energy `bmsRemainMah × 3.6 V × series_cells`. Remaining BMS
   capacity is based on learned capacity, so the estimate naturally accounts
   for cell aging. Shown after riding ≥ 0.3 km. Since v2.14 consumption is
   also learned separately per assist level.

## Findings from the first live session (v1.5/v1.6)

- Connection + handshake + telemetry **work live** (battery 85%, 40.4 V, SOH
  100%, 19 °C, 10.5 Ah). Pairing/PIN is not needed to connect (0 SMP packets in
  the original's log).
- **Range `0xFFFF` = no estimate** — the controller sends this while stationary
  right after power-on (the app showed "655 km"). Treat as "-".
- GATT queue: an operation must not enqueue another one "inside itself" without
  its own completion — otherwise the handshake hangs on hello (the v1.3 bug).
- The bike initiates MTU exchange itself (247); the app still requests 247
  before service discovery, with a fallback after 2.5 s.
