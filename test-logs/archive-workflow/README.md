# test-logs/archive-workflow — 归档重开线上 Workflow 测试证据索引

对应说明：`docs/ARCHIVE-WORKFLOW-NOTES.md`。模板：`scripts/archive-workflow/savesync-archive.yml`（49,120 B / sha256 `a8e74d6d334106b79c1ff2a9057fa14687bf0dbed852d1b8603d584b9c4b09ee`）。全部证据为 2026-12-30 晚间的真实记录；只含日志/JSON/notes 摘要，**不含 token、不含大 zip/分片**。

> 编号约定：本目录/说明里的 run 编号即 `docs/ARCHIVE-WORKFLOW-NOTES.md` §10.1 的 #1–#7（与 lead 消息里按「成功 run 数」的临时编号不同；以 run id 为准）。

## 真实 Actions（Structure-1；未改 main）

| 目录 | run id / URL | 结果 | 关键事实 |
|---|---|---|---|
| `real/run1-e2e-failed-52755356828-v2-bug/` | [52755356828](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52755356828) | **failure**（v2 旧版 bug） | e2e 小树 C `c26db27e…`；Package 成功（1,951,189 B/1 片）；`gh release create --draft` 生成 untagged draft → 按 tag 查 release 列表取不到 id → 失败；**fallback 清理删除了 draft release 503939235**，`cleanup verified: no release and no tag remain`；main/staging 未受影响。`publish-step-excerpt.txt` / `run-meta.json` / `publish-step.log` |
| `real/run2-e2e-success-52757949599/` | [52757949599](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52757949599) | **success**（e2e 真实归档重开） | tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`；C `adf4db23…`；release 503958906；1 片 1,951,189 B + SUMS 81 B；archive sha256 `2d424584…40b2`；**独立 API 核对 48/48 PASS**（`verify.json`，含下载两资产重算 sha、zip testzip、zip 列表 == C 树 − workflow − seq、notes、main 未变）；archive-e2e 被 worker force 到 C。e2e release/tag/分支 13:35Z 后由 seeder 清理。 |
| `real/run3-workflowh-success-52757490592/` | [52757490592](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52757490592) | **success**（workflow-h 多片，`test-` 前缀） | tag `test-small2-0-56ba7322…-21.14`；C `56ba7322…`（root，来自 archive-e2e 小树 + seq=1）；**part_mib=1 → 2 片**（1,048,576 B + 902,613 B）+ SUMS 162 B；archive 1,951,189 B sha256 `6967c5ed…`；release 503955752；**34/34 API 检查 PASS**（`verify.json`）；**下载两片→sha 对照→合并 sha=summary→zip testzip/内容审计 PASS**（`download-verify.json`）；清理 release/tag/temp ref（`cleanup.json`）；133s。 |
| `real/run4-workflowh-fail-part2000-52758230513/` | [52758230513](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52758230513) | **failure**（负向） | `part_mib=2000` → `##[error]part_mib=2000 rejected: must be 1..1999 MiB …`；无 release/tag/ref 副作用；main 未变；116s。`error.txt` / `failure-result.json` |
| `real/run5-workflowh-fail-badsource-52758230624/` | [52758230624](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52758230624) | **failure**（负向） | 不存在的 `source_ref=refs/savesync-archive/test-nonexistent` → `##[error]source_ref does not exist on remote: …`；无副作用；main 未变；110s。 |
| `real/run6-workflowh-fail-existingtag-52759052548/` | [52759052548](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52759052548) | **failure**（拒绝覆盖） | 对已存在的 e2e tag 再 dispatch → `##[error]refusing to overwrite: tag already exists on remote: …`；既有 release 503958906（id/published_at/assets/body/draft）与 tag→C **完全未变**；main 未变；未建 staging ref；92s。`result.json`（6 checks PASS） |
| `real/run7-workflowh-success-big1-52759531930/` | [52759531930](https://github.com/Mr-J-D-J/Structure-1/actions/runs/52759531930) | **success**（大快照 24 片） | C `2faf4798…` = main 全量树（4233 文件 / 2.19GB）+ seq=1（GitHub Git Data API 构造，无 blob 下载）；`part_mib=64`；tag `test-big1-0-2faf4798…-21.26`；release 503972127；**archive 1,555,492,294 B sha256 `f3890b3a…`；24 片（23×67,108,864 + 11,988,422）+ SUMS 1,944 B；25 资产 1,555,494,238 B**；`package_seconds=61`、`upload_seconds=267`、`elapsed_seconds=332`、全 run **449s**；**34/34 API 检查 PASS**（`verify.json`）；notes 含 24 片 `copy /b` 列表；main 未变。下载复核部分：part-001 下载核对通过（sha256 `6b204d7c…`），随后 release 被清理脚本删除（13:37:37Z，`..final-cleanup-by-seeder.log`），其余未完成（详见 notes §10.7/§13）。 |

最终远端：`real/final-remote-state.json`（仅 main@`384914aa…`；branches 仅 main；releases=0；tags=0；archive refs=0）；seeder 复核记录见 `test-logs/archive-reopen/platform/`。E 副本/D 正式存档 clean@main（seeder 证据）。

## 本地 mock / 静态校验（非线上）

- `local-mock/*.log`：20 场景 dry-run（bare remote + mock `gh` + 本地 uploads HTTP 服务器）日志；`summary.txt` = **54 PASS / 0 FAIL**。含：多片成功（4 片）、上传失败/发布后核对失败/PATCH 失败 三类故障注入的 release+tag 清理、11 类输入校验拒绝、unicode tag/requester、同 tag 重跑拒绝。
- 脚本：`scripts/archive-workflow/local-mock/`；静态校验：`scripts/archive-workflow/harness/validate_wf.py`（PyYAML + 全部 `bash -n` + 内嵌 python 编译，OK）。
- 真实 harness：`scripts/archive-workflow/harness/`（`wf_test.py`、`verify_e2e.py`、`test_existing.py`、`big1.py`、`run_failures.py`）。
