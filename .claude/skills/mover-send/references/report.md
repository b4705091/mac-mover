# The plan file and the move report

`~/.config/mac-mover/plan.json` is the agreed plan. `/mover-send` writes it at the planning step and
reads it on reruns; `mover report` checks it against the new Mac. It holds the user's own paths, so
it stays in `~/.config/mac-mover/`, never in this repository.

```json
{
  "copy": [
    {"name": "Projects", "src": ["~/Projects/"], "dest": "Projects/", "exclude": ["@build"]},
    {"name": "Dotfiles", "src": ["~/.zshrc", "~/.gitconfig"], "dest": "./"}
  ],
  "skip": [{"path": "~/.npm", "reason": "npm cache, re-downloaded"}],
  "redo": ["Make a new SSH key on the new Mac"]
}
```

- `copy`: one entry per `send`. `src` and `dest` are exactly what the send uses (a trailing `/`
  copies a folder's contents into `dest`; `dest` is relative to the new Mac's home). `exclude` lists
  `--exclude` patterns; `"@build"` stands for the build-output excludes in
  [inventory.md](inventory.md). `"mode": "tar-meta"` sends the item as one tar pass that keeps
  extended attributes (apps); `move --catch-up` leaves such items alone.
- `skip`: every home-folder entry decided against, with the reason the user will read. Secrets the
  user said no to go here too.
- `redo`: what the new Mac still needs by hand: secrets not copied, installs, database steps.

`node "$M" report --relay <ip>` then:

- dry-runs each `copy` entry against the new Mac, 4 at a time (`--parallel N`; the receiver runs
  `--parallel 4`), leaving out sources that do not exist here: complete,
  incomplete (with files and size missing), not started, or not checked when it cannot reach it;
- sizes each `skip` path;
- lists every home-folder entry that is in neither list, largest first, as "not decided";
- names each custom launch agent whose program or folder in the home folder no copy item carries
  (`agent-gap` lines): add that folder to the plan, or the agent starts nothing on the new Mac;
- writes `~/mac-mover-dumps/move-report.html` (no scripts, nothing loaded from the web) and prints
  the same as text lines (`copied`, `skipped`, `undecided`, `redo`) plus a summary.

It changes nothing on either Mac, so rerun it whenever the user asks what is left. Without
`--relay` it still lists skips and undecided entries, which is how to review a plan before the move.
