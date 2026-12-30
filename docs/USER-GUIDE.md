# SaveSync 用户手册（USER-GUIDE）

> **⚠ 备份删除通知（2026-12-30 22:00）**：按用户要求，`D:\save-sync-backup-20261230\` 存档/仓库临时备份已删除；用户自备网盘存档备份。下文提到该备份路径仅作历史记录，**现已不存在**。详见 [BACKUP-REMOVAL-20261230.md](BACKUP-REMOVAL-20261230.md)。

> 面向玩家与服主/群主的使用指南。配置键的权威定义见 [SaveSyncConfig.java](../src/main/java/dev/savesync/mod/SaveSyncConfig.java) 与 [README.zh-CN.md](../README.zh-CN.md#配置)；部署/导入/D 盘适配见 [DEPLOYMENT.md](DEPLOYMENT.md)；安全与 token 见 [SECURITY.md](SECURITY.md)。
>
> 适用版本：SaveSync `0.1.0`、Minecraft `1.21.1`、NeoForge `21.1.268`、Java `21`。最后更新：2026-12-30 18:20 +08:00（含 2026-12-30 追加：PCL 跨版本扫描默认关闭、门禁 20 秒倒计时/取消确认/超时警告、独立 helper + 托盘通知、冲突保护、分片推送 journal 与续推/续取消、helper 总超时（T10–T14）；验证状态见各报告，未实测项已标注）。

## 目录

1. [先读这三件事](#先读这三件事)
2. [术语与你的存档在哪](#术语与你的存档在哪)
3. [安装后的检查清单](#安装后的检查清单)
4. [界面导览](#界面导览)
5. [打开受管世界：门禁流程](#打开受管世界门禁流程)
6. [退出后：helper 与托盘通知](#退出后helper-与托盘通知)
7. [后台推送期间再次进入同一存档：冲突保护](#后台推送期间再次进入同一存档冲突保护)
8. [分片推送未完成与上次取消尚未完成（journal）](#分片推送未完成与上次取消尚未完成journal)
9. [归档重开（Archive & Reopen）](#归档重开archive--reopen)
10. [门禁确认界面的三种选择](#门禁确认界面的三种选择)
11. [第一次同步：完整走一遍](#第一次同步完整走一遍)
12. [首次在新设备上拿到存档](#首次在新设备上拿到存档)
13. [两台设备轮流玩](#两台设备轮流玩)
14. [遇到这些状态怎么办](#遇到这些状态怎么办)
15. [命令速查与示例](#命令速查与示例)
16. [常用配置调整](#常用配置调整)
17. [日志：怎么确认成功/失败](#日志怎么确认成功失败)
18. [断网、锁屏、强退与超时](#断网锁屏强退与超时)
19. [FAQ](#faq)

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
| `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机` | **D 盘原始存档（正式）** | **已适配（2026-12-30 18:22–18:24）**：只读备份 4294 文件全量哈希一致；仅新增 `.git`/`.gitignore`，原文件未改、`git status` clean、`HEAD=4678a4d`；正式实例已装最终 jar + token；**未首次启动正式游戏**（待你启动验收） |
| `E:\save-sync-mod-secrets\github-token.txt` | 开发/验收脚本用的 token 文件（93 B） | 仅脚本静默读取；**不是**模组默认路径，绝不入 Git/日志/文档 |

> 普通玩家不需要关心开发路径：只需要「游戏目录 + 已受管的存档 + 模组 JAR + token」。

---

## 安装后的检查清单

做完 [README 安装步骤](../README.zh-CN.md#环境要求与安装) 后，逐项确认：

- [ ] `mods/` 里有 `savesync-0.1.0.jar`；`logs/latest.log` 里能看到 `SaveSync loading (modId=savesync, dist=CLIENT)`（或 `SaveSync 0.1.0 (savesync)`）。
- [ ] `<游戏目录>/config/savesync-common.toml` 已生成；`[general] enabled = true`、`autoPull = true`、`autoPush = true`；2026-12-30 新默认：`[scan] includePclVersionSaves = false`（只扫当前实例）、`[git] startupTimeoutSeconds = 20`、`[helper] enabled = true`、`pollSeconds = 15`、`timeoutSeconds = 3600`（共 30 键）。若从旧版升级，旧 TOML 里保留的 `includePclVersionSaves = true` 仍生效，请按需改回 `false` 或删掉旧键由 NeoForge 修正。
- [ ] `<游戏目录>/config/savesync-token.txt` 存在（或已设置环境变量 `SAVESYNC_GITHUB_TOKEN`），内容是**仅 Structure-1 的** fine-grained token：只拉取用 `Contents: Read-only`，要推送用 `Contents: Read and write`。文件不在 `saves/` 下；不纳入任何 Git 仓库。**注意：模组运行时对 HTTPS 的 fetch/push 都要求 token，公开仓也不例外。**
- [ ] 游戏进程能执行 `git --version`（`PATH` 里有 Git 2.x）。
- [ ] 存档目录有 `.git`；`git -C "<存档目录>" remote -v` 的 fetch 与 push URL 都是 `https://github.com/Mr-J-D-J/Structure-1.git`（默认白名单）。
- [ ] 启动后 `logs/savesync.log` 有 `启动扫描完成：共 N 个存档：受管 …`，其中目标存档计入受管；或世界内 `/savesync list` 显示「受管」。
- [ ] 标题界面左下角出现「SaveSync 存档同步」按钮。
- [ ] （用 helper 的话）当前 JVM 的 Java 目录（`java.home\bin`）下有 `javaw.exe` 或 `java.exe`；桌面是交互式会话（托盘通知需要）；`logs/savesync-helper.log` 在进入受管世界后出现 `STAGE=WAIT` 与 `traySupported=…`。
- [ ] （想用**归档重开**的话）token 具备 `Contents: Read and write`、`Actions: Read and write`、`Workflows: Read and write`、`Metadata: Read`；仓库 Actions 已启用、Workflow permissions = Read and write、`main` 没有禁止 force-push 的保护；默认分支含 `.github/workflows/savesync-archive.yml`；配置有 `[archive] enabled = true`、`chunkTimeoutSeconds = 1800`（默认）。详见[归档重开](#归档重开archive--reopen)。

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
- **后台 helper / journal 状态**：若该存档有存活非终态 helper（含本局自己的 `WAITING_FOR_GAME_EXIT`），行内追加 `· 后台同步中（阶段）`；若有未完成 journal，追加 `· 分片推送未完成（已推 k/N 批）` 或 `· 上次取消尚未完成`；这些情况下手动同步按钮禁用（避免与后台推送/未完成计划并发写）——去门禁的冲突界面「等待」/「取消后台推送」或 journal 界面处理。

### 同步门禁界面

| 阶段 | 标题/内容 | 按钮与行为 |
| --- | --- | --- |
| **同步中（PROGRESS，计时）** | 标题「正在检查并同步存档…」（重拉时「正在应用所选策略并重新校验…」），副标题「后台连接远端并评估本地/远端状态；世界尚未打开，可随时取消。」；**阶段文字** `阶段 1/3 · 正在连接远端并检查更新（fetch）…` → `阶段 2/3 · 正在核对本地与远端存档状态…` → `阶段 3/3 · 正在应用更新并校验文件…`；**进度条**按已用时间/总超时估算（非真实下载字节）；下方「**剩余 N 秒**」（默认总预算 20 秒）；小字“进度按等待时间估算，非真实下载字节进度” | `取消` → 弹确认框「中止同步并返回存档列表？」（正文：“将中止本次更新检查/同步并返回存档列表，不会打开世界。若更新已应用，已完成的部分会保留在存档目录中（不会回滚）。选择“继续等待”可回到同步界面继续倒计时。”）：`中止并返回存档列表` / `继续等待`。确认后中止并回列表（不打开世界，已应用更新保留）；继续等待则从剩余时间继续（不重置）。确认框期间暂停计时 |
| 需确认（CONFIRM，**不计时**） | 「检测到本地存档有未提交改动」 | `强制合并（保留本地改动）`（CASE 4 可用；`HISTORY_MATCH` 默认不弹确认、直接 warning 进入）、`覆盖本地（丢弃未提交改动，危险）`、`保留本地并进入（不拉取，退出后再同步）`、`取消并返回存档列表`（按状态显示可用项；`UP_TO_DATE_DIRTY` 没有强制合并） |
| 错误/阻塞 · **无法连接 GitHub** | 标题「**无法连接 GitHub**」：① 20 秒超时——正文“N 秒内未完成更新检查，请检查网络后重试。\n已自动中止本次更新检查（不会打开世界）。\n若更新已应用，已完成的部分会保留在存档中；未完成的拉取不会生效。”（可能追加“后台操作可能仍在收尾…”）；**仅「重试」「返回存档列表」**，无「仍要进入」；② `FETCH_FAILED`/`GIT_TIMEOUT`——“无法连接 GitHub：更新检查失败（网络连接失败或超时），请检查网络后重试。”+ core 原消息/告警 + “默认不会进入世界，也不会再改动存档。你可以重试或返回存档列表。”；保留「仍要进入（不同步，不推荐；本次不自动推送）」离线跳过 | `重试`（每次新计时周期；若上一操作还在收尾会短暂 BUSY，标题「上一同步操作仍在收尾（BUSY）」并提示稍候再点“重试”）、`返回存档列表`；按既有规则决定是否可离线跳过 |
| 错误/阻塞 · 其他 | 标题按原因：分叉「本地与远端已分叉（禁止自动重置）」、占用「存档正被占用或世界状态未释放」、已有操作「已有同步操作正在进行」、禁写「公开/禁写仓库：拒绝同步」、未受管「不是受管仓库：拒绝同步」、默认「无法安全同步此存档」；异常/打开失败为「同步发生异常」「打开世界失败」 | `重试`、`返回存档列表`；仅分叉或 fetch/认证阶段错误时可能有 `仍要进入（不同步，不推荐；本次不自动推送）` |

- 门禁只出现在**世界尚未打开**时；Esc / 关闭会走取消流程（同「取消」→ 确认）。
- **取消/超时都不会打开世界**，`worldActive` 不会残留；迟到的同步结果被忽略；**已应用的更新保留在存档目录中、不回滚**（例如已经快进的提交/已下载的对象）。
- `覆盖本地` 会再弹一次危险确认：「确认覆盖本地未提交改动？」→「确认覆盖（丢弃本地改动）」。**这是不可撤销的本地改动丢弃操作**。
- **CONFIRM（CASE 2/4 选择）与 ERROR 阶段不计时**；只有 PROGRESS 的更新检查在倒计时。用户确认策略后的重新拉取是一个**新的 PROGRESS 计时周期**（新 deadline）。
- 进入受管世界成功后，SaveSync 会在后台启动独立 helper 进程并在退出游戏后弹托盘通知（见[退出后：helper 与托盘通知](#退出后helper-与托盘通知)）。

### 配置界面

主菜单 **Mods → SaveSync → Config**（NeoForge `ConfigurationScreen`）：中文标签 + tooltip，可修改全部 TOML 键；**不显示 token 值**，只显示来源。配置改动对**新的**同步操作生效（无需重启；进行中的操作不变）。

---

## 打开受管世界：门禁流程

1. 标题界面 →「单人游戏」→ 世界列表 → 选受管存档 →「玩」。
2. 门禁出现（`SaveSync · 同步存档`）：后台 `fetch origin <branch>`，计算本地/远端状态。PROGRESS 阶段显示**阶段文字 + 进度条 +「剩余 N 秒」倒计时**（单次尝试总预算 `[git].startupTimeoutSeconds`，默认 **20 秒**，范围 5–300）。进度条按已用时间估算、**不是真实下载字节进度**。
3. 结果：
   - **可进入**（`NO_OP`、`FAST_FORWARDED`、`KEPT_LOCAL`、`AHEAD_PUSHED`、`AHEAD_PENDING`、`FORCE_MERGED`、`OVERWRITTEN_LOCAL` 等）：记录当前受管存档、`worldActive=true`，放行进入世界；有 warning 时会提示（回到世界后在聊天栏看到）。**在线放行成功后**启动独立 helper（见下）。
   - **需确认**（`NEEDS_CONFIRM`，即 CASE 2 或 CASE 4）：不打开世界、零改动，进确认界面（**不计时**），见[下一节](#门禁确认界面的三种选择)。
   - **阻塞**（`DIVERGED_REFUSED`、`ERROR`、`BUSY` 等）：不打开世界；显示标题与详情（错误码）；「重试」「返回存档列表」；仅特定情形可离线进入。
   - **20 秒超时**：自动中止后台操作并显示「**无法连接 GitHub**」（“N 秒内未完成更新检查，请检查网络后重试”）；只有「重试」「返回存档列表」，**没有「仍要进入」**，不打开世界。
   - **点「取消」**：先弹「中止同步并返回存档列表？」确认框（`中止并返回存档列表` / `继续等待`）；确认后中止本次同步、忽略迟到结果、回列表；已应用的更新保留不回滚。确认框期间暂停计时，继续等待从剩余时间继续。
   - **连接失败/超时错误**（`FETCH_FAILED` / `GIT_TIMEOUT`）：同样显示「**无法连接 GitHub**」；保留「仍要进入（不同步；本次退出后不自动推送）」离线跳过（离线会话**不启动 helper**）。
   - **其他错误/阻塞**：标题「无法安全同步此存档」，可重试/返回（按既有规则决定是否可离线跳过）。
4. 进入世界后，世界打开期间 SaveSync **不执行任何 Git 写**；暂停菜单里对当前存档的 pull/push/retry/init 被拒绝（`/savesync status|scan|list|config` 只读可用）。同时后台已启动 **helper**（`logs/savesync.log` 的 `helper 已启动：pid=… pollSeconds=…`），它不会在游戏运行时动作。
5. 退出世界（「保存并退回到标题屏幕」）→ `ServerStoppedEvent`（存档保存、`session.lock` 释放）：**helper 已启动且仍存活时不在进程内推送**——日志 `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<路径>`；只有 helper 未启动或已异常退出（终态）时，进程内 `autoPush` 才兜底（`autoPush=true && enabled=true`，且不是离线跳过会话）。
6. **退出游戏进程后** → helper 检测到父进程退出 → 独立 `autoPush`（提交/分批推送/无变化）→ 右下角托盘通知 → dwell 后退出。详见[退出后：helper 与托盘通知](#退出后helper-与托盘通知)。**要换人必须先退出游戏并等托盘/日志确认推送成功**；只退回标题时 helper 还没推送。

**未受管世界**（无 `.git` / remote 不匹配）**不会弹门禁**，直接进入，模组不执行任何同步操作，也**不启动 helper**。

> 关于「重试」：上一次取消/超时后后台操作可能还在收尾，此时点「重试」会短暂提示 BUSY（“上一操作仍在收尾，请稍候再点重试”）；继续点即可，每次重试都会开新的计时周期。

---

## 退出后：helper 与托盘通知

进入受管世界成功后（在线放行、`openWorld` 成功），SaveSync 会启动一个**独立 Java 进程** `dev.savesync.helper.PushHelperMain` 来负责「游戏进程退出后的推送 + 系统托盘通知」。它**不占用游戏线程**。**正常流程下推送由 helper 执行**：helper 启用且仍存活时，退回标题**不做**进程内推送，等**游戏进程退出**后由 helper `autoPush`；进程内 `ServerStoppedEvent` autoPush 与 shutdown hook 保留为**兜底**——只有 helper 未启动或已异常退出（终态）时才在退回标题时由进程内推送。

**启动条件**（全部满足）：门禁**在线放行**并成功进入受管世界；`enabled=true`；`autoPush=true`；`[helper].enabled=true`。
**不启动**：未受管世界；`autoPull=false`；`enabled=false`；`autoPush=false`；门禁「仍要进入（不同步）」的离线跳过会话；`openWorld` 调用失败；helper 启动失败（只记 WARN，不影响进入世界）。

**去重与数量**：模组按**存档绝对路径**在本局游戏会话内去重——同一存档只启动一个 helper（退出世界再进入同一存档不会重复启动；在标题又进同一存档也一样）；不同受管存档各自一个 helper。**没有跨进程文件锁**；不要手工为同一存档再启动第二个 helper。

**工作流程**（日志在 `<游戏目录>/logs/savesync-helper.log`）：

| 阶段 | 日志标记 | 托盘通知（托盘可用时；标题/正文） | 说明 |
| --- | --- | --- | --- |
| 启动等待 | `STAGE=WAIT` | 「SaveSync」/「游戏运行中，退出后将自动提交并推送存档。」 | 启动时立即检查一次父进程；之后每 `[helper].pollSeconds`（默认 15 秒，5–120）检查一次；**下一轮轮询检测到父进程已退出即立即进入下一阶段**（所以退出游戏到开始推送最多约一个轮询间隔）；WAITING 不计入总超时 |
| 游戏已退出 | `STAGE=GAME_EXITED` / `SYNC_BEGIN` | 「SaveSync」/「游戏已退出，正在提交并推送存档…」（resume 时为「正在继续推送未完成的分片…」） | 通过 `ProcessHandle` 检测父进程 PID（并核对启动时间防 PID 复用）；总超时从此刻起算 |
| 成功 | `STAGE=SYNC_DONE` / `DONE` | 「SaveSync 同步完成」/「已提交并推送 N 个提交。」；或无变化「SaveSync」/「存档已是最新，无需推送。」 | 调 core `autoPush()`：提交 + 分批推送；无变化也正常收尾；退出码 0；`[NOTIFY] trayShown=true` |
| 失败 | `STAGE=SYNC_DONE`/`DONE` + 错误 | 「SaveSync 同步失败」/「本地提交已保留，可稍后重试（<code>）。」 | 退出码 1；**不回滚已推批次**；本地提交保留，可下次启动/手动 retry |
| **超时**（T14） | `STAGE=SYNC_DONE`/`DONE`，journal `TIMED_OUT`、state `FAILED` | 「SaveSync 推送超时」/「后台推送超时，未完成批次已保留，可稍后重试。」 | 退出码 1；helper 自关；重开该存档→「分片推送未完成」 |
| **取消**（T14） | `STAGE=CANCELLED`/`DONE`，journal `CANCELLED`/`COMPLETED` | 「SaveSync」/「已取消后台推送；已推批次与本地提交保留。」或「后台同步已取消。」；若取消前已完成→「后台同步已完成…」 | 取消确认/已完成 → 退出码 0；取消超时 → 通知「SaveSync 取消超时」/「取消超时，尚未确认完成；未完成批次已保留。」、journal `CANCEL_PENDING`、退出码 1 |
| 无托盘 | 日志 `traySupported=false` | （无气泡） | headless/无桌面会话/托盘不可用/`--tray false`：只写日志，不影响同步结果或退出码；`--tray true` 且托盘可用时最终通知后 dwell 6 秒再退出（日志 `traySupported=true`/`trayShown=true` **不等于**有人眼看到气泡） |

**读通知/日志**：托盘气泡可能被 Windows 专注助手/通知设置拦截；**没有气泡不代表没推送**——以 `logs/savesync-helper.log` 的 `STAGE=DONE`、`logs/savesync.log` 的 `推送：成功` 与 `git log` 为准。`traySupported=true` 表示 helper 认为系统托盘可用（是否真的显示气泡还受系统通知设置影响）。

**与进程内 autoPush 的关系（2026-12-30 最终流程）**：
- **helper 已启动且仍存活（正常）**：退回标题屏幕（`ServerStoppedEvent`）时**不推送**——日志 `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<路径>`，聊天/摘要“世界已关闭；已交给独立 helper，待游戏进程退出后提交推送”。**退出游戏进程后** helper 才 `autoPush` 并通知；此时才完成“谁接下一棒”的确认。
- **退回标题后又进入同一存档（同局）**：自己的 helper 仍存活（`gamePid`=当前进程）→ 冲突检查不挡自己、不重复启动 helper；再次退出世界仍交给它，直到游戏进程退出统一推送。
- **helper 未启动或已异常退出（终态）** → 兜底：退回标题时进程内 `ServerStoppedEvent` autoPush 立即收尾（日志 `世界已关闭，开始后台自动提交与推送…`）。常见情形：`autoPull=false`、`[helper].enabled=false`、helper 启动失败、你在等待阶段取消了 helper（已终态）、helper 意外死亡。
- **直接退出游戏**：helper 存活时 shutdown hook 通常没有进程内推送任务（最多等 20 秒只是有界收尾）；游戏进程消失后 helper 推送并通知。兜底场景（helper 未启动/已死）若进程内 autoPush 正在跑，shutdown hook 最多等 20 秒；没完成的部分以后由 helper（若存活）或下次启动/手动 retry 处理。
- **强杀/崩溃**：不会触发 `ServerStoppedEvent`，但 helper 已启动且存活时会检测到游戏进程退出并独立推送**磁盘上已保存的数据**；崩溃前未落盘的世界改动仍会丢失，helper 不修复存档。若 helper 未启动（`autoPull=false` 等），无人补推——下次启动（启动补推）或手动 `/savesync push`/`retry`。
- **`autoPull=false`**：门禁不拦 → 不启动 helper；退回标题/正常退出世界靠进程内 autoPush 兜底；**强杀/崩溃则无 helper 补推**。想用 helper/托盘请保持 `autoPull=true` 且 `enabled=true`、`autoPush=true`、`helper.enabled=true`。仍会先执行冲突检查（若扫描到该受管存档且有旧 helper 活跃）。
- **关闭 helper**：`[helper].enabled=false` 只关闭 helper（不启动、无托盘）；退回标题的进程内 autoPush/shutdown hook 兜底仍生效，此时**退回标题即推送**。`autoPush=false` 同时关闭 helper 与退出自动推送（只保留手动 push/retry）。`enabled=false` 关闭自动流程与门禁（不启动 helper；手动命令仍可用）。
- **竞态（无跨进程锁）**：正常流程只有一个写者（helper）；仍可能出现重叠：手工再启动一个 helper、或某存档 helper 已死但进程内任务在收尾同时新 helper 启动。通常先到者成功、后到者无变化或因 `.git/index.lock`/非快进而失败（exit 1，本地提交保留），可能重复通知；不会丢数据、不会 force push、不回滚已推提交。

**helper 直接运行/看参数**（开发/排障）：

```powershell
java -cp "<游戏目录>\mods\savesync-0.1.0.jar" dev.savesync.helper.PushHelperMain --help
```

主要参数：`--repo`、`--parent-pid`（必填）；`--interval-seconds`（默认 15，5–120）、`--branch`（main）、`--allowed-remote`*、`--push-blocked-remote`*、`--allow-public-remote-sync`、`--token-env`（默认 `SAVESYNC_GITHUB_TOKEN`）、`--token-file`、`--author-name`/`--author-email`、`--chunk-threshold-bytes`/`--chunk-size-bytes`/`--push-batch-bytes`/`--push-batch-max-files`、`--exclude`*、`--log-file`、`--tray`（默认 true）、`--dwell-seconds`（默认 6）。**token 值不进 argv**（只传环境变量名/文件路径）。退出码：`0` 成功（含无需推送）、`1` autoPush 失败（本地保留）、`2` 参数/配置非法、`3` 未预期异常。**不要用手工命令替代模组自动启动的 helper**；手工运行时不要与自动 helper 同时操作同一存档。

---

## 后台推送期间再次进入同一存档：冲突保护

**场景**：你退出旧游戏（游戏进程结束）后，helper 还在后台提交/推送；此时你（或同一台电脑上的另一个游戏窗口）重新启动游戏，并点击**同一个受管存档**的「玩」。如果新游戏这时读档/写档，会与 helper 的 Git 读写冲突。

SaveSync 在打开受管世界前，**先检查该存档的 helper 状态**（本机文件 IPC，位于 `<游戏目录>/config/savesync/helpers/`，**不开放任何网络端口**），然后才进入原同步门禁：

| helper 状态 | 门禁行为 |
| --- | --- |
| 无 state 文件；helper 已到**终态**（`DONE` 已完成推送 / `NO_CHANGES` 无需推送 / `CANCELLED` 已取消 / `FAILED` 失败）；helper 进程**已不存活**（`ProcessHandle` + 启动时间防 PID 复用）；旧版无 state 的 helper | 不视为冲突，正常走原同步门禁（20 秒更新检查等） |
| helper 仍**存活**且处于**非终态**，且**不是“本局自己的 WAITING helper”**：① 旧游戏遗留的 `WAITING_FOR_GAME_EXIT`（`gamePid ≠ 当前进程`）；② `GAME_EXITED` / `SYNC_BEGIN` / `PUSHING`（**无论 `gamePid` 是否当前进程**——包括本进程刚启动的 **resume helper**） | **不会 `startSync`、不会打开世界**；显示**冲突界面**（窗口标题 `SaveSync · 后台同步冲突`，标题「**存档正在后台同步推送**」）：说明「存档 [X] 正在后台同步推送（阶段：等待旧游戏进程退出/旧游戏已退出，准备同步/正在准备提交/推送/…），为避免读写冲突，暂不能进入。」+ helper PID、最近心跳；按钮：**「等待（返回存档列表）」**、**「取消后台推送」** |
| **本局自己的 helper 且处于 `WAITING_FOR_GAME_EXIT`**（`state.gamePid == 当前 JVM pid`，如退回标题后又进入同一存档） | 不视为冲突，正常走原门禁；同局不会重复启动 helper（它是等本进程退出后才动作的）。**若它已经进入写阶段**（如你点了「继续推送并返回」启动的 resume helper 处于 `PUSHING`/`SYNC_BEGIN`/`GAME_EXITED`）→ 仍属冲突，回到本表上一行 |

> 判定细节（T14 活跃写者规则）：`活跃 helper` = state 可解析 + 非终态 + `helperPid` 存活（启动时刻容差 10 s 防 PID 复用）+ **不是（`WAITING_FOR_GAME_EXIT` 且 `gamePid == 当前进程 pid`）**。**心跳超过 10 秒未更新只会显示警告（可能卡住或正在收尾），仍保守禁止进入**；只有 helper 进程不存活 / 已终态 / 无 state 才放行。冲突检查发生在 `autoPull` 开关判断**之前**——即使 `autoPull=false` 或 `enabled=false`，只要该受管存档被扫描到且有活跃 helper，也会先弹冲突界面（不会 startSync）。未受管/未被扫描到的存档不走这套门禁（本来就只读、不自动同步）。

**冲突界面的两个选择**

- **等待（返回存档列表）**（或直接按 Esc）：直接回到世界列表；**不会取消 helper**，helper 继续推送。等托盘/日志显示完成后，再点「玩」即可正常进入（门禁会重新检查 helper 状态）。
- **取消后台推送**：SaveSync 写入取消请求（带 `requestId` 的 `<key>.control.json`），界面切到「**正在请求取消后台推送…**」：正文说明**后台将先清理推送进程树并只读对账远端**，再回执“**已取消**”（确认进行中的批次未写入远端）或“**已完成**”（远端已包含本次提交）。主等待 **4 秒**；到期时若 helper 仍存活且 journal 仍为 `CANCEL_PENDING`/`ACTIVE`（正在清理/对账），再**宽限 4 秒**（总 **≤8 秒**，无配置键），不提前判失败、不提前宣称“已取消”。底部倒计时：前 4 秒「等待取消回执：剩余 X.X 秒（最长 4 秒）」，宽限期「后台正在清理/对账，继续等待取消回执：剩余 X.X 秒（宽限至 8 秒）」。后台每约 150 ms 非阻塞轮询 ack/state/journal；期间不阻塞渲染、不会进入世界；可点「返回存档列表」离开（请求保留，helper 仍处理 control，重进重新检查）。
  - **`CANCELLED` 且 journal 终态 `CANCELLED`**（或 journal 已 `CANCELLED`）→ 标题「**后台同步已取消**」：“已确认取消：后台已清理推送进程树并只读对账远端，进行中的批次未写入远端；当前与后续批次已中止。（journal=CANCELLED；已推 k/N 批保留）…已成功推送的批次无法撤回（不会 force 回滚）；本地提交会保留，下次游戏退出/启动或 autoPush 时会继续推送。请点击“返回存档列表”，稍后重新点击该存档即可进入。” 按钮只有「返回存档列表」（**不会自动打开世界**）。**`CANCELLED` 的语义 = 进程树已清理 + 只读对账确认进行中批次未写入远端。**
  - **`ALREADY_DONE` 且 journal `COMPLETED`**（或 ack `CANCELLED` 但 journal `COMPLETED`）→ 标题「**后台同步已完成**」——“journal=COMPLETED；已推 k/N 批、pending=0；远端已包含本次提交/无未完成批次”。已成功推送的内容保留；按钮「返回存档列表」。
  - journal `TIMED_OUT`/`INTERRUPTED`/`FAILED` → 标题「**后台同步已结束（未完成）**」；返回后重新点击显示「分片推送未完成」。
  - **helper 已终态/退出且无匹配 ack** → 按 journal 终态给上述结果；否则标题「**后台同步已结束**」（待门禁复核；journal 仍 `CANCEL_PENDING` 时下次点击显示「上次取消尚未完成」）。
  - **若 ack `CANCELLED` 但 journal 仍为 `CANCEL_PENDING`/`ACTIVE` 或缺失**（回执与落盘不一致）→ **不宣称已取消**：显示「后台同步已结束」（待门禁复核），返回后重新点击由门禁按 journal 终态处理。
  - **`CANCEL_FAILED`/`NOT_RUNNING`（且 journal 未终态）、写 control 失败（「取消后台推送请求发送失败」）、或总等 8 秒后仍无匹配 ack 且 journal 仍非终态** → 标题「**取消后台推送未确认**」；**仍禁止进入**；提示“未宣称已取消；journal 可能保持 `CANCEL_PENDING`；返回后重新点击该存档将显示‘上次取消尚未完成’，可继续取消（等待上限按 `cancelSeconds`，覆盖清理/对账）”；按钮「**重试取消**」（新 requestId + 新期限；若 helper 已终态/死或 journal 终态 → 按终态显示）/「**返回存档列表**」。
  - helper 还在**等待游戏退出**阶段（`WAITING_FOR_GAME_EXIT`，尚未开始推送）时取消：helper 直接置 `CANCELLED` 终态、回执 `CANCELLED`，**不执行 autoPush**；本次尚未推送的本地改动留在工作区，下次正常进入/退出或手动 `/savesync push` 再同步。
  - 一旦 helper 已经**开始** `autoPush`（`GAME_EXITED`/`SYNC_BEGIN`/`PUSHING`）：**先清理进程树 + 只读对账远端**——若进行中批次实际**未写入远端** → `CANCELLED`；若**远端已包含该提交**（post-receive 窗口/推送已被接受）→ 对账为已推送 → journal `COMPLETED` + ack `ALREADY_DONE`；**不会出现“已取消 + 仍待推”**。

**取消边界（重要，2026-12-30 取消语义修复后）**

- **已经成功推送的批次不可撤回**：不 force push、不改写远端已推历史。取消只中止**当前批次与后续批次**。
- **“已取消”是确认后才显示的结论**：只有在后台清理了推送进程树并只读对账确认进行中批次**未写入远端**、且 journal 终态为 `CANCELLED` 时才显示「后台同步已取消」；如果远端已收到提交，会按“已完成/已推送”对账（`ALREADY_DONE`），而不是谎称取消成功。
- **已创建的本地提交保留**：不会因为取消而丢弃；下次 `autoPush`/门禁 `AHEAD` 补推时续推（`/savesync retry` 也可）。
- 取消**不是**回滚：已推的提交、已应用的拉取更新都不会被撤销。
- 取消/回执期间请勿强杀 helper 或删除 `config/savesync/helpers/`、`.git/savesync/` 下的文件（会破坏对账/落盘）；若提示未确认，按提示稍后重试或继续取消即可。必要时看 `logs/savesync-helper.log` 与 `logs/savesync.log`。

**实现说明与边界**（详见 [SECURITY.md](SECURITY.md) 与 [HELPER-NOTES.md](HELPER-NOTES.md)）

- IPC 文件：`<key>.state.json`（helper 写：`helperPid`/`gamePid`/`repoPath`/`repoName`/`phase`/`message`/`updatedAtMs`/`startedAtMs`/`final`/`cancelRequested` 及可选摘要，约每 2 秒心跳）、`<key>.control.json`（mod 写：`{requestId, action:"cancel", requestedAtMs}`）、`<key>.ack.json`（helper 写：`{requestId, status:"CANCELLED"|"ALREADY_DONE"|"NOT_RUNNING"|"CANCEL_FAILED", message, updatedAtMs}`）。`<key>` 是存档仓库绝对路径（规范化后）的 SHA-256 前 16 位十六进制。全部用临时文件 + 原子移动写入；**不包含 token 或其它凭据**（可能含仓库路径/存档名/提交数/错误码摘要）。
- 冲突检查在门禁的更新检查（20 秒计时）**之前**进行，**不计入 20 秒倒计时**；冲突时不会 `startSync`/不会 `openWorld`。
- **只覆盖同一台机器、同一 `gameDir` 的同一用户**：状态目录是 `<游戏目录>/config/savesync/helpers/`；不同实例/不同游戏目录的 helper 状态不互通，两台不同实例同时打开同一存档仍可能冲突——单写者约定仍然适用。**同一实例**内：旧游戏进程退出后遗留的 helper（`gamePid` = 旧进程）会挡新游戏；本局自己的 helper（`gamePid` = 当前进程）不会挡自己。
- 文件是本机普通文件（同一用户可读写），**不是安全边界**；被篡改的 state/ack 可能误挡或绕过冲突保护，真正的写入仍受 core 的 allowlist/`worldActive`/`session.lock` 校验（但 localStorage 并发写仍可能损坏，故不要伪造/删除活跃 helper 的 state）。
- helper 崩溃/被强杀后遗留的 state：mod 以 **helperPid 不存活**（含启动时间比对）判定为无冲突，可正常进入；**仅心跳过期（>10 秒）不会解除冲突**（界面会显示警告，仍保守禁止进入）。无需手工清理；确认没有任何游戏/helper 在运行时，可删除 `config/savesync/helpers/` 下的残留文件（可选）。
- `autoPull=false`/`enabled=false`：冲突检查仍会执行（在 autoPull 判断之前）——若旧 helper 仍活跃，仍先弹冲突界面；但此时不会启动新 helper（进入后无 helper）。`helper.enabled=false` 或 `autoPush=false`：mod 不会启动 helper，通常没有活跃 helper（若有旧残留则按上面的存活/终态判定）；不涉及冲突保护。离线跳过（「仍要进入」）不启动 helper。
- 反证/日志：冲突命中时 `logs/savesync.log` 有 `发现后台同步 helper 正在处理该存档（不 startSync、不 openWorld，先显示冲突界面）：[存档] …`；用户选择等待/离开/取消分别有 `后台同步冲突：…`、`收到取消后台推送回执：…`、`后台同步冲突处理结果（…）`、`后台同步冲突处理未确认（…）` 等行（以实际版本为准）。
- 已知边角：未受管/未被扫描到的存档不拦截、也不检查 helper（本来就只读、不自动同步）；`openWorld` 无法解析到受管存档时同样不拦截（安全降级）；冲突检查读取 state 异常时只记 WARN 并按原门禁继续（不能因状态文件损坏卡死打开世界）。

---

## 分片推送未完成与上次取消尚未完成（journal）

**这是什么**：helper 做分批 `commit`+`push` 时，会把进度记在一个小 JSON 里：`<存档>/.git/savesync/push-journal.json`（在 `.git` 内，**不进入工作区、不会被提交**；只记录计划/每批的 commit SHA、状态、文件数、字节数、错误摘要等，**不含存档内容、不含 token**）。这样即使 helper 中途超时/被取消/异常退出，下次点这个存档时也能知道「已经推了几批、还剩几批」，不会重复推已成功的批次。

- `phase`：`ACTIVE`（进行中）、`TIMED_OUT`（后台推送超时，未完成）、`INTERRUPTED`（被中断）、`CANCEL_PENDING`（取消尚未确认）、`CANCELLED`（已取消）、`COMPLETED`（已完成）、`FAILED`（失败未完成）。
- 每批 `state`：`PENDING` → `COMMITTED`（已 commit，记下 SHA）→ `PUSHED`（已推送成功）；取消的未推批次标 `CANCELLED`。**已 `PUSHED` 的批次不会重推**。
- 终态 `COMPLETED`/`CANCELLED` 的 journal 会保留在磁盘（不删除），但**不再挡门禁**；只有未完成或取消待确认的 journal 才会弹下面的界面。journal 随 `.git` 走：删掉 `.git` 或换机器不会带走它。

### helper 总超时（`[helper].timeoutSeconds`）

- 默认 **3600 秒（1 小时）**，范围 60–86400。**从 helper 实际开始同步时起算**（检测到游戏进程退出后 / `--resume` 续推启动时），**不含等待游戏退出的 `WAITING_FOR_GAME_EXIT` 阶段**。
- 到点：helper 自动 `cancelRunning()` 中止当前批次 → `autoPush` 返回后把 journal 标 `TIMED_OUT`、state 终态 `FAILED`、托盘通知「**后台推送超时，未完成批次已保留**」→ 自行退出（退出码 1）。成功/取消/失败/超时等终态后 helper 也都自行退出。
- **helper 侧取消结果**：同步中收到取消 → journal **立即** `CANCEL_PENDING`、`cancelRunning()`，预算 = `cancelSeconds(剩余字节)`：预算内成功 → journal `COMPLETED` + ack `ALREADY_DONE`；预算内失败/被取消 → journal `CANCELLED` + ack `CANCELLED`；**超预算** → 保持 `CANCEL_PENDING`、ack `CANCEL_FAILED`、state `FAILED`、通知「取消超时，尚未确认完成；未完成批次已保留。」、helper 退出（exit 1），下次点该存档显示「上次取消尚未完成」。**该强制超时路径为设计+单测，E2E 待验证**（`cancelRunning` 通常毫秒级，未用真实卡 >20s 的 Git 端到端验证）。
- 之后重开游戏点这个存档 → 无活跃 helper 且有未完成 journal → 进入下面的「分片推送未完成」界面（不是正常门禁）。

### 点受管存档时的判定顺序（`CANCEL_PENDING` → 活跃 helper → 未完成 journal → 正常门禁）

1. **journal `CANCEL_PENDING`** → 显示「**上次取消尚未完成**」界面（优先于一切；不 `startSync`、不打开世界）。
2. 否则若有**活跃 helper**（外部遗留的 `WAITING`；或任意 `GAME_EXITED`/`SYNC_BEGIN`/`PUSHING`，包括本进程的 resume helper；本进程自己的 `WAITING` 不算）→ 显示「存档正在后台同步推送」**冲突界面**（见[冲突保护](#后台推送期间再次进入同一存档冲突保护)）。
3. 否则若 journal 处于未完成（`ACTIVE`/`TIMED_OUT`/`INTERRUPTED`/`FAILED`）且 helper 已不在 → 显示「**分片推送未完成**」界面。
4. 否则走正常同步门禁（20 秒更新检查等）。

### 「分片推送未完成」界面

标题「**分片推送未完成**」（窗口标题 `SaveSync · 分片推送`）。正文：「存档 [X] 的分片推送上次未完成（状态：<中文标签>；**已推 k/N 批，剩余 m 批约 X，预计继续推送约 T**）。为避免读写冲突，暂不能进入该存档。」按钮只有：

- **「继续推送并返回」**：在后台启动 helper 续推剩余批次/剩余改动（`--resume`，不等待完成，立即返回存档列表；时限按剩余字节估算，见下）。**期间再次点击该存档会显示「存档正在后台同步推送」冲突界面**（可等待或取消后台推送）；helper 完成后再次点击按终态走（完成 → 正常门禁；又超时/失败 → 再次显示本界面）。
- **「取消推送」**：不再续推剩余批次；把本次未完成计划标 `CANCELLED`（未推批次 → `CANCELLED`）并返回存档列表；**不打开世界**；下次点击走正常门禁（之后正常同步/autoPush 可能补推剩余本地提交）。若此时检测到 helper 活跃，则**不改 journal**，提示返回列表后重新点击走冲突界面（在冲突界面选择等待/取消后台推送）。
- **Esc/关闭**：仅返回存档列表，**不改变 journal**（下次点击仍显示本界面）。

若启动续推失败或写 journal 失败：显示「无法启动后台续推」/「无法取消未完成的分片推送」+ 原因（journal 未改变），按钮「重试」「返回存档列表」。

### 「上次取消尚未完成」界面

标题「**上次取消尚未完成**」。正文：「存档 [X] 的上次后台推送取消尚未确认完成（状态：CANCEL_PENDING；已推 k/N 批，剩余 m 批约 X；继续取消最长等待 T）。为避免读写冲突，暂不能进入该存档。」按钮：

- **「继续取消并返回」**（取消语义修复后）：先重读 journal/state——若 journal **已非 `CANCEL_PENDING`**（helper 已收尾/终态）→ 按终态给准确结果并返回（`COMPLETED`→“后台同步已完成（远端已包含本次提交）”；`CANCELLED`→“后台同步已取消（已确认进行中批次未写入远端）”；其它→“后台推送已结束但未完成”）；若 helper 已退出/无活跃 → 把 journal 标 `CANCELLED` 并返回；若 helper 仍存活非终态 → 再发取消请求（新 requestId），界面切到标题「**正在确认取消后台推送…**」+ 底部动态「等待取消回执：剩余 X.X 秒（最长 N 秒）」+ 按钮「返回存档列表」；正文说明后台**先清理推送进程树并只读对账远端**；最多等待 `cancelSeconds(剩余字节)`（20–180 秒，覆盖清树/对账耗时；非阻塞、期间不进入世界）。`tick` 每约 150 ms 轮询：journal 离开 `CANCEL_PENDING` → 按终态结果返回；收到匹配 ack `CANCELLED`/`ALREADY_DONE` 时**先复核 journal 是否终态**——是则按终态；若 helper 已退出而 journal 仍 `CANCEL_PENDING`：`CANCELLED` → `markCancelled` 补标后返回，**`ALREADY_DONE` 不误标 `CANCELLED`**（保留 journal，返回后门禁复核）；helper 仍存活则继续等 journal 落盘；无匹配 ack 且 helper 已死/终态 → 复核终态，仍 pending 则 `markCancelled`；到 `cancelSeconds` 先最后复读，仍非终态或 ack `CANCEL_FAILED`/`NOT_RUNNING` → **保持 `CANCEL_PENDING`**，提示“后台可能仍在清理进程树/只读对账；不会宣称已取消”，返回列表（下次点击仍显示本界面）。**所有结果都返回列表、不自动打开世界**；用户重新点击后才重新走门禁。
  - 说明：`markCancelled` 只用于“无活跃 helper / helper 已退出且 journal 仍 pending”的确认；若核心对账（`PushBatcher.reconcileCancelled`）确认**远端已包含本地 HEAD**，helper 会写 `COMPLETED` + ack `ALREADY_DONE`，此时绝不标 `CANCELLED`。**`CANCELLED` 的语义 = 进程树已清理 + 只读对账确认进行中批次未写入远端**（之前已 `PUSHED` 的旧批保留计数 k/N，不可 force 撤回）。
- 等待期间可点「返回存档列表」离开（状态仍 `CANCEL_PENDING`，下次再来）；若记录已不存在/已损坏/已是终态 → 视为无未完成推送，直接返回列表；写 journal 失败则提示「无法确认取消完成」并保持 `CANCEL_PENDING`。
- 失败情形（启动续推失败/写 journal 失败/无法发送取消请求等）显示「无法启动后台续推」/「无法取消未完成的分片推送」/「无法继续取消」/「无法发送取消请求」/「无法确认取消完成」+ 原因，按钮「重试」「返回存档列表」；journal 不被破坏（仍为原 phase）。

### 超时/取消估算（`HelperTimeouts`，模组与 helper 共用）

| 用途 | 公式 | 范围 |
| --- | --- | --- |
| 续推总时限 `resumePushSeconds(remainingBytes)` | `30 + ceil(剩余字节 / 512 KiB)` | 30–3600 秒（作为 `--resume --timeout-seconds` 传给 helper） |
| 取消等待上限 `cancelSeconds(pendingBytes)` | `20 + ceil(剩余字节 / 16 MiB)` | 20–180 秒（“继续取消”时等待 ack 的上限） |

### 边界（务必记住）

- **已经成功推送的批次不可撤回**：不会 force push、不改写远端已推历史；取消/超时只中止**当前与后续批次**。
- **本地提交保留**：已创建的 commit 不会丢；下次正常 `autoPush`/`AHEAD`/`retry` 可能会把剩余本地提交补推上去。**想彻底不自动推**：设 `[general].autoPush=false`（同时不启动 helper；仅手动 `/savesync push`/`retry`）。
- **取消不是回滚**：已推的提交、已应用的拉取更新都不会撤销。
- 未推的剩余**工作区改动**在续推（`--resume`）时会被继续提交/推送（与正常 autoPush 相同规则：排除规则、分批、不 force）；若你手动改了存档，续推会把它们也提交——不想推就先别点「继续推送并返回」。
- **取消后的远端一致性（2026-12-30 E2E 发现 → core-h 已修复 → G 组回归 PASS → G 组回归 PASS、最终 jar 实机复测 pending 锁屏）**：E2E 实测曾发现，慢 `pre-receive`（服务端 hook 很慢）期间取消后，`receive-pack`/hook 子进程继续运行，hook 结束后**远端 `main` 仍被更新**（旧候选 `EC4F24BC`）。**修复**：取消时递归杀 **Git 进程树**并等待整树退出 + 取消后**只读对账远端**：若远端已包含该批（post-receive 窗口/已推成功）→ 对账为已推送（`COMPLETED`+`ALREADY_DONE`、`DONE`/`NO_CHANGES`、exit 0），**不出现“已取消 + 仍待推”**，也不重复 push；只有确认进行中批次未写入远端才 `CANCELLED`+`CANCELLED`（部分已推时 `已推 k/N 批`/remaining 按实际修正）；**对账不确定（`outcomeUnknown`，如 `ls-remote` 失败）→ ack `CANCEL_FAILED`、journal 保持 `CANCEL_PENDING`、state `FAILED`、exit 1，不宣称已取消**——下次点该存档显示「上次取消尚未完成」，点「继续取消并返回」等 `cancelSeconds`（20–180 秒）再对账；仍超时/`CANCEL_FAILED` 则保持 `CANCEL_PENDING` 回列表；无活跃 helper 时用户「继续取消」→ `markCancelled`→`CANCELLED`（此时无进程再写；远端实际状态由下次 fetch/门禁校正）。回归：test-h **G-03**（慢 pre-receive 取消→等过 hook→远端/origin main 不变、无残留进程、本地提交保留、重试成功）**PASS**、**G-04**（post-receive 对账为已推送、重试 noChanges 不重复 push）**PASS**（`run-g5-180549`）。**自动化 G 组与最终全量（159/159）已通过；最终 jar `C88F1EC6…` 的 180s 慢推取消实机复测因桌面锁屏尚未完成（e2e-h 待解锁，结果以 E2E-REPORT §14 终稿为准）**——实机复测完成前不要把“点取消后远端一定不变”当作已实机确认。
- 待验证：journal/续推/续取消的**真实客户端**流程由 e2e-h 用新 jar 实测；本节的界面文案来自 `PendingPushScreen`/`PendingPush` 实现，若与实机略有差异以实机为准；`test-logs/helper/`、`HELPER-NOTES.md` 有 core-h 的 harness 证据（以最终报告为准）。

---

## 归档重开（Archive & Reopen）

**一句话**：把一个受管存档的当前快照打包成 GitHub Release 的多个 zip 附件（单个 release 多个 ≤2 GiB 附件，可超过仓库/单文件限制），然后把存档仓历史重写成**一个没有父提交的单提交 C** 并强推；其他设备看到归档序号变大时，可选择「强行覆盖本地并继续」（自动备份旧存档）或「取消」。**这是重写历史的不可逆操作**，只在确实需要时用（例如仓库历史/体积过大、想“归档旧历史、从当前快照重新开始”）。

> 设计契约见 [ARCHIVE-REOPEN.md](ARCHIVE-REOPEN.md)；Workflow 细节见 [ARCHIVE-WORKFLOW-NOTES.md](ARCHIVE-WORKFLOW-NOTES.md)；权限与安全见 [SECURITY.md](SECURITY.md)；部署/仓库设置见 [DEPLOYMENT.md](DEPLOYMENT.md)。**真实运行/验证状态以最新 TEST-REPORT、ARCHIVE-TEST-REPORT、E2E-REPORT 与 `build-release.log` 为准**——本节的自动/实机验证范围见文末「验证状态」。

### 先想清楚：它会改变什么

- **远端 `main` 历史被重写**：旧历史不再在 `main` 上（不保留 backup 分支）；归档 zip 是恢复手段，Release tag 指向单提交 C。旧本地历史在重开后也不再是 `main`。
- **其他设备**下次点这个存档时，SaveSync 会检测到 remote 归档序号更高 → 提示「强行覆盖本地并继续」或「取消」；强行覆盖会**自动备份**旧存档到 `<gameDir>/savesync-archive-backups/`，确认后不可取消。
- **公开存档仓（Structure-1）的 Release、tag、附件 zip 与仓库内容一样公开可下载**（zip 就是存档快照）；归档前请确认可接受。
- 需要 token 具备 Actions/Workflows 与 Contents 写权限、仓库 Actions 已启用、Workflow permissions=Read and write、`main` 没有禁止 force-push 的保护；详见下文「权限与仓库设置」与 SECURITY。
- **确认后不能取消**；中途失败/超时/退出游戏后由后台 worker 续跑/重试；目标存档在整个归档完成前被挡住不能进入。

### 前置条件（命令前）

1. 目标必须是**受管**存档（origin 在 allowlist 且非 PUSH_BLOCKED），且**不是当前打开的世界**——命令只能在**别的世界内**输入；对当前世界执行会得到红字「不能在要归档重开的存档内执行…」。
2. 目标当前**没有活跃 helper、没有未完成 push journal、没有进行中的 archive op**（否则聊天栏报错，不开窗）。
3. 目标**工作区必须 clean**（无未提交改动；归档不会自动 stash/commit）；**本地不能落后/分叉**（远端 `main` 必须是本地 `HEAD` 的祖先；本地 ahead 允许——归档会包含本地新提交）。不满足时 worker 在 `PREPARING` 阶段 `FAILED` 并提示先同步/提交，**无远端副作用**。
4. 远端默认分支已包含 `.github/workflows/savesync-archive.yml`（Structure-1 已预置；其他仓库/新设备见 DEPLOYMENT）；否则 workflow 无法派发 → `FAILED`（不改 main）。
5. `[archive].enabled=true`（默认）。设为 `false` 时**命令提示禁用**；门禁仍识别活跃归档 op 并挡住；但不再发起远端 seq 预检/不提示 ADOPT（已有活跃 op 仍挡到终态）。

### 命令与 5 秒确认窗

- 命令：`/savesync archive <存档名>`（别名 `/savesync archive-reopen <存档名>`；存档选择器同其他命令：名称 / `list` 序号 / 完整路径）。只能在世界内输入，目标不能是当前世界。典型做法：进入**另一个世界**（或临时开一个无关的世界）后执行，对目标存档归档；执行后可退出游戏让 worker 在后台继续。
- 命令校验顺序与**聊天栏红字原文**（任一不过：不开窗、不写文件、不做修改）：`[archive].enabled=false` →「归档重开已在配置中禁用（[archive].enabled=false）；如需使用请先在配置中开启。」；非世界内 →「归档重开只能在打开某个存档的世界内执行：请先进入一个【不是归档目标】的存档世界，再输入 /savesync archive <存档名>。」；缺目标 →「缺少目标存档名。用法：/savesync archive <存档名>…」；找不到 →「找不到存档「X」：请检查存档名（或先用 /savesync list 查看受管存档）…」；未受管 →「存档「X」未受管（origin 不在 managedRemotes、或被 pushBlockedRemotes 禁写、或无 .git），不能归档重开。」；目标是当前世界 →「不能在要归档重开的存档内执行：目标「X」正是当前打开的世界（当前世界名）。请先退出该存档，进入另一个存档的世界后再执行 /savesync archive X。」；已有活跃归档 op →「存档「X」已在归档重开中（存在未结束的归档/覆盖操作）；请等待其完成（或失败/取消终态）后再试。」；有活跃 helper →「存档「X」有后台同步 helper 正在处理；为避免读写冲突，请等待其结束或先在存档列表取消后台推送，再归档重开。」；有未完成 journal →「存档「X」有未完成的分片推送记录；请先进入该存档处理“继续推送/取消推送”，再归档重开。」
- 命令通过检查后弹出**确认窗**（窗口标题 `SaveSync · 归档重开确认`，主标题 `归档重开确认（ARCHIVE）`），显示：`目标存档：X`；`当前本地归档序号：N　→　本次分配 seq=N（新单提交内的 savesync-archive-seq.txt 写入 N+1）`；`预计 tag：<seq>-<C_sha>-<git user.name>-<yyyy-MM-dd-HH.mm>`（附注：`<C_sha>` 由 worker 构造单提交 C 后确定；时间为发起时本机本地时间；实际 tag 以 worker 为准）；**两阶段流程**：① 归档——构造无父单提交 C（当前存档快照 + workflow + seq），分片上传到临时 ref，触发 GitHub Actions 生成 Release（多个 ≤2 GiB 附件 + SHA256SUMS）；只有 Release 成功产出后才进入下一步；本阶段失败/超时不会改动远端，也不会重置本地；② 重开——确认 Release 就绪后，用单提交 C 强制推送覆盖 `origin/<branch>`（`FORCE_PUSHING`，不可取消），随后把本地 `main` 重置到 C 并校验工作区一致；旧历史不再保留在 `main`（归档 Release 即备份）。
- **重要提示**（确认窗原文要点）：确认后【不可取消】；归档/覆盖期间该存档被门禁锁定，**不能进入，也不会启动后台推送 helper**；worker 是独立进程——游戏退出/被杀后会继续，若 worker 中断/超时，重启游戏或再次操作会自动续跑（state 幂等恢复）；要求本地工作区 clean（有未提交改动会失败并提示先同步）、本地不能落后/分叉于远端、目标不能是当前打开的世界；其他设备下次进入会看到“远程已归档重开”，可选择取消或强行覆盖本地（旧存档自动备份到 saves 外）；点「取消」或 Esc 不会做任何修改。
- 按钮：**「取消」**（或 Esc）——什么都不做，直接返回游戏；**「继续」**——**从确认窗打开起算需等待 5 秒**（防误触）：等待时按钮显示「继续（N 秒）」并禁用，提示「请先阅读以上说明：「继续」按钮还需等待 N 秒才可点击（防止误触）。」；5 秒后按钮变为「继续」，提示「已可点击「继续」；确认后将立即开始，且没有取消入口。」。倒计时不因重绘/失焦重置；重开窗口重新计 5 秒。
- 点「继续」后：写 op（`QUEUED`，预留 seq）→ 启动后台 worker → 聊天栏 INFO `[X] 归档重开已开始（ARCHIVE，seq=<seq>）：…后台将先发布 Release，成功后才强推单提交；期间该存档不可进入、确认后不可取消；游戏退出后可续跑；日志：<gameDir>/logs/savesync-archive.log`；**确认后不可取消**。失败时：入队失败 → 界面红字标题「归档重开未能开始」+「重试」/「关闭」+ 聊天 ERROR；已入队但 worker 未启动 → 标题「归档任务已入队，但后台 worker 未启动」+「重试启动 worker」/「关闭」（不重复入队；目标仍被 Block）。
### 后台 worker：怎么跑、在哪里看

- 独立 JVM：`dev.savesync.archive.ArchiveWorkerMain`（由 `ArchiveLauncher.ensureWorker` 在确认归档/覆盖或游戏启动扫描到非终态 op 时启动；轻量 JVM `-Xms16m -Xmx96m -XX:MaxMetaspaceSize=96m -XX:CompressedClassSpaceSize=32m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Dfile.encoding=UTF-8`；detach、不 waitFor；**不占游戏线程/不阻塞渲染**）。worker 日志：`<gameDir>/logs/savesync-archive.log`；操作状态目录：`<gameDir>/config/savesync/archive/`。
- **存档列表（`SaveSyncScreen`）**：归档 op 活跃时行内显示 `· 归档重开中（<阶段>）` 或 `· 正在覆盖本地（<阶段>）`；选中提示“此存档归档重开中（…）：不可进入、不可打断；请等待归档/覆盖完成（或失败）后再点击该存档。”；手动拉取/推送/重试/初始化按钮禁用；`/savesync pull|push|retry|init` 红字拒绝「存档「X」正在归档重开（<mode>，阶段：<phase>）；归档/覆盖期间不可进入、不可打断，暂不能执行 <op>。请等待其完成（COMPLETED）或失败（FAILED）后再试。」；启动补推/退出自动推送/启动 helper 遇活跃 op 会跳过该存档。
- 状态文件：每存档一个 `<repoKey>.op.json`（`repoKey` 复用 helper 规则：仓库绝对路径规范化后的 SHA-256 前 16 位 hex；终态 op 保留不删）；`worker.lock`（纯文本 `pid`/`startedAtMs` 两行）保证同一时间只有一个 worker——抢不到锁的 worker 短暂重试（约 6 秒）后退出；队列扫描 stateDir 下**非终态 op**，按 `createdAtMs` 升序**单进程串行**处理；无待办即退出。多个目标排队时逐个完成。
- **游戏进程存活时**：worker 的每一步**不设超时**（上限约 24 小时；可慢慢跑）。**游戏进程退出后**（或测试用 `--no-parent-wait`）：从下一个分片/步骤/轮询开始，每步**单独**重置超时 = `--timeout-seconds`（= `[archive].chunkTimeoutSeconds`，默认 **1800 秒** = 30 分钟，范围 **60–7200**）。超时只是**保存 state（保持 active 原 phase）后退出**（**不发失败结论、不改 main**）；下次启动游戏/后续 worker 自动从 state 续跑。
- **续跑时机**：确认归档/覆盖时立即启动；**游戏启动时 `SaveSyncRuntime.start()` 发现 `ArchiveStore.listActive(gameDir)` 非空会自动 `ensureWorker`**（先查 `workerAlive`/`worker.lock`：已有活 worker 直接复用不重复 spawn）；所有目标共用队列。强杀/崩溃/关机后，**重新启动游戏**即可续。启动补推/退出自动推送/启动 helper 遇到活跃 archive op 也会跳过该存档。
- 说明：worker 依赖游戏进程拉起与 token 来源（`--token-file`/`--token-env`）；**游戏完全关闭后没有常驻守护进程**——下次启动游戏才续；用 token 文件最稳（环境变量在游戏退出后可能不再可用）。归档/覆盖进行中目标会被门禁挡住，不能进入。**core 侧只提供 worker/锁/队列，不负责在游戏启动时自动拉起**——由 mod 的 `ArchiveLauncher.ensureWorker` 负责（确认/覆盖时与启动扫描到非终态 op 时）。
- **worker 参数（排障/高级；一般无需手改）**：正式由 `ArchiveLauncher` 传入 `--game-dir <abs> --parent-pid <pid> --timeout-seconds <N> --token-file <abs> --token-env <NAME> --tray true --workflow savesync-archive.yml --branch <目标分支> --dispatch-ref main --allowed-remote <managedRemote>…`（+ 可选 `--push-blocked-remote`/`--allow-public-remote-sync`）；测试/演练另有 `--api-base <url>`（默认 `https://api.github.com`）、`--owner`/`--repo`、`--part-mib`、`--chunk-bytes`、`--poll-ms`、`--tray false`、`--no-parent-wait`、`--log-file`、`--dwell-seconds`。`--branch` 可非 main（如测试分支 `archive-e2e`），`--dispatch-ref` 默认 `main`（workflow 文件所在默认分支）；token 仅经 `--token-file`/环境变量，不进 argv 输出/日志/state。
- **阶段**（`op.phase`；`ArchiveBlockScreen` 显示中文标签）：`QUEUED` 排队等待 → `PREPARING` 准备归档快照 → `UPLOADING_CHUNKS` 上传归档分片 → `DISPATCHED` 已触发 Release 工作流 → `WAITING_RELEASE` 等待 Release 产出 → `RELEASE_READY` Release 已就绪 → `FORCE_PUSHING` 强制推送单提交 → `FINALIZING` 完成收尾 → **`COMPLETED`**；失败 **`FAILED`**；确认前取消/未开始 **`CANCELLED`**。除终态（`COMPLETED`/`FAILED`/`CANCELLED`）外都算 **active**：目标被挡、不可打断；只有终态后才可再进（`FAILED` 后可重新执行命令再归档）。

### 两阶段到底做了什么

**阶段 A：构造并发布归档（不改 main）**

1. **构造单提交 C（`PREPARING`）**：worker 取目标存档当前快照，用 git plumbing（临时 index / `write-tree` / `commit-tree`）构造一个**无父提交（root/orphan）**的 commit **C**：tree = 当前受管工作树文件 + 保留的 `.github/workflows/savesync-archive.yml` + `savesync-archive-seq.txt`（内容 = `seq+1`），不含 `.git`。C 的 SHA 在发布前已知；tag、Release、最终 `main` 都指向同一个 C。不 checkout 旧历史到工作区。
   - **归档 zip 内容 = C 的受管快照**，但**排除** `.git/`、`.github/`、`savesync-archive-seq.txt`（控制/工具元数据）；`voxy/`、`logs/`、`session.lock`、`crash-reports/` 等仍沿用受管排除规则**不进 zip**；zip 是**仓库快照**（含 `.gitignore`、`.sync-chunks` 等受管文件，**不是** git bundle、解压出来没有 `.git`）。
   - **归档序号文件** `savesync-archive-seq.txt`（存档根目录、受管/随提交）：十进制非负整数，默认 **0**（缺失/非法按 0 读）。本次用**旧序号 `seq`** 作 tag 与 zip 前缀；成功后 C 内该文件写 `seq+1`，本地工作区也变为 `seq+1`。**失败/取消：不改变本地根目录 seq 文件、不改变远端 main、C 不发布**；失败可能留**空号**（下次分配 `max(根目录值, 上次失败预留值)`；成功即 +1）。
2. **上传分片对象（`UPLOADING_CHUNKS`）**：在临时 ref `refs/savesync-archive/<runId>` 上分片推送 C 的快照对象——分片提交链（每片一个临时 commit，父=上一片；每片含前 i 片的累计树；**分片字节默认 256 MiB** `--chunk-bytes`；每片独立 push，成功即持久化该片 commit SHA/状态；最后把 C 推到该临时 ref）。超时/被杀后重跑：先 `git ls-remote origin <stagingRef>`——远端已是 C → 跳过；是某片 commit → 从下一片续；未知 → 从 0 重推（**仅临时 ref 用 force**，不动 main）。**不改 main**。
3. **派发 Actions、等 Release（`DISPATCHED` / `WAITING_RELEASE`）**：调用 GitHub API `POST /repos/{owner}/{repo}/actions/workflows/savesync-archive.yml/dispatches`（`ref`=默认分支；inputs：`target_sha`=C、`source_ref`=临时 ref、`archive_seq`=seq、`tag_name`、`requester`=原始 `git config user.name`、`part_mib` 默认 1800（仅测试可调）、`run_id`）。先按 `display_title == "SaveSync Archive <tag>"` 查询是否已有同名 run → 有则复用、不重复派发；轮询 run 状态（约 5 秒一次）；成功后 `GET releases/tags/<tag>` 确认 Release 存在并至少含 1 个 `<seq>-part-` 附件，保存 `releaseId`/`releaseUrl`。
   - **工作流（`.github/workflows/savesync-archive.yml`）**：`name: SaveSync Archive`、`run-name: SaveSync Archive <tag>`、仅 `workflow_dispatch`、`permissions: { contents: write }`、`runs-on: ubuntu-latest`、`timeout-minutes: 120`、同名 tag 串行（concurrency，不取消进行中的）。步骤：校验输入（`target_sha` 40 位小写 hex、`source_ref` 以 `refs/savesync-archive/` 开头且指向 target、`archive_seq` 十进制、`tag_name` 必须匹配 `[test-<id>-]<seq>-<sha40>-<user>-<yyyy-MM-dd-HH.mm>` 且 seq/sha 与输入一致、user 1–40 字符、总长 <100、git 合法；`requester` 可选；`part_mib` 默认 1800、范围 1–1999）→ `git fetch --no-tags origin "$SOURCE_REF"` + `git checkout --detach "$TARGET_SHA"`、验证 `HEAD==target`、clean、**target 必须是 root commit（无父）**、C 必须含 `.github/workflows/savesync-archive.yml` 与 `savesync-archive-seq.txt`（值 == archive_seq+1）→ `git archive --format=zip HEAD -- . ':(exclude).github' ':(exclude)savesync-archive-seq.txt'`（`.git` 不被收录；voxy/日志等不在 C）→ `unzip -tq` 完整性 + 逐文件数核对（zip 条目 == tree 文件数 − 被排除的 `.github/` 与 seq）→ `split -b <part_mib>MiB --numeric-suffixes=1 -a 3 --additional-suffix=.zip` → `<seq>-part-001.zip`… → `<seq>-SHA256SUMS.txt`（`sha256sum` 标准格式：`<64hex>␠␠<相对文件名>`，仅列分片）→ 校验每片 `0 < size < 2,147,483,648` 且 ≤ part_mib、片数 ≤999（+ SHA256SUMS = ≤1000 assets）、`cat` 重组 SHA-256 == 合并前 archive SHA-256 → 检查 tag 不存在且 releases 列表（含 draft）无同名（否则任何远端副作用之前失败）→ **发布流程（v3）**：`RELEASE_ARMED=1` 后先用 API `POST /repos/{owner}/{repo}/git/refs` 创建 **`refs/tags/<tag>` → C**（校验返回 ref/object.sha）→ `POST /repos/{owner}/{repo}/releases` 创建 **draft**（tag_name=tag、target_commitish=C、name=`SaveSync Archive <tag>`、body=notes、draft=true）并**直接从响应取 release id**（不再按 tag 查 draft——v2 的失败原因）→ 用 **python3** 流式上传（`uploads.github.com/repos/<owner>/<repo>/releases/<id>/assets?name=…`，先 parts 后 SHA256SUMS，失败重试 4 次）→ `GET /releases/<id>/assets` 逐个核对 name/size/state=uploaded/digest==`sha256:`+SHA256SUMS → `PATCH /releases/<id> {draft:false}` 发布 → `GET /releases/tags/<tag>` 核对 + `ls-remote refs/tags/<tag>`==C → 打印 `SAVESYNC_ARCHIVE_SUMMARY_BEGIN {json} … END` 摘要。**失败清理**：输入/校验阶段失败=无远端副作用；进入发布阶段前 arm，step 的 EXIT/INT/TERM trap + 末尾 `always()` fallback：删除同名 release（含 draft，按 id）、**仅当远端 tag 指向 target_sha 才删除 tag**（避免误删他人 tag）、复查并打印 `cleanup verified: no release and no tag remain for '<tag>'` 或 `::warning::cleanup incomplete`；不删临时 ref（worker 负责）。**同名陈旧 draft/tag 会让后续同名归档被拒**（需手动清理）。详见 [ARCHIVE-WORKFLOW-NOTES.md](ARCHIVE-WORKFLOW-NOTES.md)。
   - 失败（run `failure`/`cancelled`/`timed_out`，或 Release 不存在/无附件）→ 清理临时 ref（及力所能及的半成品 release）→ **`FAILED`**，托盘/日志「归档重开失败：<原因>；未改动 main」——**绝不进入强推阶段**。

**阶段 B：单提交强推（`RELEASE_READY` → `FORCE_PUSHING` → `FINALIZING` → `COMPLETED`）**

4. Release 确认就绪后，`git push --force origin C:refs/heads/<branch>` 把 C 强推到 `main`（C 已在临时 ref 上、对象已齐）。成功后本地 `reset --hard C`（仅目标存档；此时目标被挡、无活跃 helper、未打开世界），然后 best-effort 删除临时 ref。
   - 此阶段**不可取消、无用户可见取消入口**；父进程死后的超时/被杀按上述重试；重试前先 `ls-remote origin refs/heads/<branch>`：若已是 C → 视为成功跳过；否则重推。任何步骤失败且重试仍失败 → 保持 active/记录，**不宣称完成**；目标继续被挡，重启自动续。
5. 收尾校验：本地 `HEAD == C`、`seq` 文件 = `seq+1`、工作区 clean → 写 `COMPLETED` → 托盘通知成功 → worker 继续队列/退出。之后目标可进入（remote seq == local seq → 正常门禁，应 `UP_TO_DATE_CLEAN`）。
6. 重开成功后：本地 `main`=C、工作区=C（`savesync-archive-seq.txt`=`seq+1`）；旧本地历史不再在 `main`；不保留远端 backup 分支。**归档 tag 指向 C**（`git ls-remote --tags` 可查）。

### 归档后怎么恢复（合并 zip → 存档）

Release 附件（同一个 release）：`<seq>-part-001.zip`、`<seq>-part-002.zip`、…、`<seq>-SHA256SUMS.txt`。**这是仓库快照 zip，不是 git 仓库**：解压出来就是一个存档目录（含 `.gitignore`、`.sync-chunks` 等；**没有 `.git`、没有 `.github`、没有 seq 文件、没有 `voxy/`**）。Release 标题 `SaveSync Archive <tag>`，notes 标题 `# SaveSync 归档快照 · <tag>`，含归档信息表（tag、archive_seq（C 内 seq=seq+1）、target_sha、requester、UTC 创建时间、repo、part_mib、分片数、合并后 zip 大小/SHA-256、run URL）、附件表（每片文件名/字节/MiB/SHA-256）与恢复步骤。`<seq>-SHA256SUMS.txt` 是 `sha256sum` 标准格式（`<64hex>␠␠<相对文件名>`，仅列分片），可在包含这些分片的目录里 `sha256sum -c <seq>-SHA256SUMS.txt`。

1. 在 Release 页下载**所有** `part-*.zip` 与 `<seq>-SHA256SUMS.txt` 到同一目录（保持原文件名/编号）。
2. **合并**（按编号顺序全部列出）：
   - Windows 命令提示符（cmd）：`copy /b 0-part-001.zip+0-part-002.zip+0-part-003.zip save.zip`（示例为 3 片；把实际所有分片都列上）。
   - Git Bash / Linux / macOS：`cat 0-part-001.zip 0-part-002.zip 0-part-003.zip > save.zip`。
3. **校验**（建议）：Git Bash/Linux `sha256sum -c 0-SHA256SUMS.txt`；Windows 可用 `certutil -hashfile 0-part-001.zip SHA256` 对照 `SHA256SUMS` 中每片的值。
4. **解压**：`unzip save.zip -d <临时目录>`（或用 7-Zip；注意中文路径/UTF-8；合并后的 zip 是普通 zip）。
5. **放入存档**：把解压出的内容放到 `<游戏目录>/saves/<存档名>/`（先备份现有目录；确保 `level.dat` 在存档根目录；若解压多了一层顶层文件夹，取里面那层）。这是离线恢复；正常多人轮玩/其他设备推荐用下面的 ADOPT，不必手工。
6. **voxy**：`voxy/` 被永久排除、不在 zip；按原规则由游戏重建，或从你本地的副本拷回 `voxy/`（本地运行文件 `logs/`、`session.lock`、`crash-reports/` 等也不在 zip，游戏会重建）。
7. **手工恢复出来的目录没有 `.git`**：它不是受管工作副本；要用 SaveSync 同步，请按 DEPLOYMENT 的导入步骤重新初始化/接入，或直接使用 SaveSync 的 ADOPT 流程让设备自动 clone 新单提交。

### 其他设备：remote seq 更高 → 覆盖本地或取消（ADOPT）

- 门禁预检（`ArchiveGatePolicy`）：在活跃 op / journal / helper 检查之后、正常同步门禁之前，若 `[archive].enabled=true` 且原门禁会运行（`enabled && autoPull`），后台只读预检 `ArchiveRemote.read(repo, branch, tokenFile)` 与 `ArchiveRemote.readLocalSeq(repo)`（**不 fetch 全仓**；本地/本地 bare 用 `git ls-remote` + `git -C <origin> show <sha>:savesync-archive-seq.txt`；GitHub 用 REST：`GET /git/ref/heads/<branch>` + `GET /contents/savesync-archive-seq.txt?ref=<branch>`（raw），404 的 seq 视为 0/缺失；认证/网络/分支不存在等 → `ArchiveException`）。`remoteSeq > localSeq` → 显示 **`ArchiveMismatchScreen`**（存档名、remote seq、local seq、警告）：按钮 **「取消（返回存档列表）」**（不做任何修改；下次点仍提示）与 **「强行覆盖本地并继续」**。ADOPT 的 worker 预检同样要求目标无活跃 helper/未完成 journal、`session.lock` 可锁。
- 点「强行覆盖本地并继续」→ 入队 `ADOPT`（记录 remoteSeq、remoteMainSha、runId）→ 启动 worker → 返回世界列表；期间点该存档被 `ArchiveBlockScreen` 挡住。**确认后不可取消**（取消只在确认前返回列表）。
- **ADOPT worker**：`git clone --depth 1 --single-branch --branch <branch> <originUrl> <gameDir>/savesync-archive-tmp/<repoKey>-<runId>`（带 token env；**不改写旧本地仓**）→ 校验 clone `HEAD==remoteMainSha`、seq==remoteSeq、是单提交 root、内容非空 → 把旧存档整目录 rename 到 **`<gameDir>/savesync-archive-backups/<saveName>-seq<localSeq>-<yyyyMMdd-HHmmss>`**（**必须备份**）→ 把 clone 目录 rename 到原存档路径 → 清理 state tempPath → `COMPLETED` → 托盘通知。
- 中断/失败：state 记录子阶段/`backupPath`/`tmpPath`，重启续跑；若已移走旧存档但新未就位 → 继续完成或回滚 backup；失败尽量恢复旧存档并 `FAILED`（下次点仍提示，因为 seq 仍不匹配）。成功后本地 seq=remoteSeq、`HEAD=remoteMainSha`、clean；下次点存档预检相等 → 正常门禁（应 `UP_TO_DATE_CLEAN`）。
- **备份目录不会自动删除**：确认不再需要后手动清理；需要回滚时把备份目录改回 `saves/<存档名>`（先移走新目录）。备份位置 `savesync-archive-backups` 在 `saves/` 之外（不会被动扫描为存档）。
- 预检读取失败/无网络：**交回原门禁**（其 20 秒更新检查会显示「无法连接 GitHub」等连接错误/超时），不会误开。`remoteSeq <= localSeq` 或远端缺失 seq（legacy）→ 原正常门禁；本地 seq 更高不会触发 ADOPT。

### 门禁顺序（点受管存档时，Archive 相关）

点受管存档 → `OpenGateCoordinator.tryIntercept`（均在 `startSync`/`openWorld` 之前）：

1. **⓪ 活跃 archive op（任何非终态：`QUEUED`/`PREPARING`/`UPLOADING_CHUNKS`/`DISPATCHED`/`WAITING_RELEASE`/`RELEASE_READY`/`FORCE_PUSHING`/`FINALIZING`）→ `ArchiveBlockScreen`（最高优先级；即使 `archive.enabled=false`、`autoPull=false`、`enabled=false` 也挡）**：窗口标题 `SaveSync · 归档重开进行中`，主标题「该存档正在归档重开，不能进入」，正文「存档 [X] 正在归档重开（<模式中文>，阶段：<中文阶段>）。\n不能进入，也不可打断。\n」+ 归档序号/tag/进度 message + 说明（归档模式先发 Release 再强推；ADOPT 先备份旧存档再换入；不可取消；不要强杀 worker/删 state；日志路径 `logs/savesync-archive.log`）；按钮只有「**返回存档列表**」（Esc/关闭同）。**不 startSync、不 openWorld**。
2. **① `CANCEL_PENDING`**（上次取消尚未完成）→ `PendingPushScreen(cancelPending=true)`。
3. **② 活跃写者 helper**（冲突界面 `HelperConflictScreen`）。
4. **③ 未完成 journal**（分片推送未完成 `PendingPushScreen(cancelPending=false)`）。
5. **④ 归档序号远端预检**（仅 `[archive].enabled=true` **且**原门禁会运行 `enabled && autoPull`）：先进 `ArchiveCheckingScreen`（窗口标题 `SaveSync · 归档重开 · 存档[X] · 世界尚未打开`；标题「正在检查归档序号…」；说明“正在向远端只读查询该存档的归档序号（不下载存档内容、不修改本地、不启动同步）…若查询失败/超时，将交回原有同步门禁处理（不会直接打开世界）”；按钮「取消（返回存档列表）」）；后台线程 `ArchiveRemote.read` 只读预检，结果回主线程：
   - `remoteSeq > localSeq` → **`ArchiveMismatchScreen`**（窗口标题 `SaveSync · 远程已归档重开`，主标题「远程已归档重开（归档序号不一致）」；正文「存档 [X] 的远端已归档重开：远端归档序号：… 本地归档序号：…；远端 <branch> 单提交：<短sha>（40 位 SHA：<full>）」+ 警告「若继续使用本地旧历史：会与远端分叉/冲突；本地未同步的提交与未提交改动不会被保留到新历史，可能被远端归档覆盖」+ 两个选择说明；按钮 **「取消（返回存档列表）」**（不做任何修改；下次点仍提示；Esc=取消）与 **「强行覆盖本地并继续」**（→ ADOPT；旧存档自动整目录备份到 saves 外；期间锁定；**无 5 秒倒计时**；确认后不可取消；失败尽量回滚；已入队仅 worker 启动失败时主按钮变「重试启动 worker」，不重复入队））。
   - 相等 / 均 0 / 远端缺失 seq（legacy）→ 继续原同步门禁。
   - 读取失败/无网络/超时 → **交回原同步门禁**（其 20 秒更新检查会显示「无法连接 GitHub」等连接错误/超时），不会误开。
   - 预检等待期间取消 → 回世界列表，不打开世界、不做修改。
6. **⑤ 原同步门禁**（20 秒更新检查/确认/错误等，见前文）。
- `archive.enabled=false`：命令禁用；仍识别活跃 op 并挡；**不做 seq 预检/不显示 Checking/Mismatch**（已有活跃 op 仍挡到终态）。`autoPull=false`/`enabled=false`：不做 seq 预检（不会提示覆盖本地），但活跃 archive op 仍挡。
- 预检是只读网络调用（本地 `ls-remote`/`show` 或 GitHub REST；超时：本地约 ≤20 秒、GitHub API connect 5 秒/请求 15 秒）；它不会下载存档内容、不改本地、不启动同步；失败不会阻止重试正常门禁，也不会在未确认时覆盖本地。
### Tag 名字与 `git config user.name`（重要）

- Tag 格式：**`<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`**，例：`0-<40 位 C 提交 SHA>-SaveSync-2026-12-30-21.30`。
  - `seq` = 本次分配的归档序号（旧序号；首次 `0`）；`C_sha` = 新单提交 C 的 40 位 SHA；时间 = 发起请求时**本机本地时间**（分钟精度，`yyyy-MM-dd-HH.mm`）。
  - **`tagUser` 用存档仓的 `git config user.name`（当前配置为 `SaveSync`），不是你的 GitHub 登录名/账号名。** 原因：① 需求明确要求用 git 配置用户名，仓内提交身份就是 `SaveSync`；② 不把 GitHub 账号名写进 tag（tag/仓库中不暴露账号）；用户已确认。若 `user.name` 含空白/`~^:?*[\\/`、`..`、`@{`、控制字符等 → 替换为 `-`、去首尾 `-.`、压缩连续 `-`、截断到 32 字符；空则 `SaveSync`。**原始（未清洗）名字**写进 Release notes 的 `requester`。tag 总长 <100。
  - **不要用 GitHub 用户名去核对 tag**；请看 `git config user.name`，或 Release notes 的 `requester` 字段。
  - 工作流校验 tag 时允许测试用的 `test-<id>-` 前缀（仅测试/演练；正常用户归档不带前缀，格式即 `<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`）。
- Workflow run 的 `display_title` / run-name：**`SaveSync Archive <tag>`**（用于按 tag 唯一查找/复用 run，避免重复派发）。Workflow 显示名 `SaveSync Archive`。
- 归档相关的 Release 名称/tag 与附件都以 `seq` 开头；首次归档 `seq=0` → tag `0-…`、zip 前缀 `0-part-…`、C 内 seq 文件为 `1`，成功后再归档会用 `1-…`。

### 权限与仓库设置（必须）

**token 需要的权限**（PAT；GitHub fine-grained / classic 的对应项）：

| 权限 | 级别 | 用途 |
| --- | --- | --- |
| Contents | **Read and write** | 推送临时 ref/分片对象、force push `main`、读仓库/Release |
| Actions | **Read and write** | 派发 workflow、查询 run 状态 |
| Workflows | **Read and write** | 更新/触发 `.github/workflows` 相关操作（GitHub 对 workflow 文件的写权限要求） |
| Metadata | **Read** | 基础只读（通常自动附带） |

- **不需要**：Administration、Secrets、Variables、Pages、Packages、Pull requests、Issues、Environments、Deployments、Members、Webhooks 等。不要给超出上表的权限；classic PAT 若只用 `repo` 全权会过大，建议 fine-grained PAT 按上表最小授权（并限定仅 Structure-1 仓库）。
- **`GITHUB_TOKEN` 只在 workflow 内使用**（workflow 仅声明 `permissions: { contents: write }`；用它先建 tag→C、创建 draft Release 并从响应取 id、流式上传附件、发布）；**你的 PAT 不会传入 workflow**（workflow 不引用 secrets/PAT；`actions: read` 也不需要——查询 run/release 的是 worker 用你的 PAT 做的）。worker 的 git/API 操作（推送临时 ref、派发 workflow、轮询 run、查 release、force push）用你的 token（经 `--token-file`/`--token-env` 注入，不写 argv/日志/state/release）。
- Token 的读取顺序与同步一致：环境变量（默认 `SAVESYNC_GITHUB_TOKEN`）优先，其次 token 文件；token 文件建议放 `<gameDir>/config/savesync-token.txt`（或你配置的绝对路径）。**归档 worker 在游戏退出后仍需 token**——用环境变量来源时，请确认退出后环境仍可用（多数情况游戏退出后子进程保留启动时环境；但用 token 文件最稳）。

**仓库设置**（Structure-1 或你的存档仓，Settings）：

- **Actions → General**：Actions 已启用（Allow all actions and reusable workflows，或至少允许本仓 workflow）；**Workflow permissions = Read and write permissions**。
- **分支保护**：`main` **不能开启 “Do not allow force pushes”**（否则 `FORCE_PUSHING` 会被拒绝、归档 `FAILED` 且不改 main）；可保留不阻止 force-push 的其它规则（如禁止删除）；建议允许管理员 bypass 或直接不对 main 设保护。
- 默认分支为 `main`，且 `.github/workflows/savesync-archive.yml` 在默认分支上；归档提交 C **保留** `.github`（下次归档仍可派发），但 zip **不含** `.github`。
- 公开仓说明：Structure-1 为公开存档仓 → Release/tag/zip 也公开；如不想公开，换用私有存档仓并更新 allowlist。

### 失败、空号与恢复（`phase` / `failureReason`；没有单独的 `outcome` 字段）

- **结果用 `op.phase` + `failureReason`/`message` 表达**（`ArchiveOp` **没有**独立的 `outcome`/`unknown` 字段）：
  - **`COMPLETED`** = 成功（release 已发布并校验、强推完成、本地 reset 校验通过、seq+1）；
  - **`FAILED`** = 明确失败，写 `failureReason`（+托盘/日志）；
  - **超时/被杀/可重试的网络失败** = **保持 active 原 phase**（`QUEUED`…`FINALIZING` 之一）、**不写失败结论**；保存 state 退出/等待，下次 worker 自动按 state 续跑；
  - `CANCELLED` = 确认前取消/未开始（实际流程只有确认前能取消）。
- 失败阶段与常见原因：`PREPARING`（本地落后/分叉、工作区 dirty、目标不可归档、缺 workflow/seq 异常、无 `.git`/非受管、活跃 helper 或未完成 journal、`session.lock` 被占）→ **无远端副作用**；`UPLOADING_CHUNKS`（网络/token/超时可续；明确错误 → `FAILED`）；`DISPATCHED`/`WAITING_RELEASE`（dispatch 失败、run 失败/超时/取消、Release 不存在、**缺 part 或 `SHA256SUMS` 附件**）→ 清理临时 ref/半成品 release/tag → `FAILED`，**不改 main**；`FORCE_PUSHING`（分支保护拒绝/网络）→ 可重试/续跑，main 可能仍是旧值或已是 C（重试先 `ls-remote` 判断）；`FINALIZING` 校验失败 → 不宣称完成。
- `FAILED` 是**终态**：不会自动续（只有强推前的失败才保证 main 未动；强推后失败可能 main=C 而本地未 `reset`——重启/再操作按 `ls-remote` 与 state 判断；以实际报告/日志为准）。`op.failureReason`/`message` 给原因；细分以 `logs/savesync-archive.log`、`savesync.log` 与 worker 托盘通知为准。重试方式：再次执行 `/savesync archive <名>`（新一次尝试；seq 取 `max(根目录值, 预留值)`，失败可能留空号）。
- 终态 `COMPLETED`/`FAILED`/`CANCELLED` 的 op 保留在 stateDir（门禁按 `active` 忽略）；同一存档重新归档会覆盖 op（新 runId）。`outcome` 一词若出现在别处，指的就是上面的结果语义（phase/failureReason），**`ArchiveOp` 无该字段**。
- 托盘通知（worker）：失败/超时/归档成功/覆盖成功，含存档名与原因；`traySupported=false` 时只写日志。模组侧聊天/门禁提示由 mod 实现。

### 限制（必读）

- **GitHub Actions 运行环境**：标准 `ubuntu-latest` runner 实测 `/dev/root` **145G total / 85G avail**（checkout 后；2.19 GB 快照峰值约 6–8 GB，余量充足；workflow 会打印 `df -h`；若未来托管规格变化以 step 日志为准）；**每次 run 都先 clone 默认分支（当前约 1.75 GB）再 fetch target**（小树也要数分钟）；当前规模（Structure-1 受管内容约 2,088.84 MiB / 4,231 文件级）默认 `part_mib=1800` 预计 **2 个分片**（`archive` 约 2 GB 级）；更大存档需评估磁盘、时长与 `part_mib`（默认 1800 MiB；范围 1–1999，仅测试可调）。
- **Release / job 限制**：**单个附件 < 2 GiB**（GitHub 硬限；workflow 校验每片 `< 2,147,483,648` 字节且 ≤ part_mib）；**单个 release 最多 1000 个附件**（分片 ≤999 + SHA256SUMS）；本 workflow **`timeout-minutes: 120`**（自设；GitHub job 上限约 6 小时）——当前 2 GB 级应在时限内，过慢/过大需拆分或增大 `part_mib`；同名 tag 串行、不同 tag 可并行（独立 runner，受账户并发限制）；公开仓标准 runner 免费；Fine-grained PAT 有过期时间；**同名陈旧 draft/tag 会让后续同名归档被拒**（需手动清理）；`actions/checkout@v4` 用 tag 未 pin SHA（供应链注意）。
- **归档容量/速度**：分片上传与 force push 都是大字节传输（当前约 2 GiB 级）；慢网/超时靠重试/续跑；`chunkTimeoutSeconds` 只约束父进程退出后的每步，游戏存活时无超时。
- **不会做的事**：不自动 stash/commit 脏工作区；不改写非目标存档；失败分支不改 main；不删除旧历史备份以外的东西（旧历史在 main 上不再可达，归档 zip 是恢复依据）；不保留远端 backup 分支；不把归档 zip 当作可继续同步的 git 仓库（没有 `.git`）。
- **需要联网/登录**：需要能访问 GitHub API + git（token）；Actions 运行也消耗 GitHub 侧资源；用户需保持 token 有效。无需保持游戏窗口打开（后台独立 JVM），但**游戏完全退出后没有常驻守护进程**——下次启动游戏才续跑；游戏退出后每步 `chunkTimeoutSeconds` 超时；关机/强杀后重启续。
- **TLS/代理**：worker 访问 GitHub API 时，**Windows 上 `ArchiveLauncher` 自动给 worker JVM 加 `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT`**（无需配置；Linux/macOS 不加；helper 不加）；企业自签根证书仍可能 `PKIX path building failed`——设 `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=<truststore>`（或把 CA 导入系统信任库）后重启游戏。确认系统能访问 `https://api.github.com`；`dispatch` 401/403 时查 token 的 Actions/Workflows 权限。
- **真实运行验证状态（截至 21:35）**：mock GitHub API + 本地 bare 的自动化验证 ≠ 真实 GitHub 端到端。**真实 GitHub 测试（lead 批准）仅在非 main 测试分支 `archive-e2e` 进行**：run1 `52755356828`（workflow v2）Package 成功、Publish 因 draft-id bug 失败→trap 清理、worker 失败路径/清理正确、main 未动；workflow-h 修复 v3（先建 tag→C、`POST /releases` 建 draft 从响应取 id、python3 流式上传并校验、发布）后 **run2 `52757949599` = COMPLETED**（C=`adf4db23…`、tag `0-adf4db23…-SaveSync-2026-12-30-21.15`、Release 503958906 published、assets `0-part-001.zip` 1.95MB + `0-SHA256SUMS.txt`、SHA256 一致、`archive-e2e`=C、**main `384914a` 未变**、本地 HEAD=C/seq=1/clean、trayShown=true）。**真实 ADOPT（CLI worker 路径）= PASS**：`ArchiveOldLocal`（旧 HEAD `bc9f08af…`/seq0）→ 备份 `savesync-archive-backups/ArchiveOldLocal-seq0-20261230-212314`（78 files、旧 marker 哈希一致）→ 换入 C/seq1（旧 marker 不在、单 root、clean）、trayShown=true。**正式 Structure-1 main 的归档/强推未做**；**真实客户端的 UI 操作（命令输入/5s 确认窗/取消/Block 屏/进入、Mismatch/ADOPT 屏、`archive.enabled=false`/`autoPull=false` 边角、托盘气泡视觉）因桌面锁屏尚未实机执行（BLOCKED by lock screen；已用 `ArchiveStore.enqueueArchive/enqueueAdopt`+`ArchiveWorkerMain` CLI 等价 op/worker 路径，不是 UI）**。**未验证项与实测范围以最新 `ARCHIVE-TEST-REPORT.md` / `ARCHIVE-WORKFLOW-NOTES.md` / `E2E-REPORT.md §16` / `build-release.log` 为准**；不要仅凭本节认为真实归档 UI/正式 main 归档已实机通过。

---
## 门禁确认界面的三种选择

出现「检测到本地存档有未提交改动」时，说明本地工作区有未提交改动（上次推送失败、手动改档、或另一台设备的本地修改），而远端**可能**有新内容。SaveSync **默认绝不覆盖**，由你明确选择：

| 你的情况 | 推荐选择 | 结果 |
| --- | --- | --- |
| 本地有想保留的改动，且想合入别人新推的内容（CASE 4：本地落后 + 脏） | **强制合并（保留本地改动）** | `stash push --include-untracked` → `reset --hard origin/main` → `stash pop`。不冲突则保留你的改动并进入世界，退出后重新分片/推送；冲突则**停在错误界面**（`STASH_CONFLICT`）——你的改动在 `git stash` 里，不会被丢弃，见[冲突处理](#强制合并冲突stash_conflict) |
| 本地有想保留的改动，但远端没有新内容（CASE 2：本地=远端 + 脏），或现在不想拉取 | **保留本地并进入（不拉取）** | 不改任何文件，允许进入；退出后 `autoPush` 会把本地改动提交推送。若是 CASE 4（远端有更新），你退出时推送可能因非快进被拒，需要之后先 pull 再 push；下次打开还会提示 |
| 本地改动不再需要（例如只是测试、或已备份），想直接对齐远端 | **覆盖本地（丢弃未提交改动，危险）** | 二次确认后 `reset --hard origin/main` → `git clean -fd`（不加 `-x`，保留被忽略的原大文件/`.sync-chunks` 里被忽略的对象）→ 按远端 manifest 覆盖大文件。**本地未提交改动不可撤销地丢弃**；只在确认不再需要时选 |
| 拿不准 / 想先备份 | **取消并返回存档列表** | 零改动，回到存档列表；先备份存档目录（复制整个存档文件夹）再回来决定 |
| 分叉（`DIVERGED`）或 fetch/认证失败（`ERROR`）且暂时无法解决 | 错误界面的 **仍要进入（不同步，不推荐；本次不自动推送）** | 不拉取直接进入；本次会话标记为离线跳过，**退出后不会自动推送，也不启动 helper**（避免扩大分叉/用旧状态覆盖）；之后需手动 `/savesync push` 或修好后重试 |

**建议**：CASE 4 选「强制合并」前，先把整个存档文件夹复制一份备份（几 GB 的存档复制很快）；出现 `STASH_CONFLICT` 时不要点任何清理 stash 的操作，先看日志里的 `git stash list`。

> 选择后门禁会**重新 fetch 并重算状态**（防止你确认期间远端又变化），这是正常的；这次重新拉取是一个**新的 20 秒计时周期**（默认）。若重算后仍是脏的，会再次出现确认界面（确认界面本身不计时）。在确认界面停留再久也不会触发「无法连接 GitHub」。

---

## 第一次同步：完整走一遍

前提：目标实例的存档**已受管**（例如 E 盘实验副本或以后适配好的 D 存档），已装模组、配好 token。

1. **备份**：首次启用自动同步前，建议把整个存档文件夹复制一份到别处（或压缩包）。
2. 启动游戏，等标题界面左下角出现「SaveSync 存档同步」；打开 `logs/savesync.log` 看 `启动扫描完成：… 受管 1 …`。
3. 标题界面 →「单人游戏」→ 选择存档 →「玩」。门禁出现并自动 `fetch` + 评估（**倒计时 20 秒 + 进度条 + 阶段文字**；点「取消」需确认；超时/连不上 GitHub 会显示「无法连接 GitHub」，只能重试或返回，不打开世界）：
   - 首次若本地与远端一致且干净：`NO_OP` 直接进入；
   - 若本地落后且干净：`FAST_FORWARDED`（快进到远端最新）后进入；
   - 若提示本地有未提交改动：按[门禁确认界面的三种选择](#门禁确认界面的三种选择)选择（此阶段不计时）；
   - 若旧游戏刚退出、helper 还在后台推送同一存档：先出现[冲突保护界面](#后台推送期间再次进入同一存档冲突保护)（等待/取消后台推送）。
4. 进入世界后正常玩。可随时在聊天栏执行 `/savesync status` 看状态（只读）。进入成功后后台已启动 helper（`logs/savesync.log` 的 `helper 已启动：pid=…`；`logs/savesync-helper.log` 出现 `STAGE=WAIT`）。
5. 玩完 → 暂停菜单 →「保存并退回到标题屏幕」。等几秒让集成服务器完全停止（日志出现 `Stopping server` / `All chunks are saved` 之类）。此时 `ServerStoppedEvent` 触发：若 helper 已启动且仍存活，`logs/savesync.log` 会出现 `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<路径>`——**还没推送**，继续下一步。
6. **退出游戏**（正常关闭游戏窗口/「退出游戏」，不是只退回标题）。游戏进程结束后，helper 检测到父进程退出（退出前每 `pollSeconds` 轮询；启动时先立即检查一次）→ 独立 `autoPush`：`logs/savesync-helper.log` 出现 `STAGE=GAME_EXITED → SYNC_BEGIN → SYNC_DONE → DONE`，`推送：成功（新提交 N 个，推送批次 1/1，…）`；本地 `HEAD` 与远端 `main` 前进到同一个新提交；右下角托盘显示「同步成功，已推送 N 个提交」或「无需推送」。
   - 若 helper 未启动/已死（如 `autoPull=false`、`helper.enabled=false`、helper 启动失败）：退回标题时进程内 `ServerStoppedEvent` autoPush 兜底，`logs/savesync.log` 出现 `世界已关闭，开始后台自动提交与推送…` 与 `推送：成功`；此时退回标题即完成推送。
7. **确认成功**：看右下角托盘、`logs/savesync-helper.log` 的 `STAGE=DONE`、`logs/savesync.log` 的 `推送：成功`，或执行（在游戏外）：
   ```powershell
   Get-Content "<游戏目录>\logs\savesync.log" -Encoding UTF8 -Tail 30
   Get-Content "<游戏目录>\logs\savesync-helper.log" -Encoding UTF8 -Tail 30
   git -C "<存档目录>" log --oneline -3
   git -C "<存档目录>" status --short
   git ls-remote https://github.com/Mr-J-D-J/Structure-1.git refs/heads/main
   ```
   本地 `HEAD` 与远端 `main` 相同、工作区干净 → 可以交给下一个人。如果 `推送：失败`/托盘“推送失败，本地提交已保留”，看[故障排查](#遇到这些状态怎么办)；本地提交会保留，下次续推。**只退回标题不退出游戏时，helper 尚未推送，不要换人。**
8. **启动时自动补推**：若上次退出时 push 失败，下次启动游戏后对 `AHEAD` 的受管存档会自动尝试补推；也可以重新打开该存档，门禁检测到 `AHEAD` 会先补推（helper 已经推送成功的部分不会重复）。

> 回到标题界面后聊天栏看不到消息（玩家不在世界内），**结果只在日志/托盘里**；也可以重新进入世界后 `/savesync status` 看“最近操作”。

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

1. A 正常退出世界（「保存并退回到标题屏幕」），**再退出游戏**（helper 存活时它要等游戏进程退出才推送；只退回标题不推）。
2. 等托盘出现「同步成功，已推送 N 个提交」/「无需推送」，或 `logs/savesync-helper.log` 出现 `STAGE=DONE` 与 `推送：成功（新提交 N 个，推送批次 x/x …）`。若 A 的 helper 未启动/已死/`helper.enabled=false`，则是退回标题时的进程内兜底：看 `logs/savesync.log` 的 `推送：成功`。
3. 记下本地 `HEAD`（或看 `git log --oneline -1`）；在 A 上 `git ls-remote https://github.com/Mr-J-D-J/Structure-1.git refs/heads/main` 与本地 `HEAD` 一致；工作区 `git status --short` 为空。
4. 在群里说一句：“已经推完，HEAD 是 xxxxxxx，B 可以开了”。

**设备 B 开始前：**

1. 打开存档：门禁先 `fetch`；若 B 上次退出时与远端一致且干净 → `NO_OP`；若 B 落后（A 推了新提交）→ `FAST_FORWARDED`；若 B 本地有未提交改动 → 按[确认界面](#门禁确认界面的三种选择)处理（推荐先备份；CASE 4 选强制合并）。
2. 进入世界玩；退出后等 autoPush 成功，再通知 A。

**关键要点**

- **不要在别人玩的时候开启同一个存档**（除非你只想离线看看并接受后续需要合并）；两人同时写会 `DIVERGED`。
- **不要在同一台机器上同时跑两个实例写同一个存档目录**；两个实例同时打开同一存档本会被 Minecraft 的 `session.lock` 阻止（SaveSync 也会把 session.lock 被占用当作拒绝理由）。**同一实例内**重新登录并点同一个受管存档时，若旧游戏的 helper 仍在后台推送，SaveSync 会先弹[冲突保护界面](#后台推送期间再次进入同一存档冲突保护)：可「等待（返回存档列表）」等它完成，或「取消后台推送」（只中止当前/后续批次，已推批次和本地提交保留）。不同实例/不同游戏目录的 helper 状态不互通，仍请等托盘/日志确认推送完成再开另一个实例。
- B 若只 pull 不 push（只读 token）：可以进入世界玩，但退出后 `autoPush` 会 `AUTH_FAILED`，本地提交保留；之后要换成写 token 并 `retry`。更稳妥的是只有写权限的人才开玩。
- 如果忘了先同步、两边都产生了新提交：见下面的 `DIVERGED` 处理。
- 不要在游戏运行时手工改 `.git/config`、换 remote、`git reset` 等；先退出游戏并确认没有后台推送（看日志）。

---

## 遇到这些状态怎么办

### 打开世界时

| 界面/状态 | 含义 | 你该做什么 |
| --- | --- | --- |
| 「正在检查并同步存档…」+ 倒计时/进度条（默认 20 秒） | PROGRESS 更新检查：阶段 1/3 连接远端 fetch → 2/3 核对状态 → 3/3 应用更新并校验文件；进度按等待时间估算（非真实下载字节） | 通常几秒内完成；超过 `startupTimeoutSeconds`（默认 20）会弹「无法连接 GitHub」。可点「取消」→ 确认「中止并返回存档列表」/「继续等待」；看 `savesync.log` 的 `[CORE] [STARTUP] fetch …`、`打开前更新检查超时（N 秒）：已请求中止后台操作…` |
| 弹「无法连接 GitHub」（超时） | 20 秒内没完成更新检查；已自动中止，**未打开世界** | 检查网络/代理/仓库大小后点「重试」（新计时周期）；或调大 `[git].startupTimeoutSeconds`（5–300）；或「返回存档列表」。**没有「仍要进入」** |
| 弹「无法连接 GitHub」（`FETCH_FAILED`/`GIT_TIMEOUT`） | 网络连接失败/超时，更新检查失败；工作区未改 | 修好网络后「重试」；或「仍要进入（不同步；本次退出后不自动推送）」（不启动 helper）；或返回 |
| 弹「中止同步并返回存档列表？」 | 你在 PROGRESS 点了「取消」；确认框期间暂停计时 | 「继续等待」从剩余时间继续；「中止并返回存档列表」中止本次同步并回列表（不打开世界，已应用更新保留） |
| 错误屏标题「上一同步操作仍在收尾（BUSY）」 | 上一轮取消/超时后的后台操作还没退出 | 按提示稍候再点「重试」；每次重试新计时周期，不会卡死；`savesync.log`：`打开前同步未完成：上一操作仍在收尾（BUSY），可稍候重试 [存档]` |
| 冲突界面「存档正在后台同步推送」 | 活跃写者 helper：旧游戏遗留的 `WAITING`（gamePid≠当前）；或任意 `GAME_EXITED`/`SYNC_BEGIN`/`PUSHING`（含本进程的 resume helper）；本进程自己的 `WAITING` 不算 | 「等待（返回存档列表）」等 helper 完成（不取消它），或「取消后台推送」（只中止当前/后续批次；已推批次和本地提交保留；ack 超时仍禁止进入，稍后重试；若 journal 变 `CANCEL_PENDING`，下次显示「上次取消尚未完成」）。见[冲突保护](#后台推送期间再次进入同一存档冲突保护) |
| 界面「分片推送未完成」（已推 k/N 批，剩余 m 批…） | 上次 helper 分批推送超时 / 被中断 / 失败 / 异常退出（`TIMED_OUT`/`INTERRUPTED`/`FAILED`/`ACTIVE` 且 helper 已死），无活跃 helper | 「继续推送并返回」：后台 resume helper 续推（立即回列表；再点该存档会进冲突界面，可等待/取消）；「取消推送」：journal→`CANCELLED` 回列表、不打开世界（下次正常门禁）；Esc 返回不改 journal。已推批次不可撤回、本地提交保留。见[journal](#分片推送未完成与上次取消尚未完成journal) |
| 界面「上次取消尚未完成」 | journal 为 `CANCEL_PENDING`（上次取消已发请求但未确认完成/超时；优先级高于冲突界面） | 「继续取消并返回」：helper 活跃→再发取消并最多等 `cancelSeconds`（20–180 秒）；helper 已退出→标 `CANCELLED`；无论结果都回列表、不打开世界；再次超时保持 `CANCEL_PENDING`（下次仍显示本界面） |
| 界面「该存档正在归档重开（<阶段>），不能进入，不可打断」（`ArchiveBlockScreen`，最高优先级） | 该存档有活跃 archive op（`QUEUED`…`FINALIZING` 非终态；归档或 ADOPT 覆盖本地进行中，含游戏重启后续跑） | 只有「返回存档列表」；不能进入/不 startSync/不 openWorld；**不可打断**；等 worker 完成（看托盘/`logs/savesync-archive.log`）；若游戏退出/崩溃，重启游戏后自动续跑。即使 `archive.enabled=false`/`autoPull=false` 也会挡 |
| 界面「其他设备已归档更新（remote seq 更高）…」（`ArchiveMismatchScreen`） | 门禁预检发现远端 `savesync-archive-seq.txt` 的 seq > 本地 seq（别的设备做了归档重开/覆盖） | 「取消（返回存档列表）」不做任何修改（下次点仍提示）；「强行覆盖本地并继续」→ 后台 ADOPT：**先把旧存档自动备份**到 `<gameDir>/savesync-archive-backups/<名>-seq<本地seq>-<时间>`，再替换为远端单提交快照；**确认后不可取消**；期间该存档被 Block 挡住；完成后可进入。备份不自动删除 |
| 确认界面（CASE 2） | 本地=远端但有未提交改动 | 想保留 →「保留本地并进入」；不需要 →「覆盖本地（危险，二次确认）」；不确定 → 取消并先备份 |
| 确认界面（CASE 4） | 远端有新内容，本地也有未提交改动 | 推荐先备份 →「强制合并（保留本地改动）」；冲突会保留 stash；或「保留本地并进入」之后再处理；确认丢弃才「覆盖本地」 |
| `HISTORY_MATCH` warning | 工作区恰好等于某个旧提交，且本地落后 | 可进入；退出后 `pull --overwrite` 对齐远端，或手动处理 |
| `AHEAD_PENDING` warning | 本地有遗留提交但补推没成功（网络/token） | 进入世界不受影响；退出后会再试；修好后 `/savesync retry <存档>` 或下次启动自动补推 |
| `DIVERGED` | 本地与远端各有新提交 | 不要强行覆盖；先备份，再手工处理（见下）；或临时「仍要进入（不同步；本次不自动推送）」，之后再合并 |
| `FETCH_FAILED` / `AUTH_MISSING` / `AUTH_FAILED` / `GIT_NOT_FOUND` / `GIT_TIMEOUT` | 网络、token、git 问题，工作区未被改（`FETCH_FAILED`/`GIT_TIMEOUT` 标题为「无法连接 GitHub」） | 按提示修好后「重试」；或「仍要进入（不同步；本次退出后不自动推送）」（不启动 helper）。其它错误码（如 `GIT_FAILED`、`STASH_*`、`RESTORE_FAILED`、`EXCLUDES_FAILED`）不提供离线进入 |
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
| 退回标题后 `logs/savesync.log` 只有「已交给独立 helper…跳过进程内 autoPush」，没有“推送成功” | **正常流程**：helper 存活时退出世界不推，等游戏进程退出后由 helper 推；此时还没退出游戏 | 退出游戏，等托盘/`logs/savesync-helper.log` 的 `STAGE=DONE`。不要在这时让下一个人接手 |
| 重新启动游戏点同一存档，弹「存档正在后台同步推送」冲突界面 | 旧游戏退出后 helper 仍在后台推送（非终态且存活） | 「等待（返回存档列表）」等 helper 完成；或「取消后台推送」→ 等回执（最长 4 秒）→ 返回列表重新点「玩」。ack 超时仍禁入，稍后重试；取消只中止当前/后续批次，已推批次与本地提交保留。见[冲突保护](#后台推送期间再次进入同一存档冲突保护) |
| 日志 `推送：失败（AUTH_FAILED…）` | token 无效/过期/只读/限仓 | 修正 token 后：重启游戏等启动补推，或重新打开该存档让门禁补推，或在别的存档里 `/savesync retry <存档名>`；本地提交保留 |
| `PUSH_FAILED` / 网络中断 | 网络问题、远端不可达、超时 | 网络恢复后同上补推；`/savesync retry <存档名>`；本地提交保留 |
| `NON_FAST_FORWARD` | 远端在你玩时前进了（别人/另一台设备推了） | 先 `/savesync pull <存档名>`（会先 fetch；脏则按提示选择策略）→ 再 `/savesync push <存档名>`；或重启后让门禁先拉再进，退出时推送 |
| 没有任何推送日志 | 被杀进程/崩溃（未触发 `ServerStoppedEvent`，但 helper 已启动时会在游戏进程退出后补推）；`autoPush=false`/`enabled=false`；离线跳过会话；`autoPull=false`/helper 启动失败（无 helper）；非受管/不在快照 | 正常退出世界重试；看 `logs/savesync-helper.log`；确认配置；`/savesync status`；新克隆存档先 `/savesync scan`；手动 `/savesync push <存档名>`（在别的世界/退出后） |
| 退出游戏后托盘显示「推送失败，本地提交已保留」/ helper 日志 `STAGE=DONE` 但失败 | helper 的 autoPush 失败（网络/token/`NON_FAST_FORWARD` 等）；已推批次不回滚 | 本地提交保留：修好网络/token 后重启游戏（启动补推）、重新打开该存档让门禁补推、或在别的世界 `/savesync retry <存档名>`；看 `logs/savesync-helper.log` 错误码 |
| 退出游戏后没看到托盘气泡 | 托盘不可用/headless/专注助手拦截/`helper.enabled=false`/`autoPush=false`/`autoPull=false`/helper 启动失败 | **不一定没推送**：看 `logs/savesync-helper.log` 的 `STAGE=DONE`、`traySupported=true|false` 与 `logs/savesync.log` 的 `推送：成功`；无气泡时同步仍可能成功。若 helper 未启动，则是退回标题时的进程内兜底在 `logs/savesync.log` 留 `推送：成功` |
| 退出游戏时卡在“保存世界”很久 | 模组 shutdown hook 最多等 20 秒，然后中断后台任务并退出；本地提交保留；helper 存活时它在游戏进程退出后推送 | 等托盘/`savesync-helper.log` 的 `STAGE=DONE`；若 helper 未启动（`autoPull=false` 等），下次启动自动补推或 `retry` |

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
/savesync archive 联机                      归档重开：归档快照到 Release + 单提交强推（只能在别的世界内；5 秒确认；不可取消）
/savesync archive-reopen 联机               archive 的别名
```

**归档重开**：`archive` 只能在**非目标存档**的世界里输入（对当前世界报错）；确认窗「继续」需等待 5 秒；确认后不可取消、目标被 `ArchiveBlockScreen` 挡住直到完成；详见[归档重开](#归档重开archive--reopen)。`[archive].enabled=false` 时命令提示禁用。

注意：

- `--merge` / `--overwrite` / `--keep-local` / `--force` **只用于 `pull`**，互斥；`--force` 在 `BEHIND_DIRTY` 上等同强制合并、在 `UP_TO_DATE_DIRTY` 上等同覆盖本地；在 `AHEAD`/`DIVERGED`/`HISTORY_MATCH` 上不产生强制动作（`HISTORY_MATCH` 显式 `--force` 也不会自动合并；要覆盖用 `--overwrite`）。
- `pull`/`push`/`retry`/`init` 省略存档时使用**当前打开世界的受管存档**；当前世界打开时对它的写操作会被拒绝。`status` 省略时列出全部受管存档。
- `/savesync retry` 不指定存档且当前没有打开世界时，会对所有受管存档尝试补推（但标题界面无法输入命令，实际主要用于“未跟踪到当前受管存档”的会话）。
- `init` 不会自动 commit/push 已有 HEAD 的清理：完成后按提示用 `/savesync push <存档>` 提交这些清理；未出生仓的 `init` 会逐批 commit+push。无 `.git` / 未受管仓 `init` 直接拒绝。
- **后台 helper 正在处理 / 有未完成 journal 时**（存活的非终态 helper，或 journal 处于 `ACTIVE`/`TIMED_OUT`/`INTERRUPTED`/`FAILED`/`CANCEL_PENDING`）：`/savesync pull|push|retry|init` 会被拒绝并提示（如“有后台 helper 正在处理（阶段…，helperPid=…）；为避免读写冲突，暂不能执行…”）；存档管理界面同理会禁用按钮并显示 `· 后台同步中（阶段）` / `· 分片推送未完成（已推 k/N 批）` / `· 上次取消尚未完成`。`status`/`scan`/`list`/`config` 仍可用。等托盘/`STAGE=DONE` 后再操作，或到门禁冲突界面「等待」/「取消后台推送」，或 journal 界面「继续推送并返回」/「取消推送」/「继续取消并返回」；启动补推遇到外部活跃 helper 或未完成 journal 也会跳过该存档（日志 `启动补推跳过：后台 helper 正在处理该存档…` / `启动补推跳过：存在未完成的分片推送记录…`）。

---

## 常用配置调整

完整 32 个键（原 26 + 新增 4 + `[archive]` 2）与默认值见 [README.zh-CN.md#配置](../README.zh-CN.md#配置)。玩家最常见的调整：

| 想做什么 | 改哪一项 | 建议值 |
| --- | --- | --- |
| 只查看/不自动推送（只读设备） | `[general].autoPush` | `false`（不启动 helper、不做退出自动推送；仍可手动 push；注意只读 token 无法 push） |
| 完全关自动流程但保留手动命令 | `[general].enabled` | `false`（同时隐藏按钮与门禁；不启动 helper；手动 `/savesync` 仍可用） |
| 打开受管世界前不自动拉取（不推荐；且不启动 helper） | `[general].autoPull` | `false`（退回标题仍由进程内 autoPush 兜底；强杀无 helper 补推；需手动 pull；旧 helper 冲突检查仍会先做） |
| 关闭独立 helper（退回标题即由进程内推送） | `[helper].enabled` | `false`（不启动 helper、无托盘通知；退回标题时由 `ServerStoppedEvent` 进程内 autoPush 兜底、shutdown hook 仍生效；强杀/崩溃则无补推） |
| helper 轮询更及时/更省 | `[helper].pollSeconds` | 默认 15；范围 5–120（越小越及时，轮询越频繁） |
| 分片推送耗时久、1 小时总超时不够 | `[helper].timeoutSeconds` | 默认 3600（1 小时）；范围 60–86400；**从实际开始同步起算**（不含等待游戏退出）；到点自动中止、journal `TIMED_OUT`、本地提交保留，下次可「继续推送并返回」 |
| 门禁 20 秒太短/太长 | `[git].startupTimeoutSeconds` | 默认 20；范围 5–300（慢网/大仓库首拉可调大；超时只显示「无法连接 GitHub」，不打开世界） |
| 加自己的存档仓 | `[remotes].managedRemotes` | 追加其 URL（保留 Structure-1 或替换）；确保 `origin` fetch/push 都命中 |
| 要扫描其他 PCL 版本的存档（默认不扫） | `[scan].includePclVersionSaves` | 默认 `false`；改 `true` 才扫 PCL 同级 `versions/*/saves` 与 `<gameDir>/versions/*/saves` |
| 扫描其他位置 | `[scan].extraSaveRoots` | `["D:\\saves-extra"]` 之类（每个条目是直接包含存档文件夹的 saves 目录） |
| 聊天栏太吵（仍写日志） | `[general].notifyInChat` | `false`（`ERROR` 仍会提示） |
| 允许自动合并/覆盖脏工作区（危险） | `[dirty].behind` / `[dirty].sameCommit` | 保持 `confirm` 最安全；`force_merge`/`overwrite_local` 仅在明确接受风险时设置（日志/UI 会警告） |
| token 想放别处 | `[git].tokenFile` | 绝对路径（必须在所有存档/扫描根之外）；或改 `[git].tokenEnv` 环境变量名 |
| 调大/调小批次 | `[storage].pushBatchMiB` / `pushBatchMaxFiles` | 默认 512 / 1500；调大不能超过 GitHub 2 GB/次 |
| 关闭左下角按钮 | `[ui].showTitleScreenButton` / `showPauseMenuButton` | `false` |
| 完全禁用归档重开（命令不可用、不做 seq 预检/ADOPT 提示） | `[archive].enabled` | `false`（默认 `true`；进行中的归档 op 仍会被挡到终态） |
| 游戏退出后归档每步超时调长/调短 | `[archive].chunkTimeoutSeconds` | 默认 `1800`（30 分钟）；范围 60–7200；仅在游戏进程退出后从下一个分片/步骤起计时；超时保存退出、下次续跑（不判失败、不改 main） |

> 改完保存 TOML 即可（新操作生效）；若手改出错，NeoForge 会在下次启动规范化/回退默认值（看日志 `Configuration file ... is not correct. Correcting`）。不要手写半截配置覆盖生成文件。

---

## 日志：怎么确认成功/失败

- **`<游戏目录>/logs/savesync.log`**：游戏内进程的 SaveSync 日志。行格式 `yyyy-MM-dd HH:mm:ss [TAG] 文本`；`[CORE]` 是同步过程（fetch/merge/commit/push/分片），`[INFO]/[WARN]/[ERROR]` 是摘要。**token 永不写入日志**（已脱敏）。
- **`<游戏目录>/logs/savesync-helper.log`**：独立 helper 进程的日志（追加 UTF-8）。行格式 `[2026-12-30T05:xx:xxZ] [INFO] [STAGE=WAIT] …`；阶段标记 `STAGE=WAIT / GAME_EXITED / SYNC_BEGIN / SYNC_DONE / DONE`，并记录 `traySupported=true|false`；核心日志也汇入同一文件。**token 永不写入 helper 日志**。
- **`<游戏目录>/logs/savesync-archive.log`**：**归档重开 worker** 的日志（独立 JVM，追加 UTF-8）；含 op 的 phase 迁移、seq/tag 预留、staging 分片/续传、dispatch run id、等待 Release、`FORCE_PUSHING`/强推结果、ADOPT clone/备份/替换、`outcome`/失败原因、`traySupported`。状态目录 `<gameDir>/config/savesync/archive/`（`<repoKey>.op.json` + `worker.lock`）。
- **`<游戏目录>/logs/latest.log`**：游戏日志，`[SaveSync] …` 是聊天/摘要回显，`de.sa.SaveSyncMod` 是加载行。
- 常用查看：
  ```powershell
  Get-Content "<游戏目录>\logs\savesync.log" -Encoding UTF8 -Tail 40
  Get-Content "<游戏目录>\logs\savesync-helper.log" -Encoding UTF8 -Tail 40
  Select-String -Path "<游戏目录>\logs\savesync.log" -Encoding UTF8 -Pattern '推送：|拉取结果|启动扫描完成|服务器已停止|世界已关闭|自动推送|超时|取消|helper'
  ```
- 关键行：
  - `打开前更新检查超时（N 秒）：已请求中止后台操作，cancelRunning=…；不会打开世界 [存档]` → 门禁 20 秒超时（已自动取消并显示「无法连接 GitHub」）。
  - `打开前同步已取消（用户中止/返回）：[存档] 已请求中止后台操作，cancelRunning=true|false；不会进入世界` → 用户确认取消/返回；`打开前同步未完成：上一操作仍在收尾（BUSY），可稍候重试 [存档]` → 重试时的短暂 BUSY。
  - `helper 已启动：pid=…，parentPid=…，pollSeconds=…，repo=[…] <路径>，日志=…，stateDir=…，tray=true（helper 无托盘时自行回退日志）` → helper 已启动；`helper 已在本会话启动过且仍存活，跳过重复启动：…` → 同存档去重；`helper 未启动（enabled=…，autoPush=…，helper.enabled=…）：…` → 条件不满足；`helper 启动失败（保留进程内 autoPush/ServerStoppedEvent 兜底，不影响进入世界）：…` → 启动失败。
  - `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<路径>` → 正常流程：退出世界时未做进程内推送，等游戏退出后由 helper 推。
  - `发现后台同步 helper 正在处理该存档（不 startSync、不 openWorld，先显示冲突界面）：[存档] …` → 冲突界面；`启动补推跳过：后台 helper 正在处理该存档（…）` → 启动时不与旧 helper 并发补推；`后台同步冲突：用户选择等待…` / `收到取消后台推送回执：requestId=…，status=…` / `后台同步冲突处理结果（…）` / `后台同步冲突处理未确认（…）` → 冲突界面各分支。
  - 分片推送 journal（T14）：`发现上次取消尚未完成的分片推送（journal phase=CANCEL_PENDING；…）：显示“上次取消尚未完成”界面…`；`发现未完成的分片推送（journal phase=…；已推 k/N 批…）：无活跃 helper，显示“分片推送未完成”界面…`；`已启动 resume helper（pid=…` / `resume 前已有活跃 helper，改为返回列表…`；`已取消未完成的分片推送计划（journal→CANCELLED）…`；`分片推送处理：resume 前 journal 已不是未完成状态…`；helper 日志/托盘有「后台推送超时，未完成批次已保留」。
  - 归档重开（T20）：`savesync.log` 记录命令拒绝/确认/入队/启动 worker/门禁 `ArchiveBlockScreen`（活跃 op）与 `ArchiveMismatchScreen`（remote seq>local seq）判定等；**worker 的 phase 迁移/seq/tag/分片续传/dispatch/Release/强推/ADOPT/失败原因在 `logs/savesync-archive.log`**（如 `QUEUED→PREPARING→UPLOADING_CHUNKS→…→COMPLETED`、`FAILED`/`outcome`、`取消对账` 仅同步用）；以实际日志为准（见 [ARCHIVE-WORKFLOW-NOTES.md](ARCHIVE-WORKFLOW-NOTES.md) 与 MOD-NOTES §11）。
  - helper 日志 `STAGE=WAIT` → `STAGE=GAME_EXITED` → `SYNC_BEGIN` → `SYNC_DONE` → `DONE`；`traySupported=true|false`；`NO_CHANGES`/`CANCELLED`/`FAILED` 终态与提示。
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
| **打开世界时断网** | 门禁等待更新检查；20 秒内完不成会弹「**无法连接 GitHub**」（超时），或更早因 `FETCH_FAILED` 显示「无法连接 GitHub」错误界面；工作区未改动 | 恢复网络后「重试」（新计时周期）；或「返回存档列表」。`FETCH_FAILED` 错误界面可「仍要进入（不同步；本次退出后不自动推送）」（不启动 helper）。离线进入后本地改动只在本地，之后要 `/savesync push`（先补拉/处理分叉） |
| **游玩中断网** | 世界内不做 Git 写，不受影响 | 退出游戏后 helper 会失败（托盘「推送失败，本地提交已保留」/ exit 1）；helper 未启动时进程内兜底失败。本地提交保留，联网后补推（重启/重开门禁/`retry`） |
| **退出时断网** | helper 的 autoPush 失败或超时（或兜底的进程内 autoPush 失败）；本地提交保留 | 联网后重启游戏（启动补推）、重新开门禁补推，或 `/savesync retry <存档>` |
| **锁屏** | 世界打开期间本来就不做 Git 写；锁屏不会触发推送或丢失数据。若锁屏发生在门禁 PROGRESS，20 秒后会超时并显示「无法连接 GitHub」（不打开世界）；解锁后重试即可。若已进入世界，helper 已启动并等待进程退出 | 解锁后看当前界面/日志操作；若已进入世界，正常「保存并退回到标题屏幕」并**退出游戏**，等托盘/helper 日志；**尽量别强杀**——强杀时进程内 autoPush 不触发，helper 仍会尝试推送已保存数据 |
| **强退/崩溃/任务管理器结束进程** | 不会触发 `ServerStoppedEvent`；**若进入时 helper 已启动且存活**，它检测到游戏进程退出后仍会 `autoPush` 已保存到磁盘的数据并托盘通知；崩溃前未落盘的部分仍会丢失。若 helper 未启动（`autoPull=false`、`autoPush=false`、离线跳过、启动失败）或已死则无人补推，未提交改动留在工作区 | 看 `logs/savesync-helper.log` 是否 `STAGE=DONE`；没启动 helper 时：下次正常启动并退出该世界时会提交推送，或 `/savesync push <存档>`（先确认没有分叉）；必要时手工 `git add/commit/push` |
| **退出游戏时等太久** | shutdown hook 最多等 20 秒后中断后台任务；本地提交保留；helper 存活时在游戏进程退出后继续推送 | 等托盘/`logs/savesync-helper.log` 的 `STAGE=DONE`；helper 未启动时下次启动自动补推或 `retry`；大存档首推建议用分批脚本预推（见 DEPLOYMENT） |
| **只退回标题，等了一会儿也没有推送** | helper 存活时退回标题**不推送**（正常）；要等游戏进程退出 | 退出游戏后等托盘/`STAGE=DONE`。想继续玩就直接再进同一存档（自有 helper 不会被误挡） |
| **会话被离线跳过（仍要进入）** | 退出时明确不自动推送（防扩大分叉/覆盖），**不启动 helper** | 之后在合适时机手工处理并 `/savesync push`；或重新打开门禁从正常流程走 |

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

**Q：为什么默认看不到其他 PCL 版本的存档了？**
A：2026-12-30 起 `[scan].includePclVersionSaves` 默认 `false`：只扫当前实例 `saves/` + `extraSaveRoots`。需要时把该键改 `true`（扫 PCL 同级 `versions/*/saves` 与 `<gameDir>/versions/*/saves`），或把对应目录加进 `extraSaveRoots`，再 `/savesync scan`。旧 TOML 如仍写着 `true`，会继续按 `true` 生效。

**Q：门禁为什么 20 秒就报「无法连接 GitHub」？我的网没断啊。**
A：`[git].startupTimeoutSeconds`（默认 20 秒，5–300）是门禁「更新检查」单次尝试的总预算，包含连接/拉取/核对/应用等；大仓库首次拉取、慢网或代理慢都可能在 20 秒内完不成。到点会自动中止并**不打开世界**。可以点「重试」（新的 20 秒周期），或把 `startupTimeoutSeconds` 调大；`fetchTimeoutSeconds`（默认 300 秒）是 Git 单命令超时，两者不同。网络确实不可达时，`FETCH_FAILED`/`GIT_TIMEOUT` 也会显示「无法连接 GitHub」。

**Q：我点了「取消」，为什么重新打开时发现部分更新已经生效了？**
A：取消/超时**不回滚已经应用的更新**——已下载的 Git 对象、已经完成的快进会保留（这是安全且省时的）；只是中止当前/后续操作、不打开世界。重新打开会从当前状态继续（通常会很快完成或显示最新）。取消确认框打开期间暂停计时，选「继续等待」从剩余时间继续。

**Q：退出游戏后右下角没弹通知，是不是没推送？**
A：不一定。托盘气泡需要交互式桌面会话与可用的 `SystemTray`；headless/无托盘/服务端、Windows 专注助手/通知设置、`--tray false` 都可能没有气泡，但 helper 仍会把同步结果写入 `logs/savesync-helper.log`（`STAGE=DONE`、`traySupported=true|false`）。也可能 helper 根本没启动：`[helper].enabled=false`、`autoPush=false`、`enabled=false`、`autoPull=false`、离线跳过、未进入受管世界或 helper 启动失败——看 `logs/savesync.log` 的 `helper 已启动/未启动/启动失败` 行与 `logs/savesync-helper.log` 是否存在。

**Q：helper 和游戏内的 autoPush 会不会互相冲突？**
A：正常不会——**helper 已启动且仍存活时，退回标题不做进程内 autoPush**，只由 helper 在游戏进程退出后推送；进程内 `ServerStoppedEvent` autoPush 只在 helper 未启动或已异常退出（终态）时兜底。所以正常流程只有一个写者。仍可能重叠的边角：手工再启动一个 helper，或 helper 已死但旧进程内任务在收尾同时新 helper 启动——core 没有跨进程锁，可能出现重复通知，或后到者 `NON_FAST_FORWARD`/`PUSH_FAILED`（本地提交保留、exit 1）；不会丢数据、不会 force push、不回滚已推批次。

**Q：点存档时出现「分片推送未完成」或「上次取消尚未完成」是什么意思？**
A：说明上一次 helper 分批推送没有正常收尾，进度记录在 `<存档>/.git/savesync/push-journal.json`（在 `.git` 内，不污染工作区、不含 token/存档内容）。「**分片推送未完成**」= 上次超时（`TIMED_OUT`）/被中断/失败/异常退出，已推 k/N 批、剩余 m 批：可选「继续推送并返回」（后台 resume helper 续推，立即回列表；再点该存档会看到冲突界面，可等待/取消）或「取消推送」（把计划标已取消、回列表；下次正常门禁；已推批次不可撤回、本地提交保留）。「**上次取消尚未完成**」= 取消请求已发但还没确认 helper 停下（`CANCEL_PENDING`）：点「继续取消并返回」——helper 还活着就再发取消并最多等 20–180 秒，已退出就确认取消；无论如何都回列表、不打开世界；仍超时就保持 `CANCEL_PENDING`，下次再来。详见 [journal](#分片推送未完成与上次取消尚未完成journal)。

**Q：helper 的 3600 秒（1 小时）总超时到了会怎样？**
A：helper 自动中止当前批次、把 journal 标 `TIMED_OUT`、托盘提示「后台推送超时，未完成批次已保留」后自行退出；已推批次和本地提交都保留。重新打开该存档会显示「分片推送未完成」——可以「继续推送并返回」按剩余字节估算的新时限继续（`30+ceil(剩余字节/512KiB)`，30–3600 秒），或「取消推送」。计时从 helper 实际开始同步起算（游戏退出后 / resume 启动），等待游戏退出的时间不计。慢网可调大 `[helper].timeoutSeconds`（60–86400）。

**Q：我只退回到标题屏幕，没退出游戏，为什么日志没有“推送：成功”、托盘也没通知？**
A：这是 2026-12-30 起的**正常流程**：helper 启用且存活时，退回标题只完成停服/存盘/释放 `session.lock`，推送要等**游戏进程退出**后由 helper 执行（日志有 `已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush`）。退出游戏后等托盘/`logs/savesync-helper.log` 的 `STAGE=DONE` 再换人。只有 helper 未启动/已死时，退回标题才会由进程内 `ServerStoppedEvent` autoPush 兜底（`logs/savesync.log` 的 `推送：成功`）。

**Q：新游戏点同一个存档，出现“存档 X 正在后台同步推送…”的冲突界面怎么办？**
A：说明上一次游戏退出后 helper 还在后台推送这个存档（同一个机器/同一游戏目录、同一 Windows 用户）。不想打断它就选「等待（返回存档列表）」，等托盘/日志显示完成后（helper 到终态）再点「玩」；想立刻进就选「取消后台推送」——SaveSync 会发取消请求并等回执（**最长 4 秒**，后台轮询不阻塞渲染）：`CANCELLED` 显示「后台同步已取消」、`ALREADY_DONE` 显示「后台同步已完成」；之后返回列表再点「玩」。**取消只中止当前批次与后续批次，已经推送成功的批次不可撤回（不 force 回滚），本地提交保留**（下次续推）。若回执超时/失败显示「取消后台推送未确认」，仍禁止进入——可「重试取消」或返回列表稍后重试；不要强杀 helper。详见[冲突保护](#后台推送期间再次进入同一存档冲突保护)。

**Q：推送成功前我可以直接退出游戏吗？**
A：可以，而且**正常流程本来就要退出游戏**才会由 helper 推送（只退回标题不推）。退出后等托盘「同步成功/无需推送」或 `logs/savesync-helper.log` 的 `STAGE=DONE` 再换人；若 helper 未启动（`autoPull=false`、`helper.enabled=false`、启动失败等），退回标题时进程内 autoPush 兜底，shutdown hook 最多等 20 秒，未完成部分下次启动/手动 retry。**尽量用正常退出而不是结束进程**；强杀时进程内 autoPush 不触发，但 helper 存活时会补推已保存数据。

**Q：D 盘原始存档什么时候适配？**
A：**已于 2026-12-30 18:22–18:24 适配完成**：先全量只读备份到 `D:\save-sync-backup-20261230\联机`（4294 文件 / 3,079,692,805 B，SHA-256 与源一致）；只向 D 联机新增 `.git` 与 `.gitignore`，原 4294 文件一字节未改；`git status` clean、`HEAD=4678a4d`。正式实例已安装最终 jar `C88F1EC6…` 与 token，**但尚未首次启动正式游戏**。首次正常启动会自动生成默认 `savesync-common.toml`（allowlist=Structure-1）；进入受管世界即走门禁/helper 流程。详见 [DEPLOYMENT.md](DEPLOYMENT.md#d-盘原始存档适配计划待用户最终确认后执行) 与 `test-logs/d-adapt/report.md`。不要重复执行适配或对 D 联机做 `reset`/`clean`。

**Q：仓库现在多大？会一直变大吗？**
A：当前导入 4,231 个文件 / 2,088.84 MiB（不含 voxy），6 个提交。每次游玩都会产生新提交，Git 保留历史，因此仓库会随游玩增长；`voxy/`、日志、session.lock、临时文件被排除以减缓增长。达到 GitHub 建议/限制时要考虑归档旧历史或换仓（模组不做自动压缩）。

**Q：归档重开（`/savesync archive`）是什么？会丢存档吗？**
A：它把目标存档当前快照先打包成 GitHub Release 的多个 zip 附件（**Release 就是旧历史的备份**、tag 指向新单提交），然后把存档仓历史重写成**一个无父提交 C** 并强推 `main`（之后其他设备看到 remote seq 更高会要求覆盖本地/取消）。成功时存档内容不丢（C 的树 = 当前快照，另带 `.github/workflows/savesync-archive.yml` 与 `savesync-archive-seq.txt=seq+1`）；**旧 git 历史不再在 main 上**（只能从 Release zip/tag 找），所以先确认 Release 已发布。失败分支（强推前）不改 main；归档前要求工作区 clean、本地不落后/不分叉。详见[归档重开](#归档重开archive--reopen)。

**Q：归档 tag 里的名字为什么是 `SaveSync`，不是我的 GitHub 用户名？**
A：tag 格式 `<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`，`tagUser` 用的是**存档仓的 `git config user.name`**（当前配置为 `SaveSync`——仓内提交身份），**不是 GitHub 登录名/账号名**：需求明确要求 git 配置用户名；且不把 GitHub 账号写进 tag（用户已确认）。原始（未清洗）名字写进 Release notes 的 `requester`。若你改了存档仓的 `git config user.name`，之后的归档 tag 就会用新名字（非法字符替换为 `-`、截断到 32 字符）。

**Q：归档/覆盖做到一半退出游戏、关机、断网了怎么办？**
A：归档 worker 是独立 JVM：游戏退出后仍会继续，但**从下一个分片/步骤起每步单独计时** `[archive].chunkTimeoutSeconds`（默认 1800 秒）；超时只保存 state 退出（不判失败、不改 main）。下次启动游戏时 `ArchiveLauncher` 会对非终态 op 自动续跑（强杀/关机/重启后同样续跑；`FAILED` 是终态，需要重新执行命令）。归档进行中目标会被「该存档正在归档重开…不可打断」挡住，直到完成/失败终态。**游戏完全关闭后没有常驻守护进程**；token 用文件最稳。

**Q：别的设备点存档提示“remote seq 更高，要覆盖本地”，旧存档去哪了？**
A：说明别的设备归档重开过。选「取消（返回存档列表）」什么都不改；选「强行覆盖本地并继续」会先 clone 远端新单提交，**自动把旧存档整目录备份**到 `<gameDir>/savesync-archive-backups/<存档名>-seq<旧seq>-<yyyyMMdd-HHmmss>`，再把新快照放到 `saves/<存档名>/`；**确认后不可取消**，中断可续、失败尽量回滚。备份不会自动删除；要手工回滚就把备份目录改回 `saves/<存档名>`（先移走新目录）。

**Q：归档后的 Release zip 怎么恢复成存档？**
A：下载同一个 Release 的**全部** `<seq>-part-00N.zip` 与 `<seq>-SHA256SUMS.txt` → 校验（`sha256sum -c <seq>-SHA256SUMS.txt`）→ 按编号合并（Windows cmd：`copy /b 0-part-001.zip+0-part-002.zip+0-part-003.zip save.zip`；Linux/macOS/Git Bash：`cat 0-part-001.zip 0-part-002.zip 0-part-003.zip > save.zip`）→ 校验合并后 zip → 解压 → 把内容放到 `saves/<存档名>/`（先备份现有目录）→ `voxy/` 按原规则重建（zip 不含 voxy/logs/session.lock/`.git`/`.github`/seq 文件）→ 这不是受管 git 仓库，要同步请用 ADOPT（其他设备自动）或按 DEPLOYMENT 重新接入。详见[归档后怎么恢复](#归档后怎么恢复合并-zip--存档)与 Release notes。

---

相关文档：[README.zh-CN.md](../README.zh-CN.md) · [DEPLOYMENT.md](DEPLOYMENT.md) · [SECURITY.md](SECURITY.md) · [SAVE-REPO-IMPORT.md](SAVE-REPO-IMPORT.md) · [E2E-REPORT.md](E2E-REPORT.md) · [TEST-REPORT.md](TEST-REPORT.md)
