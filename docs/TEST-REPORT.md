# SaveSync 独立验收测试报告（TEST-REPORT）

- 版本：v1.0（2026-12-29 19:55，test-h 接手 test-dev 后完成；原计划见 `docs/TEST-PLAN.md`）
- 被测对象：`E:\JavaProjects\save-sync-mod`（NeoForge 21.1.268 / MC 1.21.1，JDK 21）
- 验收口径：需求 prompt §4.2–4.7 + `docs/CONTRACT.md` v0.9.3（默认 allowlist=公开存档仓 `Mr-J-D-J/Structure-1`；`known-public` 仅源码仓 `save-sync-mod`；`voxy/` 彻底排除、大文件零上传零分片）
- 独立原则：验收测试只通过公开 API（`SaveScanner`/`RemotePolicy`/`ScanRoots`/`SyncService` 等）驱动被测实现；期望值来自 prompt/契约而非实现；用系统 `git` CLI、裸仓 `update` hook 日志、独立 SHA-256 作 oracle；不改生产代码；不改真实只读数据；不输出 token。
- 最终结论：**全量 GREEN — 75 tests / 0 failures / 0 errors / 0 skipped**（acceptance 28 + core 17 + mod 28 + Smoke 2）。

## 1. 最终结果汇总（2026-12-29 19:50–19:54）

| 套件 | 测试数 | 通过 | 失败 | 跳过 | 证据日志 |
| --- | ---: | ---: | ---: | ---: | --- |
| A 扫描/白名单/只读（`ScanAllowlistAcceptanceTest`） | 7 | 7 | 0 | 0 | `test-logs/run-full-195008.log`；单套 `run-scan-192808.log`；A-08 复跑 `run-a08-194728.log` |
| B 状态机/安全策略/锁（`SyncStateMachineAcceptanceTest`） | 16 | 16 | 0 | 0 | `run-full-195008.log`；单批 `run-b3-193757.log` |
| C 大文件分片/还原/更新（`ChunkingAcceptanceTest`） | 3 | 3 | 0 | 0 | `run-full-195008.log`；`run-b3-193757.log` |
| D 排除/保留/误跟踪清理（`ExclusionsAcceptanceTest`） | 2 | 2 | 0 | 0 | `run-full-195008.log`；`run-b3-193757.log` |
| core 单测（`dev.savesync.core.*`：BatchingAndToken 4 / ExcludesAndChunking 3 / StateMachine 10） | 17 | 17 | 0 | 0 | `run-full-195008.log` |
| mod 单测（`dev.savesync.mod.*`：OpenPolicy 5 / SaveSelector 5 / ScanRoots 5 / SyncSettings 6 / TokenProvider 7） | 28 | 28 | 0 | 0 | `run-full-195008.log` |
| Smoke（`dev.savesync.SmokeTest`） | 2 | 2 | 0 | 0 | `run-full-195008.log` |
| **合计** | **75** | **75** | **0** | **0** | `test-logs/run-full-195008.log`（BUILD SUCCESSFUL in 4m 19s） |

- 最终全量运行 ID：`testh-final-195008`；28 个验收用例证据日志：`test-logs/acceptance/testh-final-195008/cases/`（每用例一份 `Class--method.log`，含断言前状态、git SHA、push 链、manifest 内容等）。
- 机器可读结果：`build/test-results/test/TEST-*.xml`（本次全量 13 个 suite = acceptance 4 + core 3 + mod 5 + SmokeTest 1，合计 tests=75、failures=0、errors=0、skipped=0；与 `docs/logs/build-release.log` 一致）。
- 运行环境：Windows；`git version 2.54.0.windows.1`；JDK 21（`D:\JDK\jdk-21.0.11.10-hotspot`）；Gradle wrapper 9.8.2 + `-I tools/init-mirrors.gradle`；测试根目录 `E:\save-sync-mod-test`（最终 E 盘剩余 ~930 MB，未复制完整存档）。
- 说明：本机全局 `core.autocrlf=true`，验收夹具 `cloneRepo` 以 `git -c core.autocrlf=false -c core.eol=lf clone` 保持 LF 逐字节一致（见 §5 测试侧缺陷）。

## 2. 覆盖矩阵与关键证据

### A. 扫描 / 白名单 / 只读不变性（7/7 PASS）

| 用例 | 覆盖点 | 结果与关键证据 |
| --- | --- | --- |
| A-01 URL 规范化 | HTTPS/SSH scp/`ssh://`(含默认端口 22)/`github.com/owner/repo` 简写/git://、大小写、userinfo、`.git`/尾斜杠归一；不同仓/前缀伪装不等价；含密码/换行/相对路径 → `null`；`sanitizeForDisplay` 去 userinfo/query | PASS。`canonical(Structure-1)`/`sameRemote` 全变体一致；非法输入全部拒绝 |
| A-02 默认策略与公开仓闸 | 默认 allowlist=Structure-1（公开存档仓，SSH/HTTPS/大小写/userinfo 变体→MANAGED）；`known-public` 仅 `save-sync-mod` → 默认 `PUSH_BLOCKED_PUBLIC_REPO`；`allowPublicRemoteSync=true` 且入 allowlist 才 MANAGED（含 `ssh://…:22/…` 与无端口正向、`ssh://host:owner/repo` 非法端口负向）；`pushBlockedRemotes` 始终优先；空 allowlist 全拒；pushurl 越界/指向 known-public 拒绝 | PASS。证据见 `testh-scan-192808/cases/ScanAllowlistAcceptanceTest--a02_*.log` |
| A-03 自定义白名单 | SSH/HTTPS 变体命中；伪装/越界（前缀、非 allowlist、pushurl 越界）拒绝 | PASS |
| A-06 扫描分类矩阵 | 受管（SSH/HTTPS/file URI）、前缀伪装、pushurl 越界、无 `.git`、空 remote、含密码 URL（分类拒绝 + originUrl/reason/toString 不泄漏密码）、不存在目录→`PROBE_ERROR` 不抛异常；扫描前后含 `.git` 的夹具快照完全不变（只读铁律） | PASS。快照含 `.git` 全部文件 SHA-256 |
| A-07 PCL 多版本扫描根 | 当前实例根排第一；其他版本 `versions/*/saves`；额外中文根；`EmptyVersion`（无 saves）不成根；关闭多版本仅当前根；`.minecraft` 根布局（`saves`+`versions/*/saves`）；6 个存档分类正确；中文目录/中文存档名；根解析+扫描只读（两段快照） | PASS |
| A-08 真实只读目录 | `save-copy\联机` **现为受管 Structure-1 仓**：`inspect`→`MANAGED`/`hasGit=true`/`managed=true`，origin 归一 `https://github.com/mr-j-d-j/structure-1`；工作区 4,555 文件做 SHA 快照（剪枝 `.git/`，不哈希 2.2 GB 对象库），`.git` 关键元数据（HEAD/packed-refs/index/config/refs/heads/main/refs/remotes/origin/main，共 6 项）前后 SHA 指纹一致；父目录扫描 `[联机:MANAGED]`。`large-test`（origin=`save-sync-demo`，非 allowlist）→`REMOTE_NOT_ALLOWED`/`hasGit=true`/`managed=false`，1,375 项全量快照含 `.git` 不变 | PASS（`run-a08-194728.log`，10 s；`testh-a08-194728/cases/…a08*.log`）。保留“若未初始化则 NO_GIT”兼容分支 |
| A-10 allowPublic 开关与扫描器 | 默认 `PUSH_BLOCKED_PUBLIC_REPO`；显式开关+入 allowlist→`MANAGED`（仅策略层，不触网） | PASS |

### B. 状态机 / 安全策略 / 锁（16/16 PASS）

按 prompt §4.2 语义（UP_TO_DATE_CLEAN=Case1、UP_TO_DATE_DIRTY=Case2、BEHIND_CLEAN=Case3、BEHIND_DIRTY=Case4），用裸仓 `update` hook 记录每次 push 的 `old new ref`，断言连续 fast-forward 链：

| 用例 | 覆盖点与关键断言 | 结果 |
| --- | --- | --- |
| B-01 | up-to-date clean → `UP_TO_DATE_CLEAN`/`NO_OP`；HEAD/提交数/工作区/stash/push 零变化 | PASS |
| B-02 | up-to-date dirty 默认 `NEEDS_CONFIRM` 零覆盖、`KEEP_LOCAL` 零改动、结束 `autoPush` 提交并 ff 推送（本地 marker 保留且进远端树）、显式 `force`→`OVERWRITTEN_LOCAL` 才丢弃且清理未跟踪 marker | PASS |
| B-03 | behind clean → `FAST_FORWARDED`；本地 HEAD=远端提交；仅比 seed 多 1 个提交；父提交=旧 HEAD（非 merge）；新文件到位；无 stash/push | PASS |
| B-04 | behind dirty 默认 `NEEDS_CONFIRM` 不覆盖（远端新文件不得出现、HEAD 不变）；`KEEP_LOCAL`；显式 `OVERWRITE_LOCAL` 才对齐远端并清理 marker；无 stash/push | PASS |
| B-05 | behind dirty + 显式 force（非冲突）→ `FORCE_MERGED`；HEAD=远端、远端新文件到位、本地修改与 marker 保留、stash 已 pop；随后 `autoPush` ff 推送成功 | PASS |
| B-06 | behind dirty + force + stash pop 冲突 → `ERROR/STASH_CONFLICT`；stash 保留且含本地原文 `LOCAL-CONFLICT-LINE`；未跟踪 marker 可恢复（磁盘或 stash^3）；工作区保留冲突内容；远端零变化、无 push | PASS |
| B-07 / B-07b | ahead → `AHEAD_PUSHED`（远端==本地、提交 SHA 不变、一次 ff）；push 被 hook 拒绝 → `AHEAD_PENDING` 保留本地提交，解除拒绝后 `pushPending` 成功且不重做 | PASS |
| B-08 | diverged → `DIVERGED_REFUSED`/`DIVERGED`；HEAD/文件/远端不变、不 push；`force` 同样拒绝 | PASS |
| B-09 | matches_history（工作区=旧提交 tree 且落后）→ `HISTORY_MATCH`/`KEPT_LOCAL` 不覆盖；`force` 不强制 | PASS |
| B-10 | `status()` 只读：本地 dirty 可识别；不联网/不改工作区/不提交；`worldActive` 可观测；`worktreeTree` 与独立 git oracle 一致 | PASS |
| B-11 | fetch 失败（远端目录移走）→ `ERROR/FETCH_FAILED`、零改动；恢复后 `UP_TO_DATE_CLEAN/NO_OP` | PASS |
| B-12 | `worldActive=true` → `startSync`（`ERROR/BLOCKED_WORLD_OPEN/WORLD_OPEN`，CONTRACT §3.4 卫兵 #5 允许）、`autoPush`/`pushPending`/`initManagedSave` 全部拒绝且零改动；`status()` 仍可读；退出世界后 `autoPush` 成功 | PASS |
| B-13 | `session.lock` 被 FileLock 占用 → `startSync` `BLOCKED_WORLD_OPEN/SESSION_LOCK_HELD`；`autoPush` 在 `lockWaitMillis` 内等待后拒绝（实测 ≥300 ms）；释放后恢复 | PASS |
| B-14 | 非受管（无 `.git`/其他 remote/公开仓）拒绝 `startSync`/`autoPush`/`pushPending`/`initManagedSave` 且仓库零写入 | PASS |
| B-15 | `config.remote` 与实际 origin 不一致 → `REFUSED_NOT_MANAGED/NOT_MANAGED` 零改动 | PASS |

### C. 大文件分片（3/3 PASS）

真实文件：`E:\save-sync-save-copy\联机\voxy\2aa037cca4bfa663215bfbe4cb97d4e4\storage\000323.sst`，67,762,129 B，SHA-256 `5d1a7f251e49b90b118b23b54235b7a868fb4f91a8c6af98150e37930e1ba47d`（测试自检一致）。

| 用例 | 覆盖点与关键证据 | 结果 |
| --- | --- | --- |
| C-01 voxy 零上传 | 同一 64.62 MiB sst 放 `voxy/…/000323.sst` + 小 voxy 缓存：`autoPush` 仅提交 `.gitignore`；远端树/index 无任何 `voxy/`、无 `.sync-chunks/`、无原始 sst；`.gitignore`/`.git/info/exclude` 含 `voxy/`；`git check-ignore` 命中；远端最大 blob=178 B（`.gitignore`）；本地 voxy 文件原样保留；二次 `autoPush` `noChanges`、不 push | PASS |
| C-02~04/07 非排除路径分片/还原/损坏 | sst 复制到 `bigdata/000323.sst`：manifest `1fe17346d670774a.json`（version=1, id=sha256(path) 前 16 位, original_path, size=67,762,129, sha256=5d1a…, chunk_size=20,971,520, 4 chunks）；分片大小 20,971,520×3 + 4,847,569 = 67,762,129；分片名=内容 SHA-256；拼接 SHA=整文件 SHA；最大 blob=20,971,520 B（恰 20 MiB，全历史可达 blob）；原始 sst 不在 index/远端树；`.git/info/exclude` 含该路径；删除原文件后 `startSync`→`UP_TO_DATE_CLEAN/NO_OP` 并自动还原同 SHA、无 `.sync-restore.tmp`；篡改首片后 `startSync`→`ERROR/RESTORE_FAILED` 且不产出损坏目标文件、不破坏已有文件；修复分片后恢复 | PASS |
| C-05/06 更新/清理/覆盖语义 | sst 追加 1 字节（67,762,130 B）→ 重新分片（新 manifest sha=`30d43680…`，新第 4 片、旧第 4 片被清理，前 3 片内容寻址去重沿用）；A 推送后 B `startSync`→`BEHIND_CLEAN/FAST_FORWARDED` 且远端大文件按新 manifest 覆盖；本地大文件改脏 → 默认 `UP_TO_DATE_DIRTY/NEEDS_CONFIRM` 不覆盖，显式 `OVERWRITE_LOCAL` 才丢弃并恢复远端 manifest 版本、清理旧分片 | PASS |

### D. 排除 / 保留 / 误跟踪清理（2/2 PASS）

| 用例 | 覆盖点与关键证据 | 结果 |
| --- | --- | --- |
| D-01~04 排除与保留矩阵 | 真实样本（真实 `icon.png`/nbt/json/txt/各目录 mca/dat/toml/中文 `.excraft`/`.dat_old` 等）+ 合成中文路径全部进 index 与远端树；`logs/`、`crash-reports/`、`*.tmp/*.log/*.bak`、`voxy/`（小文件+真实 64.62 MiB sst）、`session.lock`、`level.dat_old`、`.DS_Store` 等全部被忽略且不上传；`.gitignore`/`.git/info/exclude` 含受管标记块及 `voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old` 规则；排除文件保留在工作区；远端最大 blob < 2 MB；仅改排除文件 → `noChanges`、0 提交、不 push；改核心文件（`level.dat`、`region/中文区域.mca`）→ 提交并 ff 推送，远端 blob 内容逐字一致 | PASS |
| D-05 历史误跟踪清理 | 裸仓 HEAD 已强制跟踪 `logs/legacy.log`、`voxy/legacy-cache.bin`、`session.lock`、`level.dat_old` 且 `.gitignore` 受管块与 HEAD 一致：`initManagedSave` 成功、`alreadyInitialized=true`、0 commit/0 push、pending=0；`git rm --cached` 移除 4 个路径但工作区文件字节原样保留；随后 `autoPush` 一次成功提交清理（不再被 ignored 路径卡住 `git add`），远端树仅剩 `[.gitignore, level.dat, region/r.0.0.mca]`，清理提交 ff 推送；二次 `autoPush` `noChanges` | PASS（修复后；见 §3 产品缺陷 #1） |

## 3. 发现的产品缺陷（已由 core-h 修复并复测通过）

1. **D-05 历史误跟踪清理导致 `autoPush` 阶段 COMMIT 失败（GIT_FAILED）** — 真实产品 bug，验收发现。
   - 复现（修复前 `run-b2-193445.log` / `testh-b2-193445/cases/ExclusionsAcceptanceTest--d05*.log`）：裸仓历史已 `git add -f` 跟踪 `level.dat_old`、`logs/legacy.log`、`session.lock`、`voxy/legacy-cache.bin`，且 `.gitignore` 已含受管排除规则；`initManagedSave()` 成功 untrack（index 移除、工作区保留）后调用 `autoPush()`，批量暂存执行 `git --literal-pathspecs add -A --pathspec-from-file=- --pathspec-file-nul` 报：
     ```
     The following paths are ignored by one of your .gitignore files:
     level.dat_old
     logs
     session.lock
     voxy
     hint: Use -f if you really want to add them.
     ```
     → `PushResult.success=false, errorCode=GIT_FAILED`，远端仍保留误跟踪路径。
   - 修复（core-h，19:36 落盘）：`GitClient.ignoredPaths(...)`（`git check-ignore --stdin -z`）；`PushBatcher` 暂存前剔除“已被 ignored 的历史路径”（其删除已在 index，随批提交生效）；`autoPush` COMPARE 阶段按受管排除谓词计算 worktree tree，避免 HEAD 历史跟踪的 `voxy/logs` 借临时 index 重新出现而被误判 `noChanges`。
   - 复测：`run-b3-193757.log` D-05 PASS；最终全量 `run-full-195008.log` PASS（证据：legacy `36d428ab…` → cleaned `37df6a16…`，远端树 `[.gitignore, level.dat, region/r.0.0.mca]`）。
2. **`extraExcludeRules` 未拒绝 `.sync-chunks/objects/abc`（受保护目录被额外排除规则命中）** — 由 core-h 的 `BatchingAndTokenCoreTest.syncConfigDefaultsAndExtraExcludeRuleSanitization` 暴露，非本轮 acceptance 用例发现。
   - 现象（`run-full-194220.log`）：期望 `[voxy/, *.log, custom/cache/]`，实际 `[…, .sync-chunks/objects/abc]`。
   - 修复：core-h 加固 `ManagedExcludes.isUnsafeExtraRule`（根级 `.git`/`.git/…`、`.sync-chunks`/`.sync-chunks/…` 一律视为危险，含字面量；通配/嵌套由既有 probes 判）。
   - 复测：`run-core-194808.log` 该用例 PASS；最终全量 `run-full-195008.log` core 17/17 PASS。

> 除上述两项外，验收期间出现的失败均为**测试代码/夹具缺陷或并发运行干扰**，逐项定位与修复见 §5；未发现其他产品逻辑不符合契约之处。B-12 的 `worldActive` 下 `state=ERROR` 与 CONTRACT §3.4 卫兵 #5（“卫兵失败不得 fetch”）一致，已按契约接受 `ERROR` 或如实判定，不视为缺陷。

## 4. 非交互认证与密钥脱敏

- token 文件 `E:\save-sync-mod-secrets\github-token.txt` 存在（脚本仅记录 `present=true length=93`，不输出内容）；脚本 `scripts/acceptance/auth-probe.ps1` 通过 `GIT_CONFIG_COUNT/KEY_0/VALUE_0` 仅向子进程 env 注入 `Authorization: basic base64(x-access-token:token)`，token 不进 argv/日志/文件。
- **对 Structure-1 的真实只读认证探测（最新，19:41:05）**：`test-logs/acceptance/auth/auth-probe-20261229-114105.log`
  - `anonymous-ls-remote exit=0 headLines=1`；`authenticated-ls-remote exit=0 headLines=1`；`authenticated-heads=refs/heads/main`；`RESULT=AUTH_READONLY_PROBE_DONE auth-exit=0 refs=1`。
  - 说明：Structure-1 已公开，匿名 ls-remote 也会成功；本探测只证明 token 被 GitHub 接受用于非交互读取、非交互认证通道可用，不单独证明写权限。
- **写认证证据**：按 lead 口径，使用同一 token 的 seeder 已对 Structure-1 实际推送 6 批成功（`test-logs/seed/`，远端 main=`4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`），可作为真实写认证证据；**本报告未对 Structure-1 执行 `auth-probe.ps1 -Mode pushprobe`（需 lead 明确批准，且不应在验收中推真实存档）**。
- 历史日志 `test-logs/acceptance/auth/auth-probe-20261229-110439.log`：19:04 对 `save-sync-mod` 的 `pushprobe`（临时分支推送→删除、main 不变、RESULT=PUSH_PROBE_PASS）。**仅历史证据**：token 后来仅对 Structure-1 有效，该日志不能证明当前对 save-sync-mod 或 Structure-1 的写权限。
- 脱敏覆盖：A-06 断言含密码 URL 的 `originUrl`/`reason`/`toString()` 不含 `sup3rsecret`；`TokenProviderTest` 7 项（env>property>file 优先级、BOM/注释/CRLF、过大/缺失/空/格式非法拒绝、token 文件位于受保护根时拒绝、`toString`/`describeSource` 不泄漏）；`BatchingAndTokenCoreTest` 验证 token 仅经 env 注入、不进 argv/config/日志，缺失 token 在联网前失败。

## 5. 测试侧缺陷与夹具修正（非产品问题，均已修复并复测）

| 现象（首次失败日志） | 根因 | 修正 |
| --- | --- | --- |
| `compileTestJava` 35 errors（`compile-192108.log`） | ① `StandaloneAcceptanceRunner` 需 junit-platform-launcher 但原为 `testRuntimeOnly`；② `Chunking`/`Exclusions` 缺 `assertClean(Path)`；③ `log(String)` 在静态辅助方法中调用；④ Chunking 测试方法未声明 `throws Exception` | builder-h 将 launcher 改为 `testImplementation`；`AcceptanceTestBase.log` 改 `static`、新增共享 `assertClean`、删除 `SyncStateMachine` 私有重复；Chunking 三个方法 `throws Exception` → `compile-192242.log` GREEN |
| A-02 `expected MANAGED but was REMOTE_NOT_ALLOWED`（`run-scan-192306.log`） | 测试用了非法 URL `ssh://git@github.com:Mr-J-D-J/save-sync-mod.git`（`host:port` 中 owner 被当端口）→ 按 CONTRACT §2.3 应返回 `null` 拒绝 | 改 `ssh://git@github.com:22/…`，另补无端口正向与非法端口负向断言；产品无需改 |
| A-07 `expected 5 but was 6`；`endsWith("1.21.1-Other/saves")`；`ADDED PCL/.minecraft/saves` | 夹具实际 6 个存档（断言列表也列 6 个）；Windows 路径反斜杠与硬编码 `/` 不匹配；`before` 快照后为 `.minecraft` 根布局新建了 `saves` | 期望改 6；用 `Path.endsWith`；把前两段只读断言移到新建 `saves` 之前，`fromMcRoot` 另取 `beforeFromMc` |
| 删除目录 `AccessDeniedException: …\.git\objects\…`（`run-scan-192503.log`）及并发互删 | Windows 上 Git loose object 只读，`Files.delete` 被拒；多进程共用固定用例目录 | `deleteTree` 清 `dos:readonly` + 8 次退避重试 + `visitFileFailed` 重抛；`freshCaseDir` 按 `SAVESYNC_ACCEPTANCE_RUN` 隔离为 `work/<runId>/<suite>/<case>` |
| B-01/03/10/11 等判 `UP_TO_DATE_DIRTY`/`BEHIND_DIRTY`（`run-state-1929.log`，11 败） | 本机全局 `core.autocrlf=true`：`clone` 时把种子 LF 转 CRLF，随后 `configureLocal` 写 `autocrlf=false`，刚克隆即被判 4 文件已修改 | `cloneRepo` 加 `-c core.autocrlf=false -c core.eol=lf`（种子仓 `initRepo` 本就 local autocrlf=false） |
| B-01/02/04/08/09/10 `CHANGED .git before=D|… after=D|…`（`run-state-193005.log`） | `snapshot(repo, ".git/")` 未排除 `.git` 目录自身 mtime，`fetch` 写 FETCH_HEAD/index 刷新导致误报 | `snapshot` 对以 `/` 结尾的排除前缀同时排除目录自身（仅 `.git`，不误伤 `.gitignore`） |
| B-03 `expected:<1> but was:<2>` | 提交数公式多 `+1`（快进后本地=base+A=2，seed=1，差=1） | 改为 `commitCount(b)-commitCount(seed)==1` |
| B-04 `expected:<不存在的远端文件不得出现> but was:<null>`；另一处 `1f4099… vs 19895d…` | `assertEquals(expectedStr, null, actual)` 参数顺序写反；`:241` 过时断言（`remoteBefore` 在 A push 前捕获） | 改 `assertNull(readOrNull(...), msg)`；删除过时 `remoteBefore` 断言 |
| B-06 stash 原文断言差尾换行 | `stashFileContent` 走 `gitOk` 会 `strip()`，与带 `\n` 的原文不等 | 按 `strip()` 后原文比较，另保留 stash patch 内容断言；产品 stash blob 本身完整 |
| B-12 `expected BEHIND_DIRTY but was ERROR` | worldActive 卫兵 #5 不 fetch，返回 `state=ERROR, outcome=BLOCKED_WORLD_OPEN, error=WORLD_OPEN` 符合 CONTRACT §3.4 | 接受 `state∈{ERROR, BEHIND_DIRTY}`，保留 outcome/error/零改动断言 |
| C-02/C-05 `manifest.sha256 expected <5d1a…> but was null` | `parseManifest` 正则键名 `[a-z_]+` 不含数字，匹配不到 `"sha256"` | 改为 `[a-z0-9_]+`（manifest 实际含完整 `sha256`） |
| D-01~04 期望文本 vs 二进制乱码 | 夹具用真实 gzip `level.dat`（18,245 B 二进制）覆盖了合成文本 `base-level\n`，随后又追加文本并期望文本 | 复制列表移除 `level.dat`（保留 base 文本夹具），仍纳入 `trackedSamples` |
| A-08 全量失败（`run-full-194220.log`） | seeder 已把真实 `save-copy\联机` 初始化为受管 Structure-1 仓（`.git` 存在、origin=Structure-1）→ 正确返回 `MANAGED`，旧断言仍期望 `NO_GIT`；且全量快照会哈希 2.2 GB `.git` 对象库 | 按当前态断言 `MANAGED/hasGit=true/managed=true` + `sameRemote(Structure-1)`；工作区快照剪枝 `.git/`，`.git` 仅 6 项关键元数据 SHA 指纹；保留未初始化时 `NO_GIT` 分支 → `run-a08-194728.log` PASS（10 s） |
| core 单测 9 败（`run-full-194220.log`） | 多为 core-h 独立 launcher 与 Gradle worker 并发共用固定 `core-h/work` + 测试 oracle 假设错（`loadManifests()` key 是 `original_path`、裸路径 push 不更新 `origin/main`）+ 1 个真实产品 bug（`extraExcludeRules`，见 §3） | core-h 改每 JVM 唯一 root、`deleteTree` 清只读、修 oracle 期望与 `ManagedExcludes`；`run-core-194808.log` 15/17（余 2 为刚修 oracle 的旧编译）→ 最终全量 core 17/17 PASS |
| `clean`/并行 `gradlew test` 时 `NoSuchFileException: build/test-results/test/binary/in-progress-results-…` | 多个 Gradle/独立 launcher 同时写同一 `build/test-results` | 明确由 test-h 独占 gradle test，builder-h 最终 clean build；最终全量一次通过 |

## 6. 未覆盖 / 限制 / 后续

1. **未单独编写 Batch/Init/Redaction 的验收测试类**（时间原因，test-dev 阶段未落盘）：分批 push 的字节/文件数阈值、超大单文件独占批、失败后补推由 core 单测 `BatchingAndTokenCoreTest`（4 项，全 PASS）与状态机 B-07/B-07b、C-05/06、D-05 间接覆盖；`initManagedSave` 由 D-05 与 `StateMachineCoreTest` 覆盖；token 脱敏由 `TokenProviderTest`（7 项）与 `BatchingAndTokenCoreTest` 覆盖。**未覆盖**：真实 2GB 存档级多批 push 的规模/耗时评估；`init` 对非受管/ unborn/已有 HEAD 的完整独立验收矩阵（部分在 core 单测/状态机 B-14/B-15/D-05）。
2. **真实 GitHub 写认证**：未在验收中向 Structure-1 推送（仅 seeder 实推 + 只读 ls-remote 探测）；`pushprobe` 对 Structure-1 需 lead 明确批准，未重复执行。验收的推送均针对本地 bare 远端（含 update hook 注入失败/记录 push 链）。
3. **游戏内 E2E**（`runClient`/`runServer` 的存档进入/退出时机、UI 提示、`setWorldActive` 真实事件）：由 e2e-h 负责（`test-logs/e2e/`、`scripts/e2e/`），不在本报告范围；截至本报告时 lead 反馈 e2e 的 B/C/D 项因用户锁屏处于 BLOCKED 待解锁。
4. **CI（Ubuntu）**：验收测试依赖本地 E 盘夹具；`AcceptanceTestBase.baseBefore` 已加 `Assumptions.assumeTrue(Files.isDirectory(TEST_ROOT))`，CI 无该目录时所有验收用例 **skipped（不失败）**；4 个验收类均标 `@Tag("acceptance")`，builder-h 可在 CI 按 tag 排除。纯策略 A-01/02/03 在 CI 也会被 base 假设跳过；其策略逻辑由 `dev.savesync.core.*` 单测在 CI 覆盖。
5. **只读真实数据**：A-08 对 `save-copy` 工作区做全量 SHA 快照（4,555 文件，约 10 s），`.git` 只做关键元数据指纹；未对 `.git` 2.2 GB 对象库逐文件哈希；`large-test` 全量快照（1,375 项含 `.git`）。测试期间未修改真实 `save-copy`/`large-test`（A-08 前后快照一致）。
6. **E 盘空间**：验收夹具峰值 <200 MB/轮（Chunking 临时复制 1 个 64.62 MB sst + 分片对象，测后 `deleteTree` 清理）；最终 E 剩余 ~930 MB；`save-copy` 初始化（seeder，~2.2 GB `.git`）在验收期间完成，A-08 已按初始化后状态验证。
7. **不作假通过**：无跳过（skipped=0）出现在最终全量；若 CI 环境无 E 盘，仅接受 JUnit assumption 跳过并在 CI 报告中标明。

## 7. 复现命令

环境（PowerShell，Windows）：

```powershell
$env:JAVA_HOME = 'D:\JDK\jdk-21.0.11.10-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
cd E:\JavaProjects\save-sync-mod
```

全量（最终证据，2026-12-29 19:50–19:54，75 tests / 0 fail）：

```powershell
$env:SAVESYNC_ACCEPTANCE_RUN = 'testh-final-195008'
.\gradlew.bat -I tools/init-mirrors.gradle test --console=plain *> test-logs\run-full-195008.log
```

单套验收（任选）：

```powershell
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.ScanAllowlistAcceptanceTest" --console=plain
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.SyncStateMachineAcceptanceTest" --console=plain
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.ChunkingAcceptanceTest" --console=plain
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.ExclusionsAcceptanceTest" --console=plain
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.core.*" --console=plain
```

只跑某个用例（如 A-08，需真实 `save-copy`/`large-test` 存在）：

```powershell
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.ScanAllowlistAcceptanceTest.a08*" --console=plain
```

只读认证探测（不写远端；输出仅 refs/SHA）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\acceptance\auth-probe.ps1 -Mode readonly -RepoUrl https://github.com/Mr-J-D-J/Structure-1.git
```

## 8. 证据索引

| 用途 | 路径 |
| --- | --- |
| **最终全量日志（75/75 PASS）** | `test-logs/run-full-195008.log`（RUN=`testh-final-195008`） |
| 最终验收逐用例证据（28 份） | `test-logs/acceptance/testh-final-195008/cases/` |
| B/C/D 单批通过日志（21/21） | `test-logs/run-b3-193757.log`；`test-logs/acceptance/testh-b3-193757/cases/` |
| A 全套通过（7/7）与 A-08 复跑 | `test-logs/run-scan-192808.log`、`test-logs/run-a08-194728.log`；对应 `test-logs/acceptance/testh-scan-192808/cases/`、`testh-a08-194728/cases/` |
| D-05 产品 bug 修复前复现 | `test-logs/run-b2-193445.log`；`test-logs/acceptance/testh-b2-193445/cases/ExclusionsAcceptanceTest--d05_*.log` |
| core 单测 17（15/17 中间态→最终 17/17） | `test-logs/run-core-194808.log`（中间）、`run-full-195008.log`（最终） |
| 首次全量（A-08 旧断言 + core 并发） | `test-logs/run-full-194220.log`；`test-logs/acceptance/testh-full-194220/cases/` |
| 认证只读探测（Structure-1，最新） | `test-logs/acceptance/auth/auth-probe-20261229-114105.log` |
| 历史 pushprobe（save-sync-mod，仅历史） | `test-logs/acceptance/auth/auth-probe-20261229-110439.log` |
| 编译日志（失败→修复→GREEN） | `test-logs/compile-192108.log`、`compile-192216.log`、`compile-192242.log`、`compile-final-194214.log` |
| 最终机器可读结果 | `build/test-results/test/TEST-*.xml`（clean build 会重建；日志表见 §1） |
| 测试计划与脚本 | `docs/TEST-PLAN.md`、`scripts/acceptance/auth-probe.ps1`、`compare-snapshots.ps1`、`snapshot-tree.ps1` |
| 测试源码 | `src/test/java/dev/savesync/acceptance/{AcceptanceSupport,AcceptanceTestBase,ScanAllowlistAcceptanceTest,SyncStateMachineAcceptanceTest,ChunkingAcceptanceTest,ExclusionsAcceptanceTest,StandaloneAcceptanceRunner}.java` |

## 9. 交接备注

- test-h 于 19:22 接手 task-5（原 test-dev 停止）；仅修改 `src/test/java/dev/savesync/acceptance/**`、`docs/TEST-REPORT.md`、`test-logs/**`；**未改任何生产代码**（`src/main/**` 的 D-05/PushBatcher/GitClient/ManagedExcludes 修复均为 core-h 完成）。
- `StandaloneAcceptanceRunner` 保留为无 Gradle 的兜底运行器（依赖 builder-h 已加入的 `testImplementation 'org.junit.platform:junit-platform-launcher'`）；本轮全部结果由 Gradle `test` 产生。
- 最终全量由 test-h 独占执行（19:50–19:54，期间无其他 javac/test 进程）；之后停止跑 test，由 builder-h 执行 `gradle clean build` 收尾。`clean` 会清空 `build/test-results`，持久证据以 `test-logs/` 为准。
