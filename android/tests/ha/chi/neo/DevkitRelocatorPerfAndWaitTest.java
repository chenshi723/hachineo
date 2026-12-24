package ha.chi.neo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * Codnexture 0.3.4 fix3 回归单测：
 * 1) DevkitByteScanner 单遍扫描器与原多遍逐字节扫描器逐字节等价（含全部规则、跨块边界、相邻命中、假阳性前缀、fallback）；
 * 2) DevkitRelocIo 流式大 ELF 懒写盘 + 同遍 SHA-256（含无命中零写盘、后块首命中前缀复制、2.5 MiB 真实跨块）；
 * 3) DevkitCrossPkgRelocator 端到端迁移、MANIFEST 哈希重算、Guile .go ELF 保留、.pending 崩溃恢复与进度回调；
 * 4) 16 MiB 合成大缓冲区单遍扫描性能基线；
 * 5) GatewayWaitLoop 迁移标志/心跳/进度桥的 finally 清理（含异常场景）、暂停/恢复 60s 超时与 10 分钟 / 90 秒安全上限；
 * 6) UpdaterCodexHelper.shouldReportMissingAsset 决策矩阵。
 */
public final class DevkitRelocatorPerfAndWaitTest {
    private static int passed = 0, failed = 0;

    private static void check(String name, boolean cond) {
        if (cond) { passed++; }
        else { failed++; System.err.println("FAIL: " + name); }
    }

    /** 原先的多遍逐字节参考实现（用于与单遍 PairScanner 做逐字节等价性验证）。 */
    private static int referenceMultiPassPatch(byte[] buf, int scanLimit, int validLen, boolean isEof, List<byte[][]> pairs) {
        int hits = 0;
        for (byte[][] pair : pairs) {
            byte[] pat = pair[0], rep = pair[1];
            int pLen = pat.length;
            if (pLen == 0 || pLen != rep.length || validLen < pLen) continue;
            int maxStart = Math.min(scanLimit, validLen - pLen + 1);
            byte first = pat[0];
            for (int i = 0; i < maxStart; i++) {
                if (buf[i] != first) continue;
                boolean ok = true;
                for (int j = 1; j < pLen; j++) {
                    if (buf[i + j] != pat[j]) { ok = false; break; }
                }
                if (!ok) continue;
                int afterIdx = i + pLen;
                if (afterIdx >= validLen && !isEof) continue;
                if (!DevkitByteScanner.isPathBoundaryByte(afterIdx < validLen ? (buf[afterIdx] & 0xff) : -1)) continue;
                System.arraycopy(rep, 0, buf, i, pLen);
                hits++;
                i += pLen - 1;
            }
        }
        return hits;
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    private static String sha256Of(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return DevkitRelocIo.toHex(md.digest(data));
    }

    private static String sha256OfFile(File f) throws Exception {
        return sha256Of(Files.readAllBytes(f.toPath()));
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        if (!Files.isSymbolicLink(f.toPath()) && f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    private static void testSinglePassMatchesReferenceAllRules() throws Exception {
        String[] pkgs = { "ha.chi.codnexture", "cc.codroid", "ha.chi.codnexture123" };
        byte[] boundaries = { 0, '/', ':', ' ', '\n', '"', '=' };
        for (String pkg : pkgs) {
            List<byte[][]> pairs = DevkitCrossPkgRelocator.buildElfPairs(pkg);
            check("规则非空(" + pkg + ")", !pairs.isEmpty());
            DevkitByteScanner.PairScanner scanner = new DevkitByteScanner.PairScanner(pairs);

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bos.write(new byte[] { 0x7f, 'E', 'L', 'F', 2, 1, 1, 0 });
            // 假阳性 /data/ 前缀与非边界后缀
            bos.write(ascii("/data/local/tmp/foo\0/data/data/data/ha.chi.neo/files/usr2\0"));
            bos.write(ascii("/data/data/ha.chi.neo/files/user/bin\0/data/user/1/ha.chi.neo/files/usr/bin\0"));
            // 每条规则配各种路径边界字符
            for (int idx = 0; idx < pairs.size(); idx++) {
                byte[] pat = pairs.get(idx)[0];
                byte b = boundaries[idx % boundaries.length];
                bos.write(ascii("PRE"));
                bos.write(pat);
                bos.write(b);
                bos.write(ascii("POST"));
                // 非边界字符 'x' 紧跟：不应命中
                bos.write(pat);
                bos.write('x');
                // 连续相邻命中（'/' 为边界）
                bos.write(pat);
                bos.write(pat);
                bos.write(0);
                // 重复公共前缀干扰
                bos.write(ascii("/data/data/"));
                bos.write(pat);
                bos.write('/');
            }
            // 精确落在 EOF 结尾（后继字节 -1）
            bos.write(pairs.get(0)[0]);

            byte[] refBuf = bos.toByteArray();
            byte[] fastBuf = Arrays.copyOf(refBuf, refBuf.length);
            int refHits = referenceMultiPassPatch(refBuf, refBuf.length, refBuf.length, true, pairs);
            int fastHits = scanner.patchRegion(fastBuf, fastBuf.length, fastBuf.length, true, true);
            check("单遍与多遍命中次数一致(" + pkg + "): ref=" + refHits + " fast=" + fastHits, refHits == fastHits && fastHits > 0);
            check("单遍与多遍输出逐字节一致(" + pkg + ")", Arrays.equals(refBuf, fastBuf));
            // 二次扫描应幂等（0 命中）
            int secondHits = scanner.patchRegion(fastBuf, fastBuf.length, fastBuf.length, true, true);
            check("单遍二次扫描幂等(" + pkg + ")", secondHits == 0);
        }

        // 无公共前缀（anchorLen < 2）的 fallback 分支验证
        List<byte[][]> disjoint = Arrays.asList(
            new byte[][] { ascii("/alpha/old"), ascii("/alpha/new") },
            new byte[][] { ascii("X/beta/old"), ascii("X/beta/new") }
        );
        byte[] raw = ascii("zz/alpha/old/1 X/beta/old:2 /alpha/oldX X/beta/old");
        byte[] ref = Arrays.copyOf(raw, raw.length);
        byte[] got = Arrays.copyOf(raw, raw.length);
        int rh = referenceMultiPassPatch(ref, ref.length, ref.length, true, disjoint);
        int fh = new DevkitByteScanner.PairScanner(disjoint).patchRegion(got, got.length, got.length, true, true);
        check("anchorLen<2 回退分支与参考一致", rh == 3 && fh == 3 && Arrays.equals(ref, got));
    }

    private static void testStreamingChunkBoundariesExactEquivalence() throws Exception {
        File tmpRoot = Files.createTempDirectory("devkit-reloc-stream-").toFile();
        try {
            List<byte[][]> pairs = DevkitCrossPkgRelocator.buildElfPairs("ha.chi.codnexture");
            DevkitByteScanner.PairScanner scanner = new DevkitByteScanner.PairScanner(pairs);
            byte[] patUsr = ascii("/data/data/ha.chi.neo/files/usr");       // 31B
            byte[] patUser0 = ascii("/data/user/0/ha.chi.neo/files/home");   // 34B
            byte[] patLegacy = ascii(DevkitCrossPkgRelocator.glibcEqualLenReplacement("ha.chi.codnexture")); // 37B
            int chunk = 4096;
            int overlap = scanner.overlapBytes();
            byte[] ioBuf = new byte[chunk + overlap];
            MessageDigest sha = DevkitRelocIo.newSha256();

            // 1. 跨块边界全覆盖：chunk-5, chunk-1, chunk, chunk+15, 2*chunk-10, EOF
            int size1 = chunk * 3 + 123;
            byte[] data1 = new byte[size1];
            Arrays.fill(data1, (byte) 0x41);
            data1[0] = 0x7f; data1[1] = 'E'; data1[2] = 'L'; data1[3] = 'F';
            int[] positions = { 100, chunk - 5, chunk + 40, chunk * 2 - 1, chunk * 2 + 50, size1 - patUsr.length };
            byte[][] patsAtPos = { patUsr, patUser0, patLegacy, patUsr, patUser0, patUsr };
            for (int k = 0; k < positions.length; k++) {
                int p = positions[k];
                byte[] pat = patsAtPos[k];
                System.arraycopy(pat, 0, data1, p, pat.length);
                if (p + pat.length < size1) data1[p + pat.length] = (k % 2 == 0) ? (byte) 0 : (byte) '/';
            }
            // 再放一个正好在 chunk 起点处（使用独立文件确保不与 chunk-5 重叠）
            byte[] ref1 = Arrays.copyOf(data1, data1.length);
            int expectedHits1 = referenceMultiPassPatch(ref1, ref1.length, ref1.length, true, pairs);
            File elf1 = new File(tmpRoot, "boundary.so");
            Files.write(elf1.toPath(), data1);
            Files.setPosixFilePermissions(elf1.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"));
            DevkitRelocIo.ElfPatchResult res1;
            try (InputStream in = new FileInputStream(elf1)) {
                int hdr = DevkitRelocIo.readFullyUpTo(in, ioBuf, 0, 4);
                res1 = DevkitRelocIo.patchElfFromOpenStream(elf1, in, elf1.length(), ioBuf, hdr, scanner, sha, chunk);
            }
            byte[] onDisk1 = Files.readAllBytes(elf1.toPath());
            check("跨块边界命中数一致", res1.hits == expectedHits1 && expectedHits1 == positions.length);
            check("跨块边界落盘字节与参考逐字节一致", Arrays.equals(ref1, onDisk1));
            check("跨块边界同遍 SHA-256 与磁盘一致", (sha256Of(onDisk1) + " " + onDisk1.length).equals(res1.sha256AndLen));
            check("跨块边界保留可执行权限", elf1.canExecute());

            // 2. 精确 chunk 起点 + 精确 chunk+overlap 总长 + 仅末块命中（测试 cleanPrefixBytes > 0 前缀复制与哈希）
            int size2 = chunk * 2 + overlap;
            byte[] data2 = new byte[size2];
            Arrays.fill(data2, (byte) 0x55);
            data2[0] = 0x7f; data2[1] = 'E'; data2[2] = 'L'; data2[3] = 'F';
            System.arraycopy(patUsr, 0, data2, chunk * 2, patUsr.length); // 精确落在第 3 块起始（前 2 块全干净）
            data2[chunk * 2 + patUsr.length] = ':';
            byte[] ref2 = Arrays.copyOf(data2, data2.length);
            int expectedHits2 = referenceMultiPassPatch(ref2, ref2.length, ref2.length, true, pairs);
            File elf2 = new File(tmpRoot, "late-hit.so");
            Files.write(elf2.toPath(), data2);
            DevkitRelocIo.ElfPatchResult res2;
            try (InputStream in = new FileInputStream(elf2)) {
                int hdr = DevkitRelocIo.readFullyUpTo(in, ioBuf, 0, 4);
                res2 = DevkitRelocIo.patchElfFromOpenStream(elf2, in, elf2.length(), ioBuf, hdr, scanner, sha, chunk);
            }
            byte[] onDisk2 = Files.readAllBytes(elf2.toPath());
            check("末块首次命中(cleanPrefix>0)字节与参考一致", res2.hits == expectedHits2 && Arrays.equals(ref2, onDisk2));
            check("末块首次命中(cleanPrefix>0) SHA-256 精确一致", (sha256Of(onDisk2) + " " + onDisk2.length).equals(res2.sha256AndLen));

            // 3. 无命中大 ELF：零写入（内容不变、无临时文件）
            byte[] cleanData = new byte[chunk * 3 + 77];
            Arrays.fill(cleanData, (byte) 0x22);
            cleanData[0] = 0x7f; cleanData[1] = 'E'; cleanData[2] = 'L'; cleanData[3] = 'F';
            System.arraycopy(ascii("/data/local/tmp/harmless"), 0, cleanData, chunk - 3, 24);
            File elfClean = new File(tmpRoot, "clean.so");
            Files.write(elfClean.toPath(), cleanData);
            long mtimeBefore = elfClean.lastModified();
            DevkitRelocIo.ElfPatchResult resClean;
            try (InputStream in = new FileInputStream(elfClean)) {
                int hdr = DevkitRelocIo.readFullyUpTo(in, ioBuf, 0, 4);
                resClean = DevkitRelocIo.patchElfFromOpenStream(elfClean, in, elfClean.length(), ioBuf, hdr, scanner, sha, chunk);
            }
            check("无命中大 ELF 返回 NO_HIT 且未重写文件",
                resClean.hits == 0 && resClean.sha256AndLen == null && elfClean.lastModified() == mtimeBefore
                    && Arrays.equals(cleanData, Files.readAllBytes(elfClean.toPath())));

            // 4. 真实 > 2 MiB 大 ELF（跨默认 ELF_CHUNK_BYTES = 2 MiB 边界）
            int bigSize = DevkitByteScanner.ELF_CHUNK_BYTES + 512 * 1024;
            byte[] big = new byte[bigSize];
            big[0] = 0x7f; big[1] = 'E'; big[2] = 'L'; big[3] = 'F';
            int crossPos = DevkitByteScanner.ELF_CHUNK_BYTES - 7;
            System.arraycopy(patUser0, 0, big, crossPos, patUser0.length);
            big[crossPos + patUser0.length] = '/';
            byte[] bigRef = Arrays.copyOf(big, big.length);
            referenceMultiPassPatch(bigRef, bigRef.length, bigRef.length, true, pairs);
            File bigElf = new File(tmpRoot, "real-2.5mb.so");
            Files.write(bigElf.toPath(), big);
            byte[] bigBuf = new byte[DevkitByteScanner.ELF_CHUNK_BYTES + overlap];
            DevkitRelocIo.ElfPatchResult bigRes;
            try (InputStream in = new FileInputStream(bigElf)) {
                int hdr = DevkitRelocIo.readFullyUpTo(in, bigBuf, 0, 4);
                bigRes = DevkitRelocIo.patchElfFromOpenStream(
                    bigElf, in, bigElf.length(), bigBuf, hdr, scanner, sha, DevkitByteScanner.ELF_CHUNK_BYTES);
            }
            byte[] bigDisk = Files.readAllBytes(bigElf.toPath());
            check("真实 2.5 MiB 跨 2MiB 边界流式改写与参考一致",
                bigRes.hits == 1 && Arrays.equals(bigRef, bigDisk)
                    && (sha256Of(bigDisk) + " " + bigDisk.length).equals(bigRes.sha256AndLen));

            // 确认目录中无 .reloc-tmp-* 残留
            String[] left = tmpRoot.list((dir, n) -> n.startsWith(".reloc-tmp-"));
            check("无 .reloc-tmp 临时文件残留", left == null || left.length == 0);
        } finally {
            deleteTree(tmpRoot);
        }
    }

    private static void testEndToEndMigrateAndManifestAndPendingRecovery() throws Exception {
        File tmpRoot = Files.createTempDirectory("devkit-reloc-e2e-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmpRoot, pkg);
            File filesDir = new File(dataDir, "files");
            File usrDir = new File(filesDir, "usr");
            File homeDir = new File(filesDir, "home");
            new File(usrDir, "bin").mkdirs();
            new File(usrDir, "glibc/lib").mkdirs();
            new File(usrDir, "include").mkdirs();
            new File(usrDir, "lib/guile/3.0").mkdirs();
            new File(usrDir, "lib/go/src/fmt").mkdirs();
            new File(usrDir, "tmp").mkdirs();
            new File(usrDir, "libexec/devkit/modules/mod1").mkdirs();
            homeDir.mkdirs();

            // 1. 可改写 ELF（bin/tool-elf）
            byte[] elfBytes = concat(new byte[] { 0x7f, 'E', 'L', 'F', 0, 0 }, ascii("/data/data/ha.chi.neo/files/usr/lib\0"));
            File toolElf = new File(usrDir, "bin/tool-elf");
            Files.write(toolElf.toPath(), elfBytes);

            // 2. Guile .go ELF（mayContainElf 必须放行！）
            byte[] guileElf = concat(new byte[] { 0x7f, 'E', 'L', 'F', 0 }, ascii("/data/data/ha.chi.neo/files/usr/share\0"));
            File guileGo = new File(usrDir, "lib/guile/3.0/boot.go");
            Files.write(guileGo.toPath(), guileElf);

            // 3. 禁改 ELF（ld-linux-aarch64.so.1）
            byte[] ldBytes = concat(new byte[] { 0x7f, 'E', 'L', 'F', 0 }, ascii("/data/data/ha.chi.neo/files/usr/glibc\0"));
            File ldSo = new File(usrDir, "glibc/lib/ld-linux-aarch64.so.1");
            Files.write(ldSo.toPath(), ldBytes);

            // 4. 可改写文本脚本（bin/hello.sh）
            File script = new File(usrDir, "bin/hello.sh");
            Files.write(script.toPath(), ("#!/data/data/ha.chi.neo/files/usr/bin/sh\necho /data/user/0/ha.chi.neo/files/home\n").getBytes(StandardCharsets.UTF_8));

            // 5. 跳过非 ELF 头文件与 Go 源码
            File header = new File(usrDir, "include/demo.h");
            Files.write(header.toPath(), "#define P \"/data/data/ha.chi.neo/files/usr\"\n".getBytes(StandardCharsets.UTF_8));
            File goSrc = new File(usrDir, "lib/go/src/fmt/a.go");
            Files.write(goSrc.toPath(), "package fmt\n// /data/data/ha.chi.neo/files/usr\n".getBytes(StandardCharsets.UTF_8));

            // 6. 绝对软链
            Path sym = new File(usrDir, "bin/sh-link").toPath();
            Files.createSymbolicLink(sym, Paths.get("/data/data/ha.chi.neo/files/usr/bin/sh"));

            // 7. 预写旧 MANIFEST（含迁移前哈希）
            String baseManifest =
                sha256OfFile(toolElf) + " " + toolElf.length() + " bin/tool-elf\n"
                + sha256OfFile(ldSo) + " " + ldSo.length() + " glibc/lib/ld-linux-aarch64.so.1\n"
                + sha256OfFile(script) + " " + script.length() + " bin/hello.sh\n"
                + sha256OfFile(header) + " " + header.length() + " include/demo.h\n";
            Files.write(new File(usrDir, "libexec/devkit/MANIFEST").toPath(), baseManifest.getBytes(StandardCharsets.UTF_8));
            String modManifest = sha256OfFile(guileGo) + " " + guileGo.length() + " lib/guile/3.0/boot.go\n";
            Files.write(new File(usrDir, "libexec/devkit/modules/mod1/MANIFEST").toPath(), modManifest.getBytes(StandardCharsets.UTF_8));

            check("迁移前 needsMigration 为 true", DevkitCrossPkgRelocator.needsMigration(usrDir, pkg));

            List<int[]> events = new ArrayList<>();
            boolean did = DevkitCrossPkgRelocator.migrateExistingInstall(
                dataDir, usrDir, homeDir, pkg, (proc, tot, rew) -> events.add(new int[] { proc, tot, rew }));
            check("首次 migrateExistingInstall 返回 true", did);
            check("迁移后 needsMigration 为 false", !DevkitCrossPkgRelocator.needsMigration(usrDir, pkg));
            check("短软链 us/hom 已创建",
                Files.isSymbolicLink(new File(dataDir, "us").toPath())
                    && Files.isSymbolicLink(new File(dataDir, "hom").toPath()));
            check("进度回调触发起止事件且估总数为 5",
                events.size() >= 2 && events.get(0)[0] == 0 && events.get(0)[1] == 5
                    && events.get(events.size() - 1)[0] >= 5 && events.get(events.size() - 1)[2] >= 4);

            // 验证文件内容
            check("bin/tool-elf 已改写为短软链前缀",
                new String(Files.readAllBytes(toolElf.toPath()), StandardCharsets.ISO_8859_1).contains("/data/data/ha.chi.codnexture/us/lib"));
            check("Guile .go ELF 已被正确改写（未误跳）",
                new String(Files.readAllBytes(guileGo.toPath()), StandardCharsets.ISO_8859_1).contains("/data/data/ha.chi.codnexture/us/share"));
            check("ld-linux-aarch64.so.1 未被修改", Arrays.equals(ldBytes, Files.readAllBytes(ldSo.toPath())));
            check("脚本已改写 usr 与 home",
                new String(Files.readAllBytes(script.toPath()), StandardCharsets.UTF_8).contains(usrDir.getPath() + "/bin/sh")
                    && new String(Files.readAllBytes(script.toPath()), StandardCharsets.UTF_8).contains(homeDir.getPath()));
            check("软链目标已重定位且仍为软链",
                Files.isSymbolicLink(sym) && (usrDir.getPath() + "/bin/sh").equals(Files.readSymbolicLink(sym).toString()));
            check("include/demo.h 未被改写",
                new String(Files.readAllBytes(header.toPath()), StandardCharsets.UTF_8).contains("ha.chi.neo"));

            // 验证 MANIFEST 哈希精确更新
            String localBase = new String(Files.readAllBytes(new File(usrDir, ".devkit-manifest").toPath()), StandardCharsets.UTF_8);
            String localMod = new String(Files.readAllBytes(new File(usrDir, "libexec/devkit/modules/mod1/MANIFEST.local").toPath()), StandardCharsets.UTF_8);
            check("基础 .devkit-manifest 更新了 tool-elf 与 hello.sh 哈希",
                localBase.contains(sha256OfFile(toolElf) + " " + toolElf.length() + " bin/tool-elf")
                    && localBase.contains(sha256OfFile(script) + " " + script.length() + " bin/hello.sh"));
            check("模块 MANIFEST.local 更新了 Guile boot.go 哈希",
                localMod.contains(sha256OfFile(guileGo) + " " + guileGo.length() + " lib/guile/3.0/boot.go"));

            // 模拟 .pending 崩溃恢复：删 marker、落 .pending、清空 .devkit-manifest 与 MANIFEST.local，再次运行迁移
            new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2).delete();
            new File(usrDir, ".devkit-manifest").delete();
            new File(usrDir, "libexec/devkit/modules/mod1/MANIFEST.local").delete();
            Files.write(new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2_PENDING).toPath(), (pkg + "\n").getBytes(StandardCharsets.UTF_8));
            boolean rec = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg);
            String recBase = new String(Files.readAllBytes(new File(usrDir, ".devkit-manifest").toPath()), StandardCharsets.UTF_8);
            String recMod = new String(Files.readAllBytes(new File(usrDir, "libexec/devkit/modules/mod1/MANIFEST.local").toPath()), StandardCharsets.UTF_8);
            check(".pending 崩溃恢复重建全部 MANIFEST 哈希并清理 .pending",
                rec && !new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2_PENDING).exists()
                    && new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2).isFile()
                    && recBase.contains(sha256OfFile(toolElf) + " " + toolElf.length() + " bin/tool-elf")
                    && recBase.contains(sha256OfFile(script) + " " + script.length() + " bin/hello.sh")
                    && recMod.contains(sha256OfFile(guileGo) + " " + guileGo.length() + " lib/guile/3.0/boot.go"));
        } finally {
            deleteTree(tmpRoot);
        }
    }

    private static void testLargeBufferSinglePassBenchmark() {
        List<byte[][]> pairs = DevkitCrossPkgRelocator.buildElfPairs("ha.chi.codnexture");
        DevkitByteScanner.PairScanner scanner = new DevkitByteScanner.PairScanner(pairs);
        final int size = 16 << 20; // 16 MiB
        byte[] buf = new byte[size];
        Random rng = new Random(20260304L);
        rng.nextBytes(buf);
        // 避免随机字节意外撞出 "/data/"，把 0x2f('/') 替换成 0x30
        for (int i = 0; i < size; i++) if (buf[i] == '/') buf[i] = '0';

        // 植入 120 处真实外包路径 + 200 处 /data/ 假阳性
        int expectedHits = 120;
        for (int k = 0; k < expectedHits; k++) {
            byte[] pat = pairs.get(k % pairs.size())[0];
            int pos = (k + 1) * (size / (expectedHits + 2));
            System.arraycopy(pat, 0, buf, pos, pat.length);
            buf[pos + pat.length] = '/';
        }
        byte[] decoy = ascii("/data/local/tmp/decoy/");
        for (int k = 0; k < 200; k++) {
            int pos = 64 + k * 70000;
            System.arraycopy(decoy, 0, buf, pos, decoy.length);
        }

        // 短暂预热
        byte[] warm = Arrays.copyOf(buf, 256 * 1024);
        scanner.patchRegion(warm, warm.length, warm.length, true, false);

        long t0 = System.nanoTime();
        int hits = scanner.patchRegion(buf, buf.length, buf.length, true, true);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        System.out.println("  [bench] PairScanner 16 MiB (13 rules, 120 hits + 200 decoys): " + elapsedMs + " ms");
        check("16 MiB 单遍扫描命中数精确", hits == expectedHits);
        check("16 MiB 单遍扫描耗时合理(<5000ms, actual=" + elapsedMs + "ms)", elapsedMs < 5000L);
        check("16 MiB 改写后二次扫描为 0 命中", scanner.patchRegion(buf, buf.length, buf.length, true, false) == 0);
    }

    private static void testServiceMigrationLifecycleAndCleanupOnException() throws Exception {
        // formatMigrationStep 格式验证
        check("formatMigrationStep(0,100)", "正在适配本地工具包路径…".equals(GatewayWaitLoop.formatMigrationStep(0, 100)));
        check("formatMigrationStep(1200,66441)", "正在适配本地工具包路径… (1200/66441)".equals(GatewayWaitLoop.formatMigrationStep(1200, 66441)));
        check("formatMigrationStep(70000,66441) 超过预估值时自动退化",
            "正在适配本地工具包路径… (已处理 70000 个文件)".equals(GatewayWaitLoop.formatMigrationStep(70000, 66441)));
        check("formatMigrationStep(500,0) 无预估值时展示已处理数",
            "正在适配本地工具包路径… (已处理 500 个文件)".equals(GatewayWaitLoop.formatMigrationStep(500, 0)));

        AtomicLong clock = new AtomicLong(1000L);
        List<String> notifies = new ArrayList<>();
        AtomicBoolean sawFlagTrue = new AtomicBoolean(false);
        AtomicLong sawHb = new AtomicLong(0L);
        AtomicReference<String> sawStep = new AtomicReference<>();

        boolean ok = GatewayWaitLoop.runServiceDevkitMigrationTask(true, clock::get, notifies::add, listener -> {
            sawFlagTrue.set(GatewayService.migratingDevkit);
            clock.set(1100L);
            listener.onProgress(500, 5000, 12);   // 距上次通知仅 100ms，不刷通知但更新 gwFetchStep & 心跳
            clock.set(1200L);
            listener.onProgress(1000, 5000, 25);  // 距上次通知仅 200ms，不刷通知
            sawHb.set(GatewayService.devkitMigrateHeartbeatMs);
            sawStep.set(GatewayService.gwFetchStep);
            clock.set(1600L);
            listener.onProgress(2500, 5000, 40);  // >= 500ms，刷一次通知
            return true;
        });
        check("正常迁移任务返回 true 且期间标志/心跳/步骤就绪",
            ok && sawFlagTrue.get() && sawHb.get() == 1200L
                && "正在适配本地工具包路径… (1000/5000)".equals(sawStep.get()));
        check("通知节流生效（仅初始 + 跨 500ms 一次）", notifies.size() == 2);
        check("正常结束后 finally 清理全部静态状态",
            !GatewayService.migratingDevkit && GatewayService.devkitMigrateHeartbeatMs == 0L && GatewayService.gwFetchStep == null);

        // P2-1：即便 processed > total（如真实 161,745 文件 > 清单估算 66,441），也严格维持 >= 500ms 通知节流；取消后不再发通知
        AtomicLong clkThrottle = new AtomicLong(1000L);
        AtomicBoolean cancelThrottle = new AtomicBoolean(false);
        List<String> throttledNotifies = new ArrayList<>();
        GatewayWaitLoop.runServiceDevkitMigrationTask(true, clkThrottle::get, cancelThrottle::get, throttledNotifies::add, listener -> {
            clkThrottle.set(1100L);
            listener.onProgress(70000, 66441, 10);   // processed > total 且仅过 100ms：严禁绕过节流
            clkThrottle.set(1300L);
            listener.onProgress(120000, 66441, 20);  // 仍 < 500ms：不发
            clkThrottle.set(1499L);
            listener.onProgress(161745, 66441, 30);  // 499ms：不发
            clkThrottle.set(1500L);
            listener.onProgress(161745, 66441, 30);  // 恰好 500ms：放行 1 次
            cancelThrottle.set(true);
            clkThrottle.set(3000L);
            listener.onProgress(161745, 66441, 31);  // 已取消：即使过 1500ms 也不重贴通知
            return true;
        });
        check("processed>total 时仍严格执行 500ms 通知节流且取消后禁发通知", throttledNotifies.size() == 2);

        // 抛 IOException 时 finally 必须清理
        boolean caughtIo = false;
        try {
            GatewayWaitLoop.runServiceDevkitMigrationTask(true, clock::get, null, listener -> {
                check("IOException 抛出前 migratingDevkit 为 true", GatewayService.migratingDevkit);
                throw new IOException("simulated disk error");
            });
        } catch (IOException expected) {
            caughtIo = true;
        }
        check("IOException 场景异常透传且 finally 清理全部状态",
            caughtIo && !GatewayService.migratingDevkit
                && GatewayService.devkitMigrateHeartbeatMs == 0L && GatewayService.gwFetchStep == null);

        // 抛 RuntimeException 时 finally 必须清理
        boolean caughtRt = false;
        try {
            GatewayWaitLoop.runServiceDevkitMigrationTask(true, clock::get, null, listener -> {
                throw new RuntimeException("simulated bug");
            });
        } catch (RuntimeException expected) {
            caughtRt = true;
        }
        check("RuntimeException 场景异常透传且 finally 清理全部状态",
            caughtRt && !GatewayService.migratingDevkit
                && GatewayService.devkitMigrateHeartbeatMs == 0L && GatewayService.gwFetchStep == null);
    }

    private static void testGatewayWaitLoopMigrationPauseResumeAndSafetyCeiling() throws Exception {
        // 场景 A：迁移持续 180s（远超 60s 超时）且有规律心跳 -> 不超时、展示迁移进度、绝不误报联网取运行库、结束后恢复并就绪
        AtomicLong clkA = new AtomicLong(0L);
        AtomicBoolean migA = new AtomicBoolean(true);
        AtomicLong hbA = new AtomicLong(0L);
        AtomicReference<String> stepA = new AtomicReference<>("正在适配本地工具包路径… (1000/66441)");
        AtomicBoolean pingA = new AtomicBoolean(false);
        List<String> saysA = new ArrayList<>();
        AtomicInteger ticksA = new AtomicInteger(0);
        int resA = MainActivity.runGatewayWaitLoop(
            true, clkA::get, () -> false, pingA::get, () -> null,
            migA::get, hbA::get, stepA::get, () -> 0L, () -> 0L,
            saysA::add, (d, t) -> {},
            () -> {
                int n = ticksA.incrementAndGet();
                long now = clkA.addAndGet(5_000L);
                if (now <= 180_000L) {
                    hbA.set(now);
                    if (n == 10) stepA.set("正在适配本地工具包路径… (32000/66441)");
                    if (n == 25) stepA.set("正在适配本地工具包路径… (66441/66441)");
                } else if (now == 185_000L) {
                    stepA.set(null);
                    hbA.set(0L);
                    migA.set(false);
                } else if (now >= 200_000L) {
                    pingA.set(true);
                }
            }
        );
        boolean anyBogusFetchIntro = false;
        for (String s : saysA) if (s.contains("网关自己的运行库和安装包对不上")) anyBogusFetchIntro = true;
        check("180s 跨包迁移不触发 60s 假超时并最终 WAIT_READY", resA == MainActivity.WAIT_READY);
        check("迁移期间透传实时进度且不误弹联网取运行库提示",
            !anyBogusFetchIntro
                && saysA.contains("正在适配本地工具包路径… (1000/66441)")
                && saysA.contains("正在适配本地工具包路径… (32000/66441)")
                && saysA.contains("等待网关…"));

        // 场景 B：迁移持续 90s 后结束，此后 Node 一直不就绪 -> 正常 60s 倒计时恢复并在约 150s 返回 WAIT_TIMEOUT
        AtomicLong clkB = new AtomicLong(0L);
        AtomicBoolean migB = new AtomicBoolean(true);
        AtomicLong hbB = new AtomicLong(0L);
        AtomicReference<String> stepB = new AtomicReference<>("正在适配本地工具包路径…");
        int resB = MainActivity.runGatewayWaitLoop(
            true, clkB::get, () -> false, () -> false, () -> null,
            migB::get, hbB::get, stepB::get, () -> 0L, () -> 0L,
            s -> {}, (d, t) -> {},
            () -> {
                long now = clkB.addAndGet(5_000L);
                if (now < 90_000L) {
                    hbB.set(now);
                } else {
                    stepB.set(null);
                    hbB.set(0L);
                    migB.set(false);
                }
            }
        );
        check("迁移结束后恢复 60s 超时（90s 迁移 + 60s 等待 = 150s 返回 WAIT_TIMEOUT）",
            resB == MainActivity.WAIT_TIMEOUT && clkB.get() >= 150_000L && clkB.get() <= 160_000L);

        // 场景 C：安全上限 1 —— 迁移总时长达到 10 分钟（WAIT_MIGRATE_MAX_MS）即使心跳不断也终止
        AtomicLong clkC = new AtomicLong(0L);
        AtomicLong hbC = new AtomicLong(0L);
        int resC = MainActivity.runGatewayWaitLoop(
            false, clkC::get, () -> false, () -> false, () -> null,
            () -> true, hbC::get, () -> "正在适配本地工具包路径…", () -> 0L, () -> 0L,
            s -> {}, (d, t) -> {},
            () -> hbC.set(clkC.addAndGet(30_000L))
        );
        check("迁移超 10 分钟安全上限返回 WAIT_TIMEOUT",
            resC == MainActivity.WAIT_TIMEOUT && clkC.get() == GatewayWaitLoop.WAIT_MIGRATE_MAX_MS);

        // 场景 D：安全上限 2 —— 心跳停滞达到 90 秒（WAIT_MIGRATE_STALE_MS）判定迁移卡死返回 WAIT_TIMEOUT
        AtomicLong clkD = new AtomicLong(10_000L);
        int resD = MainActivity.runGatewayWaitLoop(
            false, clkD::get, () -> false, () -> false, () -> null,
            () -> true, () -> 10_000L, () -> "正在适配本地工具包路径…", () -> 0L, () -> 0L,
            s -> {}, (d, t) -> {},
            () -> clkD.addAndGet(15_000L)
        );
        check("迁移心跳停滞 90 秒返回 WAIT_TIMEOUT",
            resD == MainActivity.WAIT_TIMEOUT && clkD.get() == 10_000L + GatewayWaitLoop.WAIT_MIGRATE_STALE_MS);
    }

    private static void testCooperativeCancelAndTempCleanupAndSyso() throws Exception {
        // P2-4: mayContainElf 对 .syso 规则与注释对齐（即便在 lib/go/src/ 下也放行，普通 .go 仍跳过）
        check("mayContainElf 放行 lib/go/src 下的 .syso",
            DevkitByteScanner.mayContainElf("lib/go/src/runtime/race/race_linux_arm64.syso", "race_linux_arm64.syso"));
        check("mayContainElf 仍跳过 lib/go/src 下的普通 .go",
            !DevkitByteScanner.mayContainElf("lib/go/src/fmt/print.go", "print.go"));

        File tmpRoot = Files.createTempDirectory("devkit-reloc-cancel-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmpRoot, pkg);
            File filesDir = new File(dataDir, "files");
            File usrDir = new File(filesDir, "usr");
            File homeDir = new File(filesDir, "home");
            new File(usrDir, "bin").mkdirs();
            new File(usrDir, "libexec/devkit").mkdirs();
            homeDir.mkdirs();

            // 预置崩溃残留 .reloc-tmp-* 文件
            File orphanTmp = new File(usrDir, "bin/.reloc-tmp-crashed-12345");
            Files.write(orphanTmp.toPath(), ascii("stale temp data"));

            // 写入多份可改写脚本 + 1 个大 ELF（4 块）
            for (int i = 0; i < 6; i++) {
                Files.write(new File(usrDir, "bin/script-" + i + ".sh").toPath(),
                    ("#!/data/data/ha.chi.neo/files/usr/bin/sh\necho " + i + "\n").getBytes(StandardCharsets.UTF_8));
            }
            byte[] patUsr = ascii("/data/data/ha.chi.neo/files/usr");
            int chunk = 4096;
            byte[] largeElf = new byte[chunk * 4 + 100];
            largeElf[0] = 0x7f; largeElf[1] = 'E'; largeElf[2] = 'L'; largeElf[3] = 'F';
            System.arraycopy(patUsr, 0, largeElf, 64, patUsr.length);
            largeElf[64 + patUsr.length] = '/';
            File largeFile = new File(usrDir, "bin/large-cancel.so");
            Files.write(largeFile.toPath(), largeElf);

            // 1. 测试大 ELF 流式改写中途取消：原文件不变且不遗留 .reloc-tmp-*
            DevkitByteScanner.PairScanner scanner = new DevkitByteScanner.PairScanner(DevkitCrossPkgRelocator.buildElfPairs(pkg));
            byte[] ioBuf = new byte[chunk + scanner.overlapBytes()];
            AtomicInteger checks = new AtomicInteger(0);
            DevkitRelocIo.ElfPatchResult cancelRes;
            try (InputStream in = new FileInputStream(largeFile)) {
                int hdr = DevkitRelocIo.readFullyUpTo(in, ioBuf, 0, 4);
                // 第 1 次检查放行（进入 chunk 1 写出临时文件），第 2 次循环开始触发取消
                cancelRes = DevkitRelocIo.patchElfFromOpenStream(
                    largeFile, in, largeFile.length(), ioBuf, hdr, scanner, DevkitRelocIo.newSha256(), chunk,
                    () -> checks.incrementAndGet() >= 3);
            }
            String[] binTemps = new File(usrDir, "bin").list((d, n) -> n.startsWith(".reloc-tmp-large-cancel"));
            check("大 ELF 流式改写中途取消返回 NO_HIT、原文件不变且无临时文件残留",
                cancelRes.hits == 0 && Arrays.equals(largeElf, Files.readAllBytes(largeFile.toPath()))
                    && (binTemps == null || binTemps.length == 0));

            // 2. 测试 GatewayWaitLoop 协作取消 + awaitMigrationExit 同步等待退出
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch releaseTask = new CountDownLatch(1);
            AtomicBoolean cancelFlag = new AtomicBoolean(false);
            AtomicBoolean taskReturned = new AtomicBoolean(true);
            List<String> cancelNotifies = Collections.synchronizedList(new ArrayList<>());

            Thread worker = new Thread(() -> {
                try {
                    boolean r = GatewayWaitLoop.runServiceDevkitMigrationTask(
                        true, System::currentTimeMillis, cancelFlag::get, cancelNotifies::add,
                        listener -> {
                            entered.countDown();
                            try { releaseTask.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                            return DevkitCrossPkgRelocator.migrateExistingInstall(
                                dataDir, usrDir, homeDir, pkg, listener, cancelFlag::get);
                        });
                    taskReturned.set(r);
                } catch (IOException e) {
                    taskReturned.set(true);
                }
            }, "test-cancel-migrate");
            worker.start();
            check("迁移工作线程进入活跃态", entered.await(3, TimeUnit.SECONDS) && GatewayService.migratingDevkit);

            // 置取消标志、放行工作线程，同时由调用方 awaitMigrationExit 等待彻底收口
            cancelFlag.set(true);
            releaseTask.countDown();
            boolean exitedClean = GatewayWaitLoop.awaitMigrationExit(5000L);
            worker.join(3000L);
            check("awaitMigrationExit 干净等待协作取消退出且清理静态状态",
                exitedClean && !taskReturned.get() && !GatewayService.migratingDevkit
                    && GatewayService.devkitMigrateHeartbeatMs == 0L && GatewayService.gwFetchStep == null);
            check("协作取消后绝不写 MARKER_V2（needsMigration 仍为 true）",
                !new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2).exists()
                    && DevkitCrossPkgRelocator.needsMigration(usrDir, pkg));

            // 3. 模拟中途落盘 .pending 后再次取消（验证 .pending 保留），再正常跑完清理孤儿 .reloc-tmp-*
            Files.write(new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2_PENDING).toPath(), (pkg + "\n").getBytes(StandardCharsets.UTF_8));
            boolean aborted = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg, null, () -> true);
            check("已落 .pending 时被取消仍保留 .pending 供下次恢复",
                !aborted && new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2_PENDING).exists()
                    && !new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2).exists());

            boolean completed = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg, null, () -> false);
            check("下次正常启动完成迁移、落 MARKER_V2、删 .pending 并清扫残留 .reloc-tmp-*",
                completed && new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2).isFile()
                    && !new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2_PENDING).exists()
                    && !orphanTmp.exists());

            // 4. 源码接入契约验证：GatewayService 与 MainActivity 已正确接线
            String gwSrc = new String(Files.readAllBytes(Paths.get("android/java/ha/chi/neo/GatewayService.java")), StandardCharsets.UTF_8);
            String mainSrc = new String(Files.readAllBytes(Paths.get("android/java/ha/chi/neo/MainActivity.java")), StandardCharsets.UTF_8);
            check("GatewayService 暂停/停机链路等待迁移退出并传入取消谓词",
                gwSrc.contains("GatewayWaitLoop.awaitMigrationExit(5000L)")
                    && gwSrc.contains("() -> paused || stopping"));
            check("MainActivity.boot() 在迁移期间不抢跑 applyDevkit",
                mainSrc.contains("!GatewayService.migratingDevkit && upd.auto() && upd.devkitStaged()"));
        } finally {
            deleteTree(tmpRoot);
        }
    }

    private static void verifyDevkitInStubLoader(File usrDir, File filesDir, File homeDir, String pkg, String label) throws Exception {
        Path stubTmp = Files.createTempDirectory("devkit-verify-stub-");
        try {
            Path stubSrc = stubTmp.resolve("src"), stubOut = Files.createDirectories(stubTmp.resolve("out"));
            Path logJ = stubSrc.resolve("android/util/Log.java");
            Path jsonExJ = stubSrc.resolve("org/json/JSONException.java");
            Path jsonArrJ = stubSrc.resolve("org/json/JSONArray.java");
            Path jsonObjJ = stubSrc.resolve("org/json/JSONObject.java");
            Files.createDirectories(logJ.getParent());
            Files.createDirectories(jsonObjJ.getParent());
            Files.writeString(logJ, "package android.util; public final class Log { public static int i(String t,String m){return 0;} public static int w(String t,String m){return 0;} }");
            Files.writeString(jsonExJ, "package org.json; public class JSONException extends Exception { public JSONException(String m){super(m);} }");
            Files.writeString(jsonArrJ,
                "package org.json; import java.util.*; public class JSONArray { final List<Object> a=new ArrayList<>();"
                + " public JSONArray(){} public JSONArray(List<?> l){if(l!=null)a.addAll(l);}"
                + " public JSONArray put(Object v){a.add(v);return this;} public int length(){return a.size();}"
                + " public JSONObject optJSONObject(int i){return i>=0&&i<a.size()&&a.get(i) instanceof JSONObject?(JSONObject)a.get(i):null;} }");
            Files.writeString(jsonObjJ,
                "package org.json; import java.util.*; public class JSONObject { final Map<String,Object> m=new HashMap<>();"
                + " public JSONObject(){}"
                + " public JSONObject(String s) throws JSONException { Object p=ha.chi.neo.ui.model.MiniJson.parse(s);"
                + "   if(!(p instanceof Map)) throw new JSONException(\"not obj\");"
                + "   for(Object e:((Map<?,?>)p).entrySet()){Map.Entry<?,?> en=(Map.Entry<?,?>)e; m.put(String.valueOf(en.getKey()), wrap(en.getValue()));} }"
                + " private static Object wrap(Object v){ if(v instanceof Map){ JSONObject o=new JSONObject(); for(Object e:((Map<?,?>)v).entrySet()){Map.Entry<?,?> en=(Map.Entry<?,?>)e; o.m.put(String.valueOf(en.getKey()), wrap(en.getValue()));} return o; }"
                + "   if(v instanceof List){ JSONArray a=new JSONArray(); for(Object x:(List<?>)v) a.put(wrap(x)); return a; } return v; }"
                + " public JSONObject put(String k, Object v){m.put(k,v);return this;}"
                + " public JSONObject put(String k, int v){m.put(k,v);return this;}"
                + " public JSONObject put(String k, boolean v){m.put(k,v);return this;}"
                + " public boolean optBoolean(String k){Object v=m.get(k);return v instanceof Boolean?(Boolean)v:false;}"
                + " public int optInt(String k){Object v=m.get(k);return v instanceof Number?((Number)v).intValue():0;}"
                + " public String optString(String k){Object v=m.get(k);return v==null?\"\":String.valueOf(v);}"
                + " public JSONArray optJSONArray(String k){Object v=m.get(k);return v instanceof JSONArray?(JSONArray)v:null;} }");
            JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
            int rc = jc.run(null, null, null, "-cp", System.getProperty("java.class.path"), "-d", stubOut.toString(),
                logJ.toString(), jsonExJ.toString(), jsonArrJ.toString(), jsonObjJ.toString());
            check(label + " stub 编译成功", rc == 0);
            URL outUrl = DevkitRelocatorPerfAndWaitTest.class.getProtectionDomain().getCodeSource().getLocation();
            try (URLClassLoader cl = new URLClassLoader(new URL[] { stubOut.toUri().toURL(), outUrl },
                    DevkitRelocatorPerfAndWaitTest.class.getClassLoader()) {
                @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null && ("android.util.Log".equals(name) || name.startsWith("org.json.") || name.startsWith("ha.chi.neo."))) {
                            try { c = findClass(name); } catch (ClassNotFoundException ignored) {}
                        }
                        if (c == null) return super.loadClass(name, resolve);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                }
            }) {
                Class<?> envCls = cl.loadClass("ha.chi.neo.Env");
                Class<?> instCls = cl.loadClass("ha.chi.neo.Installer");
                Class<?> progCls = cl.loadClass("ha.chi.neo.Installer$Progress");
                Field uf = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
                uf.setAccessible(true);
                Object unsafe = uf.get(null);
                Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);
                Object env = alloc.invoke(unsafe, envCls);
                for (Object[] kv : new Object[][] { { "usr", usrDir }, { "files", filesDir }, { "home", homeDir }, { "pkg", pkg } }) {
                    Field f = envCls.getDeclaredField((String) kv[0]); f.setAccessible(true); f.set(env, kv[1]);
                }
                Object prog = java.lang.reflect.Proxy.newProxyInstance(cl, new Class<?>[] { progCls }, (p, m, a) -> null);
                java.lang.reflect.Constructor<?> ctor = instCls.getDeclaredConstructor(envCls, progCls);
                ctor.setAccessible(true);
                Object inst = ctor.newInstance(env, prog);
                Method verifyM = instCls.getDeclaredMethod("verifyDevkit", boolean.class);
                verifyM.setAccessible(true);
                Class<?> jsonCls = cl.loadClass("org.json.JSONObject");
                Method optBool = jsonCls.getMethod("optBoolean", String.class);
                Method optInt = jsonCls.getMethod("optInt", String.class);
                for (boolean full : new boolean[] { false, true }) {
                    Object res = verifyM.invoke(inst, full);
                    boolean man = (Boolean) optBool.invoke(res, "manifest");
                    int miss = (Integer) optInt.invoke(res, "missing");
                    int chg = (Integer) optInt.invoke(res, "changed");
                    int tot = (Integer) optInt.invoke(res, "total");
                    check(label + " verifyDevkit(full=" + full + ") missing=0 changed=0 (got man=" + man + " tot=" + tot + " miss=" + miss + " chg=" + chg + ")",
                        man && tot >= 1 && miss == 0 && chg == 0);
                }
            }
        } finally {
            deleteTree(stubTmp.toFile());
        }
    }

    private static void testNestedMirrorFreshRelocateAndBeta04SelfHeal() throws Exception {
        // ── A. 全新跨包安装（relocateFreshInstall）：嵌套镜像目录 + 软链 + MANIFEST/FILES/racket.list + verifyDevkit 0/0 ──
        File tmpA = Files.createTempDirectory("devkit-mirror-fresh-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmpA, "data/user/0/" + pkg);
            File filesDir = new File(dataDir, "files");
            File usrDir = new File(filesDir, "usr");
            File homeDir = new File(filesDir, "home");
            String oldRkt = "lib/racket/compiled/data/data/ha.chi.neo/files/usr/share/racket/collects";
            String newRkt = "lib/racket/compiled/data/user/0/" + pkg + "/files/usr/share/racket/collects";
            String modRel = "libexec/devkit/modules/lisp";
            new File(usrDir, oldRkt).mkdirs();
            new File(usrDir, modRel).mkdirs();
            new File(usrDir, "bin").mkdirs();
            new File(usrDir, "var/lib/dpkg/info").mkdirs();
            homeDir.mkdirs();

            byte[] zoBytes = concat(new byte[] { '#', '~', 0, 1, 2 }, ascii("racket-compiled-zo"));
            File zoF = new File(usrDir, oldRkt + "/a.zo");
            File depF = new File(usrDir, oldRkt + "/b.dep");
            File binF = new File(usrDir, "bin/racket");
            Files.write(zoF.toPath(), zoBytes);
            Files.write(depF.toPath(), "((a . 1))\n".getBytes(StandardCharsets.UTF_8));
            Files.write(binF.toPath(), "#!/data/data/ha.chi.neo/files/usr/bin/sh\necho /data/data/ha.chi.neo/files/usr\n".getBytes(StandardCharsets.UTF_8));
            Files.createSymbolicLink(new File(usrDir, oldRkt + "/a-link.zo").toPath(), Paths.get("a.zo"));
            Files.createSymbolicLink(new File(usrDir, oldRkt + "/abs-link").toPath(), Paths.get("/data/data/ha.chi.neo/files/usr/bin/racket"));

            File listF = new File(usrDir, "var/lib/dpkg/info/racket.list");
            Files.write(listF.toPath(), (
                "/data/data/ha.chi.neo/files/usr/bin/racket\n"
                + "/data/data/ha.chi.neo/files/usr/lib/racket/compiled/data\n"
                + "/data/data/ha.chi.neo/files/usr/lib/racket/compiled/data/data\n"
                + "/data/data/ha.chi.neo/files/usr/lib/racket/compiled/data/data/ha.chi.neo\n"
                + "/data/data/ha.chi.neo/files/usr/lib/racket/compiled/data/data/ha.chi.neo/files\n"
                + "/data/data/ha.chi.neo/files/usr/" + oldRkt + "/a.zo\n"
                + "/data/data/ha.chi.neo/files/usr/" + oldRkt + "/b.dep\n"
            ).getBytes(StandardCharsets.UTF_8));
            File modFilesF = new File(usrDir, modRel + "/FILES");
            Files.write(modFilesF.toPath(), (
                "bin/racket\nvar/lib/dpkg/info/racket.list\n"
                + oldRkt + "/a.zo\n" + oldRkt + "/b.dep\n" + oldRkt + "/a-link.zo\n" + oldRkt + "/abs-link\n"
            ).getBytes(StandardCharsets.UTF_8));
            String origModMan =
                sha256OfFile(zoF) + " " + zoF.length() + " " + oldRkt + "/a.zo\n"
                + sha256OfFile(depF) + " " + depF.length() + " " + oldRkt + "/b.dep\n"
                + sha256OfFile(listF) + " " + listF.length() + " var/lib/dpkg/info/racket.list\n"
                + sha256OfFile(modFilesF) + " " + modFilesF.length() + " " + modRel + "/FILES\n";
            Files.write(new File(usrDir, modRel + "/MANIFEST").toPath(), origModMan.getBytes(StandardCharsets.UTF_8));
            Files.write(new File(usrDir, modRel + "/.ok").toPath(), "{\"at\":1}\n".getBytes(StandardCharsets.UTF_8));
            String baseMan = sha256OfFile(binF) + " " + binF.length() + " bin/racket\n";
            Files.write(new File(usrDir, "libexec/devkit/MANIFEST").toPath(), baseMan.getBytes(StandardCharsets.UTF_8));
            Files.write(new File(usrDir, "libexec/devkit/modules.json").toPath(),
                ("{\"modules\":[{\"id\":\"base\",\"kind\":\"base\",\"dir\":\"libexec/devkit/modules/base\"},"
                + "{\"id\":\"lisp\",\"kind\":\"module\",\"dir\":\"" + modRel + "\"}]}\n").getBytes(StandardCharsets.UTF_8));

            DevkitCrossPkgRelocator.RelocateStats st = DevkitCrossPkgRelocator.relocateFreshInstall(usrDir, filesDir, homeDir, pkg);
            check("A: 搬移了嵌套镜像目录与文件", st.mirrorDirs >= 1 && st.mirrorFiles >= 4);
            check("A: 原始 MANIFEST 未被盲改", origModMan.equals(Files.readString(new File(usrDir, modRel + "/MANIFEST").toPath())));
            check("A: 旧空目录 data/data 已清理", !Files.exists(new File(usrDir, "lib/racket/compiled/data/data").toPath(), LinkOption.NOFOLLOW_LINKS));
            check("A: a.zo 完整落位新镜像路径", Arrays.equals(zoBytes, Files.readAllBytes(new File(usrDir, newRkt + "/a.zo").toPath())));
            Path newRelSym = new File(usrDir, newRkt + "/a-link.zo").toPath();
            Path newAbsSym = new File(usrDir, newRkt + "/abs-link").toPath();
            check("A: 嵌套镜像内相对软链保留且未解引用", Files.isSymbolicLink(newRelSym) && "a.zo".equals(Files.readSymbolicLink(newRelSym).toString()));
            check("A: 嵌套镜像内绝对软链已重写目标", Files.isSymbolicLink(newAbsSym) && (usrDir.getPath() + "/bin/racket").equals(Files.readSymbolicLink(newAbsSym).toString()));

            String filesOut = Files.readString(modFilesF.toPath());
            check("A: FILES 同步到新镜像路径且不含旧包名", filesOut.contains(newRkt + "/a.zo") && !filesOut.contains("ha.chi.neo"));
            String listOut = Files.readString(listF.toPath());
            check("A: racket.list 展开 data/user 与 data/user/0 且无残留 data/data",
                listOut.contains(usrDir.getPath() + "/lib/racket/compiled/data/user\n")
                    && listOut.contains(usrDir.getPath() + "/lib/racket/compiled/data/user/0\n")
                    && listOut.contains(usrDir.getPath() + "/" + newRkt + "/a.zo\n")
                    && !listOut.contains("/lib/racket/compiled/data/data\n"));
            verifyDevkitInStubLoader(usrDir, filesDir, homeDir, pkg, "A(全新安装)");
        } finally {
            deleteTree(tmpA);
        }

        // ── B. 已损坏的 beta04 现场原地自愈（含已有 MARKER_V2 + 未知镜像根 + 幂等） ──
        File tmpB = Files.createTempDirectory("devkit-mirror-heal-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmpB, "data/user/0/" + pkg);
            File filesDir = new File(dataDir, "files");
            File usrDir = new File(filesDir, "usr");
            File homeDir = new File(filesDir, "home");
            String oldRkt = "lib/racket/compiled/data/data/ha.chi.neo/files/usr/share/racket";
            String newRkt = "lib/racket/compiled/data/user/0/" + pkg + "/files/usr/share/racket";
            String oldUnk = "lib/unknown/compiled/data/data/ha.chi.neo/files/usr/pkg";
            String newUnk = "lib/unknown/compiled/data/user/0/" + pkg + "/files/usr/pkg";
            String modRel = "libexec/devkit/modules/lisp";
            new File(usrDir, oldRkt).mkdirs();
            new File(usrDir, oldUnk).mkdirs();
            new File(usrDir, modRel).mkdirs();
            new File(usrDir, "var/lib/dpkg/info").mkdirs();
            new File(usrDir, "bin").mkdirs();
            homeDir.mkdirs();

            byte[] zoBytes = ascii("ZO-BROKEN-BETA04");
            byte[] unkBytes = ascii("UNK-MIRROR-BETA04");
            Files.write(new File(usrDir, oldRkt + "/x.zo").toPath(), zoBytes);
            Files.createSymbolicLink(new File(usrDir, oldRkt + "/x-rel.zo").toPath(), Paths.get("x.zo"));
            Files.createSymbolicLink(new File(usrDir, oldRkt + "/x-abs").toPath(), Paths.get("/data/data/ha.chi.neo/files/usr/bin/racket"));
            Files.write(new File(usrDir, oldUnk + "/z.bin").toPath(), unkBytes);
            Files.write(new File(usrDir, "bin/racket").toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            // beta04 已落 MARKER_V2
            Files.write(new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2).toPath(), (pkg + "\n").getBytes(StandardCharsets.UTF_8));
            Files.write(new File(usrDir, modRel + "/.ok").toPath(), "{\"at\":1}\n".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(usrDir, "libexec/devkit/modules.json").toPath(),
                ("{\"modules\":[{\"id\":\"base\",\"kind\":\"base\",\"dir\":\"libexec/devkit/modules/base\"},"
                + "{\"id\":\"lisp\",\"kind\":\"module\",\"dir\":\"" + modRel + "\"}]}\n").getBytes(StandardCharsets.UTF_8));
            String brokenList = usrDir.getPath() + "/lib/racket/compiled/data/data\n"
                + usrDir.getPath() + "/lib/racket/compiled/data/data/ha.chi.neo\n"
                + usrDir.getPath() + "/" + newRkt + "/x.zo\n";
            File listF = new File(usrDir, "var/lib/dpkg/info/racket.list");
            Files.write(listF.toPath(), brokenList.getBytes(StandardCharsets.UTF_8));
            // 模拟 beta04：MANIFEST / FILES 已是新路径，.devkit-manifest 还是旧路径
            Files.write(new File(usrDir, modRel + "/FILES").toPath(),
                (newRkt + "/x.zo\n" + newRkt + "/x-rel.zo\n" + newRkt + "/x-abs\n" + newUnk + "/z.bin\n").getBytes(StandardCharsets.UTF_8));
            Files.write(new File(usrDir, modRel + "/MANIFEST").toPath(), (
                sha256Of(zoBytes) + " " + zoBytes.length + " " + newRkt + "/x.zo\n"
                + sha256Of(unkBytes) + " " + unkBytes.length + " " + newUnk + "/z.bin\n"
                + sha256Of(brokenList.getBytes(StandardCharsets.UTF_8)) + " " + brokenList.length() + " var/lib/dpkg/info/racket.list\n"
            ).getBytes(StandardCharsets.UTF_8));
            Files.write(new File(usrDir, ".devkit-manifest").toPath(), (
                sha256Of(zoBytes) + " " + zoBytes.length + " " + oldRkt + "/x.zo\n"
                + sha256Of(unkBytes) + " " + unkBytes.length + " " + oldUnk + "/z.bin\n"
            ).getBytes(StandardCharsets.UTF_8));

            // 1) 即便 MARKER_V2 已存在，migrateExistingInstall 也要触发原地自愈
            DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg);
            check("B: MARKER_V2 快速路径也自愈了 racket 与 unknown 镜像目录",
                Arrays.equals(zoBytes, Files.readAllBytes(new File(usrDir, newRkt + "/x.zo").toPath()))
                    && Arrays.equals(unkBytes, Files.readAllBytes(new File(usrDir, newUnk + "/z.bin").toPath())));
            check("B: 旧 data/data 均已清理",
                !Files.exists(new File(usrDir, "lib/racket/compiled/data/data").toPath(), LinkOption.NOFOLLOW_LINKS)
                    && !Files.exists(new File(usrDir, "lib/unknown/compiled/data/data").toPath(), LinkOption.NOFOLLOW_LINKS));
            check("B: .devkit-manifest 已同步新路径",
                Files.readString(new File(usrDir, ".devkit-manifest").toPath()).contains(newRkt + "/x.zo")
                    && !Files.readString(new File(usrDir, ".devkit-manifest").toPath()).contains("data/data/ha.chi.neo"));
            // 2) verifyDevkit(false/true) 均为 missing=0, changed=0
            verifyDevkitInStubLoader(usrDir, filesDir, homeDir, pkg, "B(beta04自愈后)");
            // 3) 再次调用 healNestedMirrors 严格幂等（0 变更）
            check("B: 二次 healNestedMirrors 严格幂等返回 0",
                DevkitCrossPkgRelocator.healNestedMirrors(usrDir, pkg) == 0);

            // 4) 仅未知镜像根（无 racket/gdb 已知根）时，verifyDevkit 反应式深度自愈直接救活并返回 0/0
            String oldOnly = "lib/only-custom/compiled/data/data/ha.chi.neo/files/usr/m";
            String newOnly = "lib/only-custom/compiled/data/user/0/" + pkg + "/files/usr/m";
            new File(usrDir, oldOnly).mkdirs();
            byte[] onlyB = ascii("ONLY-CUSTOM-ROOT");
            Files.write(new File(usrDir, oldOnly + "/k.bin").toPath(), onlyB);
            Files.write(new File(usrDir, ".devkit-manifest").toPath(),
                (sha256Of(onlyB) + " " + onlyB.length + " " + newOnly + "/k.bin\n").getBytes(StandardCharsets.UTF_8));
            Files.deleteIfExists(new File(usrDir, modRel + "/.ok").toPath());
            verifyDevkitInStubLoader(usrDir, filesDir, homeDir, pkg, "B4(纯未知镜像根反应式深度自愈)");
            check("B4: 反应式深度自愈完成搬移", Arrays.equals(onlyB, Files.readAllBytes(new File(usrDir, newOnly + "/k.bin").toPath())));
        } finally {
            deleteTree(tmpB);
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static void testNestedMirrorHardeningLockValidationAndComponentsSync() throws Exception {
        // 1. 路径遍历与非法相对路径校验
        check("isSafeRelPath 拒绝 null/空/绝对/.. /./空段/NUL/反斜杠",
            !DevkitNestedMirrorRelocator.isSafeRelPath(null)
            && !DevkitNestedMirrorRelocator.isSafeRelPath("")
            && !DevkitNestedMirrorRelocator.isSafeRelPath("/etc")
            && !DevkitNestedMirrorRelocator.isSafeRelPath("../escape")
            && !DevkitNestedMirrorRelocator.isSafeRelPath("lib/../escape")
            && !DevkitNestedMirrorRelocator.isSafeRelPath("lib/./racket")
            && !DevkitNestedMirrorRelocator.isSafeRelPath("lib//racket")
            && !DevkitNestedMirrorRelocator.isSafeRelPath("lib/\0bad")
            && !DevkitNestedMirrorRelocator.isSafeRelPath("lib\\racket")
            && DevkitNestedMirrorRelocator.isSafeRelPath("lib/racket/compiled"));

        File tmp = Files.createTempDirectory("devkit-mirror-harden-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File outsideDir = new File(tmp, "outside");
            File filesDir = new File(tmp, "data/user/0/" + pkg + "/files");
            File usrDir = new File(filesDir, "usr");
            File compDir = new File(filesDir, "components");
            usrDir.mkdirs();
            compDir.mkdirs();

            // 2. 符号链接越界与 .. 遍历不得触碰 usr 之外目录
            File outMirror = new File(outsideDir, "data/data/ha.chi.neo/files/usr");
            outMirror.mkdirs();
            File outVictim = new File(outMirror, "victim.bin");
            Files.write(outVictim.toPath(), ascii("OUTSIDE-UNTOUCHED"));
            File symRoot = new File(usrDir, "lib/sym-escape");
            symRoot.getParentFile().mkdirs();
            Files.createSymbolicLink(symRoot.toPath(), outsideDir.toPath());
            // dstDir 中间段软链越界也要拒绝
            File dstTrapRoot = new File(usrDir, "lib/racket/compiled");
            File dstTrapOld = new File(dstTrapRoot, "data/data/ha.chi.neo/files/usr");
            dstTrapOld.mkdirs();
            Files.write(new File(dstTrapOld, "trap.zo").toPath(), ascii("TRAP"));
            Files.createSymbolicLink(new File(dstTrapRoot, "data/user").toPath(), outsideDir.toPath());
            Files.write(new File(usrDir, ".devkit-manifest").toPath(), (
                "aa 1 ../outside/data/data/ha.chi.neo/files/usr/victim.bin\n"
                + "bb 1 lib/sym-escape/data/data/ha.chi.neo/files/usr/victim.bin\n"
            ).getBytes(StandardCharsets.UTF_8));
            DevkitNestedMirrorRelocator.healNestedMirrors(usrDir, pkg);
            check("越界 .. 与软链 mirrorRoot 未触碰外部目录文件", outVictim.isFile());
            check("dstDir 中间段软链拒绝写入外部目录", !new File(outsideDir, "0/" + pkg + "/files/usr/trap.zo").exists());
            // 清理陷阱目录以便后续正常自愈验证
            Files.deleteIfExists(new File(dstTrapRoot, "data/user").toPath());
            deleteTree(dstTrapRoot);

            // 3. 跨进程锁 .mirror-heal.lock：活跃锁直接返回 0 不竞态，过期锁（>120s）回收并完成后释放
            String oldComp = "lib/comp-mod/compiled/data/data/ha.chi.neo/files/usr";
            String newComp = "lib/comp-mod/compiled/data/user/0/" + pkg + "/files/usr";
            new File(usrDir, oldComp).mkdirs();
            Files.write(new File(usrDir, oldComp + "/c1.zo").toPath(), ascii("COMP-FILE-1"));
            Files.write(new File(usrDir, oldComp + "/c2.zo").toPath(), ascii("COMP-FILE-2"));
            File compJson = new File(compDir, "demo.json");
            Files.write(compJson.toPath(), (
                "{\"id\":\"demo\",\"ver\":\"1.0\",\"files\":[\"" + oldComp + "/c1.zo\"],"
                + "\"shared\":[\"" + oldComp + "/c2.zo\"]}\n"
            ).getBytes(StandardCharsets.UTF_8));
            File outJson = new File(outsideDir, "ext.json");
            String origOutJson = "{\"id\":\"ext\",\"files\":[\"" + oldComp + "/c1.zo\"]}\n";
            Files.write(outJson.toPath(), origOutJson.getBytes(StandardCharsets.UTF_8));
            Files.createSymbolicLink(new File(compDir, "sym.json").toPath(), outJson.toPath());

            File lockFile = new File(usrDir, "tmp/.mirror-heal.lock");
            lockFile.getParentFile().mkdirs();
            Files.write(lockFile.toPath(), ascii("peer"));
            check("活跃 .mirror-heal.lock 存在时直接返回 0 且未搬移文件",
                DevkitNestedMirrorRelocator.healNestedMirrors(usrDir, pkg) == 0
                && new File(usrDir, oldComp + "/c1.zo").isFile() && lockFile.isFile());

            // 过期锁（>120s）自动回收，完成镜像搬移 + components/*.json 同步，并删除锁文件
            lockFile.setLastModified(System.currentTimeMillis() - DevkitNestedMirrorRelocator.HEAL_LOCK_STALE_MS - 60_000L);
            int healed = DevkitNestedMirrorRelocator.healNestedMirrors(usrDir, pkg);
            check("过期锁回收后自愈成功且 finally 释放锁文件", healed > 0 && !lockFile.exists());
            check("components/*.json 发现并搬移嵌套镜像文件",
                new File(usrDir, newComp + "/c1.zo").isFile() && new File(usrDir, newComp + "/c2.zo").isFile());
            String updatedCompJson = Files.readString(compJson.toPath());
            check("components/demo.json files 与 shared 同步到新镜像路径且保留原字段",
                updatedCompJson.contains("\"id\":\"demo\"") && updatedCompJson.contains("\"ver\":\"1.0\"")
                && updatedCompJson.contains(newComp + "/c1.zo") && updatedCompJson.contains(newComp + "/c2.zo")
                && !updatedCompJson.contains("ha.chi.neo"));
            check("components/sym.json 软链不被跟随修改", origOutJson.equals(Files.readString(outJson.toPath())));

            // 4. mergeMoveDirNoSymlinkRename：dstDir 为软链拒绝；碰撞目标为非空目录安全跳过不抛异常
            File srcCol = new File(tmp, "col-src"), dstCol = new File(tmp, "col-dst");
            srcCol.mkdirs(); dstCol.mkdirs();
            Files.write(new File(srcCol, "clash").toPath(), ascii("file-clash"));
            Files.createSymbolicLink(new File(srcCol, "clash-sym").toPath(), Paths.get("ok.txt"));
            Files.write(new File(srcCol, "ok.txt").toPath(), ascii("sibling-ok"));
            File existDir1 = new File(dstCol, "clash"), existDir2 = new File(dstCol, "clash-sym");
            existDir1.mkdirs(); existDir2.mkdirs();
            Files.write(new File(existDir1, "keep1.txt").toPath(), ascii("keep1"));
            Files.write(new File(existDir2, "keep2.txt").toPath(), ascii("keep2"));
            int movedCol = DevkitNestedMirrorRelocator.mergeMoveDirNoSymlinkRename(srcCol, dstCol, null, null);
            check("目标碰撞非空目录时不抛异常且继续搬移同级文件并保护非空目录",
                movedCol == 1 && new File(dstCol, "ok.txt").isFile()
                && new File(existDir1, "keep1.txt").isFile() && new File(existDir2, "keep2.txt").isFile());

            File symDst = new File(tmp, "sym-dst");
            Files.createSymbolicLink(symDst.toPath(), outsideDir.toPath());
            File srcSymCheck = new File(tmp, "sym-src");
            srcSymCheck.mkdirs();
            Files.write(new File(srcSymCheck, "a.txt").toPath(), ascii("a"));
            check("dstDir 为软链时 mergeMoveDirNoSymlinkRename 返回 0 且不写入目标",
                DevkitNestedMirrorRelocator.mergeMoveDirNoSymlinkRename(srcSymCheck, symDst, null, null) == 0
                && !new File(outsideDir, "a.txt").exists());
        } finally {
            deleteTree(tmp);
        }
    }

    public static void main(String[] args) throws Exception {
        testSinglePassMatchesReferenceAllRules();
        testStreamingChunkBoundariesExactEquivalence();
        testEndToEndMigrateAndManifestAndPendingRecovery();
        testNestedMirrorFreshRelocateAndBeta04SelfHeal();
        testNestedMirrorHardeningLockValidationAndComponentsSync();
        testLargeBufferSinglePassBenchmark();
        testServiceMigrationLifecycleAndCleanupOnException();
        testGatewayWaitLoopMigrationPauseResumeAndSafetyCeiling();
        testCooperativeCancelAndTempCleanupAndSyso();
        if (failed > 0) {
            System.err.println("DevkitRelocatorPerfAndWaitTest FAILED: " + failed + " failed, " + passed + " passed");
            System.exit(1);
        }
        System.out.println("DevkitRelocatorPerfAndWaitTest OK (" + passed + " checks)");
    }
}
