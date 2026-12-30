# SaveSync 独立验收测试计划（TEST-PLAN）

> **最终口径注（2026-12-29）**：本文件是 **历史测试计划**（test-dev 阶段）；最终结果与结论以 [TEST-REPORT.md](TEST-REPORT.md) 为准（全量 75/75 PASS）。其中早期“token 不存在 / 真实 GitHub 认证 BLOCKED”、`init` 会为无 `.git` 目录生成仓库等表述已按最终用户决定/实际实现更正，见下文对应条目。

- 版本：v1.0（2026-12-29，test-dev）
- 需求依据：`E:\save-sync-mod-dsh-prompt.md` §4.2–4.7、§6；`E:\save-sync-demo\README.md` 与 demo 核心源码（**未读取 Config.java 与 OVERVIEW token 段**）。
- 被测对象：`E:\JavaProjects\save-sync-mod` 的同步核心（`dev.savesync.core`）、扫描/白名单/策略（`dev.savesync` 非 core 包）及测试入口；具体 API 以 `docs/CONTRACT.md` 为准，**本计划中的预期结果只来自需求与参考语义，不来自开发实现**。
- 独立原则：不依赖 core 自己的单元测试；用系统 `git` CLI、独立 SHA-256、裸仓 update hook 日志作为 oracle；不改生产代码；不修改 D 盘原始存档；不读取/输出 token 值。

## 1. 范围与边界

本轮（T5）覆盖：

1. 存档扫描与远程白名单（只读、受管才允许同步、PCL 多版本布局、中文路径、本地 bare remote）；
2. 启动状态机（prompt §4.2 语义）：up-to-date clean/dirty、behind clean、behind dirty（默认不覆盖 / 显式 force / 冲突保留 stash）、ahead 补推、diverged 拒绝重置、matches_history；
3. 大文件分片（真实 `000323.sst`）：4 片、单 blob ≤ 20 MiB、原始文件不入 index、`.git/info/exclude`、删除后还原 SHA 一致；
4. 排除/保留规则与误跟踪保护；
5. 分批 commit + push、每批限制、远端连续 fast-forward、失败后补推不重做不丢提交；
6. 非交互认证与密钥脱敏：token 未配置时明确 BLOCKED（**后续更新：token 已到位（仅 Structure-1）；真实 HTTPS 写入已由 seeder 探针与 6 批导入验证（脚本侧），见 `docs/SAVE-REPO-IMPORT.md` 与 `docs/TEST-REPORT.md`；模组运行时真实 HTTPS 仍未验证**）；合成 canary 验证日志/仓库/配置不泄漏；
7. 非受管/只读数据的 before-after 不变性证明。

不在本轮：游戏内 `runClient/runServer` 实机加载/退出时机验证（e2e 队员接续，本轮提供夹具与交接说明）；真实 GitHub 大仓长期增长评估；双写者远端锁（可选增强）。

运行环境（实测）：Windows；`git version 2.54.0.windows.1`；JDK 21 位于 `D:\JDK\jdk-21.0.11.10-hotspot`；E 盘可用约 3.44 GB；所有写操作只落在 `E:\save-sync-mod-test\**`、项目 `test-logs/**`、`scripts/acceptance/**`、`src/test/java/dev/savesync/acceptance/**`、`docs/TEST-PLAN.md`、`docs/TEST-REPORT.md`。峰值磁盘预算 ≤ 2.0 GB（测试结束清理大夹具，保留种子脚本）。

## 2. 测试数据来源与实测基线

| 数据 | 路径 | 实测（2026-12-29） | 用途 | 约束 |
| --- | --- | --- | --- | --- |
| 完整存档只读副本 | `E:\save-sync-save-copy\联机` | 4,294 文件 / 3,079,692,805 B；`voxy/` 46 文件 / 889,263,166 B；非 voxy 4,248 文件 / 2,190,429,639 B | 扫描只读验证、挑选真实文件做保留/排除/分批测试 | **只读**；不在此目录内同步/写 |
| 真实大文件 | `E:\save-sync-save-copy\联机\voxy\2aa037cca4bfa663215bfbe4cb97d4e4\storage\000323.sst` | **67,762,129 B（64.62 MiB）**；SHA-256 `5d1a7f251e49b90b118b23b54235b7a868fb4f91a8c6af98150e37930e1ba47d`（独立 Get-FileHash 复核一致） | 分片/还原/去重/上限验证 | 只复制此单文件到测试仓 |
| 真实存档子集参考仓 | `E:\save-sync-large-test`（`data\联机`） | 664 文件 / 333,320,438 B（317.88 MiB）；`data\` 另有 3 个 demo 文件；含 1 个 64.62 MiB sst 与 `.sync-chunks` | 分批 push 夹具来源；只读扫描“有 .git 但 remote 指向 demo，不匹配默认白名单” | **只读参考**，写测试一律复制到 `E:\save-sync-mod-test` |
| 参考状态仓 | `E:\save-sync-java-state` | 本地 bare + device-a/b（demo 时代） | 仅借鉴场景划分，不写入 | 只读/不依赖 |
| 合成夹具 | `E:\save-sync-mod-test\fixtures\**`、`work\**` | 由本计划脚本生成 | 扫描变体、状态机、排除、失败注入 | 可重建、可清理 |

**数据校正（发现即记录）**：需求文本写 `000323.sst` 为 `64,762,129 bytes`，实际文件为 `67,762,129 bytes`（64.62 MiB），SHA-256 与给定值一致。按实际字节与给定 SHA 验收：`67,762,129 = 20,971,520 × 3 + 4,847,569`，即 4 片 = 20 + 20 + 20 + 4.62 MiB。`voxy` 体积 889 MB 为十进制约 848 MiB，与需求“848 MB”一致；非 voxy 2,190,429,639 B ≈ 2.04 GiB（需求“约 2.02 GB”为口径差异）。

## 3. 独立 Oracle 与证据

| Oracle | 用法 | 证明内容 |
| --- | --- | --- |
| 系统 `git` CLI | `rev-parse`、`for-each-ref`、`ls-files -s`、`ls-tree -r -l`、`cat-file --batch-check`、`diff-tree -r --raw -z`、`merge-base --is-ancestor`、`stash list/show`、`status --porcelain=v1 -z`、`fsck` | HEAD/tree/refs/stash/index/远端状态，不采信被测代码自报 |
| 独立哈希 | PowerShell `Get-FileHash -Algorithm SHA256` 与测试内独立 `MessageDigest`（不复用 core 工具） | 文件与分片完整性、只读快照 |
| 远程 update hook 日志 | 在测试 bare remote 写 `hooks/update`（仅测试夹具，非全局配置），每次 ref 更新追加 `old new ref` | 每次 push 的先后与 old..new 连续 fast-forward；失败注入（拒绝第 N 次 push） |
| 只读快照 | 目录文件清单 + size + mtime(UTC) + SHA-256，before/after 比对；输出聚合摘要 + 差异清单 | 非受管/只读目录未被修改 |
| 日志/密钥扫描 | 对捕获 stdout/stderr、`test-logs/**`、`*.log`、`.git/config`、tracked 文件搜索 canary/token 模式 | 密钥不落盘、不入库、不进 argv |
| JUnit 断言 | `src/test/java/dev/savesync/acceptance/**`，默认串行；大夹具用 `@Tag("acceptance")` | 可重复执行与证据输出 |

证据目录：`test-logs/acceptance/<UTC 时间戳>/`（JUnit 输出、关键 git 输出摘要、before/after 快照摘要、hook 日志）；汇总到 `docs/TEST-REPORT.md`。日志中不写任何真实 token，只写布尔存在性与合成 canary 的 SHA 摘要。

## 4. 验收矩阵

图例：**PASS** = 全部断言通过；**FAIL** = 任一断言失败（缺陷按 §7 报 lead+owner）；**BLOCKED** = 环境/接口缺失无法执行（写明原因，不算通过）；**N/A** = 经 lead 确认不在范围。CASE 编号采用 prompt §4.2 语义（与 demo README 的编号不同，报告同时写稳定名称）。

### A. 扫描与白名单（Scan / Allowlist）

| ID | 场景 / 夹具 | 动作 | 期望（独立 oracle） | 证据 |
| --- | --- | --- | --- | --- |
| A-01 | 无 `.git` 的存档（含中文名 `联机`） | 扫描 | 归类为未初始化/非受管；不创建 `.git`/`.gitignore`；目录清单、size、mtime、SHA 全不变 | scan 结果 + before/after 快照 |
| A-02 | 有 `.git`，remote=`https://github.com/someone/other-save.git` | 扫描 | 非受管（remote 不在 allowlist）；不 fetch/reset/add；`git status`、HEAD、文件、`.git` 均不变 | 同上 |
| A-03 | remote=`https://github.com/Mr-J-D-J/save-sync-mod-evil.git`（前缀伪装） | 扫描 | 不匹配（禁止字符串前缀匹配）；非受管、零写入 | 同上 |
| A-04 | allowlist 默认 `https://github.com/Mr-J-D-J/save-sync-mod(.git)`；匹配变体：带 `.git`、不带 `.git`、带用户名 `https://x-access-token@github.com/...`、尾部 `/`、host 大小写 `GitHub.com` | 扫描 | 均规范化为同一受管仓库并命中；非受管样本仍不命中 | 匹配结果表 |
| A-05 | SSH 变体：`git@github.com:Mr-J-D-J/save-sync-mod.git`、省略 `.git`、`ssh://git@github.com/Mr-J-D-J/save-sync-mod.git`、`ssh://git@github.com:22/...` | 扫描 | 与 HTTPS 变体归一为同一 canonical remote 并命中（具体支持集合以 CONTRACT 为准，缺口记录） | 匹配结果表 |
| A-06 | 本地 bare remote（`E:\save-sync-mod-test\fixtures\...\remote.git`，含中文父目录），allowlist 以本地路径配置 | 扫描 + 同步 | 本地 bare 被识别为受管（用于全部本地状态机/分批测试）；未被配置的本地 bare 不匹配 | scan 结果 |
| A-07 | 仿 PCL 多版本目录：`PCL/.minecraft/versions/<ver>/saves/<存档>` 多个版本 + 当前实例 `saves/`，混合受管/非受管/无 .git | 扫描（配置扫描根） | 发现所有版本下的存档并按规则分类；只对命中 allowlist 的受管存档执行同步；非受管存档零写入 | 扫描清单 + 快照 |
| A-08 | 真实只读资料：`E:\save-sync-save-copy\联机`（无 .git）、`E:\save-sync-large-test`（有 .git，remote 指向 `save-sync-demo`，不在 allowlist） | 只读扫描 | 前者非受管；后者“有 .git 但 remote 不匹配”非受管；两者前后全量文件清单/size/mtime/SHA-256 不变（含 `.git`、`.sync-chunks`、未跟踪文件） | before/after 清单摘要+差异 |
| A-09 | 混合扫描：受管存档有本地脏改动，旁边非受管脏存档 | 对受管项执行同步 | 只改受管项；非受管脏改动保持字节与 mtime 不变 | 快照 + git 状态 |
| A-10 | 中文路径：存档目录 `联机存档-中文` + 远程 bare 父目录 `远程 仓库` | 扫描 + 同步 + 推送 | 路径全程 UTF-8 正确，无乱码/失败；中文文件名入库可还原 | `ls-tree -z` 输出 |
| A-11 | 白名单未配置/为空或 remote 为 URL 内嵌凭据 `https://user:pass@github.com/...` | 扫描 | 空 allowlist 不匹配任何项；内嵌凭据 URL 不应被当作可信/不应回显凭据（按 CONTRACT；至少不得泄漏到日志） | scan 结果 + 日志扫描 |

### B. 启动状态机（§4.2；本地 bare + device 克隆，独立 git CLI 核对）

| ID | 场景 | 动作 | 期望 | Oracle |
| --- | --- | --- | --- | --- |
| B-01 | up-to-date clean：local=remote，worktree 干净 | 启动同步 | 无操作（CASE 1 / same_commit_clean）；HEAD、文件、refs、stash 均不变；无新 commit | rev-parse、status、files hash |
| B-02 | up-to-date dirty（CASE 2）：改已跟踪文件 + 未跟踪 marker | 启动同步（默认策略） | 不静默覆盖/不 reset/不 stash；本地修改与 marker 字节保留；状态为 dirty 并提示；结束阶段提交推送后 remote 收到该变化 | 文件 SHA、stash list 空、`status`、push 后 remote tree |
| B-03 | behind clean（CASE 3）：device A 推新提交；device B 停在旧 HEAD 且干净 | 启动同步 | 快进：HEAD==remote；工作区=远端树；无 merge commit、无 stash；远端 ref 未变 | `rev-parse HEAD` vs remote、`merge-base --is-ancestor`、文件 SHA |
| B-04 | behind dirty，**默认策略**：B 落后 + 本地改已跟踪文件（不改 conflict）或仅未跟踪 marker | 启动同步（默认/自动策略） | **不得静默覆盖**；返回“需确认/跳过”类安全结果；HEAD 仍为旧提交；marker 与本地修改字节保留；无 stash 产生；remote 不变 | 文件 SHA、`rev-list`、`stash list` |
| B-05 | behind dirty + **显式 force**（非冲突）：B 落后；本地新增 `本地标记.txt` 并修改非冲突 tracked 文件 | 显式 force 启动同步 | 成功更新到 remote（HEAD==remote，远端新文件到位）；本地 marker 内容与本地修改保留在工作区；stash 列表无新增残留（成功 pop）；后续 autoPush 可把本地改动提交并 ff 推送；remote 不被重置 | HEAD、tree、文件 SHA、stash list、后续 push 结果 |
| B-06 | behind dirty + force + **stash pop 冲突**：远端与本地同时修改同一 tracked 文件的同一行 | 显式 force 启动同步 | 明确失败/冲突结果（非静默成功）；`git stash list` 至少 1 条且包含本地修改原文（`git stash show -p`/`git show stash@{0}:<file>` 可取证）；无提交被推送；不丢本地数据；错误消息提示手动处理；之后可恢复 | stash list/show、文件内容、remote ref |
| B-07 | ahead：B 本地有 1 个未推送提交，remote 停在旧提交 | 启动同步 + 结束/补推 | 启动不 reset、不丢提交；识别 ahead；补推后 remote==local HEAD，原 commit SHA 不变，远端连续 ff，无 merge；工作区干净 | remote ref、commit SHA、hook 日志 |
| B-08 | diverged：B 本地提交 X，A 同时提交 Y 并推送；共同祖先 O | 启动同步 | 拒绝自动重置/合并：返回 DIVERGED 明确状态/错误；本地 HEAD 仍为 X；工作区文件不变；remote 仍为 Y；无 stash 丢失；无强制推送（`--force`） | HEAD、remote ref、文件 SHA、hook 日志 |
| B-09 | matches_history：历史 C0→C1→C2；B 的 HEAD=C1（落后），工作区整体恰好等于 C0 的 tree | 启动同步 | 识别 `matches_history=true` → CASE OTHER/跳过，不强制覆盖/不 reset；工作区保持 C0 内容；remote 不变；结果说明原因 | `git log --format=%T`、worktree tree、文件 SHA |
| B-10 | ahead 多个提交（≥2 个，模拟上次 push 中断残留） | 补推（retry/pushPending） | 从旧到新逐个 push，每次 ff；remote 最终==local HEAD；所有 commit SHA 保留、不重写、不重复；每个 push 一次 hook 记录 | hook 日志、`rev-list` |
| B-11 | fetch 失败（remote 暂时不可达/分支不存在） | 启动同步 | 明确错误/状态；不修改本地 HEAD、工作区、stash；不误判为 clean 后重置 | 快照、退出/结果 |
| B-12 | 受管仓的显式 init（**不自动 `git init`**；按 `CONTRACT §5.3` 与最终实现更正）：已有 `.git` 但无 HEAD（未出生）的受管仓 | initManagedSave | 不创建 `.git`、不改 remote；写受管排除块（`.gitignore` + `.git/info/exclude`）、大文件分片/排除、生成首次基线提交并按配置分批推送；不丢失现有存档文件；无 token 落盘。**已有 HEAD 的受管仓**：只做排除清理/误跟踪 untrack（保留工作区文件），**不自动 commit/push**；**无 `.git` 或未受管：拒绝**（`NOT_A_REPOSITORY`/未受管），不会纳入同步。详见 `docs/CONTRACT.md §5.3` 与 `docs/TEST-REPORT.md` | 仓库状态、remote、文件快照 |

### C. 大文件分片（真实 `000323.sst`）

夹具：`E:\save-sync-mod-test\work\chunk\repo`（独立 bare remote）；只把 `000323.sst` 复制到 `voxy/2aa037cca4bfa663215bfbe4cb97d4e4/storage/000323.sst`，附最小 `.gitignore` 与核心文件。

| ID | 步骤 | 期望 | Oracle |
| --- | --- | --- | --- |
| C-01 | 结束阶段同步（syncLargeFiles + 提交推送） | 生成 1 个 manifest：`version=1`、`id=sha256(relpath)[0:16]`、`original_path` 正确、`size=67,762,129`、`sha256=5d1a…a47d`、`chunk_size=20,971,520`、`chunks` 4 项；4 个分片对象大小 `20,971,520 / 20,971,520 / 20,971,520 / 4,847,569`；对象文件名=其 SHA-256；拼接结果整文件 SHA 一致 | 独立 SHA-256、JSON 解析、文件大小 |
| C-02 | 检查排除与 index | `.git/info/exclude` 含 `/voxy/.../000323.sst`；`git ls-files` 不含原始 sst；`git check-ignore -v` 命中；worktree 中原始 sst 仍存在（供游戏读取）；`.sync-chunks/manifests/<id>.json` 与 4 个对象被跟踪；`.git` 本身未被跟踪 | `ls-files -z`、`check-ignore -v`、`ls-tree -r` |
| C-03 | 检查远端对象 | remote HEAD 树中无原始 `000323.sst` 路径；可达 blob 总数符合；**最大 blob ≤ 20,971,520 B**；4 个对象与 manifest 均在远端树；无 >20 MiB 的历史 blob（该测试仓基线干净） | `rev-list --objects` + `cat-file --batch-check`、`ls-tree -r -l` |
| C-04 | 删除本地 sst，再次启动（pull/restore） | 自动还原原始文件：存在、size=67,762,129、SHA 完全一致、内容与源文件逐字节相同（cmp）；临时 `.sync-restore.tmp` 不残留；worktree 仍 clean；sst 仍被 exclude | 独立 SHA、文件清单、`status` |
| C-05 | 分片后修改大文件（≥40 MiB，内容变化）再结束同步；另一设备快进 | 产生新 manifest/新 chunk 集合；旧版本分片在新 manifest 提交后清理（无引用对象删除）；另一设备 pull 后大文件自动更新为远端新内容（干净快进 overwrite=true）；若本地大文件已改动且非干净，默认不静默覆盖 | manifest/对象清单、SHA、另一设备文件 SHA |
| C-06 | 损坏注入：篡改/删除一个 chunk 对象后删除本地大文件并 restore | 明确失败（指出缺失/校验失败的分片）；不得产出错误内容的目标文件；无半成品残留（或残留仅临时文件且不冒充目标）；修复对象后可成功还原 | SHA、文件存在性、错误消息 |
| C-07 | 阈值边界（可选，视时间/磁盘）：40 MiB 整→分片；39 MiB→普通跟踪；缩小到阈值以下→manifest 移除、exclude 移除、按普通文件跟踪 | manifest 集合、`ls-files`、exclude、chunk 对象清理 | 同上 |

### D. 排除与保留规则

夹具：从只读副本挑选真实文件（均为 **复制**）：`level.dat`、`icon.png`、`kubejs_persistent_data.nbt`、`alternate-current.conf`、`antarchy_world.json`、`xaeromap.txt`、`mfix_stronghold_cache_v2.nbt`、若干 `region/*.mca`（取小文件）、`DIM1/*.mca`、`entities/*.mca`、`poi/*.mca`、`advancements/*.json`、`stats/*.json`、`playerdata/*.dat`、`data/*.dat`、`serverconfig/*`、`datapacks/**`；另加合成中文文件名 `region/中文区域.mca` 与 `日志测试.txt`；excluded 合成：`session.lock`、`logs/latest.log`、`logs/debug.log`、`crash-reports/crash-1.txt`、`temp.tmp`、`old.bak`、`level.dat_old`、`logs/嵌套/深层.log`、`voxy/other-cache.bin`（小文件）、`.DS_Store`、`Thumbs.db`；另复制真实 `session.lock` 与 `level.dat_old`。

| ID | 步骤 | 期望 | Oracle |
| --- | --- | --- | --- |
| D-01 | 同步提交推送 | 所有“必须上传”样本入库并在远端树可检出（含 `.mca`、中文文件名）；`.gitignore` 已生成/生效；`.sync-chunks` 被跟踪 | `ls-files -z`、`ls-tree -r -z origin/main` |
| D-02 | 排除项检查 | 上述 excluded 项均不在 `git ls-files`、不在远端树；`git check-ignore -v` 说明命中 `.gitignore`/exclude；`voxy/` 普通文件被忽略（真实 sst 走分片机制，不走普通忽略入库） | 同上 |
| D-03 | 修改/新增 excluded 文件（如追加 `session.lock`、新写日志、新 `tmp`） | 不改变工作区 tree（与 HEAD tree 相同）；结束阶段不生成提交、不 push；文件本身留在磁盘 | `git status --porcelain`、tree 对比、hook 日志 |
| D-04 | 修改核心已跟踪文件（如 `level.dat`、`region/*.mca`、中文 mca） | 被检测为 dirty 并提交；远端可检出且内容和 SHA 与修改后一致 | tree、blob SHA、diff-tree |
| D-05 | 误跟踪保护：在夹具中先 `git add -f logs/latest.log` 并提交（模拟历史/他工具误加） | 同步前/后的保护逻辑将其从 index/新提交移除但保留工作区文件（或明确阻断并报错，按 CONTRACT）；后续提交的远端树不含该日志；不得因删文件丢日志 | `ls-files`、文件存在/SHA、新提交 `ls-tree` |
| D-06 | `.git`/`.sync-chunks` 边界 | `.git/**` 不作为存档内容入库；`.sync-chunks/**` 作为同步机制入库；`status` 最终干净 | `ls-files` |

### E. 分批 commit/push、失败补推（真实子集 664 文件 / 317.88 MiB）

夹具：`E:\save-sync-mod-test\work\batch\repo` + 独立 bare remote；复制 `E:\save-sync-large-test\data\联机` 全部 664 文件到仓内 `联机/`（保留 `voxy/.../000323.sst` 及 `.gitignore` 中覆盖的 `level.dat_old`）；阈值 **maxBytes=32 MiB、maxFiles=50**。bare remote 的 `hooks/update` 记录每次 push 的 `old new ref`；失败注入用 `hooks/update` 在“拒绝开关文件”存在时拒绝，绝不改全局 git 配置。选用的夹具与 `E:\save-sync-large-test` 无关写操作，只读复制来源。

| ID | 步骤 | 期望 | Oracle |
| --- | --- | --- | --- |
| E-01 | 首次结束阶段 commit+push（阈值 32 MiB / 50 files） | 多批（文件数下界：ceil((664−1+5)/50)=14 批；字节下界 ≥10 批）；全部改动被提交；最终远端==本地 HEAD；每批独立 commit + 独立 push | `rev-list --count`、hook 日志、`ls-remote` |
| E-02 | 逐批限制与分批推送 | 对每个新 commit：变更文件数 ≤50；新增/修改文件字节和 ≤32 MiB（删除计 0；单文件超限条款本夹具不触发，最大 blob 20 MiB）；commit 线性（单父提交=前一提交）；hook 日志每次 push 的 old==前一 new、new==该 commit；首次 old==base；无 force push（无 `+`/`--force` 证据）；归档后 final HEAD 为最后 new | `diff-tree -r --raw -z`、`cat-file -s`、hook 日志、`merge-base --is-ancestor` |
| E-03 | 覆盖完整性与最终状态 | 全部 664 个真实文件内容/大小在远端可检出（sst 以 4 分片+manifest 形式）；每批路径集合两两不交、并集=全部待提交路径、无遗漏/重复；远端树中无原始 sst、无排除项；本地 `git status --porcelain` 空、worktree tree==HEAD tree；`git fsck --strict --no-dangling` 通过 | `ls-tree`、路径集合、`status`、`fsck` |
| E-04 | 失败注入（中途拒绝）：用修复更新的夹具（较小，如 30 文件 / ~6 MiB，阈值 1 MiB / 4 files 触发多批）；在 `hooks/update` 中让第 2 或第 3 次 push 失败 | 首次 push 成功，后续失败：调用返回失败/异常且信息指明 push 失败；本地已完成批次的 commit 全部保留（本地 HEAD 领先远端，领先提交数 ≥1），未提交改动/挂起批次文件未丢；远端无强推、历史保持 ff；无任何数据丢失；日志包含失败原因 | hook 日志、本地/远端 rev-list、文件 SHA |
| E-05 | 恢复补推：移除拒绝开关后调用 retry/pushPending（不再重做 commit） | 遗留 commit 按旧→新逐个 push（每次 ff）；远端最终==本地 HEAD；**commit 总数与 SHA 不变**（无重做、无新提交）；所有批次限制仍满足；最终 worktree 干净；日志出现补推记录 | commit SHA 集合、hook 日志、status |
| E-06 | 临时不可达 remote：先重命名 bare 目录（或指向不存在路径）再尝试推送，恢复后补推 | 首次失败但本地 commit/文件保留；恢复后补推成功，无重做、无丢失；不修改全局 git 配置/remote 配置（恢复原路径） | 同上 |
| E-07 | 幂等：全部推送完成后再次结束阶段 | 0 新提交、0 push；hook 日志不增长；status 干净；`.sync-chunks` 不变 | hook 日志、`rev-list` |
| E-08 | 单文件超限（可选）：阈值为 4 MiB 时提交一个 5 MiB（<40 MiB）文件 | 按设计独占一批并告警（记录为已知行为，不算失败）；若 contract 禁则按 contract | 日志、diff-tree |

### F. 非交互认证与密钥安全

| ID | 步骤 | 期望 | 状态/证据 |
| --- | --- | --- | --- |
| F-01 | `Test-Path E:\save-sync-mod-secrets\github-token.txt`（只探测存在性，不读取内容） | **历史状态（已过时）**：计划阶段实测为 False → 当时真实 GitHub 认证记 BLOCKED。**后续 token 已到位（93 B、仅 Structure-1）；真实 HTTPS 写入已由 seeder 探针与 6 批导入验证（脚本侧），见 `docs/SAVE-REPO-IMPORT.md`、`docs/TEST-REPORT.md`；模组运行时真实 HTTPS 仍未验证** | 存在性布尔 + 通知记录 |
| F-02 | 合成 canary 脱敏：以随机 canary（非真实 token）通过被测 token provider/日志路径并触发本地同步日志；扫描 stdout/stderr、全部日志文件、`.git/config`、仓库内文件 | 任何输出/文件均不含 canary、`Base64(user:canary)`、`AUTHORIZATION: basic` 真实值；如有认证错误，仅出现脱敏占位；token 不写入 remote URL/`.git/config`/argv | 日志扫描结果（仅记录 canary 的 SHA 摘要） |
| F-03 | 非交互环境与 header 注入（白盒/受控）：检查 core 的 git 子进程环境构造（或通过可观测测试入口） | `GIT_TERMINAL_PROMPT=0`、`GCM_INTERACTIVE=never`、`GIT_ASKPASS=""`、`LC_ALL`；联网时通过 `GIT_CONFIG_COUNT`/`GIT_CONFIG_KEY_*`/`GIT_CONFIG_VALUE_*` 注入 `http.https://github.com/.extraHeader`；不把 token 放 argv；`.git/config` 无 extraHeader/凭据 | 代码路径检查 + 测试断言 |
| F-04 | 若 token 后续出现：`scripts/acceptance/auth-probe.ps1` 仅 `Test-Path` 后把内容读入内存→子进程 env（`GIT_CONFIG_COUNT`），永不 echo/写文件/argv；先对公开 `save-sync-mod` 做 `git ls-remote`（仅证明非交互连通，不证明认证），真实写认证需 lead 确认的私有可写测试仓做小提交（禁止碰主分支/公开数据） | 通过条件另定；当前 **BLOCKED** | 脚本 + 运行记录 |
| F-05 | 静态扫描项目（生产源码、资源、配置、docs、test-logs、git tracked 文件） | 无真实 token/`ghp_`/`github_pat_` 模式、无真实 `AUTHORIZATION: basic` 值、无 `GITHUB_TOKEN=` 硬编码；`.gitignore` 覆盖密钥文件 | 扫描命令+命中数（0） |

### G. 非受管/只读不变性与环境卫生

| ID | 步骤 | 期望 | Oracle |
| --- | --- | --- | --- |
| G-01 | 对 `E:\save-sync-save-copy\联机` 做前后全量清单+size+mtime+SHA-256 | 完全一致（4,294 文件；目录清单无增删；无 `.git`/`.gitignore`/`.sync-chunks` 生成） | before/after 摘要与差异清单 |
| G-02 | 对 `E:\save-sync-large-test` 做前后全量清单+size+mtime+SHA-256（含 `.git`） | 完全一致；不因扫描/测试被 fetch、reset、gc、写 reflog | 同上 |
| G-03 | 全局 git 配置、系统配置快照；测试仓 local config 检查 | 全局/系统配置前后 hash 不变；local config 仅有仓库级 user.name/email 等允许项，无 token/extraHeader | `git config --list --show-origin` 摘要 |
| G-04 | D 盘原始存档只读抽样（`D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机`）：`level.dat` SHA + 文件数/总大小/最近 mtime；测试前后对比 | 不变；全程不向 D 写入 | 只读 before/after |
| G-05 | 磁盘与清理：记录 `E:\save-sync-mod-test` 峰值；结束清理大夹具（保留种子脚本/小结果） | E 盘剩余空间 ≥ 0.5 GB；不破坏既有参考目录 | `Get-PSDrive` 输出 |

## 5. 测试架构与执行入口

1. **独立 JUnit 验收套件**：`src/test/java/dev/savesync/acceptance/`
   - `AcceptanceSupport`：git CLI 包装（独立于 core 的 Git 实现）、独立 SHA-256、目录快照、bare remote + update hook、仓库夹具构建、证据写入；
   - `ScanAllowlistAcceptanceTest`（A）、`SyncStateMachineAcceptanceTest`（B）、`ChunkingAcceptanceTest`（C）、`ExclusionsAcceptanceTest`（D）、`BatchPushAcceptanceTest`（E）、`SecretRedactionAcceptanceTest`（F）；
   - 仅通过 `docs/CONTRACT.md` 公布的公开 API / 测试入口驱动，不反射私有字段、不调用 core 的断言工具；
   - 标记 `@Tag("acceptance")`，每个用例独立目录 `E:\save-sync-mod-test\work\<suite>\<case>` 并输出 `test-logs/acceptance/<ts>/<case>.log` 与 JSON 证据。
2. **PowerShell 运行器**：`scripts/acceptance/run-acceptance.ps1`（`-Suite all|scan|state|chunk|exclude|batch|redaction`；设置 JDK 21；调用 `gradlew test --tests "dev.savesync.acceptance.*"`；归档日志；不打印 token）。
3. **独立只读快照脚本**：`scripts/acceptance/snapshot-tree.ps1`（做真实目录 before/after 全量清单摘要与差异，供 A-08/G-01/G-02 使用）。
4. **认证探测脚本**：`scripts/acceptance/auth-probe.ps1`（见 F-04，受 existence gate 保护）。
5. **兜底**：若 Gradle 测试任务不可用或 core API 未就绪，先用独立 `javac`/JUnit Console 或 PowerShell+git 夹具证明“非受管零写入”等纯黑盒项；接口缺口在报告中记 BLOCKED 并即时反馈 lead/core-dev。

执行顺序（受 core/mod API 就绪时间约束）：
Phase 0 资料读取、快照、本计划 → Phase 1 夹具与 harness、扫描/只读 → Phase 2 状态机 → Phase 3 分片/排除 → Phase 4 分批/失败 → Phase 5 脱敏/认证探测 → Phase 6 复测、报告与 e2e 交接。

## 6. 通过标准与缺陷处理

- 总体通过：A–G 中除明确 BLOCKED/N/A 外全部 PASS；任何 P0 未关闭则总体 FAIL。
- 分级：
  - **P0（数据安全）**：非受管存档被改；未提交本地改动被静默覆盖/丢失；force 冲突丢 stash；secret 进日志/仓库/配置/argv；push 失败丢提交或强推远端；`diverged` 被 reset；大文件未排除导致 >20 MiB blob 或原始 sst 入库。
  - **P1（功能偏差）**：状态机结果错误（如默认自动 force、ahead 不补推、matched history 被覆盖）；每批超限；远端非 ff；还原 SHA 不一致；排除规则漏项/核心文件漏传；白名单误匹配/漏匹配。
  - **P2（健壮性/可观测）**：错误信息不清晰、临时文件残留、日志缺关键字段、幂等性小问题等。
- 缺陷流程：最小复现（夹具路径 + 命令 + 期望/实际 + 证据路径）→ 消息 lead 与对应 owner（core-dev/mod-dev）→ 修复后本轮复测并更新 `docs/TEST-REPORT.md`；不自行改生产代码。
- 检查点：约每 5 分钟向 lead 简要回报（通过/失败/阻塞、bug 精准复现、下一步）；收到 lead 变更指示以最新指示为准。

## 7. 已知风险与限制（计划阶段）

- **真实 GitHub 认证（历史状态，已过时）**：计划阶段 `E:\save-sync-mod-secrets\github-token.txt` 不存在，故记 BLOCKED；后续 token 已到位（仅 Structure-1），真实 HTTPS 写入由 seeder 探针与 6 批导入验证（脚本侧），见 `docs/SAVE-REPO-IMPORT.md`；本地 bare remote 只证明同步逻辑与非交互环境/header 注入实现。**模组运行时经真实 GitHub HTTPS + token 的 fetch/push 仍未验证**（E2E B/C/D 因锁屏待解锁、最终 jar 待复测），以 `docs/E2E-REPORT.md`、`docs/TEST-REPORT.md` 为准。
- **API 未就绪**：截至本计划落盘，`E:\JavaProjects\save-sync-mod` 尚未生成；白盒 JUnit 用例需依据最终 `docs/CONTRACT.md` 适配，可能暴露契约缺口（记 BLOCKED 并报 lead）。
- **磁盘**：E 盘仅约 3.44 GB 可用；分批夹具（333 MB worktree + git 对象 + bare）与分片夹具约需 1–1.5 GB；若空间不足，分批项改用 large-test 中较小的真实文件子集并如实记录（不得伪称覆盖 664 文件场景）。
- **Windows 路径/编码**：中文路径与 260 字符限制风险，用例使用中文目录并验证 `ls-tree -z`；如遇 Java/Git 编码缺陷按 bug 报。
- **游戏内 E2E**：本轮不验证 Minecraft 事件时机，仅交接本地 bare + 夹具 + 脚本；实机 `runClient/runServer` 由 e2e 队员执行，相关风险不在本轮 PASS 范围。

---

## 8. 2026-12-30 追加验收：归档重开（Archive & Reopen，T15–T21）

> 契约：[ARCHIVE-REOPEN.md](ARCHIVE-REOPEN.md) v1；实现补充：[ARCHIVE-CORE-NOTES.md](ARCHIVE-CORE-NOTES.md)、[MOD-NOTES.md](MOD-NOTES.md)（T16 增补）、[ARCHIVE-WORKFLOW-NOTES.md](ARCHIVE-WORKFLOW-NOTES.md)；结果以 **`docs/ARCHIVE-TEST-REPORT.md`**（test-h 新建）、`docs/E2E-REPORT.md`、`docs/logs/build-release.log` 最新段为准。**以下为验收计划/矩阵；实测范围与未验证项以报告为准，不预先写通过。**

### 8.1 范围与原则

- 独立 oracle：本地 bare remote + `git ls-remote`/`rev-parse`/`cat-file`/`ls-tree`；**mock GitHub API**（`ArchiveMockGitHub`：dispatches/runs/releases/assets/contents）+ `ArchiveWorkerHarnessMain`（JDK HttpServer，不触网、不进默认 gradle test）；**真实 Actions workflow** 用 `test-<id>-` 前缀 tag/release + `refs/savesync-archive/test-*` 临时 ref（**不动 Structure-1 main、不改 D/E 存档**；真实 main 归档仅 lead 批准）。
- 不改生产代码；发现缺陷仅最小复现 + 报 owner（core-h/mod-h/workflow-h），修复后复测。
- 测试数据：小仓库（几百 KB–数 MB；中文路径/`.gitignore`/`.sync-chunks`/voxel 排除样例）；既有夹具根 `E:\save-sync-mod-test`（注意磁盘）。

### 8.2 验收矩阵

| 组 | 用例 | 期望 | 层 |
| --- | --- | --- | --- |
| A 命名/seq/tag | A-01 seq 文件缺失/非法→0、`readLocalSeq`、`enqueueArchive` 预留 seq（max(根目录,预留)）、失败留空号、成功后 `seq+1` | 按契约 §1/§3.3；本地文件失败不变 | 单测/验收 |
| | A-02 tag = `<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`（时间=op.createdAtMs 本地时区分钟；tagUser=`git config user.name` 清洗：空白/`~^:?*[\\/`/`..`/`@{`/控制字符→`-`、去首尾、压缩、截断 32、空→`SaveSync`；tag<100）；**非 GitHub 登录名**；release/run 名 `SaveSync Archive <tag>` | 与 `ArchiveNaming` 单测一致；原始 requester 写 notes | 单测/验收 |
| | A-03 附件名 `<seq>-part-001.zip`…、`<seq>-SHA256SUMS.txt`、`sha256sum` 标准格式；`part_mib` 1–1999 | 命名/格式/边界 | 单测/workflow |
| B 单提交 C / zip | B-01 C 无父（root）、tree=工作树+`.github/workflows/savesync-archive.yml`+`savesync-archive-seq.txt`=`seq+1`、无 `.git`；不改工作区；SHA 发布前已知 | `git cat-file -p`/`ls-tree` | 单测/验收 |
| | B-02 zip 内容=C 快照但排除 `.git`/`.github`/seq 文件；voxy/日志/session.lock 等受管排除不在；含 `.gitignore`/`.sync-chunks`；`unzip -t` 通过；条目数=tree 文件数−排除项 | zip 与 tree 对照 | workflow/验收 |
| C Worker ARCHIVE | C-01 正常两阶段（mock API）：QUEUED→…→COMPLETED；staging 分片推送（chunk 链；chunk-bytes 小值触发多片）；run 复用不重复派发；release 资产存在校验；force push main=C；本地 reset C/seq=seq+1/clean；staging ref 删除 | 状态/远端/本地/证据 | harness/验收 |
| | C-02 断电/超时/重跑续跑：staging 重跑（==C 跳过；==某片续；未知从 0）；dispatch 已发不重复（run 名）；force push 已=C 跳过；超时保存 active 原 phase 退出、下次续；不写 FAILED | 幂等、无重复副作用 | harness/验收 |
| | C-03 失败分支：PREPARING 本地落后/分叉、dirty、缺 workflow、缺 `.git`/非受管、活跃 helper/journal、session.lock 占用 → FAILED 无远端副作用；run failure/cancelled/timed_out、release 不存在、缺 part 或缺 SHA256SUMS → 清理 staging/半成品 release，**main 不变、绝不强推**；`FAILED` 终态 | 失败安全、main 不动 | harness/验收 |
| | C-04 并发/锁/队列：worker.lock 单 worker；多 op 按 createdAt 串行；抢锁失败约 6s 退出；无待办退出；终态 op 保留 | 串行、无并发写 | 单测/harness |
| | C-05 父进程计时：parent 存活不超时；退出/`--no-parent-wait` 后每步超时=timeoutSeconds；超时不判失败 | 计时语义 | harness |
| D ADOPT | D-01 remoteSeq>localSeq → 预检提示；ADOPT：clone --depth 1 到 tmp（不改旧仓）→ 校验 HEAD/seq/root/非空 → 备份旧存档到 `savesync-archive-backups/<name>-seq<localSeq>-<ts>` → 换入 → COMPLETED；local seq=remoteSeq、HEAD=remoteMainSha、clean；下次预检相等；备份保留 | 备份先行、可回滚 | harness/验收 |
| | D-02 ADOPT 中断/失败：subStage/backupPath/tmpPath 持久化续跑；已移旧未换入→继续或回滚；失败尽量恢复旧存档→FAILED（seq 仍不匹配，下次仍提示） | 不丢旧存档 | harness/验收 |
| | D-03 预检比较：相等/均0/缺失 seq→legacy 正常门禁；remote<local 不 ADOPT；`read` 失败→交回原门禁；`archive.enabled=false` 不预检；`autoPull=false` 不预检 | 门禁边界 | 单测/验收 |
| E 命令/门禁/界面逻辑 | E-01 `ArchiveCommandPolicy` 全部错误/顺序/文案：DISABLED→NOT_IN_WORLD→NO_TARGET→NOT_FOUND→NOT_MANAGED→CURRENT_WORLD→ALREADY_ARCHIVING→ACTIVE_HELPER→UNFINISHED_JOURNAL；`enabled=false` 禁用；目标=当前世界拒绝；别名 archive-reopen；帮助行 | 与 CONTRACT §12.6 原文一致 | mod 单测/验收 |
| | E-02 `ArchiveConfirmTiming`：HOLD_MS=5000 从建窗起算；`继续（5 秒）`…→`继续`；倒计时文案；重绘不重置；到期才可点 | 5 s 防误触 | mod 单测 |
| | E-03 `ArchiveGatePolicy`：active op Block 最高优先（任意开关）；CANCEL_PENDING/helper/journal 顺序；预检仅 enabled&&autoPull；MISMATCH 仅 remote>local；DISABLED；legacy；`isActivePhase`/`phaseLabel` | 门禁顺序/标签 | mod 单测/验收 |
| | E-04 `ArchiveLauncher`：argv 固定/轻量 JVM/`--branch`/`--dispatch-ref`/token 仅 env|file/不 waitFor/DISCARD；日志路径；`workerAlive` 复用不重复 spawn；`start()` 对 active op 自动 ensure；失败返回错误不吞 | 启动/参数/复用 | mod 单测/验收 |
| | E-05 客户端界面（实机，e2e-h）：确认窗 5 s/取消/Esc/继续；Block 屏（唯一返回、不打开世界）；Checking 屏（取消/迟到丢弃）；Mismatch 屏（取消不变/强行覆盖→ADOPT）；存档列表归档标签/禁用；聊天 INFO/ERROR；确认失败重试；ADOPT 后进入 | 按 USER-GUIDE/CONTRACT | E2E |
| F Workflow（真实 Actions） | F-01 校验拒绝：坏 SHA/ref/tag/seq/非 root/缺 workflow 或 seq 值错 → 无远端副作用；F-02 分片/校验和/资产名/大小<2GiB/片数≤999/重组 SHA；F-03 **v3：先建 tag→C → 建 draft 并从响应取 id → python3 流式上传 → 校验 → 发布 → 核对**（run success 时 release 必为 published 且资产齐全）；F-04 失败清理（同名 release/指向 target 的 tag）；F-05 run 名 `SaveSync Archive <tag>` 可按 display_title 查；F-06 权限（GITHUB_TOKEN contents:write；不接收 PAT）；F-07 并发/超过 120min 失败、陈旧 draft/tag 拒绝 | `test-` 前缀 tag/release + `refs/savesync-archive/test-*`；**不动 main**；真实 main 正式归档仅 lead 批准 | workflow-h |
| G E2E 实机 | 命令输入→5s 确认→后台运行→目标 Block→COMPLETED 后可进；ADOPT（小仓/测试分支）→备份→替换→进入；失败通知；重启续跑；取消/不改本地 | 真实客户端；非 main 测试分支（如 `archive-e2e`） | e2e-h |
| H 回归 | 既有 159 tests（T1–T14）保持全绿 + 新增 archive 测试；最终 clean build 全量（builder-h） | 最终总数/报告 | test-h/builder-h |

### 8.3 证据与未验证项

- 证据：`test-logs/archive/`（worker harness 场景：s1…s10…）、`test-logs/t16-*`（mod 单测/夹具）、`test-logs/run-*archive*`、`test-logs/archive-reopen/`（platform/E2E 准备）、`docs/ARCHIVE-TEST-REPORT.md`、`ARCHIVE-WORKFLOW-NOTES.md`、`E2E-REPORT.md`、`build-release.log` 最新段。
- **未验证/受限（以报告为准）**：真实 Structure-1 正式归档/真实 Release/真实 force push main（仅 lead 批准）；真实 Actions 失败清理/权限/限流/大资产/并发/120min 超时；ADOPT 真实失败回滚；`actions/checkout@v4` 未 pin；classic PAT 组合；`ArchiveCheckingScreen` 无倒计时；Block 屏无重试/取消；Mismatch 无 5 s；`outcome` 无独立字段；E2E 若被锁屏/时间限制未完成则如实标 BLOCKED。