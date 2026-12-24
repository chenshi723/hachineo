package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 零依赖 RFC 8259 JSON 解码器（护栏 3）：
 * android.jar 中的 org.json.* 与 android.util.JsonReader 在纯 JVM 下均为 Stub!，
 * 安卓真机与纯 JVM 契约测试统一共用本解析器。
 */
public final class MiniJson {
    private static final int MAX_DEPTH = 128;
    public static final int DEFAULT_MAX_INPUT_CHARS = 16 * 1024 * 1024;
    public static final int DEFAULT_MAX_NODES = 250_000;
    public static final int DEFAULT_MAX_STRING_CHARS = 8 * 1024 * 1024;
    private static final double MAX_EXACT_DOUBLE_INT = 9007199254740991.0; // 2^53 - 1

    private final String src;
    private final int len;
    private final int maxNodes;
    private final int maxStringChars;
    private int pos;
    private int nodeCount;
    private int stringChars;

    private MiniJson(String src, int maxNodes, int maxStringChars) {
        this.src = src;
        this.len = src.length();
        this.maxNodes = maxNodes > 0 ? maxNodes : DEFAULT_MAX_NODES;
        this.maxStringChars = maxStringChars > 0 ? maxStringChars : DEFAULT_MAX_STRING_CHARS;
    }

    public static Object parse(String json) {
        return parse(json, DEFAULT_MAX_INPUT_CHARS, DEFAULT_MAX_NODES, DEFAULT_MAX_STRING_CHARS);
    }

    public static Object parse(String json, int maxInputChars, int maxNodes, int maxStringChars) {
        if (json == null) throw new IllegalArgumentException("JSON input is null");
        int inputCap = maxInputChars > 0 ? maxInputChars : DEFAULT_MAX_INPUT_CHARS;
        if (json.length() > inputCap) {
            throw new IllegalArgumentException("JSON input exceeds budget (" + inputCap + " chars)");
        }
        MiniJson p = new MiniJson(json, maxNodes, maxStringChars);
        p.skipWs();
        Object v = p.readValue(0);
        p.skipWs();
        if (p.pos != p.len) {
            throw new IllegalArgumentException("Trailing JSON content at offset " + p.pos);
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObj(Object v) {
        return v instanceof Map<?, ?> ? (Map<String, Object>) v : Collections.emptyMap();
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asArr(Object v) {
        return v instanceof List<?> ? (List<Object>) v : Collections.emptyList();
    }

    public static String str(Map<String, Object> m, String key, String def) {
        Object v = m == null ? null : m.get(key);
        return v instanceof String ? (String) v : def;
    }

    /** 严格精确整数读取：拒绝非有限、带小数、超 64 位或失去整数精度的数值（B6-13）。 */
    public static Long exactLong(Map<String, Object> m, String key) {
        Object v = m == null ? null : m.get(key);
        if (v instanceof Long l) return l;
        if (v instanceof Integer i) return i.longValue();
        if (v instanceof Short s) return s.longValue();
        if (v instanceof Byte b) return b.longValue();
        if (v instanceof Double d) {
            if (!Double.isFinite(d) || Math.rint(d) != d) return null;
            if (d < -MAX_EXACT_DOUBLE_INT || d > MAX_EXACT_DOUBLE_INT) return null;
            return (long) d.doubleValue();
        }
        return null;
    }

    /** 严格 32 位精确整数读取：拒绝回绕溢出与截断（B6-13）。 */
    public static Integer exactInt(Map<String, Object> m, String key) {
        Long l = exactLong(m, key);
        if (l == null || l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) return null;
        return l.intValue();
    }

    public static long numLong(Map<String, Object> m, String key, long def) {
        Long l = exactLong(m, key);
        return l != null ? l : def;
    }

    /** 毫秒时间戳读取：允许非负浮点毫秒（如 Node fs.statSync.mtimeMs）向下取整，仍拒绝负数、非有限与超 2^53-1 溢出。 */
    public static long numTimestampMs(Map<String, Object> m, String key, long def) {
        Object v = m == null ? null : m.get(key);
        if (v instanceof Long l) return l >= 0L ? l : def;
        if (v instanceof Integer i) return i >= 0 ? i.longValue() : def;
        if (v instanceof Short s) return s >= 0 ? s.longValue() : def;
        if (v instanceof Byte b) return b >= 0 ? b.longValue() : def;
        if (v instanceof Double d) {
            if (!Double.isFinite(d) || d < 0.0 || d > MAX_EXACT_DOUBLE_INT) return def;
            return (long) Math.floor(d);
        }
        return def;
    }

    public static int numInt(Map<String, Object> m, String key, int def) {
        Integer i = exactInt(m, key);
        return i != null ? i : def;
    }

    public static boolean bool(Map<String, Object> m, String key, boolean def) {
        Object v = m == null ? null : m.get(key);
        return v instanceof Boolean ? (Boolean) v : def;
    }

    private Object readValue(int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("JSON nesting exceeds " + MAX_DEPTH);
        if (++nodeCount > maxNodes) throw new IllegalArgumentException("JSON node budget exceeds " + maxNodes);
        skipWs();
        if (pos >= len) throw new IllegalArgumentException("Unexpected end of JSON");
        char c = src.charAt(pos);
        return switch (c) {
            case '{' -> readObject(depth + 1);
            case '[' -> readArray(depth + 1);
            case '"' -> readString();
            case 't' -> readLiteral("true", Boolean.TRUE);
            case 'f' -> readLiteral("false", Boolean.FALSE);
            case 'n' -> readLiteral("null", null);
            default -> {
                if (c == '-' || (c >= '0' && c <= '9')) yield readNumber();
                throw new IllegalArgumentException("Unexpected char '" + c + "' at offset " + pos);
            }
        };
    }

    private Map<String, Object> readObject(int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("JSON nesting exceeds " + MAX_DEPTH);
        pos++; // '{'
        Map<String, Object> map = new LinkedHashMap<>();
        skipWs();
        if (pos < len && src.charAt(pos) == '}') {
            pos++;
            return map;
        }
        while (true) {
            skipWs();
            if (pos >= len || src.charAt(pos) != '"') {
                throw new IllegalArgumentException("Expected object key string at offset " + pos);
            }
            String key = readString();
            skipWs();
            if (pos >= len || src.charAt(pos) != ':') {
                throw new IllegalArgumentException("Expected ':' at offset " + pos);
            }
            pos++;
            map.put(key, readValue(depth));
            skipWs();
            if (pos >= len) throw new IllegalArgumentException("Unterminated JSON object");
            char next = src.charAt(pos++);
            if (next == '}') return map;
            if (next != ',') throw new IllegalArgumentException("Expected ',' or '}' at offset " + (pos - 1));
        }
    }

    private List<Object> readArray(int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("JSON nesting exceeds " + MAX_DEPTH);
        pos++; // '['
        List<Object> list = new ArrayList<>();
        skipWs();
        if (pos < len && src.charAt(pos) == ']') {
            pos++;
            return list;
        }
        while (true) {
            list.add(readValue(depth));
            skipWs();
            if (pos >= len) throw new IllegalArgumentException("Unterminated JSON array");
            char next = src.charAt(pos++);
            if (next == ']') return list;
            if (next != ',') throw new IllegalArgumentException("Expected ',' or ']' at offset " + (pos - 1));
        }
    }

    private String readString() {
        pos++; // '"'
        StringBuilder sb = new StringBuilder();
        while (pos < len) {
            char c = src.charAt(pos++);
            if (c == '"') return sb.toString();
            if (c < 0x20) throw new IllegalArgumentException("Unescaped control char at offset " + (pos - 1));
            if (++stringChars > maxStringChars) {
                throw new IllegalArgumentException("JSON string budget exceeds " + maxStringChars);
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (pos >= len) throw new IllegalArgumentException("Unterminated string escape");
            char esc = src.charAt(pos++);
            switch (esc) {
                case '"', '\\', '/' -> sb.append(esc);
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> sb.append(readHex4());
                default -> throw new IllegalArgumentException("Invalid escape \\" + esc + " at offset " + (pos - 1));
            }
        }
        throw new IllegalArgumentException("Unterminated JSON string");
    }

    private char readHex4() {
        if (pos + 4 > len) throw new IllegalArgumentException("Incomplete \\u escape at offset " + pos);
        int v = 0;
        for (int i = 0; i < 4; i++) {
            char c = src.charAt(pos++);
            int d;
            if (c >= '0' && c <= '9') d = c - '0';
            else if (c >= 'a' && c <= 'f') d = 10 + (c - 'a');
            else if (c >= 'A' && c <= 'F') d = 10 + (c - 'A');
            else throw new IllegalArgumentException("Invalid hex digit in \\u escape at offset " + (pos - 1));
            v = (v << 4) | d;
        }
        return (char) v;
    }

    private Number readNumber() {
        int start = pos;
        if (src.charAt(pos) == '-') pos++;
        if (pos >= len) throw new IllegalArgumentException("Invalid number at offset " + start);
        char first = src.charAt(pos);
        if (first == '0') {
            pos++;
        } else if (first >= '1' && first <= '9') {
            while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
        } else {
            throw new IllegalArgumentException("Invalid number digit at offset " + pos);
        }
        boolean isFloat = false;
        if (pos < len && src.charAt(pos) == '.') {
            isFloat = true;
            pos++;
            int fracStart = pos;
            while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
            if (pos == fracStart) throw new IllegalArgumentException("Missing fraction digits at offset " + pos);
        }
        if (pos < len && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
            isFloat = true;
            pos++;
            if (pos < len && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) pos++;
            int expStart = pos;
            while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
            if (pos == expStart) throw new IllegalArgumentException("Missing exponent digits at offset " + pos);
        }
        String raw = src.substring(start, pos);
        if (!isFloat) {
            try {
                return Long.valueOf(raw);
            } catch (NumberFormatException overflow) {
                // 超出 long 范围按 double 回退（符合 RFC 8259）
                return Double.valueOf(raw);
            }
        }
        return Double.valueOf(raw);
    }

    private Object readLiteral(String lit, Object val) {
        if (!src.startsWith(lit, pos)) {
            throw new IllegalArgumentException("Expected " + lit + " at offset " + pos);
        }
        pos += lit.length();
        return val;
    }

    private void skipWs() {
        while (pos < len) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
            else break;
        }
    }
}
