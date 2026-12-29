package dev.savesync.acceptance;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 验收测试基类：为每个用例生成独立证据日志并输出到标准输出，便于 run-acceptance.ps1 归档。
 *
 * <p>证据目录：{@code <project>/test-logs/acceptance/<runId>/cases/<Class>--<method>.log}。
 * 只记录路径与尺寸等非敏感信息；不写入任何 token、Authorization header 或 Base64 凭据。</p>
 */
@ExtendWith(AcceptanceTestBase.EvidenceExtension.class)
public abstract class AcceptanceTestBase {
    /** 本次验收运行 ID（由 run-acceptance.ps1 注入；缺省为 UTC 时间戳）。 */
    protected static final String RUN_ID = resolveRunId();
    /** 证据根目录。 */
    protected static final Path EVIDENCE_DIR = resolveEvidenceDir();

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    /**
     * 当前用例收集的证据行。JUnit 默认按类串行执行用例，因此用静态集合即可；静态方法（如 push 链校验
     * 辅助）也能写入当前用例证据。baseBefore 在每个用例开始时清空。
     */
    private static final List<String> evidenceLines = new CopyOnWriteArrayList<>();

    private static String resolveRunId() {
        String env = System.getenv("SAVESYNC_ACCEPTANCE_RUN");
        if (env != null && !env.isBlank()) {
            return env.replaceAll("[^A-Za-z0-9._-]", "_");
        }
        return DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(java.time.Instant.now());
    }

    private static Path resolveEvidenceDir() {
        String custom = System.getProperty("savesync.acceptance.evidenceDir");
        if (custom == null || custom.isBlank()) {
            custom = System.getenv("SAVESYNC_ACCEPTANCE_EVIDENCE_DIR");
        }
        Path base;
        if (custom != null && !custom.isBlank()) {
            base = Path.of(custom);
        } else {
            base = Path.of(System.getProperty("user.dir", ".")).resolve("test-logs").resolve("acceptance");
        }
        return base.toAbsolutePath().normalize().resolve(RUN_ID).resolve("cases");
    }

    @BeforeEach
    void baseBefore(TestInfo info) {
        // CI（Linux/无 E 盘夹具）环境不具备本地验收夹具：整包跳过而不是失败；纯策略单测由 core 自己的测试覆盖。
        Assumptions.assumeTrue(Files.isDirectory(AcceptanceSupport.TEST_ROOT),
                "验收测试需要本地可写测试根目录 " + AcceptanceSupport.TEST_ROOT + "（无该目录的环境自动跳过）");
        evidenceLines.clear();
        log("=== " + info.getTestClass().map(c -> c.getSimpleName()).orElse("?") + "#" + info.getTestMethod().map(m -> m.getName()).orElse("?") + " ===");
        log("runId=" + RUN_ID + " evidenceDir=" + EVIDENCE_DIR);
    }

    @AfterEach
    void baseAfter(TestInfo info) {
        String cls = info.getTestClass().map(c -> c.getSimpleName()).orElse("Unknown");
        String method = info.getTestMethod().map(m -> m.getName()).orElse("unknown");
        String name = (cls + "--" + method).replaceAll("[^A-Za-z0-9._-]", "_") + ".log";
        Path file = EVIDENCE_DIR.resolve(name);
        try {
            Files.createDirectories(EVIDENCE_DIR);
            String header = "# SaveSync acceptance evidence\n# test=" + cls + "#" + method + "\n# runId=" + RUN_ID
                    + "\n# utc=" + java.time.Instant.now() + "\n# ----\n";
            Files.writeString(file, header + String.join("\n", evidenceLines) + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.out.println("[acceptance] 无法写入证据文件 " + file + ": " + e);
        }
    }

    /** 追加一行证据（同时打印到标准输出，供 Gradle 日志归档）。静态上下文同样可调用。 */
    protected static void log(String message) {
        String line = "[" + TIME_FMT.format(java.time.Instant.now()) + "] " + message;
        evidenceLines.add(line);
        System.out.println("[acceptance] " + line);
    }

    /**
     * 断言仓库工作区干净：git status --porcelain 为空，且独立计算的 worktree tree 等于 HEAD^{tree}。
     * 供 Chunking / Exclusions / SyncStateMachine 等验收共用。
     */
    protected static void assertClean(Path repo) {
        org.junit.jupiter.api.Assertions.assertEquals(List.of(), AcceptanceSupport.statusEntries(repo),
                "工作区应干净（git status --porcelain 为空）");
        org.junit.jupiter.api.Assertions.assertEquals(AcceptanceSupport.independentWorktreeTree(repo),
                AcceptanceSupport.gitOk(repo, "rev-parse", "HEAD^{tree}"),
                "独立计算的 worktree tree 应等于 HEAD tree");
    }

    /** 断言当前运行环境具备可写的 E 盘测试根目录；否则跳过（CI 无 E 盘数据时不误报失败）。 */
    protected static void requireTestRoot() {
        Assumptions.assumeTrue(Files.isDirectory(AcceptanceSupport.TEST_ROOT),
                "缺少可写测试根目录 " + AcceptanceSupport.TEST_ROOT + "（独立验收环境专用）");
        try {
            Files.createDirectories(AcceptanceSupport.WORK_ROOT);
        } catch (IOException e) {
            Assumptions.abort("测试工作目录不可写: " + AcceptanceSupport.WORK_ROOT + " (" + e.getMessage() + ")");
        }
    }

    /** 断言真实只读测试数据存在（否则跳过）。 */
    protected static void requireRealData() {
        requireTestRoot();
        Assumptions.assumeTrue(Files.isDirectory(AcceptanceSupport.SAVE_COPY),
                "缺少只读真实存档副本 " + AcceptanceSupport.SAVE_COPY);
        Assumptions.assumeTrue(Files.isDirectory(AcceptanceSupport.LARGE_TEST_DATA),
                "缺少真实子集参考目录 " + AcceptanceSupport.LARGE_TEST_DATA);
    }

    /** 为当前用例创建干净的工作目录（位于 E:\save-sync-mod-test\work\<suite>\<name>）。 */
    protected static Path freshCase(String suite, String name) {
        return AcceptanceSupport.freshCaseDir(suite + "/" + name);
    }

    /** 供 JUnit 扩展占位（目前仅用于标识；证据生命周期由 @BeforeEach/@AfterEach 管理）。 */
    public static final class EvidenceExtension implements org.junit.jupiter.api.extension.Extension {
    }
}
