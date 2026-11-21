package dev.macmover.app;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The phone's IPv4 addresses the Macs can dial: Wi-Fi and the hotspot. */
final class Net {
  private Net() {}

  static List<String> addresses() {
    List<String> out = new ArrayList<>();
    try {
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || ni.isLoopback()) continue;
        String n = ni.getName();
        // Cellular (rmnet*, ccmni*) and VPN (tun*) addresses are not reachable from the Macs.
        if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("tun") || n.startsWith("dummy")) continue;
        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
          if (a instanceof Inet4Address && !a.isLoopbackAddress()) out.add(a.getHostAddress());
        }
      }
    } catch (Exception ignored) {
      // Report what we have.
    }
    return out;
  }
}
