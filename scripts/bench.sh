#!/bin/bash
# Compares transfer modes through a real relay on this Mac: rsync vs tar stream, with and
# without --zip, uncapped and with the relay capped to imitate a phone hotspot.
# Usage: scripts/bench.sh SRC_DIR [CAP_MBPS ...]     (default caps: 0 25; 0 = no cap)
# Each relayed byte crosses the phone's Wi-Fi twice, so a 25 MB/s cap is about a 50 MB/s hotspot.
set -u
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SRC=${1:?usage: bench.sh SRC_DIR [CAP_MBPS ...]}
shift
CAPS=${*:-0 25}
WORK=$(mktemp -d "${TMPDIR:-/tmp}/mover-bench.XXXXXX")
PORT=17188
RELAY=127.0.0.1:$PORT
EXCL="--exclude node_modules --exclude build --exclude .gradle --exclude target --exclude dist --exclude .next"
trap 'pkill -f "DesktopMain --port $PORT" 2>/dev/null; rm -rf "${WORK:?}"' EXIT
mkdir -p "$WORK/classes"
javac --release 11 -d "$WORK/classes" "$ROOT"/relay/src/main/java/dev/macmover/relay/*.java || exit 1
A="env MOVER_HOME=$WORK/a MOVER_NAME=old-mac"
B="env MOVER_HOME=$WORK/b MOVER_NAME=new-mac"
MOVER="node $ROOT/client/mover.mjs"
now() { perl -MTime::HiRes=time -e 'printf "%.2f", time'; }

printf '%-10s %-12s %9s %10s %12s\n' cap mode seconds "MB/s" "relayed MB"
for cap in $CAPS; do
  pkill -f "DesktopMain --port $PORT" 2>/dev/null; sleep 0.5
  java -cp "$WORK/classes" dev.macmover.relay.DesktopMain --port $PORT --approve auto --limit-mbps "$cap" \
    --allowlist "$WORK/allow.txt" --client "$ROOT/client/mover.mjs" > "$WORK/relay-$cap.log" 2>&1 &
  sleep 1.5
  $A $MOVER pair --relay $RELAY 2>/dev/null; $B $MOVER pair --relay $RELAY 2>/dev/null
  SIZE=$(du -sk "$SRC" | cut -f1)
  for mode in rsync rsync-zip tar tar-zip; do
    rm -rf "${WORK:?}/dst"; mkdir -p "$WORK/dst"
    $B $MOVER recv --relay $RELAY --root "$WORK/dst" --once 2>/dev/null &
    RECV=$!
    sleep 1
    case $mode in
      rsync)     ARGS="-a --whole-file $EXCL" ;;
      rsync-zip) ARGS="--zip -a --whole-file $EXCL" ;;
      tar)       ARGS="--tar $EXCL" ;;
      tar-zip)   ARGS="--tar --zip $EXCL" ;;
    esac
    BEFORE=$(grep -c 'ended:' "$WORK/relay-$cap.log")
    t0=$(now)
    perl -e 'alarm 1800; exec @ARGV' $A $MOVER send --relay $RELAY --no-progress $ARGS "$SRC/" out/ >/dev/null 2>"$WORK/err"
    rc=$?
    t1=$(now)
    wait $RECV
    sleep 0.3
    SENT=$(grep 'ended:' "$WORK/relay-$cap.log" | tail -n +$((BEFORE+1)) | perl -ne '
      if (/ended: ([\d.]+) (\w+) sent, ([\d.]+) (\w+) back/) { my %u=(B=>1e-6,KB=>1.024e-3,MB=>1.048576,GB=>1073.741824);
        $t += $1*$u{$2} + $3*$u{$4} } END { printf "%.0f", $t }')
    FILES=$(diff -rq "$SRC" "$WORK/dst/out" 2>/dev/null | grep -vcE 'Only in '"$SRC"'.*: (node_modules|build|\.gradle|target|dist|\.next)$')
    [ $rc -eq 0 ] || echo "  ($mode exited $rc: $(tail -1 "$WORK/err"))"
    [ "$FILES" = 0 ] || echo "  ($mode: $FILES differences)"
    MB=$(perl -e "printf '%.0f', $(du -sk "$WORK/dst/out" | cut -f1)/1024")
    printf '%-10s %-12s %9.1f %10.1f %12s\n' "${cap:-0}" "$mode" "$(perl -e "print $t1-$t0")" "$(perl -e "print $MB/($t1-$t0)")" "$SENT"
  done
done
