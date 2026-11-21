# What to copy from a developer Mac

Measure each candidate that exists (`du -sh`, skip missing ones). Order the sends small to
large so the useful things land first.

## Copy

| Item | Excludes | Note |
|---|---|---|
| Dotfiles: `~/.zshrc ~/.zprofile ~/.bash_profile ~/.bashrc ~/.gitconfig ~/.gitignore_global ~/.npmrc ~/.yarnrc.yml` | | One call, existing files only, into the home folder: `send … -a ~/.zshrc ~/.gitconfig … ./` |
| Config inside caches: `~/.m2/settings.xml`, `~/.gradle/gradle.properties`, `~/.gradle/init.d/` | | The caches around them are skipped; these are not |
| `~/.config/` | `mac-mover/` | `mac-mover/` holds this Mac's identity; the new Mac has its own |
| `~/.claude/` | `plugins/cache/ shell-snapshots/ statsig/ todos/` | Sessions, memory, settings. Send last among Claude items, after other sessions are idle |
| `~/.codex/` | `cache/ tmp/` | Codex sessions and config |
| `~/Library/Application Support/Claude/` (only `claude-code-sessions/`, `claude-code/`, `ccd-session-presets.json`) | | Claude Desktop's Code session list. Ask the user to quit Claude Desktop on the new Mac first |
| Project folders: `~/Gitlab ~/GitHub ~/Projects ~/ai ~/go/src ~/Documents` (those that exist) | `node_modules/ build/ target/ dist/ .gradle/ .next/ .turbo/ out/ .venv/ __pycache__/ .DS_Store` | Copy repos with their `.git`, so branches, stashes and worktrees come along |

Session history in `~/.claude` and `~/.codex` is keyed by absolute path. If the new Mac's home
or project paths differ, say that old sessions will not show until the paths match.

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
