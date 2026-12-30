# T18 平台/仓库侧报告：归档重开（Archive & Reopen）Structure-1 预置、测试分支与清理

- 状态：**平台侧 v3 已就绪（main=`384914a`、workflow `a8e74d6d`/49,120B、archive-e2e=`8a734831`），等待 workflow-h / e2e-h 重试真实测试与测试后清理**。真实 run1 暴露 v2 的 draft release 解析 bug（run `52755356828` 失败在 publish，fallback cleanup 成功、无残留 release/tag）；workflow-h 改 REST API 方案为 v3（详见 §9）。
- 执行人：seeder-h；协作：workflow-h（YAML/真实 dispatch）、e2e-h（`archive-e2e` 独占）、lead、builder-h、docs-h。
- 时间：2026-12-30 20:36–21:15（UTC+8；UTC 见各节）。初版 20:36–20:56；v3 迭代与 run1 核查见 §9。
- 证据目录：`E:\JavaProjects\save-sync-mod\test-logs\archive-reopen\platform\`；清理脚本：`E:\JavaProjects\save-sync-mod\scripts\archive-reopen-platform\Clear-ArchiveE2E.ps1`。
- **D 原存档 4294 原始文件全程未被修改**（SHA-256 清单 `59a93b3d…1b38ba` = 备份 manifest）；D 备份 `D:\save-sync-backup-20261230\联机` 未动。E 仅新增小文本（日志/状态/脚本）；E free **822.9 MiB**，D free **25,710.5 MiB**（21:14）。

## 1. 当前远端状态（截至 21:14 +08:00；v3）

| 项 | 值 |
|---|---|
| `refs/heads/main` | **`384914aa02bd0093fc212f02fdcf97568ac7d24e`**（21:12Z 推送；父 `b3e7d01…`） |
| main 历史（归档重开前） | `4678a4d`（6 批初始导入）→ `1908cc8`（+workflow+seq）→ `b3e7d01`（v2 workflow：SHA256SUMS 资产修复）→ **`384914a`（v3 workflow：REST draft/publish 修复）** |
| main `.github/workflows/savesync-archive.yml` | **49,120 B / sha256 `a8e74d6d334106b79c1ff2a9057fa14687bf0dbed852d1b8603d584b9c4b09ee`**；blob **`b8b924dc27532ce012637546c8ee8321eeb25458`** |
| main `savesync-archive-seq.txt` | `0\n`（2 B）；blob `573541ac9702dd3969c9bc859d2b91ec1f7e6e56`（三次提交均未动） |
| main 树 | **4233 files / 2,190,361,746 B**；原 4231 文件 blob 全未变，仅 +workflow +seq +2 次 workflow 更新（+14 行、+141/−38 行） |
| `refs/heads/archive-e2e` | **`8a7348317f24946d68eb46915acf3019c1603724`**（v3；root 单提交；tree `dff1fd3ce2564407781764c25a197661f381b953`；**25 files / 4,328,328 B（4.13 MiB）**；workflow blob = `b8b924dc…`；seq `0\n`；`.gitignore`；e2e seed 小快照。**e2e-h 独占**） |
| 其他 refs / tags / releases | **仅 main + archive-e2e**（21:13 `git ls-remote`：HEAD/main=384914a、archive-e2e=8a734831；无 `refs/savesync-archive/*`；API releases=0、tags=0、runs=1（run1 failure，见 §9）） |
| Workflows | 1 个：`SaveSync Archive`（`.github/workflows/savesync-archive.yml`，active） |
| E 副本 / D 正式存档 | 均 `HEAD=384914a…`、`git status` **clean**、`refs/remotes/origin/main=384914a…`；E/D 非 `.git` 工作树均 **4297 files / 3,079,742,105 B** = 原 4294（3,079,692,805）+ `.gitignore`（178）+ workflow（49,120）+ seq（2） |
| 安全 bundle | `D:\save-sync-backup-20261230\Structure-1-pre-archive-20261230.bundle`（1,729.15 MiB，SHA-256 `187fc45d…2193d`；可独立恢复 6 提交历史） |

> `archive-e2e` 在 e2e 真实归档后会被 worker 强制推送为 C（root，seq 1，内容 = 小快照 + workflow + seq 1）；随后 `git ls-remote` 的 archive-e2e 不再等于 8a734831（清理脚本按当时的 head 删除，不依赖旧值；state 仅用于 expectedMain=main）。
> 旧 `archive-e2e` tips：`62b78b68…`（v1 workflow 41,571）、`510c9b7e…`（v2 workflow 42,348/e28e）均已被 force-with-lease 替换为不可达，未完成真实归档；e2e 每次必须以最新 tip 重新克隆（已三次通知）。

## 2. 安全备份（T18-①，已完成）→ 详见 `safety-bundle.md`

- 源：E 副本 `HEAD=4678a4d…`（归档重开前完整 6 提交历史）；`git bundle create D:\save-sync-backup-20261230\Structure-1-pre-archive-20261230.bundle --all`（读 E、写 D）。
- 结果：**1,813,148,048 B（1,729.15 MiB）**，SHA-256 **`187fc45da0cba01d3f7c8d809835660a78f721aefc0f280da0a8cad39782193d`**；生成 28.28 s、exit 0、mtime `2026-12-30T12:37:03Z`。
- `git bundle verify` exit 0：3 refs（`refs/heads/main`、`refs/remotes/origin/main`、`HEAD`）均 `4678a4d…`，complete history，sha1，okay。
- 可恢复性实测：D 上临时 `clone --bare`（12.7 s）→ HEAD/tree 一致、6 commits、4231 files、`fsck --no-dangling` exit 0；临时 clone 已删（D free 回到 25,804.8 MiB）。bundle 本体保留。
- 说明：release 的 zip 只是工作树快照，**不含旧 `.git` 历史**；该 bundle 是归档重开覆盖 main 后旧 6 提交历史的唯一离线备份，勿删。恢复方法见 `safety-bundle.md §5`。

## 3. Workflow YAML 审阅与 main 两次普通提交

### 3.1 独立校验（seeder 侧）
- 用 PyYAML 6.0.5（仅临时装到 `D:\save-sync-archive-e2e-build\pylib`，不写 E）对 v1（ee9c…/41571B）与 **v2 最终版（e28e…/42348B）** 解析：`safe_load` OK；顶层 keys `name, run-name, on, permissions, jobs`；**触发仅 `workflow_dispatch`**；7 个 inputs 全 `type=string`：`target_sha(req) source_ref(req) archive_seq(req) tag_name(req) requester(optional,'') part_mib(optional,'1800') run_id(req)`；`run-name: SaveSync Archive ${{ inputs.tag_name }}`；`permissions: {contents: write}`（仅此一项）；`jobs.archive` steps=5，`uses` 仅 `actions/checkout@v4`；**所有 `run:` 块中 `${{ … }}` 插值数 = 0**（inputs 经 env 传递）；无 tab、无 CRLF、LF 结尾；无 `github_pat_`/`ghp_` 字面量；`GH_TOKEN` 仅 1 处（`github.token`，无 PAT）；全文无 `refs/heads/main`、无 `git push`、无分支写入；`gh release` 仅 draft→upload→verify→publish + 失败 cleanup。
- workflow-h 自述：PyYAML + 全部 run block `bash -n` + 内嵌 cleanup.sh/verify-assets.py 语法 OK；mock（bare remote + mock gh）54 项断言 PASS（日志 `D:\savesync-work\mock\out\*.log`，由 workflow-h 提供，seeder 未复跑 mock）。
- 设计确认（workflow-h 消息）：dispatch `ref` 必须=main（workflow 从 main 读，脚本只用 inputs+origin；不假设 target 与 main 有祖先关系、不 push 任何分支、不碰 main）；target 必须 root 无父、`source_ref` 存在且指向 target；tag 格式 `<seq>-<40hex>-<user>-<yyyy-MM-dd-HH.mm>`，可选 `test-<id>-` 前缀（仅测试），seq==archive_seq、sha==target_sha；先 draft 创建/上传/校验/发布（发布才建 tag）；失败/取消有 publish 阶段 trap + `always()` fallback 双清理（按 tag 删 release，含 draft；仅当 tag 指向 target_sha 才删 tag）；并发 group `savesync-archive-<tag>`。**GITHUB_TOKEN 仅 contents: write；PAT 不进 workflow。**

### 3.2 提交 1：`1908cc865771644be97674d765dad9b592f73a1a`（20:46Z）
- 父 `4678a4d…`；普通 fast-forward push（`1908cc8`；push exit 0；无 force）。作者 `SaveSync <savesync@localhost>`；消息 `chore(archive): add Archive & Reopen workflow and sequence file`。
- 仅新增（`git diff --name-status`）：`A .github/workflows/savesync-archive.yml`、`A savesync-archive-seq.txt`；`2 files changed, 727 insertions(+)`。
- v1 workflow：41,571 B / sha256 `ee9c34f5…6cf8`，blob `a15026246d21c22dc0c64ae81797cda29f417442`；seq `0\n` blob `573541ac…`。
- 树 4233 files / 2,190,354,197 B（= 2,190,312,624 + 41,571 + 2）；旧 4231 blob 改变/缺失 = **0**；E status clean、remote-tracking 更新。
- E 副本：`git add` 仅两个显式路径（NUL 目录未用；`--literal-pathspecs add -- <2 paths>`）；check-ignore exit 1（不被忽略）；staged 仅 2 个 A；commit 后 E clean。
- 随后 E（本地即新 commit）与 D（`fetch`+`merge --ff-only`，0.06 s）到 `1908cc8`：D 原 4294 文件哈希不变，仅新增 workflow+seq。

### 3.3 为什么有提交 2（workflow-h 发现的 v1 真 bug）
- v1 的 verify-assets 只把 `SHA256SUMS` 列出的分片当作期望资产，而上传资产还包含 `<seq>-SHA256SUMS.txt` 自身 → 真实运行会报 `asset names differ … unexpected=['0-SHA256SUMS.txt']` 并触发清理失败；另加 `sha256sum` 输出 `*` 二进制标记兼容（Ubuntu 不需要，防御性）。
- workflow-h 在 20:47:50–20:49:00 修订模板；**最终 42,348 B / `e28eb4d9…a2a3`**（mtime 20:49:00；此后稳定，并经 workflow-h 确认停写）。模组仓 `.github/workflows/` 下副本由 lead/workflow-h 裁决删除（模组仓只留 `scripts/archive-workflow/savesync-archive.yml` 模板；Structure-1 的 workflow 已在 main）。

### 3.4 提交 2：`b3e7d01b8f29c00fd6ad129a16983d9afdbbdd17`（20:53:46Z 起）
- 父 `1908cc8…`；消息 `fix(archive): verify SHA256SUMS.txt asset and binary-mode checksums in archive workflow`；fast-forward push（`1908cc8..b3e7d01`，exit 0，无 force）。
- `git diff --name-status 1908cc8..b3e7d01` → **仅 `M .github/workflows/savesync-archive.yml`**；`14 insertions(+)`；`numstat 14 0`；**无其他文件改动**。
- 新 workflow blob **`17855b55438a6b0df1bc1df465ca1b2064b3b167`**（= 42,348 B / e28e… 的 git blob）；seq blob 仍 `573541ac…`（未动）；树 4233 files / **2,190,354,974 B**（+777 B = 42,348−41,571）；`tree old=4233 new=4233 changed=[workflow] added=[]`。
- **E、D 均 ff 到 `b3e7d01`**（D `merge --ff-only` 0.04 s，`Updating 1908cc8..b3e7d01`，`1 file changed, 14 insertions(+)`）；E/D status 0、HEAD=远端 main、origin/main 更新；D `fsck --no-dangling` exit 0。

### 3.5 E/D 最终校验（20:54–20:56）
- **D**：`HEAD=b3e7d01`、`status --porcelain` 0；`diff 1908cc8..b3e7d01` 仅 M workflow；tree 4233/`2,190,354,974`；原 4294 文件/260 目录全量 SHA-256 manifest = **`59a93b3dcddb2d6a27354e849b856a507cdb8dc164cc24f09dcf4928771b38ba`** = 备份（`Compare-Object` 0 差异）；非 `.git` 工作树 **4297 files / 3,079,735,333 B**；`.git` 1626 files / 2,184,225,563 B（约 2083 MiB）；备份 `D:\save-sync-backup-20261230\联机` 仍 4294/3,079,692,805 B 未动；D free 25,713.2 MiB。
- **E**：`HEAD=b3e7d01`、status 0；非 `.git` 工作树 4297 files / 3,079,735,333 B；`.git` 1630 files / 2,184,227,288 B（约 2083 MiB）；E free 828.4 MiB。
- **D 新增元数据**（除原 4294 文件与既有 `.gitignore` 之外）：`.github/workflows/savesync-archive.yml`、`savesync-archive-seq.txt`（`gitignore` 是 12-30 早前 D 适配时新增）；`.github/` 目录仅含 `workflows/savesync-archive.yml`。E 同理（E 的 `.gitignore` 是初始导入时新增）。
- 两份 `.gitignore` + `.git/info/exclude` 未变（`.gitignore` blob `6430c201…`）。

### 3.6 D 残留临时文件事件（已修复，无数据影响）
- 20:47:24 我的 D 同步脚本在遍历 D 工作树计算 manifest 时用 `$dir` 作循环变量，覆盖了平台输出目录变量，导致 `[IO.File]::WriteAllText((Join-Path $dir 'd-sync.json'), …)` 误写到 **`D:\…\saves\联机\.github\workflows\d-sync.json`**（1,426 B 的 seeder 临时 JSON）。Lead 发现 D `git status` 为 1 后告知。
- 20:53:02 精确删除该文件（只删此新增临时文件）；随后 D `status`=0；重新全量校验原 4294 文件 manifest 仍 = `59a93b3d…`=备份；D 非 `.git` 文件 4297 / 3,079,735,333 B；`fsck` 0。**未触碰任何原始存档文件**；d-sync 的修正版在 `test-logs/archive-reopen/platform/d-sync.json`（后续脚本改用 `$platDir`，不再用 `$dir` 作循环变量）。记录：`d-sync.json` 中 `StrayArtifactRemoved` 字段、`d-sync-2.json`。

## 4. Token 权限与静默验证（T18-④）

- Token：`E:\save-sync-mod-secrets\github-token.txt`（93 B、ASCII、`github_pat_…`；仅读入内存/子进程 env，日志/argv/remote URL 均无；reports 9 文件密钥扫描 0 命中）。
- API（带 token）：`private=false, visibility=public, default_branch=main`；`permissions: admin=true, maintain=true, push=true, triage=true, pull=true`；size `1,756,773 KB`（≈1.68 GiB at 20:38，当前 main 略增）；Actions：`enabled=true, allowed_actions=all, sha_pinning_required=false`、`default_workflow_permissions=write, can_approve_pull_request_reviews=false`；`actions/permissions/access` → 422（该端点不适用，非异常）；`workflows=1 active`（SaveSync Archive）；releases=0、tags=0、runs=0（测试前）。
- **普通 ref push 实测**：`refs/savesync-archive/permcheck-20261230-123811` 推 `4678a4d…` → **exit 0**；ls-remote 确认；删除 → exit 0。日志 `permcheck-push-plain.log`。
- **Workflows 范围实测**（关键）：用 git plumbing 造临时 commit `b0f5d2bc19b81caabed0746d9963dd5f9854af90`（父 `4678a4d…`；仅新增 `.github/workflows/savesync-permcheck-probe.yml` 最小探针；临时 index 在 `%TEMP%`，**未改 E 工作树/HEAD/index**）→ 推 `refs/savesync-archive/permcheck-wf-20261230-123845` → **exit 0（Workflows R/W 可用）** → 立即删除 ref → exit 0；ls-remote 该 ref 0、远端 heads 仅 main。日志 `permcheck-workflow-scope.{log,json}`。探针对象（blob `c75456d3…`、tree `20e0d919…`、commit `b0f5d2bc…`）仅作为 E `.git` 中不可达 loose 对象残留（无 ref、不在 main；远端临时 ref 已删）。
- 真实 workflow 文件 push：两次 main 提交（v1 41571、v2 42348，均含 `.github/workflows/savesync-archive.yml`）**均 exit 0**，未出现 Workflows 权限拒绝。
- **release 创建与 workflow dispatch**：按分工由 workflow-h 用 workflow 内置 `GITHUB_TOKEN` 真实测试；本报告写作时尚未执行（runs=0/releases=0）。seeder 未用 PAT 直接创建 release/dispatch。

## 5. `archive-e2e` 测试分支（T18-③；e2e-h 独占）

- 设计（lead 批准、e2e-h 要求）：**小型独立 root/single-commit 树**，与 main 无父子关系；`workflow_dispatch` ref 仍用默认分支 main，worker `[remotes].branch=archive-e2e` → 归档 force-push 只动 `refs/heads/archive-e2e`；ADOPT 同分支；避免整棵 2 GiB main 树进入测试。
- 组成（v2，当前）：`e2e-h` 的 `seed-ArchiveE2E` 22 文件（4,279,028 B：level.dat、icon.png、metadata.json、region/r.0.0.mca 4,255,744 B、data/*、serverconfig/readme.txt、archive-e2e-snapshot.txt）+ `.gitignore`（E 的 178 B 受管块，blob `6430c201…`）+ `.github/workflows/savesync-archive.yml`（= main 最终版同 blob `17855b55…`）+ `savesync-archive-seq.txt`（`0\n`，blob `573541ac…`）。不含 `session.lock`/`level.dat_old`/voxy。
- 构建：`D:\save-sync-archive-e2e-build\repo`（D 上临时仓，不在 E/D 存档）；`git init -b archive-e2e`；作者 `SaveSync <savesync@localhost>`；commit `chore(archive): seed archive-e2e test branch (workflow v2 + seq 0 + compact world snapshot)`；**parent=0**；25 files / **4,321,556 B（4.12 MiB）**；禁传路径 0。
- 历史：v1 = `62b78b6801c3ff745fb3f035b97936a06e0354fd`（旧 workflow 41571 / blob a15026…，25 files / 4,320,779 B）→ 20:55 用 `--force-with-lease=refs/heads/archive-e2e:62b78b68…` 替换为 v2 **`510c9b7e13446879d81506ef8c7e24b3eaa6bee2`**（tree `810bfbac1392b99db8a0ed505c23901db6b7272e`）；旧 tip 不可达（未用于真实测试；e2e 若已克隆旧 tip 须重新克隆）。
- 远端 heads 现状：`main@b3e7d01`、`archive-e2e@510c9b7e`。清单 `archive-e2e-tree.tsv`（25 行：path / bytes / blob）；状态 `archive-e2e-state.json`（mainSha、branchSha、tree、workflowBlob、seq、seed 来源、releaseTags=[]）。
- 交接：已消息 e2e-h（tip SHA/文件数/字节/workflow blob/seq；重新克隆要求；tag 记录与清理流程）；`archive-e2e` 只归 e2e-h，workflow-h 自测用 `test-` 前缀 tag + 独立 root C_test + `refs/savesync-archive/test-*`，不占该分支。E/D 未 checkout archive-e2e（保持 main）。
- 预期：e2e 首次归档 `seq=0` → C 为 root、tree 含 seq=`1`、workflow 同文件；release tag `0-<C_sha>-SaveSync-<yyyy-MM-dd-HH.mm>`，assets `0-part-001.zip` + `0-SHA256SUMS.txt`；worker 随后 force-push C 到 archive-e2e（远端 seq 变 1）；`ArchiveOldLocal`（独立旧历史 seq=0 同 remote）触发 ADOPT。以上由 e2e-h 实测，本报告不提前宣称。

## 6. 清理脚本与步骤（T18-③）

### 6.1 脚本：`scripts/archive-reopen-platform/Clear-ArchiveE2E.ps1`
- 默认 **DRY-RUN**（只列计划并写 `cleanup-evidence.json`，不删任何东西）；`-Execute` 才执行。
- 安全门：`remote main` 必须 == `archive-e2e-state.json.mainSha`（或 `-ExpectedMainSha`），否则 **REFUSING** 立即退出（防在真实归档/重开改写 main 后误删）；`TestBranch` 不得为 main/master；test tag 必须匹配 `^(test-|0-[0-9a-f]{40}-SaveSync-)`；自动探测 release 时 target==main 的 release **不删**（防误删正式 release）；全部 git 远程操作用**显式 `$RemoteUrl`**（不是 mod 仓 `origin`）。
- 删除范围（`-Execute`）：
  1. `-ReleaseTags` 指定（或 state.releaseTags，或自动探测的 test-looking 且 target≠main）的 release：先读 GET 保存摘要（id/tag/target/assets 名+大小/notes）→ `DELETE /releases/{id}`；
  2. 这些 tag 的 git tag ref（`git push <url> :refs/tags/<tag>`；仅当存在）；
  3. 残留 `refs/savesync-archive/*`（`git push <url> :<ref>`；`-SkipArchiveRefs` 可跳过）；
  4. `refs/heads/archive-e2e`（普通 `--delete`，非 force；`-SkipBranch` 可跳过——workflow-h 只清自己的 `test-` tag 时用）；
  5. 可选 `-RemoveBuildDir` 删 `D:\save-sync-archive-e2e-build`（仅该精确路径；含 temp 仓/pylib，9.1 MiB）；
  6. 之后只读复核：main 仍=expected、archive refs 0、branch 不存在、目标 release/tag 不存在；E/D 必须仍 clean@main（不满足只告警不篡改）。
- **不触碰**：main 及其历史、非测试 release/tag、D 备份、E/D 存档文件、`-test` 实例（由 e2e-h 清理）。
- 修正记录：初版 git 命令在 mod 仓用 `origin`，dry-run 读出的是 `save-sync-mod` 的 main `791a629` 而非 Structure-1 → 被 expectedMain 门拦下（未删任何东西）；已改所有远程操作使用显式 `$RemoteUrl`；同时修了空 release 列表被 `@($null)` 计为 1 的问题；新增 `-SkipBranch`/`-SkipArchiveRefs`。

### 6.2 已执行的 dry-run（最新：21:13:52–57 +08:00 / `13:13:52Z–13:13:57Z`；`cleanup.log`、`cleanup-evidence.json`）
- 最新 dry-run：`remote main = 384914a`（= expected）；heads：`archive-e2e@8a734831`、`main@384914a`；`refs/savesync-archive/*`=0；releases=0、tags=0；计划 `testBranch=refs/heads/archive-e2e`；未删除任何东西；结果 OK（DRY-RUN）。
- 历史 dry-run：20:55（main=b3e7d01、archive-e2e=510c9b7e）、20:58（同）、21:13（当前）均 exit 0。
- 注：`cleanup.log`/`cleanup-evidence.json` 每次 dry-run 覆盖；正式 `-Execute` 时会先写「删除前」release/asset 摘要到 `cleanup-evidence.json`。

### 6.3 测试后清理步骤（按顺序）
1. **e2e-h 记录证据**：确切 release tag、C SHA、assets 名/大小（`0-part-001.zip`、`0-SHA256SUMS.txt`）、run 信息；把 tag 发我（或写入 `archive-e2e-state.json` 的 `releaseTags` 数组）。workflow-h 的 `test-` tag 同理单独给我（或自己执行，见下）。
2. **dry-run**：`powershell -NoProfile -ExecutionPolicy Bypass -File scripts\archive-reopen-platform\Clear-ArchiveE2E.ps1 -ReleaseTags '<tag>'` → 确认列表中只有目标 test release/tag、archive-e2e、archive refs。
3. **执行**：同上加 `-Execute`（e2e 完成后由 seeder-h 执行；如 e2e 被要求自行清理则按同一命令）。workflow-h 只清自身 `test-` tag 可加 `-SkipBranch -SkipArchiveRefs`（不碰 e2e 分支/refs）。
4. **复核**：脚本 AFTER 输出应显示 `main@384914a`（清理时以 state.mainSha 为准）、无 archive-e2e、无目标 release/tag、archive refs 0、E/D clean@main；`git ls-remote` 与 API releases/tags 二次人工确认；保留 `cleanup-evidence.json`（删除前 release/asset 摘要）与 `cleanup.log`。
5. **`-test` 实例清理（e2e-h 负责，seeder 不写）**：删除 `-test\saves\ArchiveE2E`、`ArchiveOldLocal`、`savesync-archive-backups\*`、`savesync-archive-tmp\*`、`config\savesync\archive\*`、`config\savesync-token.txt`、helper 目录残留；恢复 `-test\config\savesync-common.toml` 为测试前本地 bare 配置（或按 e2e 记录恢复）；`-test\mods` 测试 jar 按 e2e 决定保留/恢复。E/D 从未 checkout archive-e2e，测试后无需回退（保持 main@b3e7d01 即可；若 workflow-h/e2e 期间产生新 main commit 则按 lead 决定）。
6. **可选**：测试全部结束后 `-RemoveBuildDir` 删除 `D:\save-sync-archive-e2e-build`（9.1 MiB，D 上临时构建树）；`D:\save-sync-backup-20261230`（备份 + bundle）**永久保留不删**。
7. **不可删**：`main` 历史（4 个提交：6 批导入 + workflow v1 + v2 follow-up + v3 follow-up）、非测试 release/tag、D 备份/bundle、E/D 原始存档文件、D 原 4294 文件。
8. **run1 失败残留**：已确认 releases=0、tags=0、e2e staging ref 由 worker 自清（`b2445f2a…`）；workflow-h 的 `refs/savesync-archive/test-small1@488b9224…` 已由 workflow-h 自行删除（21:12 前确认远端 archive refs 为空）。无需再清。

## 7. 待办 / 未完成（截至 21:14；依赖真实测试重试）
- workflow-h：用 v3 main（`384914a`）真实 dispatch 重试（建议 `test-` tag + 独立 C_test + `refs/savesync-archive/test-*`）；回报 run 结果/cleanup 验证 + test tag 列表（用于清理）。
- e2e-h：**重新克隆 `archive-e2e@8a734831`** → `ArchiveE2E`（旧 510c9b7e/62b78b68 作废）；清理 `-test` 中 run1 FAILED op/worker.lock/旧备份状态后重试真实 `0-…` 归档/Release、worker force-push archive-e2e、ArchiveOldLocal ADOPT；完成后给清理 go + 确切 tag/C/assets 摘要。
- 清理后：更新本报告「清理结果」小节（main 不变、远端仅 main、test release/tag/分支/refs 均删、证据保留）。
- docs-h：把 main 新 SHA / workflow sha / archive-e2e 状态 / 清理说明同步到用户/部署/安全文档（引用本报告）。
- builder-h：把 `test-logs/archive-reopen/platform/**`、`scripts/archive-reopen-platform/**` 纳入发布提交审计（纯文本、无 token/大文件/存档内容；bundle 1.7GiB 在 D 不入库）。

## 8. 证据/产物索引（`test-logs/archive-reopen/platform/`）

| 文件 | 内容 |
|---|---|
| `safety-bundle.md` / `safety-bundle.json` / `bundle-create.log` | bundle 创建/verify/还原实测 |
| `permcheck-push-plain.log`、`permcheck-workflow-scope.{log,json}` | token push / Workflows scope 实测（脱敏） |
| `main-update.json` / `main-update.log` | 提交 1（1908cc8，v1 workflow）证据 |
| `main-update-2.json` / `main-update-2.log` | 提交 2（b3e7d01，v2 workflow：SHA256SUMS 资产修复）证据 |
| `main-update-3.json` / `main-update-3.log` | 提交 3（384914a，v3 workflow：REST draft/publish 修复）证据 |
| `d-sync.json` / `d-sync-2.json` / `d-sync-3.json` | D ff + 校验（含 stray 清理记录 / v2 后 / v3 后） |
| `archive-e2e-state.json` / `archive-e2e-tree.tsv` | archive-e2e **v3** 状态（tip 8a734831）、25 文件清单（path/bytes/blob） |
| `failed-run-1-evidence.json` | 真实 run1 `52755356828` 失败证据：run/jobs/steps、releases/tags=0、refs、`-test` op FAILED |
| `cleanup.log` / `cleanup-evidence.json` | 清理 dry-run 输出（最新 21:13:52–57Z）/ 证据骨架（`-Execute` 后覆盖最终） |
| `report.md` | 本文件 |

脚本：`scripts/archive-reopen-platform/Clear-ArchiveE2E.ps1`（约 23 KB，UTF-8 无 BOM，ASCII-only 文本；parser OK；含 `-Execute`/`-ReleaseTags`/`-ExpectedMainSha`/`-SkipBranch`/`-SkipArchiveRefs`/`-RemoveBuildDir`）。
E/D 空间：E free **822.9 MiB**（仅小文本，无大文件）；D free **25,710.5 MiB**；D 备份目录：`联机`（4294/3,079,692,805）+ `backup-manifest.*` + bundle（1,813,148,048）。平台目录 + 脚本 18 文件密钥扫描：token 0 / base64 0 / Authorization 0 命中（21:14 前；随后新增 evidence/report 仍为纯文本）。

## 9. 真实测试迭代：run1 失败 → v3 workflow（21:00–21:14）

### 9.1 run1（v2 workflow `b3e7d01`）失败与残留核查
- Run：**`52755356828`**，title `SaveSync Archive 0-c26db27eee351aa438702b860a55c9e1969a835e-SaveSync-2026-12-30-20.58`，`workflow_dispatch`，head `b3e7d01…`，13:01:33Z–13:03:19Z，conclusion=**failure**。
- Jobs/Steps：job `Archive snapshot and publish release`：steps 1–4（Set up、Checkout、Validate inputs/fetch/verify target、Package snapshot/SHA256SUMS）**success**；step 5 **Publish release failure**；step 6 **Fallback cleanup success**；Post Checkout/Complete success。
- 原因（workflow-h 定位）：v2 用 `gh release create --draft` + 按 tag 解析 draft；GitHub 对 draft release 的 `html_url` 是 `untagged-…` 形态，脚本无法按 tag 查出刚创建的 draft id → publish 阶段解析失败；v2 的 verify-assets 修复本身已生效（该次已过 package/校验，仅在取 draft id 失败）。
- **残留核查（21:06）**：API `releases=0`、`tags=0`（fallback cleanup 已删半成品 release）；e2e worker 日志显示已删除 staging ref `refs/savesync-archive/b2445f2a-3861-4935-9cc6-c3d6d8dbd07e`（exit=0）。远端曾短暂存在的 `refs/savesync-archive/test-small1@488b9224…` 是 workflow-h 自测 ref，**已由 workflow-h 删除**；21:13 复核 `git ls-remote` 仅 HEAD/main/archive-e2e、无 `refs/savesync-archive/*`。**结论：run1 无 release/tag/staging ref 残留，main=b3e7d01 未变，archive-e2e 当时仍=510c9b7e 未被动过。**
- `-test` 现场（只读记录）：`ArchiveE2E` op `phase=FAILED, mode=ARCHIVE, seq=0, tag=0-c26db27e…, target=c26db27e…, runId=b2445f2a-3861-4935-9cc6-c3d6d8dbd07e, failureReason=workflow 运行失败（conclusion=failure，run id=52755356828）`；`worker.lock` 存在（20 B）。由 e2e-h 重置/清理后重试。证据：`failed-run-1-evidence.json`。

### 9.2 v3 workflow（REST draft/publish 修复）—— 提交 3
- 新模板：**49,120 B / sha256 `a8e74d6d334106b79c1ff2a9057fa14687bf0dbed852d1b8603d584b9c4b09ee`**（mtime 21:08:22；workflow-h 确认停写 + mock 54/54 PASS + PyYAML/bash -n/内嵌 py 校验）。
- seeder 独立校验：PyYAML OK（843 行、无 CRLF/tab、仅 `workflow_dispatch`、7 inputs、`contents: write` 唯一、run 块 `${{}}` 0、uses 仅 `actions/checkout@v4`、`GH_TOKEN` 2 处、`gh release` 0 处、`gh api` 10 处、无 `git push`/`refs/heads/main`、无 PAT 字面量）；step 4 名称变为 `Publish release (tag -> draft -> upload -> verify -> publish)`。
- v3 行为（workflow-h 说明）：① `POST /git/refs` 先建 tag→C（避免 draft untagged）；② `POST /releases`（draft=true）并取响应 `id`；③ 逐资产 `POST uploads.github.com/.../releases/<id>/assets`（流式、重试 4 次）；④ `GET /releases/<id>/assets` 核对 name/size/state/digest；⑤ `PATCH /releases/<id> draft=false` 发布 → `GET /releases/tags/<tag>` 校验 → tag SHA==C；⑥ 失败删 release（按 tag+id）+ 仅当 tag 指向 target 时删 tag 并验证无残留；权限仍仅 `contents: write`（内置 GITHUB_TOKEN），不 push 任何分支。
- **提交 3**：`384914aa02bd0093fc212f02fdcf97568ac7d24e`（父 `b3e7d01…`；仅 M workflow，`+141/−38`；blob **`b8b924dc27532ce012637546c8ee8321eeb25458`**；seq 未动 `573541ac…`；树 4233 files / **2,190,361,746 B**；push exit 0，fast-forward，无 force）。
- **E/D**：E 先更新并 push；D `fetch`+`merge --ff-only`（0.05 s；`Updating b3e7d01..384914a`；1 file changed +141/−38）→ `HEAD=384914a`、status 0、origin/main 更新；D 原 4294 文件/260 目录全量 SHA-256=`59a93b3d…`=备份；D 非 `.git` 4297 files / 3,079,742,105 B（原 4294 + .gitignore 178 + workflow 49,120 + seq 2）；D `.git` 1631 files / 2,184,276,724 B（约 2083.1 MiB）；`fsck --no-dangling` exit 0；E `.git` 1635 files / 2,184,278,426 B；D 备份 4294/3,079,692,805 未动。证据 `main-update-3.*`、`d-sync-3.json`。
- **archive-e2e v3**：`8a7348317f24946d68eb46915acf3019c1603724`（tree `dff1fd3c…`；root parent=0；25 files / **4,328,328 B**；workflow blob `b8b924dc…`=main 新 blob；seq `0\n` blob `573541ac…`；`.gitignore` blob `6430c201…`；seed 22 文件）；`--force-with-lease=refs/heads/archive-e2e:510c9b7e…` 替换 v2 → exit 0；远端 heads：main@384914a、archive-e2e@8a734831；已第三次通知 e2e-h 重新克隆（旧 510c9b7e/62b78b68 作废）。
- 21:13:52–57Z cleanup dry-run（新 state）：main=384914a（expected 匹配）、heads main+archive-e2e@8a734831、archive refs=0、releases=0、tags=0、exit 0、未删任何东西。
- 21:14 状态：runs=1（旧 run1 failure）、releases=0、tags=0；等待 workflow-h/e2e-h 以 v3 重试；测试后的 release/tag/branch/refs 清理与 `-test` 清理按 §6.3 执行并回填本报告。

### 9.3 v3 真实验证 A：workflow-h `test-small2` 成功（21:14–21:16），其测试产物已清
- Run **`52757490592`**（title `SaveSync Archive test-small2-0-56ba73227d091817e86a51fb9adca67d9de7fcdf-SaveSync-2026-12-30-21.14`，workflow_dispatch，head `384914a`；13:14:15Z → 13:16:28Z）**conclusion=success**；steps 1–5 全 success（含 `Publish release (tag -> draft -> upload -> verify -> publish)`），fallback step success（无失败）。
- 生成 release：`test-small2-0-56ba73227d091817e86a51fb9adca67d9de7fcdf-SaveSync-2026-12-30-21.14`（id `…`，draft=False，target `56ba7322…`），assets **`0-part-001.zip` 1,048,576 B + `0-part-002.zip` 902,613 B + `0-SHA256SUMS.txt` 162 B`**（均 uploaded，带 sha256 digest；part_mib=1 的两片场景）。
- 该测试的 release/tag/staging ref（`refs/savesync-archive/test-small2`）随后由 workflow-h 自行清理；21:22 复核：releases 仅剩 e2e 的 `0-adf4db…`，tags 仅剩该 tag，无 `test-small2` ref/release/tag。
- 另有 workflow-h 负向测试 run `52758230624`（`test-fail-badsource…`）与 `52758230513`（`test-fail-part2000…`）均按预期 **failure**，未留下 release/tag（21:22 API releases=1）。

### 9.4 v3 真实验证 B：e2e-h 真实归档 `ArchiveE2E` 成功（21:16:57–21:19:06）
- Run **`52757949599`**，title `SaveSync Archive 0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`（workflow_dispatch，head `384914a`；13:16:57Z → **13:18:52Z completed/success**）；steps 1–5 全 success。
- Release：**`0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`**，id **`503958906`**，draft=False，target `adf4db23610d6ab88edd612851bb8c786b03eb20`；assets：**`0-part-001.zip` 1,951,189 B** + **`0-SHA256SUMS.txt` 81 B**（uploaded；各带 sha256 digest）。**这是唯一需要清理的 e2e 真实测试 release/tag**（e2e 记录）。
- Worker（`-test\logs\savesync-archive.log`）：`RELEASE_READY` → `FORCE_PUSH`（13:18:54Z 开始，13:19:03Z 成功：远端 `archive-e2e` → C=`adf4db23`）→ `FINALIZE` 删除 staging ref `refs/savesync-archive/beffc790-e42b-4a74-bc27-85c628417c26`（exit=0）→ `COMPLETED`（op `ArchiveE2E` seq 0→1，elapsed 165.4 s；tray shown）→ worker 队列结束 exit 0。`-test` op 文件 `1b464ce78e7bcefc.op.json`：`phase=COMPLETED, mode=ARCHIVE, tag=0-adf4db…, target=adf4db23…`。
- 归档后远端 `archive-e2e` = **C `adf4db23610d6ab88edd612851bb8c786b03eb20`**：从远端 fetch 校验 **parent=0（root 单提交）**、`savesync-archive-seq.txt`=**`1\n`**（seq 0→1）、25 files / 4,328,328 B、workflow blob `b8b924dc…`（=main v3；保留在重开树中）、`savesync-archive-seq.txt` blob 变为 `d00491fd…`；顶层含 `.github`、`.gitignore`、`archive-e2e-snapshot.txt`、`icon.png`、`level.dat`、`metadata.json`、`data/`、`region/`、`serverconfig/`、`savesync-archive-seq.txt`。**main 未动（仍 `384914a`）**，E/D 仍 clean@main。
- 21:21:36–58Z cleanup dry-run（未删）：`main=384914a`（=expected）；heads `main@384914a`、`archive-e2e@adf4db23`；`refs/savesync-archive/*`=0；releases=1 `0-adf4db…`（id 503958906，assets `0-part-001.zip 1,951,189 B`、`0-SHA256SUMS.txt 81 B`）；tags=1 同 tag；脚本识别为待清理 test release+tag，计划 `releases/tags=0-adf4db…`、`archiveRefs=`（无）、`testBranch=refs/heads/archive-e2e`；**DRY-RUN，未删任何东西**。另 21:13 dry-run 为更新前状态；`cleanup.log/evidence` 以 21:21 为准。
- **清理暂缓（HELD）**：e2e-h 明确「先别删，待 workflow-h 独立核对 + 可能 UI/ADOPT 复测；21:39 前未解锁会告知 go」。已写 `cleanup-targets.json`（status=HELD；release id/tag/C/assets/runId、expectedMain=384914a、待删 branch、待清 -test 项、rebuild-ready 信息）。
- **若需 UI/ADOPT 复测（e2e 信号后）**：把 `archive-e2e` 重置回 v3 root seq0 小树 **`8a7348317f24946d68eb46915acf3019c1603724`**（D 构建仓已保留该 root commit；`--force-with-lease=refs/heads/archive-e2e:adf4db23…` → 8a734831），e2e 重新 clone `ArchiveE2E` + 重建 `ArchiveOldLocal`，再做 UI 归档会在新 C2（seq0→1）产生第二个 release/tag，届时一并清理（两个 release/tag）。**未收到 e2e 信号前不改 branch、不删 release/tag。**
- `-test` 现场（e2e 负责清理/恢复）：`saves\ArchiveE2E`（已重开为 C）、`saves\ArchiveOldLocal`（独立旧历史 bc9f08af…，seq=0，用于 ADOPT）、`config\savesync\archive\1b464ce78e7bcefc.op.json`（COMPLETED）、`worker.lock`（20 B 残留）、`config\savesync-token.txt`（93 B）、改动的 `savesync-common.toml`；`E:\save-sync-mod-test\e2e\archive\release\` 等证据由 e2e 保留/清理。
- 空间瞬态：21:20:04 观察到 E free 493.6 MiB（非本任务写入；约 1 分钟内恢复 815–820 MiB；21:22 为 813.2 MiB；本任务只写 KB 级日志/脚本，大文件都在 D）。D free 约 25,707 MiB。

### 9.5 独立复核 + 真实 ADOPT CLI 完成（21:23–21:25）；清理仍 HELD
- **workflow-h 独立核对 PASS（48 项）**：run `52757949599` / release `503958906` / tag `0-adf4db…` / C `adf4db23`（由 e2e-h 转述确认）。
- **e2e-h 真实 ADOPT CLI 完成**（`-test\logs\savesync-archive.log`，21:23:24–21:23:43Z）：`ArchiveOldLocal`（独立旧历史 `bc9f08af…`、seq 0、同 remote `archive-e2e`）检测到 `remoteSeq=1 > localSeq=0` → `ADOPT_CLONE`（`git clone --depth 1 --single-branch --branch archive-e2e`，验证 HEAD=`adf4db23`、seq=1、单 root）→ `ADOPT_BACKUP`（旧存档整目录移至 `-test\savesync-archive-backups\ArchiveOldLocal-seq0-20261230-212314`）→ `ADOPT_SWAP`（clone 换入 `saves\ArchiveOldLocal`）→ **COMPLETED**（elapsed 18.9 s，trayShown）；op `b30b84274f0b8ca1.op.json`：mode=ADOPT phase=COMPLETED（无 tag）。`ArchiveE2E` op `1b464ce78e7bcefc.op.json`：ARCHIVE COMPLETED。E/D 始终 main@`384914a`、clean，未参与 ADOPT。
- 21:24:43Z 复核：远端 refs 仅 HEAD/main=`384914a`、`archive-e2e`=`adf4db23`、tag `0-adf4db…`；releases=1、tags=1、runs=6、stagingRefs=0；E free 729.5 MiB（外部进程波动，非本任务大写入）、D free 25,694.6 MiB。
- **清理仍 HELD**（`cleanup-targets.json` 已更新 status）：e2e-h 计划等到约 **21:35**：
  - 若此前桌面解锁 → 发「**重置 archive-e2e**」：我把 `archive-e2e` 用 `--force-with-lease=refs/heads/archive-e2e:adf4db23…` 推回预置 root **`8a734831…`**（v3 seq0 小树），e2e 重新 clone + 重建 `ArchiveOldLocal` 做 UI 实测 → 产生 C2 + 第二个 release/tag（e2e 发我 tag/C/assets/runId）→ **两个 release/tag + archive-e2e 分支一起清理**；
  - 若 21:35 仍锁屏 → e2e 发「**go 清理 run2**」：执行 `Clear-ArchiveE2E.ps1 -ReleaseTags '0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15' -Execute`（先存 release/asset 摘要 → 删 release 503958906 → 删 tag → 删 archive-e2e 分支；main 不动；E/D 保持 main），再复核仅 main、无 release/tag/staging refs；`-test` 侧（ArchiveE2E/ArchiveOldLocal/backup/tmp/op/token/config）由 e2e-h 清理；**`-RemoveBuildDir` 不用**（保留 `D:\save-sync-archive-e2e-build` 与 `8a734831` 构建仓）。
  - workflow-h 的 `test-small2` release/tag/ref 已由 workflow-h 清完，无需再清；`refs/savesync-archive/*` 当前 0。
- 未执行任何删除（仍 releases=1、tags=1、branch=C、E/D clean）。

## 10. 清理执行结果（run2；2026-12-30 21:35:33–21:35:54 +08:00 / `13:35:33Z–13:35:54Z`）

### 10.1 触发与前置
- e2e-h 21:35 到点仍锁屏（LockApp），发「**go 清理 run2**」；workflow-h 独立核对 48/48 PASS、真实 ADOPT CLI 已 COMPLETED 并取证完毕；e2e 确认「两 release 只此一个」。
- 执行命令（`-Execute` 才删除；`-RemoveBuildDir` 未用）：
  `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\archive-reopen-platform\Clear-ArchiveE2E.ps1 -ReleaseTags '0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15' -Execute`
- 结果：**exit 0，mode=EXECUTE，Verified=True**（`cleanup-evidence.json` 23,014 B 记录「删除前」完整摘要；`cleanup.log` 2,819 B）。

### 10.2 实际删除（按顺序）
| 对象 | 动作 | 结果 |
|---|---|---|
| release **503958906**（`0-adf4db…-21.15`，published；assets `0-part-001.zip` 1,951,189 B + `0-SHA256SUMS.txt` 81 B，含 digest） | 先 GET 摘要 → `DELETE /releases/503958906` | requested（随后复核已不存在） |
| tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15` | `git push <url> :refs/tags/<tag>` | exit 0 |
| `refs/savesync-archive/test-big1`（cleanup 开始时发现：workflow-h 新测试的 staging ref；当时唯一 archive ref） | `git push <url> :refs/savesync-archive/test-big1` | exit 0 |
| `refs/heads/archive-e2e`（当时指向 C `adf4db23…`） | `git push <url> --delete archive-e2e`（普通删除，非 force） | exit 0 |
| `-RemoveBuildDir` | 未使用（`D:\save-sync-archive-e2e-build` 及 v3 root `8a734831…` 构建仓保留） | — |

### 10.3 AFTER 复核（`cleanup.log` + 独立 API/git 查询，21:36:15 +08:00）
- `git ls-remote`：**仅 `HEAD` + `refs/heads/main`=`384914aa02bd0093fc212f02fdcf97568ac7d24e`**（另有一个 tag `test-big1-…`，见 10.4）；**无 `refs/heads/archive-e2e`、无 `refs/savesync-archive/*`、无 `0-adf4db…` tag**。
- API branches：**仅 `main@384914aa`**；releases：**无 503958906 / 无 `0-adf4db…`**；tags：无 `0-adf4db…`。
- **main 前后均 `384914aa…`（未动）**；E/D 均 `HEAD=384914aa`、`status`=0；D 备份 `联机` 4294/3,079,692,805 + bundle 未动。
- cleanup 证据含：`HeadsBefore={archive-e2e: adf4db23, main: 384914aa}`、`HeadsAfter={main: 384914aa}`；`ReleasesBefore=[test-big1…, 0-adf4db…]`、`ReleaseDetails` 仅 0-adf4db（tag/id/target/assets 名+大小+digest/notes）；`ArchiveRefsBefore=[refs/savesync-archive/test-big1]`、`ArchiveRefsAfter=[]`；`TagsAfter=[test-big1…]`；`Verified=True`。
- e2e run2 的 release/tag/分支/staging ref 已全部清除；e2e 的 `-test` 侧（`ArchiveE2E`/`ArchiveOldLocal`/`savesync-archive-backups\*`/`tmp`/`config\savesync\archive\*`/token/config 恢复）由 e2e-h 同步清理，seeder 未写 `-test`。
- 备注：run 列表另见 `52759052548`（title 同为 `0-adf4db…-21.15`，13:23:31Z–13:25:03Z，failure）——e2e 的负向/重试尝试，未产生 release/tag 残留（cleanup 前 API 仅两个 release：test-big1 与成功的 0-adf4db）。

### 10.4 清理时发现的 workflow-h `test-big1` 残留（非 e2e；待 workflow-h 决定）
- 在 13:35 cleanup 开始时发现第 2 个 release/tag（workflow-h 的 21:26–21:33 大分片测试）：
  - run **`52759531930`**：title `SaveSync Archive test-big1-0-2faf479827c6efbca5509c3c88f855d1ec2f323f-SaveSync-2026-12-30-21.26`，**completed/success**（13:26:25Z→13:33:54Z）。
  - release **`503972127`**（published 13:33:50Z，draft=false），tag `test-big1-0-2faf479827c6efbca5509c3c88f855d1ec2f323f-SaveSync-2026-12-30-21.26` → target C_test `2faf479827c6efbca5509c3c88f855d1ec2f323f`。
  - assets：**24 片**（`0-part-001.zip`…`0-part-023.zip` 各 67,108,864 B + `0-part-024.zip` 11,988,422 B）+ `0-SHA256SUMS.txt` 1,944 B，**总 1,555,494,238 B**（均 uploaded、带 digest）。
- 我未擅删其 release/tag（脚本仅删 `-ReleaseTags` 指定的 e2e 0-adf4db；自动探测不覆盖显式列表）；其 staging ref `refs/savesync-archive/test-big1` 已随 archive-refs 清扫删除（其 run 已 success；如 workflow-h 还需该 ref 可重建，但未再创建）。
- 已消息 workflow-h 确认：由他自清或授权我执行 `Clear-ArchiveE2E.ps1 -ReleaseTags 'test-big1-0-2faf…' -SkipBranch -Execute`（会删 release 503972127 + tag；当前无 archive-e2e/refs 可误伤）。证据：`test-big1-leftover-evidence.json`（run/release/tag/分片 digest/总字节）；`cleanup-targets.json` 已记录 `run2Result` 与该待决项。
- **21:36 当前远端**：branches 仅 `main@384914aa`；releases=1、tags=1（均仅 `test-big1-…`）；`refs/savesync-archive/*`=0；E free 791.4 MiB、D free 25,667.7 MiB。

## 11. 最终清理（test-big1）与冻结状态（2026-12-30 21:37:31–21:38:03 +08:00 / `13:37:31Z–13:38:03Z`）

### 11.1 触发与执行
- Lead 21:37 明确 **GO**：直接清理 workflow-h 遗留的 `test-big1` release id **503972127** + tag（先存资产摘要，`-SkipBranch -SkipArchiveRefs` 或等价）；不动 main / D 备份 / E/D 文件。
- 执行前先把 run2 证据另存：`cleanup-evidence-run2.json`（23,014 B，含 release 503958906/0-adf4db 明细）与 `cleanup-run2.log`；随后执行：
  `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\archive-reopen-platform\Clear-ArchiveE2E.ps1 -ReleaseTags 'test-big1-0-2faf479827c6efbca5509c3c88f855d1ec2f323f-SaveSync-2026-12-30-21.26' -SkipBranch -SkipArchiveRefs -Execute`
- 结果：**exit 0，mode=EXECUTE，Verified=True**（13:37:31Z–13:37:46Z）。
  - 删除前摘要（写入 `cleanup-evidence-test-big1.json` 37,056 B；`cleanup-test-big1.log` 3,094 B）：release id **503972127**，tag `test-big1-0-2faf479827c6efbca5509c3c88f855d1ec2f323f-SaveSync-2026-12-30-21.26`，target C_test `2faf479827c6efbca5509c3c88f855d1ec2f323f`，published；assets **25 个**：`0-part-001.zip`…`0-part-023.zip`（各 67,108,864 B）+ `0-part-024.zip`（11,988,422 B）+ `0-SHA256SUMS.txt`（1,944 B），总 **1,555,494,238 B**，各带 sha256 digest。
  - 已删：`DELETE /releases/503972127`（requested）→ `git push <url> :refs/tags/test-big1-…-21.26`（exit 0）；`-SkipArchiveRefs`/`-SkipBranch`：当时 archiveRefs=0、branch 仅 main，无额外删除。
  - `test-big1-leftover-evidence.json`（run 52759531930 success / release / 24 分片 digest / 总字节）与本次 cleanup 摘要共同保留「24×64MiB 多片」成功证据。

### 11.2 最终冻结复核（21:38:03Z，独立 `git ls-remote` + API）
| 检查 | 结果 |
|---|---|
| `git ls-remote`（全部） | **仅 `HEAD` + `refs/heads/main`=`384914aa02bd0093fc212f02fdcf97568ac7d24e`**；**无 tag、无 archive-e2e、无 `refs/savesync-archive/*`** |
| API branches | **仅 `main@384914aa…`** |
| API releases / tags | **0 / 0** |
| API workflows | 1：`SaveSync Archive`（active） |
| API runs（累计 7） | success=3（test-small2、e2e 真实归档、test-big1）/ failure=4（run1 v2 缺陷、badsource、part2000、0-adf4db 重试）——全部为测试/历史；无进行中 run |
| repo | public、default=main、admin/push=true、size_kb=1,756,773、pushed_at `2026-12-30T13:37:42Z` |
| E 副本 | `HEAD=384914aa…`、status 0、origin/main=`384914aa…` |
| D 正式存档 | `HEAD=384914aa…`、status 0、origin/main=`384914aa…`；原 4294 文件/260 目录全量 SHA-256=`59a93b3d…1b38ba`=备份；非 `.git` 4297 files/3,079,742,105 B；workflow 49,120 B/a8e74d6d…、seq `0\n` |
| D 备份 / bundle | `联机` 4294/3,079,692,805 B；bundle 1,813,148,048 B / `187fc45d…2193d`（均未动） |
| 正式实例 jar（同窗口更新，详见 `test-logs/d-adapt/report.md §6`） | `mods\savesync-0.1.0.jar` 已从旧 C88（392,151 B）更新为 **`ACD654C0…` / 527,719 B**（源 `build\libs\savesync-0.1.0.jar` 核对一致）；旧 C88 备份至 `D:\save-sync-backup-20261230\instance-pre-adapt\mods\savesync-0.1.0.jar.old-c88f1ec6.bak`；`mods\` 246→246、savesync 仅此 1 个；token 仍 93 B、无预置 TOML、无正式游戏进程 |
| 空间 | E free **791.1 MiB**；D free **25,650.2 MiB** |
| 密钥扫描（正确计算 base64；platform+d-adapt+清理脚本 43 文件） | token 命中 **0**、base64 命中 **0**、`Authorization: …` 长串命中 **0**（注：21:38 一次扫描因脚本中 `$b64` 未定义显示 b64Hits=30，为误报；重算后为 0） |

### 11.3 清理后保留物 / 无需再清理
- 远端：仅 **main `384914aa…`**（4 提交：`4678a4d` 初始 6 批导入 → `1908cc8` +workflow+seq → `b3e7d01` v2 → `384914aa` v3）；**0 release、0 tag、0 其他分支、0 archive refs**。此前各测试 release/tag/branch/refs 均已删除；不可达的旧对象（旧 workflow/探针/测试 C）GitHub 可能短期保留但无 ref。
- 本地：D 备份 `联机` + manifest、bundle、`instance-pre-adapt`（旧 jar 备份）、`D:\save-sync-archive-e2e-build`（9.1 MiB，v3 root `8a734831…` 构建仓；`-RemoveBuildDir` 未用，保留）；平台证据目录；`test-logs/d-adapt`。E/D 工作树仅有 main 树（`E/D` 非 `.git` 4297 files）；token 仅在 `E:\save-sync-mod-secrets\github-token.txt` 与正式实例 `config\savesync-token.txt`（93 B，未打印/未入库）。
- `-test` 侧：e2e-h 已清理（恢复 config=本地 bare/branch main、删真 token、删 ArchiveE2E/ArchiveOldLocal/backups/tmp/archive state/log，saves 回 7 世界，无 java 残留）——seeder 未写 `-test`。
- **无需再次清理**；清理脚本保留于 `scripts/archive-reopen-platform/Clear-ArchiveE2E.ps1`（默认 dry-run；state 现 expectedMain=384914a；再运行 dry-run 会显示 heads 仅 main、releases/tags 0、无分支/refs 可删）。
- 证据清单（platform）：`cleanup-evidence-run2.json` / `cleanup-run2.log`（run2）；`cleanup-evidence-test-big1.json` / `cleanup-test-big1.log`（test-big1）；`test-big1-leftover-evidence.json`；`cleanup-targets.json`（finalState）；`failed-run-1-evidence.json`；`e2e-archive-success-evidence.json`；`test-small2-run-success-evidence.json`；`main-update{,-2,-3}.*`；`d-sync{,-2,-3}.json`；`archive-e2e-state.json`、`archive-e2e-tree.tsv`；`safety-bundle.*`；`permcheck-*`；`report.md`。

**收尾确认（21:42，workflow-h 回执 + 独立复核）**：workflow-h 复核最终远端一致——仅 `main@384914aa…`、releases=0、tags=0、`refs/savesync-archive/*`=0、无 archive-e2e、E/D clean@main；其 `test-small2` ref 早前已删，`test-big1`（release 503972127 + tag + ref）由 seeder 按 lead GO 清理；其 big1 本机下载复核在 part-001 后因 404 中断（因我们按 lead GO 删除），已在 `docs/ARCHIVE-WORKFLOW-NOTES.md` §10.7/§13 如实记录，**不构成遗留**；workflow-h 所有测试产物已清、不再创建 release/ref。其交付物：`docs/ARCHIVE-WORKFLOW-NOTES.md`（56,842 B）、`test-logs/archive-workflow/`（55 文件 / 1,205,521 B；含 `real/final-remote-state.json`、`real/final-cleanup-by-seeder.log` 等 run1–run7/mock 证据）、`scripts/archive-workflow/`（13 文件：模板+harness+mock）。21:42:22 复核：`git ls-remote` 仍仅 HEAD+main、releases=0、tags=0。`cleanup-targets.json` 已加 `workflowHFinalConfirmation`（noFurtherCleanup=true）；**无需再清理**。

**最终结论（21:39，报告冻结）：T18 平台/仓库侧完成。Structure-1 最终 `main=384914aa02bd0093fc212f02fdcf97568ac7d24e`（含最终 v3 workflow `a8e74d6d…`/49,120 B 与 seq `0\n`），远端仅 main、0 release/tag/branch/archive refs；E/D clean@main、D 原 4294 文件哈希=备份、D 备份与安全 bundle 完好；正式实例 jar 已更新为 `ACD654C0…`/527,719 B（旧 C88 已备份）、token 保持 93 B、无预置 TOML、未启动游戏。真实归档、ADOPT、多片（2 片/24 片）与清理均已验证并留存证据（E2E 终稿由 e2e-h/docs-h 维护；`-test` 已由 e2e-h 清理）。本报告与平台证据冻结，供 lead/docs-h/builder-h 引用。**
