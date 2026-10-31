# Co wiadomo o protokole — ustalenia z dekompilacji

Źródło: `com.gpstuner.hnf` wersja `1.2.24993.28942.24588`, APK zdjęty z Pixela 9 Pro XL
(Android 16). Podpis zweryfikowany: `O=GPS Tuner Systems`, schematy v2+v3,
`SourceStamp: true` (znacznik Google Play) — kopia autentyczna.

## Typ aplikacji

Natywny Android (Java/Kotlin). **Żadnego Unity ani Fluttera.** Logika siedzi w
`classes.dex` (22 MB w trzech plikach), w całości dekompilowalna. Jedyna duża
biblioteka natywna to `libMapViewerDll.so` (11,6 MB) — renderer map, bez
związku z Bluetoothem. `libnative-lib.so` ma 20 KB, czyli nie mieści protokołu.

To ważne: pierwotne ryzyko, że ramkowanie pakietów jest schowane w kodzie
natywnym i nie do odczytania, **nie zmaterializowało się**.

Biblioteka BLE: `no.nordicsemi.android.ble` (Nordic Android BLE Library).

## Aplikacja obsługuje wiele napędów naraz

To nie jest klient jednego roweru. W kodzie jest dziewięć rodzin protokołów:

| Menedżer | Rozmiar | System napędowy |
|---|---:|---|
| `GPSTProtocolDataManager` | 29,1 kB | własny protokół GPS Tuner (parasol dla wielu marek) |
| `AlexandriaDataManager` | 22,2 kB | Alexandria |
| `TranzXDataManager` | 18,0 kB | TranzX (JD Components) |
| `LoupDataManager` | 14,2 kB | Marquardt Loup |
| `ContiAC01_AC02DataManager` | 13,9 kB | Continental AC01/AC02 |
| `BafangDataManager` | 10,3 kB | Bafang |
| `SigmaDataManager` | 9,2 kB | Sigma |
| `GPSTProtocolRawDataManager` | 4,7 kB | surowy wariant GPST |
| `AnandaDataManager` | 3,7 kB | Ananda |
| `BafangSDKDataManager` | 1,5 kB | Bafang przez SDK |
| `BroseSDKDataManager` | 1,5 kB | Brose przez SDK |

Ścieżka: `sources/com/gpstuner/mapviewer/androidbase/bluetooth/data/ebike/`

Producenci wpisali sobie nazwy wprost w bajty UUID-ów — widać to po
odwróceniu kolejności bajtów (`tools/uuid_families.py`): `MarquardtLouBT`,
`Continental`, `Teasi Core`, `SHIMANO_BLE`. Największa rodzina to
`da1a15xx…1axx-d532-4285-be94-b07a3e11a098` (52 UUID-y) plus siostrzana
`…-af00-40c6-bcda-e093af5a45db` (29), obie używane przez TranzX i GPST.

## Jak aplikacja rozpoznaje rower

`DeviceType.create(BluetoothDevice, List<BLEGAPPRawInfo>, List<ParcelUuid>)`
w `enums/DeviceType.java:102`. Kolejność sprawdzania:

1. **po nazwie urządzenia** — `CEBS` → Continental (wariant z danych producenta:
   `01ac` = AC01, `02ac` = AC02), `TEASI CORE`, `INspider`/`INpower` → czujnik Rotor
2. **po danych producenta w reklamie** — Bafang (`5000401f`), Marquardt Loup
3. **po rozgłaszanych UUID-ach usług**:
   - **TranzX** — nazwa dokładnie `E-BIKE` + usługa `0000180a` (Device Information)
   - **GPST** — dowolny UUID usługi zaczynający się od `000080`
   - dalej Ananda, Sigma, Alexandria, Limotec

## Tablica kodów producenta (ścieżka GPST)

Gdy rower rozgłasza UUID `000080…`, konkretna marka wynika z kodu producenta
wyciętego z tego UUID-a (`DeviceType.create(String)`, `DeviceType.java:201`):

| kod | marka | kod | marka |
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

## Czego jeszcze nie wiadomo

**Którego z tych systemów używa INSYNC InPocket 1.0 PRO.** Tego nie da się
wyczytać z kodu, bo aplikacja nie ma listy marek zaszytej na stałe —
`BTSettingsRangerBase.getKnownDevices()` czyta sparowane urządzenia z
SharedPreferences, czyli rozpoznanie następuje dopiero przy skanowaniu.

Dobra wiadomość: **do samego rozpoznania wystarczy jedno skanowanie BLE przy
włączonym rowerze.** Nie trzeba do tego jazdy ani nawet łączenia się —
wystarczy odczytać nazwę urządzenia i rozgłaszane UUID-y usług, a tablica
powyżej od razu daje odpowiedź. Pełny zapis jazdy jest potrzebny dopiero do
odtworzenia znaczenia poszczególnych bajtów.

## Kolejny krok

1. **Rozpoznanie** (2 minuty przy rowerze): nazwa urządzenia + UUID-y usług
2. **Pełny zrzut** (jedna sesja): znaczenie bajtów — prędkość, bateria,
   poziom wspomagania, komendy sterujące

Oba da się zrobić za jednym podejściem: włączony log HCI + sesja z aplikacją
INSYNC, potem `tools/pull_from_phone.ps1` i `tools/snoop_decode.py`.

---

# AKTUALIZACJA — twój rower rozpoznany (z prawdziwego logu)

Log: 8 minut, 15 797 ramek ATT (10 366 powiadomień + 5 313 komend).
Rozpoznanie **nie z reklamy** (Pixel maskuje adresy i reklamy w tym zrzucie),
lecz z tablicy GATT po połączeniu — jednoznacznie.

## Napęd: Bafang CAN, mostek PairLink przez BLE

Usługa własna `49d554a6-76b1-11e9-8f9e-2a86e4085a59` należy do
`com.pairlink.lib.PlBleService`. To nie prosty protokół szeregowy — to
**magistrala CAN roweru tunelowana przez BLE**. Charakterystyki:

| uchwyt | UUID (…-76b1-11e9-…) | rola | ruch w logu |
|---|---|---|---|
| `0x0010` | `49d5571c` | CAN TX (telefon→rower) | 5307 |
| `0x0012` | `49d5571d` | CAN RX (rower→telefon) | 10360 |
| `0x0015` | `49d55ce4` | firmware (OTA) | — |
| `0x0017` | `49d55e56` | CONTROL / handshake | 12 |

Numer ramy podany przy parowaniu: *****REDACTED***** (prawdopodobnie AuthPIN —
`APPController_AuthPIN=165`; nie wchodzi do klucza szyfrowania).

## Transport jest szyfrowany: AES-128-ECB

Potwierdzone trzema drogami:
- kod: cały ruch przechodzi przez `NativeHelper.bafangDecry/bafangEncry`
  (JNI do `libnative-lib.so`),
- stringi w `.so`: `AES`, `ECB`,
- pomiar (`tools/entropy_check.py`): długości to wyłącznie wielokrotności 16;
  bloki masowo się powtarzają (TX: 62 unikalne na 5307) — sygnatura ECB,
  nie CBC/CTR.

Dwa klucze:
- **stały** (`bafangDecry(…, 1)`) — zaszyty w `libnative-lib.so`, **budowany
  w czasie działania** (nie leży jako ciągłe 16 bajtów — brute-force okien
  `.so` go nie znalazł). Używany na kanale CONTROL i przed handshake.
- **dynamiczny** (`bafangDecry(…, 0)`, `setDynamicKey`) — ustalany w
  handshake, używany na kanałach danych.

## Handshake — w pełni odtworzony z kodu

Kanał CONTROL (`0x0017`), zawsze klucz stały:

1. Telefon → rower: `[01, 44, 33, 11, 11]` (cmd `CAN_RAND1`, `dyncRand1`).
2. Rower → telefon: odpowiedź `b2=2`, dająca 4 bajty (offset 1) + 6 bajtów
   (offset 5) losowych.
3. Telefon buduje **klucz dynamiczny** (16 B) przeplotem:
   ```
   for i in 0..3:
     dyncRand[3i]   = dyncRand1[i]   # 44 33 11 11
     dyncRand[3i+1] = resp[1+i]
     dyncRand[3i+2] = resp[5+i]
   dyncRand[12..15] = 55 AA resp[9] resp[10]
   ```
4. `setDynamicKey(dyncRand)` → dane lecą kluczem dynamicznym.
5. Telefon → rower: `[08]` (potwierdzenie); rower `b2=9` = READY.

Wniosek: **mając klucz stały, odszyfrowuje się wszystko** — bo odpowiedź
roweru z kroku 2 jest w logu (szyfrowana kluczem stałym), a z niej liczy się
klucz dynamiczny.

## Ramka CAN po odszyfrowaniu

Nagłówek 5 bajtów, `bajt[4]` = DLC (0–8), potem dane; całość dopełniona do
wielokrotności 16. Komendy zaczynają się od `aN = 0x13`.

Znaczenia (z `BafangCanConst.java`) — m.in.:
`APPSetPASLevel=137`, `APPSetHeadLight=163`, `APPSetBackLight=168`,
`APPController_PowerOnOff=176`, `APPController_AuthPIN=165`,
telemetria `EBoxInf…` (prędkość, prąd, kadencja, bateria, BMS, błędy).

Konkretna komenda PAS+światła (z kodu, przed szyfrowaniem):
`{aN, CAN_SET_NAME(16), 109, 0, 4, (sport_eco<<4)|pas_num,
  PAS_NUM_CUR[pas_level], headlight_onoff, cls_single_mile}`

## Co to znaczy dla apki

Warstwę szyfrowania trzeba obsłużyć. Najprościej i w pełni legalnie
(interoperacyjność): **użyć oryginalnej `libnative-lib.so`** — eksportuje
`Java_com_pairlink_lib_NativeHelper_*`, waży 17 KB, wystarczy zachować klasę
`com.pairlink.lib.NativeHelper` z pięcioma metodami `native` i wczytać `.so`.
Alternatywa (czysta reimplementacja krypto) wymaga odzyskania klucza z kodu
ARM64 — dużo pracy, bez realnej przewagi.

---

# ZWERYFIKOWANE end-to-end (na telefonie, na prawdziwym logu)

Cała ścieżka potwierdzona na Pixelu 9 Pro XL przez oryginalną `.so`,
odtwarzając 8-minutowy log jazdy (10 360 ramek RX):

- **biblioteka `.so` działa poza oryginalną apką** (self-test roundtrip),
- **handshake**: fixed-decrypt CONTROL → odpowiedź `02 …` → klucz dynamiczny,
- **13 642 ramki CAN** rozszyfrowane, **6806** rozpoznanej telemetrii,
- odczyty realne: **prędkość do 20,9 km/h**, **bateria 85%**, **napięcie do 40,4 V**.

## Dwie poprawki, które okazały się kluczowe

1. **`dyncRand1` jest losowane per sesja, nie stałe.** Aplikacja generuje
   4 losowe bajty, wysyła je w komendzie hello (`01 xx xx xx xx` na CONTROL)
   i z tych samych bajtów buduje klucz dynamiczny. W logu widać różne ziarna
   (`43 6b 6f 0f`, `d1 d4 43 46`…). Klucz trzeba budować z ziarna, które
   faktycznie poszło w hello. Na żywo wysyłamy własne ziarno i z niego
   budujemy — rower dostaje je w hello i liczy ten sam klucz.

2. **Kanały danych: `bafangDecryNoPadding` / `bafangEncryNoPadding`.**
   Wariant z dopełnieniem (`bafangDecry`) próbuje zdjąć PKCS i zwraca `null`,
   bo telemetria to strumień ramek CAN dopełniony zerami, nie PKCS. Handshake
   (CONTROL) używa wariantu z dopełnieniem. `setDynamicKey` wołamy przed
   każdą operacją na kanale danych, jak oryginał.

## Zweryfikowana ramka telemetrii (przykłady z logu)

```
02 98 32 01 08 00 00 00 00 c1 0f 3a 28   prędkość/prąd/napięcie (sub 0x01)
02 98 32 00 08 55 …                       bateria 0x55=85% (sub 0x00)
02 98 32 06 01 15                          poziom wspomagania (sub 0x06)
```
node=0x02, [1]=0x98, [2]=cmd=0x32, [3]=sub, [4]=DLC, [5..]=dane.
Napięcie: `d4|d5<<8` × 0.01 → `0x0fc1` = 40,33 V.

---

# Pola telemetrii i BMS — zweryfikowane na logu (v1.3)

Ramka: `[node, b1, cmd, sub, DLC, d0..d7]`; grupa = `cmd<<8 | sub`. Węzeł
`0x02` = kontroler, `0x04` = bateria (BMS), `0x13` = aplikacja (echo komend).
Offsety przepisane z `PlBleService.update_value` (numArr[5] = d0).

| grupa | pole | bajty | skalowanie | przykład z logu |
|---|---|---|---|---|
| `0x3200` | bateria % | d0 | — | `55` → 85% |
| | przebieg | d1,d2 | ×0,01 km | |
| | kadencja | d3 | obr/min | |
| | moment | d4,d5 | mV | |
| | **zasięg (kontroler)** | d6,d7 | ×0,01 km | `a8 16` → 58 km (45/58/83 zależnie od PAS) |
| `0x3201` | prędkość | d0,d1 | ×0,01 km/h | |
| | prąd | d2,d3 | ×0,01 A | |
| | napięcie | d4,d5 | ×0,01 V | `c1 0f` → 40,33 V |
| | temp. kontrolera / silnika | d6 / d7 | °C | |
| `0x3203` | limit prędkości | d0,d1 | ×0,01 km/h | `c4 09` → 25 km/h |
| | średnica koła | d2,d3 | cal (bity) | 20" |
| | obwód koła | d4,d5 | mm | `35 06` → 1589 mm |
| `0x3206` | poziom PAS (surowy) | d0 | tablica PAS_NUM | |
| `0x320c` | liczba poziomów PAS | d0 | | `05` |
| `0x3400` | pojemność pełna (wyuczona) | d0,d1 | mAh | `e3 28` → 10 467 |
| | pojemność pozostała | d2,d3 | mAh | `f5 22` → 8 949 |
| | % względny / % bezwzgl. | d4 / d5 | % | 85 / 85 |
| | **SOH (zdrowie)** | d6 | % | `64` → 100% |
| `0x3401` | prąd BMS | d0,d1 | int16 ×0,01 A | `fb ff` → −0,05 A |
| | napięcie BMS | d2,d3 | ×0,01 V | `dd 0f` → 40,61 V |
| | temperatura BMS | d4 | −40 °C | `3a` → 18 °C |
| `0x6400` | ogniw w szeregu / równolegle | d0 / d1 | | 10 / 5 (10S5P) |
| | pojemność projektowa | d2,d3 | mAh | `10 27` → 10 000 |
| `0x6401` | licznik cykli | d0,d1 | | 18 |
| `0x6402…` | napięcia ogniw 1–4, 5–8, … | pary | mV | `de 0f` → 4,062 V |
| `0x0000…03` | model/serial kontrolera | ASCII | | `CR S10R.250.FC 3.0`, `***REDACTED***` |

Pełna mapa nazw wszystkich pól (ponad 100) jest w oryginale w tablicy
`PlBleService.can_info` (linia 578) — każdy wpis to `(id, "0xGGSSII nazwa")`.

Wskaźnik na ekranie używa `pozostała pojemność / pojemność wyuczona` z BMS,
zaokrąglone do procentów. Gdy pojemności są nieprawidłowe, używa względnego
procentu BMS, a dopiero potem procentu kontrolera (`0x3200`). Kontrolerowy
procent może być niedokładny; jeśli sam BMS raportuje błędną pozostałą
pojemność, potrzebny jest log z jazdy, by zweryfikować wskazania względem
napięcia/prądu — nie da się wiarygodnie skorygować tego stałą krzywą.

## Zasięg — dwa źródła

1. **Kontroler** (`0x3200` d6d7) — prosty szacunek skokowy wg poziomu
   wspomagania; to liczba, którą pokazywała oryginalna apka.
2. **Wg jazdy** (`RangeEstimator`) — realne zużycie Wh/km (moc = U·I
   całkowana po czasie, dystans z prędkości; EWMA co 100 m) dzieli
   pozostałą energię `bmsRemainMah × 3,6 V × ogniw_w_szeregu`. Pozostała
   pojemność z BMS bazuje na pojemności wyuczonej, więc szacunek naturalnie
   uwzględnia starzenie ogniw. Pokazywany po przejechaniu ≥ 0,3 km.

## Ustalenia z pierwszej sesji na żywo (v1.5/v1.6)

- Połączenie + handshake + telemetria **działają na żywo** (bateria 85%,
  40,4 V, SOH 100%, 19 °C, 10,5 Ah). Parowanie/PIN nie są potrzebne do
  połączenia (w logu oryginału 0 pakietów SMP).
- **Zasięg `0xFFFF` = brak szacunku** — kontroler wysyła to na postoju tuż po
  włączeniu (w apce pokazywało się „655 km"). Traktować jako „—".
- Kolejka GATT: operacja nie może kolejkować kolejnej „wewnątrz siebie" bez
  własnego zakończenia — inaczej handshake zawisa na hello (błąd v1.3).
- Rower sam inicjuje wymianę MTU (247); apka i tak prosi o 247 przed
  odkryciem usług, z awaryjnym przejściem po 2,5 s.
