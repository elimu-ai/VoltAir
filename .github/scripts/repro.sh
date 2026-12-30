#!/usr/bin/env bash
# Temporary: starts a level with key presses and records what happens.
set -uo pipefail
PKG=ai.elimu.voltair
mkdir -p out
adb install -g -r "$1"
adb root; sleep 5
# Hindi, as in the crash report
adb shell "setprop persist.sys.locale hi-IN; stop; sleep 5; start"
sleep 60
adb logcat -G 16M; adb logcat -c
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1
sleep 30
adb exec-out screencap -p > out/00.png
for i in 01 02 03 04 05 06; do
  adb shell input keyevent KEYCODE_ENTER
  sleep 15
  adb exec-out screencap -p > out/$i.png
  echo "$i pid=$(adb shell pidof $PKG)" >> out/pids.txt
done
adb logcat -d -b crash > out/crash.txt
adb logcat -d | grep -E 'VoltAir|voltair|DEBUG|libc|Fatal' | tail -600 > out/logcat.txt
