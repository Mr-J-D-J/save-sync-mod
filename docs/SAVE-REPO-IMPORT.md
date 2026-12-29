# SAVE-REPO-IMPORT — E 盘联机存档 → 公开仓 `Structure-1` 初始化与分批导入

- 状态：**完成**（导入 2026-12-29 19:31:36–19:40:43 +08:00；独立验证 19:41:49–19:42:18 +08:00，**41/41 项通过**）
- 仓库：<https://github.com/Mr-J-D-J/Structure-1>（**public**，默认分支 `main`，本任务唯一远端）
- 工作树：`E:\save-sync-save-copy\联机`（E 盘实验副本；**D 盘原始存档/实例全程未触碰**）
- 最终提交：`4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`（本地 `HEAD` = 远端 `refs/heads/main` = 公开 partial clone 的 `HEAD`）
- 最终规模：**6 commits / 4231 files / 2,190,312,624 bytes（2,088.84 MiB）**

本文所有时间为 UTC（本地为 UTC+8）；证据文件在 `test-logs/seed/`，脚本在 `scripts/save-repo-seed/`。

---

## 1. 结果摘要

| 项 | 结果 | 证据 |
|---|---|---|
| 本地 `git status --porcelain=v1` | clean（0 条） | `verify.json` → `local.status-clean` |
| 本地分支 / 提交 | `main`，6 个提交 `Auto sync batch 1/6 … 6/6`，作者 `SaveSync <savesync@localhost>` | `import.log`、`verify.log` |
| 本地 HEAD | `4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a` | `git rev-parse HEAD` |
| 远端 refs | **只有 `refs/heads/main`**（probe 分支已删；无其他分支/tag） | `git ls-remote --heads origin`、GitHub API branches |
| 远端 main | `4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`（= 本地 HEAD） | `verify.log` → `remote.main-equals-local-head` |
| 远端内容 | 公开 `--filter=blob:none` 新克隆：`rev-list --count = 6`，4231 文件树与本地逐项（path+mode+sha）一致 | `verify.json` → `clone.*` |
| GitHub API（带 token） | `private=false`、`visibility=public`、`default_branch=main`、`permissions.admin=true`、`push=true`、`pushed_at=2026-12-29T11:40:39Z` | `verify.log`、第 7 节 |
| 远端仓库 `size`（API） | 验证时 `size_kb=0`（GitHub 异步统计索引尚未刷新，见 §7.4；不据此判断为空） | `verify.json` `RepoSizeKiB=0` |
| 树内容 | 4231 files / 2,190,312,624 B；`git ls-files`、index、工作树候选三方一致 | `tree.count-and-bytes`、`worktree.equals-tree`、`index.equals-tree` |
| 最大 blob | `16,977,920 B`（16.19 MiB）`region/r.4.-8.mca`；无 ≥40 MiB 非 voxy 文件；远低于 100 MB 单文件硬限制 | `verify.json` `MaxBlobBytes` |
| 禁传路径 | `voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`、`.git` 在 index / commit / 远端 clone 树中 **0 条** | `tree.no-forbidden-paths`、`clone.no-forbidden-paths` |
| 被忽略且不在树内 | 64 条 = `voxy/` 46 + `session.lock` 1 + `*.bak` 16 + `level.dat_old` 1 | `excludes.ignored-files-are-outside-tree` |
| `.sync-chunks` | 源存档当前 0 个文件，故树内 0；保护规则 `!.sync-chunks/` / `!.sync-chunks/**` 已验证（dry-run 中 `chunk.log` 能入库） | `excludes.protection-negation`、§6 |
| 原存档文件是否被改动 | **4294/4294 文件 size+SHA-256 与导入前快照一致**；260 目录齐全；工作树仅新增 `.gitignore`（`.git/` 除外） | `before-after-compare.log`、§8 |
| Token 泄漏 | token / base64 未出现在 remote URL、`.git/config`、`test-logs/seed/**`、`verify.json` | `secret.not-in-remote-url-config-or-logs` |
| E 盘 | 导入前 free **3017.8 MiB** → 导入完成 free **887.1 MiB**（`.git` 2083 MiB）；验证时 907.8 MiB；watcher 全程最低 **600.9 MiB**（外部并发任务瞬时占用，见 §8/§9）；watcher 停后 11:45:13Z 其他任务仍使 free 波动到 739.8 MiB | `space.log`、`space-watch.log` |

**结论：E 盘实验副本已初始化为真正的受管 Git 仓库并完整、可验证地导入公开仓 `Mr-J-D-J/Structure-1` 的 `main`；远端历史仅含 6 个批次提交，无 force push，无禁传文件。**

---

## 2. 预检（只读）

### 2.1 本地存档副本（导入前）

| 项 | 数值 |
|---|---|
| 根目录 | `E:\save-sync-save-copy\联机` |
| 初始状态 | **无 `.git`、无 `.gitignore`、无 `.sync-chunks`**；26 个顶层条目；reparse point = 0 |
| 全部常规文件 | 4294 个 / 3,079,692,805 B（2,937.02 MiB） |
| `voxy/`（受管排除） | 46 个 / 889,263,166 B（848.07 MiB），含 `config.json`、`storage/000100.sst` 等 |
| 其他受管排除 | 18 个 / 117,193 B：`level.dat_old`、`session.lock`、`serverconfig/*.bak` ×16（无 `logs/`、`crash-reports/` 目录） |
| **候选** | **4231 个 / 2,190,312,624 B（2,088.84 MiB）** = 4230 个非 voxy 非排除文件 + 新增 `.gitignore` 178 B |
| 最大文件 | `region/r.4.-8.mca` 16,977,920 B（16.19 MiB） |
| ≥40 MiB 的非 voxy 文件 | **0 个**（因此无需 `LargeFileChunker` 分片；初始 raw 仓仅收 <40 MiB 文件） |
| 特殊文件名 | 仅 1 个非 ASCII：`enxv_aeronautics_server_structures/b1235eb6-b9f3-4f5f-a46e-812213a5c381/B52改.excraft`（59,236 B）；无控制字符/前导 `-`/`:`；最长相对路径 115 字符 |
| 快照 | `E:\save-sync-mod-test\reports\snapshots\save-copy-before.tsv`（test-dev 2026-12-29T10:59:25Z 生成；4294 F + 260 D）保留未动；导入后对比见 §8 |

### 2.2 远端与凭据

- `https://github.com/Mr-J-D-J/Structure-1` 初始为**空仓**：`git ls-remote --heads` 无任何 ref；GitHub API `size=0`、`private=false`、`visibility=public`、`default_branch=main`、`created_at=2026-12-29T11:10:16Z`。
- Token 文件 `E:\save-sync-mod-secrets\github-token.txt`：93 字节、纯 ASCII、无 BOM、单行（`github_pat_…`）。仅由脚本 `[IO.File]::ReadAllBytes` 读入子进程环境，**不写入任何文件/日志/argv/remote URL**；日志中的 token、base64、Authorization 均被脱敏。
- 授权方式：子进程 env `GIT_CONFIG_COUNT=1`、`GIT_CONFIG_KEY_0=http.https://github.com/.extraHeader`、`GIT_CONFIG_VALUE_0=AUTHORIZATION: basic <base64(x-access-token:token)>`；每次 `git` 调用加 `-c credential.helper=` 并设 `GIT_TERMINAL_PROMPT=0`、`GCM_INTERACTIVE=never`、`LC_ALL=C`，避免本机 credential manager 弹窗/落盘。`origin` 仅 `https://github.com/Mr-J-D-J/Structure-1.git`（无 `@`、无凭据）。
- 授权实测：临时 probe 分支推送成功（见 §5）；API 返回 token 对该仓 `admin=true`、`push=true`、`pull=true`。

---

## 3. 方案与脚本

| 文件 | 作用 |
|---|---|
| `scripts/save-repo-seed/Import-SaveRepo.ps1` | `-Action Plan` 只读扫描+分批计划；`-Action Run` 初始化/续跑 + 逐批 add/commit/push + 空间守卫 + 远端清理。**UTF-8 with BOM**（Windows PowerShell 5.1 才会正确解析默认路径中的中文） |
| `scripts/save-repo-seed/Verify-SaveRepo.ps1` | 独立验证：本地/远端/clone/API/禁传/密钥/空间；输出 `verify.log` + `verify.json` |
| `test-logs/seed/plan.json` | 4231 条候选、6 批路径清单、`planHash` |
| `test-logs/seed/state.json` | 批次状态、SHA、提交/推送/空间记录、清理标记、`lastError` |
| `test-logs/seed/import.log` / `space.log` / `space-watch.log` | 导入全量（脱敏）日志、阶段空间、5 s 采样 |
| `test-logs/seed/probe.log` | probe 推送/删除尝试记录（脱敏） |
| `test-logs/seed/verify.log` / `verify.json` | 41 项检查明细 |
| `test-logs/seed/before-after-compare.log` | 与 test-dev before 快照的 4294 文件哈希对比 |
| `test-logs/seed/dryrun/**` | 小规模 dry-run 日志/计划/状态（§6） |
| `E:\save-sync-mod-test\seed-repo\{dryrun,probe-seeder-h,verify-clone}` | dry-run 夹具+本地 bare 远端、probe 仓、公开 partial clone（均很小，未在存档根内） |

正式执行命令：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File E:\JavaProjects\save-sync-mod\scripts\save-repo-seed\Import-SaveRepo.ps1 -Action Run -SaveRoot 'E:\save-sync-save-copy\联机'
powershell -NoProfile -ExecutionPolicy Bypass -File E:\JavaProjects\save-sync-mod\scripts\save-repo-seed\Verify-SaveRepo.ps1 -SaveRoot 'E:\save-sync-save-copy\联机'
```

### 3.1 受管排除（与 `core/ManagedExcludes.java` 一致）

`git init` 后写入两份同样的受管块（`.gitignore` 随仓提交；`.git/info/exclude` 仅本地生效）：

```
# >>> SaveSync managed >>>
voxy/
session.lock
logs/
crash-reports/
*.tmp
*.log
*.bak
level.dat_old
.DS_Store
Thumbs.db
!.sync-chunks/
!.sync-chunks/**
# <<< SaveSync managed <<<
```

- `.gitignore` 为新建，178 B（LF，UTF-8 无 BOM）；`.git/info/exclude` 419 B（git 默认注释 + 空行 + 受管块）。合并逻辑复刻 `ManagedExcludes.upsertManagedBlock`：保留块外内容、幂等、仅替换最后一个完整块（dry-run 与重复运行验证幂等）。
- **候选不是靠 `.gitignore` 猜的**：扫描器对 4294 个文件显式套用内建规则（大小写不敏感、防漏；`.sync-chunks/**` 优先保护），只把候选写进 NUL pathspec；`git add` 永远没有 `-A`/`.`。
- 自检：`git check-ignore --no-index` 11 个禁传样例全部命中；`.sync-chunks/protection-probe.log` 与 `.gitignore` 均不被忽略。

### 3.2 Git 配置（仅 `--local`）

`user.name=SaveSync`、`user.email=savesync@localhost`、`core.autocrlf=false`、`core.quotepath=false`、`core.longpaths=true`、`core.safecrlf=false`、`commit.gpgsign=false`、**`gc.auto=0`**、`maintenance.auto=false`、`core.fsmonitor=false`、`remote.origin.url=https://github.com/Mr-J-D-J/Structure-1.git`。  
`gc.auto=0` 是刻意的：E 盘仅余 ~0.9 GiB，自动 gc/repack 会临时产生第二份对象，可能击穿 600 MiB 安全线；本次未运行 `git gc`（对象保持 loose/dedup，见 §7.4）。

### 3.3 分批与提交/推送

- 规则：按相对路径排序后**贪心**装批，每批 ≤ **512 MiB** 且 ≤ **1500 文件**；单文件超限才会独占（本次没有）。
- 每批：NUL pathspec 写入 `<save>\.git\savesync-seed\batch-XX.paths` → `git --literal-pathspecs add --pathspec-from-file=… --pathspec-file-nul` → 校验 staged 数量 = 计划数（不等则**不提交**直接停）→ `git commit -q -m "Auto sync batch i/6 <批次开始UTC>"` → `git push --porcelain --progress origin <sha>:refs/heads/main`（**无 `--force`、无 `+`、无 `-f`**）→ `git ls-remote origin refs/heads/main` 必须等于该 `<sha>`。
- 提交身份：`SaveSync <savesync@localhost>`；消息格式与 `PushBatcher` 一致：`Auto sync batch i/N yyyy-MM-dd'T'HH:mm:ss'Z'`。
- `--pathspec-from-file` 在 git 2.54 必须位于仓库内，故临时 pathspec 放在 `.git/savesync-seed/`（永不被跟踪；6 个文件合计 <10 KB）。
- 脚本支持 `-MaxBatches K`（只做到第 K 批）与再运行续跑；`-BatchMiB`/`-BatchMaxFiles`/`-MinFreeMiB` 可调（本次用默认 512/1500/600）。

---

## 4. 正式批次表

| # | 文件数 | 字节数 | MiB | 提交时间 (UTC) | 推送完成 (UTC) | push 耗时 | commit SHA | push 后 E free (MiB) |
|---|---:|---:|---:|---|---|---:|---|---:|
| 1/6 | 819 | 535,791,828 | 510.97 | 11:31:48 | 11:34:02 | 133.7 s | `a13c2acfc528584eb5db56124bbe064257167f6a` | 2497.0 |
| 2/6 | 159 | 535,937,024 | 511.11 | 11:34:11 | 11:35:57 | 106.7 s | `6de29292357861a75e350d35cde4612d9e54670a` | 1991.1 |
| 3/6 | 1168 | 530,963,839 | 506.37 | 11:36:08 | 11:38:01 | 113.0 s | `5274a60a1f5ae61580ca411f5ede789e2f790363` | 1446.2 |
| 4/6 | 236 | 536,420,352 | 511.57 | 11:38:11 | 11:40:18 | 126.9 s | `db327267579a5ee5a084c2b97c7644df1fb4020c` | 930.1 |
| 5/6 | 1500 | 49,774,159 | 47.47 | 11:40:21 | 11:40:29 | 8.1 s | `34d8c69ff839741f0be5472dfb2f1f29117ec277` | 887.2 |
| 6/6 | 349 | 1,425,422 | 1.36 | 11:40:31 | 11:40:33 | 1.7 s | `4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a` | 887.1 |
| **合计** | **4231** | **2,190,312,624** | **2,088.84** | 11:31:40–11:40:31 | 11:34:02–11:40:33 | **≈490 s** | 6 commits | 最低 887.1 |

- 每批 push 后立即 `ls-remote` 校验；`state.json` 中 `pushed=true` 为校验通过后写入。
- 实际提交 subjects：`Auto sync batch 1/6 2026-12-29T11:31:40Z` … `6/6 2026-12-29T11:40:30Z`；顺序 `a13c2ac → 6de2929 → 5274a60 → db32726 → 34d8c69 → 4678a4d`（每批一个 commit，历史线性，无 merge/空提交）。
- 本地未做 pack：`git count-objects -vH` → `count: 1582; size: 2.03 GiB; in-pack: 0`（4231 个路径去重后 1582 个 loose 对象：大量空 region 文件共享同一 blob）。push 时 git 自行 delta 压缩传输（如批 1：510.97 MiB 内容 → 348.96 MiB pack；批 1–4 各约 100–134 s，有效上传 ≈2.6–3.6 MiB/s）。
- 墙钟：`11:31:36Z` 运行开始 → `11:40:43Z` 导入完成 = **9 分 07 秒**。

---

## 5. probe 分支与 GitHub 空仓 `default_branch` 事件（已清理）

1. `11:22:49Z`：用临时仓 `E:\save-sync-mod-test\seed-repo\probe-seeder-h`（1 个文本文件 `probe.txt`，commit `70a8353dec5d810838b4eea6f7abe32216ce8192`）推送 `probe/seeder-h-20261229-112249` 验证 HTTPS 写权限：**exit 0，2.5 s，3 objects / 370 B**。未触碰 `main`。
2. 随后 GitHub 把空仓的 `default_branch` 自动设为这个**首个被推送的分支**（`probe/seeder-h-20261229-112249`），导致 `git push origin --delete` 被拒：`refusing to delete the current branch`。当时远端无 `main`。
3. 按 lead 指示：**首推 main 成功前不删 probe；6 批全部推到 main 并核对后才清理**。批 1 推送成功后 `main` 已存在，但 probe 继续保留直至导入结束。
4. `11:40:34Z` 批 6 推送成功、`HEAD=远端 main=4678a4d`、6 个提交都在远端链上后，才依次执行：
   - `11:40:36Z` API 读 `default_branch=probe/…` → `11:40:38Z` `PATCH /repos/Mr-J-D-J/Structure-1 {"default_branch":"main"}` → 返回 `default_branch=main`；
   - `11:40:39Z` `git push --porcelain origin --delete probe/seeder-h-20261229-112249`（普通删除，非 force）→ `11:40:40Z` 成功；
   - `11:40:42Z` `ls-remote --heads` → 仅 `refs/heads/main`；
   - `11:40:43Z` 记录 `Remote cleanup verified: only refs/heads/main exists, default_branch=main, private=false, main=4678a4d…`。
5. 独立验证再确认：API branches 只有 `main`（top sha 4678a4d…），`git ls-remote` 只有 `refs/heads/main`；`verify.json` 的 `remote.only-main-head`、`github.branches-only-main` 通过。probe 提交未进入 main 历史（main 首个提交 `a13c2ac` 的父提交为空）。
6. 收尾时另做一次独立密钥扫描（`test-logs/seed/**` 15 个文件 + 脚本 2 个 + 本 docs + `.git/config`、`.git/savesync-seed/*`、`.gitignore`、`.git/info/exclude`，共 27 个文件）：token 命中 **0**、base64 命中 **0**、`Authorization: basic/bearer <长串>` 命中 **0**；remote URL 不含 `@`/token；docs 中无 token 字面量。lead 亦独立复核远端 main、partial clone 4231 文件、禁传 0、6 提交链与 verify 41/41 一致。

> 经验：向**空仓**首次推送非默认分支会让 GitHub 把它设为默认分支；未来新仓应确保第一次推的就是 `main`，或按上述顺序在 main 落地后 PATCH + 删除。

---

## 6. 小型 dry-run（正式导入前）

- 位置：`E:\save-sync-mod-test\seed-repo\dryrun\{save,remote.git}`，本地 bare 远端；日志 `test-logs/seed/dryrun/`。为强制多批用 `-BatchMiB 1 -BatchMaxFiles 5`（**不是**正式参数）。
- 夹具：27 文件 / 2.43 MiB：12×150 KB `region/r.N.mca`、1×150 KB 含中文+空格名 `data/存档 测试.dat`、`level.dat`、`.sync-chunks/chunk.log`（1000 B）与 `.sync-chunks/manifest.json`、`voxy/big.sst`（600 KB）及 10 个排除样例（`session.lock`、`logs/latest.log`、`crash-reports/crash.txt`、`serverconfig/a.toml.bak`、`x.tmp`、`x.log`、`x.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`）。
- 结果：候选 17 文件 / 1,951,195 B → 4 批（5/5/5/2 文件；0.14 / 0.72 / 0.72 / 0.29 MiB）。`-MaxBatches 2` 先完成批 1–2 → 再 `-Action Run` 续跑批 3–4：4 commits、`status` clean、`main` = 远端 main、4/4 在远端；`voxy/`、10 个排除样例均未入库；`.sync-chunks/chunk.log` 虽以 `.log` 结尾**仍被跟踪**；`data/存档 测试.dat` 正常入库。
- dry-run 过程中发现并修复的脚本缺陷（正式运行前均已回归）：
  1. 全局 `GIT_LITERAL_PATHSPECS=1` 使 `git check-ignore` 报 `pathspec magic ... 'literal'` → 改为仅 `git add` 前加 `--literal-pathspecs`；
  2. `--pathspec-from-file` 指向仓外 → git 2.54 要求文件在仓内 → 改放 `.git/savesync-seed/`；
  3. PowerShell 数组字面量里 `'a=' + $var` 被逗号优先级拆成两个参数 → 先算 `$fromFileArg`；
  4. 续跑时把“批次 commit 是远端 tip 的祖先”误判为 non-fast-forward → 改为祖先即在远端，跳过重推；
  5. 状态对象缺少 `finalHead` 属性 → 改用 `Add-Member` 并写入初始 schema；
- 另：正式运行**第 1 次启动**因脚本无 BOM 在 Windows PowerShell 5.1 下把默认中文路径读成乱码，`FATAL: save root not found`，**在 init 之前**退出（无任何文件改动；记录保留为 `import-attempt1-utf8-literal.log`）；随后给两个脚本加 UTF-8 BOM 并显式传 `-SaveRoot`，正式导入成功。这段失败也证明脚本在未初始化前失败不会留下 `.git`/`.gitignore`。

---

## 7. 完成验证（独立于导入脚本；证据 `test-logs/seed/verify.log` / `verify.json`）

`Verify-SaveRepo.ps1` 退出码 **0**：**passed=41, failed=0, total=41**（`11:41:49Z–11:42:18Z`）。关键项：

| 检查 | 结果 |
|---|---|
| `local.is-git-worktree` / `branch-is-main` | true / `main` |
| `local.status-clean` | 0 条 |
| `local.origin-url-token-free` / `origin-exact` | 仅 `https://github.com/Mr-J-D-J/Structure-1.git`，无 `@`/token/password |
| `local.config-expected` | `user.name=SaveSync`、`user.email=savesync@localhost`、`autocrlf=false`、`quotepath=false`、`longpaths=true`、`gc.auto=0`、`commit.gpgsign=false` |
| `local.commit-count` / `subjects-ordered` / `head-equals-last` | 6 / `Auto sync batch i/6` 顺序正确 / `4678a4d…` |
| `tree.count-and-bytes` | **4231 / 2,190,312,624 B（2,088.84 MiB）**，与预期一致 |
| `tree.max-blob-below-100MiB-limit` / `no-blob-at-or-above-40MiB` | 16,977,920 B（16.19 MiB）`region/r.4.-8.mca`；<40 MiB |
| `tree.no-forbidden-paths` | 0 条（逐条扫描 4231 个树路径） |
| `tree.sync-chunks-tracked` | 0（源中不存在；保护规则另验通过） |
| `worktree.candidate-count-bytes` / `worktree.equals-tree` / `index.equals-tree` | 4231 / 2,190,312,624；missing=0 extra=0 sizeMismatch=0；index 4231 = 树 4231 |
| `excludes.gitignore-managed-block` / `info-exclude-managed-block` | 178 B / 419 B，12 条规则齐全、块标记正确 |
| `excludes.check-ignore-samples` | 11/11 被忽略 |
| `excludes.protection-negation` | `.sync-chunks/protection-probe.log` 与 `.gitignore` 不被忽略（check-ignore exit 1） |
| `excludes.ignored-files-are-outside-tree` | ignored 总数 64 = voxy 46 + session.lock 1 + logs/crash-reports 0（`*.bak`16 + `level.dat_old`1 计入其余） |
| `remote.ls-remote-succeeded` / `only-main-head` / `main-equals-local-head` | 仅 `refs/heads/main@4678a4d…` |
| `github.repo-public-not-private` | `private=False visibility=public` |
| `github.default-branch-main` | `main` |
| `github.branches-only-main` | branches=`main`，topSha=`4678a4d…` |
| `github.size-reported` | **`size_kb=0`**（见 §7.4；pushed_at=11:40:39Z、permissions push/admin=true；仓库元数据一致） |
| `clone.partial-clone-succeeded` | `git clone --no-checkout --filter=blob:none --no-tags --single-branch --branch main` 到 `E:\save-sync-mod-test\seed-repo\verify-clone` 成功，仅 0.1 MiB |
| `clone.head-equals-local-head` | `4678a4d…` |
| `clone.all-batch-commits-present` / `commit-chain-identical` | `rev-list --count=6`；6 条 `sha+subject` 与本地完全一致 |
| `clone.tree-identical-to-local` | remoteCloneTree=4231，localTree=4231，path+mode+sha 集合相等 |
| `clone.no-forbidden-paths` | 0 条 |
| `clone.remote-gitignore-blob-fetched` | 公开 partial clone 按需拉取 `HEAD:.gitignore`，受管块/规则正确 |
| `clone.remote-level.dat-blob-fetched` | 远端 `level.dat` blob 懒拉取成功：18,245 B = 本地 18,245 B |
| `storage.e-free-above-600MiB` / `git-dir-size-positive` | free=907.8 MiB / `.git`=2083 MiB |
| `secret.not-in-remote-url-config-or-logs` | token 与 base64 在 remote URL、`.git/config`、`test-logs/seed/**`（含 verify.json）均 0 命中 |

### 7.1 远端树/提交核对（不依赖本地对象）

- `git ls-remote --heads origin` → 仅 `4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a refs/heads/main`。
- 公开（不带 token）partial clone：`HEAD=4678a4d…`；`git log --reverse --format='%H %s'` 6 条与本地逐字相同；`git ls-tree -r -z HEAD` 4231 项与本地 `path+mode+sha` 全等；禁传扫描 0；`git show HEAD:.gitignore`、`git cat-file -s HEAD:level.dat` 触发公开懒拉取成功。
- 因此 6 个批次 commit 全部在远端链上（非仅 tip）。

### 7.2 禁传规则明细

- 扫描口径（与 `ManagedExcludes` 一致）：目录组件 `voxy`、`logs`、`crash-reports`、`.git`；文件名 `session.lock`、`level.dat_old`、`.DS_Store`、`Thumbs.db`；后缀 `.tmp`、`.log`、`.bak`；唯一例外：`.sync-chunks/` 下受保护文件不被这些规则排除（当前 0 个）。
- 本地树 + index + 工作树候选 + 公开 clone 树四处扫描均为 **0**；`git ls-files --others --ignored --exclude-standard -z` 确认 64 个被忽略条目（voxy 46、session.lock 1 等）均不在树内。`voxy/` 的文件数 46 与导入前一致（未上传任何 voxy 对象）。

### 7.3 原存档未被改动（对照 test-dev before 快照）

`before-after-compare.log`（`11:42:48Z`）：以 `E:\save-sync-mod-test\reports\snapshots\save-copy-before.tsv`（`10:59:25Z`）为基准，重算工作树中全部 F 条目的 SHA-256：

- 快照 4294 文件 / 260 目录；**missing=0，size/content changed=0，hashErrors=0**（4294/4294 size+SHA-256 完全相同）。
- 工作树相对快照新增（排除 `.git/`）：**仅 `.gitignore` 1 个文件**；无新增/缺失目录。
- 即：本次只新增了 `.git/`、`.gitignore`（以及 `.git/info/exclude` 这个新建 metadata 文件中的受管块）；原 4294 个存档文件一字节未变，D 盘未触碰。

### 7.4 关于 GitHub API `size_kb=0`

- `GET /repos/Mr-J-D-J/Structure-1`（带 token 与匿名均试）在 `11:41:20Z`、`11:42:13Z`、`11:43Z`、`11:45:13Z` 多次返回 `size_kb=0`，同时 `pushed_at=2026-12-29T11:40:39Z`、`updated_at=2026-12-29T11:13:27Z`（旧）、branches/main 均正确。GitHub 的仓库 `size`（磁盘占用统计）是**异步刷新**的索引；本仓是新建后一次性推入 ~2 GiB 的大仓，验证窗口内尚未刷新，**不要解读为空仓**。
- 独立证据：公开 partial clone 得到 6 commits / 4231 文件树（sha 全等）；本地 `git count-objects -vH` → `count: 1582; size: 2.03 GiB; in-pack: 0`，`.git` 目录 **2083 MiB**；push 时 git 日志显示每批 pack 大小（批 1 348.96 MiB、总传输量 ≈1.6–1.9 GiB）。待 GitHub 统计刷新后（可能数分钟）API `size` 应显示约 2 GiB 量级（≈2,100,000–2,200,000 KB，以实际为准）；本文件记录验证时点值 `0`。
- 验证脚本把 `size` 检查写成「`size>0` 或（`pushed_at` 已更新 + `default_branch=main` + `private=false`）」并在 detail 标注滞后，不把 GitHub 统计延迟误报为导入失败。

---

## 8. E 盘空间记录

| 时点 | E free (MiB) | `.git` (MiB) | 说明 |
|---|---:|---:|---|
| 导入前（11:31:36Z） | 3017.8 | 0 | 预检扫描后、init 前 |
| init 后 | 3017.7 | 0 | `.gitignore`/exclude 已写 |
| 批 1 commit 后 | 2504.4 | 511.2 | loose 对象 ≈ 内容大小 |
| 批 1 push 后 | 2497.0 | 511.2 | 上传不额外占 E（无临时 pack） |
| 批 2 commit 后 | 1984.6 | 1022.4 | |
| 批 2 push 后 | 1991.1 | 1022.4 | |
| 批 3 commit 后 | 1482.1 | 1529.0 | |
| 批 3 push 后 | 1446.2 | 1529.0 | |
| 批 4 commit 后 | 739.7 | 2040.7 | 同时有外部进程写 E，见下 |
| 批 4 push 后 | 930.1 | 2040.7 | 外部瞬时占用已释放 |
| 批 5 commit/push 后 | 887.7 / 887.2 | 2082.8 | |
| 批 6 commit/push 后 | 887.1 / 887.1 | 2083.0 | |
| **导入完成（11:40:43Z）** | **887.1** | **2083** | `import-complete` |
| 验证时（11:42:18Z） | 907.8 | 2083 | 独立 Verify 采样 |
| 之后 | 940.2（11:43Z）→ 739.8（11:45:13Z） | 2083 | watcher 已于 11:42:27Z 停止；E 盘 free 仍随其他并发任务波动，`.git` 不再增长 |

- **独立 watcher**（`space-watch.log`，5 s 采样，11:31:01Z–11:42:27Z）：138 个样本，**min=600.9 MiB**（11:38:47Z）、max=3020.2 MiB，`ALERT` 0 次；**全程未低于 600 MiB**。
- 波动解释：`.git` 单调增至 2083 MiB 后稳定；11:38 的 739.7→600.9→933 波动来自 E 盘上**其他并发任务**的瞬时大文件（`E:\save-sync-mod-test` 曾测得 508 MiB 而子目录稳定值 ~176 MiB，疑似 E2E 临时副本/构建产物；`.git` 当时未增长）。发现后已在 19:38 上报 lead，lead 协调测试阶段避让；随后未再触线。
- 脚本守卫（`-MinFreeMiB 600`，比 lead 后来放宽的 550 更严）：每批 **staging 前**要求 `free − (批字节×1.04 + 64 MiB) ≥ 600`，否则不 add/commit 直接 `SPACE_LOW` 停；每次 push 后若实际 `free < 600` 也在安全边界停并保留 commit/已推状态。本次每批前 projected free 均 ≥ 785.6 MiB，未触发。
- 估算 vs 实际：保守预估 `.git ≈ 2.26 GiB` → 预估剩 ~704 MiB；实际 `.git` 2083 MiB（2.03 GiB），导入后剩 **887.1 MiB**，位于先前报告区间（~0.87–1.0 GiB）内。**最终约剩 0.87–0.94 GiB（随其他进程波动）**。
- 后续注意：再让 E 盘增加 >0.2–0.3 GiB 的瞬时写入就可能逼近 600 MiB；不要在本机 E 上同时复制第二份完整存档或运行 `git gc`（见 §10.6）。

---

## 9. 回滚 / 重试 / 失败恢复

### 9.1 推送失败或网络中断（正常重试）

- 行为：失败即停，**保留本地 commit 与已推历史**；不 `reset --hard`、不 amend、不 force。`state.json.lastError` 记录脱敏错误；stdout 退出码 1。
- 重试：原命令重跑 `Import-SaveRepo.ps1 -Action Run -SaveRoot 'E:\save-sync-save-copy\联机'`：
  1. 重新扫描并核对 `planHash`（与 state 不同则 `PLAN_HASH_MISMATCH` 拒绝继续，防止工作树被改动后错位）；
  2. `git fetch origin main`，若远端 main 不是本地 HEAD 的祖先 → `NON_FAST_FORWARD` 拒绝；
  3. `rev-list --reverse <remoteMain>..HEAD` / 或远端无 main 时 `--reverse HEAD` → 依次逐 commit 推 `<sha>:refs/heads/main`（pending 先补推）；
  4. 循环 1..6：已提交的批次直接识别；已在远端（tip 或祖先）跳过；未提交的重新 `add`（先清空残留 index，仅 unstage，不动工作树）→ commit → push；
  5. 全部 6 批且 `HEAD=远端 main` 后才做 default_branch/ probe 清理与完成标记。
- 已在 dry-run 验证「中途停 → 续跑」；正式导入因 #1 编码问题重启一次（init 前失败，无副作用）。`Clear-Index` 处理了 add 后 commit 前中断的残留 staged。

### 9.2 空间不足暂停

- staging 前 `SPACE_LOW`：无新 commit，直接重跑即可。
- push 后 `SPACE_LOW`：该批已安全提交并推送、状态一致；释放空间后重跑，按 9.1 续跑剩余批次/清理。
- 若 `free` 突然 <600 但 push 正在传输：无法中途安全取消，脚本等待该批完成后立即按 post-push 规则处理（watcher 同时留证）。本次最低 600.9，未触发。

### 9.3 回滚选项（本次**未执行**；公开仓删除不可撤回已 clone/fork 的内容）

- **只撤销未推送的本地提交**：`git reset --soft HEAD~1`（或 `git reset --mixed`）只影响本地 index/历史，不改变已推远端；仅当该提交尚未推送。**已推送的提交不得 amend/rebase/force push。**
- **整体回滚远端**（需用户/lead 明确批准，且需 admin）：
  1. 因为 `main` 是默认分支，GitHub 拒绝删除默认分支；需要先在 GitHub 设置里把默认分支切到另一分支（或新建空分支），或**删除并重建仓库**；
  2. 之后才能 `git push origin --delete main`（或重建）；再按本脚本从零重导；
  3. 公开仓的旧对象可能被缓存/镜像/fork，回滚不能撤回已被克隆的数据。
- **本地重置**（仅当决定重导）：删除 `E:\save-sync-save-copy\联机\.git`（纯 metadata；原存档文件不受影响）与 `.gitignore`（若只需移除新增文件；其内容即受管块），保留 `plan.json`/`state.json` 归档；远端清空后再 `-Action Run`。不要只删 state 后对仍含旧 main 的远端重推，否则会 non-fast-forward。
- **不要**用 `git push --force` / `+` refspec / 删除重写已推历史；本任务从未使用 force。

### 9.4 其它失败

- `PLAN_HASH_MISMATCH`：工作树在两次运行间变化（游戏写入/外部改动）；先查 `plan.json`/`state.json`/`git status`，不要盲目重跑；若只是新增文件需人工决定是否重新规划（当前实现拒绝）。
- `PUSH_VERIFY_FAILED`：push 返回 0 但 `ls-remote` main ≠ 该 sha → 停；重跑会按远端实际 tip 判定（若为祖先续推，否则 non-fast-forward 报错）。
- `REMOTE_CLEANUP_INCOMPLETE`：6 批已在 main，但 PATCH/default/删 probe 未达预期 → 历史安全，重跑 `-Action Run` 重试清理（幂等；不会重推已存在批次）。
- `.git` 对象损坏：用 `git fsck --connectivity-only`（本次未跑全量 fsck；独立 clone 树与本地树全等已强证明内容）；工作树原件 + before 快照仍在，可在需要时重建本地仓。

---

## 10. 后续 D 盘适配步骤（**本次不执行**；D 原始存档/实例未触碰）

> 前置门槛：E 盘实验 + 本文件验收通过、用户/lead 明确批准动 D 之后再做。以下为操作清单，均**尚未执行**。

1. **冻结与快照 D**：记录 D 原始存档根路径；生成 before 快照（同 test-dev 的 `save-copy-before.tsv` 口径：F size + 磁盘 SHA-256 + D 目录）；确认 D 盘剩余空间 ≥ ~3.5–4 GiB（`.git` 初始 ~2.1 GiB + 工作缓冲 + 留 600 MiB；D 当前空间本任务未测）。
2. **确认 E↔D 基线差异**：比较 D 与 E 副本文件哈希；若 D 在 E 之后还有新进度，决定以 D 为准（不要让两个独立历史推同一个 `main`）。`voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp/*.log/*.bak` 应继续由受管规则排除。
3. **先做只读 Plan**：对 D 存档根运行 `Import-SaveRepo.ps1 -Action Plan -SaveRoot '<D存档根>' -LogDir '<独立日志目录>'`，核对：
   - 候选数/字节、最大 blob；**若出现 ≥40 MiB 的非 voxy 文件：停下**——按 core 设计这类文件应走 `LargeFileChunker` 分片进 `.sync-chunks/`（受保护规则已就绪），不能按本初始 raw 仓方式直接入库；本 seeder 不实现分片，需由 mod 的 `SyncService.autoPush` 或扩展脚本处理并先与 lead 确认。
   - 若 D 有用户既有 `.gitignore`：脚本会保留块外内容、只插入/替换受管块（已实现幂等）。
4. **选择接入方式（二选一，不要混用）**：
   - **A（推荐，增量对齐）**：在 D 存档根按同一配置 init（同受管块/identity/remote 无 token URL）。`git fetch origin main` 后比较 D 候选树与 `origin/main`；若 D == E 基线，可直接复用同一个 main 历史做首次对齐（可能只剩空提交/无提交）；若 D 是 E 的超集，按本脚本分批 commit+push，fast-forward 到 main（仍 ≤512 MiB/1500 文件、禁 force）。之后由 mod `SyncService` 接管增量 `autoPush`。
   - **B（把 E 的 `.git` 拷到 D 作种子）**：仅当 D 与 E 导入基线内容一致时，把 `E:\save-sync-save-copy\联机\.git` 复制到 D 存档根（Git 仓不记录 worktree 绝对路径；`.git/info/exclude`、本地 config 随行），D 端 `git status` 应只显示真实差异/无差异；之后 mod 增量推送 fast-forward。若 D 与 E 差异大或远端 main 已被别处推进，不要用 B。
5. **Token 与新 remote**：`.git/config` 只放无凭据的 `https://github.com/Mr-J-D-J/Structure-1.git`；token 继续只放 `E:\save-sync-mod-secrets\github-token.txt` 或 mod 的 secret 存储；不要把 token 写进 remote URL / 提交 / 日志（本脚本的 env extraHeader 方式已验证；mod 自己的凭据注入需按 `GitClient` 契约复核，注意禁用 GCM 弹窗/落盘）。
6. **D 盘空间与 gc**：`.git` 初始约 2.1 GiB；**不要立即 `git gc`**（需额外临时空间，可能击穿安全线）。待确认空间充足（如 D 盘空闲 ≥ ~3 GiB 额外）再考虑 `git gc --prune=now` 把 loose 对象压成 pack（本次未执行，压缩后体积未实测；按 push pack 比例估计可明显变小）；`gc.auto=0` 保持。
7. **接管验证**：mod 走一次真实 `autoPush` → 新 commit 必须 fast-forward；`git ls-files` 确认无 voxy/session.lock/logs/crash-reports/`*.tmp`/`*.log`/`*.bak`/`level.dat_old`；改动一个测试文件后 pull/restore 往返校验；再放开正常游戏。D 盘上的任何 `git` 操作先 `git status --short` 确认工作树干净/无 `.sync-chunks` 冲突。
8. **失败回滚**：按 §9；D 上未推送的本地提交可用 `--soft` 撤销；已推历史不重写。

> 注意：`.git/info/exclude` 是**本地文件**，不随 clone 分发；共享规则靠跟踪的 `.gitignore`。未来若把大文件路径写入 `.git/info/exclude`（`ManagedExcludes.ensureInfoExclude` 的 largePaths 机制），D 端必须由 mod 重新生成自己的 exclude；本仓当前无大文件排除项。

---

## 11. 公开可见性与 GitHub 限制警告

1. **公开仓 = 任何人可浏览/克隆/下载归档**。本仓包含 `level.dat`、`playerdata/`、`region/`、`serverconfig/`、`stats/`、`advancements/`、`data/` 等完整联机存档内容（除 `voxy/`、日志/锁/备份）。可能含玩家名/UUID/坐标/聊天等隐私信息；**`serverconfig/` 等配置可能包含 RCON 密码、Web token、服主邮箱等敏感项**（本次未做敏感内容审计）。用户已确认“公开存档仓是明确要求”，因此按公开执行；但请知悉：删除/改私有都不能撤回已被克隆、fork、缓存或搜索引擎收录的内容——如需撤下只能删仓并另行通知。公开仓上的 token **绝不能**再出现在存档/提交中（fine-grained PAT 仅 Structure-1；`.git` 不存 token）。
2. **GitHub 容量建议/限制**：GitHub 建议仓库 < **1 GiB**；超过后可能收到 GitHub Support 缩容提醒/限速，clone、fetch、网页浏览、Actions 等会变慢；本仓当前已 **~2.1 GiB**（远超建议值）。硬限制方面：单个 Git 对象/文件 < **100 MB**（本仓最大 16.19 MiB，安全），单次 push < **2 GB**（本仓每批 ≤512 MiB 内容、压缩传输 <~350 MiB，安全；GitHub 官方文档口径，本次未触限）。未使用 Git LFS。
3. **增长风险**：Minecraft 每次游玩会改写 region/level.dat 等，每次 autoPush 都新增 blob（旧版本永久留在历史），仓库会持续膨胀；建议：监控 `size`、避免频繁全量重写、保留 `voxy/` 排除、必要时归档并新开仓，或清理/重写历史（需全员重新 clone，禁止对已共享 main 静默 force）、定期 `git gc`（仅空间充足时）。`.sync-chunks` 只保护分片产物，不能阻止正常存档增长。
4. **Token 范围**：`github_pat_…` 仅对 `Structure-1` 有效（对 mod 仓失效）；若日后另建存档仓需重新授权。token 不在任何提交/日志/远端 URL；但请勿把 `E:\save-sync-mod-secrets` 目录纳入任何公开仓库或分享。
5. **空仓首推行为**：见 §5；未来新仓先推 `main`。`default_branch` 被 PATCH 回 `main`；旧的 probe ref 已删，但 GitHub 可能在 reflog/缓存保留短时间（该提交只有 1 个 `probe.txt` 文本/370 B，无存档数据）。
6. **本地 `.git` 元数据**：`.git/info/exclude`、`.git/config`（无 token）、`gc.auto=0`、`.git/savesync-seed/batch-*.paths` 都只在本机 E 副本；克隆者只有 `.gitignore` 的共享规则。commit 作者为 `SaveSync <savesync@localhost>`（契约默认，本地占位邮箱，非真实用户）。
7. **E 盘余量**：导入后本地 `.git` 2083 MiB、free 887–940 MiB 波动；任何额外大副本/ gc / 再导入都可能触线。**不要删除 `.git` 或让其损坏**，否则需重新导入（远端已有 6 提交历史，本地若重 init 会 non-fast-forward）。

---

## 12. 复现/复核命令

```powershell
# 只读复核
git -C 'E:\save-sync-save-copy\联机' status --porcelain=v1
git -C 'E:\save-sync-save-copy\联机' log --reverse --format='%h %s'
git -C 'E:\save-sync-save-copy\联机' ls-remote --heads origin
git -C 'E:\save-sync-save-copy\联机' ls-tree -r -l HEAD | Measure-Object -Line

# 独立验证（需要 token 文件用于 API/元数据；不会打印 token）
powershell -NoProfile -ExecutionPolicy Bypass -File E:\JavaProjects\save-sync-mod\scripts\save-repo-seed\Verify-SaveRepo.ps1 -SaveRoot 'E:\save-sync-save-copy\联机'

# 只读重放计划（不写存档，仅重写 test-logs/seed 的 plan.json/import.log）
powershell -NoProfile -ExecutionPolicy Bypass -File E:\JavaProjects\save-sync-mod\scripts\save-repo-seed\Import-SaveRepo.ps1 -Action Plan -SaveRoot 'E:\save-sync-save-copy\联机'
```

关键产物路径（均绝对路径）：

- 计划/状态/日志：`E:\JavaProjects\save-sync-mod\test-logs\seed\{plan.json,state.json,import.log,space.log,space-watch.log,verify.log,verify.json,before-after-compare.log,probe.log}`
- 脚本：`E:\JavaProjects\save-sync-mod\scripts\save-repo-seed\{Import-SaveRepo.ps1,Verify-SaveRepo.ps1}`
- 独立克隆：`E:\save-sync-mod-test\seed-repo\verify-clone`（0.1 MiB，`--filter=blob:none --no-checkout`）
- dry-run 夹具：`E:\save-sync-mod-test\seed-repo\dryrun`；probe 本地仓：`E:\save-sync-mod-test\seed-repo\probe-seeder-h`
- 受管存档（E 实验副本）：`E:\save-sync-save-copy\联机`（现存 `.git/`、`.gitignore`；原 4294 文件未改）
- **D 盘原始存档/实例：本任务未读写、未改动。**
