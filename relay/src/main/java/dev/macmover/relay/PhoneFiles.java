package dev.macmover.relay;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The phone as an end point: a paired Mac lists, puts and gets files in one folder on the phone.
 * Unlike a Mac-to-Mac transfer, which the relay only splices, these bytes end here: the phone
 * holds its own P-256 key, the Mac pins it when it pairs, and both run the same end-to-end
 * channel the Macs use (ephemeral ECDH signed by each side's key, HKDF-SHA256, AES-256-GCM
 * frames), so only that Mac and this phone can read a file in transit.
 *
 * After the relay's challenge (MOVER2 FILES pub, CHAL, SIG) the phone answers
 * OK nameB64 phonePubB64, then the channel starts with the Mac as "send", the phone as "recv".
 * The Mac's first frame is a command: "ls", "put\nnameB64\nsize" or "get\nnameB64".
 */
public final class PhoneFiles {

  /** The phone's long-term key. Implementations keep the private key private. */
  public interface Identity {
    byte[] publicKey();                 // SubjectPublicKeyInfo DER, as the Macs use
    byte[] sign(byte[] data) throws GeneralSecurityException; // SHA256withECDSA, DER
  }

  /** One folder of files the Macs can reach. */
  public interface FileStore {
    List<Entry> list() throws IOException;
    /** Starts a new file; the store picks the final name when a name is taken. */
    Upload create(String name) throws IOException;
    /** Opens a file by a name list() returned, or returns null. */
    InputStream open(String name) throws IOException;
  }

  public static final class Entry {
    public final String name;
    public final long size;
    public final long modified;
    public Entry(String name, long size, long modified) { this.name = name; this.size = size; this.modified = modified; }
  }

  public interface Upload {
    OutputStream out();
    /** Makes the file visible and returns the name it was stored under. */
    String commit() throws IOException;
    /** Drops a file that did not arrive whole. */
    void abort();
  }

  private static final int HELLO = 1, DATA = 2, STDERR = 3, EOF = 4, EXIT = 5, CMD = 6;
  private static final int MAX_PAYLOAD = 64 * 1024;

  private final Identity identity;
  private final FileStore store;
  private final Relay.Listener listener;

  public PhoneFiles(Identity identity, FileStore store, Relay.Listener listener) {
    this.identity = identity;
    this.store = store;
    this.listener = listener == null ? new Relay.Listener() {} : listener;
  }

  public byte[] publicKey() { return identity.publicKey(); }

  /** Called by the relay once the Mac has proven an approved key. */
  void serve(Relay.Device mac, InputStream in, OutputStream out) throws IOException, GeneralSecurityException {
    Channel ch = Channel.establish(in, out, identity, Base64.getDecoder().decode(mac.pubB64));
    String[] cmd = new String(expect(ch, CMD), StandardCharsets.UTF_8).split("\n");
    try {
      switch (cmd[0]) {
        case "ls": list(ch); break;
        case "put": put(ch, mac, name(cmd, 1), Long.parseLong(cmd[2])); break;
        case "get": get(ch, mac, name(cmd, 1)); break;
        default: throw new IOException("unknown command " + cmd[0]);
      }
    } catch (IOException | RuntimeException e) {
      String why = e.getMessage() == null ? e.toString() : e.getMessage();
      ch.send(STDERR, ("phone: " + why + "\n").getBytes(StandardCharsets.UTF_8));
      ch.send(EXIT, new byte[] {0, 0, 0, 1});
      listener.log(mac.name + ": " + why);
    }
  }

  private void list(Channel ch) throws IOException {
    StringBuilder sb = new StringBuilder();
    for (Entry e : store.list()) {
      sb.append(b64(e.name)).append(' ').append(e.size).append(' ').append(e.modified).append('\n');
    }
    ch.sendData(sb.toString().getBytes(StandardCharsets.UTF_8));
    ch.send(EXIT, new byte[4]);
  }

  private void put(Channel ch, Relay.Device mac, String name, long size) throws IOException {
    Upload up = store.create(name);
    long got = 0;
    boolean ok = false;
    IOException storeError = null;
    try {
      for (;;) {
        Channel.Frame f = ch.recv(); // a broken or altered stream ends the put at once
        if (f.type == EOF) break;
        if (f.type != DATA) throw new IOException("unexpected frame " + f.type);
        got += f.payload.length;
        if (got > size) throw new IOException("more bytes than announced");
        // A storage error (phone full) is reported after the Mac has sent EOF, so the Mac reads
        // the reason instead of a closed connection. The rest of the file is read and dropped.
        if (storeError == null) {
          try { up.out().write(f.payload); } catch (IOException e) { storeError = e; }
        }
      }
      if (storeError != null) throw new IOException("could not save " + name + ": " + storeError.getMessage());
      if (got != size) throw new IOException("file ended early: " + got + " of " + size + " bytes");
      up.out().close();
      String stored = up.commit();
      ok = true;
      ch.sendData(("stored " + b64(stored) + " " + got + "\n").getBytes(StandardCharsets.UTF_8));
      ch.send(EXIT, new byte[4]);
      listener.log(mac.name + " put " + stored + " (" + got + " bytes)");
    } finally {
      if (!ok) {
        try { up.out().close(); } catch (IOException ignored) {}
        up.abort();
      }
    }
  }

  private void get(Channel ch, Relay.Device mac, String name) throws IOException {
    boolean listed = false;
    for (Entry e : store.list()) if (e.name.equals(name)) listed = true;
    InputStream in = listed ? store.open(name) : null;
    if (in == null) throw new IOException("no file named " + name + " (see mover phone ls)");
    long sent = 0;
    try (InputStream is = in) {
      byte[] buf = new byte[MAX_PAYLOAD];
      for (int n; (n = is.read(buf)) > 0; ) { ch.send(DATA, Arrays.copyOf(buf, n)); sent += n; }
    }
    ch.send(EOF, new byte[0]);
    ch.send(EXIT, new byte[4]);
    listener.log(mac.name + " got " + name + " (" + sent + " bytes)");
  }

  private static String name(String[] cmd, int i) throws IOException {
    if (cmd.length <= i) throw new IOException("missing file name");
    return safeName(new String(Base64.getDecoder().decode(cmd[i]), StandardCharsets.UTF_8));
  }

  /** A bare file name: no folders, no control characters, not hidden. */
  public static String safeName(String raw) throws IOException {
    String n = raw.substring(Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\')) + 1);
    n = n.replaceAll("[\\p{Cntrl}]", "").trim();
    while (n.startsWith(".")) n = n.substring(1);
    if (n.length() > 200) n = n.substring(n.length() - 200);
    if (n.isEmpty()) throw new IOException("bad file name");
    return n;
  }

  private static byte[] expect(Channel ch, int type) throws IOException {
    Channel.Frame f = ch.recv();
    if (f.type != type) throw new IOException("protocol: expected frame " + type + ", got " + f.type);
    return f.payload;
  }

  private static String b64(String s) { return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }

  // ------------------------------------------------------------------------------------------

  /** An Identity over a PKCS#8 private key and its SPKI public key. */
  public static Identity identity(byte[] pkcs8, byte[] spki) throws GeneralSecurityException {
    KeyFactory kf = KeyFactory.getInstance("EC");
    PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
    kf.generatePublic(new X509EncodedKeySpec(spki)); // fails early on a broken key
    return new Identity() {
      @Override public byte[] publicKey() { return spki.clone(); }
      @Override public byte[] sign(byte[] data) throws GeneralSecurityException {
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(priv);
        s.update(data);
        return s.sign();
      }
    };
  }

  /**
   * The phone's key from a file the caller keeps private: two length-prefixed parts, PKCS#8 then
   * SPKI. Made on first use, so a reinstalled app gets a new key and each Mac must pin it again.
   */
  public static Identity loadOrCreateKey(java.io.File f) throws IOException, GeneralSecurityException {
    if (!f.isFile()) {
      byte[][] kp = newKeyPair();
      java.io.File tmp = new java.io.File(f.getPath() + ".tmp");
      try (java.io.DataOutputStream o = new java.io.DataOutputStream(new java.io.FileOutputStream(tmp))) {
        o.writeInt(kp[0].length); o.write(kp[0]); o.writeInt(kp[1].length); o.write(kp[1]);
      }
      tmp.setReadable(false, false);
      tmp.setReadable(true, true);
      if (!tmp.renameTo(f)) throw new IOException("cannot save the phone key");
    }
    try (DataInputStream in = new DataInputStream(new java.io.FileInputStream(f))) {
      byte[] priv = new byte[in.readInt()];
      in.readFully(priv);
      byte[] pub = new byte[in.readInt()];
      in.readFully(pub);
      return identity(priv, pub);
    }
  }

  /** Six digits for a key, as client/mover.mjs and the pairing dialog show them. */
  public static String checkNumber(byte[] spki) { return Relay.checkNumber(spki); }

  /** Generates a key pair and returns {pkcs8, spki}. */
  public static byte[][] newKeyPair() throws GeneralSecurityException {
    KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
    g.initialize(new ECGenParameterSpec("secp256r1"));
    KeyPair kp = g.generateKeyPair();
    return new byte[][] {kp.getPrivate().getEncoded(), kp.getPublic().getEncoded()};
  }

  // ------------------------------------------------------------------------------------------

  /** The phone's side ("recv") of the end-to-end channel in client/mover.mjs. */
  static final class Channel {
    static final class Frame {
      final int type; final byte[] payload;
      Frame(int type, byte[] payload) { this.type = type; this.payload = payload; }
    }

    private final DataInputStream in;
    private final OutputStream out;
    private final byte[] sendKey;
    private final byte[] recvKey;
    private long sendCtr;
    private long recvCtr;

    private Channel(InputStream in, OutputStream out, byte[] sendKey, byte[] recvKey) {
      this.in = new DataInputStream(in); this.out = out; this.sendKey = sendKey; this.recvKey = recvKey;
    }

    static Channel establish(InputStream in, OutputStream out, Identity id, byte[] macPub)
        throws IOException, GeneralSecurityException {
      KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
      g.initialize(new ECGenParameterSpec("secp256r1"));
      KeyPair eph = g.generateKeyPair();
      ECPublicKey ephPub = (ECPublicKey) eph.getPublic();
      byte[] ephRaw = rawPoint(ephPub);
      byte[] sig = id.sign(concat("mover2-e2e|recv|".getBytes(StandardCharsets.UTF_8), ephRaw));
      byte[] hello = {(byte) (ephRaw.length >> 8), (byte) ephRaw.length, (byte) (sig.length >> 8), (byte) sig.length};
      out.write(concat(hello, ephRaw, sig));
      out.flush();

      DataInputStream din = new DataInputStream(in);
      int el = din.readUnsignedShort();
      int sl = din.readUnsignedShort();
      if (el != 65 || sl > 80) throw new IOException("bad handshake");
      byte[] peerEph = new byte[el];
      byte[] peerSig = new byte[sl];
      din.readFully(peerEph);
      din.readFully(peerSig);
      PublicKey macKey = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(macPub));
      Signature v = Signature.getInstance("SHA256withECDSA");
      v.initVerify(macKey);
      v.update(concat("mover2-e2e|send|".getBytes(StandardCharsets.UTF_8), peerEph));
      if (!v.verify(peerSig)) throw new IOException("the Mac failed to prove its paired key");

      KeyAgreement ka = KeyAgreement.getInstance("ECDH");
      ka.init(eph.getPrivate());
      ka.doPhase(fromRawPoint(peerEph, ephPub.getParams()), true);
      byte[] secret = ka.generateSecret();
      byte[] salt = concat(peerEph, ephRaw); // the sender's ephemeral key first
      byte[] s2r = hkdf(secret, salt, "mover2 send->recv");
      byte[] r2s = hkdf(secret, salt, "mover2 recv->send");
      Channel ch = new Channel(din, out, r2s, s2r);
      ch.send(HELLO, "mover2".getBytes(StandardCharsets.UTF_8));
      Frame f = ch.recv();
      if (f.type != HELLO || !new String(f.payload, StandardCharsets.UTF_8).equals("mover2")) throw new IOException("handshake failed");
      return ch;
    }

    void send(int type, byte[] payload) throws IOException {
      try {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(sendKey, "AES"), new GCMParameterSpec(128, nonce(sendCtr++)));
        byte[] body = c.doFinal(concat(new byte[] {(byte) type}, payload)); // ciphertext || 16-byte tag
        int n = body.length;
        out.write(new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n});
        out.write(body);
        out.flush();
      } catch (GeneralSecurityException e) {
        throw new IOException("encryption failed: " + e.getMessage(), e);
      }
    }

    void sendData(byte[] data) throws IOException {
      for (int off = 0; off < data.length; off += MAX_PAYLOAD) {
        send(DATA, Arrays.copyOfRange(data, off, Math.min(data.length, off + MAX_PAYLOAD)));
      }
    }

    Frame recv() throws IOException {
      int n;
      try { n = in.readInt(); } catch (EOFException e) { throw new IOException("the Mac hung up"); }
      if (n < 17 || n > MAX_PAYLOAD + 17) throw new IOException("bad frame length " + n);
      byte[] body = new byte[n];
      in.readFully(body);
      byte[] plain;
      try {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(recvKey, "AES"), new GCMParameterSpec(128, nonce(recvCtr++)));
        plain = c.doFinal(body);
      } catch (AEADBadTagException e) {
        throw new IOException("a frame failed authentication; the stream was altered");
      } catch (GeneralSecurityException e) {
        throw new IOException("decryption failed: " + e.getMessage(), e);
      }
      if (plain.length < 1) throw new IOException("empty frame");
      return new Frame(plain[0] & 0xff, Arrays.copyOfRange(plain, 1, plain.length));
    }
  }

  static byte[] nonce(long ctr) {
    byte[] n = new byte[12];
    for (int i = 0; i < 8; i++) n[11 - i] = (byte) (ctr >>> (8 * i));
    return n;
  }

  /** HKDF-SHA256 (RFC 5869) for one 32-byte key, as node's hkdfSync computes it. */
  static byte[] hkdf(byte[] ikm, byte[] salt, String info) throws GeneralSecurityException {
    Mac m = Mac.getInstance("HmacSHA256");
    m.init(new SecretKeySpec(salt.length == 0 ? new byte[32] : salt, "HmacSHA256"));
    byte[] prk = m.doFinal(ikm);
    m.init(new SecretKeySpec(prk, "HmacSHA256"));
    m.update(info.getBytes(StandardCharsets.UTF_8));
    m.update((byte) 1);
    return Arrays.copyOf(m.doFinal(), 32);
  }

  /** 0x04 || X || Y, 32 bytes each: the uncompressed point node's ECDH uses. */
  static byte[] rawPoint(ECPublicKey k) {
    return concat(new byte[] {4}, fixed(k.getW().getAffineX()), fixed(k.getW().getAffineY()));
  }

  static PublicKey fromRawPoint(byte[] raw, ECParameterSpec params) throws GeneralSecurityException {
    if (raw.length != 65 || raw[0] != 4) throw new GeneralSecurityException("not an uncompressed P-256 point");
    ECPoint w = new ECPoint(new BigInteger(1, Arrays.copyOfRange(raw, 1, 33)), new BigInteger(1, Arrays.copyOfRange(raw, 33, 65)));
    return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(w, params));
  }

  private static byte[] fixed(BigInteger v) {
    byte[] b = v.toByteArray();
    if (b.length == 32) return b;
    byte[] out = new byte[32];
    if (b.length > 32) System.arraycopy(b, b.length - 32, out, 0, 32);
    else System.arraycopy(b, 0, out, 32 - b.length, b.length);
    return out;
  }

  static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (byte[] p : parts) o.write(p, 0, p.length);
    return o.toByteArray();
  }
}
