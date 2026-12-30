<#
.SYNOPSIS
  T19 archive-reopen E2E helper for the (private) Structure-1 GitHub repository.
  Read-only status/download + explicit test-artifact cleanup. Never prints the token.

.DESCRIPTION
  Token is read from -TokenFile (default E:\save-sync-mod-secrets\github-token.txt) into memory and
  only placed in the Authorization header of REST calls. It is never echoed or written to output.
  Actions:
    status   - main sha, branches, workflow files on main, archive-e2e tip/tree stats, releases,
               recent Actions runs, leftovers under refs/savesync-archive/*.
    download - download all assets of release -Tag into -OutDir.
    cleanup  - delete release + tag -Tag; with -DeleteBranch delete refs/heads/archive-e2e;
               with -DeleteTempRefs delete leftover refs/savesync-archive/*. Test artifacts only!
#>
param(
    [ValidateSet('status', 'download', 'cleanup')][string]$Action = 'status',
    [string]$Repo = 'Mr-J-D-J/Structure-1',
    [string]$Tag = '',
    [string]$OutDir = 'E:\save-sync-mod-test\e2e\archive\release',
    [string]$Branch = 'archive-e2e',
    [switch]$DeleteBranch,
    [switch]$DeleteTempRefs,
    [string]$TokenFile = 'E:\save-sync-mod-secrets\github-token.txt'
)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $TokenFile)) { throw "token file not found: $TokenFile" }
$tok = (Get-Content -LiteralPath $TokenFile -Raw -Encoding UTF8).Trim().TrimStart([char]0xFEFF).Trim()
$headers = @{ Authorization = "Bearer $tok"; 'User-Agent' = 'SaveSync-E2E'; Accept = 'application/vnd.github+json' }
$base = "https://api.github.com/repos/$Repo"

function Invoke-Api([string]$Method, [string]$Uri, $Body = $null) {
    $p = @{ Method = $Method; Uri = $Uri; Headers = $headers }
    if ($null -ne $Body) { $p['Body'] = ($Body | ConvertTo-Json -Depth 6); $p['ContentType'] = 'application/json' }
    return Invoke-RestMethod @p
}

if ($Action -eq 'status') {
    "== repo=$Repo branch=$Branch now=$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') =="
    $r = Invoke-Api GET $base
    "default_branch=$($r.default_branch) size_kb=$($r.size) pushed_at=$($r.pushed_at)"
    $cm = Invoke-Api GET "$base/commits?sha=main&per_page=3"
    $cm | ForEach-Object { "main $($_.sha.Substring(0,7)) $($_.commit.author.date) $($_.commit.message.Split("`n")[0])" }
    try { (Invoke-Api GET "$base/branches?per_page=30") | ForEach-Object { "branch $($_.name) $($_.commit.sha)" } } catch { "branches err: $($_.Exception.Message)" }
    try { (Invoke-Api GET "$base/contents/.github/workflows?ref=main") | ForEach-Object { "workflow@main $($_.name) size=$($_.size) sha=$($_.sha.Substring(0,7))" } } catch { 'workflow@main: not present (404)' }
    try {
        $b = Invoke-Api GET "$base/git/trees/$($Branch)?recursive=1"
        $files = @($b.tree | Where-Object { $_.type -eq 'blob' })
        "branch $Branch tree: entries=$($b.tree.Count) blobs=$($files.Count) bytes=$((($files | Measure-Object size -Sum).Sum)) truncated=$($b.truncated)"
        $files | Where-Object { $_.path -match 'workflow|archive-seq|snapshot' } | ForEach-Object { "  $($_.path) size=$($_.size)" }
    } catch { "branch $Branch tree: not present" }
    try { $rel = @(Invoke-Api GET "$base/releases?per_page=20"); if ($rel.Count -eq 0) { 'releases: none' } else { $rel | ForEach-Object { "release id=$($_.id) tag=$($_.tag_name) draft=$($_.draft) target=$($_.target_commitish) assets=$(($_.assets | ForEach-Object { $_.name + ':' + $_.size }) -join ',')" } } } catch { "releases err: $($_.Exception.Message)" }
    try { $refs = @(Invoke-Api GET "$base/git/matching-refs/savesync-archive"); if ($refs.Count -eq 0 -or $null -eq $refs[0]) { 'temp refs savesync-archive/*: none' } else { $refs | ForEach-Object { "temp-ref $($_.ref) $($_.object.sha)" } } } catch { "temp refs err: $($_.Exception.Message)" }
    try { $runs = @((Invoke-Api GET "$base/actions/runs?per_page=10").workflow_runs); if ($runs.Count -eq 0) { 'runs: none' } else { $runs | ForEach-Object { "run $($_.id) name='$($_.name)' title='$($_.display_title)' status=$($_.status) conclusion=$($_.conclusion) branch=$($_.head_branch) url=$($_.html_url)" } } } catch { "runs err: $($_.Exception.Message)" }
    exit 0
}

if ($Action -eq 'download') {
    if (-not $Tag) { throw '-Tag required for download' }
    New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
    $rel = $null
    try { $rel = Invoke-Api GET "$base/releases/tags/$([uri]::EscapeDataString($Tag))" } catch { throw "release not found for tag '$Tag': $($_.Exception.Message)" }
    "release id=$($rel.id) tag=$($rel.tag_name) draft=$($rel.draft) target=$($rel.target_commitish)"
    foreach ($a in @($rel.assets)) {
        $dst = Join-Path $OutDir $a.name
        $req = @{ Uri = $a.browser_download_url; Headers = $headers; OutFile = $dst }
        Invoke-WebRequest @req
        $h = (Get-FileHash -LiteralPath $dst -Algorithm SHA256).Hash.ToLowerInvariant()
        "downloaded $($a.name) size=$((Get-Item $dst).Length) sha256=$h"
    }
    exit 0
}

if ($Action -eq 'cleanup') {
    if (-not $Tag) { throw '-Tag required for cleanup' }
    # 1) delete release by tag (if exists), and its tag ref
    try {
        $rel = Invoke-Api GET "$base/releases/tags/$([uri]::EscapeDataString($Tag))"
        Invoke-Api DELETE "$base/releases/$($rel.id)" | Out-Null
        "deleted release id=$($rel.id) tag=$Tag"
    } catch { "release for tag '$Tag' not found or already deleted: $($_.Exception.Message)" }
    try { Invoke-Api DELETE "$base/git/refs/tags/$([uri]::EscapeDataString($Tag))" | Out-Null; "deleted tag ref $Tag" } catch { "tag ref '$Tag' not present: $($_.Exception.Message)" }
    if ($DeleteTempRefs) {
        try {
            $refs = @(Invoke-Api GET "$base/git/matching-refs/savesync-archive")
            foreach ($x in $refs) { if ($x.ref) { Invoke-Api DELETE "$base/git/refs/$($x.ref)" | Out-Null; "deleted temp ref $($x.ref)" } }
        } catch { "temp refs cleanup: $($_.Exception.Message)" }
    }
    if ($DeleteBranch) {
        try { Invoke-Api DELETE "$base/git/refs/heads/$Branch" | Out-Null; "deleted branch $Branch" } catch { "branch ${Branch}: $($_.Exception.Message)" }
    }
    exit 0
}

