package dev.macmover.relay;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Approved Macs in a small text file: one "nameB64 pubB64" per line. */
public final class FileAllowlist implements Relay.Allowlist {
  private final File file;
  private final List<Relay.Device> devices = new ArrayList<>();

  public FileAllowlist(File file) throws IOException {
    this.file = file;
    if (file.exists()) {
      for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
        String[] p = line.trim().split(" ");
        if (p.length != 2) continue;
        devices.add(new Relay.Device(new String(Base64.getDecoder().decode(p[0]), StandardCharsets.UTF_8), p[1]));
      }
    }
  }

  @Override public synchronized Relay.Device find(String pubB64) {
    for (Relay.Device d : devices) if (d.pubB64.equals(pubB64)) return d;
    return null;
  }

  @Override public synchronized void add(Relay.Device device) throws IOException {
    if (find(device.pubB64) != null) return;
    devices.add(device);
    save();
  }

  @Override public synchronized List<Relay.Device> all() { return new ArrayList<>(devices); }

  @Override public synchronized boolean remove(String fingerprint) throws IOException {
    boolean removed = devices.removeIf(d -> d.fingerprint().equals(fingerprint));
    if (removed) save();
    return removed;
  }

  private void save() throws IOException {
    StringBuilder sb = new StringBuilder();
    for (Relay.Device d : devices) {
      sb.append(Base64.getEncoder().encodeToString(d.name.getBytes(StandardCharsets.UTF_8)))
          .append(' ').append(d.pubB64).append('\n');
    }
    File parent = file.getAbsoluteFile().getParentFile();
    if (parent != null) parent.mkdirs();
    File tmp = new File(file.getPath() + ".tmp");
    Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }
}
