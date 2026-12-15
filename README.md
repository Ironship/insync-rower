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
| aplikacja Android | **v2.14** — UI w Jetpack Compose + Material 3 (dynamiczny kolor systemu) |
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

Po ubiciu procesu przez system Android odtwarza polecenie połączenia wraz
z adresem (`START_REDELIVER_INTENT`). „Rozłącz" zatrzymuje sesję i jej
odtwarzanie. Nie obejmuje to wymuszonego zatrzymania aplikacji ani restartu
urządzenia. Po odebraniu zgody Bluetooth trzeba przyznać ją ponownie w apce.
Próba połączenia bez stanu READY jest zamykana po 20 s (handshake po 8 s)
i ponawiana przez usługę. Komendy sterujące są wysyłane tylko w stanie READY.
Kokpit blokuje sterowanie bez połączenia i pokazuje „—" zamiast prędkości
bez odczytu. Podczas reconnectu można zatrzymać sesję przyciskiem „Rozłącz".
Poziomy wspomagania na telefonie można przewijać poziomo na wąskim ekranie.
Poziom wspomagania jest odczytywany z telemetrii `0x3206`, a liczba poziomów
z `0x320c` (do tego odczytu przyjmujemy 5 dla InPocket). Sterowanie czeka na
rozpoznany poziom PAS — samo połączenie nie ustawia wspomagania na 0 ani 3.

## Mapa zasięgu offline

Dolna nawigacja ma zakładkę **Mapa**. Pokazuje ona pozycję użytkownika (kropka z
poświatą), wpisany adres startowy oraz zasięg roweru jako obszar osiągalny po
drogach z uwzględnieniem wysokości terenu. Zasięg jest dzielony na strefy według
poziomu wspomagania: najdłuższa strefa (poziom 1) ma zielony obrys, kolejne
zmieniają kolor przez limonkowy, żółty i pomarańczowy aż po czerwony obrys
poziomu 5. Aktywny poziom wspomagania z kokpitu jest wyróżniony grubszym
obrysem i mocniejszym wypełnieniem; strefy kurczą się wraz ze spadkiem baterii
(BMS, a bez danych BMS procent z kontrolera liczony od wyuczonej pojemności pakietu).

Mapa i routing są offline. Region w promieniu ok. 9–25 km wokół potrzebnego
miejsca (zależnie od szacowanego zasięgu) pobiera się automatycznie, gdy mapa
jest potrzebna: drogi z OpenStreetMap (Overpass), wysokości z AWS Terrain Tiles
(Terrarium), kafle wektorowe OpenFreeMap oraz styl MapLibre. Zapisany styl i kafle
odświeżają się automatycznie, gdy pakiet ma ponad 7 dni. Gdy wybierzesz inny
punkt startowy (GPS lub adres) albo wyjedziesz poza pobrany region, aplikacja
sama dociągnie nowy region; podczas pobierania poprzednia mapa pozostaje widoczna.
Po pobraniu mapa, pozycja GPS i przeliczanie zasięgu
działają bez internetu; przycisk ponowienia pojawia się tylko po błędzie pobierania.

U góry zakładki można wpisać adres (wyszukiwanie przez Nominatim / OpenStreetMap,
wymaga internetu) i wybrać go jako punkt startowy — mapa pobierze region wokół
niego i policzy zasięg od tego miejsca. Przycisk „Wróć do GPS” przełącza z
powrotem na bieżącą lokalizację.

Model energii: wyuczone z jazdy `Wh/km` (albo 9 Wh/km, dopóki brak danych) plus
koszt podjazdów ok. 38 Wh na 100 m (masa rowerzysty z rowerem ok. 100 kg,
sprawność 0,72, bez rekuperacji) i rezerwa 10% energii. Poziomy wspomagania mają
przybliżone mnożniki zużycia 0,55 / 0,72 / 0,92 / 1,18 / 1,50 względem modelu
bazowego; gdy poziom wspomagania był już używany w jeździe, mnożnik zastępuje
wyuczone dla niego zużycie Wh/km. Obszar liczony jest jako Dijkstra po grafie dróg
z limitem energii, a poligony stref powstają z maski osiągalnych dróg (siatka
160 m + wygładzanie); powierzchnie km² liczone są z powstałych poligonów.

## Rower: Bafang CAN przez mostek PairLink

Ustalone z dekompilacji oryginalnej aplikacji **i** 8-minutowego zapisu
prawdziwej sesji. Rower ma napęd Bafang z magistralą CAN tunelowaną przez BLE
(biblioteka `com.pairlink.lib`). Transport jest szyfrowany **AES-128-ECB** z
kluczem stałym (handshake) i dynamicznym (dane). Pełne szczegóły — usługi,
charakterystyki, handshake, rejestr komend, skalowania — w
[docs/PROTOKOL.md](docs/PROTOKOL.md).

### Co wiadomo o samym rowerze

Wszystko poniżej rower nadaje sam po magistrali CAN — odczytane z 8‑minutowego
logu jazdy (`tools/snoop_decode.py`, potem odszyfrowane kluczem sesji).

**Sterownik silnika** przedstawia się jako `CR S10R.250.FC 3.0`, nr seryjny
`***REDACTED***` — sterownik Bafang serii „S" do silnika w piaście, **250 W**, wersja
3.0. Sam silnik nie ma węzła na magistrali, więc jego kodu modelu w logu nie
ma; to **tylny silnik w piaście Bafang** w systemie **36 V**.

**Akumulator** (dane BMS, węzeł `0x04`):

| parametr | wartość |
|---|---|
| układ ogniw | **10S5P** — 10 w szeregu × 5 równolegle = 50 ogniw |
| napięcie | nominalnie 36 V (10 × 3,6 V), pełny ~42 V |
| pojemność projektowa | **10 000 mAh ≈ 360 Wh** |
| pojemność wyuczona | 10 467 mAh (pakiet w pełni sprawny) |
| zdrowie (SOH) / cykle | **100 % / 18 cykli** |
| odczyt przy 85 % | 40,6 V pakietu, ogniwa po ~4,06 V, 18–19 °C |
| ogniwa | ~2000 mAh na sztukę → niemal na pewno format 18650 |

**Pozostałe:** limit prędkości **25 km/h**, **5 poziomów** wspomagania, koła
**20"** (obwód 1589 mm — zgodne ze składakiem „InPocket").

### Zgodność z innymi rowerami

Aplikacja mówi jednym protokołem: **Bafang CAN przez mostek Bluetooth
PairLink**. Zadziała z innymi rowerami tej rodziny — takimi, które rozgłaszają
tę samą usługę BLE (`49d554a6-…`; lista skanowania oznacza je jako „ROWER").
Klucz szyfrowania w bibliotece jest wspólny dla wszystkich modułów PairLink,
więc handshake przechodzi z każdym z nich. Niektóre rowery mogą wymagać PIN‑u
(numeru ramy) przed przyjęciem komend — ten egzemplarz tego nie egzekwuje
dla wspomagania i świateł.

**Nie zadziała z:** Bosch, Shimano STEPS, Yamaha, Brose, TranzX, Ananda ani
ze starszymi Bafangami na UART (BBS01/02/HD). Oryginalna apka obsługiwała
dziewięć rodzin protokołów; tu zaimplementowana jest jedna.

**Uwaga o bezpieczeństwie:** ten sam mechanizm oznacza, że każdy z tą (albo
oryginalną) aplikacją może połączyć się z włączonym rowerem w zasięgu — nie
ma parowania, a klucz jest wspólny. Nie da się tak uruchomić silnika bez
pedałowania ani ukraść roweru, ale da się przełączyć poziom wspomagania lub
światła. Oryginalna apka ma blokadę z PIN‑em (`APPController_SetPIN`);
ta aplikacja jej nie używa.

### Szyfrowanie

Oba kanały to zwykły **AES‑128‑ECB**: kanał CONTROL (handshake) kluczem
stałym z dopełnieniem PKCS#7, kanały danych kluczem dynamicznym z handshake i
dopełnieniem zerami. Aplikacja liczy to standardowym AES z `javax.crypto`
(`com.pairlink.lib.NativeHelper`) — **bez żadnego kodu natywnego**, więc
działa na każdej architekturze, także na 32‑bitowym Wear OS.

Wcześniej używana była oryginalna biblioteka natywna z aplikacji INSYNC.
Zastąpiła ją czysta Java po odtworzeniu klucza stałego z jej kodu
(interoperacyjność z własnym rowerem, art. 75 ust. 2 pkt 3 pr. aut.).
Zgodność bit w bit sprawdza `CryptoTest` na ramkach z prawdziwego logu jazdy.

## Zegarek (Pixel Watch 3, Wear OS)

> **Stan:** instaluje się i działa na Pixel Watch 3 (Wear OS, Android 16).
> Zegarek pracuje w trybie 32‑bitowym (`armeabi-v7a`) — dlatego szyfrowanie
> jest w czystej Javie, bez biblioteki natywnej. Wersja aplikacji: **1.8**.
> Połączenie z rowerem z zegarka czeka na pierwszy test na żywo.

Osobna apka `wear` — ten sam rdzeń (protokół, szyfrowanie, usługa w tle), własny
ekran w Wear Compose. **Samodzielna:** zegarek łączy się z rowerem bez telefonu
(rower przyjmuje jednego klienta naraz — albo zegarek, albo telefon).

- prędkość, bateria %, zasięg, poziom wspomagania,
- **koronka zmienia poziom** wspomagania, przycisk przełącza światła, „Rozłącz",
- lista rowerów do wyboru po skanowaniu.

### Instalacja na zegarku (bez Sklepu Play)

1. Na zegarku: **Ustawienia → System → Informacje → Wersje** — stuknij 7× w
   *Numer kompilacji* (odblokuje *Opcje programisty*).
2. **Ustawienia → Opcje programisty → Debugowanie ADB** = wł. oraz
   **Debugowanie bezprzewodowe** = wł. (zegarek i komputer w tej samej sieci Wi‑Fi).
3. W *Debugowaniu bezprzewodowym* wybierz **Sparuj nowe urządzenie** — zegarek
   pokaże kod i adres `IP:PORT`.
4. Na komputerze:
   ```bash
   adb pair IP:PORT_PAROWANIA        # wpisz kod z zegarka
   adb connect IP:PORT               # port z głównego ekranu Debugowania bezprzewodowego
   adb -s IP:PORT install -r wear/build/outputs/apk/release/wear-release.apk
   ```
5. Apka „InSync Rower" pojawi się na liście aplikacji zegarka. Przy pierwszym
   „Szukaj roweru" zegarek zapyta o uprawnienie do urządzeń w pobliżu
   (Android 12+) albo lokalizacji (Android 11; wymagane też włączenie
   lokalizacji systemowej do skanowania BLE).

`adb -s` jest potrzebne, gdy telefon też jest podpięty — inaczej adb nie wie,
na które urządzenie instalować.

## Budowanie

Wymaga tylko Android SDK (platform 36, build-tools 35) i JDK 17 — wszystko
przez wrapper Gradle:

```bash
./gradlew :app:assembleDebug      # telefon
./gradlew :wear:assembleDebug     # zegarek
```

Wyniki: `app/build/outputs/apk/debug/app-debug.apk`,
`wear/build/outputs/apk/debug/wear-debug.apk`.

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
implementację AES w Javie, której używa na żywo. To sprawdza handshake, klucz
dynamiczny i parser telemetrii na prawdziwych danych, bez wsiadania na rower.

1. Wyeksportuj ramki z logu:
   `python tools/snoop_decode.py capture/btsnoop_hci.log --csv capture/frames.csv`
2. Wgraj na telefon:
   `adb push capture/frames.csv /sdcard/Android/data/pl.oleg.insync/files/frames.csv`
3. W apce: „Test protokołu na zapisanym logu" (albo uruchom apkę — zrobi to
   automatycznie, jeśli plik jest). Wynik: czy szyfrowanie działa, czy zbudowano
   klucz dynamiczny, ile ramek CAN rozpoznano, zakresy prędkości/baterii.

Wynik trafia też do logcat pod tagiem `INSYNC` (`adb logcat -s INSYNC:I`).

## Struktura

```
core/   wspólny rdzeń (biblioteka Android)
  java/com/pairlink/lib/NativeHelper.java   szyfrowanie AES-128-ECB (javax.crypto)
  java/pl/oleg/insync/
    BafangProtocol.kt                        framing, handshake, parser, komendy
    BikeConnection.kt                        BLE GATT + kolejka + szyfrowanie
    BikeService.kt                           usługa pierwszoplanowa, auto-reconnect
    RangeEstimator.kt                        zasięg „wg jazdy" (Wh/km × BMS)
    UiState.kt                               obserwowalny stan ekranu
  src/test/                                  testy protokołu i szyfrowania
app/    telefon
  java/pl/oleg/insync/MainActivity.kt        skan, uprawnienia, spięcie z usługą
  java/pl/oleg/insync/ui/CockpitScreen.kt    kokpit — Compose + Material 3
  java/pl/oleg/insync/ui/Theme.kt            dynamiczny kolor (Material You)
wear/   zegarek (Wear OS)
  java/pl/oleg/insync/wear/WearActivity.kt   ekran zegarka — Wear Compose, koronka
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
