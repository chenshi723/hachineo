package ha.chi.neo;

import android.util.Log;
import ha.chi.neo.ui.model.MiniJson;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * GitHub Releases 列表拉取与限流兜底：
 *   1. ETag 条件缓存（If-None-Match → HTTP 304）：命中 304 不计入 GitHub 未登录 API 60 次/小时限流配额；
 *      磁盘缓存仅用于确认未变更的 304，绝不在断网或错误时静默返回陈旧数据（避免误报「已是最新」）。
 *   2. Ed25519 签名静态清单回落（raw.githubusercontent.com/<repo>/main/releases/releases.json + .sig）：
 *      主 API 遇限流或失败时自动尝试静态清单，强校验 Ed25519 签名与 repo 归属（防篡改与跨仓重放），
 *      raw.githubusercontent.com 不占用 api.github.com 限流配额。
 *   3. 403/429 限流精准识别与友好提示：提取 X-RateLimit-Reset / Retry-After 换算剩余分钟数。
 *   核心解析与缓存统一走纯 JVM 的 MiniJson，保证真机与主机 JVM 契约测试完全同构。
 */
final class UpdateFeed {
    private static final String TAG = "hachineo-upd";
    private static final int ERR_BODY_MAX = 16 << 10;
    private static final String CACHE_JSON = "update-feed.json";
    private static final String CACHE_META = "update-feed.meta";
    private static final String APP_TAG_RE = "v\\d+(\\.\\d+)*(?:-[0-9A-Za-z.+-]+)?";

    interface SignatureVerifier {
        boolean verify(byte[] body, String sigB64);
    }

    /** 纯 JVM 契约结果（不触碰 android.jar 中的 org.json.* 桩） */
    static final class RawFetchResult {
        final String rawJson;
        final List<Object> items;
        final boolean fromStatic;
        final String error;
        final boolean rateLimited;
        final String errorKind;

        RawFetchResult(String rawJson, List<Object> items, boolean fromStatic, String error, boolean rateLimited) {
            this(rawJson, items, fromStatic, error, rateLimited,
                rawJson != null ? "" : (rateLimited ? UpdateFreshness.ERR_RATE_LIMIT : UpdateFreshness.ERR_NETWORK));
        }

        RawFetchResult(String rawJson, List<Object> items, boolean fromStatic, String error, boolean rateLimited, String errorKind) {
            this.rawJson = rawJson;
            this.items = items;
            this.fromStatic = fromStatic;
            this.error = error;
            this.rateLimited = rateLimited;
            this.errorKind = errorKind == null ? "" : errorKind;
        }
    }

    /** 给 Updater.java 使用的 org.json.JSONArray 结果包装 */
    static final class FetchResult {
        final JSONArray list;
        final boolean fromStatic;
        final String error;
        final boolean rateLimited;
        final String errorKind;

        FetchResult(JSONArray list, boolean fromStatic, String error, boolean rateLimited) {
            this(list, fromStatic, error, rateLimited,
                list != null ? "" : (rateLimited ? UpdateFreshness.ERR_RATE_LIMIT : UpdateFreshness.ERR_NETWORK));
        }

        FetchResult(JSONArray list, boolean fromStatic, String error, boolean rateLimited, String errorKind) {
            this.list = list;
            this.fromStatic = fromStatic;
            this.error = error;
            this.rateLimited = rateLimited;
            this.errorKind = errorKind == null ? "" : errorKind;
        }
    }

    private static final class CachedFeed {
        final String etag;
        final byte[] body;
        final String jsonText;
        final List<Object> parsed;

        CachedFeed(String etag, byte[] body, String jsonText, List<Object> parsed) {
            this.etag = etag;
            this.body = body;
            this.jsonText = jsonText;
            this.parsed = parsed;
        }
    }

    private static final class RateLimitException extends IOException {
        RateLimitException(String msg) { super(msg); }
    }

    private static final class InvalidManifestException extends IOException {
        InvalidManifestException(String msg) { super(msg); }
        InvalidManifestException(String msg, Throwable cause) { super(msg, cause); }
    }

    private static final class HttpStatusException extends IOException {
        final int statusCode;
        HttpStatusException(int statusCode, String url) { super("HTTP " + statusCode + " " + url); this.statusCode = statusCode; }
    }

    private UpdateFeed() {}

    static String defaultApiUrl(String repo) {
        return "https://api.github.com/repos/" + repo + "/releases?per_page=30";
    }

    static String defaultStaticUrl(String repo) {
        return "https://raw.githubusercontent.com/" + repo + "/main/releases/releases.json";
    }

    /** 只有走默认 GitHub API 时才启用公开仓静态清单兜底；调试自定义 update-feed 时不越权回落 */
    static String staticFallbackFor(String apiUrl, String repo) {
        return defaultApiUrl(repo).equals(apiUrl) ? defaultStaticUrl(repo) : null;
    }

    static FetchResult fetchGitHub(String apiUrl, String staticUrl, String expectedRepo, File cacheDir, int timeoutMs) {
        RawFetchResult raw = fetchGitHubRaw(apiUrl, staticUrl, expectedRepo, cacheDir, timeoutMs, Ed25519::verifyIndex, System.currentTimeMillis() / 1000L);
        if (raw.rawJson == null) return new FetchResult(null, false, raw.error, raw.rateLimited, raw.errorKind);
        try {
            return new FetchResult(toJsonArray(raw), raw.fromStatic, null, false, "");
        } catch (Exception e) {
            return new FetchResult(null, false, e.getMessage() != null ? e.getMessage() : e.toString(), false, UpdateFreshness.ERR_INVALID_MANIFEST);
        }
    }

    static JSONArray[] fetchLists(
        String apiUrl,
        String staticUrl,
        String expectedRepo,
        String mirrorUrl,
        String dlUrl,
        File cacheDir,
        String[] ghErr,
        boolean[] ghRateLimited
    ) {
        RawFetchResult[] raw = fetchListsRaw(apiUrl, staticUrl, expectedRepo, mirrorUrl, dlUrl, cacheDir, ghErr, ghRateLimited);
        JSONArray gh = null;
        JSONArray mir = null;
        if (raw[0] != null && raw[0].rawJson != null) {
            try { gh = toJsonArray(raw[0]); }
            catch (Exception e) { ghErr[0] = String.valueOf(e.getMessage()); }
        }
        if (raw[1] != null && raw[1].rawJson != null) {
            try { mir = toJsonArray(raw[1]); }
            catch (Exception e) { logInfo("解析镜像发布列表失败：" + e.getMessage()); }
        }
        return new JSONArray[]{ gh, mir };
    }

    /**
     * 并发查询发布列表（纯 JVM 可测版）：GitHub（含 ETag 304 缓存 + 签名静态清单回落）与镜像线路（仅 App）。
     * 返回 {GitHub RawFetchResult, 镜像 RawFetchResult}；ghErr[0] 填主错误，ghRateLimited[0] 标记是否限流。
     */
    static RawFetchResult[] fetchListsRaw(
        String apiUrl,
        String staticUrl,
        String expectedRepo,
        String mirrorUrl,
        String dlUrl,
        File cacheDir,
        String[] ghErr,
        boolean[] ghRateLimited
    ) {
        final String[] urls = { apiUrl, mirrorUrl, dlUrl };
        final RawFetchResult[] got = new RawFetchResult[3];
        final String[] err = new String[3];
        final boolean[] fin = new boolean[3];
        final boolean[] rl = new boolean[1];
        final Object lk = new Object();
        for (int i = 0; i < 3; i++) {
            final int k = i;
            if (urls[k] == null) {
                synchronized (lk) { fin[k] = true; }
                continue;
            }
            Thread t = new Thread(() -> {
                RawFetchResult res = null;
                String e = null;
                boolean rateLim = false;
                if (k == 0) {
                    RawFetchResult fr = fetchGitHubRaw(urls[0], staticUrl, expectedRepo, cacheDir, 0, Ed25519::verifyIndex, System.currentTimeMillis() / 1000L);
                    if (fr.items != null) res = fr;
                    e = fr.error;
                    rateLim = fr.rateLimited;
                } else {
                    try {
                        String text = new String(Installer.httpGetSmall(urls[k]), StandardCharsets.UTF_8);
                        List<Object> arr = parseJsonArray(text);
                        res = new RawFetchResult(text, arr, false, null, false);
                    } catch (Exception x) {
                        e = String.valueOf(x.getMessage());
                    }
                }
                synchronized (lk) {
                    got[k] = res;
                    err[k] = e;
                    if (k == 0) rl[0] = rateLim;
                    fin[k] = true;
                    lk.notifyAll();
                }
            }, "upd-feed-" + i);
            t.setDaemon(true);
            t.start();
        }
        long t0 = Installer.monoMs();
        synchronized (lk) {
            for (;;) {
                long el = Installer.monoMs() - t0;
                boolean mirOk = got[1] != null || got[2] != null;
                boolean mirDone = mirOk || fin[1] && fin[2];
                if (got[0] != null || fin[0] && mirDone || el >= 15000 && mirOk || el >= 90000) break;
                try { lk.wait(250); } catch (InterruptedException e) { break; }
            }
            ghErr[0] = fin[0] ? err[0] : Tr.t("超时");
            ghRateLimited[0] = fin[0] && rl[0];
            RawFetchResult mir = got[1];
            if (mir == null || got[2] != null && Updater.cmpVer(latestAppFromList(got[2].items), latestAppFromList(mir.items)) > 0) {
                mir = got[2];
            }
            logInfo("发布列表：GitHub " + (got[0] != null ? "通" : fin[0] ? "不通" : "未回")
                + "，镜像 " + (got[1] != null ? "通" : "-") + "/" + (got[2] != null ? "通" : "-"));
            return new RawFetchResult[]{ got[0], mir };
        }
    }

    static RawFetchResult fetchGitHubRaw(
        String apiUrl,
        String staticUrl,
        String expectedRepo,
        File cacheDir,
        int timeoutMs,
        SignatureVerifier verifier,
        long nowEpochSec
    ) {
        long deadline = timeoutMs > 0 ? System.nanoTime() + timeoutMs * 1_000_000L : 0L;
        String primaryErr;
        boolean rateLimited = false;
        String errorKind;
        try {
            return fetchConditionalRaw(apiUrl, cacheDir, timeoutMs, nowEpochSec);
        } catch (RateLimitException rl) {
            rateLimited = true;
            primaryErr = rl.getMessage();
            errorKind = UpdateFreshness.ERR_RATE_LIMIT;
        } catch (InvalidManifestException im) {
            primaryErr = im.getMessage();
            errorKind = UpdateFreshness.ERR_INVALID_MANIFEST;
        } catch (SocketTimeoutException te) {
            primaryErr = te.getMessage() != null ? te.getMessage() : "timeout";
            errorKind = UpdateFreshness.ERR_TIMEOUT;
        } catch (HttpStatusException he) {
            primaryErr = he.getMessage();
            errorKind = he.statusCode == 404 ? UpdateFreshness.ERR_NO_RELEASE : UpdateFreshness.ERR_HTTP;
        } catch (Exception e) {
            primaryErr = e.getMessage() != null ? e.getMessage() : e.toString();
            errorKind = UpdateFreshness.classifyException(e);
        }

        if (staticUrl != null && !staticUrl.isEmpty()) {
            int leftMs = 0;
            if (deadline > 0L) {
                long rem = (deadline - System.nanoTime()) / 1_000_000L;
                if (rem <= 0L) return new RawFetchResult(null, null, false, primaryErr, rateLimited, errorKind);
                leftMs = (int) Math.min(rem, Integer.MAX_VALUE);
            }
            try {
                RawFetchResult fallback = fetchSignedStaticRaw(staticUrl, expectedRepo, leftMs, verifier);
                logInfo("主 API 失败，已回落至签名静态发布清单：" + staticUrl);
                return fallback;
            } catch (Exception fe) {
                logInfo("签名静态发布清单不可用，保留主错误：" + fe.getMessage());
            }
        }
        return new RawFetchResult(null, null, false, primaryErr, rateLimited, errorKind);
    }

    private static RawFetchResult fetchConditionalRaw(String url, File cacheDir, int timeoutMs, long nowEpochSec) throws Exception {
        CachedFeed cached = loadCache(cacheDir, url);
        HttpURLConnection c = InstallDownload.open(url);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", EngineMeta.currentAppLabel());
        if (cached != null && cached.etag != null && !cached.etag.isEmpty()) {
            c.setRequestProperty("If-None-Match", cached.etag);
        }
        if (timeoutMs > 0) {
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
        }
        try {
            int code = InstallDownload.code(c, url);
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                if (cached == null || cached.parsed == null) {
                    throw new IOException("HTTP 304 without local cache " + url);
                }
                String newEtag = c.getHeaderField("ETag");
                if (newEtag != null && !newEtag.trim().isEmpty() && !newEtag.trim().equals(cached.etag)) {
                    saveCache(cacheDir, url, newEtag.trim(), cached.body);
                }
                return new RawFetchResult(cached.jsonText, cached.parsed, false, null, false);
            }
            if (code == HttpURLConnection.HTTP_OK) {
                if (c.getContentLengthLong() > Installer.SMALL_MAX) {
                    throw new IOException(Tr.t("响应太大，不像清单文件：") + url);
                }
                byte[] body;
                try (InputStream in = c.getInputStream()) {
                    body = readBounded(in, Installer.SMALL_MAX);
                }
                String text = new String(body, StandardCharsets.UTF_8);
                List<Object> parsed = parseJsonArray(text);
                String etag = c.getHeaderField("ETag");
                if (etag != null && !etag.trim().isEmpty()) {
                    saveCache(cacheDir, url, etag.trim(), body);
                }
                return new RawFetchResult(text, parsed, false, null, false);
            }
            String remaining = c.getHeaderField("X-RateLimit-Remaining");
            String reset = c.getHeaderField("X-RateLimit-Reset");
            String retryAfter = c.getHeaderField("Retry-After");
            String errBody = readErrorSnippet(c);
            if (isRateLimited(code, remaining, reset, retryAfter, errBody)) {
                throw new RateLimitException(formatRateLimitError(reset, retryAfter, nowEpochSec));
            }
            throw new HttpStatusException(code, url);
        } finally {
            c.disconnect();
        }
    }

    static RawFetchResult fetchSignedStaticRaw(String url, String expectedRepo, int timeoutMs, SignatureVerifier verifier) throws Exception {
        byte[] body = Installer.httpGetSmall(url, timeoutMs);
        byte[] sigBytes = Installer.httpGetSmall(url + ".sig", timeoutMs);
        String sig = new String(sigBytes, StandardCharsets.UTF_8).trim();
        return parseSignedStaticFeedRaw(body, sig, expectedRepo, verifier);
    }

    static RawFetchResult parseSignedStaticFeedRaw(byte[] body, String sigB64, String expectedRepo, SignatureVerifier verifier) throws Exception {
        if (body == null || body.length == 0) throw new IOException("empty static feed");
        if (sigB64 == null || sigB64.trim().isEmpty()) throw new IOException("missing static feed signature");
        SignatureVerifier v = verifier != null ? verifier : Ed25519::verifyIndex;
        if (!v.verify(body, sigB64.trim())) throw new IOException("invalid static feed signature");
        String text = new String(body, StandardCharsets.UTF_8);
        Object root = MiniJson.parse(text);
        if (!(root instanceof Map<?, ?>)) throw new IOException("static feed root must be object");
        Map<String, Object> obj = MiniJson.asObj(root);
        Integer ver = MiniJson.exactInt(obj, "v");
        if (ver == null || ver.intValue() != 1) throw new IOException("unsupported static feed version");
        String repo = MiniJson.str(obj, "repo", "");
        if (expectedRepo == null || !expectedRepo.equals(repo)) {
            throw new IOException("static feed repo mismatch: " + repo);
        }
        Object relObj = obj.get("releases");
        if (!(relObj instanceof List<?>)) throw new IOException("static feed missing releases array");
        return new RawFetchResult(text, MiniJson.asArr(relObj), true, null, false);
    }

    static boolean isRateLimited(int code, String remaining, String reset, String retryAfter, String errBody) {
        if (code == 429) return true;
        if (code != 403) return false;
        if (remaining != null && "0".equals(remaining.trim())) return true;
        if (retryAfter != null && !retryAfter.trim().isEmpty()) return true;
        if (errBody != null) {
            String low = errBody.toLowerCase(Locale.ROOT);
            if (low.contains("rate limit")) return true;
        }
        return false;
    }

    static String formatRateLimitError(String resetHeader, String retryAfterHeader, long nowEpochSec) {
        long waitSec = parseRetryAfterSeconds(retryAfterHeader);
        if (waitSec <= 0 && resetHeader != null) {
            try {
                long reset = Long.parseLong(resetHeader.trim());
                if (reset > nowEpochSec) waitSec = reset - nowEpochSec;
            } catch (NumberFormatException ignored) {
                // 非数字重置头忽略，降级为不带分钟数的通用提示
            }
        }
        if (waitSec > 0 && waitSec <= 7200) {
            long mins = Math.max(1L, (waitSec + 59L) / 60L);
            return Tr.f("GitHub 接口被当前网络出口限流，请约 {0} 分钟后重试或切换代理节点", mins);
        }
        return Tr.t("GitHub 接口被当前网络出口限流，请稍后重试或切换代理节点");
    }

    static String latestAppFromList(List<Object> rels) {
        if (rels == null) return "0";
        for (Object item : rels) {
            Map<String, Object> r = MiniJson.asObj(item);
            if (Boolean.TRUE.equals(r.get("draft"))) continue;
            String tag = MiniJson.str(r, "tag_name", "");
            if (tag.matches(APP_TAG_RE)) return tag.substring(1);
        }
        return "0";
    }

    private static JSONArray toJsonArray(RawFetchResult raw) throws Exception {
        if (raw.fromStatic) return new JSONObject(raw.rawJson).getJSONArray("releases");
        return new JSONArray(raw.rawJson);
    }

    private static List<Object> parseJsonArray(String text) throws IOException {
        try {
            Object parsed = MiniJson.parse(text);
            if (!(parsed instanceof List<?>)) throw new InvalidManifestException("expected JSON array");
            return MiniJson.asArr(parsed);
        } catch (InvalidManifestException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidManifestException("invalid JSON array: " + e.getMessage(), e);
        }
    }

    private static long parseRetryAfterSeconds(String retryAfterHeader) {
        if (retryAfterHeader == null || retryAfterHeader.trim().isEmpty()) return -1L;
        try {
            long sec = Long.parseLong(retryAfterHeader.trim());
            return sec > 0 ? sec : -1L;
        } catch (NumberFormatException ignored) {
            // HTTP-date 形式不在此处强解析，交由 X-RateLimit-Reset 或通用提示兜底
            return -1L;
        }
    }

    private static CachedFeed loadCache(File cacheDir, String expectedUrl) {
        if (cacheDir == null || expectedUrl == null) return null;
        File metaFile = new File(cacheDir, CACHE_META);
        File jsonFile = new File(cacheDir, CACHE_JSON);
        if (!metaFile.isFile() || !jsonFile.isFile()) return null;
        try {
            String metaText = new String(Files.readAllBytes(metaFile.toPath()), StandardCharsets.UTF_8);
            Map<String, Object> meta = MiniJson.asObj(MiniJson.parse(metaText));
            if (!expectedUrl.equals(MiniJson.str(meta, "url", ""))) return null;
            String etag = MiniJson.str(meta, "etag", "").trim();
            if (etag.isEmpty()) return null;
            if (jsonFile.length() <= 0 || jsonFile.length() > Installer.SMALL_MAX) return null;
            byte[] body = Files.readAllBytes(jsonFile.toPath());
            String jsonText = new String(body, StandardCharsets.UTF_8);
            List<Object> parsed = parseJsonArray(jsonText);
            return new CachedFeed(etag, body, jsonText, parsed);
        } catch (Exception e) {
            logInfo("读取更新源缓存失败，将重新全量拉取：" + e.getMessage());
            return null;
        }
    }

    private static void saveCache(File cacheDir, String url, String etag, byte[] body) {
        if (cacheDir == null || url == null || etag == null || body == null) return;
        try {
            if (!cacheDir.isDirectory() && !cacheDir.mkdirs()) return;
            String meta = "{\"url\":" + jsonStr(url) + ",\"etag\":" + jsonStr(etag) + ",\"at\":" + System.currentTimeMillis() + "}";
            writeAtomic(new File(cacheDir, CACHE_JSON), body);
            writeAtomic(new File(cacheDir, CACHE_META), meta.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            logInfo("写入更新源缓存失败（不影响本次检查）：" + e.getMessage());
        }
    }

    private static String jsonStr(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"' || ch == '\\') sb.append('\\').append(ch);
            else if (ch == '\n') sb.append("\\n");
            else if (ch == '\r') sb.append("\\r");
            else if (ch == '\t') sb.append("\\t");
            else if (ch < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
            else sb.append(ch);
        }
        return sb.append('"').toString();
    }

    private static void writeAtomic(File target, byte[] data) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp." + Thread.currentThread().getId());
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.getFD().sync();
        } catch (IOException e) {
            if (tmp.exists() && !tmp.delete()) logInfo("清理临时缓存文件失败：" + tmp.getName());
            throw e;
        }
        if (!tmp.renameTo(target)) {
            if (tmp.exists() && !tmp.delete()) logInfo("替换缓存失败且临时文件未能删除：" + tmp.getName());
            throw new IOException("rename cache failed: " + target.getName());
        }
    }

    private static byte[] readBounded(InputStream in, long max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int r; (r = in.read(buf)) > 0; ) {
            if (b.size() + (long) r > max) throw new IOException(Tr.t("响应太大，不像清单文件"));
            b.write(buf, 0, r);
        }
        return b.toByteArray();
    }

    private static String readErrorSnippet(HttpURLConnection c) {
        InputStream err = c.getErrorStream();
        if (err == null) return "";
        try (InputStream in = err) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int total = 0;
            for (int r; total < ERR_BODY_MAX && (r = in.read(buf, 0, Math.min(buf.length, ERR_BODY_MAX - total))) > 0; ) {
                b.write(buf, 0, r);
                total += r;
            }
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            // 错误响应体仅用于辅助判断限流，读取失败时降级为空串
            return "";
        }
    }

    private static void logInfo(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (RuntimeException stub) {
            // 主机 JVM 单测下 android.util.Log 桩抛 RuntimeException，忽略日志输出
        }
    }
}
