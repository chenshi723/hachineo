package ha.chi.neo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.util.Log;
import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 设备工具：网关给 claude 挂的 MCP（bin/device-mcp.mjs）经 Priv 的套接字调到这里。
 *
 * 边界（借 PalmClaw「结构化设备工具」的思路，代码是自己写的）：
 *   · 每个工具有固定参数，不收任意 Intent / 任意命令；
 *   · 用户在 设置 → 设备工具 里可以整体关掉，也可以逐个关；关掉的工具 MCP 里直接不出现；
 *   · claude 那边每次调用照常走权限确认（除非用户自己选了放行）；
 *   · 会打开别的应用的（链接、日历、拨号…）只「打开并预填」，保存 / 发送 / 拨出由用户在那个应用里点。
 *     应用在后台时安卓不让弹界面，改发一条通知让用户点。
 *   · 读屏 / 点按要无障碍，默认关，见 A11y。
 */
final class DeviceTools {
    static final String TAG = "HachiNeo";
    static final String PREFS = "devtools";
    static final String CH = "agent";
    static final String[] BASIC = {"device_status", "notify", "clipboard_read", "clipboard_write", "open", "share_file", "app_list"};
    static final String[] SCREEN = {"screen_read", "screen_tap", "screen_swipe", "screen_type", "screen_key", "screenshot"};
    static final int PROTOCOL_VERSION = 3;
    static final String BUILD_ID = "hachineo-devicetools-p3";
    static final String STATUS_SUBMITTED = "submitted", STATUS_PREFILLED = "prefilled", STATUS_WAITING_USER = "waiting_user";
    static final String STATUS_SUCCEEDED = "succeeded", STATUS_CANCELLED = "cancelled", STATUS_TIMED_OUT = "timed_out", STATUS_UNSUPPORTED = "unsupported";
    static final Set<String> OWNED_FEATURES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "device_status", "notify", "clipboard_read", "clipboard_write", "open", "share_file", "app_list",
        "screen_read", "screen_tap", "screen_swipe", "screen_type", "screen_key", "screenshot", "joint_action")));
    static final Set<String> LEGACY_PROVEN_FEATURES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "device_status", "notify", "open", "app_list")));
    private static final Object LEASE_LOCK = new Object();
    private static final AtomicLong LEASE_EPOCH = new AtomicLong(1L);
    private static final Map<String, LeaseEntry> ONE_TIME_LEASES = new HashMap<>();
    private static final Map<String, Boolean> SEEN_REQUEST_IDS = new LinkedHashMap<>(256, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 1024; }
    };
    private static final Map<String, ConnSession> ACTIVE_CONNS = new LinkedHashMap<>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, ConnSession> e) { return size() > 32; }
    };
    private static final java.util.concurrent.atomic.AtomicInteger noteId = new java.util.concurrent.atomic.AtomicInteger(600);
    private record LeaseEntry(String scope, String connectionId, long epoch, long expiresAtMs) {}
    private record ConnSession(long epoch, Map<String, Boolean> features) {}
    @FunctionalInterface interface DevConfirmer { boolean confirm(String prompt, String key); }
    record HandshakeResult(boolean ok, int protocolVersion, String buildId, boolean legacyClient, String status, Map<String, Boolean> features) {}
    record LeaseResult(boolean ok, String status, boolean executed, long epoch, String error) {}

    static long revocationEpoch() { return LEASE_EPOCH.get(); }
    static void revokeAllLeases(String reason) {
        LEASE_EPOCH.incrementAndGet();
        synchronized (LEASE_LOCK) { ONE_TIME_LEASES.clear(); ACTIVE_CONNS.clear(); }
    }
    static HandshakeResult negotiateHandshake(int clientProtocolVersion, Set<String> clientFeatures, Map<String, Boolean> serverFeatures) {
        if (clientProtocolVersion <= 0 || clientProtocolVersion > PROTOCOL_VERSION)
            return new HandshakeResult(false, 0, BUILD_ID, false, STATUS_UNSUPPORTED, Collections.emptyMap());
        boolean legacy = clientProtocolVersion < PROTOCOL_VERSION || clientFeatures == null;
        Map<String, Boolean> feats = new HashMap<>();
        for (String f : OWNED_FEATURES) {
            boolean srv = serverFeatures != null && Boolean.TRUE.equals(serverFeatures.get(f));
            feats.put(f, srv && (legacy ? LEGACY_PROVEN_FEATURES.contains(f) : clientFeatures.contains(f)));
        }
        return new HandshakeResult(true, Math.min(PROTOCOL_VERSION, clientProtocolVersion), BUILD_ID, legacy, STATUS_SUCCEEDED, Collections.unmodifiableMap(feats));
    }
    static LeaseResult grantOneTimeLease(String requestId, String scope, String connectionId, long nowMs, long ttlMs) {
        if (scope == null || !OWNED_FEATURES.contains(scope)) return new LeaseResult(false, STATUS_UNSUPPORTED, false, 0L, "unsupported_scope");
        if (requestId == null || requestId.trim().isEmpty() || connectionId == null || connectionId.trim().isEmpty())
            return new LeaseResult(false, STATUS_CANCELLED, false, 0L, "invalid_request");
        long ep = LEASE_EPOCH.get();
        synchronized (LEASE_LOCK) {
            if (SEEN_REQUEST_IDS.containsKey(requestId)) return new LeaseResult(false, STATUS_CANCELLED, false, ep, "duplicate_request_id");
            SEEN_REQUEST_IDS.put(requestId, Boolean.TRUE);
            ONE_TIME_LEASES.put(requestId, new LeaseEntry(scope, connectionId, ep, nowMs + Math.max(1L, ttlMs)));
        }
        return new LeaseResult(true, STATUS_WAITING_USER, false, ep, null);
    }
    static LeaseResult consumeOneTimeLease(String requestId, String scope, String connectionId, long nowMs) {
        synchronized (LEASE_LOCK) {
            LeaseEntry e = requestId == null ? null : ONE_TIME_LEASES.get(requestId);
            if (e == null || e.epoch != LEASE_EPOCH.get()) {
                ONE_TIME_LEASES.remove(requestId);
                return new LeaseResult(false, STATUS_CANCELLED, false, LEASE_EPOCH.get(), "revoked_or_missing");
            }
            if (nowMs > e.expiresAtMs) {
                ONE_TIME_LEASES.remove(requestId);
                return new LeaseResult(false, STATUS_TIMED_OUT, false, e.epoch, "timed_out");
            }
            if (!e.scope.equals(scope) || !e.connectionId.equals(connectionId)) return new LeaseResult(false, STATUS_CANCELLED, false, e.epoch, "scope_or_conn_mismatch");
            ONE_TIME_LEASES.remove(requestId);
            return new LeaseResult(true, STATUS_SUCCEEDED, true, e.epoch, null);
        }
    }
    static Map<String, Boolean> serverFeaturesMap(Context c) {
        boolean devOn = on(c), scrOn = devOn && !"off".equals(a11yMode(c));
        Set<String> off = sp(c).getStringSet("off", new HashSet<>());
        Map<String, Boolean> m = new HashMap<>();
        for (String s : BASIC) m.put(s, devOn && !off.contains(s));
        for (String s : SCREEN) m.put(s, scrOn && !off.contains(s) && (!"screenshot".equals(s) || Build.VERSION.SDK_INT >= 30));
        m.put("joint_action", scrOn);
        return m;
    }
    static JSONObject handshake(Context c, JSONObject req) throws Exception {
        return handshake(req, serverFeaturesMap(c));
    }
    static JSONObject handshake(JSONObject req, Map<String, Boolean> srv) throws Exception {
        Object rawVer = req.opt("protocolVersion");
        if (rawVer == null) rawVer = req.opt("protocol");
        int ver = (rawVer instanceof Number && !(rawVer instanceof Double) && !(rawVer instanceof Float)) ? ((Number) rawVer).intValue() : -1;
        String buildId = req.optString("buildId", "").trim();
        if (req.has("features") && !req.isNull("features") && req.optJSONObject("features") == null)
            return fail("invalid_features").put("status", STATUS_UNSUPPORTED).put("error", "invalid_features").put("executed", false);
        if (ver == PROTOCOL_VERSION && req.has("protocolVersion") && buildId.isEmpty())
            return fail("missing_build_id").put("status", STATUS_UNSUPPORTED).put("error", "missing_build_id").put("executed", false);
        JSONObject fObj = req.optJSONObject("features");
        Set<String> cli = null;
        if (fObj != null) {
            cli = new HashSet<>();
            org.json.JSONArray ks = fObj.names();
            if (ks != null) for (int i = 0; i < ks.length(); i++) { String k = ks.optString(i, ""); if (!k.isEmpty() && fObj.optBoolean(k, false)) cli.add(k); }
        }
        HandshakeResult hr = negotiateHandshake(ver, cli, srv);
        if (!hr.ok()) return fail("unsupported_protocol").put("status", STATUS_UNSUPPORTED).put("error", "unsupported_protocol").put("executed", false);
        String connId = req.optString("connection_id", "").trim();
        if (connId.isEmpty()) connId = "dt-" + Long.toHexString(System.nanoTime());
        long ep = registerConn(connId, hr);
        return new JSONObject().put("ok", true).put("protocolVersion", hr.protocolVersion()).put("buildId", hr.buildId())
            .put("legacyClient", hr.legacyClient()).put("status", STATUS_SUCCEEDED).put("connection_id", connId)
            .put("revocation_epoch", ep).put("features", new JSONObject(hr.features()));
    }
    static long registerConn(String connId, HandshakeResult hr) {
        long ep = LEASE_EPOCH.get();
        synchronized (LEASE_LOCK) { ACTIVE_CONNS.put(connId, new ConnSession(ep, hr.features())); }
        return ep;
    }
    static LeaseResult checkConnGate(String tool, String connId, long reqEp) {
        if (connId == null || connId.isEmpty()) return new LeaseResult(true, STATUS_SUCCEEDED, false, LEASE_EPOCH.get(), null);
        ConnSession sess; long curEp = LEASE_EPOCH.get();
        synchronized (LEASE_LOCK) { sess = ACTIVE_CONNS.get(connId); }
        if (sess == null || sess.epoch != curEp || (reqEp > 0L && reqEp != curEp)) return new LeaseResult(false, STATUS_CANCELLED, false, curEp, "session_revoked");
        if (!OWNED_FEATURES.contains(tool) || !Boolean.TRUE.equals(sess.features.get(tool))) return new LeaseResult(false, STATUS_UNSUPPORTED, false, curEp, "capability_disabled");
        return new LeaseResult(true, STATUS_SUCCEEDED, false, curEp, null);
    }
    static JSONObject dispatchDev(Context c, JSONObject req, String who, DevConfirmer confirmer) throws Exception {
        String tool = req.optString("tool", ""), connId = req.optString("connection_id", "").trim(), reqId = req.optString("request_id", "").trim();
        LeaseResult cg = checkConnGate(tool, connId, req.optLong("revocation_epoch", 0L));
        if (!cg.ok()) return fail(cg.error()).put("status", cg.status()).put("error", cg.error()).put("executed", false);
        if (!known(tool)) return fail(Tr.t("没有这个设备工具：") + tool).put("status", STATUS_UNSUPPORTED).put("error", "unsupported_scope").put("executed", false);
        String leaseConn = connId.isEmpty() ? "local" : connId;
        if (!reqId.isEmpty()) {
            LeaseResult gr = grantOneTimeLease(reqId, tool, leaseConn, System.currentTimeMillis(), 30_000L);
            if (!gr.ok()) return fail(gr.error()).put("status", gr.status()).put("error", gr.error()).put("executed", false);
        }
        JSONObject da = req.optJSONObject("args");
        String deny = checkDevPrompt(c, tool, da, confirmer);
        if (deny != null) {
            if (!reqId.isEmpty()) synchronized (LEASE_LOCK) { ONE_TIME_LEASES.remove(reqId); }
            return fail(deny).put("status", STATUS_CANCELLED).put("error", "user_denied").put("executed", false);
        }
        if (!reqId.isEmpty()) {
            LeaseResult cs = consumeOneTimeLease(reqId, tool, leaseConn, System.currentTimeMillis());
            if (!cs.ok()) return fail(cs.error()).put("status", cs.status()).put("error", cs.error()).put("executed", false);
        }
        JSONObject res = call(c, req);
        if (res.optBoolean("ok", false)) { if (!res.has("status")) res.put("status", STATUS_SUCCEEDED); if (!res.has("executed")) res.put("executed", true); }
        else { if (!res.has("status")) res.put("status", STATUS_CANCELLED); if (!res.has("executed")) res.put("executed", false); }
        return res;
    }
    private static String checkDevPrompt(Context c, String tool, JSONObject da, DevConfirmer confirmer) {
        String appLabel = EngineMeta.currentAppLabel();
        if ("clipboard_read".equals(tool) && !confirmer.confirm(Tr.t("设备工具：读取剪贴板"), "dev:clipboard_read"))
            return Tr.f("用户没有允许读剪贴板（{0} 不在前台时也会直接拒绝）", appLabel);
        if ("clipboard_write".equals(tool) && !confirmer.confirm(Tr.t("设备工具：写入剪贴板") + "\n\n" + clip(da == null ? "" : da.optString("text", ""), 3000), "dev:clipboard_write"))
            return Tr.f("用户没有允许写剪贴板（{0} 不在前台时也会直接拒绝）", appLabel);
        if ("open".equals(tool)) {
            String k = da == null ? "" : da.optString("kind", "").trim().toLowerCase(java.util.Locale.ROOT);
            if (!confirmer.confirm(Tr.t("设备工具：打开") + "\n\n" + clip(da == null ? "{}" : da.toString(), 3000), k.isEmpty() ? "dev:open" : "dev:open:" + k))
                return Tr.f("用户没有允许打开（{0} 不在前台时也会直接拒绝）", appLabel);
        }
        if ("share_file".equals(tool) && !confirmer.confirm(Tr.t("设备工具") + ": share_file\n\n" + clip(da == null ? "" : da.optString("path", ""), 3000), "dev:share_file"))
            return Tr.f("用户没有允许打开（{0} 不在前台时也会直接拒绝）", appLabel);
        if (screenReady(c, tool)) {
            boolean input = isScreenInput(tool), withRead = input && da != null && da.optBoolean("read", false);
            String title = withRead ? (Tr.t("设备工具：屏幕操控") + " + " + Tr.t("设备工具：读屏和截图")) : (input ? Tr.t("设备工具：屏幕操控") : Tr.t("设备工具：读屏和截图"));
            String hint = withRead ? (Tr.t("每次点按、滑动或输入都需要单独确认，仅本次有效。") + "\n" + Tr.t("读屏与操控分开授权，本次允许仅限这一次读屏或截图。"))
                : (input ? Tr.t("每次点按、滑动或输入都需要单独确认，仅本次有效。") : Tr.t("读屏与操控分开授权，本次允许仅限这一次读屏或截图。"));
            if (!confirmer.confirm(title + " (" + tool + ")\n\n" + hint, input ? "dev:screen_input" : "dev:screen_read"))
                return Tr.f("用户没有允许读屏和点按（{0} 不在前台时也会直接拒绝）", appLabel);
        }
        return null;
    }

    static void a11yConfirmed(Context c, String mode, boolean on, String pageVisit) {
        if (on) Consent.grant(c, Consent.DEV_ON, "1", pageVisit);
        if (mode.equals("auto") || mode.equals("on")) Consent.grant(c, Consent.DEV_A11Y, mode, pageVisit);
        if (mode.equals("on")) new Thread(() -> A11y.enable(c, 4000)).start();
    }
    static boolean on(Context c) { return Consent.on(c, Consent.DEV_ON); }
    static String a11yMode(Context c) {
        String m = Consent.get(c, Consent.DEV_A11Y);
        return "auto".equals(m) || "on".equals(m) ? m : "off";
    }
    static boolean screenReady(Context c, String tool) {
        return c != null && isScreen(tool) && on(c) && !"off".equals(a11yMode(c)) && !sp(c).getStringSet("off", new HashSet<>()).contains(tool);
    }
    static SharedPreferences sp(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    static boolean isScreen(String t) { for (String s : SCREEN) if (s.equals(t)) return true; return false; }
    static boolean isScreenRead(String t) { return "screen_read".equals(t) || "screenshot".equals(t); }
    static boolean isScreenInput(String t) { return "screen_tap".equals(t) || "screen_swipe".equals(t) || "screen_type".equals(t) || "screen_key".equals(t); }
    private static boolean known(String t) { for (String s : BASIC) if (s.equals(t)) return true; return isScreen(t); }

    // ── 设置 ─────────────────────────────────────────────────────────────
    static JSONObject status(Context c) throws Exception {
        SharedPreferences p = sp(c);
        Set<String> off = p.getStringSet("off", new HashSet<>());
        String mode = a11yMode(c);
        JSONArray tools = new JSONArray();
        for (String s : BASIC) tools.put(new JSONObject().put("name", s).put("enabled", !off.contains(s)));
        for (String s : SCREEN) tools.put(new JSONObject().put("name", s).put("enabled", !off.contains(s)).put("screen", true));
        return new JSONObject().put("ok", true).put("on", on(c)).put("protocol", PROTOCOL_VERSION)
            .put("protocolVersion", PROTOCOL_VERSION).put("buildId", BUILD_ID).put("revocationEpoch", revocationEpoch())
            .put("features", new JSONObject(serverFeaturesMap(c))).put("tools", tools)
            .put("a11y", new JSONObject().put("mode", mode).put("idle", p.getInt("a11yIdle", 10))
                .put("connected", A11y.self != null).put("canToggle", A11y.canToggle(c)).put("screenshot", Build.VERSION.SDK_INT >= 30));
    }

    static JSONObject set(Context c, JSONObject r) throws Exception {
        SharedPreferences.Editor e = sp(c).edit();
        boolean askOn = r.has("on") && r.getBoolean("on") && !on(c);
        if (r.has("on") && !r.getBoolean("on")) { Consent.revoke(c, Consent.DEV_ON); revokeAllLeases("user_disable"); }
        if (r.has("tool") && known(r.getString("tool"))) {
            Set<String> off = new HashSet<>(sp(c).getStringSet("off", new HashSet<>()));
            if (r.optBoolean("enabled", true)) off.remove(r.getString("tool")); else off.add(r.getString("tool"));
            e.putStringSet("off", off);
        }
        if (r.has("idle")) e.putInt("a11yIdle", Math.max(1, Math.min(r.getInt("idle"), 240)));
        String mode = r.optString("a11y", "");
        boolean ask = (mode.equals("auto") || mode.equals("on")) && !mode.equals(a11yMode(c));
        if ((ask || askOn) && !Priv.foreground())
            return status(c).put("ok", false).put("message", EngineMeta.currentIsCodex() ? Tr.t("请先把 Codnexture 切到前台") : Tr.t("请先把 HachiNeo 切到前台"));
        if (ask || askOn) {
            String pageVisit = PageConsent.consume(c, r.optString("pageTicket"), "dev_set", (askOn ? "1" : "0") + ":" + (ask ? mode : ""));
            try { c.startActivity(MainActivity.internal(c, MainActivity.ACTION_A11Y_OK).putExtra("mode", ask ? mode : "").putExtra("on", askOn)
                .putExtra("pageVisit", pageVisit).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception ignored) {}
        }
        if (mode.equals("off")) { Consent.revoke(c, Consent.DEV_A11Y); revokeAllLeases("user_disable"); }
        e.commit();
        JSONObject res = status(c);
        if (ask || askOn) return res.put("status", STATUS_WAITING_USER).put("executed", false).put("message", Tr.t("请在弹出的对话框里确认"));
        if (mode.equals("on")) { String why = A11y.enable(c, 4000); res = status(c); if (why != null) res.put("message", why); }
        if (mode.equals("off")) { A11y.disable(c); res = status(c); }
        return res;
    }

    static JSONObject call(Context c, JSONObject req) {
        String tool = req.optString("tool");
        JSONObject a = req.optJSONObject("args");
        if (a == null) a = new JSONObject();
        try {
            SharedPreferences p = sp(c);
            if (!on(c)) return fail(Tr.t("用户在设置里关掉了设备工具"));
            if (!known(tool)) return fail(Tr.t("没有这个设备工具：") + tool).put("status", STATUS_UNSUPPORTED).put("executed", false);
            if (p.getStringSet("off", new HashSet<>()).contains(tool)) return fail(Tr.t("用户在设置里关掉了这个工具：") + tool);
            if (isScreen(tool)) {
                if (Priv.asking() || MainActivity.guarding()) return fail(EngineMeta.currentIsCodex()
                    ? Tr.t("Codnexture 正在等用户确认一条特权命令，这会儿不能操作屏幕，稍后再试")
                    : Tr.t("HachiNeo 正在等用户确认一条特权命令，这会儿不能操作屏幕，稍后再试"));
                if ("off".equals(a11yMode(c))) return fail(Tr.t("读屏 / 点按没开：用户要在 设置 → 设备工具 里把「无障碍」改成「用时自动开」或「常开」"));
                String why = A11y.enable(c, 4000);
                if (why != null) return fail(why);
            }
            Log.i(TAG, "设备工具 " + tool);
            switch (tool) {
                case "device_status": return deviceStatus(c);
                case "notify": return notify(c, a);
                case "clipboard_read": return clipRead(c);
                case "clipboard_write": return clipWrite(c, a);
                case "open": return open(c, a);
                case "share_file": return shareFile(c, a);
                case "app_list": return appList(c, a);
                case "screen_read": return A11y.read(a.optBoolean("all", false));
                case "screen_tap": case "screen_swipe": case "screen_type": case "screen_key": {
                    boolean rd = a.optBoolean("read", false);
                    int before = rd ? A11y.arm() : 0;
                    JSONObject res;
                    try {
                        res = tool.equals("screen_tap") ? A11y.tap(a) : tool.equals("screen_swipe") ? A11y.swipe(a) : tool.equals("screen_type") ? A11y.type(a) : A11y.key(a);
                    } catch (Throwable t) { if (rd) A11y.disarm(); throw t; }
                    return rd ? A11y.withScreen(res, before) : res;
                }
                case "screenshot": return A11y.screenshot(c);
            }
            return fail(tool);
        } catch (Throwable t) {
            Log.w(TAG, "设备工具 " + tool + " 出错", t);
            try { return fail(t.getClass().getSimpleName() + ": " + t.getMessage()); } catch (Exception e) { return new JSONObject(); }
        }
    }

    static JSONObject deviceStatus(Context c) throws Exception {
        JSONObject r = new JSONObject().put("ok", true);
        Intent bat = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (bat != null) {
            int lv = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100), st = bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            r.put("battery", new JSONObject().put("percent", sc > 0 ? lv * 100 / sc : lv).put("charging", st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
                .put("temperature_c", bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0));
        }
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        Network n = cm.getActiveNetwork();
        NetworkCapabilities nc = n == null ? null : cm.getNetworkCapabilities(n);
        String type = nc == null ? "none" : nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi" : nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cellular" : nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "ethernet" : "other";
        r.put("network", new JSONObject().put("type", type).put("vpn", nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)).put("metered", cm.isActiveNetworkMetered()));
        PowerManager pm = c.getSystemService(PowerManager.class);
        r.put("screen_on", pm.isInteractive()).put("power_save", pm.isPowerSaveMode()).put("app_in_foreground", MainActivity.appForeground());
        JSONObject st = new JSONObject();
        for (String[] d : new String[][]{{"app", c.getFilesDir().getPath()}, {"shared", "/sdcard"}}) {
            try { StatFs fs = new StatFs(d[1]); st.put(d[0] + "_free_gb", Math.round(fs.getAvailableBytes() / 1e8) / 10.0); } catch (Exception ignored) {}
        }
        return r.put("storage", st).put("device", Build.MANUFACTURER + " " + Build.MODEL).put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
            .put("accessibility", A11y.self != null ? "connected" : a11yMode(c));
    }

    private static void channel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CH) == null)
            nm.createNotificationChannel(new NotificationChannel(CH, EngineMeta.currentIsCodex() ? Tr.t("Codex 发的通知") : Tr.t("Antigravity 发的通知"), NotificationManager.IMPORTANCE_DEFAULT));
    }
    static boolean notifyUsable(boolean enabled, int channelImportance) { return enabled && channelImportance != NotificationManager.IMPORTANCE_NONE; }
    static String notifyGuardError(boolean enabled, int channelImportance) {
        if (notifyUsable(enabled, channelImportance)) return null;
        if (channelImportance == NotificationManager.IMPORTANCE_NONE && enabled)
            return EngineMeta.currentIsCodex() ? Tr.t("系统设置里关掉了「Codex 发的通知」这个通知类别") : Tr.t("系统设置里关掉了「Antigravity 发的通知」这个通知类别");
        return Tr.t("系统设置里关掉了本应用的通知");
    }
    static String launchGuardError(boolean enabled, int channelImportance) {
        if (notifyUsable(enabled, channelImportance)) return null;
        return EngineMeta.currentIsCodex()
            ? Tr.t("Codnexture 在后台，安卓不让直接弹出界面；系统里通知又被关掉了，打开请求送不到你面前。请先打开应用再试，或在系统设置里允许通知")
            : Tr.t("HachiNeo 在后台，安卓不让直接弹出界面；系统里通知又被关掉了，打开请求送不到你面前。请先打开应用再试，或在系统设置里允许通知");
    }
    static String launchFallbackShown(boolean enabled, int channelImportance) { return launchGuardError(enabled, channelImportance) == null ? "notification" : null; }
    private static int channelImportance(NotificationManager nm) {
        NotificationChannel ch = nm.getNotificationChannel(CH);
        return ch == null ? NotificationManager.IMPORTANCE_DEFAULT : ch.getImportance();
    }
    private static JSONObject notifyBlocked(Context c) throws Exception {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        String err = notifyGuardError(nm.areNotificationsEnabled(), channelImportance(nm));
        return err == null ? null : fail(err);
    }

    private static JSONObject notify(Context c, JSONObject a) throws Exception {
        String title = a.optString("title", "").trim(), text = a.optString("text", "").trim();
        if (title.isEmpty() && text.isEmpty()) return fail(Tr.t("title 和 text 至少给一个"));
        channel(c);
        JSONObject blocked = notifyBlocked(c);
        if (blocked != null) return blocked;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        PendingIntent pi = PendingIntent.getActivity(c, 60, new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        int id = noteId.getAndIncrement();
        String engineName = EngineMeta.currentEngineDisplayName();
        nm.notify(id, new Notification.Builder(c, CH).setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title.isEmpty() ? engineName : clip(title, 200)).setContentText(clip(text, 1000))
            .setStyle(new Notification.BigTextStyle().bigText(clip(text, 4000))).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(new Notification.Builder(c, CH).setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle(engineName).build())
            .setContentIntent(pi).setAutoCancel(true).build());
        return new JSONObject().put("ok", true).put("id", id);
    }

    private static <T> T onMain(java.util.concurrent.Callable<T> f) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) return f.call();
        AtomicReference<T> out = new AtomicReference<>();
        AtomicReference<Exception> err = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger st = new java.util.concurrent.atomic.AtomicInteger();
        new Handler(Looper.getMainLooper()).post(() -> {
            if (!st.compareAndSet(0, 1)) return;
            try { out.set(f.call()); } catch (Exception e) { err.set(e); }
            done.countDown();
        });
        if (!done.await(5, TimeUnit.SECONDS)) {
            if (st.compareAndSet(0, 2)) throw new Exception("timeout");
            if (!done.await(10, TimeUnit.SECONDS)) throw new Exception("timeout");
        }
        if (err.get() != null) throw err.get();
        return out.get();
    }

    static JSONObject clipRead(Context c) throws Exception {
        String s = onMain(() -> {
            ClipboardManager cm = c.getSystemService(ClipboardManager.class);
            ClipData d = cm.getPrimaryClip();
            if (d == null || d.getItemCount() == 0) return null;
            CharSequence t = d.getItemAt(0).coerceToText(c);
            return t == null ? "" : t.toString();
        });
        if (s == null) return fail(MainActivity.appForeground() ? Tr.t("剪贴板是空的")
            : (EngineMeta.currentIsCodex() ? Tr.t("安卓不让后台应用读剪贴板：要读的话，请用户先切回 Codnexture") : Tr.t("安卓不让后台应用读剪贴板：要读的话，请用户先切回 HachiNeo")));
        return new JSONObject().put("ok", true).put("text", clip(s, 20000));
    }

    static JSONObject clipWrite(Context c, JSONObject a) throws Exception {
        String text = a.optString("text", "");
        if (text.length() > 200000) return fail(Tr.f("太长了（{0} 字），剪贴板一次最多放 20 万字", text.length()));
        onMain(() -> { c.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(EngineMeta.currentEngineDisplayName(), text)); return null; });
        return new JSONObject().put("ok", true).put("chars", text.length());
    }

    private static JSONObject appList(Context c, JSONObject a) throws Exception {
        String q = a.optString("query", "").toLowerCase();
        PackageManager pm = c.getPackageManager();
        List<ResolveInfo> l = pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (ResolveInfo ri : l) {
            String pkg = ri.activityInfo.packageName, label = String.valueOf(ri.loadLabel(pm));
            if (!seen.add(pkg)) continue;
            if (!q.isEmpty() && !pkg.toLowerCase().contains(q) && !label.toLowerCase().contains(q)) continue;
            out.put(new JSONObject().put("label", label).put("package", pkg));
        }
        return new JSONObject().put("ok", true).put("apps", out);
    }

    private static boolean isValidPort(String port) {
        if (port == null || port.isEmpty() || port.length() > 5) return false;
        int val = 0;
        for (int i = 0; i < port.length(); i++) {
            char pc = port.charAt(i);
            if (pc < '0' || pc > '9') return false;
            val = val * 10 + (pc - '0');
        }
        return val >= 1 && val <= 65535;
    }

    static boolean isSafeHttpUrl(String u) {
        if (u == null || u.isEmpty()) return false;
        for (int i = 0; i < u.length(); i++) if (u.charAt(i) <= 0x20 || u.charAt(i) == 0x7f || Character.isWhitespace(u.charAt(i))) return false;
        int sep = u.indexOf("://");
        if (sep <= 0) return false;
        String scheme = u.substring(0, sep);
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) return false;
        int authStart = sep + 3, authEnd = u.length();
        for (int i = authStart; i < u.length(); i++) {
            char c = u.charAt(i);
            if (c == '/' || c == '?' || c == '#') { authEnd = i; break; }
            if (c == '\\' || c == '%') return false;
        }
        String auth = u.substring(authStart, authEnd);
        if (auth.isEmpty() || auth.indexOf('@') >= 0) return false;
        String host;
        if (auth.charAt(0) == '[') {
            int rb = auth.indexOf(']');
            if (rb <= 1) return false;
            for (int i = 1; i < rb; i++) {
                char hc = auth.charAt(i);
                if (!((hc >= '0' && hc <= '9') || (hc >= 'a' && hc <= 'f') || (hc >= 'A' && hc <= 'F') || hc == ':' || hc == '.')) return false;
            }
            host = auth.substring(0, rb + 1);
            if (rb + 1 < auth.length() && (auth.charAt(rb + 1) != ':' || !isValidPort(auth.substring(rb + 2)))) return false;
        } else {
            int colon = auth.indexOf(':');
            host = colon >= 0 ? auth.substring(0, colon) : auth;
            if (colon >= 0 && !isValidPort(auth.substring(colon + 1))) return false;
        }
        return !host.isEmpty() && !".".equals(host);
    }

    static Uri safeHttpUri(String u) {
        if (!isSafeHttpUrl(u)) return null;
        Uri uri = Uri.parse(u);
        String scheme = uri.getScheme(), auth = uri.getEncodedAuthority(), host = uri.getHost();
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) return null;
        if (uri.getUserInfo() != null || (auth != null && auth.indexOf('@') >= 0)) return null;
        return (host == null || host.isEmpty() || ".".equals(host)) ? null : uri;
    }

    static JSONObject openUrl(Context c, String u) throws Exception {
        Uri uri = safeHttpUri(u);
        return uri == null ? fail(Tr.t("url 只收 http / https")) : launch(c, new Intent(Intent.ACTION_VIEW, uri), uri.getScheme() + "://" + uri.getHost());
    }

    private static JSONObject open(Context c, JSONObject a) throws Exception {
        String kind = a.optString("kind"), what;
        Intent i;
        switch (kind) {
            case "url":
                Uri uri = safeHttpUri(a.optString("url"));
                if (uri == null) return fail(Tr.t("url 只收 http / https"));
                i = new Intent(Intent.ACTION_VIEW, uri); what = uri.getScheme() + "://" + uri.getHost(); break;
            case "map": i = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(a.optString("query")))); what = a.optString("query"); break;
            case "dial": i = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(a.optString("number")))); what = a.optString("number"); break;
            case "email": i = new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(a.optString("to"), "@,.+-_"))).putExtra(Intent.EXTRA_SUBJECT, a.optString("subject")).putExtra(Intent.EXTRA_TEXT, a.optString("body")); what = a.optString("to"); break;
            case "sms": i = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(a.optString("number")))).putExtra("sms_body", a.optString("body")); what = a.optString("number"); break;
            case "calendar_event":
                i = new Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI).putExtra(CalendarContract.Events.TITLE, a.optString("title"))
                    .putExtra(CalendarContract.Events.DESCRIPTION, a.optString("description")).putExtra(CalendarContract.Events.EVENT_LOCATION, a.optString("location"))
                    .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, a.optBoolean("all_day", false));
                long b = time(a.optString("start")), e = time(a.optString("end"));
                if (b > 0) i.putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, b);
                if (e > 0) i.putExtra(CalendarContract.EXTRA_EVENT_END_TIME, e);
                what = a.optString("title"); break;
            case "alarm": i = new Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, a.optInt("hour")).putExtra(AlarmClock.EXTRA_MINUTES, a.optInt("minute")).putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label")); what = a.optInt("hour") + ":" + a.optInt("minute"); break;
            case "timer": i = new Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, a.optInt("seconds")).putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label")); what = a.optInt("seconds") + "s"; break;
            case "share_text": i = Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, a.optString("text")), null); what = Tr.t("分享文字"); break;
            case "app":
                i = c.getPackageManager().getLaunchIntentForPackage(a.optString("package"));
                if (i == null) return fail(Tr.t("没装这个应用，或者它没有启动入口：") + a.optString("package"));
                what = a.optString("package"); break;
            default: return fail(Tr.t("kind 只能是 url / map / dial / email / sms / calendar_event / alarm / timer / share_text / app"));
        }
        return launch(c, i, what);
    }

    private static long time(String s) {
        if (s == null || s.isEmpty()) return 0;
        try { return java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli(); } catch (Exception ignored) {}
        try { return java.time.LocalDateTime.parse(s).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(); } catch (Exception ignored) {}
        try { return java.time.LocalDate.parse(s).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(); } catch (Exception ignored) {}
        return 0;
    }

    private static JSONObject shareFile(Context c, JSONObject a) throws Exception {
        if (!Priv.foreground()) return fail(EngineMeta.currentIsCodex() ? Tr.t("请先把 Codnexture 切到前台") : Tr.t("请先把 HachiNeo 切到前台"));
        File f = new File(a.optString("path"));
        if (!f.isFile()) return fail(Tr.t("文件不存在：") + f);
        try { f = Share.shareable(c, f); } catch (Exception e) { return fail(e.getMessage()); }
        Uri u = Share.uriFor(c, f);
        if (u == null) return fail(Tr.t("这个文件不能分享：") + f);
        String mime = a.optString("mime", ""); if (mime.isEmpty()) mime = Share.mimeOf(f);
        Intent send = new Intent(Intent.ACTION_SEND).setType(Share.sendMime(mime)).putExtra(Intent.EXTRA_STREAM, u)
            .putExtra(Intent.EXTRA_SUBJECT, f.getName()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(f.getName(), u));
        return launch(c, Intent.createChooser(send, f.getName()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), f.getName());
    }

    private static JSONObject launch(Context c, Intent i, String what) throws Exception {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (i.getComponent() == null && i.resolveActivity(c.getPackageManager()) == null && !Intent.ACTION_CHOOSER.equals(i.getAction()))
            return fail(Tr.t("这台设备上没有能处理它的应用"));
        if (MainActivity.appForeground() || A11y.self != null) {
            try { c.startActivity(i); return new JSONObject().put("ok", true).put("shown", "opened").put("status", STATUS_PREFILLED).put("executed", false); }
            catch (ActivityNotFoundException e) { return fail(Tr.t("这台设备上没有能处理它的应用")); }
            catch (Exception ignored) { }
        }
        channel(c);
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        boolean enabled = nm.areNotificationsEnabled();
        int importance = channelImportance(nm);
        String launchErr = launchGuardError(enabled, importance);
        if (launchErr != null) return fail(launchErr);
        int id = noteId.getAndIncrement();
        PendingIntent pi = PendingIntent.getActivity(c, 700 + Math.floorMod(id, 50), i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(id, new Notification.Builder(c, CH).setSmallIcon(android.R.drawable.ic_menu_send)
            .setContentTitle(EngineMeta.currentIsCodex() ? Tr.t("Codex 想打开：") : Tr.t("Antigravity 想打开："))
            .setContentText(clip(what, 200)).setContentIntent(pi).setAutoCancel(true).setTimeoutAfter(10 * 60_000).build());
        return new JSONObject().put("ok", true).put("shown", launchFallbackShown(enabled, importance)).put("status", STATUS_WAITING_USER).put("executed", false)
            .put("message", EngineMeta.currentIsCodex() ? Tr.t("Codnexture 在后台，安卓不让直接弹出界面：已发通知，用户点了才会打开") : Tr.t("HachiNeo 在后台，安卓不让直接弹出界面：已发通知，用户点了才会打开"));
    }

    private static String clip(String s, int n) { return s == null ? "" : s.length() > n ? s.substring(0, n) + "…" : s; }
    private static JSONObject fail(String m) throws Exception { return new JSONObject().put("ok", false).put("message", m); }
}
