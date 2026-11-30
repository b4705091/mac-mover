package dev.macmover.relay;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Rendezvous relay for mover. Both Macs dial out to it; it pairs a sender with a
 * waiting receiver and splices their sockets. A Mac-to-Mac transfer is never plaintext
 * here: the Macs encrypt end to end. Its security job is the allowlist: a connection that
 * cannot sign a fresh challenge with an approved key gets nothing. With PhoneFiles set, a
 * paired Mac can also put and get files on the phone itself, encrypted to the phone's key.
 *
 * Line protocol (first line from the client):
 *   GET /...                          plain HTTP: serves mover.mjs and a help page
 *   MOVER2 PAIR <nameB64> <pubB64>    ask the phone's owner to approve this key
 *   MOVER2 AUTH <send|recv> <pubB64> [peerFingerprint]
 *     <- CHAL <b64>   -> SIG <b64>   <- WAIT (optional)   <- OK <peerNameB64> <peerPubB64>
 *     then raw bytes both ways until either side closes.
 *   MOVER2 PHONEKEY                   <- KEY <nameB64> <phonePubB64>  (for the Mac to pin)
 *   MOVER2 FILES <pubB64>
 *     <- CHAL <b64>   -> SIG <b64>   <- OK <nameB64> <phonePubB64>   then PhoneFiles' channel
 */
public final class Relay {

  /** Approved Macs. Implementations must be thread-safe. */
  public interface Allowlist {
    Device find(String pubB64);
    void add(Device device) throws IOException;
    List<Device> all();
    boolean remove(String fingerprint) throws IOException;
  }

  /** Asks the person holding the phone. Blocks until they answer or the timeout passes. */
  public interface Approver {
    boolean approve(String name, String checkNumber, String fingerprint, long timeoutMs) throws InterruptedException;
  }

  /** Files served over HTTP (the Mac client). Returns null when absent. */
  public interface Files {
    byte[] get(String name) throws IOException;
  }

  /** Events for the UI. All methods have no-op defaults. */
  public interface Listener {
    default void log(String line) {}
    default void transferStarted(String from, String to) {}
    default void transferEnded(String from, String to, long bytesUp, long bytesDown) {}
    default void waitingChanged(int receivers) {}
  }

  public static final class Device {
    public final String name;
    public final String pubB64;
    public Device(String name, String pubB64) { this.name = name; this.pubB64 = pubB64; }
    public String fingerprint() { return Relay.fingerprint(Base64.getDecoder().decode(pubB64)); }
    public String checkNumber() { return Relay.checkNumber(Base64.getDecoder().decode(pubB64)); }
  }

  private static final long PAIR_TIMEOUT_MS = 120_000;
  private static final long RECV_WAIT_MS = 60 * 60_000L;
  private static final long SEND_WAIT_MS = 120_000;
  private static final int LINE_TIMEOUT_MS = 30_000;

  private final int port;
  private final Allowlist allowlist;
  private final Approver approver;
  private final Files files;
  private final Listener listener;
  private final String name;
  private final SecureRandom random = new SecureRandom();
  private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "mover-relay");
    t.setDaemon(true);
    return t;
  });
  /** Receivers waiting for a sender, by fingerprint, in arrival order. */
  private final Map<String, Waiting> receivers = new LinkedHashMap<>();
  private final AtomicLong totalBytes = new AtomicLong();
  private volatile ServerSocket server;
  private volatile PhoneFiles phoneFiles;
  private volatile long rateLimit; // relayed bytes per second, all transfers together; 0 = none
  private long bucketTime = System.nanoTime();
  private double bucket;

  public Relay(int port, String name, Allowlist allowlist, Approver approver, Files files, Listener listener) {
    this.port = port;
    this.name = name;
    this.allowlist = allowlist;
    this.approver = approver;
    this.files = files;
    this.listener = listener == null ? new Listener() {} : listener;
  }

  public long totalBytes() { return totalBytes.get(); }

  /** Caps relayed bytes per second, to imitate a slow link in benchmarks. */
  public void setRateLimit(long bytesPerSecond) { rateLimit = bytesPerSecond; }

  private void throttle(int n) {
    long limit = rateLimit;
    if (limit <= 0) return;
    long sleepNanos;
    synchronized (this) {
      long now = System.nanoTime();
      bucket = Math.min(limit / 4.0, bucket + (now - bucketTime) * (double) limit / 1e9);
      bucketTime = now;
      bucket -= n;
      sleepNanos = bucket < 0 ? (long) (-bucket * 1e9 / limit) : 0;
    }
    if (sleepNanos > 0) {
      try { Thread.sleep(sleepNanos / 1_000_000, (int) (sleepNanos % 1_000_000)); }
      catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
  }

  /** Lets paired Macs reach files on the phone itself. */
  public void setPhoneFiles(PhoneFiles phoneFiles) { this.phoneFiles = phoneFiles; }

  public int boundPort() { ServerSocket s = server; return s == null ? -1 : s.getLocalPort(); }

  /** Binds and starts accepting on a background thread. */
  public void start() throws IOException {
    ServerSocket s = new ServerSocket();
    s.setReuseAddress(true);
    s.bind(new InetSocketAddress(port));
    server = s;
    listener.log("relay listening on port " + s.getLocalPort());
    pool.execute(() -> {
      while (!s.isClosed()) {
        try {
          Socket c = s.accept();
          pool.execute(() -> handle(c));
        } catch (IOException e) {
          if (!s.isClosed()) listener.log("accept failed: " + e.getMessage());
        }
      }
    });
  }

  public void stop() {
    try { if (server != null) server.close(); } catch (IOException ignored) {}
    synchronized (receivers) {
      for (Waiting w : receivers.values()) closeQuietly(w.socket);
      receivers.clear();
    }
    pool.shutdownNow();
    try { pool.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
  }

  // ---------------------------------------------------------------------------------------------

  private static final class Waiting {
    final Socket socket;
    final InputStream in;
    final Device device;
    final Object lock = new Object();
    Socket partner;
    InputStream partnerIn;
    Device partnerDevice;
    Waiting(Socket socket, InputStream in, Device device) { this.socket = socket; this.in = in; this.device = device; }
  }

  private void handle(Socket c) {
    String peer = c.getInetAddress().getHostAddress();
    try {
      c.setTcpNoDelay(true);
      c.setKeepAlive(true);
      c.setSoTimeout(LINE_TIMEOUT_MS);
      InputStream in = new BufferedInputStream(c.getInputStream(), 256 * 1024);
      OutputStream out = c.getOutputStream();
      String first = readLine(in);
      if (first.startsWith("GET ")) { serveHttp(first, in, out, c); return; }
      String[] p = first.split(" ");
      if (p.length >= 4 && p[0].equals("MOVER2") && p[1].equals("PAIR")) { pair(p, out, peer); c.close(); return; }
      if (p.length >= 4 && p[0].equals("MOVER2") && p[1].equals("AUTH")) { auth(p, c, in, out, peer); return; }
      if (p.length == 2 && p[0].equals("MOVER2") && p[1].equals("PHONEKEY")) { phoneKey(out); c.close(); return; }
      if (p.length == 3 && p[0].equals("MOVER2") && p[1].equals("FILES")) { files(p[2], c, in, out, peer); return; }
      writeLine(out, "ERR bad-request");
      c.close();
    } catch (IOException e) {
      listener.log(peer + ": " + e.getMessage());
      closeQuietly(c);
    } catch (InterruptedException e) {
      closeQuietly(c);
      Thread.currentThread().interrupt();
    }
  }

  private void pair(String[] p, OutputStream out, String peer) throws IOException, InterruptedException {
    String deviceName = new String(Base64.getDecoder().decode(p[2]), StandardCharsets.UTF_8).trim();
    String pubB64 = p[3];
    byte[] pub = Base64.getDecoder().decode(pubB64);
    if (!isValidKey(pub)) { writeLine(out, "ERR bad-key"); return; }
    if (deviceName.isEmpty() || deviceName.length() > 64) deviceName = "Mac " + peer;
    if (allowlist.find(pubB64) != null) { writeLine(out, "OK " + name); return; }
    listener.log("pairing request from " + deviceName + " (" + peer + ") check " + checkNumber(pub));
    boolean ok = approver.approve(deviceName, checkNumber(pub), fingerprint(pub), PAIR_TIMEOUT_MS);
    if (!ok) { writeLine(out, "ERR denied"); listener.log("denied " + deviceName); return; }
    allowlist.add(new Device(deviceName, pubB64));
    listener.log("approved " + deviceName);
    writeLine(out, "OK " + name);
  }

  private void auth(String[] p, Socket c, InputStream in, OutputStream out, String peer)
      throws IOException, InterruptedException {
    String role = p[2];
    String pubB64 = p[3];
    // Optional trailing tokens: a peer fingerprint, and hints the sender gives for the phone's
    // progress display (total=<bytes>, label=<b64>, zip=1). The relay cannot read the stream itself.
    String wanted = null;
    long total = 0;
    String label = "";
    boolean zip = false;
    String slot = "0"; // a receiver may wait on several slots at once, for parallel streams
    for (int i = 4; i < p.length; i++) {
      String t = p[i];
      if (t.startsWith("slot=") && t.length() <= 8) slot = t.substring(5);
      else if (t.startsWith("total=")) { try { total = Long.parseLong(t.substring(6)); } catch (NumberFormatException ignored) {} }
      else if (t.startsWith("label=")) { try { label = new String(Base64.getDecoder().decode(t.substring(6)), StandardCharsets.UTF_8); } catch (IllegalArgumentException ignored) {} }
      else if (t.equals("zip=1")) zip = true;
      else if (!t.contains("=")) wanted = t;
    }
    if (label.length() > 80) label = label.substring(0, 80);
    if (!role.equals("send") && !role.equals("recv")) { writeLine(out, "ERR bad-request"); c.close(); return; }
    byte[] challenge = new byte[32];
    random.nextBytes(challenge);
    writeLine(out, "CHAL " + Base64.getEncoder().encodeToString(challenge));
    String sigLine = readLine(in);
    Device device = allowlist.find(pubB64);
    if (device == null || !sigLine.startsWith("SIG ") || !verify(pubB64, challenge, sigLine.substring(4))) {
      writeLine(out, "ERR not-paired");
      listener.log("refused an unpaired " + role + " from " + peer);
      c.close();
      return;
    }
    if (role.equals("recv")) waitAsReceiver(c, in, out, device, slot);
    else connectSender(c, in, out, device, wanted, total, label, zip);
  }

  private void phoneKey(OutputStream out) throws IOException {
    PhoneFiles pf = phoneFiles;
    if (pf == null) { writeLine(out, "ERR no-phone-files"); return; }
    writeLine(out, "KEY " + Base64.getEncoder().encodeToString(name.getBytes(StandardCharsets.UTF_8))
        + " " + Base64.getEncoder().encodeToString(pf.publicKey()));
  }

  private void files(String pubB64, Socket c, InputStream in, OutputStream out, String peer) throws IOException {
    PhoneFiles pf = phoneFiles;
    if (pf == null) { writeLine(out, "ERR no-phone-files"); c.close(); return; }
    byte[] challenge = new byte[32];
    random.nextBytes(challenge);
    writeLine(out, "CHAL " + Base64.getEncoder().encodeToString(challenge));
    String sigLine = readLine(in);
    Device device = allowlist.find(pubB64);
    if (device == null || !sigLine.startsWith("SIG ") || !verify(pubB64, challenge, sigLine.substring(4))) {
      writeLine(out, "ERR not-paired");
      listener.log("refused phone files to an unpaired Mac from " + peer);
      c.close();
      return;
    }
    writeLine(out, "OK " + Base64.getEncoder().encodeToString(name.getBytes(StandardCharsets.UTF_8))
        + " " + Base64.getEncoder().encodeToString(pf.publicKey()));
    c.setSoTimeout(10 * 60_000); // a slow Wi-Fi may pause; a Mac that vanished frees the thread
    try {
      pf.serve(device, in, out);
    } catch (java.security.GeneralSecurityException | IOException e) {
      listener.log(device.name + ": phone files: " + e.getMessage());
    } finally {
      closeQuietly(c);
    }
  }

  private void waitAsReceiver(Socket c, InputStream in, OutputStream out, Device device, String slot)
      throws IOException, InterruptedException {
    Waiting w = new Waiting(c, in, device);
    Waiting old;
    String key = device.fingerprint() + "#" + slot;
    synchronized (receivers) {
      old = receivers.put(key, w);
      listener.waitingChanged(receivers.size());
    }
    if (old != null) {
      // A newer receiver from the same Mac and slot wins; tell the old one so it exits instead
      // of reconnecting and stealing the next transfer.
      try { writeLine(old.socket.getOutputStream(), "ERR replaced"); } catch (IOException ignored) {}
      closeQuietly(old.socket);
    }
    writeLine(out, "WAIT");
    listener.log(device.name + " is ready to receive");
    long deadline = System.currentTimeMillis() + RECV_WAIT_MS;
    synchronized (w.lock) {
      while (w.partner == null && System.currentTimeMillis() < deadline && !c.isClosed()) {
        w.lock.wait(Math.max(1, deadline - System.currentTimeMillis()));
      }
    }
    synchronized (receivers) {
      receivers.remove(key, w);
      listener.waitingChanged(receivers.size());
    }
    if (w.partner == null) {
      try { writeLine(out, "ERR timeout"); } catch (IOException ignored) {}
      closeQuietly(c);
    }
    // When matched, the sender's thread runs the splice.
  }

  private void connectSender(Socket c, InputStream in, OutputStream out, Device device, String wanted,
      long total, String label, boolean zip) throws IOException, InterruptedException {
    long deadline = System.currentTimeMillis() + SEND_WAIT_MS;
    boolean toldWait = false;
    Waiting target = null;
    while (target == null) {
      synchronized (receivers) {
        String chosenKey = null;
        java.util.Set<String> macs = new java.util.HashSet<>();
        for (Map.Entry<String, Waiting> e : receivers.entrySet()) {
          Waiting w = e.getValue();
          if (w.device.fingerprint().equals(device.fingerprint())) continue;
          if (wanted != null && !w.device.fingerprint().equals(wanted)) continue;
          macs.add(w.device.fingerprint());
          if (chosenKey == null) chosenKey = e.getKey(); // any free slot of that Mac
        }
        // Two different Macs waiting: the sender must say which (--peer).
        if (macs.size() > 1) { writeLine(out, "ERR ambiguous"); c.close(); return; }
        if (chosenKey != null) target = receivers.remove(chosenKey);
        listener.waitingChanged(receivers.size());
      }
      if (target != null) break;
      if (System.currentTimeMillis() > deadline) { writeLine(out, "ERR timeout"); c.close(); return; }
      if (!toldWait) { writeLine(out, "WAIT"); toldWait = true; }
      Thread.sleep(500);
    }
    Socket r = target.socket;
    try {
      writeLine(r.getOutputStream(), "OK " + b64(device.name) + " " + device.pubB64);
      writeLine(out, "OK " + b64(target.device.name) + " " + target.device.pubB64);
    } catch (IOException e) {
      closeQuietly(r);
      writeLine(out, "ERR peer-gone");
      c.close();
      return;
    }
    synchronized (target.lock) {
      target.partner = c;
      target.lock.notifyAll();
    }
    splice(new Transfer(device.name, target.device.name, label, total, zip), c, in, r, target.in);
  }

  /** A transfer in flight, for a progress display. sent counts encrypted bytes the sender pushed. */
  public static final class Transfer {
    public final String from;
    public final String to;
    public final String label;
    /** Plain bytes the sender expects to send, 0 when it did not say. */
    public final long total;
    /** True when the stream is compressed: sent then undercounts against total. */
    public final boolean zip;
    public final long startMs = System.currentTimeMillis();
    final AtomicLong up = new AtomicLong();
    final AtomicLong down = new AtomicLong();
    Transfer(String from, String to, String label, long total, boolean zip) {
      this.from = from; this.to = to; this.label = label; this.total = total; this.zip = zip;
    }
    public long sent() { return up.get(); }
  }

  private final List<Transfer> active = new java.util.concurrent.CopyOnWriteArrayList<>();

  /** Transfers running now; poll it for a progress display. */
  public List<Transfer> activeTransfers() { return new ArrayList<>(active); }

  private void splice(Transfer x, Socket a, InputStream aIn, Socket b, InputStream bIn) {
    String fromName = x.from;
    String toName = x.to;
    active.add(x);
    listener.transferStarted(fromName, toName);
    listener.log("transfer " + fromName + " -> " + toName + (x.label.isEmpty() ? "" : " (" + x.label + ")") + " started"
        + (x.total > 0 ? ", " + human(x.total) + " to send" : ""));
    try { a.setSoTimeout(0); b.setSoTimeout(0); } catch (SocketException ignored) {}
    AtomicLong up = x.up;
    AtomicLong down = x.down;
    Thread t = new Thread(() -> pump(bIn, a, b, down), "mover-splice");
    t.setDaemon(true);
    t.start();
    pump(aIn, b, a, up);
    try { t.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    closeQuietly(a);
    closeQuietly(b);
    active.remove(x);
    listener.transferEnded(fromName, toName, up.get(), down.get());
    listener.log(String.format("transfer %s -> %s ended: %s sent, %s back",
        fromName, toName, human(up.get()), human(down.get())));
  }

  private void pump(InputStream from, Socket to, Socket source, AtomicLong count) {
    byte[] buf = new byte[256 * 1024];
    try {
      OutputStream out = to.getOutputStream();
      int n;
      while ((n = from.read(buf)) > 0) {
        throttle(n);
        out.write(buf, 0, n);
        count.addAndGet(n);
        totalBytes.addAndGet(n);
      }
      to.shutdownOutput();
    } catch (IOException e) {
      // One side vanished; closing both ends tells the other.
      closeQuietly(to);
      closeQuietly(source);
    }
  }

  private void serveHttp(String first, InputStream in, OutputStream out, Socket c) throws IOException {
    while (!readLine(in).isEmpty()) { /* skip headers */ }
    String path = first.split(" ")[1];
    String host = c.getLocalAddress().getHostAddress();
    byte[] body;
    String type;
    int status = 200;
    if (path.equals("/mover.mjs") && files != null && (body = files.get("mover.mjs")) != null) {
      type = "text/javascript; charset=utf-8";
    } else if (path.equals("/agent.md") && files != null && (body = files.get("agent.md")) != null) {
      // A runbook for Claude Code on the receiving Mac, with this relay's address filled in.
      int p = boundPort();
      type = "text/markdown; charset=utf-8";
      body = new String(body, StandardCharsets.UTF_8)
          .replace("{{RELAY_HTTP}}", host + ":" + p)
          .replace("{{RELAY}}", host + (p == 7177 ? "" : ":" + p))
          .getBytes(StandardCharsets.UTF_8);
    } else if (path.equals("/") || path.equals("/help")) {
      type = "text/plain; charset=utf-8";
      body = help(host).getBytes(StandardCharsets.UTF_8);
    } else {
      status = 404;
      type = "text/plain";
      body = "not found\n".getBytes(StandardCharsets.UTF_8);
    }
    String head = "HTTP/1.1 " + status + (status == 200 ? " OK" : " Not Found") + "\r\n"
        + "Content-Type: " + type + "\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
    out.write(head.getBytes(StandardCharsets.US_ASCII));
    out.write(body);
    out.flush();
    c.close();
  }

  public String help(String host) {
    int p = boundPort();
    String relay = host + (p == 7177 ? "" : ":" + p);
    return "mac-mover relay " + name + "\n\n"
        + "New Mac with Claude Code: ask Claude to run\n"
        + "  curl --noproxy '*' -fsS http://" + host + ":" + p + "/agent.md\n"
        + "and follow it. It installs Node in ~/.local (no admin), pairs, and starts receiving.\n\n"
        + "By hand, on each Mac (needs Node 20 or later):\n"
        + "  curl --noproxy '*' -fsSO http://" + host + ":" + p + "/mover.mjs\n"
        + "  node mover.mjs pair --relay " + relay + "      # approve it on the phone\n\n"
        + "New Mac:  node mover.mjs recv --relay " + relay + "\n"
        + "Old Mac:  node mover.mjs send --relay " + relay + " -rlptgoH --partial ~/Projects/ Projects/\n";
  }

  // ---------------------------------------------------------------------------------------------

  static boolean verify(String pubB64, byte[] challenge, String sigB64) {
    try {
      PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(pubB64)));
      Signature s = Signature.getInstance("SHA256withECDSA");
      s.initVerify(key);
      s.update("mover2-relay|".getBytes(StandardCharsets.US_ASCII));
      s.update(challenge);
      return s.verify(Base64.getDecoder().decode(sigB64));
    } catch (Exception e) {
      return false;
    }
  }

  static boolean isValidKey(byte[] pub) {
    try {
      KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(pub));
      return pub.length < 200;
    } catch (Exception e) {
      return false;
    }
  }

  public static String fingerprint(byte[] pub) {
    byte[] h = sha256(pub);
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 8; i++) sb.append(String.format("%02x", h[i] & 0xff));
    return sb.toString();
  }

  public static String checkNumber(byte[] pub) {
    byte[] h = sha256(pub);
    long v = ((h[0] & 0xffL) << 24) | ((h[1] & 0xffL) << 16) | ((h[2] & 0xffL) << 8) | (h[3] & 0xffL);
    String s = String.format("%06d", v % 1_000_000);
    return s.substring(0, 3) + " " + s.substring(3);
  }

  private static byte[] sha256(byte[] b) {
    try { return MessageDigest.getInstance("SHA-256").digest(b); } catch (Exception e) { throw new IllegalStateException(e); }
  }

  private static String b64(String s) {
    return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
  }

  public static String human(long bytes) {
    if (bytes < 1000) return bytes + " B";
    String[] u = {"KB", "MB", "GB", "TB"};
    double v = bytes;
    int i = -1;
    do { v /= 1000; i++; } while (v >= 1000 && i < u.length - 1);
    return String.format("%.1f %s", v, u[i]);
  }

  private static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    int ch;
    try {
      while ((ch = in.read()) != -1) {
        if (ch == '\n') break;
        if (b.size() > 8192) throw new IOException("line too long");
        b.write(ch);
      }
    } catch (SocketTimeoutException e) {
      throw new IOException("client went quiet");
    }
    if (ch == -1 && b.size() == 0) throw new IOException("connection closed");
    String s = b.toString(StandardCharsets.UTF_8.name());
    return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
  }

  private static void writeLine(OutputStream out, String line) throws IOException {
    out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  private static void closeQuietly(Socket s) {
    try { if (s != null) s.close(); } catch (IOException ignored) {}
  }
}
