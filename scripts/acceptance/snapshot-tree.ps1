<#
.SYNOPSIS
  只读目录快照：记录每个文件/目录的相对路径、大小、mtime(UTC ticks) 与 SHA-256。

.DESCRIPTION
  仅打开文件读取，不创建/修改/删除被快照目录中的任何内容。
  兼容 Windows PowerShell 5.1 与 PowerShell 7。
  输出 TSV（UTF-8 无 BOM）：kind, size, mtimeUtcTicks, sha256, relPath（正斜杠）。
  用于独立验收的 before/after 不变性证明（A-08 / G-01 / G-02 / G-04）。
#>
param(
    [Parameter(Mandatory = $true)][string]$Root,
    [Parameter(Mandatory = $true)][string]$Out
)

$ErrorActionPreference = 'Stop'
$rootFull = [System.IO.Path]::GetFullPath($Root).TrimEnd([System.IO.Path]::DirectorySeparatorChar)
if (-not [System.IO.Directory]::Exists($rootFull)) { throw "目录不存在: $rootFull" }

$outFull = [System.IO.Path]::GetFullPath($Out)
$outDir = [System.IO.Path]::GetDirectoryName($outFull)
if ($outDir -and -not [System.IO.Directory]::Exists($outDir)) { [void][System.IO.Directory]::CreateDirectory($outDir) }

$rows = New-Object 'System.Collections.Generic.List[string]'
$sha = [System.Security.Cryptography.SHA256]::Create()
$started = [DateTime]::UtcNow
try {
    $dirs = [System.IO.Directory]::EnumerateDirectories($rootFull, '*', [System.IO.SearchOption]::AllDirectories)
    foreach ($d in $dirs) {
        $rel = $d.Substring($rootFull.Length + 1).Replace('\', '/')
        $di = New-Object System.IO.DirectoryInfo($d)
        $rows.Add("D`t0`t$($di.LastWriteTimeUtc.Ticks)`t-`t$rel")
    }
    $files = [System.IO.Directory]::EnumerateFiles($rootFull, '*', [System.IO.SearchOption]::AllDirectories)
    foreach ($f in $files) {
        $rel = $f.Substring($rootFull.Length + 1).Replace('\', '/')
        $fi = New-Object System.IO.FileInfo($f)
        $fs = [System.IO.File]::Open($f, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
        try {
            $hash = [BitConverter]::ToString($sha.ComputeHash($fs)).Replace('-', '').ToLowerInvariant()
        } finally {
            $fs.Dispose()
        }
        $rows.Add("F`t$($fi.Length)`t$($fi.LastWriteTimeUtc.Ticks)`t$hash`t$rel")
    }
} finally {
    $sha.Dispose()
}

$rows.Sort([StringComparer]::Ordinal)
$enc = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllLines($outFull, $rows.ToArray(), $enc)
$fileCount = 0
foreach ($r in $rows) { if ($r.StartsWith("F`t")) { $fileCount++ } }
$dirCount = $rows.Count - $fileCount
$elapsed = [math]::Round(([DateTime]::UtcNow - $started).TotalSeconds, 1)
Write-Output ("SNAPSHOT root={0} entries={1} files={2} dirs={3} elapsed={4}s out={5}" -f $rootFull, $rows.Count, $fileCount, $dirCount, $elapsed, $outFull)
