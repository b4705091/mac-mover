package dev.macmover.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The phone's IPv4 addresses the Macs can dial: Wi-Fi and the hotspot. */
final class Net {
  private Net() {}

  /** An address and what kind of link it is on, as the person would name it. */
  static final class Addr {
    final String ip;
    final String kind;
    Addr(String ip, String kind) { this.ip = ip; this.kind = kind; }
  }

  static List<String> addresses(Context context) {
    List<String> out = new ArrayList<>();
    for (Addr a : labeled(context)) out.add(a.ip);
    return out;
  }

  /** Hotspot addresses first: that is the network the Macs join when there is no shared Wi-Fi. */
  static List<Addr> labeled(Context context) {
    Set<String> ownWifi = ownWifiInterfaces(context);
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
          String kind = kind(n, ownWifi);
          (kind.equals("Hotspot") ? hotspot : other).add(new Addr(a.getHostAddress(), kind));
        }
      }
    } catch (Exception ignored) {
      // Report what we have.
    }
    hotspot.addAll(other);
    return hotspot;
  }

  /**
   * The interfaces of the Wi-Fi networks this phone has joined, as Android reports them. The
   * hotspot the phone serves is not one of its own networks, so its interface is never here.
   * Null when Android does not say (no context, or the call failed).
   */
  static Set<String> ownWifiInterfaces(Context context) {
    if (context == null) return null;
    try {
      ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
      Set<String> out = new HashSet<>();
      for (Network nw : cm.getAllNetworks()) {
        NetworkCapabilities caps = cm.getNetworkCapabilities(nw);
        LinkProperties lp = cm.getLinkProperties(nw);
        if (caps != null && lp != null && lp.getInterfaceName() != null
            && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
          out.add(lp.getInterfaceName());
        }
      }
      return out;
    } catch (Exception e) {
      return null;
    }
  }

  /**
   * A wireless address on one of the phone's own Wi-Fi networks is Wi-Fi; any other wireless
   * address is the hotspot it serves. Neither the hotspot's interface name nor its address says
   * so reliably: HyperOS serves its hotspot from 10.x.y.161, not .1. When Android does not report
   * its networks (ownWifi null), wlan0 is taken for Wi-Fi and other wireless links for the hotspot.
   */
  static String kind(String iface, Set<String> ownWifi) {
    boolean wireless = iface.startsWith("wlan") || iface.startsWith("ap") || iface.startsWith("swlan")
        || iface.startsWith("softap") || iface.startsWith("wigig");
    if (wireless) {
      boolean own = ownWifi != null ? ownWifi.contains(iface) : iface.equals("wlan0");
      return own ? "Wi-Fi" : "Hotspot";
    }
    if (iface.startsWith("rndis") || iface.startsWith("ncm") || iface.startsWith("usb")) return "USB";
    if (iface.startsWith("eth")) return "Ethernet";
    return iface;
  }
}
