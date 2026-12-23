#!/usr/bin/env bash
# Install CoMind on the emulator, launch it, and collect logcat, screenshots and ANR traces.
set -u
OUT=smoke-out
PKG=com.comind.messenger
mkdir -p "$OUT"

APK=$(find TMessagesProj/build/outputs/apk -name '*x86_64*.apk' | head -1)
echo "APK: $APK"
adb wait-for-device
adb shell getprop ro.build.version.release > "$OUT/android-version.txt"
adb install -r -g "$APK" > "$OUT/install.txt" 2>&1
cat "$OUT/install.txt"

adb logcat -c
adb logcat -v threadtime > "$OUT/logcat.txt" 2>&1 &
LOGCAT_PID=$!

adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 > "$OUT/launch.txt" 2>&1
for t in 5 15 30 60; do
  sleep $((t - ${prev:-0}))
  prev=$t
  adb exec-out screencap -p > "$OUT/screen-${t}s.png" 2>/dev/null
  adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' > "$OUT/focus-${t}s.txt" 2>&1
done

# Optional interaction steps (one adb shell command per line) for scenario tests.
if [ -f .github/scripts/smoke-steps.txt ]; then
  n=0
  while IFS= read -r step; do
    [ -z "$step" ] && continue
    case "$step" in \#*) continue;; esac
    n=$((n + 1))
    adb shell "$step"
    sleep 3
    adb exec-out screencap -p > "$OUT/step-${n}.png" 2>/dev/null
  done < .github/scripts/smoke-steps.txt
fi

adb shell dumpsys activity exit-info "$PKG" > "$OUT/exit-info.txt" 2>&1
adb shell pidof "$PKG" > "$OUT/pid.txt" 2>&1
adb root > /dev/null 2>&1 && sleep 2
adb shell 'ls -l /data/anr/' > "$OUT/anr-list.txt" 2>&1
adb pull /data/anr "$OUT/anr" > /dev/null 2>&1

kill $LOGCAT_PID 2>/dev/null
# Short summary for the job log.
echo "=== focus at 60s"; cat "$OUT/focus-60s.txt"
echo "=== app errors"; grep -E " (E|F) |ANR in|FATAL EXCEPTION|Application Not Responding" "$OUT/logcat.txt" | grep -iE "comind|AndroidRuntime|ActivityManager|libc|DEBUG" | head -80
true
