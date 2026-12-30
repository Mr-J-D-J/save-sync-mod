# Measure helper process working set / private memory under the light JVM args
# (user reported the background helper using close to 1 GB).
# dummy long-sleep parent -> helper WAITING -> sample; kill parent -> helper autoPush -> sample peak -> exit.
# Equivalent to HelperLauncher's argv (same -Xms/-Xmx/... args, same main, same --state-dir/--log-file/--tray true);
# only launched via Start-Process to get the pid easily. Works with build/classes/java/main or a jar.
param(
    [string]$Classpath = 'E:\JavaProjects\save-sync-mod\build\classes\java\main',
    [string]$Root = 'E:\save-sync-mod-test\work\modh-helper-mem',
    [switch]$DefaultJvm
)
$ErrorActionPreference = 'Continue'
$java = 'D:\JDK\jdk-21.0.11.10-hotspot\bin\java.exe'
$work = Join-Path $Root ('run-' + [DateTimeOffset]::Now.ToUnixTimeMilliseconds())
New-Item -ItemType Directory -Force -Path $work | Out-Null
$remote = Join-Path $work 'remote.git'
$seed = Join-Path $work 'seed'
$instance = Join-Path $work 'instance'
$save = Join-Path $instance 'saves\MemWorld'
$helpers = Join-Path $instance 'config\savesync\helpers'
$logFile = Join-Path $instance 'logs\savesync-helper.log'
New-Item -ItemType Directory -Force -Path (Split-Path $save) | Out-Null
function Invoke-Git([string]$cwd, [string[]]$a) {
    $old = $env:GIT_OPTIONAL_LOCKS; $env:GIT_OPTIONAL_LOCKS = '0'
    try { & git -C $cwd @a *> $null; if ($LASTEXITCODE -ne 0) { throw "git failed: $a" } } finally { $env:GIT_OPTIONAL_LOCKS = $old }
}
& git init --bare --initial-branch=main $remote *> $null
New-Item -ItemType Directory -Force -Path $seed | Out-Null
Invoke-Git $seed @('init','--initial-branch=main')
Invoke-Git $seed @('config','user.name','Mem Harness'); Invoke-Git $seed @('config','user.email','mem@local'); Invoke-Git $seed @('config','core.autocrlf','false')
Set-Content -LiteralPath (Join-Path $seed 'level.dat') -Value 'seed-v1' -Encoding ASCII
Invoke-Git $seed @('add','-A'); Invoke-Git $seed @('commit','-m','seed')
$remoteArg = $remote.Replace('\','/')
Invoke-Git $seed @('remote','add','origin',$remoteArg); Invoke-Git $seed @('push','-u','origin','main')
& git clone $remoteArg $save *> $null
Invoke-Git $save @('config','user.name','Mem Harness'); Invoke-Git $save @('config','user.email','mem@local'); Invoke-Git $save @('config','core.autocrlf','false')
$seedHead = (& git --git-dir=$remoteArg rev-parse main).Trim()

# dummy parent (long sleep)
$dummy = Start-Process -FilePath 'powershell.exe' -ArgumentList '-NoProfile','-Command','Start-Sleep -Seconds 90' -PassThru -WindowStyle Hidden
Start-Sleep -Milliseconds 500

$jvm = @('-Xms16m','-Xmx64m','-XX:MaxMetaspaceSize=64m','-XX:CompressedClassSpaceSize=32m','-XX:+UseSerialGC','-XX:TieredStopAtLevel=1','-Dfile.encoding=UTF-8')
if ($DefaultJvm) { $jvm = @() }
$helperArgs = @(
    '-cp', $Classpath, 'dev.savesync.helper.PushHelperMain',
    '--repo', $save, '--parent-pid', [string]$dummy.Id, '--interval-seconds', '5',
    '--allowed-remote', $remoteArg, '--token-env', 'SAVESYNC_GITHUB_TOKEN',
    '--token-file', (Join-Path $instance 'config\savesync-token.txt'),
    '--author-name', 'SaveSync', '--author-email', 'savesync@localhost',
    '--chunk-threshold-bytes', '41943040', '--chunk-size-bytes', '20971520',
    '--push-batch-bytes', '536870912', '--push-batch-max-files', '1500',
    '--log-file', $logFile, '--state-dir', $helpers, '--tray', 'true'
)
# wait until helper is WAITING (max 20s)
$helper = Start-Process -FilePath $java -ArgumentList ($jvm + $helperArgs) -PassThru -WindowStyle Hidden
$waitDeadline = (Get-Date).AddSeconds(20)
while ((Get-Date) -lt $waitDeadline) {
    if ((Test-Path $logFile) -and ((Get-Content $logFile -Raw -Encoding UTF8) -match 'STAGE=WAIT')) { break }
    Start-Sleep -Milliseconds 200
}
function Sample([int]$id, [int]$ms, [int]$stepMs = 150) {
    $maxWs = 0L; $maxPriv = 0L; $n = 0
    $end = (Get-Date).AddMilliseconds($ms)
    while ((Get-Date) -lt $end) {
        $p = Get-Process -Id $id -ErrorAction SilentlyContinue
        if (-not $p) { break }
        if ($p.WorkingSet64 -gt $maxWs) { $maxWs = $p.WorkingSet64 }
        if ($p.PrivateMemorySize64 -gt $maxPriv) { $maxPriv = $p.PrivateMemorySize64 }
        $n++
        Start-Sleep -Milliseconds $stepMs
    }
    return [pscustomobject]@{ samples = $n; maxWorkingSetMB = [math]::Round($maxWs / 1MB, 1); maxPrivateMB = [math]::Round($maxPriv / 1MB, 1) }
}
$waitSample = Sample $helper.Id 3000
$waitAlive = [bool](Get-Process -Id $helper.Id -ErrorAction SilentlyContinue)

# edit save -> kill dummy parent -> helper autoPush
Add-Content -LiteralPath (Join-Path $save 'level.dat') -Value 'edit-by-memory-test' -Encoding ASCII
Stop-Process -Id $dummy.Id -Force -ErrorAction SilentlyContinue
$syncSample = Sample $helper.Id 45000 100
# wait until helper exits (max 20s)
$exitDeadline = (Get-Date).AddSeconds(20)
while ((Get-Date) -lt $exitDeadline) { if (-not (Get-Process -Id $helper.Id -ErrorAction SilentlyContinue)) { break }; Start-Sleep -Milliseconds 200 }
$exitCode = $null
try { $helper.Refresh(); if ($helper.HasExited) { $exitCode = $helper.ExitCode } } catch {}
$tail = if (Test-Path $logFile) { Get-Content $logFile -Encoding UTF8 | Select-Object -Last 18 } else { @('(no helper log)') }
$headAfter = (& git --git-dir=$remoteArg rev-parse main).Trim()
$logAll = if (Test-Path $logFile) { Get-Content $logFile -Raw -Encoding UTF8 } else { '' }
$trayLine = ($logAll -split "`r?`n" | Where-Object { $_ -match 'traySupported=' } | Select-Object -Last 1)

Write-Output ('=== helper memory measurement (mode=' + $(if ($DefaultJvm) { 'default JVM args (baseline)' } else { 'light JVM args: -Xms16m -Xmx64m MaxMeta64m CCS32m SerialGC TieredStopAtLevel=1' }) + ') ===')
Write-Output ("work=" + $work)
Write-Output ("helperPid=" + $helper.Id + " parentDummyPid=" + $dummy.Id)
Write-Output ("WAITING: alive=" + $waitAlive + " " + ($waitSample | ConvertTo-Json -Compress))
Write-Output ("DURING_SYNC_OR_EXIT: " + ($syncSample | ConvertTo-Json -Compress))
Write-Output ("helperExited=" + [bool]($helper.HasExited) + " exitCode=" + $exitCode)
Write-Output ("remoteHeadBefore=" + $seedHead + " remoteHeadAfter=" + $headAfter + " pushed=" + ($headAfter -ne $seedHead))
Write-Output ("trayLine=" + $trayLine)
Write-Output '--- helper log tail ---'
$tail | ForEach-Object { $_ }
