# CLAUDE.md

mac-mover copies files from an old Mac to a new one through an Android phone relay that both
Macs dial out to (managed Macs accept no inbound connections). Start with `README.md`.

## Layout

| Path | What | Constraint |
|---|---|---|
| `client/mover.mjs` | Mac client for both sides | One file, no dependencies, Node ≥ 20; uses `/usr/bin/rsync` (openrsync) |
| `client/agent.md` | Runbook Claude follows on a fresh Mac, served by the relay at `/agent.md` | No sudo, no Homebrew; `{{RELAY}}` / `{{RELAY_HTTP}}` are filled in by the relay |
| `relay/src/main/java/dev/macmover/relay/` | Relay core | Plain Java 11, no Android imports: it is compiled into the app and run on desktop in tests |
| `android/` | Android app | Framework classes only, no AndroidX; bundles `client/` as assets |
| `.claude/skills/` | `/mover-send`, `/mover-receive`, `/mover-phone` | send and receive are user-invoked only (`disable-model-invocation: true`); `mover-phone` Claude may also pick up when asked to copy a file to or from the phone |

## Rules that are easy to break

- The repo is shared: no user's paths, folder lists, app names, agent labels, hostnames or
  decisions go into it, in files or commit messages. Per-user state lives under
  `~/.config/mac-mover/` (identity, plan, journal) and `~/mac-mover-dumps/`; examples stay generic.
- The relay never sees a Mac-to-Mac file: anything new crossing it goes inside the encrypted channel.
  Phone files (`mover phone`, `PhoneFiles.java`) end on the phone by design, encrypted to the phone's
  own key that each Mac pins at pair time; a changed phone key is refused, never re-pinned silently.
  The only plain facts it gets are the sender's progress hints (total bytes, destination label,
  compression flag). Its only security job is the allowlist (signed challenge against an approved key).
- The receiver runs only `rsync --server` into its root: never `--sender`, `--delete` only with
  `--allow-delete`. Extend `SAFE_LONG` in `mover.mjs` only for options that cannot read outside
  or write outside the destination.
- Anything that talks to the relay over HTTP uses `curl --noproxy '*'`: corporate Macs export
  `http_proxy`.
- Changing `client/` or the relay changes the APK: rebuild it (below).

## Test

```bash
scripts/test-e2e.sh          # relay + two Mac identities + real rsync, phone files against the desktop relay on this Mac (~1 min)
scripts/test-mysql.sh        # MySQL 8.0 -> 8.4 LTS dump and account load, in Docker
scripts/direct-probe.mjs     # two Macs dial each other at once (simultaneous open), no listener
scripts/rehearse-runbook.sh  # runs agent.md's commands on a throwaway HOME (downloads Node)
cd android && ./gradlew assembleDebug   # APK: android/app/build/outputs/apk/debug/
```

The Android build needs `android/local.properties` with `sdk.dir`, and runs Gradle on JDK 21
(`gradle/gradle-daemon-jvm.properties`; GraalVM 25's `jlink` fails on the Android image). Behind a
proxy, the wrapper's first download needs `GRADLE_OPTS=-Dhttps.proxyHost=… -Dhttps.proxyPort=…`.

macOS has no `timeout`; wrap long test commands as `perl -e 'alarm N; exec @ARGV' cmd`.
