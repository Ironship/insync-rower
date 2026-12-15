<#
    Pulls two things from the phone needed to reverse-engineer the bike protocol:

      1. The INSYNC Bike app APK (with splits, if any)
      2. btsnoop_hci.log from a real phone <-> bike conversation

    Installs nothing and changes nothing on the phone; you only enable USB
    debugging yourself.

    Usage:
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
    if ($cmd) { $adb = $cmd.Source } else { throw "adb.exe not found. Install Android platform-tools." }
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$OutDir = (Resolve-Path $OutDir).Path

# adb writes harmless messages to stderr ("daemon not running"), and with
# ErrorActionPreference=Stop PowerShell turns them into fatal errors.
# This helper keeps stderr out of the pipeline and returns clean stdout.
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

Write-Host "`n[1/4] Looking for a phone..." -ForegroundColor Cyan

# The adb daemon sometimes remembers a state from before the cable was plugged
# in or before authorization. A restart is cheap and avoids a confusing
# "no phone found".
Invoke-Adb start-server | Out-Null

function Get-AdbDevices {
    # Columns are tab-separated: "<serial>\t<state>"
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

      A phone is connected but UNAUTHORIZED ($($unauth[0].Serial)).

      Look at the phone screen - a dialog should ask
      "Allow USB debugging?". Check "Always allow"
      and confirm, then run the script again.

      If there is no dialog: Developer options > "Revoke USB debugging
      authorizations", then unplug and replug the cable.

"@ -ForegroundColor Yellow
    exit 1
}
if ($offline -and -not $ready) {
    Write-Host @"

      The phone reports OFFLINE ($($offline[0].Serial)).
      Unplugging and replugging the cable usually helps.

"@ -ForegroundColor Yellow
    exit 1
}
if (-not $ready) {
    Write-Host @"

No phone found. Check these in order:
  - USB cable connected (and supports data, not just charging)
  - Settings > About phone > tap "Build number" 7x
  - Developer options > USB debugging = on
  - confirm the "Allow USB debugging?" dialog on the phone

"@ -ForegroundColor Yellow
    exit 1
}
if ($ready.Count -gt 1) {
    Write-Host "      Multiple devices connected; using $($ready[0].Serial)" -ForegroundColor Yellow
}
$serial = $ready[0].Serial
$script:AdbSerial = $serial
$model = (Invoke-Adb shell getprop ro.product.model 2>$null).Trim()
$rel = (Invoke-Adb shell getprop ro.build.version.release 2>$null).Trim()
Write-Host "      OK: $serial  $model  (Android $rel)" -ForegroundColor Green

Write-Host "`n[2/4] Looking for the installed app $Package..." -ForegroundColor Cyan
$paths = Invoke-Adb shell pm path $Package 2>$null | ForEach-Object { ($_ -replace '^package:', '').Trim() } | Where-Object { $_ }
if (-not $paths) {
    Write-Host "      $Package was not found on this phone." -ForegroundColor Yellow
    Write-Host "      Similar packages:" -ForegroundColor Yellow
    Invoke-Adb shell pm list packages | Select-String -Pattern "gpstuner|insync|bike|ebike|hnf|fischer" | ForEach-Object { "        $_" }
} else {
    $apkDir = Join-Path $OutDir "apk"
    New-Item -ItemType Directory -Force -Path $apkDir | Out-Null
    foreach ($p in $paths) {
        $name = Split-Path $p -Leaf
        Write-Host "      pulling $name" -ForegroundColor Gray
        Invoke-Adb pull $p (Join-Path $apkDir $name) | Out-Null
    }
    Write-Host "      OK: $($paths.Count) file(s) in $apkDir" -ForegroundColor Green
    $ver = (Invoke-Adb shell dumpsys package $Package | Select-String -Pattern "versionName=" | Select-Object -First 1) -replace '.*versionName=', ''
    if ($ver) { Write-Host "      version: $($ver.Trim())" -ForegroundColor Gray }
}

if ($SkipBugreport) {
    Write-Host "`n[3/4] Skipping the bugreport (-SkipBugreport)." -ForegroundColor DarkGray
    Write-Host "`n[4/4] Done. Files in: $OutDir" -ForegroundColor Cyan
    exit 0
}

Write-Host "`n[3/4] Checking whether the HCI log is enabled..." -ForegroundColor Cyan

# The key for this setting has changed between Android versions, and a
# disconnected phone returns nothing. We distinguish three states: on, off and
# "unknown" - for the third we do not block, because the final judge is whether
# the log actually ends up in the bugreport.
$snoop = $null
foreach ($key in @('bluetooth_hci_log', 'btsnoop_log_mode', 'bluetooth_btsnoop_enable')) {
    $v = Invoke-Adb shell settings get global $key
    if ($v) { $v = "$v".Trim() } else { continue }
    if ($v -and $v -ne 'null') { $snoop = $v; break }
}

if ($snoop -in @('1', 'true', 'full', 'filtered')) {
    Write-Host "      OK: log enabled ($snoop)" -ForegroundColor Green
} elseif ($null -eq $snoop) {
    Write-Host "      Could not read the setting - trying anyway." -ForegroundColor Yellow
    Write-Host "      If the log is missing from the bugreport, I will say so below." -ForegroundColor Yellow
} else {
    Write-Host @"

      Bluetooth logging is OFF. Without it we cannot reconstruct the protocol.

      Enable it like this:
        Developer options > "Enable Bluetooth HCI snoop log" = ON
        then turn Bluetooth OFF and ON (the log starts fresh)

      Then, with the phone next to the bike:
        1. turn on the bike
        2. open the INSYNC app and connect
        3. go through ALL assist levels, from 0 to maximum
        4. turn the lights on and off
        5. spin the wheel / ride a little so the speed changes
        6. wait half a minute while stationary
        7. run this script again

      Steps 3 and 4 matter most - without them we cannot tell which byte
      controls what.

"@ -ForegroundColor Yellow
    exit 1
}

Write-Host "`n[4/4] Pulling the bugreport (this takes 1-3 minutes, do not interrupt)..." -ForegroundColor Cyan
$zip = Join-Path $OutDir "bugreport.zip"
Invoke-Adb bugreport $zip

if (-not (Test-Path $zip)) { throw "adb bugreport did not create the file." }
Write-Host ("      downloaded {0:N1} MB" -f ((Get-Item $zip).Length / 1MB)) -ForegroundColor Gray

Write-Host "      extracting the Bluetooth log..." -ForegroundColor Gray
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

      No btsnoop log in the bugreport. The most common cause: logging was
      enabled AFTER connecting to the bike. Turn Bluetooth off and on,
      reconnect to the bike, then run the script again.

"@ -ForegroundColor Yellow
    exit 1
}

foreach ($f in $found) {
    Write-Host ("      OK: {0} ({1:N0} KB)" -f (Split-Path $f -Leaf), ((Get-Item $f).Length / 1KB)) -ForegroundColor Green
}

Write-Host "`nDone. Everything is in: $OutDir" -ForegroundColor Cyan
Write-Host "Next step:" -ForegroundColor Cyan
Write-Host "  python `"$PSScriptRoot\snoop_decode.py`" `"$($found[0])`"" -ForegroundColor White
