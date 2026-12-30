# SaveSync 部署、导入与 D 盘适配计划（DEPLOYMENT）

> **⚠ 备份删除通知（2026-12-30 22:00）**：按用户要求，`D:\save-sync-backup-20261230\`（含 `联机` 临时备份、`Structure-1-pre-archive-20261230.bundle`、旧 JAR 备份）已删除；用户自备网盘存档备份。下文 §D 等处提到该备份“存在/可用于回滚”的描述仅作历史记录，**现已不存在**，不要再依赖该路径。详见 [BACKUP-REMOVAL-20261230.md](BACKUP-REMOVAL-20261230.md)。

> 受众：项目维护者 / 服主。本文记录 **已完成** 的 E 盘实验副本初始化与 `Structure-1` 导入、`-test` 实例验证方法，以及 **D 盘原始存档适配（已于 2026-12-30 18:22–18:24 执行完成；正式游戏首次启动仍待用户验收）**。下文 §D 保留原审批计划并补充执行结果/回滚说明。
>
> 最后更新：2026-12-30 18:40 +08:00（含 2026-12-30 追加：PCL 跨版本扫描默认关闭、门禁 20 秒超时/取消确认、独立 helper + 托盘通知、冲突保护、journal/续推/续取消、helper 总超时（T10–T14）；验证状态见各报告，未实测项已标注）。导入的权威细节与逐项证据见 [SAVE-REPO-IMPORT.md](SAVE-REPO-IMPORT.md)；E2E 见 [E2E-REPORT.md](E2E-REPORT.md)；验收见 [TEST-REPORT.md](TEST-REPORT.md)；helper 见 [HELPER-NOTES.md](HELPER-NOTES.md)；玩家操作见 [USER-GUIDE.md](USER-GUIDE.md)；安全见 [SECURITY.md](SECURITY.md)。

## 目录

1. [范围与红线](#范围与红线)
2. [环境快照（2026-12-29）](#环境快照2026-12-29)
3. [E 盘实验副本初始化与 Structure-1 导入](#e-盘实验副本初始化与-structure-1-导入)
4. [导入结果与独立验证](#导入结果与独立验证)
5. [只读复核命令](#只读复核命令)
6. [`-test` 实例：实机 E2E 验证](#-test-实例实机-e2e-验证)
7. [D 盘原始存档适配计划（已于 2026-12-30 执行完成）](#d-盘原始存档适配计划待用户最终确认后执行)
8. [正式实例上线清单（D 适配确认后）](#正式实例上线清单d-适配确认后)
9. [新设备 / 新玩家加入](#新设备--新玩家加入)
10. [脚本与证据索引](#脚本与证据索引)
11. [回滚、重试与空间注意](#回滚重试与空间注意)
12. [当前验证状态与未验证项](#当前验证状态与未验证项)
13. [归档重开（Archive & Reopen）部署与仓库设置](#归档重开archive--reopen部署与仓库设置)

---

## 范围与红线

**已完成（有日志证据）**

- 存档仓 `https://github.com/Mr-J-D-J/Structure-1`：**public**、默认分支 `main`；由 `scripts/save-repo-seed/Import-SaveRepo.ps1` 从 E 盘实验副本 `E:\save-sync-save-copy\联机` 初始化并分批导入；`main = 4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`；独立 `Verify-SaveRepo.ps1` **41/41 通过**。
- E 盘实验副本：已初始化为受管 Git 仓（`.git` 2083 MiB、`.gitignore` 受管块），原 4294 个存档文件 size+SHA-256 与导入前快照一致（只新增 `.git/` 与 `.gitignore`）。
- `-test` 实例（`…\versions\1.21.1-NeoForge_21.1.268-test`）：真实客户端 E2E 的 **A/B/C 已 PASS、D 基本 PASS（配置界面分组标题有未翻译 key 的 UI 小瑕疵）**——2026-12-30 解锁后用**最终 jar `FE21ACD6…`** 复测（`e2e-final-01`、`e2e-final-02`、`e2e-final-c-plain`、`e2e-final-c-other`）；旧候选 `2FD8EE8E` 的 A/B 也 PASS。详见 [E2E-REPORT.md](E2E-REPORT.md) 与 `test-logs/e2e/`。**2026-12-30 追加的新功能**（20s 门禁倒计时/取消/超时、独立 helper + 托盘、helper 冲突保护）需用**新 jar** 另行实测，见本文 §6 与 E2E-REPORT 的新章节。
- 全量测试/验收/运行时 harness：**最终全量 `run-full-195008.log` 75/75 PASS**（acceptance 28 + core 17 + mod 28 + smoke 2；0 failed/skipped；`BUILD SUCCESSFUL`）；组成：A 7 + B 16 + C 3 + D 2 = acceptance 28。`docs/logs/build-release.log`：`gradlew clean build --no-build-cache` 重新编译并重跑 13 suites / **75 tests / 75 passed / 0 failed / 0 skipped**，JAR 253,149 B、SHA-256 `FE21ACD6…`，与启用缓存的 clean build 字节一致。运行时 harness `mod-h-runtime-harness.log` 33/33 PASS。历史：旧 `run-b2-193445` 的 5 项失败含 1 项真实产品缺陷（D-05 历史误跟踪清理时 autoPush 暂存失败，core-h 已修复并复测）及其它夹具/并发干扰；另修复 `extraExcludeRules` 未拒绝 `.sync-chunks` 保护路径的缺陷；修复后 `run-b3-193757` 验收重跑 21/21 PASS。详细缺陷/修复见 [TEST-REPORT.md](TEST-REPORT.md) §3–§5。

**未执行 / 红线**

- ✅ **D 盘原始存档已适配（2026-12-30 18:22–18:24，lead D GO）**：先只读备份到 `D:\save-sync-backup-20261230\联机`（4294 文件 / 3,079,692,805 B，全量 SHA-256 一致），再仅向 `…\saves\联机` 新增 `.git`（1613 文件 / 2083 MiB）与 `.gitignore`；`git status` clean、`HEAD=4678a4d`、`git fsck` 通过、原 4294 文件一字节未改。正式实例 `…\versions\1.21.1-NeoForge_21.1.268` 已装入最终 jar `C88F1EC6…` 与 `config\savesync-token.txt`，未预置 TOML、**未启动正式游戏**。执行证据：`test-logs/d-adapt/report.md`、`dgo-*.json`。**不要重复执行适配**；回滚见 §D。
- ❌ 未在正式实例启用模组自动同步；未验证模组运行时经真实 GitHub HTTPS（带 token）的 fetch/push（真实 HTTPS token 写入只由 seeder 的临时 probe 分支推送/删除与 6 批全量导入证明，`test-logs/seed/probe.log` / `import.log`）。
- ⏳ **2026-12-30 新功能（PCL 默认关闭/20s 门禁/helper/冲突保护）**：编写本文时新版代码与新 jar 尚在落盘/构建；其验证状态（单测、helper harness、新版 E2E、最终 jar SHA）以 [TEST-REPORT.md](TEST-REPORT.md)、[HELPER-NOTES.md](HELPER-NOTES.md)、[E2E-REPORT.md](E2E-REPORT.md) 与 `docs/logs/build-release.log` 最新版为准；**未实测的项不会写成已通过**。
- ❌ 不向模组源码仓 `Mr-J-D-J/save-sync-mod` 写入 token/存档；源码仓由维护者用 **SSH** 提交，token 只授权 `Structure-1`。
- ❌ 不向 `Structure-1` 推送 `voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`；不 force push；不重写已共享的 `main` 历史。
- ❌ 不在文档/日志/提交/聊天中写入 token 或 base64 认证串；开发 token `E:\save-sync-mod-secrets\github-token.txt`（93 B）只允许脚本静默读取。
- ❌ 不在 E 盘再复制完整存档 / 运行 `git gc`（E 当时仅余约 0.87–0.94 GiB）。

---

## 环境快照（2026-12-29）

| 位置 | 作用 | 当前状态 |
| --- | --- | --- |
| `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268` | **正式实例**（原版实例，`saves\联机` 为 D 原始存档） | **已适配（2026-12-30 18:22–18:24）**：新增 `.git`/`.gitignore`（原 4294 文件未改）；已装最终 jar `C88F1EC6…` + token；**未首次启动** |
| `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test` | 实机验证实例（`saves\SyncE2E`、`PlainWorld`、`OtherRemoteWorld`、`Arnis World 1`、`测试` 等） | E2E 用；装有测试 jar；配置文件 `config\savesync-common.toml` 的 `managedRemotes` 指向**本地 bare**（不是 Structure-1）；E2E 期间临时改过 `neoforge-client.toml` 的 `showLoadWarnings`（原文件已备份） |
| `E:\save-sync-save-copy\联机` | E 盘实验存档副本（由 D 存档复制而来，用于先做导入实验） | 已初始化 Git 并完成导入；`HEAD = main = 4678a4d…`；working tree clean；`.git` 2083 MiB；E 盘 free ≈ 887–940 MiB（波动） |
| `E:\save-sync-mod-test\e2e\` | E2E 数据：本地 bare remote、device-b、manifests、state | 可重建（`Setup-E2E.ps1`）；**不是** Structure-1 |
| `E:\save-sync-mod-test\seed-repo\verify-clone` | Verify 的公开 partial clone（`--filter=blob:none`，0.1 MiB） | 只读验证用 |
| `E:\JavaProjects\save-sync-mod` | 模组项目仓库（源码、脚本、`test-logs/`、`docs/`） | 构建/提交用；E 盘空间紧张，**勿复制大文件进来** |
| `https://github.com/Mr-J-D-J/Structure-1` | 公开存档仓 | `main = 4678a4d…`，6 commits，4231 files / 2,190,312,624 B（2,088.84 MiB）；只有 `main` 分支 |
| `https://github.com/Mr-J-D-J/save-sync-mod` | 公开模组源码仓 | 维护者 SSH 推送；token 对其无效（仅 Structure-1） |
| `E:\save-sync-mod-secrets\github-token.txt` | 开发/验收脚本用 token（93 B） | 只由脚本读取；不入 Git/日志/文档/公开包；**不是模组默认路径** |
| `build/libs/savesync-0.1.0.jar` | 模组产物 | **最终包**：19:56:11 构建，253,149 B，SHA-256 `FE21ACD6F56EF89B36E1961D2D5E923E3DF3CA17EA524C46729B71B7B98E5AF3`（以 `docs/logs/build-release.log` 记录为准）；**尚未实机复测**；E2E A 用的是旧候选 `2FD8EE8E`（19:23，251,838 B） |
| 模组源码仓 `main` | 最终交付提交 | **`20001ec`**（`docs: record GitHub Actions CI run #6 success and Linux test scope in build-release.log`；代码/构建/测试提交链 `b8cb227` → `bc02983` → `6e29ccf` → `e015662`，其后 `b6238c9`、`28c271d`、`2661d88`、`20001ec` 仅测试可移植/文档/CI 记录）；全量 clean build **13 suites / 75 tests / 75 passed**、4m 23s；CI #6 / #7 SUCCESS | 

---

## E 盘实验副本初始化与 Structure-1 导入

> 以下是**已完成**的流程摘要；逐项命令、参数、日志与异常处理以 [SAVE-REPO-IMPORT.md](SAVE-REPO-IMPORT.md) 为准。

### 1. 前置

- E 副本 `E:\save-sync-save-copy\联机` 初始为**无 `.git`、无 `.gitignore`、无 `.sync-chunks`** 的普通存档；共 4,294 个文件 / 3,079,692,805 B（2,937.02 MiB）。
- `voxy/` 46 个文件 / 889,263,166 B（848.07 MiB）；其他受管排除 18 个 / 117,193 B（`level.dat_old`、`session.lock`、`serverconfig/*.bak` ×16）；**候选 4,231 个 / 2,190,312,624 B（2,088.84 MiB）**（4,230 个非 voxy 非排除文件 + 新增 `.gitignore` 178 B）。
- 非 voxy 候选里**没有 ≥40 MiB 的文件**（最大 `region/r.4.-8.mca` 16,977,920 B = 16.19 MiB）；因此本次 raw 导入**无需分片**、未生成 `.sync-chunks/`（分片/还原逻辑由验收测试单独验证）。
- 远端 `Structure-1` 当时为空仓（`git ls-remote --heads` 无 ref）；`private=false, visibility=public, default_branch=main`。
- 空间：E 导入前 free 3,017.8 MiB；脚本 `-MinFreeMiB 600`；独立 watcher 全程最低 600.9 MiB（与其他并发任务波动有关）。

### 2. 脚本

| 脚本 | 作用 |
| --- | --- |
| `scripts/save-repo-seed/Import-SaveRepo.ps1` | `-Action Plan`：只读扫描 + 贪心分批计划（写 `plan.json`，不写存档）；`-Action Run`：按需 `git init`、写受管排除块、`--local` Git 配置、逐批仅 add 明确候选路径 → commit → push、空间守卫、失败保留本地 commit 可续跑、远端清理（default_branch/probe）。**UTF-8 with BOM**（Windows PowerShell 5.1 才能正确解析默认路径中的中文 `联机`） |
| `scripts/save-repo-seed/Verify-SaveRepo.ps1` | 独立验证：本地工作树/分支/提交链、树计数/**字节**/最大 blob、禁传路径、受管排除块、远端 `ls-remote`、公开 partial clone 的提交链与树、GitHub API 元数据（`private=false`、`default_branch=main`、`visibility=public`）、token 不泄漏、E 盘空间。只读，不改存档/远端 |

**安全设计（脚本）**

- token 仅从 `E:\save-sync-mod-secrets\github-token.txt` 读入进程内存，经子进程环境 `GIT_CONFIG_COUNT=1` / `GIT_CONFIG_KEY_0=http.https://github.com/.extraHeader` / `GIT_CONFIG_VALUE_0=AUTHORIZATION: basic <base64>` 注入；**不进 argv、remote URL、`.git/config`、日志**；所有捕获输出脱敏（token / base64 / `AUTHORIZATION: basic …` / URL userinfo）。
- 只 `git add` 明确候选路径（NUL 分隔 pathspec 文件），**从不 `git add -A`**；内建排除与 `core/ManagedExcludes.java` 一致（`voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`；保护 `!.sync-chunks/`）。
- 每批 **≤512 MiB 且 ≤1500 文件**，逐批 commit 后推 `refs/heads/main`，**不用 `--force`**；失败即停，保留本地 commit；重跑 `-Action Run` 先补推 pending 再继续。
- 仅 `--local` 配置：`user.name=SaveSync`、`user.email=savesync@localhost`、`autocrlf=false`、`quotepath=false`、`longpaths=true`、`gc.auto=0`、`commit.gpgsign=false`；`origin` 仅 `https://github.com/Mr-J-D-J/Structure-1.git`（无凭据）。
- 空间守卫：每批 staging 前要求 `free − (批字节×1.04 + 64 MiB) ≥ 600 MiB`，否则 `SPACE_LOW` 停；push 后若 `free < 600` 也在安全边界停。

### 3. 实际执行的命令

```powershell
# 1) 只读规划（先看候选/批次数/最大 blob；不写存档）
powershell -NoProfile -ExecutionPolicy Bypass -File E:\JavaProjects\save-sync-mod\scripts\save-repo-seed\Import-SaveRepo.ps1 -Action Plan

# 2) 正式导入（可续跑；失败后原命令重跑即可）
powershell -NoProfile -ExecutionPolicy Bypass -File E:\JavaProjects\save-sync-mod\scripts\save-repo-seed\Import-SaveRepo.ps1 -Action Run

# 3) 独立验证（只读；退出码 0 = 全部通过）
powershell -NoProfile -ExecutionPolicy Bypass -File E:\JavaProjects\save-sync-mod\scripts\save-repo-seed\Verify-SaveRepo.ps1 -SaveRoot 'E:\save-sync-save-copy\联机'
```

- 默认参数：`-SaveRoot 'E:\save-sync-save-copy\联机'`、`-RemoteUrl 'https://github.com/Mr-J-D-J/Structure-1.git'`、`-TokenFile 'E:\save-sync-mod-secrets\github-token.txt'`、`-BatchMiB 512`、`-BatchMaxFiles 1500`、`-MinFreeMiB 600`、`-GitHubRepo 'Mr-J-D-J/Structure-1'`。
- 日志/状态：`test-logs/seed/{plan.json,state.json,import.log,space.log,space-watch.log,verify.log,verify.json,before-after-compare.log,probe.log}`。
- 本次正式导入因 #1 UTF-8 编码问题在 init 前失败一次（无副作用），修正为 UTF-8 with BOM 后重启成功（`import-attempt1-utf8-literal.log`）。

### 4. 空仓首推的特殊处理（已清理）

GitHub 空仓首次 push 到 `refs/heads/main` 时，远端 `HEAD` 可能指向临时 probe 分支（`probe/seeder-h-…`），导致默认分支不是 `main`、probe 分支无法按普通 ref 删除。脚本处理：先把 `main` 推上去 → 通过 GitHub API 把 `default_branch` 改回 `main` → 删除 probe 分支 → 验证 `probeCleanupVerified=true`、远端只剩 `refs/heads/main`。详见 SAVE-REPO-IMPORT §5；`state.json` 中 `defaultsFixed=true`、`probeCleanupVerified=true`。

---

## 导入结果与独立验证

**结果摘要**（`docs/SAVE-REPO-IMPORT.md` §1/§7；`test-logs/seed/verify.json`）：

| 项 | 结果 |
| --- | --- |
| 提交链 | 6 个提交 `Auto sync batch 1/6 … 6/6`；作者 `SaveSync <savesync@localhost>`；`HEAD = 4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a` |
| 远端 | 仅 `refs/heads/main = 4678a4d…`（= 本地 HEAD）；probe 分支已删；`private=false, visibility=public, default_branch=main` |
| 内容 | **4,231 文件 / 2,190,312,624 B（2,088.84 MiB）**；index、工作树候选、提交树、公开 partial clone 树四方一致 |
| 最大 blob | `16,977,920 B`（16.19 MiB）`region/r.4.-8.mca`；无 ≥40 MiB 候选（故无 `.sync-chunks/` 条目） |
| 禁传路径 | `voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`、`.git` 在 index/commit/远端 clone 树中 **0 条** |
| 被忽略且不在树内 | 64 条 = `voxy/` 46 + `session.lock` 1 + `*.bak` 16 + `level.dat_old` 1 |
| 原存档未改动 | 4,294/4,294 文件 size+SHA-256 与导入前快照一致；工作树仅新增 `.gitignore`（`.git/` 除外） |
| 独立验证 | `Verify-SaveRepo.ps1` **passed=41, failed=0**（11:41:49Z–11:42:18Z） |
| GitHub API `size` | 验证时 `size_kb=0`（GitHub 异步统计未刷新，**不要解读为空仓/未上传**；文件数/提交/树内容以 `ls-remote` 与公开 partial clone 为准） |
| E 盘 | 导入后 free 887.1 MiB、`.git` 2083 MiB；验证时 907.8 MiB；之后随其他任务在 739.8–940.2 MiB 波动 |

**批次表**（`test-logs/seed/state.json`）：

| 批 | 文件数 | 字节 | 提交 SHA（短） | 推送 |
| --- | ---: | ---: | --- | --- |
| 1 | 819 | 535,791,828 | `a13c2ac` | ✅ |
| 2 | 159 | 535,937,024 | `6de2929` | ✅ |
| 3 | 1168 | 530,963,839 | `5274a60` | ✅ |
| 4 | 236 | 536,420,352 | `db32726` | ✅ |
| 5 | 1500 | 49,774,159 | `34d8c69` | ✅ |
| 6 | 349 | 1,425,422 | `4678a4d` | ✅ |
| **合计** | **4231** | **2,190,312,624（2,088.84 MiB）** | | **6/6** |

**一句话**：只把非 voxy 的 **4,231 个文件 / 2,088.84 MiB** 分 6 批推到了公开仓 `Structure-1` 的 `main`；`voxy/`（46 文件 / 889 MB）与锁/日志/备份留在本地未上传；**不是**把整个 3.08 GB 副本都传了上去。

---

## 只读复核命令

```powershell
$save = 'E:\save-sync-save-copy\联机'

git -C $save status --porcelain=v1                       # 应为空
git -C $save log --reverse --format='%h %s'              # 6 条 Auto sync batch i/6
git -C $save log --oneline -1                            # 4678a4d…
git -C $save remote -v                                   # origin 仅 https://github.com/Mr-J-D-J/Structure-1.git
git -C $save ls-remote --heads origin                    # 仅 refs/heads/main@4678a4d…
git --git-dir="$save\.git" ls-files | Measure-Object -Line   # 4231
git -C $save ls-files | Select-String -Pattern '(^|/)(voxy|logs|crash-reports)/|session\.lock|level\.dat_old|\.DS_Store|Thumbs\.db|\.tmp$|\.log$|\.bak$'   # 应为空
Get-ChildItem (Join-Path $save 'voxy') -Recurse -File | Measure-Object -Property Length -Sum   # 46 个 / 889263166 B 仍在本地
```

只读复核时避免在游戏打开该存档期间对工作树跑会写 `.git/index` stat cache 的 `git status`（模组自己的只读命令已加 `GIT_OPTIONAL_LOCKS=0`；外部手工命令不会）。需要严格只读取证可参考 `scripts/e2e/Capture-E2EState.ps1 -SafeGit` 的口径。

---

## `-test` 实例：实机 E2E 验证

> 目标是用户指定的测试实例 `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test`，**不是**正式实例，也**不是** Structure-1（E2E 全部使用本地 bare remote / 无 token 的测试数据）。

### 数据布局（`Setup-E2E.ps1` 重建）

- `-test\saves\SyncE2E`：受管测试世界（有 `.git`，`origin = E:/save-sync-mod-test/e2e/remote/savesync-e2e.git`；`main` 初始比本地多 1 个 marker 提交，使打开时必触发 `BEHIND_CLEAN → FAST_FORWARDED`）。
- `-test\saves\PlainWorld`：无 `.git`（对照：不应被拦截/不应被写）。
- `-test\saves\OtherRemoteWorld`：有 `.git`，`origin = E:/save-sync-mod-test/e2e/remote/other-not-managed.git`（不在 allowlist；对照：不应被拦截/不应被写）。
- `E:\save-sync-mod-test\e2e\remote\{savesync-e2e,other-not-managed}.git`：本地 bare remote。
- `E:\save-sync-mod-test\e2e\device-b\SyncE2E`：设备 B 克隆（提交 marker 并 push，使 remote 领先）。
- `-test\config\savesync-common.toml`：`enabled=true, autoPull=true, autoPush=true, branch=main, managedRemotes=["E:/save-sync-mod-test/e2e/remote/savesync-e2e.git"]`，`includePclVersionSaves=false`（2026-12-30 新默认；E2E 世界都在当前实例 `saves/` 下，不受影响）；**与正式/Structure-1 配置不同**，不要复制到正式实例。新 jar 的 `[git].startupTimeoutSeconds`/`[helper].*` 使用默认（20 / true / 15），有新键后该文件由 NeoForge 规范化补齐。
- `test-logs/e2e/backup/`：改动 `-test` 前的清单/config 备份；`test-logs/e2e/runs/<RunId>/`：每次运行日志、jstack、截图、状态快照。

### 脚本

| 脚本 | 作用 |
| --- | --- |
| `scripts/e2e/Setup-E2E.ps1` | 可重复重建 `SyncE2E`/`PlainWorld`/`OtherRemoteWorld`、本地 bare remote、device-b；备份 `-test` 清单/config；`-ModJar` 可安装指定 jar 到 `-test\mods`（`-KeepExistingWorlds` 保留现有测试世界）。只动 E2E 专用数据，不触碰正式实例/原始存档 |
| `scripts/e2e/Launch-TestInstance.ps1` | 直读 PCL version JSON 组装 Java 命令并启动 `-test`（离线占位账号 `E2EPlayer`，不读 PCL 账号/token）；`-World SyncE2E` 走 `--quickPlaySingleplayer`；`-RunId`、`-DryRun` 等；输出到指定目录。会按解析路径去重 library（规避本机 version JSON 重复导致的 BootstrapLauncher 崩溃） |
| `scripts/e2e/Capture-E2EState.ps1` | 只读取证：`-RunId` + `-Phase pre\|after-pull\|in-world\|post\|post-push`；收集 HEAD/refs/远端 main/清单/`.git` 元数据/日志副本；`-SafeGit` 时不跑 worktree `git status` |
| `scripts/e2e/Wait-DesktopUnlock.ps1` | 只读轮询 Win32 前台窗口是否为 `LockApp`，锁屏期间禁止任何 UI 输入（不发送输入） |
| `scripts/acceptance/auth-probe.ps1` | 开发用非交互认证探针（`-Mode readonly` 或 `pushprobe`；`pushprobe` 推唯一临时分支后删除，需 lead 批准）；token 只进子进程环境、日志脱敏；**其默认 RepoUrl 是模组源码仓，不是 Structure-1**，不要把它的结果当作 Structure-1 写入证据（Structure-1 的写入证据是 seeder/`test-logs/seed/`） |
| `scripts/acceptance/snapshot-tree.ps1`、`compare-snapshots.ps1` | 目录快照与对比（E2E 前后未受管世界是否被改） |

### 运行步骤（复现）

```powershell
# 0) 确认没有 -test 游戏进程；建议先看/备份 -test
# 1) 重置 E2E 数据并装 jar（候选或最终 jar）
& 'E:\JavaProjects\save-sync-mod\scripts\e2e\Setup-E2E.ps1' -ModJar 'E:\JavaProjects\save-sync-mod\build\libs\savesync-0.1.0.jar'
# 2) 若 --quickPlay 被 NeoForge 加载警告页拦停：临时把 -test\config\neoforge-client.toml 的 showLoadWarnings 设 false（原文件已备份；E2E 后恢复）
# 3) 启动并进入受管世界
& 'E:\JavaProjects\save-sync-mod\scripts\e2e\Launch-TestInstance.ps1' -RunId 'e2e-final-01' -World 'SyncE2E'
# 4) 只读快照
& 'E:\JavaProjects\save-sync-mod\scripts\e2e\Capture-E2EState.ps1' -RunId 'e2e-final-01' -Phase 'pre' -SafeGit
& 'E:\JavaProjects\save-sync-mod\scripts\e2e\Capture-E2EState.ps1' -RunId 'e2e-final-01' -Phase 'in-world' -SafeGit
# 5) 解锁后：暂停菜单 →「保存并退回到标题屏幕」→ 看 logs\savesync.log 的 autoPush；再测 PlainWorld/OtherRemoteWorld/无 quickPlay 的标题按钮与 Mods 配置界面
```

### 当前结果（以 [E2E-REPORT.md](E2E-REPORT.md) 最新版为准）

**2026-12-30：解锁后已用最终 jar `FE21ACD6…` 完成 A/B/C/D 基线复测**（`e2e-final-01`、`e2e-final-02`、`e2e-final-c-plain`、`e2e-final-c-other`；证据在 `test-logs/e2e/runs/` 与 `test-logs/e2e/final/`；逐项以 E2E-REPORT 为准）：

| 项 | 结果（最终 jar FE21ACD6，2026-12-30） | 证据/说明 |
| --- | --- | --- |
| 基线 | 旧占位 jar 的 `baseline-02` 基线烟测 PASS（2026-12-29） | `test-logs/e2e/runs/baseline-02/` |
| **A**：打开受管 `SyncE2E` 前自动 `fetch` + 快进 | **PASS**（最终 jar FE21ACD6）：12:59:04 fetch → 12:59:05 `BEHIND_CLEAN local=58d471e1 remote=60f91af5` → `FAST_FORWARDED`/`merge --ff-only` → marker 12:59:05.900 → 12:59:06 门禁放行 → session.lock 12:59:06.283 → 12:59:24.643 世界加载；HEAD=远端=`60f91af5`。此前候选 `2FD8EE8E` 的 A 也 PASS（19:27:56–19:27:58） | `test-logs/e2e/runs/e2e-final-01/`、`e2e-final-02/`、`e2e-sync-01/` |
| **B**：退出世界后 autoPush | **PASS（两次）**（最终 jar FE21ACD6）：13:02:53 世界关闭 → END 17 files → commit `ff18631d` → `PUSH_DONE` 13:02:57 → 推送成功（本地=origin/main=bare=`ff18631d`，clean，禁传 0）；二次启动 `UP_TO_DATE_CLEAN ff18631d` 进入成功，13:15:57 退出 → commit `29bae270` → push 成功（本地=远端=`29bae270`）。旧候选 `2FD8EE8E` 的 B 也 PASS（用户 12-30 12:50 退出 → commit `b42afda` + 远端成功；因进程随后被结束，日志尾部缺 `PUSH_DONE`，已注明） | E2E-REPORT §5；`test-logs/e2e/runs/e2e-final-01/`、`e2e-final-02/` |
| **C**：非受管世界不被拦截/不被写 | **PASS**（最终 jar FE21ACD6）：`PlainWorld` 无门禁进入、退出日志“该存档不是受管存档…忽略自动推送”、无 `.git` 新增、83→90 文件（19 项 vanilla 保存，与 baseline-02 同类）；`OtherRemoteWorld` 直接进入、退出同忽略日志、84→91（19 项 vanilla）、**`.git` 0 文件变化（含 index）**、HEAD/origin/other bare main 全不变。SaveSync 屏分类：OtherRemoteWorld「未纳入·远程不在 allowlist」、PlainWorld「未纳入·无 .git」、SyncE2E「受管·可同步」 | `test-logs/e2e/runs/e2e-final-c-plain/`、`e2e-final-c-other/` |
| **D**：`/savesync` 命令与 Mods 配置界面 | **基本 PASS，有 1 个 UI 小瑕疵**：标题/暂停 `SaveSync` 按钮、`SaveSync` 存档屏、`模组→SaveSync→配置→SaveSync 公共配置` 均可打开；`/savesync status|scan|list|config` 回显正常；世界内 `pull/push/retry` 正确拒绝（“禁止拉取/覆盖/重置/提交/推送/补推，请先退出世界”）。**瑕疵**：配置屏的分组/选项标题显示未翻译 key `savesync.configuration.*`（tooltip/值已中文）；已告知 lead，建议 mod-h 补 lang；不阻塞 | `test-logs/e2e/runs/e2e-final-01/`（截图 ui-05…ui-13） |
| 世界打开期间无 SaveSync 归因 Git 写 | PASS（候选 `2FD8EE8E` 的 19:27 轮次：除 `.git/index` 外所有 `.git` mtime ≤19:27:57.759（世界加载前）；`index` 的额外 mtime 经查是 mod-h 外部只读 `git status` 刷新 stat cache 所致，非产品写） | E2E-REPORT §4.5 |

**2026-12-30 追加的新功能（T10–T14）实测结论（详见 E2E-REPORT §14–§15 与本文 §12）**：**已实机 PASS**——fresh-config 默认配置生成（最终 jar `C88F1EC6` 18:09 生成 8327B）、N1 默认扫描（启动扫描 7 个当前实例存档、无跨版本）、Config 界面翻译（无 raw key）、T10 门禁 20s 倒计时/取消确认/继续等待/取消中止/超时「无法连接 GitHub」（5E9E1F12）、helper 独占独立推送（退世界不推→退出游戏后 `GAME_EXITED→SYNC_DONE`、`PUSH_DONE`、`trayShown=true`、`DONE exit0`）、冲突界面/等待/再次冲突/取消 ack/返回/重新进入 UI（EC4F24BC）。**已修复/自动化回归 PASS**：慢 pre-receive 取消后 `git push` 未终止的发布阻断 bug（旧 EC4F24BC 复现）→ 杀进程树+只读对账+`outcomeUnknown`，G-03/G-04 PASS。**最终 jar `C88F1EC6` 实机已完成**：fresh-config PASS（18:09:04 生成 8327B 默认配置）、A 自动拉取+helper 启动 PASS（`e2e-fix-c01`：`BEHIND_CLEAN d336b3d0→7d786a56`→`FAST_FORWARDED`→进入世界；`helper 已启动 pid=11204`，state `WAITING_FOR_GAME_EXIT`、`traySupported=true`）。**未完成/未执行**：最终 jar 的 180s 慢推取消实机复测 = **BLOCKED by lock screen**（18:13 起桌面持续锁屏；e2e-h 18:36 安全收尾：仅终止测试 helper 11204/游戏 21968、移除 slow hook、清 helper state、SyncE2E reset+clean 至 `7d786a56`、无残留 game/helper 进程）、取消后重开 AHEAD 续推、T14 TIMED_OUT/journal/续推/续取消/ACK 超时实机、最终 jar 上 helper 完整独占推送（仅启动+WAITING；5CC9/EC4F PASS）、`outcomeUnknown` 真实网络故障、托盘气泡视觉；要点与证据：

| 新功能 | 计划验证 | 当前状态（写文档时） |
| --- | --- | --- |
| 门禁 20s 倒计时/进度条/阶段文字 | 正常路径截图；用黑洞 TCP 端口/短 `startupTimeoutSeconds` 触发超时；点取消→确认框→继续等待/中止 | **待实测**（新 jar 落盘后）；旧 jar 无此功能 |
| 取消确认 / 超时「无法连接 GitHub」警告 | 取消确认框两按钮；20s 超时警告（重试/返回，不打开世界、无「仍要进入」）；重试新周期 | **待实测** |
| 独立 helper + 托盘通知 | 进入后 `helper 已启动` 日志/进程；正常退出世界+退出游戏后 helper 独立 autoPush 至远端；`logs/savesync-helper.log` 的 `STAGE=…`、`traySupported=…` | **待实测**；托盘气泡是系统 UI，截图未必能抓到——若无法取证会如实写“日志支持、视觉未显示/未验证” |
| 冲突保护（helper 状态/取消 IPC） | 用 bare `hooks/pre-receive` sleep 构造慢推送 → 退出旧游戏 → helper 推送中启动新游戏点 SyncE2E → 冲突界面 → 等待返回 → 再点 → 取消 → 回执/helper 退出 → 再点进入；另测已完成路径 | **待实测**；ack 超时/已完成界面按新代码实际实现测 |
| `includePclVersionSaves=false` 默认 | 启动扫描统计不含其他 PCL 版本；`-test` 配置已是 false；E2E 世界都在当前实例下不受影响 | 由 test-h 单测/验收 + e2e 扫描日志覆盖（以 TEST-REPORT 为准） |

**E2E 只证明**：真实 NeoForge 客户端里 Mixin 门禁在打开受管世界前拦截并完成快进拉取、退出世界后 autoPush、非受管不被触碰、命令/配置界面可达（D 有配置界面翻译小瑕疵）；**不证明**：真实 GitHub HTTPS + token 的模组运行时同步、新追加的 20s 门禁/helper/冲突保护（待新 jar E2E）、D 原始存档适配。解锁前的 BLOCKED 记录作为历史保留在 E2E-REPORT。

---

## D 盘原始存档适配计划（待用户最终确认后执行）

> **状态：✅ 已于 2026-12-30 18:22–18:24 执行完成（lead “D GO”）。** 实际执行结果：只读备份 `D:\save-sync-backup-20261230\联机`（4294 文件 / 3,079,692,805 B，全量 SHA-256 `59a93b3d…1b38ba` 与源一致）；复制 E 副本 `.git`（1613 文件 / 2,184,137,124 B）+ `.gitignore` 到 D 联机；`git status --porcelain` 空、`HEAD=4678a4d6…`、`git fsck` exit 0、index 4231 文件、禁传路径 0、工作树 4294 文件全量 SHA-256 与备份一致；正式实例安装 `C88F1EC6…`（392,151 B）+ 静默复制 token（目标 93 B、未读内容、哈希一致），未预置 TOML、未启动正式游戏。证据 `test-logs/d-adapt/report.md`、`dgo-verify.json`、`dgo-install.json`、`dgo-final-check.json`；回滚：仅删除新增的 D 联机 `.git`/`.gitignore`、正式实例 `mods\savesync-0.1.0.jar`、`config\savesync-token.txt`，原 4294 文件从未被 Git 改写。**以下原计划保留为执行前审批与验收清单（已完成项不再重复执行）；任何一步都不要对 D 做 `git reset --hard`、`git clean`、`git checkout`、`git stash` 或覆盖写。**
>
> 目标：把 D 原始存档 `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机` 接入已验证的 `main` 历史（`4678a4d`），保留全部原文件与 `voxy/`，然后在正式实例 `…\versions\1.21.1-NeoForge_21.1.268` 启用模组。

### 0. 前置门槛（全部满足才进入下一步）

- [ ] 用户/lead 明确批准“开始适配 D”。
- [ ] E 盘实验与 `Structure-1` 导入验收通过（已完成：SAVE-REPO-IMPORT 41/41；最终以报告为准）。
- [ ] 最终 jar 已构建并记录 SHA-256（`docs/logs/build-release.log`）；**不要用 `-test` 里测试期的旧 jar**。
- [ ] 确认**没有**任何游戏/Java 进程打开 D 存档或正式实例；`session.lock` 不被占用。
- [ ] 明确最终由谁执行、用户在场（或用户明确授权无人值守）；执行期间不启动 PCL 的正式实例。
- [ ] 确认 D 盘剩余空间：需要 **≥ ~3.5–4 GiB**（`.git` 初始约 2.08 GiB + 工作缓冲 + 安全余量；D 盘当前空间尚未测量，先测）。若 D 是机械盘，耗时较长，预留时间。
- [ ] 读取最新 `SAVE-REPO-IMPORT.md` §10 与 `E2E-REPORT.md`，确认无新变更。
- [ ] 2026-12-30 起默认 `[scan].includePclVersionSaves=false`：正式实例只扫当前实例 `saves/` + `extraSaveRoots`；D 存档在正式实例当前 `saves\联机` 下，默认即可扫到。**不要**为 D 打开跨版本扫描（除非用户明确要求）。适配后首次进入受管世界会启动独立 helper 并生成 `config\savesync\helpers\` 状态与 `logs\savesync-helper.log`；不要在适配过程中手工复制/删除这些文件，也不要把 `helpers` 状态目录从 `-test` 拷来。

### 1. 冻结与备份 D（只读）

1. 记录 D 原始存档根路径，确认它确实为 `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机`。
2. 生成 before 快照（文件相对路径/大小/SHA-256/目录），保存到 `test-logs/deploy/`（或 lead 指定路径）；同时记录 D 盘 free 空间。
3. 备份方式（二选一，磁盘空间允许时优先 a）：
   - a) 把整个 D 存档复制到 D 盘其它位置或另一块盘（如 `D:\save-backup\联机-pre-savesync-<UTC>\`；若 D 盘空间不足，可只备份关键差异文件/用压缩包）；
   - b) 至少在改动前确认 E 副本/远端 `main` 与 D 的内容关系（下一步），并保留 before 快照以便逐文件核对。
4. 记录 D 当前**没有** `.git` / `.gitignore`（若发现已有 `.git`，**停止**并上报：说明 D 已被初始化过，不能再按本计划盲拷）。

### 2. 比对 D 与 E / 远端 `main`（只读，决定路径）

D 是 E 的来源副本；E 导入期间 D 可能没有变化，也可能 D 有更新进度。**先比，再选路径**：

1. 计算 D 的候选文件集合（排除 `voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`、`.git`、`.gitignore`、`.sync-chunks`）与哈希，和 E（或远端 `main` 的树，`git -C E:\save-sync-save-copy\联机 ls-tree -r HEAD`）逐路径比较大小 + SHA-256。
2. 三种情形：
   - **情形 B（D 候选内容 == E 基线 == `main@4678a4d`）**：可走**路径 B（复制 E 的 `.git` + `.gitignore` 到 D）**，最快。D 上 `git status` 应显示 clean（`voxy/` 等被排除）。
   - **情形 C（D 是基线的超集：D 保留了 E 的全部内容且另有新增/更新的存档文件）**：仍可走路径 B（复制 `.git`/`.gitignore`），但 **D 上会显示“修改/新增”文件**——这是 D 的真实进度，**不能 reset/clean**；先核对差异清单（只应是 D 之后的正常游戏进度），确认后把 D 的差异作为一个或多个提交推到 `main`（fast-forward；单批 ≤512 MiB/1500 文件；≥40 MiB 的非 voxy 文件需走分片，见下）。如果差异很多/包含大量 `voxy` 之外的可疑变化，停下与用户确认。
   - **情形 A（D 的内容与基线不同且不是超集：D 更旧、缺文件、或与 E 各自分叉）**：**不要复制 E 的 `.git`**（会把 D 的旧状态显示成大量“删除/修改”，若提交会回退 E 的进度）。改走**路径 A**：按 `SAVE-REPO-IMPORT.md` §10 的方式，在确认 D 的候选树与 `main` 的关系后，用脚本/人工把 D 的差异作为**新的 fast-forward 提交**推上去；若 D 其实应该被丢弃（以 E/远端为准），需用户明确决定后另行处理（备份后重置 D 的工作区，属高风险，需单独审批）。
3. **任何情形**：若 D 候选中有 **≥40 MiB 的非 voxy 文件**，停下上报——seeder 的 raw 导入不做分片，这类文件应由模组 `LargeFileChunker`（`.sync-chunks/`）处理或扩展脚本；不能直接用 seeder 入库（会接近/触发 GitHub 100 MB 单文件限制）。

### 3. 路径 B：复制 E 的 `.git` 与 `.gitignore` 到 D（推荐，仅情形 B/C）

> 只复制 Git 元数据与受管 `.gitignore`，**不复制 E 的存档文件，不覆盖 D 的任何存档文件**。

```powershell
$d = 'D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机'
$e = 'E:\save-sync-save-copy\联机'
# 1) 先确认 D 无 .git、无 .gitignore；没有游戏在跑
Test-Path -LiteralPath (Join-Path $d '.git')          # 必须 False，否则 STOP
# 2) 只复制 metadata：robocopy 目录镜像（.git 内无指向 E 的绝对路径；.git/info/exclude、本地 config 随行）
robocopy (Join-Path $e '.git') (Join-Path $d '.git') /E /COPY:DAT /DCOPY:DAT /R:2 /W:2
# 若 D 原本没有 .gitignore：直接复制 E 的受管 .gitignore（178 B，内容即受管标记块）
# 若 D 已有用户自己的 .gitignore：不要覆盖；先备份，再把 E 的 `# >>> SaveSync managed >>> … # <<< SaveSync managed <<<` 块合并进 D 的 .gitignore（保留用户内容），并核对 git status
if (-not (Test-Path -LiteralPath (Join-Path $d '.gitignore'))) {
    Copy-Item -LiteralPath (Join-Path $e '.gitignore') -Destination (Join-Path $d '.gitignore')
} else {
    Write-Warning 'D 已有 .gitignore：先备份并手工合并受管标记块，不要直接覆盖；合并后核对 git status'
}
# 3) 本地 git 配置（不依赖全局配置；与 E/导入一致）
git -C $d config --local core.autocrlf false
git -C $d config --local core.quotepath false
git -C $d config --local core.longpaths true
git -C $d config --local gc.auto 0
git -C $d config --local commit.gpgsign false
git -C $d config --local user.name 'SaveSync'
git -C $d config --local user.email 'savesync@localhost'
# 4) 确认 remote（不应含任何凭据）
git -C $d remote -v      # origin https://github.com/Mr-J-D-J/Structure-1.git（fetch/push）
git -C $d config --local --get-regexp 'credential|extraheader|url\.'   # 应为空
```

说明：`.git` 是自包含的本地 Git 仓（对象、refs、`config`、`info/exclude`、`savesync-seed/` 批次路径文件），不记录工作树绝对路径；E 的 `.git/config` 里的 `user.*`、`core.*`、`remote.origin.url` 均不带 token。复制后**不要改工作树文件**。

### 4. 验证 D 的 Git 状态（不改动原文件）

```powershell
$d = 'D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机'
git -C $d status --porcelain=v1          # 情形 B 应为空；情形 C 应只列出 D 的真实新进度（逐条核对）
git -C $d log --oneline -1               # 4678a4d…
git -C $d remote -v                      # 仅 Structure-1 HTTPS（无 token）
git -C $d ls-remote --heads origin       # main@4678a4d…；如远端已前进需停下重新评估
git -C $d ls-files | Measure-Object -Line   # 应为 4231（情形 B；情形 C 以实际为准）
# 原文件保持：与 before 快照逐文件比对 size+SHA-256；voxy 文件数/大小保持不变
Get-ChildItem (Join-Path $d 'voxy') -Recurse -File | Measure-Object -Property Length -Sum
```

- **情形 B**：`status` clean → D 与 `main` 一致，可进入正式实例上线。
- **情形 C**：`status` 显示 D 的新增/修改 → 这些是 D 的本地进度（工作区未提交改动）。**不要** `reset/clean`；可先按正常玩法路径：装上模组后打开世界 → 门禁会判定为 `UP_TO_DATE_DIRTY`（CASE 2）或 `BEHIND_DIRTY`（CASE 4），由用户确认后在模组内「保留本地/强制合并」并退出 autoPush；或由执行者按 seeder 的分批规则手工提交推送（fast-forward）。若 D 的改动里出现**删除**了基线文件、或大量非进度差异 → 停止上报。
- 若 `ls-remote` 显示远端 `main` 已不是 `4678a4d`（有人/另一台设备已推了新提交）：D 的 `.git` 复制后落后是正常的（下次门禁会快进），但只要 D 有本地差异就不能直接 fast-forward 推送，需按情形 A/C 重新评估。

### 5. 给正式实例放入最终 jar、配置与 token

> 在 Git 状态核对通过后、启用模组前完成。全部在**正式实例** `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268` 下操作；**不要从 `-test` 实例复制 `config/savesync-common.toml`**（那里的 `managedRemotes` 指向本地 bare，不是 Structure-1）。

1. **最终 jar**：把 `build/libs/savesync-0.1.0.jar`（以 `docs/logs/build-release.log` 记录的 SHA-256 为准）复制到 `…\1.21.1-NeoForge_21.1.268\mods\`。若 `mods` 里已有旧的 `savesync-*.jar`，先移除，避免重复。
2. **配置**：
   - 可选（更稳妥）：先在正式实例写入一份 `config\savesync-common.toml`，把 `[general] enabled = false` 作为首次启动的“保险”（或先不装 jar，仅做 Git 验证）。若直接用默认配置，首次启动会生成模板并默认 `enabled=true`。
   - 配置必须使用**默认 allowlist**：`managedRemotes = ["https://github.com/Mr-J-D-J/Structure-1.git"]`；`branch="main"`；`allowPublicRemoteSync=false`；其余默认（`autoPull=true, autoPush=true`）。
   - 可在首次启动后通过 **Mods → SaveSync → Config** 核对。**不要**把 token 写进 TOML。
3. **token 文件**：把**仅 Structure-1** 的 fine-grained token（`Contents: Read and write`；若该实例只读可只给 Read-only）保存为 `…\1.21.1-NeoForge_21.1.268\config\savesync-token.txt`（UTF-8 可带 BOM，单行，≤8 KiB）。来源由用户/lead 提供（可复用 `E:\save-sync-mod-secrets\github-token.txt` 的值，但需用户确认该文件仍有效；**复制时不要打印内容、不要放进存档/仓库**）。确认文件 ACL 仅当前用户可读；确认它不在 `saves\` 下。
   - 也可改用环境变量 `SAVESYNC_GITHUB_TOKEN`（给启动正式实例的进程）；二选一，环境变量优先。
4. **Git 可用**：确认启动正式实例的进程能执行 `PATH` 中的 `git --version`。
5. 检查正式实例 `config\neoforge-client.toml` 的 `showLoadWarnings` 为原值（E2E 临时改动只应在 `-test`；正式实例不要照搬）。
6. **2026-12-30 新默认/新行为检查**（正式实例）：
   - `[scan].includePclVersionSaves=false`、`[git].startupTimeoutSeconds=20`、`[helper].enabled=true`、`[helper].pollSeconds=15`、`[helper].timeoutSeconds=3600`（30 键；以生成的 TOML 为准）。
   - helper 使用当前 JVM 的 Java（`javaw.exe` 优先）；确保正式实例的 JDK 目录 `bin` 下存在 `javaw.exe`/`java.exe`。首次进入受管世界后 `logs/savesync.log` 应出现 `helper 已启动：pid=… pollSeconds=…`，`logs/savesync-helper.log` 出现 `STAGE=WAIT` 与 `traySupported=…`。
   - 托盘通知需要交互式桌面会话；无托盘/headless 只写日志（`traySupported=false`），不影响同步；`[helper].enabled=false` 可关闭 helper（进程内 autoPush 仍生效）。
   - 首次退出游戏后核对 `logs/savesync-helper.log` 的 `STAGE=GAME_EXITED → SYNC_BEGIN → SYNC_DONE → DONE`（或 `NO_CHANGES`/`CANCELLED`/`FAILED` 对应状态与回执）；如出现“后台同步冲突保护”，确认冲突界面可「等待」/「取消后台推送」。适配阶段不要手工启动第二个 helper；`config\savesync\helpers\` 是本机状态（无 token），不要拷到别的机器。

### 6. 启用并验收（正式实例）

1. **先不装 jar 或先 `enabled=false`**：启动一次正式实例（或只用命令行 git 验证），确认：
   ```powershell
   git -C $d status --short            # 干净（或只有待处理的 D 进度）
   git -C $d log --oneline -1          # 4678a4d 或门禁/推送后的新提交
   Get-ChildItem (Join-Path $d 'voxy') -Recurse -File | Measure-Object -Property Length -Sum   # 与 before 一致
   ```
2. 装最终 jar、配置、token 后启动游戏：
   - `logs/latest.log`：`SaveSync loading (modId=savesync, dist=CLIENT)`、`SaveSync 0.1.0 (savesync)`。
   - `logs/savesync.log`：`启动扫描完成：… 受管 1 …`（`联机` 为受管；当前实例其他无 `.git` 世界为未接管；**其他 PCL 版本默认不扫描**）。
   - 标题界面左下出现「SaveSync 存档同步」；Mods → SaveSync → Config 可打开且显示默认 allowlist。
3. **第一次打开 `联机`**：门禁出现（`UP_TO_DATE_CLEAN` → `NO_OP`，或 D 有本地进度 → 确认界面；或远端已前进 → `BEHIND_CLEAN → FAST_FORWARDED`）。按 [USER-GUIDE.md](USER-GUIDE.md#打开受管世界门禁流程) 操作；确认原存档内容/`voxy/` 仍在。
4. **第一次退出**（2026-12-30 新流程）：正常「保存并退回到标题屏幕」→ 若 helper 已启动且仍存活，此时**不推送**（`logs/savesync.log` 有 `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<路径>`）→ **退出游戏进程** → helper 检测到父进程退出 → `logs/savesync-helper.log` 的 `STAGE=GAME_EXITED → SYNC_BEGIN → SYNC_DONE → DONE`、`logs/savesync.log` 的 `推送：成功（新提交 …）`、右下角托盘「同步成功，已推送 N 个提交」或「无需推送」；核对远端 `main` 前进、本地 `HEAD = 远端`、`git status --short` 干净、`git ls-files` 无禁传路径、`voxy/` 仍在本地磁盘未被删除。若 helper 未启动/已死/`[helper].enabled=false`，则退回标题时由进程内 `ServerStoppedEvent` autoPush 兜底（看 `logs/savesync.log` 的 `世界已关闭，开始后台自动提交与推送…` 与 `推送：成功`）。
   > 注意：首次通过模组 autoPush 的提交会影响 `main`；在用户确认前不要把它当作已完成验收。真实 HTTPS token 的模组运行时 push 是首次在正式实例验证——若 `AUTH_*`/`PUSH_FAILED`，本地提交保留，按 USER-GUIDE 排障后 `retry`。若出现「分片推送未完成」/「上次取消尚未完成」界面，按 [USER-GUIDE](USER-GUIDE.md#分片推送未完成与上次取消尚未完成journal) 处理并记录；首次上线的存档通常单批完成，不会出现 journal 界面。
5. 验收通过后，通知用户“D 已适配并可正常轮流使用”；记录执行日期、最终 jar SHA、首次推送 SHA、E2E/验证状态到本文件或报告。

### 7. 回滚（D 适配失败时）

- **工作树原文件未被改动**（路径 B 只复制 `.git`+`.gitignore`，不 reset/clean）：若想放弃，删除 D 下 `.git` 目录与 `.gitignore` 即可回到适配前状态（先确认没有尚未推送但需保留的本地提交；有则先备份 `.git`）。原存档文件、`voxy/` 不动。
- 若已产生并推送了新提交到 `main`：不要 force 回滚（公开仓、可能已被 clone）；与用户确认后按 `SAVE-REPO-IMPORT.md` §9.3 的方案或新提交修正；已推送历史不改写。
- 若首次模组 autoPush 失败：本地提交保留，**不要删除 `.git`**；按 USER-GUIDE 排障后 `retry`。
- 任何异常：停止，保留现场（`.git`、日志、`git status` 输出），上报 lead/用户。

### 8. 不要做的事（再次强调）

- 不要在用户确认前执行以上任何步骤。
- 不要对 D 运行 `git reset --hard` / `git clean` / `git checkout -- .` / `git stash` / `git gc`。
- 不要把 E 的存档文件复制回 D（路径 B 只复制 `.git` 与 `.gitignore`）。
- 不要把 `-test` 的配置/测试 jar 当作正式配置/最终 jar。
- 不要把 token 写进 TOML、remote URL、`.git/config`、提交、日志；不要打印/贴出 token。
- 不要 force push 到 `main`；不要删除/重建仓库；不要动模组源码仓。

---

## 正式实例上线清单（D 适配确认后）

- [ ] 用户/lead 最终批准；D 适配前置门槛全部满足（见上）。
- [ ] 最终 jar 已构建并记录 SHA-256（`docs/logs/build-release.log`）；复制到正式实例 `mods/`。
- [ ] 正式实例 `config/savesync-common.toml`：默认 allowlist `https://github.com/Mr-J-D-J/Structure-1.git`、`branch=main`、`allowPublicRemoteSync=false`、`autoPull=true`、`autoPush=true`、`dirty.*=confirm`；没有 token 键。
- [ ] 正式实例 `config/savesync-token.txt`（或环境变量）为仅 Structure-1 的有效 token；在 `saves/` 外；未被 Git 跟踪；ACL 收紧。
- [ ] 正式实例 `PATH` 有 git；`core.autocrlf=false` 等 local 配置已在 D 存档仓设置。
- [ ] 启动扫描 `受管 1`；`/savesync list` 显示 `联机` 受管；其他世界未被接管。
- [ ] 首次门禁、首次退出 autoPush（`推送：成功`）、远端 `main` 前进且本地=远端、`git status` clean、无禁传路径、`voxy/` 保留。
- [ ] `/savesync retry`、`status`、`config` 可用；失败路径可恢复（本地提交保留）。
- [ ] 通知协作者更新：clone/更新方式、token 只限 Structure-1、单写者约定。
- [ ] 把结果写入交付报告（jar SHA、首次提交 SHA、验证时间、未验证项）。

---

## 新设备 / 新玩家加入

1. 在实例目录执行 `git clone https://github.com/Mr-J-D-J/Structure-1.git "saves\联机"`（公开仓可匿名；**不要**下载 ZIP，ZIP 没有 `.git`）。
2. 放最终 jar、配置默认 allowlist（或直接用默认生成的 TOML）、放**仅 Structure-1** 的 token（只读玩家 Read-only；要写 Read and write）。
3. 启动 → `/savesync list` 确认 `受管`；开门禁自动拉取/还原大文件；`voxy/` 本地重建；正常玩、退出、等 `推送：成功`。
4. 详细步骤与只读设备的注意点见 [USER-GUIDE.md](USER-GUIDE.md#首次在新设备上拿到存档)。

---

## 脚本与证据索引

| 路径 | 说明 |
| --- | --- |
| `scripts/save-repo-seed/Import-SaveRepo.ps1` | 导入脚本（Plan/Run；续跑；32 KB/50 KB 级说明见脚本头注释） |
| `scripts/save-repo-seed/Verify-SaveRepo.ps1` | 独立验证（41 项；输出 `verify.log`/`verify.json`） |
| `scripts/e2e/Setup-E2E.ps1`、`Launch-TestInstance.ps1`、`Capture-E2EState.ps1`、`Wait-DesktopUnlock.ps1` | E2E 数据/启动/取证/锁屏轮询 |
| `scripts/acceptance/auth-probe.ps1`、`snapshot-tree.ps1`、`compare-snapshots.ps1` | 认证探针、目录快照/对比 |
| `test-logs/seed/` | `plan.json`、`state.json`、`import.log`、`space*.log`、`verify.log`、`verify.json`、`probe.log`、`before-after-compare.log` |
| `test-logs/e2e/` | `runs/<RunId>/`（日志、截图、快照、分析）、`backup/`、`setup-state.json` |
| `test-logs/acceptance/` | 验收 case 日志（`testh-*`）与 auth 探针日志 |
| `test-logs/` 根 | `mod-unit-test.log`、`run-b3-193757.log`、`run-full-*.log`、`mod-h-runtime-harness.log`、`mod-h-shutdown-harness.log`、`compile-*.log`、`run-state-*.log` 等 |
| `docs/logs/` | `build-baseline.log`、`mixin-compile-probe.log`、构建后写入的 `build-release.log` |
| `docs/SAVE-REPO-IMPORT.md`、`docs/E2E-REPORT.md`、`docs/TEST-REPORT.md` | 权威报告（最终以它们为准） |
| `docs/MOD-NOTES.md` | 模组实现笔记/日志标记/限制 |
| `docs/ARCHITECTURE.md`、`docs/CONTRACT.md`、`docs/EVENT-TIMING.md` | 设计参考（历史段落中的旧“私有仓”措辞以最新报告为准） |

> E 盘空间紧张：`test-logs/`、`docs/` 文字很小，可以直接留在 E；**不要**再往 E 复制完整存档/大文件。

---

## 回滚、重试与空间注意

- **导入推送失败/中断**：重跑 `Import-SaveRepo.ps1 -Action Run`（先补推 pending，再续跑未提交批次；不 reset/amend/force）；`state.json.lastError` 记录脱敏错误。详见 SAVE-REPO-IMPORT §9.1。
- **空间不足**：`SPACE_LOW` 时停止；staging 前触发=无新提交，释放后重跑；push 后触发=该批已推、重跑续跑。`MinFreeMiB` 默认 600。详见 §9.2。
- **不要**在 E 上运行 `git gc` / 复制第二份完整存档（E free 约 0.87–0.94 GiB）。D 盘上也先测空闲空间再决定是否/何时 `git gc`。
- **不要** force push / amend / rebase 已推的 `main`；公开仓旧对象可能已被 clone/fork/缓存，回滚不能撤回已分发内容。整体回滚需用户/lead 批准（§9.3）。
- **GitHub API `size` 延迟**：验证时 `size_kb=0` 是索引未刷新，不代表空仓；以 `ls-remote`、公开 partial clone（6 commits/4231 文件/树全等）与 `git count-objects` 为准。之后若 API `size` 显示约 2 GiB 量级是预期的。
- **E2E 收尾**：`-test` 实例的 `neoforge-client.toml` 的 `showLoadWarnings` 应恢复原值；`-test\config\savesync-common.toml` 是 E2E 专用配置；`-test\mods\savesync-0.1.0.jar` 保留与否由 lead 决定。正式实例不受这些影响。

---

## 归档重开（Archive & Reopen）部署与仓库设置

> 用户操作步骤/合并恢复/FAQ 见 [USER-GUIDE 归档重开](USER-GUIDE.md#归档重开archive--reopen)；契约见 [ARCHIVE-REOPEN.md](ARCHIVE-REOPEN.md)；Workflow 细节与实测见 [ARCHIVE-WORKFLOW-NOTES.md](ARCHIVE-WORKFLOW-NOTES.md)；实现见 [ARCHIVE-CORE-NOTES.md](ARCHIVE-CORE-NOTES.md)、[MOD-NOTES.md](MOD-NOTES.md)；验证见 [ARCHIVE-TEST-REPORT.md](ARCHIVE-TEST-REPORT.md)、E2E-REPORT、最新 `build-release.log`。**真实 Structure-1 正式归档/Release/Actions/force push 仅在 lead 批准后执行**；自动/mock 验证 ≠ 真实 GitHub 端到端。

### 1. 必须就位的三样东西

1. **Workflow 文件** `.github/workflows/savesync-archive.yml` **在存档仓（Structure-1 或你的存档仓）的默认分支 `main` 上**（真正生效副本）。**模组源码仓 `save-sync-mod` 不保留该 workflow**（其 `.github/workflows/` 只有 build.yml）；模板/参照在模组仓 `scripts/archive-workflow/savesync-archive.yml`（workflow-h 维护；**v3 最终 49,120 B / sha256 `a8e74d6d334106b79c1ff2a9057fa14687bf0dbed852d1b8603d584b9c4b09ee`**，21:08 定稿；v1 41,571 B、v2 42,348 B/`e28eb4d9…` 已被取代）。**Structure-1 main 截至 21:10 仍为 `b3e7d01…`（其 workflow 为 v2，含 draft-id bug）→ 待 seeder-h 推送 v3 workflow 的新 main（以最终 main 为准）**。每个设备的受管存档树里也保留同一文件（`.github` 随提交、但不进归档 zip）；E 副本/D 正式实例/新设备都需在树中（由 seeder-h/部署流程预置；以 `git -C <存档> ls-files .github/workflows/savesync-archive.yml` 核对）。
2. **归档序号文件** `savesync-archive-seq.txt`（存档根目录、受管/随提交；十进制非负整数，缺失/非法按 0；首次为 `0`）。Structure-1 main 预置、E/D 同步由 seeder-h 完成：**Structure-1 main=`384914aa02bd0093fc212f02fdcf97568ac7d24e`**（21:12Z 推送；历史 `4678a4d` 六批导入 → `1908cc8` +workflow+seq → `b3e7d01` v2 workflow → `384914a` v3 workflow；均普通 fast-forward，无 force）；main 上 `.github/workflows/savesync-archive.yml`=**v3 49,120 B / sha256 `a8e74d6d…`**、`savesync-archive-seq.txt`=`0\n`；树 **4,233 files / 2,190,354,974 B**（原 4,231 文件未变）；**E 副本与 D 正式存档均 `HEAD=384914a`、clean**（原 4,294 文件哈希=`59a93b3d…`=备份；非 `.git` 工作树 4,297 files / 3,079,742,105 B = 原 4,294 + `.gitignore` 178 + workflow 49,120 + seq 2）。**正式实例（D）jar 已更新为最终 `ACD654C0…` / 527,719 B**（旧 C88 jar 备份 `D:\save-sync-backup-20261230\instance-pre-adapt\mods\savesync-0.1.0.jar.old-c88f1ec6.bak`）；token 仍 `config\savesync-token.txt`（93 B）；**无预置 TOML**（首次正常启动自动生成默认 allowlist=Structure-1）；**正式游戏未首次启动**。D 备份未动；安全 bundle `D:\save-sync-backup-20261230\Structure-1-pre-archive-20261230.bundle`（1,729.15 MiB，sha256 `187fc45d…2193d`，可恢复 6 提交历史）。**`archive-e2e` 测试分支**：seeder 重建 tip `8a7348317f24946d68eb46915acf3019c1603724`（v3，root 单提交，25 files / 4,328,328 B）→ e2e run2 归档成功后 `archive-e2e`=`adf4db23610d6ab88edd612851bb8c786b03eb20`（C，seq=1；仅 e2e 用，**不用于正式**）；旧 tip `62b78b68`/`510c9b7e`/`8a734831` 均作废；清理脚本 `scripts/archive-reopen-platform/Clear-ArchiveE2E.ps1`（默认 dry-run、`-Execute` 才删；main 变动则拒绝）。**真实测试状态（截至 21:25）**：run1 `52755356828`（v2）Package 成功、Publish 失败于 draft-id bug→trap 清理、worker 失败路径正确（FAILED/staging 删/main 与 archive-e2e 未动/trayShown=true）；**run2 `52757949599`（v3，candidate jar `ACD654C0…`，CLI worker 路径）= COMPLETED**：tag=`0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`、release id `503958906`（published）、assets `0-part-001.zip` 1.95MB + `0-SHA256SUMS.txt`、SHA256 校验一致、zip 23 文件/排除违规 0、`archive-e2e`=C、**main `384914a` 未变**、staging ref 已清、本地 HEAD=C/seq=1/clean/单 root、worker 日志 `RELEASE_READY→FORCE_PUSH→FINALIZE→COMPLETED→NOTIFY trayShown=true→DONE`；workflow-h 另有 v3 `test-` 成功 run `52757490592`（多片 2 片/34 项核对 PASS、测后清理）及真实 run4 `part_mib=2000` 拒绝、run5 不存在 source_ref 拒绝、run6 拒绝覆盖已存在 tag（既有 release 字节级未变）——均无 main 改动；**未在真实 Actions 注入**上传中途失败/发布后核对失败/PATCH 失败（本地 mock 三类故障注入全 PASS）、cancel/超时 trap；**正式 main 全量归档（2.19GB、默认 part_mib=1800）未做**；最接近为 run7=`test-big1`（run `52759531930`；main 全量快照 4,233 文件/2.19 GB 的 root C `2faf4798…` + seq=1；part_mib=64 → **24 片：23×64 MiB + 11,988,422 B + SHA256SUMS 1,944 B；archive 1,555,492,294 B ≈1.448 GiB；release 503972127；25 资产共 1,555,494,238 B；package 61s / upload 267s / 全 run 449s；34/34 核对 PASS；已清理**；其 release 于 13:37:37Z 被清理，故 24 片本机全量下载/重组未完成（part-001 已下载核对、其余 404）——完整下载重组链路由 run3/run2 覆盖；默认 part_mib=1800 对 2.19GB 快照预计 1 片（archive 1.45GiB < 1800MiB，上传约 4–5 分钟）；**正式全量默认参数归档未执行**；以 ARCHIVE-WORKFLOW-NOTES §10.7/§13 为准）。**尚未完成**：UI 实机（`/savesync archive` 命令/5s 确认/Block/进入、ADOPT Mismatch→取消→覆盖→备份→进入）因桌面锁屏（20:39 起）**未执行**（BLOCKED/待解锁，不写 PASS）；**测后清理已完成（seeder-h `Clear-ArchiveE2E.ps1`，21:35:54）**：删除 release 503958906、tag `0-adf4db23…-21.15`、临时 ref `refs/savesync-archive/test-big1`、测试分支 `archive-e2e`；AFTER 仅 `main@384914aa…`、archiveRefs=0、release/tag 清空、cleanup OK；main/E/D 未动（以 E2E-REPORT §16 终稿为准）。不要手工写乱 seq：每次成功归档由 worker 写 `seq+1`；失败可能留空号（正常）。
3. **Token**：能操作该存档仓的 fine-grained PAT（见下表），放 `config/savesync-token.txt` 或环境变量（同同步 token；worker 用同一来源；**用 token 文件最稳**）。**同时给同步+归档用**：若只做只读拉取不需要 Actions/Workflows/写权限；启用归档需要下表全部。

### 2. Token 最小权限（fine-grained PAT，仅授权 Structure-1 这一个仓库）

| 权限 | 级别 | 用在哪一步 |
| --- | --- | --- |
| **Contents** | **Read and write** | 推送临时 ref/分片对象（UPLOADING_CHUNKS）、force push `main`（FORCE_PUSHING）、读仓库/Release、清理临时 ref |
| **Actions** | **Read and write** | 派发 workflow（`POST …/actions/workflows/…/dispatches`）、查询 run 状态/结论 |
| **Workflows** | **Read and write** | 更新/推送 `.github/workflows/savesync-archive.yml`（GitHub 要求带该权限才能写含 workflow 的提交） |
| **Metadata** | **Read** | 基础只读（fine-grained PAT 通常必带） |

- **不需要**：Administration（本方案不建仓、不改分支保护/仓库设置）、Secrets、Variables、Pages、Packages、Pull requests、Issues、Environments、Deployments、Members、Webhooks 等。不要用 classic `repo` 全权 token（过大）；如只能用 classic PAT，至少 `repo` + `workflow`（勿给 `admin:org`/`delete_repo`）。
- **`GITHUB_TOKEN`**（Actions 自动注入）**只在 workflow 内使用**：workflow 声明 `permissions: { contents: write }`，用它创建 draft Release、上传附件、发布/建 tag；**你的 PAT 不传入 workflow**（workflow 不引用 secrets/PAT）；`actions: read` 也不需要在 workflow 里（查 run 是 worker 用你的 PAT 做的）。
- PAT 只经 `--token-file`/环境变量注入 worker/git 子进程；**不写 argv 输出、日志、state、release notes、资产**；`savesync-common.toml` 不含 token。

### 3. 仓库设置（Structure-1；Settings）

- **Actions → General**：Actions 已启用（`allowed_actions=all` 或至少允许本仓 workflow）；**Workflow permissions = Read and write permissions**（`default_workflow_permissions=write`；workflow 自身也声明 `contents: write`；已由 seeder-h 在 Structure-1 实测）。
- **分支保护**：`main` **必须允许 force push**（不要勾选 “Do not allow force pushes”；不要开启会阻止管理员/强推的规则）。否则 `FORCE_PUSHING` 被拒 → 归档 `FAILED`（不改 main）。可保留不阻止强推的规则；也可暂时不设保护。
- **默认分支 `main`** 必须含 `.github/workflows/savesync-archive.yml`（workflow 从默认分支版本运行；`--dispatch-ref` 默认 `main`）。归档提交 C 保留 `.github`（供下次归档），zip 不含 `.github`。
- 公开仓说明：Structure-1 公开 → **Release/tag/zip 附件公开**；如不想公开，改用私有存档仓并加入 `managedRemotes`/`allowPublicRemoteSync` 相关配置与 token 范围。
- 每个存档设备的 `git config user.name`（local，存档仓内）= `SaveSync`（或你希望作为 tagUser 的名字；归档 tag 用它，**不是 GitHub 账号名**；原始名字进 Release notes `requester`）。可核对：`git -C "<存档目录>" config user.name`（应为 `SaveSync`）。不要改全局 git 身份以免影响其它仓库。

### 4. 部署后核对清单

- [ ] `git -C "<存档>" show origin/main:.github/workflows/savesync-archive.yml | Select-Object -First 3`（或 `git show main:…`）能看到 `name: SaveSync Archive`（默认分支已含 workflow）。
- [ ] `git -C "<存档>" show origin/main:savesync-archive-seq.txt` 返回一个非负整数（首次 `0`；没有则先按部署流程提交该文件）。
- [ ] `git -C "<存档>" config user.name` = `SaveSync`；`git -C "<存档>" remote -v` 的 origin 命中 allowlist。
- [ ] 仓库 Settings → Actions：Actions 启用；Workflow permissions = Read and write；`main` 未禁止 force push。
- [ ] token 具备 Contents/Actions/Workflows R/W + Metadata Read（fine-grained，仅该仓）；`config/savesync-token.txt` 存在/或 env 可用（**不打印值**）。
- [ ] `config/savesync-common.toml` 有 `[archive] enabled = true`、`chunkTimeoutSeconds = 1800`（默认；旧配置会自动补）；`/savesync config` 回显含 archive 配置。
- [ ] （演练，可选）用**测试分支/测试标签**或在独立测试仓验证 workflow：真实 Structure-1 只允许 `test-<id>-` 前缀 tag/release + `refs/savesync-archive/test-*` 临时 ref，**不得动 main/正式 tag/Release**（由 workflow-h/e2e-h 在 lead 批准下做；见 ARCHIVE-WORKFLOW-NOTES）。
- [ ] 磁盘空间：归档 Release 会占用 GitHub 存储（约 2 GB/次）；ADOPT 会在 `<gameDir>/savesync-archive-backups/` 复制旧存档（约等于存档大小）——**E 盘/D 盘需预留 ≥ 2–3 倍存档大小**（D 约 31 GB 空余可；E 曾仅约 0.8 GB 空余，不建议在 E 上跑大归档的 ADOPT/备份；正式实例在 D）。

### 5. 首次归档/重开（在 D 正式实例或演练实例）

1. 正常同步到最新（目标存档 clean、不落后/不分叉；无活跃 helper/journal）。`git -C "<存档>" status --short` 空；`git -C "<存档>" fetch origin main` 后 `git merge-base --is-ancestor origin/main HEAD` 成功。
2. 进游戏，进入**另一个世界**（不是目标存档）；聊天栏输入 `/savesync archive <目标存档名>`（确认当前世界不是目标）。
3. 确认窗阅读两阶段/后果；等 5 秒 → 「继续」；确认后退出游戏与否皆可（独立 worker 继续；关游戏后每步 `chunkTimeoutSeconds` 超时、下次启动续跑；建议先让它在游戏存活时跑完并看托盘/日志）。
4. 观察：`logs/savesync-archive.log` 的 phase 迁移（`QUEUED→PREPARING→UPLOADING_CHUNKS→DISPATCHED→WAITING_RELEASE→RELEASE_READY→FORCE_PUSHING→FINALIZING→COMPLETED`）；GitHub 仓 Actions 页出现 `SaveSync Archive <tag>` run；Releases 出现 `<tag>` 及 `<seq>-part-*.zip` + `<seq>-SHA256SUMS.txt`；随后 `main` 变为单提交 C、tag 指向 C、`savesync-archive-seq.txt`=`seq+1`；本地 `git log --oneline -1` = C、`git status` clean。
5. 其他设备：点该存档 → `ArchiveMismatchScreen`（remote seq 更高）→ 选「强行覆盖本地并继续」→ ADOPT（旧存档备份到 `<gameDir>/savesync-archive-backups/`）→ 完成后可进入；或选「取消」等人工处理。
6. 核对产物/证据：`git -C "<存档>" ls-remote origin refs/heads/main refs/tags/<tag>`（main=tag=C）；`git ls-remote origin 'refs/savesync-archive/*'` 应为空（临时 ref 已删）；release 资产大小/SHA 与 `SHA256SUMS` 一致。
7. 回滚/恢复：见 USER-GUIDE「归档后怎么恢复」与本文「回滚、重试与空间注意」；ADOPT 备份不自动删除，确认无用后手动清理。

### 6. 排障（归档相关）

| 现象 | 可能原因 | 处理 |
| --- | --- | --- |
| 命令提示禁用 | `[archive].enabled=false` | 改回 `true`（或配置界面开启）后重试；进行中的 op 仍会被挡到终态 |
| 「不能在要归档重开的存档内执行…」 | 目标=当前打开的世界 | 退出该世界；进入**另一个**世界再执行命令 |
| 「…已在归档重开中…」/「…有后台同步 helper…」/「…有未完成的分片推送记录…」 | 目标有活跃 op / helper / journal | 等 op/helper 结束；或先在存档列表/门禁处理 journal（继续推送/取消推送）后再归档 |
| worker 在 `PREPARING` → `FAILED`（本地落后/分叉/工作区 dirty） | 目标未同步/有未提交改动/本地落后 | 先正常 pull/push 到 clean、最新（不自动 stash/commit）；再重新执行 archive |
| `DISPATCHED`/`WAITING_RELEASE` → `FAILED` | 缺 Actions/Workflows 权限（403/404）、Actions 未启用、workflow 文件不在默认分支、run 失败/超时、Release 未产出/缺附件、同名陈旧 draft/tag | 看 `savesync-archive.log` 与 Actions run 日志；修权限/设置/清理同名 draft 或 tag；再重新执行命令（失败不改 main）；保留的临时 ref 由 worker 清理（必要时手工 `git push origin :refs/savesync-archive/<runId>`） |
| `FORCE_PUSHING` 失败 | `main` 分支保护禁止 force push、网络、token 权限 | 关闭禁止强推的保护；确认 Contents R/W；重启游戏续跑/重新执行；先 `ls-remote` 判断 main 是否已=C |
| 归档完成但其他设备没提示 | 该设备 `archive.enabled=false` / `autoPull=false` → 不做 seq 预检；或远端未同步到本地 | 确认该设备配置（默认 true/true）；手动 `git pull`/正常门禁；或按 USER-GUIDE 手工恢复 |
| 其他设备旧存档在哪 | ADOPT 自动备份 | `<gameDir>/savesync-archive-backups/<saveName>-seq<localSeq>-<yyyyMMdd-HHmmss>`；手工回滚先移走新目录再把备份改回 `saves/<存档名>` |
| Release/tag 残留（同名） | 旧 run/手工测试遗留 | 在 GitHub Releases/Tags 删除同名 draft/release 与 tag（仅确认属于本次/测试）；重跑归档 |
| Actions run 长时间排队/超时 | 公开仓并发/runner 排队、archive 过大、clone 慢（每次 run 先 clone ~1.75GB 再 fetch target） | 等；减少规模/增大 `part_mib`（≤1999）/拆分；job `timeout-minutes: 120` 到时失败 → 重新执行（失败不改 main） |
| worker 访问 GitHub API 报 PKIX path building failed / SSL 证书错误（企业代理/自签根证书） | JDK 自带 cacerts 不含 Windows 系统代理根证书；PCL 启动无 JAVA_TOOL_OPTIONS | **Windows 上 ArchiveLauncher 已自动给 worker JVM 加 -Djavax.net.ssl.trustStoreType=WINDOWS-ROOT**（21:05 起候选；无需配置；Linux/macOS 不加；helper 不加；	est-logs/mod-h-tls-probe.log：无参数 PKIX 失败→加参数 TLS_PROBE_OK status=200）。企业自签 CA 仍失败：设 JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=<你的 truststore>（或 -Djavax.net.ssl.trustStorePassword=…）或把 CA 导入系统信任库后重启游戏；确认能访问 https://api.github.com（系统代理/防火墙）。
uns=0/dispatch 401/403 另查 token 的 Actions/Workflows 权限 |

### 7. 回滚、重试与空间注意（归档）

- **失败重试**：`FAILED` 终态需重新执行 `/savesync archive <名>`；超时/被杀/可重试网络失败保持 active、重启游戏自动续跑（`ArchiveLauncher.ensureWorker`）。强推前失败保证 main 未动；强推后失败先 `ls-remote origin refs/heads/main` 判断是否已=C。
- **恢复旧内容**：从对应 Release 下载/合并 zip（USER-GUIDE）；或 ADOPT 备份目录（仅在执行过 ADOPT 的设备上有）；**旧 git 历史不在 main 上**（仅 tag→C 与 Release zip）。
- **空间**：GitHub 侧 Release 资产约 archive 大小（~2 GB/次，历史 Release 累积）；E 盘/游戏目录侧 ADOPT 备份约等于存档大小；`savesync-archive-tmp/` 在 ADOPT 过程中临时占用（完成后清理）；`config/savesync/archive/` 只存小 JSON；日志在 `logs/savesync-archive.log`（注意轮转/大小）。E 盘曾仅 ~0.8 GB 空余：**不要在 E 跑大 ADOPT/备份/归档演练**。
- **清理**：旧 Release 可按需在 GitHub 保留/删除（删除后不能再用该 zip 恢复）；ADOPT 备份确认无用后手动删；不要删 `savesync-archive-seq.txt`（否则本地按 0、可能被误判 remote 更高→提示覆盖）；不要把旧 state/op 手工删除（会破坏 active 保护/续跑；如确认卡死，先备份再处理并记录）。

---
## 当前验证状态与未验证项

| 项 | 状态 | 证据 |
| --- | --- | --- |
| `Structure-1` 导入（E 副本、6 批、`main=4678a4d`、4231 文件/2,088.84 MiB、禁传 0、public/default main） | **完成并独立验证 41/41** | [SAVE-REPO-IMPORT.md](SAVE-REPO-IMPORT.md)、`test-logs/seed/verify.*` |
| E 副本原文件未被改动（4,294/4,294 size+SHA 一致；只新增 `.gitignore` 与 `.git/`） | **完成** | SAVE-REPO-IMPORT §7.3、`before-after-compare.log` |
| 真实 HTTPS + token 写入 `Structure-1`（seeder 6 批全程） | **已验证**（脚本侧；非模组运行时） | `test-logs/seed/import.log`、`probe.log`、`verify.log` |
| 全量测试（2026-12-29：acceptance 28 + core 17 + mod 28 + smoke 2）/ 运行时 harness | **PASS**（旧包 `run-full-195008.log` 75/75，0 fail/skip；harness 33/33）；**2026-12-30 新功能（PCL 默认关闭/20s 门禁/helper/冲突保护）的测试总数与新结果以最新 [TEST-REPORT.md](TEST-REPORT.md) 为准** | `test-logs/run-full-195008.log`、`test-logs/mod-h-runtime-harness.log`、`test-logs/run-b3-193757.log`、最新 TEST-REPORT |
| E2E · 旧最终 jar `FE21ACD6…`（2026-12-30 12:59–13:17 解锁复测） | **A PASS、B PASS（两次）、C PASS、D 基本 PASS**（配置界面分组/选项标题有未翻译 key `savesync.configuration.*`，tooltip/值中文；建议 mod-h 补 lang；不阻塞） | [E2E-REPORT.md](E2E-REPORT.md)、`test-logs/e2e/runs/e2e-final-01|02`、`e2e-final-c-plain|other`、`test-logs/e2e/final/` |
| E2E · 旧候选 `2FD8EE8E` | A PASS、B PASS（用户 12-30 12:50 退出后 commit `b42afda` 推送成功；日志尾部缺 `PUSH_DONE` 已注明） | `e2e-sync-01/`、E2E-REPORT |
| E2E · 2026-12-30 新功能（`5CC9F63F`/`5E9E1F12`/`EC4F24BC` 实测；`C88F1EC6` 最终 jar；[E2E-REPORT §14–§15](E2E-REPORT.md)） | **旧最终包 `FE21ACD6` 基线 A/B/C/D PASS**；新功能在 `5CC9F63F`/`5E9E1F12`/`EC4F24BC` 实测 PASS：fresh-install 生成默认配置（旧包/5CC9 首启 NPE 修复）、N1 默认扫描、Config 翻译（无 raw key）、T10 门禁 20s 倒计时/进度条/取消确认/继续等待/取消中止/超时「无法连接 GitHub」（5E9E1F12；AUTH_MISSING 错误屏也测）、helper 独占独立推送（退世界不推；退出游戏后 `GAME_EXITED→SYNC_DONE`、`PUSH_DONE`、`trayShown=true`、`DONE exit0`）、慢推冲突界面/等待/再次冲突/取消 ack/返回/重新进入 UI。**最终候选 `C88F1EC6` 实机已完成**：**fresh-config PASS**（18:09:04 生成 8327B）、**A 自动拉取+helper 启动 PASS**（`e2e-fix-c01`：`d336b3d0→7d786a56` FAST_FORWARDED→进入世界；`helper pid=11204` WAITING、`traySupported=true`）。**🚨→已修复**：`EC4F24BC` 曾复现「取消回执 CANCELLED 后实际 `git push` 未终止、hook 结束后远端/本地 `origin/main` 仍更新（14:00:51→`2097c330`）」发布阻断 bug（§14.8）；core-h 修复（递归杀进程树 + 只读对账 + `outcomeUnknown`），G-03/G-04 PASS。**⚠ 最终 jar 的 180s 慢推取消实机复测 = BLOCKED by lock screen（18:13 起持续锁屏、未执行；e2e-h 18:36 安全收尾，SyncE2E clean=`7d786a56`、无残留进程、E≈846MB）；T14 TIMED_OUT/journal/续推/续取消/ACK 超时实机未执行；最终 jar 上 helper 完整独占推送未跑完（5CC9/EC4F PASS）；outcomeUnknown 无真实网络故障 E2E；托盘气泡仅日志 `traySupported/trayShown=true`，视觉未验证**。最终报告：E2E-REPORT §15（18:36 终稿，88,179 B / SHA-256 `281D34DD…`）、`test-logs/e2e/final/` | `test-logs/e2e/runs/e2e-new-*`/`e2e-fix-*`、`test-logs/e2e/final/NEW-*`、E2E-REPORT §14–§15 |
| helper/取消/冲突/journal 的单测与 harness（2026-12-30） | **最终 clean build 全绿**：`docs/logs/build-release.log` 最新段（18:17 更新，46.5KB）——`--no-build-cache` 18:08:37–18:15:55、`BUILD SUCCESSFUL in 7m 18s`、**28 suites / 159 tests / 159 passed / 0 failed / 0 errors / 0 skipped** = acceptance 51（A7+B16+C3+D2+E5+F7+G4+H4+J/K/L 3；`acceptance/20261230-100846/cases/`）+ core 23 + helper 20 + mod 63 + Smoke 2。G 组 **G-01..G-04 全 PASS**（`run-g5-180549`：G-03 杀进程树+对账后远端/origin 不变、无残留进程；G-04 post-receive 对账为已推送、重试 noChanges 不重推）；helper CLI harness 8/8（`run-20261230-180710`）；helper 单测 20/20、core 取消 6/6、T14 验收 J/K/L 3/3、mod 63/63。历史：`run-full3-135215.log` 155/154/1 仅作中间态（G-02 测试时序 oracle，已改确定性 marker） | `docs/logs/build-release.log` 最新段、`docs/TEST-REPORT.md` §0.2–§0.6、`test-logs/acceptance/20261230-100846/cases/`、`run-g5-180549.log`、`test-logs/helper/run-20261230-180710/` |
| 新版最终 jar | **最终**：`build/libs/savesync-0.1.0.jar`，**392,151 B**，18:08:43，**SHA-256 `C88F1EC68A75C40C91EFFD8EA46330F104F92E1BCD9C2168E73CC17101531094`**（128 条目 / 112 `.class`；lang 98/98；30 配置键；源码冻结 18:05:34；与 18:07:49 候选字节一致）；clean build 159/159（见 `build-release.log` 最新段）；`EC4F24BC…`（13:52，383,292 B）已因取消 bug 作废；旧最终包 `FE21ACD6…`（19:56，253,149 B）是 2026-12-29 的 75/75 包，**不含新功能** | `docs/logs/build-release.log` 最新段、`docs/TEST-REPORT.md` §0.6、E2E-REPORT |
| 模组运行时经真实 GitHub HTTPS（带 token）fetch/push | **未验证** | — |
| D 存档适配 + 正式实例安装 | **已执行（2026-12-30 18:22–18:24）**：备份、`.git`/`.gitignore`、最终 jar、token、全量校验通过；原 4294 文件未改 | `test-logs/d-adapt/report.md`、§D |
| 正式实例首次启动/运行时同步上线 | **未执行**（待用户启动验收；首次启动自动生成默认 TOML，allowlist=Structure-1） | 本文 §8、§D |

| 归档重开（T15–T21）实现/自动化（截至 21:50） | **已落盘、验收通过；最终 clean build 222/222、38 suites；最终 jar `ACD654C0…`**：archive 包/worker/launcher/5 client Screen/`Archive*Policy`、`[archive]` 2 键（总 32）、lang zh/en 105、workflow v3 模板 49,120 B/`a8e74d6d…`、Structure-1 main=`384914aa…`（v3；E/D HEAD=384914aa clean）。已见：`compileJava` GREEN（20:49；TLS 21:05:11）、mod 单测 88/88、T16 夹具 49/49、TLS 探针 status=200；core archive 单测 16/16（合并 42/42）、worker harness 9/9 场景/140 checks（`test-logs/archive/run-20261230-205731/`）；**独立验收 22/22 PASS**（`run-archive-final-211215.log` 1m58s：Contract 5 + Reopen 13 含 F-01/F-02 + Adopt 4）+ **jar 级 CLI 3/3 PASS**（`run-jar-cli-211518.log`，jar=`ACD654C0…`，21:14:47 / 527,719 B）；test-h 全量 `run-full-211711.log` = **38 suites / 222 tests / 222 passed / 0 failed / 0 errors / 0 skipped**（8m38s；组成：acceptance 73 + core 39 + helper 20 + mod 88 + Smoke 2；旧 159/28 → +63 tests/+10 suites）；**builder 最终 clean build 完成（21:27:10–21:35:42，8m31s，EXIT 0）：222/222、38 suites；最终 jar `ACD654C0…`（527,719 B / 21:27:18 / 167 entries / 150 classes；与 21:14:47 候选字节一致）**；最终 main/CI 以 `build-release.log` 最新段/仓库 main 最新提交为准——**不预先写通过** | `docs/ARCHIVE-*`、`docs/MOD-NOTES.md`（T16）、`test-logs/archive/`、`test-logs/t16-*`、`test-logs/archive-reopen/`、最新报告 |
| 归档重开（T15–T21）真实运行/未验证项 | **真实 GitHub（仅非 main 测试分支 `archive-e2e`，lead 批准）**：run1 `52755356828`（v2）Package 成功、Publish 失败于 draft-id bug→trap 清理；worker 失败路径正确（FAILED/staging 删/main 与 archive-e2e 未动/trayShown=true）；v3 修复 + seeder 重建 main `384914aa…`/archive-e2e 后 **run2 `52757949599` = COMPLETED**（candidate jar `ACD654C0…`，CLI worker 路径）：C=`adf4db23610d6ab88edd612851bb8c786b03eb20`、tag=`0-adf4db23…-SaveSync-2026-12-30-21.15`、release id 503958906 published、assets `0-part-001.zip` 1.95MB + `0-SHA256SUMS.txt`、SHA256 一致、zip 23 文件/排除违规 0、`archive-e2e`=C、**main `384914a` 未变**、staging 清理、本地 HEAD=C/seq=1/clean/单 root、`RELEASE_READY→FORCE_PUSH→FINALIZE→COMPLETED→trayShown=true→DONE`；**真实 ADOPT（CLI worker 路径）= PASS**：`ArchiveOldLocal`（旧 HEAD `bc9f08af…`/seq0、25 tracked、old-local-marker）→ 备份 `savesync-archive-backups/ArchiveOldLocal-seq0-20261230-212314`（78 files、含 `.git`、旧 HEAD/seq/marker 哈希一致）→ 换入 C/seq1（旧 marker 不在、单 root、clean）、trayShown=true（`run3-cli-adopt`）；workflow-h 另有 v3 `test-` 成功 run `52757490592`（多片 2 片/34 项核对 PASS、测后清理）及真实 run4 `part_mib=2000` 拒绝、run5 不存在 source_ref 拒绝、run6 拒绝覆盖已存在 tag（既有 release 字节级未变）——均无 main 改动；**未在真实 Actions 注入**上传中途失败/发布后核对失败/PATCH 失败（本地 mock 三类故障注入全 PASS）、cancel/超时 trap；**正式 main 全量归档（2.19GB、默认 part_mib=1800）未做**；最接近为 run7=`test-big1`（run `52759531930`；main 全量快照 4,233 文件/2.19 GB 的 root C `2faf4798…` + seq=1；part_mib=64 → **24 片：23×64 MiB + 11,988,422 B + SHA256SUMS 1,944 B；archive 1,555,492,294 B ≈1.448 GiB；release 503972127；25 资产共 1,555,494,238 B；package 61s / upload 267s / 全 run 449s；34/34 核对 PASS；已清理**；其 release 于 13:37:37Z 被清理，故 24 片本机全量下载/重组未完成（part-001 已下载核对、其余 404）——完整下载重组链路由 run3/run2 覆盖；默认 part_mib=1800 对 2.19GB 快照预计 1 片（archive 1.45GiB < 1800MiB，上传约 4–5 分钟）；**正式全量默认参数归档未执行**；以 ARCHIVE-WORKFLOW-NOTES §10.7/§13 为准）（多片 2 片/34 项核对 PASS、测后清理）及真实 run4 `part_mib=2000` 拒绝、run5 不存在 source_ref 拒绝、run6 拒绝覆盖已存在 tag（既有 release 字节级未变）——均无 main 改动；**未在真实 Actions 注入**上传中途失败/发布后核对失败/PATCH 失败（本地 mock 三类故障注入全 PASS）、cancel/超时 trap；**正式 main 全量归档（2.19GB、默认 part_mib=1800）未做**；最接近为 run7=`test-big1`（run `52759531930`；main 全量快照 4,233 文件/2.19 GB 的 root C `2faf4798…` + seq=1；part_mib=64 → **24 片：23×64 MiB + 11,988,422 B + SHA256SUMS 1,944 B；archive 1,555,492,294 B ≈1.448 GiB；release 503972127；25 资产共 1,555,494,238 B；package 61s / upload 267s / 全 run 449s；34/34 核对 PASS；已清理**；其 release 于 13:37:37Z 被清理，故 24 片本机全量下载/重组未完成（part-001 已下载核对、其余 404）——完整下载重组链路由 run3/run2 覆盖；默认 part_mib=1800 对 2.19GB 快照预计 1 片（archive 1.45GiB < 1800MiB，上传约 4–5 分钟）；**正式全量默认参数归档未执行**；以 ARCHIVE-WORKFLOW-NOTES §10.7/§13 为准）。**未完成**：**全部 UI 实机未执行（BLOCKED by lock screen，20:13/20:39 起）**：`/savesync archive` 命令/目标=当前世界报错/5s 确认窗/取消/Block 屏/进入、Mismatch/ADOPT 屏、`archive.enabled=false`/`autoPull=false` 边角、托盘气泡视觉；**正式 main 归档/强推未做**；**测后清理已完成（seeder-h `Clear-ArchiveE2E.ps1`，21:35:54）**：删除 release id 503958906、tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`、临时 ref `refs/savesync-archive/test-big1`、测试分支 `archive-e2e`；AFTER `heads=[refs/heads/main@384914aa02bd0093fc212f02fdcf97568ac7d24e]`、archiveRefs=0、release/tag 清空、cleanup OK；main 未动、E/D 未动（clean）；摘要证据 `test-logs/archive-reopen/platform/cleanup-*.json`；ADOPT 真实失败回滚、真实失败清理/权限/大资产/120min 超时/并发、`actions/checkout@v4` 未 pin、classic PAT 组合、`outcome` 无独立字段、游戏关闭后无常驻守护、公开仓 Release 公开可下载等未完全实测/已列限制；以 `ARCHIVE-TEST-REPORT.md`、`ARCHIVE-WORKFLOW-NOTES.md`、`E2E-REPORT §16` 为准 | `test-logs/e2e/runs/archive-e2e/`、`test-logs/archive-reopen/`、`test-logs/archive-workflow/`、`docs/ARCHIVE-WORKFLOW-NOTES.md`、`E2E-REPORT.md` §16 |
| 新版最终 jar / main / CI（含 T15–T21） | **最终 jar `build/libs/savesync-0.1.0.jar`：527,719 B、21:27:18、SHA-256 `acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`**（167 entries / 150 classes；lang 105/105；32 键；与 21:14:47 候选字节一致 = e2e-h 实测候选）；**最终 clean build（`--no-build-cache`，21:27:10–21:35:42，`BUILD SUCCESSFUL in 8m 31s`，EXIT 0）：38 suites / 222 tests / 222 passed / 0 failed / 0 errors / 0 skipped**（acceptance 73 + core 39 + helper 20 + mod 88 + Smoke 2；旧 159/28 → +63/+10）；证据 `docs/logs/build-release.log` 新段（21:37，91.5KB）、`test-logs/acceptance/20261230-132721/cases/`（73 份）、`run-full-211711.log`；**最终 main 提交/CI run 以 `build-release.log` 最新段与仓库 main 最新提交为准**；旧成果提交 `18158fc`/CI #13 与 `C88F1EC6` 仅代表 T1–T14 版本；Structure-1 main `384914aa…` 为 v3 workflow 提交（非最终软件 jar） | `docs/logs/build-release.log` 最新段、`docs/ARCHIVE-TEST-REPORT.md`、`docs/TEST-REPORT.md` v1.2、`test-logs/acceptance/20261230-132721/` |
> 汇报/对外口径（2026-12-30 21:55，最终）：**可以说**「T1–T14 最终 jar `C88F1EC6…` clean build 159/159；T15–T21 归档重开实现/自动化：core 单测 16/16+harness 9/9、mod 88/88+夹具 49/49、独立验收 22/22、jar CLI 3/3；真实 GitHub 非 main 测试分支 `archive-e2e` 归档 run2 COMPLETED（Release id 503958906、tag `0-adf4db23…-SaveSync-2026-12-30-21.15`、assets `0-part-001.zip` 1.95MB+SHA256SUMS、SHA256 一致、archive-e2e=C、main `384914a` 未变、本地 HEAD=C/seq=1/clean、trayShown=true）；v2 draft-id bug 已在 run1 暴露并修复（v3）；Structure-1 main `384914aa…`（v3 workflow；E/D HEAD=384914aa clean）」。**不能说**「归档重开 UI 实机已通过」「正式 main 归档/强推已做」「最终新 jar/全量已定稿」「托盘气泡视觉已验证」——**UI 实机（命令/5s/Block/进入、ADOPT）因桌面锁屏未执行（BLOCKED/待解锁）；正式 main 归档/强推未做；**测后清理已完成（seeder-h `Clear-ArchiveE2E.ps1`，21:35:54）**：删除 release id 503958906、tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`、临时 ref `refs/savesync-archive/test-big1`、测试分支 `archive-e2e`；AFTER `heads=[refs/heads/main@384914aa02bd0093fc212f02fdcf97568ac7d24e]`、archiveRefs=0、release/tag 清空、cleanup OK；main 未动、E/D 未动（clean）；摘要证据 `test-logs/archive-reopen/platform/cleanup-*.json`；**最终 clean build 222/222、38 suites、最终 jar `ACD654C0…`；E2E-REPORT §16 = 108,796 B / SHA `BCADCB90…`；最终 main 提交/CI 以 `build-release.log` 最新段与仓库 main 最新提交为准**；以最新 E2E-REPORT §16、ARCHIVE-TEST-REPORT、ARCHIVE-WORKFLOW-NOTES、`build-release.log` 为准。
