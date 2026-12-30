<#
.SYNOPSIS
  T19 archive-reopen E2E: prepare the -test instance for real Structure-1 `archive-e2e` testing.

.DESCRIPTION
  Only touches the isolated -test instance and E:\save-sync-mod-test\e2e:
    * backs up -test\config\savesync-common.toml, switches managedRemotes -> Structure-1 HTTPS
      (only), branch -> archive-e2e; copies the real token silently to -test\config\savesync-token.txt
      (never printed);
    * clones small branch `archive-e2e` into -test\saves\ArchiveE2E (single-branch) and configures
      user.name=SaveSync / user.email=savesync@localhost (tag user = git user.name);
    * creates -test\saves\ArchiveOldLocal: independent old local history (seq 0, origin=Structure-1,
      branch archive-e2e) from the small world seed at E:\save-sync-mod-test\e2e\archive\seed-ArchiveE2E;
    * does NOT push anything, does not touch E/D production saves, does not print token.
  Run after seeder-h pushed main workflow and branch archive-e2e, and after the archive jar is installed.
#>
param(
    [string]$Branch = 'archive-e2e',
    [string]$RepoUrl = 'https://github.com/Mr-J-D-J/Structure-1.git',
    [string]$Repo = 'Mr-J-D-J/Structure-1',
    [string]$TokenSource = 'E:\save-sync-mod-secrets\github-token.txt',
    [string]$SeedDir = 'E:\save-sync-mod-test\e2e\archive\seed-ArchiveE2E'
)
$ErrorActionPreference = 'Stop'
$RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$TestDir = 'D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test'
$SavesDir = Join-Path $TestDir 'saves'
$ArchiveSave = Join-Path $SavesDir 'ArchiveE2E'
$OldSave = Join-Path $SavesDir 'ArchiveOldLocal'
$ConfigFile = Join-Path $TestDir 'config\savesync-common.toml'
$TokenDst = Join-Path $TestDir 'config\savesync-token.txt'
$BackupDir = Join-Path $RepoRoot 'test-logs\e2e\backup'
New-Item -ItemType Directory -Force -Path $BackupDir, (Join-Path $RepoRoot 'test-logs\e2e\runs\archive-e2e') | Out-Null

function GitCmd([string]$Dir, [string[]]$GitArgs, [switch]$AllowFail) {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $out = & git -C $Dir @GitArgs 2>&1 | ForEach-Object { "$_" } | Out-String; $code = $LASTEXITCODE } finally { $ErrorActionPreference = $old }
    if ($code -ne 0 -and -not $AllowFail) { throw "git -C '$Dir' $($GitArgs -join ' ') failed ($code): $out" }
    return [pscustomobject]@{ Code = $code; Out = $out.Trim() }
}

$running = Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" | Where-Object { $_.CommandLine -match '1\.21\.1-NeoForge_21\.1\.268-test' -and $_.CommandLine -match 'jvm-args\.txt|--gameDir|BootstrapLauncher' }
if ($running) { throw "A -test game process appears to be running (pid=$($running.ProcessId -join ',')); close it first." }

if (-not (Test-Path -LiteralPath (Join-Path $SeedDir 'level.dat'))) { throw "world seed missing: $SeedDir" }
if (-not (Test-Path -LiteralPath $TokenSource)) { throw "token source missing: $TokenSource" }

# 1) backup config and edit branch/allowlist (other keys left to NeoForge correction on next launch)
if (Test-Path -LiteralPath $ConfigFile) {
    if (-not (Test-Path -LiteralPath (Join-Path $BackupDir 'savesync-common.toml.before-archive.toml'))) { Copy-Item -LiteralPath $ConfigFile -Destination (Join-Path $BackupDir 'savesync-common.toml.before-archive.toml') -Force }
    $cfg = Get-Content -LiteralPath $ConfigFile -Raw -Encoding UTF8
    $cfg = $cfg -replace '(?m)^\s*managedRemotes\s*=\s*\[[^\]]*\]', "`tmanagedRemotes = [`"$RepoUrl`"]"
    $cfg = $cfg -replace '(?m)^(\s*)branch\s*=\s*"[^"]*"', "`$1branch = `"$Branch`""
    [System.IO.File]::WriteAllText($ConfigFile, $cfg, (New-Object System.Text.UTF8Encoding($false)))
}
"config updated: branch=$Branch managedRemotes=$RepoUrl"
# 2) copy token silently (no read/print)
Copy-Item -LiteralPath $TokenSource -Destination $TokenDst -Force
"token staged to -test config (value not read/printed)"

# 3) clone small test branch (public repo -> no token needed)
if (Test-Path -LiteralPath $ArchiveSave) { Remove-Item -LiteralPath $ArchiveSave -Recurse -Force }
& git clone --quiet --single-branch --branch $Branch $RepoUrl $ArchiveSave
if ($LASTEXITCODE -ne 0) { throw "clone $Branch failed" }
foreach ($kv in @(@('user.name','SaveSync'), @('user.email','savesync@localhost'), @('core.autocrlf','false'), @('core.quotepath','false'), @('core.longpaths','true'))) {
    [void](GitCmd $ArchiveSave @('config', $kv[0], $kv[1]))
}
$null = GitCmd $ArchiveSave @('reset','--hard','HEAD')
$ah = (GitCmd $ArchiveSave @('rev-parse','HEAD')).Out
"ArchiveE2E cloned: branch=$Branch HEAD=$ah files=$((Get-ChildItem -LiteralPath $ArchiveSave -Recurse -Force -File | Where-Object { $_.FullName -notlike '*\.git\*' }).Count)"

# 4) independent old local history for ADOPT test
if (Test-Path -LiteralPath $OldSave) { Remove-Item -LiteralPath $OldSave -Recurse -Force }
New-Item -ItemType Directory -Force -Path $OldSave | Out-Null
Copy-Item -Path (Join-Path $SeedDir '*') -Destination $OldSave -Recurse -Force
[System.IO.File]::WriteAllText((Join-Path $OldSave 'savesync-archive-seq.txt'), "0`n", (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $OldSave 'old-local-marker.txt'), "ArchiveOldLocal old local history before ADOPT - $(Get-Date -Format o)`n", (New-Object System.Text.UTF8Encoding($false)))
[System.IO.File]::WriteAllText((Join-Path $OldSave '.gitignore'), "voxy/`nsession.lock`nlogs/`ncrash-reports/`n*.tmp`n*.log`n*.bak`nlevel.dat_old`n.DS_Store`nThumbs.db`n", (New-Object System.Text.UTF8Encoding($false)))
[void](GitCmd $OldSave @('init','--quiet','--initial-branch',$Branch))
foreach ($kv in @(@('user.name','SaveSync'), @('user.email','savesync@localhost'), @('core.autocrlf','false'), @('core.quotepath','false'), @('core.longpaths','true'))) {
    [void](GitCmd $OldSave @('config', $kv[0], $kv[1]))
}
[void](GitCmd $OldSave @('remote','add','origin',$RepoUrl))
[void](GitCmd $OldSave @('add','-A'))
[void](GitCmd $OldSave @('commit','-q','-m','ArchiveOldLocal old local history (seq 0)'))
$oh = (GitCmd $OldSave @('rev-parse','HEAD')).Out
"ArchiveOldLocal created: branch=$Branch HEAD=$oh seq=$(Get-Content (Join-Path $OldSave 'savesync-archive-seq.txt') -Raw).Trim() files=$((Get-ChildItem -LiteralPath $OldSave -Recurse -Force -File | Where-Object { $_.FullName -notlike '*\.git\*' }).Count)"
"PREPARE DONE now=$(Get-Date -Format 'HH:mm:ss')"



