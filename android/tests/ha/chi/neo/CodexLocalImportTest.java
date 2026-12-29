package ha.chi.neo;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Codex CLI 离线包（.zip）安全解包、Ed25519 验签、防路径穿越与 dl-cache 续传估算测试。
 */
public final class CodexLocalImportTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testExtractValidRootAndSingleFolderBundles();
        testRejectTamperedSignatureTraversalAndMistakes();
        testInspectResumableDlCacheAndSecretFilter();
        System.out.println("PASS CodexLocalImportTest (" + passed + " assertions)");
    }

    private static void testExtractValidRootAndSingleFolderBundles() throws Exception {
        Path tmp = Files.createTempDirectory("codex-local-ok-");
        try {
            KeyPair kp = generateEd25519KeyPair();
            byte[] pub = rawEd25519PublicKey(kp);
            byte[] zstPayload = new byte[4096];
            Arrays.fill(zstPayload, (byte) 0x5a);
            byte[] manifest = buildSignedManifest(kp, "rust-v0.180.0", "codex-cli 0.180.0",
                "codex-aarch64-unknown-linux-musl.zst", zstPayload);

            // 1) 根目录平铺 .zip + 进度回调
            Map<String, byte[]> rootEntries = new LinkedHashMap<>();
            rootEntries.put("manifest.json", manifest);
            rootEntries.put("codex-aarch64-unknown-linux-musl.zst", zstPayload);
            byte[] zipBytes = buildZip(rootEntries);

            AtomicInteger progCalls = new AtomicInteger();
            File stage1 = tmp.resolve("stage-root").toFile();
            CodexLocalImportHelper.ExtractedBundle b1 = CodexLocalImportHelper.extractLocalBundle(
                new ByteArrayInputStream(zipBytes), zipBytes.length, stage1,
                new Installer.Progress() {
                    public void step(String m) {}
                    public void bytes(long d, long t) { progCalls.incrementAndGet(); }
                }, pub
            );
            check("0.180.0".equals(b1.manifest().version()), "root bundle version parsed");
            check(b1.zstBytes() == zstPayload.length, "root bundle zst size matches");
            check(b1.zstFile().isFile() && new File(stage1, "manifest.json").isFile(), "root bundle files extracted");
            check(progCalls.get() > 0, "progress callback invoked");

            // 2) 单层包裹目录 + macOS __MACOSX 杂项忽略
            Map<String, byte[]> subEntries = new LinkedHashMap<>();
            subEntries.put("__MACOSX/._manifest.json", new byte[] { 0, 1, 2 });
            subEntries.put("codex-offline/manifest.json", manifest);
            subEntries.put("codex-offline/codex-aarch64-unknown-linux-musl.zst", zstPayload);
            subEntries.put("codex-offline/README.txt", "offline".getBytes(StandardCharsets.UTF_8));
            byte[] zipSub = buildZip(subEntries);

            File stage2 = tmp.resolve("stage-sub").toFile();
            CodexLocalImportHelper.ExtractedBundle b2 = CodexLocalImportHelper.extractLocalBundle(
                new ByteArrayInputStream(zipSub), zipSub.length, stage2, null, pub
            );
            check("0.180.0".equals(b2.manifest().version()), "single-folder bundle version parsed");
            check(b2.zstFile().getParentFile().equals(stage2), "zst flattened directly into stageDir");
            check(!new File(stage2, "README.txt").exists(), "extra files ignored and not written");
        } finally {
            CodexGenerationIo.deleteTree(tmp.toFile());
        }
    }

    private static void testRejectTamperedSignatureTraversalAndMistakes() throws Exception {
        Path tmp = Files.createTempDirectory("codex-local-bad-");
        try {
            KeyPair kp = generateEd25519KeyPair();
            byte[] pub = rawEd25519PublicKey(kp);
            byte[] zstPayload = new byte[2048];
            Arrays.fill(zstPayload, (byte) 0x33);
            byte[] goodManifest = buildSignedManifest(kp, "rust-v0.180.0", "codex-cli 0.180.0",
                "codex-aarch64-unknown-linux-musl.zst", zstPayload);

            // 1) 误选非 zip 文件（如 gzipped devkit.tar.gz）
            File stageNonZip = tmp.resolve("stage-nonzip").toFile();
            expectFail(() -> CodexLocalImportHelper.extractLocalBundle(
                new ByteArrayInputStream(new byte[] { 0x1f, (byte) 0x8b, 0x08, 0x00, 1, 2, 3, 4 }),
                8L, stageNonZip, null, pub
            ), "reject non-zip archive");
            check(!stageNonZip.exists(), "stageDir cleaned after non-zip failure");

            // 2) 伪造 / 篡改 Ed25519 签名
            KeyPair wrongKp = generateEd25519KeyPair();
            byte[] badSigManifest = buildSignedManifest(wrongKp, "rust-v0.180.0", "codex-cli 0.180.0",
                "codex-aarch64-unknown-linux-musl.zst", zstPayload);
            Map<String, byte[]> badSigZip = new LinkedHashMap<>();
            badSigZip.put("manifest.json", badSigManifest);
            badSigZip.put("codex-aarch64-unknown-linux-musl.zst", zstPayload);
            File stageBadSig = tmp.resolve("stage-badsig").toFile();
            expectFail(() -> CodexLocalImportHelper.extractLocalBundle(
                new ByteArrayInputStream(buildZip(badSigZip)), 100L, stageBadSig, null, pub
            ), "reject wrong Ed25519 signer");
            check(!stageBadSig.exists(), "stageDir cleaned after bad signature");

            // 3) 路径穿越（../, /abs, backslash）与过深层级
            for (String badPath : new String[] { "../manifest.json", "a/../../evil.zst", "/manifest.json", "a\\b.zst", "a/b/manifest.json" }) {
                Map<String, byte[]> travZip = new LinkedHashMap<>();
                travZip.put(badPath, goodManifest);
                File st = tmp.resolve("stage-trav").toFile();
                expectFail(() -> CodexLocalImportHelper.extractLocalBundle(
                    new ByteArrayInputStream(buildZip(travZip)), 100L, st, null, pub
                ), "reject illegal zip entry: " + badPath);
                check(!st.exists(), "stageDir cleaned after illegal path: " + badPath);
            }

            // 4) .zst 大小与清单不符
            Map<String, byte[]> wrongSizeZip = new LinkedHashMap<>();
            wrongSizeZip.put("manifest.json", goodManifest);
            wrongSizeZip.put("codex-aarch64-unknown-linux-musl.zst", new byte[1024]);
            File stageSize = tmp.resolve("stage-size").toFile();
            expectFail(() -> CodexLocalImportHelper.extractLocalBundle(
                new ByteArrayInputStream(buildZip(wrongSizeZip)), 100L, stageSize, null, pub
            ), "reject zst size mismatch");
            check(!stageSize.exists(), "stageDir cleaned after size mismatch");

            // 5) 缺少清单指定的 .zst 文件名
            Map<String, byte[]> missingZst = new LinkedHashMap<>();
            missingZst.put("manifest.json", goodManifest);
            missingZst.put("other-name.zst", zstPayload);
            File stageMiss = tmp.resolve("stage-miss").toFile();
            expectFail(() -> CodexLocalImportHelper.extractLocalBundle(
                new ByteArrayInputStream(buildZip(missingZst)), 100L, stageMiss, null, pub
            ), "reject mismatched zst asset name");
            check(!stageMiss.exists(), "stageDir cleaned after asset mismatch");
        } finally {
            CodexGenerationIo.deleteTree(tmp.toFile());
        }
    }

    private static void testInspectResumableDlCacheAndSecretFilter() throws Exception {
        Path tmp = Files.createTempDirectory("codex-dlcache-");
        try {
            File home = tmp.toFile();
            check(CodexLocalImportHelper.inspectResumableDlCacheBytes(home) == 0L, "empty home returns 0");

            File sub = new File(home, ".codnexture/dl-cache/abcdef0123456789");
            sub.mkdirs();
            File part = new File(sub, "codex-aarch64-unknown-linux-musl.zst.part");
            Files.write(part.toPath(), new byte[10000]);
            File meta = new File(sub, "codex-aarch64-unknown-linux-musl.zst.meta.json");
            Files.writeString(meta.toPath(),
                "{\"total\":10000,\"chunks\":[{\"start\":0,\"end\":4999,\"received\":2500},{\"start\":5000,\"end\":9999,\"received\":1500}]}",
                StandardCharsets.UTF_8);
            check(CodexLocalImportHelper.inspectResumableDlCacheBytes(home) == 4000L, "sums chunked received bytes");

            check(ShareCodexHelper.isCodexSecret(part), "dl-cache part file treated as Codex secret");
            CodexLocalImportHelper.cleanDlCache(home);
            check(!CodexLocalImportHelper.dlCacheDir(home).exists(), "cleanDlCache removes dl-cache tree");
        } finally {
            CodexGenerationIo.deleteTree(tmp.toFile());
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void expectFail(ThrowingRunnable r, String label) {
        try {
            r.run();
        } catch (IOException expected) {
            passed++;
            return;
        } catch (Exception expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL: expected exception for " + label);
    }

    private static byte[] buildZip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private static KeyPair generateEd25519KeyPair() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    private static byte[] rawEd25519PublicKey(KeyPair kp) {
        byte[] spki = kp.getPublic().getEncoded();
        return Arrays.copyOfRange(spki, spki.length - 32, spki.length);
    }

    private static byte[] buildSignedManifest(
        KeyPair kp, String tag, String codexVer, String asset, byte[] zst
    ) throws Exception {
        String zstSha = sha256Hex(zst);
        String rawSha = "a".repeat(64);
        String unsigned = "{\"built_at\":\"2026-12-25T00:00:00Z\",\"codex_version\":\"" + codexVer
            + "\",\"license\":\"Apache-2.0\",\"page_size_align\":16384,\"raw_filename\":\"codex-aarch64-unknown-linux-musl\","
            + "\"raw_sha256\":\"" + rawSha + "\",\"raw_size\":65536,\"tag\":\"" + tag
            + "\",\"zst_filename\":\"" + asset + "\",\"zst_sha256\":\"" + zstSha
            + "\",\"zst_size\":" + zst.length + "}";
        Map<String, Object> parsed = ha.chi.neo.ui.model.MiniJson.asObj(ha.chi.neo.ui.model.MiniJson.parse(unsigned));
        byte[] payload = CodexFirstRunHelper.canonicalManifestPayload(parsed);
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(kp.getPrivate());
        s.update(payload);
        String sigB64 = Base64.getEncoder().encodeToString(s.sign());
        String full = unsigned.substring(0, unsigned.length() - 1) + ",\"signature\":\"" + sigB64 + "\"}";
        return full.getBytes(StandardCharsets.UTF_8);
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] dig = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : dig) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }
}
