#!/bin/bash
# Runs the bash blocks of client/agent.md, as served by a relay, on a throwaway HOME with
# no node on PATH: the closest this Mac gets to a fresh one. Downloads Node (~50 MB).
# Usage: scripts/rehearse-runbook.sh
set -u
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d "${TMPDIR:-/tmp}/mover-rehearse.XXXXXX")
PORT=17179
trap '[ -n "$RECV_PID" ] && pkill -P "$RECV_PID" 2>/dev/null; kill $RELAY_PID $RECV_PID 2>/dev/null; [ -n "${KEEP:-}" ] || rm -rf "${WORK:?}"' EXIT
RECV_PID=""
mkdir -p "$WORK/classes" "$WORK/home"
javac --release 11 -d "$WORK/classes" "$ROOT"/relay/src/main/java/dev/macmover/relay/*.java || exit 1
java -cp "$WORK/classes" dev.macmover.relay.DesktopMain --port $PORT --approve auto \
  --allowlist "$WORK/allow.txt" --client "$ROOT/client/mover.mjs" > "$WORK/relay.log" 2>&1 &
RELAY_PID=$!
sleep 1.5

curl --noproxy '*' -fsS "http://127.0.0.1:$PORT/agent.md" -o "$WORK/agent.md" || { echo "FAIL: relay does not serve agent.md"; exit 1; }
grep -q '{{' "$WORK/agent.md" && { echo "FAIL: placeholders left in agent.md"; exit 1; }
echo "ok   - relay serves agent.md with its address filled in"

# Pull the fenced bash blocks in order: 1 = node install, 2 = client, 3 = pair, 4 = recv
/usr/bin/perl -0ne 'my $i=0; while(/```bash\n(.*?)```/sg){ $i++; open(my $f, ">", "'"$WORK"'/step$i.sh"); print $f $1; }' "$WORK/agent.md"
FRESH="env -i HOME=$WORK/home PATH=/usr/bin:/bin:/usr/sbin:/sbin TMPDIR=${TMPDIR:-/tmp} \
  HTTPS_PROXY=${HTTPS_PROXY:-} https_proxy=${https_proxy:-} http_proxy=${http_proxy:-} NO_PROXY=${NO_PROXY:-} \
  MOVER_NAME=rehearsal-mac"
$FRESH /bin/bash -c 'command -v node' >/dev/null && { echo "FAIL: node already on the fresh PATH"; exit 1; }

$FRESH /bin/bash "$WORK/step1.sh" > "$WORK/step1.out" 2>&1 && grep -q '^v[0-9]' "$WORK/step1.out" \
  && echo "ok   - step 1 installs Node $(tail -1 "$WORK/step1.out") under ~/.local without sudo" \
  || { echo "FAIL: step 1"; cat "$WORK/step1.out"; exit 1; }
grep -q ': OK$' "$WORK/step1.out" && echo "ok   - step 1 verified the download checksum" || { echo "FAIL: no checksum OK"; exit 1; }
$FRESH /bin/bash "$WORK/step2.sh" > "$WORK/step2.out" 2>&1 && grep -q 'check number' "$WORK/step2.out" \
  && echo "ok   - step 2 fetches the client and prints the identity" || { echo "FAIL: step 2"; cat "$WORK/step2.out"; exit 1; }
$FRESH /bin/bash "$WORK/step3.sh" > "$WORK/step3.out" 2>&1 && grep -q approved "$WORK/step3.out" \
  && echo "ok   - step 3 pairs" || { echo "FAIL: step 3"; cat "$WORK/step3.out"; exit 1; }
$FRESH /bin/bash "$WORK/step4.sh" > "$WORK/step4.out" 2>&1 &
RECV_PID=$!
for i in $(seq 1 20); do grep -q 'waiting for the other Mac' "$WORK/step4.out" && break; sleep 0.5; done
grep -q 'waiting for the other Mac' "$WORK/step4.out" && echo "ok   - step 4 receiver is waiting" || { echo "FAIL: step 4"; cat "$WORK/step4.out"; exit 1; }

# The old Mac sends one file into the rehearsal home
mkdir -p "$WORK/src" && echo moved > "$WORK/src/hello.txt"
MOVER_HOME="$WORK/sender" MOVER_NAME=old-mac node "$ROOT/client/mover.mjs" pair --relay 127.0.0.1:$PORT 2>/dev/null
MOVER_HOME="$WORK/sender" MOVER_NAME=old-mac node "$ROOT/client/mover.mjs" send --relay 127.0.0.1:$PORT -a "$WORK/src/" inbox/ 2>/dev/null
[ "$(cat "$WORK/home/inbox/hello.txt" 2>/dev/null)" = moved ] && echo "ok   - a file sent from the old Mac lands in the new home" || { echo "FAIL: file not received"; cat "$WORK/step4.out"; exit 1; }
echo "runbook rehearsal passed"
