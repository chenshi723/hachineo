package ha.chi.neo.ui.chat.core;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;

import ha.chi.neo.ui.model.ComposerTextUtil;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 灯箱图片路径过滤、文件名提取与临时分享落盘辅助（格式判定、24h 缓存清理与安全落盘）。 */
final class LightboxShareStaging {
    private LightboxShareStaging() {}

    static boolean isBlockedBrainSharePath(String rawPath) {
        String norm = normalizePath(rawPath);
        String marker = "/.gemini/antigravity-cli/brain/";
        int idx = norm.indexOf(marker);
        if (idx < 0) return false;
        String rest = norm.substring(idx + marker.length());
        List<String> segs = new ArrayList<>();
        for (String seg : rest.split("/")) {
            if (!seg.isEmpty()) segs.add(seg);
        }
        if (segs.size() < 2 || segs.get(0).startsWith(".")) return true;
        for (int i = 1; i < segs.size(); i++) {
            String seg = segs.get(i);
            if (seg.startsWith(".") && !(".user_uploaded".equals(seg) && i < segs.size() - 1)) return true;
        }
        return false;
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return "";
        List<String> out = new ArrayList<>();
        for (String seg : rawPath.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (!out.isEmpty()) out.remove(out.size() - 1);
            } else {
                out.add(seg);
            }
        }
        return (rawPath.startsWith("/") ? "/" : "") + String.join("/", out);
    }

    static String extractFilename(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw;
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(0, h);
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        String base = slash >= 0 && slash + 1 < s.length() ? s.substring(slash + 1) : s;
        return ComposerTextUtil.displayAttachmentName(s, base);
    }

    static boolean isJpegSource(Bitmap bmp, String rawSrc) {
        if (bmp == null || bmp.hasAlpha()) return false;
        String safe = rawSrc != null ? rawSrc : "";
        int qIdx = safe.indexOf('?');
        int hIdx = safe.indexOf('#');
        int cut = (qIdx >= 0 && hIdx >= 0) ? Math.min(qIdx, hIdx) : Math.max(qIdx, hIdx);
        String src = (cut >= 0 ? safe.substring(0, cut) : safe).toLowerCase(Locale.ROOT);
        return src.endsWith(".jpg") || src.endsWith(".jpeg")
            || src.endsWith(".heic") || src.endsWith(".heif")
            || src.endsWith(".hif") || src.endsWith(".avif");
    }

    private static final int MAX_STAGE_NAME_UTF8_BYTES = 200;

    static String ensureTargetExtension(String safeName, String targetExt) {
        String extNorm = targetExt == null ? "" : targetExt;
        String base = (safeName == null || safeName.isEmpty()) ? "image" : safeName;
        String combined;
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            String ext = base.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (ext.isEmpty() || (ext.length() <= 8 && ext.matches(".*[a-z].*") && ext.matches("[a-z0-9]+"))) {
                combined = base.substring(0, dot) + extNorm;
            } else {
                combined = base + extNorm;
            }
        } else {
            combined = base + extNorm;
        }
        return truncateFileNameUtf8(combined, MAX_STAGE_NAME_UTF8_BYTES);
    }

    /** 按 UTF-8 字节预算截断文件名主体，保留扩展名且不拆开任何多字节字符或 UTF-16 代理对。 */
    static String truncateFileNameUtf8(String name, int maxBytes) {
        if (name == null || name.isEmpty()) return "file";
        int cap = Math.max(16, maxBytes);
        if (name.getBytes(StandardCharsets.UTF_8).length <= cap) return name;
        int dot = name.lastIndexOf('.');
        String ext = (dot > 0 && name.length() - dot <= 16) ? name.substring(dot) : "";
        int extBytes = ext.getBytes(StandardCharsets.UTF_8).length;
        if (extBytes > 64 || extBytes >= cap) {
            ext = "";
            extBytes = 0;
        }
        String stem = ext.isEmpty() ? name : name.substring(0, dot);
        int maxStemBytes = Math.max(1, cap - extBytes);
        int used = 0;
        int i = 0;
        while (i < stem.length()) {
            int cp = stem.codePointAt(i);
            int bytes = cp <= 0x7F ? 1 : (cp <= 0x7FF ? 2 : (cp <= 0xFFFF ? 3 : 4));
            if (used + bytes > maxStemBytes) break;
            used += bytes;
            i += Character.charCount(cp);
        }
        return (i > 0 ? stem.substring(0, i) : "file") + ext;
    }

    static Path ensureRealShareImgDir(File filesDir) throws IOException {
        if (filesDir == null) throw new IOException("Missing filesDir");
        Path cur = filesDir.toPath();
        if (!Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(cur);
        BasicFileAttributes baseAttrs = Files.readAttributes(cur, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (baseAttrs.isSymbolicLink() || !baseAttrs.isDirectory()) {
            throw new IOException("Refusing symlink or non-directory in share cache path");
        }
        for (String seg : new String[] { "cache", "share", "img" }) {
            cur = cur.resolve(seg);
            if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(cur, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                    throw new IOException("Refusing symlink or non-directory in share cache path");
                }
            } else {
                try {
                    Files.createDirectory(cur);
                } catch (FileAlreadyExistsException ignored) {
                    /* 并发创建同一目录，下方复核非软链目录 */
                }
                BasicFileAttributes attrs = Files.readAttributes(cur, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                    throw new IOException("Refusing symlink or non-directory in share cache path");
                }
            }
        }
        return cur;
    }

    /** 清理过期分享缓存：严格不跟随目录或文件软链接，仅清理当前缓存目录的直接子项及其一级子文件。 */
    static void pruneExpiredEntries(Path dir, long cutoffMs) {
        if (dir == null) return;
        try {
            BasicFileAttributes dirAttr = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (dirAttr.isSymbolicLink() || !dirAttr.isDirectory()) return;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                for (Path entry : ds) {
                    try {
                        BasicFileAttributes attr = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (attr.isSymbolicLink()) {
                            if (attr.lastModifiedTime().toMillis() < cutoffMs) Files.deleteIfExists(entry);
                        } else if (attr.lastModifiedTime().toMillis() < cutoffMs) {
                            deleteNoFollow(entry, 1);
                        }
                    } catch (IOException ignored) { /* 忽略单条过期缓存清理失败 */ }
                }
            }
        } catch (IOException ignored) { /* 忽略枚举过期分享缓存失败 */ }
    }

    static File stageBitmap(File filesDir, Bitmap bmp, String safeName, boolean isJpeg) throws Exception {
        Path dir = ensureRealShareImgDir(filesDir);
        long cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L;
        pruneExpiredEntries(dir, cutoff);
        String finalName = truncateFileNameUtf8(safeName, MAX_STAGE_NAME_UTF8_BYTES);
        SecureRandom rng = new SecureRandom();
        Path sub = null;
        boolean subCreated = false;
        try {
            for (int attempt = 0; attempt < 32; attempt++) {
                Path candidate = dir.resolve(Long.toString(System.currentTimeMillis(), 36)
                    + "-" + Integer.toHexString(rng.nextInt()));
                try {
                    sub = Files.createDirectory(candidate);
                    subCreated = true;
                    break;
                } catch (FileAlreadyExistsException ignored) { /* 随机数碰撞，换一个子目录名重试 */ }
            }
            if (!subCreated || sub == null) throw new IOException("Cannot create share img subdir");
            Path outPath = sub.resolve(finalName);
            Bitmap flat = null;
            Bitmap.CompressFormat fmt = isJpeg ? Bitmap.CompressFormat.JPEG : Bitmap.CompressFormat.PNG;
            try (OutputStream out = Files.newOutputStream(outPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                Bitmap outBmp = bmp;
                if (isJpeg && bmp.getConfig() != Bitmap.Config.ARGB_8888) {
                    flat = Bitmap.createBitmap(bmp.getWidth(), bmp.getHeight(), Bitmap.Config.ARGB_8888);
                    Canvas cv = new Canvas(flat);
                    cv.drawColor(Color.WHITE);
                    cv.drawBitmap(bmp, 0f, 0f, null);
                    outBmp = flat;
                }
                if (!outBmp.compress(fmt, isJpeg ? 95 : 100, out)) {
                    throw new IllegalStateException("Bitmap compress failed");
                }
            } finally {
                if (flat != null && !flat.isRecycled()) flat.recycle();
            }
            return outPath.toFile();
        } catch (Exception e) {
            if (subCreated && sub != null) deleteQuiet(sub.toFile());
            throw e;
        }
    }

    static void deleteQuiet(File target) {
        if (target == null) return;
        deleteNoFollow(target.toPath(), 1);
    }

    private static void deleteNoFollow(Path p, int maxDepth) {
        if (p == null) return;
        try {
            BasicFileAttributes attr = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attr.isSymbolicLink()) {
                Files.deleteIfExists(p);
                return;
            }
            if (attr.isDirectory() && maxDepth > 0) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
                    for (Path child : ds) deleteNoFollow(child, maxDepth - 1);
                }
            }
            Files.deleteIfExists(p);
        } catch (IOException ignored) { /* 忽略清理临时分享图片失败 */ }
    }
}
