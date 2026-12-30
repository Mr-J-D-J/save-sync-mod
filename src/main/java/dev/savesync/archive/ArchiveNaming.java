package dev.savesync.archive;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 归档重开的固定命名规则（{@code docs/ARCHIVE-REOPEN.md §1}）。
 *
 * <ul>
 *   <li>tag = {@code <seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>}（本地时区、分钟精度；tagUser 取存档仓
 *       {@code git config user.name}，当前 {@code SaveSync}；非法 tag 字符替换为 {@code -}，截断使 tag &lt;100）。</li>
 *   <li>Release 附件：{@code <seq>-part-001.zip}、…、{@code <seq>-SHA256SUMS.txt}。</li>
 * </ul>
 */
public final class ArchiveNaming {
    /** 归档序号文件名（存档根目录，随提交）。 */
    public static final String SEQ_FILE = "savesync-archive-seq.txt";
    /** 默认 workflow 文件名（位于 {@code .github/workflows/}）。 */
    public static final String DEFAULT_WORKFLOW = "savesync-archive.yml";
    /** Workflow 显示名（GitHub run-name 前缀）。 */
    public static final String RUN_NAME_PREFIX = "SaveSync Archive";
    /** run-name：{@code SaveSync Archive <tag>}。 */
    public static final String RUN_NAME_PREFIX_SPACE = "SaveSync Archive ";

    /** tag 时间格式（本地时区，分钟精度）。 */
    private static final DateTimeFormatter TAG_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd-HH.mm");

    private ArchiveNaming() {
    }

    /**
     * 规范化 tagUser：空白/控制字符与 Git ref 非法字符 {@code ~^:?*[\}、{@code /}、{@code ..}、{@code @{}
     * 替换为 {@code -}；去首尾 {@code -}；空则 {@code SaveSync}；截断到 32 字符。
     *
     * @param raw 原始 git user.name（可 null）
     * @return 安全 tagUser（非空、无空白/非法字符、长度 ≤32）
     */
    public static String sanitizeUser(String raw) {
        String s = raw == null ? "" : raw.replace("\uFEFF", "").trim();
        if (s.isEmpty()) {
            return "SaveSync";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean bad = Character.isWhitespace(c) || Character.isISOControl(c) || "~^:?*[\\/".indexOf(c) >= 0
                    || c == '@' && i + 1 < s.length() && s.charAt(i + 1) == '{' || c == '.';
            // 单个 '.' 合法；连续 '..' 非法由后续处理；这里先保留 '.'，统一替换 '..'。
            if (c == '.') {
                sb.append('.');
            } else if (bad) {
                sb.append('-');
            } else {
                sb.append(c);
            }
        }
        String out = sb.toString().replace("..", "-").replace("@{", "-");
        // 去首尾 '-'/'.'，压缩连续 '-'
        out = out.replaceAll("-{2,}", "-").replaceAll("^[-.]+", "").replaceAll("[-.]+$", "");
        if (out.isEmpty()) {
            return "SaveSync";
        }
        if (out.length() > 32) {
            out = out.substring(0, 32);
        }
        return out;
    }

    /**
     * 本地时间：{@code yyyy-MM-dd-HH.mm}（系统默认时区）。
     *
     * @param epochMs epoch 毫秒
     * @return 时间串
     */
    public static String formatTagTime(long epochMs) {
        return TAG_TIME.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault()));
    }

    /**
     * 构造完整 tag：{@code <seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>}。
     *
     * @param seq      本次分配序号（旧序号）
     * @param cSha     目标单提交 C 的 40 位 SHA（小写）
     * @param tagUser  已规范化的 tagUser
     * @param epochMs  请求时间（用于时间后缀）
     * @return tag（长度 &lt;100）
     */
    public static String tagName(int seq, String cSha, String tagUser, long epochMs) {
        String sha = cSha == null ? "" : cSha.toLowerCase(java.util.Locale.ROOT);
        String time = formatTagTime(epochMs);
        String user = sanitizeUser(tagUser);
        // 整个 tag 必须 <100（workflow 校验 1..99）：seq(≤9位)+'-'+sha40+'-'+user+'-'+16 位时间。
        int fixed = String.valueOf(seq).length() + 1 + sha.length() + 1 + 1 + time.length();
        int maxUser = Math.max(1, 99 - fixed);
        if (user.length() > maxUser) {
            user = user.substring(0, maxUser);
            user = user.replaceAll("[-.]+$", "");
            if (user.isEmpty()) {
                user = "SaveSync".substring(0, Math.min(maxUser, "SaveSync".length()));
            }
        }
        return seq + "-" + sha + "-" + user + "-" + time;
    }

    /**
     * Release 分片附件名：{@code <seq>-part-001.zip}（index 1-based）。
     *
     * @param seq   序号
     * @param index 分片号（1..）
     * @return 附件名
     */
    public static String partName(int seq, int index) {
        return String.format(java.util.Locale.ROOT, "%d-part-%03d.zip", seq, index);
    }

    /**
     * 校验和附件名：{@code <seq>-SHA256SUMS.txt}。
     *
     * @param seq 序号
     * @return 附件名
     */
    public static String sumsName(int seq) {
        return seq + "-SHA256SUMS.txt";
    }

    /**
     * 分片附件名前缀（用于校验 release 至少含一个分片）：{@code <seq>-part-}。
     *
     * @param seq 序号
     * @return 前缀
     */
    public static String partPrefix(int seq) {
        return seq + "-part-";
    }

    /**
     * run-name：{@code SaveSync Archive <tag>}。
     *
     * @param tag tag
     * @return display title
     */
    public static String runName(String tag) {
        return RUN_NAME_PREFIX_SPACE + tag;
    }

    /**
     * 从 run-name 提取 tag（非本工具格式返回 null）。
     *
     * @param displayTitle display_title
     * @return tag 或 null
     */
    public static String tagFromRunName(String displayTitle) {
        if (displayTitle == null || !displayTitle.startsWith(RUN_NAME_PREFIX_SPACE)) {
            return null;
        }
        return displayTitle.substring(RUN_NAME_PREFIX_SPACE.length());
    }
}
