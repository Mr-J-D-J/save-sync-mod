# archive-workflow — 归档重开线上发布 workflow 模板与测试工具

本目录是 **Structure-1 存档仓** `.github/workflows/savesync-archive.yml` 的模板与验证工具（不是模组源码仓的 CI；模组仓 `.github/workflows/` 只有 `build.yml`）。

## 文件

| 路径 | 说明 |
|---|---|
| `savesync-archive.yml` | **Workflow 模板（唯一真源）**：49,120 B；sha256 `a8e74d6d334106b79c1ff2a9057fa14687bf0dbed852d1b8603d584b9c4b09ee`；git blob `b8b924dc27532ce012637546c8ee8321eeb25458`。与 Structure-1 `main` 的 `.github/workflows/savesync-archive.yml` 逐字节一致。修改后需 seeder/维护者以普通 commit 更新 Structure-1 main，并把同 blob 写入每个新的 C（归档后重开 main 仍带 workflow）。 |
| `harness/wf_test.py` | 真实 Actions 测试 harness：`build`（构造 root C_test 并推 `refs/savesync-archive/test-*`）/`dispatch`（REST dispatch + 轮询 + 下载日志解析 summary）/`verify`（release/assets/SHA256SUMS/digest/tag→C/main 等 34 项）/`download`（下载全部分片、逐片 sha256、重组 zip 校验、zip 内容审计）/`cleanup`（删 release+tag+staging ref 并验证）/`failure`（故意非法输入，确认 failure 且无副作用）。 |
| `harness/verify_e2e.py` | 对 e2e-h 的真实归档 run（52757949599 / tag `0-adf4db23…`）的独立 48 项核对脚本（只读 API/日志/下载）。 |
| `harness/test_existing.py` | 真实负向：对已存在的 release/tag 再 dispatch 同 tag → 必须 `refusing to overwrite`，既有 release/tag/main 字节级不变。 |
| `harness/big1.py` | 用 GitHub Git Data API 在 **main 全量树**上构造 root C（base_tree + seq=1；零 blob 下载）→ `refs/savesync-archive/test-big1`；供大快照 part_mib=64 多片测试。 |
| `harness/run_failures.py` | 并行发起两个失败用例（part_mib=2000；不存在的 source_ref）。 |
| `harness/validate_wf.py` | 模板静态校验：PyYAML 解析、逐 run 块 `bash -n`、内嵌 python 编译、run 块无 `${{` 插值。 |
| `local-mock/` | 本地 dry-run：`driver.py`（bare remote + 环境模拟 + 本地 uploads HTTP 服务器）、`mockgh.py`（`gh api`/`gh release` 子集 mock）、`run_cases.py`（20 场景 / 54 断言）、`bin-gh`/`bin-python3`（Git Bash 包装）。日志见 `test-logs/archive-workflow/local-mock/`。 |

## 安全约定

- harness 从 `E:\save-sync-mod-secrets\github-token.txt` 读取 fine-grained PAT 到内存；**绝不**打印/写日志/放 argv。
- git 走 HTTPS 时通过子进程环境 `GIT_CONFIG_COUNT=1 / GIT_CONFIG_KEY_0=http.https://github.com/.extraHeader / GIT_CONFIG_VALUE_0=AUTHORIZATION: basic base64(x-access-token:<token>)` 注入（实测有效；不要用 `Bearer` 给 git，GitHub 会 401 并触发 credential-manager 交互）。REST API 用 `Authorization: Bearer <token>`。
- workflow 本身只用 `GITHUB_TOKEN`（`GH_TOKEN: ${{ github.token }}`），不接收 PAT。
- 测试只用 `test-` 前缀 tag、`refs/savesync-archive/test-*`、独立 root C_test；**不改 main、不碰 `archive-e2e` 分支**（该分支归 e2e-h）；测试后清理并核对残留。
- `wf_test.py` 等脚本中 `HOME = D:\savesync-work\real`、`TEMPLATE` 指向本目录等为本机路径，换机需改；证据/状态输出都在 `D:\savesync-work\real\`，不写 E 盘大文件（E 盘空间小）。

## 快速用法（本机）

```powershell
$py = 'D:\Python311\python.exe'
# 静态校验
& $py 'E:\JavaProjects\save-sync-mod\scripts\archive-workflow\harness\validate_wf.py'
# 本地 mock（54 断言；日志写到 D:\savesync-work\mock\out）
& $py 'E:\JavaProjects\save-sync-mod\scripts\archive-workflow\local-mock\run_cases.py'
# 真实测试（示例：基于 archive-e2e 小树构造 test C → dispatch part_mib=1 → 核对 → 下载核对 → 清理）
& $py 'E:\JavaProjects\save-sync-mod\scripts\archive-workflow\harness\wf_test.py' build --name small2 --seq 0 --part-mib 1 --requester SaveSync --base-branch archive-e2e
& $py '...\harness\wf_test.py' dispatch --name small2 --timeout 1200
& $py '...\harness\wf_test.py' verify --name small2
& $py '...\harness\wf_test.py' download --name small2
& $py '...\harness\wf_test.py' cleanup --name small2
```

完整设计、真实 run 证据、失败清理行为、限制与未验证项见 `docs/ARCHIVE-WORKFLOW-NOTES.md`。
