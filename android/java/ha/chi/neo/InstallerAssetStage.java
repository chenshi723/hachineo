package ha.chi.neo;

import android.system.Os;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.zip.GZIPInputStream;

/**
 * Installer 的本地归档扫描、流式解包/SHA-256 边解边核、安全 tar 解析与 OS 文件系统事务原语助手。
 * 从 Installer.java 拆出以控制根包单文件体积，所有路径越界/软链拦截与换名语义保持 100% 等价。
 */
final class InstallerAssetStage {
    static final Installer.TarFs OS_FS = new Installer.TarFs() {
        @Override public void chmod(File f, int mode) throws IOException {
            try { Os.chmod(f.getPath(), mode); }
            catch (android.system.ErrnoException e) { throw new IOException(f.getPath() + ": " + e.getMessage(), e); }
        }
        @Override public void symlink(String target, File link) throws IOException {
            try { Os.symlink(target, link.getPath()); }
            catch (android.system.ErrnoException e) { throw new IOException(link.getPath() + ": " + e.getMessage(), e); }
        }
        @Override public void link(File existing, File link) throws IOException {
            try { Os.link(existing.getPath(), link.getPath()); }
            catch (android.system.ErrnoException e) { throw new IOException(link.getPath() + ": " + e.getMessage(), e); }
        }
    };

    private InstallerAssetStage() {}

    /** 认本地包：读一遍算 sha256，看开头是不是 gzip（content:// 不一定有文件名）。返回 {sha256, "gz"|"tar"} */
    static String[] scanLocal(Installer.Source src, long total, Installer.Progress ui) throws IOException {
        ui.step(Tr.t("核对文件…"));
        try (InputStream in = new BufferedInputStream(src.open(), 1 << 20)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 20];
            long n = 0, tick = 0;
            int b0 = -1, b1 = -1;
            for (int r; (r = in.read(buf)) > 0; ) {
                if (n == 0 && r >= 2) { b0 = buf[0] & 0xff; b1 = buf[1] & 0xff; }
                md.update(buf, 0, r);
                n += r;
                if (n - tick > (8 << 20)) { tick = n; ui.bytes(n, total); }
            }
            ui.bytes(n, total);
            if (n < 1024) throw new IOException(Tr.t("文件太小，不是工具包"));
            return new String[]{hex(md.digest()), b0 == 0x1f && b1 == 0x8b ? "gz" : "tar"};
        } catch (NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    /** 解一个 tar(.gz) 到 dir（叠加，不先清空），边解边算 tar 的 sha256；tarSha 非空时对不上就整个删掉 dir、抛错。返回实得的 sha256 */
    static String extractInto(File dir, InputStream raw, long total, boolean gzip, String tarSha, Installer.Progress ui) throws IOException {
        Counting in = new Counting(new BufferedInputStream(raw, 1 << 20), total, ui);
        MessageDigest md;
        try { md = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) {
            try { in.close(); } catch (IOException ignored) { /* 关闭输入流异常忽略 */ }
            throw new IOException(e);
        }
        DigestInputStream s = null;
        try {
            // GZIPInputStream 放进 try 内：坏包在读 gzip 头时就会抛错，必须在 catch 清掉 dir 并在 finally 关掉底层流
            s = new DigestInputStream(gzip ? new GZIPInputStream(in, 1 << 16) : in, md);
            untar(s, dir, "usr/", OS_FS);
            byte[] sink = new byte[1 << 16];
            while (s.read(sink) > 0) { }            // tar 末尾的填充块也算进校验和
        } catch (IOException | RuntimeException e) {     // 畸形包抛的运行时异常也要清掉半成品（审查 v0.5.7 L9）
            deleteTree(dir);
            throw new IOException(Tr.t("解包失败，旧工具包未改动：") + e.getMessage(), e);
        } finally {
            if (s != null) s.close();
            else in.close();
        }
        String got = hex(md.digest());
        if (tarSha != null && !tarSha.isEmpty() && !tarSha.equals(got)) {
            deleteTree(dir);
            throw new IOException(Tr.f("解出来的内容与清单不符（tar sha256 期望 {0}…，实得 {1}…），旧工具包未改动", tarSha.substring(0, 12), got.substring(0, 12)));
        }
        return got;
    }

    // ── tar（ustar + GNU 长名 + pax）────────────────────────────────────
    static void untar(InputStream in, File root, String strip, Installer.TarFs fs) throws IOException {
        byte[] h = new byte[512];
        String longName = null, longLink = null;
        String rootPath = root.getCanonicalPath();
        Path rootNorm = root.toPath().toAbsolutePath().normalize();
        while (true) {
            if (!readFully(in, h)) break;
            if (allZero(h)) break;
            long size = octal(h, 124, 12);
            if (size < 0) throw new IOException(Tr.t("tar 损坏：头记录大小不对"));
            char type = (char) (h[156] == 0 ? '0' : h[156]);
            int mode = (int) Math.max(0, octal(h, 100, 8));
            long mtime = Math.max(0, octal(h, 136, 12));
            if (type == 'L' || type == 'K' || type == 'x' || type == 'g') {
                byte[] body = readBody(in, size);
                if (type == 'L') longName = cstr(body, 0, body.length);
                else if (type == 'K') longLink = cstr(body, 0, body.length);
                else if (type == 'x') {
                    // 长度是字节数（含中文的路径一个字三字节）：在字节上往前走，切出一条再按 UTF-8 解（#104 05-006）
                    for (int i = 0; i < body.length; ) {
                        int sp = i, len;
                        while (sp < body.length && body[sp] != ' ') sp++;
                        // 每条是「长度 空格 键=值 换行」：长度读不出、不往前走、越过结尾都算坏包，抛 IOException 走清理
                        try { len = Integer.parseInt(new String(body, i, sp - i, StandardCharsets.US_ASCII)); }
                        catch (RuntimeException e) { throw new IOException(Tr.t("tar 损坏：pax 记录格式不对")); }
                        if (sp >= body.length || len <= sp - i + 1 || i + len > body.length) throw new IOException(Tr.t("tar 损坏：pax 记录格式不对"));
                        String kv = new String(body, sp + 1, i + len - 1 - (sp + 1), StandardCharsets.UTF_8);
                        int eq = kv.indexOf('=');
                        if (kv.startsWith("path=")) longName = kv.substring(eq + 1);
                        if (kv.startsWith("linkpath=")) longLink = kv.substring(eq + 1);
                        i += len;
                    }
                }
                continue;
            }
            String prefix = cstr(h, 345, 155);
            String name = longName != null ? longName : (prefix.isEmpty() ? "" : prefix + "/") + cstr(h, 0, 100);
            String link = longLink != null ? longLink : cstr(h, 157, 100);
            longName = longLink = null;
            if (name.startsWith("./")) name = name.substring(2);
            if (!name.startsWith(strip)) { skip(in, size); continue; }
            name = name.substring(strip.length());
            if (name.isEmpty() || name.equals("/")) { skip(in, size); continue; }
            File f = new File(root, name);
            Path fNorm = f.toPath().toAbsolutePath().normalize();
            if (!fNorm.startsWith(rootNorm) || fNorm.equals(rootNorm)) throw new IOException(Tr.t("越界条目: ") + name);
            // 比前缀要带上分隔符：只比 rootPath 的话 usr.newEvil/x 也算在 usr 里头（审查 低5）；
            // 链接条目查的是它「放在哪」（父目录），指向哪不限：工具包里本来就有指到最终 usr 路径（usr.new 解包期）或系统路径的合法软链；
            // Wave 3 1.5：写文件/建目录/硬链前拦截已有软链与祖先软链，确保悬空或指向 rootPath 外的软链绝不能被后续条目跟随写入/chmod
            if (!inside(type == '2' ? f.getParentFile() : f, rootPath)) throw new IOException(Tr.t("越界条目: ") + name);
            if (hasSymlinkBetween(root, f.getParentFile())) throw new IOException(Tr.t("越界条目: ") + name);
            switch (type) {
                case '5':
                    if (isSymlinkPath(f)) throw new IOException(Tr.t("越界条目: ") + name);
                    f.mkdirs();
                    if (isSymlinkPath(f) || hasSymlinkBetween(root, f) || !inside(f, rootPath)) throw new IOException(Tr.t("越界条目: ") + name);
                    fs.chmod(f, (mode & 0777) | 0700);
                    break;
                case '2':
                    f.getParentFile().mkdirs();
                    if (hasSymlinkBetween(root, f.getParentFile()) || !inside(f.getParentFile(), rootPath)) throw new IOException(Tr.t("越界条目: ") + name);
                    Files.deleteIfExists(f.toPath());
                    fs.symlink(link, f);
                    break;
                case '1': {
                    String target = link.startsWith("./") ? link.substring(2) : link;
                    if (target.startsWith(strip)) target = target.substring(strip.length());
                    File tf = new File(root, target);
                    if (!inside(tf, rootPath) || isSymlinkPath(tf) || hasSymlinkBetween(root, tf)) throw new IOException(Tr.t("越界条目: ") + name);
                    f.getParentFile().mkdirs();
                    if (hasSymlinkBetween(root, f.getParentFile()) || !inside(f.getParentFile(), rootPath)) throw new IOException(Tr.t("越界条目: ") + name);
                    f.delete();
                    fs.link(tf, f);
                    break;
                }
                case '0': case '7': {
                    if (isSymlinkPath(f)) throw new IOException(Tr.t("越界条目: ") + name);
                    f.getParentFile().mkdirs();
                    if (isSymlinkPath(f) || hasSymlinkBetween(root, f) || !inside(f, rootPath)) throw new IOException(Tr.t("越界条目: ") + name);
                    try (OutputStream o = new FileOutputStream(f)) { copy(in, o, size); }
                    pad(in, size);
                    fs.chmod(f, (mode & 0777) | 0600);
                    // 保留包里的修改时间。不保留的话一律是解包那一刻，先后全凭解包顺序 ——
                    // gdb 内嵌的 Guile 一看 .scm 比编译好的 .go 新，就逐个重编译（而编译器本身用不了），
                    // 表现为 gdb 任何参数都无输出、原地空转烧 CPU。make 之类按时间戳判断的工具也会被搅乱。
                    if (mtime > 0) f.setLastModified(mtime * 1000);
                    continue;
                }
                default:
                    break;
            }
            skip(in, size);
        }
    }

    private static boolean inside(File f, String rootPath) throws IOException {
        String p = f.getCanonicalPath();
        return p.equals(rootPath) || p.startsWith(rootPath + File.separator);
    }

    static boolean isSymlinkPath(File f) {
        if (f == null) return false;
        try { return Files.isSymbolicLink(f.toPath()); }
        catch (Exception e) { return false; }
    }

    /** 检查从 root（不含）到 f（含）之间是否存在符号链接，防止沿既有符号链接把目录或文件写到 rootPath 之外。 */
    static boolean hasSymlinkBetween(File root, File f) {
        if (root == null || f == null) return true;
        Path rootNorm = root.toPath().toAbsolutePath().normalize();
        Path curNorm = f.toPath().toAbsolutePath().normalize();
        if (!curNorm.startsWith(rootNorm)) return true;
        for (File cur = curNorm.toFile(); cur != null; cur = cur.getParentFile()) {
            if (cur.toPath().toAbsolutePath().normalize().equals(rootNorm)) return false;
            if (isSymlinkPath(cur)) return true;
        }
        return true;
    }

    private static boolean readFully(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n < 0) { if (off == 0) return false; throw new IOException(Tr.t("tar 截断")); }
            off += n;
        }
        return true;
    }

    // 长名 / pax 记录读进内存：大小先夹住。负数、超大的直接当坏包（以前 (int) 截断成负数抛的是
    // NegativeArraySizeException，不是 IOException，躲过了解包失败时的清理，审查 v0.5.7 L9）
    private static byte[] readBody(InputStream in, long size) throws IOException {
        if (size < 0 || size > 1 << 20) throw new IOException(Tr.t("tar 损坏：头记录大小不对"));
        byte[] b = new byte[(int) size];
        readFully(in, b);
        pad(in, size);
        return b;
    }

    private static void copy(InputStream in, OutputStream o, long size) throws IOException {
        byte[] buf = new byte[1 << 16];
        while (size > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, size));
            if (n < 0) throw new IOException(Tr.t("tar 截断"));
            o.write(buf, 0, n);
            size -= n;
        }
    }

    private static void skip(InputStream in, long size) throws IOException {
        long n = (size + 511) / 512 * 512;
        byte[] buf = new byte[8192];
        while (n > 0) { int r = in.read(buf, 0, (int) Math.min(buf.length, n)); if (r < 0) throw new IOException(Tr.t("tar 截断")); n -= r; }
    }

    private static void pad(InputStream in, long size) throws IOException {
        long r = size % 512;
        if (r != 0) { byte[] z = new byte[(int) (512 - r)]; readFully(in, z); }
    }

    private static boolean allZero(byte[] b) { for (byte x : b) if (x != 0) return false; return true; }

    private static long octal(byte[] b, int off, int len) {
        long v = 0;
        for (int i = off; i < off + len; i++) {
            int c = b[i];
            if (c == 0 || c == ' ') { if (v != 0) break; else continue; }
            if (c < '0' || c > '7') return -1;           // 不是八进制数字（或 GNU 的 base-256 大文件编码）：交给调用处当坏包
            v = v * 8 + (c - '0');
        }
        return v;
    }

    private static String cstr(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    static void write(File f, String s) throws IOException {
        try (OutputStream o = new FileOutputStream(f)) { o.write(s.getBytes(StandardCharsets.UTF_8)); }
    }

    static void deleteTree(File f) {
        if (f == null) return;
        android.system.StructStat st;
        try { st = Os.lstat(f.getPath()); }
        catch (Exception e) { return; }
        if ((st.st_mode & 0170000) == 0040000) {
            // 只读目录（如 go/pkg/mod 的 0555）会让子项删除失败、整棵 usr.old 删不掉，进而导致后续 usr 换名 ENOTEMPTY
            if ((st.st_mode & 0700) != 0700) {
                try { Os.chmod(f.getPath(), 0700); } catch (Exception ignored) { /* 尽力补写权限 */ }
            }
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    static boolean existsEntry(File f) {
        if (f == null) return false;
        try { Os.lstat(f.getPath()); return true; }
        catch (Exception e) { return false; }
    }

    static void clearDirSlot(File dir) {
        deleteTree(dir);
        if (!existsEntry(dir)) return;
        // 内部有只读或异属主残留删不干净时，整棵移走让出目标名，避免后续 rename 报 ENOTEMPTY 卡死重装与修复
        File parent = dir.getParentFile();
        if (parent == null) return;
        File stuck = new File(parent, dir.getName() + ".stuck-" + System.currentTimeMillis());
        try {
            Os.rename(dir.getPath(), stuck.getPath());
            Log.w("Installer", "无法彻底删除 " + dir + "，已移至 " + stuck);
        } catch (Exception e) {
            Log.w("Installer", "清理目标位失败 " + dir + ": " + e.getMessage());
        }
    }

    static void renameOrThrow(File from, File to, String label) throws IOException {
        try {
            Os.rename(from.getPath(), to.getPath());
        } catch (android.system.ErrnoException e) {
            Log.w("Installer", "rename " + from + " -> " + to + " 失败: " + e.getMessage());
            throw new IOException(Tr.t("换名失败: ") + label + " (" + e.getMessage() + ")", e);
        }
    }

    static boolean isSymlink(File f) {
        try { return (Os.lstat(f.getPath()).st_mode & 0170000) == 0120000; }
        catch (Exception e) { return false; }
    }

    /** 统计已读字节，给进度条用 */
    private static final class Counting extends InputStream {
        private final InputStream in; private final long total; private final Installer.Progress ui; private long done, lastTick;
        Counting(InputStream in, long total, Installer.Progress ui) { this.in = in; this.total = total; this.ui = ui; }
        @Override public int read() throws IOException { int b = in.read(); if (b >= 0) tick(1); return b; }
        @Override public int read(byte[] b, int o, int l) throws IOException { int n = in.read(b, o, l); if (n > 0) tick(n); return n; }
        private void tick(int n) {
            done += n;
            if (done - lastTick > (4 << 20) || done == total) { lastTick = done; if (ui != null) ui.bytes(done, total); }
        }
        @Override public void close() throws IOException { in.close(); }
    }
}
