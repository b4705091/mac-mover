#!/bin/bash
# Tests the APK on a running emulator or a USB device: start the relay from the UI, approve two
# Macs on the device's own dialog, transfer through it, then again with the screen off and Doze
# forced on. The Macs reach the device through `adb forward`, so this proves the app, not the
# network path between real Macs and a phone.
# Usage: scripts/test-android.sh [path/to.apk]     (needs adb on PATH or ANDROID_HOME set)
set -u
ROOT=$(cd "$(dirname "$0")/.." && pwd)
APK=${1:-$ROOT/android/app/build/outputs/apk/debug/app-debug.apk}
ADB=${ADB:-$(command -v adb || echo "${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}/platform-tools/adb")}
PORT=${MOVER_TEST_PORT:-17277}
RELAY=127.0.0.1:$PORT
WORK=$(mktemp -d "${TMPDIR:-/tmp}/mover-android.XXXXXX")
SHOTS=${SHOTS:-$WORK}
PASS=0; FAIL=0
trap '"$ADB" forward --remove tcp:$PORT >/dev/null 2>&1; [ -n "${KEEP:-}" ] || rm -rf "${WORK:?}"' EXIT
ok() { PASS=$((PASS+1)); echo "ok   - $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL - $1"; }
limit() { perl -e 'alarm shift; exec @ARGV or die' "$@"; }
MOVER="node $ROOT/client/mover.mjs"
A="env MOVER_HOME=$WORK/a MOVER_NAME=old-mac"
B="env MOVER_HOME=$WORK/b MOVER_NAME=new-mac"
C="env MOVER_HOME=$WORK/c MOVER_NAME=stranger"

dump() { "$ADB" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; "$ADB" shell cat /sdcard/ui.xml 2>/dev/null; }
# tap_text TEXT: tap the centre of the first node whose text is exactly TEXT (case-insensitive)
tap_text() {
  local xy
  xy=$(dump | perl -ne 'while(/text="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/g){ if(lc $1 eq lc "'"$1"'"){ printf "%d %d", ($2+$4)/2, ($3+$5)/2; exit } }')
  [ -n "$xy" ] || return 1
  "$ADB" shell input tap $xy
}
# wait_ui PATTERN SECONDS: until the UI dump matches PATTERN
wait_ui() { local i=0; while [ $i -lt $(($2*2)) ]; do dump | grep -qiE "$1" && return 0; sleep 0.5; i=$((i+1)); done; return 1; }
shot() { "$ADB" exec-out screencap -p > "$SHOTS/$1.png" 2>/dev/null; }

"$ADB" get-state >/dev/null 2>&1 || { echo "no device: start an emulator or plug in a phone"; exit 1; }
"$ADB" shell input keyevent KEYCODE_WAKEUP; "$ADB" shell wm dismiss-keyguard >/dev/null 2>&1
"$ADB" install -r "$APK" >/dev/null && ok "APK installs" || { bad "APK installs"; exit 1; }
"$ADB" shell pm grant dev.macmover.app android.permission.POST_NOTIFICATIONS 2>/dev/null
"$ADB" shell am force-stop dev.macmover.app
"$ADB" shell run-as dev.macmover.app rm -f files/allowlist.txt 2>/dev/null
"$ADB" shell am start -n dev.macmover.app/.MainActivity >/dev/null
wait_ui 'Start relay|Stop relay' 20 || { bad "app opens"; exit 1; }
dump | grep -qi "Stop relay" || tap_text "Start relay"
wait_ui 'Stop relay' 15 && ok "relay starts from the app" || { bad "relay starts"; shot start-failed; }
"$ADB" shell dumpsys activity services dev.macmover.app | grep -q 'isForeground=true' \
  && ok "relay runs as a foreground service" || bad "relay runs as a foreground service"
"$ADB" forward tcp:$PORT tcp:7177 >/dev/null

curl --noproxy '*' -fsS "http://$RELAY/mover.mjs" | cmp -s - "$ROOT/client/mover.mjs" && ok "app serves mover.mjs from its assets" || bad "app serves mover.mjs"
AG=$(curl --noproxy '*' -fsS "http://$RELAY/agent.md")
echo "$AG" | grep -q '{{' && bad "agent.md has placeholders left" || { echo "$AG" | grep -q 'mover.mjs pair --relay' && ok "app serves agent.md with its address filled in" || bad "app serves agent.md"; }

# pair_on_device ENV NAME: request pairing from a Mac, check the device shows the same number, approve it
pair_on_device() {
  local who=$1 name=$2 check
  check=$($who $MOVER id | sed -n 's/^check number: //p')
  limit 60 $who $MOVER pair --relay "$RELAY" 2>"$WORK/pair-$name.err" &
  local pid=$!
  if wait_ui "$check" 20; then
    shot "approve-$name"
    dump | grep -q "$check" && ok "device dialog shows $name's check number ($check)" || bad "device shows the same check number for $name"
    tap_text "Approve" || bad "Approve button found"
  else
    bad "pairing dialog appears for $name"; shot "no-dialog-$name"
  fi
  wait $pid && ok "$name is approved" || { bad "$name is approved"; cat "$WORK/pair-$name.err"; }
}
pair_on_device "$A" old-mac
pair_on_device "$B" new-mac
"$ADB" shell input swipe 500 1800 500 300 300; sleep 1
"$ADB" shell input swipe 500 1800 500 300 300; sleep 1
LIST=$(dump)
echo "$LIST" | grep -qi "old-mac" && echo "$LIST" | grep -qi "new-mac" && ok "app lists both approved Macs" || bad "app lists approved Macs"

OUT=$(limit 20 $C $MOVER send --relay "$RELAY" -a "$ROOT/README.md" x/ 2>&1)
echo "$OUT" | grep -q "not approved" && ok "unpaired Mac refused" || { bad "unpaired Mac refused"; echo "$OUT"; }

# transfer SIZE_MB LABEL: send a file of random bytes through the device and compare
transfer() {
  local mb=$1 label=$2 t0 t1
  mkdir -p "$WORK/src-$label" "$WORK/dst"
  head -c $((mb * 1000000)) /dev/urandom > "$WORK/src-$label/blob.bin"
  limit 300 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>"$WORK/recv-$label.err" &
  local rpid=$!
  sleep 1.5
  t0=$(perl -MTime::HiRes=time -e 'print time')
  limit 300 $A $MOVER send --relay "$RELAY" -a --whole-file "$WORK/src-$label/" "$label/" 2>"$WORK/send-$label.err" &
  local spid=$!
  sleep 2; shot "transfer-$label"
  wait $spid
  t1=$(perl -MTime::HiRes=time -e 'print time')
  wait $rpid
  if cmp -s "$WORK/src-$label/blob.bin" "$WORK/dst/$label/blob.bin"; then
    ok "$label: $mb MB through the device intact ($(perl -e "printf '%.0f MB/s', $mb/($t1-$t0)"))"
  else
    bad "$label: $mb MB through the device"; tail -3 "$WORK/send-$label.err" "$WORK/recv-$label.err"
  fi
}
transfer 200 screen-on

# Screen off, Doze forced: the foreground service with its wake and Wi-Fi locks must keep relaying
"$ADB" shell input keyevent KEYCODE_SLEEP
"$ADB" shell dumpsys battery unplug
"$ADB" shell dumpsys deviceidle enable >/dev/null   # emulator images ship with Doze off
"$ADB" shell dumpsys deviceidle force-idle >/dev/null
sleep 20
"$ADB" shell dumpsys deviceidle get deep | grep -q IDLE && ok "device is in deep Doze" || echo "note - could not confirm deep Doze"
transfer 100 doze
"$ADB" shell dumpsys deviceidle unforce >/dev/null
"$ADB" shell dumpsys battery reset
"$ADB" shell input keyevent KEYCODE_WAKEUP

echo "---"
echo "$PASS passed, $FAIL failed (screenshots: $SHOTS)"
[ $FAIL -eq 0 ]
