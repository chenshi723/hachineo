package ha.chi.neo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 跨包重定位 ZIP/JAR/JMOD 结构化重建与嵌套镜像冲突安全目录合并协作者：
 * - ZIP/JAR/JMOD 按条目重写文本/路径名/内嵌 ELF，遇损坏、不支持压缩法或无法重定位 ELF 时保留原件并显式拒绝；
 * - 嵌套镜像合并遵循：缺目标复制复核、同内容幂等、异内容仅受管+有备份才替换，否则保留双方并上报冲突。
 */
final class DevkitRelocArchive {
    private DevkitRelocArchive() {}

    private static final String[] ZIP_EXTS = { ".jmod", ".jar", ".zip", ".whl", ".egg", ".aar" };

    static final class ZipRelocResult {
        final int hits;
        final String sha256AndLen, beforeSha256AndLen, refusalKind, refusalMessage;

        ZipRelocResult(int hits, String sha, String before, String kind, String msg) {
            this.hits = hits;
            this.sha256AndLen = sha;
            this.beforeSha256AndLen = before;
            this.refusalKind = kind;
            this.refusalMessage = msg;
        }
    }

    static final ZipRelocResult ZIP_NO_HIT = new ZipRelocResult(0, null, null, null, null);

    static final class MoveContext {
        final File usrDir, backupDir;
        final Map<String, String> managedDigests;
        final List<Map<String, Object>> conflicts, entries;
        final MessageDigest sha;

        MoveContext(
            File usrDir, File backupDir, Map<String, String> managedDigests,
            List<Map<String, Object>> conflicts, List<Map<String, Object>> entries, MessageDigest sha
        ) {
            this.usrDir = usrDir; this.backupDir = backupDir;
            this.managedDigests = managedDigests != null ? managedDigests : Map.of();
            this.conflicts = conflicts; this.entries = entries; this.sha = sha;
        }

        String relOf(File f) {
            if (usrDir == null || f == null) return f != null ? f.getName() : "";
            Path up = usrDir.toPath().toAbsolutePath().normalize(), fp = f.toPath().toAbsolutePath().normalize();
            return fp.startsWith(up) ? up.relativize(fp).toString().replace(File.separatorChar, '/') : fp.toString();
        }

        boolean isManagedTarget(String rel, String actualShaLen) {
            String exp = rel != null ? managedDigests.get(rel) : null;
            return exp != null && exp.equals(actualShaLen);
        }

        void addConflict(String rel, String kind, File src, File dst, String msg) {
            if (conflicts == null) return;
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("rel", rel); c.put("kind", kind); c.put("message", msg);
            if (src != null) c.put("source", src.getPath());
            if (dst != null) c.put("target", dst.getPath());
            conflicts.add(c);
        }

        void recordEntry(String rel, String type, File src, File dst, String k1, String v1, String k2, String v2, String bak) {
            if (entries == null) return;
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("rel", rel); e.put("entryType", type);
            if (src != null) e.put("source", src.getPath());
            if (dst != null) e.put("target", dst.getPath());
            if (k1 != null && v1 != null) e.put(k1, v1);
            if (k2 != null && v2 != null) e.put(k2, v2);
            if (bak != null) e.put("backupPath", bak);
            entries.add(e);
        }
    }

    static boolean relocateZipEntry(
        File f, String rel, String appPkg, List<String[]> textPairs, List<String> prot,
        DevkitByteScanner.PairScanner elfScanner, boolean canRewriteElf, MessageDigest sha,
        BooleanSupplier shouldCancel, DevkitCrossPkgRelocator.RelocateStats stats
    ) throws IOException {
        ZipRelocResult zr = relocateZipArchive(f, appPkg, textPairs, prot, elfScanner, canRewriteElf, sha, shouldCancel);
        if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return false;
        if (zr.refusalKind != null) {
            DevkitRelocVerify.addIssue(stats.refusals, rel, zr.refusalKind, null, zr.refusalMessage);
            return false;
        }
        if (zr.hits <= 0) return false;
        stats.zipFiles++;
        stats.modified.add(rel);
        if (zr.sha256AndLen != null) stats.modifiedHashes.put(rel, zr.sha256AndLen);
        if (zr.beforeSha256AndLen != null) stats.beforeDigests.put(rel, zr.beforeSha256AndLen);
        DevkitRelocVerify.recordFileEntry(stats, rel, "zip", zr.beforeSha256AndLen, zr.sha256AndLen);
        return true;
    }

    static boolean relocateRegularEntry(
        File usrDir, File f, String rel, String name, long fileSize, String appPkg,
        DevkitNestedMirrorRelocator.MirrorSpec mirrorSpec, List<String[]> textPairs, List<String> prot,
        DevkitByteScanner.PairScanner elfScanner, boolean aliasVerified, boolean mayElf, boolean wantElf, boolean wantText,
        byte[] ioBuf, MessageDigest sha, BooleanSupplier shouldCancel, DevkitCrossPkgRelocator.RelocateStats stats
    ) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            int hdrLen = DevkitRelocIo.readFullyUpTo(in, ioBuf, 0, 4);
            if (DevkitByteScanner.isElfMagic(ioBuf, hdrLen)) {
                if (wantElf) {
                    DevkitRelocIo.ElfPatchResult res = DevkitRelocIo.patchElfFromOpenStream(
                        f, in, fileSize, ioBuf, hdrLen, elfScanner, sha, DevkitByteScanner.ELF_CHUNK_BYTES, shouldCancel);
                    if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) { stats.cancelled = true; return false; }
                    if (res.hits <= 0) return false;
                    stats.elfFiles++; stats.elfHits += res.hits; stats.modified.add(rel);
                    if (res.sha256AndLen != null) stats.modifiedHashes.put(rel, res.sha256AndLen);
                    if (res.beforeSha256AndLen != null) stats.beforeDigests.put(rel, res.beforeSha256AndLen);
                    DevkitRelocVerify.recordFileEntry(stats, rel, "elf", res.beforeSha256AndLen, res.sha256AndLen);
                    if (rel.startsWith("glibc/lib/") && name.contains(".so")) { stats.glibcLibs++; stats.glibcHits += res.hits; }
                    return true;
                }
                if (mayElf) {
                    in.close();
                    if (fileContainsForeignDevkitBytes(f, appPkg)) {
                        DevkitRelocVerify.addIssue(stats.refusals, rel, aliasVerified ? "elf_pkg_too_long" : "alias_unverified", null,
                            "ELF contains foreign devkit path without validated equal-length alias; original preserved");
                    }
                }
                return false;
            }
            if (!wantText) return false;
            byte[] data = fileSize <= ioBuf.length ? ioBuf : new byte[(int) fileSize];
            if (data != ioBuf) System.arraycopy(ioBuf, 0, data, 0, hdrLen);
            int dataLen = hdrLen + DevkitRelocIo.readFullyUpTo(in, data, hdrLen, data.length - hdrLen);
            if (DevkitRelocIo.isBinaryContent(data, dataLen)
                || (!DevkitNestedMirrorRelocator.isDpkgListPath(rel) && !DevkitByteScanner.DATA_PREFIX_SCANNER.containsAny(data, dataLen))) {
                return false;
            }
            String text = new String(data, 0, dataLen, StandardCharsets.ISO_8859_1), updated = text;
            if (DevkitNestedMirrorRelocator.isDpkgListPath(rel) && mirrorSpec != null) {
                updated = DevkitNestedMirrorRelocator.rewriteDpkgListContent(usrDir, text, mirrorSpec);
            } else if (containsAnyForeignPkg(text, appPkg)) {
                updated = DevkitRelocIo.replaceIdempotentMulti(text, textPairs, prot);
            }
            if (updated.equals(text)) return false;
            String beforeDigest = DevkitRelocIo.sha256Hex(sha, data, 0, dataLen) + " " + dataLen;
            byte[] outBytes = updated.getBytes(StandardCharsets.ISO_8859_1);
            in.close();
            DevkitRelocIo.writeAtomicPreserveMode(f, outBytes, 0, outBytes.length);
            if (rel.startsWith("lib/python") && rel.endsWith(".py")) invalidatePythonPycacheFor(f);
            String afterDigest = DevkitRelocIo.sha256Hex(sha, outBytes, 0, outBytes.length) + " " + outBytes.length;
            stats.textFiles++; stats.modified.add(rel);
            stats.modifiedHashes.put(rel, afterDigest); stats.beforeDigests.put(rel, beforeDigest);
            DevkitRelocVerify.recordFileEntry(stats, rel, "text", beforeDigest, afterDigest);
            return true;
        }
    }

    private static boolean containsAnyForeignPkg(String text, String appPkg) {
        for (String srcPkg : DevkitCrossPkgRelocator.FOREIGN_DEVKIT_PKGS) if (!srcPkg.equals(appPkg) && text.contains(srcPkg)) return true;
        return false;
    }

    static boolean looksLikeZip(String name) {
        if (name == null || name.isEmpty()) return false;
        String low = name.toLowerCase(Locale.ROOT);
        for (String ext : ZIP_EXTS) if (low.endsWith(ext)) return true;
        return false;
    }

    static ZipRelocResult relocateZipArchive(
        File zipFile, String appPkg, List<String[]> textPairs, List<String> protectedPrefixes,
        DevkitByteScanner.PairScanner elfScanner, boolean elfRelocatable, MessageDigest sha, BooleanSupplier shouldCancel
    ) throws IOException {
        if (zipFile == null || !zipFile.isFile() || DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return ZIP_NO_HIT;
        long origLen = zipFile.length();
        if (origLen < 22L || origLen > (64L << 20)) {
            return origLen < 22L ? new ZipRelocResult(0, null, null, "zip_corrupt", "archive too short") : ZIP_NO_HIT;
        }
        byte[] hdr = new byte[8];
        try (InputStream hin = new FileInputStream(zipFile)) { DevkitRelocIo.readFullyUpTo(hin, hdr, 0, 8); }
        int base = isZipLoc(hdr, 0) ? 0 : (hdr[0] == 'J' && hdr[1] == 'M' && isZipLoc(hdr, 4) ? 4 : -1);
        if (base < 0) return new ZipRelocResult(0, null, null, "zip_corrupt", "missing ZIP/JMOD signature");

        File tmpStrip = null;
        try {
            File openFile = zipFile;
            if (base == 4) {
                tmpStrip = new File(zipFile.getParentFile(), ".reloc-tmp-jmod-" + zipFile.getName() + "-" + System.nanoTime());
                byte[] full = Files.readAllBytes(zipFile.toPath());
                Files.write(tmpStrip.toPath(), Arrays.copyOfRange(full, 4, full.length));
                openFile = tmpStrip;
            }
            List<ZipEntry> entries = new ArrayList<>();
            List<String> newNames = new ArrayList<>();
            List<byte[]> newPayloads = new ArrayList<>();
            int totalHits = 0;
            try (ZipFile zf = new ZipFile(openFile, StandardCharsets.UTF_8)) {
                for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                    if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return ZIP_NO_HIT;
                    ZipEntry e = en.nextElement();
                    int method = e.getMethod();
                    if (method != ZipEntry.STORED && method != ZipEntry.DEFLATED) {
                        return new ZipRelocResult(0, null, null, "zip_unsupported_method", "unsupported method=" + method);
                    }
                    byte[] data;
                    try (InputStream ein = zf.getInputStream(e)) { data = readAllBytes(ein); }
                    String name = e.getName();
                    String rewName = rewriteZipEntryName(name, textPairs, protectedPrefixes);
                    if (rewName != null && !rewName.equals(name)) { name = rewName; totalHits++; }
                    if (!e.isDirectory() && data.length > 0) {
                        if (DevkitByteScanner.isElfMagic(data, data.length)) {
                            if (elfRelocatable && elfScanner != null && elfScanner.count > 0) {
                                totalHits += elfScanner.patchRegion(data, data.length, data.length, true, true);
                            } else if (containsForeignDevkitBytes(data, data.length, appPkg)) {
                                return new ZipRelocResult(0, null, null, "zip_elf_unrelocatable",
                                    "embedded ELF cannot be relocated: " + e.getName());
                            }
                        } else if (!DevkitCrossPkgRelocator.isBinaryContent(data, data.length)
                                && textPairs != null && DevkitByteScanner.DATA_PREFIX_SCANNER.containsAny(data, data.length)) {
                            String text = new String(data, StandardCharsets.ISO_8859_1);
                            String upd = DevkitCrossPkgRelocator.replaceIdempotentMulti(text, textPairs, protectedPrefixes);
                            if (!upd.equals(text)) { data = upd.getBytes(StandardCharsets.ISO_8859_1); totalHits++; }
                        }
                    }
                    entries.add(e);
                    newNames.add(name);
                    newPayloads.add(data);
                }
            } catch (ZipException ze) {
                return new ZipRelocResult(0, null, null, "zip_corrupt", "corrupt ZIP archive: " + ze.getMessage());
            }
            if (totalHits == 0 || DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return ZIP_NO_HIT;

            String beforeDigest = DevkitRelocIo.sha256File(zipFile, new byte[65536], sha) + " " + origLen;
            ByteArrayOutputStream baos = new ByteArrayOutputStream((int) origLen + 256);
            if (base == 4) baos.write(hdr, 0, 4);
            try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
                for (int i = 0; i < entries.size(); i++) {
                    ZipEntry orig = entries.get(i);
                    byte[] payload = newPayloads.get(i);
                    ZipEntry next = new ZipEntry(newNames.get(i));
                    next.setMethod(orig.getMethod());
                    if (orig.getTime() >= 0) next.setTime(orig.getTime());
                    if (orig.getExtra() != null) next.setExtra(orig.getExtra());
                    if (orig.getComment() != null) next.setComment(orig.getComment());
                    if (orig.getMethod() == ZipEntry.STORED) {
                        CRC32 crc = new CRC32();
                        crc.update(payload);
                        next.setSize(payload.length);
                        next.setCompressedSize(payload.length);
                        next.setCrc(crc.getValue());
                    }
                    zos.putNextEntry(next);
                    if (payload.length > 0) zos.write(payload);
                    zos.closeEntry();
                }
            }
            byte[] rebuilt = baos.toByteArray();
            DevkitRelocIo.writeAtomicPreserveMode(zipFile, rebuilt, 0, rebuilt.length);
            return new ZipRelocResult(
                totalHits, DevkitRelocIo.sha256Hex(sha, rebuilt, 0, rebuilt.length) + " " + rebuilt.length, beforeDigest, null, null);
        } finally {
            DevkitRelocIo.deleteQuietly(tmpStrip);
        }
    }

    private static boolean isZipLoc(byte[] b, int off) {
        return b[off] == 0x50 && b[off + 1] == 0x4b && b[off + 2] == 0x03 && b[off + 3] == 0x04;
    }

    private static String rewriteZipEntryName(String name, List<String[]> textPairs, List<String> protectedPrefixes) {
        if (textPairs == null || name == null || !name.contains("data/")) return null;
        if (name.startsWith("/")) return DevkitCrossPkgRelocator.rewriteForeignPath(name, textPairs, protectedPrefixes);
        String rew = DevkitCrossPkgRelocator.rewriteForeignPath("/" + name, textPairs, protectedPrefixes);
        return rew != null && rew.startsWith("/") ? rew.substring(1) : rew;
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        try (InputStream src = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[8192];
            for (int n; (n = src.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    static boolean containsForeignDevkitBytes(byte[] buf, int len, String appPkg) {
        if (!DevkitByteScanner.DATA_PREFIX_SCANNER.containsAny(buf, len)) return false;
        String s = new String(buf, 0, len, StandardCharsets.ISO_8859_1);
        for (String fp : DevkitCrossPkgRelocator.FOREIGN_DEVKIT_PKGS) {
            if (!fp.equals(appPkg) && (s.contains("/data/data/" + fp + "/files/") || s.contains("/data/user/0/" + fp + "/files/"))) {
                return true;
            }
        }
        return false;
    }

    static boolean fileContainsForeignDevkitBytes(File f, String appPkg) throws IOException {
        byte[] buf = new byte[65536];
        int carry = 0;
        try (InputStream in = new FileInputStream(f)) {
            while (true) {
                int n = in.read(buf, carry, buf.length - carry);
                if (n < 0) return carry > 0 && containsForeignDevkitBytes(buf, carry, appPkg);
                int total = carry + n;
                if (containsForeignDevkitBytes(buf, total, appPkg)) return true;
                carry = Math.min(64, total);
                System.arraycopy(buf, total - carry, buf, 0, carry);
            }
        }
    }

    // ── 嵌套镜像冲突安全目录合并（缺目标复制复核 / 同内容幂等 / 受管备份替换 / 未受管保留冲突）──

    private static boolean prepareNonDirTarget(File target) {
        if (!DevkitRelocIo.isRealDir(target)) return true;
        try { Files.delete(target.toPath()); return true; }
        catch (IOException ignored) { /* 碰撞目标为非空目录，保留双方并上报冲突 */ return false; }
    }

    static int mergeMoveDirNoSymlinkRename(
        File srcDir, File dstDir, List<String[]> textPairs, List<String> protectedPrefixes, MoveContext ctx
    ) throws IOException {
        Path sp = srcDir.toPath().toAbsolutePath().normalize();
        Path dp = dstDir.toPath().toAbsolutePath().normalize();
        if (sp.equals(dp) || dp.startsWith(sp) || sp.startsWith(dp) || !DevkitRelocIo.isRealDir(srcDir)) return 0;
        if (Files.exists(dp, LinkOption.NOFOLLOW_LINKS) && !DevkitRelocIo.isRealDir(dstDir)) {
            if (ctx != null) ctx.addConflict(ctx.relOf(dstDir), "dir_collision", srcDir, dstDir, "destination exists and is not a directory");
            return 0;
        }
        if (!dstDir.isDirectory() && !dstDir.mkdirs()) return 0;
        MessageDigest sha = ctx != null && ctx.sha != null ? ctx.sha : DevkitRelocIo.newSha256();
        byte[] hashBuf = new byte[65536];
        int moved = 0;
        File[] kids = srcDir.listFiles();
        if (kids != null) {
            for (File k : kids) {
                Path kp = k.toPath();
                File target = new File(dstDir, k.getName());
                Path tp = target.toPath();
                BasicFileAttributes attrs;
                try { attrs = Files.readAttributes(kp, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
                catch (IOException ignored) { /* 并发消失或无权读取跳过 */ continue; }
                if (attrs.isDirectory()) {
                    if (Files.exists(tp, LinkOption.NOFOLLOW_LINKS) && !DevkitRelocIo.isRealDir(target)) {
                        if (ctx != null) ctx.addConflict(ctx.relOf(target), "dir_collision", k, target, "directory collides with non-directory");
                        continue;
                    }
                    moved += mergeMoveDirNoSymlinkRename(k, target, textPairs, protectedPrefixes, ctx);
                } else if (!prepareNonDirTarget(target)) {
                    if (ctx != null) ctx.addConflict(ctx.relOf(target), "dir_collision", k, target, "non-empty directory blocks destination");
                } else if (attrs.isSymbolicLink()) {
                    moved += mergeMoveSymlink(k, kp, target, tp, textPairs, protectedPrefixes, ctx);
                } else {
                    moved += mergeMoveRegularFile(k, kp, target, tp, sha, hashBuf, ctx);
                }
            }
        }
        try { Files.deleteIfExists(srcDir.toPath()); } catch (IOException ignored) { /* 目录非空时保留 */ }
        return moved;
    }

    private static int mergeMoveSymlink(
        File src, Path sp, File dst, Path dp, List<String[]> textPairs, List<String> protectedPrefixes, MoveContext ctx
    ) throws IOException {
        String oldLt = Files.readSymbolicLink(sp).toString();
        String rew = textPairs != null ? DevkitCrossPkgRelocator.rewriteForeignPath(oldLt, textPairs, protectedPrefixes) : null;
        String newLt = rew != null ? rew : oldLt;
        if (Files.exists(dp, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isSymbolicLink(dp)) {
                if (ctx != null) ctx.addConflict(ctx.relOf(dst), "content_conflict_unmanaged", src, dst, "symlink collides with regular file");
                return 0;
            }
            String existingLt = Files.readSymbolicLink(dp).toString();
            if (newLt.equals(existingLt)) { Files.deleteIfExists(sp); return 1; }
            String exRew = textPairs != null ? DevkitCrossPkgRelocator.rewriteForeignPath(existingLt, textPairs, protectedPrefixes) : null;
            if (exRew == null || !exRew.equals(newLt)) {
                if (ctx != null) ctx.addConflict(ctx.relOf(dst), "symlink_conflict", src, dst, "existing symlink differs: " + existingLt);
                return 0;
            }
        }
        DevkitCrossPkgRelocator.replaceSymlinkSafe(dst, newLt);
        if (!newLt.equals(Files.readSymbolicLink(dp).toString())) {
            if (ctx != null) ctx.addConflict(ctx.relOf(dst), "symlink_verify_failed", src, dst, "symlink readback mismatch");
            return 0;
        }
        Files.deleteIfExists(sp);
        if (ctx != null) ctx.recordEntry(ctx.relOf(dst), "mirror_symlink", src, dst, "oldLinkTarget", oldLt, "newLinkTarget", newLt, null);
        return 1;
    }

    private static int mergeMoveRegularFile(
        File src, Path sp, File dst, Path dp, MessageDigest sha, byte[] hashBuf, MoveContext ctx
    ) throws IOException {
        String rel = ctx != null ? ctx.relOf(dst) : dst.getName();
        if (!Files.exists(dp, LinkOption.NOFOLLOW_LINKS)) {
            String d = DevkitRelocIo.copyAndVerifyFile(src, dst, sha);
            Files.deleteIfExists(sp);
            if (ctx != null) ctx.recordEntry(rel, "mirror_file", src, dst, "beforeDigest", d, "afterDigest", d, null);
            return 1;
        }
        if (Files.isSymbolicLink(dp)) {
            if (ctx != null) ctx.addConflict(rel, "content_conflict_unmanaged", src, dst, "regular file collides with symlink");
            return 0;
        }
        String srcDigest = DevkitRelocIo.sha256File(src, hashBuf, sha) + " " + src.length();
        String dstDigest = DevkitRelocIo.sha256File(dst, hashBuf, sha) + " " + dst.length();
        if (srcDigest.equals(dstDigest)) { Files.deleteIfExists(sp); return 1; }
        if (ctx != null && ctx.isManagedTarget(rel, dstDigest) && ctx.backupDir != null) {
            File bak = new File(ctx.backupDir, rel + ".bak." + System.nanoTime());
            DevkitRelocIo.copyAndVerifyFile(dst, bak, sha);
            String after = DevkitRelocIo.copyAndVerifyFile(src, dst, sha);
            Files.deleteIfExists(sp);
            ctx.recordEntry(rel, "mirror_file", src, dst, "beforeDigest", dstDigest, "afterDigest", after, bak.getPath());
            return 1;
        }
        if (ctx != null) ctx.addConflict(rel, "content_conflict_unmanaged", src, dst, "unmanaged target has different content; both preserved");
        return 0;
    }

    static void pruneEmptyAncestorsUpTo(File start, File stopExclusive) {
        Path stop = stopExclusive.toPath().toAbsolutePath().normalize();
        for (File cur = start; cur != null; cur = cur.getParentFile()) {
            Path cp = cur.toPath().toAbsolutePath().normalize();
            if (cp.equals(stop) || !cp.startsWith(stop)) break;
            try { if (Files.exists(cp, LinkOption.NOFOLLOW_LINKS)) Files.delete(cp); }
            catch (IOException ignored) { /* 遇到非空目录停止向上清理 */ break; }
        }
    }

    /** 删除与重定位 .py 对应的 __pycache__/*.pyc|.pyo 及同级 .pyc/.pyo 缓存，迫使 Python 重新编译新路径（绝不跟随软链目录或软链文件）。 */
    static void invalidatePythonPycacheFor(File pyFile) {
        if (pyFile == null) return;
        String name = pyFile.getName();
        if (!name.endsWith(".py") || name.length() <= 3) return;
        String stem = name.substring(0, name.length() - 3);
        File parent = pyFile.getParentFile();
        if (parent == null || Files.isSymbolicLink(parent.toPath())) return;
        for (String ext : new String[] { ".pyc", ".pyo" }) {
            Path sib = new File(parent, stem + ext).toPath();
            try { if (Files.isRegularFile(sib, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(sib); }
            catch (IOException ignored) { /* 清理同级旧字节码失败可忽略 */ }
        }
        File pycacheDir = new File(parent, "__pycache__");
        Path pcPath = pycacheDir.toPath();
        if (Files.isSymbolicLink(pcPath) || !pycacheDir.isDirectory()) return;
        Path pcReal;
        try { pcReal = pcPath.toRealPath(); }
        catch (IOException ignored) { /* 无法规范化 __pycache__ 目录时跳过 */ return; }
        File[] cached = pycacheDir.listFiles();
        if (cached == null) return;
        for (File cf : cached) {
            String cn = cf.getName();
            if ((cn.endsWith(".pyc") || cn.endsWith(".pyo"))
                && (cn.equals(stem + ".pyc") || cn.equals(stem + ".pyo") || cn.startsWith(stem + "."))) {
                Path cp = cf.toPath();
                try {
                    if (Files.isRegularFile(cp, LinkOption.NOFOLLOW_LINKS) && cp.toRealPath().startsWith(pcReal)) {
                        Files.deleteIfExists(cp);
                    }
                } catch (IOException ignored) { /* 清理 __pycache__ 陈旧字节码失败可忽略 */ }
            }
        }
    }

    /** 若 __pycache__ 字节码内残留异包路径且上级目录存在对应 .py 源码，则删除陈旧缓存交由运行期重建。 */
    static boolean deleteStaleForeignPyc(File pycFile, String appPkg) {
        if (pycFile == null || !Files.isRegularFile(pycFile.toPath(), LinkOption.NOFOLLOW_LINKS) || DevkitCrossPkgRelocator.isNativeOrEmpty(appPkg)) return false;
        File cacheDir = pycFile.getParentFile();
        File srcDir = cacheDir != null && "__pycache__".equals(cacheDir.getName()) && !Files.isSymbolicLink(cacheDir.toPath()) ? cacheDir.getParentFile() : null;
        if (srcDir == null || !srcDir.isDirectory() || Files.isSymbolicLink(srcDir.toPath())) return false;
        String cn = pycFile.getName();
        int dot = cn.indexOf('.');
        if (dot <= 0 || !new File(srcDir, cn.substring(0, dot) + ".py").isFile()) return false;
        try {
            return fileContainsForeignDevkitBytes(pycFile, appPkg) && Files.deleteIfExists(pycFile.toPath());
        } catch (IOException ignored) { /* 读删陈旧 pyc 失败不阻塞主流程 */ return false; }
    }

    private static List<Map<String, Object>> copyTxEntries(Map<String, Object> tx) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (tx == null || !(tx.get("entries") instanceof List<?> prev)) return out;
        for (Object o : prev) if (o instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) if (e.getKey() != null) copy.put(String.valueOf(e.getKey()), e.getValue());
            out.add(copy);
        }
        return out;
    }

    /** 针对早期 ALGORITHM_REV < 4 已落 MARKER_V2 的既有安装，事务性补齐 lib/python* 文本重定位与陈旧 __pycache__ 清理。 */
    static boolean healPythonStdlibIfNeeded(File usrDir, File homeDir, String appPkg, BooleanSupplier shouldCancel) throws IOException {
        Map<String, Object> tx = DevkitCrossPkgRelocator.readTransactionState(usrDir);
        int prevRev = tx != null && tx.get("algorithmRev") instanceof Number ? ((Number) tx.get("algorithmRev")).intValue() : 0;
        String prevPhase = tx != null && tx.get("phase") instanceof String p ? p : "";
        if (prevRev >= DevkitCrossPkgRelocator.ALGORITHM_REV && !"healing".equals(prevPhase)) return true;
        if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return false;
        File pending = new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2_PENDING);
        boolean pendingExistedBefore = pending.exists();
        boolean recoveringHeal = "healing".equals(prevPhase) || pendingExistedBefore;
        DevkitCrossPkgRelocator.RelocationPlan plan = DevkitCrossPkgRelocator.createPlan("ha.chi.neo", appPkg, usrDir, null);
        List<Map<String, Object>> prevEntries = copyTxEntries(tx);
        Map<String, String[]> prevProven = DevkitRelocVerify.loadProvenTxDigests(usrDir);
        File[] libKids = new File(usrDir, "lib").listFiles();
        List<File> pyDirs = new ArrayList<>();
        if (libKids != null) for (File k : libKids) if (k.isDirectory() && !Files.isSymbolicLink(k.toPath()) && k.getName().startsWith("python")) pyDirs.add(k);
        DevkitCrossPkgRelocator.RelocateStats stats = new DevkitCrossPkgRelocator.RelocateStats();
        List<Map<String, Object>> merged = prevEntries;
        if (!pyDirs.isEmpty()) {
            File resolvedHome = homeDir != null ? homeDir : (usrDir.getParentFile() != null ? new File(usrDir.getParentFile(), "home") : null);
            List<String[]> textPairs = DevkitCrossPkgRelocator.buildTextPairs(usrDir, resolvedHome, appPkg);
            if (textPairs.isEmpty()) return true;
            byte[] pendBytes = (appPkg + "\n").getBytes(StandardCharsets.UTF_8);
            DevkitRelocIo.writeAtomicPreserveMode(pending, pendBytes, 0, pendBytes.length);
            DevkitRelocVerify.persistTransactionState(usrDir, plan, "healing", prevRev, prevEntries, null, null);
            List<String> prot = new ArrayList<>(4);
            DevkitCrossPkgRelocator.addDataAliasPaths(prot, DevkitCrossPkgRelocator.stripTrailingSlashes(usrDir.getPath()));
            if (resolvedHome != null) DevkitCrossPkgRelocator.addDataAliasPaths(prot, DevkitCrossPkgRelocator.stripTrailingSlashes(resolvedHome.getPath()));
            MessageDigest sha = DevkitRelocIo.newSha256();
            byte[] ioBuf = new byte[DevkitByteScanner.ELF_CHUNK_BYTES];
            ArrayDeque<String> dirs = new ArrayDeque<>();
            for (File pd : pyDirs) dirs.push("lib/" + pd.getName());
            while (!dirs.isEmpty()) {
                if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return false;
                String relDir = dirs.pop();
                File[] kids = new File(usrDir, relDir).listFiles();
                if (kids == null) continue;
                for (File f : kids) {
                    if (DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return false;
                    String name = f.getName();
                    if (name.startsWith(".reloc-lnk-") || name.startsWith(".reloc-tmp-")) {
                        try { Files.deleteIfExists(f.toPath()); } catch (IOException ignored) { /* 清理历史残留临时文件 */ }
                        continue;
                    }
                    BasicFileAttributes attrs;
                    try { attrs = Files.readAttributes(f.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
                    catch (IOException ignored) { /* 并发消失条目跳过 */ continue; }
                    String rel = relDir + "/" + name;
                    if (attrs.isDirectory()) { dirs.push(rel); continue; }
                    if (!attrs.isRegularFile()) continue;
                    long sz = attrs.size();
                    if (DevkitCrossPkgRelocator.isPythonBytecodeRel(rel) && sz > 0L && sz <= DevkitCrossPkgRelocator.MAX_TEXT_RELOC_BYTES) {
                        deleteStaleForeignPyc(f, appPkg); continue;
                    }
                    if (sz > 0L && sz <= DevkitCrossPkgRelocator.MAX_TEXT_RELOC_BYTES && DevkitCrossPkgRelocator.isRelocatablePythonTextPath(rel)) {
                        relocateRegularEntry(usrDir, f, rel, name, sz, appPkg, null,
                            textPairs, prot, null, true, false, false, true, ioBuf, sha, shouldCancel, stats);
                        if (stats.cancelled) return false;
                    }
                }
            }
            merged = new ArrayList<>(prevEntries.size() + stats.entries.size());
            merged.addAll(prevEntries); merged.addAll(stats.entries);
            if (!stats.entries.isEmpty()) {
                DevkitRelocVerify.persistTransactionState(usrDir, plan, "healing", prevRev, merged, stats, null);
            }
            if (recoveringHeal || !stats.modified.isEmpty()) {
                List<Map<String, Object>> baselineConflicts = new ArrayList<>();
                boolean rebased = DevkitRelocVerify.rebaseAllManifests(usrDir, resolvedHome, appPkg, stats.modified, stats.modifiedHashes,
                    stats.beforeDigests, prevProven, recoveringHeal, DevkitCrossPkgRelocator::isRelocatablePythonTextPath,
                    null, shouldCancel, baselineConflicts);
                if (!rebased || DevkitCrossPkgRelocator.isCancelled(shouldCancel)) return false;
                if (!baselineConflicts.isEmpty()) stats.conflicts.addAll(baselineConflicts);
            }
        }
        boolean failed = stats.hasConflictsOrRefusals();
        DevkitRelocVerify.persistTransactionState(
            usrDir, plan, failed ? "failed" : "committed", failed ? prevRev : DevkitCrossPkgRelocator.ALGORITHM_REV, merged, stats, null);
        if (!failed) Files.deleteIfExists(pending.toPath());
        return !failed;
    }
}
