#!/bin/bash
# Czeka na telefon, instaluje apkę, wgrywa log testowy, uruchamia i zbiera
# wynik self-testu + weryfikacji protokołu z logcat (tag INSYNC).
set -u
ADB="${LOCALAPPDATA}/Android/Sdk/platform-tools/adb.exe"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
CSV="$ROOT/capture/frames.csv"
PKG="pl.oleg.insync"

echo "czekam na telefon (podlacz kablem, tryb przesylania plikow, odblokuj)..."
"$ADB" wait-for-device
for i in $(seq 1 30); do
  [ "$("$ADB" get-state 2>/dev/null | tr -d '\r')" = "device" ] && break
  sleep 1
done
MODEL=$("$ADB" shell getprop ro.product.model 2>/dev/null | tr -d '\r')
echo "telefon: $MODEL"

echo "instaluje APK..."
"$ADB" install -r "$APK" 2>&1 | tail -2

if [ -f "$CSV" ]; then
  echo "wgrywam log testowy..."
  "$ADB" shell mkdir -p /sdcard/Android/data/$PKG/files 2>/dev/null
  "$ADB" push "$CSV" /sdcard/Android/data/$PKG/files/frames.csv 2>&1 | tail -1
fi

echo "uruchamiam apke..."
"$ADB" logcat -c 2>/dev/null
"$ADB" shell am start -n $PKG/.MainActivity 2>&1 | tail -1
sleep 6

echo ""
echo "=== WYNIK (self-test krypto + weryfikacja protokolu) ==="
"$ADB" logcat -d -s INSYNC:I 2>/dev/null | sed 's/.*INSYNC[^:]*: //' | grep -v "^--------"
echo "=== KONIEC ==="
