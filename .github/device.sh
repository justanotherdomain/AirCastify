#!/bin/bash
# Used by the Android workflow. Usage: device.sh start <system image> | test | release | phone
# Screenshots, logs and results go to out/.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p out/screens
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
export ANDROID_AVD_HOME="$HOME/avd" # avdmanager and the emulator look in different places without it
app=org.aircastify.app

# The app and its programs must not have crashed, even when no test noticed
no_crash() { ! grep -aE 'Process: org\.aircastify|>>> .*org\.aircastify.* <<<|CANNOT LINK EXECUTABLE|ANR in org\.aircastify' "$1"; }

look() { timeout 30 adb exec-out uiautomator dump /dev/tty 2> /dev/null | sed 's/>/>\n/g' > out/screen.xml || true; }
see() { for _ in $(seq 15); do look; grep -aq "$1" out/screen.xml && return; sleep 1; done; echo "Not on the screen: $1"; cat out/screen.xml; return 1; }
shot() { timeout 30 adb exec-out screencap -p > "out/screens/$1.png"; }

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
  adb shell locksettings set-disabled false # emulators have no lock screen unless asked
  adb shell mkdir -p /data/local/tmp/shots
  adb shell 'getprop ro.build.version.release; getprop ro.product.cpu.abilist; getconf PAGE_SIZE; cmd wifi status | head -5; uptime' | tee out/device.txt
  ;;
test)
  adb logcat -c
  adb logcat -v threadtime > out/logcat.txt &
  timeout 180 adb install packages/aircastify-debug.apk
  timeout 180 adb install packages/devices/tests.apk
  tests=org.aircastify.app.device
  refusal=$tests.CastTest#castsWithoutPermissionToNotify
  run() { timeout "$1" adb shell am instrument -w -r "${@:2}" $app.test/androidx.test.runner.AndroidJUnitRunner | tee -a out/tests.txt || echo "Stopped after $1 s" | tee -a out/tests.txt; }
  run 180 -e class $refusal
  timeout 60 adb shell pm clear $app # Android asks about notifications again
  run 900 -e notClass $refusal
  timeout 60 adb pull /data/local/tmp/shots/. out/screens || true
  sleep 2
  kill %1
  { echo '```'; grep -aE '^OK|^Tests run|^INSTRUMENTATION_FAILED|shortMsg|^Stopped|^[0-9]+\) |^Time' out/tests.txt; echo '```'; } >> "$GITHUB_STEP_SUMMARY" || true
  no_crash out/logcat.txt
  [ "$(grep -cE '^OK \([0-9]+ tests?\)' out/tests.txt)" = 2 ]
  ;;
release)
  adb logcat -c
  adb logcat -v threadtime > out/logcat-release.txt &
  timeout 60 adb uninstall $app || true
  timeout 180 adb install packages/devices/release.apk
  timeout 180 adb install -r packages/devices/tests.apk # has the videos
  [ "$(adb shell getprop ro.build.version.sdk)" -lt 33 ] || adb shell pm grant $app android.permission.POST_NOTIFICATIONS

  # The tests can't be loaded into a shrunk app, so the TV runs by itself and this script presses the buttons
  tv=/data/local/tmp/tv
  adb shell mkdir -p $tv/programs $tv/videos
  unzip -qjo packages/aircastify-debug.apk 'lib/x86_64/*' -d programs
  adb push programs/. $tv/programs > /dev/null
  adb push packages/aircastify-debug.apk $tv/app.apk > /dev/null
  adb push packages/devices/tests.apk $tv/tests.apk > /dev/null
  adb shell "chmod 755 $tv/programs/*; chmod 444 $tv/*.apk"
  adb shell "CLASSPATH=$tv/tests.apk:$tv/app.apk exec app_process / org.aircastify.app.device.StandaloneTv $tv/programs $tv/videos" > out/release-tv.txt 2>&1 &
  happens() { for _ in $(seq "${2:-30}"); do grep -aqE "$1" out/release-tv.txt && return; sleep 1; done; echo "The TV never said: $1"; cat out/release-tv.txt; return 1; }
  trap 'shot release-end; timeout 30 adb shell dumpsys deviceidle unforce > /dev/null; kill $(jobs -p)' EXIT
  happens 'TV at'

  timeout 30 adb shell am start -n $app.test/$app.device.Share --es names Sample.mkv
  see 'English · No subtitles'
  see 'Living Room TV'
  sleep 3
  shot release-ready
  look
  # Where a button is. They stay in place, and the screen can't be read while a clock runs on it.
  spot() { grep -a "content-desc=\"$1\"" out/screen.xml | sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/' | awk '{print int(($1 + $3) / 2), int(($2 + $4) / 2)}'; }
  adb shell input tap $(spot 'Play on TV')
  happens 'state PLAYING' 60
  happens 'video h264, audio ac3 eng\]'
  sleep 3
  shot release-casting

  # Away from the app, screen off, on battery, and in the deepest sleep Android has
  adb shell input keyevent KEYCODE_HOME
  adb shell input keyevent KEYCODE_SLEEP
  adb shell 'dumpsys battery unplug; dumpsys deviceidle force-idle; sleep 70'
  adb shell dumpsys activity services $app/.CastService | tee out/release-service.txt | grep -a 'isForeground=true'
  ! grep -a 'silent for' out/release-tv.txt || exit 1
  adb shell dumpsys deviceidle unforce
  adb shell 'input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; am start -n org.aircastify.app/.MainActivity; sleep 5'
  shot release-later
  adb shell input tap $(spot Stop)
  happens 'action Stop'
  sleep 5
  ! adb shell ps -A -o NAME,ARGS | grep -aE "/lib/x86_64/lib(ffmpeg|ffprobe|aircastify)" || exit 1
  ! adb shell dumpsys activity services $app/.CastService | grep -a 'isForeground=true' || exit 1
  adb shell pidof $app
  no_crash out/logcat-release.txt
  ;;
phone)
  adb logcat -c
  timeout 60 adb uninstall $app || true
  timeout 180 adb install packages/devices/phone.apk
  timeout 30 adb shell am start -n $app.test/$app.device.Share --es names Sample.mkv
  see 'English · No subtitles' || { adb logcat -d > out/logcat-phone.txt; shot phone; exit 1; }
  sleep 3
  shot phone
  adb logcat -d > out/logcat-phone.txt
  adb shell dumpsys package $app | grep -a primaryCpuAbi
  no_crash out/logcat-phone.txt
  ;;
esac
