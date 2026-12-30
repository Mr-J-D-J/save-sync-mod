<#
.SYNOPSIS
  Install a temporary slow `pre-receive` hook into the E2E bare remote to simulate a slow push
  (used for the "helper still pushing while a new game instance opens the same save" conflict scenario).

.DESCRIPTION
  Writes <bare>\hooks\pre-receive (LF, sha-bang /bin/sh). The hook appends START/END timing lines to
  E:\save-sync-mod-test\e2e\state\slow-push-hook.log, then sleeps -DelaySeconds before allowing the
  push to complete. Git for Windows runs the hook via sh. Re-run / use Disable-SlowPush.ps1 to remove.
  Existing hook (if any) is backed up once to pre-receive.original.
#>
param(
    [int]$DelaySeconds = 90,
    [string]$Bare = 'E:\save-sync-mod-test\e2e\remote\savesync-e2e.git',
    [string]$MarkerPosix = '/e/save-sync-mod-test/e2e/state/slow-push-hook.log'
)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $Bare)) { throw "bare remote not found: $Bare" }
$hooks = Join-Path $Bare 'hooks'
New-Item -ItemType Directory -Force -Path $hooks | Out-Null
$hook = Join-Path $hooks 'pre-receive'
$orig = Join-Path $hooks 'pre-receive.original'
if ((Test-Path -LiteralPath $hook) -and -not (Test-Path -LiteralPath $orig)) {
    Copy-Item -LiteralPath $hook -Destination $orig -Force
}
$template = @'
#!/bin/sh
# SaveSync E2E slow-push hook (temporary; remove with Disable-SlowPush.ps1)
# Appends START/END markers then sleeps so git push stays in-flight.
marker="__MARKER__"
echo "START $(date '+%Y-%m-%d %H:%M:%S') $(date +%s) pre-receive begin delay=__DELAY__s" >> "$marker"
sleep __DELAY__
echo "END   $(date '+%Y-%m-%d %H:%M:%S') $(date +%s) pre-receive pass" >> "$marker"
exit 0
'@
$text = $template.Replace('__MARKER__', $MarkerPosix).Replace('__DELAY__', [string]$DelaySeconds)
$text = $text -replace "`r`n", "`n"
[System.IO.File]::WriteAllText($hook, $text, (New-Object System.Text.UTF8Encoding($false)))
$stateDir = 'E:\save-sync-mod-test\e2e\state'
New-Item -ItemType Directory -Force -Path $stateDir | Out-Null
$markerWin = Join-Path $stateDir 'slow-push-hook.log'
Add-Content -LiteralPath $markerWin -Value ("HOOK-INSTALLED {0} delay={1}s bare={2}" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $DelaySeconds, $Bare) -Encoding UTF8
Write-Host ("SLOW-PUSH HOOK installed: {0} (delay={1}s) marker={2}" -f $hook, $DelaySeconds, $markerWin)
