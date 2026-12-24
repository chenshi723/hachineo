package ha.chi.neo.ui.model;

/**
 * 轻量单遍顶层 JSON 扫描器（零异常热路径）：
 * 一次遍历同时提取最高优先级的文件路径与起始行号，兼容完整 JSON 与流式截断 JSON，
 * 屏蔽嵌套对象、数组与字符串字面量内的同名干扰键。
 */
final class ToolInputJsonScanner {
    private static final int MAX_TRACKED_KEY_RAW_LEN = 80;

    private ToolInputJsonScanner() {}

    static ToolEntry.InputLoc extract(String raw, String[] pathKeys, String[] startLineKeys) {
        if (raw == null || raw.isEmpty()) return ToolEntry.InputLoc.EMPTY;
        int n = raw.length(), i = skipWs(raw, 0);
        if (i >= n || raw.charAt(i) != '{') return ToolEntry.InputLoc.EMPTY;
        i++;
        String[] paths = null;
        int[] lines = null;
        while (i < n) {
            i = skipWs(raw, i);
            if (i >= n) break;
            char c = raw.charAt(i);
            if (c == '}') break;
            if (c == ',') { i++; continue; }
            if (c != '"') break;
            int keyEnd = scanJsonStringEnd(raw, i + 1);
            if (keyEnd < 0) break;
            int pathSlot = -1, lineSlot = -1;
            if (keyEnd - (i + 1) <= MAX_TRACKED_KEY_RAW_LEN) {
                String key = decodeJsonString(raw, i + 1, keyEnd);
                pathSlot = indexOfKey(pathKeys, key);
                if (pathSlot < 0) lineSlot = indexOfKey(startLineKeys, key);
            }
            i = skipWs(raw, keyEnd + 1);
            if (i >= n || raw.charAt(i) != ':') break;
            i = skipWs(raw, i + 1);
            if (i >= n) break;
            char vc = raw.charAt(i);
            if (pathSlot >= 0 && vc == '"') {
                int valEnd = scanJsonStringEnd(raw, i + 1);
                if (valEnd < 0) break;
                String val = decodeJsonString(raw, i + 1, valEnd).trim();
                if (paths == null) paths = new String[pathKeys.length];
                paths[pathSlot] = val;
                i = valEnd + 1;
            } else if (lineSlot >= 0 && (vc == '-' || (vc >= '0' && vc <= '9'))) {
                int numEnd = scanJsonNumberEnd(raw, i);
                int parsed = parsePositiveExactInt(raw, i, numEnd);
                if (lines == null && parsed > 0) lines = new int[startLineKeys.length];
                if (lines != null) lines[lineSlot] = parsed;
                i = numEnd;
            } else {
                if (pathSlot >= 0 && paths != null) paths[pathSlot] = "";
                if (lineSlot >= 0 && lines != null) lines[lineSlot] = 0;
                i = skipJsonValue(raw, i);
                if (i < 0) break;
            }
            i = skipWs(raw, i);
            if (i >= n) break;
            if (raw.charAt(i) == ',') i++;
            else break;
        }
        String bestPath = firstNonEmpty(paths);
        int bestLine = firstPositive(lines);
        return (bestPath.isEmpty() && bestLine == 0)
            ? ToolEntry.InputLoc.EMPTY
            : new ToolEntry.InputLoc(bestPath, bestLine);
    }

    private static String firstNonEmpty(String[] values) {
        if (values == null) return "";
        for (String v : values) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    private static int firstPositive(int[] values) {
        if (values == null) return 0;
        for (int v : values) {
            if (v > 0) return v;
        }
        return 0;
    }

    private static int indexOfKey(String[] keys, String key) {
        if (key == null || key.isEmpty()) return -1;
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].equals(key)) return i;
        }
        return -1;
    }

    private static int skipJsonValue(String s, int i) {
        int n = s.length();
        if (i >= n) return -1;
        char c = s.charAt(i);
        if (c == '"') {
            int end = scanJsonStringEnd(s, i + 1);
            return end < 0 ? -1 : end + 1;
        }
        if (c == '{' || c == '[') {
            int depth = 1;
            i++;
            while (i < n && depth > 0) {
                char ch = s.charAt(i);
                if (ch == '"') {
                    int end = scanJsonStringEnd(s, i + 1);
                    if (end < 0) return -1;
                    i = end + 1;
                } else if (ch == '{' || ch == '[') {
                    depth++;
                    i++;
                } else if (ch == '}' || ch == ']') {
                    depth--;
                    i++;
                } else {
                    i++;
                }
            }
            return depth == 0 ? i : -1;
        }
        return scanJsonNumberEnd(s, i);
    }

    private static int scanJsonNumberEnd(String s, int i) {
        int n = s.length();
        while (i < n) {
            char ch = s.charAt(i);
            if (ch == ',' || ch == '}' || ch == ']' || ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') break;
            i++;
        }
        return i;
    }

    private static int parsePositiveExactInt(String s, int start, int end) {
        if (end <= start || s.charAt(start) == '-') return 0;
        boolean hasFloatOrExp = false;
        for (int k = start; k < end; k++) {
            char ch = s.charAt(k);
            if (ch >= '0' && ch <= '9') continue;
            if (ch == '.' || ch == 'e' || ch == 'E' || ch == '+' || ch == '-') {
                hasFloatOrExp = true;
                continue;
            }
            return 0;
        }
        if (!hasFloatOrExp) {
            if (end - start > 10) return 0;
            long val = 0L;
            for (int k = start; k < end; k++) val = val * 10L + (s.charAt(k) - '0');
            return (val > 0L && val <= Integer.MAX_VALUE) ? (int) val : 0;
        }
        try {
            double d = Double.parseDouble(s.substring(start, end));
            if (Double.isFinite(d) && Math.rint(d) == d && d > 0.0 && d <= Integer.MAX_VALUE) {
                return (int) d;
            }
        } catch (NumberFormatException ignored) { /* 畸形科学计数或小数安全回退 0 */ }
        return 0;
    }

    private static int scanJsonStringEnd(String s, int i) {
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '"') return i;
            if (c == '\\') i += 2;
            else i++;
        }
        return -1;
    }

    private static int skipWs(String s, int i) {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') break;
            i++;
        }
        return i;
    }

    private static String decodeJsonString(String s, int start, int end) {
        int escPos = s.indexOf('\\', start);
        if (escPos < 0 || escPos >= end) return s.substring(start, end);
        StringBuilder sb = new StringBuilder(end - start);
        int i = start;
        while (i < end) {
            char c = s.charAt(i++);
            if (c == '\\' && i < end) {
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 <= end) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) { return ""; }
                        } else return "";
                    }
                    default -> sb.append(esc);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
