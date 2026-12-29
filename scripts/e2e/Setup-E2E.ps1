<#
.SYNOPSIS
  准备 SaveSync 客户端 E2E 的存档/远端/配置数据（可重复执行，幂等重建自己创建的测试数据）。

.DESCRIPTION
  数据布局（全部是 E2E 专用数据，绝不触碰正式实例/原始存档）：
    * -test 实例: D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test
        saves\SyncE2E             受管世界（git 仓，origin=本地 bare），初始提交后 **落后远端 1 个 marker 提交**
        saves\PlainWorld          对照：无 .git（应不被拦截、不被写入）
        saves\OtherRemoteWorld    对照：有 .git 但 origin 不在 allowlist（应不被拦截、不被写入）
        config\savesync-common.toml  （managedRemotes 加入本地 bare；其余按契约默认）
        mods\savesync-0.1.0.jar   由 Install-ModJar 参数或手工从 build/libs 复制
    * E:\save-sync-mod-test\e2e\remote\savesync-e2e.git        bare remote
    * E:\save-sync-mod-test\e2e\remote\other-not-managed.git   非 allowlist bare remote
    * E:\save-sync-mod-test\e2e\device-b\SyncE2E              设备 B 克隆（提交 marker 并 push，使 remote 领先）
    * test-logs\e2e\backup\...                                改动 -test 前的清单/备份
    * E:\save-sync-mod-test\e2e\state\setup.json              基线 SHA / marker / 清单路径 等
    * E:\save-sync-mod-test\e2e\state\manifests\...           PlainWorld / OtherRemoteWorld 前后对照清单

  基础世界：复制 -test 已有的 `Arnis World 1`（83 个文件 / 27 MB，本实例可加载），不会修改原世界。
  说明：不复制 578 MB 的 `测试` 世界；不读取/输出任何 token。
#>
[CmdletBinding()]
param(
    [string]$ModJar = '',
    [switch]$KeepExistingWorlds
)

$ErrorActionPreference = 'Stop'
function Write-Utf8NoBom([string]$Path, [string]$Text) {
    [System.IO.File]::WriteAllText($Path, $Text, (New-Object System.Text.UTF8Encoding($false)))
}
$RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$TestDir = 'D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test'
$SavesDir = Join-Path $TestDir 'saves'
$BaseWorld = Join-Path $SavesDir 'Arnis World 1'
$E2ERoot = 'E:\save-sync-mod-test\e2e'
$RemoteDir = Join-Path $E2ERoot 'remote'
$Bare = Join-Path $RemoteDir 'savesync-e2e.git'
$OtherBare = Join-Path $RemoteDir 'other-not-managed.git'
$DeviceB = Join-Path $E2ERoot 'device-b\SyncE2E'
$StateDir = Join-Path $E2ERoot 'state'
$ManifestDir = Join-Path $StateDir 'manifests'
$BackupDir = Join-Path $RepoRoot 'test-logs\e2e\backup'
$SyncWorld = Join-Path $SavesDir 'SyncE2E'
$PlainWorld = Join-Path $SavesDir 'PlainWorld'
$OtherWorld = Join-Path $SavesDir 'OtherRemoteWorld'
$ConfigFile = Join-Path $TestDir 'config\savesync-common.toml'
$ModsDir = Join-Path $TestDir 'mods'

foreach ($d in @($RemoteDir, $DeviceB, $StateDir, $ManifestDir, $BackupDir, (Join-Path $RepoRoot 'test-logs\e2e\runs'))) {
    New-Item -ItemType Directory -Force -Path $d | Out-Null
}

function Assert-UnderTestDir([string]$p) {
    $full = [System.IO.Path]::GetFullPath($p)
    if (-not $full.StartsWith($SavesDir + '\', [System.StringComparison]::OrdinalIgnoreCase)) {
        throw "Refusing to remove path outside -test saves: $full"
    }
    return $full
}

function Remove-IfExists([string]$p) {
    if (Test-Path -LiteralPath $p) {
        $full = [System.IO.Path]::GetFullPath($p)
        $savesNorm = [System.IO.Path]::GetFullPath($SavesDir).TrimEnd('\')
        $allowed = New-Object System.Collections.Generic.List[string]
        $allowed.Add([System.IO.Path]::GetFullPath((Join-Path $SavesDir 'SyncE2E')))
        $allowed.Add([System.IO.Path]::GetFullPath((Join-Path $SavesDir 'PlainWorld')))
        $allowed.Add([System.IO.Path]::GetFullPath((Join-Path $SavesDir 'OtherRemoteWorld')))
        $allowed.Add([System.IO.Path]::GetFullPath($Bare))
        $allowed.Add([System.IO.Path]::GetFullPath($OtherBare))
        $allowed.Add([System.IO.Path]::GetFullPath($DeviceB))
        $ok = $false
        foreach ($a in $allowed) { if ($full.Equals($a, [System.StringComparison]::OrdinalIgnoreCase)) { $ok = $true } }
        if (-not $ok) { throw "Refusing to remove unexpected path: $full" }
        Remove-Item -LiteralPath $full -Recurse -Force
    }
}

function Invoke-Git {
    param([string]$Dir, [string[]]$GitArgs, [switch]$AllowFail)
    $oldEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & git -C $Dir @GitArgs 2>&1 | ForEach-Object { "$_" } | Out-String
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $oldEap
    }
    if ($code -ne 0 -and -not $AllowFail) {
        throw "git -C '$Dir' $($GitArgs -join ' ') failed (exit $code):`n$out"
    }
    return [pscustomobject]@{ ExitCode = $code; Output = $out.Trim() }
}

function Get-FileManifest([string]$Root, [string]$OutFile) {
    $rows = New-Object System.Collections.Generic.List[object]
    $rootFull = [System.IO.Path]::GetFullPath($Root).TrimEnd('\') + '\'
    foreach ($f in Get-ChildItem -LiteralPath $Root -Recurse -Force -File | Sort-Object FullName) {
        $rel = $f.FullName.Substring($rootFull.Length).Replace('\', '/')
        $h = (Get-FileHash -LiteralPath $f.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
        $rows.Add([ordered]@{ path = $rel; size = $f.Length; sha256 = $h })
    }
    $doc = [ordered]@{ root = $Root; generatedAt = (Get-Date).ToString('o'); count = $rows.Count; files = $rows }
    Write-Utf8NoBom $OutFile ($doc | ConvertTo-Json -Depth 5)
    return $doc
}

$gitignoreBlock = @(
    '# SaveSync E2E managed excludes (mirrors ManagedExcludes block so first ensure is idempotent).'
    '# >>> SaveSync managed >>>'
    'voxy/'
    'session.lock'
    'logs/'
    'crash-reports/'
    '*.tmp'
    '*.log'
    '*.bak'
    'level.dat_old'
    '.DS_Store'
    'Thumbs.db'
    '!.sync-chunks/'
    '!.sync-chunks/**'
    '# <<< SaveSync managed <<<'
) -join "`n"
$gitignoreBlock += "`n"

# ---------------------------------------------------------------------------
# 0. 前置检查 + 备份 -test 当前状态（只读检查）
# ---------------------------------------------------------------------------
if (-not (Test-Path -LiteralPath $BaseWorld)) { throw "Base world missing: $BaseWorld" }
if (-not (Test-Path -LiteralPath $TestDir)) { throw "Test instance missing: $TestDir" }
$running = Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" |
    Where-Object { $_.CommandLine -and $_.CommandLine -like "*1.21.1-NeoForge_21.1.268-test*" -and $_.CommandLine -like "*--gameDir*" }
if ($running) {
    throw "A game process is still running for the -test instance (pid=$($running.ProcessId -join ',')). Close it before rebuilding E2E data."
}

Write-Host '[1/8] Backing up -test instance inventory (read-only scan) ...'
$inventory = [ordered]@{
    recordedAt = (Get-Date).ToString('o')
    instance = $TestDir
    mods = @(Get-ChildItem -LiteralPath $ModsDir -File | Sort-Object Name | ForEach-Object {
        [ordered]@{ name = $_.Name; size = $_.Length; sha256 = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant() }
    })
    saves = @(Get-ChildItem -LiteralPath $SavesDir -Directory | Sort-Object Name | ForEach-Object {
        $s = Get-ChildItem -LiteralPath $_.FullName -Recurse -File -Force -ErrorAction SilentlyContinue | Measure-Object Length -Sum
        [ordered]@{ name = $_.Name; files = $s.Count; bytes = [long]$s.Sum }
    })
    configSavesyncExists = (Test-Path -LiteralPath $ConfigFile)
}
Write-Utf8NoBom (Join-Path $BackupDir 'test-instance-inventory-before.json') ($inventory | ConvertTo-Json -Depth 6)
if (Test-Path -LiteralPath $ConfigFile) {
    Copy-Item -LiteralPath $ConfigFile -Destination (Join-Path $BackupDir 'savesync-common.toml.before') -Force
}
if (Test-Path -LiteralPath (Join-Path $ModsDir 'savesync-0.1.0.jar')) {
    Copy-Item -LiteralPath (Join-Path $ModsDir 'savesync-0.1.0.jar') -Destination (Join-Path $BackupDir 'savesync-0.1.0.jar.before') -Force
}

if (-not $KeepExistingWorlds) {
    Write-Host '[2/8] Removing previous E2E worlds/remotes/device-b (only our own paths) ...'
    foreach ($p in @($SyncWorld, $PlainWorld, $OtherWorld, $Bare, $OtherBare, $DeviceB)) { Remove-IfExists $p }
} else {
    Write-Host '[2/8] KeepExistingWorlds: reusing existing E2E worlds/remotes ...'
}

# ---------------------------------------------------------------------------
# 1. Copy base world -> SyncE2E / PlainWorld / OtherRemoteWorld
# ---------------------------------------------------------------------------
Write-Host '[3/8] Copying base world (Arnis World 1, 27 MB) to E2E worlds ...'
foreach ($dst in @($SyncWorld, $PlainWorld, $OtherWorld)) {
    if (Test-Path -LiteralPath $dst) { Remove-IfExists $dst }
    Copy-Item -LiteralPath $BaseWorld -Destination $dst -Recurse -Force
    # The copied session.lock is stale; the game recreates/overwrites it on open. Keep copy faithful.
}

# ---------------------------------------------------------------------------
# 2. SyncE2E: git init + .gitignore + initial commit + push to bare
# ---------------------------------------------------------------------------
Write-Host '[4/8] Initializing SyncE2E git repository and local bare remote ...'
New-Item -ItemType Directory -Force -Path $Bare | Out-Null
Invoke-Git $RemoteDir @('init','--bare','--initial-branch=main','--quiet',$Bare) | Out-Null

Invoke-Git $SyncWorld @('init','--initial-branch=main','--quiet') | Out-Null
Invoke-Git $SyncWorld @('config','user.name','SaveSync E2E') | Out-Null
Invoke-Git $SyncWorld @('config','user.email','savesync-e2e@local') | Out-Null
Invoke-Git $SyncWorld @('config','core.autocrlf','false') | Out-Null
Invoke-Git $SyncWorld @('config','core.safecrlf','false') | Out-Null
Invoke-Git $SyncWorld @('config','core.quotepath','false') | Out-Null
Invoke-Git $SyncWorld @('remote','add','origin','E:/save-sync-mod-test/e2e/remote/savesync-e2e.git') | Out-Null

# Managed exclude block (identical text to what ManagedExcludes.ensure* would write -> idempotent).
[System.IO.File]::WriteAllText((Join-Path $SyncWorld '.gitignore'), $gitignoreBlock, [System.Text.UTF8Encoding]::new($false))
New-Item -ItemType Directory -Force -Path (Join-Path $SyncWorld '.git\info') | Out-Null
[System.IO.File]::WriteAllText((Join-Path $SyncWorld '.git\info\exclude'), $gitignoreBlock, [System.Text.UTF8Encoding]::new($false))

Invoke-Git $SyncWorld @('add','-A') | Out-Null
$st = Invoke-Git $SyncWorld @('status','--porcelain=v1')
Write-Host ("      staged files: {0}" -f (($st.Output -split "`n" | Where-Object { $_ }).Count))
Invoke-Git $SyncWorld @('commit','-m','E2E seed: SyncE2E base world snapshot') | Out-Null
$localInitial = (Invoke-Git $SyncWorld @('rev-parse','HEAD')).Output
Invoke-Git $SyncWorld @('push','-u','origin','main') | Out-Null
$branch = (Invoke-Git $SyncWorld @('rev-parse','--abbrev-ref','HEAD')).Output

# ---------------------------------------------------------------------------
# 3. device-b clone, add marker, commit, push -> remote ahead of local SyncE2E
# ---------------------------------------------------------------------------
Write-Host '[5/8] device-b commits remote-ahead marker and pushes to bare remote ...'
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $DeviceB) | Out-Null
Invoke-Git (Split-Path -Parent $DeviceB) @('clone','--quiet','--branch','main',$Bare,$DeviceB) | Out-Null
Invoke-Git $DeviceB @('config','user.name','SaveSync E2E Device B') | Out-Null
Invoke-Git $DeviceB @('config','user.email','savesync-e2e-device-b@local') | Out-Null
$markerName = 'e2e-remote-marker.txt'
$markerText = "remote-ahead marker written by device-b at " + (Get-Date).ToString('o') + "`n"
[System.IO.File]::WriteAllText((Join-Path $DeviceB $markerName), $markerText, [System.Text.UTF8Encoding]::new($false))
Invoke-Git $DeviceB @('add','--', $markerName) | Out-Null
Invoke-Git $DeviceB @('commit','-m','E2E device-b: add remote-ahead marker') | Out-Null
Invoke-Git $DeviceB @('push','origin','main') | Out-Null
$remoteAhead = (Invoke-Git $DeviceB @('rev-parse','HEAD')).Output
$remoteCheck = (Invoke-Git $Bare @('rev-parse','refs/heads/main')).Output
if ($remoteCheck -ne $remoteAhead) { throw "bare remote main != device-b HEAD ($remoteCheck vs $remoteAhead)" }

# Local SyncE2E deliberately left at $localInitial (behind remote by 1, clean).
$localHeadBefore = (Invoke-Git $SyncWorld @('rev-parse','HEAD')).Output
$localStatusBefore = (Invoke-Git $SyncWorld @('status','--porcelain=v1')).Output
if ($localHeadBefore -ne $localInitial) { throw 'local SyncE2E HEAD changed unexpectedly' }
if ($localStatusBefore) { throw "local SyncE2E is not clean after init: $localStatusBefore" }

# ---------------------------------------------------------------------------
# 4. OtherRemoteWorld: git repo with a NON-allowlisted origin
# ---------------------------------------------------------------------------
Write-Host '[6/8] Preparing OtherRemoteWorld (git repo with non-allowlisted origin) ...'
New-Item -ItemType Directory -Force -Path $OtherBare | Out-Null
Invoke-Git $RemoteDir @('init','--bare','--initial-branch=main','--quiet',$OtherBare) | Out-Null
Invoke-Git $OtherWorld @('init','--initial-branch=main','--quiet') | Out-Null
Invoke-Git $OtherWorld @('config','user.name','SaveSync E2E Other') | Out-Null
Invoke-Git $OtherWorld @('config','user.email','savesync-e2e-other@local') | Out-Null
Invoke-Git $OtherWorld @('config','core.autocrlf','false') | Out-Null
Invoke-Git $OtherWorld @('config','core.quotepath','false') | Out-Null
Invoke-Git $OtherWorld @('remote','add','origin','E:/save-sync-mod-test/e2e/remote/other-not-managed.git') | Out-Null
[System.IO.File]::WriteAllText((Join-Path $OtherWorld '.gitignore'), $gitignoreBlock, [System.Text.UTF8Encoding]::new($false))
Invoke-Git $OtherWorld @('add','-A') | Out-Null
Invoke-Git $OtherWorld @('commit','-m','E2E OtherRemoteWorld seed (non-allowlisted origin)') | Out-Null
$otherInitial = (Invoke-Git $OtherWorld @('rev-parse','HEAD')).Output
Invoke-Git $OtherWorld @('push','-u','origin','main') | Out-Null

# Manifests (before): PlainWorld has no .git at all; OtherRemoteWorld includes .git snapshot info separately.
Write-Host '[7/8] Recording before-manifests for control worlds ...'
$plainBefore = Join-Path $ManifestDir 'PlainWorld-before.json'
$otherBefore = Join-Path $ManifestDir 'OtherRemoteWorld-before.json'
$null = Get-FileManifest $PlainWorld $plainBefore
$null = Get-FileManifest $OtherWorld $otherBefore

# Snapshot of .git metadata for OtherRemoteWorld (to prove "not touched"): HEAD, refs, config hash, index hash, exclude hash.
function Get-GitSnapshot([string]$Dir) {
    $gitDir = Join-Path $Dir '.git'
    return [ordered]@{
        head = (Invoke-Git $Dir @('rev-parse','HEAD')).Output
        branch = (Invoke-Git $Dir @('rev-parse','--abbrev-ref','HEAD')).Output
        status = (Invoke-Git $Dir @('status','--porcelain=v1')).Output
        origin = (Invoke-Git $Dir @('remote','get-url','origin')).Output
        trackedCount = ((Invoke-Git $Dir @('ls-files')).Output -split "`n" | Where-Object { $_ }).Count
        configSha256 = (Get-FileHash -LiteralPath (Join-Path $gitDir 'config') -Algorithm SHA256).Hash.ToLowerInvariant()
        indexSha256 = (Get-FileHash -LiteralPath (Join-Path $gitDir 'index') -Algorithm SHA256).Hash.ToLowerInvariant()
        excludeSha256 = (Get-FileHash -LiteralPath (Join-Path $gitDir 'info\exclude') -Algorithm SHA256).Hash.ToLowerInvariant()
        infoExcludeExists = (Test-Path -LiteralPath (Join-Path $gitDir 'info\exclude'))
        gitignoreExists = (Test-Path -LiteralPath (Join-Path $Dir '.gitignore'))
        gitignoreSha256 = if (Test-Path -LiteralPath (Join-Path $Dir '.gitignore')) { (Get-FileHash -LiteralPath (Join-Path $Dir '.gitignore') -Algorithm SHA256).Hash.ToLowerInvariant() } else { $null }
        refs = @(Get-ChildItem -LiteralPath (Join-Path $gitDir 'refs') -Recurse -File | Sort-Object FullName | ForEach-Object {
            [ordered]@{ rel = $_.FullName.Substring($gitDir.Length + 1).Replace('\','/'); sha = (Get-Content -LiteralPath $_.FullName -Raw).Trim() }
        })
    }
}
$otherGitBefore = Get-GitSnapshot $OtherWorld

# ---------------------------------------------------------------------------
# 5. Config: -test\config\savesync-common.toml
# ---------------------------------------------------------------------------
Write-Host '[8/8] Writing -test config/savesync-common.toml (local bare added to managedRemotes; defaults otherwise) ...'
$configText = @"
# SaveSync E2E config (written by scripts/e2e/Setup-E2E.ps1).
# Real game instance: 1.21.1-NeoForge_21.1.268-test. Only local bare remotes are used; no token needed.
# Keys follow docs/CONTRACT.md §8.1 / SaveSyncConfig.java. No token value is present here.
[general]
	enabled = true
	autoPull = true
	autoPush = true
	notifyInChat = true

[remotes]
	branch = "main"
	managedRemotes = ["E:/save-sync-mod-test/e2e/remote/savesync-e2e.git"]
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
"@
$configText = $configText -replace "`r`n", "`n"
[System.IO.File]::WriteAllText($ConfigFile, $configText, [System.Text.UTF8Encoding]::new($false))

# ---------------------------------------------------------------------------
# 6. Optional: install built mod jar into -test\mods
# ---------------------------------------------------------------------------
$installedJar = $null
if ($ModJar) {
    if (-not (Test-Path -LiteralPath $ModJar)) { throw "ModJar not found: $ModJar" }
    $dst = Join-Path $ModsDir 'savesync-0.1.0.jar'
    Copy-Item -LiteralPath $ModJar -Destination $dst -Force
    $installedJar = [ordered]@{ source = $ModJar; dest = $dst; sha256 = (Get-FileHash -LiteralPath $dst -Algorithm SHA256).Hash.ToLowerInvariant(); size = (Get-Item -LiteralPath $dst).Length }
    Write-Host ("      installed mod jar -> {0} (sha256 {1})" -f $dst, $installedJar.sha256)
}

# ---------------------------------------------------------------------------
# 7. State file
# ---------------------------------------------------------------------------
$plainCount = (Get-ChildItem -LiteralPath $PlainWorld -Recurse -Force -File).Count
$otherCount = (Get-ChildItem -LiteralPath $OtherWorld -Recurse -Force -File | Where-Object { $_.FullName -notlike '*\.git\*' }).Count
$state = [ordered]@{
    generatedAt = (Get-Date).ToString('o')
    instanceDir = $TestDir
    savesDir = $SavesDir
    baseWorld = 'Arnis World 1'
    remoteBare = $Bare
    otherBare = $OtherBare
    deviceBClone = $DeviceB
    branch = $branch
    localHeadBefore = $localInitial
    remoteAheadSha = $remoteAhead
    markerFile = $markerName
    markerContent = $markerText
    markerPathInWorld = (Join-Path $SyncWorld $markerName)
    otherRemoteWorldHead = $otherInitial
    plainWorldFiles = $plainCount
    otherRemoteWorldFilesExcludingGit = $otherCount
    manifests = [ordered]@{
        plainWorldBefore = $plainBefore
        otherRemoteWorldBefore = $otherBefore
    }
    otherRemoteWorldGitBefore = $otherGitBefore
    configFile = $ConfigFile
    installedModJar = $installedJar
}
Write-Utf8NoBom (Join-Path $StateDir 'setup.json') ($state | ConvertTo-Json -Depth 8)
Write-Utf8NoBom (Join-Path $RepoRoot 'test-logs\e2e\setup-state.json') ($state | ConvertTo-Json -Depth 8)

Write-Host ''
Write-Host ("SETUP DONE localHead={0} remoteAhead={1}" -f $localInitial, $remoteAhead)
Write-Host ("  SyncE2E          : {0}" -f $SyncWorld)
Write-Host ("  PlainWorld       : {0} ({1} files, no .git)" -f $PlainWorld, $plainCount)
Write-Host ("  OtherRemoteWorld : {0} (origin={1})" -f $OtherWorld, (Invoke-Git $OtherWorld @('remote','get-url','origin')).Output)
Write-Host ("  bare remote      : {0}" -f $Bare)
Write-Host ("  config           : {0}" -f $ConfigFile)
Write-Host ("  state            : {0}" -f (Join-Path $StateDir 'setup.json'))
