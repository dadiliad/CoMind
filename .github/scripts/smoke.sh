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

# CoMind assistant screen (opened without login) and the on-device LLM agent self-test.
adb shell am start -n "$PKG/org.telegram.ui.LaunchActivity" --ez comind_open_assistant true > /dev/null 2>&1
sleep 6
adb exec-out screencap -p > "$OUT/assistant.png" 2>/dev/null
if [ -f qwen2.5-0.5b-q4.gguf ]; then
  EXT=/sdcard/Android/data/$PKG/files
  adb shell mkdir -p "$EXT"
  adb push qwen2.5-0.5b-q4.gguf "$EXT/" > /dev/null
  echo '{"model":"qwen2.5-0.5b-q4","live":true,"requests":["Создай задачу: каждый день в 9:00 присылать мне сводку непрочитанных чатов.","Какие у меня есть задачи?","Выключи уведомления в чате Работа на 2 часа","Кто был в сети?"]}' > selftest.json
  adb push selftest.json "$EXT/comind_selftest.json" > /dev/null
  adb shell am start -n "$PKG/org.telegram.ui.LaunchActivity" --ez comind_selftest true > /dev/null 2>&1
  for i in $(seq 1 180); do
    sleep 10
    if grep -qE "CoMindSelfTest.*(PASS|FAIL)" "$OUT/logcat.txt"; then break; fi
  done
  grep -E "CoMindSelfTest|CoMindAgent|comindllm|llama" "$OUT/logcat.txt" > "$OUT/selftest.txt"
  echo "=== selftest"; cat "$OUT/selftest.txt" | head -60
  adb exec-out screencap -p > "$OUT/after-selftest.png" 2>/dev/null
  adb shell am start -n "$PKG/org.telegram.ui.LaunchActivity" --ez comind_open_feed true > /dev/null 2>&1
  sleep 6
  adb exec-out screencap -p > "$OUT/feed.png" 2>/dev/null
  adb shell 'ls -l /sdcard/Download/CoMind/Calls/' > "$OUT/calls-dir.txt" 2>&1
  adb shell am start -n "$PKG/org.telegram.ui.LaunchActivity" --ez comind_open_journal true > /dev/null 2>&1
  sleep 6
  adb exec-out screencap -p > "$OUT/journal.png" 2>/dev/null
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
