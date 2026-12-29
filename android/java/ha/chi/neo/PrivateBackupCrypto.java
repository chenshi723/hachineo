package ha.chi.neo;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;

/**
 * 私有数据加密备份的密码学、二进制编解码与底层文件原语（纯 JVM，零 Android API 依赖）。
 * 从 PrivateBackupStore 拆出以保持每个根包文件 ≤ 600 行，并确保主机单测无需 android.jar。
 */
final class PrivateBackupCrypto {
    static final byte[] MAGIC = "HNPRIVBK".getBytes(StandardCharsets.US_ASCII);
    static final byte[] JOURNAL_MAGIC = "HNRESTOR".getBytes(StandardCharsets.US_ASCII);
    static final byte[] KEY_CHECK = "hachineo private backup key check v1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] FILE_AAD = "hachineo-backup-file-chunk-v2".getBytes(StandardCharsets.US_ASCII);
    static final int VERSION = 2, KDF_ITERS = 600000, CHUNK = 4 << 20, MAX_PATH_BYTES = 4096;
    static final int MAX_ENTRIES = 2000000, MAX_MANIFEST = 128 << 20, MAX_SKIPPED = 4096, MAX_ROOTS = 256;
    static final long HARDLINK_COPY_BASE_CAP = 8L << 20;
    static final String WORK_NAME = ".hachineo-backup-work", WORK_LOCK = WORK_NAME + ".lock";
    static final byte DIR = 1, FILE = 2, LINK = 3, HARD = 4;

    private PrivateBackupCrypto() {}

    private static boolean keepHomeCachePath(String p) {
        return p.equals("files/home/.cache")
                || p.equals("files/home/.cache/ccapp-agy-usage-state.json")
                || p.equals("files/home/.cache/ccapp-agy-usage-journal.json")
                || p.equals("files/home/.cache/ccapp-backfill-applied.json")
                || p.equals("files/home/.cache/ccapp-agy-usage-shards")
                || p.startsWith("files/home/.cache/ccapp-agy-usage-shards/")
                || p.equals("files/home/.cache/ccapp-codex-usage-state.json")
                || p.equals("files/home/.cache/ccapp-codex-usage-journal.json")
                || p.equals("files/home/.cache/ccapp-codex-usage-shards")
                || p.startsWith("files/home/.cache/ccapp-codex-usage-shards/");
    }

    static boolean excluded(String p) {
        if (p.equals("cache") || p.startsWith("cache/") || p.equals("code_cache") || p.startsWith("code_cache/")
                || p.equals("files/cache") || p.startsWith("files/cache/")
                || p.equals("lib") || p.startsWith("lib/")
                || p.equals("us") || p.startsWith("us/")
                || p.equals("hom") || p.startsWith("hom/")
                || p.equals("u") || p.startsWith("u/")
                || p.equals("h") || p.startsWith("h/")
                || p.equals("hm") || p.startsWith("hm/")
                || p.equals(WORK_NAME) || p.startsWith(WORK_NAME + "/") || p.equals(WORK_LOCK)
                || p.equals("files/.gateway.pid")
                || p.equals("files/home/.ccapp-pre-restore") || p.startsWith("files/home/.ccapp-pre-restore/")
                || p.equals("files/usr/tmp") || p.startsWith("files/usr/tmp/")
                || ((p.equals("files/home/.cache") || p.startsWith("files/home/.cache/")) && !keepHomeCachePath(p))
                || p.equals("files/home/.ccapp-trash") || p.startsWith("files/home/.ccapp-trash/")
                || p.equals("files/home/.codnexture/shards") || p.startsWith("files/home/.codnexture/shards/")
                || p.equals("files/home/.codnexture/staging") || p.startsWith("files/home/.codnexture/staging/")
                || p.equals("files/home/.codnexture/dl-cache") || p.startsWith("files/home/.codnexture/dl-cache/")
                || p.equals("files/home/.codnexture/state/install.lock")
                || p.equals("files/home/.codnexture/state/leases") || p.startsWith("files/home/.codnexture/state/leases/")
                || p.equals("files/home/.codex/log") || p.startsWith("files/home/.codex/log/")
                || p.equals("files/home/.run-active")
                || p.equals("files/devkit-stage") || p.startsWith("files/devkit-stage/")
                || p.equals("files/loader-bin") || p.startsWith("files/loader-bin/")) return true;
        if (p.startsWith("files/") && p.indexOf('/', 6) < 0 && (p.endsWith(".part") || p.endsWith(".part.seg"))) return true;
        return false;
    }

    static boolean validPath(String p) {
        if (p == null || p.isEmpty() || p.startsWith("/") || p.indexOf('\0') >= 0
                || p.getBytes(StandardCharsets.UTF_8).length > MAX_PATH_BYTES) return false;
        String[] parts = p.split("/", -1);
        for (String s : parts) if (s.isEmpty() || s.equals(".") || s.equals("..")) return false;
        return true;
    }

    static boolean safeTop(String s) {
        return validPath(s) && s.indexOf('/') < 0 && !excluded(s) && !s.equals(".ccapp-pre-restore");
    }

    static File safeRootChild(File root, String name) throws IOException {
        if (!safeTop(name)) throw new IOException("恢复事务含非法目录名");
        return new File(root, name);
    }

    static File resolve(File root, String rel) throws IOException {
        if (!validPath(rel)) throw new IOException("非法相对路径");
        File f = new File(root, rel);
        if (!f.toPath().normalize().equals(root.toPath().resolve(rel).normalize())) throw new IOException("路径越界");
        return f;
    }

    static byte[] manifestBytes(PrivateBackupStore.Manifest m) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bo);
        out.writeInt(1); out.writeInt(m.entries.size()); out.writeLong(m.totalBytes);
        for (PrivateBackupStore.Entry e : m.entries) {
            writeString(out, e.path, MAX_PATH_BYTES);
            out.writeByte(e.type); out.writeInt(e.mode); out.writeLong(e.mtime); out.writeLong(e.size);
            if (e.type == LINK || e.type == HARD) writeString(out, e.target, MAX_PATH_BYTES);
        }
        out.writeInt(m.skipped.size());
        for (String s : m.skipped) writeString(out, s, MAX_PATH_BYTES + 16);
        out.flush(); return bo.toByteArray();
    }

    static PrivateBackupStore.Manifest readManifest(byte[] raw) throws IOException {
        if (raw.length > MAX_MANIFEST) throw new IOException("备份清单过大");
        DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(raw));
        if (in.readInt() != 1) throw new IOException("备份清单版本未知");
        int n = in.readInt();
        if (n <= 0 || n > MAX_ENTRIES) throw new IOException("备份清单条目数异常");
        PrivateBackupStore.Manifest m = new PrivateBackupStore.Manifest();
        long total = in.readLong();
        for (int i = 0; i < n; i++) {
            PrivateBackupStore.Entry e = new PrivateBackupStore.Entry();
            e.path = readString(in, MAX_PATH_BYTES);
            e.type = in.readByte(); e.mode = in.readInt(); e.mtime = in.readLong(); e.size = in.readLong();
            if (e.type == FILE) m.files.add(e);
            if (e.type == LINK || e.type == HARD) e.target = readString(in, MAX_PATH_BYTES);
            m.entries.add(e);
        }
        int ns = in.readInt();
        if (ns < 0 || ns > MAX_SKIPPED) throw new IOException("备份排除清单异常");
        for (int i = 0; i < ns; i++) m.skipped.add(readString(in, MAX_PATH_BYTES + 16));
        long sum = 0; for (PrivateBackupStore.Entry e : m.files) sum = Math.addExact(sum, e.size);
        if (in.read() != -1 || total != sum || total < 0) throw new IOException("备份清单总大小不符");
        m.totalBytes = total;
        return m;
    }

    static void validateManifest(PrivateBackupStore.Manifest m) throws Exception {
        java.util.Map<String, PrivateBackupStore.Entry> all = new java.util.HashMap<>();
        Set<String> regular = new HashSet<>();
        long sum = 0;
        int roots = 0;
        for (PrivateBackupStore.Entry e : m.entries) {
            if (!validPath(e.path) || excluded(e.path) || all.put(e.path, e) != null) throw new IOException("备份含非法或重复路径");
            if (e.type != DIR && e.type != FILE && e.type != LINK && e.type != HARD) throw new IOException("备份含未知文件类型");
            if ((e.mode & ~0777) != 0 || e.mtime < 0 || e.size < 0) throw new IOException("备份文件元数据异常");
            if (e.type != FILE && e.size != 0) throw new IOException("非普通文件不能声明文件体");
            if (e.path.equals("files") || e.path.equals("files/home") || e.path.equals("files/app")
                    || e.path.equals("files/home/.cache") || e.path.equals("files/home/.ccapp-pre-restore")) {
                if (e.type != DIR || (e.mode & 0700) != 0700) {
                    throw new IOException("应用文件与留底路径的父级必须是可读写真实目录");
                }
            }
            int slash = e.path.lastIndexOf('/');
            if (slash >= 0) {
                PrivateBackupStore.Entry parent = all.get(e.path.substring(0, slash));
                if (parent == null || parent.type != DIR) throw new IOException("父目录未先出现或不是目录");
            } else {
                if (!safeTop(e.path)) throw new IOException("备份顶层目录异常");
                if (e.type == LINK) throw new IOException("顶层持久项不能是软链");
                if (++roots > MAX_ROOTS) throw new IOException("备份顶层目录数超过上限");
            }
            if (e.type == FILE) { regular.add(e.path); sum = Math.addExact(sum, e.size); }
            if (e.type == HARD && (!validPath(e.target) || !regular.contains(e.target))) throw new IOException("硬链目标必须是已恢复的明文普通文件");
            if (e.type == LINK && e.target.isEmpty()) throw new IOException("软链目标不能为空");
        }
        if (sum != m.totalBytes) throw new IOException("备份总大小与清单不符");
        PrivateBackupStore.Entry files = all.get("files");
        if (files == null || files.type != DIR) throw new IOException("备份缺少真实的 files 目录");
    }

    /** 可真清零的 AES 密钥载体：规避 SecretKeySpec.getEncoded() 克隆导致 wipeKey 失效。 */
    static final class WipeableKey implements SecretKey {
        private final byte[] raw;
        private volatile boolean destroyed;
        WipeableKey(byte[] raw) { this.raw = raw; }
        @Override public String getAlgorithm() { return "AES"; }
        @Override public String getFormat() { return "RAW"; }
        @Override public byte[] getEncoded() { return destroyed ? null : raw.clone(); }
        @Override public boolean isDestroyed() { return destroyed; }
        @Override public void destroy() { destroyed = true; Arrays.fill(raw, (byte) 0); }
    }

    static SecretKey derive(char[] password, byte[] salt, int iterations) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, 256);
        try {
            SecretKey tmp = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec);
            byte[] raw = tmp.getEncoded();
            try { tmp.destroy(); } catch (Exception ignored) { /* 部分 Provider 不支持 destroy，跳过 */ }
            return new WipeableKey(raw);
        } finally {
            spec.clearPassword();
        }
    }

    static int passwordCodePoints(char[] p) {
        return p == null ? 0 : Character.codePointCount(p, 0, p.length);
    }

    static boolean hasNonWhitespace(char[] p) {
        if (p == null) return false;
        for (int i = 0; i < p.length; ) {
            int cp = Character.codePointAt(p, i, p.length);
            if (!Character.isWhitespace(cp)) return true;
            i += Character.charCount(cp);
        }
        return false;
    }

    static void requirePassword(char[] p) throws IOException {
        int cp = passwordCodePoints(p);
        if (p == null || cp < 10 || cp > 256 || p.length > 512) throw new IOException("备份密码需为 10–256 个字符");
        if (!hasNonWhitespace(p)) throw new IOException("备份密码不能全为空白");
    }

    static void wipeKey(SecretKey key) {
        if (key == null) return;
        try { key.destroy(); } catch (Exception ignored) { /* 非可销毁密钥跳过 */ }
    }

    static Cipher cipher(boolean encrypt, SecretKey key, byte[] iv, byte[] aad) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        c.updateAAD(aad);
        return c;
    }

    static byte[] crypt(boolean encrypt, SecretKey key, byte[] iv, byte[] aad, byte[] input) throws GeneralSecurityException {
        return cipher(encrypt, key, iv, aad).doFinal(input);
    }

    static byte[] headerAad(PrivateBackupStore.Metadata m, byte[] salt) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bo);
        d.write(MAGIC);
        d.writeInt(VERSION);
        d.writeInt(KDF_ITERS);
        d.write(salt);
        writeString(d, m.pkg, 256);
        writeString(d, m.version, 256);
        writeString(d, m.abi, 64);
        d.writeLong(m.createdAt);
        d.flush();
        return bo.toByteArray();
    }

    static byte[] chunkAad(String path, int fileIndex, long fileSize, int chunkIndex, long offset, int length) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bo);
        d.write(FILE_AAD);
        writeString(d, path, MAX_PATH_BYTES);
        d.writeInt(fileIndex);
        d.writeLong(fileSize);
        d.writeInt(chunkIndex);
        d.writeLong(offset);
        d.writeInt(length);
        d.flush();
        return bo.toByteArray();
    }

    static void readFully(InputStream in, byte[] out) throws IOException {
        int at = 0;
        while (at < out.length) {
            int n = in.read(out, at, out.length - at);
            if (n < 0) throw new EOFException("文件在导出期间变小");
            if (n > 0) at += n;
        }
    }

    static boolean exists(File f) { return Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS); }
    static boolean sameFileKey(Object a, Object b) { return a == null ? b == null : a.equals(b); }
    static Map<String, Object> unix(File f, String attrs) throws IOException {
        return Files.readAttributes(f.toPath(), attrs, LinkOption.NOFOLLOW_LINKS);
    }

    static void setMode(Path p, int mode) throws IOException {
        Set<PosixFilePermission> perms = new HashSet<>();
        int[] bits = { 0400, 0200, 0100, 040, 020, 010, 04, 02, 01 };
        PosixFilePermission[] ps = {
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE
        };
        for (int i = 0; i < bits.length; i++) if ((mode & bits[i]) != 0) perms.add(ps[i]);
        Files.setPosixFilePermissions(p, perms);
    }

    static void move(Path a, Path b) throws IOException { Files.move(a, b, StandardCopyOption.ATOMIC_MOVE); }
    static void moveReplace(Path a, Path b) throws IOException {
        Files.move(a, b, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    static void deleteTree(File f) throws IOException {
        Path p = f.toPath();
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(p)) {
            // Go 模块缓存等 0555/0500 只读目录必须先恢复属主写权限，否则回滚/清理抛 AccessDeniedException 会锁死启动。
            try { setMode(p, 0700); } catch (IOException | UnsupportedOperationException ignored) { /* 尽力提权后继续尝试删除 */ }
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
                for (Path kid : ds) deleteTree(kid.toFile());
            }
        }
        Files.deleteIfExists(p);
    }

    static byte[] random(int n) { byte[] b = new byte[n]; new SecureRandom().nextBytes(b); return b; }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] c = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        return c;
    }

    static void writeString(DataOutputStream out, String s, int max) throws IOException {
        writeBytes(out, s.getBytes(StandardCharsets.UTF_8), max);
    }

    static String readString(DataInputStream in, int max) throws IOException {
        byte[] raw = readBytes(in, max);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("备份路径不是有效 UTF-8");
        }
    }

    static void writeBytes(DataOutputStream out, byte[] b, int max) throws IOException {
        if (b.length > max) throw new IOException("字段过长");
        out.writeInt(b.length);
        out.write(b);
    }

    static byte[] readBytes(DataInputStream in, int max) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > max) throw new IOException("字段长度异常");
        if (n <= 65536) {
            byte[] b = new byte[n];
            in.readFully(b);
            return b;
        }
        // 大字段分块渐进读取，避免截断或恶意大长度头在真正读到数据前直接预分配整块内存引发 OOM。
        ByteArrayOutputStream bo = new ByteArrayOutputStream(65536);
        byte[] buf = new byte[65536];
        int left = n;
        while (left > 0) {
            int got = in.read(buf, 0, Math.min(buf.length, left));
            if (got < 0) throw new EOFException("数据流提前结束");
            if (got > 0) { bo.write(buf, 0, got); left -= got; }
        }
        return bo.toByteArray();
    }

    static void expect(InputStream in, byte[] want) throws IOException {
        byte[] got = new byte[want.length];
        new DataInputStream(in).readFully(got);
        if (!Arrays.equals(got, want)) throw new IOException("不是有效的私有备份");
    }
}
