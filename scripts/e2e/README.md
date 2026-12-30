# SaveSync 实机 E2E 脚本说明

目标：在用户指定的隔离测试实例 `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test`
上，用真实 Minecraft 1.21.1 / NeoForge 21.1.268 客户端验证 SaveSync。**不触碰正式实例与原始存档，不读任何 token。**

数据目录：`E:\save-sync-mod-test\e2e\`（bare remote、device-b、manifests、state、backup）。
运行日志副本：`E:\JavaProjects\save-sync-mod\test-logs\e2e\runs\<RunId>\`。
报告：`docs/E2E-REPORT.md`；精选证据：`test-logs/e2e/final/`。

| 脚本 | 用途 |
|---|---|
| `Setup-E2E.ps1` | 幂等重建 E2E 数据：`SyncE2E`（受管 git 仓，落后远端 1 个 marker 提交）/ `PlainWorld`（无 .git）/ `OtherRemoteWorld`（origin 不在 allowlist）、本地 bare remote、device-b、`savesync-common.toml`；可 `-ModJar` 安装 jar。会先备份 `-test` 清单、config、同名的 mods jar 到 `test-logs/e2e/backup/`。 |
| `Launch-TestInstance.ps1` | 直读 `1.21.1-NeoForge_21.1.268-test.json` 组装 Java 命令行并启动（`-World` 追加 `--quickPlaySingleplayer <世界>`）；离线占位账号 `E2EPlayer`，不读 PCL `LatestLaunch.bat`/token；日志写 `runs/<RunId>/{stdout,stderr}.log`、`meta.json`、`jvm-args.txt`。**已修复**：PCL version JSON 里有 11 个 library 重复列出，BootstrapLauncher 会抛 `Duplicate key ... gson-2.10.1.jar`；脚本按解析后路径去重。 |
| `Capture-E2EState.ps1 -RunId <id> -Phase pre\|after-pull\|in-world\|post\|post-push [-SafeGit]` | 只读取证：`SyncE2E` HEAD/branch/origin/refs/status（仅非 SafeGit）/tracked 数、bare remote main/log/最新 commit stat/禁传路径扫描、`OtherRemoteWorld` git 与文件清单、`PlainWorld` 文件清单、`-test` 进程与已装 jar SHA、`logs/savesync.log`+`latest.log` 副本。`-SafeGit` 时不执行任何 worktree `git status`/`ls-files`，避免在世界打开期间刷新 `.git/index` stat cache（`git status` 会写 index，尽管暂存区内容不变）。输出到 `runs/<RunId>/state/<Phase>/state.json`。 |
| `Wait-DesktopUnlock.ps1` | 只读轮询 Win32 前台窗口：当拥有前台窗口的进程是 `LockApp`/`LogonUI` 时视为锁屏。锁屏期间**禁止**发送任何 cua/窗口输入。`cua.getCapabilities().sessionLocked` 在本次实测中曾误报 `false`，以本探测为准。 |
| `Enable-SlowPush.ps1 [-DelaySeconds 90] [-Bare <bare>]` | 给 E2E bare remote 安装临时 `hooks/pre-receive`：写 `START/END <epoch> pre-receive …` 到 `E:\save-sync-mod-test\e2e\state\slow-push-hook.log` 后 `sleep <N>` 秒，用于构造“后台 helper 仍在推送时启动新游戏点击同一存档”的冲突场景。已用临时仓库验证：3s 延迟使 `git push` 耗时 3.37s 且 marker 正常。原有 hook（若有）备份为 `pre-receive.original`。 |
| `Disable-SlowPush.ps1 [-Bare <bare>]` | 移除慢推送 hook（仅当文件头含 `SaveSync E2E slow-push hook`）并恢复 `.original`。 |
| `Start-BlackholePort.ps1 [-Port 19418]` | 本地 TCP 黑洞：`TcpListener` 接受连接但永不响应，日志写 `state/blackhole-listener.log`。配合把受管存档 origin/managedRemotes 指向 `http://127.0.0.1:<port>/repo.git`（并用新配置的短超时/20s 门禁超时）来触发门禁倒计时/超时“无法连接 GitHub”警告。需后台运行。 |

## 新版新需求 E2E 场景（2026-12-30 追加；待新 jar 后执行）

- **慢推送/冲突（N5）**：`Enable-SlowPush.ps1 -DelaySeconds 120` → `Launch-TestInstance.ps1 -RunId e2e-conflict-01 -World SyncE2E` 进入世界 → 正常退出世界（Esc→保存并退回到标题屏幕）→ helper 开始 autoPush（远端 hook 使 push 阻塞 120s，看 `state/slow-push-hook.log` 的 START 行确认进入推送）→ 立即用新 RunId 启动第二个游戏实例（`-World SyncE2E` 或到标题点单人/存档）→ 期望冲突界面；先测「等待」→ 返回/不打开；再次点击→「取消后台推送」→ 回执/托盘通知→ helper 终止；再次点击→进入；核对本地提交保留、已推批次不撤回。结束后 `Disable-SlowPush.ps1`。
- **门禁超时/取消（N2/N3）**：`Start-BlackholePort.ps1 -Port 19418` 后台；备份当前 `SyncE2E\.git\config` 的 origin 或直接 `git -C SyncE2E remote set-url origin http://127.0.0.1:19418/repo.git`（并把该 URL 加入 `savesync-common.toml` 的 `managedRemotes`，使 RemotePolicy 仍判受管）；quickPlay SyncE2E → 门禁 fetch 挂起 → 截图倒计时/进度条（多时点）→ 点取消→确认/警告→返回；再跑一次等到 20s 超时→“无法连接 GitHub”警告截图。测试后恢复 origin 为本地 bare 并重新写 config。
- **helper/托盘（N4）**：进入受管世界后 `Get-CimInstance Win32_Process` 记录 helper 进程（pid/命令行）；退出游戏进程后等待 helper 完成 push，核对远端 main 前进与本地 clean；查 helper 日志/`savesync.log` 的托盘通知记录。窗口截图抓不到系统托盘气泡时，以日志+进程为证并明确“托盘视觉未验证”。
- **默认扫描（N1）**：看新默认 config（`includePclVersionSaves=false`）与 `/savesync scan|list` 统计；必要时在 `versions\...-test\saves` 之外构造跨版本存档目录验证不被默认扫描。

## 运行前/后注意事项

- 为了让 `--quickPlaySingleplayer` 不被 NeoForge 加载警告页拦停：把 `-test\config\neoforge-client.toml` 的 `showLoadWarnings` 临时改为 `false`（原文件备份在 `test-logs/e2e/backup/neoforge-client.toml.before-e2e/`；E2E 结束后恢复为 `true`）。
- 首次启动带 jar 时 NeoForge 会以完整注释模板重写 `savesync-common.toml`（日志 `is not correct. Correcting`）；关键键值（`managedRemotes`、`autoPull/autoPush`、`branch`）保持不变，可用 `runs/e2e-sync-01/savesync-common.toml.after-neoforge-corrected` 对照。
- 退出世界必须走正常流程（Esc → “保存并退回到标题屏幕”，或点窗口关闭/退出游戏让 integrated server 正常停止）；**不要** `Stop-Process` 强杀（不会触发 `ServerStoppedEvent`/autoPush）。
- 判读日志：`-test\logs\latest.log`（`[SaveSync]` 行：启动扫描完成/进入受管世界/世界已关闭…）；`-test\logs\savesync.log`（`[CORE]` 行：`[STARTUP] fetch…`、`BEHIND_CLEAN → FAST_FORWARDED`、`[END]`、`[PUSH_BATCH]`、`PUSH_DONE` 等，UTF-8）。`Log.log` 的 `[TAG]` 行只写 `savesync.log`，不写 stdout/latest.log。
- 其它：`/savesync status|scan|list|pull|push|retry|init|config|help`；世界打开期间对当前存档的 pull/push/retry/init 应被拒绝，只读命令可用。
- E2E 结束后恢复 `-test\config\neoforge-client.toml`；`-test\mods\savesync-0.1.0.jar` 是否保留由 lead 决定；`E:\save-sync-mod-test\e2e\backup\` 的 SyncE2E 备份可在需要时用于回滚（27MB）。


## 归档重开（T19）E2E（archive-reopen）

- `Archive-GitHub.ps1 -Action status|download|cleanup [-Tag <tag>] [-OutDir <dir>] [-DeleteBranch] [-DeleteTempRefs]`：只读查看 Structure-1 的 main/branches/workflows/archive-e2e 树/releases/runs/临时 refs；下载 release 资产；清理测试 release+tag（可选删 `archive-e2e` 分支及 `refs/savesync-archive/*` 残留）。token 从 `E:\save-sync-mod-secrets\github-token.txt` 读入内存，仅用于 REST Header，不打印/不落盘。
- `Prepare-ArchiveE2E.ps1 [-Branch archive-e2e]`：在 `-test` 实例准备 T19 数据：备份 config→切 `managedRemotes=[Structure-1]`、`branch=archive-e2e`；静默复制 token 到 `-test\config\savesync-token.txt`；`git clone --single-branch --branch archive-e2e` 到 `-test\saves\ArchiveE2E`（user.name=SaveSync）；用 `E:\save-sync-mod-test\e2e\archive\seed-ArchiveE2E` 建独立旧历史 `ArchiveOldLocal`（seq=0、origin=Structure-1、branch=archive-e2e）。不 push、不改 E/D 正式存档。
- 注意：真实 Actions run 会先 checkout main（1.75GB，depth 1）+ fetch temp ref，耗时数分钟；worker 超时按 `[archive].chunkTimeoutSeconds`（默认 1800s，父进程存活时不计时）。临时 ref 由 worker 清理；release/tag/分支由 `Archive-GitHub.ps1 -Action cleanup` 或 seeder-h 统一删除。测后恢复 `-test\config\savesync-common.toml`=本地 bare、删 `savesync-token.txt`、移除 `ArchiveE2E`/`ArchiveOldLocal`/backups/state。
