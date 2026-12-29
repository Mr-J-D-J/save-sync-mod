package dev.savesync.mod;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;

/**
 * 命令/界面里的存档选择器解析（纯逻辑，可单测）：支持 1 起始序号、名称（大小写不敏感）、绝对/相对路径。
 *
 * <p>重名时返回明确错误并列出候选（含根目录标签与序号），绝不随意选第一个。
 */
public final class SaveSelector {
    /**
     * 解析结果。
     *
     * @param save  选中的存档（成功时非 null）
     * @param error 错误说明（成功时 null）
     */
    public record Result(ScannedSave save, String error) {
        /**
         * @return 是否成功
         */
        public boolean ok() {
            return save != null && error == null;
        }
    }

    /** 工具类，禁止实例化。 */
    private SaveSelector() {
    }

    /**
     * 解析选择器（相对路径按当前工作目录解析）。
     *
     * @param snapshot 扫描快照
     * @param selector 选择器：序号（1..N）、存档名、路径
     * @return 解析结果
     */
    public static Result select(ScanSnapshot snapshot, String selector) {
        return select(snapshot, selector, null);
    }

    /**
     * 解析选择器。
     *
     * @param snapshot 扫描快照
     * @param selector 选择器：序号（1..N）、存档名、路径
     * @param gameDir  相对路径基准目录（可为 null）
     * @return 解析结果
     */
    public static Result select(ScanSnapshot snapshot, String selector, Path gameDir) {
        if (snapshot == null || snapshot.saves().isEmpty()) {
            return new Result(null, "没有扫描到任何存档（请先检查扫描范围配置，或把存档放入当前实例 saves 目录）");
        }
        if (selector == null || selector.isBlank()) {
            return new Result(null, "未指定存档（请用存档名、序号或路径）");
        }
        String sel = selector.trim();
        List<ScannedSave> saves = snapshot.saves();

        // 1) 纯数字 → 1 起始序号。
        if (sel.chars().allMatch(Character::isDigit)) {
            try {
                int index = Integer.parseInt(sel);
                if (index >= 1 && index <= saves.size()) {
                    return new Result(saves.get(index - 1), null);
                }
                return new Result(null, "序号 " + index + " 超出范围（共 " + saves.size() + " 个存档）");
            } catch (NumberFormatException e) {
                return new Result(null, "序号过大：" + sel);
            }
        }

        // 2) 路径（含分隔符/盘符，或直接是绝对路径）。
        boolean looksLikePath = sel.contains("/") || sel.contains("\\") || sel.indexOf(':') >= 0;
        if (looksLikePath) {
            try {
                Path p = Path.of(sel);
                if (!p.isAbsolute() && gameDir != null) {
                    p = gameDir.resolve(p);
                }
                Path normalized = p.toAbsolutePath().normalize();
                for (ScannedSave save : saves) {
                    if (save.path().equals(normalized)) {
                        return new Result(save, null);
                    }
                }
                return new Result(null, "未找到路径对应的已扫描存档：" + normalized
                        + "（若是未扫描目录，请加入 scan.extraSaveRoots 后重新 scan）");
            } catch (InvalidPathException e) {
                return new Result(null, "路径格式非法：" + sel);
            }
        }

        // 3) 存档名（大小写不敏感）。
        List<ScannedSave> byName = snapshot.findByName(sel);
        if (byName.size() == 1) {
            return new Result(byName.get(0), null);
        }
        if (byName.isEmpty()) {
            return new Result(null, "未找到名为「" + sel + "」的存档；可用序号（1-" + saves.size()
                    + "）、存档名或完整路径；发送 /savesync list 查看列表");
        }
        StringBuilder sb = new StringBuilder("名称「").append(sel).append("」匹配到 ").append(byName.size())
                .append(" 个存档，请改用序号或完整路径：");
        for (int i = 0; i < byName.size(); i++) {
            ScannedSave s = byName.get(i);
            int index = saves.indexOf(s) + 1;
            sb.append("\n  ").append(index).append(") ").append(s.path()).append("（").append(s.rootLabel()).append("）");
        }
        return new Result(null, sb.toString());
    }
}
