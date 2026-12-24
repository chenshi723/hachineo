package ha.chi.neo.ui.model;

import java.util.Collection;
import java.util.Map;

/**
 * 纯 JVM 零依赖 RFC 8259 JSON 编码器（与 MiniJson 配对，零 org.json Stub! 依赖）。
 */
public final class JsonWriter {
    private JsonWriter() {}

    public static String stringify(Object value) {
        StringBuilder sb = new StringBuilder(128);
        writeValue(sb, value, Integer.MAX_VALUE);
        return sb.toString();
    }

    /** 有输出预算的 JSON 序列化：超过 maxChars 立即停止遍历并追加省略号，避免巨型对象先整串分配再截断（B6-14）。 */
    public static String stringifyBounded(Object value, int maxChars) {
        int cap = Math.max(16, maxChars);
        StringBuilder sb = new StringBuilder(Math.min(cap + 8, 512));
        boolean truncated = !writeValue(sb, value, cap);
        if (truncated) {
            if (sb.length() > cap) sb.setLength(cap);
            if (sb.length() > 0 && Character.isHighSurrogate(sb.charAt(sb.length() - 1))) {
                sb.setLength(sb.length() - 1);
            }
            sb.append('…');
        }
        return sb.toString();
    }

    public static String quote(String s) {
        StringBuilder sb = new StringBuilder(s == null ? 4 : s.length() + 8);
        writeString(sb, s == null ? "" : s, Integer.MAX_VALUE);
        return sb.toString();
    }

    private static boolean writeValue(StringBuilder sb, Object value, int maxChars) {
        if (sb.length() >= maxChars) return false;
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            return writeString(sb, s, maxChars);
        } else if (value instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (value instanceof Number n) {
            if (n instanceof Double d && (d.isNaN() || d.isInfinite())) {
                sb.append("null");
            } else if (n instanceof Float f && (f.isNaN() || f.isInfinite())) {
                sb.append("null");
            } else {
                sb.append(n);
            }
        } else if (value instanceof Map<?, ?> map) {
            return writeObject(sb, map, maxChars);
        } else if (value instanceof Collection<?> col) {
            return writeArray(sb, col, maxChars);
        } else if (value instanceof Object[] arr) {
            sb.append('[');
            for (int i = 0; i < arr.length; i++) {
                if (sb.length() >= maxChars) return false;
                if (i > 0) sb.append(',');
                if (!writeValue(sb, arr[i], maxChars)) return false;
            }
            sb.append(']');
        } else {
            return writeString(sb, String.valueOf(value), maxChars);
        }
        return sb.length() <= maxChars;
    }

    private static boolean writeObject(StringBuilder sb, Map<?, ?> map, int maxChars) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (sb.length() >= maxChars) return false;
            if (e.getKey() == null) continue;
            if (!first) sb.append(',');
            first = false;
            if (!writeString(sb, String.valueOf(e.getKey()), maxChars)) return false;
            sb.append(':');
            if (!writeValue(sb, e.getValue(), maxChars)) return false;
        }
        sb.append('}');
        return sb.length() <= maxChars;
    }

    private static boolean writeArray(StringBuilder sb, Collection<?> col, int maxChars) {
        sb.append('[');
        boolean first = true;
        for (Object item : col) {
            if (sb.length() >= maxChars) return false;
            if (!first) sb.append(',');
            first = false;
            if (!writeValue(sb, item, maxChars)) return false;
        }
        sb.append(']');
        return sb.length() <= maxChars;
    }

    private static boolean writeString(StringBuilder sb, String s, int maxChars) {
        sb.append('"');
        int len = s.length();
        for (int i = 0; i < len; i++) {
            if (sb.length() >= maxChars) return false;
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.length() <= maxChars;
    }
}
