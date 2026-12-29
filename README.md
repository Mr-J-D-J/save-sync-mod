# SaveSync

**Git-based automatic save sync for Minecraft 1.21.1 on NeoForge 21.1.268 (Java 21).**

[中文说明 / Chinese README](README.zh-CN.md)

A small group of friends can take turns on the same world: before you open a managed world,
SaveSync fetches the latest save from the shared GitHub repository and fast-forwards your local
copy; after you leave the world (integrated server stopped, world saved, `session.lock`
released) it commits and pushes your changes. The mod source repository is public; world saves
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
| [docs/MOD-NOTES.md](docs/MOD-NOTES.md) · [docs/CORE-NOTES.md](docs/CORE-NOTES.md) | Implementation notes for the NeoForge integration and the pure-Java core |
| [docs/SAVE-REPO-IMPORT.md](docs/SAVE-REPO-IMPORT.md) | How the save repository `Mr-J-D-J/Structure-1` was initialised and imported in batches |
| [docs/logs/build-release.log](docs/logs/build-release.log) | Sanitized release build/test log with the record JAR SHA-256 |

## Features

- **Scan everything, touch only what is managed.** Saves are discovered read-only in the
  current instance, other PCL2 versions (`versions/*/saves`) and optional extra roots. A save
  without `.git`, or whose `origin` (fetch and push URL) is not on the allowlist, is never
  modified.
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
- **Correct lifecycle timing.** Auto-pull runs in the world-open gate *before* the world is
  opened (client Mixin on `WorldOpenFlows`); auto-push runs only after the integrated server
  has fully stopped and `session.lock` is released. No Git write happens while a world is
  open.
- **Large-file chunking.** Files at or above 40 MiB are stored as content-addressed chunks of
  at most 20 MiB under `.sync-chunks/` with a manifest; they are restored and SHA-256
  verified on the other device. The original large file stays local and is excluded from Git.
- **Batched push.** Commits are created in batches of at most 512 MiB / 1500 files and pushed
  one by one; a failed push keeps the local commits and `/savesync retry` pushes them later. No
  force-push.
- **Non-interactive authentication.** The repository-scoped fine-grained token is read from an
  environment variable or a token file and injected only into the Git child process through
  `GIT_CONFIG_COUNT` / `http.extraHeader`; it never appears in argv, `.git/config`, logs or
  the mod JAR. `GIT_TERMINAL_PROMPT=0` prevents credential pop-ups.
- **In-game controls.** `/savesync` commands, Title Screen and Pause Menu buttons, a status
  screen, and the NeoForge Mods → Config screen.

## Requirements

- Minecraft **1.21.1** with NeoForge **21.1.268** (Java 21)
- Git 2.x on `PATH` (the core invokes `git` from `PATH`; `[git].gitExecutable` is reserved and
  not used yet)
- A GitHub fine-grained token scoped to the save repository. The mod always supplies a token for
  HTTPS `fetch`/`push`, including the public save repository (plain `git` can read a public
  repository anonymously, but SaveSync does not: without a configured token it fails fast with
  `AUTH_MISSING`). `Contents: Read and write` is required for auto-push; `Contents: Read-only`
  is sufficient for pull-only use. Never commit the token.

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
   `https://github.com/Mr-J-D-J/Structure-1.git`, scan the current instance and other PCL2
   versions, use branch `main`, and enable auto-pull/auto-push.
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
| `[general] autoPush` | `true` | Commit and push after leaving a managed world |
| `[general] notifyInChat` | `true` | Show sync progress/results in chat and the log |
| `[remotes] branch` | `main` | Branch used for sync |
| `[remotes] managedRemotes` | `["https://github.com/Mr-J-D-J/Structure-1.git"]` | Allowlist; both fetch and push URL must match |
| `[remotes] pushBlockedRemotes` | `[]` | Always write-blocked remotes (even with the public switch on) |
| `[security] allowPublicRemoteSync` | `false` | Explicitly allow syncing with the known-public **mod source** repository (`save-sync-mod`); does not affect the allowlisted save repository |
| `[scan] includeGameSaves` / `includePclVersionSaves` | `true` / `true` | Scan `<gameDir>/saves` and sibling `versions/*/saves` |
| `[scan] extraSaveRoots` | `[]` | Additional save roots to scan (each directly contains save folders) |
| `[dirty] sameCommit` | `confirm` | Local == remote but working tree dirty: `confirm`, `keep_local`, `overwrite_local` |
| `[dirty] behind` | `confirm` | Local behind with local changes: `confirm`, `keep_local`, `force_merge`, `overwrite_local` |
| `[git] tokenEnv` | `SAVESYNC_GITHUB_TOKEN` | Environment variable holding the token (takes priority) |
| `[git] tokenFile` | `config/savesync-token.txt` | Separate token file (relative to gameDir or absolute; must be outside save roots) |
| `[git] authUsername` | `x-access-token` | HTTP Basic user name for the token |
| `[git] gitExecutable` | `git` | Reserved; the core currently uses `git` from `PATH` |
| `[git] fetchTimeoutSeconds` / `pushTimeoutSeconds` | `300` / `1800` | Timeouts for network operations |
| `[storage] largeFileThresholdMiB` / `chunkSizeMiB` | `40` / `20` | Chunking threshold and maximum chunk size |
| `[storage] pushBatchMiB` / `pushBatchMaxFiles` | `512` / `1500` | Batch limits for commit+push |
| `[exclude] extraPatterns` | `[]` | Additional exclude patterns on top of the built-in managed excludes |
| `[ui] showTitleScreenButton` / `showPauseMenuButton` | `true` / `true` | Client entry buttons |

The exact sections are those written by `SaveSyncConfig`; read the generated
`config/savesync-common.toml` for the authoritative comments and current key names.

Built-in managed excludes always keep `voxy/`, `session.lock`, `logs/`, `crash-reports/`,
`*.log`, `*.tmp`, `*.bak`, `level.dat_old`, `.DS_Store` and `Thumbs.db` out of new commits
while keeping `.sync-chunks/` tracked.

## Commands

All commands are under `/savesync` and run asynchronously; results are reported in chat and in
the log.

| Command | Purpose |
| --- | --- |
| `/savesync status [save]` | Show managed/unmanaged state and the sync status of scanned saves |
| `/savesync scan` | Re-scan configured roots (read-only) |
| `/savesync list` | List discovered saves with their classification and remote |
| `/savesync pull [save]` | Manually pull a managed save (only while its world is closed) |
| `/savesync push [save]` | Manually commit and push a managed save (only while its world is closed) |
| `/savesync retry [save]` | Push pending local commits left by an earlier failed push |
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
    includePclVersionSaves = true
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
| `src/main/java/dev/savesync/mod/` | NeoForge integration: config, runtime, commands, token provider, scan roots |
| `src/main/java/dev/savesync/client/` | Client UI, world-open gate coordinator, auto-push hooks |
| `src/main/java/dev/savesync/mixin/` | Client Mixin that gates opening a managed world behind the pull |
| `src/main/resources/` | `neoforge.mods.toml`, `savesync.mixins.json`, `en_us` / `zh_cn` language files |
| `src/test/java/dev/savesync/` | JUnit 5 smoke and independent acceptance tests |
| `scripts/` | Acceptance and E2E helper scripts (not shipped in the JAR) |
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
  is pure Java and uses `git` from `PATH`, so other platforms should work but are not covered
  by the recorded test evidence.
- `/savesync init` is cleanup/repair for an **already managed** repository (see Commands); it
  does not bootstrap a brand-new save repository. Large initial imports are better done once
  with a controlled batch push script (for example `scripts/save-repo-seed/`) and then
  verified before friends start using the save.
- The save repository is public: anyone who can access `Mr-J-D-J/Structure-1` can read the
  world contents, and GitHub applies its repository size and push limits. There is no
  encryption or access control provided by SaveSync itself.

## Verification status

What the recorded evidence in `docs/logs/` and `test-logs/` covers, and what it does not:

- **Automated JUnit suite** — run by `gradlew build`; the exact totals, failures/skips and
  artifact hash for the release commit are recorded in `docs/logs/build-release.log`.
  Acceptance tests use local bare remotes and a copy of the real save on the author's machine;
  when `E:\save-sync-mod-test` or the save copy is absent they are skipped by JUnit
  assumptions rather than failed. See `docs/TEST-PLAN.md` for the matrix.
- **Real game client (E2E)** — in progress; see `docs/E2E-REPORT.md` for the current PASS /
  PARTIAL / BLOCKED table (auto-pull before world load on a managed world was observed on a
  candidate JAR; auto-push after exit, non-managed worlds and UI/commands are tracked there).
- **Real GitHub save repository** — the save repository import/push used a repository-scoped
  token injected outside the mod (see `docs/SAVE-REPO-IMPORT.md` when present). The mod's own
  in-game HTTPS push to the real repository is only verified to the extent recorded in
  `docs/E2E-REPORT.md` and `docs/MOD-NOTES.md`; local bare-remote tests do not replace that
  end-to-end check.
- **Not yet verified**: dedicated-server operation, non-Windows platforms, very large
  repositories near GitHub's size limits, and concurrent writers (unsupported by design).

## License

[MIT](LICENSE)
