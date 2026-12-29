# SaveSync 用户手册（USER-GUIDE）

> 面向玩家与服主/群主的使用指南。配置键的权威定义见 [SaveSyncConfig.java](../src/main/java/dev/savesync/mod/SaveSyncConfig.java) 与 [README.zh-CN.md](../README.zh-CN.md#配置)；部署/导入/D 盘适配见 [DEPLOYMENT.md](DEPLOYMENT.md)；安全与 token 见 [SECURITY.md](SECURITY.md)。
>
> 适用版本：SaveSync `0.1.0`、Minecraft `1.21.1`、NeoForge `21.1.268`、Java `21`。最后更新：2026-12-29 19:50 +08:00。

## 目录

1. [先读这三件事](#先读这三件事)
2. [术语与你的存档在哪](#术语与你的存档在哪)
3. [安装后的检查清单](#安装后的检查清单)
4. [界面导览](#界面导览)
5. [打开受管世界：门禁流程](#打开受管世界门禁流程)
6. [门禁确认界面的三种选择](#门禁确认界面的三种选择)
7. [第一次同步：完整走一遍](#第一次同步完整走一遍)
8. [首次在新设备上拿到存档](#首次在新设备上拿到存档)
9. [两台设备轮流玩](#两台设备轮流玩)
10. [遇到这些状态怎么办](#遇到这些状态怎么办)
11. [命令速查与示例](#命令速查与示例)
12. [常用配置调整](#常用配置调整)
13. [日志：怎么确认成功/失败](#日志怎么确认成功失败)
14. [断网、锁屏、强退与超时](#断网锁屏强退与超时)
15. [FAQ](#faq)

---

## 先读这三件事

1. **存档仓 `Structure-1` 是公开的**（所有者明确要求）。世界内容对任何能访问该仓库的人可见，Git 历史里的旧版本也可能被看到；不要把现实隐私或敏感信息带进这个世界。GitHub 对单文件（>100 MiB 拒绝）、单次 push（>2 GB 拒绝）和仓库体积（建议 <1 GB、强烈建议 <5 GB、不宜超 10 GB）有约束。详见 [SECURITY.md](SECURITY.md#公开存档仓可见性隐私与-github-限制)。
2. **同一时间只让一个人写。** 模组没有远端分布式锁：开始前在群里说一声并先同步、玩完**正常退出世界并等自动推送成功**再把存档交给下一个人。两人同时写会造成 `DIVERGED`（分叉），模组只报错、不自动合并。
3. **模组不会替你做 `git init`，也不会自动接管没有 `.git` 的存档。** 只有「有 `.git` 且 `origin` 命中 `managedRemotes`（默认 `https://github.com/Mr-J-D-J/Structure-1.git`）」的存档才是受管。其他存档只在列表里展示，绝不修改。

---

## 术语与你的存档在哪

| 术语 | 含义 |
| --- | --- |
| 游戏目录 / `gameDir` | 当前实例的根目录（PCL 版本隔离时是 `…\.minecraft\versions\<版本名>\`），下面有 `saves/`、`mods/`、`config/`、`logs/` |
| 受管存档 | 有 `.git`，且 `origin` 的 **fetch 与 push URL 都命中** `managedRemotes`，不在 `pushBlockedRemotes`，也不是 known-public 的模组源码仓 |
| 未受管 / 未接管 | 有 `.git` 但 remote 不匹配（未受管），或没有 `.git`（未接管）；**只展示不修改** |
| known-public | 仅指模组源码仓 `Mr-J-D-J/save-sync-mod`（默认禁写）；`Structure-1` 不在其中 |
| 门禁 | 打开受管世界时先弹出的 `SaveSync · 同步存档` 界面（同步中 / 确认 / 错误三阶段） |
| 门禁放行 | 门禁确认可安全进入后记录「当前受管存档」并打开世界；世界打开期间禁止 Git 写 |
| `autoPush` | 退出世界、集成服务器完全停止后自动提交并推送 |
| 兜底/补推 | 上次 push 失败留下的本地提交，用 `/savesync retry`、重新打开存档或重启游戏时补推 |

本机（开发/验证环境，2026-12-29）涉及的位置：

| 位置 | 是什么 | 状态 |
| --- | --- | --- |
| `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test` | 实机验证用 `-test` 实例（`saves/SyncE2E`、`PlainWorld`、`OtherRemoteWorld` 等测试世界；本地 bare remote，**不是** Structure-1） | 用于 E2E；不动正式实例 |
| `E:\save-sync-save-copy\联机` | E 盘实验存档副本；已初始化为 Git 仓并完成首次导入（`Structure-1` 的 `main` 来自它） | 已完成导入，与远端 `main = 4678a4d` 一致 |
| `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机` | **D 盘原始存档（正式）** | **尚未适配**；待用户最终确认后按 [DEPLOYMENT.md](DEPLOYMENT.md) 执行，当前不要动 |
| `E:\save-sync-mod-secrets\github-token.txt` | 开发/验收脚本用的 token 文件（93 B） | 仅脚本静默读取；**不是**模组默认路径，绝不入 Git/日志/文档 |

> 普通玩家不需要关心开发路径：只需要「游戏目录 + 已受管的存档 + 模组 JAR + token」。

---

## 安装后的检查清单

做完 [README 安装步骤](../README.zh-CN.md#环境要求与安装) 后，逐项确认：

- [ ] `mods/` 里有 `savesync-0.1.0.jar`；`logs/latest.log` 里能看到 `SaveSync loading (modId=savesync, dist=CLIENT)`（或 `SaveSync 0.1.0 (savesync)`）。
- [ ] `<游戏目录>/config/savesync-common.toml` 已生成；`[general] enabled = true`、`autoPull = true`、`autoPush = true`。
- [ ] `<游戏目录>/config/savesync-token.txt` 存在（或已设置环境变量 `SAVESYNC_GITHUB_TOKEN`），内容是**仅 Structure-1 的** fine-grained token：只拉取用 `Contents: Read-only`，要推送用 `Contents: Read and write`。文件不在 `saves/` 下；不纳入任何 Git 仓库。**注意：模组运行时对 HTTPS 的 fetch/push 都要求 token，公开仓也不例外。**
- [ ] 游戏进程能执行 `git --version`（`PATH` 里有 Git 2.x）。
- [ ] 存档目录有 `.git`；`git -C "<存档目录>" remote -v` 的 fetch 与 push URL 都是 `https://github.com/Mr-J-D-J/Structure-1.git`（默认白名单）。
- [ ] 启动后 `logs/savesync.log` 有 `启动扫描完成：共 N 个存档：受管 …`，其中目标存档计入受管；或世界内 `/savesync list` 显示「受管」。
- [ ] 标题界面左下角出现「SaveSync 存档同步」按钮。

如果标题界面没有按钮：先看 `logs/latest.log` 是否加载了模组，再看 `enabled` 与 `ui.showTitleScreenButton`；也可在游戏内用 `/savesync config` 查生效配置。

---

## 界面导览

### 标题界面 / 暂停菜单

- **标题界面左下角「SaveSync 存档同步」**：打开存档管理界面（`SaveSyncScreen`）。
- **暂停菜单左下角「SaveSync」**：打开同一界面；世界打开时，**当前存档**的拉取/推送/重试/初始化按钮禁用，并提示先退出世界；其他存档仍可操作。
- 标题/世界列表界面初始化时后台刷新扫描缓存，让门禁在点击「玩」之前拿到最新分类。

### 存档管理界面

- 顶部统计：受管 / 未受管 / 公开·禁写 / 未接管（无 `.git`）/ 探测失败。
- 列表：序号、存档名、分类、根标签；选中行显示路径、`origin`、判定原因。
- 按钮：`拉取所选`、`推送所选`、`重试所选`、`初始化所选`、`上一页` / `下一页`、`重新扫描`、`关闭`。
- 拉取后若需确认（本地有未提交改动）：底部出现 `强制合并`（仅 `BEHIND_DIRTY` / `HISTORY_MATCH`）、`覆盖本地(危险)`（二次危险确认）、`保留本地`、`取消`。
- 状态/错误文字显示在界面下方；过长时看 `logs/savesync.log`。
- 非受管、忙碌、当前打开世界的存档：按钮禁用并显示原因。

### 同步门禁界面

| 阶段 | 标题 | 按钮 |
| --- | --- | --- |
| 同步中 | 「正在同步存档…」 | `取消并返回`（取消本次拉取，不改文件） |
| 需确认 | 「检测到本地存档有未提交改动」 | `强制合并（保留本地改动）`（CASE 4 可用；`HISTORY_MATCH` 默认不弹确认、直接 warning 进入）、`覆盖本地（丢弃未提交改动，危险）`、`保留本地并进入（不拉取，退出后再同步）`、`取消并返回存档列表`（按状态显示可用项；`UP_TO_DATE_DIRTY` 没有强制合并） |
| 错误/阻塞 | 「无法安全同步此存档」 | `重试同步`、`返回存档列表`；仅分叉或 fetch/认证阶段错误时额外有 `仍要进入（不同步，不推荐；本次不自动推送）` |

- 门禁只出现在**世界尚未打开**时；Esc / 关闭 = 取消并返回（不改任何文件）。
- 同步过程中可随时「取消并返回」；取消后 `worldActive` 状态会复位，不会把世界留在半开状态。
- `覆盖本地` 会再弹一次危险确认：「确认覆盖本地未提交改动？」→「确认覆盖（丢弃本地改动）」。**这是不可撤销的本地改动丢弃操作**。

### 配置界面

主菜单 **Mods → SaveSync → Config**（NeoForge `ConfigurationScreen`）：中文标签 + tooltip，可修改全部 TOML 键；**不显示 token 值**，只显示来源。配置改动对**新的**同步操作生效（无需重启；进行中的操作不变）。

---

## 打开受管世界：门禁流程

1. 标题界面 →「单人游戏」→ 世界列表 → 选受管存档 →「玩」。
2. 门禁出现（`SaveSync · 同步存档`）：后台 `fetch origin <branch>`，计算本地/远端状态。
3. 结果：
   - **可进入**（`NO_OP`、`FAST_FORWARDED`、`KEPT_LOCAL`、`AHEAD_PUSHED`、`AHEAD_PENDING`、`FORCE_MERGED`、`OVERWRITTEN_LOCAL` 等）：记录当前受管存档、`worldActive=true`，放行进入世界；有 warning 时会提示（回到世界后在聊天栏看到）。
   - **需确认**（`NEEDS_CONFIRM`，即 CASE 2 或 CASE 4）：不打开世界、零改动，进确认界面，见[下一节](#门禁确认界面的三种选择)。
   - **阻塞**（`DIVERGED_REFUSED`、`ERROR`、`BUSY` 等）：不打开世界；显示标题与详情（错误码）；可重试/返回；仅特定情形可离线进入。
4. 进入世界后，世界打开期间 SaveSync **不执行任何 Git 写**；暂停菜单里对当前存档的 pull/push/retry/init 被拒绝（`/savesync status|scan|list|config` 只读可用）。
5. 退出世界（「保存并退回到标题屏幕」或正常退出游戏）→ `ServerStoppedEvent` → 自动提交与推送（仅 `autoPush=true && enabled=true`，且不是离线跳过会话）。

**未受管世界**（无 `.git` / remote 不匹配）**不会弹门禁**，直接进入，模组不执行任何同步操作。

---

## 门禁确认界面的三种选择

出现「检测到本地存档有未提交改动」时，说明本地工作区有未提交改动（上次推送失败、手动改档、或另一台设备的本地修改），而远端**可能**有新内容。SaveSync **默认绝不覆盖**，由你明确选择：

| 你的情况 | 推荐选择 | 结果 |
| --- | --- | --- |
| 本地有想保留的改动，且想合入别人新推的内容（CASE 4：本地落后 + 脏） | **强制合并（保留本地改动）** | `stash push --include-untracked` → `reset --hard origin/main` → `stash pop`。不冲突则保留你的改动并进入世界，退出后重新分片/推送；冲突则**停在错误界面**（`STASH_CONFLICT`）——你的改动在 `git stash` 里，不会被丢弃，见[冲突处理](#强制合并冲突stash_conflict) |
| 本地有想保留的改动，但远端没有新内容（CASE 2：本地=远端 + 脏），或现在不想拉取 | **保留本地并进入（不拉取）** | 不改任何文件，允许进入；退出后 `autoPush` 会把本地改动提交推送。若是 CASE 4（远端有更新），你退出时推送可能因非快进被拒，需要之后先 pull 再 push；下次打开还会提示 |
| 本地改动不再需要（例如只是测试、或已备份），想直接对齐远端 | **覆盖本地（丢弃未提交改动，危险）** | 二次确认后 `reset --hard origin/main` → `git clean -fd`（不加 `-x`，保留被忽略的原大文件/`.sync-chunks` 里被忽略的对象）→ 按远端 manifest 覆盖大文件。**本地未提交改动不可撤销地丢弃**；只在确认不再需要时选 |
| 拿不准 / 想先备份 | **取消并返回存档列表** | 零改动，回到存档列表；先备份存档目录（复制整个存档文件夹）再回来决定 |
| 分叉（`DIVERGED`）或 fetch/认证失败（`ERROR`）且暂时无法解决 | 错误界面的 **仍要进入（不同步，不推荐；本次不自动推送）** | 不拉取直接进入；本次会话标记为离线跳过，**退出后不会自动推送**（避免扩大分叉/用旧状态覆盖）；之后需手动 `/savesync push` 或修好后重试 |

**建议**：CASE 4 选「强制合并」前，先把整个存档文件夹复制一份备份（几 GB 的存档复制很快）；出现 `STASH_CONFLICT` 时不要点任何清理 stash 的操作，先看日志里的 `git stash list`。

> 选择后门禁会**重新 fetch 并重算状态**（防止你确认期间远端又变化），这是正常的。若重算后仍是脏的，会再次出现确认界面。

---

## 第一次同步：完整走一遍

前提：目标实例的存档**已受管**（例如 E 盘实验副本或以后适配好的 D 存档），已装模组、配好 token。

1. **备份**：首次启用自动同步前，建议把整个存档文件夹复制一份到别处（或压缩包）。
2. 启动游戏，等标题界面左下角出现「SaveSync 存档同步」；打开 `logs/savesync.log` 看 `启动扫描完成：… 受管 1 …`。
3. 标题界面 →「单人游戏」→ 选择存档 →「玩」。门禁出现并自动 `fetch` + 评估：
   - 首次若本地与远端一致且干净：`NO_OP` 直接进入；
   - 若本地落后且干净：`FAST_FORWARDED`（快进到远端最新）后进入；
   - 若提示本地有未提交改动：按[上一节](#门禁确认界面的三种选择)选择。
4. 进入世界后正常玩。可随时在聊天栏执行 `/savesync status` 看状态（只读）。
5. 玩完 → 暂停菜单 →「保存并退回到标题屏幕」。等几秒让集成服务器完全停止（日志出现 `Stopping server` / `All chunks are saved` 之类）。
6. 自动推送在后台进行：`logs/savesync.log` 会出现 `世界已关闭，开始后台自动提交与推送…`，成功则 `推送：成功（新提交 N 个，推送批次 1/1，…）`；本地 `HEAD` 与远端 `main` 前进到同一个新提交。
7. **确认成功**：看 `logs/savesync.log` 的 `推送：成功`，或执行（在游戏外）：
   ```powershell
   Get-Content "<游戏目录>\logs\savesync.log" -Encoding UTF8 -Tail 30
   git -C "<存档目录>" log --oneline -3
   git -C "<存档目录>" status --short
   git ls-remote https://github.com/Mr-J-D-J/Structure-1.git refs/heads/main
   ```
   本地 `HEAD` 与远端 `main` 相同、工作区干净 → 可以交给下一个人。如果 `推送：失败`，看[故障排查](#遇到这些状态怎么办)。
8. **启动时自动补推**：若上次退出时 push 失败，下次启动游戏后对 `AHEAD` 的受管存档会自动尝试补推；也可以重新打开该存档，门禁检测到 `AHEAD` 会先补推。

> 回到标题界面后聊天栏看不到消息（玩家不在世界内），**结果只在日志里**；也可以重新进入世界后 `/savesync status` 看“最近操作”。

---

## 首次在新设备上拿到存档

`Structure-1` 是公开仓，新设备可以直接用普通 Git 克隆（可匿名；这一步不经过模组）：

```powershell
# 在实例目录下（saves 的上一级）；示例存档文件夹名用「联机」，可自定
Set-Location "<游戏目录>"
git clone https://github.com/Mr-J-D-J/Structure-1.git "saves\联机"
# 核对
git -C "saves\联机" remote -v          # origin 应为 https://github.com/Mr-J-D-J/Structure-1.git（fetch 与 push 相同）
git -C "saves\联机" log --oneline -3   # 应为 Auto sync batch 1/6 … 6/6，HEAD=4678a4d…（以 SAVE-REPO-IMPORT 为准）
git -C "saves\联机" status --short     # 应为空
```

然后：

1. 把 JAR 放进该实例的 `mods/`，配置 token（**模组运行时访问 HTTPS 必须有 token**；只拉取用 `Contents: Read-only` 即可，要轮到你写就换成 `Read and write`）。
2. 启动游戏。存档 `联机` 的 `origin` 就是默认白名单里的 URL → 自动成为**受管**；`/savesync list` 应显示「受管」。
3. 打开世界：门禁自动 `fetch` 并评估（通常 `UP_TO_DATE_CLEAN` 或 `BEHIND_CLEAN` → 快进）后进入。如果仓库里有大文件 manifest（`.sync-chunks/manifests/`），门禁会先还原缺失的大文件并校验 SHA-256；`voxy/` 不在仓库里，进入世界后由 voxy 模组按需重建（首次可能较慢；这是可重建缓存，不影响存档）。
4. 如果你的设备**只打算查看/备份、不参与轮流玩**：建议把 `[general].autoPush` 设为 `false`，避免只读 token 的自动推送反复失败并留下本地提交；或者只给它只读 token 并不要在此设备退出世界后期待推送成功。要在这台设备上玩并交出存档，必须是 `Contents: Read and write` 的 token。
5. 克隆可能较慢：仓库约 2,088.84 MiB（4,231 个文件、6 个提交），GitHub 单连接速度有限；首次建议在稳定网络下进行。不要用“下载 ZIP”代替 clone——ZIP 没有 `.git`，模组不会把它当受管仓。

> 中国国内网络访问 GitHub 可能不稳定；请自行准备可用的网络/代理。`git clone` 的传输错误按普通 Git 问题处理。模组的 HTTPS 请求沿用系统网络（不读取代理配置；Git 会读取 `http.proxy` 等 Git 配置）；**代理相关行为未做专门验证**。

---

## 两台设备轮流玩

约定：**同一时间只有一个人写；开始前先同步；玩完等 push 成功再换人。** 两台设备都用默认 `managedRemotes`（Structure-1）与 `branch=main`。

**设备 A 玩完后（交给 B 前）：**

1. A 正常退出世界（「保存并退回到标题屏幕」或退出游戏）。
2. 等日志出现 `推送：成功（新提交 N 个，推送批次 x/x …）`。
3. 记下本地 `HEAD`（或看 `git log --oneline -1`）；在 A 上 `git ls-remote https://github.com/Mr-J-D-J/Structure-1.git refs/heads/main` 与本地 `HEAD` 一致；工作区 `git status --short` 为空。
4. 在群里说一句：“已经推完，HEAD 是 xxxxxxx，B 可以开了”。

**设备 B 开始前：**

1. 打开存档：门禁先 `fetch`；若 B 上次退出时与远端一致且干净 → `NO_OP`；若 B 落后（A 推了新提交）→ `FAST_FORWARDED`；若 B 本地有未提交改动 → 按[确认界面](#门禁确认界面的三种选择)处理（推荐先备份；CASE 4 选强制合并）。
2. 进入世界玩；退出后等 autoPush 成功，再通知 A。

**关键要点**

- **不要在别人玩的时候开启同一个存档**（除非你只想离线看看并接受后续需要合并）；两人同时写会 `DIVERGED`。
- **不要在同一台机器上同时跑两个实例写同一个存档目录**；两个实例同时打开同一存档本会被 Minecraft 的 `session.lock` 阻止（SaveSync 也会把 session.lock 被占用当作拒绝理由）。
- B 若只 pull 不 push（只读 token）：可以进入世界玩，但退出后 `autoPush` 会 `AUTH_FAILED`，本地提交保留；之后要换成写 token 并 `retry`。更稳妥的是只有写权限的人才开玩。
- 如果忘了先同步、两边都产生了新提交：见下面的 `DIVERGED` 处理。
- 不要在游戏运行时手工改 `.git/config`、换 remote、`git reset` 等；先退出游戏并确认没有后台推送（看日志）。

---

## 遇到这些状态怎么办

### 打开世界时

| 界面/状态 | 含义 | 你该做什么 |
| --- | --- | --- |
| 「正在同步存档…」很久 | 正在 `fetch`（大仓库/慢网；`fetchTimeoutSeconds` 默认 300 秒） | 可「取消并返回」；看 `savesync.log` 的 `[CORE] [STARTUP] fetch …`；网络/token 正常时耐心等 |
| 确认界面（CASE 2） | 本地=远端但有未提交改动 | 想保留 →「保留本地并进入」；不需要 →「覆盖本地（危险，二次确认）」；不确定 → 取消并先备份 |
| 确认界面（CASE 4） | 远端有新内容，本地也有未提交改动 | 推荐先备份 →「强制合并（保留本地改动）」；冲突会保留 stash；或「保留本地并进入」之后再处理；确认丢弃才「覆盖本地」 |
| `HISTORY_MATCH` warning | 工作区恰好等于某个旧提交，且本地落后 | 可进入；退出后 `pull --overwrite` 对齐远端，或手动处理 |
| `AHEAD_PENDING` warning | 本地有遗留提交但补推没成功（网络/token） | 进入世界不受影响；退出后会再试；修好后 `/savesync retry <存档>` 或下次启动自动补推 |
| `DIVERGED` | 本地与远端各有新提交 | 不要强行覆盖；先备份，再手工处理（见下）；或临时「仍要进入（不同步；本次不自动推送）」，之后再合并 |
| `FETCH_FAILED` / `AUTH_MISSING` / `AUTH_FAILED` / `GIT_NOT_FOUND` / `GIT_TIMEOUT` | 网络、token、git 问题，工作区未被改 | 按提示修好后「重试同步」；或「仍要进入（不同步；本次退出后不自动推送）」。其它错误码（如 `GIT_FAILED`、`STASH_*`、`RESTORE_FAILED`、`EXCLUDES_FAILED`）不提供离线进入 |
| `STASH_CONFLICT` / `RESTORE_FAILED` / `CHUNK_FAILED` / `EXCLUDES_FAILED` | 操作中途失败，不会放行进入 | 看 `savesync.log`；先备份；按日志处理（冲突见下） |

### 强制合并冲突（`STASH_CONFLICT`）

`force_merge` 的三步是 stash → reset → stash pop；如果 stash pop 冲突：

- 本地改动**完整保留在 `git stash` 里**（`stashCreated=true`，不会 `stash drop`）；工作区现在是远端版本 + 冲突标记文件（如有）；**门禁不放行**（`enterWorldAllowed=false`）。
- 处理（在游戏外、存档目录内）：
  ```powershell
  Set-Location "<存档目录>"
  git stash list                  # 看到 save-sync-auto-stash-<UTC> 一条
  git status --short              # 看冲突文件
  # 先备份整个存档目录！
  git stash pop                   # 重新应用并查看冲突
  # 手工编辑冲突文件（<<<<<<< ======= >>>>>>> 标记），或决定保留哪边
  git add <已解决的文件>; git commit -m "resolve save conflicts"
  git push origin main
  ```
- 如果不确定，**不要执行 `git stash drop` / `git stash clear` / `git reset --hard`**；把 `git stash list`、`git status` 和 `savesync.log` 发给维护者协助。也可以从备份恢复存档目录。
- 该路径未做真实客户端 GUI 自动化验证（core 验收与 harness 覆盖 stash 保留行为）。

### 分叉（`DIVERGED`）

本地和远端各有对方没有的新提交（比如两台设备都先本地提交/推送尝试，或有人没先同步就写）。SaveSync **不会**自动 reset/强推。处理原则：

1. **先备份**整个存档目录（压缩包）。
2. 在游戏外查看：
   ```powershell
   Set-Location "<存档目录>"
   git fetch origin main
   git log --oneline --graph --decorate --all -20
   git status --short
   ```
3. 选一边或合并：若远端是你想要的 → `git reset --hard origin/main`（丢弃本地提交/改动，**确认已备份**）→ `git push`（通常已一致，无需 push）；若本地是你想要的 → `git push --force-with-lease origin main`（**危险**：会覆盖远端，务必先与对方确认；模组自身绝不这样做）；或 `git rebase origin/main` / `git merge origin/main` 手工解决冲突后 push。
4. 回到游戏重开门禁确认 `NO_OP`/`FAST_FORWARDED`。
5. 模组内没有自动解决入口；也可以「仍要进入（不同步）」先不玩这个存档、等维护者处理。

> 不要用 `--force` 常规清理分叉；`--force-with-lease` 只在确认远端没有别人新提交且与对方沟通过后使用。

### 退出世界后

| 现象 | 含义 | 处理 |
| --- | --- | --- |
| 日志 `推送：失败（AUTH_FAILED…）` | token 无效/过期/只读/限仓 | 修正 token 后：重启游戏等启动补推，或重新打开该存档让门禁补推，或在别的存档里 `/savesync retry <存档名>`；本地提交保留 |
| `PUSH_FAILED` / 网络中断 | 网络问题、远端不可达、超时 | 网络恢复后同上补推；`/savesync retry <存档名>`；本地提交保留 |
| `NON_FAST_FORWARD` | 远端在你玩时前进了（别人/另一台设备推了） | 先 `/savesync pull <存档名>`（会先 fetch；脏则按提示选择策略）→ 再 `/savesync push <存档名>`；或重启后让门禁先拉再进，退出时推送 |
| 没有任何推送日志 | 被杀进程/崩溃（未触发 `ServerStoppedEvent`）；`autoPush=false`/`enabled=false`；离线跳过会话；非受管/不在快照 | 正常退出世界重试；确认配置；`/savesync status`；新克隆存档先 `/savesync scan`；手动 `/savesync push <存档名>`（在别的世界/退出后） |
| 退出游戏时卡在“保存世界”很久 | 模组 shutdown hook 最多等 20 秒，然后中断后台任务并退出；本地提交保留 | 下次启动自动补推或 `retry`；超大存档首推建议用分批脚本或预留足够时间 |

> 关于 `/savesync retry` 的位置：命令只能在**世界内**输入；对当前打开的存档执行会被拒绝。所以退出后要补推，可以：(a) 重启游戏（启动时对 `AHEAD` 自动补推）；(b) 重新打开该存档（门禁对 `AHEAD` 自动补推）；(c) 进入**另一个**世界后在聊天栏 `/savesync retry <受管存档名>`。没有打开任何世界时无法输入命令。

---

## 命令速查与示例

命令只在世界内/集成服务器可用；存档选择器可以是**名称**、`/savesync list` 的**序号**（从 1 开始）或**完整路径**；名字含空格可直接写（如 `Arnis World 1`，不要加 `--` 参数）。

```text
/savesync                                   帮助
/savesync status                            所有受管存档的状态 + 最近操作 + 扫描统计（只读、不联网）
/savesync status 联机                       指定存档状态；未受管时说明原因
/savesync list                              重新扫描并列出分类/路径/origin/原因
/savesync scan                              重新扫描，显示统计、根目录与告警
/savesync config                            生效配置 + token 来源（不显示值）+ 日志/配置路径
/savesync pull 联机                         安全拉取（脏→NEEDS_CONFIRM，零改动）
/savesync pull 联机 --merge                 强制合并（stash→reset→pop；冲突保留 stash）
/savesync pull 联机 --keep-local            保留本地，不拉取（标记 KEPT_LOCAL）
/savesync pull 联机 --overwrite             丢弃本地未提交改动并覆盖为远端（危险）
/savesync push 联机                         提交并推送（世界关闭时）
/savesync retry 联机                        只补推遗留提交；无遗留时提示用 push
/savesync init 联机                         仅受管仓：排除清理/误跟踪 untrack/未出生首推；不 git init
```

注意：

- `--merge` / `--overwrite` / `--keep-local` / `--force` **只用于 `pull`**，互斥；`--force` 在 `BEHIND_DIRTY` 上等同强制合并、在 `UP_TO_DATE_DIRTY` 上等同覆盖本地；在 `AHEAD`/`DIVERGED`/`HISTORY_MATCH` 上不产生强制动作（`HISTORY_MATCH` 显式 `--force` 也不会自动合并；要覆盖用 `--overwrite`）。
- `pull`/`push`/`retry`/`init` 省略存档时使用**当前打开世界的受管存档**；当前世界打开时对它的写操作会被拒绝。`status` 省略时列出全部受管存档。
- `/savesync retry` 不指定存档且当前没有打开世界时，会对所有受管存档尝试补推（但标题界面无法输入命令，实际主要用于“未跟踪到当前受管存档”的会话）。
- `init` 不会自动 commit/push 已有 HEAD 的清理：完成后按提示用 `/savesync push <存档>` 提交这些清理；未出生仓的 `init` 会逐批 commit+push。无 `.git` / 未受管仓 `init` 直接拒绝。

---

## 常用配置调整

完整 26 个键与默认值见 [README.zh-CN.md#配置](../README.zh-CN.md#配置)。玩家最常见的调整：

| 想做什么 | 改哪一项 | 建议值 |
| --- | --- | --- |
| 只查看/不自动推送（只读设备） | `[general].autoPush` | `false`（仍可手动 push；注意只读 token 无法 push） |
| 完全关自动流程但保留手动命令 | `[general].enabled` | `false`（同时隐藏按钮与门禁；手动 `/savesync` 仍可用） |
| 打开受管世界前不自动拉取（不推荐） | `[general].autoPull` | `false`（退出后仍 autoPush 兜底；需手动 pull） |
| 加自己的存档仓 | `[remotes].managedRemotes` | 追加其 URL（保留 Structure-1 或替换）；确保 `origin` fetch/push 都命中 |
| 不想扫描其他 PCL 版本的存档 | `[scan].includePclVersionSaves` | `false` |
| 扫描其他位置 | `[scan].extraSaveRoots` | `["D:\\saves-extra"]` 之类（每个条目是直接包含存档文件夹的 saves 目录） |
| 聊天栏太吵（仍写日志） | `[general].notifyInChat` | `false`（`ERROR` 仍会提示） |
| 允许自动合并/覆盖脏工作区（危险） | `[dirty].behind` / `[dirty].sameCommit` | 保持 `confirm` 最安全；`force_merge`/`overwrite_local` 仅在明确接受风险时设置（日志/UI 会警告） |
| token 想放别处 | `[git].tokenFile` | 绝对路径（必须在所有存档/扫描根之外）；或改 `[git].tokenEnv` 环境变量名 |
| 调大/调小批次 | `[storage].pushBatchMiB` / `pushBatchMaxFiles` | 默认 512 / 1500；调大不能超过 GitHub 2 GB/次 |
| 关闭左下角按钮 | `[ui].showTitleScreenButton` / `showPauseMenuButton` | `false` |

> 改完保存 TOML 即可（新操作生效）；若手改出错，NeoForge 会在下次启动规范化/回退默认值（看日志 `Configuration file ... is not correct. Correcting`）。不要手写半截配置覆盖生成文件。

---

## 日志：怎么确认成功/失败

- **`<游戏目录>/logs/savesync.log`**：SaveSync 自己的日志。行格式 `yyyy-MM-dd HH:mm:ss [TAG] 文本`；`[CORE]` 是同步过程（fetch/merge/commit/push/分片），`[INFO]/[WARN]/[ERROR]` 是摘要。**token 永不写入日志**（已脱敏）。
- **`<游戏目录>/logs/latest.log`**：游戏日志，`[SaveSync] …` 是聊天/摘要回显，`de.sa.SaveSyncMod` 是加载行。
- 常用查看：
  ```powershell
  Get-Content "<游戏目录>\logs\savesync.log" -Encoding UTF8 -Tail 40
  Select-String -Path "<游戏目录>\logs\savesync.log" -Encoding UTF8 -Pattern '推送：|拉取结果|启动扫描完成|服务器已停止|世界已关闭|自动推送'
  ```
- 关键行：
  - `启动扫描完成：共 N 个存档：受管 …，未受管（远程不匹配）…，公开/禁写仓库 …，未接管（无 .git）…，探测失败 …` → 分类统计；**受管 0** 通常是白名单/origin 没对上。
  - `[CORE] [STARTUP] fetch origin main …` → 门禁开始拉取；`state=BEHIND_CLEAN …`、`[ACTION] BEHIND_CLEAN → FAST_FORWARDED` → 判定与动作。
  - `进入受管世界：<路径>`（或 `…（离线跳过：本次退出后不自动 push）`）→ 门禁放行。
  - `服务器已停止：…`、`世界已关闭，开始后台自动提交与推送…` → 退出后 autoPush 已开始。
  - `推送：成功（新提交 N 个，推送批次 a/b，补推遗留 c 个；耗时 … ms）` / `推送：失败（<错误码>；已创建本地提交 N 个，成功批次 a/b，未推剩余 c 个；…）` → 最终结果；失败时“本地提交已保留…请 `/savesync retry`”。
  - `拉取结果：<outcome>（判定 <STATE>；耗时 … ms）` → 手动/自动拉取结果；`NEEDS_CONFIRM` 表示零改动待确认。
  - `客户端退出：等待后台同步任务最多 20000 ms …` → shutdown hook；超时会有 `退出等待超时：中断进行中的同步任务（本地提交保留，下次补推）`。
- 更完整的日志标记表见 [MOD-NOTES.md §11](MOD-NOTES.md#11-故障排查与日志标记)。

---

## 断网、锁屏、强退与超时

| 情况 | 会发生什么 | 怎么办 |
| --- | --- | --- |
| **打开世界时断网** | `fetch` 失败 → 门禁错误界面（`FETCH_FAILED`）；工作区未改动 | 恢复网络后「重试同步」；或「仍要进入（不同步；本次退出后不自动推送）」。离线进入后本地改动只在本地，之后要 `/savesync push`（需先补拉/处理分叉） |
| **游玩中断网** | 世界内不做 Git 写，不受影响 | 退出世界后 autoPush 可能 `PUSH_FAILED`；本地提交保留，联网后补推（重启/重开门禁/`retry`） |
| **退出时断网** | autoPush 失败或超时；本地提交保留 | 联网后重启游戏（启动补推）或重新开门禁补推；`/savesync retry <存档>` |
| **锁屏** | 世界打开期间本来就不做 Git 写；锁屏不会触发推送或丢失数据。若锁屏发生在门禁同步中，同步仍在后台进行（界面不刷新），解锁后看当前界面/日志 | 解锁后按当前界面操作；若已进入世界，正常「保存并退回到标题屏幕」等 autoPush；**不要强杀进程**（强杀会跳过 autoPush，本地改动留待下次） |
| **强退/崩溃/任务管理器结束进程** | 不会触发 `ServerStoppedEvent`，不会自动 push；未提交改动仍留在工作区 | 下次正常启动并退出该世界时会提交推送；或 `/savesync push <存档>`（先确认没有分叉）；必要时手工 `git add/commit/push` |
| **退出游戏时等太久** | shutdown hook 最多等 20 秒后中断后台任务；本地提交保留 | 下次启动自动补推；或 `retry`；大存档首推建议用分批脚本预推（见 DEPLOYMENT） |
| **会话被离线跳过** | 退出时明确不自动推送（防扩大分叉/覆盖） | 之后在合适时机手工处理并 `/savesync push`；或重新打开门禁从正常流程走 |

---

## FAQ

**Q：为什么我明明有 `Structure-1` 的读权限、仓库也是公开的，还报 `AUTH_MISSING`？**
A：当前实现里，模组对所有 HTTPS 的 `fetch`/`push` 都要求 token（即使仓库公开）。只拉取可给 `Contents: Read-only` 的 fine-grained token；要推送才需要 `Read and write`。手工 `git clone` 公开仓可匿名，但模组不匿名。见 [SECURITY.md](SECURITY.md)。

**Q：`allowPublicRemoteSync` 要不要改成 `true` 才能同步公开的 `Structure-1`？**
A：不要。它是**只针对 known-public（模组源码仓 `save-sync-mod`）**的禁写闸；`Structure-1` 因为显式在白名单里而受管，默认 `false` 即可正常同步。

**Q：我把模组源码仓 `save-sync-mod` 克隆到了 `saves/`，为什么不能同步？**
A：它是 known-public，默认禁写（显示「公开/禁写仓库」）；而且它不是存档仓。请从 `saves/` 移除，改用 `Structure-1`。

**Q：存档没有 `.git`，SaveSync 会自动帮我初始化吗？**
A：不会。需要手工 `git init` 或从 `Structure-1` clone，并把 `origin` 配成受管 URL；之后才是受管。`/savesync init` 只作用于已经受管的仓库（排除清理/误跟踪清理/未出生提交首推），不会 `git init`。

**Q：voxy 文件夹会被上传吗？我的 voxy 缓存会不会被删？**
A：不会上传。`voxy/` 整个目录被排除，连大文件分片都不参与；它保留在你的本地磁盘上，不被删除。另一台设备上 voxy 会自行重建（可重建缓存）。如果历史仓库里误跟踪过 `voxy/`，`init`/`autoPush` 会从索引中移除并推送删除（工作区文件保留）。

**Q：一个 64.62 MiB 的文件会怎样？**
A：放在**非排除路径**且 ≥40 MiB 时，切成 4 片（20+20+20+4.62 MiB）存入 `.sync-chunks/`，原文件留在本地被 exclude；另一台设备按 manifest 还原并校验 SHA-256。真实的 `voxy/…/000323.sst` 是 67,762,129 B（64.62 MiB，SHA-256 `5d1a7f25…a47d`），它位于 `voxy/` 下，所以**不分片、不上传**；分片验收是把同一文件复制到非排除路径做的。

**Q：我可以在标题界面输入 `/savesync` 吗？**
A：不行，命令只在世界内/集成服务器注册。标题界面用左下角按钮打开存档管理界面做拉取/推送/重试/初始化/查看。

**Q：回到标题界面为什么没看到“推送成功”的提示？**
A：玩家不在世界内，聊天栏不显示；结果写入 `logs/savesync.log`（`推送：成功` / `推送：失败`）。也可以重新进世界后 `/savesync status` 看“最近操作”。

**Q：推送成功前我可以直接退出游戏吗？**
A：可以退出游戏，但 shutdown hook 只等 20 秒；若推送没完成会被中断（本地提交保留，下次启动补推）。更稳妥：退回标题后看日志确认 `推送：成功`，或者退出游戏后等 Java 进程完全结束（最多约 20 秒）。**不要用结束进程的方式退出**。

**Q：D 盘原始存档什么时候适配？**
A：未执行，待用户最终确认；计划见 [DEPLOYMENT.md](DEPLOYMENT.md#d-盘原始存档适配计划待用户最终确认后执行)。在确认前不要对它执行任何同步/初始化操作。

**Q：仓库现在多大？会一直变大吗？**
A：当前导入 4,231 个文件 / 2,088.84 MiB（不含 voxy），6 个提交。每次游玩都会产生新提交，Git 保留历史，因此仓库会随游玩增长；`voxy/`、日志、session.lock、临时文件被排除以减缓增长。达到 GitHub 建议/限制时要考虑归档旧历史或换仓（模组不做自动压缩）。

---

相关文档：[README.zh-CN.md](../README.zh-CN.md) · [DEPLOYMENT.md](DEPLOYMENT.md) · [SECURITY.md](SECURITY.md) · [SAVE-REPO-IMPORT.md](SAVE-REPO-IMPORT.md) · [E2E-REPORT.md](E2E-REPORT.md) · [TEST-REPORT.md](TEST-REPORT.md)
