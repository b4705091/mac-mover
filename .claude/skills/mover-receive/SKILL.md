---
name: mover-receive
description: "Receive files from another Mac through the phone relay."
argument-hint: "<phone-ip>"
disable-model-invocation: true
allowed-tools:
  - Bash
  - Read
---

# Receive files on this Mac

Read [client/agent.md](../../../client/agent.md) and follow it: it is the one runbook for the
receiving side, the same one the phone serves to a fresh Mac that does not have this repo.
Two differences when you run it from here:

- `{{RELAY}}` is the argument (the phone's IP; ask if missing), and `{{RELAY_HTTP}}` is `<ip>:7177`.
- Use this repo's client instead of fetching one: skip step 2's `curl` and replace
  `~/.local/share/mac-mover/mover.mjs` with `<this skill's base directory>/../../../client/mover.mjs`,
  and `~/.local/share/mac-mover/direct-probe.mjs` with `<base directory>/../../../scripts/direct-probe.mjs`.
  Use `node` from PATH when it is v20 or later; otherwise do step 1 first.
