package dev.savesync.core;

/**
 * 一个待提交的工作区变化条目。
 *
 * <p>表示 {@code git status --porcelain=v1 -z} 中列出的一个路径及其当前字节数
 * （删除文件为 0），用于把大 push 按体积/文件数拆分成多个批次。</p>
 */
public final class Change {
    /** 相对仓库根目录的路径（使用正斜杠，UTF-8 语义）。 */
    public final String path;

    /** 当前工作区文件字节数；文件已删除时为 0。 */
    public final long bytes;

    /**
     * 构造一个待提交变化条目。
     *
     * @param path  仓库相对路径（正斜杠）
     * @param bytes 文件字节数（删除为 0）
     */
    public Change(String path, long bytes) {
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException("Change.path 不能为空");
        }
        this.path = path;
        this.bytes = Math.max(0L, bytes);
    }

    /**
     * 返回仓库相对路径。
     *
     * @return 路径
     */
    public String path() {
        return path;
    }

    /**
     * 返回当前工作区文件字节数（删除为 0）。
     *
     * @return 字节数
     */
    public long bytes() {
        return bytes;
    }
}
