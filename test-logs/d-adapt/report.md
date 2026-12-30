# D 原存档适配报告

**当前状态：阶段 1（只读备份）✅、阶段 2（D GO：复制 E `.git`+`.gitignore` → D 联机、装 jar、静默放 token）✅、阶段 3（归档重开收尾：D 联机 ff 至 main `384914aa…`，并把正式实例 jar 更新为最终 `ACD654C0…` / 527,719 B，旧 C88 jar 备份）✅ 全部完成（2026-12-30 18:22–21:38 +08:00）；D 存档原始 4294 文件一字节未改（全量 SHA-256=`59a93b3d…`=备份），未启动正式游戏。** 阶段 2 见 **§5**；阶段 3 见 **§6**。

- 初版生成：2026-12-30 18:19（UTC+8）/ `2026-12-30T10:19Z`；D GO 阶段追加：18:24（`10:24Z`）；归档重开/最终 jar 阶段追加：21:38（`13:38Z`）
- 执行人：seeder-h
- 正式实例：`D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268`
- D 原存档：`D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机`
- 备份：`D:\save-sync-backup-20261230\联机`（D 盘根级独立目录，**不在 saves 内**，不会被扫描成存档）
- 日志/证据：`E:\JavaProjects\save-sync-mod\test-logs\d-adapt\`

---

## 1. 阶段 1：只读备份（已完成）

### 1.1 操作

仅**读取** D 原存档，用 robocopy 完整复制到 D 盘备份根；未向 D 原存档或正式实例写任何文件：

```powershell
robocopy 'D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机' `
         'D:\save-sync-backup-20261230\联机' `
         /E /COPY:DAT /DCOPY:DAT /R:2 /W:2 /MT:8 /NP /NFL /NDL /BYTES /LOG:test-logs\d-adapt\robocopy-backup.log
```

- 开始 `2026-12-30T10:17:57Z`（18:17:57 +08:00） → 结束 `2026-12-30T10:18:02Z`（18:18:02），**robocopy 耗时 4.7 s**（Times 统计 0:00:04）。
- robocopy 退出码 **1**（0–7 均为成功；1 = 有文件被复制）；`/COPY:DAT /DCOPY:DAT` 保留数据/属性/时间戳；**无 `/MIR`、无 `/PURGE`、无 `/MOV`**（纯复制，不删源/不删目标外内容）；目标事先不存在（脚本拒绝覆盖已存在目标）。
- robocopy 汇总（`robocopy-backup.log`）：Dirs 261/261 copied，Files **4294/4294 copied**，Bytes **3,079,692,805 / 3,079,692,805**，Skipped 0，Mismatch 0，**FAILED 0**，Extras 0；Speed 749,681,792 B/s（~715 MiB/s）。

### 1.2 备份校验（全量，不是抽样）

- 导入前快照口径：对**源与备份两棵树**逐文件重算 **SHA-256**，并把 `F<TAB>bytes<TAB>sha256<TAB>relpath` / `D<TAB>0<TAB>-<TAB>relpath` 按 ordinal 排序生成 manifest，再对 manifest 求整棵树的根摘要。
- `backup-verify.json`（`VerifiedAtUtc=2026-12-30T10:18:33Z`，全量哈希耗时 11.0 s）：

| 项 | 源（D 原存档） | 备份（D:\save-sync-backup-20261230\联机） |
|---|---:|---:|
| 文件数 | 4294 | **4294** |
| 目录数（不含根） | 260 | **260** |
| 总字节 | 3,079,692,805（2,937.02 MiB） | **3,079,692,805** |
| 排序 manifest 的 SHA-256 | `59a93b3dcddb2d6a27354e849b856a507cdb8dc164cc24f09dcf4928771b38ba` | **`59a93b3dcddb2d6a27354e849b856a507cdb8dc164cc24f09dcf4928771b38ba`** |

- `OnlyInSource=0`、`OnlyInBackup=0`、`ManifestIdentical=true`、`MtimeDiffCount=0`（4294 个文件 mtime 全部一致）。
- 即：**备份与 D 原存档逐文件内容、大小、相对路径、mtime 完全相同**；没有遗漏，也没有多出文件。
- 文件位置：
  - `E:\JavaProjects\save-sync-mod\test-logs\d-adapt\manifest-source.tsv` / `manifest-backup.tsv`（各 4294 F + 260 D 行，454,461 B）
  - `D:\save-sync-backup-20261230\backup-manifest.tsv`（= backup manifest 副本，**放在 `联机` 目录之外**，不污染备份树）
  - `D:\save-sync-backup-20261230\backup-manifest.sha256`（根摘要）
  - `E:\...\test-logs\d-adapt\backup-verify.json`、`backup-robocopy-state.json`、`robocopy-backup.log`
- 备份树本身严格为 4294 文件 / 260 目录 / 3,079,692,805 B；备份根目录只有 `联机`、`backup-manifest.tsv`、`backup-manifest.sha256` 三项。
- 备份前后再次只读点数 D 原存档：4294 文件 / 3,079,692,805 B；无 `.git`/`.gitignore` 等新增项（快照前后一致）。

### 1.3 D/E 空间

| 时点 | D free | E free |
|---|---:|---:|
| 备份前（18:17:41） | 32,577.8 MiB（31.81 GiB） | 852.1 MiB（0.83 GiB） |
| 备份后（18:18:02） | **29,637.9 MiB（28.94 GiB）**，本次消耗 2,940 MiB | 851.8 MiB（未变） |
| 全量校验后（18:19:11） | 29,637.3 MiB | 850.0 MiB |

- **备份放 D，不占 E**：E 上只新增 `test-logs/d-adapt/` 小文本（合计约 1.4 MB：两份 manifest 各 454 KB + 日志/JSON）；E 空余约 **850 MiB**。
- **E 空间结论：足够。** 后续 `D GO` 阶段的操作不会在 E 上新增 GB 级数据：复制 E 的 `.git` 是**读 E、写 D**（约 2.08 GiB → D）；token/jar/日志仅 KB–MB 级；D 侧当前 free 约 29.0 GiB，足以容纳 `.git` 2.08 GiB + 余量。E 现有 ~850 MiB 只用于日志与临时小文件，无需在 E 上再复制存档。
- D 原存档本身未变；备份也没有放在 `saves` 下（`D:\save-sync-backup-20261230\` 为 D 根独立目录）。

---

## 2. 只读预检与 D GO 就绪情况（未写入）

### 2.1 D 原存档 == E 副本基线（强证据）

- 对 E 工作树中**除 `.git/` 与 `.gitignore` 外的原始 4294 文件/260 目录**重算同样口径 manifest（`backup-vs-ecopy.json`，`CheckedAtUtc=2026-12-30T10:19:11Z`）：
  - E 原始文件 4294 / 目录 260 / manifest 摘要 **`59a93b3d…1b38ba`** = D 备份 manifest 摘要 = D 原存档 manifest 摘要；
  - `Match=true`、`OnlyInE=0`、`OnlyInBackup=0`、`EOriginalsMtimeDiffVsBackup=0`。
- 结论：**D 原存档与 E 副本导入前的 4294 个原始文件逐字节一致**；E 的 `.git`（HEAD `4678a4d…`，树 = 这 4294 文件中的 4230 个候选 + `.gitignore`）复制到 D 联机后，D 端 `git status` 应为 clean（D 的 64 个受管排除文件由 `.gitignore`/`.git/info/exclude` 忽略、不入库），且 `HEAD` 树与 D 原文件一致。这使「复制 E 的 `.git`+`.gitignore`」方案在数据层面可行（待 D GO 后实测确认）。

### 2.2 正式实例只读清点（18:18–18:19，未写入）

- `mods\`：**245 个 jar**；按名称/递归搜索整个实例（`*savesync*`/`*save-sync*`）：**0 个匹配** → **无旧 savesync jar、无旧 savesync 配置/token/目录**；无需备份旧 jar。
- `config\`：无 `savesync-token.txt`、无 savesync 相关文件；TOML 配置将由模组首次启动自动生成（按 lead 要求**不预置**）。
- `saves\` 下 6 个存档目录：`J-16航发改造`、`t1`、`新的世界`、`正常世界测试1`、**`联机`**、`飞行`；本次仅针对 `联机`。
- 实例根：无旧 `savesync*`；有 `backups\` 等原有目录（未动）。
- 候选 jar：`E:\JavaProjects\save-sync-mod\build\libs\savesync-0.1.0.jar`，**392,151 B**，SHA-256 = `c88f1ec68a75c40c91effd8ea46330f104f92e1bcd9c2168e73cc17101531094`（小写）——**与 lead 给定最终 digest `C88F1EC6…531094` 完全一致**。
- Token 源：`E:\save-sync-mod-secrets\github-token.txt`（93 B，未读取内容）；目标 `config\savesync-token.txt` 不存在。按 mod 实际约定（`docs/ARCHITECTURE.md` / `TokenProvider`）：专用文件为 `<gameDir>/config/savesync-token.txt`（UTF-8 trim、单行），与 lead 指示一致；默认 allowlist 为 `https://github.com/Mr-J-D-J/Structure-1.git`。
- E 副本：`HEAD=4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`、`status` clean、`.git` 约 2083 MiB、工作树原始 4294 文件与 D 一致；E 仍保留可复制状态。
- 当前无正式游戏实例启动（只有构建/测试相关 java 进程，未对正式实例操作）。

---

## 3. 阶段 2：D GO 后的执行清单（**尚未执行**，等待 lead 明确 `D GO`）

> 红线：不启动正式游戏、不写 D 存档内容文件（仅新增 Git 元数据 `.git/`、`.gitignore`；`git checkout/reset` 不执行——若校验发现差异立即停止上报）。token 只做静默 `Copy-Item`，不读取/不打印/不写日志。

1. **再次确认 D 原存档与备份一致**（`git` 复制前；若发现不一致停）。建议先记 `report` 追加一行时间戳。
2. **复制 E `.git` + `.gitignore` 到 D 联机**（robocopy `/E /COPY:DAT`，读 E 写 D；只增 `.git`/`.gitignore`；不碰其他文件）：
   - `robocopy E:\save-sync-save-copy\联机\.git <D联机>\.git /E /COPY:DAT /R:2 /W:2 /MT:8 /NP /NFL /NDL /BYTES /LOG:...`
   - `copy E:\save-sync-save-copy\联机\.gitignore <D联机>\.gitignore`（178 B）
   - 注意：**不要复制 E 的 `.git/savesync-seed/batch-*.paths` 之外的多余内容**（可一并保留，无碍；也可只保留标准 `.git`）。
3. **D 端校验**（只读）：
   - `git -C <D联机> status --porcelain=v1` → 期望 0 条（clean）；
   - `git rev-parse HEAD` = `4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`；
   - `git ls-remote origin refs/heads/main` = `4678a4d…`（可能不发网络；以本地已存 `refs/remotes/origin/main` 与远端 ls-remote 核对）；
   - `git diff --stat`/`git diff --quiet` 空；`git ls-files` 4231；工作树 4294 文件逐字节 vs 备份 manifest（复用 `backup-manifest.tsv` 的 sha256，快速校验原始文件未被改动）；确认仅新增 `.git/` 与 `.gitignore`；
   - `git config --local --list` 确认 remote 无 token、`user.name=SaveSync`、`core.autocrlf=false`、`gc.auto=0` 等随 `.git/config` 生效；
   - 若 `status` 非空/不一致：**立即停**，不改 D 原文件，报告 lead。
4. **安装最终 jar 到正式实例 `mods\`**：复制 `build\libs\savesync-0.1.0.jar` → `<实例>\mods\savesync-0.1.0.jar`（`Copy-Item`），回读 SHA-256 必须 = `c88f1ec6…531094`、392,151 B；确认 `mods\` 无旧 savesync jar（已确认 0 个；如发现则先移到 `D:\save-sync-backup-20261230\instance-pre-adapt\mods\` 再装）。不预置 TOML（首次启动由 mod 生成默认 allowlist=Structure-1）。
5. **Token 静默复制**：`Copy-Item E:\save-sync-mod-secrets\github-token.txt <实例>\config\savesync-token.txt`；只用 Copy-Item，**不读取/不 Get-Content/不打印/不进日志/不进 argv**；复制后仅比较长度（93 B）或哈希是否一致（不显示内容）；确认 `config\savesync-token.txt` 不在任何存档根内、不在 Git 工作树内（config 在实例根，OK）。E 原 token 保留不动。
6. **不启动正式游戏**；不运行任何写 D 存档的 git 命令（`checkout/reset/clean/commit/push` 均不执行）；只读校验。
7. 追加本报告：阶段 2 实际耗时、复制字节、D 端 `status/HEAD/ls-remote`、jar SHA、token 长度、最终 E/D 空余、是否有任何旧文件被替换；更新任务状态，报告 lead。

### 回滚（阶段 2 若失败）

- 复制 `.git`/`.gitignore` 后若 D 端校验失败：仅删除 D 联机中**新增**的 `.git` 与 `.gitignore`（原 4294 文件从未被 git checkout/reset，保持原样；与备份哈希核对）；jar 删除即可（原无旧 jar）；token 文件删除即可（原不存在）。
- 备份 `D:\save-sync-backup-20261230\联机` + manifest 永久保留（不删）。
- 不启动游戏的前提下，D 存档内容保持 4294 文件 / 3,079,692,805 B 原字节。

---

## 4. 证据清单（当前）

| 文件 | 内容 |
|---|---|
| `test-logs/d-adapt/robocopy-backup.log` | robocopy 原始日志（汇总 4294/4294 files、0 failed） |
| `test-logs/d-adapt/backup-robocopy-state.json` | 起止 UTC/本地、退出码、耗时、D/E free |
| `test-logs/d-adapt/backup-verify.json` | 源/备份 全量 SHA-256 校验、manifest 摘要、计数 |
| `test-logs/d-adapt/backup-vs-ecopy.json` | E 原始 4294 文件 == D 备份 == D 原存档 的 manifest 对比 |
| `test-logs/d-adapt/manifest-source.tsv` / `manifest-backup.tsv` | 4294 F + 260 D 的 size+SHA-256 清单 |
| `D:\save-sync-backup-20261230\联机` | 完整备份（4294 文件 / 3,079,692,805 B；与 D 原存档逐文件哈希一致） |
| `D:\save-sync-backup-20261230\backup-manifest.tsv` / `.sha256` | 备份根外的 manifest 与根摘要 |

**阶段 1 结束时状态：待 lead 的 `D GO`（随后已收到并完成，见 §5）。**

---

## 5. 阶段 2 执行记录（D GO 后，2026-12-30 18:22:07–18:23:49 +08:00）

> D GO 已收到；严格按 §3 执行。**未启动正式游戏；未执行 `git checkout/reset/clean/commit/push`；未修改 D 存档内容文件（原 4294 文件全量哈希前后一致）。** 只新增了：D 联机 `.git/`、`.gitignore`；正式实例 `mods\savesync-0.1.0.jar`、`config\savesync-token.txt`。

### 5.1 ① 复核 D 原存档 vs 备份（18:22:07，只读）

- 全量重算 D 原存档 manifest：**4294 文件 / 260 目录 / 3,079,692,805 B**，根摘要 `59a93b3dcddb2d6a27354e849b856a507cdb8dc164cc24f09dcf4928771b38ba` = 备份 manifest 摘要；行级 `Compare-Object` **完全一致**；源中无 `.git`/`.gitignore`。
- E 副本可复制状态：`.git` **1613 文件 / 2,184,137,124 B（2083 MiB）**，无 `index.lock`/`gc.pid`；`.gitignore` 178 B、SHA-256 `a6e4e307509675efe1fa6690c3b4fc512cc5cfd687d464ef98cc76cd3e450ef6`；`HEAD=4678a4d…`、`status` 0 条。
- 正式实例：`mods\` 245 jar、savesync 相关 **0**；`config\savesync-token.txt` 不存在；config 中 savesync 文件 0；jar = 392,151 B / `c88f1ec6…531094` 匹配；token 源 93 B。D free 29,637.7 MiB，E free 842.3 MiB。

### 5.2 ② 复制 E `.git` + `.gitignore` → D 联机（18:22:23–18:22:26 UTC）

```powershell
robocopy 'E:\save-sync-save-copy\联机\.git' '<D联机>\.git' /E /COPY:DAT /DCOPY:DAT /XJ /R:2 /W:2 /MT:8 /NP /NFL /NDL /BYTES /LOG:test-logs\d-adapt\robocopy-git-copy.log
Copy-Item 'E:\save-sync-save-copy\联机\.gitignore' '<D联机>\.gitignore'
```

| 项 | 结果 |
|---|---|
| robocopy `.git` | exit **1**（成功）；**1613/1613 files**、**2,184,137,124 / 2,184,137,124 bytes**、Skipped 0、Mismatch 0、**FAILED 0**；耗时 **2.652 s**（~939 MB/s） |
| D `.git` 复核 | 1613 文件 / 2,184,137,124 B，与 E `.git` 文件数/字节完全相等 |
| `.gitignore` | 复制成功（178 B；SHA-256 与 E 一致 `a6e4e307…50ef6`）；只有 `.gitignore` 被复制到工作树根 |
| D 联机新增 dot 项 | `.git`（DIR）、`.gitignore`（178 B） |
| 空间 | D free 29,637.7 → **27,548 MiB**（约 -2,090 MiB，即 `.git` 体积）；E free **842.3 → 842.3 MiB（未变，读 E 写 D）** |
| 复制总耗时 | `.git` 2.652 s + `.gitignore` ~0.01 s = **2.66 s**（`dgo-copy-state.json`） |

### 5.3 ③ D 仓库校验（18:22:2x，只读；`dgo-verify.json`）

| 检查 | 结果 |
|---|---|
| `git status --porcelain=v1` / `--short` | **0 条 / 空** |
| `git diff --quiet` / `git diff --cached --quiet` | exit 0 / exit 0 |
| `git rev-parse HEAD` / `symbolic-ref --short HEAD` | `4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`（= E HEAD）/ `main` |
| `git rev-parse HEAD^{tree}` | 与 E 的树 ID 相等（同一对象库，本地验证） |
| `git fsck --no-dangling --no-progress`（全量对象校验） | **exit 0，输出为空**（无 dangling/损坏） |
| `git ls-files` | **4231** |
| `git ls-tree -r -l HEAD` | **4231 files / 2,190,312,624 B**；最大 blob **16,977,920 B**（`region/r.4.-8.mca`） |
| 禁传路径扫描（index/tree，规则同 §verify） | **0 条**（`voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`、`.git`） |
| 工作树原始文件 vs 备份 manifest（全量 SHA-256） | **4294 文件 / 260 目录**，根摘要 **`59a93b3d…1b38ba`** = 备份；`WorktreeEqualsBackup=true`；mtime 结构一致；`OnlyIn*`=0 |
| `.git/` 之外新增项 | 仅 `.gitignore`（`.git/` 除外）；无其他新增/缺失 |
| `remote.origin.url` | `https://github.com/Mr-J-D-J/Structure-1.git`（无 `@`/token）；`.git/config` 中 token/base64 命中 **0** |
| `git ls-remote origin refs/heads/main`（公开、无 token） | `4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`（exit 0），**= 本地 HEAD** |
| local config | `user.name=SaveSync`、`user.email=savesync@localhost`、`core.autocrlf=false`、`core.quotepath=false`、`core.longpaths=true`、`gc.auto=0` |
| `.git` 体积 / count-objects | 1613 文件 / **2083 MiB**；`count: 1582; size: 2.03 GiB; in-pack: 0` |
| 空间 | D free **27,549.5 MiB**；E free **842.3 MiB** |

> `.git/savesync-seed/batch-*.paths`（6 个极小文件）随 `.git` 一并复制；位于 `.git` 内部、不跟踪、不影响状态；`info/exclude` 随 `.git` 一起生效（本地专属）。

### 5.4 ④ 安装最终 jar（18:23:30–18:23:31 UTC）

- 安装前重查：`mods\` **245 jar**、savesync 相关 **0**（无旧 jar，因此**无需备份旧 jar**；未创建备份目录）。
- 复制：`build\libs\savesync-0.1.0.jar` → `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\mods\savesync-0.1.0.jar`（0.004 s）。
- 回读校验：**392,151 B**；SHA-256 = **`c88f1ec68a75c40c91effd8ea46330f104f92e1bcd9c2168e73cc17101531094`**（= lead 给定 `C88F1EC6…531094`）。
- 安装后 `mods\`：**246 个 jar**，savesync 相关 **1 个**：`savesync-0.1.0.jar`。其他 245 个 jar 未动。

### 5.5 ⑤ 静默复制 token + 不预置 TOML（18:23:31 UTC）

- `Copy-Item E:\save-sync-mod-secrets\github-token.txt → <实例>\config\savesync-token.txt`，**未读取/未打印内容、未写日志、未进 argv**。
- 校验（仅长度/存在/哈希相等布尔）：目标存在；源 93 B、目标 **93 B**；源与目标 SHA-256 相等 = **True**（未输出哈希值）；复制耗时 0.001 s。
- 位置安全：`config\` 在实例根（不在任何存档根内）；`saves\` 树下 `savesync-token.txt` 计数 **0**；D 联机 `.git` 下含 `*token*` 文件名 **0**。
- `config\` 中 savesync 相关条目：**仅 `savesync-token.txt`**；未预置 `savesync*.toml`/json（计数 0）→ 首次正常启动由模组自动生成默认配置（默认 allowlist = `https://github.com/Mr-J-D-J/Structure-1.git`）。
- E 源 token 保留不动；E 源未被修改。

### 5.6 ⑥ 边界确认与最终状态（18:23:49 UTC 复核；`dgo-final-check.json`）

- **未启动正式游戏**；未运行 `git checkout/reset/clean/commit/push`；未写 D 存档内容文件。
- D 原始 4294 文件 / 260 目录再次全量 SHA-256：根摘要 `59a93b3d…1b38ba`，`equalsBackup=true`；`git status` 0 条；`HEAD=4678a4d…`。
- 备份仍完整：`D:\save-sync-backup-20261230\联机` 4294 文件 / 3,079,692,805 B（未动）。
- D 联机当前：原 4294 文件 + `.gitignore` + `.git/` = 全目录 **5908 文件 / 5,263,830,107 B**（含 `.git` 1613 个对象/元数据文件）；原始 4294 文件内容未变。
- `mods\` 246 jar（`savesync-0.1.0.jar` = 392,151 B / C88F1EC6…）；`config\` 仅新增 `savesync-token.txt`（93 B）。
- 空间：**D free 27,549.1 MiB（~26.9 GiB）；E free 842.3 MiB**（E 未新增大型数据）。
- 异常/偏差：**无**；所有断言通过。回滚锚点：备份 + manifest + 本报告；如需撤销阶段 2，仅删除新增的 `<D联机>\.git`、`<D联机>\.gitignore`、`mods\savesync-0.1.0.jar`、`config\savesync-token.txt`（原 4294 文件从未被 git 改写，哈希已验）。

### 5.7 阶段 2 证据文件

`test-logs/d-adapt/{robocopy-git-copy.log, dgo-copy-state.json, dgo-verify.json, dgo-install.json, dgo-final-check.json}` + 本报告 §5。  
（未生成含 token 的日志；`dgo-*` 仅记录路径/长度/布尔值/哈希摘要。）

**D 适配阶段 2 完成。** 后续由正常首次启动生成默认 TOML 并实测同步（本任务未启动游戏）。

---

## 6. 阶段 3（归档重开收尾，2026-12-30 21:38 +08:00 / `13:38Z`）：jar 更新为 `ACD654C0…` + D 联机同步至 `384914aa…`

> 背景：D 联机在 20:54–21:12 已随 Structure-1 main 三次 ff：`4678a4d` → `1908cc8` → `b3e7d01` → **`384914aa`**（仅新增/更新 `.github/workflows/savesync-archive.yml` 与 `savesync-archive-seq.txt`；详见 `test-logs/archive-reopen/platform/report.md`）。本阶段只做「最终 jar 更新 + 复核」；**不启动游戏、不写 D 存档内容、不预置 TOML**。

### 6.1 最终 jar 更新（21:38:37–21:38:39）
- 源：`E:\JavaProjects\save-sync-mod\build\libs\savesync-0.1.0.jar`，**527,719 B**，SHA-256 **`acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`**（= lead 给定 `ACD654C0…`；mtime 21:27:18）→ 已核对一致。
- D 原 jar（旧）：`mods\savesync-0.1.0.jar` 392,151 B / SHA-256 `c88f1ec6…531094`（旧 `C88F1EC6` 归档前 jar）。
- **旧 jar 备份**：`D:\save-sync-backup-20261230\instance-pre-adapt\mods\savesync-0.1.0.jar.old-c88f1ec6.bak`（392,151 B，SHA 与旧 jar 相同；位于 D 备份根、不在 saves/实例内）。
- 安装：`Copy-Item` 覆盖 → `D:\…\1.21.1-NeoForge_21.1.268\mods\savesync-0.1.0.jar`，回读 **527,719 B / SHA-256 `acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`**（匹配；复制 0.002 s）。
- `mods\`：**246 → 246 个 jar**，savesync 相关仅 `savesync-0.1.0.jar` 1 个（527,719 B，mtime 21:27:18）；其他 245 个 jar 未动。

### 6.2 D 正式存档 / 配置复核（21:38:37 起）
| 检查 | 结果 |
|---|---|
| `git -C D联机 rev-parse HEAD` | **`384914aa02bd0093fc212f02fdcf97568ac7d24e`** |
| `git status --porcelain=v1` | **0 条（clean）** |
| `refs/remotes/origin/main` | `384914aa…`（= main） |
| `.github/workflows/savesync-archive.yml` | 存在；**49,120 B / sha256 `a8e74d6d334106b79c1ff2a9057fa14687bf0dbed852d1b8603d584b9c4b09ee`**（v3 最终版） |
| `savesync-archive-seq.txt` | 存在；2 B；hex `30-0A`（`0\n`） |
| `.gitignore` | 存在（178 B 受管块，早前 D 适配新增） |
| D 原始 4294 文件/260 目录全量 SHA-256 | `59a93b3dcddb2d6a27354e849b856a507cdb8dc164cc24f09dcf4928771b38ba` = 备份 manifest（`Compare-Object` 全等） |
| D 非 `.git` 工作树 | 4297 files / 3,079,742,105 B = 原 4294 + `.gitignore` + workflow 49,120 + seq 2 |
| `config\` savesync 相关 | **仅 `savesync-token.txt`（93 B，mtime 19:00:53，未读取内容）**；**无 `savesync*.toml`/json（未预置）** |
| 正式实例 java/javaw 进程 | 0（未启动游戏） |
| D 备份 `联机` | 4294 / 3,079,692,805 B（未动）；bundle `Structure-1-pre-archive-20261230.bundle` 1,813,148,048 B / `187fc45d…`（未动） |
| E 副本 | HEAD=`384914aa…`、clean |
| 空间 | E free **791.1 MiB**；D free **25,650.2 MiB** |

### 6.3 阶段 3 证据
- `test-logs/d-adapt/final-jar-update.json`（源/旧/新 jar SHA+字节、旧 jar 备份路径、mods 计数、D HEAD/status、D 原始 4294 digest、workflow/seq、token 字节、无 toml、无 java 进程、空间）。
- 归档重开仓库侧（main `384914aa`、workflow v3、archive-e2e 创建/归档/清理）见 `test-logs/archive-reopen/platform/report.md`。

**阶段 3 完成：正式实例 jar = `ACD654C0…`（527,719 B），旧 C88 jar 已备份；D 联机 clean@`384914aa`（workflow v3 + seq 0）、原 4294 文件哈希=备份；token 保持 93 B、无 TOML、未启动游戏。D 正式实例现已与冻结的 main/workflow/jar 对齐，可交给用户首次启动（自动生成默认 TOML：默认 allowlist=Structure-1）。**
