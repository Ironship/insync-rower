<#
    Zdejmuje z telefonu dwie rzeczy potrzebne do odtworzenia protokolu roweru:

      1. APK aplikacji INSYNC Bike (wraz ze splitami, jesli sa)
      2. log btsnoop_hci.log z prawdziwej rozmowy telefon <-> rower

    Nic nie instaluje i nic nie zmienia w telefonie poza wlaczeniem
    debugowania USB, ktore wlaczasz sam.

    Uzycie:
        .\pull_from_phone.ps1
        .\pull_from_phone.ps1 -Package com.gpstuner.hnf -OutDir ..\capture
#>

param(
    [string]$Package = "com.gpstuner.hnf",
    [string]$OutDir = "$PSScriptRoot\..\capture",
    [switch]$SkipBugreport
)

$ErrorActionPreference = "Stop"

$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { $adb = $cmd.Source } else { throw "Nie znaleziono adb.exe. Zainstaluj Android platform-tools." }
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$OutDir = (Resolve-Path $OutDir).Path

# adb pisze na stderr rzeczy zupelnie normalne ("daemon not running"),
# a przy ErrorActionPreference=Stop PowerShell robi z nich blad krytyczny.
# Ten helper trzyma stderr z dala od potoku i zwraca czyste stdout.
$script:AdbSerial = $null
function Invoke-Adb {
    $a = @()
    if ($script:AdbSerial) { $a += @('-s', $script:AdbSerial) }
    $a += $args
    $old = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $adb @a 2>$null
    } finally {
        $ErrorActionPreference = $old
        $global:LASTEXITCODE = $LASTEXITCODE
    }
}

Write-Host "`n[1/4] Szukam telefonu..." -ForegroundColor Cyan

# Demon adb czasem pamieta stan sprzed podlaczenia albo sprzed autoryzacji.
# Restart jest tani, a oszczedza mylacego "nie widze telefonu".
Invoke-Adb start-server | Out-Null

function Get-AdbDevices {
    # Kolumny sa rozdzielone tabulatorem: "<serial>\t<stan>"
    Invoke-Adb devices | Select-Object -Skip 1 | ForEach-Object {
        if ($_ -match '^(\S+)\s+(\S+)') {
            [pscustomobject]@{ Serial = $Matches[1]; State = $Matches[2] }
        }
    }
}

$all = @(Get-AdbDevices)
if (-not $all) {
    Invoke-Adb kill-server | Out-Null
    Invoke-Adb start-server | Out-Null
    Start-Sleep -Milliseconds 800
    $all = @(Get-AdbDevices)
}

$ready = @($all | Where-Object { $_.State -eq 'device' })
$unauth = @($all | Where-Object { $_.State -eq 'unauthorized' })
$offline = @($all | Where-Object { $_.State -eq 'offline' })

if ($unauth) {
    Write-Host @"

      Telefon jest podlaczony, ale NIEAUTORYZOWANY ($($unauth[0].Serial)).

      Spojrz na ekran telefonu - powinno byc okienko
      "Zezwolic na debugowanie USB?". Zaznacz "Zawsze zezwalaj"
      i potwierdz, potem uruchom skrypt ponownie.

      Jesli okienka nie ma: Opcje programisty > "Cofnij autoryzacje
      debugowania USB", odepnij i podepnij kabel.

"@ -ForegroundColor Yellow
    exit 1
}
if ($offline -and -not $ready) {
    Write-Host @"

      Telefon zglasza sie jako OFFLINE ($($offline[0].Serial)).
      Zwykle pomaga odpiecie i ponowne podpiecie kabla.

"@ -ForegroundColor Yellow
    exit 1
}
if (-not $ready) {
    Write-Host @"

Nie widze zadnego telefonu. Sprawdz po kolei:
  - kabel USB podlaczony (i obsluguje dane, nie tylko ladowanie)
  - Ustawienia > Informacje o telefonie > stuknij 7x w "Numer kompilacji"
  - Opcje programisty > Debugowanie USB = wlaczone
  - na telefonie potwierdz okienko "Zezwolic na debugowanie USB?"

"@ -ForegroundColor Yellow
    exit 1
}
if ($ready.Count -gt 1) {
    Write-Host "      Podlaczono kilka urzadzen; uzywam $($ready[0].Serial)" -ForegroundColor Yellow
}
$serial = $ready[0].Serial
$script:AdbSerial = $serial
$model = (Invoke-Adb shell getprop ro.product.model 2>$null).Trim()
$rel = (Invoke-Adb shell getprop ro.build.version.release 2>$null).Trim()
Write-Host "      OK: $serial  $model  (Android $rel)" -ForegroundColor Green

Write-Host "`n[2/4] Szukam zainstalowanej aplikacji $Package..." -ForegroundColor Cyan
$paths = Invoke-Adb shell pm path $Package 2>$null | ForEach-Object { ($_ -replace '^package:', '').Trim() } | Where-Object { $_ }
if (-not $paths) {
    Write-Host "      Nie znaleziono $Package na tym telefonie." -ForegroundColor Yellow
    Write-Host "      Lista podobnych pakietow:" -ForegroundColor Yellow
    Invoke-Adb shell pm list packages | Select-String -Pattern "gpstuner|insync|bike|ebike|hnf|fischer" | ForEach-Object { "        $_" }
} else {
    $apkDir = Join-Path $OutDir "apk"
    New-Item -ItemType Directory -Force -Path $apkDir | Out-Null
    foreach ($p in $paths) {
        $name = Split-Path $p -Leaf
        Write-Host "      pobieram $name" -ForegroundColor Gray
        Invoke-Adb pull $p (Join-Path $apkDir $name) | Out-Null
    }
    Write-Host "      OK: $($paths.Count) plik(ow) w $apkDir" -ForegroundColor Green
    $ver = (Invoke-Adb shell dumpsys package $Package | Select-String -Pattern "versionName=" | Select-Object -First 1) -replace '.*versionName=', ''
    if ($ver) { Write-Host "      wersja: $($ver.Trim())" -ForegroundColor Gray }
}

if ($SkipBugreport) {
    Write-Host "`n[3/4] Pomijam zrzut bugreport (-SkipBugreport)." -ForegroundColor DarkGray
    Write-Host "`n[4/4] Gotowe. Pliki w: $OutDir" -ForegroundColor Cyan
    exit 0
}

Write-Host "`n[3/4] Sprawdzam, czy log HCI jest wlaczony..." -ForegroundColor Cyan

# Klucz tego ustawienia zmienial sie miedzy wersjami Androida, a odlaczony
# telefon zwraca pustke. Rozrozniamy trzy stany: wlaczony, wylaczony i
# "nie wiem" - przy trzecim nie blokujemy, bo ostatecznym sedzia i tak jest
# to, czy log faktycznie znajdzie sie w bugreporcie.
$snoop = $null
foreach ($key in @('bluetooth_hci_log', 'btsnoop_log_mode', 'bluetooth_btsnoop_enable')) {
    $v = Invoke-Adb shell settings get global $key
    if ($v) { $v = "$v".Trim() } else { continue }
    if ($v -and $v -ne 'null') { $snoop = $v; break }
}

if ($snoop -in @('1', 'true', 'full', 'filtered')) {
    Write-Host "      OK: log wlaczony ($snoop)" -ForegroundColor Green
} elseif ($null -eq $snoop) {
    Write-Host "      Nie udalo sie odczytac ustawienia - probuje mimo to." -ForegroundColor Yellow
    Write-Host "      Jesli logu nie bedzie w bugreporcie, powiem o tym nizej." -ForegroundColor Yellow
} else {
    Write-Host @"

      Log Bluetooth jest WYLACZONY. Bez niego nie odtworzymy protokolu.

      Wlacz go tak:
        Opcje programisty > "Wlacz dziennik zrzutu HCI Bluetooth" = ON
        potem WYLACZ i WLACZ Bluetooth (log startuje od nowa)

      Nastepnie, z telefonem przy rowerze:
        1. wlacz rower
        2. otworz aplikacje INSYNC i polacz sie
        3. przejdz WSZYSTKIE poziomy wspomagania, od 0 do maksimum
        4. zapal i zgas swiatla
        5. zakrec kolem / przejedz kawalek, zeby predkosc sie zmieniala
        6. odczekaj pol minuty na postoju
        7. uruchom ten skrypt ponownie

      Krok 3 i 4 sa najwazniejsze - bez nich nie da sie rozpoznac,
      ktory bajt steruje czym.

"@ -ForegroundColor Yellow
    exit 1
}

Write-Host "`n[4/4] Pobieram bugreport (to trwa 1-3 minuty, nie przerywaj)..." -ForegroundColor Cyan
$zip = Join-Path $OutDir "bugreport.zip"
Invoke-Adb bugreport $zip

if (-not (Test-Path $zip)) { throw "adb bugreport nie utworzyl pliku." }
Write-Host ("      pobrano {0:N1} MB" -f ((Get-Item $zip).Length / 1MB)) -ForegroundColor Gray

Write-Host "      wypakowuje log bluetooth..." -ForegroundColor Gray
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [System.IO.Compression.ZipFile]::OpenRead($zip)
$found = @()
try {
    foreach ($e in $archive.Entries) {
        if ($e.FullName -match "btsnoop.*\.log$|btsnoop.*\.cfa$") {
            $dest = Join-Path $OutDir ([System.IO.Path]::GetFileName($e.FullName))
            [System.IO.Compression.ZipFileExtensions]::ExtractToFile($e, $dest, $true)
            $found += $dest
        }
    }
} finally { $archive.Dispose() }

if (-not $found) {
    Write-Host @"

      W bugreporcie nie ma logu btsnoop. Najczestsza przyczyna: log
      wlaczono JUZ PO polaczeniu z rowerem. Wylacz i wlacz Bluetooth,
      polacz sie z rowerem od nowa, potem uruchom skrypt ponownie.

"@ -ForegroundColor Yellow
    exit 1
}

foreach ($f in $found) {
    Write-Host ("      OK: {0} ({1:N0} KB)" -f (Split-Path $f -Leaf), ((Get-Item $f).Length / 1KB)) -ForegroundColor Green
}

Write-Host "`nGotowe. Wszystko w: $OutDir" -ForegroundColor Cyan
Write-Host "Nastepny krok:" -ForegroundColor Cyan
Write-Host "  python `"$PSScriptRoot\snoop_decode.py`" `"$($found[0])`"" -ForegroundColor White
