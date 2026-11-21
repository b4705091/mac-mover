#!/usr/bin/env node
// mover: copy files between two Macs through a relay both of them dial out to.
// The relay (the Android app) only splices TCP streams; the two Macs authenticate
// each other and encrypt end to end, so the relay sees ciphertext only.
// No dependencies: Node >= 20 and the system /usr/bin/rsync.
import {
  createCipheriv, createDecipheriv, createHash, createPrivateKey, createPublicKey,
  createECDH, generateKeyPairSync, hkdfSync, randomBytes, sign, verify,
} from 'node:crypto';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import {
  appendFileSync, chmodSync, existsSync, lstatSync, lutimesSync, mkdirSync, readdirSync, readFileSync, realpathSync,
  statSync, utimesSync, writeFileSync,
} from 'node:fs';
import { connect } from 'node:net';
import { deflateRawSync, inflateRawSync } from 'node:zlib';
import { homedir, hostname } from 'node:os';
import { basename, isAbsolute, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export const DEFAULT_PORT = 7177;
const RSYNC = process.env.MOVER_RSYNC || '/usr/bin/rsync';
const CONFIG_DIR = process.env.MOVER_HOME || join(homedir(), '.config', 'mac-mover');
const MAX_PAYLOAD = 64 * 1024;
const F = { HELLO: 1, DATA: 2, STDERR: 3, EOF: 4, EXIT: 5, CMD: 6, DATAZ: 7 }; // DATAZ: raw-deflated DATA

const log = (...a) => process.stderr.write(`mover: ${a.join(' ')}\n`);

// ---------- identity ----------

export function loadIdentity(name) {
  const file = join(CONFIG_DIR, 'identity.pem');
  if (!existsSync(file)) {
    mkdirSync(CONFIG_DIR, { recursive: true, mode: 0o700 });
    const { privateKey } = generateKeyPairSync('ec', { namedCurve: 'P-256' });
    writeFileSync(file, privateKey.export({ type: 'pkcs8', format: 'pem' }), { mode: 0o600 });
    chmodSync(file, 0o600);
  }
  const privateKey = createPrivateKey(readFileSync(file));
  const pub = createPublicKey(privateKey).export({ type: 'spki', format: 'der' });
  return { privateKey, pub, name: name || process.env.MOVER_NAME || hostname().replace(/\.local$/, '') };
}

/** Six digits both screens show, so a person can see they approve the right key. */
export function checkNumber(pubDer) {
  const h = createHash('sha256').update(pubDer).digest();
  return String(h.readUInt32BE(0) % 1000000).padStart(6, '0').replace(/(\d{3})(\d{3})/, '$1 $2');
}

export function fingerprint(pubDer) {
  return createHash('sha256').update(pubDer).digest('hex').slice(0, 16);
}

const b64 = (b) => Buffer.from(b).toString('base64');
const unb64 = (s) => Buffer.from(s, 'base64');

// ---------- buffered socket reader ----------

class Reader {
  constructor(sock) {
    this.sock = sock; this.bufs = []; this.len = 0; this.ended = false; this.err = null; this.wake = null;
    sock.on('data', (d) => { this.bufs.push(d); this.len += d.length; if (this.len > 8 << 20) sock.pause(); this.#notify(); });
    sock.on('end', () => { this.ended = true; this.#notify(); });
    sock.on('close', () => { this.ended = true; this.#notify(); });
    sock.on('error', (e) => { this.err = e; this.#notify(); });
  }
  #notify() { const w = this.wake; this.wake = null; if (w) w(); }
  async #need(n) {
    while (this.len < n) {
      if (this.err) throw this.err;
      if (this.ended) throw new Error('connection closed');
      await new Promise((r) => { this.wake = r; });
    }
  }
  #take(n) {
    const out = Buffer.allocUnsafe(n);
    let off = 0;
    while (off < n) {
      const b = this.bufs[0];
      const k = Math.min(b.length, n - off);
      b.copy(out, off, 0, k);
      off += k;
      if (k === b.length) this.bufs.shift(); else this.bufs[0] = b.subarray(k);
    }
    this.len -= n;
    if (this.len < 2 << 20 && this.sock.isPaused()) this.sock.resume();
    return out;
  }
  async exact(n) { await this.#need(n); return this.#take(n); }
  async line(max = 8192) {
    for (;;) {
      const all = Buffer.concat(this.bufs);
      const i = all.indexOf(10);
      if (i >= 0) { this.bufs = [all]; this.len = all.length; return this.#take(i + 1).toString('utf8').trimEnd(); }
      if (all.length > max) throw new Error('line too long');
      this.bufs = [all];
      await this.#need(all.length + 1);
    }
  }
}

/** Write with backpressure; rejects, rather than hangs, when the stream is or becomes closed. */
function writeAll(stream, buf) {
  return new Promise((resolve, reject) => {
    if (stream.destroyed || stream.writableEnded) { reject(new Error('stream closed')); return; }
    const cleanup = () => { stream.off('drain', onDrain); stream.off('close', onClose); stream.off('error', onError); };
    const onDrain = () => { cleanup(); resolve(); };
    const onClose = () => { cleanup(); reject(new Error('stream closed')); };
    const onError = (e) => { cleanup(); reject(e); };
    stream.on('close', onClose);
    stream.on('error', onError);
    if (stream.write(buf)) { cleanup(); resolve(); } else stream.on('drain', onDrain);
  });
}

// ---------- relay protocol ----------

function parseRelay(addr) {
  const m = /^\[?([^\]]+?)\]?(?::(\d+))?$/.exec(addr || '');
  if (!m) throw new Error(`bad relay address ${addr}`);
  return { host: m[1], port: Number(m[2] || process.env.MOVER_PORT || DEFAULT_PORT) };
}

async function openRelay(addr) {
  const { host, port } = parseRelay(addr);
  const sock = connect({ host, port });
  sock.setNoDelay(true);
  sock.setKeepAlive(true, 30000);
  await Promise.race([
    once(sock, 'connect'),
    new Promise((_, rej) => setTimeout(() => rej(new Error(`cannot reach the relay at ${host}:${port} (is the phone app running and this Mac on its network?)`)), 10000)),
  ]).catch((e) => { sock.destroy(); throw e.code ? new Error(`cannot reach the relay at ${host}:${port}: ${e.code}`) : e; });
  return { sock, rd: new Reader(sock) };
}

function relayError(line) {
  const why = line.replace(/^ERR\s*/, '');
  const hints = {
    'not-paired': 'this Mac is not approved on the phone yet; run: mover pair --relay <phone-ip>',
    denied: 'the phone denied the pairing request',
    timeout: 'nobody answered on the phone in time',
    busy: 'another transfer to that Mac is running',
    replaced: 'another receiver on this Mac took over; this one stops',
  };
  return new Error(hints[why] || `relay refused: ${why}`);
}

export async function pair(addr, id) {
  const { sock, rd } = await openRelay(addr);
  sock.write(`MOVER2 PAIR ${b64(Buffer.from(id.name))} ${b64(id.pub)}\n`);
  log(`asked the phone to pair "${id.name}". On the phone, approve it if it shows check number ${checkNumber(id.pub)}.`);
  const line = await rd.line();
  sock.destroy();
  if (!line.startsWith('OK')) throw relayError(line);
  return line.slice(3).trim();
}

/**
 * hints are plain facts for the phone's progress display (total bytes, a label, compression).
 * They cross the relay unencrypted; the files themselves never do.
 */
async function authenticate(addr, id, role, peerFp, hints = {}) {
  const { sock, rd } = await openRelay(addr);
  const extra = [];
  if (peerFp) extra.push(peerFp);
  if (hints.total > 0) extra.push(`total=${Math.round(hints.total)}`);
  if (hints.label) extra.push(`label=${b64(Buffer.from(String(hints.label).slice(0, 80)))}`);
  if (hints.zip) extra.push('zip=1');
  if (hints.slot !== undefined) extra.push(`slot=${hints.slot}`);
  sock.write(`MOVER2 AUTH ${role} ${b64(id.pub)}${extra.map((t) => ` ${t}`).join('')}\n`);
  let line = await rd.line();
  if (!line.startsWith('CHAL ')) { sock.destroy(); throw relayError(line); }
  const chal = unb64(line.slice(5));
  const sig = sign('sha256', Buffer.concat([Buffer.from('mover2-relay|'), chal]), id.privateKey);
  sock.write(`SIG ${b64(sig)}\n`);
  line = await rd.line();
  if (line === 'WAIT') { if (role === 'recv') log('paired and waiting for the other Mac...'); line = await rd.line(); }
  if (!line.startsWith('OK ')) { sock.destroy(); throw relayError(line); }
  const [, peerName, peerPub] = line.split(' ');
  return { sock, rd, peer: { name: unb64(peerName).toString('utf8'), pub: unb64(peerPub) } };
}

// ---------- end-to-end channel ----------

function frameKey(secret, salt, info) {
  return Buffer.from(hkdfSync('sha256', secret, salt, info, 32));
}

function nonce(ctr) {
  const n = Buffer.alloc(12);
  n.writeBigUInt64BE(BigInt(ctr), 4);
  return n;
}

export class Channel {
  constructor(sock, rd, sendKey, recvKey) {
    Object.assign(this, { sock, rd, sendKey, recvKey, sendCtr: 0, recvCtr: 0, chain: Promise.resolve() });
  }

  /** Mutual authentication with the peer's paired key, then ephemeral ECDH. */
  static async establish(sock, rd, id, peer, role) {
    const ecdh = createECDH('prime256v1');
    const eph = ecdh.generateKeys();
    const sig = sign('sha256', Buffer.concat([Buffer.from(`mover2-e2e|${role}|`), eph]), id.privateKey);
    const hello = Buffer.alloc(4);
    hello.writeUInt16BE(eph.length, 0); hello.writeUInt16BE(sig.length, 2);
    sock.write(Buffer.concat([hello, eph, sig]));
    const h = await rd.exact(4);
    const peerEph = await rd.exact(h.readUInt16BE(0));
    const peerSig = await rd.exact(h.readUInt16BE(2));
    const peerRole = role === 'send' ? 'recv' : 'send';
    const peerKey = createPublicKey({ key: peer.pub, format: 'der', type: 'spki' });
    if (!verify('sha256', Buffer.concat([Buffer.from(`mover2-e2e|${peerRole}|`), peerEph]), peerKey, peerSig)) {
      throw new Error('the other Mac failed to prove its paired key; stopping');
    }
    const secret = ecdh.computeSecret(peerEph);
    const salt = role === 'send' ? Buffer.concat([eph, peerEph]) : Buffer.concat([peerEph, eph]);
    const s2r = frameKey(secret, salt, 'mover2 send->recv');
    const r2s = frameKey(secret, salt, 'mover2 recv->send');
    const ch = role === 'send' ? new Channel(sock, rd, s2r, r2s) : new Channel(sock, rd, r2s, s2r);
    await ch.send(F.HELLO, Buffer.from('mover2'));
    const { type, payload } = await ch.recv();
    if (type !== F.HELLO || payload.toString() !== 'mover2') throw new Error('handshake failed');
    return ch;
  }

  send(type, payload = Buffer.alloc(0)) {
    const run = async () => {
      for (let off = 0; ; off += MAX_PAYLOAD) {
        const part = payload.subarray(off, off + MAX_PAYLOAD);
        const c = createCipheriv('aes-256-gcm', this.sendKey, nonce(this.sendCtr++));
        const body = Buffer.concat([c.update(Buffer.from([type])), c.update(part), c.final(), c.getAuthTag()]);
        const hdr = Buffer.alloc(4); hdr.writeUInt32BE(body.length, 0);
        this.wireOut = (this.wireOut || 0) + body.length + 4;
        await writeAll(this.sock, Buffer.concat([hdr, body]));
        if (off + MAX_PAYLOAD >= payload.length) return;
      }
    };
    this.chain = this.chain.then(run);
    return this.chain;
  }

  /**
   * Sends stream bytes. With compression on (this.z), each piece is deflated on its own
   * (deflate's window is 32 KB, so little is lost) and sent only when that saves at least
   * 10 %; after 8 pieces in a row that do not, it stops trying for the next 64, so packed
   * files and media cost almost no CPU.
   */
  async sendData(buf) {
    this.plainOut = (this.plainOut || 0) + buf.length;
    for (let off = 0; off < buf.length; off += MAX_PAYLOAD) {
      const part = buf.subarray(off, off + MAX_PAYLOAD);
      if (this.z && !(this.zSkip > 0)) {
        const c = deflateRawSync(part, { level: 1 });
        if (c.length < part.length * 0.9) { this.zMiss = 0; await this.send(F.DATAZ, c); continue; }
        this.zMiss = (this.zMiss || 0) + 1;
        if (this.zMiss >= 8) { this.zSkip = 64; this.zMiss = 0; }
      } else if (this.zSkip > 0) {
        this.zSkip--;
      }
      await this.send(F.DATA, part);
    }
  }

  async recv() {
    let f = await this.#recvFrame();
    if (f.type === F.DATAZ) f = { type: F.DATA, payload: inflateRawSync(f.payload, { maxOutputLength: MAX_PAYLOAD }) };
    if (f.type === F.DATA) this.plainIn = (this.plainIn || 0) + f.payload.length;
    return f;
  }

  async #recvFrame() {
    const n = (await this.rd.exact(4)).readUInt32BE(0);
    if (n < 17 || n > MAX_PAYLOAD + 17) throw new Error(`bad frame length ${n}`);
    const body = await this.rd.exact(n);
    const d = createDecipheriv('aes-256-gcm', this.recvKey, nonce(this.recvCtr++));
    d.setAuthTag(body.subarray(n - 16));
    let plain;
    try { plain = Buffer.concat([d.update(body.subarray(0, n - 16)), d.final()]); } catch {
      throw new Error('a frame failed authentication; the stream was altered');
    }
    return { type: plain[0], payload: plain.subarray(1) };
  }
}

// ---------- receiver: what the sender may run here ----------

const SAFE_LONG = new Set([
  '--server', '--partial', '--dirs', '--numeric-ids', '--size-only', '--ignore-existing', '--existing',
  '--ignore-times', '--whole-file', '--inplace', '--append', '--compress', '--times', '--perms', '--owner',
  '--group', '--devices', '--specials', '--links', '--recursive', '--verbose', '--one-file-system',
  '--hard-links', '--sparse', '--omit-dir-times', '--delay-updates', '--checksum', '--update', '--dry-run',
  '--executability', '--xattrs', '--acls', '--safe-links', '--copy-links', '--copy-dirlinks',
]);
const SAFE_LONG_VALUE = /^--(log-format|out-format|modify-window|max-size|min-size|timeout|block-size|protocol|compress-level)=[\w.]+$/;
const DELETE_LONG = /^--(delete|delete-before|delete-during|delete-after|delete-delay|delete-excluded)$/;

/** Returns the argv to run, or throws with the reason the sender's command was refused. */
export function validateServerArgs(argv, root, { allowDelete = false } = {}) {
  if (argv[0] !== 'rsync' || argv[1] !== '--server') throw new Error(`refused command: ${argv.slice(0, 2).join(' ')}`);
  const out = ['--server'];
  let i = 2;
  for (; i < argv.length && argv[i] !== '.'; i++) {
    const a = argv[i];
    if (a === '--sender') throw new Error('refused: the other Mac asked to read files from this one');
    if (SAFE_LONG.has(a) || SAFE_LONG_VALUE.test(a)) { out.push(a); continue; }
    if (DELETE_LONG.test(a)) {
      if (!allowDelete) throw new Error(`refused ${a}: start the receiver with --allow-delete to let the sender delete files here`);
      out.push(a); continue;
    }
    if (/^-[A-Za-z.]+$/.test(a) && !/[TM]/.test(a)) { out.push(a); continue; }
    throw new Error(`refused option ${a}`);
  }
  if (argv[i] !== '.' || i + 1 >= argv.length) throw new Error('refused: no destination');
  out.push('.');
  for (const dest of argv.slice(i + 1)) {
    const abs = resolveDest(dest, root);
    out.push(abs + (dest.endsWith('/') && !abs.endsWith('/') ? '/' : ''));
  }
  return out;
}

/** Resolves a destination the sender named, refusing anything outside root. */
export function resolveDest(dest, root) {
  const rootAbs = resolve(root);
  const expanded = dest === '~' ? homedir() : dest.startsWith('~/') ? join(homedir(), dest.slice(2)) : dest;
  const abs = isAbsolute(expanded) ? resolve(expanded) : resolve(rootAbs, expanded);
  const rel = relative(rootAbs, abs);
  if (rel.startsWith('..') || isAbsolute(rel)) throw new Error(`refused destination ${dest}: outside ${rootAbs}`);
  return abs;
}

/** Turns the sender's command into [program, args, label], or throws why it is refused. */
export function planReceive(cmd, opts) {
  if (cmd.kind === 'rsync') {
    const args = validateServerArgs(cmd.argv, opts.root, opts);
    return [RSYNC, args, `rsync into ${args[args.length - 1]}`];
  }
  if (cmd.kind === 'tar') {
    if (typeof cmd.dest !== 'string' || !cmd.dest) throw new Error('refused: no destination');
    const abs = resolveDest(cmd.dest, opts.root);
    mkdirSync(abs, { recursive: true });
    // bsdtar extracts securely by default: no absolute paths, no "..", no writing through symlinks.
    return ['/usr/bin/tar', ['-x', '-p', '-f', '-', '-C', abs], `tar into ${abs}`];
  }
  throw new Error(`refused command kind ${cmd.kind}`);
}

async function serveOne(addr, id, opts, slot = 0) {
  const { sock, rd, peer } = await authenticate(addr, id, 'recv', undefined, { slot });
  const ch = await Channel.establish(sock, rd, id, peer, 'recv');
  log(`connected to "${peer.name}" (check ${checkNumber(peer.pub)})`);
  const first = await ch.recv();
  if (first.type !== F.CMD) throw new Error('protocol: expected a command');
  const text = first.payload.toString('utf8');
  let program; let args; let label;
  const t0 = Date.now();
  try {
    const cmd = text.startsWith('{') ? JSON.parse(text) : { kind: 'rsync', argv: text.split('\0') };
    if (cmd.kind === 'note') {
      const note = String(cmd.text || '').slice(0, 2000);
      log(`note from "${peer.name}": ${note}`);
      journal({ from: peer.name, kind: 'note', text: note, status: 0 });
      await ch.send(F.EXIT, Buffer.from([0, 0, 0, 0]));
      sock.end();
      return { status: 0, dryRun: false };
    }
    if (cmd.kind === 'times') {
      const root = resolveDest(String(cmd.dest || ''), opts.root);
      const parts = [];
      for (;;) {
        const { type, payload } = await ch.recv();
        if (type === F.DATA) parts.push(payload);
        else if (type === F.EOF) break;
        else throw new Error(`protocol: unexpected frame ${type}`);
      }
      const entries = JSON.parse(Buffer.concat(parts).toString('utf8'));
      const r = applyTimes(root, Array.isArray(entries) ? entries : []);
      const msg = `created dates set on ${r.set} items (${r.unchanged} already right, ${r.missing} not found or changed)`;
      log(msg);
      await ch.send(F.STDERR, Buffer.from(`mover (receiver): ${msg}\n`));
      await ch.send(F.EXIT, Buffer.from([0, 0, 0, 0]));
      sock.end();
      return { status: 0, dryRun: false };
    }
    ch.z = !!cmd.z;
    [program, args, label] = planReceive(cmd, opts);
  } catch (e) {
    await ch.send(F.STDERR, Buffer.from(`mover (receiver): ${e.message}\n`));
    await ch.send(F.EXIT, Buffer.from([0, 0, 0, 1]));
    sock.end();
    journal({ from: peer.name, kind: 'refused', error: e.message, status: 1 });
    throw e;
  }
  // A dry run (the sender's progress scan or a check) does not count as the transfer --once waits for.
  const dryRun = program === RSYNC && args.some((a) => a === '--dry-run' || /^-[a-zA-Z]*n[a-zA-Z]*$/.test(a));
  log(`running ${dryRun ? 'a dry run of ' : ''}${label}${ch.z ? ' (compressed)' : ''}`);
  const child = spawn(program, args, { cwd: resolve(opts.root), stdio: ['pipe', 'pipe', 'pipe'] });
  const exited = new Promise((res) => {
    child.on('exit', (c, s) => res([c, s]));
    child.on('error', (e) => {
      const msg = `mover (receiver): cannot start ${program}: ${e.message}\n`;
      process.stderr.write(msg);
      ch.send(F.STDERR, Buffer.from(msg)).catch(() => {});
      res([127, null]);
    });
  });
  const outDone = (async () => { for await (const b of child.stdout) await ch.sendData(b); })();
  const errDone = (async () => { for await (const b of child.stderr) { process.stderr.write(b); await ch.send(F.STDERR, b); } })();
  const pump = (async () => {
    for (;;) {
      const { type, payload } = await ch.recv();
      if (type === F.DATA) await writeAll(child.stdin, payload);
      else if (type === F.EOF) { child.stdin.end(); return; }
      else throw new Error(`protocol: unexpected frame ${type}`);
    }
  })();
  pump.catch((e) => { log(`connection lost: ${e.message}`); child.kill('SIGTERM'); });
  const [code, signal] = await exited;
  await Promise.allSettled([outDone, errDone]);
  const status = code ?? (signal ? 128 : 1);
  const b = Buffer.alloc(4); b.writeUInt32BE(status, 0);
  await ch.send(F.EXIT, b).catch(() => {});
  sock.end();
  log(`${dryRun ? 'dry run' : label.split(' ')[0]} finished with status ${status}`);
  if (!dryRun) {
    journal({ from: peer.name, kind: label.split(' ')[0], dest: args[args.length - 1], status, bytes: ch.plainIn || 0, seconds: Math.round((Date.now() - t0) / 1000) });
  }
  return { status, dryRun };
}

/** One JSON line per received transfer or note, so an agent on this Mac can tell what arrived. */
function journal(entry) {
  try {
    mkdirSync(CONFIG_DIR, { recursive: true });
    appendFileSync(join(CONFIG_DIR, 'received.log'), `${JSON.stringify({ time: new Date().toISOString(), ...entry })}\n`);
  } catch { /* best effort */ }
}

/** Waits on opts.parallel slots at once, so a --parallel sender can run that many streams. */
export async function receive(addr, id, opts) {
  const n = opts.parallel || 1;
  await Promise.all(Array.from({ length: n }, (_, slot) => receiveLoop(addr, id, opts, slot)));
}

async function receiveLoop(addr, id, opts, slot) {
  for (;;) {
    let dryRun = false;
    try {
      ({ dryRun } = await serveOne(addr, id, opts, slot));
    } catch (e) {
      log(e.message);
      if (/not approved|denied|took over/.test(e.message)) throw e;
      await new Promise((r) => setTimeout(r, 2000));
    }
    if (opts.once && !dryRun) return;
  }
}

// ---------- sender side: rsync's remote shell ----------

async function rsh(host, cmd, id) {
  const addr = process.env.MOVER_RELAY || host;
  const { sock, rd, peer } = await authenticate(addr, id, 'send', process.env.MOVER_PEER, {
    total: Number(process.env.MOVER_TOTAL || 0), label: process.env.MOVER_LABEL, zip: process.env.MOVER_ZIP === '1',
  });
  const ch = await Channel.establish(sock, rd, id, peer, 'send');
  if (!process.env.MOVER_QUIET) log(`connected to "${peer.name}" (check ${checkNumber(peer.pub)})`);
  ch.z = process.env.MOVER_ZIP === '1';
  await ch.send(F.CMD, Buffer.from(JSON.stringify({ kind: 'rsync', argv: cmd, z: ch.z })));
  const stopProgress = reportProgress(ch, process.env.MOVER_PROGRESS);
  (async () => {
    for await (const b of process.stdin) await ch.sendData(b);
    await ch.send(F.EOF);
  })().catch((e) => log(`send failed: ${e.message}`));
  try {
    return await drainReplies(ch, sock);
  } finally {
    stopProgress();
  }
}

/** Reads the receiver's replies until its exit status. */
async function drainReplies(ch, sock) {
  for (;;) {
    const { type, payload } = await ch.recv();
    if (type === F.DATA) await writeAll(process.stdout, payload);
    else if (type === F.STDERR) process.stderr.write(payload);
    else if (type === F.EXIT) {
      sock.end();
      await new Promise((r) => process.stdout.write('', r));
      return payload.readUInt32BE(0);
    } else throw new Error(`protocol: unexpected frame ${type}`);
  }
}

/** rsh runs under rsync, so it hands its byte counts to `mover send` through a small file. */
function reportProgress(ch, file) {
  if (!file) return () => {};
  const write = () => { try { writeFileSync(file, `${ch.plainOut || 0} ${ch.wireOut || 0}\n`); } catch { /* best effort */ } };
  const t = setInterval(write, 500);
  return () => { clearInterval(t); write(); };
}

// ---------- progress ----------

const human = (n) => {
  const u = ['B', 'KB', 'MB', 'GB', 'TB'];
  let i = 0;
  while (n >= 1000 && i < u.length - 1) { n /= 1000; i++; }
  return `${n.toFixed(n < 10 && i ? 1 : 0)} ${u[i]}`;
};
const clock = (s) => (s >= 3600 ? `${Math.floor(s / 3600)}h${String(Math.floor((s % 3600) / 60)).padStart(2, '0')}m`
  : s >= 60 ? `${Math.floor(s / 60)}m${String(Math.floor(s % 60)).padStart(2, '0')}s` : `${Math.ceil(s)}s`);

/** Prints "done / total  pct  rate  ETA" every second (a single rewritten line on a terminal). */
export function progressPrinter(total, read) {
  const tty = process.stderr.isTTY;
  const t0 = Date.now();
  const samples = [];
  let last = 0;
  const tick = (final) => {
    const { plain, wire } = read();
    const now = Date.now();
    samples.push([now, plain]);
    while (samples.length > 1 && now - samples[0][0] > 10000) samples.shift();
    const [ts, ps] = samples[0];
    const rate = now > ts ? ((plain - ps) * 1000) / (now - ts) : 0;
    const pct = total > 0 ? Math.min(100, (plain * 100) / total) : 0;
    const eta = rate > 0 && total > plain ? clock((total - plain) / rate) : final ? '-' : '?';
    const zip = wire > 0 && plain > 0 && wire < plain * 0.95 ? `  wire ${human(wire)} (${Math.round((wire * 100) / plain)}%)` : '';
    const line = final
      ? `sent ${human(plain)} in ${clock((now - t0) / 1000)}, ${human((plain * 1000) / Math.max(1, now - t0))}/s${zip}`
      : `${human(plain)} / ${human(total)}  ${pct.toFixed(0)}%  ${human(rate)}/s  ETA ${eta}${zip}`;
    if (tty) process.stderr.write(`\r\x1b[K${line}${final ? '\n' : ''}`);
    else if (final || now - last >= 10000) { process.stderr.write(`${line}\n`); last = now; }
  };
  const t = setInterval(() => tick(false), 1000);
  return () => { clearInterval(t); tick(true); };
}

/** Sum of file sizes under the sources, skipping simple --exclude patterns (name or glob). */
/** A name test for simple --exclude patterns (a name or a glob, matched against each name). */
export function excluder(excludes = []) {
  const res = excludes.map((p) => new RegExp(`^${p.replace(/\/+$/, '').replace(/[.+^${}()|[\]\\]/g, '\\$&')
    .replace(/\*/g, '[^/]*').replace(/\?/g, '[^/]')}$`));
  return (name) => res.some((r) => r.test(name));
}

export function localTotal(sources, excludes = []) {
  const skip = excluder(excludes);
  let total = 0;
  const walk = (p) => {
    let st;
    try { st = lstatSync(p); } catch { return; }
    if (st.isDirectory()) {
      let names = [];
      try { names = readdirSync(p); } catch { return; }
      for (const n of names) if (!skip(n)) walk(join(p, n));
    } else if (st.isFile()) total += st.size;
  };
  for (const s of sources) walk(s);
  return total;
}

// ---------- sender ----------

/** Splits mover's own send options from the rsync ones. */
function sendOptions(args) {
  const o = {
    zip: !!takeOpt(args, '--zip', false),
    tarMeta: !!takeOpt(args, '--tar-meta', false),
    tar: !!takeOpt(args, '--tar', false),
    progress: !takeOpt(args, '--no-progress', false),
    keepCreated: !!takeOpt(args, '--keep-created', false),
    parallel: Math.max(1, Math.min(16, Number(takeOpt(args, '--parallel') || 1) || 1)),
  };
  if (o.tarMeta) o.tar = true;
  if (args[0] === '--') args.shift();
  // A dry run of the caller's own has nothing to measure.
  if (args.some((a) => a === '--dry-run' || /^-[a-zA-Z]*n[a-zA-Z]*$/.test(a))) { o.progress = false; o.keepCreated = false; }
  return o;
}

/** The caller's arguments as rsync flags, excludes, sources and the destination. */
function splitArgs(args) {
  const dest = args[args.length - 1];
  const rest = args.slice(0, -1);
  const flags = []; const excludes = []; const sources = [];
  for (let i = 0; i < rest.length; i++) {
    const a = rest[i];
    if (a === '--exclude') { excludes.push(rest[i + 1]); flags.push(a, rest[++i]); }
    else if (a.startsWith('--exclude=')) { excludes.push(a.slice(10)); flags.push(a); }
    else if (a.startsWith('-')) flags.push(a);
    else sources.push(a.replace(/^~(?=\/|$)/, homedir()));
  }
  return { flags, excludes, sources, dest };
}

async function send(addr, args) {
  const opts = sendOptions(args);
  if (args.length < 2) throw new Error('usage: mover send --relay IP [--zip] [--tar] [--parallel N] [--keep-created] [rsync options] SRC... DEST');
  let code;
  if (opts.parallel > 1) code = await sendParallel(addr, args, opts);
  else if (opts.tar) code = await sendTar(addr, args, opts);
  else code = await sendRsync(addr, args, opts);
  if (code === 0 && opts.keepCreated) code = await sendTimes(addr, args, opts);
  return code;
}

/**
 * Splits one source folder's entries into N groups of about equal size and sends them at once,
 * one stream each: openrsync and the per-stream encryption each use one CPU core, so several
 * streams go faster until the phone's Wi-Fi is the limit. The receiver needs --parallel N too.
 */
async function sendParallel(addr, args, opts) {
  const { flags, excludes, sources, dest } = splitArgs(args);
  if (sources.length !== 1 || !statSync(sources[0]).isDirectory()) throw new Error('--parallel takes one source folder');
  const src = resolve(sources[0]);
  const skip = excluder(excludes);
  const entries = readdirSync(src).filter((n) => !skip(n)).map((n) => ({ n, size: localTotal([join(src, n)], excludes) }));
  entries.sort((a, b) => b.size - a.size);
  const groups = Array.from({ length: Math.min(opts.parallel, Math.max(1, entries.length)) }, () => ({ size: 0, names: [] }));
  for (const e of entries) {
    const g = groups.reduce((m, x) => (x.size < m.size ? x : m));
    g.names.push(e.n); g.size += e.size;
  }
  const live = groups.filter((g) => g.names.length);
  const total = live.reduce((s, g) => s + g.size, 0);
  log(`${entries.length} entries, ${human(total)}, in ${live.length} parallel streams`);
  mkdirSync(CONFIG_DIR, { recursive: true });
  const files = live.map((_, i) => join(CONFIG_DIR, `progress-${process.pid}-${i}`));
  const read = () => files.reduce((acc, f) => {
    try { const [p, w] = readFileSync(f, 'utf8').trim().split(' ').map(Number); acc.plain += p || 0; acc.wire += w || 0; } catch { /* not started */ }
    return acc;
  }, { plain: 0, wire: 0 });
  const stop = opts.progress ? progressPrinter(total, read) : () => {};
  const self = fileURLToPath(import.meta.url);
  const mode = [...(opts.zip ? ['--zip'] : []), ...(opts.tarMeta ? ['--tar-meta'] : opts.tar ? ['--tar'] : [])];
  const codes = await Promise.all(live.map((g, i) => {
    const child = spawn(process.execPath, [self, 'send', '--relay', addr, '--no-progress', ...mode, ...flags,
      ...g.names.map((n) => join(src, n)), dest], {
      stdio: ['ignore', 'inherit', 'inherit'],
      env: { ...process.env, MOVER_PROGRESS_CHILD: files[i], MOVER_TOTAL: String(g.size), MOVER_LABEL: `${dest} ${i + 1}/${live.length}`, MOVER_QUIET: '1' },
    });
    return once(child, 'exit').then(([c]) => c ?? 1);
  }));
  stop();
  for (const f of files) { try { writeFileSync(f, ''); } catch { /* ignore */ } }
  return codes.find((c) => c !== 0) ?? 0;
}

/** Created dates do not survive a copy; this sends them after the files, for the receiver to set. */
async function sendTimes(addr, args, opts) {
  const { excludes, sources, dest } = splitArgs(args);
  // Every mode follows rsync: SRC/ puts its contents into DEST, SRC lands as DEST/SRC.
  const entries = collectTimes(sources, excludes);
  const id = loadIdentity();
  const { sock, rd, peer } = await authenticate(addr, id, 'send', process.env.MOVER_PEER, { label: `${dest} dates` });
  const ch = await Channel.establish(sock, rd, id, peer, 'send');
  ch.z = true;
  await ch.send(F.CMD, Buffer.from(JSON.stringify({ kind: 'times', dest })));
  await ch.sendData(Buffer.from(JSON.stringify(entries)));
  await ch.send(F.EOF);
  return drainReplies(ch, sock);
}

/** [relative path, created ms, modified ms] for everything under the sources, as it lands in DEST. */
export function collectTimes(sources, excludes = [], asContents = (s) => s.endsWith('/')) {
  const skip = excluder(excludes);
  const out = [];
  const walk = (abs, rel) => {
    let st;
    try { st = lstatSync(abs); } catch { return; }
    if (!(st.isFile() || st.isDirectory() || st.isSymbolicLink())) return;
    if (rel) out.push([rel, Math.round(st.birthtimeMs), Math.round(st.mtimeMs)]);
    if (st.isDirectory()) {
      let names = [];
      try { names = readdirSync(abs); } catch { return; }
      for (const n of names) if (!skip(n)) walk(join(abs, n), rel ? `${rel}/${n}` : n);
    }
  };
  for (const s of sources) walk(resolve(s), asContents(s) ? '' : basename(resolve(s)));
  return out;
}

/**
 * Sets created dates under root. macOS has no call for it from here, but it pulls a file's created
 * date back whenever its modified date is set earlier: so set modified = created, then the real
 * modified date. Only for entries whose modified date matches (the same file arrived) and whose
 * created date is earlier than its modified date; otherwise the created date cannot be moved.
 */
export function applyTimes(root, entries) {
  const r = { set: 0, unchanged: 0, missing: 0 };
  for (const [rel, birth, mtime] of entries) {
    const p = resolve(root, rel);
    const back = relative(root, p);
    if (back.startsWith('..') || isAbsolute(back)) { r.missing++; continue; }
    let st;
    try { st = lstatSync(p); } catch { r.missing++; continue; }
    if (Math.floor(st.mtimeMs / 1000) !== Math.floor(mtime / 1000)) { r.missing++; continue; }
    if (!(birth < mtime) || Math.abs(st.birthtimeMs - birth) < 1000) { r.unchanged++; continue; }
    const fn = st.isSymbolicLink() ? lutimesSync : utimesSync;
    try { fn(p, st.atime, new Date(birth)); fn(p, st.atime, new Date(mtime)); r.set++; } catch { r.missing++; }
  }
  return r;
}

async function sendRsync(addr, args, opts) {
  const { host, port } = parseRelay(addr);
  const self = fileURLToPath(import.meta.url);
  if (/\s/.test(process.execPath + self)) throw new Error('node or mover.mjs sits in a path with spaces; move it');
  const dest = args[args.length - 1];
  const env = { ...process.env, MOVER_RELAY: `${host}:${port}`, MOVER_ZIP: opts.zip ? '1' : '0' };
  const rsyncBase = ['-e', `${process.execPath} ${self} rsh`];
  const run = (extra, stdio, more = {}) => spawn(RSYNC, [...rsyncBase, ...extra, ...args.slice(0, -1), `${host}:${dest}`],
    { stdio, env: { ...env, ...more } });

  if (!opts.progress) {
    // A --parallel child reports its counts to the parent through MOVER_PROGRESS_CHILD.
    const child = process.env.MOVER_PROGRESS_CHILD ? { MOVER_PROGRESS: process.env.MOVER_PROGRESS_CHILD } : {};
    return once(run([], 'inherit', child), 'exit').then(([code]) => code ?? 1);
  }

  // Pass 1: a dry run through the relay lists what is still missing on the receiver, with sizes.
  log('checking what the other Mac still needs...');
  const scan = run(['-n', '--out-format=%l %n'], ['ignore', 'pipe', 'inherit']);
  let total = 0; let files = 0; let buf = '';
  scan.stdout.on('data', (d) => {
    buf += d;
    const lines = buf.split('\n'); buf = lines.pop();
    for (const l of lines) {
      const m = /^(\d+) (.*[^/])$/.exec(l);
      if (m) { total += Number(m[1]); files++; }
    }
  });
  const [scanCode] = await once(scan, 'exit');
  if (scanCode !== 0) return scanCode ?? 1;
  if (files === 0) { log('nothing to send: the other Mac already has all of it'); return 0; }
  log(`${files} files, ${human(total)} to send`);

  // Pass 2: the real copy; rsh reports its byte counts through a file.
  const pfile = join(CONFIG_DIR, `progress-${process.pid}`);
  mkdirSync(CONFIG_DIR, { recursive: true });
  const stop = progressPrinter(total, () => {
    try { const [p, w] = readFileSync(pfile, 'utf8').trim().split(' ').map(Number); return { plain: p || 0, wire: w || 0 }; } catch { return { plain: 0, wire: 0 }; }
  });
  const [code] = await once(run([], 'inherit', {
    MOVER_PROGRESS: pfile, MOVER_QUIET: '1', MOVER_TOTAL: String(total), MOVER_LABEL: dest,
  }), 'exit');
  stop();
  try { writeFileSync(pfile, ''); } catch { /* ignore */ }
  return code ?? 1;
}

/**
 * Streams one directory as a tar archive: fastest for many small files on a first copy, but
 * it always sends everything (no resume, no skipping what is already there).
 */
async function sendTar(addr, args, opts) {
  const { excludes, sources, dest } = splitArgs(args);
  if (!sources.length) throw new Error('--tar needs a source');
  // rsync's rule: a source ending in / sends its contents into DEST; otherwise the entry itself
  // lands in DEST under its own name. Several sources (a --parallel group) share one parent.
  let base; let names;
  if (sources.length === 1 && sources[0].endsWith('/')) {
    base = resolve(sources[0]);
    if (!statSync(base).isDirectory()) throw new Error('--tar: SRC/ must be a folder');
    names = ['.'];
  } else {
    base = resolve(sources[0], '..');
    if (sources.some((s) => resolve(s, '..') !== base)) throw new Error('--tar sources must share one parent folder');
    names = sources.map((s) => basename(resolve(s)));
  }
  const total = opts.progress ? localTotal(sources.map((s) => resolve(s)), excludes) : Number(process.env.MOVER_TOTAL || 0);
  const id = loadIdentity();
  const { sock, rd, peer } = await authenticate(addr, id, 'send', process.env.MOVER_PEER,
    { total, label: process.env.MOVER_LABEL || dest, zip: opts.zip });
  const ch = await Channel.establish(sock, rd, id, peer, 'send');
  if (!process.env.MOVER_QUIET) log(`connected to "${peer.name}" (check ${checkNumber(peer.pub)})`);
  ch.z = opts.zip;
  await ch.send(F.CMD, Buffer.from(JSON.stringify({ kind: 'tar', dest, z: ch.z })));
  const stopChild = reportProgress(ch, process.env.MOVER_PROGRESS_CHILD);
  // 64 KB blocks (-b 128) instead of bsdtar's 10 KB, so each encrypted frame is full. Without
  // --tar-meta, COPYFILE_DISABLE skips macOS extended attributes: reading them costs about 3x
  // the archive time on a repo, and they are mostly com.apple.provenance / quarantine marks.
  const tarArgs = ['-c', '-b', '128', '-f', '-', '-C', base];
  for (const e of excludes) tarArgs.push('--exclude', e);
  tarArgs.push(...names);
  const tarEnv = opts.tarMeta ? process.env : { ...process.env, COPYFILE_DISABLE: '1' };
  const tar = spawn('/usr/bin/tar', tarArgs, { stdio: ['ignore', 'pipe', 'inherit'], env: tarEnv });
  const stop = opts.progress ? progressPrinter(total, () => ({ plain: ch.plainOut || 0, wire: ch.wireOut || 0 })) : () => {};
  (async () => {
    for await (const b of tar.stdout) await ch.sendData(b);
    await ch.send(F.EOF);
  })().catch((e) => log(`send failed: ${e.message}`));
  try {
    const [status, [tarCode]] = await Promise.all([drainReplies(ch, sock), once(tar, 'exit')]);
    return tarCode || status;
  } finally {
    stop();
    stopChild();
  }
}

// ---------- launchd: the user's own agents and whether each was running ----------

const LAUNCHCTL = process.env.MOVER_LAUNCHCTL || '/bin/launchctl';
const agentsDir = () => process.env.MOVER_LAUNCH_AGENTS || join(homedir(), 'Library', 'LaunchAgents');
const uid = () => process.getuid();
// Agents that apps reinstall on their own when they are installed on the new Mac.
const VENDOR = /^com\.(google|microsoft|apple|adobe|zoom|docker|jetbrains|spotify|dropbox)\./i;

function readPlist(file) {
  return JSON.parse(execFileSync('/usr/bin/plutil', ['-convert', 'json', '-o', '-', file], { encoding: 'utf8' }));
}

function launchctl(args) {
  try { return { ok: true, out: execFileSync(LAUNCHCTL, args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }) }; } catch (e) {
    return { ok: false, out: `${e.stdout || ''}${e.stderr || ''}` };
  }
}

/** One record per plist in ~/Library/LaunchAgents: what it runs, its kind, loaded, disabled. */
export function launchdSnapshot() {
  const dir = agentsDir();
  const disabledOut = launchctl(['print-disabled', `gui/${uid()}`]).out;
  const disabled = new Set([...disabledOut.matchAll(/"([^"]+)" => (?:disabled|true)/g)].map((m) => m[1]));
  const agents = [];
  for (const file of existsSync(dir) ? readdirSync(dir).filter((f) => f.endsWith('.plist')).sort() : []) {
    let p;
    try { p = readPlist(join(dir, file)); } catch { agents.push({ file, error: 'unreadable plist' }); continue; }
    const label = p.Label || file.replace(/\.plist$/, '');
    const program = p.Program || (Array.isArray(p.ProgramArguments) ? p.ProgramArguments[0] : '') || '';
    const kind = /^homebrew\.mxcl\./.test(label) ? 'brew' : VENDOR.test(label) ? 'vendor' : 'custom';
    agents.push({
      file, label, kind, program,
      formula: kind === 'brew' ? label.replace(/^homebrew\.mxcl\./, '') : undefined,
      loaded: launchctl(['print', `gui/${uid()}/${label}`]).ok,
      disabled: disabled.has(label),
    });
  }
  return { taken: new Date().toISOString(), host: hostname(), agents };
}

/** What restoring each agent takes on this Mac; with apply, does the launchctl and brew steps. */
export function launchdRestore(state, { apply = false } = {}) {
  const dir = agentsDir();
  const lines = [];
  for (const a of state.agents) {
    if (a.error) { lines.push(`skip   ${a.file}: ${a.error} on the old Mac`); continue; }
    if (a.kind === 'vendor') { lines.push(`skip   ${a.label}: its app sets it up when installed`); continue; }
    if (a.kind === 'brew') {
      if (!a.loaded) { lines.push(`skip   ${a.label}: brew service was stopped`); continue; }
      const brew = ['/opt/homebrew/bin/brew', '/usr/local/bin/brew'].find((b) => existsSync(b));
      const has = brew && (() => { try { execFileSync(brew, ['list', '--formula', a.formula], { stdio: 'ignore' }); return true; } catch { return false; } })();
      if (!has) { lines.push(`wait   ${a.label}: install it, then: brew services start ${a.formula}`); continue; }
      if (launchctl(['print', `gui/${uid()}/${a.label}`]).ok) { lines.push(`ok     ${a.label}: already running`); continue; }
      if (apply) execFileSync(brew, ['services', 'start', a.formula], { stdio: 'ignore' });
      lines.push(`${apply ? 'done ' : 'start'}  ${a.label}: brew services start ${a.formula}`);
      continue;
    }
    const plist = join(dir, a.file);
    if (!existsSync(plist)) { lines.push(`wait   ${a.label}: ${plist} not copied yet`); continue; }
    if (a.disabled) {
      if (apply) launchctl(['disable', `gui/${uid()}/${a.label}`]);
      lines.push(`${apply ? 'done ' : 'off  '}  ${a.label}: disabled, as on the old Mac`);
      continue;
    }
    if (!a.loaded) { lines.push(`ok     ${a.label}: copied, left stopped, as on the old Mac`); continue; }
    if (a.program && a.program.startsWith('/') && !existsSync(a.program)) {
      lines.push(`wait   ${a.label}: its program is missing: ${a.program}`);
      continue;
    }
    if (launchctl(['print', `gui/${uid()}/${a.label}`]).ok) { lines.push(`ok     ${a.label}: already running`); continue; }
    if (apply) {
      const r = launchctl(['bootstrap', `gui/${uid()}`, plist]);
      lines.push(r.ok ? `done   ${a.label}: started` : `error  ${a.label}: ${r.out.trim()}`);
    } else {
      lines.push(`start  ${a.label}: launchctl bootstrap gui/${uid()} ${plist}`);
    }
  }
  return lines;
}

// ---------- CLI ----------

const USAGE = `mover: copy files between two Macs through the phone relay.

  mover id                                 show this Mac's name and check number
  mover pair --relay PHONE_IP              ask the phone to approve this Mac (once per Mac)
  mover recv --relay PHONE_IP [--root DIR] [--parallel N] [--allow-delete] [--once]
                                           on the new Mac: accept transfers into DIR (default: home),
                                           up to N at once (default 1)
  mover send --relay PHONE_IP [--peer FP] [--zip] [--tar] [--parallel N] [--keep-created]
             [--no-progress] [rsync options] SRC... DEST
                                           on the old Mac: rsync SRC to DEST on the receiving Mac
                                           (DEST is relative to the receiver's --root)
      --zip           compress what crosses the relay (skips data that does not shrink)
      --tar           a tar stream: fastest first copy of many small files, but no resume;
                      rerun without --tar to fill in after an interruption
      --parallel N    split one source folder into N streams (receiver needs --parallel N)
      --keep-created  afterwards, set each file's created date on the receiver to the original
      --no-progress   skip the dry-run scan and the progress line
  mover note --relay PHONE_IP TEXT         leave a message in the receiving Mac's log ("move complete")
  mover received [--last N]                on the receiving Mac: what arrived, with status and size
  mover launchd-snapshot [--out FILE]      old Mac: record ~/Library/LaunchAgents and which run
                                           (default ~/mac-mover-dumps/launchd-state.json)
  mover launchd-restore [--from FILE] [--apply]
                                           new Mac: start what ran before, disable what was disabled

Options: --name NAME sets the name the phone shows. Port defaults to ${DEFAULT_PORT} (PHONE_IP:PORT to change).
Example: mover send --relay 192.168.43.1 -rlptgoH --partial ~/Projects/ Projects/`;

function takeOpt(args, name, hasValue = true) {
  const i = args.indexOf(name);
  if (i < 0) return undefined;
  const v = hasValue ? args[i + 1] : true;
  args.splice(i, hasValue ? 2 : 1);
  return v;
}

export async function main(argv) {
  const [cmd, ...rest] = argv;
  if (cmd === 'rsh') {
    const [host, ...remote] = rest;
    return rsh(host, remote, loadIdentity());
  }
  const args = [...rest];
  const name = takeOpt(args, '--name');
  const id = loadIdentity(name);
  switch (cmd) {
    case 'id':
      console.log(`${id.name}\ncheck number: ${checkNumber(id.pub)}\nfingerprint:  ${fingerprint(id.pub)}`);
      return 0;
    case 'pair': {
      const relayName = await pair(takeOpt(args, '--relay'), id);
      log(`approved by ${relayName || 'the phone'}`);
      return 0;
    }
    case 'recv': {
      const relay = takeOpt(args, '--relay');
      const opts = {
        root: takeOpt(args, '--root') || homedir(),
        allowDelete: !!takeOpt(args, '--allow-delete', false),
        once: !!takeOpt(args, '--once', false),
        parallel: Math.max(1, Math.min(16, Number(takeOpt(args, '--parallel') || 1) || 1)),
      };
      mkdirSync(resolve(opts.root), { recursive: true });
      log(`this Mac is "${id.name}" (check ${checkNumber(id.pub)}); files land under ${resolve(opts.root)}`);
      await receive(relay, id, opts);
      return 0;
    }
    case 'send': {
      const relay = takeOpt(args, '--relay');
      const peer = takeOpt(args, '--peer');
      if (peer) process.env.MOVER_PEER = peer;
      return send(relay, args);
    }
    case 'note': {
      // Tells the receiving Mac something in its log, e.g. that the whole move is finished.
      const relay = takeOpt(args, '--relay');
      const text = args.join(' ').trim();
      if (!text) throw new Error('usage: mover note --relay IP TEXT');
      const { sock, rd, peer } = await authenticate(relay, id, 'send', process.env.MOVER_PEER, { label: 'note' });
      const ch = await Channel.establish(sock, rd, id, peer, 'send');
      await ch.send(F.CMD, Buffer.from(JSON.stringify({ kind: 'note', text })));
      return drainReplies(ch, sock);
    }
    case 'launchd-snapshot': {
      // Old Mac: record each user agent and whether it runs, to send with the files.
      const out = takeOpt(args, '--out') || join(homedir(), 'mac-mover-dumps', 'launchd-state.json');
      const snap = launchdSnapshot();
      mkdirSync(resolve(out, '..'), { recursive: true });
      writeFileSync(out, `${JSON.stringify(snap, null, 2)}\n`);
      for (const a of snap.agents) console.log(`${(a.kind || '?').padEnd(7)} ${a.loaded ? 'running' : 'stopped'}${a.disabled ? ' disabled' : ''}  ${a.label || a.file}`);
      log(`saved to ${out}`);
      return 0;
    }
    case 'launchd-restore': {
      // New Mac, after the files and tools are in place: dry run unless --apply.
      const file = takeOpt(args, '--from') || join(homedir(), 'mac-mover-dumps', 'launchd-state.json');
      const apply = !!takeOpt(args, '--apply', false);
      for (const l of launchdRestore(JSON.parse(readFileSync(file, 'utf8')), { apply })) console.log(l);
      if (!apply) log('dry run: add --apply to do the start / off steps');
      return 0;
    }
    case 'received': {
      // What this Mac has received, newest last, from the journal recv keeps.
      const file = join(CONFIG_DIR, 'received.log');
      if (!existsSync(file)) { console.log('nothing received yet'); return 0; }
      for (const line of readFileSync(file, 'utf8').trim().split('\n').slice(-Number(takeOpt(args, '--last') || 50))) {
        try {
          const e = JSON.parse(line);
          const what = e.kind === 'note' ? `note: ${e.text}` : e.kind === 'refused' ? `refused: ${e.error}`
            : `${e.kind} ${e.dest} status ${e.status}, ${human(e.bytes || 0)} in ${clock(e.seconds || 0)}`;
          console.log(`${e.time.replace('T', ' ').slice(0, 19)}  ${e.from}  ${what}`);
        } catch { /* skip a torn line */ }
      }
      return 0;
    }
    default:
      console.log(USAGE);
      return cmd ? 2 : 0;
  }
}

// Node resolves symlinks in import.meta.url but not in argv[1] (/var/folders -> /private/var/folders).
const invokedDirectly = (() => {
  try { return !!process.argv[1] && realpathSync(process.argv[1]) === realpathSync(fileURLToPath(import.meta.url)); } catch { return false; }
})();
if (invokedDirectly) {
  main(process.argv.slice(2)).then(
    (code) => process.exit(code),
    (e) => { log(e.message); process.exit(255); },
  );
}
