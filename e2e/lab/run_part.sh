#!/bin/bash
# Standalone runner for one test-lab part (<= 45 minutes), writing a normalized JSON result
# for e2e/lab/summary.py. Does not modify e2e/run.sh, e2e/drive.py, e2e/ONLY, e2e/FROM, or e2e/MINIFY.
set -uo pipefail
export SPIDER_TESTLAB=1 # the build for the bench, see SpiderLab

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

PART="${1:-}"
RESULTS_DIR="${2:-$ROOT/e2e/lab/results}"
PC_DIR="${SPIDER_PC_DIR:-/tmp/pc}"
TIMEOUT_SEC="${LAB_TIMEOUT_SEC:-2700}" # 45 minutes hard cap

if [ -z "$PART" ]; then
  echo "Usage: bash e2e/lab/run_part.sh <lab-cross-chat|lab-interop|walk|update|later|server> [results_dir]" >&2
  exit 2
fi

mkdir -p "$RESULTS_DIR"
OUT_JSON="$RESULTS_DIR/${PART}.json"
LOG_FILE="$RESULTS_DIR/${PART}.log"
START_TS="$(date +%s)"

EXPECTED_MIN="$(python3 -c '
import json, sys
m = json.load(open("e2e/lab/manifest.json", encoding="utf-8"))
print(m["parts"].get(sys.argv[1], {}).get("expectedMin", 1))
' "$PART")"

write_generic_result() {
  local code="$1"
  local passed="$2"
  local failed="$3"
  local note="$4"
  local dur=$(( $(date +%s) - START_TS ))
  python3 - "$PART" "$EXPECTED_MIN" "$passed" "$failed" "$code" "$dur" "$note" "$OUT_JSON" <<'PY'
import json, sys
part, exp, passed, failed, code, dur, note, out = sys.argv[1:9]
exp, passed, failed, code, dur = int(exp), int(passed), int(failed), int(code), float(dur)
status = "pass" if (code == 0 and failed == 0 and (passed + failed) >= exp) else "fail"
details = [note] if note else []
if code == 124:
    details.append("timeout exceeded (45 min cap)")
rec = {
    "part": part,
    "expected": exp,
    "passed": passed,
    "failed": failed,
    "skipped": 0,
    "exitCode": code,
    "durationSec": dur,
    "status": status,
    "details": details,
}
open(out, "w", encoding="utf-8").write(json.dumps(rec, indent=2) + "\n")
PY
}

case "$PART" in
  lab-cross-chat)
    # Runs Android emulator with debug.spider.only=lab_cross beside Desktop cross_chat.test.ts
    # over the shared e2e/server.py without mutating tracked e2e/* files.
    export ANDROID_SDK_ROOT="${ANDROID_HOME:-$HOME/Android/Sdk}"
    export ANDROID_USER_HOME="$HOME/.android"
    export ANDROID_EMULATOR_HOME="$HOME/.android"
    export ANDROID_AVD_HOME="$HOME/.android/avd"
    export PATH="$ANDROID_SDK_ROOT/platform-tools:$ANDROID_SDK_ROOT/emulator:$PATH"
    mkdir -p "$ANDROID_AVD_HOME"

    S="$ANDROID_SDK_ROOT/cmdline-tools/latest/bin"
    IMG="system-images;android-30;google_apis;x86_64"
    [ -e /dev/kvm ] && sudo chmod 666 /dev/kvm || true
    ( yes | "$S/sdkmanager" --licenses > /dev/null 2>&1
      yes | "$S/sdkmanager" platform-tools emulator "$IMG" > /tmp/lab-sdk.log 2>&1
      echo no | "$S/avdmanager" create avd --force -n e2e -k "$IMG" > /tmp/lab-avd.log 2>&1 ) &
    IMAGE_PID=$!

    if [ ! -d "$PC_DIR" ]; then
      PC_BRANCH="${SPIDER_PC_BRANCH:-test-lab-2}"
      git clone -q --depth 1 -b "$PC_BRANCH" https://github.com/Prime-Tec/Spidergram-Desktop "$PC_DIR" > /tmp/lab-pc-clone.log 2>&1 &
      CLONE_PID=$!
    else
      CLONE_PID=""
    fi

    python3 -m pip install -q --break-system-packages pillow -r relay-yc/requirements.txt 2>&1 | tail -1
    python3 e2e/libs.py || { write_generic_result 1 0 1 "e2e/libs.py failed"; exit 1; }
    ./gradlew.real --build-cache :TMessagesProj_AppStandalone:assembleAfatDebug > /tmp/lab-gradle.log 2>&1 || {
      tail -40 /tmp/lab-gradle.log > "$LOG_FILE"
      write_generic_result 1 0 1 "gradle debug build failed"
      exit 1
    }
    APK="$(find TMessagesProj_AppStandalone/build/outputs/apk -name "*.apk" | head -1)"
    ./gradlew.real --stop > /dev/null 2>&1 || true

    wait "$IMAGE_PID"
    if [ -n "$CLONE_PID" ]; then
      wait "$CLONE_PID" || { write_generic_result 1 0 1 "desktop clone failed"; exit 1; }
      (cd "$PC_DIR" && npm ci --no-audit --no-fund > /tmp/lab-npm.log 2>&1) || {
        write_generic_result 1 0 1 "desktop npm ci failed"
        exit 1
      }
    fi

    CFG="$(find "$ANDROID_AVD_HOME" -name config.ini 2>/dev/null | head -1)"
    { echo "hw.ramSize=4096"; echo "disk.dataPartition.size=6G"; echo "hw.keyboard=yes"; echo "hw.lcd.density=320"; echo "hw.lcd.width=720"; echo "hw.lcd.height=1480"; } >> "$CFG"

    python3 e2e/server.py 8099 > /tmp/lab-server.log 2>&1 &
    SERVER_PID=$!
    sleep 3

    (cd "$PC_DIR" && SPIDER_CROSS_CHAT_URL=http://127.0.0.1:8099/ npx vitest run --config vitest.spidergram.config.ts src/spidergram/runtime/cross_chat.test.ts > /tmp/lab-pc-cross.log 2>&1) &
    PC_PID=$!

    emulator -avd e2e -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -cores 4 -memory 4096 -skin 720x1480 > /tmp/lab-emu.log 2>&1 &
    EMU_PID=$!
    timeout 300 adb wait-for-device
    for _ in $(seq 1 150); do [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 2; done
    adb root; sleep 4; adb wait-for-device
    adb shell settings put global window_animation_scale 0
    adb shell settings put global transition_animation_scale 0
    adb shell settings put global hide_error_dialogs 1
    adb shell "iptables -I OUTPUT -j REJECT; iptables -I OUTPUT -d 10.0.2.0/24 -j ACCEPT; iptables -I OUTPUT -o lo -j ACCEPT; ip6tables -I OUTPUT -j REJECT; ip6tables -I OUTPUT -o lo -j ACCEPT"
    adb install -r -g "$APK" | tail -2
    adb logcat -c
    adb shell setprop debug.spider.e2e 1
    adb shell setprop debug.spider.only lab_cross

    timeout "$TIMEOUT_SEC" python3 e2e/drive.py > "$LOG_FILE" 2>&1
    CODE=$?
    wait "$PC_PID" 2>/dev/null || CODE=1
    kill "$SERVER_PID" 2>/dev/null || true
    adb emu kill > /dev/null 2>&1 || true
    kill "$EMU_PID" 2>/dev/null || true

    DUR=$(( $(date +%s) - START_TS ))
    python3 e2e/lab/summary.py parse-emu \
      --part "$PART" --log "$LOG_FILE" --out "$OUT_JSON" \
      --exit-code "$CODE" --duration "$DUR" --expected-min "$EXPECTED_MIN"
    exit $?
    ;;

  lab-interop)
    # Runs live Java <-> TypeScript v2 and backup interop vectors using Desktop repo beside this Android repo.
    if [ ! -d "$PC_DIR" ]; then
      echo "Set SPIDER_PC_DIR to the checked-out Spidergram-Desktop repository" >&2
      write_generic_result 1 0 1 "SPIDER_PC_DIR missing"
      exit 1
    fi
    timeout "$TIMEOUT_SEC" node "$PC_DIR/scripts/testlab/run_part.mjs" lab-interop "$RESULTS_DIR" "$ROOT" > "$LOG_FILE" 2>&1
    exit $?
    ;;

  walk|update|later|server)
    # Thin wrapper showing how the existing split parts report into the same results/<part>.json contract.
    if [ "$PART" = "server" ]; then
      timeout "$TIMEOUT_SEC" bash e2e/later.sh > "$LOG_FILE" 2>&1
      CODE=$?
      if [ "$CODE" -eq 0 ]; then
        write_generic_result 0 1 0 ""
      else
        write_generic_result "$CODE" 0 1 "e2e/later.sh failed"
      fi
      exit "$CODE"
    else
      timeout "$TIMEOUT_SEC" bash e2e/run.sh > "$LOG_FILE" 2>&1
      CODE=$?
      DUR=$(( $(date +%s) - START_TS ))
      python3 e2e/lab/summary.py parse-emu \
        --part "$PART" --log "$LOG_FILE" --out "$OUT_JSON" \
        --exit-code "$CODE" --duration "$DUR" --expected-min "$EXPECTED_MIN"
      exit $?
    fi
    ;;

  *)
    echo "Unknown part: $PART" >&2
    exit 2
    ;;
esac
