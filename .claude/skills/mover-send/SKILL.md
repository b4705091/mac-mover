---
name: mover-send
description: "Copy this Mac's files to a new Mac through the phone relay."
argument-hint: "<phone-ip> [folder ...]"
disable-model-invocation: true
allowed-tools:
  - Bash
  - Read
  - AskUserQuestion
---

# Send this Mac's files to the new Mac

The phone runs the Mac Mover relay; the new Mac runs the receiver (`/mover-receive`, or the
prompt the phone app copies). You run the sending side here. Every Bash call starts with:

```bash
M="<this skill's base directory>/../../../client/mover.mjs"; [ -f "$M" ] || { echo "mover.mjs not found"; exit 1; }
```

## 1. Reach and pair

The argument is the phone's IP (ask if missing; the app lists it). Then:

```bash
curl --noproxy '*' -fsS "http://<ip>:7177/" | head -1
node "$M" id
node "$M" pair --relay <ip>
```

- No answer from the relay: say this Mac must be on the phone's hotspot (or the same home Wi-Fi)
  with the VPN off, and stop. Do not change network, VPN, proxy or firewall settings.
- Before `pair`, tell the user the check number from `id` to match on the phone. It returns at
  once when this Mac is already approved.

## 2. Plan what to copy

If the user named folders, copy those. Otherwise read [references/inventory.md](references/inventory.md),
measure the candidates it lists with `du -sh`, check git repos for unpushed work as it says, and
show one table: what goes, what is skipped and why, the size. Ask once with AskUserQuestion
(copy as planned / change the list). Each item in the inventory's ask-first group (secrets, Gradle
downloads, `~/Applications`, the MySQL dump) gets its own yes/no question; never a bulk yes.

Save the agreed plan to `~/.config/mac-mover/plan.json` in the shape
[references/report.md](references/report.md) gives (copy items with excludes, skips with a reason,
things to redo) and reuse it on reruns. It is the user's private list: never write it, or any path,
name or decision of theirs, into this repository.

## 3. Send

Before the first item, run the cable test once:
[references/cable-test.md](references/cable-test.md). It takes a minute, needs the new Mac's
receiver running, and decides whether a direct cable mode is worth building; skip it when no
Thunderbolt/USB4 cable connects the Macs.

Then send the whole plan in the background; it logs each item and pass:

```bash
node "$M" move --relay <ip>                  # every plan item, in the plan's order
node "$M" move --relay <ip> --only "<name>"  # one item, or a comma list
```

- A big single folder goes as 4 compressed tar streams, then an rsync pass that fills gaps,
  resumes and sets created dates; the rest goes as rsync alone, retried 3 times. The receiver
  must run with `--parallel 4`. A missing source is named and left out.
- `"mode": "tar-meta"` on an item (`~/Applications`) keeps extended attributes, where some apps
  keep their code signature; Finder tags elsewhere do not move unless the user asks.
- Measured on a 5 GHz hotspot: 47-65 MB/s of files, about 90 GB in 37 minutes.
- `send` first dry-runs to find what the new Mac still lacks (`N files, X GB to send`), then logs
  `done / total  %  rate  ETA` every 10 s, and `sent X in T, R/s` at the end. Read that log to
  answer progress questions; the phone app shows the same live.
- Each send waits up to 2 minutes for the receiver. `nobody answered` or a timeout means the
  new Mac's receiver is not running: ask the user to start it, then rerun with `--only`.
- Items still failing at the end: rerun `move --catch-up --only <names>`, then report the error.
- Never pass `--delete`; the receiver refuses it unless started with `--allow-delete`.
- Report the peer's check number from the first `connected to "…" (check …)` line once, so the
  user can compare it with `id` on the new Mac: both Macs may carry the same name.

## 4. Verify and report

Run `node "$M" report --relay <ip>`: it dry-runs every plan item against the new Mac (size and
modified time of each file) and writes `~/mac-mover-dumps/move-report.html`; `open` it for the user.
Complete means nothing missing. Every byte already crossed under an authenticated encryption check
and rsync's whole-file checksum; for a content recheck the user asks for, rerun an item as a dry run
with `-n -i -c` (it reads every file on both Macs, so it takes about as long as the copy). Its
"Not decided" list is home-folder content in neither list: ask about it before calling the move done.

The person may keep working while the copy runs. Before they switch Macs, ask them to quit
Claude Code sessions, editors and other apps that write into the copied folders, then run
`move --relay <ip> --catch-up` (only what changed; tar-meta items are left alone) and verify again.
Files deleted or renamed on this Mac during the move stay on the new Mac under their old names:
say so, and only if the person asks, add `--delete` to that catch-up and tell them the new Mac's
receiver must be restarted with `--allow-delete` for it.

Then tell the new Mac the move is done, so its Claude stops waiting:

```bash
node "$M" note --relay <ip> "move complete: <n> items, <total size>"
```

Rerun the report after any catch-up, and report its summary line and the not-decided items.
