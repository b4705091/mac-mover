# What to copy from a developer Mac

Measure each candidate that exists (`du -sh`, skip missing ones). Order the sends small to
large so the useful things land first.

## Copy

| Item | Excludes | Note |
|---|---|---|
| Dotfiles: `~/.zshrc ~/.zprofile ~/.bash_profile ~/.bashrc ~/.gitconfig ~/.gitignore_global ~/.npmrc ~/.yarnrc.yml` | | One call, existing files only, into the home folder: `send … -rlptgoH ~/.zshrc ~/.gitconfig … ./` |
| Config inside caches: `~/.m2/settings.xml`, `~/.gradle/gradle.properties`, `~/.gradle/init.d/` | | The caches around them are skipped; these are not |
| `~/.config/` | `mac-mover/` | `mac-mover/` holds this Mac's identity; the new Mac has its own |
| `~/.claude/` | `plugins/cache/ shell-snapshots/ statsig/ todos/` | Sessions, memory, settings. Send last among Claude items, after other sessions are idle |
| `~/.codex/` | `cache/ tmp/` | Codex sessions and config |
| `~/Library/LaunchAgents/` (custom ones only: not `homebrew.mxcl.*`, not vendor `com.google.*` style) and the folders their programs live in under `~/Library/Application Support/` | | First run `node "$M" launchd-snapshot`: it records each agent and whether it runs into `~/mac-mover-dumps/launchd-state.json`, which goes with the dumps. The new Mac restores them last |
| `~/Library/Application Support/Claude/` (only `claude-code-sessions/`, `claude-code/`, `ccd-session-presets.json`) | | Claude Desktop's Code session list. Ask the user to quit Claude Desktop on the new Mac first |
| Project folders: `~/Gitlab ~/GitHub ~/Projects ~/ai ~/go/src ~/Documents` (those that exist) | `node_modules/ build/ target/ dist/ .gradle/ .next/ .turbo/ out/ .venv/ __pycache__/ .DS_Store` | Copy repos with their `.git`, so branches, stashes and worktrees come along |

Session history in `~/.claude` and `~/.codex` is keyed by absolute path. If the new Mac's home
or project paths differ, say that old sessions will not show until the paths match.

## Databases: dump, never copy their files

A database's own files are tied to its exact version and are usually unreadable to the user.

- **MySQL server** (`/usr/local/mysql`, Homebrew `mysql`): the new Mac gets the current MySQL LTS
  fresh, so move a logical dump, not the data folder. Dump the application databases only (skip
  `mysql sys performance_schema information_schema`: system tables differ between versions):
  `mysqldump --databases <dbs> --single-transaction --routines --triggers --events | gzip > ~/mac-mover-dumps/mysql-<date>.sql.gz`,
  and the accounts separately as `SHOW CREATE USER` + `SHOW GRANTS` statements for each non-system
  user into `~/mac-mover-dumps/mysql-users-<date>.sql`; every account except root moves this way,
  and the new server keeps its own root. Accounts on `mysql_native_password` cannot be created on
  8.4 LTS, where that plugin is off: write their statements as `-- NEW PASSWORD:` comment lines
  in the same file instead, and list the accounts for the user.
- **Who runs the dump.** Not root: the user creates a read-only dump account once, typing the root
  password themselves at the `-p` prompt, then saves its password for the commands:
  ```sql
  CREATE USER 'mover_dump'@'localhost' IDENTIFIED BY '<chosen by the user>';
  GRANT SELECT, SHOW VIEW, TRIGGER, EVENT, LOCK TABLES, PROCESS, RELOAD, SHOW DATABASES ON *.* TO 'mover_dump'@'localhost';
  GRANT SELECT ON mysql.* TO 'mover_dump'@'localhost';
  ```
  ```bash
  mysql_config_editor set --login-path=mover_dump -u mover_dump -p   # user types it; stored obfuscated
  ```
  Commands then use `--login-path=mover_dump`. Never ask for any password in chat. Offer to
  `DROP USER 'mover_dump'@'localhost'` when the move is done.
- **Docker volumes**: not moved by default. Ask about each one before exporting it; a volume whose
  data the user keeps elsewhere (for example in the local MySQL server) stays behind.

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
`~/mac-mover-dumps/apps.md` (private, never into the repo) and send it with the dumps:

- apps: `ls /Applications ~/Applications`; mark the ones the company's device management or
  self-service portal installs (security agents, VPN clients, office suite) as "from IT";
- Homebrew: `brew leaves`, `brew list --cask`, `brew tap`;
- runtimes and the LTS to install instead of copying: `/usr/libexec/java_home -V`, sdkman
  candidates, nvm / Node versions, `npm ls -g --depth=0`, pnpm through corepack, Go, Python
  (export each conda or venv environment: `conda env export -n <env> --no-builds`);
- editor extensions: `code --list-extensions > ~/mac-mover-dumps/vscode-extensions.txt`;
- wrapper apps the user built (proxy wrappers and the like): rebuild, do not copy.

Say that Homebrew and `.pkg` installers need admin rights on the new Mac.

## Ask first, one item at a time

`~/.ssh/` (private keys; making a new key on the new Mac is often better), `~/.gnupg/`, `~/.aws/`,
`~/.kube/`, `~/.docker/config.json`, any file holding tokens (`grep -l` for `TOKEN|SECRET|PASSWORD`
in the dotfiles above and name the matching files, never print values). The Keychain does not
move this way.
