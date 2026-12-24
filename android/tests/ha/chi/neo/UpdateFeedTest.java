package ha.chi.neo;

import ha.chi.neo.ui.model.MiniJson;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * UpdateFeed 契约与回归测试（纯 java.base + MiniJson，不依赖 jdk.httpserver 或 android.jar 桩）：
 *   1. ETag 条件缓存（200 → 304 复用，且不同 URL 严格隔离）；
 *   2. HTTP 403/429 限流时自动回落至签名静态清单；
 *   3. 静态清单验签失败、repo 不匹配或 404 时安全拒绝并保留友好限流提示；
 *   4. 区分限流 403/429 与普通 403，且错误/离线时绝不返回陈旧缓存；
 *   5. 仅默认 GitHub API 地址启用静态兜底，且 fetchListsRaw 正确传播限流标记与镜像回落；
 *   6. 真实 Ed25519.verify 算法拒绝伪造签名。
 */
public class UpdateFeedTest {
    private static final String TEST_REPO = "chenshi723/hachineo";
    private static int fail = 0;

    private static void check(String what, boolean ok) {
        if (!ok) fail++;
        System.out.println((ok ? "✓ " : "✗ ") + what);
    }

    private static void eq(String what, Object got, Object want) {
        boolean ok = got == null ? want == null : got.equals(want);
        if (!ok) fail++;
        System.out.println((ok ? "✓ " : "✗ ") + what + "（得到 " + got + "，期望 " + want + "）");
    }

    private static String firstTag(List<Object> items) {
        if (items == null || items.isEmpty()) return "";
        return MiniJson.str(MiniJson.asObj(items.get(0)), "tag_name", "");
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        if (!f.delete()) {
            System.err.println("warn: could not delete temp " + f);
        }
    }

    private static final class Resp {
        final int status;
        final Map<String, String> headers = new LinkedHashMap<>();
        final byte[] body;

        Resp(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }

        Resp header(String k, String v) {
            headers.put(k, v);
            return this;
        }
    }

    private interface RouteHandler {
        Resp handle(String path, Map<String, String> reqHeaders);
    }

    private static final class LoopbackHttpServer implements AutoCloseable {
        private final ServerSocket ss;
        private final RouteHandler handler;
        private volatile boolean closed;

        LoopbackHttpServer(RouteHandler handler) throws IOException {
            this.handler = handler;
            this.ss = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(this::acceptLoop, "update-feed-test-http");
            t.setDaemon(true);
            t.start();
        }

        int port() { return ss.getLocalPort(); }

        private void acceptLoop() {
            while (!closed) {
                try {
                    Socket sock = ss.accept();
                    Thread w = new Thread(() -> serve(sock), "update-feed-test-worker");
                    w.setDaemon(true);
                    w.start();
                } catch (IOException e) {
                    if (closed) return;
                }
            }
        }

        private void serve(Socket sock) {
            try (Socket s = sock) {
                s.setSoTimeout(5000);
                BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                String reqLine = br.readLine();
                if (reqLine == null || reqLine.isEmpty()) return;
                String[] parts = reqLine.split(" ");
                String path = parts.length >= 2 ? parts[1] : "/";
                Map<String, String> hdrs = new LinkedHashMap<>();
                for (String line; (line = br.readLine()) != null && !line.isEmpty(); ) {
                    int col = line.indexOf(':');
                    if (col > 0) hdrs.put(line.substring(0, col).trim().toLowerCase(Locale.ROOT), line.substring(col + 1).trim());
                }
                Resp r = handler.handle(path, hdrs);
                if (r == null) r = new Resp(404, "not found".getBytes(StandardCharsets.UTF_8));
                StringBuilder head = new StringBuilder();
                head.append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n");
                head.append("Connection: close\r\n");
                for (Map.Entry<String, String> e : r.headers.entrySet()) {
                    head.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
                if (r.status != 304) {
                    int len = r.body == null ? 0 : r.body.length;
                    head.append("Content-Length: ").append(len).append("\r\n");
                }
                head.append("\r\n");
                OutputStream out = s.getOutputStream();
                out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
                if (r.status != 304 && r.body != null && r.body.length > 0) out.write(r.body);
                out.flush();
            } catch (IOException ignored) {
                // 单测客户端主动关闭连接时无需报错
            }
        }

        private static String reason(int code) {
            return switch (code) {
                case 200 -> "OK";
                case 304 -> "Not Modified";
                case 403 -> "Forbidden";
                case 404 -> "Not Found";
                case 429 -> "Too Many Requests";
                default -> "Error";
            };
        }

        @Override
        public void close() throws IOException {
            closed = true;
            ss.close();
        }
    }

    public static void main(String[] args) throws Exception {
        File tmpDir = Files.createTempDirectory("update-feed-test").toFile();
        AtomicInteger etagCalls = new AtomicInteger();
        AtomicReference<String> seenAccept = new AtomicReference<>("");
        AtomicReference<String> seenUa = new AtomicReference<>("");
        AtomicReference<String> seenIfNoneMatch = new AtomicReference<>("");
        AtomicReference<String> otherInm = new AtomicReference<>("");
        AtomicInteger staleCalls = new AtomicInteger();
        long nowSec = 1_800_000_000L;

        byte[] validStaticBody = ("{\"v\":1,\"repo\":\"" + TEST_REPO + "\",\"releases\":[{\"tag_name\":\"v0.3.6\",\"draft\":false,\"assets\":[]}]}\n")
            .getBytes(StandardCharsets.UTF_8);
        byte[] wrongRepoBody = "{\"v\":1,\"repo\":\"evil/other\",\"releases\":[{\"tag_name\":\"v9.9.9\",\"draft\":false,\"assets\":[]}]}\n"
            .getBytes(StandardCharsets.UTF_8);

        try (LoopbackHttpServer srv = new LoopbackHttpServer((path, hdrs) -> {
            switch (path) {
                case "/etag" -> {
                    int n = etagCalls.incrementAndGet();
                    seenAccept.set(hdrs.getOrDefault("accept", ""));
                    seenUa.set(hdrs.getOrDefault("user-agent", ""));
                    String inm = hdrs.getOrDefault("if-none-match", "");
                    seenIfNoneMatch.set(inm);
                    if (n == 1) {
                        return new Resp(200, "[{\"tag_name\":\"v0.3.4\",\"draft\":false,\"assets\":[]}]".getBytes(StandardCharsets.UTF_8))
                            .header("ETag", "\"etag-v1\"");
                    }
                    if ("\"etag-v1\"".equals(inm)) return new Resp(304, null);
                    return new Resp(500, "unexpected".getBytes(StandardCharsets.UTF_8));
                }
                case "/etag-other" -> {
                    otherInm.set(hdrs.getOrDefault("if-none-match", ""));
                    return new Resp(200, "[{\"tag_name\":\"v0.3.5\",\"draft\":false,\"assets\":[]}]".getBytes(StandardCharsets.UTF_8))
                        .header("ETag", "\"etag-other\"");
                }
                case "/rl403" -> {
                    return new Resp(403, "{\"message\":\"API rate limit exceeded\"}".getBytes(StandardCharsets.UTF_8))
                        .header("X-RateLimit-Remaining", "0")
                        .header("X-RateLimit-Reset", String.valueOf(nowSec + 305));
                }
                case "/rl429" -> {
                    return new Resp(429, "too many requests".getBytes(StandardCharsets.UTF_8))
                        .header("Retry-After", "120");
                }
                case "/plain403" -> {
                    return new Resp(403, "Forbidden by corporate proxy".getBytes(StandardCharsets.UTF_8));
                }
                case "/static-ok/releases.json" -> { return new Resp(200, validStaticBody); }
                case "/static-ok/releases.json.sig" -> { return new Resp(200, "GOOD_SIG\n".getBytes(StandardCharsets.UTF_8)); }
                case "/static-bad-sig/releases.json" -> { return new Resp(200, validStaticBody); }
                case "/static-bad-sig/releases.json.sig" -> { return new Resp(200, "BAD_SIG\n".getBytes(StandardCharsets.UTF_8)); }
                case "/static-wrong-repo/releases.json" -> { return new Resp(200, wrongRepoBody); }
                case "/static-wrong-repo/releases.json.sig" -> { return new Resp(200, "GOOD_SIG\n".getBytes(StandardCharsets.UTF_8)); }
                case "/static-404/releases.json" -> { return new Resp(404, "not found".getBytes(StandardCharsets.UTF_8)); }
                case "/stale-check" -> {
                    if (staleCalls.incrementAndGet() == 1) {
                        return new Resp(200, "[{\"tag_name\":\"v0.3.3\",\"draft\":false,\"assets\":[]}]".getBytes(StandardCharsets.UTF_8))
                            .header("ETag", "\"etag-stale\"");
                    }
                    return new Resp(500, "server error".getBytes(StandardCharsets.UTF_8));
                }
                case "/mirror/releases.json" -> {
                    return new Resp(200, "[{\"tag_name\":\"v0.3.7\",\"draft\":false,\"assets\":[]}]".getBytes(StandardCharsets.UTF_8));
                }
                default -> { return new Resp(404, "not found".getBytes(StandardCharsets.UTF_8)); }
            }
        })) {
            String base = "http://127.0.0.1:" + srv.port();
            UpdateFeed.SignatureVerifier fakeVerify = (body, sig) ->
                "GOOD_SIG".equals(sig) && (Arrays.equals(body, validStaticBody) || Arrays.equals(body, wrongRepoBody));

            // ── 用例 1：ETag 200 → 304 复用与 URL 隔离 ──
            File cache1 = new File(tmpDir, "c1");
            UpdateFeed.RawFetchResult r1 = UpdateFeed.fetchGitHubRaw(base + "/etag", null, TEST_REPO, cache1, 5000, fakeVerify, nowSec);
            check("首次 200 返回非空列表", r1.items != null && r1.items.size() == 1);
            eq("首次 200 版本标签正确", firstTag(r1.items), "v0.3.4");
            eq("请求携带 Accept 头", seenAccept.get(), "application/vnd.github+json");
            eq("请求携带 User-Agent 头", seenUa.get(), "HachiNeo");

            UpdateFeed.RawFetchResult r2 = UpdateFeed.fetchGitHubRaw(base + "/etag", null, TEST_REPO, cache1, 5000, fakeVerify, nowSec);
            eq("二次请求携带 If-None-Match", seenIfNoneMatch.get(), "\"etag-v1\"");
            check("HTTP 304 命中本地缓存返回完整列表", r2.items != null && !r2.fromStatic && r2.error == null);
            eq("HTTP 304 列表内容与首次一致", firstTag(r2.items), "v0.3.4");

            UpdateFeed.RawFetchResult rOther = UpdateFeed.fetchGitHubRaw(base + "/etag-other", null, TEST_REPO, cache1, 5000, fakeVerify, nowSec);
            eq("不同 URL 不复用旧 ETag", otherInm.get(), "");
            eq("不同 URL 返回新版本", firstTag(rOther.items), "v0.3.5");

            // ── 用例 2：403 限流回落至验签通过的静态清单 ──
            UpdateFeed.RawFetchResult rStaticOk = UpdateFeed.fetchGitHubRaw(
                base + "/rl403", base + "/static-ok/releases.json", TEST_REPO, new File(tmpDir, "c2"), 5000, fakeVerify, nowSec);
            check("403 限流时验签静态清单兜底成功", rStaticOk.items != null && rStaticOk.fromStatic && !rStaticOk.rateLimited && rStaticOk.error == null);
            eq("静态清单版本标签正确", firstTag(rStaticOk.items), "v0.3.6");

            // ── 用例 3：坏签名 / 错 repo / 404 均拒收静态清单并保留主限流提示 ──
            UpdateFeed.RawFetchResult rBadSig = UpdateFeed.fetchGitHubRaw(
                base + "/rl403", base + "/static-bad-sig/releases.json", TEST_REPO, new File(tmpDir, "c3"), 5000, fakeVerify, nowSec);
            check("坏签名静态清单必须拒绝并保留限流标记", rBadSig.items == null && rBadSig.rateLimited);
            check("限流提示包含换算后的剩余分钟（6 分钟）", rBadSig.error != null && rBadSig.error.contains("6") && rBadSig.error.contains("限流"));

            UpdateFeed.RawFetchResult rWrongRepo = UpdateFeed.fetchGitHubRaw(
                base + "/rl403", base + "/static-wrong-repo/releases.json", TEST_REPO, new File(tmpDir, "c4"), 5000, fakeVerify, nowSec);
            check("跨仓静态清单必须拒绝并保留限流标记", rWrongRepo.items == null && rWrongRepo.rateLimited);

            UpdateFeed.RawFetchResult r404 = UpdateFeed.fetchGitHubRaw(
                base + "/rl403", base + "/static-404/releases.json", TEST_REPO, new File(tmpDir, "c5"), 5000, fakeVerify, nowSec);
            check("静态清单 404 不掩盖主接口限流提示", r404.items == null && r404.rateLimited && r404.error != null && r404.error.contains("限流"));

            // ── 用例 4：429 与普通 403 区分 ──
            UpdateFeed.RawFetchResult r429 = UpdateFeed.fetchGitHubRaw(
                base + "/rl429", null, TEST_REPO, new File(tmpDir, "c6"), 5000, fakeVerify, nowSec);
            check("HTTP 429 + Retry-After: 120 判为限流并显示 2 分钟",
                r429.items == null && r429.rateLimited && r429.error != null && r429.error.contains("2") && r429.error.contains("限流"));

            UpdateFeed.RawFetchResult rPlain403 = UpdateFeed.fetchGitHubRaw(
                base + "/plain403", null, TEST_REPO, new File(tmpDir, "c7"), 5000, fakeVerify, nowSec);
            check("普通代理 403 不误判为限流",
                rPlain403.items == null && !rPlain403.rateLimited && rPlain403.error != null && rPlain403.error.startsWith("HTTP 403 "));

            // ── 用例 5：服务端 500 绝不返回陈旧磁盘缓存 ──
            File cacheStale = new File(tmpDir, "c-stale");
            UpdateFeed.RawFetchResult rWarm = UpdateFeed.fetchGitHubRaw(base + "/stale-check", null, TEST_REPO, cacheStale, 5000, fakeVerify, nowSec);
            check("预热缓存成功", rWarm.items != null);
            UpdateFeed.RawFetchResult rDown = UpdateFeed.fetchGitHubRaw(base + "/stale-check", null, TEST_REPO, cacheStale, 5000, fakeVerify, nowSec);
            check("服务端 500 时绝不静默返回陈旧磁盘缓存", rDown.items == null && !rDown.rateLimited);

            // ── 用例 6：默认源 vs 调试自定义源的兜底开关 ──
            eq("默认 GitHub API 启用静态清单兜底",
                UpdateFeed.staticFallbackFor(UpdateFeed.defaultApiUrl(TEST_REPO), TEST_REPO),
                UpdateFeed.defaultStaticUrl(TEST_REPO));
            eq("Codnexture 独立仓默认 GitHub API 启用静态清单兜底",
                UpdateFeed.staticFallbackFor(UpdateFeed.defaultApiUrl("chenshi723/codnexture"), "chenshi723/codnexture"),
                "https://raw.githubusercontent.com/chenshi723/codnexture/main/releases/releases.json");
            eq("调试自定义 update-feed 禁用静态清单兜底",
                UpdateFeed.staticFallbackFor("http://127.0.0.1:9999/mock", TEST_REPO),
                null);

            // ── 用例 7：真实 Ed25519.verify（使用 JDK java.util.Base64 解码公钥）拒绝伪造签名 ──
            byte[] pub32 = Base64.getDecoder().decode(Ed25519.INDEX_PUBKEY_B64);
            UpdateFeed.SignatureVerifier realJvmVerify = (body, sigB64) -> {
                try {
                    return Ed25519.verify(pub32, body, Base64.getDecoder().decode(sigB64.trim()));
                } catch (Exception e) {
                    return false;
                }
            };
            boolean realRejected = false;
            try {
                String zeroSig = Base64.getEncoder().encodeToString(new byte[64]);
                UpdateFeed.parseSignedStaticFeedRaw(validStaticBody, zeroSig, TEST_REPO, realJvmVerify);
            } catch (Exception expected) {
                realRejected = expected.getMessage() != null && expected.getMessage().contains("signature");
            }
            check("真实 Ed25519 验签拒绝全零伪造签名", realRejected);

            // ── 用例 8：fetchListsRaw 传播限流标记与镜像回落 ──
            String[] ghErr = new String[1];
            boolean[] ghRl = new boolean[1];
            UpdateFeed.RawFetchResult[] lists = UpdateFeed.fetchListsRaw(
                base + "/rl403", null, TEST_REPO, base + "/mirror/releases.json", null, new File(tmpDir, "c8"), ghErr, ghRl);
            check("fetchListsRaw 在主源限流时返回镜像列表并置 ghRateLimited=true",
                lists[0] == null && lists[1] != null && ghRl[0] && ghErr[0] != null && ghErr[0].contains("限流"));
            eq("fetchListsRaw 镜像列表版本正确", firstTag(lists[1].items), "v0.3.7");

            // ── 用例 9：无 Reset/Retry-After 头时的通用限流文案 ──
            String genericRl = UpdateFeed.formatRateLimitError(null, null, nowSec);
            check("无重置时间头时回落通用限流文案", genericRl.contains("稍后重试"));
        } finally {
            deleteTree(tmpDir);
        }

        if (fail > 0) {
            System.err.println("UpdateFeedTest FAILED: " + fail);
            System.exit(1);
        }
        System.out.println("UpdateFeedTest: all passed");
    }
}
