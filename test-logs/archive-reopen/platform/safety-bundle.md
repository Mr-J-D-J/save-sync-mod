# T18 安全备份：Structure-1 归档重开前 git bundle

- 状态：**完成**（2026-12-30 20:36:34–20:37:03 +08:00 / `2026-12-30T12:36:34Z–12:37:03Z`）
- 执行人：seeder-h
- 目的：在给 Structure-1 `main` 加入 `.github/workflows/savesync-archive.yml` + `savesync-archive-seq.txt`、以及任何归档重开（会**强制推送单提交覆盖 main 历史**）之前，为当前完整 main 历史留一份可离线恢复的 git bundle。
- **备份放 D，不占 E**；D 原存档及其备份 `D:\save-sync-backup-20261230\联机` 未动；E 副本仅被只读打包，`HEAD=4678a4d…`、status clean。

## 1. 产物

| 项 | 值 |
|---|---|
| Bundle 路径 | **`D:\save-sync-backup-20261230\Structure-1-pre-archive-20261230.bundle`** |
| 大小 | **1,813,148,048 bytes（1,729.15 MiB / 1.688 GiB）** |
| SHA-256 | **`187fc45da0cba01d3f7c8d809835660a78f721aefc0f280da0a8cad39782193d`** |
| 生成时间（mtime UTC） | `2026-12-30T12:37:03Z` |
| 源 | `E:\save-sync-save-copy\联机`（`HEAD=4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`，main，6 commits，4231 files） |
| 命令 | `git -C E:\save-sync-save-copy\联机 bundle create D:\save-sync-backup-20261230\Structure-1-pre-archive-20261230.bundle --all` |
| 生成耗时 / 退出码 | 28.28 s / **0** |
| 备份前后空间 | D free 27,534.0 → (创建后) ~25,900 →（还原校验临时 clone 删除后）**25,804.8 MiB**；E free 842.2 MiB（**未变**） |

> 注：bundle 创建后到最终校验期间 D 上临时还原 clone 约 1,729.2 MiB，已删除；bundle 本体保留（1,729.15 MiB）。`D:\save-sync-backup-20261230\` 现同时含：`联机`（D 原存档备份）、`backup-manifest.*`、`Structure-1-pre-archive-20261230.bundle`。

## 2. bundle 自校验（`git bundle verify`，exit 0）

```
The bundle contains these 3 refs:
4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a refs/heads/main
4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a refs/remotes/origin/main
4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a HEAD
The bundle records a complete history.
The bundle uses this hash algorithm: sha1
D:/save-sync-backup-20261230/Structure-1-pre-archive-20261230.bundle is okay
```

- `git bundle list-heads` 与上一致（3 个 ref 都指向 `4678a4d…`；`refs/heads/main`、`refs/remotes/origin/main`、`HEAD`）。
- 完整历史（无 prerequisite / 不依赖其他仓库）；SHA-1 对象格式；6 个提交全部包含。

## 3. 可恢复性实测（从 bundle 克隆 → 对比 → 删除临时件）

在 D 上临时 `git clone --bare <bundle> D:\save-sync-backup-20261230\.bundle-restore-check-<HHmmss>`（不动 E 工作树、不碰 D 原存档）：

| 检查 | 结果 |
|---|---|
| clone 退出码 / 耗时 | 0 / 12.7 s（临时 clone 1,729.2 MiB） |
| 还原后 `HEAD` | `4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`（= 当前 main） |
| `HEAD^{tree}` vs 源 | 相等（同一 tree ID） |
| `git rev-list --count --all` | **6** |
| `git ls-tree -r HEAD` 文件数 | **4231** |
| `git fsck --no-dangling --no-progress` | exit **0**，无输出 |
| 临时 clone | 校验后**已删除**（`RestoreTempRemoved=True`）；bundle 本体保留 |

→ bundle 可独立、完整还原 6 提交历史与 4231 文件树，可用于回滚（见 §5）。

## 4. 证据文件

- `test-logs/archive-reopen/platform/safety-bundle.json`（路径/字节/SHA-256/verify/list-heads/restore 结果）
- `test-logs/archive-reopen/platform/bundle-create.log`（命令输出、verify、heads、restore 摘要）
- 本文件 `safety-bundle.md`

## 5. 恢复方法（仅文档，未触发）

```powershell
# 方案 A：全新 bare 备份仓（离线）
git clone --mirror 'D:\save-sync-backup-20261230\Structure-1-pre-archive-20261230.bundle' 'D:\save-sync-backup-20261230\restore-from-bundle.git'
# 方案 B：克隆成工作仓
git clone 'D:\save-sync-backup-20261230\Structure-1-pre-archive-20261230.bundle' '<restore-dir>'

# 若要把远端 main 恢复到归档前历史（需 lead 明确批准；会改写已归档/已重开后的 main，属 force 操作）：
#   git push --force origin <restored-main-sha>:refs/heads/main   # 仅在决定回滚归档时
```

- 恢复前请先核对 bundle SHA-256 = `187fc45d…2193d`（上表）。
- 归档重开成功后远端 `main` 会变为单提交 C；旧 6 提交历史仅存于本 bundle（及 GitHub 上原 run/release 附件? 注意：release 的 zip 是**工作树快照**，不含 `.git` 历史；因此本 bundle 是**唯一保留旧提交历史**的本地离线备份，务必保留在 D，不要删）。
- bundle 不含 token/凭据；含的是公开仓 `Structure-1` 的历史（已在 GitHub 公开）。

**结论：归档重开前的安全备份已完成、自校验通过、可恢复性实测通过（D 上 1,729.15 MiB；E 未占用）。**
