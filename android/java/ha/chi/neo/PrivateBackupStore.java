package ha.chi.neo;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.crypto.SecretKey;

/**
 * 应用私有目录的可移植加密备份（包含 workspace、Antigravity agy 私有目录 .gemini/antigravity-cli、
 * 会话、配置、凭据、首选项与数据库等；不碰 Android API，可在纯 JVM 上完整实测）。
 *
 * 格式 v2：固定头 + 密码校验值 + 加密清单 + 逐文件、逐块 AES-GCM 密文 + 结束标记。
 * 每块最多 4 MiB，独立 IV；路径、文件序号、块序号、偏移、块长和文件总大小都进 AAD。
 * 解密与完整性校验全部在私有暂存区完成后，才由独立恢复进程在跨进程文件锁内原子切换并留底旧数据。
 */
final class PrivateBackupStore {
    static final byte[] MAGIC = PrivateBackupCrypto.MAGIC;
    static final int VERSION = PrivateBackupCrypto.VERSION, KDF_ITERS = PrivateBackupCrypto.KDF_ITERS;
    static final int MAX_ENTRIES = PrivateBackupCrypto.MAX_ENTRIES, MAX_MANIFEST = PrivateBackupCrypto.MAX_MANIFEST;
    static final int MAX_PATH_BYTES = PrivateBackupCrypto.MAX_PATH_BYTES, MAX_SKIPPED = PrivateBackupCrypto.MAX_SKIPPED, MAX_ROOTS = PrivateBackupCrypto.MAX_ROOTS;
    static final int CHUNK = PrivateBackupCrypto.CHUNK;
    static final String WORK_NAME = PrivateBackupCrypto.WORK_NAME;
    private static final String WORK_LOCK = PrivateBackupCrypto.WORK_LOCK;
    private static final byte DIR = PrivateBackupCrypto.DIR, FILE = PrivateBackupCrypto.FILE, LINK = PrivateBackupCrypto.LINK, HARD = PrivateBackupCrypto.HARD;
    private static final byte RECORD_FILE = 70, RECORD_CHUNK = 67, RECORD_END = 69;
    private static final int BUFFER = 128 << 10;

    interface Progress { void on(long files, long totalFiles, long bytes, long totalBytes); }
    interface LockedAction { void run() throws Exception; }
    interface CommitObserver { void afterRoot(int index) throws Exception; }

    static final class Metadata {
        final String pkg, version, abi;
        final long createdAt;
        Metadata(String pkg, String version, String abi, long createdAt) {
            this.pkg = pkg; this.version = version; this.abi = abi; this.createdAt = createdAt;
        }
    }

    static final class Entry {
        String path, target = "";
        byte type;
        int mode;
        long mtime, size;
    }

    static final class Manifest {
        final List<Entry> entries = new ArrayList<>();
        final List<Entry> files = new ArrayList<>();
        final List<String> skipped = new ArrayList<>();
        long totalBytes;
    }

    static final class Work {
        final File dir, payload, old;
        final List<String> roots;
        final List<Boolean> hadOld = new ArrayList<>();
        int hardlinkCopies;
        Work(File dir, File payload, List<String> roots) {
            this.dir = dir; this.payload = payload; this.old = new File(dir, "old"); this.roots = roots;
        }
    }

    private PrivateBackupStore() {}

    static void exportTree(File root, OutputStream destination, char[] password, Metadata meta, Progress progress) throws Exception {
        PrivateBackupCrypto.requirePassword(password);
        Manifest m = new Manifest();
        FileTime rootMtime = Files.getLastModifiedTime(root.toPath(), LinkOption.NOFOLLOW_LINKS);
        Map<String, String> hardlinks = new HashMap<>();
        Set<String> paths = new HashSet<>();
        if (!root.isDirectory()) throw new IOException("备份根目录不存在");
        for (File f : children(root, "")) scan(root, f, f.getName(), m, paths, hardlinks, 0);
        validateManifest(m);   // 导出端也过同一份规则，不能写出自己以后读不了的包
        byte[] manifestPlain = PrivateBackupCrypto.manifestBytes(m);
        if (manifestPlain.length > MAX_MANIFEST) throw new IOException("备份清单过大");

        byte[] salt = PrivateBackupCrypto.random(16);
        byte[] checkIv = PrivateBackupCrypto.random(12);
        byte[] manifestIv = PrivateBackupCrypto.random(12);
        SecretKey key = PrivateBackupCrypto.derive(password, salt, KDF_ITERS);
        try {
            byte[] aad = PrivateBackupCrypto.headerAad(meta, salt);
            byte[] checkAad = PrivateBackupCrypto.concat(MAGIC, "key-check".getBytes(StandardCharsets.US_ASCII));
            byte[] check = PrivateBackupCrypto.crypt(true, key, checkIv, checkAad, PrivateBackupCrypto.KEY_CHECK);
            byte[] encryptedManifest = PrivateBackupCrypto.crypt(true, key, manifestIv, aad, manifestPlain);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(destination, BUFFER));
            out.write(MAGIC); out.writeInt(VERSION); out.writeInt(KDF_ITERS); out.write(salt);
            PrivateBackupCrypto.writeString(out, meta.pkg, 256);
            PrivateBackupCrypto.writeString(out, meta.version, 256);
            PrivateBackupCrypto.writeString(out, meta.abi, 64);
            out.writeLong(meta.createdAt);
            out.write(checkIv); PrivateBackupCrypto.writeBytes(out, check, 128);
            out.write(manifestIv); PrivateBackupCrypto.writeBytes(out, encryptedManifest, MAX_MANIFEST + 16);
            long doneBytes = 0;
            for (int i = 0; i < m.files.size(); i++) {
                Entry e = m.files.get(i);
                File f = PrivateBackupCrypto.resolve(root, e.path);
                Map<String, Object> before = PrivateBackupCrypto.unix(f, "unix:dev,ino,ctime,mode");
                BasicFileAttributes basicBefore = Files.readAttributes(f.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!basicBefore.isRegularFile() || basicBefore.size() != e.size
                        || Math.max(0L, basicBefore.lastModifiedTime().toMillis()) != e.mtime) {
                    throw new IOException("导出期间文件发生变化：" + e.path);
                }
                out.writeByte(RECORD_FILE); out.writeLong(e.size);
                long count = 0;
                int chunkIndex = 0;
                try (InputStream in = new BufferedInputStream(new FileInputStream(f), BUFFER)) {
                    while (count < e.size) {
                        int n = (int) Math.min(CHUNK, e.size - count);
                        byte[] plain = new byte[n];
                        PrivateBackupCrypto.readFully(in, plain);
                        byte[] iv = PrivateBackupCrypto.random(12);
                        byte[] enc = PrivateBackupCrypto.crypt(true, key, iv,
                            PrivateBackupCrypto.chunkAad(e.path, i, e.size, chunkIndex, count, n), plain);
                        Arrays.fill(plain, (byte) 0);
                        out.writeByte(RECORD_CHUNK); out.writeInt(n); out.write(iv); out.write(enc);
                        count += n; chunkIndex++;
                        if (progress != null) progress.on(i + (count == e.size ? 1 : 0), m.files.size(), doneBytes + count, m.totalBytes);
                    }
                }
                if (count != e.size) throw new IOException("导出期间文件变小：" + e.path);
                Map<String, Object> after = PrivateBackupCrypto.unix(f, "unix:dev,ino,ctime,mode");
                BasicFileAttributes basicAfter = Files.readAttributes(f.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!before.equals(after) || basicBefore.size() != basicAfter.size()
                        || !basicBefore.lastModifiedTime().equals(basicAfter.lastModifiedTime())
                        || !PrivateBackupCrypto.sameFileKey(basicBefore.fileKey(), basicAfter.fileKey())) {
                    throw new IOException("导出期间文件发生变化：" + e.path);
                }
                doneBytes += e.size;
                if (e.size == 0 && progress != null) progress.on(i + 1L, m.files.size(), doneBytes, m.totalBytes);
            }
            for (Entry e : m.entries) {
                Path p = PrivateBackupCrypto.resolve(root, e.path).toPath();
                if (e.type == DIR) {
                    if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
                            || Math.max(0L, Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis()) != e.mtime) {
                        throw new IOException("导出期间目录内容发生变化：" + e.path);
                    }
                } else if (e.type == FILE) {
                    BasicFileAttributes b = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!b.isRegularFile() || b.size() != e.size || Math.max(0L, b.lastModifiedTime().toMillis()) != e.mtime) {
                        throw new IOException("导出完成后复核发现文件已变化：" + e.path);
                    }
                }
            }
            if (!Files.getLastModifiedTime(root.toPath(), LinkOption.NOFOLLOW_LINKS).equals(rootMtime)) {
                throw new IOException("导出期间应用根目录发生变化");
            }
            out.writeByte(RECORD_END);
            out.flush();
        } finally { PrivateBackupCrypto.wipeKey(key); }
    }

    /** 解密到新的私有暂存树；返回时尚未碰 root 里的任何现有数据。 */
    static Work stage(InputStream source, File root, char[] password, String expectedPkg, String expectedAbi, Progress progress) throws Exception {
        PrivateBackupCrypto.requirePassword(password);
        File workRoot = new File(root, WORK_NAME);
        recoverPending(root);
        if (!workRoot.mkdirs() && !workRoot.isDirectory()) throw new IOException("建不了备份工作区");
        PrivateBackupCrypto.setMode(workRoot.toPath(), 0700);
        File dir = new File(workRoot, "restore-" + Long.toHexString(System.currentTimeMillis()) + "-" + Long.toHexString(new SecureRandom().nextLong()));
        File payload = new File(dir, "payload");
        if (!payload.mkdirs()) throw new IOException("建不了恢复暂存区");
        PrivateBackupCrypto.setMode(dir.toPath(), 0700);
        PrivateBackupCrypto.setMode(payload.toPath(), 0700);
        boolean ok = false;
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(source, BUFFER));
            int hardlinkCopies = 0;
            PrivateBackupCrypto.expect(in, MAGIC);
            if (in.readInt() != VERSION) throw new IOException("不支持的备份格式版本");
            int iterations = in.readInt();
            if (iterations != KDF_ITERS) throw new IOException("备份密钥参数不受支持");
            byte[] salt = new byte[16]; in.readFully(salt);
            Metadata meta = new Metadata(PrivateBackupCrypto.readString(in, 256), PrivateBackupCrypto.readString(in, 256),
                PrivateBackupCrypto.readString(in, 64), in.readLong());
            if (!expectedPkg.equals(meta.pkg)) throw new IOException("这个备份属于另一个应用包名");
            if (!expectedAbi.equals(meta.abi)) throw new IOException("备份的 CPU 架构与这台设备不同");
            byte[] checkIv = new byte[12]; in.readFully(checkIv);
            byte[] check = PrivateBackupCrypto.readBytes(in, 128);
            // 先完成密钥派生与密码校验，再读入清单密文，避免未认证大长度头触发预分配 OOM。
            SecretKey key = PrivateBackupCrypto.derive(password, salt, iterations);
            try {
                byte[] aad = PrivateBackupCrypto.headerAad(meta, salt);
                byte[] checkAad = PrivateBackupCrypto.concat(MAGIC, "key-check".getBytes(StandardCharsets.US_ASCII));
                try {
                    byte[] got = PrivateBackupCrypto.crypt(false, key, checkIv, checkAad, check);
                    if (!MessageDigest.isEqual(got, PrivateBackupCrypto.KEY_CHECK)) throw new IOException("密码错误或备份已损坏");
                } catch (GeneralSecurityException e) { throw new IOException("密码错误或备份已损坏"); }
                byte[] manifestIv = new byte[12]; in.readFully(manifestIv);
                byte[] encryptedManifest = PrivateBackupCrypto.readBytes(in, MAX_MANIFEST + 16);
                Manifest m;
                try { m = PrivateBackupCrypto.readManifest(PrivateBackupCrypto.crypt(false, key, manifestIv, aad, encryptedManifest)); }
                catch (GeneralSecurityException e) { throw new IOException("备份清单认证失败"); }
                validateManifest(m);
                long usable = root.getUsableSpace();
                if (usable < (512L << 20) || m.totalBytes > usable - (512L << 20)) {
                    throw new IOException("可用空间不足：恢复暂存副本之外还要保留 512 MB 余量");
                }
                for (Entry e : m.entries) if (e.type == DIR) Files.createDirectory(PrivateBackupCrypto.resolve(payload, e.path).toPath());
                long doneBytes = 0;
                for (int i = 0; i < m.files.size(); i++) {
                    Entry e = m.files.get(i);
                    if (in.readUnsignedByte() != RECORD_FILE) throw new IOException("备份文件记录不完整或顺序不符");
                    if (in.readLong() != e.size) throw new IOException("备份文件大小与清单不符");
                    File dst = PrivateBackupCrypto.resolve(payload, e.path);
                    long count = 0;
                    int chunkIndex = 0;
                    try (FileOutputStream out = new FileOutputStream(dst)) {
                        PrivateBackupCrypto.setMode(dst.toPath(), 0600);
                        while (count < e.size) {
                            int expected = (int) Math.min(CHUNK, e.size - count);
                            if (in.readUnsignedByte() != RECORD_CHUNK) throw new IOException("备份分块记录不完整或顺序不符");
                            int n = in.readInt();
                            if (n != expected) throw new IOException("备份分块长度与文件大小不符");
                            byte[] iv = new byte[12]; in.readFully(iv);
                            byte[] enc = new byte[n + 16]; in.readFully(enc);
                            byte[] plain;
                            try {
                                plain = PrivateBackupCrypto.crypt(false, key, iv,
                                    PrivateBackupCrypto.chunkAad(e.path, i, e.size, chunkIndex, count, n), enc);
                            } catch (GeneralSecurityException ex) {
                                throw new IOException("密码错误或文件分块认证失败：" + e.path);
                            }
                            if (plain.length != n) throw new IOException("解密后的分块大小不符：" + e.path);
                            out.write(plain); Arrays.fill(plain, (byte) 0); Arrays.fill(enc, (byte) 0);
                            count += n; chunkIndex++;
                            if (progress != null) progress.on(i + (count == e.size ? 1 : 0), m.files.size(), doneBytes + count, m.totalBytes);
                        }
                        out.getFD().sync();
                    }
                    doneBytes += e.size;
                    if (e.size == 0 && progress != null) progress.on(i + 1L, m.files.size(), doneBytes, m.totalBytes);
                }
                if (in.readUnsignedByte() != RECORD_END || in.read() != -1) throw new IOException("备份末尾不完整或有多余数据");
                long hardlinkCopyBytes = 0L;
                long hardlinkCopyCap = Math.max(PrivateBackupCrypto.HARDLINK_COPY_BASE_CAP, m.totalBytes);
                for (Entry e : m.entries) {
                    Path p = PrivateBackupCrypto.resolve(payload, e.path).toPath();
                    if (e.type == HARD) {
                        Path target = PrivateBackupCrypto.resolve(payload, e.target).toPath();
                        try { Files.createLink(p, target); }
                        catch (IOException | UnsupportedOperationException unsupported) {
                            // 部分 Android 内核/SELinux 策略拒绝硬链；退化为拷贝前须重验空间余量与放大上限，防硬链炸弹。
                            long targetSize = Files.size(target);
                            hardlinkCopyBytes = Math.addExact(hardlinkCopyBytes, targetSize);
                            long curUsable = root.getUsableSpace();
                            if (curUsable < (512L << 20) || targetSize > curUsable - (512L << 20)) {
                                throw new IOException("可用空间不足：硬链副本展开超出 512 MB 余量");
                            }
                            if (hardlinkCopyBytes > hardlinkCopyCap) {
                                throw new IOException("硬链退化复制体积超过安全上限");
                            }
                            Files.copy(target, p, StandardCopyOption.COPY_ATTRIBUTES); hardlinkCopies++;
                        }
                    } else if (e.type == LINK) {
                        Files.createSymbolicLink(p, new File(e.target).toPath());
                    }
                }
                // 最后才恢复权限与时间：只读目录不会挡住自己的子文件；软链不跟随。
                for (int i = m.entries.size() - 1; i >= 0; i--) {
                    Entry e = m.entries.get(i);
                    if (e.type == LINK) continue;
                    Path p = PrivateBackupCrypto.resolve(payload, e.path).toPath();
                    PrivateBackupCrypto.setMode(p, e.mode);
                    Files.setLastModifiedTime(p, FileTime.fromMillis(e.mtime));
                }
                List<String> roots = new ArrayList<>();
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(payload.toPath())) {
                    for (Path p : ds) roots.add(p.getFileName().toString());
                }
                Collections.sort(roots);
                if (roots.isEmpty()) throw new IOException("备份里没有任何可恢复的数据目录");
                Work work = new Work(dir, payload, roots);
                work.hardlinkCopies = hardlinkCopies;
                writeJournal(work, -1);
                ok = true;
                return work;
            } finally { PrivateBackupCrypto.wipeKey(key); }
        } finally { if (!ok) deleteTree(dir); }
    }

    /** 跨进程文件锁：主进程、独立恢复进程和兜底 Activity 可能同时存在。锁文件永不进入切换集。 */
    static void withLock(File root, LockedAction action) throws Exception {
        if (Files.isSymbolicLink(root.toPath()) || (!root.isDirectory() && !root.mkdirs())) throw new IOException("备份根目录不可用");
        File file = new File(root, WORK_LOCK);
        if (Files.isSymbolicLink(file.toPath())) throw new IOException("备份锁文件类型异常");
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw"); FileLock lock = raf.getChannel().lock()) {
            PrivateBackupCrypto.setMode(file.toPath(), 0600);
            action.run();
        }
    }

    static void commit(Work work) throws Exception { commit(work, null); }
    static synchronized void commit(Work work, CommitObserver observer) throws Exception {
        File root = work.dir.getParentFile().getParentFile();
        withLock(root, () -> commitLocked(work, observer));
    }

    static void commitLocked(Work work, CommitObserver observer) throws Exception {
        File root = work.dir.getParentFile().getParentFile();
        // 整体恢复须覆盖新旧顶层目录并集：当前多出来的持久目录也必须挪进留底，避免新旧数据库混用。
        Set<String> union = new HashSet<>(work.roots);
        File[] currentRoots = root.listFiles();
        if (currentRoots == null) throw new IOException("读不了当前应用根目录");
        for (File f : currentRoots) if (PrivateBackupCrypto.safeTop(f.getName())) union.add(f.getName());
        if (union.isEmpty() || union.size() > MAX_ROOTS) throw new IOException("恢复事务顶层目录数异常");
        work.roots.clear(); work.roots.addAll(union); Collections.sort(work.roots);
        work.hadOld.clear();
        for (String name : work.roots) work.hadOld.add(PrivateBackupCrypto.exists(PrivateBackupCrypto.safeRootChild(root, name)));
        writeJournal(work, 0);
        try {
            for (int i = 0; i < work.roots.size(); i++) {
                String name = work.roots.get(i);
                File current = PrivateBackupCrypto.safeRootChild(root, name);
                File staged = PrivateBackupCrypto.safeRootChild(work.payload, name);
                File old = PrivateBackupCrypto.safeRootChild(work.old, name);
                if (PrivateBackupCrypto.exists(current)) {
                    if (!work.old.mkdirs() && !work.old.isDirectory()) throw new IOException("建不了恢复留底目录");
                    PrivateBackupCrypto.move(current.toPath(), old.toPath());
                }
                if (PrivateBackupCrypto.exists(staged)) PrivateBackupCrypto.move(staged.toPath(), current.toPath());
                if (observer != null) observer.afterRoot(i);
            }
            writeJournal(work, 1);
        } catch (Exception e) {
            try {
                rollback(work);
                writeJournal(work, 2);
            } catch (Exception rollbackError) { e.addSuppressed(rollbackError); }
            throw e;
        }
    }

    static boolean hasPending(File root) { return PrivateBackupCrypto.exists(new File(root, WORK_NAME)); }

    /** 网关主线程无锁判别：仅当所有事务均已提交（state==1）且仅待迁移旧数据留底时放行。 */
    static boolean committedOnly(File root) {
        File wr = new File(root, WORK_NAME);
        if (Files.isSymbolicLink(wr.toPath()) || !wr.isDirectory()) return false;
        File[] jobs = wr.listFiles();
        if (jobs == null || jobs.length == 0) return false;
        try {
            for (File job : jobs) {
                File journal = new File(job, "journal.bin");
                if (Files.isSymbolicLink(job.toPath()) || !job.isDirectory()
                        || Files.isSymbolicLink(journal.toPath()) || !journal.isFile()) return false;
                if (readJournal(job).state != 1) return false;
            }
            return true;
        } catch (Exception malformed) { return false; }
    }

    static synchronized boolean recoverPending(File root) throws Exception {
        if (!hasPending(root)) return false;
        final boolean[] retained = { false };
        withLock(root, () -> { retained[0] = recoverPendingLocked(root); });
        return retained[0];
    }

    static boolean recoverPendingLocked(File root) throws Exception {
        File wr = new File(root, WORK_NAME);
        if (!wr.exists()) return false;
        if (Files.isSymbolicLink(wr.toPath()) || !wr.isDirectory()) throw new IOException("备份工作区类型异常");
        File[] jobs = wr.listFiles();
        if (jobs == null) throw new IOException("读不了备份工作区");
        boolean retained = false;
        for (File job : jobs) {
            File jf = new File(job, "journal.bin");
            if (!jf.isFile()) { deleteTree(job); continue; }
            Journal j = readJournal(job);
            Work w = new Work(job, new File(job, "payload"), j.roots);
            w.hadOld.addAll(j.hadOld);
            if (j.state == -1 || j.state == 2) deleteTree(job);
            else if (j.state == 0) { rollback(w); deleteTree(job); }
            else if (j.state == 1) {
                try { finishCommittedLocked(root, w); }
                catch (Exception deferred) { if (PrivateBackupCrypto.exists(w.old)) retained = true; }
            } else throw new IOException("恢复事务状态未知");
        }
        File[] left = wr.listFiles();
        if (left != null && left.length == 0) wr.delete();
        return retained;
    }

    static synchronized void finishCommitted(File root, Work work) throws Exception {
        withLock(root, () -> finishCommittedLocked(root, work));
    }

    static void finishCommittedLocked(File root, Work work) throws Exception {
        if (PrivateBackupCrypto.exists(work.old)) {
            File filesDir = new File(root, "files");
            File homeDir = new File(filesDir, "home");
            File base = new File(homeDir, ".ccapp-pre-restore");
            if (Files.isSymbolicLink(filesDir.toPath()) || Files.isSymbolicLink(homeDir.toPath())
                    || Files.isSymbolicLink(base.toPath())) {
                throw new IOException("恢复前数据留底路径含非法软链");
            }
            if (!base.mkdirs() && !Files.isDirectory(base.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("建不了恢复前数据留底目录");
            }
            PrivateBackupCrypto.setMode(base.toPath(), 0700);
            File dst = new File(base, work.dir.getName());
            PrivateBackupCrypto.move(work.old.toPath(), dst.toPath());
        }
        deleteTree(work.dir);
    }

    private static final class Journal {
        final int state; final List<String> roots; final List<Boolean> hadOld;
        Journal(int state, List<String> roots, List<Boolean> hadOld) { this.state = state; this.roots = roots; this.hadOld = hadOld; }
    }

    private static void writeJournal(Work work, int state) throws Exception {
        if (work.roots.isEmpty() || work.roots.size() > MAX_ROOTS) throw new IOException("恢复事务顶层目录数异常");
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bo);
        d.write(PrivateBackupCrypto.JOURNAL_MAGIC); d.writeInt(1); d.writeInt(state); d.writeInt(work.roots.size());
        for (int i = 0; i < work.roots.size(); i++) {
            PrivateBackupCrypto.writeString(d, work.roots.get(i), 256);
            d.writeBoolean(i < work.hadOld.size() && work.hadOld.get(i));
        }
        d.flush();
        File tmp = new File(work.dir, "journal.tmp"), dst = new File(work.dir, "journal.bin");
        try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(bo.toByteArray()); out.getFD().sync(); }
        PrivateBackupCrypto.moveReplace(tmp.toPath(), dst.toPath());
    }

    private static Journal readJournal(File dir) throws Exception {
        byte[] raw = Files.readAllBytes(new File(dir, "journal.bin").toPath());
        if (raw.length > 65536) throw new IOException("恢复事务记录过大");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
        PrivateBackupCrypto.expect(in, PrivateBackupCrypto.JOURNAL_MAGIC);
        if (in.readInt() != 1) throw new IOException("恢复事务记录版本未知");
        int state = in.readInt(), n = in.readInt();
        if (n <= 0 || n > MAX_ROOTS) throw new IOException("恢复事务目录数异常");
        List<String> roots = new ArrayList<>();
        List<Boolean> hadOld = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < n; i++) {
            String s = PrivateBackupCrypto.readString(in, 256); boolean had = in.readBoolean();
            if (!PrivateBackupCrypto.safeTop(s) || !seen.add(s)) throw new IOException("恢复事务路径异常");
            roots.add(s); hadOld.add(had);
        }
        if (in.read() != -1) throw new IOException("恢复事务记录有多余数据");
        return new Journal(state, roots, hadOld);
    }

    private static void rollback(Work work) throws Exception {
        File root = work.dir.getParentFile().getParentFile();
        Exception failure = null;
        for (int i = work.roots.size() - 1; i >= 0; i--) {
            String name = work.roots.get(i);
            File current = PrivateBackupCrypto.safeRootChild(root, name), staged = PrivateBackupCrypto.safeRootChild(work.payload, name), old = PrivateBackupCrypto.safeRootChild(work.old, name);
            try {
                boolean had = i < work.hadOld.size() && work.hadOld.get(i);
                if (PrivateBackupCrypto.exists(old)) {
                    if (PrivateBackupCrypto.exists(current)) deleteTree(current);
                    PrivateBackupCrypto.move(old.toPath(), current.toPath());
                } else if (!had && !PrivateBackupCrypto.exists(staged) && PrivateBackupCrypto.exists(current)) {
                    deleteTree(current);
                }
            } catch (Exception e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
        }
        if (failure != null) throw failure;
    }

    private static void scan(File root, File f, String rel, Manifest m, Set<String> paths, Map<String, String> hardlinks, int depth) throws Exception {
        if (depth > 256 || m.entries.size() >= MAX_ENTRIES) throw new IOException("目录层级或条目数超过备份上限");
        Path p = f.toPath();
        Map<String, Object> u = PrivateBackupCrypto.unix(f, "unix:dev,ino,mode,nlink");
        int kind = ((Number) u.get("mode")).intValue() & 0170000;
        if (kind == 0140000) { if (m.skipped.size() < MAX_SKIPPED) m.skipped.add(rel + " (socket)"); return; }
        Entry e = new Entry(); e.path = rel; e.mode = ((Number) u.get("mode")).intValue() & 0777;
        BasicFileAttributes b = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        e.mtime = Math.max(0L, b.lastModifiedTime().toMillis());
        if (b.isSymbolicLink()) {
            e.type = LINK; e.target = Files.readSymbolicLink(p).toString();
            if (e.target.getBytes(StandardCharsets.UTF_8).length > MAX_PATH_BYTES) throw new IOException("软链目标过长");
        } else if (b.isDirectory()) {
            e.type = DIR;
        } else if (b.isRegularFile()) {
            e.size = b.size();
            String id = u.get("dev") + ":" + u.get("ino");
            if (((Number) u.get("nlink")).longValue() > 1 && hardlinks.containsKey(id)) {
                e.type = HARD; e.target = hardlinks.get(id); e.size = 0;
            } else {
                e.type = FILE; m.files.add(e); m.totalBytes = Math.addExact(m.totalBytes, e.size);
                if (((Number) u.get("nlink")).longValue() > 1) hardlinks.put(id, rel);
            }
        } else {
            throw new IOException("不支持的特殊文件：" + rel);
        }
        if (!PrivateBackupCrypto.validPath(rel) || PrivateBackupCrypto.excluded(rel) || !paths.add(rel)) throw new IOException("备份路径异常：" + rel);
        if (rel.indexOf('/') < 0 && e.type == LINK) throw new IOException("顶层持久项不能是软链：" + rel);
        m.entries.add(e);
        if (e.type != DIR) return;
        for (File kid : children(f, rel)) scan(root, kid, rel + "/" + kid.getName(), m, paths, hardlinks, depth + 1);
    }

    private static List<File> children(File f, String rel) throws IOException {
        List<File> kids = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(f.toPath())) {
            for (Path kid : ds) {
                String child = rel.isEmpty() ? kid.getFileName().toString() : rel + "/" + kid.getFileName().toString();
                if (!PrivateBackupCrypto.excluded(child)) kids.add(kid.toFile());
            }
        }
        kids.sort(Comparator.comparing(File::getName));
        return kids;
    }

    static void validateManifest(Manifest m) throws Exception { PrivateBackupCrypto.validateManifest(m); }
    static void deleteTree(File f) throws IOException { PrivateBackupCrypto.deleteTree(f); }
}
