package dev.macmover.relay;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Runs the relay on a computer, for tests and for a desk-side relay without the phone.
 *   java -cp relay/build dev.macmover.relay.DesktopMain [--port 7177] [--allowlist FILE]
 *        [--client client/mover.mjs] [--approve prompt|auto|deny]
 *        [--phone-files DIR [--phone-key FILE]]   act as the phone too: paired Macs reach DIR
 * --approve auto is for tests only: it approves every pairing request.
 */
public final class DesktopMain {
  public static void main(String[] args) throws Exception {
    int port = 7177;
    File allow = new File(System.getProperty("user.home"), ".config/mac-mover/relay-allowlist.txt");
    File client = new File("client/mover.mjs");
    String approve = "prompt";
    long limitMbps = 0;
    File phoneDir = null;
    File phoneKey = null;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--port": port = Integer.parseInt(args[++i]); break;
        case "--allowlist": allow = new File(args[++i]); break;
        case "--client": client = new File(args[++i]); break;
        case "--approve": approve = args[++i]; break;
        case "--limit-mbps": limitMbps = Long.parseLong(args[++i]); break;
        case "--phone-files": phoneDir = new File(args[++i]); break;
        case "--phone-key": phoneKey = new File(args[++i]); break;
        default: throw new IllegalArgumentException("unknown option " + args[i]);
      }
    }
    final String mode = approve;
    final File clientFile = client;
    BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    Relay.Approver approver = (name, check, fp, timeoutMs) -> {
      if (mode.equals("auto")) return true;
      if (mode.equals("deny")) return false;
      synchronized (stdin) {
        System.out.printf("Pair \"%s\" (check %s, %s)? [y/N] ", name, check, fp);
        System.out.flush();
        try { String a = stdin.readLine(); return a != null && a.trim().toLowerCase().startsWith("y"); }
        catch (Exception e) { return false; }
      }
    };
    Relay relay = new Relay(port, "desktop relay", new FileAllowlist(allow), approver,
        name -> (name.equals("mover.mjs") || name.equals("agent.md")) && new File(clientFile.getParentFile(), name).isFile() ? Files.readAllBytes(new File(clientFile.getParentFile(), name).toPath()) : null,
        new Relay.Listener() {
          @Override public void log(String line) { System.out.println("[relay] " + line); System.out.flush(); }
        });
    relay.setRateLimit(limitMbps * 1_000_000L);
    if (phoneDir != null) {
      File key = phoneKey != null ? phoneKey : new File(phoneDir.getParentFile(), "phone-key.bin");
      relay.setPhoneFiles(new PhoneFiles(PhoneFiles.loadOrCreateKey(key), new FolderStore(phoneDir),
          new Relay.Listener() { @Override public void log(String line) { System.out.println("[phone] " + line); System.out.flush(); } }));
    }
    relay.start();
    Runtime.getRuntime().addShutdownHook(new Thread(relay::stop));
    Thread.currentThread().join();
  }
}
