# InSync Rower — własny klient BLE

Własna aplikacja Android do łączenia się po Bluetooth z rowerem **INSYNC
InPocket 1.0 PRO**, w miejsce psującej się i pozbawionej wsparcia
`com.gpstuner.hnf` (INSYNC Bike).

<img src="docs/kokpit.png" alt="Kokpit" width="300" />

Gotowy APK do pobrania: **[Releases](https://github.com/Ironship/insync-rower/releases)**.

## Status

| element | stan |
|---|---|
| analiza protokołu | **gotowe** — pełny opis w [docs/PROTOKOL.md](docs/PROTOKOL.md) |
| aplikacja Android | **v2.0** — UI w Jetpack Compose + Material 3 (dynamiczny kolor systemu), 25 testów przechodzi |
| łączenie + handshake szyfrowania | **potwierdzone na żywo** |
| kokpit: prędkość, bateria, napięcie, moc | **potwierdzone na żywo** |
| zasięg (kontroler) + „wg jazdy" (BMS × Wh/km) | zaimplementowane; „wg jazdy" czeka na przejażdżkę |
| BMS: zdrowie, cykle, temperatura, pojemność | **potwierdzone na żywo** |
| sterowanie: wspomaganie + światła | **potwierdzone na żywo** |
| sesja w tle (usługa pierwszoplanowa, auto-reconnect) | zaimplementowane w v1.7 |

Aplikacja jest używana z prawdziwym rowerem. Podgląd surowych ramek jest w
zwijanej sekcji „Diagnostyka" na dole ekranu.

Połączeniem zarządza usługa pierwszoplanowa (`BikeService`), więc sesja
przeżywa zablokowanie ekranu — w pasku powiadomień jest stały wpis z
prędkością, baterią i zasięgiem oraz przyciskiem „Rozłącz". Po utracie łącza
apka łączy się ponownie sama.

## Rower: Bafang CAN przez mostek PairLink

Ustalone z dekompilacji oryginalnej aplikacji **i** 8-minutowego zapisu
prawdziwej sesji. Rower ma napęd Bafang z magistralą CAN tunelowaną przez BLE
(biblioteka `com.pairlink.lib`). Transport jest szyfrowany **AES-128-ECB** z
kluczem stałym (handshake) i dynamicznym (dane). Pełne szczegóły — usługi,
charakterystyki, handshake, rejestr komend, skalowania — w
[docs/PROTOKOL.md](docs/PROTOKOL.md).

### Biblioteka natywna

Szyfrowanie realizuje `app/src/main/jniLibs/arm64-v8a/libnative-lib.so` (17 KB)
— **oryginalna** biblioteka z aplikacji INSYNC, użyta bez zmian przez jej
publiczny interfejs JNI (`com.pairlink.lib.NativeHelper`). To najczystsza i
zgodna droga: klucz jest budowany w tej bibliotece, a jej ponowne użycie do
połączenia z własnym rowerem mieści się w dozwolonym użytku dla
interoperacyjności (art. 75 ust. 2 pkt 3 pr. aut.). Aplikacja przy starcie
robi self-test tej biblioteki i wypisuje wynik w podglądzie.

## Budowanie

Wymaga tylko Android SDK (platform 36, build-tools 35) i JDK 17 — wszystko
przez wrapper Gradle:

```bash
./gradlew assembleDebug
```

Wynik: `app/build/outputs/apk/debug/app-debug.apk`.

Testy logiki protokołu (kolejność bajtów, klucz dynamiczny, skalowania):

```bash
./gradlew testDebugUnitTest
```

## Instalacja

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Aplikacja poprosi o uprawnienia Bluetooth. „Szukaj roweru" → wybierz rower z
listy → połączenie i handshake dzieją się same.

Można też jednym poleceniem poczekać na telefon, zainstalować, wgrać log
testowy i zebrać wynik weryfikacji:

```bash
bash tools/deploy.sh
```

## Weryfikacja protokołu bez jazdy

Apka potrafi odtworzyć całą sesję z zapisanego logu — przez tę samą
bibliotekę `.so`, którą użyłaby na żywo. To sprawdza handshake, klucz
dynamiczny i parser telemetrii na prawdziwych danych, bez wsiadania na rower.

1. Wyeksportuj ramki z logu:
   `python tools/snoop_decode.py capture/btsnoop_hci.log --csv capture/frames.csv`
2. Wgraj na telefon:
   `adb push capture/frames.csv /sdcard/Android/data/pl.oleg.insync/files/frames.csv`
3. W apce: „Test protokołu na zapisanym logu" (albo uruchom apkę — zrobi to
   automatycznie, jeśli plik jest). Wynik: czy `.so` działa, czy zbudowano
   klucz dynamiczny, ile ramek CAN rozpoznano, zakresy prędkości/baterii.

Wynik trafia też do logcat pod tagiem `INSYNC` (`adb logcat -s INSYNC:I`).

## Struktura

```
app/src/main/
  java/com/pairlink/lib/NativeHelper.java   most JNI do oryginalnej .so
  java/pl/oleg/insync/
    BafangProtocol.kt                        framing, handshake, parser, komendy
    BikeConnection.kt                        BLE GATT + kolejka + szyfrowanie
    BikeService.kt                           usługa pierwszoplanowa, auto-reconnect
    RangeEstimator.kt                        zasięg „wg jazdy" (Wh/km × BMS)
    MainActivity.kt                          skan, uprawnienia, spięcie z usługą
    UiState.kt                               obserwowalny stan ekranu
    ui/CockpitScreen.kt                      kokpit — Compose + Material 3
    ui/Theme.kt                              dynamiczny kolor (Material You)
  jniLibs/arm64-v8a/libnative-lib.so         oryginalna biblioteka szyfrująca
app/src/test/                                testy logiki protokołu
docs/PROTOKOL.md                             pełna analiza protokołu
tools/                                       narzędzia analizy (dekoder logu itd.)
```

Katalogi `decompiled/` i `capture/` (zdekompilowana oryginalna apka, pobrane
APK-i, prywatny log jazdy) są celowo poza repozytorium — patrz `.gitignore`.

## Bezpieczeństwo

Sterownik roweru to nie zabawka. Aplikacja wysyła **wyłącznie komendy
zaobserwowane w oryginalnej aplikacji i zrozumiane** (poziom wspomagania,
światła) — żadnego zgadywania ani fuzzowania kontrolera. Odczyt telemetrii
jest nieszkodliwy.
