#!/bin/bash
# usage: shot.sh <name>  -> device-r41/<name>.png (full) and <name>-small.png
ADB="C:/Users/HP/AppData/Local/Android/Sdk/platform-tools/adb.exe"
n="$1"; d="$(dirname "$0")"
"$ADB" exec-out screencap -p > "$d/$n.png"
ffmpeg -y -loglevel error -i "$d/$n.png" -vf scale=680:-1 "$d/$n-small.png"
ls -l "$d/$n.png" "$d/$n-small.png" | awk '{print $5, $9}'
