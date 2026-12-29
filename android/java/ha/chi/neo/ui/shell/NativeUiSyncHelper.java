package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.drawer.SessionDrawerView;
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
import java.util.concurrent.RejectedExecutionException;

/**
 * 同步主力 ccapp-ui.json（topbar / msgActs / extImg）、账户登录态、更新角标与本地头像昵称到原生主页。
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
    private final Handler ui;
    private final ExecutorService io;
    private final Runnable refreshAccountHook;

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
        this.ui = new Handler(Looper.getMainLooper());
        this.io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "native-ui-sync");
            t.setDaemon(true);
            return t;
        });
        this.refreshAccountHook = () -> submitIo(this::refreshAccountStateSync);
        applyStoredProfile(UiPrefsStore.getString(act, "cc.profile", ""));
        applyUiJson(UiPrefsStore.getUiJson(act));
    }

    /** Pure-JVM test constructor verifying synchronous language-switch emission without Looper/HTTP. */
    NativeUiSyncHelper(Listener listener, Runnable refreshAccountHook) {
        this.act = null;
        this.drawer = null;
        this.chatView = null;
        this.listener = listener;
        this.ui = null;
        this.io = null;
        this.refreshAccountHook = refreshAccountHook;
    }

    void seedAccountStateForTest(boolean loginMode, Boolean loggedIn, int updateCount) {
        this.loginMode = loginMode;
        this.loggedIn = loggedIn;
        this.updateCount = Math.max(0, updateCount);
    }

    static Map<String, Object> buildAccentUiPatch(String hex) {
        return NativeThemeSegHelper.buildAccentUiPatch(hex);
    }

    /** 兼容入口：强调色同步已下沉至 NativeThemeSegHelper（断开 NativeThemeDialog -> NativeUiSyncHelper 环边）。 */
    static void syncAccentAsync(Context ctx, String hex) {
        NativeThemeSegHelper.syncAccentAsync(ctx, hex);
    }

    private record AccountLoginSnap(boolean loginMode, Boolean loggedIn, String email) {}

    private void submitIo(Runnable task) {
        if (destroyed || io == null || io.isShutdown()) return;
        try { io.execute(task); }
        catch (RejectedExecutionException ignored) { /* 销毁阶段忽略异步同步任务 */ }
    }

    void refreshAll() {
        if (destroyed) return;
        final long uiGenBefore = UiPrefsStore.uiEditGeneration();
        submitIo(() -> {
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
                    UiPrefsStore.applyRemoteUiJsonIfUnchanged(act, merged, uiGenBefore);
                });
            }
            postAccountState(tri.second(), tri.third());
        });
    }

    void onLanguageChanged() {
        if (destroyed) return;
        Runnable emit = () -> {
            if (!destroyed && listener != null) {
                listener.onAccountMenuStateChanged(loginMode, loggedIn, updateCount);
            }
        };
        if (ui == null || Looper.myLooper() == Looper.getMainLooper()) emit.run();
        else ui.post(emit);
        refreshAccountState();
    }

    void refreshAccountState() {
        if (!destroyed && refreshAccountHook != null) refreshAccountHook.run();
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

    void confirmLogout(NativeTheme theme) {
        if (destroyed) return;
        ThemeCompactDialog.showConfirm(
            act, theme, NativeTheme.t("退出登录"),
            NativeTheme.isCodex() ? NativeTheme.t("退出这台设备上的 ChatGPT / Codex 账户登录？") : NativeTheme.t("退出这台设备上的 Google Antigravity 账户登录？"),
            NativeTheme.t("退出登录"), true, this::performLogout);
    }

    private void performLogout() {
        submitIo(() -> {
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
            if (m.containsKey("topbar") && m.get("topbar") instanceof Map<?, ?>) {
                applyTopbarObject(m.get("topbar"));
            }
            chatView.applyMsgActs(m.get("msgActs"));
            applyExtImgSetting(MiniJson.str(m, "extImg", ""));
        } catch (RuntimeException ignored) { /* ignore invalid ui json */ }
    }

    void applyUiChange(String key, Object val) {
        if ("topbar".equals(key)) {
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
        if (ui != null) ui.removeCallbacksAndMessages(null);
        if (io != null) io.shutdownNow();
    }
}
