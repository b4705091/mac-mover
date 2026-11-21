# mac-mover

Copy your files from an old Mac to a new one when neither Mac accepts incoming
connections (managed Macs with the firewall on "block all incoming", no Remote
Login). An Android phone runs a small relay; both Macs dial **out** to it, and the
relay joins the two connections. The copy itself is the Mac's own
`/usr/bin/rsync`, so an interrupted run picks up where it stopped.

```
old Mac ──out──▶  phone relay  ◀──out── new Mac
 rsync + mover.mjs   (splices TCP)    mover.mjs + rsync --server
        ╰──────── encrypted end to end ────────╯
```

## Who can connect

- **Pairing.** Each Mac makes a P-256 key pair on first use
  (`~/.config/mac-mover/identity.pem`, mode 600). `mover pair` asks the phone;
  the phone shows the Mac's name and a 6-digit check number, and the Mac prints
  the same number. Approve only when they match. The phone keeps the list of
  approved Macs; remove one there at any time.
- **Every connection** must sign a fresh challenge with an approved key, or the
  relay drops it. Someone else on the hotspot gets nothing.
- **End to end.** After the relay pairs a sender with a receiver, the two Macs
  sign ephemeral ECDH keys with their paired keys and encrypt every frame with
  AES-256-GCM. The phone only ever carries ciphertext and stores nothing.
  It does hand each Mac the other's public key, so a tampered relay app could
  swap keys; each Mac prints the other's check number on connect (`connected to
  "old-mac" (check 123 456)`), which you can compare with `mover id` on that Mac.
- **What the sender may do on the receiver.** Only `rsync --server` writing under
  the receiver's `--root` (default: home). Reading files back (`--sender`) is
  refused, and so is `--delete` unless the receiver was started with
  `--allow-delete`. The destination is checked as a path, so a symlink already
  inside the root that points elsewhere is still followed; the sender is one of
  your own paired Macs, so this guards against mistakes, not against an attacker.

## Use it

1. **Phone.** Install `dist/mac-mover-<version>.apk` (allow installs from unknown
   sources), open **Mac Mover**, tap **Start relay**, and allow notifications.
   Turn on the phone's hotspot and join both Macs to it (or put all three on one
   Wi-Fi that lets devices reach each other). The app lists the address to use.
2. **New Mac, with Claude Code installed:** copy the prompt the app shows into Claude.
   It fetches `client/agent.md` from the relay (with the phone's address filled in)
   and follows it: installs the latest Node LTS from the official tarball into
   `~/.local` after checking its SHA-256 (no admin rights, no Homebrew), fetches
   the client, pairs, and starts the receiver. Steps 3 and the pairing in this
   step are then done for that Mac. `scripts/rehearse-runbook.sh` runs the same
   runbook on a throwaway home folder.

   **By hand, or on the old Mac:** Node 20 or later, then:
   ```bash
   curl --noproxy '*' -fsSO http://<phone-ip>:7177/mover.mjs   # skip the corporate proxy
   node mover.mjs pair --relay <phone-ip>     # approve on the phone
   ```
3. **New Mac:** `node mover.mjs recv --relay <phone-ip>` and leave it running.
4. **Old Mac:** one `send` per folder; `DEST` is relative to the new Mac's home.
   ```bash
   node mover.mjs send --relay <phone-ip> -a --partial --exclude node_modules ~/Projects/ Projects/
   ```
   Re-run the same command after an interruption; files already copied are skipped.

`node mover.mjs` with no arguments prints the full usage.

## Develop

| Part | Where | Notes |
|---|---|---|
| Mac client | `client/mover.mjs` | One file, no dependencies, Node ≥ 20 |
| Relay core | `relay/src/main/java/dev/macmover/relay/` | Plain Java 11, shared by the app and the desktop relay |
| Android app | `android/` | Framework classes only, no AndroidX; serves `client/mover.mjs` from its assets |

```bash
scripts/test-e2e.sh                       # relay + two Mac identities + real rsync, on this Mac
cd android && ./gradlew assembleDebug     # APK in app/build/outputs/apk/debug/
```

The Android build needs the SDK (`sdk.dir` in `android/local.properties`) and runs
Gradle on JDK 21 (`gradle/gradle-daemon-jvm.properties`): GraalVM 25's `jlink`
fails on the Android system image. Behind a proxy the wrapper's first download
needs `GRADLE_OPTS="-Dhttps.proxyHost=… -Dhttps.proxyPort=…"`.

To run a relay on a computer instead of the phone:

```bash
javac --release 11 -d build/relay relay/src/main/java/dev/macmover/relay/*.java
java -cp build/relay dev.macmover.relay.DesktopMain --client client/mover.mjs   # asks y/N per pairing
```

## Not done yet

- The send command's inventory has not run against this Mac's real home folder yet.

- Not yet run on a real phone. The first on-device check: hotspot on, VPN off on
  the Mac, push 1 GB, record whether it connects and the MB/s.
- No choice of what to copy: that is the caller's rsync arguments for now.
- The relay drops a waiting receiver that silently vanished only when a sender
  tries it; the receiver reconnects on its own, so the sender just retries.

## As Claude Code commands

The repo is also a one-plugin marketplace with two commands you type (Claude never runs them
on its own):

```bash
claude plugin marketplace add ~/ai/mac-mover
claude plugin install mac-mover@mac-mover
```

- `/mac-mover:send <phone-ip>` on the old Mac: pairs, measures and proposes what to copy
  (skipping caches, old toolchains and cloud-synced folders, asking about each secret), sends
  each item with resume, then verifies with a dry run.
- `/mac-mover:receive <phone-ip>` on a Mac that has the plugin. A fresh Mac uses the prompt
  the phone app copies instead; it needs nothing installed.
