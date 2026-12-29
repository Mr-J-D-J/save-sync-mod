package dev.savesync.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 JSON 解析与序列化工具（无第三方依赖）。
 *
 * <p>仅用于读写 {@code .sync-chunks/manifests/*.json}：
 * 对象映射为 {@link LinkedHashMap}，数组映射为 {@link ArrayList}，
 * 字符串为 {@link String}，整数为 {@link Long}，小数为 {@link Double}，
 * 布尔为 {@link Boolean}，null 为 {@code null}。支持中文等非 ASCII 字符的 UTF-8 文本。</p>
 */
public final class Json {
    /** 工具类禁止实例化。 */
    private Json() {
    }

    /**
     * 解析 JSON 文本为 Java 对象（Map/List/String/Long/Double/Boolean/null）。
     *
     * @param text JSON 文本
     * @return 解析后的对象
     * @throws GitError JSON 格式非法时抛出
     */
    public static Object parse(String text) {
        try {
            return new Parser(text).parse();
        } catch (RuntimeException ex) {
            throw new GitError("JSON 解析失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * 将 Java 对象序列化为 JSON 文本。
     *
     * @param value  待序列化对象（Map/List/String/Number/Boolean/null）
     * @param pretty 是否输出两空格缩进的易读格式
     * @return JSON 字符串（末尾不含换行）
     */
    public static String stringify(Object value, boolean pretty) {
        StringBuilder sb = new StringBuilder();
        writeValue(value, pretty, 0, sb);
        return sb.toString();
    }

    /**
     * 递归写出一个 JSON 值。
     *
     * @param value  待写出对象
     * @param pretty 是否格式化缩进
     * @param depth  当前嵌套深度
     * @param sb     输出缓冲
     */
    private static void writeValue(Object value, boolean pretty, int depth, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String) {
            writeQuoted((String) value, sb);
        } else if (value instanceof Boolean || value instanceof Number) {
            sb.append(value);
        } else if (value instanceof Map) {
            writeObject((Map<?, ?>) value, pretty, depth, sb);
        } else if (value instanceof List) {
            writeArray((List<?>) value, pretty, depth, sb);
        } else {
            writeQuoted(String.valueOf(value), sb);
        }
    }

    /**
     * 写出 JSON 对象。
     *
     * @param map    对象键值
     * @param pretty 是否格式化缩进
     * @param depth  当前深度
     * @param sb     输出缓冲
     */
    private static void writeObject(Map<?, ?> map, boolean pretty, int depth, StringBuilder sb) {
        if (map.isEmpty()) {
            sb.append("{}");
            return;
        }
        sb.append('{');
        int index = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (index++ > 0) {
                sb.append(',');
            }
            if (pretty) {
                sb.append('\n').append(indent(depth + 1));
            }
            writeQuoted(String.valueOf(entry.getKey()), sb);
            sb.append(pretty ? ": " : ":");
            writeValue(entry.getValue(), pretty, depth + 1, sb);
        }
        if (pretty) {
            sb.append('\n').append(indent(depth));
        }
        sb.append('}');
    }

    /**
     * 写出 JSON 数组。
     *
     * @param list   数组元素
     * @param pretty 是否格式化缩进
     * @param depth  当前深度
     * @param sb     输出缓冲
     */
    private static void writeArray(List<?> list, boolean pretty, int depth, StringBuilder sb) {
        if (list.isEmpty()) {
            sb.append("[]");
            return;
        }
        sb.append('[');
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            if (pretty) {
                sb.append('\n').append(indent(depth + 1));
            }
            writeValue(list.get(i), pretty, depth + 1, sb);
        }
        if (pretty) {
            sb.append('\n').append(indent(depth));
        }
        sb.append(']');
    }

    /**
     * 写出带双引号并正确转义的 JSON 字符串。
     *
     * @param value 原始字符串
     * @param sb    输出缓冲
     */
    private static void writeQuoted(String value, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
            }
        }
        sb.append('"');
    }

    /**
     * 生成指定深度的两空格缩进字符串。
     *
     * @param depth 缩进层级
     * @return 缩进文本
     */
    private static String indent(int depth) {
        StringBuilder sb = new StringBuilder(depth * 2);
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
        return sb.toString();
    }

    /**
     * 递归下降 JSON 解析器。
     */
    private static final class Parser {
        /** 原始 JSON 文本。 */
        private final String text;

        /** 当前解析位置索引。 */
        private int pos;

        /**
         * 使用 JSON 文本构造解析器。
         *
         * @param text JSON 文本
         */
        Parser(String text) {
            this.text = text;
        }

        /**
         * 解析完整 JSON 文档，并要求结尾无多余非空白字符。
         *
         * @return 解析结果对象
         */
        Object parse() {
            skipWhitespace();
            Object value = parseValue();
            skipWhitespace();
            if (pos != text.length()) {
                throw new IllegalArgumentException("JSON 末尾存在多余字符，位置 " + pos);
            }
            return value;
        }

        /**
         * 解析一个 JSON 值（对象、数组、字符串、数字、布尔或 null）。
         *
         * @return 解析结果
         */
        Object parseValue() {
            skipWhitespace();
            if (pos >= text.length()) {
                throw new IllegalArgumentException("JSON 提前结束");
            }
            char ch = text.charAt(pos);
            if (ch == '{') {
                return parseObject();
            }
            if (ch == '[') {
                return parseArray();
            }
            if (ch == '"') {
                return parseString();
            }
            if (ch == '-' || (ch >= '0' && ch <= '9')) {
                return parseNumber();
            }
            if (text.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (text.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (text.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            throw new IllegalArgumentException("无法识别的 JSON 值字符 '" + ch + "'，位置 " + pos);
        }

        /**
         * 解析 JSON 对象为 LinkedHashMap。
         *
         * @return 对象 Map
         */
        Map<String, Object> parseObject() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                String key = parseString();
                skipWhitespace();
                expect(':');
                Object value = parseValue();
                map.put(key, value);
                skipWhitespace();
                if (peek('}')) {
                    pos++;
                    return map;
                }
                expect(',');
            }
        }

        /**
         * 解析 JSON 数组为 ArrayList。
         *
         * @return 数组 List
         */
        List<Object> parseArray() {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                if (peek(']')) {
                    pos++;
                    return list;
                }
                expect(',');
            }
        }

        /**
         * 解析 JSON 字符串（含转义与 Unicode 转义）。
         *
         * @return 解码后的字符串
         */
        String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < text.length()) {
                char ch = text.charAt(pos++);
                if (ch == '"') {
                    return sb.toString();
                }
                if (ch != '\\') {
                    sb.append(ch);
                    continue;
                }
                if (pos >= text.length()) {
                    throw new IllegalArgumentException("字符串转义不完整");
                }
                char esc = text.charAt(pos++);
                switch (esc) {
                    case '"':
                        sb.append('"');
                        break;
                    case '\\':
                        sb.append('\\');
                        break;
                    case '/':
                        sb.append('/');
                        break;
                    case 'b':
                        sb.append('\b');
                        break;
                    case 'f':
                        sb.append('\f');
                        break;
                    case 'n':
                        sb.append('\n');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    case 'u':
                        if (pos + 4 > text.length()) {
                            throw new IllegalArgumentException("Unicode 转义不完整");
                        }
                        String hex = text.substring(pos, pos + 4);
                        pos += 4;
                        sb.append((char) Integer.parseInt(hex, 16));
                        break;
                    default:
                        throw new IllegalArgumentException("非法转义 \\" + esc);
                }
            }
            throw new IllegalArgumentException("字符串未闭合");
        }

        /**
         * 解析 JSON 数字：无小数/指数时返回 Long，否则返回 Double。
         *
         * @return Long 或 Double
         */
        Object parseNumber() {
            int start = pos;
            if (peek('-')) {
                pos++;
            }
            while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                pos++;
            }
            boolean floating = false;
            if (peek('.')) {
                floating = true;
                pos++;
                while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            if (peek('e') || peek('E')) {
                floating = true;
                pos++;
                if (peek('+') || peek('-')) {
                    pos++;
                }
                while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            String num = text.substring(start, pos);
            if (num.isEmpty() || "-".equals(num)) {
                throw new IllegalArgumentException("非法数字，位置 " + start);
            }
            if (floating) {
                return Double.parseDouble(num);
            }
            return Long.parseLong(num);
        }

        /**
         * 跳过 JSON 空白字符（空格、\t、\n、\r）。
         */
        void skipWhitespace() {
            while (pos < text.length()) {
                char ch = text.charAt(pos);
                if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        /**
         * 判断当前位置下一个字符是否为指定字符（不移动位置）。
         *
         * @param expected 期望字符
         * @return 是否匹配
         */
        boolean peek(char expected) {
            return pos < text.length() && text.charAt(pos) == expected;
        }

        /**
         * 断言并消费指定字符。
         *
         * @param expected 期望字符
         */
        void expect(char expected) {
            if (!peek(expected)) {
                throw new IllegalArgumentException("期望字符 '" + expected + "'，位置 " + pos);
            }
            pos++;
        }
    }
}
