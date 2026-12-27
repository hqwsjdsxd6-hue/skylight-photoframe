#!/bin/bash
# Installs / updates the app over Wi-Fi ONLY (network ADB, port 5555). Never touches USB.
# Usage: ./push.sh <frame-ip> [photo-server-host]      e.g. ./push.sh 192.168.1.50 192.168.1.20
# The server host (the computer running ../server) is only needed the first time, or when it changes; the app remembers it.
set -euo pipefail; cd "$(dirname "$0")"
[ $# -ge 1 ] || { echo "usage: $0 <frame-ip> [photo-server-host]"; exit 1; }
FRAME="$1:5555"; SERVER="${2:-}"
./build.sh
adb connect "$FRAME" | grep -q "connected" || { echo "Frame not reachable over Wi-Fi at $FRAME. Not touching USB."; exit 1; }
adb -s "$FRAME" install -r build/photoframe.apk
adb -s "$FRAME" shell am force-stop com.example.photoframe
if [ -n "$SERVER" ]; then adb -s "$FRAME" shell am start -n com.example.photoframe/.MainActivity --es server "http://$SERVER:8090"
else adb -s "$FRAME" shell am start -n com.example.photoframe/.MainActivity; fi
echo "Installed on $FRAME."
