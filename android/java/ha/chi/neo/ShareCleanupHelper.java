package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;

/**
 * 分享临时目录安全建目录与过期清理（R2-M07）：
 * 全程使用 NOFOLLOW_LINKS 核验目录身份与枚举子项，绝不跟随目录/文件软链接进入外部目录删除文件。
 */
final class ShareCleanupHelper {
    private static final SecureRandom RNG = new SecureRandom();

    private ShareCleanupHelper() {}

    /** 逐段校验并创建真实子目录，链路中出现任何软链接或非目录即 fail-closed 抛异常。 */
    static Path ensureRealSubdir(File baseDir, String... segments) throws IOException {
        if (baseDir == null) throw new IOException("Missing base directory");
        Path cur = baseDir.toPath();
        if (!Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(cur);
        requireRealDir(cur);
        if (segments != null) {
            for (String seg : segments) {
                if (seg == null || seg.isEmpty()) continue;
                cur = cur.resolve(seg);
                if (!Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.createDirectory(cur);
                    } catch (FileAlreadyExistsException ignored) {
                        /* 并发创建同一目录，下方统一复核非软链目录 */
                    }
                }
                requireRealDir(cur);
            }
        }
        return cur;
    }

    /** 原子独占创建唯一临时子目录，避免 exists + mkdirs 竞态。 */
    static Path createUniqueSubdir(Path parentDir) throws IOException {
        requireRealDir(parentDir);
        for (int attempt = 0; attempt < 32; attempt++) {
            String name = Long.toString(System.currentTimeMillis(), 36) + "-" + Integer.toHexString(RNG.nextInt());
            Path candidate = parentDir.resolve(name);
            try {
                return Files.createDirectory(candidate);
            } catch (FileAlreadyExistsException ignored) {
                /* 随机数碰撞，换一个子目录名重试 */
            }
        }
        throw new IOException(Tr.t("建不了分享目录"));
    }

    /** 清理过期直接子项：软链接仅按自身属性判断并仅删除链接本身，真实目录最多清理一层子项且绝不跟随软链。 */
    static void pruneExpiredChildrenNoFollow(Path dir, long cutoffMs) {
        if (dir == null) return;
        try {
            BasicFileAttributes dirAttr = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (dirAttr.isSymbolicLink() || !dirAttr.isDirectory()) return;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                for (Path entry : ds) {
                    try {
                        BasicFileAttributes attr = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (attr.lastModifiedTime().toMillis() >= cutoffMs) continue;
                        if (attr.isSymbolicLink()) Files.deleteIfExists(entry);
                        else deleteNoFollow(entry, 1);
                    } catch (IOException ignored) { /* 忽略单条过期清理失败 */ }
                }
            }
        } catch (IOException ignored) { /* 忽略枚举过期目录失败 */ }
    }

    static void deleteNoFollow(Path target, int maxDepth) {
        if (target == null) return;
        try {
            BasicFileAttributes attr = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attr.isSymbolicLink()) {
                Files.deleteIfExists(target);
                return;
            }
            if (attr.isDirectory() && maxDepth > 0) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(target)) {
                    for (Path child : ds) deleteNoFollow(child, maxDepth - 1);
                }
            }
            Files.deleteIfExists(target);
        } catch (IOException ignored) { /* 忽略清理临时分享项失败 */ }
    }

    /** 为文件/媒体/APK 分享在 files/cache/share/<subDir> 下安全准备独占临时子目录并清理过期项（全链路不跟随软链，R3-H04）。 */
    static File prepareShareSubdir(File filesDir, String subDir, long ttlMs) throws IOException {
        if (subDir == null || subDir.isEmpty() || subDir.contains("/") || subDir.contains("\\")
                || ".".equals(subDir) || "..".equals(subDir)) {
            throw new IOException("Invalid share subdir");
        }
        Path dir = ensureRealSubdir(filesDir, "cache", "share", subDir);
        pruneExpiredChildrenNoFollow(dir, System.currentTimeMillis() - Math.max(0L, ttlMs));
        return createUniqueSubdir(dir).toFile();
    }

    /** 校验 files/cache/share 为真实目录并按 NOFOLLOW_LINKS 清理过期诊断包（绝不跟随软链，R3-H04）。 */
    static File ensureRealLogShareDir(File filesDir, long cutoffMs) throws IOException {
        return ensureRealLogShareDir(filesDir, cutoffMs, ShareCodexHelper::isOldLogZipName);
    }

    static File ensureRealLogShareDir(File filesDir, long cutoffMs, java.util.function.Predicate<String> nameFilter) throws IOException {
        Path dir = ensureRealSubdir(filesDir, "cache", "share");
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path entry : ds) {
                try {
                    String name = entry.getFileName() == null ? "" : entry.getFileName().toString();
                    if (nameFilter == null || !nameFilter.test(name)) continue;
                    BasicFileAttributes attr = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attr.lastModifiedTime().toMillis() >= cutoffMs) continue;
                    if (attr.isSymbolicLink() || !attr.isDirectory()) Files.deleteIfExists(entry);
                } catch (IOException ignored) { /* 忽略单条过期诊断包清理失败 */ }
            }
        } catch (IOException ignored) { /* 忽略枚举过期诊断包失败 */ }
        return dir.toFile();
    }

    static void deletePathNoFollow(File target) {
        if (target != null) deleteNoFollow(target.toPath(), 1);
    }

    private static void requireRealDir(Path p) throws IOException {
        BasicFileAttributes attr = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attr.isSymbolicLink() || !attr.isDirectory()) {
            throw new IOException(Tr.t("建不了分享目录"));
        }
    }
}
