package ha.chi.neo;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * 跨包重定位底层 I/O 协作者：
 * - OS FileLock + JVM ReentrantLock 排他锁（活跃持锁超 2 分钟绝不按年龄强抢）；
 * - ELF 小/大文件流式补丁与单遍 SHA-256 计算；
 * - 复制复核、fsync 原子落盘与 POSIX 权限保留。
 */
final class DevkitRelocIo {
    private DevkitRelocIo() {}

    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final ConcurrentHashMap<String, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

    static final class ElfPatchResult {
        final int hits;
        final String sha256AndLen;
        final String beforeSha256AndLen;

        ElfPatchResult(int hits, String sha256AndLen) { this(hits, sha256AndLen, null); }

        ElfPatchResult(int hits, String sha256AndLen, String beforeSha256AndLen) {
            this.hits = hits;
            this.sha256AndLen = sha256AndLen;
            this.beforeSha256AndLen = beforeSha256AndLen;
        }
    }

    static final ElfPatchResult NO_HIT = new ElfPatchResult(0, null, null);

    /** 排他重定位锁：JVM ReentrantLock + OS FileLock；活锁永不按年龄强抢，仅回收无活锁的超时纯标记文件。 */
    static final class RelocLock implements AutoCloseable {
        private final File markerFile;
        private final File flockFile;
        private final RandomAccessFile raf;
        private final FileChannel channel;
        private final FileLock fileLock;
        private final ReentrantLock jvmLock;
        private boolean closed;

        RelocLock(File markerFile, File flockFile, RandomAccessFile raf, FileChannel channel, FileLock fileLock, ReentrantLock jvmLock) {
            this.markerFile = markerFile;
            this.flockFile = flockFile;
            this.raf = raf;
            this.channel = channel;
            this.fileLock = fileLock;
            this.jvmLock = jvmLock;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            deleteQuietly(markerFile);
            try { if (fileLock != null && fileLock.isValid()) fileLock.release(); } catch (IOException ignored) { /* 释放 OS 锁忽略关闭错误 */ }
            try { if (channel != null) channel.close(); } catch (IOException ignored) { /* 关闭锁通道忽略错误 */ }
            try { if (raf != null) raf.close(); } catch (IOException ignored) { /* 关闭锁句柄忽略错误 */ }
            deleteQuietly(flockFile);
            jvmLock.unlock();
        }
    }

    static RelocLock tryAcquireExclusiveLock(File markerFile, long staleMs) throws IOException {
        if (markerFile == null) return null;
        File parent = markerFile.getParentFile();
        if (parent == null || Files.isSymbolicLink(parent.toPath())) return null;
        if (!parent.exists() && !parent.mkdirs()) return null;
        if (!isRealDir(parent) || Files.isSymbolicLink(markerFile.toPath())) return null;
        File flockFile = new File(parent, markerFile.getName() + ".flock");
        if (Files.isSymbolicLink(flockFile.toPath())) return null;

        String key;
        try { key = parent.getCanonicalPath() + File.separator + markerFile.getName(); }
        catch (IOException e) { key = markerFile.getAbsolutePath(); }
        ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(key, k -> new ReentrantLock());
        if (!jvmLock.tryLock()) return null;

        RandomAccessFile raf = null;
        FileChannel ch = null;
        FileLock fl = null;
        boolean ok = false;
        try {
            if (markerFile.isFile() && isExternallyFileLocked(markerFile)) return null;
            raf = new RandomAccessFile(flockFile, "rw");
            ch = raf.getChannel();
            try { fl = ch.tryLock(); } catch (OverlappingFileLockException ignored) { /* 同进程其他通道已持锁 */ return null; }
            if (fl == null) return null;
            if (!markerFile.createNewFile()) {
                if (Files.isSymbolicLink(markerFile.toPath())) return null;
                long lm = markerFile.lastModified();
                if (lm <= 0L || (System.currentTimeMillis() - lm) <= staleMs) return null;
                Files.deleteIfExists(markerFile.toPath());
                if (!markerFile.createNewFile()) return null;
            }
            byte[] meta = ("pid=" + currentPid() + "\nts=" + System.currentTimeMillis() + "\n").getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(markerFile)) {
                fos.write(meta);
                fos.flush();
                fos.getFD().sync();
            }
            ok = true;
            return new RelocLock(markerFile, flockFile, raf, ch, fl, jvmLock);
        } finally {
            if (!ok) {
                try { if (fl != null && fl.isValid()) fl.release(); } catch (IOException ignored) { /* 回滚释放 OS 锁 */ }
                try { if (ch != null) ch.close(); } catch (IOException ignored) { /* 回滚关闭锁通道 */ }
                try { if (raf != null) raf.close(); } catch (IOException ignored) { /* 回滚关闭句柄 */ }
                jvmLock.unlock();
            }
        }
    }

    private static String currentPid() {
        try {
            long pid = Long.parseLong(new File("/proc/self").getCanonicalFile().getName());
            if (pid > 0L) return Long.toString(pid);
        } catch (Throwable ignored) { /* 无法读取 /proc/self 时回落 Process.myPid */ }
        try {
            int p = android.os.Process.myPid();
            if (p > 0) return Integer.toString(p);
        } catch (Throwable ignored) { /* 无法获取 PID 返回 0 */ }
        return "0";
    }

    private static boolean isExternallyFileLocked(File f) {
        try (RandomAccessFile probe = new RandomAccessFile(f, "rw"); FileChannel ch = probe.getChannel()) {
            FileLock test = ch.tryLock();
            if (test == null) return true;
            test.release();
            return false;
        } catch (OverlappingFileLockException e) {
            return true;
        } catch (IOException ignored) { /* 无法以读写打开探测时交由伴生 flock 判定 */ return false; }
    }

    static boolean isRealDir(File f) {
        if (f == null) return false;
        try { return Files.readAttributes(f.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory(); }
        catch (IOException ignored) { /* 非目录或不可读 */ return false; }
    }

    static List<File> listModuleDirs(File usrDir) {
        List<File> out = new ArrayList<>();
        File[] mods = new File(usrDir, "libexec/devkit/modules").listFiles();
        if (mods != null) for (File d : mods) if (d.isDirectory()) out.add(d);
        return out;
    }

    static List<File[]> manifestPairs(File usrDir) {
        List<File[]> pairs = new ArrayList<>();
        pairs.add(new File[] { new File(usrDir, "libexec/devkit/MANIFEST"), new File(usrDir, ".devkit-manifest") });
        for (File d : listModuleDirs(usrDir)) pairs.add(new File[] { new File(d, "MANIFEST"), new File(d, "MANIFEST.local") });
        return pairs;
    }

    static ElfPatchResult patchElfFromOpenStream(
        File target, InputStream in, long fileSize, byte[] ioBuf, int hdrLen,
        DevkitByteScanner.PairScanner scanner, MessageDigest sha, int chunkSize
    ) throws IOException {
        return patchElfFromOpenStream(target, in, fileSize, ioBuf, hdrLen, scanner, sha, chunkSize, null);
    }

    static ElfPatchResult patchElfFromOpenStream(
        File target, InputStream in, long fileSize, byte[] ioBuf, int hdrLen,
        DevkitByteScanner.PairScanner scanner, MessageDigest sha, int chunkSize, BooleanSupplier shouldCancel
    ) throws IOException {
        if (scanner.count == 0 || isCancelled(shouldCancel)) return NO_HIT;
        int overlap = scanner.overlapBytes();
        int effectiveChunk = Math.max(overlap + 1, Math.min(chunkSize, ioBuf.length - overlap));
        if (fileSize <= effectiveChunk) {
            int len = hdrLen + readFullyUpTo(in, ioBuf, hdrLen, ioBuf.length - hdrLen);
            if (isCancelled(shouldCancel)) return NO_HIT;
            if (len < ioBuf.length) {
                byte[] orig = Arrays.copyOf(ioBuf, len);
                int hits = scanner.patchRegion(ioBuf, len, len, true, true);
                if (hits == 0 || isCancelled(shouldCancel)) return NO_HIT;
                String beforeDigest = sha256Hex(sha, orig, 0, len) + " " + len;
                in.close();
                writeAtomicPreserveMode(target, ioBuf, 0, len);
                return new ElfPatchResult(hits, sha256Hex(sha, ioBuf, 0, len) + " " + len, beforeDigest);
            }
            return patchLargeElfStream(target, in, ioBuf, len, scanner, sha, effectiveChunk, overlap, shouldCancel);
        }
        return patchLargeElfStream(target, in, ioBuf, hdrLen, scanner, sha, effectiveChunk, overlap, shouldCancel);
    }

    private static ElfPatchResult patchLargeElfStream(
        File target, InputStream in, byte[] ioBuf, int prefilled,
        DevkitByteScanner.PairScanner scanner, MessageDigest sha, int chunkSize, int overlap, BooleanSupplier shouldCancel
    ) throws IOException {
        int bufLimit = Math.min(ioBuf.length, chunkSize + overlap);
        int carry = prefilled, startOffset = 0, totalHits = 0;
        long cleanPrefixBytes = 0L, writtenBytes = 0L;
        File tmp = null;
        FileOutputStream out = null;
        boolean needMove = false, moved = false, execFallback = false;
        Set<PosixFilePermission> perms = null;
        String beforeDigest = null;
        try {
            while (true) {
                if (isCancelled(shouldCancel)) return NO_HIT;
                int valid = carry;
                boolean eof = false;
                while (valid < bufLimit) {
                    int n = in.read(ioBuf, valid, bufLimit - valid);
                    if (n < 0) { eof = true; break; }
                    valid += n;
                }
                int scanLimit = eof ? valid : Math.max(0, valid - overlap);
                long packed = scanLimit > startOffset
                    ? scanner.patchRegionPacked(ioBuf, startOffset, scanLimit, valid, eof, true) : 0L;
                int hits = DevkitByteScanner.PairScanner.unpackHits(packed);
                int lastEnd = DevkitByteScanner.PairScanner.unpackLastEnd(packed);
                if (out == null) {
                    if (hits == 0) {
                        cleanPrefixBytes += scanLimit;
                        if (eof) return NO_HIT;
                        int tail = valid - scanLimit;
                        if (tail > 0) System.arraycopy(ioBuf, scanLimit, ioBuf, 0, tail);
                        carry = tail;
                        startOffset = 0;
                        continue;
                    }
                    beforeDigest = sha256File(target, new byte[65536], newSha256()) + " " + target.length();
                    perms = readPosixPerms(target.toPath());
                    execFallback = target.canExecute();
                    tmp = new File(target.getParentFile(), ".reloc-tmp-" + target.getName() + "-" + System.nanoTime());
                    out = new FileOutputStream(tmp);
                    sha.reset();
                    if (cleanPrefixBytes > 0L) {
                        copyPrefixAndHash(target, cleanPrefixBytes, out, sha);
                        writtenBytes += cleanPrefixBytes;
                    }
                }
                totalHits += hits;
                if (scanLimit > 0) {
                    out.write(ioBuf, 0, scanLimit);
                    sha.update(ioBuf, 0, scanLimit);
                    writtenBytes += scanLimit;
                }
                if (eof) { needMove = totalHits > 0 && !isCancelled(shouldCancel); break; }
                int tail = valid - scanLimit;
                if (tail > 0) System.arraycopy(ioBuf, scanLimit, ioBuf, 0, tail);
                carry = tail;
                startOffset = lastEnd > scanLimit ? Math.min(tail, lastEnd - scanLimit) : 0;
            }
            if (out != null) { out.flush(); out.getFD().sync(); out.close(); out = null; }
            in.close();
            if (!needMove) return NO_HIT;
            applyPosixPerms(tmp, perms, execFallback);
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            fsyncDir(target.getParentFile());
            moved = true;
            return new ElfPatchResult(totalHits, toHex(sha.digest()) + " " + writtenBytes, beforeDigest);
        } finally {
            if (out != null) { try { out.close(); } catch (Throwable ignored) { /* 忽略关闭错误以继续清理临时文件 */ } }
            if (!moved) deleteQuietly(tmp);
        }
    }

    static String copyAndVerifyFile(File src, File dst, MessageDigest sha) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null) parent.mkdirs();
        Set<PosixFilePermission> perms = readPosixPerms(src.toPath());
        boolean execFallback = src.canExecute(), moved = false;
        File tmp = new File(parent, ".reloc-tmp-" + dst.getName() + "-" + System.nanoTime());
        byte[] buf = new byte[65536];
        try {
            sha.reset();
            long written = 0L;
            try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(tmp)) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    sha.update(buf, 0, n);
                    written += n;
                }
                out.flush();
                out.getFD().sync();
            }
            String srcHash = toHex(sha.digest());
            if (tmp.length() != written || !srcHash.equals(sha256File(tmp, buf, sha))) {
                throw new IOException("copy verification mismatch for " + dst.getName());
            }
            applyPosixPerms(tmp, perms, execFallback);
            Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
            fsyncDir(parent);
            moved = true;
            return srcHash + " " + written;
        } finally {
            if (!moved) deleteQuietly(tmp);
        }
    }

    private static void copyPrefixAndHash(File src, long byteCount, OutputStream out, MessageDigest sha) throws IOException {
        byte[] copyBuf = new byte[65536];
        long rem = byteCount;
        try (InputStream pin = new FileInputStream(src)) {
            while (rem > 0L) {
                int n = pin.read(copyBuf, 0, (int) Math.min(copyBuf.length, rem));
                if (n <= 0) throw new IOException("unexpected EOF copying clean prefix: " + src.getName());
                out.write(copyBuf, 0, n);
                sha.update(copyBuf, 0, n);
                rem -= n;
            }
        }
    }

    static int estimateManifestFileCount(File usrDir) {
        if (usrDir == null || !usrDir.isDirectory()) return 0;
        int total = 0;
        byte[] buf = new byte[16384];
        for (File[] p : manifestPairs(usrDir)) {
            if (p[1].isFile() || p[0].isFile()) total += countNewlines(p[1].isFile() ? p[1] : p[0], buf);
        }
        return total;
    }

    private static int countNewlines(File f, byte[] buf) {
        int lines = 0;
        try (InputStream in = new FileInputStream(f)) {
            for (int n; (n = in.read(buf)) > 0; ) for (int i = 0; i < n; i++) if (buf[i] == '\n') lines++;
        } catch (IOException ignored) { /* 无法读取清单时按 0 计 */ }
        return lines;
    }

    static MessageDigest newSha256() throws IOException {
        try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    static String sha256Hex(MessageDigest md, byte[] buf, int off, int len) {
        md.reset();
        md.update(buf, off, len);
        return toHex(md.digest());
    }

    static String sha256File(File f, byte[] buf, MessageDigest md) throws IOException {
        md.reset();
        try (InputStream in = new FileInputStream(f)) {
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
        }
        return toHex(md.digest());
    }

    static String toHex(byte[] digest) {
        char[] out = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            int v = digest[i] & 0xff;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0f];
        }
        return new String(out);
    }

    static int readFullyUpTo(InputStream in, byte[] buf, int off, int maxLen) throws IOException {
        int total = 0;
        while (total < maxLen) {
            int n = in.read(buf, off + total, maxLen - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    static Set<PosixFilePermission> readPosixPerms(Path p) {
        try { return Files.getPosixFilePermissions(p); } catch (Exception ignored) { /* 非 POSIX 回落 canExecute */ return null; }
    }

    static void applyPosixPerms(File f, Set<PosixFilePermission> perms, boolean execFallback) {
        if (perms != null) {
            try { Files.setPosixFilePermissions(f.toPath(), perms); } catch (Exception ignored) { /* 保留默认权限 */ }
        } else if (execFallback) {
            f.setExecutable(true, false);
        }
    }

    private static boolean isCancelled(BooleanSupplier shouldCancel) {
        return shouldCancel != null && shouldCancel.getAsBoolean();
    }

    static void deleteQuietly(File f) {
        if (f != null) { try { f.delete(); } catch (Throwable ignored) { /* 清理临时文件忽略异常 */ } }
    }

    static void fsyncDir(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        try (FileChannel ch = FileChannel.open(dir.toPath(), StandardOpenOption.READ)) { ch.force(true); }
        catch (IOException ignored) { /* 部分文件系统不支持目录 fsync 时降级忽略 */ }
    }

    static void writeAtomicPreserveMode(File target, byte[] data, int off, int len) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        Set<PosixFilePermission> perms = readPosixPerms(target.toPath());
        boolean execFallback = target.canExecute(), moved = false;
        File tmp = new File(parent, ".reloc-tmp-" + target.getName() + "-" + System.nanoTime());
        try {
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(data, off, len);
                o.flush();
                o.getFD().sync();
            }
            applyPosixPerms(tmp, perms, execFallback);
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            fsyncDir(parent);
            moved = true;
        } finally {
            if (!moved) deleteQuietly(tmp);
        }
    }

    // ── 路径/文本/ELF 规则与无软链 rename 搬移辅助 ─────────────────────────────

    static void moveEntryNoSymlinkRename(File src, File dst, boolean replaceExisting) throws IOException {
        Path sp = src.toPath(), dp = dst.toPath();
        if (sp.equals(dp)) return;
        if (Files.isSymbolicLink(sp)) {
            Path target = Files.readSymbolicLink(sp);
            if (replaceExisting) Files.deleteIfExists(dp);
            Files.createSymbolicLink(dp, target);
            Files.delete(sp);
            return;
        }
        if (replaceExisting) {
            if (Files.isSymbolicLink(dp)) Files.deleteIfExists(dp);
            Files.move(sp, dp, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.move(sp, dp);
        }
    }

    static String stripTrailingSlashes(String s) {
        int end = s.length();
        while (end > 1 && s.charAt(end - 1) == '/') end--;
        return s.substring(0, end);
    }

    static String rewriteForeignPath(String linkTarget, List<String[]> textPairs, List<String> prot) {
        for (String p : prot) if (linkTarget.equals(p) || linkTarget.startsWith(p + "/")) return null;
        for (String[] pair : textPairs) {
            if (linkTarget.equals(pair[0]) || linkTarget.startsWith(pair[0] + "/")) {
                return pair[1] + linkTarget.substring(pair[0].length());
            }
        }
        return null;
    }

    static String replaceIdempotentMulti(String text, List<String[]> pairs, List<String> prot) {
        int len = text.length(), pos = 0;
        StringBuilder sb = null;
        while (pos < len) {
            int bestIdx = -1;
            String[] bestPair = null;
            for (String[] pair : pairs) {
                int idx = text.indexOf(pair[0], pos);
                if (idx >= 0 && (bestIdx < 0 || idx < bestIdx || (idx == bestIdx && pair[0].length() > bestPair[0].length()))) {
                    bestIdx = idx; bestPair = pair;
                }
            }
            if (bestIdx < 0) { if (sb != null) sb.append(text, pos, len); break; }
            int bestProtIdx = -1, bestProtLen = 0;
            for (String p : prot) {
                int idx = text.indexOf(p, pos);
                if (idx >= 0 && idx <= bestIdx && (bestProtIdx < 0 || idx < bestProtIdx || (idx == bestProtIdx && p.length() > bestProtLen))) {
                    bestProtIdx = idx; bestProtLen = p.length();
                }
            }
            if (bestProtIdx >= 0) { if (sb != null) sb.append(text, pos, bestProtIdx + bestProtLen); pos = bestProtIdx + bestProtLen; continue; }
            int endIdx = bestIdx + bestPair[0].length();
            if (endIdx < len && !isTextBoundaryChar(text.charAt(endIdx))) { if (sb != null) sb.append(text, pos, endIdx); pos = endIdx; continue; }
            if (sb == null) sb = new StringBuilder(len + 64);
            sb.append(text, pos, bestIdx).append(bestPair[1]);
            pos = endIdx;
        }
        return sb != null ? sb.toString() : text;
    }

    private static boolean isTextBoundaryChar(char c) {
        return !((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-');
    }

    static boolean isBinaryContent(byte[] b, int len) {
        if (DevkitByteScanner.isElfMagic(b, len)) return true;
        if (len > 32 && b[len - 4] == 'G' && b[len - 3] == 'B' && b[len - 2] == 'M' && b[len - 1] == 'B') return true;
        for (int i = 0; i < len; i++) if (b[i] == 0) return true;
        return false;
    }

    static List<String[]> buildTextPairs(File usrDir, File resolvedHome, String appPkg) {
        String targetUsr = stripTrailingSlashes(usrDir.getPath());
        File rh = resolvedHome != null ? resolvedHome : (usrDir.getParentFile() != null ? new File(usrDir.getParentFile(), "home") : null);
        String targetHome = rh != null ? stripTrailingSlashes(rh.getPath()) : null;
        List<String[]> pairs = new ArrayList<>();
        for (String srcPkg : DevkitCrossPkgRelocator.FOREIGN_DEVKIT_PKGS) {
            if (srcPkg.equals(appPkg)) continue;
            pairs.add(new String[] { "/data/user/0/" + srcPkg + "/files/usr", targetUsr });
            pairs.add(new String[] { "/data/data/" + srcPkg + "/files/usr", targetUsr });
            if (targetHome != null) {
                pairs.add(new String[] { "/data/user/0/" + srcPkg + "/files/home", targetHome });
                pairs.add(new String[] { "/data/data/" + srcPkg + "/files/home", targetHome });
            }
        }
        return pairs;
    }

    static List<byte[][]> buildElfPairs(String appPkg) {
        List<byte[][]> pairs = new ArrayList<>();
        if (!DevkitCrossPkgRelocator.isPureAsciiPkg(appPkg)) return pairs;
        int pkgBytes = DevkitCrossPkgRelocator.utf8ByteLength(appPkg);
        String usrTail = pkgBytes == DevkitCrossPkgRelocator.SRC_PKG_LEN ? "files/usr" : DevkitCrossPkgRelocator.shortUsrName(appPkg);
        String homeTail = pkgBytes == DevkitCrossPkgRelocator.SRC_PKG_LEN ? "files/home" : DevkitCrossPkgRelocator.shortHomeName(appPkg);
        if (usrTail != null && homeTail != null) {
            for (String srcPkg : DevkitCrossPkgRelocator.FOREIGN_DEVKIT_PKGS) {
                if (srcPkg.equals(appPkg)) continue;
                addEqualPair(pairs, "/data/data/" + srcPkg + "/files/usr", "/data/data/" + appPkg + "/" + usrTail);
                addEqualPair(pairs, "/data/user/0/" + srcPkg + "/files/usr", "/data/user/0/" + appPkg + "/" + usrTail);
                addEqualPair(pairs, "/data/data/" + srcPkg + "/files/home", "/data/data/" + appPkg + "/" + homeTail);
                addEqualPair(pairs, "/data/user/0/" + srcPkg + "/files/home", "/data/user/0/" + appPkg + "/" + homeTail);
            }
            if (pkgBytes > DevkitCrossPkgRelocator.SRC_PKG_LEN) {
                String legacy = DevkitCrossPkgRelocator.glibcEqualLenReplacement(appPkg);
                String clean = "/data/data/" + appPkg + "/" + usrTail + "/glibc";
                if (legacy != null && !legacy.equals(clean)) addEqualPair(pairs, legacy, clean);
            }
            return pairs;
        }
        String glibcEtc = DevkitCrossPkgRelocator.glibcEtcEqualLenReplacement(appPkg);
        if (glibcEtc != null) {
            for (String srcPkg : DevkitCrossPkgRelocator.FOREIGN_DEVKIT_PKGS) {
                if (!srcPkg.equals(appPkg)) addEqualPair(pairs, "/data/data/" + srcPkg + "/files/usr/glibc/etc", glibcEtc);
            }
        }
        return pairs;
    }

    static void addEqualPair(List<byte[][]> pairs, String from, String to) {
        byte[] a = from.getBytes(StandardCharsets.UTF_8);
        byte[] b = to.getBytes(StandardCharsets.UTF_8);
        if (a.length == b.length) pairs.add(new byte[][] { a, b });
    }

    static final class ProgressReporter {
        private static final int FILE_STRIDE = 2000;
        private static final long INTERVAL_NS = 350_000_000L;
        private final DevkitCrossPkgRelocator.ProgressListener listener;
        private final int total;
        private int processed, rewritten, lastReported;
        private long lastReportNs;

        ProgressReporter(DevkitCrossPkgRelocator.ProgressListener listener, int total) {
            this.listener = listener;
            this.total = total;
        }
        void emitStart() { lastReportNs = System.nanoTime(); listener.onProgress(0, total, 0); }
        void emitDone() { emitNow(System.nanoTime()); }
        void heartbeat() { long now = System.nanoTime(); if (now - lastReportNs >= INTERVAL_NS) emitNow(now); }

        void onFile(boolean didRewrite, boolean forceTimeCheck) {
            processed++;
            if (didRewrite) rewritten++;
            if (processed - lastReported >= FILE_STRIDE) emitNow(System.nanoTime());
            else if (forceTimeCheck || (processed & 63) == 0) heartbeat();
        }

        private void emitNow(long nowNs) {
            lastReported = processed;
            lastReportNs = nowNs;
            listener.onProgress(processed, total, rewritten);
        }
    }
}
