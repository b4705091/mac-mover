#!/usr/bin/env node
// Can two Macs whose firewalls block all incoming connections still reach each other directly?
// Neither side listens: both dial each other from a fixed port at about the same time. When the
// two SYNs cross, TCP joins them into one connection (simultaneous open), so no socket ever accepts
// an incoming call. Run on both Macs within a minute of each other
// (--wait, default 60 s), with the cable (Thunderbolt Bridge) or the same network between them:
//
//   Mac A:  node scripts/direct-probe.mjs --me 7301 --peer <B's address>:7302
//   Mac B:  node scripts/direct-probe.mjs --me 7302 --peer <A's address>:7301
//
// With no arguments it lists this Mac's addresses (a cable shows up as bridge0, 169.254.x.x).
// Connected, each side sends filler for --secs seconds (default 10) and reports what it received.
// Only random filler crosses: no files, no keys. Exit 0 connected, 1 not connected, 2 bad arguments.
import net from 'node:net';
import { networkInterfaces } from 'node:os';
import { randomBytes } from 'node:crypto';

const args = process.argv.slice(2);
const opt = (name, def) => { const i = args.indexOf(name); return i >= 0 ? args[i + 1] : def; };
const me = Number(opt('--me'));
const peer = opt('--peer');
const secs = Number(opt('--secs', 10));
const window = Number(opt('--wait', 60)) * 1000;
const localAddress = opt('--local');

if (!peer || !me) {
  console.log('This Mac\'s addresses (use the one on the link the two Macs share):');
  for (const [name, list] of Object.entries(networkInterfaces())) {
    for (const a of list) if (a.family === 'IPv4' && !a.internal) console.log(`  ${name.padEnd(8)} ${a.address}`);
  }
  console.log('\nUsage: node scripts/direct-probe.mjs --me PORT --peer ADDRESS:PORT [--secs N] [--wait N] [--local ADDRESS]');
  process.exit(peer || me ? 2 : 0);
}
const m = /^(.+):(\d+)$/.exec(peer);
if (!m) { console.error('--peer must be ADDRESS:PORT'); process.exit(2); }
const [, host, port] = m;

const log = (s) => console.log(`direct-probe: ${s}`);
const until = Date.now() + window;

function attempt() {
  return new Promise((resolve) => {
    const s = net.connect({ host, port: Number(port), localPort: me, localAddress });
    const done = (ok, why) => { s.removeAllListeners('error'); s.on('error', () => {}); resolve({ ok, s, why }); };
    s.setTimeout(Math.max(1000, until - Date.now()));
    s.once('connect', () => { s.setTimeout(0); done(true); });
    s.once('timeout', () => { s.destroy(); done(false, 'timed out'); });
    s.once('error', (e) => { s.destroy(); done(false, e.code || e.message); });
  });
}

log(`dialling ${host}:${port} from port ${me} for up to ${window / 1000} s; start the other Mac now`);
let last = '';
let conn = null;
while (Date.now() < until) {
  const r = await attempt();
  if (r.ok) { conn = r.s; break; }
  if (r.why !== last) { log(`not yet: ${r.why}`); last = r.why; }
  // A refusal comes back at once (no stealth mode): redial at once, so the two dials soon overlap.
  // Anything else (a drop, a timeout) gets a short pause.
  await new Promise((res) => setTimeout(res, r.why === 'ECONNREFUSED' ? 0 : 300));
}
if (!conn) {
  log('NOT CONNECTED: the firewall or the network dropped the crossing calls. Use the phone relay.');
  process.exit(1);
}
log(`CONNECTED to ${conn.remoteAddress}:${conn.remotePort} without either side listening`);

const chunk = randomBytes(1 << 20);
let got = 0;
let sent = 0;
const t0 = Date.now();
conn.on('data', (d) => { got += d.length; });
conn.on('error', () => {});
const stopAt = t0 + secs * 1000;
const pump = () => {
  while (Date.now() < stopAt) { sent += chunk.length; if (!conn.write(chunk)) return conn.once('drain', pump); }
  conn.end();
};
pump();
await new Promise((res) => { conn.on('close', res); setTimeout(res, (secs + 15) * 1000); });
const t = (Date.now() - t0) / 1000;
const mb = (n) => (n / 1e6).toFixed(0);
log(`sent ${mb(sent)} MB, received ${mb(got)} MB in ${t.toFixed(1)} s: ${(got / 1e6 / t).toFixed(0)} MB/s in, both directions at once`);
process.exit(0);
