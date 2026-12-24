package ha.chi.neo.ui.model;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 现有网关只读文件契约；不包含本地磁盘访问、鉴权或 Android 对象。 */
public final class WorkspaceFiles {
    public static final int MAX_PREVIEW_BYTES = 128 * 1024;
    public static final int MAX_PREVIEW_CHARS = 48_000;
    private static final int MAX_ENTRIES = 1000;

    public record Entry(String name, boolean directory, String kind, long size) {
        public Entry(String name, boolean directory, String kind) { this(name, directory, kind, 0L); }
        public boolean textCandidate() { return "text".equals(kind) || "other".equals(kind); }
        public boolean isImage() {
            if ("image".equals(kind)) return true;
            String ext = extension(name);
            return "png".equals(ext) || "jpg".equals(ext) || "jpeg".equals(ext)
                || "webp".equals(ext) || "gif".equals(ext) || "bmp".equals(ext)
                || "ico".equals(ext) || "avif".equals(ext) || "heic".equals(ext) || "heif".equals(ext);
        }
        public boolean isArchive() {
            if ("archive".equals(kind)) return true;
            String ext = extension(name);
            return "zip".equals(ext) || "tar".equals(ext) || "gz".equals(ext) || "tgz".equals(ext)
                || "7z".equals(ext) || "rar".equals(ext) || "bz2".equals(ext) || "xz".equals(ext);
        }
    }
    public record Crumb(String label, String path, boolean current) {}
    public record Directory(String path, String parent, List<Entry> entries, List<String> roots, boolean truncated) {
        public Directory { entries = List.copyOf(entries); roots = List.copyOf(roots); }
    }
    public record Document(CodeBlock block, boolean partial) {}

    private WorkspaceFiles() {}

    public static String listRequest(String directory) { return listRequest(directory, false); }
    public static String listRequest(String directory, boolean hidden) {
        String base = "/api/files?path=" + encode(directory.isEmpty() ? "" : requireAbsolute(directory));
        return hidden ? (base + "&hidden=1") : base;
    }
    public static String fileRequest(String path) { return "/api/file?path=" + encode(requireAbsolute(path)); }
    public static String newFileRequest(String path) { return "/api/file/new?path=" + encode(requireAbsolute(path)); }
    public static String mkdirRequest(String path) { return "/api/file/mkdir?path=" + encode(requireAbsolute(path)); }
    public static String renameRequest(String from, String newName) {
        if (!validName(newName)) throw new IllegalArgumentException("Invalid file name");
        return "/api/file/rename?from=" + encode(requireAbsolute(from)) + "&name=" + encode(newName);
    }
    public static String deleteRequest(String path) { return "/api/file/delete?path=" + encode(requireAbsolute(path)); }
    public static String diffRequest(String path) {
        // Git pathspec magic / glob 若按原样收到，有可能把别的文件也卷进结果；这里不提供这种含糊的单文件预览。
        path = requireAbsolute(path);
        if (path.indexOf('*') >= 0 || path.indexOf('?') >= 0 || path.indexOf('[') >= 0 || path.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Ambiguous Git pathspec");
        }
        return "/api/git/diff?dir=" + encode(parent(path)) + "&file=" + encode(path);
    }
    public static String parent(String path) { return path.substring(0, Math.max(1, path.lastIndexOf('/'))); }
    public static String name(String path) {
        int slash = path.lastIndexOf('/');
        return slash < path.length() - 1 ? path.substring(slash + 1) : path;
    }
    public static String child(String parent, Entry entry) {
        if (!validName(entry.name())) throw new IllegalArgumentException("Invalid entry name");
        return "/".equals(parent) ? parent + entry.name() : requireAbsolute(parent) + "/" + entry.name();
    }

    public static List<Crumb> pathSegments(String path) {
        if (path == null || path.isEmpty()) return List.of();
        boolean abs = path.startsWith("/");
        String[] raw = path.split("/");
        List<String> parts = new ArrayList<>();
        for (String seg : raw) if (!seg.isEmpty()) parts.add(seg);
        if (!abs && parts.isEmpty()) return List.of();
        List<Crumb> out = new ArrayList<>(parts.size() + (abs ? 1 : 0));
        if (abs) out.add(new Crumb("/", "/", parts.isEmpty()));
        StringBuilder acc = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            String seg = parts.get(i);
            if (abs || acc.length() > 0) acc.append('/');
            acc.append(seg);
            out.add(new Crumb(seg, acc.toString(), i == parts.size() - 1));
        }
        return out;
    }

    /** 面包屑第 index 项前是否需要绘制 "/" 分隔符（紧跟根 "/" 后不再重复绘制，避免 "/ / storage"）。 */
    public static boolean needsCrumbSeparator(List<Crumb> crumbs, int index) {
        return crumbs != null && index > 0 && index < crumbs.size() && !"/".equals(crumbs.get(index - 1).label());
    }

    /** 纯 JVM 判断路径是否位于 Android 共享外部存储目录内（严格按路径边界匹配，避免 /sdcard2 误判）。 */
    public static boolean isExternalSharedPath(String path) { return isExternalSharedPath(path, null); }

    public static boolean isExternalSharedPath(String path, String externalStorageRoot) {
        String norm = normalizeSlashPath(path);
        if (norm.isEmpty()) return false;
        if (isUnderRoot(norm, "/sdcard") || isUnderRoot(norm, "/storage/emulated/0")
            || isUnderRoot(norm, "/storage/self/primary") || isUnderRoot(norm, "/mnt/sdcard")) return true;
        String ext = normalizeSlashPath(externalStorageRoot);
        return !ext.isEmpty() && !"/".equals(ext) && isUnderRoot(norm, ext);
    }

    /** 纯 JVM 双目标版本策略：仅 API >= 30 且 targetSdk >= 30 走 MANAGE_EXTERNAL_STORAGE，sdk28 或 API < 30 走旧存储权限。 */
    public static boolean needsAllFilesAccessMode(int sdkInt, int targetSdk) { return sdkInt >= 30 && targetSdk >= 30; }

    public static boolean hasFullExternalStorageAccess(int sdkInt, int targetSdk, boolean isExtMgr, boolean hasRead) {
        return needsAllFilesAccessMode(sdkInt, targetSdk) ? isExtMgr : (hasRead || (sdkInt >= 30 && isExtMgr));
    }

    public static boolean shouldShowStoragePermissionBanner(
        String currentPath, String externalStorageRoot, int sdkInt, int targetSdk, boolean isExtMgr, boolean hasRead
    ) {
        return isExternalSharedPath(currentPath, externalStorageRoot)
            && !hasFullExternalStorageAccess(sdkInt, targetSdk, isExtMgr, hasRead);
    }

    private static String normalizeSlashPath(String path) {
        if (path == null || !path.startsWith("/")) return "";
        StringBuilder sb = new StringBuilder(path.length());
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c != '/' || sb.length() == 0 || sb.charAt(sb.length() - 1) != '/') sb.append(c);
        }
        int len = sb.length();
        if (len > 1 && sb.charAt(len - 1) == '/') sb.setLength(len - 1);
        return sb.toString();
    }

    private static boolean isUnderRoot(String norm, String root) {
        return norm.equals(root) || norm.startsWith(root + "/");
    }

    public static String displayRoot(String root) {
        if (root == null) return "";
        if ("/sdcard".equals(root)) return "~";
        if (root.startsWith("/sdcard/")) return "~" + root.substring(7);
        return root;
    }

    public static String formatSize(long bytes) {
        if (bytes < 0L) return "";
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    public static Directory parseDirectory(String json) { return parseDirectory(parseObject(json)); }

    public static Directory parseDirectory(Map<String, Object> obj) {
        String path = requireAbsolute(MiniJson.str(obj, "path", ""));
        String up = requireAbsolute(MiniJson.str(obj, "parent", ""));
        if (!(obj.get("entries") instanceof List<?> rows)) throw new IllegalArgumentException("Missing directory entries");
        List<Entry> entries = new ArrayList<>(Math.min(rows.size(), MAX_ENTRIES));
        for (int i = 0; i < rows.size() && i < MAX_ENTRIES; i++) {
            Map<String, Object> row = MiniJson.asObj(rows.get(i));
            String name = MiniJson.str(row, "name", "");
            if (!validName(name)) continue;
            entries.add(new Entry(name, MiniJson.bool(row, "dir", false),
                MiniJson.str(row, "kind", "other"), Math.max(0L, MiniJson.numLong(row, "size", 0L))));
        }
        List<String> roots = new ArrayList<>();
        for (Object raw : MiniJson.asArr(obj.get("roots"))) {
            if (raw instanceof String root && absolute(root) && roots.size() < 100 && !roots.contains(root)) roots.add(root);
        }
        return new Directory(path, up, entries, roots, rows.size() > MAX_ENTRIES || MiniJson.bool(obj, "truncated", false));
    }

    public static Document parseDiff(String path, String json) {
        Map<String, Object> obj = parseObject(json);
        if (!(obj.get("diff") instanceof String diff)) throw new IllegalArgumentException("Missing diff");
        return document(path, diff, MiniJson.bool(obj, "truncated", false), true);
    }

    public static Document decodeFile(String path, byte[] bytes, boolean partial) throws CharacterCodingException {
        int end = Math.min(bytes.length, MAX_PREVIEW_BYTES);
        partial = partial || bytes.length > end;
        // Range 可能在 UTF-8 字符中间结束。完整文件仍用严格解码，不把二进制画成乱码。
        var decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer input = ByteBuffer.wrap(bytes, 0, end);
        var decoded = java.nio.CharBuffer.allocate(end);
        var result = decoder.decode(input, decoded, !partial);
        if (result.isError()) result.throwException();
        decoded.flip();
        for (int i = 0, n = decoded.length(); i < n; i++) {
            char c = decoded.charAt(i);
            if ((c < 0x20 && c != '\t' && c != '\r' && c != '\n' && c != '\f') || c == 0x7f) {
                throw new CharacterCodingException();
            }
        }
        String text = decoded.toString();
        if (!text.isEmpty() && text.charAt(0) == 0xfeff) text = text.substring(1);
        return document(path, text, partial, false);
    }

    private static Document document(String path, String text, boolean partial, boolean diff) {
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        if (text.length() > MAX_PREVIEW_CHARS) {
            int end = MAX_PREVIEW_CHARS;
            int lf = text.lastIndexOf('\n', end - 1);
            if (lf > end / 2) end = lf + 1;
            if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
            text = text.substring(0, end);
            partial = true;
        }
        String lang = diff ? "diff" : extension(path);
        List<CodeToken> tokens = diff || "diff".equals(lang) || "patch".equals(lang)
            ? diffColors(text) : PreviewCodeTokens.scan(lang, text);
        int lines = 1;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') lines++;
        return new Document(new CodeBlock((diff ? "diff:" : "file:") + path, "", "", lang,
            text, tokens, true, lines, partial), partial);
    }

    private static List<CodeToken> diffColors(String text) {
        List<CodeToken> tokens = new ArrayList<>();
        boolean hunk = false;
        for (int pos = 0; pos < text.length() && tokens.size() < 2400;) {
            int end = text.indexOf('\n', pos);
            if (end < 0) end = text.length();
            String cls = "";
            if (text.startsWith("diff --git ", pos)) {
                hunk = false;
                cls = "meta";
            } else if (text.startsWith("@@", pos)) {
                hunk = true;
                cls = "meta";
            } else if (hunk && text.charAt(pos) == '+') cls = "addition";
            else if (hunk && text.charAt(pos) == '-') cls = "deletion";
            else if (!hunk && (text.startsWith("+++ ", pos) || text.startsWith("--- ", pos))) cls = "meta";
            if (!cls.isEmpty()) tokens.add(new CodeToken(pos, end, cls));
            pos = end + 1;
        }
        return tokens;
    }

    private static String extension(String path) {
        String name = name(path);
        int dot = name.lastIndexOf('.');
        return dot > 0 && name.length() - dot <= 13 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static Map<String, Object> parseObject(String json) {
        Map<String, Object> obj = MiniJson.asObj(MiniJson.parse(json));
        String error = MiniJson.str(obj, "error", "");
        if (!error.isEmpty()) throw new IllegalArgumentException(MiniJson.str(obj, "message", error));
        return obj;
    }

    private static boolean validName(String name) {
        return !name.isEmpty() && !".".equals(name) && !"..".equals(name)
            && name.indexOf('/') < 0 && name.indexOf('\0') < 0;
    }
    private static boolean absolute(String path) { return path.startsWith("/") && path.indexOf('\0') < 0; }
    private static String requireAbsolute(String path) {
        if (!absolute(path)) throw new IllegalArgumentException("Expected absolute path");
        return path;
    }
    private static String encode(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length);
        String hex = "0123456789ABCDEF";
        for (byte b : bytes) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') out.append((char) c);
            else out.append('%').append(hex.charAt(c >>> 4)).append(hex.charAt(c & 15));
        }
        return out.toString();
    }
}
