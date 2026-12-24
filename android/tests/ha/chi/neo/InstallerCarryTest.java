package ha.chi.neo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * 工具包重装时组件文件的归属（调查 05：重装丢组件）。
 *
 * 回归的是 0.6.11「同一版工具包重装保住组件」漏掉的那条路径：组件经 dpkg 装进来的包，
 * 包清单 var/lib/dpkg/info/<包>.list 会被 carryOver 当成旧工具包的东西，清单里的文件跟着旧 usr 一起删 ——
 * 组件记录却还认这一版是装好的。同一版重装时，组件 MANIFEST / 记录认领的那份 .list 必须跳过。
 *
 * 只造 MANIFEST（不造 files/components/*.json），所以运行时不碰 org.json；用 android.jar 的桩编译即可。
 */
public class InstallerCarryTest {
    static int fail = 0;
    static void check(String what, boolean ok) { if (!ok) fail++; System.out.println((ok ? "✓ " : "✗ ") + what); }

    static void put(File root, String rel, String text) throws Exception {
        File f = new File(root, rel);
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    static final Installer.Progress QUIET = new Installer.Progress() {
        public void step(String m) {}
        public void bytes(long done, long total) {}
    };

    /** 造一套「组件经 pkg 装了一个包」的旧 usr：清单里有组件的文件，也有一条底座包自己的清单 */
    static void componentOld(File old) throws Exception {
        put(old, "var/lib/dpkg/info/comp.list",
            "/data/data/ha.chi.neo/files/usr\n/data/data/ha.chi.neo/files/usr/bin\n"
            + "/data/data/ha.chi.neo/files/usr/bin/comp-tool\n/data/data/ha.chi.neo/files/usr/share/comp/data\n");
        put(old, "bin/comp-tool", "tool");
        put(old, "share/comp/data", "data");
        put(old, "libexec/devkit/components/comp/MANIFEST",
            "x 4 bin/comp-tool\nx 4 share/comp/data\nx 64 var/lib/dpkg/info/comp.list\n");
        put(old, "var/lib/dpkg/info/base.list", "/data/data/ha.chi.neo/files/usr/bin/base-tool\n");
        put(old, "bin/base-tool", "base");
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("hachineo-carry-test-");
        try {
            File files = new File(tmp.toFile(), "files");
            new File(files, "components").mkdirs();

            File old1 = new File(files, "usr.old"), neu1 = new File(files, "usr");
            old1.mkdirs(); neu1.mkdirs();
            componentOld(old1);
            Installer.carryOver(old1, neu1, files, true, "sha-same", QUIET);
            check("同一版重装：组件自己的程序跟着搬（它的 dpkg 清单不能算底座）", new File(neu1, "bin/comp-tool").isFile());
            check("同一版重装：组件的包数据跟着搬", new File(neu1, "share/comp/data").isFile());
            check("同一版重装：组件清单本身跟着搬", new File(neu1, "var/lib/dpkg/info/comp.list").isFile());
            check("同一版重装：真正的底座包文件不搬（新工具包自己带）", !new File(neu1, "bin/base-tool").exists());

            File old2 = new File(files, "usr2.old"), neu2 = new File(files, "usr2");
            old2.mkdirs(); neu2.mkdirs();
            componentOld(old2);
            Installer.carryOver(old2, neu2, files, false, "", QUIET);
            check("换版本：组件文件不搬（旧工具包上的）", !new File(neu2, "bin/comp-tool").exists());
            check("换版本：底座文件也不搬", !new File(neu2, "bin/base-tool").exists());

            // 共享运行库名称消歧（多共享层：lib-clang / lib-guile / lib-libllvm / lib-openjdk-21）
            check("共享库中文消歧", "共享运行库（clang）".equals(Installer.formatModuleName("lib-clang", "shared", "共享运行库", true)));
            check("共享库英文消歧", "Shared libraries (openjdk-21)".equals(Installer.formatModuleName("lib-openjdk-21", "shared", "Shared libraries", false)));
            check("共享库已带后缀不重复拼接", "共享运行库（guile）".equals(Installer.formatModuleName("lib-guile", "shared", "共享运行库（guile）", true)));
            check("普通模块原样返回", "C/C++ 构建".equals(Installer.formatModuleName("build", "module", "C/C++ 构建", true)));

            // GwRuntime 基础包复用判断：工具包未升级到钉住版本时保留，已是同一版或失败时删除
            check("GwRuntime 升级前保留基础包", GwRuntime.shouldKeepBaseForUpdater("sha-new", "sha-old", true));
            check("GwRuntime 首装无已装版本时保留基础包", GwRuntime.shouldKeepBaseForUpdater("sha-new", "", true));
            check("GwRuntime 已是同一版工具包时不保留", !GwRuntime.shouldKeepBaseForUpdater("sha-same", "sha-same", true));
            check("GwRuntime 提取失败时不保留", !GwRuntime.shouldKeepBaseForUpdater("sha-new", "sha-old", false));
            check("GwRuntime 缺钉子 sha 时不保留", !GwRuntime.shouldKeepBaseForUpdater("", "sha-old", true));

            // R-95：独立下载器（InstallDownload）与重启 usr.old / CARRY_TRY 恢复保护回归
            testDownloadSpaceAndReusableBytes(tmp);
            testDownloadRangeResumeAndHashInvalidation(tmp);
            testDownloadSegmentedAndFallback(tmp);
            testDownloadHashMismatchAndBadHostShunning(tmp);
            testDownloadMirrorRankingAndProbe(tmp);
            testDownloadSegmentedCancel(tmp);
            testRestartUsrOldAndCarryTryRecovery(tmp);
            testMigrateExistingInstallCrashRecovery(tmp);
            testMoveEntryNoSymlinkRenameAndCarrySymlink(tmp);
            testRelocLedgerExcludedAndBackupsPreserved(tmp);
        } finally {
            try (java.util.stream.Stream<Path> s = Files.walk(tmp)) {
                s.sorted(Comparator.reverseOrder()).forEach((p) -> { try { Files.delete(p); } catch (Exception ignored) { /* 清理测试临时目录 */ } });
            }
        }
        System.out.println(fail == 0 ? "ALL PASS" : (fail + " FAILED"));
        if (fail != 0) System.exit(1);
    }

    private static final InstallDownload.Config FAST_CFG =
        new InstallDownload.Config(4, 4096L, 1024, 15L, 15L, 60L, 20L, 250L, 1500L);

    private static byte[] makePayload(int len, int seed) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) b[i] = (byte) ((i * 31 + seed * 17 + (i >> 8)) & 0xff);
        return b;
    }

    private static String sha256Bytes(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return InstallDownload.hex(md.digest(data));
    }

    private static final class MockMirror implements AutoCloseable {
        final HttpServer srv;
        final ExecutorService exec;
        final String host;
        final int port;
        final List<String> ranges = new CopyOnWriteArrayList<>();
        final AtomicInteger hits = new AtomicInteger();
        volatile byte[] body;
        volatile boolean supportRange = true;
        volatile long delayMs = 0L;
        volatile long reportedTotalOverride = -1L;
        volatile int forceStatus = 0;
        volatile CountDownLatch stallLatch = null;
        volatile CountDownLatch requestArrived = null;

        MockMirror(String host, byte[] body) throws IOException {
            this.host = host;
            this.body = body;
            this.srv = HttpServer.create(new InetSocketAddress(InetAddress.getByName(host), 0), 32);
            this.port = srv.getAddress().getPort();
            this.exec = Executors.newCachedThreadPool();
            srv.setExecutor(exec);
            srv.createContext("/", this::handle);
            srv.start();
        }

        String url(String path) { return "http://" + host + ":" + port + path; }

        private void handle(HttpExchange ex) throws IOException {
            hits.incrementAndGet();
            String rng = ex.getRequestHeaders().getFirst("Range");
            if (rng != null) ranges.add(rng);
            CountDownLatch arrived = requestArrived;
            if (arrived != null) arrived.countDown();
            if (delayMs > 0) {
                try { Thread.sleep(delayMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
            if (forceStatus > 0) {
                ex.sendResponseHeaders(forceStatus, -1);
                ex.close();
                return;
            }
            CountDownLatch stall = stallLatch;
            byte[] data = body;
            long totalLen = reportedTotalOverride >= 0 ? reportedTotalOverride : data.length;
            if (supportRange && rng != null && rng.startsWith("bytes=")) {
                String spec = rng.substring(6).trim();
                int dash = spec.indexOf('-');
                int start = Integer.parseInt(spec.substring(0, dash));
                int end = dash + 1 < spec.length() ? Integer.parseInt(spec.substring(dash + 1)) : data.length - 1;
                if (end >= data.length) end = data.length - 1;
                int len = Math.max(0, end - start + 1);
                ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
                ex.sendResponseHeaders(206, len);
                try (OutputStream out = ex.getResponseBody()) {
                    if (stall != null) {
                        out.write(data, start, Math.min(16, len));
                        out.flush();
                        try { stall.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* 取消测试解除阻塞 */ }
                        return;
                    }
                    out.write(data, start, len);
                }
                return;
            }
            ex.sendResponseHeaders(200, totalLen);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(data);
            }
        }

        @Override
        public void close() {
            srv.stop(0);
            exec.shutdownNow();
        }
    }

    private static void testDownloadSpaceAndReusableBytes(Path tmp) throws Exception {
        File dir = Files.createDirectories(tmp.resolve("dl-space")).toFile();
        byte[] data = makePayload(4096, 1);
        String sha = sha256Bytes(data);
        File done = new File(dir, "devkit.tar.gz");
        File part = new File(done.getPath() + ".part");
        File tag = new File(done.getPath() + ".sha256");

        // 1. 损坏同名 done 文件（长度相同但 sha 不符）不得计入 reusableBytes（E-08）
        byte[] corrupt = makePayload(4096, 99);
        Files.write(done.toPath(), corrupt);
        check("E-08：损坏 done 文件 reusableBytes 必须为 0", InstallDownload.reusableBytes(done, data.length, sha) == 0L);

        // 2. 有效 .part + 匹配 .sha256 计入 reusableBytes
        Files.write(part.toPath(), Arrays.copyOf(data, 1500));
        Files.writeString(tag.toPath(), sha + "\n");
        check("E-08：同哈希 .part 计入 reusableBytes=1500", InstallDownload.reusableBytes(done, data.length, sha) == 1500L);

        // 3. 变哈希 .sha256 标签使 .part 不可复用
        Files.writeString(tag.toPath(), "different-sha\n");
        check("E-08：哈希变化后旧 .part reusableBytes=0", InstallDownload.reusableBytes(done, data.length, sha) == 0L);

        // 4. 完整且哈希匹配的 done 文件直接全量复用
        Files.write(done.toPath(), data);
        check("E-08：完整已核 done 文件 reusableBytes=size", InstallDownload.reusableBytes(done, data.length, sha) == data.length);

        // 5. 空间不足校验（NoSpace）
        long needWithTar = InstallDownload.devkitSpaceNeed(100L << 20, 20L << 20, 300L << 20);
        check("devkitSpaceNeed 按未下 gz + tar + 400MiB 估算", needWithTar == (80L << 20) + (300L << 20) + (400L << 20));
        long needNoTar = InstallDownload.devkitSpaceNeed(100L << 20, 0L, 0L);
        check("devkitSpaceNeed 无 tar 时按 gz*3 + 400MiB 估算", needNoTar == (100L << 20) + (300L << 20) + (400L << 20));
        boolean threwNoSpace = false;
        try {
            InstallDownload.ensureSpace(needWithTar, needWithTar - 1L);
        } catch (InstallDownload.NoSpace expected) {
            threwNoSpace = expected.need == needWithTar && expected.free == needWithTar - 1L
                && expected.getMessage() != null && expected.getMessage().contains("存储空间不够");
        }
        check("空间不足抛 InstallDownload.NoSpace 且文案包含空间提示", threwNoSpace);
        InstallDownload.ensureSpace(needWithTar, needWithTar);
        check("空间刚好满足时 ensureSpace 放行", true);
        check("Installer.NoSpace 保持继承 InstallDownload.NoSpace",
            new Installer.NoSpace(needWithTar, 0L) instanceof InstallDownload.NoSpace);
    }

    private static void testDownloadRangeResumeAndHashInvalidation(Path tmp) throws Exception {
        File dir = Files.createDirectories(tmp.resolve("dl-resume")).toFile();
        byte[] data = makePayload(6000, 2); // < 2 * FAST_CFG.minSeg (8192) -> 走单线 fetchRange
        String sha = sha256Bytes(data);
        try (MockMirror m = new MockMirror("127.0.0.1", data)) {
            File done = new File(dir, "pkg.tar.gz");
            File part = new File(done.getPath() + ".part");
            File tag = new File(done.getPath() + ".sha256");
            // 预置前半段 .part 与匹配 .sha256
            Files.write(part.toPath(), Arrays.copyOf(data, 2500));
            Files.writeString(tag.toPath(), sha + "\n");

            AtomicLong maxDone = new AtomicLong();
            AtomicLong lastTotal = new AtomicLong();
            InstallDownload dl = new InstallDownload(dir, new InstallDownload.Progress() {
                @Override public void step(String msg) {}
                @Override public void bytes(long d, long t) { maxDone.set(Math.max(maxDone.get(), d)); lastTotal.set(t); }
            }, FAST_CFG);

            File got = dl.download(m.url("/pkg.tar.gz"), null, done, data.length, sha);
            check("单线同哈希断点续传返回目标文件", got.equals(done) && done.isFile());
            check("单线同哈希续传发送了 bytes=2500- Range 请求", m.ranges.contains("bytes=2500-"));
            check("单线同哈希续传拼装后字节与 sha256 完全一致", Arrays.equals(Files.readAllBytes(done.toPath()), data));
            check("单线续传完成后清理 .part 与 .sha256", !part.exists() && !tag.exists());
            check("单线续传进度回调达到总长度", maxDone.get() == data.length && lastTotal.get() == data.length);
            check("单线续传记录 lastHost", "127.0.0.1".equals(dl.lastHost()));

            // 变哈希重下：预置旧版 .part / .part.seg 与不匹配 .sha256，必须清掉并完整重下
            File done2 = new File(dir, "pkg2.tar.gz");
            File part2 = new File(done2.getPath() + ".part");
            File seg2 = new File(part2.getPath() + ".seg");
            File tag2 = new File(done2.getPath() + ".sha256");
            Files.write(part2.toPath(), makePayload(2500, 77));
            Files.writeString(seg2.toPath(), "0 5999 2500\n");
            Files.writeString(tag2.toPath(), "stale-version-sha\n");
            m.ranges.clear();
            dl.download(m.url("/pkg2.tar.gz"), null, done2, data.length, sha);
            check("变哈希重下不复用旧偏移（未发 bytes=2500-）", !m.ranges.contains("bytes=2500-"));
            check("变哈希重下内容与新版 sha256 一致且清理 .seg",
                Arrays.equals(Files.readAllBytes(done2.toPath()), data) && !seg2.exists() && !part2.exists());
        }
    }

    private static void testDownloadSegmentedAndFallback(Path tmp) throws Exception {
        File dir = Files.createDirectories(tmp.resolve("dl-seg")).toFile();
        byte[] data = makePayload(32 * 1024, 3); // 32 KiB >= 2 * 4096 -> 4 路分段并行下载
        String sha = sha256Bytes(data);
        try (MockMirror m = new MockMirror("127.0.0.1", data)) {
            InstallDownload dl = new InstallDownload(dir, QUIET, FAST_CFG);

            // 1. 全新 4 路分段并行下载
            File done = new File(dir, "seg-fresh.tar.gz");
            dl.download(m.url("/seg.tar.gz"), null, done, data.length, sha);
            long pieceReqs = m.ranges.stream().filter(r -> !"bytes=0-0".equals(r)).count();
            check("分段并行下载发起 4 段 Range 请求", pieceReqs >= 4);
            check("分段并行下载字节与 sha256 一致且清理 .part.seg",
                Arrays.equals(Files.readAllBytes(done.toPath()), data)
                    && !new File(done.getPath() + ".part.seg").exists()
                    && !new File(done.getPath() + ".part").exists());

            // 2. 分段断点续传（前两段已完成、第 3 段已下一半、第 4 段 0 字节）
            m.ranges.clear();
            File doneRes = new File(dir, "seg-resume.tar.gz");
            File partRes = new File(doneRes.getPath() + ".part");
            File segRes = new File(partRes.getPath() + ".seg");
            File tagRes = new File(doneRes.getPath() + ".sha256");
            byte[] partial = new byte[data.length];
            System.arraycopy(data, 0, partial, 0, 20480); // 段0(0..8191)+段1(8192..16383)+段2前半(16384..20479)
            Files.write(partRes.toPath(), partial);
            Files.writeString(segRes.toPath(),
                "0 8191 8192\n"
                + "8192 16383 8192\n"
                + "16384 24575 4096\n"
                + "24576 32767 0\n");
            Files.writeString(tagRes.toPath(), sha + "\n");

            dl.download(m.url("/seg.tar.gz"), null, doneRes, data.length, sha);
            check("分段续传仅请求未完成段（20480-24575 与 24576-32767）",
                m.ranges.contains("bytes=20480-24575") && m.ranges.contains("bytes=24576-32767")
                    && !m.ranges.contains("bytes=0-8191") && !m.ranges.contains("bytes=8192-16383"));
            check("分段续传最终内容完整校验通过", Arrays.equals(Files.readAllBytes(doneRes.toPath()), data) && !segRes.exists());

            // 3. 残留 .part.seg 但服务端不支持 Range（回 200）-> 清理 .part.seg 自动回退单线 fetchRange
            m.supportRange = false;
            m.ranges.clear();
            File doneFb = new File(dir, "seg-fallback.tar.gz");
            File partFb = new File(doneFb.getPath() + ".part");
            File segFb = new File(partFb.getPath() + ".seg");
            File tagFb = new File(doneFb.getPath() + ".sha256");
            Files.write(partFb.toPath(), new byte[data.length]);
            Files.writeString(segFb.toPath(), "0 16383 0\n16384 32767 0\n");
            Files.writeString(tagFb.toPath(), sha + "\n");

            dl.download(m.url("/seg.tar.gz"), null, doneFb, data.length, sha);
            check("无 Range 回退 200：不陷入死循环且完整下载校验通过",
                Arrays.equals(Files.readAllBytes(doneFb.toPath()), data) && !segFb.exists() && !partFb.exists());
        }
    }

    private static void testDownloadHashMismatchAndBadHostShunning(Path tmp) throws Exception {
        File dir = Files.createDirectories(tmp.resolve("dl-hash")).toFile();
        byte[] good = makePayload(3000, 4); // < 4 * probeBytes (4096) -> 不走测速，按原顺序先打 127.0.0.1
        byte[] bad = makePayload(3000, 88);
        String goodSha = sha256Bytes(good);

        try (MockMirror badSrv = new MockMirror("127.0.0.1", bad);
             MockMirror goodSrv = new MockMirror("127.0.0.2", good)) {
            // 1. 单源哈希错：抛 sha256 异常且不落 done 文件
            InstallDownload dlSingle = new InstallDownload(dir, QUIET, FAST_CFG);
            File failFile = new File(dir, "bad-only.tar.gz");
            boolean badThrew = false;
            try {
                dlSingle.download(badSrv.url("/f"), null, failFile, good.length, goodSha);
            } catch (IOException expected) {
                badThrew = expected.getMessage() != null && expected.getMessage().contains("sha256");
            }
            check("单源哈希不符抛 sha256 异常且未生成 done", badThrew && !failFile.exists() && !new File(failFile.getPath() + ".part").exists());

            // 2. 双源：主源 127.0.0.1 哈希错 -> 记入 badHosts 并切换至 127.0.0.2 成功
            InstallDownload dlMulti = new InstallDownload(dir, QUIET, FAST_CFG);
            File ok1 = new File(dir, "failover-1.tar.gz");
            dlMulti.download(badSrv.url("/f"), new String[] { goodSrv.url("/f") }, ok1, good.length, goodSha);
            check("主源哈希错自动切备用源成功", Arrays.equals(Files.readAllBytes(ok1.toPath()), good) && "127.0.0.2".equals(dlMulti.lastHost()));
            check("坏源 127.0.0.1 被拉入 badHosts", dlMulti.badHostsSnapshot().contains("127.0.0.1"));

            // 3. 同一实例后续下载：即使 127.0.0.1 排在首位也会先跳过它直连 127.0.0.2
            int badHitsBefore = badSrv.hits.get();
            File ok2 = new File(dir, "failover-2.tar.gz");
            dlMulti.download(badSrv.url("/f2"), new String[] { goodSrv.url("/f2") }, ok2, good.length, goodSha);
            check("后续文件优先避开 badHosts（127.0.0.1 未再被请求）",
                badSrv.hits.get() == badHitsBefore && "127.0.0.2".equals(dlMulti.lastHost()));
        }
    }

    private static void testDownloadMirrorRankingAndProbe(Path tmp) throws Exception {
        File dir = Files.createDirectories(tmp.resolve("dl-rank")).toFile();
        byte[] data = makePayload(6000, 5);
        try (MockMirror slow206 = new MockMirror("127.0.0.1", data);
             MockMirror fast206 = new MockMirror("127.0.0.2", data);
             MockMirror noRange200 = new MockMirror("127.0.0.3", data);
             MockMirror wrongSize = new MockMirror("127.0.0.4", data)) {
            slow206.delayMs = 90L;
            fast206.delayMs = 0L;
            noRange200.supportRange = false;
            wrongSize.reportedTotalOverride = data.length + 123L;

            long pFast = InstallDownload.probe(fast206.url("/x"), data.length, 1024);
            long pSlow = InstallDownload.probe(slow206.url("/x"), data.length, 1024);
            long pNoRng = InstallDownload.probe(noRange200.url("/x"), data.length, 1024);
            long pWrong = InstallDownload.probe(wrongSize.url("/x"), data.length, 1024);
            check("probe：fast 206 耗时正常且低于 NO_RANGE", pFast >= 1L && pFast < InstallDownload.NO_RANGE);
            check("probe：slow 206 慢于 fast 206 且低于 NO_RANGE", pSlow > pFast && pSlow < InstallDownload.NO_RANGE);
            check("probe：不认 Range(200) 加 NO_RANGE 惩罚", pNoRng >= InstallDownload.NO_RANGE);
            check("probe：总大小不符返回 -2", pWrong == -2L);

            InstallDownload dl = new InstallDownload(dir, QUIET, FAST_CFG);
            List<String> cands = Arrays.asList(
                wrongSize.url("/x"), noRange200.url("/x"), slow206.url("/x"), fast206.url("/x"));
            List<String> ranked = dl.rank(cands, data.length);
            check("rank：剔除大小不符源，顺序为 fast206 -> slow206 -> noRange200",
                ranked.size() == 3
                    && "127.0.0.2".equals(InstallDownload.host(ranked.get(0)))
                    && "127.0.0.1".equals(InstallDownload.host(ranked.get(1)))
                    && "127.0.0.3".equals(InstallDownload.host(ranked.get(2))));
            check("rank：缓存 hostRank 快照",
                Arrays.asList("127.0.0.2", "127.0.0.1", "127.0.0.3").equals(dl.hostRankSnapshot()));

            // 第二次 rank 走缓存排序，不再发网络探测
            int hitsBefore = fast206.hits.get();
            List<String> rankedCached = dl.rank(Arrays.asList(noRange200.url("/y"), fast206.url("/y")), data.length);
            check("rank 二次复用缓存名次且零网络探测",
                fast206.hits.get() == hitsBefore
                    && "127.0.0.2".equals(InstallDownload.host(rankedCached.get(0)))
                    && "127.0.0.3".equals(InstallDownload.host(rankedCached.get(1))));
        }
    }

    private static void testDownloadSegmentedCancel(Path tmp) throws Exception {
        File dir = Files.createDirectories(tmp.resolve("dl-cancel")).toFile();
        byte[] data = makePayload(32 * 1024, 6);
        try (MockMirror stalled = new MockMirror("127.0.0.1", data)) {
            CountDownLatch arrived = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            stalled.requestArrived = arrived;
            stalled.stallLatch = release;

            InstallDownload dl = new InstallDownload(dir, QUIET, FAST_CFG);
            File part = new File(dir, "cancel.tar.gz.part");
            File seg = new File(part.getPath() + ".seg");
            AtomicBoolean caughtIo = new AtomicBoolean();
            Thread worker = new Thread(() -> {
                try {
                    dl.fetchSegmented(stalled.url("/stall"), part, seg, data.length);
                } catch (IOException expected) {
                    caughtIo.set(true);
                }
            }, "test-cancel-dl");
            worker.start();
            check("分段取消测试：工作线程已发出 Range 请求", arrived.await(3, TimeUnit.SECONDS));
            worker.interrupt();
            worker.join(3000);
            release.countDown();
            check("中断分段下载及时退出并抛 IOException", !worker.isAlive() && caughtIo.get());
        }
    }

    /**
     * 在独立子优先类加载器里用真实 NIO 文件系统实现 android.system.Os 桩，直接验证 Installer 未被改动的目录切换、
     * usr.old 恢复保护、swapIn 失败回滚与 CARRY_TRY（搬移前落盘标记）防卡死重启事务。
     */
    private static void testRestartUsrOldAndCarryTryRecovery(Path tmp) throws Exception {
        Path box = Files.createDirectories(tmp.resolve("recover-box"));
        Path stubSrc = box.resolve("src");
        Path stubOut = Files.createDirectories(box.resolve("stubs"));

        Path osJava = stubSrc.resolve("android/system/Os.java");
        Path statJava = stubSrc.resolve("android/system/StructStat.java");
        Path errnoJava = stubSrc.resolve("android/system/ErrnoException.java");
        Path logJava = stubSrc.resolve("android/util/Log.java");
        Path jsonJava = stubSrc.resolve("org/json/JSONObject.java");
        Path jsonArrJava = stubSrc.resolve("org/json/JSONArray.java");
        Path jsonExJava = stubSrc.resolve("org/json/JSONException.java");
        Files.createDirectories(osJava.getParent());
        Files.createDirectories(logJava.getParent());
        Files.createDirectories(jsonJava.getParent());

        Files.writeString(errnoJava,
            "package android.system;\n"
            + "public final class ErrnoException extends Exception {\n"
            + "  public final int errno;\n"
            + "  public ErrnoException(String fn, int errno) { super(fn + \" failed (errno=\" + errno + \")\"); this.errno = errno; }\n"
            + "}\n");
        Files.writeString(statJava,
            "package android.system;\n"
            + "public final class StructStat {\n"
            + "  public final int st_mode;\n"
            + "  public StructStat(int mode) { this.st_mode = mode; }\n"
            + "}\n");
        Files.writeString(osJava,
            "package android.system;\n"
            + "import java.nio.file.*;\n"
            + "public final class Os {\n"
            + "  public static volatile String FAIL_RENAME_FROM = null;\n"
            + "  public static StructStat lstat(String path) throws ErrnoException {\n"
            + "    Path p = Paths.get(path);\n"
            + "    if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) throw new ErrnoException(\"lstat\", 2);\n"
            + "    if (Files.isSymbolicLink(p)) return new StructStat(0120777);\n"
            + "    if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) return new StructStat(0040755);\n"
            + "    return new StructStat(0100644);\n"
            + "  }\n"
            + "  public static void chmod(String path, int mode) {}\n"
            + "  public static void rename(String from, String to) throws ErrnoException {\n"
            + "    if (FAIL_RENAME_FROM != null && FAIL_RENAME_FROM.equals(from)) throw new ErrnoException(\"rename\", 5);\n"
            + "    try { Files.move(Paths.get(from), Paths.get(to), StandardCopyOption.REPLACE_EXISTING); }\n"
            + "    catch (Exception e) { throw new ErrnoException(\"rename\", 5); }\n"
            + "  }\n"
            + "  public static void symlink(String target, String link) throws ErrnoException {\n"
            + "    try { Files.createSymbolicLink(Paths.get(link), Paths.get(target)); }\n"
            + "    catch (Exception e) { throw new ErrnoException(\"symlink\", 5); }\n"
            + "  }\n"
            + "  public static void link(String existing, String link) throws ErrnoException {\n"
            + "    try { Files.createLink(Paths.get(link), Paths.get(existing)); }\n"
            + "    catch (Exception e) { throw new ErrnoException(\"link\", 5); }\n"
            + "  }\n"
            + "}\n");
        Files.writeString(logJava,
            "package android.util;\n"
            + "public final class Log {\n"
            + "  public static int i(String t, String m) { return 0; }\n"
            + "  public static int w(String t, String m) { return 0; }\n"
            + "}\n");
        Files.writeString(jsonExJava,
            "package org.json;\n"
            + "public class JSONException extends Exception { public JSONException(String m) { super(m); } }\n");
        Files.writeString(jsonArrJava,
            "package org.json;\n"
            + "public class JSONArray { public int length() { return 0; } public String optString(int i) { return \"\"; } public String optString(int i, String d) { return d; } }\n");
        Files.writeString(jsonJava,
            "package org.json;\n"
            + "public class JSONObject {\n"
            + "  public JSONObject() {}\n"
            + "  public JSONObject(String s) {}\n"
            + "  public String optString(String k) { return \"\"; }\n"
            + "  public String optString(String k, String d) { return d; }\n"
            + "  public JSONArray optJSONArray(String k) { return null; }\n"
            + "  public JSONObject put(String k, Object v) { return this; }\n"
            + "}\n");

        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        if (jc == null) throw new IllegalStateException("JDK JavaCompiler unavailable");
        int rc = jc.run(null, null, null, "-cp", System.getProperty("java.class.path"), "-d", stubOut.toString(),
            errnoJava.toString(), statJava.toString(), osJava.toString(), logJava.toString(),
            jsonExJava.toString(), jsonArrJava.toString(), jsonJava.toString());
        if (rc != 0) throw new IllegalStateException("recover stub compile failed: " + rc);

        URL outUrl = InstallerCarryTest.class.getProtectionDomain().getCodeSource().getLocation();
        URL[] urls = new URL[] { stubOut.toUri().toURL(), outUrl };
        try (URLClassLoader cl = new URLClassLoader(urls, InstallerCarryTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> c = findLoadedClass(name);
                    if (c == null && (name.startsWith("android.system.")
                        || "android.util.Log".equals(name)
                        || name.startsWith("org.json.")
                        || name.startsWith("ha.chi.neo."))) {
                        try { c = findClass(name); } catch (ClassNotFoundException ignored) { /* 委派父加载器 */ }
                    }
                    if (c == null) return super.loadClass(name, resolve);
                    if (resolve) resolveClass(c);
                    return c;
                }
            }
        }) {
            Class<?> insCls = cl.loadClass("ha.chi.neo.Installer");
            Class<?> progCls = cl.loadClass("ha.chi.neo.Installer$Progress");
            Class<?> envCls = cl.loadClass("ha.chi.neo.Env");
            Class<?> osCls = cl.loadClass("android.system.Os");

            Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            Object unsafe = unsafeField.get(null);
            Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);

            Object quietProg = java.lang.reflect.Proxy.newProxyInstance(
                cl, new Class<?>[] { progCls }, (proxy, method, methodArgs) -> null);
            Constructor<?> insCtor = insCls.getDeclaredConstructor(envCls, progCls);
            insCtor.setAccessible(true);
            Method needsRecM = insCls.getDeclaredMethod("needsRecovery");
            needsRecM.setAccessible(true);
            Method recoverM = insCls.getDeclaredMethod("recover");
            recoverM.setAccessible(true);
            Method swapInM = insCls.getDeclaredMethod("swapIn", File.class);
            swapInM.setAccessible(true);
            Method carryOnceM = insCls.getDeclaredMethod("carryOverOnce", File.class, boolean.class, String.class);
            carryOnceM.setAccessible(true);
            Field carrySkippedF = insCls.getDeclaredField("carrySkipped");
            carrySkippedF.setAccessible(true);
            Field failRenameF = osCls.getDeclaredField("FAIL_RENAME_FROM");

            // 场景 A：干净目录 -> needsRecovery=false, recover=false
            File fA = Files.createDirectories(box.resolve("caseA/files")).toFile();
            File usrA = Files.createDirectories(new File(fA, "usr").toPath()).toFile();
            put(usrA, ".devkit-ok", "{\"sha256\":\"ok\"}\n");
            Object envA = alloc.invoke(unsafe, envCls);
            setField(envA, "files", fA);
            setField(envA, "usr", usrA);
            Object insA = insCtor.newInstance(envA, quietProg);
            check("恢复保护：干净目录 needsRecovery=false", !(Boolean) needsRecM.invoke(insA));
            check("恢复保护：干净目录 recover=false", !(Boolean) recoverM.invoke(insA));

            // 场景 B：换名中途崩溃（usr 不在，usr.old 在，usr.new 无 pending）-> recover 将 usr.old 退回 usr
            File fB = Files.createDirectories(box.resolve("caseB/files")).toFile();
            File usrB = new File(fB, "usr");
            File oldB = new File(fB, "usr.old");
            put(oldB, "bin/keep-me", "old-version-binary");
            put(oldB, ".devkit-ok", "{\"sha256\":\"old\"}\n");
            put(new File(fB, "usr.new"), "bin/half", "half-unpacked");
            Object envB = alloc.invoke(unsafe, envCls);
            setField(envB, "files", fB);
            setField(envB, "usr", usrB);
            Object insB = insCtor.newInstance(envB, quietProg);
            check("重启恢复 usr.old：needsRecovery=true", (Boolean) needsRecM.invoke(insB));
            check("重启恢复 usr.old：recover=true", (Boolean) recoverM.invoke(insB));
            check("重启恢复 usr.old：旧版完整退回 usr 且删掉残缺 usr.new",
                new File(usrB, "bin/keep-me").isFile() && !oldB.exists() && !new File(fB, "usr.new").exists());

            // 场景 C：swapIn 第二次换名失败 -> 自动把 usr.old 换回 usr，旧版无损
            File fC = Files.createDirectories(box.resolve("caseC/files")).toFile();
            File usrC = new File(fC, "usr");
            File neuC = new File(fC, "usr.new");
            put(usrC, "bin/live", "live-ok");
            put(neuC, "bin/next", "next-pkg");
            Object envC = alloc.invoke(unsafe, envCls);
            setField(envC, "files", fC);
            setField(envC, "usr", usrC);
            Object insC = insCtor.newInstance(envC, quietProg);
            failRenameF.set(null, neuC.getPath());
            boolean swapThrew = false;
            try {
                swapInM.invoke(insC, neuC);
            } catch (java.lang.reflect.InvocationTargetException expected) {
                swapThrew = expected.getCause() instanceof IOException;
            } finally {
                failRenameF.set(null, null);
            }
            check("swapIn 第二次换名失败抛 IOException 并回滚 usr.old -> usr",
                swapThrew && new File(usrC, "bin/live").isFile() && !new File(fC, "usr.old").exists());

            // 场景 D：CARRY_TRY 搬移前落盘恢复标记（正常完成清除标记；上次带标记重启则跳过搬移并保留 usr.old-kept）
            File fD = Files.createDirectories(box.resolve("caseD/files")).toFile();
            File usrD = Files.createDirectories(new File(fD, "usr").toPath()).toFile();
            File oldD = new File(fD, "usr.old");
            put(oldD, "bin/user-pip-tool", "user-tool");
            Object envD = alloc.invoke(unsafe, envCls);
            setField(envD, "files", fD);
            setField(envD, "usr", usrD);
            Object insD = insCtor.newInstance(envD, quietProg);
            carryOnceM.invoke(insD, oldD, false, "");
            check("CARRY_TRY 正常搬移：用户文件搬进新 usr、清除 .carry-try 且 carrySkipped=false",
                new File(usrD, "bin/user-pip-tool").isFile()
                    && !new File(fD, ".carry-try").exists()
                    && !(Boolean) carrySkippedF.get(insD));

            // 模拟上次搬移中途崩溃，磁盘残留 .carry-try
            File oldD2 = new File(fD, "usr.old");
            put(oldD2, "bin/stuck-user-tool", "kept-safe");
            put(fD, ".carry-try", "{\"at\":12345}\n");
            carryOnceM.invoke(insD, oldD2, false, "");
            check("CARRY_TRY 崩溃重启保护：跳过搬移(carrySkipped=true)、旧目录保留为 usr.old-kept 并清标记",
                (Boolean) carrySkippedF.get(insD)
                    && new File(fD, "usr.old-kept/bin/stuck-user-tool").isFile()
                    && !oldD2.exists()
                    && !new File(fD, ".carry-try").exists());
        }
    }

    private static void setField(Object target, String name, Object val) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }

    private static byte[] makeFakeElf(String payload) {
        byte[] body = payload.getBytes(StandardCharsets.US_ASCII);
        byte[] elf = new byte[4 + body.length + 1];
        elf[0] = 0x7f; elf[1] = 'E'; elf[2] = 'L'; elf[3] = 'F';
        System.arraycopy(body, 0, elf, 4, body.length);
        elf[elf.length - 1] = 0;
        return elf;
    }

    private static void testMigrateExistingInstallCrashRecovery(Path tmp) throws Exception {
        final String pkg = "ha.chi.codnexture";
        // 场景 1：relocateCrossPkg 已改完所有 ELF/文本后进程被杀，磁盘残留 .pending、无 MARKER_V2，MANIFEST 仍是改写前哈希
        File data1 = Files.createDirectories(tmp.resolve("reloc-rec1/data/" + pkg)).toFile();
        File files1 = Files.createDirectories(new File(data1, "files").toPath()).toFile();
        File usr1 = Files.createDirectories(new File(files1, "usr").toPath()).toFile();
        File home1 = Files.createDirectories(new File(files1, "home").toPath()).toFile();

        byte[] sshOrig = makeFakeElf("/data/data/ha.chi.neo/files/usr/etc/ssh");
        byte[] sshPatched = makeFakeElf("/data/data/ha.chi.codnexture/us/etc/ssh");
        byte[] libcOrig = makeFakeElf("/data/data/ha.chi.neo/files/usr/glibc/etc");
        byte[] libcPatched = makeFakeElf("/data/data/ha.chi.codnexture/us/glibc/etc");
        byte[] textOrig = "PREFIX=/data/data/ha.chi.neo/files/usr\n".getBytes(StandardCharsets.UTF_8);
        byte[] textPatched = ("PREFIX=" + usr1.getPath() + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] corruptElf = makeFakeElf("/unrelated/corrupt/payload/without/pkg");
        byte[] ldSkipElf = makeFakeElf("/data/data/ha.chi.codnexture/us/glibc");

        Files.createDirectories(new File(usr1, "bin").toPath());
        Files.createDirectories(new File(usr1, "etc/profile.d").toPath());
        Files.createDirectories(new File(usr1, "glibc/lib").toPath());
        Files.createDirectories(new File(usr1, "libexec/devkit/modules/glibc").toPath());
        Files.write(new File(usr1, "bin/ssh").toPath(), sshPatched);
        Files.write(new File(usr1, "etc/profile.d/init.sh").toPath(), textPatched);
        Files.write(new File(usr1, "bin/corrupt-elf").toPath(), corruptElf);
        Files.write(new File(usr1, "glibc/lib/ld-linux-aarch64.so.1").toPath(), ldSkipElf);
        Files.write(new File(usr1, "glibc/lib/libc.so.6").toPath(), libcPatched);

        String bogusCorruptLine = "0000000000000000000000000000000000000000000000000000000000000000 12 bin/corrupt-elf";
        String bogusLdLine = "1111111111111111111111111111111111111111111111111111111111111111 12 glibc/lib/ld-linux-aarch64.so.1";
        String baseManifest =
            sha256Bytes(sshOrig) + " " + sshOrig.length + " bin/ssh\n"
            + sha256Bytes(textOrig) + " " + textOrig.length + " etc/profile.d/init.sh\n"
            + bogusCorruptLine + "\n"
            + bogusLdLine + "\n";
        put(usr1, ".devkit-manifest", baseManifest);
        put(usr1, "libexec/devkit/modules/glibc/MANIFEST",
            sha256Bytes(libcOrig) + " " + libcOrig.length + " glibc/lib/libc.so.6\n");
        put(usr1, DevkitCrossPkgRelocator.MARKER_V2_PENDING, pkg + "\n");

        boolean migrated1 = DevkitCrossPkgRelocator.migrateExistingInstall(data1, usr1, home1, pkg);
        check("崩溃恢复(全已补丁)：migrateExistingInstall 返回 true", migrated1);
        check("崩溃恢复(全已补丁)：落盘 MARKER_V2 并清理 .pending",
            new File(usr1, DevkitCrossPkgRelocator.MARKER_V2).isFile()
                && pkg.equals(Files.readString(new File(usr1, DevkitCrossPkgRelocator.MARKER_V2).toPath()).trim())
                && !new File(usr1, DevkitCrossPkgRelocator.MARKER_V2_PENDING).exists());
        String rebasedBase = Files.readString(new File(usr1, ".devkit-manifest").toPath());
        String expectedSsh = sha256Bytes(sshPatched) + " " + sshPatched.length + " bin/ssh";
        String expectedText = sha256Bytes(textPatched) + " " + textPatched.length + " etc/profile.d/init.sh";
        check("崩溃恢复(全已补丁)：重算 .devkit-manifest 中已补丁 ELF 哈希", rebasedBase.contains(expectedSsh));
        check("崩溃恢复(全已补丁)：重算 .devkit-manifest 中已补丁文本哈希", rebasedBase.contains(expectedText));
        check("崩溃恢复(全已补丁)：不误洗白无本包前缀的损坏 ELF", rebasedBase.contains(bogusCorruptLine));
        check("崩溃恢复(全已补丁)：不误洗白跳过名单里的 ld-linux ELF", rebasedBase.contains(bogusLdLine));
        File modLocal = new File(usr1, "libexec/devkit/modules/glibc/MANIFEST.local");
        String expectedLibc = sha256Bytes(libcPatched) + " " + libcPatched.length + " glibc/lib/libc.so.6";
        check("崩溃恢复(全已补丁)：生成模块 MANIFEST.local 并重算 libc 哈希",
            modLocal.isFile() && Files.readString(modLocal.toPath()).contains(expectedLibc));
        check("崩溃恢复后二次迁移直接快速跳过",
            !DevkitCrossPkgRelocator.migrateExistingInstall(data1, usr1, home1, pkg));

        // 场景 2：中途崩溃（一个 ELF 已补丁、一个 ELF 仍为异包路径），.pending 残留 -> 补完剩余并同时重算两者的 MANIFEST
        File data2 = Files.createDirectories(tmp.resolve("reloc-rec2/data/" + pkg)).toFile();
        File files2 = Files.createDirectories(new File(data2, "files").toPath()).toFile();
        File usr2 = Files.createDirectories(new File(files2, "usr").toPath()).toFile();
        File home2 = Files.createDirectories(new File(files2, "home").toPath()).toFile();
        byte[] gitOrig = makeFakeElf("/data/data/ha.chi.neo/files/usr/libexec/git");
        byte[] gitPatched = makeFakeElf("/data/data/ha.chi.codnexture/us/libexec/git");
        Files.createDirectories(new File(usr2, "bin").toPath());
        Files.write(new File(usr2, "bin/ssh").toPath(), sshPatched);   // 已补丁
        Files.write(new File(usr2, "bin/git").toPath(), gitOrig);      // 尚未补丁
        put(usr2, ".devkit-manifest",
            sha256Bytes(sshOrig) + " " + sshOrig.length + " bin/ssh\n"
            + sha256Bytes(gitOrig) + " " + gitOrig.length + " bin/git\n");
        put(usr2, DevkitCrossPkgRelocator.MARKER_V2_PENDING, pkg + "\n");

        boolean migrated2 = DevkitCrossPkgRelocator.migrateExistingInstall(data2, usr2, home2, pkg);
        String rebased2 = Files.readString(new File(usr2, ".devkit-manifest").toPath());
        check("崩溃恢复(半途中断)：返回 true、清 .pending 并同时重算已补丁与新补丁两项",
            migrated2
                && !new File(usr2, DevkitCrossPkgRelocator.MARKER_V2_PENDING).exists()
                && Arrays.equals(Files.readAllBytes(new File(usr2, "bin/git").toPath()), gitPatched)
                && rebased2.contains(expectedSsh)
                && rebased2.contains(sha256Bytes(gitPatched) + " " + gitPatched.length + " bin/git"));
    }

    private static void testMoveEntryNoSymlinkRenameAndCarrySymlink(Path tmp) throws Exception {
        File dir = Files.createDirectories(tmp.resolve("sym-move")).toFile();
        File target = new File(dir, "real-file");
        Files.writeString(target.toPath(), "hello");

        // 1. 有效软链迁移（replaceExisting=false）
        File lnkSrc = new File(dir, "lnk-src");
        File lnkDst = new File(dir, "lnk-dst");
        Files.createSymbolicLink(lnkSrc.toPath(), Paths.get("real-file"));
        DevkitCrossPkgRelocator.moveEntryNoSymlinkRename(lnkSrc, lnkDst, false);
        check("moveEntryNoSymlinkRename：有效软链目标不变且源已删除",
            !Files.exists(lnkSrc.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && Files.isSymbolicLink(lnkDst.toPath())
                && "real-file".equals(Files.readSymbolicLink(lnkDst.toPath()).toString()));

        // 2. 悬空软链迁移（replaceExisting=true 覆盖已有目标）
        File danglingSrc = new File(dir, "dangling-src");
        File existingDst = new File(dir, "existing-dst");
        Files.createSymbolicLink(danglingSrc.toPath(), Paths.get("does-not-exist"));
        Files.writeString(existingDst.toPath(), "old");
        DevkitCrossPkgRelocator.moveEntryNoSymlinkRename(danglingSrc, existingDst, true);
        check("moveEntryNoSymlinkRename：悬空软链覆盖迁移保持软链与原目标",
            !Files.exists(danglingSrc.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && Files.isSymbolicLink(existingDst.toPath())
                && "does-not-exist".equals(Files.readSymbolicLink(existingDst.toPath()).toString()));

        // 3. replaceExisting=false 撞名时不删源软链且返回 false / 抛异常
        File keepSrc = new File(dir, "keep-src");
        File blocker = new File(dir, "blocker");
        Files.createSymbolicLink(keepSrc.toPath(), Paths.get("real-file"));
        Files.writeString(blocker.toPath(), "keep");
        boolean tried = DevkitCrossPkgRelocator.tryMoveEntryNoSymlinkRename(keepSrc, blocker);
        check("tryMoveEntryNoSymlinkRename：目标已存在时返回 false 且保留源软链",
            !tried && Files.isSymbolicLink(keepSrc.toPath()) && "keep".equals(Files.readString(blocker.toPath())));

        // 4. Installer.carryOver 迁移用户软链与悬空软链，且跳过 .devkit-crosspkg-v2.pending
        File files = Files.createDirectories(tmp.resolve("carry-sym/files")).toFile();
        File oldUsr = Files.createDirectories(new File(files, "usr.old/bin").toPath()).toFile().getParentFile();
        File newUsr = Files.createDirectories(new File(files, "usr/bin").toPath()).toFile().getParentFile();
        put(oldUsr, "bin/my-bin", "#!/bin/sh\n");
        Files.createSymbolicLink(new File(oldUsr, "bin/my-link").toPath(), Paths.get("my-bin"));
        Files.createSymbolicLink(new File(oldUsr, "bin/dangling-link").toPath(), Paths.get("missing-target"));
        put(oldUsr, DevkitCrossPkgRelocator.MARKER_V2_PENDING, "ha.chi.codnexture\n");
        Installer.carryOver(oldUsr, newUsr, files, false, "", QUIET);
        check("carryOver：搬移用户有效软链与悬空软链并保留指向",
            Files.isSymbolicLink(new File(newUsr, "bin/my-link").toPath())
                && "my-bin".equals(Files.readSymbolicLink(new File(newUsr, "bin/my-link").toPath()).toString())
                && Files.isSymbolicLink(new File(newUsr, "bin/dangling-link").toPath())
                && "missing-target".equals(Files.readSymbolicLink(new File(newUsr, "bin/dangling-link").toPath()).toString()));
        check("carryOver：不把旧 .devkit-crosspkg-v2.pending 搬进新 usr",
            !new File(newUsr, DevkitCrossPkgRelocator.MARKER_V2_PENDING).exists());

        // 5. 普通文件覆盖已有软链 dst（replaceExisting=true）：先删目标软链再 move（防 Flyme dst 软链死锁）
        File regSrc = new File(dir, "reg-over-sym-src");
        File symDst = new File(dir, "reg-over-sym-dst");
        Files.writeString(regSrc.toPath(), "regular-body");
        Files.createSymbolicLink(symDst.toPath(), Paths.get("old-link-target"));
        DevkitCrossPkgRelocator.moveEntryNoSymlinkRename(regSrc, symDst, true);
        check("moveEntryNoSymlinkRename：普通文件覆盖已有目标软链成功且目标变为普通文件",
            !Files.exists(regSrc.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(symDst.toPath())
                && "regular-body".equals(Files.readString(symDst.toPath())));

        // 6. ensureGlibcShortSymlink 仅负责 19..22B 包的 files/e，不对 11..18B 包重复触发 ensureShortSymlinks
        File data17 = Files.createDirectories(tmp.resolve("glibc-narrow/17/ha.chi.codnexture")).toFile();
        File files17 = Files.createDirectories(new File(data17, "files").toPath()).toFile();
        DevkitCrossPkgRelocator.ensureGlibcShortSymlink(files17, "ha.chi.codnexture");
        check("ensureGlibcShortSymlink：17B 包不重复建 dataDir/us 也不建 files/e",
            !Files.exists(new File(data17, "us").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(new File(files17, "e").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        File data20 = Files.createDirectories(tmp.resolve("glibc-narrow/20/ha.chi.codnexture123")).toFile();
        File files20 = Files.createDirectories(new File(data20, "files").toPath()).toFile();
        DevkitCrossPkgRelocator.ensureGlibcShortSymlink(files20, "ha.chi.codnexture123");
        check("ensureGlibcShortSymlink：20B 包创建 files/e -> usr/glibc/etc",
            Files.isSymbolicLink(new File(files20, "e").toPath())
                && "usr/glibc/etc".equals(Files.readSymbolicLink(new File(files20, "e").toPath()).toString()));
    }

    /** 跨升级迁移必须排除内部重定位账本/临时文件，并将 .devkit-reloc-backups 中的冲突恢复备份安全保留至 files/devkit-reloc-backups。 */
    private static void testRelocLedgerExcludedAndBackupsPreserved(Path tmp) throws Exception {
        // 1. 排除 .devkit-reloc-tx.json、.devkit-pending、.devkit-reloc.lock、.reloc-tmp-*、.reloc-lnk-*，同时保留冲突备份与用户文件
        File files = Files.createDirectories(tmp.resolve("carry-reloc/files")).toFile();
        File oldUsr = Files.createDirectories(new File(files, "usr.old").toPath()).toFile();
        File newUsr = Files.createDirectories(new File(files, "usr").toPath()).toFile();
        put(oldUsr, DevkitCrossPkgRelocator.TX_STATE_FILE, "{\"phase\":\"committed\",\"entries\":[]}\n");
        put(oldUsr, Installer.PENDING, "{\"sha256\":\"stale-pending\"}\n");
        put(oldUsr, ".devkit-reloc.lock", "1234\n");
        put(oldUsr, "bin/.reloc-tmp-999", "tmp-leftover");
        put(oldUsr, "bin/.reloc-lnk-888", "lnk-leftover");
        put(oldUsr, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR + "/etc/custom.conf.bak.1", "precious-user-config-v1");
        put(oldUsr, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR + "/share/nested/note.txt", "nested-backup");
        put(oldUsr, "bin/my-user-cli", "#!/bin/sh\necho hi\n");

        Installer.carryOver(oldUsr, newUsr, files, false, "", QUIET);
        // 模拟 Installer.finish() 收尾真实删掉整个 usr.old（纯 NIO 递归删除，避免 JVM 桩 Os.lstat 空操作）
        deleteTreeNio(oldUsr.toPath());
        check("carryOver 测试前提：usr.old 已真实删除", !oldUsr.exists());

        check("carryOver：排除内部事务账本 .devkit-reloc-tx.json 不迁入新 usr",
            !new File(newUsr, DevkitCrossPkgRelocator.TX_STATE_FILE).exists());
        check("carryOver：排除 .devkit-pending 与 .devkit-reloc.lock 不迁入新 usr",
            !new File(newUsr, Installer.PENDING).exists() && !new File(newUsr, ".devkit-reloc.lock").exists());
        check("carryOver：排除 .reloc-tmp-* 与 .reloc-lnk-* 临时文件不迁入新 usr",
            !new File(newUsr, "bin/.reloc-tmp-999").exists() && !new File(newUsr, "bin/.reloc-lnk-888").exists());
        check("carryOver：不把 .devkit-reloc-backups 混入新 usr",
            !new File(newUsr, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR).exists());
        check("carryOver：正常用户自装文件依然迁入新 usr",
            new File(newUsr, "bin/my-user-cli").isFile());

        File preservedRoot = new File(files, InstallerCarryHelper.PRESERVED_RELOC_BACKUP_DIR);
        File preserved1 = new File(preservedRoot, "etc/custom.conf.bak.1");
        File preserved2 = new File(preservedRoot, "share/nested/note.txt");
        check("carryOver：删除 usr.old 后冲突备份仍完好保留于 files/devkit-reloc-backups",
            preserved1.isFile()
                && "precious-user-config-v1".equals(Files.readString(preserved1.toPath()))
                && preserved2.isFile()
                && "nested-backup".equals(Files.readString(preserved2.toPath())));

        // 2. 二次升级撞名：不覆盖前一次保留的备份，生成 .prev-1 保留两份
        File oldUsr2 = Files.createDirectories(new File(files, "usr2.old").toPath()).toFile();
        File newUsr2 = Files.createDirectories(new File(files, "usr2").toPath()).toFile();
        put(oldUsr2, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR + "/etc/custom.conf.bak.1", "precious-user-config-v2");
        Installer.carryOver(oldUsr2, newUsr2, files, false, "", QUIET);
        deleteTreeNio(oldUsr2.toPath());
        File preservedPrev = new File(preservedRoot, "etc/custom.conf.bak.1.prev-1");
        check("carryOver：二次升级同名备份不覆盖原备份，两份恢复依据同时保留",
            "precious-user-config-v1".equals(Files.readString(preserved1.toPath()))
                && preservedPrev.isFile()
                && "precious-user-config-v2".equals(Files.readString(preservedPrev.toPath())));

        // 3. 空备份目录与软链备份目录不落盘也不跟随外部路径
        File files3 = Files.createDirectories(tmp.resolve("carry-reloc-edge/files")).toFile();
        File outside = Files.createDirectories(tmp.resolve("carry-reloc-edge/outside")).toFile();
        put(outside, "secret.txt", "do-not-steal");
        File oldEmpty = Files.createDirectories(new File(files3, "usr-empty.old").toPath()).toFile();
        File newEmpty = Files.createDirectories(new File(files3, "usr-empty").toPath()).toFile();
        Files.createDirectories(new File(oldEmpty, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR).toPath());
        Installer.carryOver(oldEmpty, newEmpty, files3, false, "", QUIET);
        check("carryOver：空 .devkit-reloc-backups 不在 files 下制造空目录也不搬入新 usr",
            !new File(files3, InstallerCarryHelper.PRESERVED_RELOC_BACKUP_DIR).exists()
                && !new File(newEmpty, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR).exists());

        File oldSym = Files.createDirectories(new File(files3, "usr-sym.old").toPath()).toFile();
        File newSym = Files.createDirectories(new File(files3, "usr-sym").toPath()).toFile();
        Files.createSymbolicLink(new File(oldSym, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR).toPath(), outside.toPath());
        Installer.carryOver(oldSym, newSym, files3, false, "", QUIET);
        check("carryOver：拒绝跟随软链形态的 .devkit-reloc-backups，外部文件原封不动",
            new File(outside, "secret.txt").isFile()
                && !new File(files3, InstallerCarryHelper.PRESERVED_RELOC_BACKUP_DIR).exists()
                && !new File(newSym, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR).exists());
    }

    private static void deleteTreeNio(Path root) throws IOException {
        if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try (java.util.stream.Stream<Path> s = Files.walk(root)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { /* 清理测试临时树 */ }
            });
        }
    }
}
