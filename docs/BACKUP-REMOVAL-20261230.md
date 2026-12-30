# D 盘临时备份已按用户要求删除（2026-12-30 22:00 +08:00）

用户明确要求删除其在 D 盘的存档/仓库临时备份，并说明用户自备网盘存档备份。已由 lead 执行并核验：

- 已删除：`D:\save-sync-backup-20261230\`（包含 `联机` 4294 文件备份、`Structure-1-pre-archive-20261230.bundle` 仓库完整历史 bundle、`instance-pre-adapt` 旧 JAR 备份、`backup-manifest.*`）。
- 同时清理的当日临时目录：`D:\savesync-work\`（workflow 测试工作区）、`D:\save-sync-archive-e2e-build\`（测试分支构建目录）、`D:\Gradle\neoforge-src-view\`（源码查看临时目录）。
- **未删除/未改动**：D 正式实例 `1.21.1-NeoForge_21.1.268` 及其存档 `saves\联机`（HEAD `384914aa…`、clean、原 4294 文件未改）、`mods\savesync-0.1.0.jar`、`config\savesync-token.txt`；`E:\save-sync-save-copy\联机` 与 `E:\save-sync-mod-test\` 开发验证材料；用户的其它 D 盘文件。删除后 D 盘空余约 29.8 GiB。
- 因此：**本仓库文档/测试日志中此前关于 `D:\save-sync-backup-20261230` 及 bundle 的“存在/完好/可用于回滚”描述均已成为历史记录，文件现已不存在**。不得再把该路径当作可用的本地备份或回滚来源；存档保护以用户自备的网盘备份为准。
- 截至删除时：`Structure-1` `main = 384914aa…` 仍是未归档重开的历史（4 提交、4231 文件 + workflow/seq、`releases=0`、`tags=0`）；D 正式实例未首次启动；未做正式归档。因此这次删除不影响已交付状态或 `Structure-1` 历史。

后续若用户要正式执行 `/savesync archive`，请先确认其网盘备份（或外部备份）可用；本地已无本次创建的额外备份。
