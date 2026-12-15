#!/bin/bash
# Waits for the phone, installs the app, pushes the test log, launches it and collects
# the self-test + protocol replay result from logcat (tag INSYNC).
set -u
ADB="${LOCALAPPDATA}/Android/Sdk/platform-tools/adb.exe"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
CSV="$ROOT/capture/frames.csv"
PKG="pl.oleg.insync"

echo "waiting for phone (plug in the cable, file transfer mode, unlock)..."
"$ADB" wait-for-device
for i in $(seq 1 30); do
  [ "$("$ADB" get-state 2>/dev/null | tr -d '\r')" = "device" ] && break
  sleep 1
done
MODEL=$("$ADB" shell getprop ro.product.model 2>/dev/null | tr -d '\r')
echo "phone: $MODEL"

echo "installing APK..."
"$ADB" install -r "$APK" 2>&1 | tail -2

if [ -f "$CSV" ]; then
  echo "pushing test log..."
  "$ADB" shell mkdir -p /sdcard/Android/data/$PKG/files 2>/dev/null
  "$ADB" push "$CSV" /sdcard/Android/data/$PKG/files/frames.csv 2>&1 | tail -1
fi

echo "launching app..."
"$ADB" logcat -c 2>/dev/null
"$ADB" shell am start -n $PKG/.MainActivity 2>&1 | tail -1
sleep 6

echo ""
echo "=== RESULT (crypto self-test + protocol replay) ==="
"$ADB" logcat -d -s INSYNC:I 2>/dev/null | sed 's/.*INSYNC[^:]*: //' | grep -v "^--------"
echo "=== END ==="
