#!/bin/bash
# End-to-end test on one machine: real relay (Java), two Mac identities, real /usr/bin/rsync.
# Usage: scripts/test-e2e.sh            (needs java and node on PATH)
set -u
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d "${TMPDIR:-/tmp}/mover-e2e.XXXXXX")
PORT=${MOVER_TEST_PORT:-17177}
RELAY=127.0.0.1:$PORT
PASS=0; FAIL=0
RELAY_PID=""; PHONE_PID=""; PROXY_PID=""
cleanup() { for p in $RELAY_PID $PHONE_PID $PROXY_PID; do kill "$p" 2>/dev/null; done; rm -rf "${WORK:?}"; }
trap cleanup EXIT
ok() { PASS=$((PASS+1)); echo "ok   - $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL - $1"; }
# run with a watchdog: limit SECONDS CMD...
limit() { perl -e 'alarm shift; exec @ARGV or die' "$@"; }

mkdir -p "$WORK/classes"
javac --release 11 -d "$WORK/classes" "$ROOT"/relay/src/main/java/dev/macmover/relay/*.java || { echo "javac failed"; exit 1; }
start_relay() {
  java -cp "$WORK/classes" dev.macmover.relay.DesktopMain --port "$PORT" --approve auto \
    --allowlist "$WORK/allow.txt" --client "$ROOT/client/mover.mjs" >> "$WORK/relay.log" 2>&1 &
  RELAY_PID=$!
  for i in 1 2 3 4 5 6 7 8 9 10; do [ "$(grep -c listening "$WORK/relay.log")" -ge "$1" ] && return 0; sleep 0.5; done
  return 1
}
# wait_for COUNT PATTERN FILE SECONDS: until PATTERN occurs at least COUNT times in FILE
wait_for() { i=0; while [ $i -lt $(($4*2)) ]; do [ "$(grep -c "$2" "$3" 2>/dev/null)" -ge "$1" ] && return 0; sleep 0.5; i=$((i+1)); done; return 1; }
: > "$WORK/relay.log"
start_relay 1 && ok "relay starts" || { bad "relay starts"; cat "$WORK/relay.log"; exit 1; }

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
echo "$OUT" | grep -qE "nothing to send|sent [0-9]{1,5} bytes" && ok "rerun skips copied files" || { bad "rerun skips copied files"; echo "$OUT"; }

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

grep -q "transfer old-mac -> new-mac started" "$WORK/relay.log" && ok "relay logged the transfer" || bad "relay logged the transfer"

# A paired key with a forged signature gets nothing: verify() is the whole allowlist
PUB_A=$(MOVER_HOME=$WORK/a node --input-type=module -e "
  import { loadIdentity } from '$ROOT/client/mover.mjs'; console.log(loadIdentity().pub.toString('base64'));")
REPLY=$(limit 10 node -e "
  const s = require('net').connect($PORT, '127.0.0.1', () => s.write('MOVER2 AUTH send $PUB_A\n'));
  let buf = '';
  s.on('data', (d) => { buf += d; const lines = buf.split('\n');
    if (lines[0].startsWith('CHAL') && lines.length > 1 && !s.sent) { s.sent = 1; s.write('SIG ' + Buffer.alloc(70, 1).toString('base64') + '\n'); }
    if (lines.length > 2) { console.log(lines[1]); s.destroy(); } });")
[ "$REPLY" = "ERR not-paired" ] && ok "known key with a forged signature refused" || bad "forged signature refused (got: $REPLY)"

# --exclude stays on the sender side (openrsync sends filters in-band, not on the server command line)
limit 30 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>/dev/null &
RECV=$!
sleep 1
OUT=$(limit 30 $A $MOVER send --relay "$RELAY" -a --partial --exclude 'n1*' "$WORK/src/proj/" excl/ 2>&1)
wait $RECV
[ -f "$WORK/dst/excl/sub dir/n2" ] && [ ! -e "$WORK/dst/excl/sub dir/n15" ] && ok "--exclude works" || { bad "--exclude works"; echo "$OUT"; }

# Dropped sender mid-transfer: the receiver must go back to waiting, and a rerun must finish
mkdir -p "$WORK/dropsrc"
head -c 400000000 /dev/zero > "$WORK/dropsrc/big.bin"
limit 120 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" 2>"$WORK/recv-loop.err" &
RECV_LOOP=$!
wait_for 1 "waiting for the other Mac" "$WORK/recv-loop.err" 10
( limit 60 $A $MOVER send --relay "$RELAY" -a --partial --whole-file "$WORK/dropsrc/" drop/ >/dev/null 2>&1 & )
wait_for 1 "running rsync into" "$WORK/recv-loop.err" 10
sleep 0.5
pkill -f "dropsrc" ; pkill -f "mover.mjs rsh"
wait_for 2 "waiting for the other Mac" "$WORK/recv-loop.err" 15 && ok "receiver is waiting again after the sender dropped" \
  || { bad "receiver recovers from a dropped sender"; tail -5 "$WORK/recv-loop.err"; }
limit 60 $A $MOVER send --relay "$RELAY" -a --partial --whole-file "$WORK/dropsrc/" drop/ 2>/dev/null
cmp -s "$WORK/dropsrc/big.bin" "$WORK/dst/drop/big.bin" && ok "rerun after a drop completes the file" || bad "rerun after a drop completes the file"

# Relay restart: the waiting receiver reconnects by itself
WAITS=$(grep -c "waiting for the other Mac" "$WORK/recv-loop.err")
kill "$RELAY_PID"; wait "$RELAY_PID" 2>/dev/null
sleep 3
start_relay 2 || bad "relay restarts"
wait_for $((WAITS+1)) "waiting for the other Mac" "$WORK/recv-loop.err" 15 && ok "receiver reconnects after a relay restart" \
  || { bad "receiver reconnects after a relay restart"; tail -5 "$WORK/recv-loop.err"; }
echo after-restart > "$WORK/src/proj/after.txt"
limit 30 $A $MOVER send --relay "$RELAY" -a "$WORK/src/proj/after.txt" proj/ 2>/dev/null
[ "$(cat "$WORK/dst/proj/after.txt" 2>/dev/null)" = "after-restart" ] && ok "transfer works after the relay restart" || bad "transfer after relay restart"
kill "$RECV_LOOP" 2>/dev/null

# Progress: the scan finds the total, the final line reports it, and the relay learns the total
mkdir -p "$WORK/prog"; head -c 30000000 /dev/urandom > "$WORK/prog/a.bin"; echo small > "$WORK/prog/b.txt"
limit 60 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>/dev/null &
RECV=$!
sleep 1
OUT=$(limit 60 $A $MOVER send --relay "$RELAY" -a "$WORK/prog/" prog/ 2>&1)
wait $RECV
echo "$OUT" | grep -q '2 files, 30 MB to send' && ok "scan reports files and total" || { bad "scan reports total"; echo "$OUT"; }
echo "$OUT" | grep -qE '^sent 30 MB in ' && ok "final progress line" || { bad "final progress line"; echo "$OUT"; }
grep -q '(prog/) started, 30.0 MB to send' "$WORK/relay.log" && ok "relay knows the label and total for its display" || { bad "relay gets total"; grep started "$WORK/relay.log" | tail -2; }
cmp -s "$WORK/prog/a.bin" "$WORK/dst/prog/a.bin" && ok "progress run copies intact" || bad "progress run copies intact"

# --zip: compressible text shrinks on the wire and arrives intact; random data is sent as is
mkdir -p "$WORK/ztext"
for i in $(seq 1 3000); do echo "line $i of a fairly repetitive source file with some words in it"; done > "$WORK/ztext/t.txt"
cp "$WORK/prog/a.bin" "$WORK/ztext/r.bin"
limit 60 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>"$WORK/recvz.err" &
RECV=$!
sleep 1
OUT=$(limit 60 $A $MOVER send --relay "$RELAY" --zip -a "$WORK/ztext/" ztext/ 2>&1)
wait $RECV
diff -r "$WORK/ztext" "$WORK/dst/ztext" >/dev/null && ok "--zip copies intact" || { bad "--zip copies intact"; echo "$OUT"; }
grep -q '(compressed)' "$WORK/recvz.err" && ok "receiver decompresses" || bad "receiver sees compression"

# --tar: a first copy as one stream, then rsync finds nothing left
mkdir -p "$WORK/tsrc/sub/node_modules/x" "$WORK/tsrc/sub/keep"
echo keep > "$WORK/tsrc/sub/keep/k.txt"; echo skip > "$WORK/tsrc/sub/node_modules/x/s.txt"
ln -s keep/k.txt "$WORK/tsrc/sub/link"
limit 60 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>/dev/null &
RECV=$!
sleep 1
OUT=$(limit 60 $A $MOVER send --relay "$RELAY" --tar --zip --exclude node_modules "$WORK/tsrc/" tsrc/ 2>&1)
wait $RECV
[ -f "$WORK/dst/tsrc/sub/keep/k.txt" ] && [ -L "$WORK/dst/tsrc/sub/link" ] && [ ! -e "$WORK/dst/tsrc/sub/node_modules" ] \
  && ok "--tar copies, keeps symlinks, honours --exclude" || { bad "--tar copy"; echo "$OUT"; }
limit 60 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>/dev/null &
RECV=$!
sleep 1
OUT=$(limit 60 $A $MOVER send --relay "$RELAY" -a --exclude node_modules "$WORK/tsrc/" tsrc/ 2>&1)
kill $RECV 2>/dev/null; wait $RECV 2>/dev/null
echo "$OUT" | grep -q 'nothing to send' && ok "rsync after --tar finds nothing missing" || { bad "rsync after --tar"; echo "$OUT"; }

# The receiver's journal and the sender's closing note
limit 30 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --once 2>"$WORK/recvn.err" &
RECV=$!
sleep 1
limit 30 $A $MOVER note --relay "$RELAY" "move complete: 3 items" 2>/dev/null
wait $RECV
grep -q 'note from "old-mac": move complete: 3 items' "$WORK/recvn.err" && ok "receiver prints the sender's note" || bad "receiver prints the note"
REC=$($B $MOVER received)
echo "$REC" | grep -q 'old-mac  note: move complete: 3 items' && echo "$REC" | grep -qE 'rsync .*prog/ status 0, 30 MB' \
  && ok "mover received lists transfers and the note" || { bad "mover received"; echo "$REC"; }

# Parallel streams: one folder split over 3 receiver slots, tar and rsync, identical result
sums() { (cd "$1" && find . -type f -print0 | xargs -0 md5 -r | sort -k2); }
mkdir -p "$WORK/par"
for d in a b c d e f; do mkdir -p "$WORK/par/$d/sub"; head -c $((RANDOM * 60)) /dev/urandom > "$WORK/par/$d/x.bin"; for i in 1 2 3 4 5; do echo "$d $i" > "$WORK/par/$d/sub/f$i"; done; done
echo top > "$WORK/par/top.txt"
limit 120 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --parallel 3 2>"$WORK/recvp.err" &
RECVP=$!
wait_for 3 "waiting for the other Mac" "$WORK/recvp.err" 10
BEFORE=$(grep -c 'started' "$WORK/relay.log")
OUT=$(limit 60 $A $MOVER send --relay "$RELAY" --parallel 3 --tar --zip "$WORK/par/" par-tar/ 2>&1)
[ "$(sums "$WORK/par")" = "$(sums "$WORK/dst/par-tar")" ] && ok "--parallel 3 --tar copies identically" || { bad "--parallel tar"; echo "$OUT"; }
tail -n +$((BEFORE+1)) "$WORK/relay.log" | grep -c 'par-tar/ [123]/3) started' | grep -q '^3$' && ok "three streams ran, one per receiver slot" \
  || { bad "three parallel streams"; tail -n +$((BEFORE+1)) "$WORK/relay.log" | grep started; }
OUT=$(limit 60 $A $MOVER send --relay "$RELAY" --parallel 3 -rlptgoH "$WORK/par/" par-rsync/ 2>&1)
[ "$(sums "$WORK/par")" = "$(sums "$WORK/dst/par-rsync")" ] && ok "--parallel 3 with rsync copies identically" || { bad "--parallel rsync"; echo "$OUT"; }
[ -z "$(ls "$WORK/a" | grep '^progress-')" ] && ok "sends leave no progress files behind" || { bad "progress files left"; ls "$WORK/a"; }
# A group holding one big folder must land as that folder, not as its contents (regression)
mkdir -p "$WORK/one/.big/inner" "$WORK/one/s1" "$WORK/one/s2"
head -c 3000000 /dev/urandom > "$WORK/one/.big/inner/b.bin"; echo 1 > "$WORK/one/s1/x"; echo 2 > "$WORK/one/s2/y"
OUT=$(limit 60 $A $MOVER send --relay "$RELAY" --parallel 3 --tar "$WORK/one/" one/ 2>&1)
[ "$(sums "$WORK/one")" = "$(sums "$WORK/dst/one")" ] && [ ! -e "$WORK/dst/one/inner" ] \
  && ok "--parallel --tar keeps a single-folder group as that folder" || { bad "single-folder group"; ls -A "$WORK/dst/one"; }
# --tar without a trailing slash sends the folder itself, as rsync does
OUT=$(limit 60 $A $MOVER send --relay "$RELAY" --tar "$WORK/one/s1" tarentry/ 2>&1)
[ -f "$WORK/dst/tarentry/s1/x" ] && ok "--tar SRC (no slash) lands as DEST/SRC" || { bad "--tar entry semantics"; echo "$OUT"; find "$WORK/dst/tarentry"; }

# --keep-created: source files carry created dates years before their modified dates
mkdir -p "$WORK/kc/sub"; echo a > "$WORK/kc/a.txt"; echo b > "$WORK/kc/sub/b.txt"
node -e '
  const fs = require("fs");
  for (const [f, born, mod] of [["a.txt", "2019-05-01", "2023-06-01"], ["sub/b.txt", "2020-01-01", "2024-02-02"], ["sub", "2018-03-03", "2024-02-02"]]) {
    const p = process.argv[1] + "/" + f; const at = new Date();
    fs.utimesSync(p, at, new Date(born + "T10:00:00Z")); fs.utimesSync(p, at, new Date(mod + "T10:00:00Z"));
  }' "$WORK/kc"
OUT=$(limit 60 $A $MOVER send --relay "$RELAY" --keep-created -rlptgoH "$WORK/kc/" kc/ 2>&1)
created() { stat -f '%SB' -t '%Y-%m-%d' "$1"; }
[ "$(created "$WORK/dst/kc/a.txt")" = 2019-05-01 ] && [ "$(created "$WORK/dst/kc/sub/b.txt")" = 2020-01-01 ] \
  && [ "$(created "$WORK/dst/kc/sub")" = 2018-03-03 ] && [ "$(stat -f '%Sm' -t '%Y-%m-%d' "$WORK/dst/kc/a.txt")" = 2023-06-01 ] \
  && echo "$OUT" | grep -q 'created dates set on 3 items' \
  && ok "--keep-created restores created dates and keeps modified dates" \
  || { bad "--keep-created"; echo "$OUT"; created "$WORK/dst/kc/a.txt"; created "$WORK/dst/kc/sub/b.txt"; created "$WORK/dst/kc/sub"; }
kill $RECVP 2>/dev/null

# launchd snapshot and restore against a fake launchctl and a scratch LaunchAgents folder
LA="$(cd "$WORK" && pwd)/LaunchAgents"; mkdir -p "$LA"
mkplist() { # label program
  printf '<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">\n<plist version="1.0"><dict><key>Label</key><string>%s</string><key>ProgramArguments</key><array><string>%s</string></array></dict></plist>\n' "$1" "$2" > "$LA/$1.plist"
}
mkplist my.runs /bin/sh; mkplist my.stopped /bin/sh; mkplist my.off /bin/sh; mkplist my.noprog /nonexistent/tool; mkplist com.google.updater /bin/sh
cat > "$WORK/fake-launchctl" <<'EOF'
#!/bin/sh
echo "$*" >> "$FAKE_LOG"
case "$1" in
  print-disabled) printf '\t"my.off" => disabled\n'; exit 0 ;;
  print) for l in $FAKE_LOADED; do [ "$2" = "gui/$(id -u)/$l" ] && exit 0; done; exit 113 ;;
  *) exit 0 ;;
esac
EOF
chmod +x "$WORK/fake-launchctl"
LENV="env MOVER_LAUNCHCTL=$WORK/fake-launchctl MOVER_LAUNCH_AGENTS=$LA FAKE_LOG=$WORK/launchctl.log"
$LENV FAKE_LOADED="my.runs my.noprog com.google.updater" $MOVER launchd-snapshot --out "$WORK/ld.json" >/dev/null 2>&1
perl -MJSON::PP -0ne '$j=decode_json($_); %s=map{$_->{label}=>($_->{kind}.($_->{loaded}?"+run":"").($_->{disabled}?"+off":""))}@{$j->{agents}}; print join(",",map{"$_=$s{$_}"}sort keys %s)' "$WORK/ld.json" > "$WORK/ld.sum"
[ "$(cat "$WORK/ld.sum")" = "com.google.updater=vendor+run,my.noprog=custom+run,my.off=custom+off,my.runs=custom+run,my.stopped=custom" ] \
  && ok "launchd snapshot records kind, running and disabled" || { bad "launchd snapshot"; cat "$WORK/ld.sum"; }
: > "$WORK/launchctl.log"
OUT=$($LENV FAKE_LOADED="" $MOVER launchd-restore --from "$WORK/ld.json" 2>&1)
grep -qE '^(bootstrap|disable)' "$WORK/launchctl.log" && bad "dry run changed launchd" || ok "launchd restore dry run changes nothing"
OUT=$($LENV FAKE_LOADED="" $MOVER launchd-restore --from "$WORK/ld.json" --apply 2>&1)
grep -q "^bootstrap gui/$(id -u) $LA/my.runs.plist" "$WORK/launchctl.log" && grep -q "^disable gui/$(id -u)/my.off" "$WORK/launchctl.log" \
  && ! grep -qE 'my.stopped|my.noprog|com.google' <(grep -E '^(bootstrap|disable)' "$WORK/launchctl.log") \
  && echo "$OUT" | grep -q 'wait   my.noprog: its program is missing' \
  && ok "launchd restore starts what ran, disables what was off, waits on missing programs, skips vendor agents" \
  || { bad "launchd restore apply"; echo "$OUT"; cat "$WORK/launchctl.log"; }

# Move report: each planned folder checked against the new Mac, skips sized, the rest listed
H="$WORK/home"
mkdir -p "$H/done/node_modules/pkg" "$H/half" "$H/todo" "$H/cache" "$H/forgot" "$H/Library/Caches"
for i in 1 2 3; do echo "d$i" > "$H/done/f$i"; echo "h$i" > "$H/half/f$i"; echo "t$i" > "$H/todo/f$i"; done
echo dep > "$H/done/node_modules/pkg/index.js"; head -c 50000 /dev/urandom > "$H/cache/blob"; echo x > "$H/forgot/note"; : > "$H/.DS_Store"
cat > "$WORK/plan.json" <<EOF
{"copy": [
  {"name": "done", "src": ["$H/done/"], "dest": "rep/done/", "exclude": ["@build"]},
  {"name": "half", "src": ["$H/half/"], "dest": "rep/half/"},
  {"name": "todo", "src": ["$H/todo/"], "dest": "rep/todo/"}],
 "skip": [{"path": "$H/cache", "reason": "cache, rebuilt"}],
 "redo": ["make a new SSH key"]}
EOF
limit 90 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" 2>"$WORK/recvr.err" &
RECV=$!
sleep 1
# The relay may still hold the killed --parallel receivers above; a send that meets one fails once
# and is rerun, as the skill reruns a failed send.
resend() { for _ in 1 2 3; do limit 30 $A $MOVER send --relay "$RELAY" --no-progress -rlptgoH "$@" 2>/dev/null && return 0; sleep 1; done; return 1; }
resend --exclude node_modules/ "$H/done/" rep/done/
resend "$H/half/" rep/half/
echo h4 > "$H/half/f4"
# Launch agents: one runs a program no copy item carries (reported), one a planned folder (not)
mkdir -p "$H/Library/LaunchAgents" "$H/Library/Application Support/tool"; echo run > "$H/Library/Application Support/tool/run"
plutil -create xml1 "$H/Library/LaunchAgents/local.lost.plist"; plutil -insert ProgramArguments -array "$H/Library/LaunchAgents/local.lost.plist"
plutil -insert ProgramArguments.0 -string "$H/Library/Application Support/tool/run" "$H/Library/LaunchAgents/local.lost.plist"
plutil -create xml1 "$H/Library/LaunchAgents/local.kept.plist"; plutil -insert Program -string "$H/done/f1" "$H/Library/LaunchAgents/local.kept.plist"
OUT=$(limit 60 $A $MOVER report --relay "$RELAY" --plan "$WORK/plan.json" --home "$H" --out "$WORK/report.html" 2>&1)
kill $RECV 2>/dev/null; wait $RECV 2>/dev/null
echo "$OUT" | grep -qE '^copied +done +done  \(3 files' && echo "$OUT" | grep -qE '^copied +partial +half .*1 files, .* missing' \
  && echo "$OUT" | grep -qE '^copied +not started +todo' && ok "report: complete, incomplete and not started, build output not counted" || { bad "report copy status"; echo "$OUT"; }
echo "$OUT" | grep -qE "^skipped +[0-9.]+ KB +$H/cache  cache, rebuilt" && echo "$OUT" | grep -q '^redo       make a new SSH key' \
  && ok "report: skips with size and reason, redo list" || { bad "report skips"; echo "$OUT"; }
[ "$(echo "$OUT" | grep -c '^agent-gap')" = 1 ] && echo "$OUT" | grep -q "^agent-gap  local.lost  needs .*/home/Library/Application Support/tool/run$" \
  && ok "report names a launch agent whose program no copy item carries" || { bad "report agent gap"; echo "$OUT" | grep agent; }
[ "$(echo "$OUT" | grep '^undecided' | sed 's/.*\///' | tr '\n' ' ')" = "forgot " ] \
  && ok "report: only the undecided folder is listed (not Library, .DS_Store or planned ones)" || { bad "report undecided"; echo "$OUT"; }
grep -q '<b>1 / 3</b>folders complete' "$WORK/report.html" && grep -q 'forgot' "$WORK/report.html" && ! grep -qiE '<script|https?://' "$WORK/report.html" \
  && ok "report page written, self-contained" || bad "report page"
OUT=$($A $MOVER report --plan "$WORK/plan.json" --home "$H" --out "$WORK/report2.html" 2>&1)
[ "$(echo "$OUT" | grep -c '^copied     unchecked')" = 3 ] && ok "report without a relay marks folders unchecked" || { bad "report offline"; echo "$OUT"; }

# mover move: the whole plan in order; big folders tar then rsync, files rsync, tar-meta items
# keep extended attributes; --catch-up sends only what changed and leaves tar-meta items alone
MH="$WORK/mhome"; mkdir -p "$MH/big/sub" "$MH/apps/A.app" "$MH/cfg/inner"
for i in 1 2 3 4 5 6; do head -c $((RANDOM * 20)) /dev/urandom > "$MH/big/sub/b$i"; done
echo rc > "$MH/.rc"; echo inner > "$MH/cfg/inner/settings"; echo launcher > "$MH/apps/A.app/run"
xattr -w com.example.sig signed "$MH/apps/A.app/run"
cat > "$WORK/mplan.json" <<EOF
{"copy": [
  {"name": "dots", "src": ["~/.rc", "~/.gone"], "dest": "mv/"},
  {"name": "inner", "src": ["~/cfg/inner/settings"], "dest": "mv/inner/"},
  {"name": "big", "src": ["~/big/"], "dest": "mv/big/"},
  {"name": "apps", "src": ["~/apps/"], "dest": "mv/apps/", "mode": "tar-meta"}]}
EOF
limit 120 $B $MOVER recv --relay "$RELAY" --root "$WORK/dst" --parallel 2 2>"$WORK/recvm.err" &
RECVM=$!
wait_for 1 "waiting for the other Mac" "$WORK/recvm.err" 10
OUT=$(limit 100 $A $MOVER move --relay "$RELAY" --plan "$WORK/mplan.json" --home "$MH" --parallel 2 --tar-over-mb 0 2>&1)
[ -f "$WORK/dst/mv/.rc" ] && [ -f "$WORK/dst/mv/inner/settings" ] && [ "$(sums "$MH/big")" = "$(sums "$WORK/dst/mv/big")" ] \
  && echo "$OUT" | grep -q 'all 4 items sent' && ok "move sends every plan item" || { bad "move"; echo "$OUT"; }
echo "$OUT" | grep -q '\.gone does not exist, left out' && ok "move leaves out a missing source and still sends the rest" || { bad "move missing source"; echo "$OUT"; }
echo "$OUT" | grep -q 'big: tar pass' && echo "$OUT" | grep -q 'big: rsync pass' && ok "move sends a big folder as tar, then rsync" || { bad "move passes"; echo "$OUT"; }
[ "$(xattr -p com.example.sig "$WORK/dst/mv/apps/A.app/run" 2>/dev/null)" = signed ] && ok "move keeps extended attributes on a tar-meta item" || { bad "move tar-meta"; echo "$OUT"; }
echo changed >> "$MH/big/sub/b1"; echo new > "$MH/apps/A.app/new"
OUT=$(limit 100 $A $MOVER move --relay "$RELAY" --plan "$WORK/mplan.json" --home "$MH" --parallel 2 --tar-over-mb 0 --catch-up 2>&1)
OUT2=$(limit 100 $A $MOVER move --relay "$RELAY" --plan "$WORK/mplan.json" --home "$MH" --catch-up --only big 2>&1)
echo "$OUT2" | grep -q 'all 1 items sent' && ! echo "$OUT2" | grep -qE '^mover: (dots|inner|apps):' && ok "move --only sends just the named item" || { bad "move --only"; echo "$OUT2"; }
REP=$(limit 100 $A $MOVER report --relay "$RELAY" --plan "$WORK/mplan.json" --home "$MH" --out "$WORK/mreport.html" --parallel 2 2>&1)
echo "$REP" | grep -qE '^copied +done +dots ' && echo "$REP" | grep -qE '^copied +done +big ' && echo "$REP" | grep -qE '^copied +partial +apps ' \
  && ok "report checks items two at a time, a missing source does not fail its item" || { bad "parallel report"; echo "$REP"; }
kill $RECVM 2>/dev/null; wait $RECVM 2>/dev/null
[ "$(sums "$MH/big")" = "$(sums "$WORK/dst/mv/big")" ] && ! echo "$OUT" | grep -q 'tar pass' && [ ! -e "$WORK/dst/mv/apps/A.app/new" ] \
  && echo "$OUT" | grep -q 'apps: left out of the catch-up' && ok "move --catch-up sends changes by rsync only and leaves tar-meta items alone" || { bad "move catch-up"; echo "$OUT"; }

# Files on the phone itself: the desktop relay stands in for the phone, its folder for Downloads
OUT=$($A $MOVER pair --relay "$RELAY" 2>&1)
echo "$OUT" | grep -q 'no files feature yet' && ok "pair against an app without phone files says to update it" || { bad "pair, old app"; echo "$OUT"; }
OUT=$($A $MOVER phone ls --relay "$RELAY" 2>&1)
echo "$OUT" | grep -q 'not pinned the phone' && ok "phone ls before a phone key is pinned says to pair" || { bad "phone ls unpinned"; echo "$OUT"; }
PPORT=$((PORT+2)); PR=127.0.0.1:$PPORT; PF="$WORK/phone-files"
start_phone() {
  java -cp "$WORK/classes" dev.macmover.relay.DesktopMain --port "$PPORT" --approve auto --allowlist "$WORK/phone-allow.txt" \
    --phone-files "$PF" --phone-key "$WORK/phone-key.bin" >> "$WORK/phone.log" 2>&1 &
  PHONE_PID=$!
  for _ in 1 2 3 4 5 6 7 8 9 10; do grep -q "listening on port $PPORT" "$WORK/phone.log" 2>/dev/null && return 0; sleep 0.5; done; return 1
}
: > "$WORK/phone.log"; start_phone
OUT=$($A $MOVER pair --relay "$PR" 2>&1)
PHONE_CHECK=$(echo "$OUT" | sed -n 's/.*pinned ".*", check \([0-9 ]*\):.*/\1/p')
[ -n "$PHONE_CHECK" ] && [ -f "$WORK/a/phone.json" ] && ok "pair pins the phone's key and prints its check number ($PHONE_CHECK)" || { bad "pair pins phone key"; echo "$OUT"; }
mkdir -p "$WORK/pm" "$WORK/pgot"
head -c 300000 /dev/urandom > "$WORK/pm/big.bin"; echo hi > "$WORK/pm/a.txt"; : > "$WORK/pm/empty.txt"
OUT=$($A $MOVER phone put --relay "$PR" "$WORK/pm/big.bin" "$WORK/pm/a.txt" "$WORK/pm/empty.txt" "$WORK/pm/a.txt" 2>&1)
cmp -s "$WORK/pm/big.bin" "$PF/big.bin" && [ -f "$PF/empty.txt" ] && [ -f "$PF/a (1).txt" ] && echo "$OUT" | grep -q 'as "a (1).txt"' \
  && ok "phone put: multi-frame, empty and duplicate-named files stored intact" || { bad "phone put"; echo "$OUT"; ls -A "$PF"; }
OUT=$($A $MOVER phone ls --relay "$PR" 2>&1)
[ "$(echo "$OUT" | awk '{print $NF}' | tr '\n' ' ')" = "(1).txt a.txt big.bin empty.txt " ] && ok "phone ls lists the four files" || { bad "phone ls"; echo "$OUT"; }
echo old > "$WORK/pgot/big.bin"
OUT=$($A $MOVER phone get --relay "$PR" --to "$WORK/pgot" big.bin empty.txt 2>&1)
cmp -s "$WORK/pm/big.bin" "$WORK/pgot/big (1).bin" && [ "$(cat "$WORK/pgot/big.bin")" = old ] && [ -f "$WORK/pgot/empty.txt" ] \
  && ok "phone get copies intact and never overwrites a file on the Mac" || { bad "phone get"; echo "$OUT"; ls -A "$WORK/pgot"; }
OUT=$($A $MOVER phone get --relay "$PR" --to "$WORK/pgot" ../phone-key.bin 2>&1); RC=$?
[ $RC -ne 0 ] && echo "$OUT" | grep -q 'no file named phone-key.bin' && [ ! -e "$WORK/pgot/phone-key.bin" ] \
  && ok "phone get refuses a name outside the phone's folder" || { bad "phone get traversal"; echo "$OUT"; }
OUT=$($C $MOVER phone ls --relay "$PR" 2>&1)
cp "$WORK/a/phone.json" "$WORK/c/phone.json"
OUT=$($C $MOVER phone ls --relay "$PR" 2>&1)
echo "$OUT" | grep -q 'not approved on the phone' && ok "an unpaired Mac with the phone's key still gets nothing" || { bad "unpaired phone ls"; echo "$OUT"; }
# A tampering middleman: flip one byte inside the first file frame, Mac -> phone
TPORT=$((PORT+3))
# tamper_proxy up|down: flip byte 6000 of the stream Mac -> phone (up) or phone -> Mac (down)
tamper_proxy() {
  node -e '
    const net = require("net"); const [lp, tp] = process.argv.slice(1, 3).map(Number); const dir = process.argv[3];
    const flip = (n, d) => { if (n <= 6000 && n + d.length > 6000) { d = Buffer.from(d); d[6000 - n] ^= 1; } return d; };
    net.createServer((c) => { const u = net.connect(tp, "127.0.0.1"); let up = 0; let down = 0;
      c.on("data", (d) => { if (dir === "up") d = flip(up, d); up += d.length; u.write(d); });
      u.on("data", (d) => { if (dir === "down") d = flip(down, d); down += d.length; c.write(d); });
      c.on("error", () => u.destroy()); u.on("error", () => c.destroy()); c.on("close", () => u.destroy()); u.on("close", () => c.destroy()); }).listen(lp);
  ' "$TPORT" "$PPORT" "$1" &
  PROXY_PID=$!
}
tamper_proxy up
sleep 0.5
head -c 200000 /dev/urandom > "$WORK/pm/tampered.bin"
OUT=$(limit 30 $A $MOVER phone put --relay "127.0.0.1:$TPORT" "$WORK/pm/tampered.bin" 2>&1); RC=$?
sleep 0.5
[ $RC -ne 0 ] && [ ! -e "$PF/tampered.bin" ] && [ -z "$(ls -A "$PF" | grep '^\.partial')" ] && grep -q 'failed authentication' "$WORK/phone.log" \
  && ok "a tampered frame is refused and the half-written file is dropped" || { bad "tampered put"; echo "$OUT"; ls -A "$PF"; tail -3 "$WORK/phone.log"; }
kill $PROXY_PID 2>/dev/null; wait $PROXY_PID 2>/dev/null; PROXY_PID=""
tamper_proxy down
sleep 0.5
OUT=$(limit 30 $A $MOVER phone get --relay "127.0.0.1:$TPORT" --to "$WORK/pgot" big.bin 2>&1); RC=$?
[ $RC -ne 0 ] && echo "$OUT" | grep -q 'failed authentication' && [ ! -e "$WORK/pgot/big (2).bin" ] && [ -z "$(ls -A "$WORK/pgot" | grep 'mover-part')" ] \
  && ok "a tampered frame on the way back is refused and leaves no partial file on the Mac" || { bad "tampered get"; echo "$OUT"; ls -A "$WORK/pgot"; }
kill $PROXY_PID 2>/dev/null; wait $PROXY_PID 2>/dev/null; PROXY_PID=""
# The phone comes back with another key (reinstalled app, or an impostor): refused until the user re-pins
kill $PHONE_PID; wait $PHONE_PID 2>/dev/null; rm -f -- "${WORK:?}/phone-key.bin"; : > "$WORK/phone.log"; start_phone
OUT=$($A $MOVER phone ls --relay "$PR" 2>&1); RC=$?
[ $RC -ne 0 ] && echo "$OUT" | grep -q 'did not pin' && ok "a phone with a changed key is refused" || { bad "changed key, ls"; echo "$OUT"; cat "$WORK/phone.log"; }
cp "$WORK/a/phone.json" "$WORK/pin-before.json"
OUT=$($A $MOVER pair --relay "$PR" 2>&1); RC=$?
[ $RC -eq 0 ] && echo "$OUT" | grep -q 'phone files are off' && echo "$OUT" | grep -q 'mover phone forget' && cmp -s "$WORK/a/phone.json" "$WORK/pin-before.json" \
  && ok "pair still succeeds, keeps the old pin and names the fix" || { bad "changed key, pair"; echo "$OUT"; }
$A $MOVER phone forget 2>/dev/null; OUT=$($A $MOVER pair --relay "$PR" 2>&1 && $A $MOVER phone ls --relay "$PR" 2>&1)
echo "$OUT" | grep -q 'big.bin' && ok "after phone forget and pair, the new key works" || { bad "re-pin"; echo "$OUT"; }
kill $PHONE_PID 2>/dev/null; PHONE_PID=""

echo "---"
echo "$PASS passed, $FAIL failed"
[ $FAIL -eq 0 ]
