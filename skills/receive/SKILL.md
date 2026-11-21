---
name: receive
description: "Receive files from another Mac through the phone relay."
argument-hint: "<phone-ip>"
disable-model-invocation: true
allowed-tools:
  - Bash
  - Read
---

# Receive files on this Mac

The other Mac sends with `/mac-mover:send`. Without this plugin installed (a fresh Mac), use the
prompt the phone app copies instead: it serves the same steps at `http://<ip>:7177/agent.md`.

Every Bash call starts with:

```bash
M="<this skill's base directory>/../../client/mover.mjs"; [ -f "$M" ] || { echo "mover.mjs not found"; exit 1; }
```

1. The argument is the phone's IP (ask if missing). `node -v` must print v20 or later; if Node is
   missing, follow step 1 of [client/agent.md](../../client/agent.md) to install it under
   `~/.local` without sudo.
2. `node "$M" id`, tell the user the check number to match on the phone, then
   `node "$M" pair --relay <ip>`. If the relay cannot be reached, say this Mac must be on the
   phone's hotspot or the same home Wi-Fi with the VPN off, and stop; change no network settings.
3. Start `node "$M" recv --relay <ip>` in the background. Never add `--allow-delete` unless the
   user asks in this session. Wait for `paired and waiting for the other Mac`, then report this
   Mac's name and check number and that files land under the home folder.
4. When the sender connects, pass on its check number from `connected to "…" (check …)`. Leave
   the receiver running until the user says the move is finished, then stop it.
