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

  /** An address and what kind of link it is on, as the person would name it. */
  static final class Addr {
    final String ip;
    final String kind;
    Addr(String ip, String kind) { this.ip = ip; this.kind = kind; }
  }

  static List<String> addresses() {
    List<String> out = new ArrayList<>();
    for (Addr a : labeled()) out.add(a.ip);
    return out;
  }

  /** Hotspot addresses first: that is the network the Macs join when there is no shared Wi-Fi. */
  static List<Addr> labeled() {
    List<Addr> hotspot = new ArrayList<>();
    List<Addr> other = new ArrayList<>();
    try {
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || ni.isLoopback()) continue;
        String n = ni.getName();
        // Cellular (rmnet*, ccmni*) and VPN (tun*) addresses are not reachable from the Macs.
        if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("tun") || n.startsWith("dummy")) continue;
        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
          if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
          String ip = a.getHostAddress();
          String kind = kind(n, ip);
          (kind.equals("Hotspot") ? hotspot : other).add(new Addr(ip, kind));
        }
      }
    } catch (Exception ignored) {
      // Report what we have.
    }
    hotspot.addAll(other);
    return hotspot;
  }

  /**
   * wlan0 is the Wi-Fi client on every phone we know of. The hotspot runs on another wireless
   * interface (ap0, swlan0, wlan1, wlan2 ...) and the phone is that network's gateway, so its
   * address ends in .1.
   */
  static String kind(String iface, String ip) {
    if (iface.equals("wlan0")) return "Wi-Fi";
    boolean wireless = iface.startsWith("wlan") || iface.startsWith("ap") || iface.startsWith("swlan")
        || iface.startsWith("softap") || iface.startsWith("wigig");
    if (wireless) return ip.endsWith(".1") ? "Hotspot" : "Wi-Fi";
    if (iface.startsWith("rndis") || iface.startsWith("ncm") || iface.startsWith("usb")) return "USB";
    if (iface.startsWith("eth")) return "Ethernet";
    return iface;
  }
}
