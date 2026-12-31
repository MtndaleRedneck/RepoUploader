#!/usr/bin/env bash
# Runs the shrunk release build on the emulator, with real calls to GitHub and no account.
set -euo pipefail
./gradlew --no-daemon assembleRelease
tools=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
rm -f smoke.ks
keytool -genkeypair -keystore smoke.ks -storepass smoke-pass -keypass smoke-pass -alias smoke -keyalg RSA -keysize 2048 -validity 2 -dname CN=smoke >/dev/null
"$tools/apksigner" sign --ks smoke.ks --ks-pass pass:smoke-pass --out smoke.apk app/build/outputs/apk/release/app-release-unsigned.apk
adb uninstall app.repouploader >/dev/null 2>&1 || true
adb install smoke.apk
adb logcat -c
mkdir -p emu-out

see() {
  for _ in $(seq 1 30); do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
    adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || true
    if grep -qF "$1" ui.xml 2>/dev/null; then return 0; fi
    sleep 2
  done
  echo "Not on screen: $1"; adb exec-out screencap -p > emu-out/smoke-failed.png; adb logcat -d -s AndroidRuntime; return 1
}
tap() {
  see "$1"
  read -r x y < <(python3 - "$1" <<'PY'
import re, sys
s = open('ui.xml').read()
for node in re.findall(r'<node[^>]*>', s):
    if 'text="%s"' % sys.argv[1] in node:
        a, b, c, d = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
        print((a + c) // 2, (b + d) // 2)
        break
PY
)
  adb shell input tap "$x" "$y"
}
shot() { sleep 1; adb exec-out screencap -p > "emu-out/$1.png"; }

adb shell am start -W -n app.repouploader/.MainActivity
see "Sign in with GitHub"; shot smoke-1-setup
# A real request to GitHub for a sign-in code, through the shrunk networking and JSON code.
tap "Sign in with GitHub"
see "Open GitHub"
for _ in $(seq 1 15); do grep -qE 'text="[A-Z0-9]{4}-[A-Z0-9]{4}"' ui.xml && break; sleep 2; see "Open GitHub"; done
grep -qE 'text="[A-Z0-9]{4}-[A-Z0-9]{4}"' ui.xml || { echo "No sign-in code from GitHub"; shot smoke-failed; exit 1; }
shot smoke-2-code
if adb logcat -d -s AndroidRuntime | grep -q "FATAL EXCEPTION"; then adb logcat -d -s AndroidRuntime; exit 1; fi
echo "Shrunk build smoke test passed"
