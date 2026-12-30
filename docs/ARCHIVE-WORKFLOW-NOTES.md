# 归档重开 · 线上 Actions 发布 Workflow 说明与实测记录（v3）

> **⚠ 备份删除通知（2026-12-30 22:00）**：按用户要求，`D:\save-sync-backup-20261230\` 及 `Structure-1-pre-archive-20261230.bundle` 已删除（用户自备网盘存档备份）；下文凡称该 bundle/备份“完好/可用”仅作当时记录，**现已不存在**。详见 [BACKUP-REMOVAL-20261230.md](BACKUP-REMOVAL-20261230.md)。

> 适用契约：`docs/ARCHIVE-REOPEN.md` §2、§3、§8（v1，2026-12-30）。
> Owner：workflow-h（T17/T18 线上发布部分）。相关：core-h（worker 调用方）、e2e-h（实机归档重开）、seeder-h（Structure-1 仓库/权限/安装/清理）、docs-h（文档口径）、test-h（独立验收）。
> 状态（2026-12-30 21:45 定稿）：**v3 模板已部署到 Structure-1 `main`（`384914aa…`），并在真实 Actions 上成功跑通：小树 2 片多片发布、e2e 真实归档重开（1 片）、main 全量快照 24 片（part_mib=64，archive 1,555,492,294 B，449s）、3 类失败/拒绝（part_mib=2000、不存在的 source_ref、已存在 tag 拒绝覆盖）与清理；本地 mock 54 断言全绿。全部测试 release/tag/temp ref 已清理，最终远端仅 `main@384914aa…`（releases=0、tags=0、archive refs=0、无 archive-e2e）**。证据在 `test-logs/archive-workflow/`。

---

## 1. 交付物与位置

| 交付物 | 路径 | 说明 |
|---|---|---|
| Workflow 模板（源） | `scripts/archive-workflow/savesync-archive.yml` | 49,120 B；sha256 `a8e74d6d334106b79c1ff2a9057fa14687bf0dbed852d1b8603d584b9c4b09ee`；LF；git blob `b8b924dc27532ce012637546c8ee8321eeb25458`。**模组源码仓 `.github/workflows/` 不保留副本**（lead 裁决；避免被误认为模组仓 CI）。 |
| 生效副本 | Structure-1 `main` 的 `.github/workflows/savesync-archive.yml` | 与模板逐字节一致（blob `b8b924dc…`）。当前 `main` = `384914aa02bd0093fc212f02fdcf97568ac7d24e`（见 §9 变更历史）。 |
| 归档序号文件 | Structure-1 `main` 的 `savesync-archive-seq.txt` | 内容 `0\n`（blob `573541ac9702dd3969c9bc859d2b91ec1f7e6e56`）；随 main 安装；归档提交 C 内为 `seq+1`；不进 zip。 |
| Release | GitHub Releases（Structure-1） | tag 指向 C；附件 = 分片 + `<seq>-SHA256SUMS.txt`；notes 含恢复步骤（见 §6）。 |
| 本说明 | `docs/ARCHIVE-WORKFLOW-NOTES.md` | 本文件。 |
| 真实测试证据 | `test-logs/archive-workflow/real/` | 每次真实 run 的日志、summary、release/asset 校验、清理记录（见 §10）；`final-remote-state.json` 为最终远端状态。 |
| 本地 mock 证据 | `test-logs/archive-workflow/local-mock/` | 17 份场景日志 + `summary.txt`（54 PASS / 0 FAIL）；`scripts/archive-workflow/local-mock/` 为可复跑脚本（见 §11）。 |
| 真实测试 harness | `scripts/archive-workflow/harness/` | `wf_test.py`（build/dispatch/verify/download/cleanup/failure）、`verify_e2e.py`、`test_existing.py`、`big1.py`、`run_failures.py`、`validate_wf.py`。token 只从 `E:\save-sync-mod-secrets\github-token.txt` 静默读取。 |

> 安全提示：`scripts/archive-workflow/harness/wf_test.py` 等脚本默认读取本机 `E:\save-sync-mod-secrets\github-token.txt`，**只把 token 放进子进程 env / HTTP header，不进 argv、不打印、不写入日志**；脚本输出均做脱敏。请勿把 `E:\save-sync-mod-secrets` 或任何 token 复制进仓库。

---

## 2. Workflow 契约（v3）

文件：`.github/workflows/savesync-archive.yml`

| 项 | 值 |
|---|---|
| `name` | `SaveSync Archive` |
| `run-name` | `SaveSync Archive ${{ inputs.tag_name }}` → API 的 `display_title` 与 `name` 均为 `SaveSync Archive <tag>`（已实测） |
| 触发 | `on: workflow_dispatch`（**仅**手动/REST；无 push/PR/schedule 触发；公开仓 fork 的 PR 不会触发） |
| `permissions` | `contents: write`（仅此一项；不需要 `actions: read`——worker 用 PAT 查 run，workflow 自身不查 run） |
| `runs-on` | `ubuntu-latest`（GitHub 托管标准 runner；实测 `/dev/root` 145G、checkout 后可用约 85G） |
| `timeout-minutes` | `120`（job 级；GitHub 上限 6h=360min） |
| 并发 | job 级 `concurrency: group: savesync-archive-${{ inputs.tag_name }}`, `cancel-in-progress: false`（同 tag 串行；不同 tag 可并行） |
| 依赖 | runner 自带：`git`、`gh`（CLI）、`python3`（仅标准库）、`unzip`、`sha256sum`、`split`（GNU coreutils）、`awk/sed/grep` 等；外部 action 仅 `actions/checkout@v4`（**未 pin 到 commit SHA**，用浮动的 v4 tag） |
| 凭据 | `GH_TOKEN: ${{ github.token }}`（内置 `GITHUB_TOKEN`，非 PAT）；`actions/checkout` 自动用同一 token 持久化 git 凭据。**PAT 不进入 workflow**。 |

### 2.1 `workflow_dispatch` inputs

全部 `type: string`（REST dispatch 的 inputs 值也必须是字符串）。所有值只通过 job 级 `env:` 传给 bash / python；**run 块中没有任何 `${{ inputs.* }}` 插值**（避免脚本注入），脚本中也没有 `eval`。

| input | 必填 | 默认 | 校验 |
|---|---|---|---|
| `target_sha` | 是 | — | `^[0-9a-f]{40}$`；必须是可达的 commit，且为 **root commit（无父）**；必须等于 `source_ref` 指向的 SHA |
| `source_ref` | 是 | — | `^refs/savesync-archive/[A-Za-z0-9][A-Za-z0-9._-]{0,80}$`，不以 `.lock` 结尾；必须存在于远端且指向 `target_sha` |
| `archive_seq` | 是 | — | `^(0|[1-9][0-9]{0,8})$`（非负十进制规范形式；0 或正数无前导 0） |
| `tag_name` | 是 | — | 见 §3；长度 1..99、无空白/控制字符、`git check-ref-format refs/tags/<tag>` 通过 |
| `requester` | 否 | `''` | ≤64 字符；不含控制字符；仅用于 release notes（空→`(not provided)`）；**不参与 tag 校验** |
| `part_mib` | 否 | `'1800'` | `^[1-9][0-9]{0,3}$` 且 `1..1999`；**2000 及以上拒绝**（契约要求，保证每片 < 2GiB；默认 1800） |
| `run_id` | 是 | — | 标准 UUID（`8-4-4-4-12` hex） |

> `requester` 是原始 `git user.name`（clean 前）；tag 里的 `<user>` 是清洗/截断后的 tagUser。当前存档仓 `git config user.name` 为 `SaveSync`。`requester` 允许为空只是为兼容手工 dispatch；worker 总会传。

### 2.2 dispatch 方式（worker / 测试）

```http
POST https://api.github.com/repos/Mr-J-D-J/Structure-1/actions/workflows/savesync-archive.yml/dispatches
Authorization: Bearer <fine-grained PAT>
Accept: application/vnd.github+json
{"ref":"main","inputs":{"target_sha":"<C>","source_ref":"refs/savesync-archive/<runId>","archive_seq":"0","tag_name":"<tag>","requester":"SaveSync","part_mib":"1800","run_id":"<runId UUID>"}}
```
- `ref` **必须是默认分支 `main`**（workflow 从 main 读取；target 可以来自任意 ref/分支，不必与 main 有祖先关系，也可为 root commit）。
- 成功返回 `204`；run 通过 `GET /repos/{owner}/{repo}/actions/workflows/savesync-archive.yml/runs?event=workflow_dispatch`（或 `/actions/runs`）按 `display_title == "SaveSync Archive <tag>"` 精确匹配。实测 `display_title` 与 `name` 均等于该字符串。
- 同 tag 的重复 dispatch 会被 `concurrency` 串行；若第一个成功，后续 run 会在校验阶段因「tag/release 已存在」失败（不会覆盖，见 §10.6）。

---

## 3. 输入 / tag / 快照校验（任何远端写入之前）

Prep step（`Validate inputs, fetch and verify target snapshot`）按以下顺序校验；任何失败都以 `::error::` 退出非 0，**尚未产生任何远端副作用**：

1. **inputs**：见 §2.1（`target_sha` → `source_ref` → `run_id` → `archive_seq` → `part_mib` → `requester` → `tag_name`）。
2. **tag 格式**（`tag_name` 原样用作 release tag）：
   - 规范形式：`<seq>-<sha40>-<user>-<yyyy-MM-dd-HH.mm>`
   - 测试可选前缀：`test-<id>-<seq>-<sha40>-<user>-<yyyy-MM-dd-HH.mm>`（`<id>` 为 `[A-Za-z0-9][A-Za-z0-9._-]{0,40}`；仅用于测试避免占用正式 seq0 tag；**e2e 的真实 `0-<C>-SaveSync-<time>` 不需要前缀也合法**）。
   - 正则（经 bash ERE）：`^(test-[A-Za-z0-9][A-Za-z0-9._-]{0,40}-)?([0-9]{1,9})-([0-9a-f]{40})-([^[:space:]]+)-((19|20)[0-9]{2}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])-([01][0-9]|2[0-3])\.[0-5][0-9])$`
   - `tag` 的 `<seq>` **必须等于** `archive_seq`；`<sha40>` **必须等于** `target_sha`；`<user>` 1..40 字符且不含 `/`；日期字段（年 19xx/20xx、月 01–12、日 01–31、时 00–23、分 00–59）格式校验；总长 < 100；`git check-ref-format` 通过（排除 `..`、`@{`、空白、`~^:?*[\`、末尾 `.lock` 等）。
3. **tag / release 不存在**：`git ls-remote --tags origin refs/tags/<tag>` 为空，且 `GET /repos/{repo}/releases?per_page=100`（含 draft）中没有同名 `tag_name`。否则拒绝（`refusing to overwrite: tag already exists on remote: ...` / `a release (possibly draft) already exists for tag: ...`），**不会删除或覆盖已有 release/tag**。
4. **staging ref**：`git ls-remote origin <source_ref>` 必须存在且 SHA == `target_sha`。
5. **fetch + checkout**：`git fetch --no-tags origin "$SOURCE_REF"` → `FETCH_HEAD == target_sha`；`git checkout --detach "$TARGET_SHA"` → `git rev-parse HEAD == target_sha` → `git status --porcelain` 为空。
6. **C 结构不变式**（契约 §2）：
   - root commit：`git rev-list --parents -n 1 <C>` 只有一个字段（无父）。
   - `C` 树必须含 `.github/workflows/savesync-archive.yml`（归档后重开 main 仍带 workflow）与 `savesync-archive-seq.txt`。
   - `savesync-archive-seq.txt` 内容（去 `\r\n`）必须是规范非负十进制，且数值 == `archive_seq + 1`（例：seq=0 → C 内为 `1`）。
7. 提示性 warning：若 C 树含受管排除路径（`voxy/`、`logs/`、`crash-reports/`、`session.lock`、`level.dat_old`、`*.tmp/*.log/*.bak`），仅 `::warning::` 列出（仍按 C 原样归档；这是 worker 构建 C 的职责，workflow 不篡改快照）。zip 仅排除 `.git`（git archive 本身不含）、`.github/`、`savesync-archive-seq.txt`。

> 校验失败示例（真实）：`part_mib=2000` → `part_mib=2000 rejected: must be 1..1999 MiB ...`；不存在的 `source_ref` → `source_ref does not exist on remote: ...`；已存在的 tag → `refusing to overwrite: tag already exists on remote: ...`（见 §10）。

---

## 4. 打包（`Package snapshot into split zip parts and SHA256SUMS`）

无远端写入；全部在 runner 本地 `$RUNNER_TEMP/savesync-archive-out-<run_id>/` 完成：

1. 打印 `df -h`；**释放已校验的工作树**（`git ls-files -z | xargs -0 -r rm -f --` + 删除空目录，`.git` 保留）：`git archive` 读对象库，不需要工作树；降低磁盘峰值（对 2.19GB 快照有意义）。
2. `git archive --format=zip --output=archive.zip "$TARGET_SHA" -- . ':(exclude).github' ':(exclude)savesync-archive-seq.txt'`
   - `.git` 永不被 `git archive` 收录；`voxy/`、`logs/`、`session.lock` 等受管排除项本就不在 C。
3. 完整性/内容审计：
   - `unzip -tq archive.zip`（No errors detected）；
   - **文件条目数** `unzip -Z1 | grep -vc '/$'` == `git ls-tree -r --name-only C | wc -l` − 被排除文件数（`.github/**` 与 `savesync-archive-seq.txt`；实测小树 25−2=23、本地 mock 5−2=3）；
   - zip 中不得出现 `.github/`、`.git/`、`savesync-archive-seq.txt`；
   - 至少 1 个文件。
4. `sha256sum archive.zip` → `ARCHIVE_SHA256`（写入 summary / notes）。
5. 分片：`split -b "${PART_MIB}MiB" --numeric-suffixes=1 -a 3 --additional-suffix=.zip archive.zip "${ARCHIVE_SEQ}-part-"`
   → `<seq>-part-001.zip`、`<seq>-part-002.zip`、…（按编号连续；末片可为 1..part_mib 字节）。
   - 预估片数 `ceil(archive_size / (part_mib*MiB))`；**若 > 999 则在分片前失败**并提示增大 `part_mib`（GitHub 单 release 最多 1000 个附件，需给 `SHA256SUMS.txt` 留 1 个）。
6. 每片校验：`0 < size < 2147483648`（2GiB）；`size <= part_mib*MiB`；非末片必须**恰等于** `part_mib*MiB`；片数 == 预估片数。
7. 生成 `<seq>-SHA256SUMS.txt`：`sha256sum <seq>-part-*.zip`，标准格式 `<64hex>␣␣<相对文件名>\n`，**仅列分片**（不含 SHA256SUMS 自身），按文件名顺序（001、002…；3 位零填充）。`sha256sum -c` 自检。
8. **重组校验**：`cat parts… | sha256sum` == `ARCHIVE_SHA256`；随后删除 `archive.zip`。
9. 输出文件清单与 `summary` 的 `package_seconds`。

> 实测小树（archive-e2e 树 25 文件/4,279,206 未压缩）：`archive.zip` **1,951,189 B**，分 2 片（1 MiB 规则）；`unzip -tq` 通过；压缩/分片/校验合计 `package_seconds=0`（秒级）。
> 大快照（main 2,190,361,746 B 树，4233 文件，part_mib=64）：实测 `archive.zip` **1,555,492,294 B**（≈1.448 GiB，压缩率约 71%），**24 片**（23×64MiB + 11,988,422 B）+ SUMS 1,944 B；`package_seconds=61`；`upload_seconds=267`；全 run 449s。详见 §10.7。

---

## 5. 发布（`Publish release (tag -> draft -> upload -> verify -> publish)`）

> **重要（v2 → v3 修复）**：v2 使用 `gh release create "$TAG" --target "$TARGET_SHA" --draft`，当 tag 尚不存在时 GitHub 会生成一个 **untagged draft**（`html_url` 为 `.../releases/tag/untagged-<hex>`，`tag_name` 为空/不可按 tag 查到），随后按 `tag_name == TAG` 查 release 列表取 id 失败 → run 失败（真实 run 52755356828，见 §10.2）。**v3 不再使用 `gh release create` / `gh release upload` / 按 tag 查 draft**，改为：

所有远端写操作前先 `RELEASE_ARMED=1`（写入 `$GITHUB_ENV`，供 fallback 清理使用）。

1. **先创建 tag ref**（直接指向 C）：
   `gh api --method POST "repos/$REPO/git/refs" -f ref="refs/tags/$TAG_NAME" -f sha="$TARGET_SHA"` → 校验响应 `ref == refs/tags/<tag>` 且 `object.sha == C`。
   （此时 tag 已存在并指向 C；若后续失败，trap 会删除它——仅当它仍指向 target。）
2. **生成 release notes**（见 §6）→ 写 `release-create.json`：`{tag_name, target_commitish: C, name: "SaveSync Archive <tag>", body: <notes>, draft: true, prerelease: false}`。
3. **REST 创建 draft release 并直接从响应取 id**：
   `gh api --method POST "repos/$REPO/releases" --input release-create.json` → 校验 `id` 为整数、`tag_name == TAG_NAME`、`draft == true`；保存 `RELEASE_ID`（写入 `$GITHUB_ENV`）。若响应 `target_commitish` 非空且不等于 C 仅 warning（tag ref 已校验指向 C）。
4. **逐资产上传到 uploads API**（按 release id，**流式**，不把整片读入内存，token 仅在 env/HTTP header）：
   `POST https://uploads.github.com/repos/<repo>/releases/<id>/assets?name=<file>`，`Content-Type: application/octet-stream`，`Authorization: Bearer $GH_TOKEN`；顺序：`<seq>-part-001.zip` … 然后 `<seq>-SHA256SUMS.txt`。内嵌 `savesync-upload-asset.py`：urllib 以文件对象为 body + 显式 `Content-Length`；每次上传后校验响应 `name/size/state=="uploaded"`；失败重试 4 次（间隔 3/6/9s）。
5. **发布前核对全部资产**：`GET /repos/{repo}/releases/{id}/assets?per_page=100`（`--paginate --slurp`）→ `savesync-verify-assets.py`：
   - 资产名集合 == 期望（SHA256SUMS 里的全部分片 + SHA256SUMS 自身）；
   - 每个 `size` == 本地文件大小；`state == "uploaded"`；
   - 若 API 返回 `digest`（`sha256:<hex>`），必须 == 本地 sha256（**实测 GitHub 对所有资产都返回 digest**）；SHA256SUMS 自身也按其自身 sha256 核对。
6. **发布**：`gh api --method PATCH "repos/$REPO/releases/$RELEASE_ID" -F draft=false` → 校验响应 `draft == false`、`tag_name == TAG`、有 id。
7. **发布后复核**：
   - `GET /repos/{repo}/releases/tags/<tag>` → 校验 `draft == false`、`tag_name == TAG`、`id == RELEASE_ID`、`prerelease == false`；
   - 再次拉 `/releases/{id}/assets` 做第 5 步核对；
   - `git ls-remote origin refs/tags/<tag> refs/tags/<tag>^{}` → `tag_sha == C`；
   - 全部通过后 `RELEASE_COMMITTED=1`（此后清理不再删除）。
8. **摘要**：打印 `SAVESYNC_ARCHIVE_SUMMARY_BEGIN` / 一行 JSON / `SAVESYNC_ARCHIVE_SUMMARY_END`（并 `tee` 到 `summary.json`、写 `$GITHUB_STEP_SUMMARY`）。JSON 字段：
   `ok, workflow, tag, release_id, release_url, release_draft, release_prerelease, release_target_commitish, tag_sha, target_sha, archive_seq, requester, part_mib, part_count, archive_size_bytes, archive_sha256, assets[{name,size,sha256,remote_digest,state}], asset_count, asset_bytes_total, remote_digest_present_on_all, source_ref, run_id_input, workflow_run_id, workflow_run_attempt, workflow_run_url, package_seconds, upload_seconds, elapsed_seconds`。
9. **run 成功的含义**：release 已 **published**、全部资产已上传且逐一核对、tag 指向 C、main/其他分支未被 workflow 修改。worker 在 run `conclusion=success` 后 `GET /releases/tags/<tag>` 应能直接看到 published release + 完整资产（与 core-h 约定一致）。

> 备注：draft 期间 release 的 `html_url` 是 `.../tag/untagged-<hex>`（draft 正常现象，不影响按 id 上传/发布；发布后 `html_url` 变为 `.../tag/<tag>`，实测）。本 workflow **不删除 staging ref `refs/savesync-archive/<runId>`**；它由 worker 在成功后删除（失败时 worker/测试清理）。

---

## 6. Release notes 内容（实测示例见 `test-logs/archive-workflow/real/run3-…/release-notes.md`）

为中文 Markdown（恢复命令通用），由 workflow 在发布时按实际分片生成。包含：

- 标题 `# SaveSync 归档快照 · <tag>` 与说明（这是旧存档仓库快照备份，tag 指向 C，附件是工作树 zip 分片，不含 `.git` 历史）。
- **归档信息表**：Release tag、归档序号 `archive_seq`（并注明 C 内 `savesync-archive-seq.txt` = seq+1）、目标提交 `target_sha` (C)、发起者 `requester`、创建时间（UTC，`YYYY-MM-DDTHH:MM:SSZ`）、仓库、分片大小 part_mib、分片数、合并后 zip 大小（bytes + GiB）、合并后 zip SHA-256、Workflow run URL。
- **附件表**：每片 `文件名 | 大小（bytes）（MiB） | SHA-256`；`<seq>-SHA256SUMS.txt` 说明；分片合计 bytes。
- **恢复方法**：
  1. 下载全部分片 + `<seq>-SHA256SUMS.txt` 到同一目录；
  2. 校验分片（`sha256sum -c <seq>-SHA256SUMS.txt` 或 PowerShell `Get-FileHash -Algorithm SHA256`）；
  3. 合并：Windows CMD `copy /b 0-part-001.zip+0-part-002.zip merged.zip`（按 001、002… **实际列出全部**，不用通配符）；Linux/macOS `cat <seq>-part-*.zip > merged.zip`；或 7-Zip 按序合并；合并后 sha256 应等于 notes 中的 `archive_sha256`；
  4. 解压 `merged.zip` 到空目录，再把内容放到 `saves/<存档名>/`；建议先备份当前存档/先解压到新目录验证；
  5. voxy 不进包，进世界按原规则重建；`logs/`、`session.lock`、`crash-reports/` 自动重建；
  6. 其他设备：解压到对应 `saves/<存档名>/` 后按正常流程重新关联（快照不含 `.git` 历史；`.gitignore`、`.sync-chunks` 等受管文件随包恢复）。
- **说明**：快照不含 `.git`、`.github/`、`savesync-archive-seq.txt`；`voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.log`、`*.tmp`、`*.bak`、`level.dat_old` 等受管排除不在包内；归档成功后 main 被替换为单提交 C；Release 与 tag 由 `GITHUB_TOKEN` 创建（未用 PAT）；SHA256SUMS 仅列分片。

> 实测：`0-adf4db23…` 的 notes 含 `copy /b 0-part-001.zip merged.zip`、`cat 0-part-*.zip > merged.zip`、实际 archive_sha256 `2d424584…` 等，已核对（§10.4）。

---

## 7. 失败清理行为

**分层**：

| 阶段 | 失败表现 | 远端副作用 |
|---|---|---|
| Prep 校验（inputs/tag/ref/root/C 不变式） | run failure，`::error::<原因>` | **无**（不建 tag/release，不删任何东西） |
| Package（zip/校验和/分片） | run failure | **无**（尚未 arm） |
| Publish（arm 之后：建 tag → draft → 上传 → 发布前核对 → PATCH → 发布后核对） | run failure 或取消/中断 | `EXIT/INT/TERM` trap + 末尾 `always()` fallback 清理 |

清理脚本 `$RUNNER_TEMP/savesync-cleanup.sh`（内嵌，prep 生成）：

1. 若 `RELEASE_COMMITTED=1` → 什么都不做；
2. 若 `RELEASE_ARMED != 1` → 什么都不做；
3. 按 `tag_name == TAG` 列出仓库 releases（分页 `releases?per_page=100`，含 draft/已发布）并合并 `RELEASE_ID`（若已知）→ 逐个 `DELETE repos/{repo}/releases/{id}`；
4. 若远端 `refs/tags/<tag>` 仍存在：**仅当它指向 `TARGET_SHA`** 才 `DELETE repos/{repo}/git/refs/tags/<tag>`；指向其它 SHA 则只 warning、不删（防误删他人 tag）；
5. 复查：仍存在同名 release 或 tag → `::warning::cleanup incomplete: remaining release ids=... tag=... (manual cleanup may be required)`；清干净 → `cleanup verified: no release and no tag remain for '<tag>'`；
6. 清理脚本自身永远不使 job 变绿（保留原始非 0 退出码 / failure 结论）；fallback step 为 `always()` + `continue-on-error`。

**trap**：publish step 内 `trap cleanup_trap EXIT`、`trap 'exit 130' INT`、`trap 'exit 143' TERM`；`cleanup_trap` 先 `trap - EXIT INT TERM` 再调用清理脚本，最后以原 rc 退出。即使 step 被取消/SIGTERM 也会尝试清理。若 runner 被硬杀（OOM/机器故障）导致 trap 与 fallback 都未执行，可能残留 tag/draft release——此时后续同名归档会被校验拒绝（安全，不覆盖）；需人工清理（见 §12）。

**不会清理的东西**：`refs/savesync-archive/<runId>`（staging ref，由 worker 负责）；其它 tag/release；main 或任何分支。

**已实测/已验证**：
- 真实 run1（v2 旧代码）：publish 失败后 fallback 删除了真实 draft release（id 503939235），日志 `cleanup verified: no release and no tag remain`，main/分支未变（§10.2）。
- 真实负向 run4/5/6：校验失败/拒绝，无 tag/release 产生且未触碰既有 e2e release（§10.5–10.6）。
- 结构化清理在本地 mock 中做了**故障注入**并全 PASS：① 第 2 个资产上传 502；② 发布后资产核对失败（模拟 digest/size 不符）；③ PATCH 失败；三者都删除了 draft/已发布 release 与指向 target 的 tag，并输出 `cleanup verified`（§11、`test-logs/archive-workflow/local-mock/fail_*.log`）。**真实 Actions 上未注入「上传中途/发布后」故障**（原因见 §13 未验证项）。

---

## 8. 调用方（worker）契约 / 与 core-h、e2e-h 对齐

- dispatch：`POST /repos/{owner}/{repo}/actions/workflows/savesync-archive.yml/dispatches`，`ref` = 默认分支 `main`；inputs 见 §2.1（全部字符串）。`part_mib` 省略时默认 `'1800'`；worker 测试可用 `--part-mib`（1..1999）。
- 定位 run：按 `display_title == "SaveSync Archive <tag>"`（实测 `name` 同值）；取最新/最大 id。
- 成功判定：run `conclusion == "success"`，随后 `GET /repos/{owner}/{repo}/releases/tags/<tag>`：`draft == false`，至少含 1 个 `<seq>-part-*.zip` **且** `<seq>-SHA256SUMS.txt`（实测成功时全部资产齐全、digest 已可校验）。
- 失败判定：run `conclusion` ∈ failure/cancelled/timed_out 等；worker 应自行 best-effort 清理 staging ref（并可再尝试删除同名 release/tag——通常 workflow 已清理；若日志有 `cleanup incomplete` 则需提示人工）。
- **e2e 的分支用法**：worker 的 `--dispatch-ref` 仍为 `main`；`target_sha`/`source_ref` 来自测试分支（如 `archive-e2e`）的 root 提交 C 与 `refs/savesync-archive/<runId>`。workflow 不假设 target 与 main 有祖先关系、不依赖/不修改 `archive-e2e` 分支；实测：`archive-e2e` 的 C=`adf4db23…` 作为 target → 成功发布，随后 worker force-push `archive-e2e`→C，main 未动（§10.4）。目标分支被 force push 是 worker 行为，不是 workflow。
- tag 命名：生产 `<seq>-<40hex C>-<tagUser>-<yyyy-MM-dd-HH.mm>`（本地时间，分钟精度）；测试可 `test-<id>-…` 前缀；e2e 真实 tag（无前缀，`0-…`）合法。
- **成功路径时序**：run 期间 tag 先出现（指向 C）→ draft release 创建 → 资产逐个上传 → 发布；run 成功时已 published。worker 在 run 成功后立即查询即可（e2e 实测 worker 的 3×pollMs 宽限足够）。

---

## 9. 仓库状态与变更历史（Structure-1）

| 时间（UTC/本地） | main SHA | 变更 | workflow |
|---|---|---|---|
| 初始 | `4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a` | 6 commits / 4231 files；无 workflow/seq | — |
| 20:46 | `1908cc865771644be97674d765dad9b592f73a1a` | seeder：普通 commit 加 `.github/workflows/savesync-archive.yml` + `savesync-archive-seq.txt`=`0\n` | v1 41,571 B / sha256 `ee9c34f5…6cf8` |
| 20:50 | `b3e7d01b8f29c00fd6ad129a16983d9afdbbdd17` | follow-up：修复资产核对漏算 SHA256SUMS 自身 + `*` 兼容 | v2 42,348 B / sha256 `e28eb4d9…a2a3` / blob `17855b55…` |
| 21:10 | `384914aa02bd0093fc212f02fdcf97568ac7d24e` | follow-up：publish 重写为 tag→REST draft(id)→upload by id→verify→PATCH→verify（修 untagged draft bug） | **v3 49,120 B / sha256 `a8e74d6d…4b09ee` / blob `b8b924dc…`** |

- E 副本（`E:\save-sync-save-copy\联机`）与 D 正式存档（`D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机`）已由 seeder ff 到 `384914a`，`git status` clean；D 原 4294 个文件哈希未变（seeder 证据：`test-logs/archive-reopen/platform/`）。
- `archive-e2e` 测试分支：v3 小树 root `8a7348317f24946d68eb46915acf3019c1603724`（25 files / 4,328,328 B，workflow blob `b8b924dc…`，seq=0）；e2e 归档成功后由 worker force-push 到 C `adf4db23610d6ab88edd612851bb8c786b03eb20`。**该分支由 e2e 独占；workflow 不读写它。**
- 变更均由 seeder 以**普通 fast-forward commit** 推 main（无 force、无历史重写；旧 4231 文件与 seq blob 未变）。所有 v1/v2/v3 模板均在 `scripts/archive-workflow/` 有版本记录（本文件 §16）。

---

## 10. 真实 Actions 实测（全部在 Structure-1 上；未改 main；test 产物已清理）

环境：Structure-1（公开仓）`Mr-J-D-J/Structure-1`；GitHub 托管 `ubuntu-latest`；细粒度 PAT 仅存本机文件，由 harness 静默注入（git 用 `GIT_CONFIG_*` 的 `http.https://github.com/.extraHeader: AUTHORIZATION: basic base64(x-access-token:TOKEN)`；API 用 `Authorization: Bearer`）。真实证据目录：`test-logs/archive-workflow/real/`。

### 10.1 测试清单

| # | 目的 | run id / 链接 | 目标/输入 | 结论 | 耗时 |
|---|---|---|---|---|---|
| 1 | e2e 实机归档（v2 旧版，失败） | [52755356828](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52755356828) | archive-e2e C `c26db27e…`；seq0；part_mib 默认 1800 | **failure**（draft 解析 bug）；fallback 清理成功 | 106s |
| 2 | e2e 实机归档重开（v3，成功） | [52757949599](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52757949599) | archive-e2e `8a734831…` → C `adf4db23…`；seq0；part_mib 1800 | **success**；1 片；release/tag/archive-e2e 已由 seeder 清理 | 115s（worker 整体 165s 含 force push/finalize） |
| 3 | workflow-h 多片成功（`test-` 前缀） | [52757490592](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52757490592) | 基于 archive-e2e 小树的独立 root C `56ba7322…`；seq0；**part_mib=1** | **success**；2 片；release 已清理 | 133s（包+上传+发布约 9s） |
| 4 | 失败：part_mib=2000 | [52758230513](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52758230513) | 复用 C `56ba7322…`/ref；part_mib=2000 | **failure**；`part_mib=2000 rejected…`；无副作用 | 116s |
| 5 | 失败：不存在的 source_ref | [52758230624](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52758230624) | target `dddd…`；source_ref `refs/savesync-archive/test-nonexistent` | **failure**；`source_ref does not exist on remote…`；无副作用 | 110s |
| 6 | 拒绝：tag/release 已存在（e2e 的 tag） | [52759052548](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52759052548) | target=C_e2e；tag=e2e 真实 tag；part_mib 1800 | **failure**；`refusing to overwrite: tag already exists on remote…`；e2e release/tag 字节级未变；main 未变；未留 staging ref | 92s |
| 7 | 大快照多片（main 全量 4233 文件；part_mib=64） | [52759531930](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52759531930) | 基于 **main 全量树** + seq=1 的 root C `2faf4798…`（GitHub Git Data API 构造）；seq0；part_mib=64 | **success**；24 片（23×64MiB + 11.4MiB）+ SUMS；release 已由 seeder 清理 | 449s（包 61s+上传 267s+其余；见 §10.7） |

> 说明：每个 run 都先 `actions/checkout@v4` main（fetch-depth 1）再 fetch/checkout target；因此即使失败用例也会花 ~90–120s 在 checkout 上；成功用例的**发布/打包/上传**部分仅约 6–9s（小树）。

### 10.2 run1（v2 失败）根因与清理

- run `52755356828`，tag `0-c26db27eee351aa438702b860a55c9e1969a835e-SaveSync-2026-12-30-20.58`，`created 13:01:33Z → updated 13:03:19Z`。Prep（校验）、fetch/checkout、Package 均成功：`archive.zip` 1,951,189 B、1 片；Publish 步骤 `gh release create --draft --target C` 输出 `https://github.com/.../releases/tag/untagged-8e4ec845dda2d4946746`，随后按 tag 查 release 列表得到空 → `::error::could not resolve draft release id for <tag>`（exit 1）。
- 失败后：`EXIT trap` → fallback cleanup 删除 release id `503939235`，日志 `cleanup verified: no release and no tag remain`；e2e 记录 `releases=0/tags=0`；main 未动；staging ref 由 e2e worker 清理。证据：`test-logs/archive-workflow/real/run1-e2e-failed-52755356828-v2-bug/`（publish-step 摘录、run-meta）与 e2e 侧 `test-logs/e2e/runs/archive-e2e/run-52755356828-logs/`。
- **根因**：GitHub 对「tag 不存在的 draft release」以 untagged 形式保存（`tag_name` 空），不能按 tag 解析；`gh release upload` 同样按 tag 解析，不可靠。**修复=v3**（§5）。

### 10.3 run3（workflow-h 多片成功，`test-` 前缀）

- tag `test-small2-0-56ba73227d091817e86a51fb9adca67d9de7fcdf-SaveSync-2026-12-30-21.14`；C `56ba73227d091817e86a51fb9adca67d9de7fcdf`（root；tree = archive-e2e v3 树 + seq=`1`；C 内 workflow blob = v3 `b8b924dc…`）；`source_ref=refs/savesync-archive/test-small2`；`part_mib=1`；`requester=SaveSync`；`run_id=580d9e0b-7e08-4953-b3a0-0267b0d211e5`。dispatch `13:14:15Z` → completed `13:16:28Z`（**133s**）。
- 产物：archive.zip **1,951,189 B** / sha256 `6967c5ed898c776cbb834121b7e91e851dca6490ba952794eaf61aed6f7fae9a`；parts：`0-part-001.zip` **1,048,576 B** sha256 `2a7e0cd5e0a86b420f1100aae6fa07030584f76824fd5af257efaecd15fe635e`；`0-part-002.zip` **902,613 B** sha256 `c204e7982a44e95ccea9349e1972daace3a9f9dc41be6e2f5495f6795d557b02`；`0-SHA256SUMS.txt` **162 B** sha256 `91654675be7d5f34a0323f684aa1740339081ca1e614dd370aff81a1cf23a50b`。release id **503955752**，published_at `13:16:23Z`，`draft=false`，`target_commitish=C`，html_url `https://github.com/Mr-J-D-J/Structure-1/releases/tag/test-small2-0-…`。
- 核对（34 项，`real/run3-…/verify.json`）：release 字段、tag→C、资产连续命名（2 片+SHA256SUMS）、每片 ≤part_mib 且 <2GiB、非末片恰=1MiB、state=uploaded、digest 全存在且 == SHA256SUMS、SHA256SUMS 为 `sha256␣␣name` 无 `*`、summary 各字段一致、notes 内容/恢复命令/sha、main 未变（`384914aa…`）、分支集合/SHA 未变（`main`、`archive-e2e` 均未动）、staging ref 保留（workflow 不删）。
- **下载实测**（`download-verify.json`）：从 release 资产 API 下载两片，sha256 分别 == SHA256SUMS/资产 digest（2a7e0cd5…、c204e798…）；按序合并 `merged.zip` 1,951,189 B sha256 `6967c5ed…` == summary.archive_sha256；`zipfile.testzip()` 无坏项；23 个文件/26 条目；不含 `.github/`、`.git/`、`savesync-archive-seq.txt`、`voxy/`、`logs/`、`session.lock`、`crash-reports/`；含 `level.dat`、`.gitignore`、`region/r.0.0.mca` 等。
- 清理（`cleanup.json`）：`DELETE /releases/503955752` → 204；`DELETE /git/refs/tags/<tag>` → 204；`git push :refs/savesync-archive/test-small2` → rc 0；复查 release=无、tag=无、temp ref=无、main 仍 `384914aa…`；随后 repo 仅剩 e2e 的 release/tag。日志 `cleanup verified` 未触发（成功路径：`cleaning: release was published and verified; nothing to clean`）。
- runner 实测磁盘（step 日志）：`/dev/root 145G total, 61G used, 85G avail (42%)`（checkout 后、打包时；远大于 2.19GB 快照需求）。

### 10.4 run2（e2e 实机归档重开，真实 `0-…` tag）独立核对

e2e-h 的 worker 发起：run **52757949599**，`created 13:16:57Z → updated 13:18:52Z`（115s；worker 整体归档→重开 165s），`head_branch=main`，`display_title=name=SaveSync Archive 0-adf4db23…-21.15`。C=`adf4db23610d6ab88edd612851bb8c786b03eb20`；tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`；release **503958906** published_at `13:18:47Z`。workflow-h 独立核对（`verify_e2e.py`，**48 项 0 失败**，`real/run2-…/verify.json`）：

- run：success、title/name 精确、head_branch=main；日志 summary：ok=true、tag_sha=C、part_count=1、asset_count=2、archive 1,951,189 B、archive_sha256 `2d4245848f3590e82a0e0171ab69356796365aa21b6c81c3b80601d5d45740b2`、package 0s/upload 2s/elapsed 6s。
- release：id、draft=false、prerelease=false、tag_name、target_commitish=C、html_url；`git ls-remote refs/tags/<tag>`==C；assets：`0-part-001.zip` 1,951,189 B（digest `sha256:2d424584…40b2`）、`0-SHA256SUMS.txt` 81 B（digest `sha256:9145647f…`），均 state=uploaded。
- 下载核对：part sha256 == digest == SHA256SUMS == summary.archive_sha256；SUMS 内容 `2d424584…␣␣0-part-001.zip`。
- zip：testzip OK；文件列表 23 个 == 当前 `archive-e2e` tip（C）的 `git ls-tree -r` 去掉 `.github/` 与 seq；未压缩总字节 4,279,206（与 e2e 一致）；无禁止路径；C 单 root、seq=1、workflow blob=`b8b924dc…`（v3）。
- notes 含 tag/C/SaveSync/`copy /b 0-part-001.zip merged.zip`/`cat 0-part-*.zip > merged.zip`/voxy/sha 等。
- main 仍 `384914aa…`；`refs/savesync-archive/*` 已由 worker 清空；archive-e2e tip == C（worker force push 结果）；当时 releases/tags 仅此一个。
- e2e-h 侧还完成真实 ADOPT CLI（旧 head `bc9f08af`/seq0 → 备份、新 HEAD=C、seq=1、clean）与 worker 全阶段 RELEASE_READY→FORCE_PUSH→FINALIZE→COMPLETED；UI/ADOPT 屏幕复测视解锁情况（如产生第二个 release/tag 由 e2e/seeder 清理，本文件不含其核对）。

### 10.5 run4/run5 失败用例（无副作用）

- run `52758230513`（`part_mib=2000`，target=C_small2、ref 存在）：`##[error]part_mib=2000 rejected: must be 1..1999 MiB (2000 MiB and above are rejected so that every asset stays below 2 GiB; default 1800)`；conclusion=failure（116s）；无 release、无 tag、无 tag 创建、main 未变；未创建 staging ref。证据 `real/run4-…/`。
- run `52758230624`（target=`dddd…`、source_ref=`refs/savesync-archive/test-nonexistent`）：`##[error]source_ref does not exist on remote: refs/savesync-archive/test-nonexistent`；failure（110s）；无 release/tag；main 未变。证据 `real/run5-…/`。
- 说明：两个 run 并行 dispatch，用 `concurrency` 不同 tag 组互不影响。`failure-result.json` 原有一条过严的全局断言「repo 无任何 release」在其它测试仍有 release 时显示 FAIL，已改为按 tag 核对（我们的 tag 无 release）；其它检查均 PASS。

### 10.6 run6 拒绝覆盖已存在 tag（保护 e2e 产物）

- 在 e2e 的 release/tag 仍在时，用同一 tag（`0-adf4db23…-21.15`）+ target=C_e2e + 任意合法 source_ref 再 dispatch：run `52759052548` → failure（92s），`::error::refusing to overwrite: tag already exists on remote: 0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15 (adf4db23… )`。
- 核对（6 项 PASS，`real/run6-…/result.json`）：run failure；错误为「refusing to overwrite: tag already exists」；既有 release（id 503958906 / published_at / assets / body sha256 / draft）**完全未变**；tag 仍指向 C；main 未变；未创建 staging ref。证明不会覆盖/删除已有归档。

### 10.7 run7 大快照多片（main 全量快照 4233 文件，part_mib=64）—— 真实成功

- **C 构造**（不下载 blob，避免本地大构建）：`big1.py` 用 GitHub Git Data API：`POST /git/blobs` 写 `seq=1\n` → `POST /git/trees` `base_tree=<main root tree> + savesync-archive-seq.txt` → `POST /git/commits`（`parents: []`，root）→ `POST /git/refs` `refs/savesync-archive/test-big1`。C=`2faf479827c6efbca5509c3c88f855d1ec2f323f`，tree=`4a00251d…`（4233 blobs + 194 trees；`.github/workflows/savesync-archive.yml` blob=`b8b924dc…`，seq blob=`d00491fd…`）。C 树 = main 快照 + seq=1；`.github/` 与 seq 被排除后 zip 内容 == main 树减去 `.github/` 与 seq。
- **输入**：tag `test-big1-0-2faf479827c6efbca5509c3c88f855d1ec2f323f-SaveSync-2026-12-30-21.26`；`source_ref=refs/savesync-archive/test-big1`；`archive_seq=0`；`part_mib=64`；`requester=SaveSync`；`run_id=fbd…`（见 state）；run **52759531930**，`created/started 13:26:25Z → updated 13:33:54Z` = **449s（7m29s）**，conclusion=**success**。
- **结果**：`archive.zip` **1,555,492,294 B（≈1.448 GiB）**，sha256 `f3890b3a79d439e2f106ca3864668a64449c59de4606c2f96aa86c6dc217fac2`；zip 文件条目 **4231** == tree 4233 − 2（`.github/` 文件 + seq）；`unzip -tq` 通过；`split` 得 **24 片**：`0-part-001.zip`…`0-part-023.zip` 各 **67,108,864 B（64.00 MiB）**、`0-part-024.zip` **11,988,422 B（11.43 MiB）**、`0-SHA256SUMS.txt` **1,944 B**；25 个资产共 **1,555,494,238 B**；全部 `state=uploaded` 且 API `digest == sha256:<SUMS>`；tag→C；release **503972127** published（`draft=false`、`target_commitish=C`）。
- **耗时拆分**：`package_seconds=61`（git archive+zip+unzip -tq+split+sha256+重组校验，2.19GB 树）；`upload_seconds=267`（24 片共 1.55GB 顺序上传，≈5.8MB/s；单资产约 9–12s）；`elapsed_seconds=332`（prep 完成→发布完成）；总 449s（其余 ≈117s 为 checkout main 1.75GB + fetch/checkout C + 校验 + 汇总）。**远小于 120min timeout**；按此速率默认 part_mib=1800（本快照 1 片 ~1.45GB）上传预计约 4–5 分钟。
- **磁盘**：打包前 `df`：`/dev/root 145G, 63G used, 83G avail (44%)`；释放工作树后 `61G used / 85G avail`；打包后 `62G used / 83G avail`；上传后 `63G used / 83G avail`。峰值余量 >80G。
- **核对**（`real/run7-…/verify.json`，**34/34 PASS**）：release 字段/发布状态/tag→C/资产连续命名（24 片 + SUMS）/每片 ≤64MiB 且 <2GiB/非末片恰=64MiB/state=uploaded/digest 全在且 == SUMS/summary 各字段（part_count=24、asset_count=25、archive 大小/哈希、sum(part sizes)==archive_size、timings）/notes 含 24 片 `copy /b` 列表与 sha/`cat`/voxy/main 未变/分支未变/staging ref 保留。
- **下载复核（部分，如实记录）**：workflow 在 runner 内已完成 `unzip -tq` 全量校验与 `cat parts | sha256sum == archive_sha256` 重组校验；API 侧 24 片 digest 已逐一与 SUMS 对上。我在 13:37Z 之后开始把 24 片下载到本机做独立复核，`0-part-001.zip` 下载成功并核对（67,108,864 B，sha256 `6b204d7c4f011bfb09041d82b96c88bd10bdb8a095d0db36bfa43c1f9fb64dde` == SUMS/资产 digest），随后 `0-part-002.zip` 返回 404——因为平台清理脚本已在 `13:37:37Z` 删除 release 503972127 与 tag（见 `real/final-cleanup-by-seeder.log`）。**因此 big1 的 24 片全量下载→重组→zip testzip 在本机未完成**；完整的下载→逐片 sha→合并→zip testzip→内容审计链路由 run3（2 片）与 run2（1 片）覆盖。
- **清理**：seeder `Clear-ArchiveE2E.ps1` 于 `13:37:37Z` 删除 release 503972127 + tag；archive refs 已在同一轮清扫（`refs/savesync-archive/test-big1` 被清）；`main` 全程 `384914aa…` 未变。最终远端（21:38Z 复核，`real/final-remote-state.json`）：`branches={main:384914aa…}`、releases=0、tags=0、`refs/savesync-archive/*`=0（无 `archive-e2e`）。runs 历史保留 7 条（3 success + 4 failure，全部为测试/失败用例）。

### 10.8 测试产物清理与最终远端状态

- 我的测试产物：run3 release 503955752 + tag + `refs/savesync-archive/test-small2`（我清理，`real/run3-…/cleanup.json`）；run4/5/6 无产物；run7 release 503972127 + tag（seeder 清理）；`refs/savesync-archive/test-big1`（seeder 清扫）。
- e2e 的 run2 产物：release 503958906 + tag `0-adf4db…-21.15` + `archive-e2e` 分支（e2e 21:35 指示后由 seeder 于 13:35:33–54Z 清理；e2e 记录 `test-logs/archive-reopen/platform/cleanup-evidence.json`）。
- **最终远端**（`real/final-remote-state.json`，workflow-h 复核 + seeder 21:38Z 复核）：仅 `refs/heads/main` = `384914aa02bd0093fc212f02fdcf97568ac7d24e`；无其它分支；`releases=0`、`tags=0`、`refs/savesync-archive/*=0`；workflows=1（SaveSync Archive active）；runs 共 7 条（3 success + 4 failure，全是本次测试）；E 副本与 D 正式存档 clean@`384914a`、D 原 4294 文件哈希未变；bundle 当时记为完好，**但已于 2026-12-30 22:00 按用户要求删除（连同整个 D:\save-sync-backup-20261230；用户自备网盘存档备份）**；**未做正式归档/重开 main**。

---

## 11. 本地 mock 验证（`test-logs/archive-workflow/local-mock/`，54 断言全 PASS）

在真实 dispatch 之前/之后，用 **本地 bare git remote + mock `gh` CLI + 本地 HTTP uploads 服务器** 对 workflow 的 bash/python 步骤做了逐行级 dry-run（`scripts/archive-workflow/local-mock/`；`run_cases.py` 54 PASS / 0 FAIL）：

- mock 行为刻意贴近真实：draft release 的 html_url 为 `untagged-…`；资产 API 返回 sha256 digest；PATCH draft=false 才在 bare remote 创建/确认 tag；`DELETE release` 不自动删 tag（与 GitHub 一致，需 cleanup 再删 tag）；上传走真实 HTTP POST 到本地 uploads 服务器（流式 body + Content-Length）。
- **成功多片**（3.2MB 随机大文件、part_mib=1 → 4 片）：全流程 rc=0；release published、tag→C；资产连续命名、每片/非末片大小约束、SHA256SUMS ↔ 远端 digest 一致、重组 sha == summary；notes 内容（tag/C/seq/requester 特殊字符 `SaveSync 测试=1`/copy /b/cat/voxy/分片表）；zip 无 `.github/.git/seq`、含中文文件名与嵌套目录、testzip 通过；summary 一致；fallback 输出 committed no-op；同 tag 再次 dispatch 被拒绝且无新副作用。
- **失败注入**：① 上传第 2 个资产 502（`fail_upload.log`）：job failed；无 release、无 tag；`cleanup verified: no release and no tag remain`。② 发布后资产核对失败（`fail_after_publish.log`，模拟 size 不符）：job failed；**已发布的 release 与 tag 均被删除**；`cleanup verified`。③ PATCH 失败（`fail_patch.log`）：draft release 与 tag（若已建）被删；verified。
- **校验拒绝（11 类，全部无远端副作用）**：无效 target_sha；part_mib=2000；part_mib=0；tag seq 与 archive_seq 不符；tag 格式非法；tag 已存在；source_ref 指向非 target；source_ref 不存在；target 非 root（有父）；C 缺 workflow 文件；C 的 seq 值不为 seq+1；C 缺 seq 文件。
- **边界**：canonical 非 test 前缀 tag + 含中文 user + 带引号/尖括号的 requester（`玩家 "Alice" <a@b>`）→ 成功、≥2 片、`0-part-…` 命名、发布 + tag→C。
- 说明：本地 Git Bash 的 `sha256sum` 对二进制文件输出行首 `*`；workflow 已兼容（剥 `*`）；Ubuntu 不会输出 `*`。

`validate_wf.py`：PyYAML 解析 + 逐 run 块 `bash -n` + 内嵌 cleanup/verify/upload/py 编译 + 检查 run 块无 `${{` 插值 → 全绿。

---

## 12. 权限、安全与仓库设置

### 12.1 权限清单（已实测）

用户已为 fine-grained PAT 配置（对 `Mr-J-D-J/Structure-1`）：
- **Contents: Read and write** — worker：ls-remote/fetch、上传 C 到临时 ref、force push main/测试分支、读 release；workflow 内 `GITHUB_TOKEN`：建 tag ref、建/删 release、上传资产、发布、清理。
- **Actions: Read and write** — worker：`workflow_dispatch`（POST dispatches）、查询 run 状态/日志、必要时取消；workflow 自身不需要 Actions 权限（不查 run）。**实测**：dispatch 返回 204、run 可查询（Actions R/W 生效）。
- **Workflows: Read and write** — 推送/更新 `.github/workflows/savesync-archive.yml` 到 main（seeder 实测：普通 ref 与含 `.github/workflows/` 的 ref 均可推，exit 0）。若缺此权限，git push 含 workflow 的提交会被 GitHub 拒绝；仅 dispatch 而不改 workflow 不需要它。
- **Metadata: Read**（fine-grained 必带）— 读取仓库元数据。

**不需要**（本方案不请求、不使用）：Administration（不建仓、不改分支保护/设置/协作者）、Secrets/Variables（不写 secret/variable；PAT 不进 workflow）、Pages、Packages、Pull requests、Issues、Environments、Deployments、Checks、Statuses 等。Workflow 内唯一凭据是 `GITHUB_TOKEN`（`contents: write`，单 job 有效、job 结束即失效）；**用户 PAT 不出现在 workflow 文件/run 中**。未使用 classic PAT（若用 classic，对应 `repo` + `workflow` scope；本机只验证了 fine-grained 路径）。

**token 使用纪律**（harness/worker 同）：只从本机文件/环境读入内存；git 通过 `GIT_CONFIG_COUNT/KEY_0/VALUE_0` 注入 `http.https://github.com/.extraHeader`（值 `AUTHORIZATION: basic base64(x-access-token:<token>)`，实测可用；`Bearer` 形式的 git extraheader 在本机曾被 GitHub 拒绝并触发 credential-manager 等待，**不要用 Bearer 给 git**；REST API 用 `Authorization: Bearer <token>` 正常）；不写进 argv、不打印、不写日志/URL；脚本输出做 token/base64 脱敏。`gh` 在 workflow 中只读取 `GH_TOKEN=${{ github.token }}`。

### 12.2 仓库设置（seeder 实测 + 本次观测）

- 默认分支 `main`；Actions `enabled=true`、`allowed_actions=all`、`default_workflow_permissions=write`。
- main 未被 force push 保护；工作流通过普通 fast-forward 更新（测试未改 main）。
- workflow 文件必须在默认分支 `main`（dispatch 才可用）；每个归档提交 C 也携带同一 workflow 文件（`git archive` 排除，但 C 树保留），归档后新 main 仍有 workflow 供下一次归档。
- 仓库为公开仓（归档快照/SHA256SUMS 公开可见；token 不公开）。公开仓标准 runner 不计费（以 GitHub 当期政策为准）；私有仓会消耗 Actions 分钟。

### 12.3 威胁模型/注意点

- `workflow_dispatch` 只有具备写权限的 token 才能触发；workflow 只信任经过校验的 inputs 与「source_ref 指向的 root commit」。`tag_name`/`requester` 仅作为数据（无 `eval`、无 `${{ }}` 插值进脚本）；notes 中会原样出现 requester（最多 64 字符、无控制字符；仅 Markdown 文本，不含 HTML 渲染风险——GitHub Release body 按 Markdown 渲染，`requester` 中 HTML 标签会被转义/过滤，但**不要**把它当可信 HTML）。
- `actions/checkout@v4` 未 pin SHA（供应链残余风险；可后续 pin，但不影响功能）。
- workflow 权限仅 `contents: write`，不能改 Actions/Secrets/设置；GITHUB_TOKEN 不能触发新的 workflow run（不会递归触发）。
- concurrency 防同 tag 并发；不同 tag 并发理论上前提是 tag 名不同。若两个不同 tag 指向同一 C 会各自建 release（允许，worker 不会这样做）。

---

## 13. 限制、边界与未验证项

**平台/资源限制（实测或官方）**：
- **单附件 < 2 GiB（2,147,483,648 B）**：workflow 以 `part_mib ≤ 1999` + 逐片硬断言保证；2000MiB 及以上直接拒绝（契约要求）。实测 part_mib=2000 被拒。
- **单 release ≤ 1000 个附件**：分片 ≤ 999 + SHA256SUMS；超过在分片前失败并提示增大 part_mib。分片后缀 3 位从 001 起（001..999）。
- **ubuntu-latest 磁盘**：本次实测 `/dev/root` 145G，checkout 后可用 85G（42% used）。对 2.19GB 快照：git 对象 ~1.75GB + 工作树 ~2.19GB（校验后立即删除）+ archive.zip（见 §10.7）+ 分片（=archive 大小）——峰值约 6–8GB，余量充足。若未来托管 runner 规格变化，先看 step 日志里的 `df -h`；不足时失败会清理（package 失败在 arm 之前，无远端副作用）。
- **job 超时 120 分钟**（自设）；GitHub 上限 6h。小树 run 全程 2–3 分钟（几乎全花在 `actions/checkout` main 1.75GB）；大快照见 §10.7。
- **每次 run 都 clone main（depth 1，~1.75GB）**：即使 target 是小树；e2e 小树也需 ~2 分钟。可优化（sparse checkout/仅取 workflow）但本次未做（lead：不必过度优化）。
- **zip 不含 `.git` 历史**：归档是快照备份，不是 git bundle（旧历史由 C 前的 bundle/本 release 快照承载；reopen 后 main 变为单提交 C）。
- **Actions 排队/并发**：GitHub 托管 runner 可能排队（本次 run1 曾 queued ~7s；基本随到随跑）；同 tag 串行。
- **PAT 过期/吊销**：需用户续期；workflow 只依赖 GITHUB_TOKEN。
- **tag 已存在（含旧 draft）**：拒绝；陈旧 draft/标签需人工清理（§14）。若 runner 被硬杀导致半成品残留同样如此。
- **git archive zip 未加密**；公开仓中存档内容公开（用户已知/接受）。

**本次未验证/未做（如实声明）**：
1. **正式全量归档（main 2.19GB 快照、默认 part_mib=1800）未在真实 Actions 上执行**（需 lead 批准正式归档；e2e 用的是 archive-e2e 小树 + 独立分支）。与全量最接近的真实测试是 run7（基于 main 全量树的 C + part_mib=64，见 §10.7）。
2. **真实 Actions 上的「上传中途失败 / 发布后核对失败 / PATCH 失败」清理**：未注入故障（生产 workflow 是确定性的，没有故障注入开关；仅本地 mock 做了三类故障注入并全 PASS）。真实 Actions 已验证的清理相关事实：run1 失败后 fallback 通过 API 删除了真实 draft release 并验证无残留；workflow 内 cleanup 的 `DELETE release` 与 run1/我的清理用的是同一 API/命令模式；`DELETE git/refs/tags/<tag>` 在真实仓库验证过（我清理 small2 的 tag → 204）；run6 验证了拒绝时不触碰既有 release。
3. **取消（cancel）/超时（job timeout）路径**：未真实触发；trap 对 INT/TERM 与 `always()` fallback 的设计如 §7；本地未模拟 SIGTERM 下的 trap。
4. **大快照（run7）24 片的「本机全量下载→重组→zip testzip」未完成**：下载进行到第 2 片时 release 已被平台清理流程删除（`part-001` 已下载并核对：67,108,864 B、sha256 `6b204d7c…4dde` == SUMS/资产 digest；`part-002` 404）。该 run 的替代证据：run 内 `unzip -tq` 对 1,555,492,294 B 全量 zip 通过、`cat parts | sha256sum == archive_sha256` 重组校验通过、24 片 API digest 全部 == SHA256SUMS（发布前后各核对一次）、zip 条目数 4231 与树一致。完整「下载→逐片 sha→重组→zip testzip→内容审计」链路由 run3（2 片）与 run2（1 片）完成（§10.3、§10.4）。
5. 未做 actionlint（本机无）；做了 PyYAML + bash -n + 内嵌 python 编译 + 真实运行。
6. 未测试 GitHub Enterprise Server / 自托管 runner / 私有仓计费；未测试 tags 含 `/` 或 unicode user 的真实 GitHub release（本地 mock 测过 unicode tag：GitHub 是否接受 unicode tag 名未实测；当前 user 固定 `SaveSync`）。
7. 未做 UI 侧操作（e2e-h 负责）；未改模组 Java 源码；未改 D 原始 4294 文件（seeder 证据）。

---

## 14. 运维 / 排障

- **查 run**：`gh run list --repo Mr-J-D-J/Structure-1 --workflow=savesync-archive.yml --json databaseId,displayTitle,status,conclusion,url` 或 API `/repos/.../actions/workflows/savesync-archive.yml/runs`；按 `display_title == "SaveSync Archive <tag>"`。日志：`gh run view <id> --repo Mr-J-D-J/Structure-1 --log-failed`，或 API `GET /actions/runs/<id>/logs`（zip；含 `SAVESYNC_ARCHIVE_SUMMARY_BEGIN/END`）。
- **查 release**：`gh release view <tag> --repo Mr-J-D-J/Structure-1`；API `GET /releases/tags/<tag>`；tag 指向：`git ls-remote https://github.com/Mr-J-D-J/Structure-1.git refs/tags/<tag>`。
- **常见失败信息**：`invalid target_sha` / `invalid source_ref` / `invalid part_mib` / `invalid tag_name ...` / `refusing to overwrite: tag already exists on remote` / `a release (possibly draft) already exists for tag` / `source_ref does not exist on remote` / `source_ref ... points to ..., not to target_sha` / `target_sha must be a root commit` / `missing .github/workflows/savesync-archive.yml` / `savesync-archive-seq.txt in C is X, expected Y` / `DRAFT RELEASE CREATE VERIFY FAILED` / `upload FAILED for <file>` / `ASSET VERIFY FAILED` / `PUBLISH VERIFY FAILED` / `TAG CREATE VERIFY FAILED`。
- **半成品清理（手动）**：先删 release（按 tag 列表找 id，含 draft）：`gh api --method DELETE repos/Mr-J-D-J/Structure-1/releases/<id>`；再删 tag：`gh api --method DELETE repos/Mr-J-D-J/Structure-1/git/refs/tags/<tag>`（仅当它指向预期 C；`git ls-remote` 确认）；删 staging ref：`git push https://github.com/Mr-J-D-J/Structure-1.git :refs/savesync-archive/<runId>`。注意 `Clear-ArchiveE2E.ps1` 默认 dry-run，删除范围可能含 `archive-e2e` 分支/所有 archive refs，使用前看清参数。
- **重试**：失败且清理干净后可直接用同一输入重新 dispatch（tag 不存在即可）；若 worker 报告 run 失败但 release 存在，检查日志 `cleanup incomplete` 并手动清理后再重试；**不要**手工把失败 run 的 draft 发布。
- **worker 侧**：`display_title` 匹配不到时注意 run 可能 queued 数秒；成功判定后若 `releases/tags` 暂 404 可短轮询（e2e 实测成功后立即存在）；失败时 worker 仍应删 staging ref 并 best-effort 删 release/tag。

---

## 15. 与各 owner 的交接

- **core-h / worker**：调用契约见 §8；已与 core-h 对齐（inputs、display_title、published release、资产命名、SUMS 必备、失败清理）；worker 只需 run 成功后查 `releases/tags/<tag>`。实测 e2e worker（core-h 实现）真实归档成功。
- **e2e-h**：真实归档 run2 独立核对 48/48 PASS（§10.4）；archive-e2e 重置/清理由 e2e/seeder 负责；本文件不声称 UI/ADOPT 屏交互结果。
- **seeder-h**：main 安装/更新与 E/D ff、archive-e2e 重建、清理；权限实测；测试产物已全部清理（我的 run3 由我清、run7 与 e2e 的 `0-adf4db…` + `archive-e2e` 由 seeder 清；`refs/savesync-archive/*`=0；releases/tags=0）；最终远端仅 `main@384914aa…`。
- **test-h**：真实证据可引用 §10 / `test-logs/archive-workflow/real/`；本地 mock 与真实结果分开标注（mock 不作为线上实测）。
- **docs-h**：最终口径以本文件 §2–§8 为准（v3：tag→draft→upload by id→verify→publish；REST 创建 draft 取 id；不用 `gh release create/upload`；新增 python3 依赖、流式上传 helper；`requester` 可空;`part_mib` 1..1999；cleanup 行为；timeout 120min；concurrency job 级；实测限制"ubuntu 可用 ~85G"）。
- **builder-h**：需提交到模组仓的：`scripts/archive-workflow/`（模板+local-mock+harness+README）、`docs/ARCHIVE-WORKFLOW-NOTES.md`、`test-logs/archive-workflow/**`；**不要**把 workflow 放回模组仓 `.github/workflows/`（仅 `build.yml`）。本文件由 workflow-h 写入，builder-h 纳入主题提交。

---

## 16. 变更记录

- **v1**（41,571 B / `ee9c34f5…6cf8`；main `1908cc8`）：初版；tag 仅 `test-` 可选前缀；资产核对漏算 SHA256SUMS 自身；`gh release create --draft` + 按 tag 查 id。
- **v2**（42,348 B / `e28eb4d9…a2a3`；main `b3e7d01`）：verify 纳入 SHA256SUMS 自身（大小+自身 sha256）；`sha256sum` `*` 行首兼容。真实 run1 暴露 untagged draft bug。
- **v3**（49,120 B / `a8e74d6d…4b09ee`；main `384914aa`，当前）：publish 全面改为 REST：先建 tag ref → `POST /releases` JSON 取 id → 流式上传 by id → 资产核对 → PATCH draft=false → 最终校验；cleanup 增加 `RELEASE_ID`；新增 `savesync-upload-asset.py` helper；`gh release *` 命令不再使用。本地 mock 54 PASS；真实 run2/3/4/5/6（+run7）见 §10。
