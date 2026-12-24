package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 纯 JVM 输入框文本与附件引用算法（@ 路径转义、大附件降级引用、/ 与 @ 光标词法检测替换）。
 */
public final class ComposerTextUtil {
    private ComposerTextUtil() {}

    /** 按 05-composer.js 同一口径转义 @ 路径引用（含空白/引号/反斜杠自动加引号）。 */
    public static String formatAtPath(String path) {
        String p = UiBlock.safe(path);
        boolean needQuote = false;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (Character.isWhitespace(c) || c == '"' || c == '\\') {
                needQuote = true;
                break;
            }
        }
        if (!needQuote) return "@" + p;
        StringBuilder sb = new StringBuilder(p.length() + 8);
        sb.append("@\"");
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c == '\\') sb.append("\\\\");
            else if (c == '"') sb.append("\\\"");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else sb.append(c);
        }
        sb.append('"');
        return sb.toString();
    }

    /** 构造发往网关的附件文本引用（>20MB 写大附件提示，不直接塞 @路径）。 */
    public static String formatAttachmentRef(ComposerModels.AttachmentItem a) {
        if (a == null || a.path().isEmpty()) return "";
        if (a.isBig()) {
            String sz = a.size() > 0 ? formatBytes(a.size()) : "?";
            return "[附件：" + a.path() + " · " + sz + "，文件较大没有直接读入，需要时按路径读取]";
        }
        return formatAtPath(a.path());
    }

    /** 拼接正文与附件引用（与 05-composer.js send() 一致，已手动写过的引用不重复追加）。 */
    public static String composeSendText(String typedRaw, List<ComposerModels.AttachmentItem> attachments) {
        String typed = typedRaw == null ? "" : typedRaw.trim();
        List<String> refs = new ArrayList<>();
        if (attachments != null) {
            for (ComposerModels.AttachmentItem a : attachments) {
                String ref = formatAttachmentRef(a);
                if (!ref.isEmpty() && !typed.contains(ref)) refs.add(ref);
            }
        }
        if (refs.isEmpty()) return typed;
        String joined = String.join(" ", refs);
        return typed.isEmpty() ? joined : (typed + "\n\n" + joined);
    }

    /** 检测光标前的 / 命令或 @ 文件补全词元（支持 @dir/sub 路径，忽略邮箱地址 user@example.com）。 */
    public static ComposerModels.CompletionMatch detectCompletionToken(String text, int caret) {
        if (text == null || text.isEmpty()) return null;
        int end = Math.max(0, Math.min(text.length(), caret));
        int ws = end - 1;
        while (ws >= 0 && !Character.isWhitespace(text.charAt(ws))) {
            ws--;
        }
        int tokStart = ws + 1;
        if (tokStart >= end) return null;

        if (text.charAt(tokStart) == '/') {
            String q = text.substring(tokStart + 1, end);
            for (int k = 0; k < q.length(); k++) {
                char c = q.charAt(k);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
                if (!ok) return null;
            }
            return new ComposerModels.CompletionMatch("cmd", tokStart, end, q);
        }

        int at = -1;
        for (int i = end - 1; i >= tokStart; i--) {
            if (text.charAt(i) == '@') {
                at = i;
                break;
            }
        }
        if (at >= 0) {
            if (at > 0 && isEmailLocalChar(text.charAt(at - 1))) return null;
            String q = text.substring(at + 1, end);
            return new ComposerModels.CompletionMatch("file", at, end, q);
        }
        return null;
    }

    public static ComposerModels.ReplaceResult replaceCompletionToken(
        String text,
        ComposerModels.CompletionMatch match,
        String replacement
    ) {
        String s = text == null ? "" : text;
        if (match == null) return new ComposerModels.ReplaceResult(s, s.length());
        int start = Math.max(0, Math.min(s.length(), match.tokenStart()));
        int end = Math.max(start, Math.min(s.length(), match.tokenEnd()));
        String rep = replacement == null ? "" : replacement;
        String next = s.substring(0, start) + rep + s.substring(end);
        return new ComposerModels.ReplaceResult(next, start + rep.length());
    }

    public static boolean isImagePath(String path) {
        if (path == null) return false;
        String lo = path.toLowerCase(Locale.ROOT);
        return lo.endsWith(".png") || lo.endsWith(".jpg") || lo.endsWith(".jpeg")
            || lo.endsWith(".gif") || lo.endsWith(".webp") || lo.endsWith(".bmp")
            || lo.endsWith(".ico") || lo.endsWith(".avif") || lo.endsWith(".heic") || lo.endsWith(".heif");
    }

    /** 剥离网关上传落盘附加的 14 位 UTC 时间戳前缀（YYYYMMDDHHmmss-），校验日历范围与有效残名，仅用于界面展示。 */
    public static String stripUploadStamp(String name) {
        if (name == null) return "";
        if (name.length() <= 15 || name.charAt(14) != '-' || name.charAt(0) != '2' || name.charAt(1) != '0') {
            return name;
        }
        for (int i = 2; i < 14; i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '9') return name;
        }
        int month = twoDigits(name, 4), day = twoDigits(name, 6);
        int hour = twoDigits(name, 8), min = twoDigits(name, 10), sec = twoDigits(name, 12);
        if (month < 1 || month > 12 || day < 1 || day > 31 || hour > 23 || min > 59 || sec > 59) return name;
        String rest = name.substring(15);
        String trimmed = rest.trim();
        if (trimmed.isEmpty() || ".".equals(trimmed) || "..".equals(trimmed) || trimmed.startsWith(".")) return name;
        return rest;
    }

    /** 附件展示名：仅当直接父目录为 uploads 时隐藏落盘时间戳前缀（兼容反斜杠与尾斜杠），其它路径保持原文件名。 */
    public static String displayAttachmentName(String path, String name) {
        String base = (name == null || name.isEmpty()) ? basename(path) : name;
        return isDirectUploadsChild(path) ? stripUploadStamp(base) : base;
    }

    public static String basename(String path) {
        if (path == null || path.isEmpty()) return "file";
        int end = path.length();
        while (end > 0 && isPathSep(path.charAt(end - 1))) end--;
        if (end == 0) return path;
        int sep = end - 1;
        while (sep >= 0 && !isPathSep(path.charAt(sep))) sep--;
        return path.substring(sep + 1, end);
    }

    private static boolean isDirectUploadsChild(String path) {
        if (path == null || path.isEmpty()) return false;
        int end = path.length();
        while (end > 0 && isPathSep(path.charAt(end - 1))) end--;
        if (end == 0) return false;
        int sep = end - 1;
        while (sep >= 0 && !isPathSep(path.charAt(sep))) sep--;
        if (sep < 0) return false;
        int pEnd = sep;
        while (pEnd > 0 && isPathSep(path.charAt(pEnd - 1))) pEnd--;
        int pStart = pEnd;
        while (pStart > 0 && !isPathSep(path.charAt(pStart - 1))) pStart--;
        return "uploads".equals(path.substring(pStart, pEnd));
    }

    private static boolean isPathSep(char c) {
        return c == '/' || c == '\\';
    }

    private static int twoDigits(String s, int offset) {
        return (s.charAt(offset) - '0') * 10 + (s.charAt(offset + 1) - '0');
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < (1024L << 10)) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < (1024L << 20)) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    private static boolean isEmailLocalChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
            || c == '.' || c == '_' || c == '%' || c == '+' || c == '-';
    }
}
