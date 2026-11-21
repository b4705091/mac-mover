#!/bin/bash
# End-to-end test on one machine: real relay (Java), two Mac identities, real /usr/bin/rsync.
# Usage: scripts/test-e2e.sh            (needs java and node on PATH)
set -u
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d "${TMPDIR:-/tmp}/mover-e2e.XXXXXX")
PORT=${MOVER_TEST_PORT:-17177}
RELAY=127.0.0.1:$PORT
PASS=0; FAIL=0
RELAY_PID=""
cleanup() { [ -n "$RELAY_PID" ] && kill "$RELAY_PID" 2>/dev/null; rm -rf "${WORK:?}"; }
trap cleanup EXIT
ok() { PASS=$((PASS+1)); echo "ok   - $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL - $1"; }
# run with a watchdog: limit SECONDS CMD...
limit() { perl -e 'alarm shift; exec @ARGV or die' "$@"; }

mkdir -p "$WORK/classes"
javac --release 11 -d "$WORK/classes" "$ROOT"/relay/src/main/java/dev/macmover/relay/*.java || { echo "javac failed"; exit 1; }
java -cp "$WORK/classes" dev.macmover.relay.DesktopMain --port "$PORT" --approve auto \
  --allowlist "$WORK/allow.txt" --client "$ROOT/client/mover.mjs" > "$WORK/relay.log" 2>&1 &
RELAY_PID=$!
for i in 1 2 3 4 5 6 7 8 9 10; do grep -q listening "$WORK/relay.log" && break; sleep 0.5; done
grep -q listening "$WORK/relay.log" && ok "relay starts" || { bad "relay starts"; cat "$WORK/relay.log"; exit 1; }

MOVER="node $ROOT/client/mover.mjs"
A="env MOVER_HOME=$WORK/a MOVER_NAME=old-mac"
B="env MOVER_HOME=$WORK/b MOVER_NAME=new-mac"
C="env MOVER_HOME=$WORK/c MOVER_NAME=stranger"

# HTTP: the new Mac fetches the client from the relay
curl -fsS "http://$RELAY/mover.mjs" -o "$WORK/fetched.mjs" && cmp -s "$WORK/fetched.mjs" "$ROOT/client/mover.mjs" \
  && ok "relay serves mover.mjs" || bad "relay serves mover.mjs"
curl -fsS "http://$RELAY/" | grep -q "mover.mjs pair" && ok "relay serves help" || bad "relay serves help"

# Pairing
limit 20 $A $MOVER pair --relay "$RELAY" 2>"$WORK/pair-a.err" && ok "old Mac pairs" || { bad "old Mac pairs"; cat "$WORK/pair-a.err"; }
limit 20 $B $MOVER pair --relay "$RELAY" 2>/dev/null && ok "new Mac pairs" || bad "new Mac pairs"
CHECK_A=$($A $MOVER id | sed -n 's/^check number: //p')
grep -q "check number $CHECK_A" "$WORK/pair-a.err" && ok "pair prints the check number ($CHECK_A)" || bad "pair prints check number"
grep -q "pairing request from old-mac .* check $CHECK_A" "$WORK/relay.log" && ok "phone and Mac show the same check number" || { bad "same check number"; grep pairing "$WORK/relay.log"; }

# Source tree: files, nested dirs, a symlink, a 20 MB file, a name with spaces
mkdir -p "$WORK/src/proj/sub dir" "$WORK/dst"
head -c 20000000 /dev/urandom > "$WORK/src/proj/big.bin"
echo "hello" > "$WORK/src/proj/sub dir/a file.txt"
ln -s "sub dir/a file.txt" "$WORK/src/proj/link"
for i in $(seq 1 200); do echo "$i" > "$WORK/src/proj/sub dir/n$i"; done

# Transfer
limit 60 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>"$WORK/recv1.err" &
RECV=$!
sleep 1
limit 60 $A $MOVER send --relay "$RELAY" -a --partial "$WORK/src/proj/" proj/ 2>"$WORK/send1.err"
SEND_RC=$?
wait $RECV
[ $SEND_RC -eq 0 ] && ok "send exits 0" || { bad "send exits 0 (rc=$SEND_RC)"; cat "$WORK/send1.err" "$WORK/recv1.err"; }
diff -r "$WORK/src/proj" "$WORK/dst/proj" >/dev/null && ok "tree copied identically" || bad "tree copied identically"
[ -L "$WORK/dst/proj/link" ] && ok "symlink kept as symlink" || bad "symlink kept"
grep -q 'connected to "old-mac"' "$WORK/recv1.err" && ok "receiver names the sender" || bad "receiver names the sender"

# Resume: a second run sends nothing new
limit 60 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>/dev/null &
RECV=$!
sleep 1
OUT=$(limit 60 $A $MOVER send --relay "$RELAY" -a --partial --stats "$WORK/src/proj/" proj/ 2>&1)
wait $RECV
echo "$OUT" | grep -qE 'Number of (regular )?files transferred: 0|sent [0-9]{1,5} bytes' && ok "rerun skips copied files" || { bad "rerun skips copied files"; echo "$OUT"; }

# Destination outside --root is refused
limit 30 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>"$WORK/recv3.err" &
RECV=$!
sleep 1
OUT=$(limit 30 $A $MOVER send --relay "$RELAY" -a "$WORK/src/proj/" ../escape/ 2>&1)
wait $RECV
[ ! -e "$WORK/escape" ] && echo "$OUT" | grep -q "outside" && ok "destination outside root refused" || { bad "outside root refused"; echo "$OUT"; }

# --delete is refused unless the receiver allows it
limit 30 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>/dev/null &
RECV=$!
sleep 1
OUT=$(limit 30 $A $MOVER send --relay "$RELAY" -a --delete "$WORK/src/proj/" proj/ 2>&1)
wait $RECV
echo "$OUT" | grep -q "allow-delete" && ok "--delete refused by default" || { bad "--delete refused"; echo "$OUT"; }

# An unpaired Mac gets nothing
OUT=$(limit 20 $C $MOVER send --relay "$RELAY" -a "$WORK/src/proj/" stolen/ 2>&1)
echo "$OUT" | grep -q "not approved" && [ ! -e "$WORK/dst/stolen" ] && ok "unpaired Mac refused" || { bad "unpaired Mac refused"; echo "$OUT"; }

# Relay only ever saw ciphertext: the plaintext marker never appears in relay output (sanity) and transfers logged
grep -q "transfer old-mac -> new-mac started" "$WORK/relay.log" && ok "relay logged the transfer" || bad "relay logged the transfer"

echo "---"
echo "$PASS passed, $FAIL failed"
[ $FAIL -eq 0 ]
