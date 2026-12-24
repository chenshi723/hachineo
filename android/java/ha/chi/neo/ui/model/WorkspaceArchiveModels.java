package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 纯 JVM 压缩包浏览、预览与打包/解压模型（对标 gateway/gw/archiver.mjs）。
 * 严禁引入 android.* / androidx.* / org.json.*。
 */
public final class WorkspaceArchiveModels {
    public static final List<String> DEFAULT_ENCODINGS = List.of(
        "auto", "utf-8", "gbk", "big5", "shift_jis", "euc-kr", "ibm866", "windows-1252", "cp437"
    );

    public static final List<FormatSpec> FORMATS = List.of(
        new FormatSpec("zip", "ZIP (.zip)", ".zip", true, false, true),
        new FormatSpec("tar.gz", "TAR.GZ (.tar.gz)", ".tar.gz", false, false, true),
        new FormatSpec("tar", "TAR (.tar)", ".tar", false, false, false),
        new FormatSpec("7z", "7-Zip (.7z)", ".7z", true, true, true),
        new FormatSpec("tar.bz2", "TAR.BZ2 (.tar.bz2)", ".tar.bz2", false, false, true),
        new FormatSpec("tar.xz", "TAR.XZ (.tar.xz)", ".tar.xz", false, false, true)
    );

    private static final Set<String> ARCHIVE_EXTS = Set.of(
        "zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz",
        "zst", "tzst", "lzma", "lz", "lz4", "cab", "iso", "jar", "apk", "apks",
        "xapk", "aab", "epub", "cbz", "cbr", "cpio", "rpm", "deb", "arj", "lzh",
        "wim", "dmg", "z", "001", "whl", "zipx"
    );

    public record ArchiveInfo(
        String path, String format, long size, boolean encrypted, boolean headerEncrypted,
        boolean wrongPassword, boolean needsEncoding, String detectedEncoding,
        List<String> encodings, String error
    ) {
        public ArchiveInfo {
            path = nn(path); format = nn(format); detectedEncoding = nn(detectedEncoding);
            encodings = encodings == null ? List.of() : List.copyOf(encodings); error = nn(error);
        }
        public ArchiveInfo withEncodings(List<String> encs) {
            return new ArchiveInfo(path, format, size, encrypted, headerEncrypted, wrongPassword,
                needsEncoding, detectedEncoding, encs == null ? List.of() : List.copyOf(encs), error);
        }
        public boolean ok() { return error.isEmpty() && !wrongPassword && !headerEncrypted; }
    }

    public record Entry(
        String path, String name, boolean dir, long size, long packedSize,
        long mtimeMs, boolean encrypted, boolean isNestedArchive
    ) {
        public Entry { path = nn(path); name = nn(name); }
    }

    public record EntryPage(
        String archivePath, String subDir, List<Entry> entries, boolean truncated,
        int totalCount, boolean wrongPassword, String error
    ) {
        public EntryPage {
            archivePath = nn(archivePath); subDir = nn(subDir);
            entries = entries == null ? List.of() : List.copyOf(entries); error = nn(error);
        }
        public boolean needsPassword() { return wrongPassword || "password_required".equals(error); }
    }

    public record PreviewResult(
        boolean ok, String name, String mime, String text, boolean binary,
        boolean truncated, boolean nestedArchive, String tempPath, String error
    ) {
        public PreviewResult {
            name = nn(name); mime = nn(mime); text = nn(text); tempPath = nn(tempPath); error = nn(error);
        }
        public boolean needsPassword() { return "wrong password".equals(error) || "password_required".equals(error); }
        public PreviewResult withText(String content, boolean partial) {
            return new PreviewResult(true, name, mime, content, false, partial, nestedArchive, tempPath, "");
        }
        public PreviewResult asBinary() {
            return new PreviewResult(true, name, mime, "", true, false, nestedArchive, tempPath, "");
        }
    }

    public record FormatSpec(
        String id, String label, String ext,
        boolean supportsPassword, boolean supportsEncryptNames, boolean supportsLevel
    ) {
        public FormatSpec { id = nn(id); label = nn(label); ext = nn(ext); }
    }

    public record CreateRequest(
        List<String> items, String dest, String format, int level, String password, boolean encryptNames
    ) {
        public CreateRequest {
            items = items == null ? List.of() : List.copyOf(items);
            dest = nn(dest); format = nn(format); password = nn(password);
        }
        public Map<String, Object> toPayload() {
            if (items.isEmpty()) throw new IllegalArgumentException("items is required");
            if (dest.trim().isEmpty()) throw new IllegalArgumentException("dest is required");
            FormatSpec spec = formatById(format);
            if (spec == null) throw new IllegalArgumentException("unsupported archive format: " + format);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("items", items);
            out.put("dest", dest.trim());
            out.put("format", spec.id());
            if (spec.supportsLevel()) out.put("level", Math.max(0, Math.min(9, level)));
            if (spec.supportsPassword() && !password.isEmpty()) {
                out.put("password", password);
                if (spec.supportsEncryptNames() && encryptNames) out.put("encryptNames", true);
            }
            return out;
        }
    }

    public record ExtractRequest(String path, String dest, List<String> items, String password, String encoding) {
        public ExtractRequest {
            path = nn(path); dest = nn(dest);
            items = items == null ? List.of() : List.copyOf(items);
            password = nn(password); encoding = nn(encoding);
        }
        public Map<String, Object> toPayload() {
            if (path.trim().isEmpty()) throw new IllegalArgumentException("archive path is required");
            if (dest.trim().isEmpty()) throw new IllegalArgumentException("extract dest is required");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("path", path.trim());
            out.put("dest", dest.trim());
            if (!items.isEmpty()) out.put("entries", items);
            if (!password.isEmpty()) out.put("password", password);
            out.put("enc", encoding.trim().isEmpty() ? "auto" : encoding.trim());
            return out;
        }
    }

    private WorkspaceArchiveModels() {}

    public static FormatSpec formatById(String id) {
        if (id == null) return null;
        String key = id.trim().toLowerCase(Locale.ROOT);
        for (FormatSpec f : FORMATS) if (f.id().equals(key)) return f;
        return null;
    }

    public static boolean isArchiveFileName(String name) {
        if (name == null || name.isEmpty()) return false;
        String base = baseName(name);
        int dot = base.lastIndexOf('.');
        if (dot <= 0 || dot >= base.length() - 1) return false;
        return ARCHIVE_EXTS.contains(base.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    public static ArchiveInfo parseInfo(String json, String fallbackPath) {
        Map<String, Object> o = parseObj(json);
        String path = MiniJson.str(o, "path", nn(fallbackPath));
        String format = MiniJson.str(o, "format", MiniJson.str(o, "type", MiniJson.str(o, "kind", "")));
        long size = Math.max(0L, MiniJson.numLong(o, "size", MiniJson.numLong(o, "bytes", 0L)));
        boolean encrypted = MiniJson.bool(o, "encrypted", false);
        boolean headerEnc = MiniJson.bool(o, "headerEncrypted", MiniJson.bool(o, "needPassword", false));
        boolean wrongPw = MiniJson.bool(o, "wrongPassword", false);
        boolean needsEnc = MiniJson.bool(o, "needsEncoding", MiniJson.bool(o, "legacy", false));
        String detectedEnc = MiniJson.str(o, "detectedEncoding", MiniJson.str(o, "encoding", ""));
        List<String> encodings = new ArrayList<>();
        for (Object e : MiniJson.asArr(o.get("encodings"))) {
            if (e instanceof String s && !s.isEmpty()) encodings.add(s);
        }
        String err = MiniJson.str(o, "error", "");
        if (err.isEmpty() && o.containsKey("have") && !MiniJson.bool(o, "have", true)) {
            err = "7-Zip not available";
        }
        return new ArchiveInfo(path, format, size, encrypted, headerEnc, wrongPw, needsEnc, detectedEnc, encodings, err);
    }

    public static EntryPage parseList(String json, String archivePath, String subDir) {
        Map<String, Object> o = parseObj(json);
        String resolvedPath = MiniJson.str(o, "path", nn(archivePath));
        String resolvedDir = MiniJson.str(o, "dir", nn(subDir));
        boolean wrongPw = MiniJson.bool(o, "wrongPassword", false);
        boolean needPw = MiniJson.bool(o, "needPassword", false);
        String err = MiniJson.str(o, "error", "");
        if (err.isEmpty() && needPw && !wrongPw) err = "password_required";
        List<Object> arr = MiniJson.asArr(o.containsKey("entries") ? o.get("entries") : o.get("items"));
        List<Entry> entries = new ArrayList<>(arr.size());
        for (Object it : arr) {
            Map<String, Object> e = MiniJson.asObj(it);
            String rawPath = MiniJson.str(e, "path", "");
            String name = MiniJson.str(e, "name", rawPath.isEmpty() ? "" : baseName(rawPath));
            if (name.isEmpty()) continue;
            String entryPath = rawPath.isEmpty() ? (resolvedDir.isEmpty() ? name : resolvedDir + "/" + name) : rawPath;
            boolean dir = MiniJson.bool(e, "dir", false);
            long size = Math.max(0L, MiniJson.numLong(e, "size", 0L));
            long packed = Math.max(0L, MiniJson.numLong(e, "packedSize", MiniJson.numLong(e, "packed", 0L)));
            long mtime = MiniJson.numTimestampMs(e, "mtimeMs", MiniJson.numTimestampMs(e, "mtime", 0L));
            boolean enc = MiniJson.bool(e, "encrypted", MiniJson.bool(e, "enc", false));
            boolean nested = !dir && (MiniJson.bool(e, "isNestedArchive", false)
                || "archive".equals(MiniJson.str(e, "kind", "")) || isArchiveFileName(name));
            entries.add(new Entry(entryPath, name, dir, size, packed, mtime, enc, nested));
        }
        boolean truncated = MiniJson.bool(o, "truncated", false);
        int totalCount = MiniJson.numInt(o, "totalCount", MiniJson.numInt(o, "count", MiniJson.numInt(o, "total", entries.size())));
        return new EntryPage(resolvedPath, resolvedDir, entries, truncated, totalCount, wrongPw, err);
    }

    public static PreviewResult parsePreview(String json, String name) {
        Map<String, Object> o = parseObj(json);
        String resolvedName = MiniJson.str(o, "name", baseName(nn(name)));
        boolean wrongPw = MiniJson.bool(o, "wrongPassword", false);
        boolean needPw = MiniJson.bool(o, "needPassword", false);
        String err = MiniJson.str(o, "error", "");
        if (wrongPw) return new PreviewResult(false, resolvedName, "", "", false, false, false, "", err.isEmpty() ? "wrong password" : err);
        if (needPw) return new PreviewResult(false, resolvedName, "", "", false, false, false, "", err.isEmpty() ? "password_required" : err);
        if (!err.isEmpty()) return new PreviewResult(false, resolvedName, "", "", false, false, false, "", err);
        String tempPath = MiniJson.str(o, "tempPath", MiniJson.str(o, "path", ""));
        if (resolvedName.isEmpty() && !tempPath.isEmpty()) resolvedName = baseName(tempPath);
        String kind = MiniJson.str(o, "kind", "");
        boolean nested = MiniJson.bool(o, "nestedArchive", "archive".equals(kind) || isArchiveFileName(resolvedName));
        String mime = MiniJson.str(o, "mime", inferMime(kind, resolvedName));
        String text = MiniJson.str(o, "text", "");
        boolean binary = MiniJson.bool(o, "binary", !kind.isEmpty() && !"text".equals(kind) && !"other".equals(kind));
        boolean truncated = MiniJson.bool(o, "truncated", false);
        boolean ok = MiniJson.bool(o, "ok", !tempPath.isEmpty() || !text.isEmpty());
        return new PreviewResult(ok, resolvedName, mime, text, binary, truncated, nested, tempPath, "");
    }

    private static String inferMime(String kind, String name) {
        String low = name.toLowerCase(Locale.ROOT);
        if (low.endsWith(".md") || low.endsWith(".markdown")) return "text/markdown";
        if (low.endsWith(".json")) return "application/json";
        if (low.endsWith(".html") || low.endsWith(".htm")) return "text/html";
        if (low.endsWith(".svg")) return "image/svg+xml";
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        if (low.endsWith(".gif")) return "image/gif";
        if (low.endsWith(".webp")) return "image/webp";
        if (low.endsWith(".bmp")) return "image/bmp";
        if (low.endsWith(".ico")) return "image/x-icon";
        if (low.endsWith(".avif")) return "image/avif";
        if (low.endsWith(".heic")) return "image/heic";
        if (low.endsWith(".heif")) return "image/heif";
        if (low.endsWith(".pdf")) return "application/pdf";
        return switch (kind) {
            case "text" -> "text/plain";
            case "image" -> "image/*";
            case "video" -> "video/*";
            case "audio" -> "audio/*";
            case "pdf" -> "application/pdf";
            case "archive" -> "application/octet-stream";
            default -> "application/octet-stream";
        };
    }

    private static String baseName(String p) {
        if (p == null || p.isEmpty()) return "";
        int i = p.lastIndexOf('/');
        return i >= 0 && i < p.length() - 1 ? p.substring(i + 1) : p;
    }
    private static Map<String, Object> parseObj(String json) {
        if (json == null || json.trim().isEmpty()) return Map.of();
        return MiniJson.asObj(MiniJson.parse(json));
    }
    private static String nn(String s) { return s == null ? "" : s; }
}
