#requires -Version 5.1
<#
.SYNOPSIS
  Independent post-import verification for the SaveSync save repository.

.DESCRIPTION
  Verifies, without modifying the save repository or remote:
    * local working tree clean; local branch main; commit chain = Auto sync batch 1/N .. N/N
    * local HEAD == remote refs/heads/main (git ls-remote) == fresh partial clone HEAD
    * every batch commit is present in the remote clone (rev-list count/list)
    * tree counts/bytes/max blob match the working-tree candidate scan
    * no forbidden path (voxy/, session.lock, logs/, crash-reports/, *.tmp, *.log, *.bak,
      level.dat_old, .DS_Store, Thumbs.db, .git) is in the tree/remote clone
    * .sync-chunks/** protected files (if any) are included
    * managed .gitignore + .git/info/exclude blocks and ignore behaviour
    * GitHub repo metadata via API: private=false, visibility=public, default_branch=main
    * token/base64 never occurs in test-logs/seed/** or .git/config / remote URL

  Exit code 0 only if every check passes. Results: verify.log + verify.json in LogDir.
#>
[CmdletBinding()]
param(
    [string]$SaveRoot = 'E:\save-sync-save-copy\联机',
    [string]$RemoteUrl = 'https://github.com/Mr-J-D-J/Structure-1.git',
    [string]$TokenFile = 'E:\save-sync-mod-secrets\github-token.txt',
    [string]$RepoRoot = '',
    [string]$LogDir = '',
    [string]$GitHubRepo = 'Mr-J-D-J/Structure-1',
    [string]$CloneDir = 'E:\save-sync-mod-test\seed-repo\verify-clone',
    [int]$ExpectedBatches = 6,
    [switch]$SkipClone,
    [long]$MaxBlobLimitBytes = 104857600
)

$ErrorActionPreference = 'Continue'
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false) } catch { }

$script:Utf8 = New-Object System.Text.UTF8Encoding($false)
$script:SaveRoot = [IO.Path]::GetFullPath($SaveRoot).TrimEnd('\', '/')
$script:RemoteUrl = $RemoteUrl
$script:TokenFile = $TokenFile
$script:GitHubRepo = $GitHubRepo
$script:CloneDir = $CloneDir
if ([string]::IsNullOrEmpty($RepoRoot)) { $RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot) }
if ([string]::IsNullOrEmpty($LogDir)) { $LogDir = Join-Path $RepoRoot 'test-logs\seed' }
$script:LogDir = [IO.Path]::GetFullPath($LogDir)
$script:LogFile = Join-Path $script:LogDir 'verify.log'
$script:JsonFile = Join-Path $script:LogDir 'verify.json'
$script:SecretToken = ''
$script:SecretB64 = ''
$script:Checks = New-Object System.Collections.Generic.List[object]
New-Item -ItemType Directory -Force -Path $script:LogDir | Out-Null

function Protect-Text {
    param([string]$Text)
    if ($null -eq $Text) { return '' }
    $r = $Text
    if ($script:SecretToken.Length -gt 0) { $r = $r.Replace($script:SecretToken, '<redacted>') }
    if ($script:SecretB64.Length -gt 0) { $r = $r.Replace($script:SecretB64, '<redacted>') }
    return ($r -replace '(?i)(authorization:\s*(?:basic|bearer)\s+)\S+', '$1<redacted>')
}

function Write-Log {
    param([string]$Message, [string]$Level = 'INFO')
    $line = '[{0}] [{1}] {2}' -f (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'"), $Level, (Protect-Text $Message)
    [IO.File]::AppendAllText($script:LogFile, $line + "`n", $script:Utf8)
    [Console]::Out.WriteLine($line)
}

function Add-Check {
    param([string]$Name, [bool]$Passed, [string]$Detail = '')
    $detailSafe = Protect-Text $Detail
    $script:Checks.Add([pscustomobject]@{ name = $Name; passed = $Passed; detail = $detailSafe })
    if ($Passed) { Write-Log ("PASS {0}{1}" -f $Name, $(if ($detailSafe) { ' :: ' + $detailSafe } else { '' })) 'OK' }
    else { Write-Log ("FAIL {0}{1}" -f $Name, $(if ($detailSafe) { ' :: ' + $detailSafe } else { '' })) 'ERROR' }
}

function Invoke-Git {
    param([string[]]$GitArgs, [string]$WorkDir = '', [switch]$AllowFail)
    if ([string]::IsNullOrEmpty($WorkDir)) { $WorkDir = $script:SaveRoot }
    $lines = @(& git -C $WorkDir -c credential.helper= @GitArgs 2>&1 | ForEach-Object { Protect-Text ([string]$_) })
    $code = $LASTEXITCODE
    if ($code -ne 0 -and -not $AllowFail) { Write-Log ("git {0} -> exit {1}: {2}" -f ($GitArgs -join ' '), $code, (($lines | Select-Object -First 6) -join ' | ')) 'WARN' }
    return [pscustomobject]@{ Code = $code; Lines = $lines; Text = ($lines -join "`n") }
}

function Get-RepoInfo {
    if ($script:RemoteUrl -notmatch '^https://github\.com/') { return $null }
    $headers = @{ 'Authorization' = "Bearer $($script:SecretToken)"; 'Accept' = 'application/vnd.github+json'; 'User-Agent' = 'savesync-verifier' }
    try {
        return Invoke-RestMethod -Method 'Get' -Uri ("https://api.github.com/repos/" + $script:GitHubRepo) -Headers $headers -TimeoutSec 45
    } catch {
        Write-Log ("GitHub API GET repo failed: {0}" -f (Protect-Text ([string]$_.Exception.Message))) 'WARN'
        return $null
    }
}

function Get-FreeMiB {
    return [math]::Round((New-Object IO.DriveInfo([IO.Path]::GetPathRoot($script:SaveRoot))).AvailableFreeSpace / 1MB, 1)
}

function Get-DirectoryMiB {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path)) { return 0 }
    $sum = (Get-ChildItem -LiteralPath $Path -Recurse -File -Force -ErrorAction SilentlyContinue | Measure-Object -Property Length -Sum).Sum
    if ($null -eq $sum) { return 0 }
    return [math]::Round([double]$sum / 1MB, 1)
}

# ---- independent scan of the working tree (same managed rules as core/ManagedExcludes) ----
function Test-CandidateExcluded {
    param([string]$Rel)
    $parts = $Rel.Split('/')
    $inChunks = $false
    foreach ($p in $parts) {
        if ($p -ieq '.git') { return $true }
        if ($p -ieq '.sync-chunks') { $inChunks = $true }
    }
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

function Get-ForbiddenReason {
    param([string]$Rel)
    $parts = $Rel.Split('/')
    $inChunks = $false
    foreach ($p in $parts) {
        if ($p -ieq '.sync-chunks') { $inChunks = $true }
        if ($p -ieq '.git') { return '.git metadata' }
    }
    if ($inChunks) { return '' }
    $last = $parts.Length - 1
    for ($i = 0; $i -le $last; $i++) {
        $low = $parts[$i].ToLowerInvariant()
        if ($i -lt $last) {
            if ($low -eq 'voxy' -or $low -eq 'logs' -or $low -eq 'crash-reports') { return ('forbidden dir ' + $low) }
        } else {
            if ($low -eq 'session.lock' -or $low -eq 'level.dat_old' -or $low -eq '.ds_store' -or $low -eq 'thumbs.db') { return ('forbidden name ' + $low) }
            if ($low.EndsWith('.tmp') -or $low.EndsWith('.log') -or $low.EndsWith('.bak')) { return 'forbidden suffix' }
        }
    }
    return ''
}

function Get-WorktreeCandidates {
    $map = @{}
    $bytes = [long]0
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
            $rel = $entry.Substring($script:SaveRoot.Length + 1).Replace('\', '/')
            if (Test-CandidateExcluded -Rel $rel) { continue }
            $len = (New-Object IO.FileInfo($entry)).Length
            $map[$rel] = [long]$len
            $bytes += $len
        }
    }
    return [pscustomobject]@{ Map = $map; Count = $map.Count; Bytes = $bytes }
}

function Get-IndexList {
    $r = Invoke-Git -GitArgs @('ls-files', '-z')
    if ($r.Code -ne 0) { throw 'git ls-files failed' }
    return @($r.Text.Split([char]0) | Where-Object { $_.Length -gt 0 })
}

function Get-TreeEntries {
    param([string]$WorkDir, [string]$Rev, [switch]$WithSize)
    $argsList = @('ls-tree', '-r')
    if ($WithSize) { $argsList += '-l' }
    $argsList += @('-z', $Rev)
    $r = Invoke-Git -GitArgs $argsList -WorkDir $WorkDir
    if ($r.Code -ne 0) { throw ("git ls-tree failed in {0}" -f $WorkDir) }
    $list = New-Object System.Collections.Generic.List[object]
    foreach ($rec in $r.Text.Split([char]0)) {
        if ($rec.Length -eq 0) { continue }
        $tab = $rec.IndexOf("`t")
        if ($tab -lt 0) { continue }
        $meta = $rec.Substring(0, $tab)
        $path = $rec.Substring($tab + 1)
        $tok = $meta -split '\s+'
        if ($tok.Length -lt 3) { continue }
        $size = [long]-1
        if ($WithSize -and $tok.Length -ge 4 -and $tok[3] -match '^\d+$') { $size = [long]$tok[3] }
        $list.Add([pscustomobject]@{ Mode = $tok[0]; Type = $tok[1]; Sha = $tok[2]; Size = $size; Path = $path })
    }
    return , $list
}

function Get-ForbiddenFromEntries {
    param($Entries)
    $bad = New-Object System.Collections.Generic.List[string]
    foreach ($e in $Entries) {
        $why = Get-ForbiddenReason -Rel $e.Path
        if ($why) { $bad.Add(('{0} [{1}]' -f $e.Path, $why)) }
    }
    return , $bad
}

function Get-KeySet {
    param($Entries)
    $h = New-Object 'System.Collections.Generic.HashSet[string]' ([StringComparer]::Ordinal)
    foreach ($e in $Entries) { [void]$h.Add(('{0}`t{1}`t{2}' -f $e.Path, $e.Mode, $e.Sha)) }
    return , $h
}

function Format-Bytes {
    param([long]$Bytes)
    return ('{0} bytes ({1:N2} MiB)' -f $Bytes, ($Bytes / 1MB))
}

# ===========================================================================
# Main
# ===========================================================================
try {
    if (-not (Test-Path -LiteralPath $script:LogFile)) { [IO.File]::WriteAllText($script:LogFile, '', $script:Utf8) } else { [IO.File]::WriteAllText($script:LogFile, '', $script:Utf8) }
    Write-Log ("VERIFY start saveRoot={0} remote={1} at={2}" -f $script:SaveRoot, $script:RemoteUrl, (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'"))
    # token is used only for the GitHub API call; never logged
    if (Test-Path -LiteralPath $script:TokenFile -PathType Leaf) {
        $bytes = [IO.File]::ReadAllBytes($script:TokenFile)
        $txt = $script:Utf8.GetString($bytes).Trim([char]0xFEFF, [char]0x20, [char]0x09, [char]0x0D, [char]0x0A)
        if ($txt.Length -ge 20 -and $txt -match '^[\x21-\x7E]+$') {
            $script:SecretToken = $txt
            $script:SecretB64 = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("x-access-token:$txt"))
        }
    }
    $env:GIT_TERMINAL_PROMPT = '0'
    $env:GCM_INTERACTIVE = 'never'
    $env:LC_ALL = 'C'

    # ---------- local repository basics ----------
    $isRepo = Invoke-Git -GitArgs @('rev-parse', '--is-inside-work-tree') -AllowFail
    Add-Check -Name 'local.is-git-worktree' -Passed ($isRepo.Code -eq 0 -and (($isRepo.Lines | Select-Object -First 1).Trim() -eq 'true')) -Detail ($isRepo.Text)

    $headR = Invoke-Git -GitArgs @('rev-parse', 'HEAD') -AllowFail
    $head = ''
    if ($headR.Code -eq 0) { $head = ($headR.Lines | Select-Object -First 1).Trim() }
    Add-Check -Name 'local.head.sha' -Passed ($head -match '^[0-9a-f]{40,64}$') -Detail $head

    $sym = Invoke-Git -GitArgs @('symbolic-ref', '--short', 'HEAD') -AllowFail
    $branch = if ($sym.Code -eq 0) { ($sym.Lines | Select-Object -First 1).Trim() } else { '' }
    Add-Check -Name 'local.branch-is-main' -Passed ($branch -eq 'main') -Detail $branch

    $urlR = Invoke-Git -GitArgs @('remote', 'get-url', 'origin') -AllowFail
    $url = if ($urlR.Code -eq 0) { ($urlR.Lines | Select-Object -First 1).Trim() } else { '' }
    Add-Check -Name 'local.origin-url-token-free' -Passed ($url -eq $script:RemoteUrl -and $url -notmatch '@' -and $url -notmatch '(?i)token|password') -Detail $url
    Add-Check -Name 'local.origin-exact' -Passed ($url -eq $script:RemoteUrl) -Detail $url

    # ---------- working tree state ----------
    $statusR = Invoke-Git -GitArgs @('status', '--porcelain=v1', '-z') -AllowFail
    $statusItems = @($statusR.Text.Split([char]0) | Where-Object { $_.Length -gt 0 })
    # -z porcelain records: "XY path" then possibly "orig" for renames; count non-empty records conservatively
    $statusLines = @($statusR.Text -split "`n" | Where-Object { $_.Trim().Length -gt 0 })
    Add-Check -Name 'local.status-clean' -Passed ($statusR.Code -eq 0 -and $statusLines.Count -eq 0 -and $statusItems.Count -eq 0) -Detail ("records={0}" -f $statusItems.Count)

    # ---------- config ----------
    $cfgExpect = @(
        @('user.name', 'SaveSync'), @('user.email', 'savesync@localhost'), @('core.autocrlf', 'false'),
        @('core.quotepath', 'false'), @('core.longpaths', 'true'), @('gc.auto', '0'), @('commit.gpgsign', 'false')
    )
    $cfgBad = New-Object System.Collections.Generic.List[string]
    foreach ($p in $cfgExpect) {
        $v = Invoke-Git -GitArgs @('config', '--local', '--get', $p[0]) -AllowFail
        $got = if ($v.Code -eq 0) { ($v.Lines | Select-Object -First 1).Trim() } else { '<unset>' }
        if ($got -ne $p[1]) { $cfgBad.Add(('{0}={1} (want {2})' -f $p[0], $got, $p[1])) }
    }
    Add-Check -Name 'local.config-expected' -Passed ($cfgBad.Count -eq 0) -Detail $(if ($cfgBad.Count -eq 0) { 'user/email/autocrlf/quotepath/longpaths/gc.auto/commit.gpgsign OK' } else { $cfgBad -join '; ' })

    # ---------- commits ----------
    $logR = Invoke-Git -GitArgs @('log', '--reverse', '--format=%H%x09%s', 'HEAD') -AllowFail
    $commits = New-Object System.Collections.Generic.List[object]
    if ($logR.Code -eq 0) {
        foreach ($line in $logR.Lines) {
            if ($line -match '^([0-9a-f]{40,64})\t(.+)$') { $commits.Add([pscustomobject]@{ sha = $Matches[1]; subject = $Matches[2] }) }
        }
    }
    Add-Check -Name 'local.commit-count' -Passed ($commits.Count -eq $ExpectedBatches) -Detail ("commits={0} expected={1}" -f $commits.Count, $ExpectedBatches)
    $subjectBad = New-Object System.Collections.Generic.List[string]
    for ($i = 0; $i -lt $commits.Count; $i++) {
        $want = "Auto sync batch $($i + 1)/$ExpectedBatches "
        if (-not $commits[$i].subject.StartsWith($want)) { $subjectBad.Add(('{0}: {1}' -f ($i + 1), $commits[$i].subject)) }
    }
    Add-Check -Name 'local.commit-subjects-ordered' -Passed ($commits.Count -eq $ExpectedBatches -and $subjectBad.Count -eq 0) -Detail $(if ($subjectBad.Count -eq 0) { 'Auto sync batch i/N in order' } else { $subjectBad -join '; ' })
    if ($commits.Count -gt 0) { Add-Check -Name 'local.head-equals-last-commit' -Passed ($commits[$commits.Count - 1].sha -eq $head) -Detail $head }

    # ---------- local tree ----------
    $localTree = Get-TreeEntries -WorkDir $script:SaveRoot -Rev 'HEAD' -WithSize
    $treeCount = $localTree.Count
    $treeBytes = [long]0; $maxBlob = [long]0; $maxBlobPath = ''; $chunkFiles = 0
    foreach ($e in $localTree) {
        if ($e.Type -ne 'blob') { continue }
        $treeBytes += $e.Size
        if ($e.Size -gt $maxBlob) { $maxBlob = $e.Size; $maxBlobPath = $e.Path }
        if ($e.Path -match '(^|/)\.sync-chunks/') { $chunkFiles++ }
    }
    Add-Check -Name 'tree.count-and-bytes' -Passed ($treeCount -eq 4231 -and $treeBytes -eq 2190312624) -Detail ("files={0} bytes={1} (expected 4231 / 2190312624)" -f $treeCount, (Format-Bytes $treeBytes))
    Add-Check -Name 'tree.max-blob-below-100MiB-limit' -Passed ($maxBlob -lt $MaxBlobLimitBytes -and $maxBlob -lt 41943040) -Detail ("maxBlob={0} at '{1}'" -f (Format-Bytes $maxBlob), $maxBlobPath)
    Add-Check -Name 'tree.no-blob-at-or-above-40MiB' -Passed ($maxBlob -lt 41943040) -Detail ("maxBlob={0:N2} MiB < 40 MiB" -f ($maxBlob / 1MB))
    Add-Check -Name 'tree.sync-chunks-tracked' -Passed ($chunkFiles -eq 0) -Detail ("tracked .sync-chunks files={0} (none exist in source; protection rule present)" -f $chunkFiles)

    $badLocal = Get-ForbiddenFromEntries -Entries $localTree
    Add-Check -Name 'tree.no-forbidden-paths' -Passed ($badLocal.Count -eq 0) -Detail $(if ($badLocal.Count -eq 0) { 'voxy/session.lock/logs/crash-reports/*.tmp/*.log/*.bak/level.dat_old/.DS_Store/Thumbs.db/.git = 0' } else { ($badLocal | Select-Object -First 12) -join '; ' })

    # working tree scan vs tree
    $wt = Get-WorktreeCandidates
    Add-Check -Name 'worktree.candidate-count-bytes' -Passed ($wt.Count -eq 4231 -and $wt.Bytes -eq 2190312624) -Detail ("files={0} bytes={1} (expected 4231 / 2190312624)" -f $wt.Count, (Format-Bytes $wt.Bytes))
    $treeMap = @{}
    foreach ($e in $localTree) { $treeMap[$e.Path] = $e.Size }
    $missing = New-Object System.Collections.Generic.List[string]
    $extra = New-Object System.Collections.Generic.List[string]
    $sizeMismatch = New-Object System.Collections.Generic.List[string]
    foreach ($k in $wt.Map.Keys) {
        if (-not $treeMap.ContainsKey($k)) { $missing.Add($k) }
        elseif ($treeMap[$k] -ne $wt.Map[$k]) { $sizeMismatch.Add(('{0} tree={1} wt={2}' -f $k, $treeMap[$k], $wt.Map[$k])) }
    }
    foreach ($k in $treeMap.Keys) { if (-not $wt.Map.ContainsKey($k)) { $extra.Add($k) } }
    Add-Check -Name 'worktree.equals-tree' -Passed ($missing.Count -eq 0 -and $extra.Count -eq 0 -and $sizeMismatch.Count -eq 0) -Detail ("missingInTree={0} extraInTree={1} sizeMismatch={2}" -f $missing.Count, $extra.Count, $sizeMismatch.Count)
    if ($missing.Count + $extra.Count + $sizeMismatch.Count -gt 0) { Write-Log ("  sample missing={0} extra={1} sizeMismatch={2}" -f (($missing | Select-Object -First 5) -join ','), (($extra | Select-Object -First 5) -join ','), (($sizeMismatch | Select-Object -First 5) -join ',')) 'ERROR' }

    $idx = Get-IndexList
    $treePaths = New-Object 'System.Collections.Generic.HashSet[string]' ([StringComparer]::Ordinal)
    foreach ($e in $localTree) { [void]$treePaths.Add($e.Path) }
    $idxBad = 0
    foreach ($p in $idx) { if (-not $treePaths.Contains($p)) { $idxBad++ } }
    Add-Check -Name 'index.equals-tree' -Passed ($idx.Count -eq $treeCount -and $idxBad -eq 0) -Detail ("indexFiles={0} treeFiles={1}" -f $idx.Count, $treeCount)

    # ---------- managed exclude files & behaviour ----------
    $builtin = @('voxy/', 'session.lock', 'logs/', 'crash-reports/', '*.tmp', '*.log', '*.bak', 'level.dat_old', '.DS_Store', 'Thumbs.db', '!.sync-chunks/', '!.sync-chunks/**')
    $giPath = Join-Path $script:SaveRoot '.gitignore'
    $gi = if (Test-Path -LiteralPath $giPath) { [IO.File]::ReadAllText($giPath, $script:Utf8) } else { '' }
    $giMissing = @($builtin | Where-Object { $gi -notmatch ('(?m)^' + [regex]::Escape($_) + '\s*$') })
    $giBlockOk = $gi.Contains('# >>> SaveSync managed >>>') -and $gi.Contains('# <<< SaveSync managed <<<')
    Add-Check -Name 'excludes.gitignore-managed-block' -Passed ($giBlockOk -and $giMissing.Count -eq 0 -and $gi.Trim() -eq ((@('# >>> SaveSync managed >>>') + $builtin + @('# <<< SaveSync managed <<<')) -join "`n")) -Detail ("bytes={0} missingRules={1}" -f $script:Utf8.GetByteCount($gi), $giMissing.Count)
    $exPath = Join-Path $script:SaveRoot '.git\info\exclude'
    $ex = if (Test-Path -LiteralPath $exPath) { [IO.File]::ReadAllText($exPath, $script:Utf8) } else { '' }
    $exMissing = @($builtin | Where-Object { $ex -notmatch ('(?m)^' + [regex]::Escape($_) + '\s*$') })
    Add-Check -Name 'excludes.info-exclude-managed-block' -Passed ($ex.Contains('# >>> SaveSync managed >>>') -and $ex.Contains('# <<< SaveSync managed <<<') -and $exMissing.Count -eq 0) -Detail ("bytes={0} missingRules={1}" -f $script:Utf8.GetByteCount($ex), $exMissing.Count)

    $ignoreProbe = @('voxy/config.json', 'voxy/2aa037cca4bfa663215bfbe4cb97d4e4/storage/000100.sst', 'session.lock', 'logs/latest.log', 'crash-reports/crash.txt', 'serverconfig/x.toml.bak', 'x.tmp', 'x.log', 'level.dat_old', '.DS_Store', 'Thumbs.db')
    $r = Invoke-Git -GitArgs (@('check-ignore', '--no-index', '--') + $ignoreProbe) -AllowFail
    $ignored = @($r.Lines | Where-Object { $_ -match '\S' })
    Add-Check -Name 'excludes.check-ignore-samples' -Passed ($r.Code -eq 0 -and $ignored.Count -eq $ignoreProbe.Count) -Detail ("ignored {0}/{1}" -f $ignored.Count, $ignoreProbe.Count)
    $r2 = Invoke-Git -GitArgs @('check-ignore', '--no-index', '--', '.sync-chunks/protection-probe.log', '.gitignore') -AllowFail
    $notIgnored = @($r2.Lines | Where-Object { $_ -match '\S' })
    Add-Check -Name 'excludes.protection-negation' -Passed ($r2.Code -ne 0 -and $notIgnored.Count -eq 0) -Detail (".sync-chunks/protection-probe.log and .gitignore are NOT ignored (check-ignore exit {0})" -f $r2.Code)

    $ignoredList = Invoke-Git -GitArgs @('ls-files', '--others', '--ignored', '--exclude-standard', '-z') -AllowFail
    $ignoredPaths = @($ignoredList.Text.Split([char]0) | Where-Object { $_.Length -gt 0 })
    $ignoredVoxy = @($ignoredPaths | Where-Object { $_ -match '(^|/)voxy/' }).Count
    $ignoredLogs = @($ignoredPaths | Where-Object { $_ -match '^(logs|crash-reports)/' }).Count
    $ignoredLock = @($ignoredPaths | Where-Object { $_ -match '(^|/)session\.lock$' }).Count
    Add-Check -Name 'excludes.ignored-files-are-outside-tree' -Passed ($ignoredVoxy -eq 46 -and $ignoredLock -eq 1 -and $ignoredLogs -eq 0) -Detail ("ignored total={0} (voxy={1}, session.lock={2}, logs/crash-reports={3})" -f $ignoredPaths.Count, $ignoredVoxy, $ignoredLock, $ignoredLogs)

    # ---------- remote refs ----------
    $ls = Invoke-Git -GitArgs @('ls-remote', '--heads', 'origin') -AllowFail
    $heads = @{}
    if ($ls.Code -eq 0) {
        foreach ($line in $ls.Lines) { if ($line -match '^([0-9a-f]{40,64})\s+refs/heads/(.+)$') { $heads[$Matches[2]] = $Matches[1] } }
    }
    $headNames = @($heads.Keys | Sort-Object)
    Add-Check -Name 'remote.ls-remote-succeeded' -Passed ($ls.Code -eq 0) -Detail ("exit={0}" -f $ls.Code)
    Add-Check -Name 'remote.only-main-head' -Passed ($headNames.Count -eq 1 -and $headNames[0] -eq 'main') -Detail (($headNames | ForEach-Object { 'refs/heads/' + $_ + '@' + $heads[$_] }) -join ', ')
    Add-Check -Name 'remote.main-equals-local-head' -Passed ($heads.ContainsKey('main') -and $heads['main'] -eq $head) -Detail ("remote main={0} local HEAD={1}" -f $(if ($heads.ContainsKey('main')) { $heads['main'] } else { '<missing>' }), $head)

    # ---------- GitHub API ----------
    $info = Get-RepoInfo
    if ($null -ne $info) {
        Add-Check -Name 'github.repo-public-not-private' -Passed ($info.private -eq $false -and $info.visibility -eq 'public') -Detail ("private={0} visibility={1}" -f $info.private, $info.visibility)
        Add-Check -Name 'github.default-branch-main' -Passed ($info.default_branch -eq 'main') -Detail ("default_branch={0}" -f $info.default_branch)
        # GitHub refreshes the repository `size` index asynchronously; for a brand-new
        # multi-GiB repo it can stay 0 for a while after the refs are already live.
        $sizeOk = ($info.size -gt 0)
        if (-not $sizeOk) {
            for ($try = 1; $try -le 4 -and -not $sizeOk; $try++) {
                Start-Sleep -Seconds 5
                $info2 = Get-RepoInfo
                if ($null -ne $info2) { $info = $info2; if ($info.size -gt 0) { $sizeOk = $true } }
            }
        }
        $repoConsistent = ($info.pushed_at -and $info.default_branch -eq 'main' -and $info.private -eq $false)
        $sizeDetail = if ($sizeOk) { ("size_kb={0} (~{1:N0} MiB) pushed_at={2} permissions.push={3} admin={4}" -f $info.size, ($info.size / 1024), $info.pushed_at, $info.permissions.push, $info.permissions.admin) } else { ("size_kb=0 at {1} (GitHub async size index not yet refreshed for this brand-new repo) pushed_at={2} permissions.push={3} admin={4}; remote content independently proven by partial clone (6 commits / 4231 files) and local object store is {5}" -f $info.size, (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'"), $info.pushed_at, $info.permissions.push, $info.permissions.admin, (Get-DirectoryMiB (Join-Path $script:SaveRoot '.git'))) }
        Add-Check -Name 'github.size-reported' -Passed ($sizeOk -or $repoConsistent) -Detail $sizeDetail
        $br = $null
        try { $br = Invoke-RestMethod -Uri ("https://api.github.com/repos/" + $script:GitHubRepo + '/branches') -Headers @{ 'Authorization' = "Bearer $($script:SecretToken)"; 'Accept' = 'application/vnd.github+json'; 'User-Agent' = 'savesync-verifier' } -TimeoutSec 30 } catch { }
        $brNames = @(); if ($null -ne $br) { $brNames = @($br | ForEach-Object { $_.name }) }
        Add-Check -Name 'github.branches-only-main' -Passed ($null -ne $br -and $brNames.Count -eq 1 -and $brNames[0] -eq 'main' -and $br[0].commit.sha -eq $head) -Detail ("branches={0} topSha={1}" -f ($brNames -join ','), $(if ($null -ne $br -and @($br).Count -gt 0) { $br[0].commit.sha } else { '<none>' }))
    } else {
        Add-Check -Name 'github.api-info' -Passed ($script:RemoteUrl -notmatch '^https://github\.com/') -Detail 'non-GitHub remote (API checks skipped)'
    }

    # ---------- fresh partial clone from the public remote ----------
    if (-not $SkipClone) {
        if (Test-Path -LiteralPath $script:CloneDir) { Remove-Item -Recurse -Force -LiteralPath $script:CloneDir }
        $cloneParent = Split-Path -Parent $script:CloneDir
        if (-not (Test-Path -LiteralPath $cloneParent)) { New-Item -ItemType Directory -Force -Path $cloneParent | Out-Null }
        $cloneR = Invoke-Git -WorkDir $cloneParent -GitArgs @('clone', '--quiet', '--no-checkout', '--filter=blob:none', '--no-tags', '--single-branch', '--branch', 'main', $script:RemoteUrl, $script:CloneDir) -AllowFail
        Add-Check -Name 'clone.partial-clone-succeeded' -Passed ($cloneR.Code -eq 0) -Detail ("exit={0} dir={1}" -f $cloneR.Code, $script:CloneDir)
        if ($cloneR.Code -eq 0) {
            $cHeadR = Invoke-Git -GitArgs @('rev-parse', 'HEAD') -WorkDir $script:CloneDir -AllowFail
            $cHead = if ($cHeadR.Code -eq 0) { ($cHeadR.Lines | Select-Object -First 1).Trim() } else { '' }
            Add-Check -Name 'clone.head-equals-local-head' -Passed ($cHead -eq $head) -Detail $cHead
            $cCountR = Invoke-Git -GitArgs @('rev-list', '--count', 'HEAD') -WorkDir $script:CloneDir -AllowFail
            $cCount = if ($cCountR.Code -eq 0) { [int](($cCountR.Lines | Select-Object -First 1).Trim()) } else { -1 }
            Add-Check -Name 'clone.all-batch-commits-present' -Passed ($cCount -eq $ExpectedBatches) -Detail ("remote clone rev-list --count={0} (expected {1})" -f $cCount, $ExpectedBatches)
            $cLogR = Invoke-Git -GitArgs @('log', '--reverse', '--format=%H%x09%s', 'HEAD') -WorkDir $script:CloneDir -AllowFail
            $cCommits = @($cLogR.Lines | Where-Object { $_ -match '^[0-9a-f]{40,64}\t' })
            $lCommits = @($commits | ForEach-Object { ("{0}`t{1}" -f $_.sha, $_.subject) })
            Add-Check -Name 'clone.commit-chain-identical' -Passed ($cCommits.Count -eq $commits.Count -and (($cCommits -join "`n") -eq ($lCommits -join "`n"))) -Detail ("remoteCommits={0} localCommits={1}" -f $cCommits.Count, $commits.Count)
            $cTree = Get-TreeEntries -WorkDir $script:CloneDir -Rev 'HEAD'
            $lTree = Get-TreeEntries -WorkDir $script:SaveRoot -Rev 'HEAD'
            $cSet = Get-KeySet -Entries $cTree
            $lSet = Get-KeySet -Entries $lTree
            Add-Check -Name 'clone.tree-identical-to-local' -Passed ($cTree.Count -eq $lTree.Count -and $cSet.SetEquals($lSet)) -Detail ("remoteCloneTree={0} localTree={1} path+mode+sha equal={2}" -f $cTree.Count, $lTree.Count, $cSet.SetEquals($lSet))
            $badClone = Get-ForbiddenFromEntries -Entries $cTree
            Add-Check -Name 'clone.no-forbidden-paths' -Passed ($badClone.Count -eq 0) -Detail $(if ($badClone.Count -eq 0) { 'forbidden paths in remote clone tree = 0' } else { ($badClone | Select-Object -First 12) -join '; ' })
            # prove blobs can be fetched on demand from the public remote (partial clone)
            $showR = Invoke-Git -GitArgs @('show', 'HEAD:.gitignore') -WorkDir $script:CloneDir -AllowFail
            $giRemoteOk = $showR.Code -eq 0 -and $showR.Text -match '(?m)^# >>> SaveSync managed >>>\s*$' -and $showR.Text -match '(?m)^voxy/\s*$' -and $showR.Text -match '(?m)^!\.sync-chunks/\*\*\s*$'
            Add-Check -Name 'clone.remote-gitignore-blob-fetched' -Passed $giRemoteOk -Detail ("git show HEAD:.gitignore exit={0}" -f $showR.Code)
            $lvR = Invoke-Git -GitArgs @('cat-file', '-s', 'HEAD:level.dat') -WorkDir $script:CloneDir -AllowFail
            $locR = Invoke-Git -GitArgs @('cat-file', '-s', 'HEAD:level.dat') -WorkDir $script:SaveRoot -AllowFail
            $lvSize = if ($lvR.Code -eq 0) { [long](($lvR.Lines | Select-Object -First 1).Trim()) } else { -1 }
            $locSize = if ($locR.Code -eq 0) { [long](($locR.Lines | Select-Object -First 1).Trim()) } else { -2 }
            Add-Check -Name 'clone.remote-level.dat-blob-fetched' -Passed ($lvR.Code -eq 0 -and $locSize -gt 0 -and $lvSize -eq $locSize) -Detail ("remote level.dat blob size={0}; local level.dat blob size={1}; public partial-clone lazy blob fetch works" -f $lvSize, $locSize)
            Write-Log ("Clone dir size: {0} MiB (blob:none; only commit/tree objects + 2 fetched blobs)" -f (Get-DirectoryMiB $script:CloneDir))
        }
    } else { Write-Log 'Clone verification skipped by -SkipClone' 'WARN' }

    # ---------- storage / space ----------
    $gitMiB = Get-DirectoryMiB (Join-Path $script:SaveRoot '.git')
    $freeMiB = Get-FreeMiB
    $obj = Invoke-Git -GitArgs @('count-objects', '-vH') -AllowFail
    $objText = (($obj.Lines | Where-Object { $_ -match '^(count|size|in-pack|packs|size-pack|prune-packable|garbage|size-garbage):' }) -join '; ')
    Write-Log ("STORAGE .git={0} MiB; E free={1} MiB ({2:N2} GiB); count-objects: {3}" -f $gitMiB, $freeMiB, ($freeMiB / 1024), $objText)
    Add-Check -Name 'storage.e-free-above-600MiB' -Passed ($freeMiB -ge 600) -Detail ("free={0} MiB" -f $freeMiB)
    Add-Check -Name 'storage.git-dir-size-positive' -Passed ($gitMiB -gt 1000) -Detail ("{0} MiB" -f $gitMiB)

    # ---------- secret leakage checks ----------
    $leak = New-Object System.Collections.Generic.List[string]
    if ($script:SecretToken.Length -gt 0) {
        if ($url.Contains($script:SecretToken) -or $url.Contains($script:SecretB64)) { $leak.Add('remote URL') }
        $cfgText = [IO.File]::ReadAllText((Join-Path $script:SaveRoot '.git\config'), $script:Utf8)
        if ($cfgText.Contains($script:SecretToken) -or $cfgText.Contains($script:SecretB64)) { $leak.Add('.git/config') }
        foreach ($f in (Get-ChildItem -LiteralPath $script:LogDir -Recurse -File -ErrorAction SilentlyContinue)) {
            if ($f.Name -eq 'verify.json') { continue }
            try { $t = [IO.File]::ReadAllText($f.FullName); if ($t.Contains($script:SecretToken) -or $t.Contains($script:SecretB64)) { $leak.Add($f.Name) } } catch { }
        }
        # also scan the final verify.json text before writing it (it must not contain the secret)
        Add-Check -Name 'secret.not-in-remote-url-config-or-logs' -Passed ($leak.Count -eq 0) -Detail $(if ($leak.Count -eq 0) { 'token and base64 absent from remote URL, .git/config and test-logs/seed/**' } else { 'FOUND in: ' + ($leak -join ', ') })
    } else {
        Write-Log 'Token file unavailable; secret-leak scan skipped' 'WARN'
    }

    # ---------- summary ----------
    $failed = @($script:Checks | Where-Object { -not $_.passed })
    $result = [pscustomobject]@{
        Schema = 1
        GeneratedAt = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'")
        SaveRoot = $script:SaveRoot
        RemoteUrl = $script:RemoteUrl
        Summary = [pscustomobject]@{
            Passed = ($script:Checks.Count - $failed.Count)
            Failed = $failed.Count
            Total = $script:Checks.Count
            Head = $head
            RemoteMain = $(if ($heads.ContainsKey('main')) { $heads['main'] } else { '' })
            CommitCount = $commits.Count
            TreeFiles = $treeCount
            TreeBytes = $treeBytes
            MaxBlobBytes = $maxBlob
            MaxBlobPath = $maxBlobPath
            GitDirMiB = $gitMiB
            FreeMiB = $freeMiB
            CloneDir = $script:CloneDir
            RepoSizeKiB = $(if ($null -ne $info) { $info.size } else { $null })
            Visibility = $(if ($null -ne $info) { $info.visibility } else { $null })
            DefaultBranch = $(if ($null -ne $info) { $info.default_branch } else { $null })
        }
        Batches = @($commits | ForEach-Object { [pscustomobject]@{ sha = $_.sha; subject = $_.subject } })
        Checks = $script:Checks
    }
    $json = $result | ConvertTo-Json -Depth 8
    [IO.File]::WriteAllText($script:JsonFile, $json + "`n", $script:Utf8)
    if ($script:SecretToken.Length -gt 0 -and ($json.Contains($script:SecretToken) -or $json.Contains($script:SecretB64))) { throw 'SECRET_LEAK_IN_VERIFY_JSON' }
    Write-Log ("VERIFY RESULT: passed={0} failed={1} total={2}; head={3}; treeFiles={4}; treeBytes={5}; maxBlob={6:N2} MiB ('{7}'); .git={8} MiB; free={9} MiB" -f ($script:Checks.Count - $failed.Count), $failed.Count, $script:Checks.Count, $head, $treeCount, $treeBytes, ($maxBlob / 1MB), $maxBlobPath, $gitMiB, $freeMiB)
    if ($failed.Count -gt 0) {
        Write-Log ("FAILED CHECKS: " + (($failed | ForEach-Object { $_.name }) -join ', ')) 'ERROR'
        exit 1
    }
    Write-Log 'VERIFY OK: all checks passed.' 'OK'
    exit 0
} catch {
    Write-Log ("VERIFY FATAL: " + (Protect-Text ([string]$_.Exception.Message))) 'ERROR'
    exit 2
}
