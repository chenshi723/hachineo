package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.drawer.SessionDrawerView;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.UiPrefsCodec;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.net.ParallelNet;
import ha.chi.neo.ui.theme.AccentAdjuster;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiToast;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 同步主力 ccapp-ui.json（navPins / topbar）、账户登录态、更新角标与本地头像昵称到原生主页。
 */
final class NativeUiSyncHelper {
    interface Listener {
        void onAccountMenuStateChanged(boolean loginMode, Boolean loggedIn, int updateCount);
        void onLoggedOut();
    }

    private final Activity act;
    private final SessionDrawerView drawer;
    private final NativeChatView chatView;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "native-ui-sync");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean destroyed;
    private volatile boolean loginMode;
    private volatile Boolean loggedIn;
    private volatile String loginEmail = "";
    private volatile int updateCount;

    NativeUiSyncHelper(Activity act, SessionDrawerView drawer, NativeChatView chatView, Listener listener) {
        this.act = act;
        this.drawer = drawer;
        this.chatView = chatView;
        this.listener = listener;
        applyStoredProfile(UiPrefsStore.getString(act, "cc.profile", ""));
        applyUiJson(UiPrefsStore.getUiJson(act));
    }

    private static final ExecutorService ACCENT_SYNC_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "native-accent-sync");
        t.setDaemon(true);
        return t;
    });

    static Map<String, Object> buildAccentUiPatch(String hex) {
        String norm = AccentAdjuster.normalizeHex6(hex);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("accent", norm.isEmpty() ? null : norm);
        return payload;
    }

    /** 同步原生外观选择器改过的强调色到 surfacePrefs("cc.ui") 与网关 /api/ui，防止冷启动 uiSync() 回滚。 */
    static void syncAccentAsync(Context ctx, String hex) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        Context reqCtx = app != null ? app : ctx;
        String norm = AccentAdjuster.normalizeHex6(hex);
        String merged = UiPrefsCodec.mergeUiJsonWithAccent(UiPrefsStore.getUiJson(reqCtx), norm);
        UiPrefsStore.putString(reqCtx, "cc.ui", merged);
        Map<String, Object> payload = buildAccentUiPatch(norm);
        ACCENT_SYNC_IO.execute(() -> DevBridgeClient.postJsonWithAutoRefresh(reqCtx, "/api/ui", payload, 8000));
    }

    private record AccountLoginSnap(boolean loginMode, Boolean loggedIn, String email) {}

    void refreshAll() {
        if (destroyed) return;
        io.execute(() -> {
            if (destroyed) return;
            AccountLoginSnap curSnap = new AccountLoginSnap(loginMode, loggedIn, loginEmail);
            int curUpd = updateCount;
            var tri = ParallelNet.triple(
                () -> DevBridgeClient.getJsonWithAutoRefresh(act, "/api/ui"), () -> new DevBridgeClient.FetchResult(false, 0, "", "", "?"),
                () -> fetchAccountLoginSnap(curSnap), () -> curSnap,
                () -> fetchUpdateCount(curUpd), () -> curUpd);
            DevBridgeClient.FetchResult uiRes = tri.first();
            if (uiRes != null && uiRes.ok() && !uiRes.body().isEmpty()) {
                String body = uiRes.body();
                ui.post(() -> {
                    if (destroyed) return;
                    String accentPref = NativeHostBridge.readUiPrefs(act).get(ThemePrefs.KEY_ACCENT);
                    String merged = UiPrefsCodec.mergeUiJsonWithAccent(body, accentPref);
                    UiPrefsStore.putString(act, "cc.ui", merged);
                });
            }
            postAccountState(tri.second(), tri.third());
        });
    }

    void refreshAccountState() {
        if (destroyed) return;
        io.execute(this::refreshAccountStateSync);
    }

    private void refreshAccountStateSync() {
        if (destroyed) return;
        AccountLoginSnap curSnap = new AccountLoginSnap(loginMode, loggedIn, loginEmail);
        int curUpd = updateCount;
        var pair = ParallelNet.pair(
            () -> fetchAccountLoginSnap(curSnap), () -> curSnap,
            () -> fetchUpdateCount(curUpd), () -> curUpd);
        postAccountState(pair.first(), pair.second());
    }

    private AccountLoginSnap fetchAccountLoginSnap(AccountLoginSnap fallback) {
        if (destroyed) return fallback;
        DevBridgeClient.FetchResult stRes = DevBridgeClient.getJsonWithAutoRefresh(act, "/api/status");
        boolean nextLoginMode = fallback.loginMode();
        Boolean nextLogged = fallback.loggedIn();
        String nextEmail = fallback.email();
        if (stRes.ok() && !stRes.body().isEmpty()) {
            try {
                Map<String, Object> st = MiniJson.asObj(MiniJson.parse(stRes.body()));
                nextLoginMode = "login".equals(MiniJson.str(st, "keyMode", ""));
                if (nextLoginMode) {
                    Map<String, Object> auth = MiniJson.asObj(st.get("auth"));
                    if (!auth.isEmpty() && !MiniJson.bool(auth, "unknown", false)) {
                        nextLogged = MiniJson.bool(auth, "loggedIn", false);
                    }
                    DevBridgeClient.FetchResult ls = DevBridgeClient.getJsonWithAutoRefresh(act, "/api/login/status");
                    if (ls.ok() && !ls.body().isEmpty()) {
                        Map<String, Object> lm = MiniJson.asObj(MiniJson.parse(ls.body()));
                        if (!MiniJson.bool(lm, "unknown", false)) {
                            nextLogged = MiniJson.bool(lm, "loggedIn", false);
                        }
                        nextEmail = Boolean.TRUE.equals(nextLogged) ? MiniJson.str(lm, "email", nextEmail) : "";
                    }
                } else {
                    nextLogged = null;
                    nextEmail = "";
                }
            } catch (RuntimeException ignored) { /* malformed status json */ }
        }
        return new AccountLoginSnap(nextLoginMode, nextLogged, nextEmail);
    }

    private int fetchUpdateCount(int fallback) {
        if (destroyed) return fallback;
        int nextUpd = fallback;
        DevBridgeClient.FetchResult updRes = DevBridgeClient.getJsonWithAutoRefresh(act, "/api/app/upd_status");
        if (updRes.ok() && !updRes.body().isEmpty()) {
            try {
                Map<String, Object> um = MiniJson.asObj(MiniJson.parse(updRes.body()));
                int count = 0;
                for (Object o : MiniJson.asArr(um.get("items"))) {
                    String s = MiniJson.str(MiniJson.asObj(o), "state", "");
                    if ("available".equals(s) || "ready".equals(s)) count++;
                }
                nextUpd = count;
            } catch (RuntimeException ignored) { /* ignore update status parse error */ }
        }
        return nextUpd;
    }

    private void postAccountState(AccountLoginSnap snap, int nextUpd) {
        if (destroyed || snap == null) return;
        ui.post(() -> {
            if (destroyed) return;
            loginMode = snap.loginMode();
            loggedIn = snap.loggedIn();
            loginEmail = snap.email();
            updateCount = nextUpd;
            applyStoredProfile(UiPrefsStore.getString(act, "cc.profile", ""));
            if (listener != null) listener.onAccountMenuStateChanged(loginMode, loggedIn, updateCount);
        });
    }

    void saveNavPins(List<String> pins) {
        if (destroyed || pins == null) return;
        io.execute(() -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("navPins", pins);
            DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(act, "/api/ui", payload, 8000);
            if (r.ok()) {
                try {
                    Map<String, Object> cur = new LinkedHashMap<>(
                        MiniJson.asObj(MiniJson.parse(UiPrefsStore.getUiJson(act))));
                    cur.put("navPins", pins);
                    UiPrefsStore.putString(act, "cc.ui", JsonWriter.stringify(cur));
                } catch (RuntimeException ignored) { /* fallback ok */ }
            }
        });
    }

    void confirmLogout(NativeTheme theme) {
        if (destroyed) return;
        ThemeCompactDialog.showConfirm(
            act, theme, NativeTheme.t("退出登录"),
            NativeTheme.isCodex() ? NativeTheme.t("退出这台设备上的 ChatGPT / Codex 账户登录？") : NativeTheme.t("退出这台设备上的 Google Antigravity 账户登录？"),
            NativeTheme.t("退出登录"), true, this::performLogout);
    }

    private void performLogout() {
        io.execute(() -> {
            DevBridgeClient.FetchResult r = DevBridgeClient.postJsonWithAutoRefresh(act, "/api/login/logout", Map.of(), 15000);
            boolean ok = r.ok();
            String msg = "";
            if (!r.body().isEmpty()) {
                try {
                    Map<String, Object> m = MiniJson.asObj(MiniJson.parse(r.body()));
                    ok = MiniJson.bool(m, "ok", ok);
                    msg = MiniJson.str(m, "output", MiniJson.str(m, "message", ""));
                } catch (RuntimeException ignored) { /* use http status */ }
            }
            final boolean finalOk = ok;
            final String finalMsg = msg.isEmpty() ? (r.error() == null ? "" : r.error()) : msg;
            ui.post(() -> {
                if (destroyed) return;
                if (finalOk) {
                    loggedIn = false;
                    loginEmail = "";
                    UiToast.show(act, chatView.currentTheme(), NativeTheme.t("已退出登录"));
                    applyStoredProfile(UiPrefsStore.getString(act, "cc.profile", ""));
                    if (listener != null) {
                        listener.onAccountMenuStateChanged(loginMode, false, updateCount);
                        listener.onLoggedOut();
                    }
                    refreshAccountState();
                } else {
                    UiToast.show(act, chatView.currentTheme(), NativeTheme.f("退出失败：{0}", finalMsg));
                }
            });
        });
    }

    void applyStoredProfile(String json) {
        String customName = "", avatar = "";
        if (json != null && !json.isEmpty()) {
            try {
                Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
                customName = MiniJson.str(m, "name", "").trim();
                avatar = MiniJson.str(m, "av", "").trim();
            } catch (RuntimeException ignored) { /* ignore malformed profile */ }
        }
        String fallback = "";
        if (!loginEmail.isEmpty()) {
            int at = loginEmail.indexOf('@');
            fallback = at > 0 ? loginEmail.substring(0, at) : loginEmail;
        }
        String display = !customName.isEmpty() ? customName
            : (!fallback.isEmpty() ? fallback : NativeHostBridge.appLabel());
        drawer.setAccountProfile(display, avatar);
    }

    void applyUiJson(String json) {
        if (json == null || json.isEmpty()) return;
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
            if (m.containsKey("navPins") && m.get("navPins") instanceof List<?> raw) {
                drawer.setNavPins(toStringList(raw));
            }
            if (m.containsKey("topbar") && m.get("topbar") instanceof Map<?, ?>) {
                applyTopbarObject(m.get("topbar"));
            }
            chatView.applyMsgActs(m.get("msgActs"));
            applyExtImgSetting(MiniJson.str(m, "extImg", ""));
        } catch (RuntimeException ignored) { /* ignore invalid ui json */ }
    }

    void applyUiChange(String key, Object val) {
        if ("navPins".equals(key) && val instanceof List<?> raw) {
            drawer.setNavPins(toStringList(raw));
        } else if ("topbar".equals(key)) {
            applyTopbarObject(val);
        } else if ("msgActs".equals(key)) {
            chatView.applyMsgActs(val);
        } else if ("extImg".equals(key)) {
            applyExtImgSetting(val == null ? "" : String.valueOf(val));
        }
    }

    private void applyExtImgSetting(String rawExtImg) {
        boolean extAuto = NativeImageLoader.isExtImgAuto(rawExtImg);
        boolean wasAuto = chatView.imageLoader().isExtImgAuto();
        chatView.imageLoader().setExtImgAuto(extAuto);
        if (extAuto && !wasAuto) chatView.refreshExternalImages();
    }

    private void applyTopbarObject(Object val) {
        Map<String, Object> tb = MiniJson.asObj(val);
        chatView.applyTopbarConfig(
            toStringList(MiniJson.asArr(tb.get("order"))),
            toStringList(MiniJson.asArr(tb.get("pin"))),
            toStringList(MiniJson.asArr(tb.get("off")))
        );
    }

    private static List<String> toStringList(List<?> raw) {
        List<String> out = new ArrayList<>(raw.size());
        for (Object o : raw) if (o != null) out.add(String.valueOf(o));
        return out;
    }

    void destroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        io.shutdownNow();
    }
}
