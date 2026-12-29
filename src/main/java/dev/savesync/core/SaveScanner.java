package dev.savesync.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 只读存档扫描器（CONTRACT §2.2/§2.4）：遍历 saves 根目录 → 探测 .git → 读取 origin 的 fetch/push URL
 * → 交给 {@link RemotePolicy} 分类 → 返回 {@link SaveEntry}。
 *
 * <p><b>只读铁律：</b>只做文件系统读取（{@code Files.exists/list/readString} 级别），不创建/修改/删除任何文件，
 * 不执行 git 命令，不 fetch，不写 .gitignore/exclude，不 init。任何内部异常都转为
 * {@link SaveKind#PROBE_ERROR} 条目，绝不向外抛出。
 *
 * <p><b>判定保守：</b>只有「有 .git + origin 有可解析 fetch URL + fetch 与 push URL 均命中 allowlist +
 * 均未被禁写」才是 {@link SaveKind#MANAGED}；其余一律只展示。扫描结果只是展示层，
 * 真正的安全闸门由 {@link SyncService} 每次写操作前重新校验实际 remote 完成。
 */
public final class SaveScanner {
    /** 远程策略（allowlist / pushBlocked / allowPublicRemoteSync）。 */
    private final RemotePolicy policy;

    /**
     * 构造扫描器。
     *
     * @param policy 远程策略（不可为 null）
     */
    public SaveScanner(RemotePolicy policy) {
        if (policy == null) {
            throw new IllegalArgumentException("policy 不能为 null");
        }
        this.policy = policy;
    }

    /**
     * 只读探测单个存档目录。
     *
     * @param saveDir 存档目录
     * @return 扫描条目；任何异常都转为 {@link SaveKind#PROBE_ERROR}，永不抛出
     */
    public SaveEntry inspect(Path saveDir) {
        Path normalized;
        try {
            if (saveDir == null) {
                return probeError(Path.of(".").toAbsolutePath().normalize(), "?", false,
                        "存档路径为空", SyncErrorCode.IO_ERROR);
            }
            normalized = saveDir.toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return probeError(Path.of(".").toAbsolutePath().normalize(), "?", false,
                    "存档路径非法", SyncErrorCode.IO_ERROR);
        }
        String name = displayName(normalized);
        try {
            if (!Files.isDirectory(normalized)) {
                return probeError(normalized, name, false, "存档目录不存在或不是目录（仅展示）",
                        SyncErrorCode.IO_ERROR);
            }
            boolean hasGit;
            try {
                hasGit = Files.exists(normalized.resolve(".git"));
            } catch (SecurityException e) {
                return probeError(normalized, name, false, "无法访问存档目录（权限不足）", SyncErrorCode.IO_ERROR);
            }
            if (!hasGit) {
                return new SaveEntry(normalized, name, SaveKind.NO_GIT, false,
                        null, null, null, null,
                        "未检测到 .git（仅展示；不会自动 init 或修改）", SyncErrorCode.NONE, null);
            }

            GitConfigReader.Result result = GitConfigReader.read(normalized);
            switch (result.status()) {
                case BROKEN_GIT:
                    return probeError(normalized, name, true,
                            "检测到 .git 但元数据损坏（gitdir 无效），仅展示", SyncErrorCode.GIT_FAILED);
                case UNREADABLE:
                    return probeError(normalized, name, true,
                            "无法读取 .git 配置（权限或 IO 错误），仅展示", SyncErrorCode.IO_ERROR);
                case NOT_GIT:
                    return new SaveEntry(normalized, name, SaveKind.NO_GIT, false,
                            null, null, null, null,
                            "未检测到 .git（仅展示；不会自动 init 或修改）", SyncErrorCode.NONE, null);
                case OK:
                    break;
                default:
                    return probeError(normalized, name, true, "未知的探测状态，仅展示", SyncErrorCode.UNKNOWN);
            }

            Optional<GitConfigReader.RemoteConfig> originOpt = GitConfigReader.findOrigin(result.remotes());
            if (originOpt.isEmpty()) {
                String detail = "检测到 .git 但缺少 origin remote（仅展示，不触碰）";
                for (GitConfigReader.RemoteConfig remote : result.remotes()) {
                    for (String url : remote.urls()) {
                        if (policy.isAllowed(url)) {
                            detail = "origin 缺失；其他 remote（" + remote.name()
                                    + "）命中 allowlist，但同步只使用 origin，保守判为未受管（仅展示）";
                            break;
                        }
                    }
                }
                return new SaveEntry(normalized, name, SaveKind.REMOTE_NOT_ALLOWED, true,
                        null, null, null, null, detail, SyncErrorCode.NONE, null);
            }

            GitConfigReader.RemoteConfig origin = originOpt.get();
            List<String> fetchUrls = origin.urls().stream().filter(u -> u != null && !u.isBlank()).toList();
            List<String> pushUrls = origin.effectivePushUrls().stream().filter(u -> u != null && !u.isBlank()).toList();
            String originDisplay = fetchUrls.isEmpty() ? null : RemotePolicy.sanitizeForDisplay(fetchUrls.get(0));
            String pushDisplay = pushUrls.isEmpty() ? null : RemotePolicy.sanitizeForDisplay(pushUrls.get(0));
            String canonicalFetch = fetchUrls.isEmpty() ? null : RemotePolicy.canonicalize(fetchUrls.get(0));
            String canonicalPush = pushUrls.isEmpty() ? null : RemotePolicy.canonicalize(pushUrls.get(0));

            if (fetchUrls.isEmpty()) {
                return new SaveEntry(normalized, name, SaveKind.REMOTE_NOT_ALLOWED, true,
                        null, null, null, null,
                        "origin 未配置 fetch URL（仅展示）", SyncErrorCode.NONE, null);
            }
            if (pushUrls.isEmpty()) {
                return new SaveEntry(normalized, name, SaveKind.REMOTE_NOT_ALLOWED, true,
                        originDisplay, null, canonicalFetch, null,
                        "origin 未配置 push URL（仅展示）", SyncErrorCode.NONE, null);
            }

            // 对全部 fetch × push 组合分类，最严格结果优先：PUSH_BLOCKED > REMOTE_NOT_ALLOWED > MANAGED。
            SaveKind combined = SaveKind.MANAGED;
            for (String fetch : fetchUrls) {
                for (String push : pushUrls) {
                    SaveKind k = policy.classify(fetch, push);
                    combined = stricter(combined, k);
                }
            }

            String reason;
            if (combined == SaveKind.MANAGED) {
                boolean publicAllowed = policy.allowPublicRemoteSync()
                        && (policy.isKnownPublic(fetchUrls.get(0)) || policy.isKnownPublic(pushUrls.get(0)));
                reason = publicAllowed
                        ? "origin 命中 allowlist；known-public 模组源码仓的写入已由 security.allowPublicRemoteSync 显式允许"
                        : "origin 命中 allowlist，可同步（fetch 与 push URL 均受管）";
            } else if (combined == SaveKind.PUSH_BLOCKED_PUBLIC_REPO) {
                boolean knownPublic = policy.isKnownPublic(fetchUrls.get(0)) || policy.isKnownPublic(pushUrls.get(0));
                reason = knownPublic
                        ? "origin 命中 allowlist，但属于 known-public 的模组源码仓（默认禁止写入存档）；"
                        + "如确需向 known-public 仓库同步，请在配置中显式开启 security.allowPublicRemoteSync"
                        : "origin 命中 allowlist，但 fetch/push URL 在 pushBlockedRemotes 禁写名单中，拒绝写入";
            } else {
                boolean embeddedCredential = (canonicalFetch == null && !fetchUrls.isEmpty())
                        || (canonicalPush == null && !pushUrls.isEmpty());
                if (embeddedCredential) {
                    reason = "origin 的 fetch/push URL 含内嵌凭据或无法识别（仅展示；已脱敏，不会回显凭据）";
                } else {
                    String offending = !policy.isAllowed(fetchUrls.get(0))
                            ? canonicalFetch
                            : (policy.isAllowed(pushUrls.get(0)) ? canonicalPush : canonicalPush);
                    reason = "origin 不在 managedRemotes 白名单（仅展示，不触碰）"
                            + (offending == null ? "" : "：" + offending);
                }
            }
            return new SaveEntry(normalized, name, combined, true,
                    originDisplay, pushDisplay, canonicalFetch, canonicalPush,
                    reason, SyncErrorCode.NONE, null);
        } catch (RuntimeException e) {
            // 永不抛出：保守归为探测失败（仅展示）。
            return probeError(normalized, name, safeHasGit(normalized), "扫描探测失败（仅展示）",
                    SyncErrorCode.UNKNOWN);
        }
    }

    /**
     * 扫描单个 saves 目录的直接子目录（忽略文件与隐藏目录）。
     *
     * @param savesDir saves 目录
     * @return 扫描条目（按名称不区分大小写排序）；目录不存在返回空列表
     */
    public List<SaveEntry> scan(Path savesDir) {
        return scanRoots(savesDir == null ? List.of() : List.of(savesDir));
    }

    /**
     * 扫描多个 saves 根目录：保留根顺序、根内按名称排序、按存档真实路径去重；不存在的根跳过。
     *
     * @param savesRoots saves 根目录列表（可为 null）
     * @return 去重后的扫描条目（不可变）
     */
    public List<SaveEntry> scanRoots(List<Path> savesRoots) {
        List<SaveEntry> result = new ArrayList<>();
        if (savesRoots == null) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Path root : savesRoots) {
            if (root == null) {
                continue;
            }
            Path normalizedRoot;
            try {
                normalizedRoot = root.toAbsolutePath().normalize();
                if (!Files.isDirectory(normalizedRoot)) {
                    continue;
                }
            } catch (RuntimeException e) {
                continue;
            }
            List<Path> children = new ArrayList<>();
            try (Stream<Path> stream = Files.list(normalizedRoot)) {
                stream.filter(Files::isDirectory).forEach(children::add);
            } catch (IOException | RuntimeException e) {
                continue;
            }
            children.sort(Comparator
                    .comparing((Path p) -> fileName(p).toLowerCase(Locale.ROOT))
                    .thenComparing(SaveScanner::fileName));
            for (Path child : children) {
                String name = fileName(child);
                if (name.isEmpty() || name.startsWith(".")) {
                    // 跳过隐藏/辅助目录（例如 saves/.sync-backup）。
                    continue;
                }
                String key = dedupeKey(child);
                if (!seen.add(key)) {
                    continue;
                }
                result.add(inspect(child));
            }
        }
        return List.copyOf(result);
    }

    /**
     * @return 使用的远程策略
     */
    public RemotePolicy policy() {
        return policy;
    }

    /**
     * 合并两种分类，取更严格者：PUSH_BLOCKED > REMOTE_NOT_ALLOWED > MANAGED。
     *
     * @param a 已有分类
     * @param b 新分类
     * @return 更严格的分类
     */
    private static SaveKind stricter(SaveKind a, SaveKind b) {
        return severity(b) > severity(a) ? b : a;
    }

    /**
     * 分类严重度（用于合并多 URL 检查结果）。
     *
     * @param kind 分类
     * @return 严重度
     */
    private static int severity(SaveKind kind) {
        return switch (kind) {
            case MANAGED -> 0;
            case REMOTE_NOT_ALLOWED -> 1;
            case PUSH_BLOCKED_PUBLIC_REPO -> 2;
            default -> 3;
        };
    }

    /**
     * 构造 PROBE_ERROR 条目。
     *
     * @param saveDir   绝对规范路径
     * @param name      展示名
     * @param hasGit    是否有 .git
     * @param reason    中文原因
     * @param errorCode 错误码
     * @return 探测失败条目
     */
    private static SaveEntry probeError(Path saveDir, String name, boolean hasGit, String reason,
                                        SyncErrorCode errorCode) {
        return new SaveEntry(saveDir, name, SaveKind.PROBE_ERROR, hasGit,
                null, null, null, null, reason, errorCode, null);
    }

    /**
     * 安全判断 .git 是否存在（用于异常兜底，不抛异常）。
     *
     * @param saveDir 存档目录
     * @return 存在返回 true
     */
    private static boolean safeHasGit(Path saveDir) {
        try {
            return saveDir != null && Files.exists(saveDir.resolve(".git"));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 取文件名（无文件名时退回完整路径字符串）。
     *
     * @param path 路径
     * @return 名称
     */
    private static String fileName(Path path) {
        Path f = path.getFileName();
        return f == null ? path.toString() : f.toString();
    }

    /**
     * 取展示名。
     *
     * @param normalized 绝对规范路径
     * @return 展示名
     */
    private static String displayName(Path normalized) {
        Path f = normalized.getFileName();
        return f == null ? normalized.toString() : f.toString();
    }

    /**
     * 计算去重 key（优先真实路径；Windows 下大小写不敏感）。
     *
     * @param saveDir 存档目录
     * @return 去重 key
     */
    private static String dedupeKey(Path saveDir) {
        Path p = saveDir;
        try {
            p = saveDir.toRealPath();
        } catch (IOException | RuntimeException ignored) {
            p = saveDir.toAbsolutePath().normalize();
        }
        String s = p.toString();
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return s.toLowerCase(Locale.ROOT);
        }
        return s;
    }
}
