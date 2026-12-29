#requires -Version 5.1
<#
.SYNOPSIS
  SaveSync seeder: initialize an E-drive save copy as a Git repository and import it
  into Mr-J-D-J/Structure-1 (main) in safe, bounded batches.

.DESCRIPTION
  - Action Plan : read-only scan + greedy batch plan (writes plan.json in LogDir).
  - Action Run  : init (if needed) + resume-safe commit/push loop.

  Safety properties:
    * The token is read from TokenFile only into process memory and passed to child git
      processes via GIT_CONFIG_* environment variables (HTTP extraHeader). It is never
      written to any file, argv or remote URL, and all captured output is redacted.
    * Only explicit candidate paths are staged (NUL-separated pathspec file); never
      `git add -A`.  Built-in managed excludes mirror core/ManagedExcludes.java.
    * Every batch is <= BatchMiB and <= BatchMaxFiles and is committed then pushed to
      refs/heads/main without --force.  Failures stop the run and keep local commits;
      rerunning with -Action Run resumes (pending commits are pushed in order first).
    * E: free space is checked before every batch and after every push; the run pauses
      if free space would fall below MinFreeMiB (default 600 MiB).
    * If the remote was empty and a probe branch became the default branch, the script
      switches default_branch back to main (GitHub API) after main exists, then deletes
      leftover probe/seeder-h-* branches.  It never force-pushes.

.EXAMPLE
  powershell -NoProfile -File scripts\save-repo-seed\Import-SaveRepo.ps1 -Action Plan
  powershell -NoProfile -File scripts\save-repo-seed\Import-SaveRepo.ps1 -Action Run
  powershell -NoProfile -File scripts\save-repo-seed\Import-SaveRepo.ps1 -Action Run -MaxBatches 2
#>
[CmdletBinding()]
param(
    [ValidateSet('Plan', 'Run')]
    [string]$Action = 'Plan',
    [string]$SaveRoot = 'E:\save-sync-save-copy\联机',
    [string]$RemoteUrl = 'https://github.com/Mr-J-D-J/Structure-1.git',
    [string]$TokenFile = 'E:\save-sync-mod-secrets\github-token.txt',
    [string]$RepoRoot = '',
    [string]$LogDir = '',
    [int]$BatchMiB = 512,
    [int]$BatchMaxFiles = 1500,
    [long]$MinFreeMiB = 600,
    [int]$MaxBatches = 0,
    [switch]$SkipRemoteCleanup,
    [string]$GitHubRepo = 'Mr-J-D-J/Structure-1'
)

$ErrorActionPreference = 'Continue'
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false) } catch { }
try { $OutputEncoding = New-Object System.Text.UTF8Encoding($false) } catch { }

# ---------------------------------------------------------------------------
# Constants (keep in sync with src/main/java/dev/savesync/core/ManagedExcludes.java)
# ---------------------------------------------------------------------------
$script:MarkerBegin = '# >>> SaveSync managed >>>'
$script:MarkerEnd = '# <<< SaveSync managed <<<'
$script:BuiltinRules = @('voxy/', 'session.lock', 'logs/', 'crash-reports/', '*.tmp', '*.log', '*.bak', 'level.dat_old', '.DS_Store', 'Thumbs.db')
$script:ProtectionRules = @('!.sync-chunks/', '!.sync-chunks/**')

if ([string]::IsNullOrEmpty($RepoRoot)) { $RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot) }
if ([string]::IsNullOrEmpty($LogDir)) { $LogDir = Join-Path $RepoRoot 'test-logs\seed' }
$script:SaveRoot = [IO.Path]::GetFullPath($SaveRoot).TrimEnd('\', '/')
$script:RemoteUrl = $RemoteUrl
$script:TokenFile = $TokenFile
$script:LogDir = [IO.Path]::GetFullPath($LogDir)
$script:RepoRoot = [IO.Path]::GetFullPath($RepoRoot)
$script:GitHubRepo = $GitHubRepo
$script:ImportLog = Join-Path $script:LogDir 'import.log'
$script:SpaceLog = Join-Path $script:LogDir 'space.log'
$script:StatePath = Join-Path $script:LogDir 'state.json'
$script:PlanPath = Join-Path $script:LogDir 'plan.json'
$script:Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$script:SecretToken = ''
$script:SecretB64 = ''
$script:Plan = $null
$script:State = $null
$script:TotalBatches = 0
$script:RemoteMain = ''

New-Item -ItemType Directory -Force -Path $script:LogDir | Out-Null

# ---------------------------------------------------------------------------
# Logging / redaction
# ---------------------------------------------------------------------------
function Protect-Text {
    param([string]$Text)
    if ($null -eq $Text) { return '' }
    $r = $Text
    if ($script:SecretToken.Length -gt 0) { $r = $r.Replace($script:SecretToken, '<redacted>') }
    if ($script:SecretB64.Length -gt 0) { $r = $r.Replace($script:SecretB64, '<redacted>') }
    $r = $r -replace '(?i)(authorization:\s*(?:basic|bearer)\s+)\S+', '$1<redacted>'
    return $r
}

function Write-Log {
    param([string]$Message, [ValidateSet('INFO', 'WARN', 'ERROR', 'OK')][string]$Level = 'INFO')
    $line = '[{0}] [{1}] {2}' -f (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'"), $Level, (Protect-Text $Message)
    [IO.File]::AppendAllText($script:ImportLog, $line + "`n", $script:Utf8NoBom)
    [Console]::Out.WriteLine($line)
}

function Write-JsonFile {
    param([string]$Path, $Object)
    $json = $Object | ConvertTo-Json -Depth 14
    $tmp = $Path + '.tmp'
    [IO.File]::WriteAllText($tmp, $json + "`n", $script:Utf8NoBom)
    if (Test-Path -LiteralPath $Path) { Remove-Item -LiteralPath $Path -Force }
    Move-Item -LiteralPath $tmp -Destination $Path -Force
}

# ---------------------------------------------------------------------------
# Free space / .git size
# ---------------------------------------------------------------------------
function Get-FreeMiB {
    $root = [IO.Path]::GetPathRoot($script:SaveRoot)
    $di = New-Object IO.DriveInfo($root)
    return [math]::Round($di.AvailableFreeSpace / 1MB, 1)
}

function Get-DirectoryMiB {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path)) { return 0 }
    $sum = (Get-ChildItem -LiteralPath $Path -Recurse -File -Force -ErrorAction SilentlyContinue | Measure-Object -Property Length -Sum).Sum
    if ($null -eq $sum) { return 0 }
    return [math]::Round([double]$sum / 1MB, 1)
}

function Record-Space {
    param([string]$Phase)
    $free = Get-FreeMiB
    $gitMiB = Get-DirectoryMiB (Join-Path $script:SaveRoot '.git')
    $line = '[{0}] phase={1} freeMiB={2} gitDirMiB={3} usedE_GiB={4}' -f (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'"), $Phase, $free, $gitMiB, [math]::Round(((Get-PSDrive E).Used / 1GB), 2)
    [IO.File]::AppendAllText($script:SpaceLog, $line + "`n", $script:Utf8NoBom)
    Write-Log ("SPACE phase={0} freeMiB={1} gitDirMiB={2}" -f $Phase, $free, $gitMiB)
    return $free
}

# ---------------------------------------------------------------------------
# Secret handling (read from file only into process env; never log/argv)
# ---------------------------------------------------------------------------
function Initialize-Secret {
    if (-not (Test-Path -LiteralPath $script:TokenFile -PathType Leaf)) { throw "token file not found: $($script:TokenFile)" }
    $bytes = [IO.File]::ReadAllBytes($script:TokenFile)
    if ($bytes.Length -gt 4096) { throw 'token file unexpectedly large' }
    $txt = $script:Utf8NoBom.GetString($bytes).Trim([char]0xFEFF, [char]0x20, [char]0x09, [char]0x0D, [char]0x0A)
    if ($txt.Length -lt 20 -or $txt -notmatch '^[\x21-\x7E]+$') { throw 'token file format unexpected (expected one ASCII token, optional BOM/newline)' }
    $script:SecretToken = $txt
    $script:SecretB64 = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("x-access-token:$txt"))
    # Auth is passed to child git processes only via inherited environment. The
    # https://github.com scoped extraHeader is attached to every GitHub request;
    # credential.helper is cleared with `-c credential.helper=` on each git call.
    $env:GIT_CONFIG_COUNT = '1'
    $env:GIT_CONFIG_KEY_0 = 'http.https://github.com/.extraHeader'
    $env:GIT_CONFIG_VALUE_0 = "AUTHORIZATION: basic $($script:SecretB64)"
    $env:GIT_TERMINAL_PROMPT = '0'
    $env:GCM_INTERACTIVE = 'never'
    $env:LC_ALL = 'C'
    $env:GIT_HTTP_LOW_SPEED_LIMIT = '1000'
    $env:GIT_HTTP_LOW_SPEED_TIME = '180'
    Write-Log ("Secret loaded from file into child-process env (token length={0}, prefixClass={1}); never written to logs/argv/remote." -f $txt.Length, $(if ($txt.StartsWith('github_pat_')) { 'github_pat' } elseif ($txt.StartsWith('ghp_')) { 'ghp' } else { 'other' }))
}

# ---------------------------------------------------------------------------
# Git wrappers (always -c credential.helper= to disable global credential manager)
# ---------------------------------------------------------------------------
function Invoke-Git {
    param([string[]]$GitArgs, [switch]$AllowFail, [switch]$Quiet, [string]$WorkDir = '')
    if ([string]::IsNullOrEmpty($WorkDir)) { $WorkDir = $script:SaveRoot }
    $lines = @(& git -C $WorkDir -c credential.helper= @GitArgs 2>&1 | ForEach-Object { Protect-Text ([string]$_) })
    $code = $LASTEXITCODE
    if ($code -ne 0 -and -not $AllowFail -and -not $Quiet) {
        Write-Log ("git {0} -> exit {1}: {2}" -f ($GitArgs -join ' '), $code, (($lines | Select-Object -First 8) -join ' | ')) 'ERROR'
    }
    if ($code -ne 0 -and -not $AllowFail) {
        throw ("git {0} failed (exit {1}): {2}" -f ($GitArgs -join ' '), $code, (($lines | Select-Object -First 12) -join ' | '))
    }
    return [pscustomobject]@{ Code = $code; Lines = $lines; Text = ($lines -join "`n") }
}

function Invoke-GitStream {
    param([string[]]$GitArgs)
    $captured = New-Object System.Collections.Generic.List[string]
    & git -C $script:SaveRoot -c credential.helper= @GitArgs 2>&1 | ForEach-Object {
        $clean = Protect-Text ([string]$_)
        foreach ($seg in ($clean -split "`r")) {
            $t = $seg.TrimEnd()
            if ($t.Length -eq 0) { continue }
            if ($t -match '^(?i)(authorization|proxy-authorization)\s*:') { continue }
            $captured.Add($t)
            [IO.File]::AppendAllText($script:ImportLog, ('[{0}] [GIT] {1}' -f (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'"), $t) + "`n", $script:Utf8NoBom)
            if ($t -match '^(Counting|Compressing|Writing|Receiving|Resolving|Enumerating|Delta|Total|remote:|To |Done|\*|!|error|fatal|warning|Everything|Expand|POST|\[new)') {
                [Console]::Out.WriteLine('    ' + $t)
            }
        }
    }
    $code = $LASTEXITCODE
    return [pscustomobject]@{ Code = $code; Lines = $captured.ToArray() }
}

function Get-RemoteHeads {
    $r = Invoke-Git -GitArgs @('ls-remote', '--heads', 'origin') -AllowFail
    if ($r.Code -ne 0) { throw ("ls-remote failed (exit {0}): {1}" -f $r.Code, (($r.Lines | Select-Object -First 5) -join ' | ')) }
    $heads = @{}
    foreach ($line in $r.Lines) {
        if ($line -match '^([0-9a-f]{40,64})\s+refs/heads/(.+)$') { $heads[$Matches[2]] = $Matches[1] }
    }
    return $heads
}

function Get-RemoteMain {
    $r = Invoke-Git -GitArgs @('ls-remote', 'origin', 'refs/heads/main') -AllowFail -Quiet
    if ($r.Code -ne 0) { throw ("ls-remote main failed (exit {0}): {1}" -f $r.Code, (($r.Lines | Select-Object -First 5) -join ' | ')) }
    foreach ($line in $r.Lines) {
        if ($line -match '^([0-9a-f]{40,64})\s+refs/heads/main$') { return $Matches[1] }
    }
    return ''
}

function Get-HeadSha {
    $r = Invoke-Git -GitArgs @('rev-parse', '--verify', '-q', 'HEAD') -AllowFail -Quiet
    if ($r.Code -ne 0) { return '' }
    $sha = ($r.Lines | Select-Object -First 1)
    if ($sha -match '^[0-9a-f]{40,64}$') { return $sha }
    return ''
}

# ---------------------------------------------------------------------------
# Scanning / managed rules (mirror of core/ManagedExcludes.java)
# ---------------------------------------------------------------------------
function Test-IsExcluded {
    param([string]$Rel)
    $parts = $Rel.Split('/')
    $inChunks = $false
    foreach ($p in $parts) {
        if ($p -ieq '.git') { return $true }
        if ($p -ieq '.sync-chunks') { $inChunks = $true }
    }
    # PROTECTION_RULES re-include everything under .sync-chunks/.
    if ($inChunks) { return $false }
    $last = $parts.Length - 1
    for ($i = 0; $i -le $last; $i++) {
        $low = $parts[$i].ToLowerInvariant()
        if ($i -lt $last) {
            if ($low -eq 'voxy' -or $low -eq 'logs' -or $low -eq 'crash-reports') { return $true }
        } else {
            if ($low -eq 'session.lock' -or $low -eq 'level.dat_old' -or $low -eq '.ds_store' -or $low -eq 'thumbs.db') { return $true }
            if ($low.EndsWith('.tmp') -or $low.EndsWith('.log') -or $low.EndsWith('.bak')) { return $true }
        }
    }
    return $false
}

function Get-AllSaveFiles {
    $result = New-Object System.Collections.Generic.List[object]
    $stack = New-Object System.Collections.Stack
    $stack.Push($script:SaveRoot)
    while ($stack.Count -gt 0) {
        $dir = [string]$stack.Pop()
        foreach ($entry in [IO.Directory]::GetFileSystemEntries($dir)) {
            $attr = [IO.File]::GetAttributes($entry)
            if (($attr -band [IO.FileAttributes]::ReparsePoint) -ne 0) { continue }
            if (($attr -band [IO.FileAttributes]::Directory) -ne 0) {
                if ([IO.Path]::GetFileName($entry) -ieq '.git') { continue }
                $stack.Push($entry)
                continue
            }
            $len = (New-Object IO.FileInfo($entry)).Length
            $rel = $entry.Substring($script:SaveRoot.Length + 1).Replace('\', '/')
            $result.Add([pscustomobject]@{ Rel = $rel; Bytes = [long]$len })
        }
    }
    return , $result
}

function Get-ManagedBlock {
    param([string]$Newline = "`n")
    $lines = @($script:MarkerBegin) + $script:BuiltinRules + $script:ProtectionRules + @($script:MarkerEnd)
    return ($lines -join $Newline)
}

# Same semantics as ManagedExcludes.upsertManagedBlock: preserve everything outside the
# managed block, replace the last complete block if present, otherwise append.
function Merge-ManagedContent {
    param([string]$Existing, [string]$Newline)
    if ($null -eq $Existing) { $Existing = '' }
    if ([string]::IsNullOrEmpty($Newline)) { $Newline = "`n" }
    $block = Get-ManagedBlock -Newline $Newline
    if ($Existing.Length -eq 0) { return $block + $Newline }
    $hasTrailing = $Existing.EndsWith("`n")
    $endIdx = $Existing.IndexOf($script:MarkerEnd)
    if ($endIdx -ge 0) {
        $beginIdx = $Existing.LastIndexOf($script:MarkerBegin, $endIdx)
        if ($beginIdx -ge 0) {
            return $Existing.Substring(0, $beginIdx) + $block + $Existing.Substring($endIdx + $script:MarkerEnd.Length)
        }
    }
    $sep = $Newline
    if (-not $hasTrailing) { $sep = $Newline + $Newline }
    return $Existing + $sep + $block + $Newline
}

function Get-ManagedFileText {
    param([string]$Path)
    $existing = ''
    $existed = $false
    if ([IO.File]::Exists($Path)) {
        $existed = $true
        $existing = [IO.File]::ReadAllText($Path, $script:Utf8NoBom)
    }
    $nl = "`n"
    if ($existing.Contains("`r`n")) { $nl = "`r`n" }
    $text = Merge-ManagedContent -Existing $existing -Newline $nl
    return [pscustomobject]@{ Text = $text; Existed = $existed; Newline = $nl }
}

function Get-SavePlan {
    param([long]$BatchBytes, [int]$MaxFiles)
    if (-not (Test-Path -LiteralPath $script:SaveRoot -PathType Container)) { throw "save root not found: $($script:SaveRoot)" }
    $all = Get-AllSaveFiles
    $voxy = New-Object System.Collections.Generic.List[object]
    $otherExcluded = New-Object System.Collections.Generic.List[object]
    $cands = New-Object System.Collections.Generic.List[object]
    $giPath = Join-Path $script:SaveRoot '.gitignore'
    $giInfo = Get-ManagedFileText -Path $giPath
    $giBytes = [long]$script:Utf8NoBom.GetByteCount($giInfo.Text)
    $existingGiBytes = [long]0
    foreach ($f in $all) {
        if ($f.Rel -ieq '.gitignore') { $existingGiBytes = $f.Bytes; continue }
        if (Test-IsExcluded -Rel $f.Rel) {
            if ($f.Rel -match '(^|/)voxy/') { $voxy.Add($f) } else { $otherExcluded.Add($f) }
            continue
        }
        $cands.Add($f)
    }
    $giItem = [pscustomobject]@{ Rel = '.gitignore'; Bytes = $giBytes }
    $cands.Add($giItem)
    $sorted = @($cands | Sort-Object -Property @{ Expression = { $_.Rel } } -CaseSensitive)
    $batches = New-Object System.Collections.Generic.List[object]
    $cur = New-Object System.Collections.Generic.List[object]
    $curBytes = [long]0
    foreach ($f in $sorted) {
        if ($cur.Count -gt 0 -and (($curBytes + $f.Bytes) -gt $BatchBytes -or ($cur.Count + 1) -gt $MaxFiles)) {
            $paths = @($cur | ForEach-Object { $_.Rel })
            $batches.Add([pscustomobject]@{ Index = $batches.Count + 1; Files = $cur.Count; Bytes = $curBytes; Paths = $paths })
            $cur = New-Object System.Collections.Generic.List[object]
            $curBytes = [long]0
        }
        $cur.Add($f)
        $curBytes += $f.Bytes
    }
    if ($cur.Count -gt 0) {
        $paths = @($cur | ForEach-Object { $_.Rel })
        $batches.Add([pscustomobject]@{ Index = $batches.Count + 1; Files = $cur.Count; Bytes = $curBytes; Paths = $paths })
    }
    $sumAll = [long]0; foreach ($f in $all) { $sumAll += $f.Bytes }
    $sumVoxy = [long]0; foreach ($f in $voxy) { $sumVoxy += $f.Bytes }
    $sumOtherEx = [long]0; foreach ($f in $otherExcluded) { $sumOtherEx += $f.Bytes }
    $sumCand = [long]0; foreach ($f in $sorted) { $sumCand += $f.Bytes }
    $sb = New-Object System.Text.StringBuilder
    foreach ($f in $sorted) { [void]$sb.Append($f.Rel).Append("`t").Append($f.Bytes).Append("`n") }
    $sha = [Security.Cryptography.SHA256]::Create()
    $planHash = ([BitConverter]::ToString($sha.ComputeHash($script:Utf8NoBom.GetBytes($sb.ToString()))) -replace '-', '').ToLowerInvariant()
    $plan = [pscustomobject]@{
        Schema           = 1
        GeneratedAt      = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'")
        SaveRoot         = $script:SaveRoot
        RemoteUrl        = $script:RemoteUrl
        BatchBytes       = $BatchBytes
        BatchMaxFiles    = $MaxFiles
        PlanHash         = $planHash
        TotalAllFiles    = $all.Count
        TotalAllBytes    = $sumAll
        VoxyFiles        = $voxy.Count
        VoxyBytes        = $sumVoxy
        OtherExcludedFiles = $otherExcluded.Count
        OtherExcludedBytes = $sumOtherEx
        CandidateFiles   = $sorted.Count
        CandidateBytes   = $sumCand
        GitignoreExisted = $giInfo.Existed
        GitignoreBytes   = $giBytes
        GitignoreText    = $giInfo.Text
        BatchCount       = $batches.Count
        Batches          = $batches
    }
    return $plan
}

function Write-Plan {
    param($Plan)
    Write-JsonFile -Path $script:PlanPath -Object $Plan
    Write-Log ("PLAN saveRoot={0}" -f $Plan.SaveRoot)
    Write-Log ("PLAN all: files={0} bytes={1} ({2:N2} MiB)" -f $Plan.TotalAllFiles, $Plan.TotalAllBytes, ($Plan.TotalAllBytes / 1MB))
    Write-Log ("PLAN voxy excluded: files={0} bytes={1} ({2:N2} MiB)" -f $Plan.VoxyFiles, $Plan.VoxyBytes, ($Plan.VoxyBytes / 1MB))
    Write-Log ("PLAN other managed excludes: files={0} bytes={1} ({2:N2} MiB)" -f $Plan.OtherExcludedFiles, $Plan.OtherExcludedBytes, ($Plan.OtherExcludedBytes / 1MB))
    Write-Log ("PLAN candidates: files={0} bytes={1} ({2:N2} MiB) planHash={3}" -f $Plan.CandidateFiles, $Plan.CandidateBytes, ($Plan.CandidateBytes / 1MB), $Plan.PlanHash)
    foreach ($b in $Plan.Batches) {
        Write-Log ("PLAN batch {0}/{1}: files={2} bytes={3} ({4:N2} MiB)" -f $b.Index, $Plan.BatchCount, $b.Files, $b.Bytes, ($b.Bytes / 1MB))
    }
    Write-Log ("PLAN written: {0}" -f $script:PlanPath)
}

# ---------------------------------------------------------------------------
# GitHub API (token only in memory; selected fields only in logs)
# ---------------------------------------------------------------------------
function Invoke-GitHubApi {
    param([string]$Method = 'Get', [string]$Path = '', [object]$Body = $null)
    $headers = @{ 'Authorization' = "Bearer $($script:SecretToken)"; 'Accept' = 'application/vnd.github+json'; 'User-Agent' = 'savesync-seeder' }
    $uri = 'https://api.github.com' + $Path
    try {
        if ($null -ne $Body) {
            $json = $Body | ConvertTo-Json -Depth 5 -Compress
            $resp = Invoke-RestMethod -Method $Method -Uri $uri -Headers $headers -Body $json -ContentType 'application/json; charset=utf-8' -TimeoutSec 45
        } else {
            $resp = Invoke-RestMethod -Method $Method -Uri $uri -Headers $headers -TimeoutSec 45
        }
        return $resp
    } catch {
        $status = ''
        try { if ($_.Exception.Response) { $status = [int]$_.Exception.Response.StatusCode } } catch { }
        Write-Log ("GitHub API {0} {1} failed: status={2} msg={3}" -f $Method, $Path, $status, (Protect-Text ([string]$_.Exception.Message))) 'WARN'
        return $null
    }
}

function Get-RepoInfo {
    if ($script:RemoteUrl -notmatch '^https://github\.com/') { return $null }
    return Invoke-GitHubApi -Method 'Get' -Path ("/repos/" + $script:GitHubRepo)
}

function Repair-RemoteDefaults {
    if ($script:RemoteUrl -notmatch '^https://github\.com/') { return }
    if ($SkipRemoteCleanup) { return }
    if ([string]::IsNullOrEmpty($script:RemoteMain)) { return }
    $info = Get-RepoInfo
    if ($null -eq $info) { Write-Log 'Remote defaults repair: repo info unavailable this pass; will retry.' 'WARN'; return }
    if ($info.default_branch -ne 'main') {
        Write-Log ("GitHub default_branch is '{0}' (empty repo adopted the first pushed branch); PATCHing default_branch -> main while main={1} exists." -f $info.default_branch, $script:RemoteMain) 'WARN'
        $patched = Invoke-GitHubApi -Method 'Patch' -Path ("/repos/" + $script:GitHubRepo) -Body @{ default_branch = 'main' }
        if ($null -ne $patched) {
            Write-Log ("PATCH default_branch done: default_branch={0}" -f $patched.default_branch) 'OK'
            if ($patched.default_branch -eq 'main') { $script:State.defaultsFixed = $true }
        } else {
            Write-Log 'PATCH default_branch failed this pass; will retry after next batch.' 'WARN'
        }
    } elseif (-not $script:State.defaultsFixed) {
        $script:State.defaultsFixed = $true
    }
    $heads = Get-RemoteHeads
    $deleted = New-Object System.Collections.Generic.List[string]
    foreach ($old in @($script:State.probeBranchesDeleted)) { if ($old) { $deleted.Add([string]$old) } }
    foreach ($name in @($heads.Keys)) {
        if ($name -like 'probe/seeder-h-*') {
            Write-Log ("Deleting leftover probe branch refs/heads/{0} (non-force; default branch is now main)" -f $name)
            $d = Invoke-Git -GitArgs @('push', '--porcelain', 'origin', '--delete', $name) -AllowFail -Quiet
            if ($d.Code -eq 0) {
                Write-Log ("Probe branch deleted: {0}" -f $name) 'OK'
                if (-not $deleted.Contains($name)) { $deleted.Add($name) }
            } else {
                Write-Log ("Probe branch delete failed (exit {0}): {1}" -f $d.Code, (($d.Lines | Select-Object -First 4) -join ' | ')) 'WARN'
            }
        }
    }
    $script:State.probeBranchesDeleted = @($deleted)
    $after = Get-RemoteHeads
    $names = @($after.Keys | Sort-Object)
    Write-Log ("Remote heads now: {0}" -f (($names | ForEach-Object { 'refs/heads/' + $_ }) -join ', '))
    if ($names.Count -eq 1 -and $names[0] -eq 'main') { $script:State.probeCleanupVerified = $true }
    Save-State
}

# ---------------------------------------------------------------------------
# State
# ---------------------------------------------------------------------------
function Save-State {
    if ($null -eq $script:State) { return }
    $script:State.updatedAt = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'")
    Write-JsonFile -Path $script:StatePath -Object $script:State
}

function Get-BatchEntry {
    param([int]$Index)
    foreach ($e in @($script:State.batches)) { if ([int]$e.index -eq $Index) { return $e } }
    return $null
}

function Set-BatchEntry {
    param([int]$Index, [hashtable]$Values)
    $e = Get-BatchEntry -Index $Index
    if ($null -eq $e) {
        $e = [pscustomobject]@{ index = $Index; files = 0; bytes = 0; message = ''; sha = ''; committedAt = ''; pushed = $false; pushedAt = ''; freeMiBAfter = $null }
        $script:State.batches = @($script:State.batches) + $e
    }
    foreach ($k in $Values.Keys) { $e | Add-Member -NotePropertyName $k -NotePropertyValue $Values[$k] -Force }
    Save-State
}

# ---------------------------------------------------------------------------
# Repository initialization / config
# ---------------------------------------------------------------------------
function Set-RepositoryConfig {
    $pairs = @(
        @('user.name', 'SaveSync'),
        @('user.email', 'savesync@localhost'),
        @('core.autocrlf', 'false'),
        @('core.quotepath', 'false'),
        @('core.longpaths', 'true'),
        @('core.safecrlf', 'false'),
        @('commit.gpgsign', 'false'),
        @('gc.auto', '0'),
        @('maintenance.auto', 'false'),
        @('core.fsmonitor', 'false')
    )
    foreach ($p in $pairs) {
        $r = Invoke-Git -GitArgs @('config', '--local', $p[0], $p[1]) -AllowFail -Quiet
        if ($r.Code -ne 0) { throw ("git config --local {0} failed: {1}" -f $p[0], (($r.Lines | Select-Object -First 4) -join ' | ')) }
    }
}

function Ensure-ManagedFiles {
    param($Plan)
    $giPath = Join-Path $script:SaveRoot '.gitignore'
    $giInfo = Get-ManagedFileText -Path $giPath
    if ($giInfo.Text -ne $Plan.GitignoreText) { Write-Log 'NOTE: .gitignore on disk differs from planned managed text; rewriting planned merged text.' 'WARN' }
    [IO.File]::WriteAllText($giPath, $Plan.GitignoreText, $script:Utf8NoBom)
    Write-Log ("Wrote .gitignore ({0} bytes, existedBefore={1}; managed block + preserved outside content)" -f $script:Utf8NoBom.GetByteCount($Plan.GitignoreText), $Plan.GitignoreExisted)
    $exPath = Join-Path $script:SaveRoot '.git\info\exclude'
    $exDir = Split-Path -Parent $exPath
    if (-not (Test-Path -LiteralPath $exDir)) { New-Item -ItemType Directory -Force -Path $exDir | Out-Null }
    $exInfo = Get-ManagedFileText -Path $exPath
    [IO.File]::WriteAllText($exPath, $exInfo.Text, $script:Utf8NoBom)
    Write-Log ("Wrote .git/info/exclude ({0} bytes, existedBefore={1}; same managed block, local-only)" -f $script:Utf8NoBom.GetByteCount($exInfo.Text), $exInfo.Existed)
}

function Test-IgnoreRules {
    $mustIgnore = @('voxy/config.json', 'voxy/2aa037cca4bfa663215bfbe4cb97d4e4/storage/000100.sst', 'session.lock', 'logs/latest.log', 'crash-reports/crash.txt', 'serverconfig/example.toml.bak', 'region/example.tmp', 'region/example.log', 'level.dat_old', '.DS_Store', 'Thumbs.db')
    $argList = @('check-ignore', '--no-index', '--') + $mustIgnore
    $r = Invoke-Git -GitArgs $argList -AllowFail -Quiet
    $ignored = @($r.Lines | Where-Object { $_ -match '\S' })
    if ($ignored.Count -ne $mustIgnore.Count) {
        throw ("ignore rules self-check failed: expected {0} ignored, got {1}: {2}" -f $mustIgnore.Count, $ignored.Count, ($ignored -join '; '))
    }
    $probe = @('check-ignore', '--no-index', '--', '.sync-chunks/protection-probe.log', '.gitignore')
    $p = Invoke-Git -GitArgs $probe -AllowFail -Quiet
    if (@($p.Lines | Where-Object { $_ -match '\S' }).Count -ne 0) {
        throw (".sync-chunks / .gitignore protection check failed: {0}" -f ($p.Lines -join '; '))
    }
    Write-Log ("Ignore self-check OK: {0} forbidden samples ignored; .sync-chunks/** and .gitignore not ignored." -f $ignored.Count)
}

function Initialize-Repository {
    param($Plan)
    $gitDir = Join-Path $script:SaveRoot '.git'
    if (Test-Path -LiteralPath $gitDir) { throw 'initialize called but .git already exists' }
    $free = Get-FreeMiB
    $estGiB = [math]::Round(($Plan.CandidateBytes / 1GB) * 1.04 + 0.14, 2)
    Write-Log ("INIT precheck: freeMiB={0}; candidate={1:N2} MiB; conservative .git estimate={2} GiB -> projected free ~{3:N1} MiB; MinFree={4} MiB" -f $free, ($Plan.CandidateBytes / 1MB), $estGiB, ($free - $estGiB * 1024), $MinFreeMiB)
    if (($free - $estGiB * 1024) -lt $MinFreeMiB) { throw ("SPACE_PREFLIGHT: projected free {0:N1} MiB below MinFree {1} MiB" -f ($free - $estGiB * 1024), $MinFreeMiB) }
    $r = Invoke-Git -GitArgs @('init', '-b', 'main')
    Write-Log ("git init -b main exit={0}" -f $r.Code)
    Set-RepositoryConfig
    # remote (token-free URL only)
    $exists = Invoke-Git -GitArgs @('remote', 'get-url', 'origin') -AllowFail -Quiet
    if ($exists.Code -eq 0) {
        $cur = ($exists.Lines | Select-Object -First 1).Trim()
        if ($cur -ne $script:RemoteUrl) { throw "existing origin '$cur' != expected '$($script:RemoteUrl)'" }
    } else {
        $ra = Invoke-Git -GitArgs @('remote', 'add', 'origin', $script:RemoteUrl)
    }
    $url = (Invoke-Git -GitArgs @('remote', 'get-url', 'origin')).Lines[0].Trim()
    if ($url -match '@' -or $url -match '(?i)token|password') { throw 'refusing remote URL that appears to embed credentials' }
    if ($url -ne $script:RemoteUrl) { throw "origin mismatch: $url" }
    Write-Log ("Remote origin = {0} (no credentials embedded)" -f $url)
    Ensure-ManagedFiles -Plan $Plan
    Test-IgnoreRules
    $script:State.initializedAt = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'")
    Save-State
    Record-Space -Phase 'after-init' | Out-Null
}

function Assert-ResumeRepository {
    param($Plan)
    $isRepo = Invoke-Git -GitArgs @('rev-parse', '--is-inside-work-tree') -AllowFail -Quiet
    if ($isRepo.Code -ne 0 -or (($isRepo.Lines | Select-Object -First 1).Trim() -ne 'true')) { throw ".git exists but is not a work tree: $($script:SaveRoot)" }
    $sym = Invoke-Git -GitArgs @('symbolic-ref', '--short', 'HEAD') -AllowFail -Quiet
    if ($sym.Code -ne 0 -or (($sym.Lines | Select-Object -First 1).Trim() -ne 'main')) { throw ("local HEAD is not branch main: {0}" -f (($sym.Lines | Select-Object -First 2) -join ' ')) }
    Set-RepositoryConfig
    $urlR = Invoke-Git -GitArgs @('remote', 'get-url', 'origin') -AllowFail -Quiet
    if ($urlR.Code -ne 0) { throw 'existing repo has no origin remote' }
    $url = ($urlR.Lines | Select-Object -First 1).Trim()
    if ($url -ne $script:RemoteUrl) { throw "existing origin '$url' != expected '$($script:RemoteUrl)' (refusing to continue)" }
    if ($url -match '@' -or $url -match '(?i)token|password') { throw 'refusing remote URL that appears to embed credentials' }
    Ensure-ManagedFiles -Plan $Plan
    Test-IgnoreRules
}

# ---------------------------------------------------------------------------
# Batch staging / committing
# ---------------------------------------------------------------------------
function Get-BatchCommitSha {
    param([int]$Index, [int]$Total)
    $logR = Invoke-Git -GitArgs @('log', '--format=%H %s', 'HEAD') -AllowFail -Quiet
    if ($logR.Code -ne 0) { return '' }
    $prefix = "Auto sync batch $Index/$Total "
    foreach ($line in $logR.Lines) {
        if ($line.StartsWith($prefix) -or $line -match ('^[0-9a-f]{40,64} ' + [regex]::Escape($prefix))) {
            $sha = ($line -split ' ', 2)[0]
            if ($sha -match '^[0-9a-f]{40,64}$') { return $sha }
        }
    }
    return ''
}

function Get-IndexPaths {
    $r = Invoke-Git -GitArgs @('diff', '--cached', '--name-only', '-z') -AllowFail -Quiet
    if ($r.Code -ne 0) { throw ("cannot inspect index: {0}" -f (($r.Lines | Select-Object -First 4) -join ' | ')) }
    return @($r.Text.Split([char]0) | Where-Object { $_.Length -gt 0 })
}

function Clear-Index {
    $staged = Get-IndexPaths
    if ($staged.Count -eq 0) { return }
    Write-Log ("Clearing {0} leftover staged path(s) from an interrupted run (index only; worktree untouched)." -f $staged.Count) 'WARN'
    $head = Get-HeadSha
    if ($head) {
        $r = Invoke-Git -GitArgs @('reset', '-q')
        if ($r.Code -ne 0) { throw 'git reset -q failed' }
    } else {
        $r = Invoke-Git -GitArgs @('rm', '-r', '--cached', '-q', '--ignore-unmatch', '--', '.') -AllowFail -Quiet
        if ($r.Code -ne 0) { throw ("clearing unborn index failed: {0}" -f (($r.Lines | Select-Object -First 4) -join ' | ')) }
    }
    $left = Get-IndexPaths
    if ($left.Count -ne 0) { throw ("index still has {0} staged path(s) after cleanup" -f $left.Count) }
}

function Add-And-CommitBatch {
    param([int]$Index, [int]$Total, $Batch, [string]$Message)
    $headBefore = Get-HeadSha
    Clear-Index
    # git >= 2.54 requires --pathspec-from-file to live inside the repository; keep these
    # tiny files under .git/savesync-seed/ (never tracked, never in the worktree).
    $psDir = Join-Path $script:SaveRoot '.git\savesync-seed'
    if (-not (Test-Path -LiteralPath $psDir)) { New-Item -ItemType Directory -Force -Path $psDir | Out-Null }
    $psFile = Join-Path $psDir ('batch-{0:D2}.paths' -f $Index)
    $content = (($Batch.Paths -join "`0") + "`0")
    [IO.File]::WriteAllText($psFile, $content, $script:Utf8NoBom)
    Write-Log ("Batch {0}/{1}: staging {2} explicit paths ({3:N2} MiB) via NUL pathspec file {4}" -f $Index, $Total, $Batch.Files, ($Batch.Bytes / 1MB), $psFile)
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $fromFileArg = '--pathspec-from-file=' + $psFile
    $add = Invoke-Git -GitArgs @('--literal-pathspecs', 'add', $fromFileArg, '--pathspec-file-nul') -AllowFail
    if ($add.Code -ne 0) {
        throw ("git add failed for batch {0} (exit {1}): {2}" -f $Index, $add.Code, (($add.Lines | Select-Object -First 10) -join ' | '))
    }
    $staged = Get-IndexPaths
    if ($staged.Count -ne $Batch.Files) {
        throw ("staged path count {0} != planned {1} in batch {2}; aborting BEFORE commit (nothing rewritten; rerun resumes safely). First/last staged: {3} / {4}" -f $staged.Count, $Batch.Files, $Index, ($staged | Select-Object -First 1), ($staged | Select-Object -Last 1))
    }
    $newHead = Get-HeadSha
    if ($newHead -ne $headBefore) { throw "HEAD changed unexpectedly during git add for batch $Index" }
    Write-Log ("Batch {0}/{1}: add done in {2:N1}s; staged={3} files" -f $Index, $Total, $sw.Elapsed.TotalSeconds, $staged.Count)
    $c = Invoke-Git -GitArgs @('commit', '-q', '-m', $Message) -AllowFail
    if ($c.Code -ne 0) {
        throw ("git commit failed for batch {0} (exit {1}): {2}" -f $Index, $c.Code, (($c.Lines | Select-Object -First 10) -join ' | '))
    }
    $sha = Get-HeadSha
    if (-not $sha) { throw "commit for batch $Index produced no HEAD" }
    $subject = (Invoke-Git -GitArgs @('log', '-1', '--format=%s', 'HEAD') -Quiet).Lines[0].Trim()
    if ($subject -ne $Message) { throw ("commit subject mismatch: '{0}' != '{1}'" -f $subject, $Message) }
    Write-Log ("Batch {0}/{1}: committed {2} ({3} files, {4:N2} MiB) subject='{5}'" -f $Index, $Total, $sha, $Batch.Files, ($Batch.Bytes / 1MB), $Message) 'OK'
    return $sha
}

function Push-MainCommit {
    param([string]$Sha)
    $argsList = @('push', '--porcelain', '--progress', 'origin', ($Sha + ':refs/heads/main'))
    Write-Log ("PUSH -> origin {0}:refs/heads/main (no force)" -f $Sha)
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $r = Invoke-GitStream -GitArgs $argsList
    Write-Log ("PUSH exit={0} elapsed={1:N1}s for {2}" -f $r.Code, $sw.Elapsed.TotalSeconds, $Sha)
    return $r
}

# ---------------------------------------------------------------------------
# Main Run
# ---------------------------------------------------------------------------
function Invoke-Run {
    if (-not (Test-Path -LiteralPath $script:SaveRoot -PathType Container)) { throw "save root not found: $($script:SaveRoot)" }
    Initialize-Secret
    $batchBytes = [long]$BatchMiB * 1048576
    $plan = Get-SavePlan -BatchBytes $batchBytes -MaxFiles $BatchMaxFiles
    Write-Plan -Plan $plan
    $script:Plan = $plan
    $script:TotalBatches = $plan.BatchCount

    $existingState = $null
    if (Test-Path -LiteralPath $script:StatePath) {
        try { $existingState = [IO.File]::ReadAllText($script:StatePath, $script:Utf8NoBom) | ConvertFrom-Json } catch { $existingState = $null }
    }
    if ($null -ne $existingState -and $existingState.planHash -ne $plan.PlanHash) {
        $msg = "PLAN_HASH_MISMATCH: working tree changed since state was written (state=$($existingState.planHash), now=$($plan.PlanHash)); refusing to continue. Inspect state.json/plan.json before any manual recovery."
        if ($null -ne $existingState) { $existingState.lastError = $msg; Write-JsonFile -Path $script:StatePath -Object $existingState }
        throw $msg
    }
    if ($null -ne $existingState) {
        $script:State = $existingState
        if ($null -eq $script:State.batches) { $script:State.batches = @() }
        $script:State.batches = @($script:State.batches)
        Write-Log ("Resuming from state: startedAt={0} batchesRecorded={1} lastError='{2}'" -f $script:State.startedAt, @($script:State.batches).Count, $script:State.lastError)
    } else {
        $script:State = [pscustomobject]@{
            schema = 1
            saveRoot = $script:SaveRoot
            remoteUrl = $script:RemoteUrl
            planHash = $plan.PlanHash
            batchBytes = $batchBytes
            batchMaxFiles = $BatchMaxFiles
            startedAt = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'")
            updatedAt = ''
            initializedAt = ''
            completedAt = ''
            defaultsFixed = $false
            probeBranchesDeleted = @()
            probeCleanupVerified = $false
            lastError = ''
            finalHead = ''
            finalRemoteMain = ''
            batches = @()
        }
    }
    $script:State.lastError = ''
    Save-State
    $free0 = Record-Space -Phase 'run-start'

    $gitDir = Join-Path $script:SaveRoot '.git'
    if (-not (Test-Path -LiteralPath $gitDir)) {
        if ($existingState) { throw 'state.json exists but .git is missing; refusing to auto-init over prior state' }
        Initialize-Repository -Plan $plan
    } else {
        Write-Log 'Existing .git detected -> resume/continue mode (no re-init)'
        Assert-ResumeRepository -Plan $plan
    }

    $info = Get-RepoInfo
    if ($null -ne $info) {
        Write-Log ("GitHub precheck: full_name={0} private={1} visibility={2} default_branch={3} size_kb={4} push={5} admin={6}" -f $info.full_name, $info.private, $info.visibility, $info.default_branch, $info.size, $info.permissions.push, $info.permissions.admin)
        if ($info.private -eq $true) { throw 'REMOTE_NOT_PUBLIC: expected public repo Mr-J-D-J/Structure-1' }
    } else {
        Write-Log 'GitHub precheck skipped (non-GitHub remote or API unavailable); git ls-remote remains authoritative.' 'WARN'
    }

    $heads = Get-RemoteHeads
    $script:RemoteMain = ''
    if ($heads.ContainsKey('main')) { $script:RemoteMain = [string]$heads['main'] }
    Write-Log ("Remote heads before run: {0}" -f (($heads.Keys | Sort-Object | ForEach-Object { 'refs/heads/' + $_ + '@' + $heads[$_] }) -join ', '))

    # ---- Resume: push any local commits not yet on remote main, in order ----
    $head = Get-HeadSha
    if ($script:RemoteMain) {
        $fetch = Invoke-Git -GitArgs @('fetch', '--no-tags', 'origin', '+refs/heads/main:refs/remotes/origin/main') -AllowFail -Quiet
        if ($fetch.Code -ne 0) { throw ("cannot fetch origin main for resume check: {0}" -f (($fetch.Lines | Select-Object -First 5) -join ' | ')) }
        if (-not $head) { throw "remote main exists ($($script:RemoteMain)) but local repository has no commits; refusing to overwrite" }
        $anc = Invoke-Git -GitArgs @('merge-base', '--is-ancestor', $script:RemoteMain, 'HEAD') -AllowFail -Quiet
        if ($anc.Code -ne 0) { throw ("NON_FAST_FORWARD: remote main {0} is not an ancestor of local HEAD {1}; refusing to force-push. Inspect and reconcile manually." -f $script:RemoteMain, $head) }
    }
    if ($head -and ($script:RemoteMain -ne $head)) {
        $range = $head
        if ($script:RemoteMain) { $range = $script:RemoteMain + '..HEAD' }
        $pendR = Invoke-Git -GitArgs @('rev-list', '--reverse', $range) -AllowFail -Quiet
        if ($pendR.Code -ne 0) { throw 'cannot enumerate pending commits' }
        $pending = @($pendR.Lines | Where-Object { $_ -match '^[0-9a-f]{40,64}$' })
        Write-Log ("Pending local commits not on remote main: {0}" -f $pending.Count)
        $pushedAny = $false
        foreach ($p in $pending) {
            if ($script:RemoteMain) {
                $isAnc = Invoke-Git -GitArgs @('merge-base', '--is-ancestor', $script:RemoteMain, $p) -AllowFail -Quiet
                if ($isAnc.Code -ne 0) { throw ("NON_FAST_FORWARD while pushing pending commit {0} (remote main {1})" -f $p, $script:RemoteMain) }
            }
            Write-Log ("Resume: pushing pending commit {0} -> refs/heads/main" -f $p)
            $pr = Push-MainCommit -Sha $p
            if ($pr.Code -ne 0) { throw ("PUSH_FAILED: pending commit {0} kept locally; remote main is {1}; rerun -Action Run to retry (no force)" -f $p, $script:RemoteMain) }
            $rm = Get-RemoteMain
            if ($rm -ne $p) { throw ("PUSH_VERIFY_FAILED: remote main is '{0}', expected {1}" -f $rm, $p) }
            $script:RemoteMain = $p
            $pushedAny = $true
            $free = Record-Space -Phase ('resume-push-' + $p.Substring(0, 8))
            if ($free -lt $MinFreeMiB) { throw ("SPACE_LOW: free {0} MiB < {1} MiB after pushing pending commit {2}; paused" -f $free, $MinFreeMiB, $p) }
        }
        # NOTE: probe cleanup / default_branch repair is deferred until ALL batches are on main.
    }

    # ---- Batch loop ----
    $N = $plan.BatchCount
    for ($i = 1; $i -le $N; $i++) {
        if ($MaxBatches -gt 0 -and $i -gt $MaxBatches) { Write-Log ("MaxBatches={0} reached; stopping before batch {1}/{2}." -f $MaxBatches, $i, $N); break }
        $b = $plan.Batches[$i - 1]
        $utc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'")
        $msg = "Auto sync batch $i/$N $utc"
        $sha = Get-BatchCommitSha -Index $i -Total $N
        if ($sha) {
            Write-Log ("Batch {0}/{1}: already committed locally as {2}" -f $i, $N, $sha)
        } else {
            $free = Get-FreeMiB
            $needMiB = [math]::Round(($b.Bytes / 1MB) * 1.04 + 64, 1)
            if (($free - $needMiB) -lt $MinFreeMiB) {
                throw ("SPACE_LOW before batch {0}/{1}: free={2} MiB, projected need={3} MiB, threshold={4} MiB -> paused before staging/committing" -f $i, $N, $free, $needMiB, $MinFreeMiB)
            }
            Write-Log ("Batch {0}/{1}: start files={2} bytes={3} ({4:N2} MiB); freeMiB={5}; projectedFreeMiB={6}" -f $i, $N, $b.Files, $b.Bytes, ($b.Bytes / 1MB), $free, [math]::Round($free - $needMiB, 1))
            $sha = Add-And-CommitBatch -Index $i -Total $N -Batch $b -Message $msg
            Set-BatchEntry -Index $i -Values @{ files = $b.Files; bytes = $b.Bytes; message = $msg; sha = $sha; committedAt = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'") }
            Record-Space -Phase ('after-commit-batch-{0:D2}' -f $i) | Out-Null
        }
        $entry = Get-BatchEntry -Index $i
        if ($null -eq $entry -or [string]$entry.sha -ne $sha) {
            Set-BatchEntry -Index $i -Values @{ files = $b.Files; bytes = $b.Bytes; message = $msg; sha = $sha }
        }
        # A batch commit may already be on remote main either because it IS the tip or
        # because it is an ancestor of a later pending commit that was pushed on resume.
        $alreadyOnRemote = $false
        if ($script:RemoteMain) {
            if ($script:RemoteMain -eq $sha) {
                $alreadyOnRemote = $true
            } else {
                $isAnc = Invoke-Git -GitArgs @('merge-base', '--is-ancestor', $sha, $script:RemoteMain) -AllowFail -Quiet
                if ($isAnc.Code -eq 0) { $alreadyOnRemote = $true }
            }
        }
        if ($alreadyOnRemote) {
            Write-Log ("Batch {0}/{1}: already on remote main ({2}; remote tip {3})" -f $i, $N, $sha, $script:RemoteMain)
            if (-not (Get-BatchEntry -Index $i).pushed) { Set-BatchEntry -Index $i -Values @{ pushed = $true; pushedAt = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'") } }
        } else {
            if ($script:RemoteMain) {
                $anc = Invoke-Git -GitArgs @('merge-base', '--is-ancestor', $script:RemoteMain, $sha) -AllowFail -Quiet
                if ($anc.Code -ne 0) { throw ("NON_FAST_FORWARD before pushing batch {0}: remote main {1} is not an ancestor of {2}; refusing to force" -f $i, $script:RemoteMain, $sha) }
            }
            $pr = Push-MainCommit -Sha $sha
            if ($pr.Code -ne 0) {
                throw ("PUSH_FAILED: batch {0}/{1} local commit {2} kept locally; remote main remains '{3}'. Rerun -Action Run to resume (it pushes pending commits first; no force). Last git output: {4}" -f $i, $N, $sha, $script:RemoteMain, (($pr.Lines | Select-Object -Last 6) -join ' | '))
            }
            $rm = Get-RemoteMain
            if ($rm -ne $sha) { throw ("PUSH_VERIFY_FAILED: after push remote main is '{0}', expected {1}; stopping" -f $rm, $sha) }
            $script:RemoteMain = $sha
            Set-BatchEntry -Index $i -Values @{ files = $b.Files; bytes = $b.Bytes; message = $msg; sha = $sha; pushed = $true; pushedAt = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'") }
            $free = Record-Space -Phase ('after-push-batch-{0:D2}' -f $i)
            (Get-BatchEntry -Index $i).freeMiBAfter = $free
            Save-State
            Write-Log ("Batch {0}/{1}: pushed and verified on origin/main at {2}; freeMiB={3}" -f $i, $N, $sha, $free) 'OK'
            if ($free -lt $MinFreeMiB) { throw ("SPACE_LOW: free {0} MiB < {1} MiB after batch {2}/{3}; paused. Local commits are safe; push state is consistent." -f $free, $MinFreeMiB, $i, $N) }
        }
        if ($MaxBatches -gt 0 -and $i -ge $MaxBatches) { Write-Log ("MaxBatches={0} reached after batch {1}/{2}." -f $MaxBatches, $i, $N); break }
    }

    # ---- Wrap-up ----
    $headNow = Get-HeadSha
    $rmNow = Get-RemoteMain
    $commits = @((Invoke-Git -GitArgs @('log', '--format=%H %s', 'HEAD') -AllowFail -Quiet).Lines | Where-Object { $_ -match '^[0-9a-f]{40,64} ' })
    Write-Log ("Local history ({0} commits):" -f $commits.Count)
    foreach ($c in $commits) { Write-Log ("  " + $c) }
    if ($headNow -and $rmNow -eq $headNow -and $commits.Count -eq $N) {
        $status = Invoke-Git -GitArgs @('status', '--porcelain=v1') -AllowFail -Quiet
        $dirty = @($status.Lines | Where-Object { $_.Trim().Length -gt 0 })
        if ($dirty.Count -gt 0) {
            Write-Log ("Working tree NOT clean after full import ({0} entries): {1}" -f $dirty.Count, (($dirty | Select-Object -First 10) -join ' | ')) 'WARN'
            throw ("IMPORT_INCOMPLETE: full history pushed but working tree has {0} uncommitted non-ignored entry(ies); inspect git status" -f $dirty.Count)
        }
        # ALL batches are now on main (HEAD == remote main, N/N commits). Only now switch
        # default_branch back to main and delete the leftover probe branch.
        if ($script:RemoteUrl -match '^https://github\.com/' -and -not $SkipRemoteCleanup) {
            Repair-RemoteDefaults
            $finalHeads = Get-RemoteHeads
            $finalNames = @($finalHeads.Keys | Sort-Object)
            if ($finalNames.Count -ne 1 -or $finalNames[0] -ne 'main' -or $finalHeads['main'] -ne $headNow) {
                throw ("REMOTE_CLEANUP_INCOMPLETE: heads after cleanup = {0}; expected only main@{1}. Local history is complete; rerun -Action Run to retry cleanup." -f (($finalNames | ForEach-Object { 'refs/heads/' + $_ }) -join ', '), $headNow)
            }
            $infoAfter = Get-RepoInfo
            if ($null -eq $infoAfter -or $infoAfter.default_branch -ne 'main' -or $infoAfter.private -eq $true) {
                throw ("REMOTE_CLEANUP_INCOMPLETE: default_branch/private not as expected after cleanup (default={0}, private={1}); rerun -Action Run to retry." -f $(if ($infoAfter) { $infoAfter.default_branch } else { '<unavailable>' }), $(if ($infoAfter) { $infoAfter.private } else { '<unavailable>' }))
            }
            $script:State.probeCleanupVerified = $true
            Write-Log ("Remote cleanup verified: only refs/heads/main exists, default_branch=main, private=false, main={0}" -f $finalHeads['main']) 'OK'
        }
        $script:State.completedAt = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'")
        $script:State | Add-Member -NotePropertyName finalHead -NotePropertyValue $headNow -Force
        $script:State | Add-Member -NotePropertyName finalRemoteMain -NotePropertyValue $rmNow -Force
        Save-State
        Record-Space -Phase 'import-complete' | Out-Null
        Write-Log ("IMPORT COMPLETE: batches={0}/{1}, local HEAD == remote main == {2}, working tree clean." -f $commits.Count, $N, $headNow) 'OK'
    } else {
        Record-Space -Phase 'partial-run-end' | Out-Null
        Write-Log ("PARTIAL: local HEAD={0} remote main={1} commits={2}/{3}. Rerun -Action Run to continue." -f $headNow, $rmNow, $commits.Count, $N) 'WARN'
    }
}

# ---------------------------------------------------------------------------
# Entry point
# ---------------------------------------------------------------------------
try {
    if ($Action -eq 'Plan') {
        $batchBytes = [long]$BatchMiB * 1048576
        $plan = Get-SavePlan -BatchBytes $batchBytes -MaxFiles $BatchMaxFiles
        Write-Plan -Plan $plan
        Write-Log ("Current E freeMiB={0}; conservative projected free after import ~{1:N1} MiB (MinFree={2} MiB)" -f (Get-FreeMiB), ((Get-FreeMiB) - (($plan.CandidateBytes / 1GB) * 1.04 + 0.14) * 1024), $MinFreeMiB)
    } else {
        Invoke-Run
    }
    exit 0
} catch {
    $msg = Protect-Text ([string]$_.Exception.Message)
    try { Write-Log ("FATAL: " + $msg) 'ERROR' } catch { }
    try {
        if ($null -ne $script:State) { $script:State.lastError = $msg; Save-State }
    } catch { }
    exit 1
}
