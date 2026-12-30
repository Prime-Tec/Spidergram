#!/bin/bash
# A virtual phone without a window, the same as in e2e/run.sh.
export ANDROID_SDK_ROOT="$ANDROID_HOME" ANDROID_USER_HOME="$HOME/.android" ANDROID_EMULATOR_HOME="$HOME/.android" ANDROID_AVD_HOME="$HOME/.android/avd"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
S="$ANDROID_HOME/cmdline-tools/latest/bin"; IMG="system-images;android-30;google_apis;x86_64"
mkdir -p "$ANDROID_AVD_HOME"; sudo chmod 666 /dev/kvm
yes | "$S/sdkmanager" --licenses > /dev/null 2>&1
yes | "$S/sdkmanager" platform-tools emulator "$IMG" > /tmp/lab/sdk.log 2>&1
echo no | "$S/avdmanager" create avd --force -n e2e -k "$IMG" || exit 1
CFG=$(find "$ANDROID_AVD_HOME" -name config.ini | head -1)
[ -n "$CFG" ] || exit 1
{ echo "hw.ramSize=4096"; echo "disk.dataPartition.size=6G"; echo "hw.keyboard=yes"; echo "hw.lcd.density=320"; echo "hw.lcd.width=720"; echo "hw.lcd.height=1480"; } >> "$CFG"
nohup setsid emulator -avd e2e -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -cores 4 -memory 4096 -skin 720x1480 > /tmp/lab/emu.log 2>&1 &
timeout 300 adb wait-for-device
for i in $(seq 1 150); do [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 2; done
[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] || { tail -30 /tmp/lab/emu.log; exit 1; }
adb root; sleep 4; adb wait-for-device
for s in window_animation_scale transition_animation_scale; do adb shell settings put global $s 0; done
adb shell settings put global hide_error_dialogs 1
adb shell settings put system screen_off_timeout 1800000; adb shell svc power stayon true; adb shell input keyevent 82
echo "booted: $(adb shell getprop ro.product.cpu.abilist)"
