# SaveSync 归档快照 · `test-small2-0-56ba73227d091817e86a51fb9adca67d9de7fcdf-SaveSync-2026-12-30-21.14`

本 Release 由 SaveSync 归档重开（Archive & Reopen）流程自动生成，是**旧存档仓库快照的备份**。
Release tag 指向归档提交 C（`56ba73227d091817e86a51fb9adca67d9de7fcdf`）；附件是 C 的工作树 zip 分片，**不含 `.git` 历史**。

## 归档信息

| 项 | 值 |
|---|---|
| Release tag | `test-small2-0-56ba73227d091817e86a51fb9adca67d9de7fcdf-SaveSync-2026-12-30-21.14` |
| 归档序号 archive_seq | `0`（提交 C 内的 `savesync-archive-seq.txt` 为 `1`） |
| 目标提交 target_sha (C) | `56ba73227d091817e86a51fb9adca67d9de7fcdf` |
| 发起者 requester（git user.name） | `SaveSync` |
| 创建时间（UTC） | 2026-12-30T13:16:15Z |
| 仓库 | `Mr-J-D-J/Structure-1` |
| 分片大小 part_mib | 1 MiB（每片均 < 2 GiB） |
| 分片数 | 2 |
| 合并后 zip 大小 | 1951189 bytes（0.00 GiB） |
| 合并后 zip SHA-256 | `6967c5ed898c776cbb834121b7e91e851dca6490ba952794eaf61aed6f7fae9a` |
| Workflow run | https://github.com/Mr-J-D-J/Structure-1/actions/runs/52757490592 |

## 附件

| 文件 | 大小（bytes） | SHA-256 |
|---|---:|---|
| `0-part-001.zip` | 1048576（1.00 MiB） | `2a7e0cd5e0a86b420f1100aae6fa07030584f76824fd5af257efaecd15fe635e` |
| `0-part-002.zip` | 902613（0.86 MiB） | `c204e7982a44e95ccea9349e1972daace3a9f9dc41be6e2f5495f6795d557b02` |
| `0-SHA256SUMS.txt` | - | 上述分片的 SHA-256 清单（`sha256sum -c` 格式） |

分片合计 1951189 bytes（0.00 GiB），与合并后 zip 大小一致。

## 恢复方法

这是一个**仓库快照 zip**：内容为该存档当时的受管文件（不含 `.git`、`.github/`、`savesync-archive-seq.txt`）。
`voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.log`、`*.tmp`、`*.bak`、`level.dat_old` 等受管排除文件不在快照内（其中 voxy 按原规则重建，其余会自动重新生成）。

1. **下载**：把本 Release 的**全部**分片和一个 `0-SHA256SUMS.txt` 下载到同一目录。
2. **校验分片**（可选但推荐）：
   - Linux/macOS：`sha256sum -c 0-SHA256SUMS.txt`
   - Windows PowerShell：对每个文件 `Get-FileHash -Algorithm SHA256 <文件名>`，与上表（或 SHA256SUMS.txt）中的值比对。
3. **按编号顺序合并分片**：
   - Windows CMD（按 001、002… 顺序逐个列出，不要用通配符）：

     ```bat
     copy /b 0-part-001.zip+0-part-002.zip merged.zip
     ```

   - Linux/macOS：

     ```bash
     cat 0-part-*.zip > merged.zip
     ```

   也可以用 7-Zip 等工具按顺序合并。合并后的 `merged.zip` 的 SHA-256 应等于 `6967c5ed898c776cbb834121b7e91e851dca6490ba952794eaf61aed6f7fae9a`：
   - Linux/macOS：`sha256sum merged.zip`；Windows：`certutil -hashfile merged.zip SHA256`。
4. **解压并放回存档目录**：把 `merged.zip` 解压（例如解压到一个空目录），将解压出的内容放到 `saves/<存档名>/` 下。
   建议先备份当前 `saves/<存档名>/`（改名或复制一份），不要直接覆盖到唯一副本上；也可以先解压到 `saves/<新名字>/` 验证能进世界后再替换。
5. **voxy / 日志**：`voxy/` 不在包内，进入世界后按原规则重新生成；`logs/`、`session.lock`、`crash-reports/` 等会自动重建。
6. **其他设备**：把快照解压到对应 `saves/<存档名>/` 后，按正常流程重新关联同步仓库即可（快照不含 `.git` 历史，`.gitignore` 与 `.sync-chunks` 等受管文件随包恢复）。

## 说明

- 这是归档重开前旧历史的**备份快照**；归档重开成功后存档仓库的 `main` 会被替换为单个提交 C（其树=本快照 + `.github/` + `savesync-archive-seq.txt`）。
- 本 Release 与 tag 均由 GitHub Actions 使用仓库内置 `GITHUB_TOKEN` 创建（未使用个人 PAT）。
- 归档序号（seq）是 `<seq>`；`<seq>-SHA256SUMS.txt` 仅列出分片，不包含本说明。

