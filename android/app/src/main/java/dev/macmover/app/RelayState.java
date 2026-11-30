package dev.macmover.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import dev.macmover.relay.FileAllowlist;
import dev.macmover.relay.Relay;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Process-wide state shared by the service, the activity and the approval receiver. */
final class RelayState {

  static final class Pending {
    final int id;
    final String name;
    final String check;
    final String fingerprint;
    final CountDownLatch latch = new CountDownLatch(1);
    volatile boolean approved;
    Pending(int id, String name, String check, String fingerprint) {
      this.id = id; this.name = name; this.check = check; this.fingerprint = fingerprint;
    }
  }

  private static RelayState instance;

  static synchronized RelayState get(Context context) {
    if (instance == null) instance = new RelayState(context.getApplicationContext());
    return instance;
  }

  final Relay.Allowlist allowlist;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final CopyOnWriteArraySet<Runnable> listeners = new CopyOnWriteArraySet<>();
  private final List<String> log = new ArrayList<>();
  private final Map<Integer, Pending> pending = new LinkedHashMap<>();
  private int nextId = 1;
  volatile boolean running;
  volatile String activeTransfer;
  volatile dev.macmover.relay.Relay relay;
  final Progress progress = new Progress();
  private final File phoneKeyFile;
  private dev.macmover.relay.PhoneFiles.Identity phoneIdentity;

  private RelayState(Context app) {
    phoneKeyFile = new File(app.getFilesDir(), "phone-key.bin");
    try {
      allowlist = new FileAllowlist(new File(app.getFilesDir(), "allowlist.txt"));
    } catch (IOException e) {
      throw new IllegalStateException("cannot read the allowlist", e);
    }
  }

  /** The phone's own key, made on first use; Macs pin it when they pair (mover pair). */
  synchronized dev.macmover.relay.PhoneFiles.Identity phoneIdentity() throws IOException, java.security.GeneralSecurityException {
    if (phoneIdentity == null) phoneIdentity = dev.macmover.relay.PhoneFiles.loadOrCreateKey(phoneKeyFile);
    return phoneIdentity;
  }

  /** The phone key's check number, for the person to compare with what `mover pair` prints. */
  String phoneCheck() {
    try { return dev.macmover.relay.PhoneFiles.checkNumber(phoneIdentity().publicKey()); } catch (Exception e) { return "?"; }
  }

  void addListener(Runnable r) { listeners.add(r); }
  void removeListener(Runnable r) { listeners.remove(r); }

  void changed() { main.post(() -> { for (Runnable r : listeners) r.run(); }); }

  void log(String line) {
    String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    synchronized (log) {
      log.add(stamp + "  " + line);
      while (log.size() > 200) log.remove(0);
    }
    changed();
  }

  List<String> logLines() { synchronized (log) { return new ArrayList<>(log); } }

  Pending addPending(String name, String check, String fingerprint) {
    Pending p;
    synchronized (pending) {
      p = new Pending(nextId++, name, check, fingerprint);
      pending.put(p.id, p);
    }
    changed();
    return p;
  }

  List<Pending> pending() { synchronized (pending) { return new ArrayList<>(pending.values()); } }

  void resolve(int id, boolean approve) {
    Pending p;
    synchronized (pending) { p = pending.remove(id); }
    if (p == null) return;
    p.approved = approve;
    p.latch.countDown();
    changed();
  }

  /** Blocks the relay's connection thread until the person answers or the timeout passes. */
  boolean await(Pending p, long timeoutMs) throws InterruptedException {
    boolean answered = p.latch.await(timeoutMs, TimeUnit.MILLISECONDS);
    if (!answered) resolve(p.id, false);
    return p.approved;
  }
}
