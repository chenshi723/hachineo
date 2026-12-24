package ha.chi.neo.ui.model;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** 纯 JVM 会话工作目录、路径规整与项目归属判定策略（无 Android / org.json 依赖）。 */
public final class WorkspaceDirPolicy {
    private WorkspaceDirPolicy() {}

    /** 统一规整存储路径：裁剪空白、去尾部斜线（保留根目录 "/"），并把 /sdcard 映射为 /storage/emulated/0。 */
    public static String normStoragePath(String path) {
        if (path == null) return "";
        String s = path.trim();
        if (s.isEmpty()) return "";
        while (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.equals("/sdcard")) return "/storage/emulated/0";
        if (s.startsWith("/sdcard/")) return "/storage/emulated/0" + s.substring(7);
        return s;
    }

    /** 判断 path 是否与 base 相同或位于 base 子目录下（正确处理根目录 "/"、尾斜线与同前缀兄弟目录）。 */
    public static boolean isSameOrChildPath(String path, String base) {
        String p = normStoragePath(path);
        String b = normStoragePath(base);
        if (p.isEmpty() || b.isEmpty()) return false;
        if (p.equals(b)) return true;
        if ("/".equals(b)) return p.startsWith("/");
        return p.startsWith(b + "/");
    }

    /** 解析 /api/sessions/<sid>/move 路由中的会话 ID（自动去除 query 并按 UTF-8 百分号解码，保留字面 '+'）。 */
    public static String parseMovedSessionIdFromApiPath(String apiPath) {
        if (apiPath == null) return "";
        int q = apiPath.indexOf('?');
        String clean = q >= 0 ? apiPath.substring(0, q) : apiPath;
        final String prefix = "/api/sessions/";
        final String suffix = "/move";
        if (!clean.startsWith(prefix) || !clean.endsWith(suffix)) return "";
        if (clean.length() <= prefix.length() + suffix.length()) return "";
        String raw = clean.substring(prefix.length(), clean.length() - suffix.length());
        if (raw.isEmpty() || raw.indexOf('/') >= 0) return "";
        return percentDecodeUtf8(raw);
    }

    /** 判断 /api/projects/... API 路径是否包含精确查询参数 withDir=1。 */
    public static boolean isProjectDeleteWithDirApi(String apiPath) {
        if (apiPath == null || !apiPath.startsWith("/api/projects")) return false;
        return "1".equals(queryParamRaw(apiPath, "withDir"));
    }

    /** 提取 /api/projects/...?...&withDir=1&path=... 中被删除的目录路径（未带 withDir=1 时返回空串）。 */
    public static String parseDeletedProjectDirFromApiPath(String apiPath) {
        if (!isProjectDeleteWithDirApi(apiPath)) return "";
        String raw = queryParamRaw(apiPath, "path");
        return raw.isEmpty() ? "" : percentDecodeUtf8(raw);
    }

    private static String queryParamRaw(String apiPath, String key) {
        int q = apiPath.indexOf('?');
        if (q < 0 || q + 1 >= apiPath.length()) return "";
        String query = apiPath.substring(q + 1);
        int start = 0;
        while (start <= query.length()) {
            int amp = query.indexOf('&', start);
            String pair = amp < 0 ? query.substring(start) : query.substring(start, amp);
            int eq = pair.indexOf('=');
            if (eq > 0 && key.equals(pair.substring(0, eq))) {
                return pair.substring(eq + 1);
            }
            if (amp < 0) break;
            start = amp + 1;
        }
        return "";
    }

    private static String percentDecodeUtf8(String raw) {
        if (raw == null || raw.indexOf('%') < 0) return raw == null ? "" : raw;
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length());
        int n = raw.length();
        for (int i = 0; i < n; i++) {
            char c = raw.charAt(i);
            if (c == '%') {
                if (i + 2 >= n) return raw;
                int hi = hexDigit(raw.charAt(i + 1));
                int lo = hexDigit(raw.charAt(i + 2));
                if (hi < 0 || lo < 0) return raw;
                out.write((hi << 4) | lo);
                i += 2;
            } else if (c < 0x80) {
                out.write(c);
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        return -1;
    }

    /** 仅当移动目标是当前正在浏览的会话（或两者均为空白草稿新会话）时，才同步当前活动目录与文件树根。 */
    public static boolean shouldApplyMovedProjectToActive(String movedSid, String currentSid) {
        String moved = movedSid == null ? "" : movedSid;
        String cur = currentSid == null ? "" : currentSid;
        if (moved.isEmpty()) return cur.isEmpty();
        return moved.equals(cur);
    }

    /**
     * 决定 /api/sessions 返回的全局默认 workspace 是否可写入输入框补全目录。
     * 若当前会话自身已有有效工作目录（如项目 P）或新对话已绑定草稿项目，绝不用全局目录覆盖。
     */
    public static String resolveDetectedGlobalWorkspace(
        String currentSid,
        String effectiveSessionCwd,
        String draftProjectPath,
        String detectedGlobalWorkspace
    ) {
        String globalWs = detectedGlobalWorkspace == null ? "" : detectedGlobalWorkspace.trim();
        if (globalWs.isEmpty()) return "";
        String sid = currentSid == null ? "" : currentSid.trim();
        if (!sid.isEmpty()) {
            String eff = effectiveSessionCwd == null ? "" : effectiveSessionCwd.trim();
            return eff.isEmpty() ? globalWs : "";
        }
        String draft = draftProjectPath == null ? "" : draftProjectPath.trim();
        return draft.isEmpty() ? globalWs : "";
    }

    /** 活动会话受外部/WebView 再次移动使 ChatState.cwd 变成新目录时，清掉过期的 activeSessionOverride。 */
    public static boolean shouldClearCwdOverrideOnStoreUpdate(
        String currentSid,
        String prevStoreCwd,
        String nextStoreCwd,
        String overrideSid,
        String overrideCwd
    ) {
        if (currentSid == null || currentSid.isEmpty() || !currentSid.equals(overrideSid)) return false;
        if (nextStoreCwd == null || nextStoreCwd.isEmpty()) return false;
        if (nextStoreCwd.equals(overrideCwd)) return false;
        return prevStoreCwd != null && !prevStoreCwd.isEmpty() && !nextStoreCwd.equals(prevStoreCwd);
    }
}
