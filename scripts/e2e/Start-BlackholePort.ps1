<#
.SYNOPSIS
  Start a local TCP "black hole" listener for gate-timeout E2E: accepts connections and never replies.
  Point an E2E save's origin (and managedRemotes entry, if needed) at http://127.0.0.1:<Port>/repo.git
  so `git fetch` connects and hangs -> the gate timeout/cancel UI can be exercised deterministically.

.DESCRIPTION
  Run in the background (pwsh tool run_in_background or Start-Process). Accepts connections, keeps
  them open (no response), and appends a line to E:\save-sync-mod-test\e2e\state\blackhole-listener.log.
  Stop it with Stop-Job / job_kill or by killing the specific process; it never touches game files.
#>
param([int]$Port = 19418)
$ErrorActionPreference = 'Stop'
$log = 'E:\save-sync-mod-test\e2e\state\blackhole-listener.log'
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $log) | Out-Null
$listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, $Port)
$listener.Start()
$msg = "LISTENING {0} 127.0.0.1:{1} (accept & never reply)" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $Port
Add-Content -LiteralPath $log -Value $msg -Encoding UTF8
Write-Output $msg
$clients = New-Object System.Collections.Generic.List[System.Net.Sockets.TcpClient]
try {
    while ($true) {
        $client = $listener.AcceptTcpClient()
        $clients.Add($client)
        Add-Content -LiteralPath $log -Value ("ACCEPTED {0} remote={1}" -f (Get-Date -Format 'HH:mm:ss.fff'), $client.Client.RemoteEndPoint) -Encoding UTF8
        Write-Output ("ACCEPTED " + $client.Client.RemoteEndPoint)
    }
} finally {
    $listener.Stop()
}
