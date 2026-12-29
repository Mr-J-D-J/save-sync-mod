<#
.SYNOPSIS
  SaveSync 非交互 GitHub 认证探测（token 只进子进程环境，绝不回显/落盘/进 argv）。

.DESCRIPTION
  安全约束（本脚本硬性遵守）：
    * 仅 Test-Path / Get-Item.Length 检查 E:\save-sync-mod-secrets\github-token.txt；长度为 0 或不存在 → 记录 BLOCKED 并退出码 2。
    * 读取的 token 仅保存在本进程内存；不写任何文件、不打印、不放进命令行参数。
    * 认证通过 GIT_CONFIG_COUNT/GIT_CONFIG_KEY_0/GIT_CONFIG_VALUE_0 环境变量注入
      http.https://github.com/.extraHeader = AUTHORIZATION: basic base64(x-access-token:token)，
      配合 GIT_TERMINAL_PROMPT=0、GCM_INTERACTIVE=never、GIT_ASKPASS=""、LC_ALL=C。
    * 文件 URL 只使用 https://github.com/...；不把 token 放进 URL。
    * 所有 git 输出在写入日志前粉刷：替换 token / base64 / 任何 AUTHORIZATION: basic xxx / URL userinfo。
    * 写认证（-PushProbe）只允许推唯一临时分支 refs/heads/savesync-auth-probe-<UTC>，
      绝不碰 main、绝不推真实存档；成功核对远端 SHA 后立即删除该临时分支并再次核对。
      执行前必须取得 lead 批准并确认主仓已有初始提交。

.PARAMETER Mode
  readonly （默认）：匿名 + 认证 ls-remote 只读探测（允许）。
  pushprobe：临时分支写入+删除探测（仅 lead 批准后使用）。

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\acceptance\auth-probe.ps1
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\acceptance\auth-probe.ps1 -Mode pushprobe -ApprovedBy lead

.NOTES
  输出不包含 token 明文、base64 或 Authorization header 值。
#>
param(
    [ValidateSet('readonly', 'pushprobe')][string]$Mode = 'readonly',
    [string]$ApprovedBy = '',
    [string]$TokenFile = 'E:\save-sync-mod-secrets\github-token.txt',
    [string]$RepoUrl = 'https://github.com/Mr-J-D-J/save-sync-mod.git',
    [string]$LogDir = 'E:\JavaProjects\save-sync-mod\test-logs\acceptance\auth',
    [string]$WorkDir = 'E:\save-sync-mod-test\work\auth-probe'
)

$ErrorActionPreference = 'Stop'
$stamp = [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss')
if (-not [System.IO.Directory]::Exists($LogDir)) { [void][System.IO.Directory]::CreateDirectory($LogDir) }
$logFile = Join-Path $LogDir ("auth-probe-{0}.log" -f $stamp)
$script:logLines = New-Object 'System.Collections.Generic.List[string]'
$script:secretValues = New-Object 'System.Collections.Generic.List[string]'
$script:exitCode = 0

function Add-Log([string]$text) {
    $clean = $text
    foreach ($sec in $script:secretValues) {
        if ($sec -and $sec.Length -ge 4) { $clean = $clean.Replace($sec, '<redacted>') }
    }
    $clean = [regex]::Replace($clean, '(?i)AUTHORIZATION:\s*basic\s+[A-Za-z0-9+/=]+', 'AUTHORIZATION: basic <redacted>')
    $clean = [regex]::Replace($clean, '(?i)(https?|ssh)://[^/\s@]+@', '$1://<redacted>@')
    $script:logLines.Add($clean)
    Write-Output $clean
}

function Save-Log {
    $enc = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($logFile, $script:logLines.ToArray(), $enc)
}

function Invoke-GitCapture([string[]]$GitArgs, [hashtable]$ExtraEnv) {
    # 使用 ProcessStartInfo 只给子进程传递环境变量；token 值永不进入命令行。
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = 'git'
    $psi.Arguments = ($GitArgs | ForEach-Object { if ($_ -match '[\s"]') { '"' + ($_ -replace '"', '\"') + '"' } else { $_ } }) -join ' '
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8
    $psi.CreateNoWindow = $true
    $psi.WorkingDirectory = (Get-Location).Path
    foreach ($k in $ExtraEnv.Keys) {
        if ($null -eq $ExtraEnv[$k]) { $psi.EnvironmentVariables.Remove($k) } else { $psi.EnvironmentVariables[$k] = [string]$ExtraEnv[$k] }
    }
    $p = New-Object System.Diagnostics.Process
    $p.StartInfo = $psi
    [void]$p.Start()
    $outTask = $p.StandardOutput.ReadToEndAsync()
    $errTask = $p.StandardError.ReadToEndAsync()
    $p.WaitForExit()
    $out = $outTask.Result
    $err = $errTask.Result
    return [pscustomobject]@{ ExitCode = $p.ExitCode; StdOut = $out; StdErr = $err }
}

function Get-NonInteractiveEnv {
    $e = @{
        'GIT_TERMINAL_PROMPT' = '0'
        'GCM_INTERACTIVE' = 'never'
        'GIT_ASKPASS' = ''
        'LC_ALL' = 'C'
    }
    return $e
}

try {
    Add-Log ("# SaveSync auth probe mode={0} utc={1}" -f $Mode, [DateTime]::UtcNow.ToString('o'))
    Add-Log ("# git: {0}" -f (git --version 2>&1))
    $hasToken = Test-Path -LiteralPath $TokenFile
    if (-not $hasToken) {
        Add-Log ("RESULT=BLOCKED reason=token-file-missing path={0}" -f $TokenFile)
        $script:exitCode = 2
        Save-Log
        exit $script:exitCode
    }
    $len = (Get-Item -LiteralPath $TokenFile).Length
    if ($len -le 0) {
        Add-Log ("RESULT=BLOCKED reason=token-file-empty length={0} path={1}" -f $len, $TokenFile)
        $script:exitCode = 2
        Save-Log
        exit $script:exitCode
    }
    Add-Log ("token-file-present=true length={0} (content not logged)" -f $len)

    # 仅在内存读取；绝不输出。Trim 换行/首尾空白。
    $token = ([System.IO.File]::ReadAllText($TokenFile, [System.Text.Encoding]::UTF8)).TrimStart([char]0xFEFF).Trim()
    if ($token.Length -lt 8) {
        Add-Log 'RESULT=BLOCKED reason=token-too-short'
        $script:secretValues.Add($token)
        $script:exitCode = 2
        Save-Log
        exit $script:exitCode
    }
    $script:secretValues.Add($token)
    $basic = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes("x-access-token:$token"))
    $script:secretValues.Add($basic)

    # 1) 匿名只读 ls-remote（不注入任何认证环境；继承父进程可能会有的多值 GIT_CONFIG_*，为纯净起见显式移除）。
    $anonEnv = Get-NonInteractiveEnv
    $anonEnv['GIT_CONFIG_COUNT'] = $null
    $anonEnv['GIT_CONFIG_KEY_0'] = $null
    $anonEnv['GIT_CONFIG_VALUE_0'] = $null
    $anon = Invoke-GitCapture -GitArgs @('ls-remote', '--heads', $RepoUrl) -ExtraEnv $anonEnv
    Add-Log ("anonymous-ls-remote exit={0} headLines={1}" -f $anon.ExitCode, (($anon.StdOut -split "`r?`n" | Where-Object { $_ -match '\S' }).Count))
    if ($anon.ExitCode -ne 0 -and $anon.StdErr) { Add-Log ("anonymous-stderr: " + $anon.StdErr.Substring(0, [Math]::Min(400, $anon.StdErr.Length))) }

    # 2) 认证只读 ls-remote：仅 env 注入 header。
    $authEnv = Get-NonInteractiveEnv
    $authEnv['GIT_CONFIG_COUNT'] = '1'
    $authEnv['GIT_CONFIG_KEY_0'] = 'http.https://github.com/.extraHeader'
    $authEnv['GIT_CONFIG_VALUE_0'] = 'AUTHORIZATION: basic ' + $basic
    $auth = Invoke-GitCapture -GitArgs @('ls-remote', '--heads', $RepoUrl) -ExtraEnv $authEnv
    Add-Log ("authenticated-ls-remote exit={0} headLines={1}" -f $auth.ExitCode, (($auth.StdOut -split "`r?`n" | Where-Object { $_ -match '\S' }).Count))
    if ($auth.ExitCode -ne 0 -and $auth.StdErr) { Add-Log ("authenticated-stderr: " + $auth.StdErr.Substring(0, [Math]::Min(600, $auth.StdErr.Length))) }
    # 只输出 refs 名与 SHA（公开仓库信息，无密钥）；绝不输出 stderr 的原始认证信息。
    $authHeads = @($auth.StdOut -split "`r?`n" | Where-Object { $_ -match '\S' })
    $headNames = @($authHeads | ForEach-Object { ($_ -split "`t")[1] })
    Add-Log ("authenticated-heads={0}" -f ($headNames -join ','))
    if ($auth.ExitCode -ne 0) {
        Add-Log 'RESULT=FAIL reason=authenticated-ls-remote-failed'
        $script:exitCode = 1
        Save-Log
        exit $script:exitCode
    }

    if ($Mode -eq 'readonly') {
        Add-Log ("RESULT=AUTH_READONLY_PROBE_DONE auth-exit=0 refs={0} (note: public repo ls-remote also succeeds anonymously; this only proves token is accepted for non-interactive reads)" -f $authHeads.Count)
        Save-Log
        exit 0
    }

    # 3) pushprobe 写探测（仅 lead 明确批准后；main 不得被触碰）。
    if ($ApprovedBy -ne 'lead') {
        Add-Log 'RESULT=BLOCKED reason=pushprobe-needs-lead-approval'
        $script:exitCode = 2
        Save-Log
        exit $script:exitCode
    }
    $mainRefs = @($authHeads | Where-Object { $_ -match "`trefs/heads/main$" })
    if ($mainRefs.Count -eq 0) {
        Add-Log 'RESULT=BLOCKED reason=main-has-no-initial-commit-yet'
        $script:exitCode = 2
        Save-Log
        exit $script:exitCode
    }
    $mainSha = ($mainRefs[0] -split "`t")[0]
    Add-Log ("main-sha-before={0}" -f $mainSha)

    if (-not [System.IO.Directory]::Exists($WorkDir)) { [void][System.IO.Directory]::CreateDirectory($WorkDir) }
    $repoDir = Join-Path $WorkDir ("repo-{0}" -f $stamp)
    if (-not [System.IO.Directory]::Exists($repoDir)) { [void][System.IO.Directory]::CreateDirectory($repoDir) }

    function Invoke-GitIn([string[]]$GitArgs) {
        $all = @('-C', $repoDir) + $GitArgs
        return Invoke-GitCapture -GitArgs $all -ExtraEnv $authEnv
    }

    $r = Invoke-GitIn @('init', '-q', '-b', 'probe-work')
    if ($r.ExitCode -ne 0) { Add-Log 'RESULT=FAIL reason=git-init-failed'; Add-Log ("stderr: " + $r.StdErr.Substring(0, [Math]::Min(400, $r.StdErr.Length))); $script:exitCode = 1; Save-Log; exit 1 }
    $r = Invoke-GitIn @('config', 'user.name', 'SaveSync Auth Probe')
    $r = Invoke-GitIn @('config', 'user.email', 'auth-probe@users.noreply.github.com')
    $probeFile = Join-Path $repoDir ("AUTH-PROBE-{0}.txt" -f $stamp)
    [System.IO.File]::WriteAllText($probeFile, "Temporary non-secret write-authentication probe by SaveSync test-dev at $([DateTime]::UtcNow.ToString('o')). Safe to delete.`n", (New-Object System.Text.UTF8Encoding($false)))
    $r = Invoke-GitIn @('add', '--', (Split-Path $probeFile -Leaf))
    if ($r.ExitCode -ne 0) { Add-Log 'RESULT=FAIL reason=git-add-failed'; $script:exitCode = 1; Save-Log; exit 1 }
    $r = Invoke-GitIn @('commit', '-q', '-m', 'Temporary auth probe commit (not for main)')
    if ($r.ExitCode -ne 0) { Add-Log 'RESULT=FAIL reason=git-commit-failed'; Add-Log ("stderr: " + $r.StdErr.Substring(0, [Math]::Min(400, $r.StdErr.Length))); $script:exitCode = 1; Save-Log; exit 1 }
    $r = Invoke-GitIn @('rev-parse', 'HEAD')
    $probeSha = $r.StdOut.Trim()
    $branch = "savesync-auth-probe-$stamp"
    $ref = "refs/heads/$branch"
    Add-Log ("probe-commit={0} probe-ref={1}" -f $probeSha, $ref)
    $r = Invoke-GitIn @('push', '--porcelain', $RepoUrl, ("{0}:{1}" -f $probeSha, $ref))
    Add-Log ("probe-push exit={0}" -f $r.ExitCode)
    if ($r.ExitCode -ne 0) {
        Add-Log ("probe-push-stderr: " + $r.StdErr.Substring(0, [Math]::Min(600, $r.StdErr.Length)))
        Add-Log 'RESULT=FAIL reason=probe-push-failed'
        $script:exitCode = 1
        Save-Log
        exit 1
    }

    # 核对远端临时分支 SHA；并确认 main 未变。
    $verify = Invoke-GitCapture -GitArgs @('ls-remote', '--heads', $RepoUrl) -ExtraEnv $authEnv
    $vLines = @($verify.StdOut -split "`r?`n" | Where-Object { $_ -match '\S' })
    $probeRemote = @($vLines | Where-Object { $_ -match ("`t" + [regex]::Escape($ref) + '$') })
    $mainAfter = @($vLines | Where-Object { $_ -match "`trefs/heads/main$" })
    $mainShaAfter = if ($mainAfter.Count -gt 0) { ($mainAfter[0] -split "`t")[0] } else { '' }
    $remoteSha = if ($probeRemote.Count -gt 0) { ($probeRemote[0] -split "`t")[0] } else { '' }
    $pushVerified = ($remoteSha -eq $probeSha -and $mainShaAfter -eq $mainSha)
    Add-Log ("remote-probe-sha={0} matches={1} main-unchanged={2} main-sha-after={3}" -f $remoteSha, ($remoteSha -eq $probeSha), ($mainShaAfter -eq $mainSha), $mainShaAfter)

    # 无论成功与否，尽力清理临时分支。
    $del = Invoke-GitIn @('push', '--porcelain', $RepoUrl, (":{0}" -f $ref))
    Add-Log ("probe-delete exit={0}" -f $del.ExitCode)
    if ($del.ExitCode -ne 0) { Add-Log ("probe-delete-stderr: " + $del.StdErr.Substring(0, [Math]::Min(400, $del.StdErr.Length))) }
    $verify2 = Invoke-GitCapture -GitArgs @('ls-remote', '--heads', $RepoUrl) -ExtraEnv $authEnv
    $v2 = @($verify2.StdOut -split "`r?`n" | Where-Object { $_ -match '\S' })
    $stillThere = @($v2 | Where-Object { $_ -match ("`t" + [regex]::Escape($ref) + '$') })
    $mainFinal = @($v2 | Where-Object { $_ -match "`trefs/heads/main$" })
    $mainShaFinal = if ($mainFinal.Count -gt 0) { ($mainFinal[0] -split "`t")[0] } else { '' }
    $deleted = ($stillThere.Count -eq 0 -and $del.ExitCode -eq 0)
    Add-Log ("probe-branch-deleted={0} main-sha-final={1} main-unchanged={2}" -f $deleted, $mainShaFinal, ($mainShaFinal -eq $mainSha))

    if ($pushVerified -and $deleted -and ($mainShaFinal -eq $mainSha)) {
        Add-Log 'RESULT=PUSH_PROBE_PASS non-interactive token push to temporary branch succeeded and was cleaned up; main untouched'
        $script:exitCode = 0
    } else {
        Add-Log ("RESULT=FAIL pushVerified={0} deleted={1}" -f $pushVerified, $deleted)
        $script:exitCode = 1
    }
    Save-Log
    exit $script:exitCode
} catch {
    $msg = $_.Exception.Message
    if ($script:secretValues.Count -gt 0) {
        foreach ($sec in $script:secretValues) { if ($sec) { $msg = $msg.Replace($sec, '<redacted>') } }
    }
    Add-Log ("RESULT=ERROR exception=" + $msg)
    Save-Log
    exit 1
}
