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
  AES-256-GCM. For a Mac-to-Mac copy the phone only carries ciphertext and stores
  nothing. (Files you copy to the phone itself are the exception: see below.)
  It does hand each Mac the other's public key, so a tampered relay app could
  swap keys; each Mac prints the other's check number on connect (`connected to
  "old-mac" (check 123 456)`), which you can compare with `mover id` on that Mac.
- **What the sender may do on the receiver.** Only `rsync --server` writing under
  the receiver's `--root` (default: home). Reading files back (`--sender`) is
  refused, and so is `--delete` unless the receiver was started with
  `--allow-delete`. The destination is checked as a path, so a symlink already
  inside the root that points elsewhere is still followed; the sender is one of
  your own paired Macs, so this guards against mistakes, not against an attacker.
- **Files on the phone itself.** The app also has its own P-256 key (shown in
  the app as "This phone: check …"). `mover pair` pins it on the Mac the first
  time and prints its check number; compare the two. A paired Mac can then put
  files into the phone's **Download/Mac Mover** folder and get them back, over
  the same signed ECDH + AES-256-GCM channel, ending on the phone. Only names
  the phone lists can be fetched; nothing outside that folder. A phone that
  later answers with a different key (reinstalled app, new phone, impostor) is
  refused until you run `mover phone forget` and pair again.

## Use it

1. **Phone.** Install `dist/mac-mover-<version>.apk` (allow installs from unknown
   sources), open **Mac Mover**, tap **Start relay**, and allow notifications. Tap **Allow
   background** (and on Xiaomi/HyperOS also **Autostart**) so a long copy survives the screen
   turning off. The app labels its addresses **Hotspot** and **Wi-Fi**: give the Macs the one
   for the network they joined.
   Turn on the phone's hotspot and join both Macs to it (or put all three on one
   Wi-Fi that lets devices reach each other). The app lists the address to use.
2. **New Mac:** it does not have this repo yet (the repo is private, and `git` on a fresh Mac
   is only a stub), so the phone serves what it needs. Copy the prompt the app shows into
   Claude Code; Claude fetches `client/agent.md` from the phone and follows it: installs the
   latest Node LTS into `~/.local` after checking its SHA-256 (no admin rights), fetches the
   client, pairs, and starts the receiver. A Mac that has the repo runs `/mover-receive`,
   which follows the same runbook. `scripts/rehearse-runbook.sh` runs it on a throwaway home.

   **By hand, or on the old Mac:** Node 20 or later, then:
   ```bash
   curl --noproxy '*' -fsSO http://<phone-ip>:7177/mover.mjs   # skip the corporate proxy
   node mover.mjs pair --relay <phone-ip>     # approve on the phone
   ```
3. **New Mac:** `node mover.mjs recv --relay <phone-ip> --parallel 4` and leave it running.
4. **Old Mac:** per folder, a fast first copy, then an rsync pass that fills gaps, resumes after
   an interruption and restores created dates. `DEST` is relative to the new Mac's home.
   ```bash
   node mover.mjs send --relay <phone-ip> --tar --zip --parallel 4 --exclude node_modules ~/Projects/ Projects/
   node mover.mjs send --relay <phone-ip> -rlptgoH --partial --zip --keep-created --exclude node_modules ~/Projects/ Projects/
   node mover.mjs note --relay <phone-ip> "move complete"
   ```
   Use `-rlptgoH`, not `-a`: macOS's rsync stops on sockets, which `-a` includes. `SRC/` sends
   the folder's contents, `SRC` the folder itself, in every mode. With a private plan
   (`~/.config/mac-mover/plan.json`, which `/mover-send` writes), `node mover.mjs move --relay
   <phone-ip>` sends every item in order the same way, and `--catch-up` later sends only what
   changed.
5. **Apps and databases:** the old Mac writes a private install list and database dumps to
   `~/mac-mover-dumps`; on the new Mac Claude installs from that list and loads the dumps into a
   fresh MySQL LTS (runbook step 6). Passwords are typed by you, never given to Claude. Dock,
   Finder, keyboard, trackpad and terminal settings go the same way: exported here, imported
   there by `~/mac-mover-dumps/prefs/restore.sh`.
6. **Background agents:** `mover launchd-snapshot` on the old Mac, `mover launchd-restore`
   (dry run, then `--apply`) on the new one once its tools are installed.

Progress (`done / total  %  rate  ETA`) shows on the sending Mac and in the phone app. On the
new Mac, `mover received` lists what arrived. To see that nothing was forgotten, `mover report`
on the old Mac checks every folder in the private plan against the new Mac and writes a page
(`~/mac-mover-dumps/move-report.html`): copied and complete, left behind on purpose and why, and
anything in the home folder nobody decided on. `node mover.mjs` with no arguments prints the
full usage.

What moves: files, folders, symlinks, hard links (`-H`), permissions, modified dates, and with
`--keep-created` created dates. What does not: extended attributes and Finder tags (unless
`--tar-meta`), ACLs, anything outside the receiver's home, Keychain items, app logins.

## Files to and from the phone

On Android 10 or later, with the relay on and the Mac paired:

```bash
node mover.mjs phone put --relay <phone-ip> ~/report.pdf ~/notes.txt   # into Download/Mac Mover
node mover.mjs phone ls  --relay <phone-ip>                            # what is there
node mover.mjs phone get --relay <phone-ip> report.pdf                 # into ~/Downloads (--to DIR)
```

To offer a phone file to your Macs, share it from any app to **Mac Mover**: the app copies
it into Download/Mac Mover, and `phone ls` shows it. Android shows the app only files it
wrote, so a file dropped into that folder with a file manager does not appear; share it
instead. A name that is taken gets " (1)" added, on both sides; nothing is overwritten.
Single files only: zip a folder first.

## Develop

| Part | Where | Notes |
|---|---|---|
| Mac client | `client/mover.mjs` | One file, no dependencies, Node ≥ 20 |
| Relay core | `relay/src/main/java/dev/macmover/relay/` | Plain Java 11, shared by the app and the desktop relay |
| Android app | `android/` | Jetpack Compose, Material 3 with the wallpaper's colours; serves `client/mover.mjs` from its assets |

```bash
scripts/test-e2e.sh                       # relay + two Mac identities + real rsync, phone files against the desktop relay, on this Mac
scripts/test-mysql.sh                     # MySQL 8.0 -> 8.4 LTS dump and account load, in Docker
scripts/direct-probe.mjs                  # can two firewalled Macs connect? both dial at once, none listens
cd android && ./gradlew assembleRelease   # 1 MB APK in app/build/outputs/apk/release/ (R8)
scripts/test-android.sh [apk]             # on an emulator or a phone over adb: pairing, 200 MB, deep Doze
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

## Speed

Wi-Fi sets the speed, not the software (through a relay on one Mac, no Wi-Fi: 105 MB/s for one
big file over rsync, 236 MB/s as a tar stream, about 59 MB/s for many small files). Every
relayed byte crosses the air once into the phone and once out of it, so the phone's **hotspot**
(5 GHz) beats home Wi-Fi, where each byte also passes through the router. Measured through a real
phone (one Mac sending to itself, so the same two trips through the air as two Macs):

| Data | Home Wi-Fi | Hotspot, 5 GHz |
|---|---|---|
| 315 MB incompressible, rsync | 15 MB/s | 29-34 MB/s |
| 315 MB incompressible, tar | | 39-40 MB/s |
| 64,000-file code tree, tar --zip, 1 stream | | 22-24 MB/s |
| same, tar --zip --parallel 4 | 26 MB/s | 30-32 MB/s |
| same, rsync --zip | | 12-15 MB/s |

Four streams beat one on the hotspot. Set the hotspot band to 5 GHz (not measured on 2.4 GHz).

A cable between the Macs would be far faster, but managed Macs often block every incoming
connection, and a normal link needs one side to accept one. `scripts/direct-probe.mjs` tests
the way around that: neither Mac listens, both dial each other at once, and TCP joins the two
calls (simultaneous open). Run it on both Macs with the cable in; with no arguments it lists the
addresses (the cable is `bridge0`, `169.254.x.x`). Only random filler crosses. Turn the VPN off
first, or pass `--local <this Mac's cable address>`: a VPN can claim local routes and turn a
working link into a false `NOT CONNECTED`.

```bash
node scripts/direct-probe.mjs --me 7301 --peer <other Mac>:7302    # Mac A
node scripts/direct-probe.mjs --me 7302 --peer <other Mac>:7301    # Mac B, within a minute
```

`CONNECTED` and a rate means a direct mode is worth building; `NOT CONNECTED` means use the hotspot.
`/mover-send` runs this test for you once both Macs are paired
(`.claude/skills/mover-send/references/cable-test.md`); the new Mac's runbook does its half.

## Not done yet

- A direct Mac-to-Mac mode: only the probe exists, untested between two firewalled Macs.
- Not yet run between two real Macs. On a real phone over home Wi-Fi, one Mac sending to
  itself through the phone: pairing works, copies are identical, speed as under Speed.
- The relay drops a waiting receiver that silently vanished only when a sender
  tries it; the receiver reconnects on its own, so the sender just retries.

## As Claude Code commands

Project skills in `.claude/skills/`, available when Claude Code runs in this repo. You type
the two move commands; Claude never starts a move on its own.

- `/mover-send <phone-ip>` on the old Mac: pairs, measures and proposes what to copy
  (skipping caches, old toolchains and cloud-synced folders, asking about each secret), sends
  each item with resume, then verifies with a dry run.
- `/mover-receive <phone-ip>` on a Mac that has this repo. A fresh Mac uses the prompt the
  phone app copies instead; it needs nothing installed.
- `/mover-phone put|ls|get` copies files between this Mac and the phone's Download/Mac Mover
  folder. Claude also uses it when you ask in plain words ("put report.pdf on my phone").
