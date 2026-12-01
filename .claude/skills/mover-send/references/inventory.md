# What to copy from a developer Mac

Measure each candidate that exists (`du -sh`, skip missing ones). Order the sends small to
large so the useful things land first.

## Copy

| Item | Excludes | Note |
|---|---|---|
| Dotfiles: `~/.zshrc ~/.zprofile ~/.bash_profile ~/.bashrc ~/.gitconfig ~/.gitignore_global ~/.npmrc ~/.yarnrc.yml` | | One call, existing files only, into the home folder: `send … -rlptgoH ~/.zshrc ~/.gitconfig … ./` |
| Config inside caches: `~/.m2/settings.xml`, `~/.gradle/gradle.properties`, `~/.gradle/init.d/` | | The caches around them are skipped; these are not. Give each its parent as DEST (`.m2/`, `.gradle/`): a file sent to `./` lands loose in the home folder |
| `~/.config/` | `mac-mover/` | `mac-mover/` holds this Mac's identity; the new Mac has its own |
| `~/.claude/` | `plugins/cache/ shell-snapshots/ statsig/ todos/` | Sessions, memory, settings. Send last among Claude items, after other sessions are idle |
| `~/.codex/` | `cache/ tmp/` | Codex sessions and config |
| `~/Library/LaunchAgents/` (custom ones only: not `homebrew.mxcl.*`, not vendor `com.google.*` style) and the folders their programs live in under `~/Library/Application Support/` | | First run `node "$M" launchd-snapshot`: it records each agent and whether it runs into `~/mac-mover-dumps/launchd-state.json`, which goes with the dumps. The new Mac restores them last |
| `~/Library/Application Support/Claude/` (only `claude-code-sessions/`, `claude-code/`, `ccd-session-presets.json`) | | Claude Desktop's Code session list. Ask the user to quit Claude Desktop on the new Mac first. Extra Desktop profiles live beside it (`Claude-*/`): list each with its session count and copy their `claude-code-sessions/` and presets too, or their sessions are missing from the sidebar although the transcripts arrived |
| Project folders: `~/Gitlab ~/GitHub ~/Projects ~/ai ~/go/src ~/Documents` (those that exist) | `node_modules/ build/ target/ dist/ .gradle/ .next/ .turbo/ out/ .venv/ __pycache__/ .DS_Store` | Copy repos with their `.git`, so branches, stashes and worktrees come along |

Session history in `~/.claude` and `~/.codex` is keyed by absolute path. If the new Mac's home
or project paths differ, say that old sessions will not show until the paths match.

## App data in ~/Library

An app's license, settings and plugins live outside the app: in `~/Library/Application
Support/<app>/` (JetBrains keeps the license key there), sometimes `~/Library/<App>Data/`. The
report's "not decided" list never looks inside `~/Library`, so ask here: for every app that is
copied or on the install list, list its data folders with size and offer them in groups
(multi-select). Quit each app before its folder is sent: a running app is mid-write in its
databases. Always exclude the cache folders listed under Skip. Chromium and Electron apps
(browsers, editors, API clients) encrypt saved sign-ins, cookies and passwords with a Keychain
key that does not move: their settings arrive, their sign-ins do not. Say so, recommend the
browser's own sync over copying its profile, and put "sign in again" in `redo`. Give each folder
its parent as DEST; a parent the new Mac may lack (`Google/`) must be the last part of DEST.

## VPN profiles and client certificates

VPN apps usually come from IT, but their profiles and certificates are the user's. For each VPN
app, find where its profiles live and say how they reach the new Mac: a client that keeps them in
`~/.config/` comes with that folder; a sandboxed one (`~/Library/Containers/<app>`) is set up
again by importing its profile file (find `*.xml`, `*.ovpn`, `*.azurevpn*` under the home folder
and name them), not by copying the container. Read each profile's auth type: an Entra ID or SAML
sign-in needs nothing more; a client certificate does. List the Keychain's personal identities
(`security find-identity -v`, leaving out the machine's own and the device-management ones,
which IT issues again) and any `*.p12` / `*.pfx` files. A certificate with no file must be
exported by the user in Keychain Access, with a password they type: never by Claude, and the
Keychain itself does not move. Put the import steps in `redo`.

## Remote desktop connections

Windows App (formerly Microsoft Remote Desktop) is sandboxed: its saved PCs sit in
`~/Library/Containers/com.microsoft.rdc.macos/Data/Library/Application Support/com.microsoft.rdc.macos/com.microsoft.rdc.application-data.sqlite`,
and writing into another app's container on the new Mac can be blocked. Export instead: open the
database read-only, write one `.rdp` file per row of `ZBOOKMARKENTITY` into
`~/mac-mover-dumps/windows-app/` (`ZRDPSTRING` is the full `.rdp` text; add `full address` from
`ZHOSTNAME` and `username` from the linked `ZCREDENTIALENTITY` when missing), and list each
workspace subscription (`ZWORKSPACEENTITY`: display name and `ZURL`) in a README to add again
with a sign-in. Passwords stay in the Keychain; the app asks on first connect.

## Databases: dump, never copy their files

A database's own files are tied to its exact version and are usually unreadable to the user.

- **MySQL server** (`/usr/local/mysql`, Homebrew `mysql`): the new Mac gets the current MySQL LTS
  fresh, so move a logical dump, not the data folder. Dump the application databases only (skip
  `mysql sys performance_schema information_schema`: system tables differ between versions):
  one file per database, so the new Mac loads only the ones the user still wants (test and
  scratch databases pile up):
  `mysqldump --databases <db> --single-transaction --routines --triggers --events --set-gtid-purged=OFF | gzip > ~/mac-mover-dumps/mysql-<date>/<db>.sql.gz`,
  and the accounts separately with `scripts/mysql-users.sh > ~/mac-mover-dumps/mysql-<date>/accounts.sql`
  (in this repo; same login). Count the databases and name the groups in the report to the user. Every account except root moves with its password hash and
  grants; the new server keeps its own root. Accounts on `mysql_native_password`, which 8.4 LTS
  does not load, come out as `-- NEW PASSWORD:` comments and are named on stderr: tell the user.
  `scripts/test-mysql.sh` rehearses the whole path in Docker.
- **Who runs the dump.** When the user points to a file that already holds a local MySQL login
  (a tool's connection config), read it from there: write user and password into a temporary
  `--defaults-extra-file` with mode 600, pass `MYSQL="mysql --defaults-extra-file=<f>"` to
  `mysql-users.sh`, never print the password or put it on a command line, and delete the file
  after the dump. Otherwise, not root: the user creates a read-only dump account once, typing the root
  password themselves at the `-p` prompt, then saves its password for the commands:
  ```sql
  CREATE USER 'mover_dump'@'localhost' IDENTIFIED BY RANDOM PASSWORD;  -- printed once, to them
  GRANT SELECT, SHOW VIEW, TRIGGER, EVENT, LOCK TABLES, PROCESS, RELOAD, SHOW DATABASES ON *.* TO 'mover_dump'@'localhost';
  GRANT SELECT ON mysql.* TO 'mover_dump'@'localhost';
  ```
  ```bash
  mysql_config_editor set --login-path=mover_dump -u mover_dump -p   # user pastes it; stored obfuscated
  ```
  Commands then use `--login-path=mover_dump`. Never ask for any password in chat. Offer to
  `DROP USER 'mover_dump'@'localhost'` when the move is done.
- **Docker volumes**: not moved by default (they live in Docker Desktop's disk image). List named
  volumes with size and whether a container uses them (`docker system df -v`); unused unnamed ones
  are leftovers. Ask about each project before exporting it; a volume whose data the user keeps
  elsewhere (for example in the local MySQL server) stays behind. Export: `docker compose stop` the
  project (a database mid-write gives a broken copy), `docker run --rm --entrypoint tar -v <vol>:/v:ro
  -v ~/mac-mover-dumps/docker-volumes:/out <an image already present that has tar> czf
  /out/<vol>.tar.gz -C /v .` per volume, `docker compose start`. Write the restore into a README
  beside them: `docker compose create` (makes the volumes with compose's labels), untar each into
  its volume the same way, `docker compose up -d`.

## Check before copying repos

For each git repo under the project folders, report repos with uncommitted changes, stashes, or
branches ahead of their upstream. They are copied either way; the list tells the user which work
exists only on this Mac.

Count git worktrees (`git worktree list --porcelain` per repo, not a `find`: worktrees can live
outside the repo) and their size. Many are usually stale; offer the user a cleanup pass with
their Mac cleanup tool before copying, since every worktree is otherwise copied in full.

## Skip (rebuilt or re-downloaded on the new Mac)

`~/Library/Caches`, `~/Library/CloudStorage` and `~/OneDrive*` (they sync again), `~/.npm`,
`~/Library/pnpm`, `~/.gradle/caches`, `~/.gradle/daemon`, `~/.m2/repository`, `~/.cache`
(uv, pip and the like), `~/go/pkg` (Go module cache), `~/.nvm`, `~/.sdkman`, `~/Library/Java`,
`~/.local/node-*`, Docker and VM images (`Docker.raw` is sparse and arrives at full size),
simulator and emulator device data, `.dmg` / `.pkg` installers, `~/Downloads` unless asked.
Toolchains go on fresh at their current LTS instead of being copied.

Inside folders that are copied, always add these excludes:

- crash and interruption junk: `*.hprof` (JVM heap dumps, often GB each), `tmp_pack_*`
  (half-finished git fetches), `*.log` files over 100 MB (find them first and name them);
- cache subfolders inside any `Library/Application Support/<app>/` item: `Cache CachedData
  "Code Cache" GPUCache CacheStorage ShaderCache DawnGraphiteCache DawnWebGPUCache logs Crashpad`;
- browser on-device model folders such as `OptGuideOnDeviceModel` (GBs, re-downloaded).

`~/.gradle/wrapper/dists` is the one cache worth asking about: the Gradle distributions are
regenerable but slow to download behind a proxy; offer to copy it.

Directories directly under home that no row above covers (scratch clones, dated one-off
folders): list them with size and last change and ask, never copy or skip them silently.

## Apps and runtimes to install on the new Mac

Toolchains are installed fresh, so the new Mac needs a list. Write it to
`~/mac-mover-dumps/apps.md` (private, never into the repo). `~/mac-mover-dumps/` is a plan copy
item of its own (`dest: mac-mover-dumps/`), sent last, after the dumps are written:

- apps: `ls /Applications ~/Applications`; mark the ones the company's device management or
  self-service portal installs (security agents, VPN clients, office suite) as "from IT";
- Homebrew: `brew leaves`, `brew list --cask`, `brew tap`;
- runtimes and the LTS to install instead of copying: `/usr/libexec/java_home -V`, sdkman
  candidates, nvm / Node versions, `npm ls -g --depth=0`, pnpm through corepack, Go, Python
  (export each conda or venv environment: `conda env export -n <env> --no-builds`). For Java,
  write the vendor as well as the major version (sdkman identifiers such as `25.0.5.1-graal`):
  when the old Mac mixes vendors, ask which one the new Mac should use for each major instead of
  picking one, and never swap in another vendor (Temurin, Zulu, OpenJDK) on your own. Oracle
  GraalVM for JDK 21 stops at 21.0.4 on sdkman: later 21 updates are not under its free licence;
- editor extensions: `code --list-extensions > ~/mac-mover-dumps/vscode-extensions.txt`. When
  `code` is not on `PATH`, call it inside the app (`"<Visual Studio Code.app>/Contents/Resources/app/bin/code"`,
  in `/Applications` or `~/Applications`); never list `~/.vscode/extensions` instead: it also
  holds `extensions.json` and extensions' data folders, which are not extension IDs;
- `~/Applications`: ask whether to copy it instead (it saves reinstalling each app). Send it with
  `--tar --tar-meta --zip --parallel 4` and no rsync pass after: an app whose launcher is a script
  keeps its code signature in extended attributes, which a plain copy drops.

Say that Homebrew and `.pkg` installers need admin rights on the new Mac.

## macOS settings: export here, import there

Offer these as one multi-select question: Dock, Finder and screenshots; keyboard and trackpad;
iTerm2 and Terminal; fonts and Quick Actions. Copying a preference file does not work (`cfprefsd`
writes its cached copy back), so for each chosen domain run `defaults export <domain>
~/mac-mover-dumps/prefs/<domain>.plist` and write `~/mac-mover-dumps/prefs/restore.sh` with one
`defaults import <domain> <domain>.plist` per file, ending in
`killall cfprefsd Dock Finder SystemUIServer`.

- Domains: `com.apple.dock com.apple.finder com.apple.screencapture`; `com.apple.HIToolbox`
  (input sources) `com.apple.symbolichotkeys` (shortcuts) `com.apple.AppleMultitouchTrackpad
  com.apple.driver.AppleBluetoothMultitouch.trackpad`; `com.googlecode.iterm2 com.apple.Terminal`.
- The global domain holds far more than these, so never import it whole: write only the keyboard
  and trackpad keys the user changed (`KeyRepeat`, `InitialKeyRepeat`,
  `com.apple.swipescrolldirection`, `com.apple.trackpad.*`, `NSAutomatic*`…) as
  `defaults write -g <key> '<xml value>'` lines.
- Modifier-key remaps sit in `defaults -currentHost read -g` as
  `com.apple.keyboard.modifiermapping.<vendor>-<product>-0`, one per keyboard model. Their keys
  contain dots, which `plutil -extract` cannot address: read them with Python's `plistlib` and
  write `defaults -currentHost write -g <key> '<array>…</array>'` lines.
- Fonts and Quick Actions are files: plan items `~/Library/Fonts/` and `~/Library/Services/`.
- Bluetooth pairings, the Keychain and Wi-Fi networks do not move: put "pair the keyboard and
  mouse again" in `redo`, with running `restore.sh` and logging out and in.

## Ask first, one item at a time

Each of these is its own yes/no question with its size and what it holds (an AskUserQuestion card
takes four); record each answer in plan.json as a copy item or a skip with the reason:

- secrets: `~/.ssh/` (private keys; making a new key on the new Mac is often better), `~/.gnupg/`,
  `~/.aws/`, `~/.kube/`, `~/.docker/`, `~/.git-credentials` and other plain-text token files,
  `~/.mylogin.cnf` (saved MySQL logins), sign-in caches such as `~/.mcp-auth/`, app session keys
  (`~/.*_secret_key`), any file holding tokens (`grep -l` for `TOKEN|SECRET|PASSWORD` in the
  dotfiles above and name the matching files, never print values);
- `~/.gradle/wrapper/dists` (above), `~/Applications` (above), the MySQL dump (above), each
  Docker volume.

Copied secrets keep their permissions. Sockets inside them (`ssh-agent`, `gpg` and Docker
sockets) are skipped with a "non-regular file" line: they are made fresh when the tools run.
The Keychain does not move this way.
