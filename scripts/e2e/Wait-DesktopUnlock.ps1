# Poll the Win32 foreground window until the Windows lock screen is gone (read-only; no input is sent).
# Used by E2E automation to avoid sending any CUA/window input while the desktop is locked.
# Lock detection is by foreground-window owning process name (LockApp / LogonUI), which is encoding-safe.
param([int]$MaxSeconds = 3600, [int]$IntervalSeconds = 3)
Add-Type @'
using System; using System.Runtime.InteropServices; using System.Text;
public class LockProbe3 {
  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, StringBuilder sb, int n);
  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
  public static string ProcName() { var h = GetForegroundWindow(); uint pid; GetWindowThreadProcessId(h, out pid); try { return System.Diagnostics.Process.GetProcessById((int)pid).ProcessName; } catch { return "?"; } }
  public static string Title() { var h = GetForegroundWindow(); var sb = new StringBuilder(512); GetWindowText(h, sb, 512); return sb.ToString(); }
}
'@
function Test-Locked { $pn = [LockProbe3]::ProcName(); return ($pn -eq 'LockApp' -or $pn -eq 'LogonUI' -or $pn -eq 'WindowsInternal.ComposableShell.Experiences.TextInput.InputApp') }
$deadline = (Get-Date).AddSeconds($MaxSeconds)
Write-Output ("WATCH-START {0} proc='{1}' fg='{2}'" -f (Get-Date -Format 'HH:mm:ss'), [LockProbe3]::ProcName(), [LockProbe3]::Title())
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds $IntervalSeconds
    if (-not (Test-Locked)) {
        Write-Output ("UNLOCKED {0} proc='{1}' fg='{2}'" -f (Get-Date -Format 'HH:mm:ss'), [LockProbe3]::ProcName(), [LockProbe3]::Title())
        exit 0
    }
}
Write-Output ("WATCH-TIMEOUT {0} proc='{1}' fg='{2}'" -f (Get-Date -Format 'HH:mm:ss'), [LockProbe3]::ProcName(), [LockProbe3]::Title())
exit 2
