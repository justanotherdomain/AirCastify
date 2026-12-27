#!/bin/bash
# Used by the Android workflow. Usage: device.sh start <system image> | test | release
# Screenshots, logs and results go to out/.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p out/screens
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
export ANDROID_AVD_HOME="$HOME/avd" # avdmanager and the emulator look in different places without it
app=org.aircastify.app

# The app and its programs must not have crashed, even when no test noticed
no_crash() { ! grep -aE 'Process: org\.aircastify|>>> .*org\.aircastify.* <<<|CANNOT LINK EXECUTABLE|ANR in org\.aircastify' "$1"; }

case $1 in
start)
  echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' | sudo tee /etc/udev/rules.d/99-kvm.rules
  sudo udevadm control --reload-rules && sudo udevadm trigger --name-match=kvm
  sdkmanager emulator platform-tools "$2" < <(yes) > /dev/null
  mkdir -p "$ANDROID_AVD_HOME"
  echo no | avdmanager create avd --force -n phone -k "$2" -d pixel_5
  nohup emulator -avd phone -no-window -no-audio -no-boot-anim -no-snapshot -no-metrics -gpu swiftshader_indirect \
    -camera-back none -cores 4 -memory 4096 -partition-size 4096 > out/emulator.txt 2>&1 &
  timeout 120 adb wait-for-device
  timeout 480 bash -c 'until [ "$(adb shell getprop sys.boot_completed | tr -d "\r")" = 1 ]; do sleep 2; done'
  adb logcat -G 16M
  adb shell settings put system screen_off_timeout 1800000
  adb shell settings put secure immersive_mode_confirmations confirmed
  adb shell mkdir -p /data/local/tmp/shots
  adb shell 'getprop ro.build.version.release; getprop ro.product.cpu.abilist; getconf PAGE_SIZE; cmd wifi status | head -5; uptime' | tee out/device.txt
  ;;
test)
  adb logcat -c
  adb logcat -v threadtime > out/logcat.txt &
  adb install packages/aircastify-debug.apk
  adb install packages/devices/tests.apk
  adb shell am instrument -w -r $app.test/androidx.test.runner.AndroidJUnitRunner | tee out/tests.txt
  adb pull /data/local/tmp/shots/. out/screens
  sleep 2
  kill %1
  { echo '```'; grep -aE '^OK|^Tests run|^INSTRUMENTATION_FAILED|^[0-9]+\) |^Time' out/tests.txt; echo '```'; } >> "$GITHUB_STEP_SUMMARY" || true
  no_crash out/logcat.txt
  grep -qE '^OK \([0-9]+ tests?\)' out/tests.txt
  ;;
release)
  adb logcat -c
  adb uninstall $app || true
  adb install packages/devices/release.apk
  adb shell am start -W -n $app.test/$app.device.Share --es names Sample.mkv
  shown() { adb exec-out uiautomator dump /dev/tty 2> /dev/null | grep -aq "$1"; }
  works=
  for _ in $(seq 20); do shown 'No subtitles' && shown 'Ready' && { works=yes; break; }; sleep 2; done
  sleep 3
  adb exec-out screencap -p > out/screens/release.png
  adb logcat -d > out/logcat-release.txt
  no_crash out/logcat-release.txt
  [ -n "$works" ]
  ;;
esac
