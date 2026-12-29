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

## 运行前/后注意事项

- 为了让 `--quickPlaySingleplayer` 不被 NeoForge 加载警告页拦停：把 `-test\config\neoforge-client.toml` 的 `showLoadWarnings` 临时改为 `false`（原文件备份在 `test-logs/e2e/backup/neoforge-client.toml.before-e2e/`；E2E 结束后恢复为 `true`）。
- 首次启动带 jar 时 NeoForge 会以完整注释模板重写 `savesync-common.toml`（日志 `is not correct. Correcting`）；关键键值（`managedRemotes`、`autoPull/autoPush`、`branch`）保持不变，可用 `runs/e2e-sync-01/savesync-common.toml.after-neoforge-corrected` 对照。
- 退出世界必须走正常流程（Esc → “保存并退回到标题屏幕”，或点窗口关闭/退出游戏让 integrated server 正常停止）；**不要** `Stop-Process` 强杀（不会触发 `ServerStoppedEvent`/autoPush）。
- 判读日志：`-test\logs\latest.log`（`[SaveSync]` 行：启动扫描完成/进入受管世界/世界已关闭…）；`-test\logs\savesync.log`（`[CORE]` 行：`[STARTUP] fetch…`、`BEHIND_CLEAN → FAST_FORWARDED`、`[END]`、`[PUSH_BATCH]`、`PUSH_DONE` 等，UTF-8）。`Log.log` 的 `[TAG]` 行只写 `savesync.log`，不写 stdout/latest.log。
- 其它：`/savesync status|scan|list|pull|push|retry|init|config|help`；世界打开期间对当前存档的 pull/push/retry/init 应被拒绝，只读命令可用。
- E2E 结束后恢复 `-test\config\neoforge-client.toml`；`-test\mods\savesync-0.1.0.jar` 是否保留由 lead 决定；`E:\save-sync-mod-test\e2e\backup\` 的 SyncE2E 备份可在需要时用于回滚（27MB）。
