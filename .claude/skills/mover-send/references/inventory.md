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
  user into `~/mac-mover-dumps/mysql-users-<date>.sql`. Accounts on `mysql_native_password` need a
  new password on 8.4 LTS, where that plugin is off by default: list them for the user. The dump
  needs the MySQL password, which only the user enters: they run it with `-p` themselves, or save
  it once with `mysql_config_editor set --login-path=dump -u root -p` so commands use
  `--login-path=dump`. Never ask for the password in chat.
- **Docker volumes**: not moved by default. Ask about each one before exporting it; a volume whose
  data the user keeps elsewhere (for example in the local MySQL server) stays behind.

## Check before copying repos

For each git repo under the project folders, report repos with uncommitted changes, stashes, or
branches ahead of their upstream. They are copied either way; the list tells the user which work
exists only on this Mac.

## Skip (rebuilt or re-downloaded on the new Mac)

`~/Library/Caches`, `~/Library/CloudStorage` and `~/OneDrive*` (they sync again), `~/.npm`,
`~/Library/pnpm`, `~/.gradle/caches`, `~/.gradle/wrapper`, `~/.m2/repository`, `~/.cache`,
`~/.nvm`, `~/.sdkman`, `~/Library/Java`, `~/.local/node-*`, Docker and VM images, `~/Downloads`
unless asked. Toolchains go on fresh at their current LTS instead of being copied.

## Ask first, one item at a time

`~/.ssh/` (private keys; making a new key on the new Mac is often better), `~/.gnupg/`, `~/.aws/`,
`~/.kube/`, `~/.docker/config.json`, any file holding tokens (`grep -l` for `TOKEN|SECRET|PASSWORD`
in the dotfiles above and name the matching files, never print values). The Keychain does not
move this way.
