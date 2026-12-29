<#
.SYNOPSIS
  Capture a read-only snapshot of SaveSync E2E state (git refs, world manifests, .git metadata, SaveSync logs).

.DESCRIPTION
  Used by the real-client E2E run at phases: pre / after-pull / in-world / post / post-push.
  Never runs worktree-mutating git commands on an open world while -SafeGit is passed:
    * refs and logs are read from the bare remote / .git directory without touching the worktree index;
    * `git status` is only run when -SafeGit is NOT set.
  Output: <OutDir>/*.json + logs copies. No token is read.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory=$true)][string]$RunId,
    [Parameter(Mandatory=$true)][ValidateSet('pre','after-pull','in-world','post','post-push')][string]$Phase,
    [switch]$SafeGit,
    [string]$Note = ''
)

$ErrorActionPreference = 'Stop'
function Write-Utf8NoBom([string]$Path, [string]$Text) {
    [System.IO.File]::WriteAllText($Path, $Text, (New-Object System.Text.UTF8Encoding($false)))
}
function Invoke-Capture {
    param([string]$Dir, [string[]]$GitArgs, [switch]$AllowFail)
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try {
        if ($Dir.StartsWith('--git-dir=')) { $out = & git @($Dir) @GitArgs 2>&1 | ForEach-Object { "$_" } | Out-String }
        else { $out = & git -C $Dir @GitArgs 2>&1 | ForEach-Object { "$_" } | Out-String }
        $code = $LASTEXITCODE
    } finally { $ErrorActionPreference = $old }
    if ($code -ne 0 -and -not $AllowFail) { return [pscustomobject]@{ ExitCode = $code; Output = $out.Trim() } }
    return [pscustomobject]@{ ExitCode = $code; Output = $out.Trim() }
}
function Get-FileManifest([string]$Root, [string[]]$ExcludeDirNames = @()) {
    $rows = New-Object System.Collections.Generic.List[object]
    $rootFull = [System.IO.Path]::GetFullPath($Root).TrimEnd('\') + '\'
    if (-not (Test-Path -LiteralPath $Root)) { return $rows }
    foreach ($f in Get-ChildItem -LiteralPath $Root -Recurse -Force -File -ErrorAction SilentlyContinue | Sort-Object FullName) {
        $rel = $f.FullName.Substring($rootFull.Length).Replace('\', '/')
        $skip = $false
        foreach ($ex in $ExcludeDirNames) { if ($rel -eq $ex -or $rel.StartsWith($ex + '/')) { $skip = $true } }
        if ($skip) { continue }
        try { $h = (Get-FileHash -LiteralPath $f.FullName -Algorithm SHA256).Hash.ToLowerInvariant() } catch { $h = 'ERROR:' + $_.Exception.Message }
        $rows.Add([ordered]@{ path = $rel; size = $f.Length; sha256 = $h })
    }
    return $rows
}
function Get-GitDirSnapshot([string]$Dir) {
    $gitDir = Join-Path $Dir '.git'
    $res = [ordered]@{ exists = (Test-Path -LiteralPath $gitDir) }
    if (-not $res.exists) { return $res }
    $files = @(Get-ChildItem -LiteralPath $gitDir -Recurse -Force -File -ErrorAction SilentlyContinue | Sort-Object FullName | ForEach-Object {
        [ordered]@{ rel = $_.FullName.Substring($gitDir.Length + 1).Replace('\','/'); size = $_.Length; mtimeUtc = $_.LastWriteTimeUtc.ToString('o'); sha256 = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant() }
    })
    $res['fileCount'] = $files.Count
    $res['files'] = $files
    $res['refs'] = @(Get-ChildItem -LiteralPath (Join-Path $gitDir 'refs') -Recurse -File -ErrorAction SilentlyContinue | Sort-Object FullName | ForEach-Object {
        [ordered]@{ rel = $_.FullName.Substring($gitDir.Length + 1).Replace('\','/'); sha = (Get-Content -LiteralPath $_.FullName -Raw).Trim() }
    })
    return $res
}

$RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$TestDir = 'D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test'
$SavesDir = Join-Path $TestDir 'saves'
$SyncWorld = Join-Path $SavesDir 'SyncE2E'
$PlainWorld = Join-Path $SavesDir 'PlainWorld'
$OtherWorld = Join-Path $SavesDir 'OtherRemoteWorld'
$Bare = 'E:\save-sync-mod-test\e2e\remote\savesync-e2e.git'
$OtherBare = 'E:\save-sync-mod-test\e2e\remote\other-not-managed.git'
$OutDir = Join-Path $RepoRoot "test-logs\e2e\runs\$RunId\state\$Phase"
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$now = Get-Date

# ---- SyncE2E (managed) ----
$sync = [ordered]@{ dir = $SyncWorld; exists = (Test-Path -LiteralPath $SyncWorld); hasGit = (Test-Path -LiteralPath (Join-Path $SyncWorld '.git')) }
if ($sync.hasGit) {
    $sync['head'] = (Invoke-Capture $SyncWorld @('rev-parse','HEAD')).Output
    $sync['branch'] = (Invoke-Capture $SyncWorld @('rev-parse','--abbrev-ref','HEAD')).Output
    $sync['originUrl'] = (Invoke-Capture $SyncWorld @('remote','get-url','origin')).Output
    $sync['originMain'] = (Invoke-Capture $SyncWorld @('rev-parse','origin/main') -AllowFail).Output
    $sync['refs'] = @(Get-ChildItem -LiteralPath (Join-Path $SyncWorld '.git\refs') -Recurse -File -ErrorAction SilentlyContinue | Sort-Object FullName | ForEach-Object {
        [ordered]@{ rel = $_.FullName.Substring((Join-Path $SyncWorld '.git').Length + 1).Replace('\','/'); sha = (Get-Content -LiteralPath $_.FullName -Raw).Trim() }
    })
    if (-not $SafeGit) {
        $sync['statusPorcelain'] = (Invoke-Capture $SyncWorld @('status','--porcelain=v1')).Output
        $sync['trackedCount'] = ((Invoke-Capture $SyncWorld @('ls-files')).Output -split "`n" | Where-Object { $_ }).Count
        $sync['recentCommits'] = (Invoke-Capture $SyncWorld @('log','--oneline','-5')).Output
    } else {
        $sync['statusPorcelain'] = $null
        $sync['statusSkippedReason'] = 'SafeGit: worktree status not run while world is open'
    }
    $sync['gitDir'] = Get-GitDirSnapshot $SyncWorld
    $sync['gitignoreSha256'] = if (Test-Path -LiteralPath (Join-Path $SyncWorld '.gitignore')) { (Get-FileHash -LiteralPath (Join-Path $SyncWorld '.gitignore') -Algorithm SHA256).Hash.ToLowerInvariant() } else { $null }
}
$sync['files'] = Get-FileManifest $SyncWorld @('.git')

# ---- Bare remote ----
$remote = [ordered]@{ bare = $Bare; headFile = (Get-Content -LiteralPath (Join-Path $Bare 'HEAD') -Raw).Trim(); refs = @(Get-ChildItem -LiteralPath (Join-Path $Bare 'refs') -Recurse -File -ErrorAction SilentlyContinue | Sort-Object FullName | ForEach-Object {
    [ordered]@{ rel = $_.FullName.Substring($Bare.Length + 1).Replace('\','/'); sha = (Get-Content -LiteralPath $_.FullName -Raw).Trim(); mtimeUtc = $_.LastWriteTimeUtc.ToString('o') }
}) }
$remote['main'] = (Invoke-Capture "--git-dir=$Bare" @('rev-parse','refs/heads/main') -AllowFail).Output
$remote['log'] = (Invoke-Capture "--git-dir=$Bare" @('log','--oneline','-8','main') -AllowFail).Output
$remote['recentStat'] = (Invoke-Capture "--git-dir=$Bare" @('show','--stat','--format=fuller','-1','main') -AllowFail).Output
$remote['forbiddenTracked'] = @((Invoke-Capture "--git-dir=$Bare" @('ls-tree','-r','--name-only','main') -AllowFail).Output -split "`n" | Where-Object { $_ -match '(^|/)(voxy/|session\.lock$|logs/|crash-reports/|level\.dat_old$)|\.tmp$|\.bak$|\.log$' } | Where-Object { $_ -notmatch '^\.git' })
$remote['fileCount'] = ((Invoke-Capture "--git-dir=$Bare" @('ls-tree','-r','--name-only','main') -AllowFail).Output -split "`n" | Where-Object { $_ }).Count

# ---- Other remote ----
$otherRemote = [ordered]@{ bare = $OtherBare; main = (Invoke-Capture "--git-dir=$OtherBare" @('rev-parse','refs/heads/main') -AllowFail).Output; log = (Invoke-Capture "--git-dir=$OtherBare" @('log','--oneline','-5','main') -AllowFail).Output }

# ---- Control worlds ----
$plain = [ordered]@{ dir = $PlainWorld; hasGit = (Test-Path -LiteralPath (Join-Path $PlainWorld '.git')); files = Get-FileManifest $PlainWorld @('.git') }
$other = [ordered]@{ dir = $OtherWorld; hasGit = (Test-Path -LiteralPath (Join-Path $OtherWorld '.git')); head = (Invoke-Capture $OtherWorld @('rev-parse','HEAD') -AllowFail).Output; branch = (Invoke-Capture $OtherWorld @('rev-parse','--abbrev-ref','HEAD') -AllowFail).Output; originUrl = (Invoke-Capture $OtherWorld @('remote','get-url','origin') -AllowFail).Output; gitDir = Get-GitDirSnapshot $OtherWorld; filesExcludingGit = Get-FileManifest $OtherWorld @('.git') }
if (-not $SafeGit) { $other['statusPorcelain'] = (Invoke-Capture $OtherWorld @('status','--porcelain=v1') -AllowFail).Output } else { $other['statusPorcelain'] = $null; $other['statusSkippedReason'] = 'SafeGit' }

# ---- Process / jar / logs ----
$javas = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" | Where-Object { $_.CommandLine -and $_.CommandLine -like '*1.21.1-NeoForge_21.1.268-test*' -and $_.CommandLine -like '*--gameDir*' } | ForEach-Object {
    [ordered]@{ pid = $_.ProcessId; creationDate = ([Management.ManagementDateTimeConverter]::ToDateTime($_.CreationDate)).ToString('o') }
})
$modsJar = Join-Path $TestDir 'mods\savesync-0.1.0.jar'
$state = [ordered]@{
    runId = $RunId
    phase = $Phase
    capturedAt = $now.ToString('o')
    note = $Note
    safeGit = [bool]$SafeGit
    testInstanceGamePid = $javas
    installedJar = if (Test-Path -LiteralPath $modsJar) { [ordered]@{ path = $modsJar; size = (Get-Item -LiteralPath $modsJar).Length; sha256 = (Get-FileHash -LiteralPath $modsJar -Algorithm SHA256).Hash.ToLowerInvariant() } } else { $null }
    syncE2E = $sync
    remote = $remote
    otherRemote = $otherRemote
    plainWorld = $plain
    otherRemoteWorld = $other
}
Write-Utf8NoBom (Join-Path $OutDir 'state.json') ($state | ConvertTo-Json -Depth 10)

# ---- Copy logs (evidence copies; originals remain in -test\logs) ----
$logDir = Join-Path $TestDir 'logs'
foreach ($name in @('savesync.log','latest.log')) {
    $src = Join-Path $logDir $name
    if (Test-Path -LiteralPath $src) {
        try { Copy-Item -LiteralPath $src -Destination (Join-Path $OutDir $name) -Force } catch { Write-Warning "copy $name failed: $_" }
    }
}

$summary = [ordered]@{
    phase = $Phase; at = $now.ToString('HH:mm:ss')
    syncHead = $sync['head']; syncOriginMain = $sync['originMain']; syncStatusEmpty = if ($sync.Contains('statusPorcelain')) { ($sync['statusPorcelain'] -eq '' -or $null -eq $sync['statusPorcelain']) } else { $null }
    remoteMain = $remote['main']; remoteFileCount = $remote['fileCount']; forbiddenTracked = @($remote['forbiddenTracked']).Count
    otherRemoteMain = $otherRemote['main']; otherWorldHead = $other['head']; plainHasGit = $plain['hasGit']; plainFiles = $plain['files'].Count; otherFiles = $other['filesExcludingGit'].Count
    missingMarker = -not (Test-Path -LiteralPath (Join-Path $SyncWorld 'e2e-remote-marker.txt'))
    savesyncLogExists = (Test-Path -LiteralPath (Join-Path $logDir 'savesync.log'))
}
Write-Host ($summary | ConvertTo-Json -Compress)
