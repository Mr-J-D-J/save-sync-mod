package dev.savesync.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static dev.savesync.core.CoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 分批提交/推送（含失败保留本地提交 → 补推 → 继续剩余批次）、planBatches 装箱、token 仅环境注入与脱敏、
 * SyncConfig 默认值与 extraExcludeRules 清洗。
 */
class BatchingAndTokenCoreTest {

    private Path caseDir;

    @AfterEach
    void cleanup() {
        deleteTree(caseDir);
        caseDir = null;
        Log.clearSecrets();
    }

    private Fixture fixture(String name) {
        Fixture f = CoreTestSupport.fixture(name);
        this.caseDir = f.caseDir();
        return f;
    }

    @Test
    void planBatches_greedyByBytesAndFiles_oversizedFileAloneWithWarning() {
        Fixture f = fixture("plan");
        SyncConfig cfg = config(f.b(), f.bare()).build();
        GitClient git = new GitClient(cfg);
        ManagedExcludes excludes = new ManagedExcludes(f.b(), git, List.of());
        LargeFileChunker chunker = new LargeFileChunker(cfg, git, excludes);
        PushBatcher batcher = new PushBatcher(cfg, git, chunker, excludes);
        List<Change> changes = List.of(
                new Change("a.txt", 60), new Change("b.txt", 40), new Change("c.txt", 10),
                new Change("d-big.bin", 200), new Change("e.txt", 10));
        List<String> warnings = new ArrayList<>();
        List<List<Change>> batches = batcher.planBatches(changes, 100, 2, warnings);
        // [a(60),b(40)] 字节=100/文件=2；c(10) 因文件数上限另起；d(200) 超字节独占；e(10) 另起。
        assertEquals(4, batches.size(), "应分为 4 批");
        assertEquals(List.of("a.txt", "b.txt"), batches.get(0).stream().map(c -> c.path).toList());
        assertEquals(List.of("c.txt"), batches.get(1).stream().map(c -> c.path).toList());
        assertEquals(List.of("d-big.bin"), batches.get(2).stream().map(c -> c.path).toList());
        assertEquals(List.of("e.txt"), batches.get(3).stream().map(c -> c.path).toList());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("d-big.bin") && w.contains("独占一批")),
                "超限单文件应独占一批并告警: " + warnings);
        // 空输入 → 空批。
        assertTrue(batcher.planBatches(List.of(), 100, 2).isEmpty());
        assertTrue(batcher.planBatches(null, 100, 2).isEmpty());
    }

    @Test
    void autoPush_multiBatchFailure_keepsCommits_thenPushPending_andContinuesRemainingBatches() throws Exception {
        Fixture f = fixture("batches");
        SyncConfig cfg = config(f.b(), f.bare())
                .pushBatchBytes(120)
                .pushBatchMaxFiles(2)
                .build();
        SyncService svc = new SyncService(cfg);
        String base = remoteHead(f.bare(), "main");
        // 5 个 30 字节文件（含中文目录名）；maxFiles=2 → 计划 3 批。
        String[] names = {"batch/part-1.txt", "batch/part-2.txt", "batch/part-3.txt", "批次/部分-4.txt", "批次/部分-5.txt"};
        for (String n : names) {
            write(f.b().resolve(n), "x".repeat(30));
        }
        // 允许第 1 次 push，第 2 次起拒绝：模拟首批已推、后续 push 失败。
        write(f.bare().resolve("reject-after.txt"), "1");
        PushResult failed = svc.autoPush();
        assertFalse(failed.success, "push 被拒时 autoPush 必须失败");
        assertTrue(failed.errorCode == SyncErrorCode.NON_FAST_FORWARD || failed.errorCode == SyncErrorCode.PUSH_FAILED,
                "错误码应为 NON_FAST_FORWARD/PUSH_FAILED，实际 " + failed.errorCode);
        // 变化含新建 .gitignore（受管块 >120B，独占一批）+ 5 个 30B 文件（maxFiles=2 → 3 批）→ 共 4 批。
        assertEquals(4, failed.batchesPlanned, "应计划 4 批（.gitignore 独占 1 批 + 5 文件按每批 2 个分 3 批）");
        assertEquals(1, failed.batchesPushed, "仅首批成功推送");
        assertTrue(failed.commitsCreated >= 2, "失败批次已创建本地提交，必须保留: " + failed.commitsCreated);
        assertEquals(failed.commitsCreated - failed.batchesPushed, failed.pendingRemaining,
                "未推提交数应等于已建提交减已推批次");
        assertTrue(failed.pendingRemaining >= 1);
        String afterFailHead = head(f.b());
        String remoteAfterFail = remoteHead(f.bare(), "main");
        assertNotEquals(afterFailHead, remoteAfterFail, "远端应停在首批");
        assertEquals(1, readPushLog(f.bare()).size(), "只应有 1 次成功 push");
        assertTrue(failed.message.contains("保留") || failed.message.contains("重试") || failed.message.contains("补推"),
                "失败消息应提示本地提交保留/可重试: " + failed.message);
        for (String n : names) {
            assertTrue(Files.isRegularFile(f.b().resolve(n)), "失败不得丢工作区文件: " + n);
        }
        assertFalse(git(f.b(), "status", "--porcelain").output().isBlank(), "剩余未提交变化应留在工作区");

        // 解除拒绝：先补推遗留提交（不产生新 commit），再 autoPush 继续剩余批次。
        Files.deleteIfExists(f.bare().resolve("reject-after.txt"));
        int pendingPushed = svc.pushPending();
        assertEquals(failed.pendingRemaining, pendingPushed, "pushPending 应补推全部遗留提交");
        assertEquals(afterFailHead, remoteHead(f.bare(), "main"), "补推后远端应等于失败时的本地 HEAD");
        assertEquals(afterFailHead, head(f.b()), "补推不得重做/重建提交");

        PushResult rest = svc.autoPush();
        assertTrue(rest.success, "补推后继续 autoPush 应成功: " + rest.message);
        assertEquals(SyncErrorCode.NONE, rest.errorCode);
        assertEquals(0, rest.pendingRemaining);
        assertTrue(rest.commitsCreated >= 1, "剩余未提交变化应继续成批提交");
        assertEquals(0, rest.pendingPushed, "遗留提交已补推完，不应重复补推");
        String finalHead = head(f.b());
        assertEquals(finalHead, remoteHead(f.bare(), "main"), "远端应到达最终提交");
        assertEquals(failed.batchesPlanned - failed.commitsCreated, rest.commitsCreated,
                "剩余未提交批次应全部补完（批次数 = 计划数 - 失败时已建提交数）");
        assertEquals(rest.commitsCreated, rest.batchesPushed, "剩余每批各产生一次 commit + push");
        List<String> tree = treePaths(f.bare(), "refs/heads/main");
        for (String n : names) {
            assertTrue(tree.contains(n), "远端树应包含全部文件: " + n);
            assertEquals("x".repeat(30), gitRaw(f.bare(), "show", "refs/heads/main:" + n));
        }
        // 每次成功 push 都是连续 fast-forward。
        List<String[]> pushes = readPushLog(f.bare());
        assertEquals(failed.batchesPushed + pendingPushed + rest.pendingPushed + rest.batchesPushed, pushes.size(),
                "push 次数 = 失败前已推批次 + 补推的遗留提交 + 剩余新批次");
        String expected = base;
        for (String[] p : pushes) {
            assertEquals("refs/heads/main", p[2]);
            assertEquals(expected, p[0], "push 必须从上次 new 快进");
            expected = p[1];
        }
        assertEquals(finalHead, expected);
        assertEquals("", git(f.b(), "status", "--porcelain=v1", "--untracked-files=all").output().strip(), "最终工作区应干净");
        PushResult noop = svc.autoPush();
        assertTrue(noop.success && noop.noChanges && noop.commitsCreated == 0);
        svc.close();
    }

    @Test
    void tokenInjectedOnlyViaEnv_notArgvConfigOrLogs_andMissingTokenFailsBeforeNetwork() {
        Path repo = fresh("token/repo");
        initRepo(repo, "main");
        write(repo.resolve("a.txt"), "hello\n");
        commitAll(repo, "base");
        String https = "https://github.com/Mr-J-D-J/Structure-1.git";
        gitOk(repo, "remote", "add", "origin", https);

        String token = "ghp_SYNTHETIC_CORE_TEST_TOKEN_0123456789abcdef";
        SyncConfig cfg = config(repo, repo)
                .allowedRemotes(List.of(https))
                .tokenSupplier(() -> token)
                .build();
        GitClient git = new GitClient(cfg);
        Map<String, String> env = git.buildEnvironment(true, null);
        assertEquals("0", env.get("GIT_TERMINAL_PROMPT"));
        assertEquals("never", env.get("GCM_INTERACTIVE"));
        assertEquals("", env.get("GIT_ASKPASS"));
        assertEquals("C", env.get("LC_ALL"));
        assertEquals("0", env.get("GIT_OPTIONAL_LOCKS"), "所有子进程应禁用 optional index locks");
        assertEquals("1", env.get("GIT_CONFIG_COUNT"));
        assertEquals("http.https://github.com/.extraHeader", env.get("GIT_CONFIG_KEY_0"));
        String basic = Base64.getEncoder().encodeToString(("x-access-token:" + token).getBytes(StandardCharsets.UTF_8));
        String expectedHeader = "AUTHORIZATION: basic " + basic;
        assertEquals(expectedHeader, env.get("GIT_CONFIG_VALUE_0"), "token 仅经 GIT_CONFIG_VALUE_0 环境变量注入");
        // 本地命令（非网络）不索取 token、不注入 header。
        Map<String, String> localEnv = git.buildEnvironment(false, null);
        assertNull(localEnv.get("GIT_CONFIG_VALUE_0"));
        assertNull(localEnv.get("GIT_CONFIG_COUNT"));

        // argv / .git/config / remote URL 均不含 token；remote 保持无凭据 HTTPS。
        List<String> cmd = git.buildCommand(List.of("fetch", "--prune", "origin", "main"));
        assertFalse(String.join(" ", cmd).contains(token), "argv 不得含 token");
        assertFalse(String.join(" ", cmd).contains(basic), "argv 不得含 basic 凭据");
        String gitConfig = read(repo.resolve(".git/config"));
        assertFalse(gitConfig.contains(token), ".git/config 不得含 token");
        assertFalse(gitConfig.contains("AUTHORIZATION"), ".git/config 不得含 header");
        assertEquals(https, gitOk(repo, "remote", "get-url", "origin"));

        // 日志/错误消息脱敏：token 原文、Authorization header、Base64 凭据均被遮盖。
        String raw = "GIT_CONFIG_VALUE_0=" + expectedHeader + " token=" + token + " Basic " + basic
                + " Authorization: basic " + basic;
        String safe = Log.sanitize(raw);
        assertFalse(safe.contains(token), "sanitize 后不得含 token 原文: " + safe);
        assertFalse(safe.contains(basic), "sanitize 后不得含 base64 凭据: " + safe);
        assertFalse(safe.toLowerCase().contains("authorization: basic"), "sanitize 后不得含 Authorization header");

        // token 缺失 → AUTH_MISSING，且消息不含任何哨兵。
        SyncConfig noToken = config(repo, repo).allowedRemotes(List.of(https)).tokenSupplier(null).build();
        GitError missing = assertThrows(GitError.class, () -> new GitClient(noToken).buildEnvironment(true, null));
        assertEquals(SyncErrorCode.AUTH_MISSING, missing.code);
        assertFalse(missing.getMessage().contains(token));

        // token provider 抛异常 → 包装 AUTH_MISSING，消息不泄漏 provider 异常文本中的哨兵。
        SyncConfig throwsToken = config(repo, repo).allowedRemotes(List.of(https))
                .tokenSupplier(() -> {
                    throw new IllegalStateException("provider boom " + token);
                }).build();
        GitError thrown = assertThrows(GitError.class, () -> new GitClient(throwsToken).buildEnvironment(true, null));
        assertEquals(SyncErrorCode.AUTH_MISSING, thrown.code);
        assertFalse(String.valueOf(thrown.getMessage()).contains(token), "AUTH_MISSING 消息不得含 token");
    }

    @Test
    void syncConfigDefaultsAndExtraExcludeRuleSanitization() {
        Path repo = fresh("config/repo");
        initRepo(repo, "main");
        SyncConfig def = SyncConfig.defaults(repo);
        assertEquals("main", def.branch);
        assertFalse(def.allowPublicRemoteSync);
        assertTrue(def.allowedRemotes.contains("https://github.com/Mr-J-D-J/Structure-1.git"),
                "默认 allowlist 应含私有存档仓 Structure-1");
        assertEquals(40L * 1024 * 1024, def.chunkThresholdBytes);
        assertEquals(20L * 1024 * 1024, def.chunkSizeBytes);
        assertEquals(512L * 1024 * 1024, def.pushBatchBytes);
        assertEquals(1500, def.pushBatchMaxFiles);
        assertTrue(def.extraExcludeRules.isEmpty());
        assertTrue(def.configWarnings.isEmpty());
        assertNull(def.tokenSupplier);

        SyncConfig c = config(repo, repo).extraExcludeRules(List.of(
                "voxy/", "*.log", "!.sync-chunks/", ".sync-chunks/", ".git/config", "custom/cache/",
                "", "   ", "# comment", "bad\nrule", ".sync-chunks/objects/abc")).build();
        assertEquals(List.of("voxy/", "*.log", "custom/cache/"), c.extraExcludeRules,
                "只保留合法追加规则；否定/换行/可能命中 .git 或 .sync-chunks 的条目应被忽略");
        assertTrue(c.configWarnings.size() >= 4, "每个被忽略条目都应有 warning: " + c.configWarnings);
        assertTrue(c.configWarnings.stream().anyMatch(w -> w.contains(".sync-chunks")), "应告警 .sync-chunks 被保护");
        assertTrue(c.configWarnings.stream().anyMatch(w -> w.contains(".git")), "应告警 .git 保护");
        // 受管内建规则不可被 extra 删除/否定；voxy 仍命中。
        ManagedExcludes ex = new ManagedExcludes(repo, new GitClient(c), c.extraExcludeRules);
        assertTrue(ex.isExcluded("voxy/anything.sst"));
        assertTrue(ex.isExcluded("logs/latest.log"));
        assertTrue(ex.isExcluded("session.lock"));
        assertTrue(ex.isExcluded("level.dat_old"));
        assertTrue(ex.isExcluded("nested/deep.tmp"));
        assertTrue(ex.isExcluded("crash-reports/c.txt"));
        assertTrue(ex.isExcluded(".DS_Store"));
        assertTrue(ex.isExcluded("Thumbs.db"));
        assertFalse(ex.isExcluded("region/r.0.0.mca"));
        assertFalse(ex.isExcluded("level.dat"));
        assertFalse(ex.isExcluded(".sync-chunks/manifests/abc.json"));
        assertFalse(ex.isExcluded(".sync-chunks/objects/abc"));
        assertTrue(ex.isExcluded("custom/cache/keep.bin"), "extra 目录规则应生效命中");

        // 非法配置：空 repo / 阈值不合法应抛 IllegalArgumentException。
        assertThrows(IllegalArgumentException.class, () -> SyncConfig.builder(repo).chunkSizeBytes(0).build());
        assertThrows(IllegalArgumentException.class, () -> SyncConfig.builder(repo).chunkThresholdBytes(10).chunkSizeBytes(20).build());
    }
}
