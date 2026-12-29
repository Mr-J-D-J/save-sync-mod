package dev.savesync.mod;

import dev.savesync.core.SaveEntry;
import dev.savesync.core.SaveKind;
import java.nio.file.Path;

/**
 * mod 层的扫描条目：core {@link SaveEntry} + 它所属的 saves 根目录与中文标签。
 *
 * @param entry            core 只读扫描结果（含分类、脱敏 remote、原因）
 * @param root             所属 saves 根目录
 * @param rootLabel        根目录中文标签（当前实例 / 其他版本 xxx / 额外目录 N）
 * @param currentInstance  是否属于当前实例
 */
public record ScannedSave(SaveEntry entry, Path root, String rootLabel, boolean currentInstance) {
    /**
     * @return 存档展示名
     */
    public String name() {
        return entry.displayName;
    }

    /**
     * @return 存档绝对规范路径
     */
    public Path path() {
        return entry.saveDir;
    }

    /**
     * @return 是否受管（唯一允许同步的类别）
     */
    public boolean managed() {
        return entry.managed;
    }

    /**
     * @return 分类
     */
    public SaveKind kind() {
        return entry.kind;
    }

    /**
     * @return 单行摘要（脱敏）
     */
    public String summary() {
        return entry.summary() + " · " + rootLabel;
    }
}
