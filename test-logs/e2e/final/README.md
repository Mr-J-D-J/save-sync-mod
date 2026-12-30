# E2E 精选证据索引（test-logs/e2e/final）

报告全文：`docs/E2E-REPORT.md`（本目录 `E2E-REPORT.md` 为副本，以 docs 下为准）。
updated: 2026-12-30 13:30 +08:00

## 一、旧最终 jar `FE21ACD6`（253149B，2026-12-29 19:56:11，75/75 测试绿，main `e015662`）基线复测（2026-12-30 12:58–13:16）

机器可读汇总：`FE21ACD6-analysis.json`（A/A2/B/B2/C/D 判定与时间线）；日志摘录 `FE21ACD6-savesync-extract.log`、`FE21ACD6-latest-extract.txt`。
原始运行目录：`test-logs/e2e/runs/{e2e-final-01,e2e-final-02,e2e-final-c-plain,e2e-final-c-other}/`（含完整 `state/`、stdout、latest/savesync 日志副本、未压缩 PNG）。

| 结论 | 关键事实 | 截图/证据文件 |
|---|---|---|
| **A PASS** | `e2e-final-01`（pid 3376）：12:59:04 fetch → 12:59:05 `BEHIND_CLEAN 58d471e1→60f91af5` → `FAST_FORWARDED`；marker/refs 12:59:05.900；`进入受管世界` 12:59:06；`session.lock` 12:59:06.283；世界加载 12:59:24.643；HEAD=`60f91af5`=远端 | `F01-a-inworld.jpg`、`FE21ACD6-savesync-extract.log` |
| **A2 PASS** | `e2e-final-02`：13:12:05 `UP_TO_DATE_CLEAN local=ff18631d remote=ff18631d` → 13:12:06 门禁放行；世界打开后 `.git` 写入 0（12:12:06.160 之后无变更）；只读命令/拒绝路径前后 `.git` 129 文件 0 变更 | `F02-a2-inworld-second-start.jpg`、`FE21ACD6-analysis.json` |
| **B PASS ×2** | ① 13:02:53 世界关闭→END 17 files→commit `ff18631d`→13:02:57 PUSH_DONE/END 完成/推送成功；本地=origin/main=bare=`ff18631d`，clean，禁传 0。② 13:15:57 退出→commit `29bae270`→13:16:01 push 成功，本地=远端=`29bae270`，clean。随后退出游戏日志有 `客户端退出：等待后台同步任务最多 20000 ms …`→`SaveSync 已退出。` | `FE21ACD6-savesync-extract.log`、`FE21ACD6-analysis.json` |
| **C PASS** | `PlainWorld`：无门禁进入；退出日志“该存档不是受管存档…忽略自动推送”；无 .git；83→90 文件（19 项 vanilla 保存，同 baseline-02）；远端不变。`OtherRemoteWorld`：无门禁进入；退出同忽略日志；84→91 文件（19 项 vanilla）；`.git` 87 文件 **0 变化**；HEAD `c6e0ccea`/origin/other bare/sync bare 均不变 | `FC1-plainworld-inworld.jpg`、`FC2-otherremote-inworld.jpg`、`FE21ACD6-analysis.json` |
| **D PASS**（小瑕疵） | 标题 `SaveSync 存档同步` 按钮→存档屏（7 存档分类；SyncE2E 受管可同步）；暂停菜单 `SaveSync` 按钮；`模组→SaveSync→配置→SaveSync 公共配置→general 编辑` 可达；`/savesync status|scan|list|config` 回显正常；世界内 `pull/push/retry` 正确拒绝。**小瑕疵**：Config 屏分组/选项标题显示未翻译 key `savesync.configuration.*`（tooltip/值已中文） | `F01-d-*.jpg`（status/scan/pause/mods/config/savesync screen）、`F02-d-*.jpg`（list/config/pull 拒绝/push 拒绝/retry 拒绝） |

## 二、旧候选 `2FD8EE8E`（19:23:16，251838B）补充证据

- A（12-29 19:27）：`A-savesync.log`、`A-analysis.json`、`A-latest-log-extract.txt`、`marker-from-device-b.txt`、`remote-main-sha.txt`（历史 remote `edc35cf`）、`state-pre/in-world` 摘要与 gzip。
- B（12-30 12:50 用户解锁后正常退出世界触发）：`candidate-2FD8EE8E-B-commit-stat.txt`（commit `b42afda8…`，18 files/195 insertions）、`candidate-2FD8EE8E-log.txt`、`candidate-2FD8EE8E-savesync.log`、`candidate-2FD8EE8E-state-post.json`。完整历史 bundle 在 `E:\save-sync-mod-test\e2e\preserved\candidate-2FD8EE8E\candidate-main.bundle`（14.7MB，含 b42afda）。
- 说明：候选日志止于 `[PUSH_BATCH] … commit=b42afda8`，缺后续 `PUSH_DONE/[END]/已退出`（原因：push 进行中游戏进程被结束，remote ref 12:50:16 已更新且本地 clean）；详见报告 §12.6。

## 三、基线烟测 / 环境

- `01-baseline-plainworld.jpg`、`02-baseline-inworld-after-escape.jpg`、`03-baseline-title-after-savequit.jpg`、`baseline-02-log-extract.txt`（旧占位 jar 进/退 PlainWorld）。
- `setup-state.json`（12-29 首轮 setup）、`state-pre/in-world-summary.json` + `*.json.gz`（首轮 state 全量）、`C-analysis-controls.json`（首轮扫描未触碰对照）。
- 2026-12-30 基线各 run 的 setup 在 `runs/e2e-final-01/setup-state.json`；state 在 `runs/e2e-final-01/state/` 等。

## 四、2026-12-30 新需求（T9/T10/T13/T14；候选 jar 5CC9F63F / 5E9E1F12 / EC4F24BC；报告 §14）

机器可读汇总：`NEW-analysis.json`。原始运行目录：`test-logs/e2e/runs/{e2e-new-00d-config-existing,e2e-new-01,e2e-new-02-freshconfig,e2e-new-03-freshconfig,e2e-new-gate-cancel,e2e-new-gate-timeout,e2e-new-c01,e2e-new-c02}/`。

| 项 | 结果 | 证据文件 |
|---|---|---|
| fresh-install 无 config 首次启动 | **PASS（5E9E1F12 / EC4F24BC，修复后）**；旧 FE21ACD6/5CC9F63F 复现 NPE 崩溃（`runs/e2e-new-00-config/crash/`、`e2e-new-00b-config/crash/`、`e2e-new-00c-oldjar-default/crash/`） | `NEW-fresh-default-EC4F24BC-generated.toml`、`NEW-03-fresh-config-installed-list.jpg` |
| Config 界面翻译修复 | **PASS**（无 raw `savesync.configuration.*`） | `NEW-01-config-list-translated.jpg`、`NEW-02-config-general-edit-translated.jpg` |
| 门禁 20s 倒计时/进度条 + 取消确认/继续等待/中止返回 + 超时“无法连接 GitHub” | **PASS（5E9E1F12）** | `NEW-04`…`NEW-11`；`NEW-savesync-extract.log` |
| helper 独占 + 退出游戏后独立 push + 托盘日志 | **PASS（5CC9F63F、EC4F24BC）** | `NEW-12-helper-exclusive-title-after-savequit.jpg`、`NEW-helper-5CC9F63F-exclusive.log`、`NEW-helper-EC4F24BC-c01c02.log` |
| 慢推冲突界面 / 等待 / 再次点击冲突 / 取消回执 UI / 取消后再进入 | **PASS（EC4F24BC）** | `NEW-13`…`NEW-18`、`NEW-cancel-ack.json`、`NEW-cancel-control.json` |
| **取消后实际 push 未终止（阻断 BUG）** | **FAIL（EC4F24BC；core-h 修复中）**：CANCELLED ack/state/journal 报 0 批已推/1 批待推，但 14:00:51 远端与 origin/main 被更新为 2097c330 | `NEW-cancel-journal-CANCELLED.json`、`NEW-cancel-origin-main-reflog.txt`、`NEW-cancel-slow-push-hook.log`、`NEW-helper-EC4F24BC-c01c02.log`、`runs/e2e-new-c02/cancel-evidence/` |
| T14 TIMED_OUT/journal/续推/续取消/ACK 超时 | **未执行（待修复后新 jar）** | 复测清单见报告 §14.10 |

## 五、脚本

`scripts/e2e/{Setup-E2E,Launch-TestInstance,Capture-E2EState,Wait-DesktopUnlock,Enable-SlowPush,Disable-SlowPush,Start-BlackholePort}.ps1` 与 `scripts/e2e/README.md`。
**注意**：`run` 目录中的未压缩 PNG 与 `backup/` 大文件不在本目录（按体积控制不纳入提交）；本目录含旧基线+新需求证据约 4.4MB / 76 文件。

## 五、最终候选 C88F1EC6（2026-12-30 18:23 追加）
- 最终 jar = C88F1EC6…（392151B，18:08:43，clean build 159/159，main 992b5549）。实机：fresh-config PASS（18:09:04 生成 8327B）；A/helper 启动 PASS（e2e-fix-c01：d336b3d0→7d786a56 FAST_FORWARDED，helper 11204 WAITING）；随后 18:13 桌面锁屏，慢推取消 G-03 实机复测 BLOCKED（hook 120s 已装未触发、remote 仍 7d786a56、无 UI 输入/未强杀）。新增：NEW-fresh-default-C88F1EC6-generated.toml、NEW-C88F1EC6-fresh-analysis.json、NEW-C88F1EC6-c01-pull-and-helper.log、NEW-C88F1EC6-c01-helper-state-paused.json、NEW-C88F1EC6-lockscreen-block.txt、NEW-C88F1EC6-final-status.json、FINAL-automation-run-g5-180549-G-group.log；详见报告 §15。


## 六、安全收尾（18:36）
锁屏持续未解锁，最终发布完成后按 lead 指示收尾：仅强杀测试 helper 11204→游戏 21968；移除 slow hook；假 token 无；managedRemotes=本地 bare；SyncE2E reset+clean 至 7d786a56 clean；helper state 归档后清理（helper log 保留）；仅剩 Gradle daemon（非游戏/helper）；E free ~846MB。**最终 jar C88F1EC6 的慢推取消实机复测=BLOCKED/未执行（现场已安全清理）**；见报告 §15.8、NEW-C88F1EC6-cleanup.txt、NEW-C88F1EC6-final-status.json。


## 七、归档重开（T19，2026-12-30 晚；报告 §16）
- **最终 jar ACD654C0**（527,719B；clean build 21:27:18 与候选字节一致；222/222 tests，38 suites；含 ArchiveLauncher Windows TLS arg）；真实 Structure-1 非 main 分支 archive-e2e（v3 workflow blob b8b924dc…；root seq0 tip 8a73483…）——**CLI worker 真实验证 PASS**：run 52757949599 success；C=adf4db23…；tag 0-adf4db23…-SaveSync-2026-12-30-21.15；release 503958906（0-part-001.zip 1,951,189B + 0-SHA256SUMS.txt 81B；SHA 校验/zip 23 文件/排除违规 0）；archive-e2e=C；main 384914a 未变；本地 HEAD=C/seq1/clean/root 单提交；worker RELEASE_READY→FORCE_PUSH→FINALIZE→COMPLETED→NOTIFY trayShown=true→DONE。workflow-h 独立 48/48 核对 PASS。
- **真实 ADOPT CLI PASS**：ArchiveOldLocal 旧 bc9f08af/seq0 → 备份 ArchiveOldLocal-seq0-20261230-212314（78 files、.git、HEAD/旧 marker hash 与快照一致）→ 新 HEAD=C/seq1/clean；tmp 空；op COMPLETED/SWAPPED；NOTIFY trayShown=true。
- **run1 失败（workflow v2 bug）**：run 52755356828；draft release id 无法解析；worker 正确 FAILED+清理 staging/半成品 release、本地/远端未改、trayShown=true。workflow-h v3 修复后 run2 成功。
- **UI 实机未执行（BLOCKED by lock screen）**：/savesync archive、5s 确认、Block 屏、Mismatch/ADOPT 屏、进入重开存档均未做（桌面 LockApp 20:39–21:26+）。
- 证据：T19-archive-* 文件；原始 runs/archive-e2e/{run1-failed-state,run-52755356828-logs,run2-cli-archive,run3-cli-adopt}；详见 §16.8。

