#requires -Version 5.1
<#
.SYNOPSIS
  Cleanup helper for the Structure-1 "archive-e2e" test branch / test release / temp refs.

.DESCRIPTION
  Default mode is a DRY RUN (lists what would be deleted, changes nothing).
  Pass -Execute to actually delete. It NEVER deletes main, never force-pushes,
  and refuses to run if remote main has moved away from the recorded expected SHA.

  Deletion scope:
    * test release(s) + tag(s) explicitly listed via -ReleaseTags (or recorded in
      archive-e2e-state.json / auto-detected test-looking releases whose target is
      not the expected main commit)
    * leftover refs under refs/savesync-archive/*
    * the dedicated test branch refs/heads/archive-e2e (must not be main)
  Verification only (no mutation): E copy and D formal save must be clean on main at
  the expected SHA. The -test instance cleanup (saves, backups, state, config, token)
  is owned by e2e-h and is only listed in the report.

  The token is read from TokenFile into process memory only and passed to child git
  via GIT_CONFIG_* env (never argv / logs / remote URL); output is redacted.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\archive-reopen-platform\Clear-ArchiveE2E.ps1 -ReleaseTags '0-<C>-SaveSync-<time>'
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\archive-reopen-platform\Clear-ArchiveE2E.ps1 -ReleaseTags '0-<C>-SaveSync-<time>' -Execute
#>
[CmdletBinding()]
param(
    [string]$RemoteUrl = 'https://github.com/Mr-J-D-J/Structure-1.git',
    [string]$TokenFile = 'E:\save-sync-mod-secrets\github-token.txt',
    [string]$RepoRoot = '',
    [string]$LogDir = '',
    [string]$GitHubRepo = 'Mr-J-D-J/Structure-1',
    [string]$TestBranch = 'archive-e2e',
    [string[]]$ReleaseTags = @(),
    [string]$ExpectedMainSha = '',
    [string]$SaveRootE = 'E:\save-sync-save-copy\联机',
    [string]$SaveRootD = 'D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机',
    [string]$BuildDir = 'D:\save-sync-archive-e2e-build',
    [switch]$RemoveBuildDir,
    [switch]$SkipBranch,
    [switch]$SkipArchiveRefs,
    [switch]$Execute
)

$ErrorActionPreference = 'Continue'
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false) } catch { }
$script:Utf8 = New-Object System.Text.UTF8Encoding($false)
$script:SecretToken = ''
$script:SecretB64 = ''
$script:LogLines = New-Object System.Collections.Generic.List[string]
if ([string]::IsNullOrEmpty($RepoRoot)) { $RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot) }
if ([string]::IsNullOrEmpty($LogDir)) { $LogDir = Join-Path $RepoRoot 'test-logs\archive-reopen\platform' }
New-Item -ItemType Directory -Force -Path $LogDir | Out-Null
$script:LogFile = Join-Path $LogDir 'cleanup.log'
$script:StateFile = Join-Path $LogDir 'archive-e2e-state.json'
$script:EvidenceFile = Join-Path $LogDir 'cleanup-evidence.json'
$script:Mode = 'DRY-RUN'
if ($Execute) { $script:Mode = 'EXECUTE' }

function Protect-Text {
    param([string]$Text)
    if ($null -eq $Text) { return '' }
    $r = $Text
    if ($script:SecretToken.Length -gt 0) { $r = $r.Replace($script:SecretToken, '<redacted>') }
    if ($script:SecretB64.Length -gt 0) { $r = $r.Replace($script:SecretB64, '<redacted>') }
    return ($r -replace '(?i)(authorization:\s*(?:basic|bearer)\s+)\S+', '$1<redacted>')
}
function Say {
    param([string]$Message, [string]$Level = 'INFO')
    $line = '[{0}] [{1}] [{2}] {3}' -f (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'"), $script:Mode, $Level, (Protect-Text $Message)
    $script:LogLines.Add($line)
    [Console]::Out.WriteLine($line)
}
function Load-Secret {
    if (-not (Test-Path -LiteralPath $TokenFile -PathType Leaf)) { throw "token file not found: $TokenFile" }
    $raw = [IO.File]::ReadAllBytes($TokenFile)
    $txt = $script:Utf8.GetString($raw).Trim([char]0xFEFF, [char]0x20, [char]0x09, [char]0x0D, [char]0x0A)
    if ($txt.Length -lt 20 -or $txt -notmatch '^[\x21-\x7E]+$') { throw 'token file format unexpected' }
    $script:SecretToken = $txt
    $script:SecretB64 = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("x-access-token:$txt"))
    $env:GIT_CONFIG_COUNT = '1'
    $env:GIT_CONFIG_KEY_0 = 'http.https://github.com/.extraHeader'
    $env:GIT_CONFIG_VALUE_0 = "AUTHORIZATION: basic $($script:SecretB64)"
    $env:GIT_TERMINAL_PROMPT = '0'
    $env:GCM_INTERACTIVE = 'never'
    $env:LC_ALL = 'C'
    Say ("token loaded from file into process memory/env only (len={0}); never printed" -f $txt.Length)
}
function Invoke-Api {
    param([string]$Method = 'Get', [string]$Path = '', [object]$Body = $null, [switch]$Allow404)
    $headers = @{ 'Authorization' = "Bearer $($script:SecretToken)"; 'Accept' = 'application/vnd.github+json'; 'X-GitHub-Api-Version' = '2022-11-28'; 'User-Agent' = 'savesync-archive-cleanup' }
    try {
        if ($null -ne $Body) {
            $json = $Body | ConvertTo-Json -Depth 5 -Compress
            return Invoke-RestMethod -Method $Method -Uri ('https://api.github.com' + $Path) -Headers $headers -Body $json -ContentType 'application/json; charset=utf-8' -TimeoutSec 45
        }
        return Invoke-RestMethod -Method $Method -Uri ('https://api.github.com' + $Path) -Headers $headers -TimeoutSec 45
    } catch {
        $status = 0
        try { if ($_.Exception.Response) { $status = [int]$_.Exception.Response.StatusCode } } catch { }
        if ($Allow404 -and $status -eq 404) { return $null }
        Say ("GitHub API {0} {1} failed: status={2} msg={3}" -f $Method, $Path, $status, (Protect-Text ([string]$_.Exception.Message))) 'WARN'
        return $null
    }
}
function Invoke-Git {
    param([string[]]$GitArgs, [string]$WorkDir = '', [switch]$AllowFail, [switch]$Quiet)
    if ([string]::IsNullOrEmpty($WorkDir)) { $WorkDir = $RepoRoot }
    $lines = @(& git -C $WorkDir -c credential.helper= @GitArgs 2>&1 | ForEach-Object { Protect-Text ([string]$_) })
    $code = $LASTEXITCODE
    if ($code -ne 0 -and -not $AllowFail -and -not $Quiet) { Say ("git {0} -> exit {1}: {2}" -f ($GitArgs -join ' '), $code, (($lines | Select-Object -First 6) -join ' | ')) 'WARN' }
    if ($code -ne 0 -and -not $AllowFail) { throw ("git {0} failed (exit {1}): {2}" -f ($GitArgs -join ' '), $code, (($lines | Select-Object -First 8) -join ' | ')) }
    return [pscustomobject]@{ Code = $code; Lines = $lines; Text = ($lines -join "`n") }
}
function Get-Heads {
    # Always use the explicit RemoteUrl (never the mod repo's `origin`, which points at save-sync-mod!).
    $r = Invoke-Git -GitArgs @('ls-remote', '--heads', $RemoteUrl)
    $map = [ordered]@{}
    foreach ($l in $r.Lines) { if ($l -match '^([0-9a-f]{40,64})\s+refs/heads/(.+)$') { $map[$Matches[2]] = $Matches[1] } }
    return $map
}
function Get-RemoteRefs {
    param([string]$Prefix)
    $r = Invoke-Git -GitArgs @('ls-remote', $RemoteUrl)
    $out = New-Object System.Collections.Generic.List[string]
    foreach ($l in $r.Lines) {
        if ($l -match '^([0-9a-f]{40,64})\s+(.+)$') {
            $sha = $Matches[1]; $ref = $Matches[2]
            if ($ref.StartsWith($Prefix)) { $out.Add($ref) }
        }
    }
    return , $out
}

try {
    if (Test-Path -LiteralPath $script:LogFile) { [IO.File]::WriteAllText($script:LogFile, '', $script:Utf8) }
    Say ("Clear-ArchiveE2E start repo={0} branch={1}" -f $GitHubRepo, $TestBranch)
    if ($TestBranch -eq 'main' -or $TestBranch -eq 'master') { throw 'refusing: TestBranch must not be main/master' }
    # ---- state file (written by the platform seeder when archive-e2e was created) ----
    $state = $null
    if (Test-Path -LiteralPath $script:StateFile) {
        try { $state = [IO.File]::ReadAllText($script:StateFile, $script:Utf8) | ConvertFrom-Json } catch { $state = $null }
    }
    if ([string]::IsNullOrEmpty($ExpectedMainSha) -and $null -ne $state -and $state.mainSha) { $ExpectedMainSha = [string]$state.mainSha }
    if ([string]::IsNullOrEmpty($ExpectedMainSha)) { throw 'ExpectedMainSha is required (pass -ExpectedMainSha or provide archive-e2e-state.json)' }
    if ($null -ne $state -and $state.testBranch -and $state.testBranch -ne $TestBranch) { Say ("note: state testBranch={0} arg={1}; using arg" -f $state.testBranch, $TestBranch) 'WARN' }
    $tagList = New-Object System.Collections.Generic.List[string]
    foreach ($t in $ReleaseTags) { if ($t) { $tagList.Add([string]$t) } }
    if ($null -ne $state -and $state.releaseTags) { foreach ($t in @($state.releaseTags)) { if ($t -and -not $tagList.Contains([string]$t)) { $tagList.Add([string]$t) } } }

    Load-Secret
    # ---- read-only snapshot: repo, refs, releases, tags ----
    $repoInfo = Invoke-Api -Path ('/repos/' + $GitHubRepo)
    if ($null -eq $repoInfo) { throw 'cannot read repo metadata' }
    $defaultBranch = [string]$repoInfo.default_branch
    Say ("repo: default_branch={0} private={1} visibility={2}" -f $defaultBranch, $repoInfo.private, $repoInfo.visibility)
    if ($defaultBranch -ne 'main') { throw ("refusing: default branch is '{0}', expected main" -f $defaultBranch) }
    $headsBefore = Get-Heads
    if (-not $headsBefore.Contains('main')) { throw 'refs/heads/main not found on remote' }
    $mainBefore = [string]$headsBefore['main']
    Say ("remote main before = {0} (expected {1})" -f $mainBefore, $ExpectedMainSha)
    if ($mainBefore -ne $ExpectedMainSha) {
        throw ("REFUSING: remote main {0} != expected {1}; main moved (e.g. real archive/reopen happened). Do not run test cleanup against a changed main." -f $mainBefore, $ExpectedMainSha)
    }
    $refsBefore = Get-RemoteRefs -Prefix 'refs/savesync-archive/'
    $branchShaBefore = ''
    if ($headsBefore.Contains($TestBranch)) { $branchShaBefore = [string]$headsBefore[$TestBranch] }
    $tmpRel = Invoke-Api -Path ('/repos/' + $GitHubRepo + '/releases?per_page=100')
    $allReleasesBefore = @(); if ($null -ne $tmpRel) { $allReleasesBefore = @($tmpRel | Where-Object { $null -ne $_ }) }
    Say ("heads before: " + (($headsBefore.Keys | ForEach-Object { 'refs/heads/' + $_ + '@' + $headsBefore[$_] }) -join ', '))
    Say ("leftover refs/savesync-archive/* before: {0} [{1}]" -f $refsBefore.Count, ($refsBefore -join ', '))
    Say ("releases before: {0} [{1}]" -f $allReleasesBefore.Count, (($allReleasesBefore | ForEach-Object { $_.tag_name }) -join ', '))
    $tmpTags = Invoke-Api -Path ('/repos/' + $GitHubRepo + '/tags?per_page=100')
    $allTags = @(); if ($null -ne $tmpTags) { $allTags = @($tmpTags | Where-Object { $null -ne $_ }) }
    Say ("tags before: {0} [{1}]" -f $allTags.Count, (($allTags | ForEach-Object { $_.name }) -join ', '))

    # ---- determine test tags/releases to delete ----
    $testTagRegex = '^(test-|0-[0-9a-f]{40}-SaveSync-)'
    $targetTags = New-Object System.Collections.Generic.List[string]
    foreach ($t in $tagList) {
        if (-not ($t -match $testTagRegex)) { throw ("refusing tag '{0}': does not look like a test/archive tag ({1})" -f $t, $testTagRegex) }
        if ($t -eq 'main') { throw 'refusing tag main' }
        if (-not $targetTags.Contains($t)) { $targetTags.Add($t) }
    }
    # auto-detect only if no explicit tags: releases that look like test releases and whose target != expected main
    $autoCandidates = New-Object System.Collections.Generic.List[object]
    foreach ($rel in $allReleasesBefore) {
        $tn = [string]$rel.tag_name
        if ($tn -eq 'main') { continue }
        if ($tn -match $testTagRegex) {
            $tgt = [string]$rel.target_commitish
            if ($tgt -eq $mainBefore) { Say ("SKIP auto-candidate release {0}: target == current main (could be a real archive release)" -f $tn) 'WARN'; continue }
            $autoCandidates.Add($rel)
            if ($targetTags.Count -eq 0) { $targetTags.Add($tn) }
        } else {
            Say ("release not matching test pattern, will NOT delete: {0}" -f $tn) 'WARN'
        }
    }
    if ($targetTags.Count -eq 0) { Say 'no explicit -ReleaseTags and no auto-detected test releases; nothing release-wise to delete' 'WARN' }
    else { Say ("test release tags selected for deletion: {0}" -f ($targetTags -join ', ')) }

    # ---- collect evidence before any deletion ----
    $evidence = [ordered]@{
        CollectedAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss'Z'")
        Mode = $script:Mode
        Repo = $GitHubRepo
        MainBefore = $mainBefore
        ExpectedMain = $ExpectedMainSha
        HeadsBefore = $headsBefore
        ArchiveRefsBefore = @($refsBefore.ToArray())
        ReleasesBefore = @($allReleasesBefore | ForEach-Object { [pscustomobject]@{ id = $_.id; tag_name = $_.tag_name; target_commitish = $_.target_commitish; draft = $_.draft; prerelease = $_.prerelease; created_at = $_.created_at; html_url = $_.html_url; assets = @($_.assets | ForEach-Object { [pscustomobject]@{ name = $_.name; size = $_.size; browser_download_url = $_.browser_download_url } }) } })
        TagsBefore = @($allTags | ForEach-Object { $_.name })
        TestBranchBefore = $branchShaBefore
        ReleaseTagsSelected = @($targetTags.ToArray())
        ReleaseDetails = @()
    }
    foreach ($tn in $targetTags) {
        $rel = Invoke-Api -Path ('/repos/' + $GitHubRepo + '/releases/tags/' + [Uri]::EscapeDataString($tn)) -Allow404
        if ($null -ne $rel) {
            $evidence.ReleaseDetails += [pscustomobject]@{ tag_name = $tn; id = $rel.id; target_commitish = $rel.target_commitish; name = $rel.name; created_at = $rel.created_at; published_at = $rel.published_at; html_url = $rel.html_url; body = $rel.body; assets = @($rel.assets | ForEach-Object { [pscustomobject]@{ name = $_.name; size = $_.size; content_type = $_.content_type; browser_download_url = $_.browser_download_url } }) }
            Say ("release {0}: id={1} target={2} assets=[{3}]" -f $tn, $rel.id, $rel.target_commitish, ((@($rel.assets) | ForEach-Object { '{0} ({1} B)' -f $_.name, $_.size }) -join ', '))
        } else {
            Say ("release for tag {0}: not found (tag may exist without release)" -f $tn) 'WARN'
            $evidence.ReleaseDetails += [pscustomobject]@{ tag_name = $tn; id = $null; note = 'no release found for tag' }
        }
    }

    # ---- what will be deleted ----
    $plan = [ordered]@{
        ReleasesToDelete = @($targetTags.ToArray())
        TagsToDelete = @($targetTags.ToArray())
        ArchiveRefsToDelete = @($(if ($SkipArchiveRefs) { @() } else { $refsBefore.ToArray() }))
        TestBranchToDelete = $(if ($branchShaBefore -and -not $SkipBranch) { 'refs/heads/' + $TestBranch } else { '' })
        SkipBranch = [bool]$SkipBranch
        SkipArchiveRefs = [bool]$SkipArchiveRefs
        RemoveBuildDir = [bool]$RemoveBuildDir
    }
    Say ("PLAN: releases/tags={0}; archiveRefs={1}; testBranch={2}; removeBuildDir={3}" -f (($plan.ReleasesToDelete) -join ','), (($plan.ArchiveRefsToDelete) -join ','), $plan.TestBranchToDelete, $plan.RemoveBuildDir)

    if (-not $Execute) {
        Say 'DRY-RUN only; nothing deleted. Re-run with -Execute to perform the deletions.' 'WARN'
    } else {
        # 1) delete releases (and their tags)
        foreach ($rel in @($evidence.ReleaseDetails)) {
            if ($null -ne $rel.id) {
                $d = Invoke-Api -Method 'Delete' -Path ('/repos/' + $GitHubRepo + '/releases/' + $rel.id)
                Say ("DELETE release id={0} tag={1} -> {2}" -f $rel.id, $rel.tag_name, $(if ($null -ne $d -or $true) { 'requested' } else { 'failed' }))
            }
        }
        # 2) delete tag refs explicitly (release deletion leaves the git tag)
        foreach ($tn in $targetTags) {
            $tagRef = 'refs/tags/' + $tn
            $exists = @((Invoke-Git -GitArgs @('ls-remote', $RemoteUrl, $tagRef) -AllowFail -Quiet).Lines | Where-Object { $_ -match '\S' })
            if ($exists.Count -gt 0) {
                $dr = Invoke-Git -GitArgs @('push', '--porcelain', $RemoteUrl, (':' + $tagRef)) -AllowFail
                Say ("delete tag ref {0} -> exit {1}" -f $tagRef, $dr.Code)
                if ($dr.Code -ne 0) { Say (($dr.Lines | Select-Object -First 4) -join ' | ') 'WARN' }
            } else { Say ("tag ref {0} not present (already gone)" -f $tagRef) }
        }
        # 3) delete leftover archive temp refs (unless -SkipArchiveRefs)
        if ($SkipArchiveRefs) { Say 'skipping archive temp refs deletion (-SkipArchiveRefs)' }
        else {
            foreach ($ref in $refsBefore) {
                $dr = Invoke-Git -GitArgs @('push', '--porcelain', $RemoteUrl, (':' + $ref)) -AllowFail
                Say ("delete temp ref {0} -> exit {1}" -f $ref, $dr.Code)
                if ($dr.Code -ne 0) { Say (($dr.Lines | Select-Object -First 4) -join ' | ') 'WARN' }
            }
        }
        # 4) delete test branch (normal delete; not force) unless -SkipBranch
        if ($SkipBranch) { Say 'skipping test branch deletion (-SkipBranch)' }
        elseif ($branchShaBefore) {
            $dr = Invoke-Git -GitArgs @('push', '--porcelain', $RemoteUrl, '--delete', $TestBranch) -AllowFail
            Say ("delete test branch {0} -> exit {1}" -f $TestBranch, $dr.Code)
            if ($dr.Code -ne 0) { Say (($dr.Lines | Select-Object -First 4) -join ' | ') 'WARN' }
        } else { Say ("test branch {0} not present" -f $TestBranch) }
        # 5) optional build dir removal (D temp only)
        if ($RemoveBuildDir -and (Test-Path -LiteralPath $BuildDir)) {
            $resolved = (Resolve-Path -LiteralPath $BuildDir).Path
            if ($resolved -eq 'D:\save-sync-archive-e2e-build') { Remove-Item -LiteralPath $resolved -Recurse -Force; Say ("removed build dir {0}" -f $resolved) } else { Say ("refusing to remove unexpected build dir {0}" -f $resolved) 'WARN' }
        }
    }

    # ---- verification (read-only) ----
    $headsAfter = Get-Heads
    $refsAfter = Get-RemoteRefs -Prefix 'refs/savesync-archive/'
    $tmpRelAfter = Invoke-Api -Path ('/repos/' + $GitHubRepo + '/releases?per_page=100')
    $releasesAfter = @(); if ($null -ne $tmpRelAfter) { $releasesAfter = @($tmpRelAfter | Where-Object { $null -ne $_ }) }
    $tmpTagsAfter = Invoke-Api -Path ('/repos/' + $GitHubRepo + '/tags?per_page=100')
    $tagsAfter = @(); if ($null -ne $tmpTagsAfter) { $tagsAfter = @($tmpTagsAfter | Where-Object { $null -ne $_ }) }
    $mainAfter = ''
    if ($headsAfter.Contains('main')) { $mainAfter = [string]$headsAfter['main'] }
    Say ("AFTER: heads=[{0}]; main={1}; archiveRefs={2}; releases=[{3}]; tags=[{4}]" -f (($headsAfter.Keys | ForEach-Object { 'refs/heads/' + $_ + '@' + $headsAfter[$_] }) -join ', '), $mainAfter, $refsAfter.Count, (($releasesAfter | ForEach-Object { $_.tag_name }) -join ', '), (($tagsAfter | ForEach-Object { $_.name }) -join ', '))
    $local = @()
    foreach ($pair in @(@('E', $SaveRootE), @('D', $SaveRootD))) {
        $label = $pair[0]; $dir = $pair[1]
        if (Test-Path -LiteralPath (Join-Path $dir '.git')) {
            $h = (Invoke-Git -GitArgs @('rev-parse', 'HEAD') -WorkDir $dir -AllowFail -Quiet).Lines | Select-Object -First 1
            $b = (Invoke-Git -GitArgs @('symbolic-ref', '--short', 'HEAD') -WorkDir $dir -AllowFail -Quiet).Lines | Select-Object -First 1
            $st = @((Invoke-Git -GitArgs @('status', '--porcelain=v1') -WorkDir $dir -AllowFail -Quiet).Lines | Where-Object { $_.Trim().Length -gt 0 })
            $local += [pscustomobject]@{ label = $label; path = $dir; head = ([string]$h).Trim(); branch = ([string]$b).Trim(); statusLines = $st.Count; headIsMain = (([string]$h).Trim() -eq $mainAfter); clean = ($st.Count -eq 0) }
            Say ("local {0}: branch={1} head={2} statusLines={3}" -f $label, (([string]$b).Trim()), (([string]$h).Trim()), $st.Count)
        }
    }
    $ok = $true
    if ($mainAfter -ne $ExpectedMainSha) { $ok = $false; Say ("VERIFY FAIL: main after {0} != expected {1}" -f $mainAfter, $ExpectedMainSha) 'ERROR' }
    if ($Execute) {
        if (-not $SkipArchiveRefs -and $refsAfter.Count -ne 0) { $ok = $false; Say ("VERIFY FAIL: archive temp refs remain: {0}" -f ($refsAfter -join ', ')) 'ERROR' }
        if (-not $SkipBranch -and $headsAfter.Contains($TestBranch)) { $ok = $false; Say ("VERIFY FAIL: test branch still exists") 'ERROR' }
        if ($targetTags.Count -gt 0) {
            $remainingRel = @($releasesAfter | Where-Object { $targetTags.Contains([string]$_.tag_name) })
            $remainingTag = @($tagsAfter | Where-Object { $targetTags.Contains([string]$_.name) })
            if ($remainingRel.Count -gt 0) { $ok = $false; Say ("VERIFY FAIL: releases still present: {0}" -f (($remainingRel | ForEach-Object { $_.tag_name }) -join ', ')) 'ERROR' }
            if ($remainingTag.Count -gt 0) { $ok = $false; Say ("VERIFY FAIL: tags still present: {0}" -f (($remainingTag | ForEach-Object { $_.name }) -join ', ')) 'ERROR' }
        }
    }
    foreach ($l in $local) { if (-not $l.headIsMain -or -not $l.clean) { $ok = $false; Say ("VERIFY WARN: local {0} not clean@main (branch={1} head={2} status={3})" -f $l.label, $l.branch, $l.head, $l.statusLines) 'WARN' } }
    $evidence.MainAfter = $mainAfter
    $evidence.HeadsAfter = $headsAfter
    $evidence.ArchiveRefsAfter = @($refsAfter.ToArray())
    $evidence.ReleasesAfter = @($releasesAfter | ForEach-Object { $_.tag_name })
    $evidence.TagsAfter = @($tagsAfter | ForEach-Object { $_.name })
    $evidence.LocalAfter = $local
    $evidence.Plan = $plan
    $evidence.Verified = $ok
    $evidence.CompletedAtUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss'Z'")
    [IO.File]::WriteAllText($script:EvidenceFile, ($evidence | ConvertTo-Json -Depth 10), $script:Utf8)
    Say ("cleanup result: {0} (mode={1}) evidence={2}" -f $(if ($ok) { 'OK' } else { 'CHECK-FAILED' }), $script:Mode, $script:EvidenceFile) $(if ($ok) { 'OK' } else { 'ERROR' })
    [IO.File]::WriteAllLines($script:LogFile, $script:LogLines, $script:Utf8)
    if (-not $ok -and $Execute) { exit 1 }
    exit 0
} catch {
    Say ("FATAL: " + (Protect-Text ([string]$_.Exception.Message))) 'ERROR'
    try { [IO.File]::WriteAllLines($script:LogFile, $script:LogLines, $script:Utf8) } catch { }
    exit 2
}
