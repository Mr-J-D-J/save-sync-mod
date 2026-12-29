package dev.savesync.mod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 计算需要扫描的 saves 根目录（只读，不创建目录、不修改任何文件）。
 *
 * <p>默认范围：
 * <ol>
 *   <li>当前实例：{@code <gameDir>/saves}；</li>
 *   <li>若开启 {@code scanOtherVersions}：PCL2 的 {@code versions/<版本>/saves} 同级目录
 *       （当 gameDir 为 {@code .../versions/<版本>} 时扫描其父目录下的其他版本），
 *       以及 {@code <gameDir>/versions/*}{@code /saves}（官方启动器风格布局）；</li>
 *   <li>配置的 {@code extraSaveRoots}：每个条目是一个「saves 目录」（直接包含各存档文件夹），
 *       相对路径相对 gameDir 解析；不存在时给出告警并忽略。</li>
 * </ol>
 * 所有根目录按绝对规范路径去重，当前实例永远排在最前。
 */
public final class ScanRoots {
    /** 一个 saves 根目录。 */
    public record ScanRoot(Path path, String label, boolean currentInstance) {
        /**
         * 紧凑构造器：保证路径为绝对规范路径。
         */
        public ScanRoot {
            path = path.toAbsolutePath().normalize();
            label = label == null ? "" : label;
        }
    }

    /** 解析结果：根目录列表 + 告警（如额外目录不存在）。 */
    public record Resolution(List<ScanRoot> roots, List<String> warnings) {
        /**
         * 紧凑构造器：复制列表。
         */
        public Resolution {
            roots = List.copyOf(roots);
            warnings = List.copyOf(warnings);
        }
    }

    /** 工具类，禁止实例化。 */
    private ScanRoots() {
    }

    /**
     * 解析扫描根目录。
     *
     * @param gameDir                当前游戏目录（开发环境通常为项目下 {@code run}，正式环境为 {@code .minecraft}），不可为 null
     * @param includeGameSaves       是否包含当前实例 {@code <gameDir>/saves}
     * @param includePclVersionSaves 是否扫描其他版本（PCL2 的 {@code versions/<版本>/saves} 与
     *                               {@code <gameDir>/versions/<版本>/saves}）
     * @param extraSaveRoots         额外 saves 目录列表（可为空/null；相对路径相对 gameDir）
     * @return 解析结果（根目录 + 告警）
     */
    public static Resolution resolve(Path gameDir, boolean includeGameSaves, boolean includePclVersionSaves,
                                     List<String> extraSaveRoots) {
        if (gameDir == null) {
            throw new IllegalArgumentException("gameDir 不能为 null");
        }
        Path gd = gameDir.toAbsolutePath().normalize();
        List<String> warnings = new ArrayList<>();
        Map<String, ScanRoot> byKey = new LinkedHashMap<>();

        // 1) 当前实例。
        if (includeGameSaves) {
            addRoot(byKey, gd.resolve("saves"), "当前实例", true);
        }

        // 2) 其他版本。gameDir 可能是 PCL 的 versions/<版本>，也可能是 .minecraft 根目录。
        if (includePclVersionSaves) {
            Path parent = gd.getParent();
            if (parent != null
                    && parent.getFileName() != null
                    && parent.getFileName().toString().equalsIgnoreCase("versions")) {
                scanVersionChildren(byKey, parent);
            }
            scanVersionChildren(byKey, gd.resolve("versions"));
        }

        // 3) 额外根目录。
        if (extraSaveRoots != null) {
            int index = 0;
            for (String raw : extraSaveRoots) {
                index++;
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                Path p;
                try {
                    p = Path.of(raw.trim());
                } catch (RuntimeException e) {
                    warnings.add("额外存档目录路径非法，已忽略：" + dev.savesync.core.RemotePolicy.sanitizeForDisplay(raw));
                    continue;
                }
                if (!p.isAbsolute()) {
                    p = gd.resolve(p);
                }
                p = p.toAbsolutePath().normalize();
                if (!Files.isDirectory(p)) {
                    warnings.add("额外存档目录不存在或不是目录，已忽略：" + p);
                    continue;
                }
                addRoot(byKey, p, "额外目录 " + index, false);
            }
        }
        return new Resolution(List.copyOf(byKey.values()), List.copyOf(warnings));
    }

    /**
     * 扫描 {@code <versionsDir>/<版本>/saves}。
     *
     * @param byKey        去重表
     * @param versionsDir  versions 目录（可能不存在）
     */
    private static void scanVersionChildren(Map<String, ScanRoot> byKey, Path versionsDir) {
        if (!Files.isDirectory(versionsDir)) {
            return;
        }
        List<Path> children = new ArrayList<>();
        try (Stream<Path> stream = Files.list(versionsDir)) {
            stream.filter(Files::isDirectory).forEach(children::add);
        } catch (IOException e) {
            return;
        }
        children.sort(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)));
        for (Path versionDir : children) {
            Path saves = versionDir.resolve("saves");
            if (Files.isDirectory(saves)) {
                String versionName = versionDir.getFileName() == null ? "?" : versionDir.getFileName().toString();
                addRoot(byKey, saves, "其他版本 " + versionName, false);
            }
        }
    }

    /**
     * 添加根目录（按规范化路径去重；已存在则保留先加入者，当前实例优先）。
     *
     * @param byKey         去重表
     * @param path          根目录路径
     * @param label         标签
     * @param currentInstance 是否当前实例
     */
    private static void addRoot(Map<String, ScanRoot> byKey, Path path, String label, boolean currentInstance) {
        Path normalized = path.toAbsolutePath().normalize();
        String key = dedupeKey(normalized);
        if (!byKey.containsKey(key)) {
            byKey.put(key, new ScanRoot(normalized, label, currentInstance));
        }
    }

    /**
     * 计算用于去重的键（Windows 下大小写不敏感）。
     *
     * @param normalizedPath 绝对规范路径
     * @return 去重键
     */
    private static String dedupeKey(Path normalizedPath) {
        String s = normalizedPath.toString();
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return s.toLowerCase(Locale.ROOT);
        }
        return s;
    }
}
