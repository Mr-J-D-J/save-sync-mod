# SaveSync 部署、导入与 D 盘适配计划（DEPLOYMENT）

> 受众：项目维护者 / 服主。本文记录 **已完成** 的 E 盘实验副本初始化与 `Structure-1` 导入、`-test` 实例验证方法，以及 **D 盘原始存档适配计划（待用户最终确认后才执行；当前未执行）**。
>
> 最后更新：2026-12-29 20:05 +08:00。导入的权威细节与逐项证据见 [SAVE-REPO-IMPORT.md](SAVE-REPO-IMPORT.md)；E2E 见 [E2E-REPORT.md](E2E-REPORT.md)；验收见 [TEST-REPORT.md](TEST-REPORT.md)；玩家操作见 [USER-GUIDE.md](USER-GUIDE.md)；安全见 [SECURITY.md](SECURITY.md)。

## 目录

1. [范围与红线](#范围与红线)
2. [环境快照（2026-12-29）](#环境快照2026-12-29)
3. [E 盘实验副本初始化与 Structure-1 导入](#e-盘实验副本初始化与-structure-1-导入)
4. [导入结果与独立验证](#导入结果与独立验证)
5. [只读复核命令](#只读复核命令)
6. [`-test` 实例：实机 E2E 验证](#-test-实例实机-e2e-验证)
7. [D 盘原始存档适配计划（待用户最终确认后执行）](#d-盘原始存档适配计划待用户最终确认后执行)
8. [正式实例上线清单（D 适配确认后）](#正式实例上线清单d-适配确认后)
9. [新设备 / 新玩家加入](#新设备--新玩家加入)
10. [脚本与证据索引](#脚本与证据索引)
11. [回滚、重试与空间注意](#回滚重试与空间注意)
12. [当前验证状态与未验证项](#当前验证状态与未验证项)

---

## 范围与红线

**已完成（有日志证据）**

- 存档仓 `https://github.com/Mr-J-D-J/Structure-1`：**public**、默认分支 `main`；由 `scripts/save-repo-seed/Import-SaveRepo.ps1` 从 E 盘实验副本 `E:\save-sync-save-copy\联机` 初始化并分批导入；`main = 4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`；独立 `Verify-SaveRepo.ps1` **41/41 通过**。
- E 盘实验副本：已初始化为受管 Git 仓（`.git` 2083 MiB、`.gitignore` 受管块），原 4294 个存档文件 size+SHA-256 与导入前快照一致（只新增 `.git/` 与 `.gitignore`）。
- `-test` 实例（`…\versions\1.21.1-NeoForge_21.1.268-test`）：真实客户端 E2E 的 A 项（打开受管世界前自动拉取）**PASS**（候选 jar `2FD8EE8E`）；B/C/D 因用户锁屏未完成；最终 jar `FE21ACD6…` 尚未安装/复测（详见 [E2E-REPORT.md](E2E-REPORT.md)）。
- 全量测试/验收/运行时 harness：**最终全量 `run-full-195008.log` 75/75 PASS**（acceptance 28 + core 17 + mod 28 + smoke 2；0 failed/skipped；`BUILD SUCCESSFUL`）；组成：A 7 + B 16 + C 3 + D 2 = acceptance 28。`docs/logs/build-release.log`：`gradlew clean build --no-build-cache` 重新编译并重跑 13 suites / **75 tests / 75 passed / 0 failed / 0 skipped**，JAR 253,149 B、SHA-256 `FE21ACD6…`，与启用缓存的 clean build 字节一致。运行时 harness `mod-h-runtime-harness.log` 33/33 PASS。历史：旧 `run-b2-193445` 的 5 项失败含 1 项真实产品缺陷（D-05 历史误跟踪清理时 autoPush 暂存失败，core-h 已修复并复测）及其它夹具/并发干扰；另修复 `extraExcludeRules` 未拒绝 `.sync-chunks` 保护路径的缺陷；修复后 `run-b3-193757` 验收重跑 21/21 PASS。详细缺陷/修复见 [TEST-REPORT.md](TEST-REPORT.md) §3–§5。

**未执行 / 红线**

- ❌ **D 盘原始存档** `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机` **全程未触碰、尚未适配**；正式实例 `…\versions\1.21.1-NeoForge_21.1.268` 亦未改动。**在用户/lead 最终确认前，不向 D 写入任何文件、不复制 `.git`、不运行 `git init`、不启动带本模组的正式实例去打开它。**
- ❌ 未在正式实例启用模组自动同步；未用最终 jar 复测 E2E；未验证模组运行时经真实 GitHub HTTPS（带 token）的 fetch/push（真实 HTTPS token 写入只由 seeder 的临时 probe 分支推送/删除与 6 批全量导入证明，`test-logs/seed/probe.log` / `import.log`）。
- ❌ 不向模组源码仓 `Mr-J-D-J/save-sync-mod` 写入 token/存档；源码仓由维护者用 **SSH** 提交，token 只授权 `Structure-1`。
- ❌ 不向 `Structure-1` 推送 `voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`；不 force push；不重写已共享的 `main` 历史。
- ❌ 不在文档/日志/提交/聊天中写入 token 或 base64 认证串；开发 token `E:\save-sync-mod-secrets\github-token.txt`（93 B）只允许脚本静默读取。
- ❌ 不在 E 盘再复制完整存档 / 运行 `git gc`（E 当时仅余约 0.87–0.94 GiB）。

---

## 环境快照（2026-12-29）

| 位置 | 作用 | 当前状态 |
| --- | --- | --- |
| `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268` | **正式实例**（原版实例，`saves\联机` 为 D 原始存档） | **未适配、未触碰** |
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
- `-test\config\savesync-common.toml`：`enabled=true, autoPull=true, autoPush=true, branch=main, managedRemotes=["E:/save-sync-mod-test/e2e/remote/savesync-e2e.git"]`；**与正式/Structure-1 配置不同**，不要复制到正式实例。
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

### 当前结果（截至最后更新；以 [E2E-REPORT.md](E2E-REPORT.md) 为准）

| 项 | 结果 | 证据/说明 |
| --- | --- | --- |
| 基线 | `-test` 实例（79 mods）可启动、quickPlay 进 `PlainWorld`、Esc 暂停、保存退回标题、退出游戏 | PASS，`test-logs/e2e/runs/baseline-02/` |
| **A**：打开受管 `SyncE2E` 前自动 `fetch` + 快进 | **PASS**（候选 jar `2FD8EE8E`）：19:27:56 fetch → 19:27:57 `BEHIND_CLEAN → FAST_FORWARDED`（本地 `1989bbca` → `edc35cfe`，marker 到达）→ 19:27:58 门禁放行 → 19:28:09 世界加载；in-world 快照 HEAD=远端=`edc35cf` | `test-logs/e2e/runs/e2e-sync-01/` |
| 世界打开期间无 SaveSync 归因 Git 写 | PASS：除 `.git/index` 外所有 `.git` mtime ≤19:27:57.759（世界加载前）；`index` 的额外 mtime 经查是 mod-h 外部只读 `git status` 刷新 stat cache 所致（非产品写） | 同上 |
| **B**：退出世界后 autoPush | **BLOCKED（用户锁屏）**：已进入世界并暂停，尚未执行“保存并退回标题”；autoPush 未触发 | 解锁后补测；证据中不可写为通过 |
| **C**：非受管世界不被拦截/不被写 | **PARTIAL**：启动扫描正确分类，SyncE2E 打开期间 `PlainWorld`/`OtherRemoteWorld` 0 文件变化、`.git` 0 变化、远端 `other-not-managed.git` 未动；带模组实际进入这两世界未做（锁屏） | 同上 |
| **D**：`/savesync` 命令与 Mods 配置界面 | **BLOCKED（锁屏）**：未开始（quickPlay 绕过标题界面，需另起一次不带 quickPlay 的运行） | 解锁后补测 |
| 最终 jar 复测 | **待做**：A 用候选 jar `2FD8EE8E`；最终 jar `FE21ACD6…`（19:56，253,149 B，`E:\save-sync-mod-test\e2e\jars\savesync-0.1.0-FE21ACD6.jar` 副本）尚未安装/复测，解锁后需复跑 A/B/C/D | 见 `docs/logs/build-release.log` 与 E2E-REPORT |

**E2E 只证明**：真实 NeoForge 客户端里 Mixin 门禁在打开受管世界前拦截并完成快进拉取、非受管不被触碰（扫描/未写）；**不证明**：B/C/D 完整行为、真实 GitHub HTTPS + token 的模组运行时同步、最终 jar 已复测。解锁后的剩余步骤见 E2E-REPORT §5/§6/§7。

---

## D 盘原始存档适配计划（待用户最终确认后执行）

> **状态：未执行。** 以下是给用户/lead 审批的精确计划；**必须先获得用户最终确认**，再由 lead 指派执行者按步骤操作。**任何一步都不要对 D 做 `git reset --hard`、`git clean`、`git checkout`、`git stash` 或覆盖写。**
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

### 6. 启用并验收（正式实例）

1. **先不装 jar 或先 `enabled=false`**：启动一次正式实例（或只用命令行 git 验证），确认：
   ```powershell
   git -C $d status --short            # 干净（或只有待处理的 D 进度）
   git -C $d log --oneline -1          # 4678a4d 或门禁/推送后的新提交
   Get-ChildItem (Join-Path $d 'voxy') -Recurse -File | Measure-Object -Property Length -Sum   # 与 before 一致
   ```
2. 装最终 jar、配置、token 后启动游戏：
   - `logs/latest.log`：`SaveSync loading (modId=savesync, dist=CLIENT)`、`SaveSync 0.1.0 (savesync)`。
   - `logs/savesync.log`：`启动扫描完成：… 受管 1 …`（`联机` 为受管；其他无 `.git` 世界为未接管）。
   - 标题界面左下出现「SaveSync 存档同步」；Mods → SaveSync → Config 可打开且显示默认 allowlist。
3. **第一次打开 `联机`**：门禁出现（`UP_TO_DATE_CLEAN` → `NO_OP`，或 D 有本地进度 → 确认界面；或远端已前进 → `BEHIND_CLEAN → FAST_FORWARDED`）。按 [USER-GUIDE.md](USER-GUIDE.md#打开受管世界门禁流程) 操作；确认原存档内容/`voxy/` 仍在。
4. **第一次退出**：正常「保存并退回到标题屏幕」→ 看 `logs/savesync.log` 的 `推送：成功（新提交 …）`；核对远端 `main` 前进、本地 `HEAD = 远端`、`git status --short` 干净、`git ls-files` 无禁传路径、`voxy/` 仍在本地磁盘未被删除。
   > 注意：首次通过模组 autoPush 的提交会影响 `main`；在用户确认前不要把它当作已完成验收。真实 HTTPS token 的模组运行时 push 是首次在正式实例验证——若 `AUTH_*`/`PUSH_FAILED`，本地提交保留，按 USER-GUIDE 排障后 `retry`。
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

## 当前验证状态与未验证项

| 项 | 状态 | 证据 |
| --- | --- | --- |
| `Structure-1` 导入（E 副本、6 批、`main=4678a4d`、4231 文件/2,088.84 MiB、禁传 0、public/default main） | **完成并独立验证 41/41** | [SAVE-REPO-IMPORT.md](SAVE-REPO-IMPORT.md)、`test-logs/seed/verify.*` |
| E 副本原文件未被改动（4,294/4,294 size+SHA 一致；只新增 `.gitignore` 与 `.git/`） | **完成** | SAVE-REPO-IMPORT §7.3、`before-after-compare.log` |
| 真实 HTTPS + token 写入 `Structure-1`（seeder 6 批全程） | **已验证**（脚本侧；非模组运行时） | `test-logs/seed/import.log`、`probe.log`、`verify.log` |
| 全量测试（acceptance 28 + core 17 + mod 28 + smoke 2）/ 运行时 harness | **PASS**（`run-full-195008.log` 75/75，0 fail/skip；harness 33/33；以 TEST-REPORT 为准） | `test-logs/run-full-195008.log`、`test-logs/mod-h-runtime-harness.log`、`test-logs/run-b3-193757.log` |
| E2E A：打开受管世界前自动拉取 | **PASS**（候选 jar `2FD8EE8E`，本地 bare、无 token）；最终 jar `FE21ACD6…` 尚未复测 | [E2E-REPORT.md](E2E-REPORT.md) |
| E2E B/C/D | **待验证 / BLOCKED（用户锁屏）/ PARTIAL** | E2E-REPORT |
| 最终 jar 复测 | **待做**（最终包 `FE21ACD6…`，19:56 构建，253,149 B，未安装/未复测） | `docs/logs/build-release.log`、E2E-REPORT |
| 模组运行时经真实 GitHub HTTPS（带 token）fetch/push | **未验证** | — |
| D 原始存档适配 | **未执行；待用户最终确认** | 本文 §7 |
| 正式实例上线 | **未执行** | 本文 §8 |

> 汇报/对外口径：**可以说**「`Structure-1` 导入完成并经独立验证、E 盘副本已初始化为受管 Git 仓、核心验收与 harness 有日志证据、E2E 自动拉取已在真实客户端用候选 jar 通过」。**不能说**「全量 2.8 GB 已上传」「E2E 全部通过」「最终 jar 已实机验证」「正式实例/D 存档已启用」。
