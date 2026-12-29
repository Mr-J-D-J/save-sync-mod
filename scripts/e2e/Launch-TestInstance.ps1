<#
.SYNOPSIS
  启动用户指定的实机测试实例 1.21.1-NeoForge_21.1.268-test（离屏/静音友好），用于 SaveSync E2E。

.DESCRIPTION
  直接读取 PCL 生成的版本 JSON（1.21.1-NeoForge_21.1.268-test.json）组装 Java 命令行：
    * 只使用 JSON 中的 libraries / natives / assets 路径（全部在 D 盘已有，不下载）；
    * **不读取 PCL 的 LatestLaunch.bat**（其中含账号令牌），改用本脚本的离线占位账号
      (`E2EPlayer` / 全 0 假 UUID / 假 accessToken)，单人存档不需要在线认证；
    * 所有游戏参数通过 Java @argfile 传递，避免 Windows 32K 命令行限制；
    * 可通过 -World 传入 `--quickPlaySingleplayer <世界文件夹名>` 直接进世界；
    * 日志写入 test-logs/e2e/runs/<RunId>/{stdout.log,stderr.log,meta.json,args.txt}；
    * 设置 ALSOFT_DRIVERS=null（静音）与 -Xms/-Xmx。

  需要时可直接传入 -ExtraArgs（如 "--quickPlaySingleplayer SyncE2E"），但通常用 -World 即可。

.EXAMPLE
  pwsh -File scripts/e2e/Launch-TestInstance.ps1 -RunId baseline-01 -World SyncE2E
#>
[CmdletBinding()]
param(
    [string]$RunId = '',
    [string]$World = '',
    [string]$ExtraArgs = '',
    [int]$XmxMb = 6144,
    [int]$XmsMb = 2048,
    [switch]$NoMute,
    [switch]$Wait,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
function Write-Utf8NoBom([string]$Path, [string]$Text) {
    [System.IO.File]::WriteAllText($Path, $Text, (New-Object System.Text.UTF8Encoding($false)))
}
$RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$TestDir = 'D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test'
$MinecraftRoot = 'D:\PCL_2.14.0.0\.minecraft'
$VersionName = '1.21.1-NeoForge_21.1.268-test'
$Java = 'D:\JDK\jdk-21.0.11.10-hotspot\bin\java.exe'
$VersionJson = Join-Path $TestDir "$VersionName.json"
$VersionJar = Join-Path $TestDir "$VersionName.jar"
$NativesDir = Join-Path $TestDir "$VersionName-natives"
$AssetsDir = Join-Path $MinecraftRoot 'assets'
$LibrariesDir = Join-Path $MinecraftRoot 'libraries'

if (-not $RunId) { $RunId = Get-Date -Format 'yyyyMMdd-HHmmss' }
$RunDir = Join-Path $RepoRoot "test-logs\e2e\runs\$RunId"
New-Item -ItemType Directory -Force -Path $RunDir | Out-Null
$StdOut = Join-Path $RunDir 'stdout.log'
$StdErr = Join-Path $RunDir 'stderr.log'
$ArgFile = Join-Path $RunDir 'jvm-args.txt'
$MetaFile = Join-Path $RunDir 'meta.json'

if (-not (Test-Path $Java)) { throw "JDK 21 java not found: $Java" }
if (-not (Test-Path $VersionJson)) { throw "version JSON missing: $VersionJson" }
if (-not (Test-Path $AssetsDir)) { throw "assets dir missing: $AssetsDir" }

$ver = Get-Content -LiteralPath $VersionJson -Raw -Encoding UTF8 | ConvertFrom-Json

# ---------------------------------------------------------------------------
# Rule evaluation (Minecraft version JSON rules: os.name / os.arch / features)
# ---------------------------------------------------------------------------
function Test-McRuleMatches {
    param($Rule)
    if ($null -eq $Rule) { return $true }
    if ($Rule.PSObject.Properties.Name -contains 'features') {
        # We never request demo / custom resolution / quick-play feature flags in the JSON args;
        # quick play is added explicitly by this script as plain extra args.
        return $false
    }
    if ($Rule.PSObject.Properties.Name -contains 'os') {
        $os = $Rule.os
        if ($os.PSObject.Properties.Name -contains 'name' -and $os.name -and $os.name -ne 'windows') { return $false }
        if ($os.PSObject.Properties.Name -contains 'arch' -and $os.arch -and $os.arch -ne 'x86_64') { return $false }
    }
    return $true
}

function Test-McRulesAllowed {
    param($Rules)
    if ($null -eq $Rules -or @($Rules).Count -eq 0) { return $true }
    $allowed = $false
    foreach ($r in @($Rules)) {
        if (Test-McRuleMatches $r) { $allowed = ($r.action -eq 'allow') }
    }
    return $allowed
}

# ---------------------------------------------------------------------------
# Library classpath (Windows x86_64) + native jars
# ---------------------------------------------------------------------------
$cpEntries = New-Object System.Collections.Generic.List[string]
$cpSeen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
$missing = New-Object System.Collections.Generic.List[string]
foreach ($lib in $ver.libraries) {
    if (-not (Test-McRulesAllowed $lib.rules)) { continue }
    $rel = $null
    if ($lib.PSObject.Properties.Name -contains 'downloads' -and $lib.downloads -and $lib.downloads.artifact) {
        $rel = $lib.downloads.artifact.path
    }
    if (-not $rel) {
        $parts = $lib.name -split ':'
        if ($parts.Count -ge 3) {
            $rel = ($parts[0] -replace '\.', '/') + '/' + $parts[1] + '/' + $parts[2] + '/' + $parts[1] + '-' + $parts[2] + '.jar'
        }
    }
    if (-not $rel) { continue }
    $full = Join-Path $LibrariesDir $rel
    if (Test-Path -LiteralPath $full) {
        # PCL's version JSON lists 11 Maven libraries twice (once as a plain artifact, once as a
        # Forge-style library); BootstrapLauncher's UnionFileSystem rejects duplicate paths with
        # "Duplicate key ... gson-2.10.1.jar". Keep only the first occurrence of each path.
        if ($cpSeen.Add($full)) { $cpEntries.Add($full) }
    } else {
        $missing.Add($full)
    }
}
# The version jar itself (PCL keeps the client jar inside the version folder) is on the classpath.
if (Test-Path -LiteralPath $VersionJar) {
    if ($cpSeen.Add($VersionJar)) { $cpEntries.Add($VersionJar) }
} else { $missing.Add($VersionJar) }
if ($missing.Count -gt 0) {
    throw ("Missing {0} library jar(s), e.g. {1}" -f $missing.Count, (($missing | Select-Object -First 5) -join '; '))
}
$classpath = $cpEntries -join ';'

# ---------------------------------------------------------------------------
# Placeholders (offline dummy account; NOT a real token)
# ---------------------------------------------------------------------------
$subs = @{
    '${auth_player_name}'   = 'E2EPlayer'
    '${version_name}'       = $VersionName
    '${game_directory}'     = $TestDir
    '${assets_root}'        = $AssetsDir
    '${assets_index_name}'  = [string]$ver.assetIndex.id
    '${auth_uuid}'          = '0000000000000000000000000000e2e1'
    '${auth_access_token}'  = '0'
    '${clientid}'           = '0'
    '${auth_xuid}'          = '0'
    '${user_type}'          = 'legacy'
    '${version_type}'       = 'E2E'
    '${natives_directory}'  = $NativesDir
    '${launcher_name}'      = 'SaveSyncE2E'
    '${launcher_version}'   = '0.1'
    '${library_directory}'  = $LibrariesDir
    '${classpath}'          = $classpath
    '${classpath_separator}' = ';'
    '${resolution_width}'   = '1280'
    '${resolution_height}'  = '720'
    '${quickPlaySingleplayer}' = ''
    '${quickPlayMultiplayer}' = ''
    '${quickPlayRealms}'    = ''
    '${quickPlayPath}'      = ''
}
function Expand-Placeholders([string]$s) {
    foreach ($k in $subs.Keys) { $s = $s.Replace($k, [string]$subs[$k]) }
    return $s
}

$jvmArgs = New-Object System.Collections.Generic.List[string]
$jvmArgs.Add("-Xms${XmsMb}m")
$jvmArgs.Add("-Xmx${XmxMb}m")
$jvmArgs.Add('-XX:+UnlockExperimentalVMOptions')
$jvmArgs.Add('-XX:+UseG1GC')
foreach ($a in $ver.arguments.jvm) {
    if ($a -is [string]) {
        $jvmArgs.Add((Expand-Placeholders $a))
    } elseif ($null -ne $a) {
        if (Test-McRulesAllowed $a.rules) {
            foreach ($v in @($a.value)) { $jvmArgs.Add((Expand-Placeholders ([string]$v))) }
        }
    }
}

$gameArgs = New-Object System.Collections.Generic.List[string]
foreach ($a in $ver.arguments.game) {
    if ($a -is [string]) {
        $gameArgs.Add((Expand-Placeholders $a))
    } elseif ($null -ne $a) {
        if (Test-McRulesAllowed $a.rules) {
            foreach ($v in @($a.value)) { $gameArgs.Add((Expand-Placeholders ([string]$v))) }
        }
    }
}
if ($World) {
    $gameArgs.Add('--quickPlaySingleplayer')
    $gameArgs.Add($World)
}
if ($ExtraArgs) {
    # Split on whitespace; quoted segments are kept together.
    $tokens = [System.Text.RegularExpressions.Regex]::Matches($ExtraArgs, '"[^"]*"|\S+') | ForEach-Object { $_.Value.Trim('"') }
    foreach ($t in $tokens) { $gameArgs.Add($t) }
}

$allArgs = New-Object System.Collections.Generic.List[string]
foreach ($a in $jvmArgs) { $allArgs.Add($a) }
$allArgs.Add([string]$ver.mainClass)
foreach ($a in $gameArgs) { $allArgs.Add($a) }

# Java @argfile: one arg per line; quote args that contain whitespace (escape backslash and quote inside).
function Format-ArgFileToken([string]$a) {
    if ($a -match '[\s"]') {
        $escaped = $a.Replace('\', '\\').Replace('"', '\"')
        return '"' + $escaped + '"'
    }
    return $a
}
$argLines = $allArgs | ForEach-Object { Format-ArgFileToken ($_ -replace "`r|`n", ' ') }
Write-Utf8NoBom $ArgFile (($argLines -join "`n") + "`n")

$startedAt = Get-Date
$meta = [ordered]@{
    runId           = $RunId
    mode            = 'test-instance'
    instanceDir     = $TestDir
    versionName     = $VersionName
    world           = $World
    extraArgs       = $ExtraArgs
    java            = $Java
    xmxMb           = $XmxMb
    xmsMb           = $XmsMb
    account         = 'offline-dummy:E2EPlayer'
    mainClass       = [string]$ver.mainClass
    classpathCount  = $cpEntries.Count
    argCount        = $allArgs.Count
    argChars        = ($allArgs -join ' ').Length
    startedAt       = $startedAt.ToString('o')
    stdoutLog       = $StdOut
    stderrLog       = $StdErr
    argFile         = $ArgFile
    processId       = $null
}

if ($DryRun) {
    Write-Host ("DRYRUN runId={0} mainClass={1} args={2} argChars={3} cpEntries={4} world='{5}'" -f $RunId, $ver.mainClass, $allArgs.Count, ($allArgs -join ' ').Length, $cpEntries.Count, $World)
    Write-Host ("argFile={0}" -f $ArgFile)
    return
}

# Environment for the child: mute OpenAL, keep UTF-8, avoid accidental token leakage from ambient env.
$env:ALSOFT_DRIVERS = 'null'
$env:ALSOFT_LOGLEVEL = '0'
if (-not $NoMute) { }
Remove-Item Env:SAVESYNC_GITHUB_TOKEN -ErrorAction SilentlyContinue

# Remove stale per-run logs (if re-using a RunId) so markers are unambiguous.
foreach ($f in @($StdOut, $StdErr)) { if (Test-Path -LiteralPath $f) { Remove-Item -LiteralPath $f -Force } }

$p = Start-Process -FilePath $Java -ArgumentList "@$ArgFile" -WorkingDirectory $TestDir `
    -RedirectStandardOutput $StdOut -RedirectStandardError $StdErr -PassThru
$meta.processId = $p.Id
Write-Utf8NoBom $MetaFile ($meta | ConvertTo-Json -Depth 4)
Write-Utf8NoBom (Join-Path $RepoRoot 'test-logs\e2e\runs\current-run.txt') $RunId
Write-Utf8NoBom 'E:\save-sync-mod-test\e2e\state\current-run.txt' $RunId

Write-Host ("LAUNCHED runId={0} pid={1} started={2} world='{3}' logs={4}" -f $RunId, $p.Id, $startedAt.ToString('HH:mm:ss'), $World, $RunDir)
if ($Wait) {
    $p.WaitForExit()
    Write-Host ("EXITED runId={0} pid={1} exitCode={2} at={3}" -f $RunId, $p.Id, $p.ExitCode, (Get-Date).ToString('HH:mm:ss'))
}
