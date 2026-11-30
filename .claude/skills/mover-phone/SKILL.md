---
name: mover-phone
description: "Copy files between this Mac and the phone's Download folder."
argument-hint: "put|ls|get [file or name ...]"
allowed-tools:
  - Bash
  - Read
---

# Files between this Mac and the phone

The phone app keeps a **Download/Mac Mover** folder that paired Macs reach over an end-to-end
encrypted channel to the phone's own key. Every Bash call starts with:

```bash
M="<this skill's base directory>/../../../client/mover.mjs"; [ -f "$M" ] || { echo "mover.mjs not found"; exit 1; }
```

## 1. Reach the phone

The phone's address: from the user, or from `~/.config/mac-mover/phone-ip` when it exists and still
answers. Check it, then save the one that works there for next time (a private file, never this repo):

```bash
curl --noproxy '*' -fsS -m 5 "http://<ip>:7177/" | head -1
```

No answer: the relay is off, or this Mac is not on the phone's hotspot or Wi-Fi. Say so and stop;
never change network, VPN, proxy or firewall settings.

## 2. Run what was asked

```bash
node "$M" phone ls  --relay <ip>
node "$M" phone put --relay <ip> <file>...              # into the phone's Download/Mac Mover
node "$M" phone get --relay <ip> [--to <dir>] <name>... # default ~/Downloads
```

- `put` takes files only. For a folder, ask before zipping it (`ditto -c -k --keepParent <dir> <dir>.zip`),
  then put the zip.
- `get` takes names exactly as `ls` prints them; run `ls` first when the user names a file loosely.
- A taken name gets " (1)" added on either side; nothing is overwritten. Report the stored name.
- There is no delete. When the user wants a phone file gone, tell them to remove it in the Files app.

## 3. When it refuses

| Output | What to do |
|---|---|
| `not approved on the phone` | `node "$M" pair --relay <ip>`; the user approves on the phone |
| `has not pinned the phone's key` | `node "$M" pair --relay <ip>` (instant when already approved) |
| `phone app is too old` | the user installs the current app (0.3.0 or later) |
| `need Android 10 or later` | phone files cannot work on that phone |
| `key this Mac did not pin` / `phone files are off` | stop. Tell the user the phone answered with a different key. If they reinstalled the app or changed phones, they run `node "$M" phone forget` and pair again; never run `forget` yourself |

After `pair`, give the user the phone check number it prints, to compare with "This phone" in the app.
