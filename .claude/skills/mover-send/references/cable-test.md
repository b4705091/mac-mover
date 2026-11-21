# Cable test: can the two Macs talk directly?

A Thunderbolt or USB4 cable between the Macs carries far more than Wi-Fi, but a firewall that
blocks all incoming connections stops a normal link. `scripts/direct-probe.mjs` tests the way
around it: neither Mac listens, both dial each other at once. There is no direct copy mode yet;
this test decides whether one is worth building. The copy itself still goes through the phone.

Run it once, after both Macs are paired and the new Mac's receiver is running. Skip it when
there is no cable (no `inet 169.254.` address on `bridge0` below) and say so in one line.

1. This Mac's cable address:

   ```bash
   ifconfig bridge0 2>/dev/null | awk '/inet 169\.254\./{print $2}'
   ```

   Empty: ask the person whether a Thunderbolt/USB4 cable is plugged into both Macs (a
   charge cable is USB 2 and forms no link). Still empty after that: skip the test.
2. Ask the person for the new Mac's cable address: its Claude reports it when the receiver
   starts (`cable address: 169.254.x.y`). It must start with `169.254.`.
3. Put the probe on the new Mac and start the test there, then here, straight away:

   ```bash
   R="<this skill's base directory>/../../.."
   node "$M" send --relay <ip> -rlptgoH "$R/scripts/direct-probe.mjs" .local/share/mac-mover/
   node "$M" note --relay <ip> "cable test <this Mac's cable address>"
   node "$R/scripts/direct-probe.mjs" --me 7301 --peer <new Mac's cable address>:7302 --wait 120 --local <this Mac's cable address>
   ```

   The new Mac's Claude sees the note and runs its half (`--me 7302 --peer <this Mac>:7301`).
4. Report the result in one line, and add it to `~/.config/mac-mover/plan.md`:
   - `CONNECTED ... MB/s`: the cable works past the firewall. Tell the person that a direct
     mode can now be built for a copy at about that rate, and carry on through the phone.
   - `NOT CONNECTED`: the firewall (or a VPN on either Mac) dropped it. Carry on through the
     phone on its 5 GHz hotspot. Do not change firewall, VPN or network settings to retry.
