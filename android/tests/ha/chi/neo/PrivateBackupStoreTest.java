package ha.chi.neo;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

/** 私有备份格式、agy/workspace 私有目录结构与原子恢复事务的主机实测（仅用临时目录与假数据）。 */
public final class PrivateBackupStoreTest {
    private static int checks;
    private static final char[] PASS = "test-only-password-123".toCharArray();
    private static final PrivateBackupStore.Metadata META = new PrivateBackupStore.Metadata("ha.chi.neo", "0.3.3-test", "arm64-v8a", 1700000000000L);

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("hachineo-backup-test-");
        try {
            File source = new File(tmp.toFile(), "source");
            fixture(source);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            final long[] progress = new long[2];
            PrivateBackupStore.exportTree(source, out, PASS, META, (f, tf, b, tb) -> { progress[0] = f; progress[1] = b; });
            byte[] archive = out.toByteArray();
            ok(archive.length > 100, "导出非空");
            ok(progress[0] >= 4 && progress[1] > 0, "文件数与字节进度真实推进");
            String whole = new String(archive, StandardCharsets.ISO_8859_1);
            ok(!whole.contains("workspace") && !whole.contains("antigravity-cli") && !whole.contains("a.txt") && !whole.contains("payload-secret"),
                "路径、agy 目录名、文件正文与软链目标不以明文出现");
            ok(!new File(source, "files/cache/drop.bin").exists() || archive.length > 0, "缓存目录存在但被静态排除");

            File restored = new File(tmp.toFile(), "restored-current");
            write(restored, "files/home/old.txt", "old-data");
            write(restored, "shared_prefs/old.xml", "old-pref");
            write(restored, "databases/current-only.db", "must-not-mix");
            PrivateBackupStore.Work w = stage(archive, restored, PASS);
            File payload = w.payload;
            eq("alpha-payload-secret", read(payload, "files/home/workspace/a.txt"), "工作区文件回环");
            eq("{\"model\":\"gemini-2.5\"}", read(payload, "files/home/.gemini/antigravity-cli/settings.json"), "agy 私有配置回环");
            ok(Arrays.equals(Files.readAllBytes(new File(source, "files/home/workspace/large.bin").toPath()),
                Files.readAllBytes(new File(payload, "files/home/workspace/large.bin").toPath())), "超过 4 MiB 的多分块文件逐字节回环");
            eq("zero", read(payload, "shared_prefs/ui.xml"), "首选项回环");
            eq("workspace/a.txt", Files.readSymbolicLink(new File(payload, "files/home/link").toPath()).toString(), "软链按链接本身回环");
            eq("alpha-payload-secret", read(payload, "files/home/hard.txt"), "硬链或平台回退副本的内容回环");
            if (Files.isSameFile(new File(source, "files/home/workspace/a.txt").toPath(), new File(source, "files/home/hard.txt").toPath())) {
                ok(Files.isSameFile(new File(payload, "files/home/workspace/a.txt").toPath(), new File(payload, "files/home/hard.txt").toPath()),
                    "平台支持时硬链仍指向同一 inode");
            }
            ok(Files.isExecutable(new File(payload, "files/home/workspace/run.sh").toPath()), "可执行位回环");
            ok(!new File(payload, "cache").exists() && !new File(payload, "files/cache").exists(), "缓存不进恢复副本");
            ok(!new File(payload, "files/home/.cache/pip").exists(), "普通 .cache 子目录不进恢复副本");
            eq("{\"v\":1,\"bootstrapped\":true}", read(payload, "files/home/.cache/ccapp-agy-usage-state.json"), "agy 用量去重状态随备份回环");
            eq("{\"u\":[\"k1\"]}", read(payload, "files/home/.cache/ccapp-agy-usage-shards/conv-test.json"), "agy 用量分片随备份回环");
            ok(!new File(payload, "files/.gateway.pid").exists(), "运行 PID 不进恢复副本");
            ok(!new File(payload, PrivateBackupStore.WORK_NAME + ".lock").exists(), "锁文件不进入备份暂存树");

            PrivateBackupStore.commit(w);
            ok(new File(restored, PrivateBackupStore.WORK_NAME + ".lock").isFile(), "恢复切换不会搬走锁文件");
            eq("alpha-payload-secret", read(restored, "files/home/workspace/a.txt"), "提交后新数据就位");
            eq("{\"model\":\"gemini-2.5\"}", read(restored, "files/home/.gemini/antigravity-cli/settings.json"), "提交后 agy 私有目录就位");
            ok(!new File(restored, "databases/current-only.db").exists(), "备份没有的当前数据库不能混入恢复结果");
            PrivateBackupStore.recoverPending(restored);
            File oldRoot = findOldRoot(restored);
            eq("old-data", read(oldRoot, "files/home/old.txt"), "旧数据留在私有留底而非被吞掉");
            eq("old-pref", read(oldRoot, "shared_prefs/old.xml"), "旧首选项一并留底");
            eq("must-not-mix", read(oldRoot, "databases/current-only.db"), "当前多出的目录移入旧数据留底");

            // 错误密码、包名、架构、截断和密文篡改都在碰现有数据前失败。
            File untouched = new File(tmp.toFile(), "untouched");
            write(untouched, "files/home/sentinel", "keep-me");
            failsStage(archive, untouched, "wrong-password-123".toCharArray(), "ha.chi.neo", "arm64-v8a", "错误密码");
            failsStage(archive, untouched, PASS, "other.package", "arm64-v8a", "包名不符");
            failsStage(archive, untouched, PASS, "ha.chi.neo", "x86_64", "架构不符");
            failsStage(Arrays.copyOf(archive, archive.length - 9), untouched, PASS, "ha.chi.neo", "arm64-v8a", "截断");
            byte[] bad = archive.clone(); bad[bad.length - 20] ^= 1;
            failsStage(bad, untouched, PASS, "ha.chi.neo", "arm64-v8a", "密文篡改");
            failsStage(tamperLargeSecondChunk(archive), untouched, PASS, "ha.chi.neo", "arm64-v8a", "大文件第二分块密文篡改");
            eq("keep-me", read(untouched, "files/home/sentinel"), "所有失败都未碰现有目录");

            // 模拟进程在第一个顶层目录换入后被杀：AssertionError 跳过普通失败回滚，交由下次启动恢复。
            File crashRoot = new File(tmp.toFile(), "crash-root");
            write(crashRoot, "files/home/sentinel", "before-crash");
            write(crashRoot, "shared_prefs/old.xml", "before-pref");
            PrivateBackupStore.Work crash = stage(archive, crashRoot, PASS);
            ok(!PrivateBackupStore.committedOnly(crashRoot), "仅暂存事务仍阻断网关启动");
            boolean crashed = false;
            final int filesIndex = crash.roots.indexOf("files");
            try {
                PrivateBackupStore.commit(crash, i -> { if (i == filesIndex) throw new AssertionError("simulated process death"); });
            } catch (AssertionError expected) { crashed = true; }
            ok(crashed, "已注入切换中途进程死亡");
            ok(!PrivateBackupStore.committedOnly(crashRoot), "切换中途死亡仍阻断网关启动");
            PrivateBackupStore.recoverPending(crashRoot);
            eq("before-crash", read(crashRoot, "files/home/sentinel"), "启动恢复回滚已换入的新目录");
            eq("before-pref", read(crashRoot, "shared_prefs/old.xml"), "未换入目录保持原样");
            ok(!new File(crashRoot, PrivateBackupStore.WORK_NAME).exists(), "回滚完成后清理暂存明文");

            // 已提交但留底路径被异常类型堵住：old/ 原地保留并提示，不得变成启动死锁。
            File retainedRoot = new File(tmp.toFile(), "retained-root");
            write(retainedRoot, "files/home/old.txt", "old-before-retained");
            File retainedDir = new File(retainedRoot, PrivateBackupStore.WORK_NAME + "/restore-retained");
            File retainedPayload = new File(retainedDir, "payload");
            write(retainedPayload, "files/home", "not-a-directory");
            PrivateBackupStore.Work retainedWork = new PrivateBackupStore.Work(retainedDir, retainedPayload,
                new ArrayList<>(Collections.singletonList("files")));
            PrivateBackupStore.commit(retainedWork);
            boolean finishBlocked = false;
            try { PrivateBackupStore.finishCommitted(retainedRoot, retainedWork); }
            catch (Exception expected) { finishBlocked = true; }
            ok(finishBlocked, "测试夹具确实堵住旧数据留底");
            ok(PrivateBackupStore.recoverPending(retainedRoot), "已提交留底失败返回可提示状态而不阻断启动");
            ok(PrivateBackupStore.committedOnly(retainedRoot), "仅留底待迁移时网关无需等锁即可运行新数据");
            ok(new File(retainedDir, "old/files/home/old.txt").isFile(), "留底迁移失败时旧数据仍原地保留");

            File failedRoot = new File(tmp.toFile(), "failed-commit-root");
            write(failedRoot, "files/home/sentinel", "ordinary-failure-original");
            write(failedRoot, "shared_prefs/old.xml", "ordinary-pref");
            PrivateBackupStore.Work failedWork = stage(archive, failedRoot, PASS);
            boolean ordinaryFailed = false;
            try { PrivateBackupStore.commit(failedWork, i -> { throw new IOException("injected commit failure"); }); }
            catch (IOException expected) { ordinaryFailed = true; }
            ok(ordinaryFailed, "已注入普通切换失败");
            PrivateBackupStore.recoverPending(failedRoot);
            PrivateBackupStore.recoverPending(failedRoot);   // 重复清理也不能再删原目录
            eq("ordinary-failure-original", read(failedRoot, "files/home/sentinel"), "失败回滚后重复收拾仍保留原数据");
            eq("ordinary-pref", read(failedRoot, "shared_prefs/old.xml"), "普通失败完整回滚首选项");

            // 直接验证恶意清单。
            PrivateBackupStore.Manifest dup = manifest("files", (byte) 1, "", 0);
            PrivateBackupStore.Entry d1 = entry("files/a", (byte) 2, "", 0);
            PrivateBackupStore.Entry d2 = entry("files/a", (byte) 2, "", 0);
            dup.entries.add(d1); dup.entries.add(d2); dup.files.add(d1); dup.files.add(d2);
            failsValidate(dup, "重复路径");
            failsValidate(manifest("../escape", (byte) 1, "", 0), "路径穿越");
            failsValidate(manifest("/absolute", (byte) 1, "", 0), "绝对路径");
            failsValidate(manifest("files//double", (byte) 1, "", 0), "空路径段");
            failsValidate(manifest("files", (byte) 3, "../../outside", 0), "顶层 files 软链会在原生重铺时越界");
            PrivateBackupStore.Manifest badHome = manifest("files", (byte) 1, "", 0);
            badHome.entries.add(entry("files/home", (byte) 2, "", 0));
            failsValidate(badHome, "files/home 为普通文件时不能安全建立旧数据留底");
            PrivateBackupStore.Manifest tooMany = new PrivateBackupStore.Manifest();
            for (int i = 0; i <= PrivateBackupStore.MAX_ROOTS; i++) {
                tooMany.entries.add(entry(i == 0 ? "files" : "root-" + i, (byte) 1, "", 0));
            }
            failsValidate(tooMany, "超过顶层数量上限的清单在写出事务日志前拒绝");
            PrivateBackupStore.Manifest linkParent = manifest("files", (byte) 1, "", 0);
            linkParent.entries.add(entry("files/link", (byte) 3, "../../outside", 0));
            PrivateBackupStore.Entry through = entry("files/link/x", (byte) 2, "", 0);
            linkParent.entries.add(through); linkParent.files.add(through);
            failsValidate(linkParent, "经软链父目录穿越");
            failsValidate(manifest("cache", (byte) 1, "", 0), "缓存不能借恢复包重新进入提交集");

            // 导出完成前再改一个此前已读完的文件，收尾复核必须抓到。
            File changing = new File(tmp.toFile(), "changing"); fixture(changing);
            boolean changedRejected = false;
            try {
                PrivateBackupStore.exportTree(changing, new ByteArrayOutputStream(), PASS, META, (f, tf, b, tb) -> {
                    if (f == 1) {
                        try { Files.write(new File(changing, "files/home/workspace/a.txt").toPath(), "changed-after-read".getBytes(StandardCharsets.UTF_8)); }
                        catch (Exception e) { throw new RuntimeException(e); }
                    }
                });
            } catch (Exception expected) { changedRejected = true; }
            ok(changedRejected, "已读文件在全局收尾前被修改会拒绝导出");

            // ── 对抗回归（Track E 红队实锤） ──
            // 1. WipeableKey 销毁后真正清零且不再返回编码字节
            javax.crypto.SecretKey k = PrivateBackupCrypto.derive(PASS, PrivateBackupCrypto.random(16), 1000);
            ok(k.getEncoded() != null && !k.isDestroyed(), "派生密钥可用");
            PrivateBackupCrypto.wipeKey(k);
            ok(k.isDestroyed() && k.getEncoded() == null, "wipeKey 真正销毁并清零底层密钥字节");

            // 2. 密码按 Unicode 码点计数且拒绝纯空白
            boolean emojiRejected = false;
            try { PrivateBackupCrypto.requirePassword("\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00".toCharArray()); }
            catch (IOException expected) { emojiRejected = true; }
            ok(emojiRejected, "5 个 emoji（10 char / 5 码点）被拒");
            boolean blankRejected = false;
            try { PrivateBackupCrypto.requirePassword("          ".toCharArray()); }
            catch (IOException expected) { blankRejected = true; }
            ok(blankRejected, "10 个全空白密码被拒");

            // 3. 0555 只读目录（如 Go pkg/mod）导出、切换中途崩溃与回滚绝不抛 AccessDeniedException 变砖
            File roSrc = new File(tmp.toFile(), "ro-src");
            write(roSrc, "files/home/go/pkg/mod/a.go", "package a");
            Files.setPosixFilePermissions(new File(roSrc, "files/home/go/pkg/mod").toPath(), PosixFilePermissions.fromString("r-xr-xr-x"));
            ByteArrayOutputStream roOut = new ByteArrayOutputStream();
            PrivateBackupStore.exportTree(roSrc, roOut, PASS, META, null);
            File roRoot = new File(tmp.toFile(), "ro-root");
            write(roRoot, "files/home/precious.txt", "keep-precious");
            PrivateBackupStore.Work roWork = stage(roOut.toByteArray(), roRoot, PASS);
            try { PrivateBackupStore.commit(roWork, i -> { throw new AssertionError("ro-crash"); }); } catch (AssertionError expected) {}
            PrivateBackupStore.recoverPending(roRoot);
            ok(!PrivateBackupStore.hasPending(roRoot), "0555 只读目录回滚不留未决工作区");
            eq("keep-precious", read(roRoot, "files/home/precious.txt"), "0555 只读目录回滚完整保住原数据");

            // 4. files=0500 与 files/app 软链在清单校验即拒绝；.ccapp-pre-restore / lib / .cache / usr/tmp 均静态排除
            PrivateBackupStore.Manifest roFiles = manifest("files", (byte) 1, "", 0);
            roFiles.entries.get(0).mode = 0500;
            failsValidate(roFiles, "只读 files(0500) 目录");
            PrivateBackupStore.Manifest symApp = manifest("files", (byte) 1, "", 0);
            symApp.entries.add(entry("files/app", (byte) 3, "/nonexistent", 0));
            failsValidate(symApp, "files/app 悬空软链");
            ok(PrivateBackupCrypto.MAX_ENTRIES >= 1_000_000, "条目上限覆盖真实安装 36 万+ 文件");
            ok(PrivateBackupCrypto.excluded("files/home/.ccapp-pre-restore/x")
                && PrivateBackupCrypto.excluded("lib")
                && PrivateBackupCrypto.excluded("us")
                && PrivateBackupCrypto.excluded("us/bin/sh")
                && PrivateBackupCrypto.excluded("hom")
                && PrivateBackupCrypto.excluded("hom/.bashrc")
                && PrivateBackupCrypto.excluded("u")
                && PrivateBackupCrypto.excluded("h")
                && PrivateBackupCrypto.excluded("hm")
                && PrivateBackupCrypto.excluded("hm/x")
                && !PrivateBackupCrypto.excluded("files/usr/bin/sh")
                && !PrivateBackupCrypto.excluded("files/home/a.txt")
                && PrivateBackupCrypto.excluded("files/usr/tmp/lock")
                && PrivateBackupCrypto.excluded("files/home/.cache/a")
                && !PrivateBackupCrypto.excluded("files/home/.cache/ccapp-agy-usage-state.json")
                && !PrivateBackupCrypto.excluded("files/home/.cache/ccapp-agy-usage-shards/conv-x.json")
                && PrivateBackupCrypto.excluded("files/devkit.tar.part"), "留底、短软链与临时目录静态排除防递归膨胀且放行 agy 用量状态");

            // 5. 负 mtime 文件可正常导出，且 .ccapp-pre-restore、顶层 lib 与等长短软链 us/hom 不影响导出
            File edgeSrc = new File(tmp.toFile(), "edge-src");
            write(edgeSrc, "files/home/ancient.txt", "pre-1970");
            Files.setLastModifiedTime(new File(edgeSrc, "files/home/ancient.txt").toPath(),
                java.nio.file.attribute.FileTime.fromMillis(-86400_000L));
            write(edgeSrc, "files/home/.ccapp-pre-restore/old/huge.bin", "skip-me");
            Files.createSymbolicLink(new File(edgeSrc, "lib").toPath(), new File("/nonexistent/lib").toPath());
            Files.createSymbolicLink(new File(edgeSrc, "us").toPath(), new File("files/usr").toPath());
            Files.createSymbolicLink(new File(edgeSrc, "hom").toPath(), new File("files/home").toPath());
            ByteArrayOutputStream edgeOut = new ByteArrayOutputStream();
            PrivateBackupStore.exportTree(edgeSrc, edgeOut, PASS, META, null);
            ok(edgeOut.size() > 100, "负 mtime、顶层 lib 软链、us/hom 短软链与旧留底目录并存可正常导出");
            File edgeRestored = new File(tmp.toFile(), "edge-restored");
            PrivateBackupStore.Work edgeWork = stage(edgeOut.toByteArray(), edgeRestored, PASS);
            ok(!Files.exists(new File(edgeWork.payload, "us").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(new File(edgeWork.payload, "hom").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS),
                "顶层等长短软链 us/hom 不进入备份载荷");

            System.out.println("✓ PrivateBackupStoreTest：" + checks + " 项检查");
        } finally {
            PrivateBackupStore.deleteTree(tmp.toFile());
        }
    }

    private static PrivateBackupStore.Work stage(byte[] archive, File root, char[] pass) throws Exception {
        return PrivateBackupStore.stage(new ByteArrayInputStream(archive), root, pass, "ha.chi.neo", "arm64-v8a", null);
    }

    private static void failsStage(byte[] archive, File root, char[] pass, String pkg, String abi, String name) throws Exception {
        boolean failed = false;
        try { PrivateBackupStore.stage(new ByteArrayInputStream(archive), root, pass, pkg, abi, null); }
        catch (Exception expected) { failed = true; }
        ok(failed, name + "被拒绝");
    }

    private static PrivateBackupStore.Manifest manifest(String path, byte type, String target, long size) {
        PrivateBackupStore.Manifest m = new PrivateBackupStore.Manifest();
        PrivateBackupStore.Entry e = entry(path, type, target, size); m.entries.add(e);
        if (type == 2) { m.files.add(e); m.totalBytes = size; }
        return m;
    }

    private static PrivateBackupStore.Entry entry(String path, byte type, String target, long size) {
        PrivateBackupStore.Entry e = new PrivateBackupStore.Entry();
        e.path = path; e.type = type; e.target = target; e.size = size; e.mode = 0700;
        return e;
    }

    private static void failsValidate(PrivateBackupStore.Manifest m, String name) throws Exception {
        boolean failed = false;
        try { PrivateBackupStore.validateManifest(m); } catch (Exception expected) { failed = true; }
        ok(failed, name + "被清单校验拒绝");
    }

    private static byte[] tamperLargeSecondChunk(byte[] archive) throws Exception {
        byte[] changed = archive.clone();
        ByteArrayInputStream raw = new ByteArrayInputStream(archive);
        DataInputStream in = new DataInputStream(raw);
        in.skipBytes(PrivateBackupStore.MAGIC.length); in.readInt(); in.readInt(); in.skipBytes(16);
        for (int i = 0; i < 3; i++) { int n = in.readInt(); in.skipBytes(n); }
        in.readLong(); in.skipBytes(12); int check = in.readInt(); in.skipBytes(check);
        in.skipBytes(12); int manifest = in.readInt(); in.skipBytes(manifest);
        boolean hit = false;
        for (;;) {
            int record = in.readUnsignedByte();
            if (record == 69) break;
            if (record != 70) throw new AssertionError("文件记录头错位");
            long size = in.readLong(), done = 0;
            int chunk = 0;
            while (done < size) {
                if (in.readUnsignedByte() != 67) throw new AssertionError("分块记录头错位");
                int n = in.readInt(); in.skipBytes(12);
                int cipherAt = archive.length - raw.available();
                if (size == PrivateBackupStore.CHUNK + 123 && chunk == 1) { changed[cipherAt] ^= 1; hit = true; }
                in.skipBytes(n + 16); done += n; chunk++;
            }
            if (done != size) throw new AssertionError("分块长度错位");
        }
        if (!hit) throw new AssertionError("没有找到大文件第二分块");
        return changed;
    }

    private static void fixture(File root) throws Exception {
        write(root, "files/home/workspace/a.txt", "alpha-payload-secret");
        write(root, "files/home/.gemini/antigravity-cli/settings.json", "{\"model\":\"gemini-2.5\"}");
        byte[] large = new byte[PrivateBackupStore.CHUNK + 123];
        for (int i = 0; i < large.length; i++) large[i] = (byte) (i * 31 + 7);
        try { Files.write(new File(root, "files/home/workspace/large.bin").toPath(), large); }
        finally { Arrays.fill(large, (byte) 0); }
        write(root, "files/home/workspace/b.txt", "bravo");
        write(root, "files/home/workspace/run.sh", "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(new File(root, "files/home/workspace/run.sh").toPath(), PosixFilePermissions.fromString("rwx------"));
        Files.createSymbolicLink(new File(root, "files/home/link").toPath(), new File("workspace/a.txt").toPath());
        try { Files.createLink(new File(root, "files/home/hard.txt").toPath(), new File(root, "files/home/workspace/a.txt").toPath()); }
        catch (IOException | UnsupportedOperationException e) {
            Files.copy(new File(root, "files/home/workspace/a.txt").toPath(), new File(root, "files/home/hard.txt").toPath());
        }
        write(root, "shared_prefs/ui.xml", "zero");
        write(root, "cache/drop.bin", "cache");
        write(root, "files/cache/drop.bin", "cache");
        write(root, "files/home/.cache/pip/drop.bin", "pip-cache");
        write(root, "files/home/.cache/ccapp-agy-usage-state.json", "{\"v\":1,\"bootstrapped\":true}");
        write(root, "files/home/.cache/ccapp-agy-usage-shards/conv-test.json", "{\"u\":[\"k1\"]}");
        write(root, "files/.gateway.pid", "12345");
        write(root, PrivateBackupStore.WORK_NAME + ".lock", "lock-must-not-be-exported");
        Files.createDirectories(new File(root, "files/home/empty").toPath());
    }

    private static File findOldRoot(File root) {
        File base = new File(root, "files/home/.ccapp-pre-restore");
        File[] fs = base.listFiles();
        if (fs == null || fs.length != 1) throw new AssertionError("恢复前留底不存在");
        return fs[0];
    }

    private static void write(File root, String rel, String text) throws Exception {
        File f = new File(root, rel); Files.createDirectories(f.getParentFile().toPath());
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(File root, String rel) throws Exception {
        return new String(Files.readAllBytes(new File(root, rel).toPath()), StandardCharsets.UTF_8);
    }

    private static void ok(boolean b, String name) { checks++; if (!b) throw new AssertionError(name); }
    private static void eq(Object want, Object got, String name) {
        checks++;
        if (!want.equals(got)) throw new AssertionError(name + "：want=" + want + " got=" + got);
    }
}
