#!/usr/bin/env bash
# adb 包装：每次调用先确保 server 起来并等到设备 online。
# 本机的 adb server 会随上一个 shell 任务退出被回收，直接调用会碰到 "device offline"。
ADB="$(cd "$(dirname "$0")/.." && pwd)/../tools/android-sdk/platform-tools/adb.exe"
SERIAL="${ANDROID_SERIAL:-emulator-5554}"
"$ADB" start-server >/dev/null 2>&1
for i in $(seq 1 20); do
  st=$("$ADB" -s "$SERIAL" get-state 2>/dev/null | tr -d '\r')
  [ "$st" = "device" ] && break
  sleep 2
done
exec "$ADB" -s "$SERIAL" "$@"
