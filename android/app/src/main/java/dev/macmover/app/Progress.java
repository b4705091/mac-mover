package dev.macmover.app;

import dev.macmover.relay.Relay;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** Turns the relay's byte counters into "x / y  n%  rate  ETA" lines, rate over the last 10 s. */
final class Progress {
  private final Map<Relay.Transfer, ArrayDeque<long[]>> samples = new WeakHashMap<>();

  synchronized String describe(List<Relay.Transfer> transfers) {
    if (transfers.isEmpty()) return "";
    StringBuilder sb = new StringBuilder();
    for (Relay.Transfer t : transfers) {
      if (sb.length() > 0) sb.append("\n\n");
      sb.append(t.from).append(" → ").append(t.to);
      if (!t.label.isEmpty()) sb.append("   ").append(t.label);
      sb.append('\n').append(line(t));
    }
    return sb.toString();
  }

  /** Percent done, or -1 when the sender gave no usable total. */
  static int percent(Relay.Transfer t) {
    if (t.total <= 0 || t.zip) return -1;
    return (int) Math.min(99, t.sent() * 100 / t.total);
  }

  private String line(Relay.Transfer t) {
    long now = System.currentTimeMillis();
    long sent = t.sent();
    ArrayDeque<long[]> d = samples.get(t);
    if (d == null) { d = new ArrayDeque<>(); samples.put(t, d); }
    d.addLast(new long[] {now, sent});
    while (d.size() > 1 && now - d.peekFirst()[0] > 10_000) d.removeFirst();
    long[] first = d.peekFirst();
    double rate = now > first[0] ? (sent - first[1]) * 1000.0 / (now - first[0]) : 0;
    int pct = percent(t);
    if (pct >= 0) {
      String eta = rate > 0 && t.total > sent ? clock((t.total - sent) / rate) : "?";
      return Relay.human(sent) + " / " + Relay.human(t.total) + "   " + pct + "%   "
          + Relay.human((long) rate) + "/s   ETA " + eta;
    }
    return Relay.human(sent) + " sent   " + Relay.human((long) rate) + "/s"
        + (t.zip ? "   (compressed, no %)" : "") + "   " + clock((now - t.startMs) / 1000.0) + " so far";
  }

  static String clock(double s) {
    long v = Math.round(s);
    if (v >= 3600) return (v / 3600) + "h" + String.format("%02d", (v % 3600) / 60) + "m";
    if (v >= 60) return (v / 60) + "m" + String.format("%02d", v % 60) + "s";
    return v + "s";
  }
}
