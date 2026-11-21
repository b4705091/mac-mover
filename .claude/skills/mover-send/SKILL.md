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
(copy as planned / change the list). Secrets in the inventory's ask-first group get their own
yes/no question each; never include them in a bulk yes.

## 3. Send

Run one `send` per item, in the background, in the planned order. `DEST` is relative to the new
Mac's home, so mirror the path:

```bash
node "$M" send --relay <ip> -a --partial --stats <excludes> "$HOME/Gitlab/" Gitlab/
```

- Each `send` waits up to 2 minutes for the receiver. `no receiver` or a timeout means the new
  Mac's receiver is not running: ask the user to start it, then rerun.
- On any other failure, rerun the same command (it resumes) up to 3 times, then stop and report
  the last error with its output.
- Never pass `--delete`; the receiver refuses it unless started with `--allow-delete`.
- Report the peer's check number from the first `connected to "…" (check …)` line once, so the
  user can compare it with `id` on the new Mac.

## 4. Verify and report

Rerun each item as a dry run with `-n -i` added (same sources, excludes and DEST): no lines on
stdout means it is complete; each line is a file still missing or different. `/usr/bin/rsync` is
openrsync: it has no `--info=progress2` and no files-transferred count in `--stats`. Report a table of items, size, and complete / incomplete, plus anything
skipped that the user should reinstall or re-download on the new Mac.
