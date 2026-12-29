<#
.SYNOPSIS
  比较两份 snapshot-tree.ps1 快照；完全一致时 exit 0，否则打印差异并 exit 1。

.DESCRIPTION
  兼容 Windows PowerShell 5.1 与 PowerShell 7。
  差异类型：ADDED（after 多出）、REMOVED（after 缺少）、CHANGED（size/mtime/sha 任一不同）。
  结果写入 -DiffOut（若提供），标准输出只打印摘要与前 50 条差异。
#>
param(
    [Parameter(Mandatory = $true)][string]$Before,
    [Parameter(Mandatory = $true)][string]$After,
    [string]$DiffOut = ''
)

$ErrorActionPreference = 'Stop'

function Read-Snapshot([string]$path) {
    $map = New-Object 'System.Collections.Generic.Dictionary[string,string]' ([StringComparer]::Ordinal)
    foreach ($line in [System.IO.File]::ReadLines($path, [System.Text.Encoding]::UTF8)) {
        if ([string]::IsNullOrEmpty($line)) { continue }
        $parts = $line.Split("`t")
        if ($parts.Length -lt 5) { throw "快照行格式错误: $path" }
        $map[$parts[4]] = $line
    }
    return ,$map
}

$b = Read-Snapshot $Before
$a = Read-Snapshot $After
$diffs = New-Object 'System.Collections.Generic.List[string]'
foreach ($k in $b.Keys) {
    if (-not $a.ContainsKey($k)) {
        $diffs.Add("REMOVED`t$k`t$($b[$k])")
    } elseif ($a[$k] -ne $b[$k]) {
        $diffs.Add("CHANGED`t$k`tBEFORE=$($b[$k])`tAFTER=$($a[$k])")
    }
}
foreach ($k in $a.Keys) {
    if (-not $b.ContainsKey($k)) {
        $diffs.Add("ADDED`t$k`t$($a[$k])")
    }
}
$diffs.Sort([StringComparer]::Ordinal)
if ($DiffOut) {
    $diffDir = [System.IO.Path]::GetDirectoryName([System.IO.Path]::GetFullPath($DiffOut))
    if ($diffDir -and -not [System.IO.Directory]::Exists($diffDir)) { [void][System.IO.Directory]::CreateDirectory($diffDir) }
    $enc = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines([System.IO.Path]::GetFullPath($DiffOut), $diffs.ToArray(), $enc)
}
Write-Output ("COMPARE beforeEntries={0} afterEntries={1} diffs={2}" -f $b.Count, $a.Count, $diffs.Count)
if ($diffs.Count -gt 0) {
    $diffs | Select-Object -First 50 | ForEach-Object { Write-Output "DIFF $_" }
    exit 1
}
exit 0
