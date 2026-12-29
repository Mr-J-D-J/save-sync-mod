package dev.savesync.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 大文件内容寻址分片、manifest 与还原（CONTRACT §4.5/§5.1）。纯 Java 标准库。
 *
 * <p><b>约定</b>：</p>
 * <ul>
 *   <li>阈值 {@code chunkThresholdBytes}（默认 40 MiB）以上的<b>未被排除</b>的常规文件被切块；
 *       单块 &lt;= {@code chunkSizeBytes}（默认 20 MiB）。{@code voxy/}、{@code *.log} 等受管排除规则
 *       命中的路径<b>永不切分、永不写入 {@code .sync-chunks}、永不还原</b>；git 忽略（用户 .gitignore）的
 *       新增大文件同样跳过；历史遗留的被排除 manifest 会在 {@link #syncLargeFiles()} 中清理并告警。</li>
 *   <li>分片对象：{@code .sync-chunks/objects/<chunk_sha256>}（内容寻址、可去重；已存在且校验通过不重写）；</li>
 *   <li>清单：{@code .sync-chunks/manifests/<id>.json}，{@code id = sha256(original_path UTF-8)} 前 16 位 hex；
 *       字段 {@code version=1, id, original_path, size, sha256, chunk_size, chunks[]}；</li>
 *   <li>原始大文件保留在工作区供游戏读取，但通过 {@code .git/info/exclude} 的受管块 {@code /相对路径} 排除；
 *       若曾被跟踪则 {@code git rm --cached}（保留工作区文件）；</li>
 *   <li>还原：按 chunks 顺序流式拼接、逐块校验 SHA-256、整文件大小+SHA-256 校验，写同目录临时文件
 *       {@code *.sync-restore.tmp} 后原子替换；失败不留下目标文件/临时文件；</li>
 *   <li>安全：manifest 的 {@code original_path} 必须是仓库内相对路径（拒绝绝对路径、{@code ..}、
 *       {@code .git}/{@code .sync-chunks} 前缀）；分片哈希必须是 64 位小写 hex，防止路径穿越。</li>
 * </ul>
 *
 * <p>警告（被忽略的 legacy manifest、被清理的旧分片等）收集到内部列表，由调用方用
 * {@link #drainWarnings()} 并入结果 warnings。</p>
 */
public final class LargeFileChunker {
    /** 分片目录名（仓库根下）。 */
    public static final String CHUNK_DIR_NAME = ManagedExcludes.CHUNK_DIR_NAME;

    /** manifest 格式版本。 */
    public static final int MANIFEST_VERSION = 1;

    /** 分片哈希/整文件 SHA-256 的十六进制格式。 */
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");

    /** 扫描时跳过的目录名。 */
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", CHUNK_DIR_NAME, "__pycache__", "build");

    /** 仓库根目录（绝对规范路径）。 */
    private final Path repo;

    /** 分片存储根。 */
    private final Path chunksRoot;

    /** manifest 目录。 */
    private final Path manifestsDir;

    /** 分片对象目录。 */
    private final Path objectsDir;

    /** Git 客户端。 */
    private final GitClient git;

    /** 受管排除管理器。 */
    private final ManagedExcludes excludes;

    /** 分片阈值（字节）。 */
    private final long thresholdBytes;

    /** 单块大小（字节）。 */
    private final long chunkSizeBytes;

    /** 运行期警告（同步列表）。 */
    private final List<String> warnings = Collections.synchronizedList(new ArrayList<>());

    /**
     * 单个大文件的分片清单（对应一个 manifest JSON）。
     */
    public static final class Manifest {
        /** 清单格式版本，当前固定为 1。 */
        public final int version;

        /** manifest 短 ID（原始路径 SHA-256 前 16 位 hex）。 */
        public final String id;

        /** 原始文件相对仓库根目录的路径（正斜杠）。 */
        public final String originalPath;

        /** 原始文件总字节数。 */
        public final long size;

        /** 原始文件整文件 SHA-256（十六进制小写）。 */
        public final String sha256;

        /** 单块最大字节数（manifest 创建时的 chunkSizeBytes）。 */
        public final long chunkSize;

        /** 按顺序排列的分片对象 SHA-256 列表（不可变）。 */
        public final List<String> chunks;

        /**
         * 构造分片清单。
         *
         * @param version      版本号
         * @param id           manifest ID
         * @param originalPath 原始文件相对路径
         * @param size         原始文件大小
         * @param sha256       原始文件整文件 SHA-256
         * @param chunkSize    分片大小上限
         * @param chunks       分片哈希列表
         */
        public Manifest(int version, String id, String originalPath, long size,
                        String sha256, long chunkSize, List<String> chunks) {
            this.version = version;
            this.id = id;
            this.originalPath = originalPath;
            this.size = size;
            this.sha256 = sha256;
            this.chunkSize = chunkSize;
            this.chunks = chunks == null ? List.of() : List.copyOf(chunks);
        }

        /**
         * 返回期望的第 i 块字节数（最后一块可能不足 chunkSize）。
         *
         * @param index 块索引
         * @return 期望字节数
         */
        long expectedChunkLength(int index) {
            if (index < chunks.size() - 1) {
                return chunkSize;
            }
            long remaining = size - chunkSize * (chunks.size() - 1L);
            return remaining;
        }

        /**
         * 供日志/诊断的简短描述（不含凭据）。
         *
         * @return 形如 path (sha256=..., chunks=N)
         */
        @Override
        public String toString() {
            return originalPath + " (sha256=" + sha256 + ", chunks=" + chunks.size() + ")";
        }
    }

    /**
     * 按 {@link SyncConfig} 构造分片器。
     *
     * @param config   同步配置
     * @param git      Git 客户端
     * @param excludes 受管排除管理器
     */
    public LargeFileChunker(SyncConfig config, GitClient git, ManagedExcludes excludes) {
        this(config.repo, git, excludes, config.chunkThresholdBytes, config.chunkSizeBytes);
    }

    /**
     * 构造分片器。
     *
     * @param repo          仓库根目录
     * @param git           Git 客户端
     * @param excludes      受管排除管理器
     * @param thresholdBytes 分片阈值（&gt;0）
     * @param chunkSizeBytes 单块大小（&gt;0 且 &lt;= Integer.MAX_VALUE-8）
     */
    public LargeFileChunker(Path repo, GitClient git, ManagedExcludes excludes,
                            long thresholdBytes, long chunkSizeBytes) {
        if (thresholdBytes <= 0 || chunkSizeBytes <= 0) {
            throw new IllegalArgumentException("分片阈值/单块大小必须 > 0");
        }
        if (chunkSizeBytes > Integer.MAX_VALUE - 8L) {
            throw new IllegalArgumentException("chunkSizeBytes 过大（必须 <= Integer.MAX_VALUE - 8）");
        }
        this.repo = repo.toAbsolutePath().normalize();
        this.git = git;
        this.excludes = excludes;
        this.thresholdBytes = thresholdBytes;
        this.chunkSizeBytes = chunkSizeBytes;
        this.chunksRoot = this.repo.resolve(CHUNK_DIR_NAME);
        this.manifestsDir = chunksRoot.resolve("manifests");
        this.objectsDir = chunksRoot.resolve("objects");
    }

    /**
     * 返回分片存储根目录（{@code <repo>/.sync-chunks}）。
     *
     * @return 分片根目录
     */
    public Path chunksRoot() {
        return chunksRoot;
    }

    /**
     * 返回 manifest 目录（{@code <repo>/.sync-chunks/manifests}）。
     *
     * @return 清单目录
     */
    public Path manifestsDir() {
        return manifestsDir;
    }

    /**
     * 返回分片对象目录（{@code <repo>/.sync-chunks/objects}）。
     *
     * @return 对象目录
     */
    public Path objectsDir() {
        return objectsDir;
    }

    /**
     * 返回分片阈值（字节）。
     *
     * @return 阈值
     */
    public long thresholdBytes() {
        return thresholdBytes;
    }

    /**
     * 返回单块大小（字节）。
     *
     * @return 单块大小
     */
    public long chunkSizeBytes() {
        return chunkSizeBytes;
    }

    /**
     * 取出并清空累计的运行期警告（并入结果 warnings）。
     *
     * @return 警告列表
     */
    public List<String> drainWarnings() {
        synchronized (warnings) {
            List<String> copy = new ArrayList<>(warnings);
            warnings.clear();
            return copy;
        }
    }

    /**
     * 记录一条警告（同时写日志）。
     *
     * @param message 警告文本
     */
    private void warn(String message) {
        warnings.add(message);
        Log.log("WARN", message);
    }

    /**
     * 返回当前所有有效 manifest 的原始路径集合（只读；解析失败/非法 manifest 被忽略并告警）。
     *
     * @return 相对路径集合
     */
    public Set<String> manifestPaths() {
        return new TreeSet<>(loadManifests().keySet());
    }

    /**
     * 计算原始相对路径对应的稳定 manifest ID（sha256(路径 UTF-8) 前 16 位 hex）。
     *
     * @param relPath 仓库相对路径
     * @return 16 位十六进制 ID
     */
    public String manifestId(String relPath) {
        return toHex(digestOf(relPath.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
    }

    /**
     * 计算字节数组的 SHA-256 原始摘要。
     *
     * @param data 字节数组
     * @return 32 字节摘要
     */
    private static byte[] digestOf(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 不支持 SHA-256", ex);
        }
    }

    /**
     * 将字节数组转为小写十六进制字符串。
     *
     * @param bytes 字节数组
     * @return 十六进制字符串
     */
    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    /**
     * 流式计算文件完整内容的 SHA-256（十六进制小写）。
     *
     * @param file 文件路径
     * @return SHA-256 十六进制字符串
     */
    public String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1024 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
            return toHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 不支持 SHA-256", ex);
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.CHUNK_FAILED, "读取文件计算 SHA-256 失败: " + file, ex);
        }
    }

    /**
     * 计算一段字节的 SHA-256（十六进制小写）。
     *
     * @param buf 字节缓冲
     * @param len 有效长度
     * @return SHA-256 十六进制字符串
     */
    public String sha256(byte[] buf, int len) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(buf, 0, len);
            return toHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 不支持 SHA-256", ex);
        }
    }

    /**
     * 校验仓库相对路径是否安全（非绝对、无 {@code ..}、非 {@code .git}/{@code .sync-chunks} 之下）。
     *
     * @param relPath 相对路径
     * @return 合法返回 null；否则返回原因
     */
    static String unsafeRelativePathReason(String relPath) {
        if (relPath == null || relPath.isEmpty()) {
            return "路径为空";
        }
        if (relPath.indexOf('\u0000') >= 0 || relPath.indexOf('\n') >= 0 || relPath.indexOf('\r') >= 0) {
            return "路径含控制字符";
        }
        String p = relPath.replace('\\', '/');
        if (p.startsWith("/") || p.matches("^[A-Za-z]:.*")) {
            return "不允许绝对路径";
        }
        String[] parts = p.split("/");
        if (parts.length == 0) {
            return "路径为空";
        }
        if (".git".equals(parts[0]) || CHUNK_DIR_NAME.equals(parts[0]) || "build".equals(parts[0])
                || "__pycache__".equals(parts[0])) {
            return "路径位于受保护/跳过的目录内";
        }
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return "路径含非法段";
            }
        }
        return null;
    }

    /**
     * 读取所有 manifest，返回 {@code {original_path: Manifest}}（按文件名排序；损坏/非法文件告警并忽略）。
     *
     * @return 有序 Map
     */
    public Map<String, Manifest> loadManifests() {
        Map<String, Manifest> result = new LinkedHashMap<>();
        if (!Files.isDirectory(manifestsDir)) {
            return result;
        }
        try (Stream<Path> stream = Files.list(manifestsDir)) {
            List<Path> files = new ArrayList<>();
            stream.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(files::add);
            files.sort(Path::compareTo);
            for (Path path : files) {
                try {
                    Object parsed = Json.parse(Files.readString(path, StandardCharsets.UTF_8));
                    if (!(parsed instanceof Map)) {
                        throw new IllegalArgumentException("顶层不是 JSON 对象");
                    }
                    Manifest manifest = manifestFromMap((Map<?, ?>) parsed);
                    String expectedId = manifestId(manifest.originalPath);
                    if (!expectedId.equals(manifest.id)) {
                        throw new IllegalArgumentException("id 与 original_path 不匹配（期望 " + expectedId + "）");
                    }
                    result.put(manifest.originalPath, manifest);
                } catch (RuntimeException | IOException ex) {
                    warn("忽略损坏/非法的 manifest " + path.getFileName() + ": " + Log.sanitize(ex.getMessage()));
                }
            }
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.CHUNK_FAILED, "读取 manifest 目录失败: " + manifestsDir, ex);
        }
        return result;
    }

    /**
     * 把 manifest JSON 解析后的 Map 转为并校验 Manifest 对象。
     *
     * @param map JSON 对象
     * @return Manifest
     */
    private Manifest manifestFromMap(Map<?, ?> map) {
        Object rawVersion = map.get("version");
        if (!(rawVersion instanceof Number) || ((Number) rawVersion).intValue() != MANIFEST_VERSION) {
            throw new IllegalArgumentException("不支持的 version");
        }
        String id = String.valueOf(map.get("id"));
        String originalPath = String.valueOf(map.get("original_path"));
        String pathProblem = unsafeRelativePathReason(originalPath);
        if (pathProblem != null) {
            throw new IllegalArgumentException("original_path 不安全: " + pathProblem);
        }
        if ("null".equals(originalPath)) {
            throw new IllegalArgumentException("缺少 original_path");
        }
        Object rawSize = map.get("size");
        Object rawChunkSize = map.get("chunk_size");
        if (!(rawSize instanceof Number) || !(rawChunkSize instanceof Number)) {
            throw new IllegalArgumentException("缺少 size/chunk_size");
        }
        long size = ((Number) rawSize).longValue();
        long chunkSize = ((Number) rawChunkSize).longValue();
        if (size <= 0 || chunkSize <= 0) {
            throw new IllegalArgumentException("size/chunk_size 必须为正数");
        }
        String sha256 = String.valueOf(map.get("sha256"));
        if (sha256 == null || !HEX64.matcher(sha256).matches()) {
            throw new IllegalArgumentException("sha256 格式非法");
        }
        Object rawChunks = map.get("chunks");
        if (!(rawChunks instanceof List)) {
            throw new IllegalArgumentException("chunks 不是数组");
        }
        List<String> chunks = new ArrayList<>();
        for (Object item : (List<?>) rawChunks) {
            String h = String.valueOf(item);
            if (!HEX64.matcher(h).matches()) {
                throw new IllegalArgumentException("分片哈希格式非法");
            }
            chunks.add(h);
        }
        long expectedCount = (size + chunkSize - 1) / chunkSize;
        if (chunks.isEmpty() || chunks.size() != expectedCount) {
            throw new IllegalArgumentException("分片数量与 size/chunk_size 不一致");
        }
        if (id == null || !id.matches("^[0-9a-f]{16}$")) {
            throw new IllegalArgumentException("id 格式非法");
        }
        return new Manifest(MANIFEST_VERSION, id, originalPath.replace('\\', '/'), size, sha256, chunkSize, chunks);
    }

    /**
     * 把 Manifest 转为可序列化为 JSON 的有序 Map。
     *
     * @param manifest 清单对象
     * @return JSON Map
     */
    private static Map<String, Object> manifestToMap(Manifest manifest) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("version", manifest.version);
        map.put("id", manifest.id);
        map.put("original_path", manifest.originalPath);
        map.put("size", manifest.size);
        map.put("sha256", manifest.sha256);
        map.put("chunk_size", manifest.chunkSize);
        map.put("chunks", manifest.chunks);
        return map;
    }

    /**
     * 将 manifest 写入 {@code .sync-chunks/manifests/<id>.json}（先写临时文件再原子替换）。
     *
     * @param manifest 清单对象
     */
    private void writeManifest(Manifest manifest) {
        try {
            Files.createDirectories(manifestsDir);
            Path target = manifestsDir.resolve(manifest.id + ".json");
            Path temp = manifestsDir.resolve("." + manifest.id + "." + ProcessHandle.current().pid()
                    + "." + System.nanoTime() + ".json.tmp");
            String json = Json.stringify(manifestToMap(manifest), true) + "\n";
            Files.writeString(temp, json, StandardCharsets.UTF_8);
            try {
                moveReplace(temp, target);
            } catch (IOException ex) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 忽略清理失败。
                }
                throw ex;
            }
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.CHUNK_FAILED, "写入 manifest 失败: " + manifest.id, ex);
        }
    }

    /**
     * 优先原子移动文件，不支持时退回普通替换移动。
     *
     * @param source 源临时文件
     * @param target 目标文件
     * @throws IOException 移动失败时抛出
     */
    private static void moveReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * 判断本地文件是否存在且大小、整文件 SHA-256 与 manifest 一致。
     *
     * @param file     本地文件
     * @param manifest 清单
     * @return 完全一致返回 true
     */
    public boolean fileMatchesManifest(Path file, Manifest manifest) {
        try {
            return Files.isRegularFile(file)
                    && Files.size(file) == manifest.size
                    && sha256(file).equals(manifest.sha256);
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    /**
     * 判断 manifest 引用的分片对象是否全部存在且大小、SHA-256 与哈希一致（用于复用已有 manifest）。
     *
     * @param manifest 清单
     * @return 全部有效返回 true
     */
    private boolean chunkObjectsValid(Manifest manifest) {
        for (int i = 0; i < manifest.chunks.size(); i++) {
            String hash = manifest.chunks.get(i);
            Path object = objectsDir.resolve(hash);
            try {
                if (!Files.isRegularFile(object) || Files.size(object) != manifest.expectedChunkLength(i)
                        || !sha256(object).equals(hash)) {
                    return false;
                }
            } catch (IOException | RuntimeException ex) {
                return false;
            }
        }
        return true;
    }

    /**
     * 从输入流尽力读取最多 maxLen 字节填满缓冲（处理单次读取不足）。
     *
     * @param in     输入流
     * @param buf    目标缓冲
     * @param maxLen 最多读取字节数
     * @return 实际读取字节数；0 表示到达文件末尾
     * @throws IOException 读取失败
     */
    private static int readBlock(InputStream in, byte[] buf, int maxLen) throws IOException {
        int offset = 0;
        while (offset < maxLen) {
            int n = in.read(buf, offset, maxLen - offset);
            if (n == -1) {
                break;
            }
            offset += n;
        }
        return offset;
    }

    /**
     * 写出一段字节到临时文件再原子移动到目标分片对象；若对象已存在且校验通过则跳过。
     *
     * @param objectPath   目标对象路径
     * @param buf          字节缓冲
     * @param len          有效长度
     * @param expectedHash 期望的分片 SHA-256
     * @throws IOException 写入失败
     */
    private void writeChunkObject(Path objectPath, byte[] buf, int len, String expectedHash) throws IOException {
        if (Files.isRegularFile(objectPath)) {
            try {
                if (Files.size(objectPath) == len && sha256(objectPath).equals(expectedHash)) {
                    return;
                }
            } catch (RuntimeException ignored) {
                // 已存在对象不可读/异常 → 重写。
            }
        }
        Path temp = objectPath.resolveSibling("." + expectedHash + "." + ProcessHandle.current().pid()
                + "." + System.nanoTime() + ".obj.tmp");
        try {
            try (OutputStream out = Files.newOutputStream(temp)) {
                out.write(buf, 0, len);
            }
            moveReplace(temp, objectPath);
        } catch (IOException ex) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 忽略清理失败。
            }
            throw ex;
        }
    }

    /**
     * 把单个大文件切成 {@code <= chunkSizeBytes} 的内容寻址分片并写入 manifest、确保 exclude/untrack。
     *
     * @param path    原始文件路径
     * @param relPath 原始文件相对仓库路径（正斜杠）
     * @return 新生成的 Manifest
     */
    public Manifest chunkLargeFile(Path path, String relPath) {
        String pathProblem = unsafeRelativePathReason(relPath);
        if (pathProblem != null) {
            throw new GitError(SyncErrorCode.CHUNK_FAILED, "拒绝分片不安全路径 [" + relPath + "]: " + pathProblem);
        }
        String normalizedRel = relPath.replace('\\', '/');
        try {
            Files.createDirectories(manifestsDir);
            Files.createDirectories(objectsDir);
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.CHUNK_FAILED, "创建分片目录失败: " + objectsDir, ex);
        }

        int chunkSize = (int) chunkSizeBytes;
        byte[] buffer = new byte[chunkSize];
        List<String> chunkHashes = new ArrayList<>();
        MessageDigest full;
        try {
            full = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 不支持 SHA-256", ex);
        }
        long total = 0L;
        try (InputStream in = Files.newInputStream(path)) {
            while (true) {
                int n = readBlock(in, buffer, chunkSize);
                if (n == 0) {
                    break;
                }
                total += n;
                full.update(buffer, 0, n);
                String chunkHash = sha256(buffer, n);
                Path objectPath = objectsDir.resolve(chunkHash);
                writeChunkObject(objectPath, buffer, n, chunkHash);
                chunkHashes.add(chunkHash);
            }
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.CHUNK_FAILED, "分片文件失败: " + normalizedRel, ex);
        }

        Manifest manifest = new Manifest(MANIFEST_VERSION, manifestId(normalizedRel), normalizedRel, total,
                toHex(full.digest()), chunkSizeBytes, chunkHashes);
        writeManifest(manifest);
        try {
            excludes.ensureInfoExclude(manifestPaths());
        } catch (GitError ex) {
            throw new GitError(SyncErrorCode.EXCLUDES_FAILED, "更新 .git/info/exclude 失败: " + ex.getMessage(), ex);
        }
        try {
            git.untrackPath(normalizedRel);
        } catch (GitError ex) {
            throw new GitError(SyncErrorCode.EXCLUDES_FAILED, "取消跟踪大文件失败: " + ex.getMessage(), ex);
        }
        Log.log("CHUNK", String.format("split %s (%.2f MiB) -> %d chunks (<= %.0f MiB), sha256=%s",
                normalizedRel, total / (1024.0 * 1024.0), chunkHashes.size(),
                chunkSizeBytes / (1024.0 * 1024.0), manifest.sha256));
        return manifest;
    }

    /**
     * 按 manifest 拼接分片还原原始文件：逐块校验 SHA-256、整文件大小与 SHA-256，临时文件原子替换。
     *
     * @param manifest  清单
     * @param overwrite true 时即使本地文件存在且不一致也覆盖还原；false 时只还原缺失文件
     * @return 本次是否执行了还原（false 表示文件已存在/一致或被保留）
     */
    public boolean restoreManifest(Manifest manifest, boolean overwrite) {
        if (excludes.isExcluded(manifest.originalPath)) {
            warn("跳过命中受管排除规则的 manifest（不还原）: " + manifest.originalPath);
            return false;
        }
        Path target;
        try {
            target = repo.resolve(manifest.originalPath).normalize();
        } catch (RuntimeException ex) {
            throw new GitError(SyncErrorCode.RESTORE_FAILED, "manifest 路径非法: " + manifest.originalPath, ex);
        }
        if (!target.startsWith(repo)) {
            throw new GitError(SyncErrorCode.RESTORE_FAILED, "manifest 路径越界: " + manifest.originalPath);
        }
        if (Files.exists(target)) {
            if (fileMatchesManifest(target, manifest)) {
                return false;
            }
            if (!overwrite) {
                // 本地大文件已被修改且尚未分片：保留本地版本，结束阶段会重新分片提交。
                return false;
            }
        }

        Path parent = target.getParent();
        Path temp = target.resolveSibling("." + target.getFileName().toString() + ".sync-restore-"
                + ProcessHandle.current().pid() + "-" + System.nanoTime() + ".tmp");
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            MessageDigest full = MessageDigest.getInstance("SHA-256");
            long total = 0L;
            try (OutputStream out = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[1024 * 1024];
                for (int i = 0; i < manifest.chunks.size(); i++) {
                    String chunkHash = manifest.chunks.get(i);
                    Path objectPath = objectsDir.resolve(chunkHash);
                    if (!Files.isRegularFile(objectPath)) {
                        throw new GitError(SyncErrorCode.RESTORE_FAILED,
                                "缺少分片对象 " + chunkHash + "（" + manifest.originalPath + "），无法还原");
                    }
                    long expectedLen = manifest.expectedChunkLength(i);
                    if (Files.size(objectPath) != expectedLen) {
                        throw new GitError(SyncErrorCode.RESTORE_FAILED,
                                "分片对象大小不符 " + chunkHash + "（" + manifest.originalPath + "）");
                    }
                    MessageDigest chunkDigest = MessageDigest.getInstance("SHA-256");
                    long chunkTotal = 0L;
                    try (InputStream in = Files.newInputStream(objectPath)) {
                        int n;
                        while ((n = in.read(buffer)) != -1) {
                            out.write(buffer, 0, n);
                            chunkDigest.update(buffer, 0, n);
                            full.update(buffer, 0, n);
                            chunkTotal += n;
                        }
                    }
                    String actualChunkHash = toHex(chunkDigest.digest());
                    if (chunkTotal != expectedLen || !actualChunkHash.equals(chunkHash)) {
                        throw new GitError(SyncErrorCode.RESTORE_FAILED,
                                "分片 " + chunkHash + " 校验失败（" + manifest.originalPath + "）");
                    }
                    total += chunkTotal;
                }
            }
            if (total != manifest.size || !toHex(full.digest()).equals(manifest.sha256)) {
                throw new GitError(SyncErrorCode.RESTORE_FAILED,
                        "还原 " + manifest.originalPath + " 后整文件大小/SHA-256 不匹配");
            }
            moveReplace(temp, target);
        } catch (NoSuchAlgorithmException ex) {
            deleteQuietly(temp);
            throw new IllegalStateException("JVM 不支持 SHA-256", ex);
        } catch (IOException ex) {
            deleteQuietly(temp);
            throw new GitError(SyncErrorCode.RESTORE_FAILED, "还原大文件失败: " + manifest.originalPath, ex);
        } catch (GitError ex) {
            deleteQuietly(temp);
            throw ex;
        } catch (RuntimeException ex) {
            deleteQuietly(temp);
            throw new GitError(SyncErrorCode.RESTORE_FAILED, "还原大文件失败: " + manifest.originalPath, ex);
        }
        Log.log("CHUNK", "restored " + manifest.originalPath + " from " + manifest.chunks.size()
                + " chunks (sha256=" + manifest.sha256 + ")");
        return true;
    }

    /**
     * 删除临时文件（忽略失败）。
     *
     * @param temp 临时文件路径
     */
    private static void deleteQuietly(Path temp) {
        try {
            Files.deleteIfExists(temp);
        } catch (IOException ignored) {
            // 忽略清理失败，不掩盖主错误。
        }
    }

    /**
     * 启动/更新后：确保所有有效 manifest 对应原始大文件被本地 exclude，并按需还原。
     *
     * <p>受管排除规则命中的 manifest（如历史 voxy 分片）被跳过并告警，绝不还原。</p>
     *
     * @param overwrite true 时覆盖还原已存在但不一致的大文件（干净快进/显式覆盖后）；false 只补缺失
     */
    public void restoreLargeFiles(boolean overwrite) {
        Map<String, Manifest> manifests = loadManifests();
        Map<String, Manifest> allowed = new LinkedHashMap<>();
        for (Map.Entry<String, Manifest> entry : manifests.entrySet()) {
            if (excludes.isExcluded(entry.getKey())) {
                warn("忽略命中受管排除规则的 manifest（不还原、不分片）: " + entry.getKey());
                continue;
            }
            allowed.put(entry.getKey(), entry.getValue());
        }
        excludes.ensureInfoExclude(allowed.keySet());
        int restored = 0;
        for (Manifest manifest : allowed.values()) {
            if (restoreManifest(manifest, overwrite)) {
                restored++;
            }
        }
        if (!allowed.isEmpty()) {
            Log.log("CHUNK", "manifests=" + allowed.size() + " restored_now=" + restored);
        }
    }

    /**
     * 返回本地已存在且内容与 manifest 不一致的大文件路径列表（未分片的本地修改）。
     *
     * <p>缺失文件不计入（缺失由 restore 负责）；受管排除规则命中的 manifest 不计入。</p>
     *
     * @return 脏的大文件相对路径列表
     */
    public List<String> findDirtyLargeFiles() {
        List<String> dirty = new ArrayList<>();
        for (Map.Entry<String, Manifest> entry : loadManifests().entrySet()) {
            if (excludes.isExcluded(entry.getKey())) {
                continue;
            }
            Path target = repo.resolve(entry.getKey());
            if (Files.exists(target) && !fileMatchesManifest(target, entry.getValue())) {
                dirty.add(entry.getKey());
            }
        }
        return dirty;
    }

    /**
     * 删除不再被任何 manifest 引用的分片对象（大文件更新后的旧版本块）。
     *
     * <p>只删除文件名是 64 位 hex 的对象；临时文件（*-obj.tmp 等）不在此处理。</p>
     */
    public void pruneUnreferencedChunks() {
        Set<String> referenced = new HashSet<>();
        for (Manifest manifest : loadManifests().values()) {
            referenced.addAll(manifest.chunks);
        }
        if (!Files.isDirectory(objectsDir)) {
            return;
        }
        int removed = 0;
        try (Stream<Path> stream = Files.list(objectsDir)) {
            List<Path> objects = new ArrayList<>();
            stream.filter(Files::isRegularFile).forEach(objects::add);
            for (Path obj : objects) {
                String name = obj.getFileName().toString();
                if (HEX64.matcher(name).matches() && !referenced.contains(name)) {
                    Files.deleteIfExists(obj);
                    removed++;
                }
            }
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.CHUNK_FAILED, "清理旧分片失败: " + objectsDir, ex);
        }
        if (removed > 0) {
            Log.log("CHUNK", "pruned " + removed + " unreferenced chunk object(s)");
        }
    }

    /**
     * 扫描工作区中 {@code >= 阈值} 的常规文件（跳过 .git/.sync-chunks/__pycache__/build 与还原临时文件），
     * 返回按相对路径排序的列表。
     *
     * @return 大文件相对路径列表
     */
    private List<String> scanLargeFiles() {
        List<String> largeFiles = new ArrayList<>();
        try {
            Files.walkFileTree(repo, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(repo)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path name = dir.getFileName();
                    if (name != null && SKIPPED_DIRS.contains(name.toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String fileName = file.getFileName().toString();
                    if (!attrs.isRegularFile() || fileName.endsWith(".sync-restore.tmp")
                            || fileName.endsWith(".savesync.tmp")) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (attrs.size() >= thresholdBytes) {
                        largeFiles.add(toRelative(file));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    Log.log("WARN", "扫描大文件时无法访问 " + file + ": " + exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.CHUNK_FAILED, "扫描仓库大文件失败: " + repo, ex);
        }
        Collections.sort(largeFiles);
        return largeFiles;
    }

    /**
     * 计算仓库相对路径（统一正斜杠）。
     *
     * @param path 仓库内绝对/相对路径
     * @return 正斜杠相对路径字符串
     */
    public String toRelative(Path path) {
        return repo.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    /**
     * 删除某个 manifest 对应的 JSON 文件（忽略不存在的情况）。
     *
     * @param manifest 清单
     */
    private void deleteManifestFile(Manifest manifest) {
        try {
            Files.deleteIfExists(manifestsDir.resolve(manifest.id + ".json"));
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.CHUNK_FAILED, "删除 manifest 失败: " + manifest.id, ex);
        }
    }

    /**
     * 结束阶段：检测大文件，自动分片并维护 manifest / 分片对象 / 旧分片清理。
     *
     * <p>流程：</p>
     * <ol>
     *   <li>确保 {@code .git/info/exclude} 含当前 manifest 路径；</li>
     *   <li>清理命中受管排除规则的遗留 manifest（如历史 voxy 分片）→ 删除 manifest 并 untrack 原文件，
     *       不再分片/还原；</li>
     *   <li>清理已删除或缩小到阈值以下的文件对应 manifest（解除 exclude；缩小的文件恢复为普通跟踪文件）；</li>
     *   <li>重写 exclude 块（移除失效路径）；扫描 {@code >= 阈值} 文件：已有 manifest 且 SHA/分片有效 → 仅确保
     *       exclude/untrack；否则（新文件）若命中受管排除规则或被 git 忽略 → <b>跳过、永不切分</b>；
     *       其余重新切块写 manifest；</li>
     *   <li>重写 exclude 块并清理不再被引用的旧分片对象。</li>
     * </ol>
     */
    public void syncLargeFiles() {
        Map<String, Manifest> manifests = loadManifests();
        excludes.ensureInfoExclude(manifests.keySet());

        // 1) 历史遗留：命中受管排除规则的 manifest 必须清理（voxy/ 等绝不分片、不还原、不上传）。
        for (Map.Entry<String, Manifest> entry : new ArrayList<>(manifests.entrySet())) {
            String relPath = entry.getKey();
            Manifest manifest = entry.getValue();
            if (excludes.isExcluded(relPath)) {
                deleteManifestFile(manifest);
                manifests.remove(relPath);
                git.untrackPath(relPath);
                warn("清理命中受管排除规则的旧 manifest（不参与分片/上传，工作区原文件不动）: " + relPath);
            }
        }

        // 2) 清理已删除或已缩小到阈值以下的文件对应的 manifest。
        for (Map.Entry<String, Manifest> entry : new ArrayList<>(manifests.entrySet())) {
            String relPath = entry.getKey();
            Manifest manifest = entry.getValue();
            Path target = repo.resolve(relPath);
            try {
                if (!Files.exists(target)) {
                    deleteManifestFile(manifest);
                    manifests.remove(relPath);
                    Log.log("CHUNK", "removed manifest for deleted file " + relPath);
                } else if (Files.size(target) < thresholdBytes) {
                    deleteManifestFile(manifest);
                    manifests.remove(relPath);
                    git.untrackPath(relPath);
                    Log.log("CHUNK", "below threshold, track as normal file: " + relPath);
                }
            } catch (IOException ex) {
                throw new GitError(SyncErrorCode.CHUNK_FAILED, "检查大文件状态失败: " + relPath, ex);
            }
        }

        // 3) 重写 exclude 块，移除失效路径（之后再扫描，避免旧 exclude 影响 isIgnored 判断）。
        excludes.ensureInfoExclude(manifests.keySet());

        // 4) 扫描工作区 >= 阈值 的常规文件；尊重受管排除与 git 忽略规则。
        List<String> largeFiles = scanLargeFiles();
        for (String relPath : largeFiles) {
            Path target = repo.resolve(relPath);
            Manifest existing = manifests.get(relPath);
            if (existing != null) {
                boolean sameContent = false;
                try {
                    sameContent = chunkObjectsValid(existing) && sha256(target).equals(existing.sha256);
                } catch (RuntimeException ex) {
                    sameContent = false;
                }
                if (sameContent) {
                    excludes.ensureInfoExclude(manifests.keySet());
                    git.untrackPath(relPath);
                    continue;
                }
            } else {
                if (excludes.isExcluded(relPath)) {
                    // 受管排除路径（如 voxy/、logs/ 下的超大文件）：永不分片、永不写入 .sync-chunks。
                    Log.log("CHUNK", "skip managed-excluded large file (never chunked/uploaded): " + relPath);
                    continue;
                }
                if (git.isIgnored(relPath)) {
                    // 用户 .gitignore 等忽略的大文件：同样尊重，不切分。
                    Log.log("CHUNK", "skip git-ignored large file: " + relPath);
                    continue;
                }
            }
            Manifest manifest = chunkLargeFile(target, relPath);
            manifests.put(relPath, manifest);
        }

        // 5) 最终 exclude 块 + 清理旧分片。
        excludes.ensureInfoExclude(manifests.keySet());
        pruneUnreferencedChunks();
        warnIfExcludedLegacyRemain();
    }

    /**
     * 如果目录中仍有命中受管排除规则的 manifest（例如读取失败未清理），记录 warning。
     */
    private void warnIfExcludedLegacyRemain() {
        for (String relPath : loadManifests().keySet()) {
            if (excludes.isExcluded(relPath)) {
                warn("仍存在命中受管排除规则的 manifest（不会上传/还原）: " + relPath);
            }
        }
    }
}
