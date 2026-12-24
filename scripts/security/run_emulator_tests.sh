#!/bin/bash
# Весь автоматический набор: JVM + эмулятор. ТОЛЬКО эмулятор: реальные телефоны не трогает.
set -euo pipefail
cd "$(dirname "$0")/../.."
E=emulator-5554
adb -s "$E" get-state >/dev/null 2>&1 || { echo "СТОП: эмулятор не запущен"; exit 1; }
export JAVA_HOME="${JAVA_HOME_17:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
(cd android && ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest -q)
python3 - <<'PY'
import glob, sys, xml.etree.ElementTree as T
t = b = 0
for f in glob.glob("android/app/build/test-results/testDebugUnitTest/*.xml"):
    r = T.parse(f).getroot(); t += int(r.get("tests")); b += int(r.get("failures")) + int(r.get("errors"))
print(f"JVM: {t} тестов, провалов {b}")
sys.exit(1 if b or not t else 0)
PY
O=android/app/build/outputs/apk
adb -s "$E" install -r "$O/debug/app-debug.apk"
adb -s "$E" install -r "$O/androidTest/debug/app-debug-androidTest.apk"
LOG=$(mktemp)
adb -s "$E" shell am instrument -w -e package com.libcryptsafe com.libcryptsafe.messenger.test/androidx.test.runner.AndroidJUnitRunner | tr -d '\r' | tee "$LOG"
if grep -q '^OK (' "$LOG"; then echo "ВСЁ ЗЕЛЁНОЕ"; else echo "ЕСТЬ КРАСНОЕ — смотри выше"; exit 1; fi
