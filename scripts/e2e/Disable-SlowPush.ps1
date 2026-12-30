<#
.SYNOPSIS
  Remove the temporary slow `pre-receive` hook installed by Enable-SlowPush.ps1.
#>
param([string]$Bare = 'E:\save-sync-mod-test\e2e\remote\savesync-e2e.git')
$ErrorActionPreference = 'Stop'
$hooks = Join-Path $Bare 'hooks'
$hook = Join-Path $hooks 'pre-receive'
$orig = Join-Path $hooks 'pre-receive.original'
if (Test-Path -LiteralPath $hook) {
    $head = Get-Content -LiteralPath $hook -TotalCount 3 -ErrorAction SilentlyContinue
    if ($head -match 'SaveSync E2E slow-push hook') {
        Remove-Item -LiteralPath $hook -Force
        if (Test-Path -LiteralPath $orig) { Move-Item -LiteralPath $orig -Destination $hook -Force }
        Write-Host "SLOW-PUSH HOOK removed: $hook"
    } else {
        Write-Warning "pre-receive is not the SaveSync E2E slow hook; left untouched: $hook"
    }
} else {
    Write-Host "No pre-receive hook present: $hook"
}
