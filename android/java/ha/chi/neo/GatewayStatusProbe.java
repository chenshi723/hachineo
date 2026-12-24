package ha.chi.neo;

import ha.chi.neo.ui.model.MiniJson;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 网关 /api/status 启动探活与引擎身份核验（纯逻辑可单测）：
 * Codex 引擎构建强制核验 engine == "codex"，防止端口混用或错配网关被误认就绪。
 */
final class GatewayStatusProbe {
    static final int OK = 0;
    static final int RETRY = 1;
    static final int BLOCKED = 2;
    static final int DEFAULT_BLOCK_THRESHOLD = 3;
    private static final int MAX_BODY_BYTES = 64 * 1024;

    private GatewayStatusProbe() {}

    static final class Result {
        final int kind;
        final String reason;

        private Result(int kind, String reason) {
            this.kind = kind;
            this.reason = reason;
        }

        static Result ok() { return new Result(OK, null); }
        static Result retry() { return new Result(RETRY, null); }
        static Result blocked(String reason) { return new Result(BLOCKED, reason); }
    }

    /** 连续命中多次 BLOCKED 后才锁定失败，避免覆盖升级瞬间命中即将退出的旧网关而误报。 */
    static final class Tracker {
        private final int blockThreshold;
        private int blockedStreak;
        private volatile String blockedReason;

        Tracker() { this(DEFAULT_BLOCK_THRESHOLD); }

        Tracker(int blockThreshold) {
            this.blockThreshold = Math.max(1, blockThreshold);
        }

        boolean record(Result res, Consumer<String> onBlocked) {
            if (res == null || res.kind == RETRY) {
                blockedStreak = 0;
                return false;
            }
            if (res.kind == OK) {
                blockedStreak = 0;
                return true;
            }
            if (++blockedStreak >= blockThreshold) {
                String why = (res.reason != null && !res.reason.isEmpty())
                    ? res.reason
                    : "网关安全校验未通过，请安装官方原版安装包";
                blockedReason = why;
                if (onBlocked != null) onBlocked.accept(why);
            }
            return false;
        }

        String blockedReason() { return blockedReason; }
    }

    static Result verifyBody(int httpCode, String body, boolean requireCodexEngine) {
        if (httpCode != 200) return Result.retry();
        if (!requireCodexEngine) return Result.ok();
        if (body == null || body.isEmpty()) {
            return Result.blocked("网关状态响应为空，请安装官方原版安装包");
        }
        Object parsed;
        try {
            parsed = MiniJson.parse(body, MAX_BODY_BYTES, 4096, MAX_BODY_BYTES);
        } catch (RuntimeException e) {
            return Result.blocked("网关状态响应格式异常，请安装官方原版安装包");
        }
        if (!(parsed instanceof Map<?, ?>)) {
            return Result.blocked("网关状态响应格式异常，请安装官方原版安装包");
        }
        Map<String, Object> obj = MiniJson.asObj(parsed);
        String eng = MiniJson.str(obj, "engine", "");
        if (!"codex".equals(eng)) {
            return Result.blocked("核心网关引擎不匹配（当前安装包疑似被篡改或嫁接），请安装官方原版安装包");
        }
        return Result.ok();
    }

    static Result probe(boolean requireCodexEngine) {
        HttpURLConnection c = null;
        try {
            c = Env.gateway("/api/status");
            c.setConnectTimeout(800);
            c.setReadTimeout(1500);
            int code = c.getResponseCode();
            if (code != 200) return Result.retry();
            if (!requireCodexEngine) return Result.ok();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (bo.size() + n > MAX_BODY_BYTES) {
                        return Result.blocked("网关状态响应体积异常，请安装官方原版安装包");
                    }
                    bo.write(buf, 0, n);
                }
            }
            String body = new String(bo.toByteArray(), StandardCharsets.UTF_8);
            return verifyBody(code, body, true);
        } catch (Exception e) {
            return Result.retry();
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
