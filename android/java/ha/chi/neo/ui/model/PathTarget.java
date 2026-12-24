package ha.chi.neo.ui.model;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 纯 JVM 本地路径/file URL 标准化解析与类型路由模型（无 Android / org.json 依赖）。
 */
public record PathTarget(String path, int line, Kind kind) {
    public enum Kind { DIRECTORY, IMAGE, APK, ARCHIVE, DOCUMENT, MEDIA, TEXT_OR_CODE }

    public PathTarget {
        path = path == null ? "" : path;
        line = Math.max(0, line);
        kind = kind == null ? Kind.TEXT_OR_CODE : kind;
    }

    public static PathTarget parse(String rawPath) { return parse(rawPath, 0); }
    public static PathTarget parseClassifiedLocal(String classifiedTarget) { return parseClassifiedLocal(classifiedTarget, 0); }

    public static PathTarget ofExactPath(String exactPath, int line) {
        if (exactPath == null || !exactPath.startsWith("/") || exactPath.indexOf('\0') >= 0) return null;
        return new PathTarget(exactPath, Math.max(0, line), classify(exactPath));
    }

    /** 解析已由 LinkClassifier 解码/归类的本地路径（不再截断 ?/#，不再二次 percent-decode）。 */
    public static PathTarget parseClassifiedLocal(String classifiedTarget, int explicitLine) {
        if (classifiedTarget == null || !classifiedTarget.startsWith("/") || classifiedTarget.indexOf('\0') >= 0) return null;
        return buildWithColonLine(classifiedTarget, explicitLine, 0);
    }

    /** 解析裸本地 / 路径：不 trim 尾空格，保留文件名内含 #/?（仅剥离明确的 URL 尾参数/锚点）。 */
    public static PathTarget parseBareLocal(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return null;
        if (!rawPath.startsWith("/")) return parse(rawPath, 0);
        if (rawPath.indexOf('\0') >= 0) return null;
        String s = rawPath;
        int fragLine = 0;
        if (isBareUrlSuffix(s)) {
            fragLine = extractHashLine(s);
            s = stripQueryAndFragment(s);
        }
        return buildWithColonLine(s, 0, fragLine);
    }

    private static PathTarget buildWithColonLine(String s, int explicitLine, int fragLine) {
        int colonLine = 0;
        if (!s.endsWith("/")) {
            int[] cut = stripTrailingLineCol(s, s.lastIndexOf('/'));
            if (cut != null) { s = s.substring(0, cut[0]); colonLine = cut[1]; }
        }
        int line = explicitLine > 0 ? explicitLine : (colonLine > 0 ? colonLine : fragLine);
        return new PathTarget(s, Math.max(0, line), classify(s));
    }

    public static PathTarget parse(String rawPath, int explicitLine) {
        if (rawPath == null || rawPath.isEmpty()) return null;
        String s = rawPath.trim();
        if (s.isEmpty()) return null;

        boolean wasFileUrl = false;
        if (startsWithIgnoreCase(s, "file://")) {
            wasFileUrl = true;
            String rest = s.substring(7);
            if (rest.startsWith("/")) s = rest;
            else if (startsWithIgnoreCase(rest, "localhost/")) s = rest.substring(9);
            else return null;
        } else if (!s.startsWith("/")) {
            return null;
        }

        int fragLine = extractHashLine(s);
        s = stripQueryAndFragment(s);
        int colonLine = 0;
        if (!s.endsWith("/")) {
            int[] cut = stripTrailingLineCol(s, s.lastIndexOf('/'));
            if (cut != null) { s = s.substring(0, cut[0]); colonLine = cut[1]; }
        }
        if (wasFileUrl) s = decodePercentUtf8(s);
        if (!s.startsWith("/") || s.indexOf('\0') >= 0) return null;

        int line = explicitLine > 0 ? explicitLine : (colonLine > 0 ? colonLine : fragLine);
        return new PathTarget(s, Math.max(0, line), classify(s));
    }

    private static boolean isBareUrlSuffix(String s) {
        int cut = -1;
        for (int i = 0, n = s.length(); i < n; i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) return false;
            if (cut < 0 && (c == '?' || c == '#')) cut = i;
        }
        if (cut <= 0 || s.indexOf('/', cut) >= 0) return false;
        boolean hasPreExt = s.charAt(cut - 1) == '/';
        if (!hasPreExt) {
            int lastSlash = s.lastIndexOf('/', cut - 1), dot = s.lastIndexOf('.', cut - 1);
            hasPreExt = dot > lastSlash + 1 && cut - dot - 1 <= 10 && isAlnumRange(s, dot + 1, cut);
        }
        if (!hasPreExt) return false;
        int dotEnd = s.lastIndexOf('.', s.length() - 1);
        if (dotEnd < cut || dotEnd == s.length() - 1) return true;
        if (s.charAt(cut) == '?' && s.indexOf('=', cut + 1) >= 0) return true;
        return !isAlnumRange(s, dotEnd + 1, s.length()) || isDigitsRange(s, dotEnd + 1, s.length());
    }

    private static boolean isDigitsRange(String s, int start, int end) {
        if (start >= end) return false;
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean isAlnumRange(String s, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))) return false;
        }
        return true;
    }

    public boolean isImage() { return kind == Kind.IMAGE; }
    public String mimeHint() { return guessMime(path); }
    public static boolean isApkPath(String path) { return path != null && path.toLowerCase(Locale.ROOT).endsWith(".apk"); }

    public static boolean isImagePath(String path) {
        String ext = extOf(path);
        return "png".equals(ext) || "jpg".equals(ext) || "jpeg".equals(ext) || "gif".equals(ext) || "ico".equals(ext)
            || "webp".equals(ext) || "bmp".equals(ext) || "avif".equals(ext) || "heic".equals(ext) || "heif".equals(ext);
    }

    public static boolean isArchivePath(String path) {
        if (path == null) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tar.bz2") || lower.endsWith(".tar.xz")) return true;
        String ext = extOf(lower);
        return "zip".equals(ext) || "7z".equals(ext) || "tar".equals(ext) || "tgz".equals(ext)
            || "gz".equals(ext) || "bz2".equals(ext) || "xz".equals(ext) || "rar".equals(ext)
            || "jar".equals(ext) || "tbz2".equals(ext) || "txz".equals(ext);
    }

    public static boolean isMediaPath(String path) { String ext = extOf(path); return isAudioExt(ext) || isVideoExt(ext); }

    public static String mediaMime(String path) {
        String ext = extOf(path);
        return switch (ext) {
            case "mp3" -> "audio/mpeg";
            case "wav" -> "audio/wav";
            case "ogg", "opus" -> "audio/ogg";
            case "m4a", "aac" -> "audio/mp4";
            case "flac" -> "audio/flac";
            case "mp4" -> "video/mp4";
            case "webm" -> "video/webm";
            case "mkv" -> "video/x-matroska";
            case "mov" -> "video/quicktime";
            default -> "application/octet-stream";
        };
    }

    public static String guessMime(String path) {
        if (path == null || path.isEmpty()) return "application/octet-stream";
        if (isApkPath(path)) return "application/vnd.android.package-archive";
        if (isMediaPath(path)) return mediaMime(path);
        String ext = extOf(path);
        return switch (ext) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            case "ico" -> "image/x-icon";
            case "svg" -> "image/svg+xml";
            case "avif" -> "image/avif";
            case "heic" -> "image/heic";
            case "heif" -> "image/heif";
            case "pdf" -> "application/pdf";
            case "zip" -> "application/zip";
            case "7z" -> "application/x-7z-compressed";
            case "tar" -> "application/x-tar";
            case "gz", "tgz" -> "application/gzip";
            case "html", "htm" -> "text/html";
            case "json" -> "application/json";
            case "md", "txt", "log", "java", "kt", "js", "mjs", "ts", "tsx", "jsx", "py", "sh", "css", "xml", "yaml", "yml" -> "text/plain";
            default -> "application/octet-stream";
        };
    }

    private static Kind classify(String path) {
        if (path.endsWith("/")) return Kind.DIRECTORY;
        if (isImagePath(path)) return Kind.IMAGE;
        // .apk must precede archive because gateway http.mjs classifies .apk under archive
        if (isApkPath(path)) return Kind.APK;
        if (isArchivePath(path)) return Kind.ARCHIVE;
        if (ToolDocument.of(path) != null) return Kind.DOCUMENT;
        if (isMediaPath(path)) return Kind.MEDIA;
        return Kind.TEXT_OR_CODE;
    }

    private static boolean isAudioExt(String ext) {
        return "mp3".equals(ext) || "wav".equals(ext) || "ogg".equals(ext) || "m4a".equals(ext)
            || "flac".equals(ext) || "aac".equals(ext) || "opus".equals(ext);
    }

    private static boolean isVideoExt(String ext) {
        return "mp4".equals(ext) || "webm".equals(ext) || "mkv".equals(ext) || "mov".equals(ext);
    }

    private static String extOf(String path) {
        if (path == null) return "";
        String name = WorkspaceFiles.name(path).toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot > 0 && dot + 1 < name.length() ? name.substring(dot + 1) : "";
    }

    private static int extractHashLine(String s) {
        int h = s.indexOf('#');
        if (h < 0 || h + 2 >= s.length()) return 0;
        if (s.charAt(h + 1) != 'L') return 0;
        int i = h + 2, n = s.length();
        while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
        if (i == h + 2) return 0;
        if (i < n) {
            char next = s.charAt(i);
            if (next == 'C' || next == 'c') {
                int cEnd = i + 1;
                while (cEnd < n && s.charAt(cEnd) >= '0' && s.charAt(cEnd) <= '9') cEnd++;
                if (cEnd == i + 1) return 0;
                if (cEnd < n && s.charAt(cEnd) != '-') return 0;
            } else if (next != '-') {
                return 0;
            }
        }
        return parsePositiveInt(s.substring(h + 2, i));
    }

    private static int[] stripTrailingLineCol(String s, int lastSlash) {
        int end = s.length();
        int c1 = findTrailingDigitsColon(s, end, lastSlash);
        if (c1 < 0) return null;
        int c2 = findTrailingDigitsColon(s, c1, lastSlash);
        if (c2 >= 0) {
            int line = parsePositiveInt(s.substring(c2 + 1, c1));
            return new int[] { c2, line };
        }
        int line = parsePositiveInt(s.substring(c1 + 1, end));
        return new int[] { c1, line };
    }

    private static int findTrailingDigitsColon(String s, int end, int lastSlash) {
        int i = end - 1;
        while (i > lastSlash + 1 && s.charAt(i) >= '0' && s.charAt(i) <= '9') i--;
        if (i == end - 1 || i <= lastSlash + 1 || s.charAt(i) != ':') return -1;
        return i;
    }

    private static int parsePositiveInt(String digits) {
        try { long v = Long.parseLong(digits); return v <= 0 ? 0 : (int) Math.min(Integer.MAX_VALUE, v); }
        catch (NumberFormatException e) { return 0; }
    }

    private static boolean startsWithIgnoreCase(String s, String prefix) {
        return s.length() >= prefix.length() && s.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static String stripQueryAndFragment(String s) {
        int q = s.indexOf('?'), h = s.indexOf('#');
        int cut = (q >= 0 && h >= 0) ? Math.min(q, h) : Math.max(q, h);
        return cut >= 0 ? s.substring(0, cut) : s;
    }

    private static String decodePercentUtf8(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        int n = s.length();
        for (int i = 0; i < n; ) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < n) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 3;
                    continue;
                }
            }
            if (c < 0x80) {
                out.write(c);
                i++;
            } else {
                int cp = s.codePointAt(i);
                byte[] utf8 = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
                i += Character.charCount(cp);
            }
        }
        try { return out.toString("UTF-8"); } catch (java.io.UnsupportedEncodingException e) { throw new AssertionError(e); }
    }
}
