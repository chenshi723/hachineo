package ha.chi.neo.ui.model;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯 JVM 原生文件查看器/编辑器数据模型、编码嗅探、CRLF/BOM 保真编解码、
 * Git Hunk 槽标解析与草稿 JSON 编解码器（零 android.* / androidx.* / org.json.* 依赖）。
 */
public final class ViewerModels {
    public static final long MAX_VIEW_BYTES = 16L << 20;
    public static final int BINARY_SNIFF_BYTES = 64 * 1024;
    public static final int GUTTER_MAX_BYTES = 2 * 1024 * 1024;
    public static final int GUTTER_MAX_LINES = 20_000;

    private static final Pattern HUNK_HEADER = Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*");
    private static final Set<String> MD_EXT = Set.of(".md", ".markdown", ".mdx");
    private static final Set<String> HTML_EXT = Set.of(".html", ".htm");
    private static final Set<String> IMAGE_EXT = Set.of(".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".avif", ".ico", ".heic", ".heif");
    private static final Set<String> VIDEO_EXT = Set.of(".mp4", ".webm", ".mkv", ".mov", ".3gp", ".avi");
    private static final Set<String> AUDIO_EXT = Set.of(".mp3", ".wav", ".ogg", ".m4a", ".flac", ".opus", ".aac");
    private static final Set<String> OFFICE_EXT = Set.of(
        ".docx", ".docm", ".dotx", ".xlsx", ".xlsm", ".xlsb", ".xls", ".ods", ".pptx", ".ppt", ".ppsx", ".pps",
        ".potx", ".odp", ".doc", ".dot", ".odt", ".rtf", ".wps", ".dps", ".et", ".key", ".pages", ".numbers"
    );
    private static final Set<String> ARCHIVE_EXT = Set.of(
        ".zip", ".7z", ".rar", ".tar", ".gz", ".tgz", ".bz2", ".tbz", ".tbz2", ".xz", ".txz", ".zst", ".tzst",
        ".lzma", ".lz", ".lz4", ".cab", ".iso", ".jar", ".apks", ".xapk", ".aab", ".epub", ".cbz", ".cbr",
        ".cpio", ".rpm", ".deb", ".arj", ".lzh", ".wim", ".dmg", ".z", ".001", ".whl", ".zipx"
    );
    private static final Set<String> TEXT_EXT = Set.of(
        ".txt", ".log", ".csv", ".json", ".yaml", ".yml", ".xml", ".js", ".mjs", ".css", ".c", ".h", ".cpp",
        ".py", ".sh", ".java", ".kt", ".rs", ".go", ".ts", ".sql", ".toml", ".ini", ".conf", ".cfg",
        ".properties", ".gradle", ".kts", ".tsx", ".jsx", ".cjs", ".vue", ".svelte", ".scss", ".less", ".hpp",
        ".cc", ".cxx", ".rb", ".php", ".lua", ".pl", ".swift", ".dart", ".cs", ".zig", ".r", ".tex", ".typ",
        ".gd", ".tscn", ".tres", ".diff", ".patch", ".bash", ".zsh", ".fish", ".bat", ".ps1", ".rst", ".org",
        ".tsv", ".jsonl", ".svg"
    );
    private static final Set<String> KNOWN_BIN_EXT = Set.of(
        ".apk", ".apks", ".aab", ".xapk", ".zip", ".jar", ".aar", ".dex", ".class", ".so", ".o", ".a", ".ko",
        ".exe", ".dll", ".bin", ".img", ".iso", ".gz", ".tgz", ".xz", ".zst", ".bz2", ".7z", ".rar", ".tar",
        ".deb", ".rpm", ".db", ".sqlite", ".sqlite3", ".wasm", ".ttf", ".otf", ".woff", ".woff2", ".mp3", ".mp4",
        ".m4a", ".aac", ".flac", ".opus", ".ogg", ".wav", ".webm", ".mkv", ".mov", ".avi", ".png", ".jpg",
        ".jpeg", ".gif", ".webp", ".bmp", ".avif", ".ico", ".heic", ".heif"
    );

    public enum FileKind { MARKDOWN, TEXT, IMAGE, AUDIO, VIDEO, HTML, APK, PDF, OFFICE, ARCHIVE, BINARY, TOO_LARGE }

    public record DecodedText(
        String text, String encodingLabel, boolean hasUtf8Bom, boolean pureCrlf,
        boolean readonly, String readonlyReason, boolean binary
    ) {
        public DecodedText { text = nn(text); encodingLabel = nn(encodingLabel); readonlyReason = nn(readonlyReason); }
    }

    public record GitHunkMark(int startLine, int endLine, Kind kind, List<String> deletedLines) {
        public enum Kind { ADDED, MODIFIED, DELETED }
        public GitHunkMark {
            kind = kind == null ? Kind.MODIFIED : kind;
            deletedLines = deletedLines == null || deletedLines.isEmpty() ? List.of() : List.copyOf(deletedLines);
        }
        public boolean coversLine(int line1Based) { return line1Based >= startLine && line1Based <= endLine; }
    }

    public record DraftPayload(String text, long baseMtime, long savedAt) {
        public DraftPayload { text = nn(text); }
        public String toJson() {
            Map<String, Object> m = new LinkedHashMap<>(4);
            m.put("at", savedAt);
            m.put("baseMtime", baseMtime);
            m.put("text", text);
            return JsonWriter.stringify(m);
        }
        public static DraftPayload fromJson(String json) {
            if (json == null || json.isEmpty()) return null;
            try {
                Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
                if (!(m.get("text") instanceof String s)) return null;
                long baseMtime = MiniJson.numTimestampMs(m, "baseMtime", 0L);
                long savedAt = MiniJson.numTimestampMs(m, "at", MiniJson.numTimestampMs(m, "savedAt", 0L));
                return new DraftPayload(s, baseMtime, savedAt);
            } catch (RuntimeException ignored) {
                /* 损坏的旧草稿 JSON 安全忽略 */
                return null;
            }
        }
    }

    public record SaveOutcome(boolean ok, long newMtime, String conflictKind, String error) {
        public SaveOutcome { conflictKind = nn(conflictKind); error = nn(error); }
        public boolean isConflict() { return !conflictKind.isEmpty(); }
        public boolean isGone() { return "gone".equals(conflictKind); }
        public boolean isChanged() { return "changed".equals(conflictKind); }
    }

    private ViewerModels() {}

    /** 按原始路径（绝不 trim 末尾空格）提取小写扩展名（含点号）。 */
    public static String extensionOf(String path) {
        if (path == null || path.isEmpty()) return "";
        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(dot).toLowerCase(Locale.ROOT) : "";
    }

    public static String basenameOf(String path) {
        if (path == null || path.isEmpty()) return "";
        int slash = path.lastIndexOf('/');
        return slash >= 0 && slash + 1 < path.length() ? path.substring(slash + 1) : path;
    }

    public static boolean isMarkdownPath(String path) { return MD_EXT.contains(extensionOf(path)); }
    public static boolean isHtmlPath(String path) { return HTML_EXT.contains(extensionOf(path)); }
    public static boolean isKnownBinaryExtension(String path) { return KNOWN_BIN_EXT.contains(extensionOf(path)); }
    public static boolean canOpenAsTextFallback(String path, long size) {
        return size >= 0L && size <= MAX_VIEW_BYTES && !isKnownBinaryExtension(path);
    }
    public static FileKind classify(String path, String mime, long size) { return classify(path, mime, "", size); }

    /** 对齐 gateway/gw/http.mjs 与 16-viewer-git.js 的文件类型分流（保留路径原样，绝不 trim）。 */
    public static FileKind classify(String path, String mime, String serverKind, long size) {
        String ext = extensionOf(path);
        String sk = serverKind == null ? "" : serverKind.toLowerCase(Locale.ROOT);
        String mt = normalizeMime(mime);
        FileKind base;
        if (MD_EXT.contains(ext)) base = FileKind.MARKDOWN;
        else if (HTML_EXT.contains(ext)) base = FileKind.HTML;
        else if (".apk".equals(ext) || "application/vnd.android.package-archive".equals(mt)) base = FileKind.APK;
        else if (".pdf".equals(ext) || "pdf".equals(sk) || "application/pdf".equals(mt)) base = FileKind.PDF;
        else if (IMAGE_EXT.contains(ext) || "image".equals(sk)) base = FileKind.IMAGE;
        else if (VIDEO_EXT.contains(ext) || "video".equals(sk) || mt.startsWith("video/")) base = FileKind.VIDEO;
        else if (AUDIO_EXT.contains(ext) || "audio".equals(sk) || mt.startsWith("audio/")) base = FileKind.AUDIO;
        else if (OFFICE_EXT.contains(ext) || "docx".equals(sk) || "sheet".equals(sk) || "office".equals(sk)) base = FileKind.OFFICE;
        else if (ARCHIVE_EXT.contains(ext) || "archive".equals(sk)) base = FileKind.ARCHIVE;
        else if (TEXT_EXT.contains(ext) || "text".equals(sk) || isTextMime(mt)) base = FileKind.TEXT;
        else if (mt.startsWith("image/")) base = FileKind.IMAGE;
        else base = FileKind.BINARY;
        if (size > MAX_VIEW_BYTES && (base == FileKind.TEXT || base == FileKind.MARKDOWN || base == FileKind.HTML)) {
            return FileKind.TOO_LARGE;
        }
        return base;
    }

    /** 64 KiB 二进制嗅探（对齐 16-viewer-git.js:818 vwLooksBinary）：UTF-16 BOM 放行，NUL 或控制字符 > 10% 判二进制。 */
    public static boolean looksBinary(byte[] raw) {
        if (raw == null || raw.length == 0 || hasUtf16LeBom(raw) || hasUtf16BeBom(raw)) return false;
        int n = Math.min(raw.length, BINARY_SNIFF_BYTES), ctl = 0;
        for (int i = 0; i < n; i++) {
            int c = raw[i] & 0xFF;
            if (c == 0) return true;
            if (c < 9 || (c > 13 && c < 32)) ctl++;
        }
        return n > 0 && ctl * 10 > n;
    }

    /** 编码嗅探与安全解码（UTF-16LE/BE 只读、64KiB 二进制拦截、UTF-8 BOM 剥离、严格 UTF-8、GB18030/GBK/ISO-8859-1 只读回退）。 */
    public static DecodedText decodeBytes(byte[] raw) {
        byte[] b = raw == null ? new byte[0] : raw;
        if (hasUtf16LeBom(b)) return finishDecoded(new String(b, 2, b.length - 2, StandardCharsets.UTF_16LE), "UTF-16LE", false, true, "UTF-16LE");
        if (hasUtf16BeBom(b)) return finishDecoded(new String(b, 2, b.length - 2, StandardCharsets.UTF_16BE), "UTF-16BE", false, true, "UTF-16BE");
        if (looksBinary(b)) return new DecodedText("", "", false, false, true, "binary", true);
        boolean hasBom = b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF;
        int off = hasBom ? 3 : 0;
        try {
            return finishDecoded(decodeStrict(b, off, b.length - off, StandardCharsets.UTF_8), "UTF-8", hasBom, false, "");
        } catch (CharacterCodingException ignored) {
            /* 非严格 UTF-8：依次尝试 GB18030 -> GBK -> ISO-8859-1 并锁定只读 */
        }
        for (String name : new String[] { "GB18030", "GBK" }) {
            try {
                return finishDecoded(decodeStrict(b, 0, b.length, Charset.forName(name)), name, false, true, name);
            } catch (UnsupportedCharsetException | CharacterCodingException ignored) {
                /* 当前字符集不可用或存在非法字节，继续回退 */
            }
        }
        return finishDecoded(new String(b, StandardCharsets.ISO_8859_1), "ISO-8859-1", false, true, "ISO-8859-1");
    }

    /** 按原文 CRLF 与 UTF-8 BOM 保真编码为落盘字节数组。 */
    public static byte[] encodeForSave(String text, boolean hasUtf8Bom, boolean pureCrlf) {
        String s = text == null ? "" : text;
        if (pureCrlf) s = toCrlf(s);
        byte[] body = s.getBytes(StandardCharsets.UTF_8);
        if (!hasUtf8Bom) return body;
        byte[] out = new byte[body.length + 3];
        out[0] = (byte) 0xEF; out[1] = (byte) 0xBB; out[2] = (byte) 0xBF;
        System.arraycopy(body, 0, out, 3, body.length);
        return out;
    }

    /** 解析统一 Diff 为行号槽 Git 改动标记（对齐 16-viewer-git.js:1014 gutMarks，仅在 hunk 内识别 +/-/空格）。 */
    public static List<GitHunkMark> parseGitDiffHunks(String unifiedDiff) {
        if (unifiedDiff == null || unifiedDiff.isEmpty()) return List.of();
        List<GitHunkMark> out = new ArrayList<>();
        List<String> dels = new ArrayList<>();
        int addStart = -1, addEnd = -1, curLine = 0;
        boolean inHunk = false;
        for (String raw : unifiedDiff.split("\n", -1)) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.startsWith("diff --git ") || line.startsWith("diff --cc ") || line.startsWith("diff --combined ")) {
                flushHunk(out, dels, addStart, addEnd, curLine);
                dels.clear(); addStart = -1; addEnd = -1; inHunk = false; continue;
            }
            Matcher m = HUNK_HEADER.matcher(line);
            if (m.matches()) {
                flushHunk(out, dels, addStart, addEnd, curLine);
                dels.clear(); addStart = -1; addEnd = -1; curLine = parseSafeInt(m.group(1), 1); inHunk = true; continue;
            }
            if (!inHunk || line.isEmpty() || line.charAt(0) == '\\') continue;
            char ch = line.charAt(0);
            if (ch == '-') {
                if (addStart >= 0) { flushHunk(out, dels, addStart, addEnd, curLine); dels.clear(); addStart = -1; addEnd = -1; }
                dels.add(line.substring(1));
            } else if (ch == '+') {
                if (addStart < 0) addStart = curLine;
                addEnd = curLine++;
            } else if (ch == ' ') {
                flushHunk(out, dels, addStart, addEnd, curLine);
                dels.clear(); addStart = -1; addEnd = -1; curLine++;
            }
        }
        flushHunk(out, dels, addStart, addEnd, curLine);
        return out.isEmpty() ? List.of() : List.copyOf(out);
    }

    private static void flushHunk(List<GitHunkMark> out, List<String> dels, int addStart, int addEnd, int curLine) {
        if (addStart >= 0) {
            out.add(new GitHunkMark(addStart, addEnd, dels.isEmpty() ? GitHunkMark.Kind.ADDED : GitHunkMark.Kind.MODIFIED, dels));
        } else if (!dels.isEmpty()) {
            int anchor = Math.max(1, curLine);
            out.add(new GitHunkMark(anchor, anchor, GitHunkMark.Kind.DELETED, dels));
        }
    }

    private static DecodedText finishDecoded(String rawText, String enc, boolean bom, boolean ro, String reason) {
        int lf = 0, crlf = 0;
        for (int i = 0, n = rawText.length(); i < n; i++) {
            if (rawText.charAt(i) == '\n') { lf++; if (i > 0 && rawText.charAt(i - 1) == '\r') crlf++; }
        }
        boolean pureCrlf = lf > 0 && crlf == lf;
        return new DecodedText(crlf > 0 ? rawText.replace("\r\n", "\n") : rawText, enc, bom, pureCrlf, ro, reason, false);
    }

    private static String toCrlf(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 32);
        for (int i = 0, n = s.length(); i < n; i++) {
            char c = s.charAt(i);
            if (c == '\r') { if (i + 1 < n && s.charAt(i + 1) == '\n') continue; sb.append('\r'); }
            else if (c == '\n') sb.append("\r\n");
            else sb.append(c);
        }
        return sb.toString();
    }

    private static String decodeStrict(byte[] b, int off, int len, Charset cs) throws CharacterCodingException {
        return cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b, off, len)).toString();
    }

    private static boolean hasUtf16LeBom(byte[] b) { return b.length >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE; }
    private static boolean hasUtf16BeBom(byte[] b) { return b.length >= 2 && (b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF; }

    private static String normalizeMime(String mime) {
        if (mime == null || mime.isEmpty()) return "";
        int semi = mime.indexOf(';');
        return (semi >= 0 ? mime.substring(0, semi) : mime).trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isTextMime(String mt) {
        return mt.startsWith("text/") || "application/json".equals(mt) || "application/xml".equals(mt)
            || "application/javascript".equals(mt) || "application/x-javascript".equals(mt)
            || "application/yaml".equals(mt) || "application/toml".equals(mt);
    }

    private static int parseSafeInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { /* 忽略异常行号 */ return def; }
    }

    private static String nn(String s) { return s == null ? "" : s; }
}
