package dev.savesync.acceptance;

import dev.savesync.core.DirtyDecision;
import dev.savesync.core.RemotePolicy;
import dev.savesync.core.SaveEntry;
import dev.savesync.core.SaveScanner;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncOutcome;
import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.HelperTimeouts;
import dev.savesync.helper.PushJournal;
import dev.savesync.mod.GateTiming;
import dev.savesync.mod.HelperConflict;
import dev.savesync.mod.HelperLauncher;
import dev.savesync.mod.OpenPolicy;
import dev.savesync.mod.ScanRoots;
import dev.savesync.mod.SyncSettings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static dev.savesync.acceptance.ScanAllowlistAcceptanceTest.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * F 组（T11 新需求）：新默认值 + 门禁计时纯逻辑 + helper 命令行构建 + 连接失败分类。
 *
 * <p>不依赖 mod-h 自证：直接断言公开 API 的默认值/边界，以及从 SyncSettings 默认值到 ScanRoots 的实际行为。</p>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("F. 新默认值 / 门禁计时 / helper 启动参数 / 连接失败分类")
class NewDefaultsAndGateAcceptanceTest extends AcceptanceTestBase {

    private static final String BARE = "https://github.com/ExampleOrg/ManagedSave.git";

    // ------------------------------------------------------------------
    // F-01: 默认值（SyncSettings + SaveSyncConfig）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("F-01 新默认：includePclVersionSaves=false、startupTimeoutSeconds=20、helper.enabled=true、helper.pollSeconds=15（SyncSettings + SaveSyncConfig）")
    void f01_newDefaults() {
        requireTestRoot();
        SyncSettings d = SyncSettings.defaults();
        // 新需求三项
        assertFalse(d.includePclVersionSaves(), "PCL 跨版本扫描默认必须关闭（includePclVersionSaves=false）");
        assertEquals(20, d.startupTimeoutSeconds(), "门禁启动超时默认 20 秒");
        assertTrue(d.helperEnabled(), "独立 helper 默认启用（helper.enabled=true）");
        assertEquals(15, d.helperPollSeconds(), "helper 轮询游戏进程默认 15 秒");
        assertEquals(3600, d.helperTimeoutSeconds(), "helper 总时限默认 3600 秒（1 小时；T14）");
        // T16/T17 归档重开新默认
        assertTrue(d.archiveEnabled(), "[archive].enabled 默认应为 true");
        assertEquals(1800, d.archiveChunkTimeoutSeconds(), "[archive].chunkTimeoutSeconds 默认应为 1800（30 分钟，范围 60–7200）");
        // 既有默认（回归）：当前实例仍默认扫描、自动 pull/push 开、allowlist=Structure-1、公开仓禁写
        assertTrue(d.includeGameSaves(), "当前实例 saves 仍默认扫描");
        assertTrue(d.extraSaveRoots().isEmpty(), "默认无额外扫描根");
        assertTrue(d.autoPull(), "autoPull 默认开");
        assertTrue(d.autoPush(), "autoPush 默认开");
        assertTrue(d.enabled(), "总开关默认开");
        assertEquals(RemotePolicy.DEFAULT_SAVE_REPO, d.managedRemotes().get(0), "默认 allowlist 首项仍为 Structure-1");
        assertEquals(List.of(RemotePolicy.DEFAULT_SAVE_REPO), d.managedRemotes());
        assertFalse(d.allowPublicRemoteSync(), "allowPublicRemoteSync 默认 false");
        assertEquals("main", d.branch());
        assertEquals("confirm", d.sameCommitPolicy());
        assertEquals("confirm", d.behindPolicy());
        assertEquals(40, d.largeFileThresholdMiB());
        assertEquals(20, d.chunkSizeMiB());
        assertEquals(512, d.pushBatchMiB());
        assertEquals(1500, d.pushBatchMaxFiles());
        assertTrue(d.extraPatterns().isEmpty(), "默认无额外排除规则");
        log("SyncSettings.defaults(): includePclVersionSaves=" + d.includePclVersionSaves()
                + " startupTimeoutSeconds=" + d.startupTimeoutSeconds()
                + " helperEnabled=" + d.helperEnabled() + " helperPollSeconds=" + d.helperPollSeconds());

        // TOML 规格默认值（配置路径）：SaveSyncConfig 依赖 NeoForge ModConfigSpec（不在测试编译/运行 classpath），
        // 因此对配置源做独立静态审计：确认 [scan].includePclVersionSaves=false、[git].startupTimeoutSeconds=20(5–300)、
        // [helper].enabled=true、[helper].pollSeconds=15(5–120)，并核对旧键默认未回归。
        String cfg = readText(Path.of("src/main/java/dev/savesync/mod/SaveSyncConfig.java"));
        assertFalse(cfg.isBlank(), "应能读取 SaveSyncConfig.java 源文件（cwd=" + System.getProperty("user.dir") + "）");
        assertTrue(cfg.contains(".define(\"includePclVersionSaves\", false)"),
                "TOML [scan].includePclVersionSaves 默认必须为 false");
        assertTrue(cfg.matches("(?s).*defineInRange\\(\"startupTimeoutSeconds\",\\s*SyncSettings\\.DEFAULT_STARTUP_TIMEOUT_SECONDS,\\s*5,\\s*300\\).*"),
                "TOML [git].startupTimeoutSeconds 默认应为 SyncSettings.DEFAULT_STARTUP_TIMEOUT_SECONDS(=20)，范围 5–300");
        assertTrue(cfg.matches("(?s).*HELPER_ENABLED\\s*=\\s*BUILDER.*?\\.define\\(\"enabled\",\\s*true\\).*"),
                "TOML [helper].enabled 默认必须为 true");
        assertTrue(cfg.matches("(?s).*defineInRange\\(\"pollSeconds\",\\s*SyncSettings\\.DEFAULT_HELPER_POLL_SECONDS,\\s*5,\\s*120\\).*"),
                "TOML [helper].pollSeconds 默认应为 SyncSettings.DEFAULT_HELPER_POLL_SECONDS(=15)，范围 5–120");
        assertTrue(cfg.contains(".define(\"includeGameSaves\", true)"), "TOML [scan].includeGameSaves 默认仍应为 true");
        assertTrue(cfg.contains(".define(\"allowPublicRemoteSync\", false)"), "allowPublicRemoteSync 默认仍应为 false");
        assertTrue(cfg.contains("defineInRange(\"fetchTimeoutSeconds\", 300"), "fetchTimeoutSeconds 默认仍应为 300");
        assertTrue(cfg.contains("defineInRange(\"pushTimeoutSeconds\", 1800"), "pushTimeoutSeconds 默认仍应为 1800");
        assertTrue(cfg.contains("HELPER_TIMEOUT_SECONDS = BUILDER"), "应有 [helper].timeoutSeconds 配置项（T14）");
        assertTrue(cfg.matches("(?s).*defineInRange\\(\"timeoutSeconds\",\\s*SyncSettings\\.DEFAULT_HELPER_TIMEOUT_SECONDS,\\s*60,\\s*86_400\\).*"),
                "TOML [helper].timeoutSeconds 默认应为 SyncSettings.DEFAULT_HELPER_TIMEOUT_SECONDS(=3600)，范围 60–86400");
        log("TOML source audit: includePclVersionSaves=false, startupTimeoutSeconds=20(5..300), helper.enabled=true, helper.pollSeconds=15(5..120); legacy defaults intact");
        log("TOML source audit T14: [helper].timeoutSeconds default=3600, range 60..86400");
        // T16/T17 归档重开：[archive].enabled=true、chunkTimeoutSeconds=1800（60–7200）
        assertTrue(cfg.matches("(?s).*push\\(\"archive\"\\).*ARCHIVE_ENABLED\\s*=\\s*BUILDER.*?\\.define\\(\"enabled\",\\s*true\\).*"),
                "TOML [archive].enabled 默认必须为 true");
        assertTrue(cfg.matches("(?s).*defineInRange\\(\"chunkTimeoutSeconds\",\\s*SyncSettings\\.DEFAULT_ARCHIVE_CHUNK_TIMEOUT_SECONDS,\\s*60,\\s*7200\\).*"),
                "TOML [archive].chunkTimeoutSeconds 默认应为 SyncSettings.DEFAULT_ARCHIVE_CHUNK_TIMEOUT_SECONDS(=1800)，范围 60–7200");
        log("TOML source audit T16: [archive].enabled=true, chunkTimeoutSeconds=1800 (60..7200)");
        log("F-01 PASS: new defaults verified on SyncSettings.defaults() + SaveSyncConfig source audit");
    }

    // ------------------------------------------------------------------
    // F-02: 默认关闭 PCL 跨版本扫描 → ScanRoots 只扫当前实例；显式开启才扫其他版本
    // ------------------------------------------------------------------

    @Test
    @DisplayName("F-02 默认配置下 ScanRoots 仅当前实例根（不扫 PCL 其他版本）；显式 includePclVersionSaves=true 才纳入 versions/*/saves")
    void f02_defaultPclOff_scanRoots() {
        requireTestRoot();
        SyncSettings d = SyncSettings.defaults();
        Path caseDir = freshCase("newdefaults", "pcl-off");
        Path bare = caseDir.resolve("remotes/managed.git");
        initBare(bare);
        Path minecraft = caseDir.resolve("PCL/.minecraft");
        Path currentGd = minecraft.resolve("versions/1.21.1-NeoForge_21.1.268");
        Path currentSaves = currentGd.resolve("saves");
        FilesCreate(currentSaves);
        saveRepo(currentSaves, "联机", bare.toString(), null);
        savePlainDir(currentSaves, "本地未纳管");
        Path otherSaves = minecraft.resolve("versions/1.21.1-Other/saves");
        FilesCreate(otherSaves);
        saveRepo(otherSaves, "联机-其他版本", bare.toString(), null);
        saveRepo(otherSaves, "公开仓存档", PUBLIC, null);
        FilesCreate(minecraft.resolve("versions/EmptyVersion"));
        Map<String, String> before = snapshot(caseDir);

        // 用默认配置的字段驱动 ScanRoots（等价于 mod 运行时把 SyncSettings 默认值传入）
        ScanRoots.Resolution defRes = ScanRoots.resolve(currentGd, d.includeGameSaves(), d.includePclVersionSaves(), d.extraSaveRoots());
        List<String> defRoots = defRes.roots().stream().map(r -> r.path().toString()).collect(Collectors.toList());
        log("default(includePclVersionSaves=false) roots=" + defRoots);
        assertEquals(1, defRes.roots().size(), "默认应只解析出当前实例 saves 根，不得扫 PCL 其他版本");
        assertEquals(currentSaves.toAbsolutePath().normalize(), defRes.roots().get(0).path());
        assertTrue(defRes.roots().get(0).currentInstance());
        // 夹具的本地 bare 不在默认 allowlist（默认只有 Structure-1），这里用显式策略把本地 bare 纳入受管
        SaveScanner scanner = new SaveScanner(new RemotePolicy(List.of(bare.toString(), PUBLIC), List.of(PUBLIC), false));
        List<SaveEntry> defEntries = scanner.scanRoots(defRes.roots().stream().map(ScanRoots.ScanRoot::path).collect(Collectors.toList()));
        Map<String, SaveEntry> defByName = new LinkedHashMap<>();
        for (SaveEntry e : defEntries) {
            defByName.put(e.displayName, e);
            log("  default entry " + e.displayName + " kind=" + e.kind + " path=" + e.saveDir);
        }
        assertEquals(2, defEntries.size(), "默认只应扫到当前实例的 2 个存档（联机/本地未纳管），其他版本存档不得出现");
        assertNotNull(defByName.get("联机"));
        assertNotNull(defByName.get("本地未纳管"));
        assertNull(defByName.get("联机-其他版本"), "默认关闭时不得扫到 PCL 其他版本存档");
        assertNull(defByName.get("公开仓存档"), "默认关闭时不得扫到 PCL 其他版本存档");
        assertEquals(SaveKindManaged(), defByName.get("联机").kind);
        assertEquals(dev.savesync.core.SaveKind.MANAGED, defByName.get("联机").kind);
        assertEquals(dev.savesync.core.SaveKind.NO_GIT, defByName.get("本地未纳管").kind);

        // 显式开启（用户手动打开开关）才跨版本；其它版本存档按各自受管/公开仓规则分类
        ScanRoots.Resolution onRes = ScanRoots.resolve(currentGd, true, true, List.of());
        List<String> onRoots = onRes.roots().stream().map(r -> r.path().toString()).collect(Collectors.toList());
        log("explicit(includePclVersionSaves=true) roots=" + onRoots);
        assertEquals(2, onRes.roots().size(), "显式开启后应解析出当前实例 + 其他版本 2 个根");
        assertEquals(currentSaves.toAbsolutePath().normalize(), onRes.roots().get(0).path(), "当前实例根仍排第一");
        List<SaveEntry> onEntries = scanner.scanRoots(onRes.roots().stream().map(ScanRoots.ScanRoot::path).collect(Collectors.toList()));
        Map<String, SaveEntry> onByName = new LinkedHashMap<>();
        for (SaveEntry e : onEntries) {
            onByName.put(e.displayName, e);
        }
        assertEquals(4, onEntries.size(), "显式开启后应扫到 4 个存档");
        assertNotNull(onByName.get("联机-其他版本"), "显式开启后应扫到其他版本存档");
        assertNotNull(onByName.get("公开仓存档"), "显式开启后应扫到其他版本存档");
        assertEquals(dev.savesync.core.SaveKind.MANAGED, onByName.get("联机-其他版本").kind);
        assertEquals(dev.savesync.core.SaveKind.PUSH_BLOCKED_PUBLIC_REPO, onByName.get("公开仓存档").kind);

        // 只读：两种解析/扫描均不得写盘
        assertUnchanged("默认关闭/显式开启 PCL 扫描夹具（含 .git）", before, snapshot(caseDir));
        log("F-02 PASS: default config scans only current instance (2 saves); explicit includePclVersionSaves=true scans other versions (4 saves); read-only intact");
    }

    // ------------------------------------------------------------------
    // F-03: 门禁计时纯逻辑（GateTiming）：20s 截止时间/倒计时/进度/阶段/进度条宽度/边界
    // ------------------------------------------------------------------

    @Test
    @DisplayName("F-03 GateTiming：20s 截止时间、剩余秒/毫秒（向上取整、不为负）、进度 0..1、三阶段阈值、进度条宽度、超时/轮询边界钳制")
    void f03_gateTimingPureLogic() {
        requireTestRoot();
        long now = 1_000_000_000L;
        long deadline = GateTiming.newDeadlineNanos(now, 20);
        assertEquals(now + 20_000_000_000L, deadline, "newDeadlineNanos(now,20) 应等于 now+20s");
        assertEquals(GateTiming.DEFAULT_STARTUP_TIMEOUT_SECONDS, 20, "DEFAULT_STARTUP_TIMEOUT_SECONDS 常量应为 20");
        assertEquals(GateTiming.DEFAULT_HELPER_POLL_SECONDS, 15, "DEFAULT_HELPER_POLL_SECONDS 常量应为 15");

        // 倒计时：起点剩余 20s；剩余 19.1s 向上取整显示 20；剩 0.001s 显示 1；到期/超时显示 0（不为负）
        assertEquals(20, GateTiming.remainingSeconds(deadline, now), "起点剩余应显示 20 秒");
        assertEquals(20, GateTiming.remainingSeconds(deadline, now + 900_000_000L), "剩余 19.1s 应向上取整为 20 秒");
        assertEquals(10, GateTiming.remainingSeconds(deadline, now + 10_000_000_000L), "剩余整 10s 应显示 10");
        assertEquals(1, GateTiming.remainingSeconds(deadline, deadline - 1_000_000L), "剩 1ms 应显示 1 秒（不提前显示 0）");
        assertEquals(0, GateTiming.remainingSeconds(deadline, deadline), "到期应显示 0");
        assertEquals(0, GateTiming.remainingSeconds(deadline, deadline + 5_000_000_000L), "超时后不得为负");
        assertEquals(20_000L, GateTiming.remainingMillis(deadline, now), "起点剩余毫秒应为 20000");
        assertEquals(19_100L, GateTiming.remainingMillis(deadline, now + 900_000_000L));
        assertEquals(1L, GateTiming.remainingMillis(deadline, deadline - 1L), "剩 1ns 应向上取整为 1ms");
        assertEquals(0L, GateTiming.remainingMillis(deadline, deadline), "到期剩余毫秒为 0");
        assertEquals(0L, GateTiming.remainingMillis(deadline, deadline + 1_000_000_000L), "超时剩余毫秒不得为负");

        // 伪进度 = 已用/总预算，范围 0..1
        assertEquals(0.0, GateTiming.progressFraction(deadline, 20, now), 1e-9, "起点进度 0");
        assertEquals(0.5, GateTiming.progressFraction(deadline, 20, now + 10_000_000_000L), 1e-9, "过半进度 0.5");
        assertEquals(1.0, GateTiming.progressFraction(deadline, 20, deadline), 1e-9, "到期进度 1.0");
        assertEquals(1.0, GateTiming.progressFraction(deadline, 20, deadline + 9_000_000_000L), 1e-9, "超时后进度封顶 1.0");
        assertEquals(0.0, GateTiming.progressFraction(deadline, 20, now - 5_000_000_000L), 1e-9, "起点前进度封底 0.0");

        // 阶段阈值：<1/3 → 0；<0.72 → 1；否则 2
        assertEquals(0, GateTiming.stageIndex(0.0), "进度 0 → 阶段 0");
        assertEquals(0, GateTiming.stageIndex(0.33), "进度 0.33 → 阶段 0");
        assertEquals(1, GateTiming.stageIndex(0.34), "进度 0.34 → 阶段 1");
        assertEquals(1, GateTiming.stageIndex(0.71), "进度 0.71 → 阶段 1");
        assertEquals(2, GateTiming.stageIndex(0.72), "进度 0.72 → 阶段 2");
        assertEquals(2, GateTiming.stageIndex(1.0), "进度 1.0 → 阶段 2");
        List<String> labels = List.of(GateTiming.stageLabel(0), GateTiming.stageLabel(1), GateTiming.stageLabel(2));
        for (int i = 0; i < 3; i++) {
            assertNotNull(labels.get(i));
            assertFalse(labels.get(i).isBlank(), "阶段 " + i + " 应有文案");
        }
        assertEquals(3, labels.stream().distinct().count(), "三阶段文案应互不相同: " + labels);
        assertEquals(GateTiming.stageLabel(99), GateTiming.stageLabel(2), "越界阶段（>2）应回退到末阶段文案");
        assertEquals(GateTiming.stageLabel(-3), GateTiming.stageLabel(0), "越界阶段（<0）应回退到首阶段文案");

        // 进度条宽度：0 → 0；1 → 满宽；半程约一半；越界钳制
        assertEquals(0, GateTiming.barWidth(200, 0.0), "进度 0 时进度条宽度 0");
        assertEquals(200, GateTiming.barWidth(200, 1.0), "进度 1 时进度条满宽");
        int half = GateTiming.barWidth(200, 0.5);
        assertTrue(half >= 99 && half <= 101, "进度 0.5 时 200 宽进度条应约 100，实际 " + half);
        assertEquals(0, GateTiming.barWidth(200, -1.0), "负进度钳到 0");
        assertEquals(200, GateTiming.barWidth(200, 2.0), ">1 进度钳到满宽");
        assertTrue(GateTiming.barWidth(0, 0.5) >= 0, "宽度 0 不应为负");

        // 配置边界：超时 5–300，非法→20；轮询 5–120，非法→15
        assertEquals(20, GateTiming.clampTimeoutSeconds(0), "0 → 默认 20");
        assertEquals(20, GateTiming.clampTimeoutSeconds(-5), "负数 → 默认 20");
        assertEquals(20, GateTiming.clampTimeoutSeconds(4), "4（<5）→ 默认 20");
        assertEquals(5, GateTiming.clampTimeoutSeconds(5), "5 合法下限");
        assertEquals(300, GateTiming.clampTimeoutSeconds(300), "300 合法上限");
        assertEquals(20, GateTiming.clampTimeoutSeconds(301), "301（>300）→ 默认 20");
        assertEquals(15, GateTiming.clampPollSeconds(0), "轮询 0 → 默认 15");
        assertEquals(15, GateTiming.clampPollSeconds(4), "轮询 4 → 默认 15");
        assertEquals(5, GateTiming.clampPollSeconds(5), "轮询 5 合法下限");
        assertEquals(120, GateTiming.clampPollSeconds(120), "轮询 120 合法上限");
        assertEquals(15, GateTiming.clampPollSeconds(121), "轮询 121 → 默认 15");
        assertEquals(15, GateTiming.clampPollSeconds(-1), "轮询负数 → 默认 15");

        // 自定义超时也应正确计算（不硬编码 20s）
        long d7 = GateTiming.newDeadlineNanos(now, 7);
        assertEquals(now + 7_000_000_000L, d7);
        assertEquals(7, GateTiming.remainingSeconds(d7, now));
        assertEquals(0.5, GateTiming.progressFraction(d7, 7, now + 3_500_000_000L), 1e-9);
        log("F-03 PASS: GateTiming deadline/countdown/progress/stages/barWidth/clamp verified for 20s and custom 7s budget");
    }

    // ------------------------------------------------------------------
    // F-04: 连接失败分类（OpenPolicy.isConnectionFailure）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("F-04 OpenPolicy.isConnectionFailure：仅 ERROR+FETCH_FAILED / ERROR+GIT_TIMEOUT 为“无法连接 GitHub”；其他错误/非 ERROR 不算")
    void f04_connectionFailureClassification() {
        requireTestRoot();
        assertTrue(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, SyncErrorCode.FETCH_FAILED), "ERROR+FETCH_FAILED 应判为连接失败（无法连接 GitHub）");
        assertTrue(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, SyncErrorCode.GIT_TIMEOUT), "ERROR+GIT_TIMEOUT 应判为连接失败（超时）");
        assertFalse(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, SyncErrorCode.PUSH_FAILED), "PUSH_FAILED 不是连接失败（已连接但推送被拒/失败）");
        assertFalse(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, SyncErrorCode.AUTH_FAILED), "AUTH_FAILED 不是连接失败");
        assertFalse(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, SyncErrorCode.RESTORE_FAILED), "RESTORE_FAILED 不是连接失败");
        assertFalse(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, SyncErrorCode.CANCELLED), "CANCELLED 不是连接失败");
        assertFalse(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, SyncErrorCode.NONE), "ERROR+NONE 不是连接失败");
        for (SyncOutcome o : List.of(SyncOutcome.NO_OP, SyncOutcome.FAST_FORWARDED, SyncOutcome.NEEDS_CONFIRM, SyncOutcome.KEPT_LOCAL, SyncOutcome.BLOCKED_WORLD_OPEN)) {
            assertFalse(OpenPolicy.isConnectionFailure(o, SyncErrorCode.FETCH_FAILED), "非 ERROR 不得判为连接失败: " + o);
            assertFalse(OpenPolicy.isConnectionFailure(o, SyncErrorCode.GIT_TIMEOUT), "非 ERROR 不得判为连接失败: " + o);
        }
        assertFalse(OpenPolicy.isConnectionFailure(null, SyncErrorCode.FETCH_FAILED), "null outcome 不得 NPE");
        assertFalse(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, null), "null errorCode 不得 NPE");
        log("F-04 PASS: isConnectionFailure true only for (ERROR,FETCH_FAILED) and (ERROR,GIT_TIMEOUT)");
    }

    // ------------------------------------------------------------------
    // F-05: HelperLauncher.buildCommand（纯 Java）：参数齐全、token 文件绝对化、无 token 值、字节阈值换算
    // ------------------------------------------------------------------

    @Test
    @DisplayName("F-05 HelperLauncher.buildCommand：纯 Java 启动命令含全部 helper 参数/绝对 token 文件/字节阈值换算/额外 exclude，且 argv 无 token 值、helper 日志路径正确")
    void f05_helperLauncherBuildCommand() {
        requireTestRoot();
        Path gameDir = freshCase("newdefaults", "launcher-game");
        FilesCreate(gameDir);
        String canary = "savesync-CANARY-launcher-2b8e4d6f0a1c";
        Path repo = gameDir.resolve("saves/联机 存档").toAbsolutePath().normalize();
        long parentPid = 42424L;
        SyncSettings s = settings(repo, List.of(BARE), List.of("https://github.com/Mr-J-D-J/save-sync-mod.git"),
                List.of("custom-cache/", "*.bak2"), "config/savesync-token.txt", 20, true, 15, 3600);
        String javaExe = "C:/jdk-21/bin/java.exe";
        String cp = "C:/proj/build/classes/java/main";
        List<String> cmd = HelperLauncher.buildCommand(gameDir, s, repo, parentPid, javaExe, cp);
        String joined = String.join(" ", cmd);
        log("HelperLauncher.buildCommand -> " + joined);
        assertFalse(joined.contains(canary), "argv 不得含 token 值（canary 只应在环境变量/文件中）");

        // 启动头：javaExe -cp classpath MAIN_CLASS
        assertEquals(javaExe, cmd.get(0), "argv[0] 应为 java 可执行文件");
        int cpIdx = cmd.indexOf("-cp");
        assertTrue(cpIdx > 0, "应含 -cp");
        assertEquals(cp, cmd.get(cpIdx + 1), "-cp 后应为 classpath");
        assertEquals(HelperLauncher.MAIN_CLASS, cmd.get(cpIdx + 2), "主类应为 HelperLauncher.MAIN_CLASS");
        assertEquals("dev.savesync.helper.PushHelperMain", HelperLauncher.MAIN_CLASS, "主类名应与 core-h 的 helper 一致");

        // 关键 flag 与取值
        assertArg(cmd, "--repo", repo.toString());
        assertArg(cmd, "--parent-pid", Long.toString(parentPid));
        assertArg(cmd, "--interval-seconds", "15");
        assertArg(cmd, "--branch", "main");
        assertArg(cmd, "--allowed-remote", BARE);
        assertArg(cmd, "--push-blocked-remote", "https://github.com/Mr-J-D-J/save-sync-mod.git");
        assertArg(cmd, "--allow-public-remote-sync", "false");
        assertArg(cmd, "--token-env", "SAVESYNC_GITHUB_TOKEN");
        // token 文件相对 gameDir → 必须绝对化；argv 只出现路径，不出现 token 值
        assertArg(cmd, "--token-file", gameDir.resolve("config/savesync-token.txt").toAbsolutePath().normalize().toString());
        assertArg(cmd, "--chunk-threshold-bytes", Long.toString(40L * 1024 * 1024));
        assertArg(cmd, "--chunk-size-bytes", Long.toString(20L * 1024 * 1024));
        assertArg(cmd, "--push-batch-bytes", Long.toString(512L * 1024 * 1024));
        assertArg(cmd, "--push-batch-max-files", "1500");
        assertArg(cmd, "--log-file", gameDir.resolve(HelperLauncher.HELPER_LOG_RELATIVE).toAbsolutePath().normalize().toString());
        assertEquals("logs/savesync-helper.log", HelperLauncher.HELPER_LOG_RELATIVE, "helper 日志相对 gameDir 路径应为 logs/savesync-helper.log");
        // task-13：必须传 --state-dir = <gameDir>/config/savesync/helpers（与 HelperIpc.helpersDir 同一实现）
        assertArg(cmd, "--state-dir", HelperIpc.helpersDir(gameDir).toString());
        assertEquals(gameDir.resolve("config/savesync/helpers").toAbsolutePath().normalize(), HelperIpc.helpersDir(gameDir),
                "--state-dir 应为 <gameDir>/config/savesync/helpers");
        // T14：journal 文件（默认 <repo>/.git/savesync/push-journal.json）与总超时
        assertArg(cmd, "--journal-file", PushJournal.defaultFile(repo).toAbsolutePath().normalize().toString());
        assertArg(cmd, "--timeout-seconds", "3600");
        assertFalse(cmd.contains("--resume"), "普通（非续推）helper 命令不应带 --resume");
        assertArg(cmd, "--tray", "true");
        // --dwell-seconds 由 helper 默认 6（当前 HelperLauncher 未显式传；若传则必须为 6）
        assertTrue(cmd.indexOf("--dwell-seconds") < 0 || "6".equals(cmd.get(cmd.indexOf("--dwell-seconds") + 1)),
                "若传 --dwell-seconds 应为默认 6");
        assertEquals(List.of("custom-cache/", "*.bak2"), allArgValues(cmd, "--exclude"), "extraPatterns 应逐个映射为 --exclude");
        assertNotNull(cmd.stream().filter(x -> x.equals("--author-name")).findFirst().orElse(null), "应含 --author-name");
        assertNotNull(cmd.stream().filter(x -> x.equals("--author-email")).findFirst().orElse(null), "应含 --author-email");

        // 边界：自定义 startup/helper 配置（默认值来自 SyncSettings，不应硬编码）
        SyncSettings custom = settings(repo, List.of(BARE), List.of(), List.of(), gameDir.resolve("my-token.txt").toString(), 37, false, 42, 1800);
        List<String> cmd2 = HelperLauncher.buildCommand(gameDir, custom, repo, 7L, javaExe, cp);
        assertArg(cmd2, "--interval-seconds", "42");
        assertArg(cmd2, "--timeout-seconds", "1800");
        assertArg(cmd2, "--journal-file", PushJournal.defaultFile(repo).toAbsolutePath().normalize().toString());
        assertArg(cmd2, "--tray", "true");
        assertArg(cmd2, "--state-dir", HelperIpc.helpersDir(gameDir).toString());
        assertArg(cmd2, "--token-file", gameDir.resolve("my-token.txt").toAbsolutePath().normalize().toString());
        assertTrue(allArgValues(cmd2, "--exclude").isEmpty(), "无 extraPatterns 时不应有 --exclude");
        assertEquals(List.of(), allArgValues(cmd2, "--push-blocked-remote"), "无 pushBlocked 时不应有 --push-blocked-remote");
        // 非法 interval 经 SyncSettings 紧凑构造器/默认回退：不会传出 <5 的轮询值
        SyncSettings bad = settings(repo, List.of(BARE), List.of(), List.of(), "config/savesync-token.txt", 1, true, 1000, 10);
        assertTrue(bad.startupTimeoutSeconds() == 20, "非法 startupTimeoutSeconds=1 应回退 20");
        assertTrue(bad.helperPollSeconds() == 15, "非法 helperPollSeconds=1000 应回退 15");
        assertTrue(bad.helperTimeoutSeconds() == 3600, "非法 helperTimeoutSeconds=10（<60）应回退 3600");
        List<String> cmd3 = HelperLauncher.buildCommand(gameDir, bad, repo, 8L, javaExe, cp);
        assertArg(cmd3, "--interval-seconds", "15");
        assertArg(cmd3, "--timeout-seconds", "3600");
        // T14：resume helper 命令 = 普通命令 + --resume + 估算 --timeout-seconds（不等待父进程，启动即续推）
        List<String> resumeCmd = HelperLauncher.buildResumeCommand(gameDir, s, repo, 42424L, 55, javaExe, cp);
        log("HelperLauncher.buildResumeCommand -> " + String.join(" ", resumeCmd));
        assertTrue(resumeCmd.contains("--resume"), "resume 命令必须含 --resume");
        assertArg(resumeCmd, "--timeout-seconds", "55");
        assertArg(resumeCmd, "--journal-file", PushJournal.defaultFile(repo).toAbsolutePath().normalize().toString());
        assertArg(resumeCmd, "--repo", repo.toString());
        assertArg(resumeCmd, "--parent-pid", "42424");
        assertArg(resumeCmd, "--state-dir", HelperIpc.helpersDir(gameDir).toString());
        assertArg(resumeCmd, "--tray", "true");
        assertEquals("dev.savesync.helper.PushHelperMain", HelperLauncher.MAIN_CLASS);
        log("F-05 PASS: HelperLauncher.buildCommand/buildResumeCommand verified (flags, abs token-file, journal/timeout, resume, excludes, no token value in argv)");
    }

    // ------------------------------------------------------------------
    // F-06: HelperConflict 后台推送冲突判定纯逻辑
    // ------------------------------------------------------------------

    @Test
    @DisplayName("F-06 HelperConflict：仅“外部 + 存活 + 非终态”helper 挡门禁（own helper/终态/已死/PID 复用/无 state 放行）；心跳旧仍冲突；ack 匹配/成功/失败分类；phase 文案/摘要/心跳年龄")
    void f06_helperConflictPureLogic() throws Exception {
        requireTestRoot();
        long myPid = ProcessHandle.current().pid();
        long myStart = ProcessHandle.current().info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L);
        long now = System.currentTimeMillis();
        // 常量（task-13 协议：ack 等待 3–5s 取 4s；150ms 轮询；PID 启动时刻容差 10s）
        assertEquals(4_000L, HelperConflict.ACK_TIMEOUT_MS, "ack 等待上限应为 4000ms");
        assertEquals(150L, HelperConflict.ACK_POLL_INTERVAL_MS, "ack 轮询间隔应为 150ms");
        assertEquals(10_000L, HelperConflict.PID_START_TOLERANCE_MS, "PID 启动时刻容差应为 10000ms");

        // 用当前 JVM 进程充当“存活的 helper 进程”（helperPid=myPid，启动时刻=真实值），gamePid 用另一个值表示“外部游戏进程”
        HelperIpc.State liveForeign = st(myPid, myPid + 7777L, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now - 1_000L, myStart);
        assertTrue(HelperConflict.isHelperAlive(liveForeign), "当前 JVM pid + 真实启动时刻应判存活");
        assertFalse(HelperConflict.isOwnHelper(liveForeign, myPid), "gamePid != 当前 pid → 非本进程 helper");
        assertTrue(HelperConflict.isForeignActive(liveForeign, myPid), "外部 + 存活 + 非终态 helper 必须挡门禁（冲突）");
        assertTrue(HelperConflict.isForeignActive(liveForeign, myPid + 1L), "换一个当前游戏 pid 仍应判外部冲突");
        // T14 isActiveBlocker：本进程 WAITING helper 不挡；本进程的 GAME_EXITED/SYNC_BEGIN/PUSHING helper（如 resume helper）是活跃写者 → 挡
        assertFalse(HelperConflict.isActiveBlocker(ownWaiting(myPid, myStart, now), myPid), "本进程 WAITING helper 不挡本进程门禁");
        for (String active : List.of(HelperIpc.PHASE_GAME_EXITED, HelperIpc.PHASE_SYNC_BEGIN, HelperIpc.PHASE_PUSHING)) {
            HelperIpc.State ownActive = new HelperIpc.State(myPid, myPid, "E:/x", "x", active, "测试消息",
                    now, now, false, false, myStart, 0, 0, 0, 0, 0, "NONE", null, null);
            assertTrue(HelperConflict.isActiveBlocker(ownActive, myPid), "本进程自己的 " + active + " helper 是活跃写者（如 resume helper）→ 必须挡门禁");
            assertTrue(HelperConflict.isForeignActive(ownActive, myPid), "isForeignActive 是 isActiveBlocker 兼容别名，应一致");
        }
        assertFalse(HelperConflict.isActiveBlocker(st(myPid, myPid, HelperIpc.PHASE_PUSHING, true, false, now, myStart), myPid),
                "终态 helper 不挡（即使 gamePid==当前 pid）");
        assertFalse(HelperConflict.isActiveBlocker(null, myPid), "null state 不挡");
        assertFalse(HelperConflict.heartbeatStale(liveForeign, now), "1s 前心跳不应过期");

        // 本进程自己的 helper（gamePid == 当前 JVM pid）：等待本进程退出，不挡本进程进入/重进
        HelperIpc.State own = st(myPid, myPid, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now - 1_000L, myStart);
        assertTrue(HelperConflict.isOwnHelper(own, myPid), "gamePid==当前 pid 应判 own helper");
        assertFalse(HelperConflict.isForeignActive(own, myPid), "本进程自己启动的 helper 不得挡本进程门禁（退回标题再进同一存档）");

        // 终态放行：DONE（final=true）与 CANCELLED（final=true）
        assertFalse(HelperConflict.isForeignActive(st(myPid, myPid + 7777L, HelperIpc.PHASE_DONE, true, false, now, myStart), myPid),
                "终态 DONE 的残留 state 不得挡门禁");
        assertFalse(HelperConflict.isForeignActive(st(myPid, myPid + 7777L, HelperIpc.PHASE_CANCELLED, true, true, now, myStart), myPid),
                "终态 CANCELLED 的残留 state 不得挡门禁");
        // 即使 final 标志未置，phase 属于终态集合也不冲突
        assertFalse(HelperConflict.isForeignActive(st(myPid, myPid + 7777L, HelperIpc.PHASE_CANCELLED, false, true, now, myStart), myPid),
                "phase=CANCELLED（即使在终态集合内 final=false）按 isFinal 语义不挡门禁");
        for (String fp : List.of(HelperIpc.PHASE_DONE, HelperIpc.PHASE_NO_CHANGES, HelperIpc.PHASE_CANCELLED, HelperIpc.PHASE_FAILED)) {
            assertFalse(HelperConflict.isForeignActive(st(myPid, myPid + 7777L, fp, false, false, now, myStart), myPid),
                    "终态 phase " + fp + " 不得挡门禁");
        }

        // helper 进程已退出（dummy killed）：即使 state 非终态也放行（不永久挡用户）
        Process dead = startDummyParent();
        long deadPid = dead.pid();
        killAndAwaitExit(dead);
        HelperIpc.State deadState = st(deadPid, myPid + 7777L, HelperIpc.PHASE_PUSHING, false, false, now, 0L);
        assertFalse(HelperConflict.isHelperAlive(deadState), "已退出进程不得判存活");
        assertFalse(HelperConflict.isForeignActive(deadState, myPid), "helper 已死（非终态 state）应放行");

        // PID 复用防护：pid 仍存活但 state 记录的启动时刻与实际相差 >10s → 视为已死
        HelperIpc.State reused = st(myPid, myPid + 7777L, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now, myStart - 120_000L);
        assertFalse(HelperConflict.isHelperAlive(reused), "启动时刻明显不符（PID 被复用）应视为已死");
        assertFalse(HelperConflict.isForeignActive(reused, myPid), "PID 复用的残留 state 应放行");
        HelperIpc.State withinTolerance = st(myPid, myPid + 7777L, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now, myStart - 5_000L);
        assertTrue(HelperConflict.isHelperAlive(withinTolerance), "启动时刻差在 10s 容差内应视为存活");
        HelperIpc.State unknownStart = st(myPid, myPid + 7777L, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now, 0L);
        assertTrue(HelperConflict.isHelperAlive(unknownStart), "helperStartInstantMs=0（未知）时只按 pid 存活判断");

        // 保守策略：helper 存活且非终态时心跳过期仍冲突（仅加警告，不解除）
        HelperIpc.State stale = st(myPid, myPid + 7777L, HelperIpc.PHASE_PUSHING, false, false, now - 60_000L, myStart);
        assertTrue(HelperConflict.heartbeatStale(stale, now), "60s 未更新心跳应判过期");
        assertTrue(HelperConflict.isForeignActive(stale, myPid), "心跳过期但 helper 仍存活且非终态 → 仍必须挡门禁（保守）");

        // 边界：null / helperPid<=0 / gamePid<=0
        assertFalse(HelperConflict.isHelperAlive(null), "null state 不存活");
        assertFalse(HelperConflict.isForeignActive(null, myPid), "无 state 不冲突");
        assertFalse(HelperConflict.isOwnHelper(null, myPid));
        assertFalse(HelperConflict.isHelperAlive(st(0L, myPid + 1, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now, 0L)),
                "helperPid<=0 视为不存活");
        assertFalse(HelperConflict.isOwnHelper(st(myPid, 0L, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now, myStart), 0L),
                "gamePid<=0 视为未知，不得判 own helper");
        assertTrue(HelperConflict.isForeignActive(st(myPid, 0L, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now, myStart), myPid),
                "gamePid<=0（未知）且 helper 存活非终态 → 保守判外部冲突");

        // heartbeatStale 边界
        assertTrue(HelperConflict.heartbeatStale(null, now), "null state 心跳视为过期");
        assertTrue(HelperConflict.heartbeatStale(st(myPid, 1L, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, 0L, myStart), now),
                "updatedAtMs<=0 视为过期");
        assertFalse(HelperConflict.heartbeatStale(st(myPid, 1L, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now - 10_000L, myStart), now),
                "恰 10s 不应判过期（>10s 才过期）");
        assertTrue(HelperConflict.heartbeatStale(st(myPid, 1L, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now - 10_001L, myStart), now),
                "10.001s 应判过期");
        assertFalse(HelperConflict.heartbeatStale(st(myPid, 1L, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now + 5_000L, myStart), now),
                "未来心跳时间不判过期");

        // phaseLabel：8 个已知 phase 文案互异且非空；null/blank/未知
        Set<String> labels = new LinkedHashSet<>();
        for (String p : HelperIpc.PHASES) {
            String lbl = HelperConflict.phaseLabel(p);
            assertNotNull(lbl);
            assertFalse(lbl.isBlank(), "phase " + p + " 应有中文标签");
            assertNotEquals(p, lbl, "已知 phase 不应原样返回英文: " + p);
            labels.add(lbl);
        }
        assertEquals(8, labels.size(), "8 个 phase 中文标签应互不相同: " + labels);
        assertEquals("未知阶段", HelperConflict.phaseLabel(null));
        assertEquals("未知阶段", HelperConflict.phaseLabel("   "));
        assertEquals("SOMETHING_NEW", HelperConflict.phaseLabel("SOMETHING_NEW"), "未知 phase 原样返回");

        // describeHeartbeatAge
        assertEquals("未知", HelperConflict.describeHeartbeatAge(0L, now));
        assertEquals("刚刚", HelperConflict.describeHeartbeatAge(now - 500L, now));
        assertEquals("刚刚", HelperConflict.describeHeartbeatAge(now + 5_000L, now), "未来时间按 0 计");
        assertEquals("5 秒前", HelperConflict.describeHeartbeatAge(now - 5_000L, now));
        assertEquals("2 分钟前", HelperConflict.describeHeartbeatAge(now - 120_000L, now));

        // ack 分类与匹配
        String rid = "req-1";
        HelperIpc.Ack okAck = new HelperIpc.Ack(rid, HelperIpc.ACK_CANCELLED, "m", now);
        HelperIpc.Ack doneAck = new HelperIpc.Ack(rid, HelperIpc.ACK_ALREADY_DONE, "m", now);
        HelperIpc.Ack failAck = new HelperIpc.Ack(rid, HelperIpc.ACK_CANCEL_FAILED, "m", now);
        HelperIpc.Ack notRun = new HelperIpc.Ack(rid, HelperIpc.ACK_NOT_RUNNING, "m", now);
        for (String s : List.of("CANCELLED", "ALREADY_DONE")) {
            assertTrue(HelperConflict.isAckSuccess(s), s + " 应为成功回执（可返回列表后重新进入）");
            assertFalse(HelperConflict.isAckFailure(s), s + " 不应为失败回执");
        }
        for (String s : List.of("CANCEL_FAILED", "NOT_RUNNING")) {
            assertTrue(HelperConflict.isAckFailure(s), s + " 应为失败回执（仍禁止进入）");
            assertFalse(HelperConflict.isAckSuccess(s), s + " 不应为成功回执");
        }
        assertFalse(HelperConflict.isAckSuccess(null));
        assertFalse(HelperConflict.isAckFailure(null));
        assertFalse(HelperConflict.isAckSuccess("SOMETHING"));
        assertFalse(HelperConflict.isAckFailure("SOMETHING"));
        assertTrue(HelperConflict.isAckMatch(okAck, rid));
        assertTrue(HelperConflict.isAckMatch(doneAck, rid));
        assertFalse(HelperConflict.isAckMatch(okAck, "other-request"), "requestId 不匹配的 ack 必须忽略");
        assertFalse(HelperConflict.isAckMatch(null, rid));
        assertFalse(HelperConflict.isAckMatch(okAck, null));
        assertFalse(HelperConflict.isAckMatch(okAck, "   "));
        assertFalse(HelperConflict.isAckMatch(failAck, "other"));
        assertFalse(HelperConflict.isAckMatch(notRun, rid + "x"));

        // normalizeStatus
        assertEquals("CANCELLED", HelperConflict.normalizeStatus(" cancelled "));
        assertEquals("ALREADY_DONE", HelperConflict.normalizeStatus("already_done"));
        assertEquals("", HelperConflict.normalizeStatus(null));
        assertEquals("", HelperConflict.normalizeStatus("  "));

        // summary：null 占位；非空含阶段/pid/心跳/取消标记；message 截断
        assertEquals("（无 helper state）", HelperConflict.summary(null, now));
        String sum = HelperConflict.summary(stale, now);
        log("summary(stale) = " + sum);
        assertTrue(sum.contains("阶段=") && sum.contains("PUSHING") && sum.contains("helperPid=" + myPid)
                && sum.contains("gamePid=" + (myPid + 7777L)) && sum.contains("最近心跳=") && sum.contains("1 分钟前"),
                "摘要应含阶段/helperPid/gamePid/心跳年龄: " + sum);
        assertFalse(sum.contains("已请求取消"), "cancelRequested=false 时摘要不应写已请求取消");
        // 150 个字符（>120）才会触发 HelperConflict.summary 的 120 字符截断
        String longMsg = "长消息".repeat(50);
        HelperIpc.State cancelReq = new HelperIpc.State(myPid, myPid + 7777L, "E:/x", "x", HelperIpc.PHASE_PUSHING, longMsg,
                now - 2_000L, now - 10_000L, false, true, myStart, 2, 5, 1, 0, 1, "NONE", null, null);
        String sum2 = HelperConflict.summary(cancelReq, now);
        log("summary(cancelReq) = " + sum2);
        assertTrue(sum2.contains("已请求取消"), "cancelRequested=true 时摘要应写已请求取消: " + sum2);
        assertTrue(sum2.contains("…"), "超长 message 应截断为 120 字符+省略号: " + sum2);
        assertTrue(sum2.contains(longMsg.substring(0, 120) + "…"), "摘要应保留消息前 120 字符并以省略号结尾");
        assertFalse(sum2.contains(longMsg), "摘要不得包含未截断的完整 150 字符长消息");
        log("F-06 PASS: HelperConflict logic verified (foreign/own/final/dead/PID-reuse/stale-heartbeat; ack match/success/failure; labels/summary/age)");
    }

    // ------------------------------------------------------------------
    // F-08: fresh-config 首次启动 NPE 回归（SaveSyncConfig 的 null-safe validator）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("F-08 fresh-config NPE 回归：SaveSyncConfig 不再用 defineInList（旧 List.of(...)::contains 对缺省 null 抛 NPE）；sameCommit/behind 为 null-safe 显式 validator（null/非字符串/非法→false，合法值/默认 confirm→true）")
    void f08_freshConfigNullSafeValidators() {
        requireTestRoot();
        String cfg = readText(Path.of("src/main/java/dev/savesync/mod/SaveSyncConfig.java"));
        assertFalse(cfg.isBlank(), "应能读取 SaveSyncConfig.java 源文件（cwd=" + System.getProperty("user.dir") + "）");
        // 旧写法 defineInList = List.of(...)::contains，对缺省 null 会 NPE（NeoForge 生成 fresh 配置时传 null）→ 产品源不得再有生效的 defineInList 调用
        List<String> activeDefineInList = cfg.lines().map(String::trim).filter(l -> l.startsWith(".defineInList(")).toList();
        assertEquals(List.of(), activeDefineInList, "SaveSyncConfig 不应再使用 defineInList（fresh-install NPE 根因）: " + activeDefineInList);
        assertTrue(cfg.contains(".define(\"sameCommit\", \"confirm\",")
                        && cfg.contains("v -> v instanceof String s && SyncSettings.SAME_COMMIT_VALUES.contains(s)"),
                "sameCommit 应改为 null-safe 显式 validator（先 instanceof String 再 contains）");
        assertTrue(cfg.contains(".define(\"behind\", \"confirm\",")
                        && cfg.contains("v -> v instanceof String s && SyncSettings.BEHIND_VALUES.contains(s)"),
                "behind 应改为 null-safe 显式 validator（先 instanceof String 再 contains）");
        // 语义等价验证：旧模式 List.of(...).contains(null) 确实 NPE；新 validator 对 null/非字符串/空串/非法值返回 false，合法值 true
        for (List<String> values : List.of(SyncSettings.SAME_COMMIT_VALUES, SyncSettings.BEHIND_VALUES)) {
            boolean oldThrew = false;
            try {
                values.contains(null);
            } catch (NullPointerException e) {
                oldThrew = true;
            }
            assertTrue(oldThrew, "前提自检：List.of 不可变列表 contains(null) 会 NPE（旧 defineInList 路径）");
            assertFalse(nullSafeValid(values, null), "validator(null) 必须返回 false 而非抛 NPE: " + values);
            assertFalse(nullSafeValid(values, 123), "validator(非字符串) 必须返回 false");
            assertFalse(nullSafeValid(values, ""), "validator(空串) 必须返回 false");
            assertFalse(nullSafeValid(values, "not_a_valid_value"), "validator(非法值) 必须返回 false");
            assertTrue(nullSafeValid(values, "confirm"), "validator(\"confirm\") 默认值必须合法: " + values);
            for (String v : values) {
                assertTrue(nullSafeValid(values, v), "validator 应接受合法值 " + v);
            }
        }
        // 默认配置快照里的策略值必须通过 validator（fresh 默认 confirm 不触发回退/崩溃）
        SyncSettings d = SyncSettings.defaults();
        assertTrue(nullSafeValid(SyncSettings.SAME_COMMIT_VALUES, d.sameCommitPolicy()), "默认 sameCommitPolicy 应合法: " + d.sameCommitPolicy());
        assertTrue(nullSafeValid(SyncSettings.BEHIND_VALUES, d.behindPolicy()), "默认 behindPolicy 应合法: " + d.behindPolicy());
        // 反射探测：当前测试 classpath 不含 NeoForge ModConfigSpec（SaveSyncConfig 静态初始化会失败）→ 以源审计+语义验证为准；
        // 真实 fresh boot（首次生成 savesync-common.toml 不崩）由 e2e-h 实机验证并记入 E2E-REPORT。
        boolean realConfigLoadable;
        String loadError = "";
        try {
            Class.forName("dev.savesync.mod.SaveSyncConfig");
            realConfigLoadable = true;
        } catch (Throwable t) {
            realConfigLoadable = false;
            loadError = t.getClass().getSimpleName();
        }
        log("F-08: SaveSyncConfig loadable on test runtime=" + realConfigLoadable
                + (loadError.isEmpty() ? "" : " (" + loadError + ")") + "；源审计+语义验证已通过；fresh boot 实测见 e2e-h");
        log("F-08 PASS: no active defineInList; null-safe validators reject null/non-string/invalid and accept legal values and defaults (confirm)");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static final String PUBLIC = "https://github.com/Mr-J-D-J/save-sync-mod.git";

    /** 与 SaveSyncConfig 中显式 validator 等价的 null-safe 判定：先 instanceof String，再对不可变列表 contains。 */
    private static boolean nullSafeValid(List<String> allowed, Object v) {
        return v instanceof String s && allowed.contains(s);
    }

    private static dev.savesync.core.SaveKind SaveKindManaged() {
        return dev.savesync.core.SaveKind.MANAGED;
    }

    /** 用给定覆盖构造与 SyncSettings.defaults() 同构的配置（27+3 参数 record）。 */
    private static SyncSettings settings(Path repo, List<String> managed, List<String> pushBlocked, List<String> extraPatterns,
                                         String tokenFile, int startupTimeoutSeconds, boolean helperEnabled, int helperPollSeconds,
                                         int helperTimeoutSeconds) {
        SyncSettings d = SyncSettings.defaults();
        return new SyncSettings(
                d.enabled(), d.autoPull(), d.autoPush(), d.notifyInChat(), d.branch(),
                managed, pushBlocked, d.includeGameSaves(), d.includePclVersionSaves(), d.extraSaveRoots(),
                d.sameCommitPolicy(), d.behindPolicy(), d.authUsername(), d.tokenEnv(), tokenFile, d.gitExecutable(),
                d.fetchTimeoutSeconds(), d.pushTimeoutSeconds(),
                d.largeFileThresholdMiB(), d.chunkSizeMiB(), d.pushBatchMiB(), d.pushBatchMaxFiles(),
                extraPatterns.isEmpty() ? d.extraPatterns() : extraPatterns,
                d.showTitleScreenButton(), d.showPauseMenuButton(), d.allowPublicRemoteSync(),
                startupTimeoutSeconds, helperEnabled, helperPollSeconds, helperTimeoutSeconds,
                d.archiveEnabled(), d.archiveChunkTimeoutSeconds());
    }

    private static HelperIpc.State ownWaiting(long myPid, long myStart, long now) {
        return st(myPid, myPid, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, false, now - 1_000L, myStart);
    }

    private static void assertArg(List<String> cmd, String flag, String expected) {
        int i = cmd.indexOf(flag);
        assertTrue(i >= 0, "argv 应含 " + flag + "： " + cmd);
        assertTrue(i + 1 < cmd.size(), "argv 中 " + flag + " 缺少取值");
        assertEquals(expected, cmd.get(i + 1), "argv " + flag + " 取值不符");
    }

    private static List<String> allArgValues(List<String> cmd, String flag) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < cmd.size(); i++) {
            if (cmd.get(i).equals(flag)) {
                if (i + 1 < cmd.size()) {
                    out.add(cmd.get(i + 1));
                }
                i++;
            }
        }
        return out;
    }

    /** 构造最小 HelperIpc.State（用于纯逻辑测试）。 */
    private static HelperIpc.State st(long helperPid, long gamePid, String phase, boolean finalPhase, boolean cancelRequested,
                                      long updatedAtMs, long helperStartInstantMs) {
        return new HelperIpc.State(helperPid, gamePid, "E:/save-sync-mod-test/work/x/saves/联机", "联机", phase, "测试消息",
                updatedAtMs, updatedAtMs, finalPhase, cancelRequested, helperStartInstantMs, 0, 0, 0, 0, 0, "NONE", null, null);
    }

    /** 启动 dummy 长睡眠进程（父进程/PID 存活测试用），并尽快返回已存活的进程。 */
    private static Process startDummyParent() throws java.io.IOException {
        ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                "-Command", "Start-Sleep -Seconds 300");
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (p.isAlive() && ProcessHandle.of(p.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                return p;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        p.destroyForcibly();
        throw new IllegalStateException("dummy 父进程未能在 15s 内启动");
    }

    private static void killAndAwaitExit(Process p) throws InterruptedException {
        long pid = p.pid();
        p.destroyForcibly();
        p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && !p.isAlive()) {
                return;
            }
            Thread.sleep(100);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "dummy 父进程应已退出");
    }
}
