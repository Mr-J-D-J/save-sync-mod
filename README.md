# SaveSync

**Git-based automatic save sync for Minecraft 1.21.1 on NeoForge 21.1.268 (Java 21).**

[中文说明 / Chinese README](README.zh-CN.md)

A small group of friends can take turns on the same world: before you open a managed world,
SaveSync fetches the latest save from the shared GitHub repository and fast-forwards your local
copy; after you leave the world (integrated server stopped, world saved, `session.lock`
released) it commits and pushes your changes. On entering a managed world the mod also starts a
small standalone **helper JVM**; in the normal flow the commit/push is done by that helper once
the game process exits (after you close the game) and a system-tray notification reports the
result. Returning to the title screen alone does not push while a live helper owns the save; the
in-process fallback covers only the cases where the helper was never started, has died, or is
already terminal. The mod source repository is public; world saves
live in a **separate save repository** — by default the public
[`Mr-J-D-J/Structure-1`](https://github.com/Mr-J-D-J/Structure-1) repository — and are only
touched when its remote is on the allowlist. **The save repository is public by the owner's
explicit choice: the world contents are visible to anyone who can access that repository.**

> Status: `0.1.0` — functional release of the sync core, NeoForge integration, client UI,
> commands and acceptance tests. See the documents below for usage, design and the current
> verification boundaries.

## Documentation

| Document | Contents |
| --- | --- |
| [README.zh-CN.md](README.zh-CN.md) | 中文说明：功能、安装、配置、命令、安全边界与限制 |
| [docs/USER-GUIDE.md](docs/USER-GUIDE.md) | Day-to-day guide: first run, shared-save workflow, commands, UI, troubleshooting |
| [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) | Installing into a NeoForge 1.21.1 instance, token placement, save-repository setup |
| [docs/SECURITY.md](docs/SECURITY.md) | Threat model: public save repository, allowlist, token handling, redaction |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) · [docs/CONTRACT.md](docs/CONTRACT.md) · [docs/EVENT-TIMING.md](docs/EVENT-TIMING.md) | Design, interfaces and the exact world-open/exit timing rules |
| [docs/TEST-PLAN.md](docs/TEST-PLAN.md) · [docs/TEST-REPORT.md](docs/TEST-REPORT.md) · [docs/E2E-REPORT.md](docs/E2E-REPORT.md) | Acceptance matrix, test results and the in-game E2E report |
| [docs/MOD-NOTES.md](docs/MOD-NOTES.md) · [docs/CORE-NOTES.md](docs/CORE-NOTES.md) · [docs/HELPER-NOTES.md](docs/HELPER-NOTES.md) | Implementation notes for the NeoForge integration, the pure-Java core and the standalone push helper (CLI, journal, IPC, timeouts, memory) |
| [docs/ARCHIVE-REOPEN.md](docs/ARCHIVE-REOPEN.md) · [docs/ARCHIVE-WORKFLOW-NOTES.md](docs/ARCHIVE-WORKFLOW-NOTES.md) · [docs/ARCHIVE-TEST-REPORT.md](docs/ARCHIVE-TEST-REPORT.md) | Archive & Reopen contract, the Structure-1 `savesync-archive.yml` workflow (inputs, release layout, permissions, recovery) and the archive test report |
| [docs/SAVE-REPO-IMPORT.md](docs/SAVE-REPO-IMPORT.md) | How the save repository `Mr-J-D-J/Structure-1` was initialised and imported in batches |
| [docs/logs/build-release.log](docs/logs/build-release.log) | Sanitized release build/test log with the record JAR SHA-256 |

## Features

- **Scan everything, touch only what is managed.** Saves are discovered read-only in the
  current instance's `saves/` directory and any configured extra roots. Scanning other PCL2
  versions (`versions/*/saves`) is opt-in: `[scan] includePclVersionSaves` defaults to `false`
  and only takes effect when set to `true`. A save without `.git`, or whose `origin` (fetch
  and push URL) is not on the allowlist, is never modified.
- **Allowlist + known-public gate.** Default allowlist is the save repository
  `https://github.com/Mr-J-D-J/Structure-1.git` (public by the owner's choice; HTTPS/SSH/
  `ssh://`/`git://`/case variants are normalised to one identity). Being public does not make
  it *known-public* in SaveSync's sense: only the mod **source** repository
  `Mr-J-D-J/save-sync-mod` is on the built-in known-public list, and it is write-blocked by
  default (`allowPublicRemoteSync=false`) even if it were added to the allowlist. The save
  repository is managed because it is explicitly allowlisted.
- **Safe pull/push state machine.** Clean and up to date → no-op. Behind and clean →
  `merge --ff-only`. Behind with local changes → never silently overwritten; default policy
  asks/keeps local, an explicit `force_merge` stashes, resets and re-applies (conflicts keep
  the stash). Ahead → pending commits are pushed. Diverged → auto-reset is refused and the
  error is reported.
- **World-open gate with a 20-second budget.** Auto-pull runs in the world-open gate *before*
  the world is opened (client Mixin on `WorldOpenFlows`). The gate shows a stage text, a
  countdown ("N seconds remaining") and a progress bar driven by elapsed time/stage (it does
  not claim byte-accurate progress); `[git] startupTimeoutSeconds` (default 20 s, 5–300 s) is
  the budget for one attempt. **Cancel** first asks for confirmation (keep waiting / abort and
  return to the save list); aborting calls the core's `cancelRunning()`, ignores the late
  result, opens no world and touches no save. When the budget expires or the network fails
  (`FETCH_FAILED` / `GIT_TIMEOUT`), a warning titled "Cannot connect to GitHub" offers
  **Retry** (a fresh attempt with a fresh deadline) or **Back**; the world is not opened.
  Confirmation prompts (dirty-tree decisions) and error screens are not timed.
- **Standalone post-exit helper + tray notification.** After a managed world is entered through
  the online gate (not an offline skip) and when `enabled && autoPush && helper.enabled`, the
  mod launches a separate JVM (`dev.savesync.helper.PushHelperMain`, same `java`/`javaw` as the
  game) with `--parent-pid` and a minimal heap (`-Xmx64m` class of flags). The helper does not
  run on the game thread: it polls the game process (`[helper] pollSeconds`, default 15 s),
  and once the game has exited it runs `autoPush` and shows a system-tray notification for
  "waiting for game exit", "game exited, committing/pushing", "success (N commits / nothing to
  push)" or "failed, local commits kept". Its log is `<gameDir>/logs/savesync-helper.log`; on
  a system without a tray it only logs (`traySupported=false`) and still completes the push.
  The in-process `ServerStoppedEvent` autoPush is kept as a **fallback only** when the helper
  was never started, has died, or is already terminal.
- **Chunked-push journal, helper timeout, resume and cancel.** A chunked/batched push writes a
  journal at `<save>/.git/savesync/push-journal.json` (planned batches, pushed batches,
  remaining commits, run id; no save content and no token). `[helper] timeoutSeconds` (default
  3600 s, 60–86400 s) is the total budget of one helper push counted from when pushing starts
  (not the waiting-for-exit period): on expiry the helper cancels the current push, marks the
  journal `TIMED_OUT`, notifies, and exits. The next time that save is opened, a "chunked push
  unfinished" screen offers **continue pushing** (starts a helper with `--resume`, using the
  journal's remaining work and a limit derived from the remaining bytes) or **cancel push**
  (journal becomes `CANCELLED`). Already pushed batches are never force-rewound; cancel only
  stops the current and later batches; local commits are kept and a later normal gate/push may
  push what is left.
- **Background-push conflict protection.** While a live helper is pushing a save (or the game
  has exited and its push has not finished), opening that save does not start another pull or
  open the world: a conflict screen says "save X is being synced in the background (stage …)"
  and offers **Wait** (returns to the save list without cancelling) or **Cancel background
  push** (writes a local control request and polls for the helper's acknowledgement for up to
  ~4 s without blocking rendering; "cancelled" or "already done" returns to the list, an
  ack timeout keeps the save blocked). A previous cancel that has not finished yet is shown as
  "the last cancel is still in progress" and can be continued. Manual `/savesync pull|push|
  retry|init` (and retry-all) refuse a save while an external live helper is active for it.
  The helper state/control/ack files live in `<gameDir>/config/savesync/helpers/` (local
  files, no network port, no token).
- **Large-file chunking.** Files at or above 40 MiB are stored as content-addressed chunks of
  at most 20 MiB under `.sync-chunks/` with a manifest; they are restored and SHA-256
  verified on the other device. The original large file stays local and is excluded from Git.
- **Batched push.** Commits are created in batches of at most 512 MiB / 1500 files and pushed
  one by one; a failed push keeps the local commits and `/savesync retry` pushes them later. No
  force-push. Progress of a chunked push is recorded in the journal (above) so an interrupted
  or timed-out push can be resumed without pushing finished batches again.
- **Non-interactive authentication.** The repository-scoped fine-grained token is read from an
  environment variable or a token file and injected only into the Git child process through
  `GIT_CONFIG_COUNT` / `http.extraHeader`; it never appears in argv, `.git/config`, logs or
  the mod JAR. `GIT_TERMINAL_PROMPT=0` prevents credential pop-ups.
- **Archive & Reopen (T15–T21).** From a world that is **not** the target save,
  `/savesync archive <save>` (alias `archive-reopen`) opens a confirmation screen: it states
  the target save, the two-phase consequence and that the action cannot be cancelled after
  confirmation; the **Continue** button becomes clickable only after a 5 s countdown. After
  confirmation a local op is queued (`<gameDir>/config/savesync/archive/<repoKey>.op.json`)
  and a standalone worker JVM (`dev.savesync.archive.ArchiveWorkerMain`, log
  `<gameDir>/logs/savesync-archive.log`) runs the pipeline: it validates that the save is
  managed, clean and not behind/diverged from the remote; builds a **single root commit C**
  whose tree is the managed snapshot plus `.github/workflows/savesync-archive.yml` and
  `savesync-archive-seq.txt` (= seq + 1); uploads the objects through a temporary staging ref
  `refs/savesync-archive/<runId>`; dispatches the `SaveSync Archive` workflow in the save
  repository; waits for the GitHub Release whose tag is
  `<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>` (assets `<seq>-part-001.zip`, … and
  `<seq>-SHA256SUMS.txt`); verifies that the release and its assets exist; **only then**
  force-pushes C to the branch and resets the local save to C (seq file = seq + 1, worktree
  clean). Any failure before that point leaves the remote `main` untouched. The target save
  is blocked for the whole operation (`ArchiveBlockScreen`) and cannot be opened.
- **Archive adoption on other devices.** Before the normal world-open gate, SaveSync compares
  the save's local `savesync-archive-seq.txt` with the remote sequence. If the remote sequence
  is newer, `ArchiveMismatchScreen` offers **Cancel** (no change) or **Overwrite local and
  continue**: adoption clones the remote branch (`--depth 1`), validates that it is the
  expected single-root commit and sequence, moves the old local save directory to
  `<gameDir>/savesync-archive-backups/<saveName>-seq<localSeq>-<yyyyMMdd-HHmmss>` (a backup is
  mandatory), and moves the clone into place. Until it completes the target stays blocked; a
  failure restores the old save where possible. Archive operations themselves are resumable
  after a timeout or process exit: per-step/per-chunk state is stored,
  `[archive].chunkTimeoutSeconds` (default 1800 s) applies to each step/chunk only after the
  game process exits, and re-running the worker skips already-completed chunks/steps by
  checking the remote.
- **In-game controls.** `/savesync` commands, Title Screen and Pause Menu buttons, a save
  manager (including a "background syncing (stage …)" marker and an empty-scan hint), the
  pending-push and helper-conflict screens, and a fully translated NeoForge Mods → Config
  screen (English and Chinese, 98 language keys).

## Requirements

- Minecraft **1.21.1** with NeoForge **21.1.268** (Java 21)
- Git 2.x on `PATH` (the core invokes `git` from `PATH`; `[git].gitExecutable` is reserved and
  not used yet)
- A GitHub fine-grained token scoped to the save repository. The mod always supplies a token for
  HTTPS `fetch`/`push`, including the public save repository (plain `git` can read a public
  repository anonymously, but SaveSync does not: without a configured token it fails fast with
  `AUTH_MISSING`). `Contents: Read and write` is required for auto-push; `Contents: Read-only`
  is sufficient for pull-only use. Never commit the token.
- The standalone helper runs on the same JDK as the game (`java`/`javaw` of the current JVM) and
  inherits the token through the environment variable name or token-file path passed to it —
  the token value is never placed on its command line. Tray notifications need an interactive
  desktop session; on a headless or tray-less system the helper logs instead and still pushes.
- Archive & Reopen needs more than fetch/push access to the save repository. The token is
  used by Git and by the archive worker's GitHub API calls (dispatch workflow, read runs,
  verify the release/assets). Grant the save-repository token: **Contents: Read and write**
  (force-push the single commit), **Actions: Read and write** (dispatch and poll the
  `savesync-archive.yml` workflow), **Workflows: Read and write** (push commits that carry
  `.github/workflows/savesync-archive.yml`) and **Metadata: Read**; these are sufficient —
  do **not** grant Administration or Secrets. The repository must have Actions enabled and
  the workflow installed on its default branch (Structure-1 `main` already carries it; the
  template copy is `scripts/archive-workflow/savesync-archive.yml`). The workflow itself runs
  with the repository's `GITHUB_TOKEN`; the personal token is never passed to it.

## Build and test

PowerShell (adjust the JDK path if needed):

```powershell
$env:JAVA_HOME = 'D:\JDK\jdk-21.0.11.10-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

# On the author's machine maven.neoforged.net is unreachable: rewrite the Maven hosts to the
# NeoForged CDN at runtime (the script lives in tools/init-mirrors.gradle).
.\gradlew.bat -I .\tools\init-mirrors.gradle --console=plain build
```

On a network that can reach `maven.neoforged.net` directly (e.g. GitHub Actions), drop
`-I .\tools\init-mirrors.gradle`:

```bash
./gradlew --console=plain build
```

The `build` task compiles production code, runs the JUnit 5 suite and builds the mod JAR:

- `test` runs `SmokeTest` plus the independent acceptance tests in
  `src/test/java/dev/savesync/acceptance/`. The heavy acceptance fixtures use the real save
  copy and scratch space under `E:\save-sync-mod-test`; when that directory does not exist the
  affected tests are skipped via JUnit assumptions rather than failed.
- `jar` alone (or `build -x test`) builds the artifact without running tests.
- Useful tasks: `test`, `jar`, `compileJava`, `compileTestJava`, `runClient`, `runServer`,
  `--stop`.

Artifact: `build/libs/savesync-0.1.0.jar` (see `docs/logs/build-release.log` for the recorded
build, test summary and SHA-256).

## Install

1. Build the JAR (above) or take the artifact from `build/libs/`.
2. Copy `savesync-0.1.0.jar` into the NeoForge 1.21.1 instance's `mods/` directory.
3. Start the game once. SaveSync creates `config/savesync-common.toml` next to the instance's
   `saves/` directory. The defaults already point at the public save repository
   `https://github.com/Mr-J-D-J/Structure-1.git`, scan the current instance's `saves/`, use
   branch `main`, and enable auto-pull, auto-push and the standalone helper. Scanning other
   PCL2 versions is opt-in (`[scan] includePclVersionSaves = true`).
4. Provide the token for the save repository, either as the environment variable
   `SAVESYNC_GITHUB_TOKEN` or in the separate file
   `<instance>/config/savesync-token.txt` (default `[git].tokenFile=config/savesync-token.txt`,
   relative to the game directory; an absolute path is also accepted). The file must stay
   outside all save directories and outside version control. A fine-grained token scoped to
   `Mr-J-D-J/Structure-1` is required for the mod's HTTPS fetch/push even though the repository
   is public; grant `Contents: Read and write` for auto-push (or `Read-only` for pull-only).
5. Make sure `git` is available on `PATH` for the game process (the `GIT_TERMINAL_PROMPT=0`
   environment means a missing/invalid token fails fast instead of opening a prompt).

A managed world is one whose `.git` `origin` matches the allowlist. A world without `.git`, or
with an origin outside the allowlist, is shown as unmanaged and is never modified.

## Configuration

Create/edit `<gameDir>/config/savesync-common.toml` (also reachable in game via
Mods → SaveSync → Config). The file never contains a token value.

| Key (TOML section) | Default | Meaning |
| --- | --- | --- |
| `[general] enabled` | `true` | Master switch for automatic sync and the world-open gate |
| `[general] autoPull` | `true` | Fetch and safely pull before a managed world opens |
| `[general] autoPush` | `true` | Allow commit and push after leaving a managed world (normally performed by the standalone helper once the game exits; in-process fallback only when no live helper owns the save) |
| `[general] notifyInChat` | `true` | Show sync progress/results in chat and the log |
| `[remotes] branch` | `main` | Branch used for sync |
| `[remotes] managedRemotes` | `["https://github.com/Mr-J-D-J/Structure-1.git"]` | Allowlist; both fetch and push URL must match |
| `[remotes] pushBlockedRemotes` | `[]` | Always write-blocked remotes (even with the public switch on) |
| `[security] allowPublicRemoteSync` | `false` | Explicitly allow syncing with the known-public **mod source** repository (`save-sync-mod`); does not affect the allowlisted save repository |
| `[scan] includeGameSaves` / `includePclVersionSaves` | `true` / **`false`** | Scan `<gameDir>/saves`; scanning other PCL2 versions (`versions/*/saves`) is opt-in (default off) |
| `[scan] extraSaveRoots` | `[]` | Additional save roots to scan (each directly contains save folders) |
| `[dirty] sameCommit` | `confirm` | Local == remote but working tree dirty: `confirm`, `keep_local`, `overwrite_local` |
| `[dirty] behind` | `confirm` | Local behind with local changes: `confirm`, `keep_local`, `force_merge`, `overwrite_local` |
| `[git] tokenEnv` | `SAVESYNC_GITHUB_TOKEN` | Environment variable holding the token (takes priority) |
| `[git] tokenFile` | `config/savesync-token.txt` | Separate token file (relative to gameDir or absolute; must be outside save roots) |
| `[git] authUsername` | `x-access-token` | HTTP Basic user name for the token |
| `[git] gitExecutable` | `git` | Reserved; the core currently uses `git` from `PATH` |
| `[git] fetchTimeoutSeconds` / `pushTimeoutSeconds` | `300` / `1800` | Timeouts for network operations |
| `[git] startupTimeoutSeconds` | `20` | Total budget in seconds for one world-open gate attempt (5–300): countdown/progress/stages; on expiry the attempt is cancelled and the world is not opened. Confirmation and error phases are not timed |
| `[helper] enabled` | `true` | Start the standalone helper after entering a managed world through the online gate |
| `[helper] pollSeconds` | `15` | Helper poll interval for game-process exit (5–120 s) |
| `[helper] timeoutSeconds` | `3600` | Total budget of one helper push from push start (60–86400 s); on expiry the current push is cancelled, the journal is marked `TIMED_OUT` and the helper exits; the next entry offers resume/cancel |
| `[archive] enabled` | `true` | Enable Archive & Reopen. `false` makes `/savesync archive` report that it is disabled; in-progress archive/adopt operations are still recognised and still block entry |
| `[archive] chunkTimeoutSeconds` | `1800` | Timeout per chunk/step of the archive worker **after the game process has exited** (60–7200 s); timeout keeps state for resumption |
| `[storage] largeFileThresholdMiB` / `chunkSizeMiB` | `40` / `20` | Chunking threshold and maximum chunk size |
| `[storage] pushBatchMiB` / `pushBatchMaxFiles` | `512` / `1500` | Batch limits for commit+push |
| `[exclude] extraPatterns` | `[]` | Additional exclude patterns on top of the built-in managed excludes |
| `[ui] showTitleScreenButton` / `showPauseMenuButton` | `true` / `true` | Client entry buttons |

There are **32 configuration keys** in total. The exact sections are those written by
`SaveSyncConfig`; read the generated `config/savesync-common.toml` for the authoritative
comments and current key names.

Built-in managed excludes always keep `voxy/`, `session.lock`, `logs/`, `crash-reports/`,
`*.log`, `*.tmp`, `*.bak`, `level.dat_old`, `.DS_Store` and `Thumbs.db` out of new commits
while keeping `.sync-chunks/` tracked.

## Commands

All commands are under `/savesync` and run asynchronously; results are reported in chat and in
the log. While an external live helper is active for a save, manual `pull`/`push`/`retry`/
`init` for that save are refused (and retry-all skips it); wait for the helper or cancel it
from the conflict screen. Continuing or cancelling an unfinished chunked push is done from the
pending-push screen shown when opening that save — there is no separate command for it.
`/savesync archive` is deliberately available only from inside a world that is **not** the
target save; preparing an archive from a world keeps the target closed and blocked while the
worker runs. An active archive/adopt operation takes precedence over the other screens in the
gate (`ArchiveBlockScreen` → cancel-pending → live helper → unfinished journal → archive
sequence check → normal sync gate). Archive/adopt confirmations cannot be cancelled after
they are accepted.

| Command | Purpose |
| --- | --- |
| `/savesync status [save]` | Show managed/unmanaged state and the sync status of scanned saves |
| `/savesync scan` | Re-scan configured roots (read-only) |
| `/savesync list` | List discovered saves with their classification and remote |
| `/savesync pull [save]` | Manually pull a managed save (only while its world is closed) |
| `/savesync push [save]` | Manually commit and push a managed save (only while its world is closed) |
| `/savesync retry [save]` | Push pending local commits left by an earlier failed push |
| `/savesync archive <save>` (alias `archive-reopen`) | Archive & Reopen the target save: after confirmation, upload the snapshot to a GitHub Release and then force-push the single root commit over the branch history. Only from a world of a **different** save; target must be managed and have no active helper/journal/archive op; disabled by `[archive] enabled=false` |
| `/savesync init [save]` | Managed-repository cleanup only: write/sync the managed exclude block, safely untrack already-tracked excluded paths (keeping the files on disk), and prepare the first commit for an existing managed repository. It never runs `git init` on an unmanaged folder and never changes remotes. |
| `/savesync config` | Show the effective configuration |
| `/savesync help` | Command help |

## Security

- No tokens, secrets or environment dumps are stored in this repository. `.gitignore` blocks
  common token/secret file patterns; the real token lives outside the working tree.
- The save repository is separate from the mod source repository. It is **public** by the
  owner's choice (`Mr-J-D-J/Structure-1`), so save contents are visible to anyone with access
  to that repository and GitHub's repository size/push limits apply. Do not put real-world
  secrets or personal data into a public save. Only the mod source repository
  (`Mr-J-D-J/save-sync-mod`) is treated as known-public and write-blocked by default.
- Tokens are passed to Git only via the child-process environment; logs and error messages are
  redacted. Git access for this repository itself uses SSH.
- Remote URLs containing embedded credentials are rejected; HTTPS remotes must carry no
  userinfo, and authentication is supplied out-of-band.
- The helper receives only the token **environment variable name** and/or **token-file path**;
  the token value never appears on its command line, in its log, in tray notifications, in the
  IPC state/control/ack files or in the push journal. The token file must stay outside every
  scanned save root. Helper IPC is local files under `<gameDir>/config/savesync/helpers/`
  (no network port); the push journal lives in `<save>/.git/savesync/push-journal.json` (no
  save content, no token, not part of the worktree). Tray notifications can include the save
  name and commit counts.
- The archive worker receives only `--token-file <abs>` / `--token-env <name>` (never the
  token value); op state under `<gameDir>/config/savesync/archive/`, worker logs, release
  notes and tray text contain no token. The workflow runs with the repository `GITHUB_TOKEN`
  (`contents: write`) — the personal token is not forwarded. Only `refs/savesync-archive/*`
  is used for staging; the force push happens only after the release and its part assets
  have been verified, and it replaces the branch history with the single root commit C. The
  Release is the backup (tag points at C); other devices keep the replaced save in
  `<gameDir>/savesync-archive-backups/`. Because `Mr-J-D-J/Structure-1` is public, its
  Releases and assets (the archive zips) are public as well — do not archive saves that
  contain real-world secrets. The archive zip excludes `.git/`, `.github/`,
  `savesync-archive-seq.txt`, `voxy/`, logs, `session.lock` etc. (managed excludes).

## Configuration example

`<gameDir>/config/savesync-common.toml` is generated on first launch. A minimal configuration
that uses the defaults explicitly (no token value belongs in this file):

```toml
[general]
    enabled = true
    autoPull = true
    autoPush = true
    notifyInChat = true

[remotes]
    branch = "main"
    managedRemotes = ["https://github.com/Mr-J-D-J/Structure-1.git"]
    pushBlockedRemotes = []

[scan]
    includeGameSaves = true
    includePclVersionSaves = false
    extraSaveRoots = []

[dirty]
    sameCommit = "confirm"
    behind = "confirm"

[git]
    authUsername = "x-access-token"
    tokenEnv = "SAVESYNC_GITHUB_TOKEN"
    tokenFile = "config/savesync-token.txt"
    gitExecutable = "git"
    fetchTimeoutSeconds = 300
    pushTimeoutSeconds = 1800
    startupTimeoutSeconds = 20

[helper]
    enabled = true
    pollSeconds = 15
    timeoutSeconds = 3600

[archive]
    enabled = true
    chunkTimeoutSeconds = 1800

[storage]
    largeFileThresholdMiB = 40
    chunkSizeMiB = 20
    pushBatchMiB = 512
    pushBatchMaxFiles = 1500

[exclude]
    extraPatterns = []

[ui]
    showTitleScreenButton = true
    showPauseMenuButton = true

[security]
    allowPublicRemoteSync = false
```

The authoritative key names, sections and comments are those written by
`src/main/java/dev/savesync/mod/SaveSyncConfig.java`; edit the generated file rather than
hand-creating a partial one. For the token, use **either**:

- an environment variable for the game process: `SAVESYNC_GITHUB_TOKEN=...`, or
- a file at `<gameDir>/config/savesync-token.txt` containing only the token (UTF-8, optional
  BOM, first non-blank non-`#` line is used; it must be outside every scanned save root and
  must never be committed).

Never put the token in `savesync-common.toml`, in a remote URL, or in the repository.

## Layout

| Path | Purpose |
| --- | --- |
| `src/main/java/dev/savesync/SaveSyncMod.java` | `@Mod("savesync")` entry point: config, runtime, commands |
| `src/main/java/dev/savesync/core/` | Pure-Java sync core: Git wrapper, state machine, chunking, batching, allowlist policy, scanner |
| `src/main/java/dev/savesync/helper/` | Standalone post-exit push helper: `PushHelperMain`, CLI options, journal/tracker, timeouts, local IPC, parent watch, token source, tray notifier |
| `src/main/java/dev/savesync/archive/` | Archive & Reopen core: `ArchiveEngine` (single root commit C, staging chunks, workflow dispatch, release verification, force push, ADOPT backup/replace), `ArchiveStore`/`ArchiveOp` (op state and queue), `ArchiveRemote` (seq/main lookup), `ArchiveApi` (GitHub API), `ArchiveGit`, `ArchiveNaming`, `ArchiveWorkerMain`/`ArchiveWorkerOptions` |
| `src/main/java/dev/savesync/mod/` | NeoForge integration: config, runtime, commands, token provider, scan roots, gate timing, helper launcher/conflict logic, pending-push planning |
| `src/main/java/dev/savesync/client/` | Client UI: save manager, world-open gate and countdown, helper-conflict screen, pending-push screen, archive confirm / block / checking / mismatch screens and bridge, auto-push hooks |
| `src/main/java/dev/savesync/mixin/` | Client Mixin that gates opening a managed world behind the pull |
| `src/main/resources/` | `neoforge.mods.toml`, `savesync.mixins.json`, `en_us` / `zh_cn` language files |
| `src/test/java/dev/savesync/` | JUnit 5 smoke and independent acceptance tests |
| `scripts/` | Acceptance and E2E helper scripts (not shipped in the JAR) |
| `scripts/archive-workflow/savesync-archive.yml` | Template of the archive workflow that lives in the save repository's `.github/workflows/` (it is intentionally not placed under this repo's `.github/workflows/`) |
| `tools/init-mirrors.gradle` | Local-only Maven mirror rewrite (not used in CI) |
| `docs/` | Architecture, contract, event timing, test plan and sanitized evidence logs |
| `docs/logs/` | Sanitized build/test logs |

## Version pins

| Property | Value |
| --- | --- |
| Minecraft | `1.21.1` |
| NeoForge | `21.1.268` |
| ModDevGradle | `2.0.148` |
| Gradle wrapper | `9.8.2` |
| Java / toolchain | `21` |
| modId / mod name | `savesync` / `SaveSync` |
| Package / entry point | `dev.savesync` / `dev.savesync.SaveSyncMod` |

`neoforge.mods.toml` keeps the explicit `modLoader="javafml"` + `loaderVersion` fields that
FML 4.x on 1.21.1 requires, plus the `[[mixins]]` block pointing at `savesync.mixins.json`.

## Known limitations

- **Single writer at a time.** SaveSync does not provide a remote distributed lock; the group
  agreement "only one person opens the world at a time; say so in chat, sync before playing
  and wait for push to finish before handing over" still applies. Diverged histories are
  reported, never auto-reset.
- Automatic pull/push is a single-player client feature. A dedicated server loads the mod and
  registers commands but does not auto-sync.
- Windows is the primary tested platform (paths, CRLF handling, local bare remotes); the code
  is pure Java and uses `git` from `PATH`. Linux CI runs the portable subset of the suite
  (mod/core unit tests and smoke; fixture-dependent tests are skipped by JUnit assumptions), so
  Linux is not covered by the full fixture-based evidence.
- **Helper preconditions.** The standalone helper is started only after a managed world is
  entered through the online gate and only when `enabled`, `autoPush` and `[helper] enabled` are
  all true. With `autoPull=false` (gate not active), `enabled=false`, `autoPush=false`, or an
  offline skip, no helper is launched; returning to the title screen then relies on the
  in-process fallback (which does not push when `enabled=false` or `autoPush=false`). A helper
  that is alive when the game exits owns the push; closing the game is what triggers it.
- **Helper timeout / cancel boundaries.** On `[helper] timeoutSeconds` expiry, or on "cancel
  background push", the helper cancels the current and later batches only. Batches that were
  already pushed cannot be force-rewound; local commits that were not pushed remain and a later
  gate/autoPush may push them. The journal records `TIMED_OUT` / `CANCELLED` so the next entry
  offers resume or cancel. Tray notifications need an interactive desktop; otherwise the helper
  only logs. The helper runs in its own JVM (measured working set ~44 MB while waiting, ~50 MB
  while pushing, ~93 MB while a tray notification is shown on the author's machine; see
  `docs/HELPER-NOTES.md`).
- `/savesync init` is cleanup/repair for an **already managed** repository (see Commands); it
  does not bootstrap a brand-new save repository. Large initial imports are better done once
  with a controlled batch push script (for example `scripts/save-repo-seed/`) and then
  verified before friends start using the save.
- The save repository is public: anyone who can access `Mr-J-D-J/Structure-1` can read the
  world contents, and GitHub applies its repository size and push limits. There is no
  encryption or access control provided by SaveSync itself.
- **Archive & Reopen boundaries.** Archiving needs GitHub Actions and the installed
  `savesync-archive.yml` workflow in the save repository, a token with the scopes listed
  above and network access to GitHub's API. The pre-force-push failure paths are designed to
  leave remote `main` untouched; once the force push has happened the old branch history is
  replaced by the single root commit C (the Release is the backup). Already-pushed archive
  Releases and tags are not rolled back. Multi-GB archives are split by the workflow into
  parts below 2 GiB (default 1800 MiB) and take correspondingly long to create/upload;
  GitHub Release asset limits and the save repository's size/retention limits apply. The
  ADOPT path never merges: it replaces the local save with the remote single-root snapshot
  after keeping a timestamped backup of the old local directory. A real (non-mock) GitHub
  Actions/Release/force-push run is a live-repository operation and must be done in
  coordination with the repository owner; see `docs/ARCHIVE-WORKFLOW-NOTES.md`,
  `docs/ARCHIVE-TEST-REPORT.md` and `docs/E2E-REPORT.md` for exactly what was exercised.
- The D-drive original instance/save was adapted on 2026-12-30 (independent backup, `.git`
  and metadata files copied/merged; see `docs/DEPLOYMENT.md` and the D-adapt report in
  `test-logs/d-adapt/`); the E-drive copy and `-test` instance remain the experiment
  fixtures. The mod's real-GitHub HTTPS fetch/push has not been verified end-to-end with the
  final JAR; local bare remotes and token-redaction tests stand in for it (external seeder
  pushes to Structure-1 succeeded — see `docs/SAVE-REPO-IMPORT.md`).

## Verification status

What the recorded evidence in `docs/logs/` and `test-logs/` covers, and what it does not:

- **T15–T21 Archive & Reopen release (2026-12-30)** — the final clean build
  (`clean build --no-build-cache`, 8m 31s) ran **222 tests in 38 suites: 222 passed, 0 failed,
  0 errors, 0 skipped** (acceptance 73 = old 51 + archive 22; core 39 = old 23 + archive 16;
  helper 20; mod 88 = old 63 + archive 24 + SyncSettings 8; Smoke 2) and produced
  `savesync-0.1.0.jar` (527,719 bytes, SHA-256
  `acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`; the 21:14:47 candidate
  and the 21:27:18 clean-build jar are byte-identical). Archive evidence:
  `docs/ARCHIVE-TEST-REPORT.md` (independent acceptance 22/22 + jar-level CLI),
  `docs/ARCHIVE-WORKFLOW-NOTES.md` (workflow mock 54 assertions + real Actions runs),
  `docs/ARCHIVE-CORE-NOTES.md`, core worker harness 9/9 scenarios / 140 checks
  (`test-logs/archive/run-20261230-205731/`), mod 88/88 and T16 harness 49/49; totals and
  paths are in the newest section of `docs/logs/build-release.log`.
- **Archive & Reopen real-GitHub E2E** — `docs/E2E-REPORT.md` §16: on candidate `ACD654C0` the
  worker CLI path was exercised against real Structure-1 Actions/Releases: a real ARCHIVE run
  completed (Actions run → multi-part Release + SHA256SUMS → verified → force push to the
  **non-main test branch `archive-e2e`** → local reset → COMPLETED; Structure-1 `main` stayed at
  `384914aa…`), and a real ADOPT CLI run passed (old local save backed up and replaced by the
  remote single-root snapshot). The workflow v3 template is
  `scripts/archive-workflow/savesync-archive.yml` (49,120 bytes, SHA-256 `a8e74d6d…`); the mod
  repository's `.github/workflows/` contains only `build.yml`. **Not yet executed on the final
  jar: the in-game UI path** (`/savesync archive` command input, 5 s Continue countdown,
  ArchiveBlock/Checking/Mismatch screens, tray-bubble visuals) — the desktop was locked; those
  behaviours are covered by pure-logic tests (G-05 / mod archive unit tests), the mock-API
  worker acceptance and the real CLI path. Real archive runs inside the game client remain to
  be verified after unlock. Worker TLS on Windows needed
  `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT`; the mod now adds it only on Windows for the
  worker JVM.
- **Automated JUnit suite** — run by `gradlew build`. The 2026-12-30 T9–T14 release clean build
  (`clean build --no-build-cache`, 7m 18s) ran **159 tests in 28 suites: 159 passed, 0 failed,
  0 errors, 0 skipped** (acceptance 51, core 23, helper 20, mod 63, Smoke 2) and produced
  `savesync-0.1.0.jar` (392,151 bytes, SHA-256
  `C88F1EC68A75C40C91EFFD8EA46330F104F92E1BCD9C2168E73CC17101531094`); the exact totals and
  evidence paths are recorded in the new section of `docs/logs/build-release.log` and in
  `docs/TEST-REPORT.md`. The 2026-12-29 release ran 75/75. Helper harness evidence:
  `test-logs/helper/run-20261230-180710/` (8/8) and `docs/HELPER-NOTES.md`. Acceptance
  fixtures use local bare remotes and a copy of the real save on the author's machine; when
  `E:\save-sync-mod-test` or the save copy is absent (e.g. on CI) they are skipped by JUnit
  assumptions rather than failed. See `docs/TEST-PLAN.md`.
- **Real game client (E2E)** — `docs/E2E-REPORT.md` holds the current PASS/PARTIAL/BLOCKED
  table with the tested JAR SHA for each result. On 2026-12-30 the previous final JAR
  `FE21ACD6` was re-tested end-to-end: A (pull before world load), B (exit → autoPush → remote
  commit), C (unmanaged worlds untouched) and D (commands + title/pause buttons + config UI)
  all PASSED; D had one untranslated config-label defect, addressed by the new JAR's
  `.translation` keys. The new JAR `C88F1EC6` was verified on the real client for **fresh
  first launch with no config** (the first-launch NPE is fixed). The **final real-client
  retest of the slow-push-cancel fix was not completed because the desktop was locked**;
  that behaviour is covered by the automated G-03/G-04 regressions (pre-receive cancel must
  not let a late hook update the remote; post-receive-window cancel reconciles as pushed;
  `test-logs/run-g5-180549.log`, 4/4) and helper harness 8/8. The standalone helper and tray
  notification, 20 s gate countdown/cancel/timeout, conflict and pending-push screens have
  automated coverage; whether each was observed in-game on the new JAR is whatever
  `docs/E2E-REPORT.md` records — tray notifications should not be assumed to have been
  observed in-game unless that report says so.
- **Real GitHub save repository** — the save repository import/push used a repository-scoped
  token injected outside the mod (see `docs/SAVE-REPO-IMPORT.md` when present). The mod's own
  in-game HTTPS push to the real repository is only verified to the extent recorded in
  `docs/E2E-REPORT.md` and `docs/MOD-NOTES.md`; local bare-remote tests do not replace that
  end-to-end check.
- **Not yet verified**: dedicated-server operation, full fixture suite on non-Windows
  platforms, very large repositories near GitHub's size limits, the D-drive formal instance's
  in-game archive flow (D was adapted and installed on 2026-12-30), multi-GB real archives,
  and concurrent writers (unsupported by design).

## License

[MIT](LICENSE)
