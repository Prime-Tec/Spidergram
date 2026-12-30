#!/bin/bash
# Test branch only: builds a debug APK with the native libraries of the last release, starts an Android
# emulator that can reach nothing but the stub of the mailbox server, and lets the app test itself.
cd "$(dirname "$0")/.."
export SPIDER_TESTLAB=1 # the build for the bench, see SpiderLab
# PART says which part of the run this is (see .github/workflows/spidergram-check.yml):
#   walk    this version from nothing: the whole walk and a restart
#   update  the version of e2e/FROM does the walk, this one is put over it: all checks after an update, a real kill
#   later   this version: the messages for later, together with the app for Windows, a real kill
#   server  the mailbox server on a real database
# "only" or empty: one job for everything that e2e/ONLY, e2e/FROM and e2e/MINIFY say.
[ "$PART" != only ] || PART=
echo "== part: ${PART:-as the files in e2e say}"
[ "$PART" != server ] || { bash e2e/later.sh; exit $?; }
# e2e/ONLY = "server": the mailbox server on a real database and nothing else. It has a run of its own, because
# together with the whole walk it does not fit into the hour that a run may take.
[ "$(cat e2e/ONLY 2>/dev/null | tr -d ' \r\n')" != server ] || { bash e2e/later.sh; exit $?; }
export ANDROID_SDK_ROOT="$ANDROID_HOME"
# avdmanager and the emulator look for virtual phones in different places unless told
export ANDROID_USER_HOME="$HOME/.android"
export ANDROID_EMULATOR_HOME="$HOME/.android"
export ANDROID_AVD_HOME="$HOME/.android/avd"
mkdir -p "$ANDROID_AVD_HOME"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
S="$ANDROID_HOME/cmdline-tools/latest/bin"
IMG="system-images;android-30;google_apis;x86_64"
echo "== machine: $(nproc) cpus, $(free -m | awk 'NR==2{print $2}') MB, $(df -h / | awk 'NR==2{print $4}') free"; ls -l /dev/kvm
sudo chmod 666 /dev/kvm
(sudo rm -rf /usr/share/dotnet /opt/ghc /usr/local/.ghcup /opt/hostedtoolcache/CodeQL /usr/share/swift /usr/local/lib/android/sdk/ndk/2[0-689]* ) > /dev/null 2>&1 &
( yes | "$S/sdkmanager" --licenses > /dev/null 2>&1
  yes | "$S/sdkmanager" platform-tools emulator "$IMG" > /tmp/sdk.log 2>&1
  echo no | "$S/avdmanager" create avd --force -n e2e -k "$IMG" > /tmp/avd.log 2>&1
  echo "== emulator image ready $(date +%T)" ) &
IMAGE=$!
case "$PART" in walk|update) PC= ;; *) bash e2e/pc.sh get & PC=$! ;; esac
python3 -m pip install -q --break-system-packages pillow -r relay-yc/requirements.txt 2>&1 | tail -1
# Does the server start at all? Better known now than after the builds.
python3 e2e/server.py 8099 > /tmp/server.log 2>&1 & SERVER=$!
sleep 4; curl -sf http://127.0.0.1:8099/ > /dev/null || { cat /tmp/server.log; exit 1; }
kill $SERVER; wait $SERVER 2>/dev/null
python3 e2e/libs.py || exit 1
echo "== gradle $(date +%T)"
TASK=assembleAfatDebug
# e2e/ONLY: just these stages of the walk ("boards,gifs"), in a build without the optimizer
ONLY="$(cat e2e/ONLY 2>/dev/null | tr -d ' \r\n')"
[ "$PART" != later ] || ONLY=later
if [ -f e2e/MINIFY ] && [ -z "$ONLY" -o -n "$PART" ]; then
  # The same optimizer and settings as the release, signed with the debug key.
  sed -i 's/signingConfig signingConfigs.release/signingConfig signingConfigs.debug/' TMessagesProj_AppStandalone/build.gradle
  TASK=assembleAfatStandalone
fi
echo "== $TASK"
./gradlew.real --build-cache :TMessagesProj_AppStandalone:$TASK > /tmp/gradle.log 2>&1 || { grep -E "error:|wrong|FAILED" -A6 /tmp/gradle.log | head -80; tail -30 /tmp/gradle.log; exit 1; }
APK=$(find TMessagesProj_AppStandalone/build/outputs/apk -name "*.apk" | head -1)
echo "== built $(date +%T) $APK $(du -h "$APK" | cut -f1)"
# Some stages of the walk are about this version, so then it starts from nothing.
if [ -f e2e/FROM ] && [ -z "$PART$ONLY" -o "$PART" = update ]; then
  # e2e/FROM: a commit of this branch with an older version. It does the walk, then this one is put over it.
  export UPDATE=/tmp/new.apk
  cp "$APK" $UPDATE; rm -rf /tmp/keep; mkdir /tmp/keep; cp -r e2e relay-yc /tmp/keep/
  git fetch -q --depth 1 origin "$(tr -d ' \r\n' < e2e/FROM)" && git checkout -q -f FETCH_HEAD || exit 1
  rm -rf TMessagesProj_AppStandalone/build/outputs TMessagesProj/e2e_libs
  # Keep Java submodules aligned with the checked-out commit.
  git submodule sync -q
  git submodule update -q --init --recursive TMessagesProj_Modules/jlatexmath TMessagesProj_Modules/media || exit 1
  python3 e2e/libs.py || exit 1
  if [ -f /tmp/keep/e2e/bench35.py ]; then
    python3 /tmp/keep/e2e/bench35.py || exit 1
    python3 /tmp/keep/e2e/later35.py || exit 1
  fi
  ./gradlew.real --build-cache :TMessagesProj_AppStandalone:assembleAfatDebug > /tmp/gradle.log 2>&1 || { grep -E "error:|wrong|FAILED" -A6 /tmp/gradle.log | head -80; tail -30 /tmp/gradle.log; exit 1; }
  APK=$(find TMessagesProj_AppStandalone/build/outputs/apk -name "*.apk" | head -1)
  rm -rf e2e relay-yc; cp -r /tmp/keep/e2e /tmp/keep/relay-yc .
  echo "== built the older one $(date +%T) $APK $(du -h "$APK" | cut -f1)"
fi
./gradlew.real --stop > /dev/null 2>&1 # its memory is for the emulator now
wait $IMAGE
tail -3 /tmp/avd.log
CFG=$(find "$ANDROID_AVD_HOME" -name config.ini 2>/dev/null | head -1)
echo "== virtual phone: $CFG"; ls "$ANDROID_AVD_HOME"
[ -n "$CFG" ] || { cat /tmp/avd.log; exit 1; }
{ echo "hw.ramSize=4096"; echo "disk.dataPartition.size=6G"; echo "hw.keyboard=yes"; echo "hw.lcd.density=320"; echo "hw.lcd.width=720"; echo "hw.lcd.height=1480"; } >> "$CFG"
python3 e2e/server.py 8099 > /tmp/server.log 2>&1 &
if [ -n "$PC" ]; then
  wait $PC || { echo "== the app for Windows is not ready"; exit 1; }
  (sleep 5; bash e2e/pc.sh run > /tmp/pc.log 2>&1) &
fi
emulator -avd e2e -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -cores 4 -memory 4096 -skin 720x1480 > /tmp/emu.log 2>&1 &
sleep 5
kill -0 $! 2>/dev/null || { cat /tmp/emu.log; exit 1; }
timeout 300 adb wait-for-device
for i in $(seq 1 150); do [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 2; done
echo "== booted $(date +%T): $(adb shell getprop ro.product.cpu.abilist | tr -d '\r'), $(adb shell wm size | tr -d '\r') $(adb shell wm density | tr -d '\r')"
[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] || { tail -30 /tmp/emu.log; exit 1; }
adb root; sleep 4; adb wait-for-device
adb shell settings put global window_animation_scale 0; adb shell settings put global transition_animation_scale 0; adb shell settings put global hide_error_dialogs 1
adb shell settings put system screen_off_timeout 1800000; adb shell svc power stayon true; adb shell input keyevent 82
# Nothing but the host: Telegram is as unreachable as without a VPN.
adb shell "iptables -I OUTPUT -j REJECT; iptables -I OUTPUT -d 10.0.2.0/24 -j ACCEPT; iptables -I OUTPUT -o lo -j ACCEPT; ip6tables -I OUTPUT -j REJECT; ip6tables -I OUTPUT -o lo -j ACCEPT; iptables -L OUTPUT -n | head"
adb shell "echo -e 'GET / HTTP/1.0\r\n\r\n' | nc -w 3 10.0.2.2 8099 | tail -1"
adb install -r -g "$APK" | tail -2
adb logcat -c
adb shell setprop debug.spider.e2e 1
[ -z "$PART" ] || adb shell setprop debug.spider.part "$PART"
[ -z "$ONLY" ] || { adb shell setprop debug.spider.only "$ONLY"; echo "== only $ONLY"; }
python3 e2e/drive.py
CODE=$?
curl -s http://127.0.0.1:8099/; echo
grep -E "Error|Exception" /tmp/server.log | sort | uniq -c | head; tail -5 /tmp/server.log
sleep 3; [ -z "$PC" ] || tail -30 /tmp/pc.log
adb emu kill > /dev/null 2>&1
exit $CODE
