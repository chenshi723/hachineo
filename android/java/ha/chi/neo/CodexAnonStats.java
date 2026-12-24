package ha.chi.neo;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Codnexture 开源版零隐私匿名日活上报（仅 ENGINE=codex 生效，HachiNeo 严格零遥测）。
 *
 * <p>设计边界：
 * <ul>
 *   <li>仅发送本地随机生成的 UUID（不绑定任何设备硬件 ID / Android ID / 账号）、版本号与 Android API 等级；</li>
 *   <li>同一自然日（UTC+8）且版本号未变时最多上报 1 次；版本升级后补发 1 次；</li>
 *   <li>默认开启，用户可在「设置 → 通用」随时关闭；关闭后立即清除本地匿名 UUID 且不再发包；</li>
 *   <li>纯后台守护线程、4 秒超时、任意异常静默跳过，绝不弹窗、不打断、不阻塞启动。</li>
 * </ul>
 */
public final class CodexAnonStats {
    static final String PING_URL = "https://117.72.43.36/cnx-stats/v1/ping";
    static final String PREFS_NAME = "codex_anon_stats";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_ANON_ID = "anon_id";
    static final String KEY_LAST_DATE = "last_date";
    static final String KEY_LAST_VER = "last_ver";
    static final int TIMEOUT_MS = 4000;
    static final int MAX_BODY_BYTES = 512;

    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);

    private CodexAnonStats() {}

    static boolean isAllowedEngine(String engine) {
        return "codex".equals(engine);
    }

    static boolean isValidAnonId(String id) {
        if (id == null) return false;
        int n = id.length();
        if (n < 16 || n > 64) return false;
        for (int i = 0; i < n; i++) {
            char c = id.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    static String normalizeVersion(String raw) {
        if (raw == null) return "0.0.0";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 32) return "0.0.0";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z') || c == '.' || c == '_' || c == '-';
            if (!ok) return "0.0.0";
        }
        return s;
    }

    static String todayDateStr(long nowMs) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("GMT+8"));
        return fmt.format(new Date(nowMs));
    }

    static boolean shouldPingToday(
        boolean enabled, String lastDate, String lastVer, String todayDate, String currentVer
    ) {
        if (!enabled) return false;
        if (todayDate == null || todayDate.isEmpty() || currentVer == null || currentVer.isEmpty()) return false;
        return !(todayDate.equals(lastDate) && currentVer.equals(lastVer));
    }

    static String buildPayloadJson(String anonId, String appVersion, int osApi) {
        String safeVer = normalizeVersion(appVersion);
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"anon_id\":\"").append(anonId)
            .append("\",\"app_version\":\"").append(safeVer)
            .append("\",\"os_api\":").append(osApi).append('}');
        return sb.toString();
    }

    static boolean isSuccessResponse(int httpCode, String body) {
        if (httpCode != 200 || body == null) return false;
        return body.contains("\"ok\":true") || body.contains("\"ok\": true");
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static String appVersion(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (pi != null && pi.versionName != null) return normalizeVersion(pi.versionName);
        } catch (Exception ignored) { /* 极少数受限上下文取不到包信息时回退默认版本 */ }
        return "0.0.0";
    }

    public static boolean isEnabled(Context ctx) {
        if (!isAllowedEngine(AppConfig.APP_ENGINE) || ctx == null) return false;
        Context app = ctx.getApplicationContext();
        return prefs(app != null ? app : ctx).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context ctx, boolean on) {
        if (!isAllowedEngine(AppConfig.APP_ENGINE) || ctx == null) return;
        Context app = ctx.getApplicationContext();
        Context target = app != null ? app : ctx;
        SharedPreferences sp = prefs(target);
        SharedPreferences.Editor ed = sp.edit().putBoolean(KEY_ENABLED, on);
        if (!on) {
            ed.remove(KEY_ANON_ID).remove(KEY_LAST_DATE).remove(KEY_LAST_VER).apply();
            return;
        }
        String curId = sp.getString(KEY_ANON_ID, "");
        if (!isValidAnonId(curId)) ed.putString(KEY_ANON_ID, UUID.randomUUID().toString());
        ed.apply();
        maybePingAsync(target);
    }

    public static void maybePingAsync(Context ctx) {
        if (!isAllowedEngine(AppConfig.APP_ENGINE) || ctx == null) return;
        Context app = ctx.getApplicationContext();
        final Context target = app != null ? app : ctx;
        SharedPreferences sp = prefs(target);
        if (!sp.getBoolean(KEY_ENABLED, true)) return;
        final String today = todayDateStr(System.currentTimeMillis());
        final String ver = appVersion(target);
        if (!shouldPingToday(true, sp.getString(KEY_LAST_DATE, ""), sp.getString(KEY_LAST_VER, ""), today, ver)) {
            return;
        }
        if (!IN_FLIGHT.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                sendOnce(target, PING_URL, today, ver, Build.VERSION.SDK_INT);
            } catch (Throwable ignored) {
                /* 静默失败：离线、超时、证书异常或 429 一律不打扰用户、不阻塞启动 */
            } finally {
                IN_FLIGHT.set(false);
            }
        }, "codex-anon-stats");
        t.setDaemon(true);
        t.start();
    }

    static boolean sendOnce(Context ctx, String endpoint, String today, String ver, int osApi) throws Exception {
        SharedPreferences sp = prefs(ctx);
        if (!sp.getBoolean(KEY_ENABLED, true)) return false;
        if (!shouldPingToday(true, sp.getString(KEY_LAST_DATE, ""), sp.getString(KEY_LAST_VER, ""), today, ver)) {
            return false;
        }
        String anonId = sp.getString(KEY_ANON_ID, "");
        if (!isValidAnonId(anonId)) {
            anonId = UUID.randomUUID().toString();
            sp.edit().putString(KEY_ANON_ID, anonId).apply();
        }
        byte[] payload = buildPayloadJson(anonId, ver, osApi).getBytes(StandardCharsets.UTF_8);
        if (payload.length > MAX_BODY_BYTES) return false;

        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(payload.length);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Codnexture/" + normalizeVersion(ver));
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int code = conn.getResponseCode();
            String resp = readBoundedBody(code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream());
            if (isSuccessResponse(code, resp) && sp.getBoolean(KEY_ENABLED, true)) {
                sp.edit().putString(KEY_LAST_DATE, today).putString(KEY_LAST_VER, ver).apply();
                return true;
            }
            return false;
        } finally {
            conn.disconnect();
        }
    }

    private static String readBoundedBody(InputStream in) {
        if (in == null) return "";
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(128);
            byte[] buf = new byte[256];
            int total = 0;
            int n;
            while ((n = s.read(buf)) > 0 && total < 1024) {
                int take = Math.min(n, 1024 - total);
                out.write(buf, 0, take);
                total += take;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            /* 响应体读取失败时按未确认处理，留待下次启动重试 */
            return "";
        }
    }
}
