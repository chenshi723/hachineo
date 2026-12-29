package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 全量分享修复回归单测（Tier-2，随 sh scripts/java-tests.sh 执行）：
 * 覆盖 brain/ 产物白名单与安全边界、中文文件名保留、QQ MIME 映射、以及原生/Web 分享入口与权限契约。
 */
public final class ShareFlowRegressionTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static String readRepoFile(String rel) throws IOException {
        String root = System.getProperty("repo.root", ".");
        return Files.readString(Path.of(root, rel), StandardCharsets.UTF_8);
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try {
            Files.walk(dir)
                .sorted((a, b) -> b.compareTo(a))
                .forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
        } catch (IOException ignored) {}
    }

    public static void main(String[] args) throws Exception {
        testBrainArtifactGuard();
        testLightboxBlockedBrainPaths();
        testSanitizeShareName();
        testMimeAndQqMapping();
        testBatchShareUploadAndFailedUriCleanup();
        testHostUploadStreamEndToEnd();
        testShareCleanupNoFollowSymlink();
        testSourceContracts();
        System.out.println("PASS ShareFlowRegressionTest (" + passed + " assertions)");
    }

    private static void testBrainArtifactGuard() throws Exception {
        Path tmp = Files.createTempDirectory("hachineo-share-brain-");
        try {
            File home = tmp.toFile();
            Path agy = tmp.resolve(".gemini/antigravity-cli");
            Path brain = agy.resolve("brain");
            Path conv = brain.resolve("conv-abc-123");
            Path scratch = conv.resolve("scratch");
            Path uploaded = conv.resolve(".user_uploaded");
            Path sysGen = conv.resolve(".system_generated/logs");
            Path hidden = conv.resolve(".hidden");
            Path topUploaded = brain.resolve(".user_uploaded");
            Path outside = tmp.resolve("outside-secret");
            Files.createDirectories(scratch);
            Files.createDirectories(uploaded);
            Files.createDirectories(sysGen);
            Files.createDirectories(hidden);
            Files.createDirectories(topUploaded);
            Files.createDirectories(outside);

            Path walkthrough = conv.resolve("方案设计.md");
            Path scratchMd = scratch.resolve("note.md");
            Path uploadedPic = uploaded.resolve("截图.png");
            Path topMd = brain.resolve("top.md");
            Path topUpPic = topUploaded.resolve("x.png");
            Path sysLog = sysGen.resolve("transcript.jsonl");
            Path hiddenMd = hidden.resolve("secret.md");
            Path fileAsUploaded = conv.resolve("sub/.user_uploaded");
            Files.createDirectories(fileAsUploaded.getParent());
            Path outsideFile = outside.resolve("leak.md");
            Path secretInBrain = conv.resolve("ccapp-providers.json");
            Path oauthInBrain = conv.resolve("oauth_token.json");

            Files.writeString(walkthrough, "# 方案\n");
            Files.writeString(scratchMd, "# Scratch\n");
            Files.write(uploadedPic, new byte[] { (byte) 0x89, 0x50, 0x4e, 0x47 });
            Files.writeString(topMd, "top");
            Files.write(topUpPic, new byte[] { 1, 2, 3 });
            Files.writeString(sysLog, "{}");
            Files.writeString(hiddenMd, "hidden");
            Files.writeString(fileAsUploaded, "not-a-dir");
            Files.writeString(outsideFile, "leak");
            Files.writeString(secretInBrain, "{}");
            Files.writeString(oauthInBrain, "{}");

            // 正常 brain 产物放行
            check(Share.isBrainArtifact(home, walkthrough.toFile()), "brain/<conv>/方案设计.md allowed");
            check(Share.isBrainArtifact(home, scratchMd.toFile()), "brain/<conv>/scratch/note.md allowed");
            check(Share.isBrainArtifact(home, uploadedPic.toFile()), "brain/<conv>/.user_uploaded/截图.png allowed");

            // 内部 / 隐藏 / 顶级 / 目录路径拦截
            check(!Share.isBrainArtifact(home, topMd.toFile()), "brain/top.md blocked");
            check(!Share.isBrainArtifact(home, topUpPic.toFile()), "brain/.user_uploaded/x.png blocked");
            check(!Share.isBrainArtifact(home, sysLog.toFile()), "brain/<conv>/.system_generated/* blocked");
            check(!Share.isBrainArtifact(home, hiddenMd.toFile()), "brain/<conv>/.hidden/* blocked");
            check(!Share.isBrainArtifact(home, fileAsUploaded.toFile()), "leaf named .user_uploaded blocked");
            check(!Share.isBrainArtifact(home, conv.toFile()), "directory itself blocked");
            check(!Share.isBrainArtifact(home, outsideFile.toFile()), "outside brain blocked");
            check(!Share.isBrainArtifact(home, conv.resolve("missing.md").toFile()), "non-existent file blocked");

            // 凭据文件即使放在 brain/<conv>/ 下也仍被 Share.secret 拦截
            check(Share.secret(secretInBrain.toFile()), "ccapp-providers.json inside brain still blocked by secret()");
            check(Share.secret(oauthInBrain.toFile()), "oauth_token.json inside brain still blocked by secret()");

            // 逃逸软链拦截
            Path symEscape = conv.resolve("escape.md");
            Path symToSys = conv.resolve("syslink.jsonl");
            boolean canSym = false;
            try {
                Files.createSymbolicLink(symEscape, outsideFile);
                Files.createSymbolicLink(symToSys, sysLog);
                canSym = true;
            } catch (UnsupportedOperationException | IOException ignored) {}
            if (canSym) {
                check(!Share.isBrainArtifact(home, symEscape.toFile()), "symlink escaping outside brain blocked");
                check(!Share.isBrainArtifact(home, symToSys.toFile()), "symlink targeting .system_generated blocked");
            }

            // brain 目录本身为软链时必须整体拒绝
            if (canSym) {
                Path backup = agy.resolve("brain-backup");
                Files.move(brain, backup);
                try {
                    Files.createSymbolicLink(brain, backup);
                    check(!Share.isBrainArtifact(home, brain.resolve("conv-abc-123/方案设计.md").toFile()),
                        "symlink brain directory itself must be rejected");
                } finally {
                    Files.deleteIfExists(brain);
                    Files.move(backup, brain);
                }
            }
        } finally {
            deleteTree(tmp);
        }
    }

    private static void testLightboxBlockedBrainPaths() {
        check(!ha.chi.neo.ui.chat.core.ChatLightboxDialog.isBlockedBrainSharePath(
            "/data/user/0/ha.chi.neo/files/home/.gemini/antigravity-cli/brain/conv-1/plot.png"),
            "lightbox allows normal brain/<conv>/img.png");
        check(!ha.chi.neo.ui.chat.core.ChatLightboxDialog.isBlockedBrainSharePath(
            "/data/user/0/ha.chi.neo/files/home/.gemini/antigravity-cli/brain/conv-1/.user_uploaded/pic.png"),
            "lightbox allows brain/<conv>/.user_uploaded/pic.png");
        check(ha.chi.neo.ui.chat.core.ChatLightboxDialog.isBlockedBrainSharePath(
            "/data/user/0/ha.chi.neo/files/home/.gemini/antigravity-cli/brain/top.png"),
            "lightbox blocks top-level brain/top.png");
        check(ha.chi.neo.ui.chat.core.ChatLightboxDialog.isBlockedBrainSharePath(
            "/data/user/0/ha.chi.neo/files/home/.gemini/antigravity-cli/brain/.user_uploaded/x.png"),
            "lightbox blocks brain/.user_uploaded/x.png");
        check(ha.chi.neo.ui.chat.core.ChatLightboxDialog.isBlockedBrainSharePath(
            "/data/user/0/ha.chi.neo/files/home/.gemini/antigravity-cli/scratch/../brain/conv-1/.system_generated/logs/a.png"),
            "lightbox blocks .system_generated via traversal");
        check(ha.chi.neo.ui.chat.core.ChatLightboxDialog.isBlockedBrainSharePath(
            "/data/user/0/ha.chi.neo/files/home/.gemini/antigravity-cli/brain/conv-1/.hidden/a.png"),
            "lightbox blocks hidden segment inside brain");
        check(!ha.chi.neo.ui.chat.core.ChatLightboxDialog.isBlockedBrainSharePath("/sdcard/Download/pic.png"),
            "lightbox allows normal external path");
    }

    private static void testSanitizeShareName() throws Exception {
        check("方案设计 (终稿).md".equals(Share.sanitizeShareName("方案设计 (终稿).md")),
            "Chinese filename and spaces preserved");
        check("passwd".equals(Share.sanitizeShareName("../../etc/passwd")),
            "path traversal stripped to basename");
        check("hidden.md".equals(Share.sanitizeShareName("..hidden.md")),
            "leading dots stripped");
        check("file".equals(Share.sanitizeShareName("...")), "dots-only falls back to file");
        check("file".equals(Share.sanitizeShareName("")), "empty falls back to file");
        check("file".equals(Share.sanitizeShareName(null)), "null falls back to file");
        check("a_b_c.md".equals(Share.sanitizeShareName("a\0b\nc.md")), "control chars replaced");

        String longChinese = "测试文档名称".repeat(40) + ".md";
        String cut = Share.sanitizeShareName(longChinese);
        check(cut.length() <= 180 && cut.getBytes(StandardCharsets.UTF_8).length <= 200 && cut.endsWith(".md"),
            "long name truncated cleanly within UTF-8 byte budget preserving extension");

        // L-02: 90 个中文字符 + .png（94 字符 / 274 UTF-8 字节）必须按 UTF-8 字节截断并能在真实文件系统落盘
        String longImg = "测".repeat(90) + ".png";
        String cutImg = Share.sanitizeShareName(longImg);
        check(cutImg.endsWith(".png") && cutImg.getBytes(StandardCharsets.UTF_8).length <= 200
            && !cutImg.contains("\uFFFD"),
            "L-02: 90 Chinese chars + .png truncated to <= 200 UTF-8 bytes without corruption");
        String emojiName = "a".repeat(194) + "🚀".repeat(5) + ".png";
        String cutEmoji = Share.sanitizeShareName(emojiName);
        check(cutEmoji.endsWith(".png") && cutEmoji.getBytes(StandardCharsets.UTF_8).length <= 200
            && !cutEmoji.contains("\uFFFD") && cutEmoji.codePointCount(0, cutEmoji.length()) > 0,
            "L-02: emoji boundary truncation preserves valid UTF-16 surrogate pairs");
        Path diskDir = Files.createTempDirectory("hachineo-share-l02-");
        try {
            Path created = Files.write(diskDir.resolve(cutImg), new byte[] { 1, 2, 3 });
            check(Files.isRegularFile(created), "L-02: truncated long Chinese share filename creates real file on disk");
        } finally {
            deleteTree(diskDir);
        }
    }

    private static void testMimeAndQqMapping() {
        check("text/plain".equals(Share.sendMime("text/markdown")), "text/markdown -> text/plain for QQ");
        check("text/plain".equals(Share.sendMime("text/markdown; charset=utf-8")), "text/markdown with charset -> text/plain");
        check("text/plain".equals(Share.sendMime("text/x-python")), "text/x-python -> text/plain");
        check("text/html".equals(Share.sendMime("text/html")), "text/html preserved");
        check("text/csv".equals(Share.sendMime("text/csv")), "text/csv preserved");
        check("application/pdf".equals(Share.sendMime("application/pdf")), "application/pdf preserved");
        check("application/octet-stream".equals(Share.sendMime("*/*")), "*/* normalized to octet-stream");
        check("application/octet-stream".equals(Share.sendMime("")), "empty normalized to octet-stream");

        check("text/plain".equals(Share.sendMime(Share.mimeOfName("方案.md"))), ".md -> text/plain");
        check("text/plain".equals(Share.sendMime(Share.mimeOfName("notes.markdown"))), ".markdown -> text/plain");
        check("text/plain".equals(Share.sendMime(Share.mimeOfName("doc.mdx"))), ".mdx -> text/plain");
        check("text/html".equals(Share.sendMime(Share.mimeOfName("index.html"))), ".html -> text/html");
        check("text/csv".equals(Share.sendMime(Share.mimeOfName("usage.csv"))), ".csv -> text/csv");
        check("application/pdf".equals(Share.sendMime(Share.mimeOfName("report.pdf"))), ".pdf -> application/pdf");
        check("application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            .equals(Share.sendMime(Share.mimeOfName("报告.docx"))), ".docx mime resolved");
        check("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            .equals(Share.sendMime(Share.mimeOfName("表格.xlsx"))), ".xlsx mime resolved");
        check("application/vnd.openxmlformats-officedocument.presentationml.presentation"
            .equals(Share.sendMime(Share.mimeOfName("演示.pptx"))), ".pptx mime resolved");
        check("text/plain".equals(Share.sendMime("text/markdown")),
            "explicit text/markdown normalized to text/plain");
    }

    private static void testBatchShareUploadAndFailedUriCleanup() throws Exception {
        // 1. 3-URI batch partial failure (2 succeed, 1 fails): sync +1 before worker starts, single -1 in finally, only 2 attached
        {
            java.util.List<String> events = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
            java.util.concurrent.atomic.AtomicInteger inflight = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.atomic.AtomicInteger plusCalls = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.atomic.AtomicInteger minusCalls = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.List<NativeHostBridge.UploadedGatewayFile> attached = new java.util.ArrayList<>();
            java.util.concurrent.atomic.AtomicInteger attachCalls = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.atomic.AtomicInteger uploadIdx = new java.util.concurrent.atomic.AtomicInteger(0);

            MainBridgeShareHelper.ShareSink sink = new MainBridgeShareHelper.ShareSink() {
                @Override public String captureOwner() { events.add("capture"); return "owner-batch-1"; }
                @Override public void insertDraft(String ownerToken, String text) { events.add("draft:" + ownerToken + ":" + text); }
                @Override public void adjustUploading(String ownerToken, int delta) {
                    events.add("up:" + delta + ":" + ownerToken);
                    inflight.addAndGet(delta);
                    if (delta > 0) plusCalls.incrementAndGet();
                    else if (delta < 0) minusCalls.incrementAndGet();
                }
                @Override public void attachItems(String ownerToken, java.util.List<NativeHostBridge.UploadedGatewayFile> items) {
                    events.add("attach:" + ownerToken + ":" + items.size());
                    attachCalls.incrementAndGet();
                    attached.addAll(items);
                }
            };
            MainBridgeShareHelper.ShareUploader uploader = uri -> {
                int i = uploadIdx.incrementAndGet();
                events.add("upload:" + i);
                if (i == 2) return new ha.chi.neo.ui.net.NativeActionClient.UploadResult(false, null, "denied");
                return new ha.chi.neo.ui.net.NativeActionClient.UploadResult(true,
                    new ha.chi.neo.ui.model.ComposerModels.AttachmentItem("uploads/b" + i + ".txt", "b" + i + ".txt", "file", 64L * i, false), "");
            };
            MainBridgeShareHelper helper = new MainBridgeShareHelper(Runnable::run, () -> true, sink, uploader);
            Thread worker = helper.acceptSharedUris(java.util.Arrays.asList(null, null, null), "batch note");
            check(worker != null, "batch share launches worker thread");
            worker.join(5000);
            check(!worker.isAlive(), "batch share worker completed");
            check(plusCalls.get() == 1 && minusCalls.get() == 1 && inflight.get() == 0,
                "partial batch adjusts uploading +1/-1 once returning to 0");
            check(events.indexOf("up:1:owner-batch-1") >= 0
                    && events.indexOf("up:1:owner-batch-1") < events.indexOf("upload:1"),
                "adjustUploading(+1) ran synchronously before worker upload started");
            check(attachCalls.get() == 1 && attached.size() == 2
                    && "uploads/b1.txt".equals(attached.get(0).path())
                    && "uploads/b3.txt".equals(attached.get(1).path()),
                "only 2 successful URIs attached while failed URI #2 excluded");
        }

        // 2. 3-URI batch all-fail: uploading count returns to 0 and attachItems called 0 times
        {
            java.util.concurrent.atomic.AtomicInteger inflight = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.atomic.AtomicInteger minusCalls = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.atomic.AtomicInteger attachCalls = new java.util.concurrent.atomic.AtomicInteger(0);
            MainBridgeShareHelper.ShareSink sink = new MainBridgeShareHelper.ShareSink() {
                @Override public String captureOwner() { return "owner-fail-all"; }
                @Override public void insertDraft(String ownerToken, String text) {}
                @Override public void adjustUploading(String ownerToken, int delta) {
                    inflight.addAndGet(delta);
                    if (delta < 0) minusCalls.incrementAndGet();
                }
                @Override public void attachItems(String ownerToken, java.util.List<NativeHostBridge.UploadedGatewayFile> items) {
                    attachCalls.incrementAndGet();
                }
            };
            MainBridgeShareHelper helper = new MainBridgeShareHelper(Runnable::run, () -> true, sink,
                uri -> new ha.chi.neo.ui.net.NativeActionClient.UploadResult(false, null, "io error"));
            Thread worker = helper.acceptSharedUris(java.util.Arrays.asList(null, null, null), null);
            worker.join(5000);
            check(minusCalls.get() == 1 && inflight.get() == 0 && attachCalls.get() == 0,
                "all-fail 3-URI batch cleans up uploading count and never calls attachItems");
        }

        // 3. Stale spool cleanup (.part / .part.jpg) removes stale failed artifacts while preserving fresh/unrelated files
        Path spoolTmp = Files.createTempDirectory("hachineo-spool-clean-");
        try {
            File stalePart = spoolTmp.resolve("failed-1.part").toFile();
            File staleJpg = spoolTmp.resolve("failed-2.part.jpg").toFile();
            File freshPart = spoolTmp.resolve("active.part").toFile();
            File otherFile = spoolTmp.resolve("keep.txt").toFile();
            Files.writeString(stalePart.toPath(), "partial");
            Files.writeString(staleJpg.toPath(), "partial-jpg");
            Files.writeString(freshPart.toPath(), "active");
            Files.writeString(otherFile.toPath(), "keep");
            long threeHoursAgo = System.currentTimeMillis() - (3L * 3600L * 1000L);
            check(stalePart.setLastModified(threeHoursAgo)
                    && staleJpg.setLastModified(threeHoursAgo)
                    && otherFile.setLastModified(threeHoursAgo),
                "set mtime for stale spool test files");

            HostUpload.cleanStaleUploadParts(spoolTmp.toFile());
            check(!stalePart.exists() && !staleJpg.exists(), "stale .part and .part.jpg cleaned up");
            check(freshPart.exists() && otherFile.exists(), "fresh .part and non-part files preserved");
        } finally {
            deleteTree(spoolTmp);
        }

        // 4. Null/empty URI stream rejected cleanly and own-authority private content URI blocked
        boolean rejectedEmpty = false;
        try {
            NativeHostBridge.uploadContentStreamViaGateway(null, null, "x.txt");
        } catch (IOException expected) {
            rejectedEmpty = true;
        }
        check(rejectedEmpty, "uploadContentStreamViaGateway rejects null ctx/uri with IOException");
        check(MainActivity.isOwnAuthority("ha.chi.neo.share", "ha.chi.neo.share", "ha.chi.neo"),
            "own share provider authority blocked from re-import");
        check(!MainActivity.isOwnAuthority("com.android.providers.downloads.documents",
                "com.android.providers.downloads.documents", "ha.chi.neo"),
            "external provider authority allowed");
    }

    private static String sha256Hex(byte[] data) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        return HostUpload.hexBytes(md.digest(data));
    }

    private static String decodeQueryName(String rawQuery) throws IOException {
        if (rawQuery == null) return "";
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && "name".equals(pair.substring(0, eq))) {
                return java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
            }
        }
        return "";
    }

    private static void testHostUploadStreamEndToEnd() throws Exception {
        Path spoolTmp = Files.createTempDirectory("hachineo-host-upload-");
        java.util.concurrent.atomic.AtomicInteger mode = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicReference<String> lastName = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> lastSha = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> lastCt = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicLong lastContentLen = new java.util.concurrent.atomic.AtomicLong(-1L);
        java.util.concurrent.atomic.AtomicReference<byte[]> lastBody = new java.util.concurrent.atomic.AtomicReference<>(new byte[0]);

        com.sun.net.httpserver.HttpServer srv = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/api/upload", ex -> {
            int n = hits.incrementAndGet();
            lastName.set(decodeQueryName(ex.getRequestURI().getRawQuery()));
            lastSha.set(ex.getRequestHeaders().getFirst("X-CC-Body"));
            lastCt.set(ex.getRequestHeaders().getFirst("Content-Type"));
            String cl = ex.getRequestHeaders().getFirst("Content-Length");
            lastContentLen.set(cl == null ? -1L : Long.parseLong(cl));
            byte[] body;
            try (java.io.InputStream is = ex.getRequestBody()) {
                body = is.readAllBytes();
            }
            lastBody.set(body);
            int m = mode.get();
            if (m == 1 && n == 1) {
                byte[] err = "{\"error\":\"stale_token\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(401, err.length);
                try (java.io.OutputStream os = ex.getResponseBody()) { os.write(err); }
                return;
            }
            if (m == 2) {
                byte[] err = "{\"message\":\"still_forbidden\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(403, err.length);
                try (java.io.OutputStream os = ex.getResponseBody()) { os.write(err); }
                return;
            }
            if (m == 3) {
                byte[] err = "{\"error\":\"too large\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(413, err.length);
                try (java.io.OutputStream os = ex.getResponseBody()) { os.write(err); }
                return;
            }
            if (m == 4) {
                byte[] err = "{\"message\":\"server_fail\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(500, err.length);
                try (java.io.OutputStream os = ex.getResponseBody()) { os.write(err); }
                return;
            }
            if (m == 5) {
                byte[] huge = new byte[HostUpload.MAX_UPLOAD_RESPONSE_BYTES + 128];
                java.util.Arrays.fill(huge, (byte) 'a');
                ex.sendResponseHeaders(200, huge.length);
                try (java.io.OutputStream os = ex.getResponseBody()) { os.write(huge); }
                return;
            }
            if (m == 6) {
                byte[] bad = "{\"ok\":true,\"name\":\"no-path.txt\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, bad.length);
                try (java.io.OutputStream os = ex.getResponseBody()) { os.write(bad); }
                return;
            }
            if (m == 7) {
                byte[] bad = "not-json".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, bad.length);
                try (java.io.OutputStream os = ex.getResponseBody()) { os.write(bad); }
                return;
            }
            String resp = "{\"ok\":true,\"path\":\"uploads/2026-" + lastName.get().replace("\"", "")
                + "\",\"name\":\"" + lastName.get().replace("\"", "")
                + "\",\"kind\":\"image\",\"size\":" + body.length + "}";
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            try (java.io.OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        srv.start();
        int port = srv.getAddress().getPort();
        HostUpload.ConnectionOpener opener = (method, pathAndQuery, shaHex) -> {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                new java.net.URL("http://127.0.0.1:" + port + pathAndQuery).openConnection(java.net.Proxy.NO_PROXY);
            c.setRequestMethod(method);
            c.setRequestProperty("X-CC-Body", shaHex);
            return c;
        };

        try {
            File spoolDir = spoolTmp.toFile();

            // 1. Chinese filename + exact bytes + SHA-256 + cleanup
            byte[] payload = "你好，HachiNeo 上传测试内容！".getBytes(StandardCharsets.UTF_8);
            String expectedSha = sha256Hex(payload);
            mode.set(0);
            hits.set(0);
            HostUpload.Result r1 = HostUpload.uploadStream(
                spoolDir, "方案设计 (终稿) +1.png", payload.length,
                HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                () -> new java.io.ByteArrayInputStream(payload),
                null, opener, null);
            check("方案设计 (终稿) +1.png".equals(lastName.get()), "Chinese displayName encoded and decoded accurately");
            check(expectedSha.equals(lastSha.get()), "Pass 1 SHA-256 matches uploaded bytes");
            check("application/octet-stream".equals(lastCt.get()), "Content-Type is application/octet-stream");
            check(lastContentLen.get() == payload.length, "fixed Content-Length matches payload size");
            check(java.util.Arrays.equals(payload, lastBody.get()), "uploaded bytes match source stream");
            check("uploads/2026-方案设计 (终稿) +1.png".equals(r1.path())
                    && "方案设计 (终稿) +1.png".equals(r1.name())
                    && "image".equals(r1.kind())
                    && r1.size() == payload.length,
                "HostUpload.Result preserves path/name/kind/size");
            check(spoolDir.listFiles() != null && spoolDir.listFiles().length == 0,
                "spool directory has zero leftover files after successful upload");

            // 2. Transcoded image changes length, SHA-256, and displayName; both .part and transcoded file cleaned up
            byte[] rawHeic = new byte[512];
            java.util.Arrays.fill(rawHeic, (byte) 0x42);
            byte[] jpgBytes = new byte[123];
            java.util.Arrays.fill(jpgBytes, (byte) 0x7f);
            String jpgSha = sha256Hex(jpgBytes);
            java.util.concurrent.atomic.AtomicReference<File> createdJpg = new java.util.concurrent.atomic.AtomicReference<>();
            HostUpload.Transcoder fakeTranscoder = (part, name, total) -> {
                check(total == rawHeic.length, "transcoder receives exact Pass 1 totalBytes");
                File jpg = new File(part.getParentFile(), part.getName() + ".jpg.part");
                Files.write(jpg.toPath(), jpgBytes);
                createdJpg.set(jpg);
                return new ImageTranscode.PreparedUpload(jpg, "相册照片.jpg", jpgSha, jpgBytes.length);
            };
            mode.set(0);
            hits.set(0);
            HostUpload.Result r2 = HostUpload.uploadStream(
                spoolDir, "相册照片.heic", rawHeic.length,
                HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                () -> new java.io.ByteArrayInputStream(rawHeic),
                fakeTranscoder, opener, null);
            check("相册照片.jpg".equals(lastName.get()), "transcoded displayName replaces extension with .jpg");
            check(lastContentLen.get() == jpgBytes.length, "transcoded Content-Length uses JPEG length (123 != 512)");
            check(jpgSha.equals(lastSha.get()), "transcoded upload uses JPEG SHA-256");
            check(java.util.Arrays.equals(jpgBytes, lastBody.get()), "transcoded upload sends JPEG bytes");
            check(r2.size() == jpgBytes.length, "result size reflects transcoded JPEG size");
            check(createdJpg.get() != null && !createdJpg.get().exists(), "transcoded temp file deleted in finally");
            check(spoolDir.listFiles() != null && spoolDir.listFiles().length == 0,
                "both .part and transcoded temp files cleaned after upload");

            // 2b. Transcoded temp file ALSO cleaned on HTTP 500 failure
            mode.set(4);
            hits.set(0);
            createdJpg.set(null);
            boolean saw500 = false;
            try {
                HostUpload.uploadStream(
                    spoolDir, "相册照片.heic", rawHeic.length,
                    HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                    () -> new java.io.ByteArrayInputStream(rawHeic),
                    fakeTranscoder, opener, null);
            } catch (HostUpload.HttpStatusException hse) {
                saw500 = hse.statusCode == 500 && "server_fail".equals(hse.getMessage());
            }
            check(saw500, "HTTP 500 throws HttpStatusException with extracted JSON message");
            check(createdJpg.get() != null && !createdJpg.get().exists()
                    && spoolDir.listFiles() != null && spoolDir.listFiles().length == 0,
                "both temp files cleaned even when HTTP upload fails with 500");

            // 2c. Transcoder returning null falls back to original spooled bytes & name
            mode.set(0);
            hits.set(0);
            HostUpload.Result rFallback = HostUpload.uploadStream(
                spoolDir, "原始图.heic", rawHeic.length,
                HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                () -> new java.io.ByteArrayInputStream(rawHeic),
                (part, name, total) -> null, opener, null);
            check("原始图.heic".equals(lastName.get()) && lastContentLen.get() == rawHeic.length && rFallback.size() == rawHeic.length,
                "transcoder returning null falls back to original file and length");

            // 3. 401 auth refresh retry succeeds once
            mode.set(1);
            hits.set(0);
            java.util.concurrent.atomic.AtomicInteger refreshes = new java.util.concurrent.atomic.AtomicInteger(0);
            HostUpload.Result r401 = HostUpload.uploadStream(
                spoolDir, "auth-retry.txt", payload.length,
                HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                () -> new java.io.ByteArrayInputStream(payload),
                null, opener, () -> { refreshes.incrementAndGet(); return true; });
            check(hits.get() == 2 && refreshes.get() == 1 && r401.size() == payload.length,
                "401 triggers single auth refresh and retries successfully");

            // 3b. 401 when refresh returns false does NOT retry
            mode.set(1);
            hits.set(0);
            refreshes.set(0);
            boolean saw401NoRetry = false;
            try {
                HostUpload.uploadStream(
                    spoolDir, "auth-deny.txt", payload.length,
                    HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                    () -> new java.io.ByteArrayInputStream(payload),
                    null, opener, () -> { refreshes.incrementAndGet(); return false; });
            } catch (HostUpload.HttpStatusException hse) {
                saw401NoRetry = hse.statusCode == 401
                    && ("stale_token".equals(hse.getMessage()) || "HTTP 401".equals(hse.getMessage()));
            }
            check(saw401NoRetry && hits.get() == 1 && refreshes.get() == 1,
                "401 with refresh returning false throws 401 without second HTTP request");
            check("stale_token".equals(HostUpload.extractUploadError(
                    new java.io.ByteArrayInputStream("{\"error\":\"stale_token\"}".getBytes(StandardCharsets.UTF_8)), 401))
                && "auth_msg".equals(HostUpload.extractUploadError(
                    new java.io.ByteArrayInputStream("{\"message\":\"auth_msg\",\"error\":\"ignored\"}".getBytes(StandardCharsets.UTF_8)), 401))
                && "HTTP 401".equals(HostUpload.extractUploadError(null, 401))
                && "HTTP 502".equals(HostUpload.extractUploadError(
                    new java.io.ByteArrayInputStream("plain html".getBytes(StandardCharsets.UTF_8)), 502)),
                "extractUploadError prefers message, falls back to error, then HTTP status code");

            // 3c. Persistent 403 retries at most once then throws 403
            mode.set(2);
            hits.set(0);
            refreshes.set(0);
            boolean saw403 = false;
            try {
                HostUpload.uploadStream(
                    spoolDir, "auth-403.txt", payload.length,
                    HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                    () -> new java.io.ByteArrayInputStream(payload),
                    null, opener, () -> { refreshes.incrementAndGet(); return true; });
            } catch (HostUpload.HttpStatusException hse) {
                saw403 = hse.statusCode == 403 && "still_forbidden".equals(hse.getMessage());
            }
            check(saw403 && hits.get() == 2 && refreshes.get() == 1,
                "persistent 403 retries at most once and throws HttpStatusException(403)");

            // 3d. Non-auth error (413) never triggers auth refresh
            mode.set(3);
            hits.set(0);
            refreshes.set(0);
            boolean saw413 = false;
            try {
                HostUpload.uploadStream(
                    spoolDir, "big.bin", payload.length,
                    HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                    () -> new java.io.ByteArrayInputStream(payload),
                    null, opener, () -> { refreshes.incrementAndGet(); return true; });
            } catch (HostUpload.HttpStatusException hse) {
                saw413 = hse.statusCode == 413 && "too large".equals(hse.getMessage());
            }
            check(saw413 && hits.get() == 1 && refreshes.get() == 0,
                "413 does not invoke auth refresh and extracts error field");

            // 4. Empty 0-byte file succeeds with empty SHA-256 and Content-Length 0
            mode.set(0);
            hits.set(0);
            HostUpload.Result rEmpty = HostUpload.uploadStream(
                spoolDir, "empty.txt", 0L,
                HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                () -> new java.io.ByteArrayInputStream(new byte[0]),
                null, opener, null);
            check(lastContentLen.get() == 0L
                    && "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855".equals(lastSha.get())
                    && rEmpty.size() == 0L,
                "0-byte file uploads cleanly with empty SHA-256 and Content-Length 0");

            // 5. Stream cancellation via Thread.interrupt during Pass 1 spooling cleans up .part
            mode.set(0);
            boolean cancelledPass1 = false;
            try {
                HostUpload.uploadStream(
                    spoolDir, "cancel1.bin", -1L,
                    HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                    () -> new java.io.InputStream() {
                        int reads = 0;
                        @Override public int read() { return -1; }
                        @Override public int read(byte[] b, int off, int len) {
                            if (reads++ == 0) {
                                b[off] = 1;
                                Thread.currentThread().interrupt();
                                return 1;
                            }
                            return 1;
                        }
                    },
                    null, opener, null);
            } catch (IOException ioe) {
                cancelledPass1 = ioe.getMessage() != null && ioe.getMessage().contains("cancelled");
            } finally {
                Thread.interrupted(); // clear interrupt flag for subsequent assertions
            }
            check(cancelledPass1 && spoolDir.listFiles() != null && spoolDir.listFiles().length == 0,
                "interrupt during Pass 1 cancels upload and cleans up .part");

            // 5b. Stream cancellation before Pass 2 cleans up both .part and transcoded file
            boolean cancelledPass2 = false;
            createdJpg.set(null);
            try {
                HostUpload.uploadStream(
                    spoolDir, "cancel2.heic", rawHeic.length,
                    HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                    () -> new java.io.ByteArrayInputStream(rawHeic),
                    (part, name, total) -> {
                        ImageTranscode.PreparedUpload p = fakeTranscoder.maybeTranscode(part, name, total);
                        Thread.currentThread().interrupt();
                        return p;
                    },
                    opener, null);
            } catch (IOException ioe) {
                cancelledPass2 = ioe.getMessage() != null && ioe.getMessage().contains("cancelled");
            } finally {
                Thread.interrupted();
            }
            check(cancelledPass2 && createdJpg.get() != null && !createdJpg.get().exists()
                    && spoolDir.listFiles() != null && spoolDir.listFiles().length == 0,
                "interrupt before Pass 2 cancels upload and cleans up both temp files");

            // 6. Oversize stream (> maxUploadBytes) rejected and .part cleaned
            boolean sawOversize = false;
            try {
                HostUpload.uploadStream(
                    spoolDir, "huge.bin", -1L, 64L, 0L,
                    () -> new java.io.ByteArrayInputStream(new byte[128]),
                    null, opener, null);
            } catch (IOException ioe) {
                sawOversize = ioe.getMessage() != null && ioe.getMessage().contains("4 GB");
            }
            check(sawOversize && spoolDir.listFiles() != null && spoolDir.listFiles().length == 0,
                "stream exceeding maxUploadBytes rejected cleanly without leaving .part");

            // 7. Source truncated / changed between Pass 1 and Pass 2
            File fixedFile = spoolTmp.resolve("fixed-src.bin").toFile();
            Files.write(fixedFile.toPath(), new byte[20]);
            try {
                mode.set(0);
                boolean sawTrunc = false;
                try {
                    HostUpload.uploadPreparedFileOnce(fixedFile, "trunc.bin", expectedSha, 30L, opener);
                } catch (IOException ioe) {
                    sawTrunc = ioe.getMessage() != null && ioe.getMessage().contains("truncated");
                }
                check(sawTrunc, "truncated source file detected during Pass 2");

                boolean sawChanged = false;
                try {
                    HostUpload.uploadPreparedFileOnce(fixedFile, "grown.bin", expectedSha, 10L, opener);
                } catch (IOException ioe) {
                    sawChanged = ioe.getMessage() != null && ioe.getMessage().contains("changed");
                }
                check(sawChanged, "grown source file detected during Pass 2");
            } finally {
                Files.deleteIfExists(fixedFile.toPath());
            }

            // 8. Oversized response / missing path / malformed JSON rejected
            mode.set(5);
            boolean sawHugeResp = false;
            try {
                HostUpload.uploadStream(spoolDir, "r5.txt", payload.length, HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                    () -> new java.io.ByteArrayInputStream(payload), null, opener, null);
            } catch (IOException ioe) { sawHugeResp = true; }
            check(sawHugeResp, "upload response exceeding MAX_UPLOAD_RESPONSE_BYTES rejected");

            mode.set(6);
            boolean sawNoPath = false;
            try {
                HostUpload.uploadStream(spoolDir, "r6.txt", payload.length, HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                    () -> new java.io.ByteArrayInputStream(payload), null, opener, null);
            } catch (IOException ioe) { sawNoPath = true; }
            check(sawNoPath, "upload response missing path rejected");

            mode.set(7);
            boolean sawBadJson = false;
            try {
                HostUpload.uploadStream(spoolDir, "r7.txt", payload.length, HostUpload.MAX_STREAM_UPLOAD_BYTES, 0L,
                    () -> new java.io.ByteArrayInputStream(payload), null, opener, null);
            } catch (IOException ioe) { sawBadJson = true; }
            check(sawBadJson, "non-JSON upload response rejected");

            // 6b. Insufficient disk space rejected before creating temp .part
            boolean sawNoSpace = false;
            try {
                HostUpload.uploadStream(
                    spoolDir, "nospace.bin", 1024L, HostUpload.MAX_STREAM_UPLOAD_BYTES, Long.MAX_VALUE / 2,
                    () -> new java.io.ByteArrayInputStream(new byte[1024]),
                    null, opener, null);
            } catch (IOException ioe) {
                sawNoSpace = ioe.getMessage() != null && ioe.getMessage().contains("空间");
            }
            check(sawNoSpace && spoolDir.listFiles() != null && spoolDir.listFiles().length == 0,
                "insufficient disk space rejected without creating .part");

            // 9. One-way dependency hygiene & preserved public facade/client signatures
            String hostUploadSrc = readRepoFile("android/java/ha/chi/neo/HostUpload.java");
            check(!hostUploadSrc.contains("NativeHostBridge."),
                "HostUpload has zero reverse calls back to NativeHostBridge");
            String bridgeSrc = readRepoFile("android/java/ha/chi/neo/NativeHostBridge.java");
            check(bridgeSrc.contains("HostUpload.uploadContentUri("),
                "NativeHostBridge delegates URI stream upload to HostUpload");
            check(ha.chi.neo.ui.net.NativeActionClient.class.getMethod(
                    "uploadUriStream", android.content.Context.class, android.net.Uri.class) != null
                && ha.chi.neo.ui.net.NativeActionClient.class.getMethod(
                    "uploadUriStream", android.content.Context.class, android.net.Uri.class, String.class) != null
                && ha.chi.neo.ui.net.NativeActionClient.class.getMethod(
                    "uploadAttachment", android.content.Context.class, String.class, byte[].class, String.class) != null,
                "NativeActionClient upload public signatures preserved");
            NativeHostBridge.GatewayHttpException ghe = new NativeHostBridge.GatewayHttpException(401, "unauth");
            check(ghe.statusCode == 401 && "unauth".equals(ghe.getMessage()),
                "NativeHostBridge.GatewayHttpException preserves statusCode and message");
        } finally {
            srv.stop(0);
            deleteTree(spoolTmp);
        }
    }

    private static void testSourceContracts() throws Exception {
        String shareSrc = readRepoFile("android/java/ha/chi/neo/Share.java");
        check(shareSrc.contains("send.setClipData(android.content.ClipData.newRawUri(")
            && shareSrc.contains("Intent.EXTRA_SUBJECT")
            && shareSrc.contains("Intent.createChooser(send, f.getName()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)"),
            "Share.send sets ClipData, EXTRA_SUBJECT and chooser FLAG_GRANT_READ_URI_PERMISSION");
        check(shareSrc.contains("guard(c, f, true);") && shareSrc.contains("static void guard(Context c, File f) throws IOException { guard(c, f, false); }"),
            "Share.guard defaults allowBrain=false while shareable passes allowBrain=true");

        String privSrc = readRepoFile("android/java/ha/chi/neo/Priv.java");
        check(privSrc.contains("Share.guard(ctx, f);"), "Priv apk_install keeps allowBrain=false Share.guard(ctx, f)");

        String routeSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativePathRouteHelper.java");
        check(routeSrc.contains("NativeHostBridge.prepareLocalShareFile(")
            && routeSrc.contains("NativeHostBridge.sendSharedFile(")
            && routeSrc.contains("NativeHostBridge.sanitizeShareFileName(")
            && routeSrc.contains("NativeHostBridge.createShareStagingSubdir(")
            && routeSrc.contains("NativeHostBridge.deleteShareStagingNoFollow(")
            && !routeSrc.contains("deleteRecursivelyQuiet")
            && !routeSrc.contains("replaceAll(\"[^A-Za-z0-9._-]\", \"_\")"),
            "R3-H04: NativePathRouteHelper uses unified no-follow Share staging without recursive symlink delete");
        check(shareSrc.contains("ShareCleanupHelper.ensureRealLogShareDir("),
            "R3-H04: Share.bundleLogs uses ShareCleanupHelper.ensureRealLogShareDir");

        String drawerSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeDrawerController.java");
        check(drawerSrc.contains("NativePathRouteHelper.shareFile(act, r.file(), \"application/zip\")"),
            "NativeDrawerController performExport delegates to unified QQ-safe shareFile");

        String lbSrc = readRepoFile("android/java/ha/chi/neo/ui/chat/core/ChatLightboxDialog.java");
        check(!lbSrc.contains("MediaStore.Images.Media")
            && !lbSrc.contains("NativeHostBridge")
            && lbSrc.contains("interface ShareDelegate")
            && lbSrc.contains("share.prepareLocalShareFile(")
            && lbSrc.contains("share.sanitizeShareFileName(")
            && lbSrc.contains("share.sendSharedFile("),
            "ChatLightboxDialog isolates NativeHostBridge via ShareDelegate without MediaStore duplication");
        check(routeSrc.contains("ChatLightboxDialog.ShareDelegate LIGHTBOX_SHARE")
            && routeSrc.contains("NativeHostBridge.prepareLocalShareFile(appCtx, localFile)")
            && routeSrc.contains("NativeHostBridge.sanitizeShareFileName(rawName)")
            && routeSrc.contains("NativeHostBridge.sendSharedFile(uiCtx, staged, mime)"),
            "NativePathRouteHelper.LIGHTBOX_SHARE wires ChatLightboxDialog.ShareDelegate to unified NativeHostBridge Share pipeline");
        for (String caller : new String[] {
            "android/java/ha/chi/neo/ui/shell/NativeChatView.java",
            "android/java/ha/chi/neo/ui/shell/NativeWorkspaceActions.java",
            "android/java/ha/chi/neo/ui/shell/ChatLivenessSync.java",
            "android/java/ha/chi/neo/ui/shell/NativeWorkspaceTools.java",
            "android/java/ha/chi/neo/ui/shell/NativePathRouteHelper.java"
        }) {
            String callerSrc = readRepoFile(caller);
            check(callerSrc.contains("ChatLightboxDialog.show(") && callerSrc.contains("LIGHTBOX_SHARE"),
                caller + " passes LIGHTBOX_SHARE into ChatLightboxDialog.show");
        }

        String docSrc = readRepoFile("android/java/ha/chi/neo/ui/web/DocumentToolPanel.java");
        check(docSrc.contains("iconAction(\"ic_share\""), "DocumentToolPanel exposes share button");

        String browserSrc = readRepoFile("android/java/ha/chi/neo/ui/web/BrowserToolPanel.java");
        check(browserSrc.contains("iconAction(\"ic_share\""), "BrowserToolPanel exposes share button for local HTML");

        String pdfSrc = readRepoFile("android/java/ha/chi/neo/ui/web/PdfToolboxPanel.java");
        check(pdfSrc.contains("NativeTheme.t(\"分享\")") && pdfSrc.contains("shareOutput.accept(path)"),
            "PdfToolboxPanel exposes share button per output file");

        String toolsSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeWorkspaceTools.java");
        check(toolsSrc.contains("NativePathRouteHelper.shareFile(act, file.path(), \"text/html\")")
            && toolsSrc.contains("NativePathRouteHelper.shareFile(act, file.path(), \"\")")
            && toolsSrc.contains("NativePathRouteHelper.shareFile(act, target, \"\")"),
            "NativeWorkspaceTools wires share callbacks into Browser, Document, and PdfToolbox panels");

        String filesPaneSrc = readRepoFile("android/java/ha/chi/neo/ui/files/WorkspaceFilesPane.java");
        String filesChromeSrc = readRepoFile("android/java/ha/chi/neo/ui/files/WorkspaceFilesChromeHelper.java");
        String filesCtrlSrc = readRepoFile("android/java/ha/chi/neo/ui/files/WorkspaceFilesController.java");
        check(filesPaneSrc.contains("shareBtn = tab(\"分享\", actions::shareCurrentFile)")
            && filesChromeSrc.contains("prevShareBtn")
            && filesChromeSrc.contains("ThemeIcons.applyTo(prevShareBtn, \"ic_share\"")
            && filesCtrlSrc.contains("shareCurrentFile()")
            && filesCtrlSrc.contains("shareSelected()"),
            "WorkspaceFiles inline preview and selection card expose direct share actions");

        String viewerSrc = readRepoFile("android/java/ha/chi/neo/ui/files/WorkspaceViewerPanel.java");
        check(viewerSrc.contains("callbacks.shareFile(")
            && toolsSrc.contains("NativePathRouteHelper.shareFile(act, p, mime == null ? \"\" : mime)"),
            "WorkspaceViewerPanel exposes native share action wired through NativeWorkspaceTools");

        String posterSrc = readRepoFile("android/java/ha/chi/neo/ui/pages/UsagePosterRenderer.java");
        check(posterSrc.contains("host.shareGatewayFile("),
            "UsagePosterRenderer shares usage poster card via gateway exports");

        // 双端联动凭据文件与日志脱敏回归
        check(Share.secret(new File("/home/u/ccapp-peer-bridge.json")), "ccapp-peer-bridge.json blocked by Share.secret");
        check(Share.secret(new File("/home/u/ccapp-peer-bridge.json.tmp")), "ccapp-peer-bridge.json.tmp blocked by Share.secret");
        check(Share.secret(new File("/home/u/.ccapp-peer-bridge.json.tmp-123")), ".ccapp-peer-bridge.json.tmp-123 blocked by Share.secret");
        check(Share.secret(new File("/home/u/.ccapp-peer-sessions.json.tmp-456")), ".ccapp-peer-sessions.json.tmp-456 blocked by Share.secret");
        check(Share.secret(new File("/home/u/ccapp-peer-sessions.json.bad")), "ccapp-peer-sessions.json.bad blocked by Share.secret");
        String scrubbed = Share.scrub("tok=hnp_0123456789abcdef ticket=hpt_abcdef0123456789 x-cc-peer-sig: deadbeef1234 X-CC-Peer-Ticket: secret99");
        check(!scrubbed.contains("hnp_0123456789abcdef")
                && !scrubbed.contains("hpt_abcdef0123456789")
                && !scrubbed.contains("deadbeef1234")
                && !scrubbed.contains("secret99"),
            "Share.scrub strips peer tokens, tickets, and mixed-case X-CC-Peer-* headers");
        java.util.List<String> resetKeys = java.util.Arrays.asList(FactoryReset.KEYS);
        check(resetKeys.contains("ccapp-peer-bridge.json") && resetKeys.contains("ccapp-peer-sessions.json"),
            "FactoryReset.KEYS includes ccapp-peer-bridge.json and ccapp-peer-sessions.json");
    }

    private static void testShareCleanupNoFollowSymlink() throws Exception {
        Path root = Files.createTempDirectory("hachineo-r2m07-share-clean-");
        try {
            Path home = root.resolve("home");
            Path victimDir = root.resolve("victim-outside");
            Files.createDirectories(home);
            Files.createDirectories(victimDir);
            Path victimMarker = victimDir.resolve("marker.txt");
            Files.writeString(victimMarker, "DO_NOT_DELETE", StandardCharsets.UTF_8);

            Path sharedDir = ShareCleanupHelper.ensureRealSubdir(home.toFile(), "exports", "shared");
            Path uniqueSub = ShareCleanupHelper.createUniqueSubdir(sharedDir);
            check(Files.isDirectory(uniqueSub, java.nio.file.LinkOption.NOFOLLOW_LINKS),
                "R2-M07: createUniqueSubdir creates real private subdir");

            Path expiredSub = sharedDir.resolve("expired-normal");
            Files.createDirectories(expiredSub);
            Files.writeString(expiredSub.resolve("old.png"), "old", StandardCharsets.UTF_8);
            Files.setLastModifiedTime(expiredSub,
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 48L * 3600L * 1000L));

            Path dirSym = sharedDir.resolve("sym-to-victim");
            boolean canSym = false;
            try {
                Files.createSymbolicLink(dirSym, victimDir);
                canSym = true;
            } catch (UnsupportedOperationException | IOException ignored) { /* 平台不支持软链跳过 */ }

            if (canSym) {
                ShareCleanupHelper.pruneExpiredChildrenNoFollow(sharedDir, System.currentTimeMillis() + 60_000L);
                check(!Files.exists(dirSym, java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "R2-M07: expired directory symlink itself removed");
                check(!Files.exists(expiredSub, java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "R2-M07: expired normal subdir removed");
                check(Files.isDirectory(victimDir) && Files.isRegularFile(victimMarker),
                    "R2-M07: pruneExpiredChildrenNoFollow MUST NOT follow directory symlink to delete external marker");

                Path directSym = root.resolve("direct-sym");
                Files.createSymbolicLink(directSym, victimDir);
                ShareCleanupHelper.deleteNoFollow(directSym, 2);
                check(!Files.exists(directSym, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(victimMarker),
                    "R2-M07: deleteNoFollow unlinks symlink itself without entering target directory");

                Path symHome = root.resolve("sym-home");
                Files.createDirectories(symHome);
                Files.createSymbolicLink(symHome.resolve("exports"), victimDir);
                boolean refused = false;
                try {
                    ShareCleanupHelper.ensureRealSubdir(symHome.toFile(), "exports", "shared");
                } catch (IOException expected) {
                    refused = true;
                }
                check(refused, "R2-M07: ensureRealSubdir refuses symlinked exports dir");

                // R3-H04: 覆盖 files/cache/share/{files,apk,media}（NativePathRouteHelper.stageShareFile）与日志分享目录（Share.bundleLogs）
                Path filesRoot = root.resolve("files-r3h04");
                Path shareFilesDir = filesRoot.resolve("cache/share/files");
                Files.createDirectories(shareFilesDir);
                Path stageSym = shareFilesDir.resolve("expired-stage-sym");
                Files.createSymbolicLink(stageSym, victimDir);
                Thread.sleep(15L);
                Path prepared = ShareCleanupHelper.prepareShareSubdir(filesRoot.toFile(), "files", 0L).toPath();
                check(Files.isDirectory(prepared, java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "R3-H04: prepareShareSubdir creates real unique staging subdir under cache/share/files");
                check(!Files.exists(stageSym, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(victimMarker),
                    "R3-H04: prepareShareSubdir prunes symlink itself without following into external victim dir");

                Path stageDelSym = filesRoot.resolve("del-target-sym");
                Files.createSymbolicLink(stageDelSym, victimDir);
                ShareCleanupHelper.deletePathNoFollow(stageDelSym.toFile());
                check(!Files.exists(stageDelSym, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(victimMarker),
                    "R3-H04: deletePathNoFollow removes symlink itself and preserves external victim marker");

                // cache/share/apk 本身为目录软链时 prepareShareSubdir 必须拒绝抛出 IOException
                Files.createSymbolicLink(filesRoot.resolve("cache/share/apk"), victimDir);
                boolean apkSymRefused = false;
                try {
                    ShareCleanupHelper.prepareShareSubdir(filesRoot.toFile(), "apk", 3600_000L);
                } catch (IOException expected) {
                    apkSymRefused = true;
                }
                check(apkSymRefused, "R3-H04: prepareShareSubdir refuses symlinked cache/share/apk dir");

                // Share.bundleLogs 使用的 ensureRealLogShareDir：清理过期日志 zip 软链不得影响外部文件
                Path logShareDir = filesRoot.resolve("cache/share");
                Path fakeLogSym = logShareDir.resolve("hachineo-logs-old.zip");
                Files.createSymbolicLink(fakeLogSym, victimMarker);
                Path logDirReal = ShareCleanupHelper.ensureRealLogShareDir(filesRoot.toFile(), System.currentTimeMillis() + 60_000L).toPath();
                check(Files.isDirectory(logDirReal, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && !Files.exists(fakeLogSym, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && Files.isRegularFile(victimMarker),
                    "R3-H04: ensureRealLogShareDir unlinks expired log zip symlink without touching target file");
            }
        } finally {
            deleteTree(root);
        }
    }
}
