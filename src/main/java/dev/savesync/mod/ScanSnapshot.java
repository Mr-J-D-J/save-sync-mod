package dev.savesync.mod;

import dev.savesync.core.SaveKind;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 一次扫描的完整快照（不可变；供 UI、命令与门禁共享）。
 *
 * @param saves           扫描到的存档（按根顺序、根内名称排序）
 * @param roots           实际扫描的根目录
 * @param warnings        扫描告警（额外目录不存在等）
 * @param timestampMillis 扫描完成时间（epoch ms）
 */
public record ScanSnapshot(List<ScannedSave> saves, List<ScanRoots.ScanRoot> roots, List<String> warnings,
                           long timestampMillis) {
    /**
     * 紧凑构造器：复制列表。
     */
    public ScanSnapshot {
        saves = saves == null ? List.of() : List.copyOf(saves);
        roots = roots == null ? List.of() : List.copyOf(roots);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    /**
     * @return 空快照
     */
    public static ScanSnapshot empty() {
        return new ScanSnapshot(List.of(), List.of(), List.of(), 0L);
    }

    /**
     * @return 受管存档
     */
    public List<ScannedSave> managedSaves() {
        return saves.stream().filter(ScannedSave::managed).toList();
    }

    /**
     * 统计某分类数量。
     *
     * @param kind 分类
     * @return 数量
     */
    public long count(SaveKind kind) {
        return saves.stream().filter(s -> s.kind() == kind).count();
    }

    /**
     * 按路径查找（规范化绝对路径精确匹配）。
     *
     * @param path 存档目录
     * @return 条目
     */
    public Optional<ScannedSave> findByPath(Path path) {
        if (path == null) {
            return Optional.empty();
        }
        Path normalized = path.toAbsolutePath().normalize();
        for (ScannedSave save : saves) {
            if (save.path().equals(normalized)) {
                return Optional.of(save);
            }
        }
        return Optional.empty();
    }

    /**
     * 按名称查找（大小写不敏感；可能跨根重名）。
     *
     * @param name 存档名
     * @return 匹配列表
     */
    public List<ScannedSave> findByName(String name) {
        if (name == null || name.isBlank()) {
            return List.of();
        }
        String wanted = name.trim();
        List<ScannedSave> result = new ArrayList<>();
        for (ScannedSave save : saves) {
            if (save.name().equalsIgnoreCase(wanted)) {
                result.add(save);
            }
        }
        return List.copyOf(result);
    }

    /**
     * @return 三态（五类）数量中文摘要
     */
    public String summary() {
        return "共 " + saves.size() + " 个存档：受管 " + count(SaveKind.MANAGED)
                + "，未受管（远程不匹配）" + count(SaveKind.REMOTE_NOT_ALLOWED)
                + "，公开/禁写仓库 " + count(SaveKind.PUSH_BLOCKED_PUBLIC_REPO)
                + "，未接管（无 .git）" + count(SaveKind.NO_GIT)
                + "，探测失败 " + count(SaveKind.PROBE_ERROR);
    }
}
