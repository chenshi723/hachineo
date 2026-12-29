package ha.chi.neo.ui.web;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupWindow;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.ToolBrowserPolicy;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.ThemeDialogControls;
import ha.chi.neo.ui.theme.UiCopy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.SoftReference;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * 停靠完整 Chromium WebView 的配置、安全拦截、外链确认、受管弹窗（防炸弹/防泄漏）、Eruda 调试与元素拾取辅助。
 * - 不挂任何 JS 桥，封死 127.0.0.2、网关端口、*.hachineo.invalid、file:// 与 content://；
 * - Eruda 与 cc-pick.js 仅从签名 APK 只读 assets/app/web/vendor/ 异步读取，绝不读应用可写目录。
 */
public final class BrowserWebViewHelper {
    private static final int MAX_DIALOG_MSG = 2000;
    private static final int MAX_PROMPT_DEF = 1000;
    private static final int MAX_EXT_URL = 300;
    private static final int MAX_EXT_PATH = 96;
    private static final int MAX_RAPID_JS = 4;
    private static final long RAPID_JS_WINDOW_MS = 2500L;
    private static volatile Handler uiHandler;
    private static Handler ui() { if (uiHandler == null) uiHandler = new Handler(Looper.getMainLooper()); return uiHandler; }
    private static final ExecutorService ASSET_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "native-browser-assets"); t.setDaemon(true); return t;
    });
    private static volatile SoftReference<String> cachedEruda = new SoftReference<>(null);
    private static volatile SoftReference<String> cachedPick = new SoftReference<>(null);

    private BrowserWebViewHelper() {}

    /** 纯 JVM 可测：JsResult 原子单次结算闸门（先结算后关窗，消除 dismissAll 双结算与 dismiss 异常死锁）。 */
    public static final class JsGate {
        private final Runnable onConfirm, onCancel, onDismissWin, onSettled;
        private final boolean isAlert;
        private boolean settled;

        public JsGate(boolean isAlert, Runnable onConfirm, Runnable onCancel, Runnable onDismissWin, Runnable onSettled) {
            this.isAlert = isAlert; this.onConfirm = onConfirm; this.onCancel = onCancel;
            this.onDismissWin = onDismissWin; this.onSettled = onSettled;
        }

        public boolean isSettled() { return settled; }
        public void confirmAndDismiss() { settle(true, true); }
        public void cancelAndDismiss() { settle(false, true); }
        public void onDismissed() { settle(isAlert, false); }
        public void dismissForTeardown() { settle(false, true); }

        private void settle(boolean confirm, boolean closeWin) {
            if (!settled) {
                settled = true;
                if (onSettled != null) onSettled.run();
                Runnable r = confirm ? onConfirm : onCancel;
                if (r != null) { try { r.run(); } catch (RuntimeException ignored) { /* WebView 已销毁忽略 */ } }
            }
            if (closeWin && onDismissWin != null) {
                try { onDismissWin.run(); } catch (RuntimeException ignored) { /* 窗口销毁期忽略 */ }
            }
        }
    }

    /** 面板级弹窗托管器：防 Activity 销毁后 BadTokenException、防渲染死锁、防 JS alert 炸弹。 */
    static final class DialogHost {
        private final Context ctx;
        private final Set<Dialog> openDialogs = new LinkedHashSet<>();
        private final Set<PopupWindow> openPopups = new LinkedHashSet<>();
        private final Set<JsGate> pendingJs = new LinkedHashSet<>();
        private long lastJsClosedAt;
        private int rapidJsCount;
        private boolean closed;

        DialogHost(Context ctx) { this.ctx = ctx; }

        boolean canShow() { return !closed && ThemeDialogControls.isContextUsable(ctx); }
        void resetFloodCounter() { rapidJsCount = 0; }
        void reopen() { closed = false; }

        void showManaged(Dialog dlg, Runnable onDismissExtra) {
            if (!canShow() || dlg == null) { if (onDismissExtra != null) onDismissExtra.run(); return; }
            openDialogs.add(dlg);
            dlg.setOnDismissListener(d -> { openDialogs.remove(d); if (onDismissExtra != null) onDismissExtra.run(); });
            if (!ThemeDialogControls.safeShow(dlg, ctx)) { openDialogs.remove(dlg); if (onDismissExtra != null) onDismissExtra.run(); }
        }

        void showManagedPopup(PopupWindow pop, BooleanSupplier showAction) {
            if (!canShow() || pop == null || showAction == null) return;
            openPopups.add(pop); pop.setOnDismissListener(() -> openPopups.remove(pop));
            try { if (!showAction.getAsBoolean()) openPopups.remove(pop); } catch (RuntimeException e) { openPopups.remove(pop); }
        }

        void dismissPopups() {
            for (PopupWindow p : new ArrayList<>(openPopups)) ThemeDialogControls.safeDismiss(p);
            openPopups.clear();
        }

        void dismissAll() {
            closed = true; dismissPopups();
            for (JsGate g : new ArrayList<>(pendingJs)) g.dismissForTeardown();
            pendingJs.clear();
            for (Dialog d : new ArrayList<>(openDialogs)) ThemeDialogControls.safeDismiss(d);
            openDialogs.clear();
        }

        void showJsDialog(
            NativeTheme theme, String previewName, String url, String msg,
            boolean isAlert, String promptDefault, JsResult res, JsPromptResult promptRes
        ) {
            if (!canShow() || !pendingJs.isEmpty()) { settle(res, isAlert); return; }
            long now = SystemClock.uptimeMillis();
            if (lastJsClosedAt > 0 && now - lastJsClosedAt <= RAPID_JS_WINDOW_MS) {
                if (++rapidJsCount >= MAX_RAPID_JS) { settle(res, isAlert); return; }
            } else rapidJsCount = 0;
            String prefix = previewName != null && !previewName.isEmpty()
                ? NativeTheme.f("下面是预览中的网页（{0}）弹出的，不是 HachiNeo 在问：", previewName).replace("HachiNeo", NativeTheme.appLabel()) + "\n\n" : "";
            String title = previewName != null && !previewName.isEmpty() ? previewName : cap(ToolBrowserPolicy.safeDisplayOrigin(url), 120);
            ThemeCompactDialog dlg = ThemeCompactDialog.create(ctx, theme, title);
            NativeTheme t = dlg.theme();
            dlg.addMessage(prefix + cap(msg == null ? "" : msg, MAX_DIALOG_MSG));
            EditText input = null;
            if (promptRes != null) {
                input = ThemeCompactDialog.makeStyledInput(ctx, t, null, cap(promptDefault == null ? "" : promptDefault, MAX_PROMPT_DEF));
                input.setSingleLine(false); input.setMaxLines(4);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                ilp.topMargin = t.dp(10);
                dlg.body().addView(input, ilp);
            }
            EditText finalInput = input;
            JsGate[] ref = new JsGate[1];
            JsGate gate = new JsGate(
                isAlert,
                () -> {
                    if (promptRes != null) promptRes.confirm(finalInput != null ? finalInput.getText().toString() : "");
                    else res.confirm();
                },
                res::cancel,
                () -> ThemeDialogControls.safeDismiss(dlg.dialog()),
                () -> { pendingJs.remove(ref[0]); lastJsClosedAt = SystemClock.uptimeMillis(); }
            );
            ref[0] = gate;
            pendingJs.add(gate);
            if (!isAlert) dlg.addFooterButton(UiCopy.cancel(), "ghost", gate::cancelAndDismiss);
            dlg.addFooterButton(UiCopy.confirm(), "primary", gate::confirmAndDismiss);
            dlg.dialog().setOnCancelListener(d -> gate.onDismissed());
            showManaged(dlg.dialog(), gate::onDismissed);
        }

        void confirmOpenExternal(NativeTheme theme, String rawUrl, boolean offlinePreview, Runnable onFailed) {
            Intent intent = sanitizeExternalIntent(rawUrl);
            if (intent == null) { if (onFailed != null) onFailed.run(); return; }
            Uri data = intent.getData();
            String fullUri = String.valueOf(data);
            String scheme = data == null || data.getScheme() == null ? "" : data.getScheme().toLowerCase(Locale.ROOT);
            boolean webScheme = "http".equals(scheme) || "https".equals(scheme);
            String offlineNote = NativeTheme.t("预览中的网页没有开「联网」。跳过去会把上面这个地址交给浏览器，地址里可能夹带它读到的内容。");
            String title = !webScheme ? (NativeTheme.t("打开外部链接") + " (" + scheme + ":)")
                : (offlinePreview ? NativeTheme.t("让这个网页跳到外部浏览器？") : NativeTheme.t("用系统浏览器打开"));
            String msg = !webScheme
                ? (offlinePreview ? (scheme + ":\n" + cap(fullUri, MAX_EXT_URL) + "\n\n" + offlineNote)
                    : (NativeTheme.t("打开外部链接") + " (" + scheme + ":)\n\n" + cap(fullUri, MAX_EXT_URL)))
                : (offlinePreview ? (cap(fullUri, MAX_EXT_URL) + "\n\n" + offlineNote)
                    : (NativeTheme.t("确认后会用系统浏览器打开这个地址。不认识就拒绝。") + "\n\n" + formatExternalWebTarget(fullUri)));
            Dialog dlg = ThemeCompactDialog.buildConfirm(ctx, theme, title, msg, UiCopy.open(), false, () -> {
                if (!canShow()) return;
                try { ctx.startActivity(intent); } catch (RuntimeException e) { if (onFailed != null) onFailed.run(); }
            });
            showManaged(dlg, null);
        }

        private static void settle(JsResult res, boolean isAlert) {
            try { if (isAlert) res.confirm(); else res.cancel(); } catch (RuntimeException ignored) { /* WebView 已销毁忽略 */ }
        }
    }

    /** 格式化 http/https 外链确认展示：显示 host[:port] 与截断路径，避免只展示裸 host 遗漏端口或敏感路径。 */
    public static String formatExternalWebTarget(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return "";
        URI u = ToolBrowserPolicy.webUrl(rawUrl.trim());
        if (u == null) return cap(rawUrl.trim(), MAX_EXT_URL);
        String hostPort = u.getPort() > 0 ? u.getHost() + ":" + u.getPort() : u.getHost();
        String path = u.getRawPath();
        return (path == null || path.isEmpty() || "/".equals(path)) ? hostPort : hostPort + cap(path, MAX_EXT_PATH);
    }

    @SuppressLint("SetJavaScriptEnabled")
    static WebView createWebView(Context ctx, boolean localPreview, NativeTheme theme) {
        ToolWebPane.ensureWebViewHardened();
        WebView web = new WebView(ctx);
        web.setFocusable(true); web.setFocusableInTouchMode(true);
        applyWebViewBackground(web, theme);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        // 本地预览由独立随机虚拟 Origin 隔离并在销毁时 deleteOrigin 清理，启用 DOM Storage 防 localStorage 为 null 崩溃。
        s.setDomStorageEnabled(true); s.setDatabaseEnabled(!localPreview); s.setGeolocationEnabled(false);
        if (localPreview) { s.setCacheMode(WebSettings.LOAD_NO_CACHE); s.setBlockNetworkLoads(true); }
        s.setLoadWithOverviewMode(true); s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(true); s.setDisplayZoomControls(false); s.setSupportZoom(true);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setAllowFileAccess(false); s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false); s.setAllowUniversalAccessFromFileURLs(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false); s.setSupportMultipleWindows(false);
        s.setMixedContentMode(localPreview
            ? WebSettings.MIXED_CONTENT_NEVER_ALLOW : WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(web, !localPreview);
        } catch (RuntimeException ignored) { /* 无 WebView Provider 环境下忽略 Cookie 初始化 */ }
        return web;
    }

    /** P1-5：保持白色默认内容画布，避免未声明背景色的普通 HTML 在暗色主题下变成黑字黑底。 */
    static void applyWebViewBackground(WebView web, NativeTheme theme) { if (web != null) web.setBackgroundColor(Color.WHITE); }

    public static boolean isLocalDataScheme(String url) {
        if (url == null) return false;
        String low = url.trim().toLowerCase(Locale.ROOT);
        return low.equals("about:blank") || low.startsWith("data:") || low.startsWith("blob:");
    }

    public static boolean isForbiddenUrl(String url) {
        if (url == null || url.trim().isEmpty()) return true;
        if (isLocalDataScheme(url)) {
            String s = url.trim();
            if (s.regionMatches(true, 0, "blob:", 0, 5)) {
                String inner = s.substring(5);
                if (inner.isEmpty() || "null".equalsIgnoreCase(inner) || inner.regionMatches(true, 0, "null/", 0, 5)) {
                    return false;
                }
                return NativeHostBridge.isForbiddenBrowserUrl(inner);
            }
            return false;
        }
        return NativeHostBridge.isForbiddenBrowserUrl(url)
            || ToolBrowserPolicy.isBlockedInternalUrl(url, NativeHostBridge.gatewayPort());
    }

    public static boolean isPreviewOriginUrl(String url, URI previewOrigin) {
        if (url == null || previewOrigin == null) return false;
        if (isLocalDataScheme(url)) return true;
        URI target = ToolBrowserPolicy.webUrl(url.trim());
        return target != null && ToolBrowserPolicy.sameOrigin(target, previewOrigin);
    }

    static WebResourceResponse blockedResponse() {
        return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
            Map.of("Cache-Control", "no-store"), new ByteArrayInputStream(new byte[0]));
    }

    static WebChromeClient createChromeClient(
        DialogHost dialogs, Supplier<NativeTheme> themeSup, String previewName,
        IntConsumer onProgress, BiPredicate<Intent, android.webkit.ValueCallback<Uri[]>> onFileChooser,
        Consumer<String> onBlockedHost
    ) {
        return new WebChromeClient() {
            @Override public void onProgressChanged(WebView view, int newProgress) { onProgress.accept(newProgress); }
            @Override public boolean onShowFileChooser(
                WebView webView, android.webkit.ValueCallback<Uri[]> cb, FileChooserParams params
            ) {
                return onFileChooser != null && onFileChooser.test(NativeHostBridge.fileChooserIntent(params), cb);
            }
            @Override public void onPermissionRequest(PermissionRequest request) { if (request != null) request.deny(); }
            @Override public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) { if (cb != null) cb.invoke(origin, false, false); }
            @Override public boolean onConsoleMessage(ConsoleMessage cm) {
                if (onBlockedHost != null && cm != null) {
                    String host = BrowserPreviewProxy.extractCspBlockedHost(cm.message());
                    if (!host.isEmpty()) onBlockedHost.accept(host);
                }
                return false;
            }
            @Override public boolean onJsAlert(WebView v, String u, String m, JsResult r) { dialogs.showJsDialog(themeSup.get(), previewName, u, m, true, null, r, null); return true; }
            @Override public boolean onJsConfirm(WebView v, String u, String m, JsResult r) { dialogs.showJsDialog(themeSup.get(), previewName, u, m, false, null, r, null); return true; }
            @Override public boolean onJsPrompt(WebView v, String u, String m, String d, JsPromptResult r) {
                dialogs.showJsDialog(themeSup.get(), previewName, u, m, false, d, r, r); return true;
            }
        };
    }

    /** 仅提取安全 URI 后重建全新 ACTION_VIEW Intent，彻底丢弃原 intent: 携带的 package/type/extras/categories。 */
    static Intent sanitizeExternalIntent(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return null;
        String u = rawUrl.trim();
        if (isForbiddenUrl(u)) return null;
        try {
            Uri data = u.regionMatches(true, 0, "intent:", 0, 7)
                ? Intent.parseUri(u, Intent.URI_INTENT_SCHEME).getData() : Uri.parse(u);
            if (data == null) return null;
            String sc = data.getScheme() == null ? "" : data.getScheme().toLowerCase(Locale.ROOT);
            if (sc.isEmpty() || sc.equals("file") || sc.equals("content") || sc.equals("intent")
                    || sc.equals("javascript") || sc.equals("data") || sc.equals("blob")
                    || sc.equals("vbscript") || sc.equals("about") || sc.equals("view-source")
                    || sc.equals("android-app")) return null;
            if (isForbiddenUrl(data.toString())) return null;
            Intent clean = new Intent(Intent.ACTION_VIEW, data);
            clean.addCategory(Intent.CATEGORY_BROWSABLE);
            clean.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            return clean;
        } catch (Exception e) { return null; }
    }

    static void injectEruda(WebView web, Context ctx, boolean dark, BooleanSupplier stillActive) {
        if (web == null || ctx == null) return;
        String hit = cachedEruda.get();
        if (hit != null) { evalEruda(web, hit, dark); return; }
        Context appCtx = ctx.getApplicationContext();
        ASSET_IO.execute(() -> {
            String src = loadVendorJs(appCtx, "eruda/eruda.js", true);
            if (src != null && !src.isEmpty()) ui().post(() -> { if (stillActive.getAsBoolean()) evalEruda(web, src, dark); });
        });
    }

    private static void evalEruda(WebView web, String src, boolean dark) {
        String th = dark ? "Dark" : "Light";
        web.evaluateJavascript(
            "if(!window.__ccEruda){window.__ccEruda=1;" + src
                + "\n;try{eruda.init({defaults:{displaySize:48,transparency:0.97,theme:'" + th + "'}})}catch(e){void 0}}"
                + "else{try{eruda._devTools&&eruda._devTools.config.set('theme','" + th + "')}catch(e){void 0}}", null);
    }

    static void updateErudaTheme(WebView web, boolean dark) {
        if (web == null) return;
        web.evaluateJavascript(
            "try{if(window.eruda&&eruda._devTools){eruda._devTools.config.set('theme','" + (dark ? "Dark" : "Light") + "')}}catch(e){void 0}", null);
    }

    static void destroyEruda(WebView web) {
        if (web != null) web.evaluateJavascript("try{if(window.eruda)eruda.destroy();window.__ccEruda=0}catch(e){void 0}", null);
    }

    public static String pickPollScript() {
        return "window.__ccPicked?(function(){var r=JSON.stringify(window.__ccPicked);window.__ccPicked=null;return r;})()"
            + ":(window.__ccPickOff?(window.__ccPickOff=0,'{\"cc\":\"pickoff\"}'):'')";
    }

    static void startElementPick(WebView web, Context ctx, BooleanSupplier stillActive, Runnable onFailed) {
        if (web == null || ctx == null) { if (onFailed != null) onFailed.run(); return; }
        String hit = cachedPick.get();
        if (hit != null) { evalStartPick(web, hit); return; }
        Context appCtx = ctx.getApplicationContext();
        ASSET_IO.execute(() -> {
            String src = loadVendorJs(appCtx, "cc-pick.js", false);
            ui().post(() -> {
                if (!stillActive.getAsBoolean()) return;
                if (src == null || src.isEmpty()) { if (onFailed != null) onFailed.run(); return; }
                evalStartPick(web, src);
            });
        });
    }

    private static void evalStartPick(WebView web, String src) {
        web.evaluateJavascript(
            "if(!window.__ccPick){" + src + "\n}"
                + "if(!window.__ccPickHook){window.__ccPickHook=1;window.addEventListener('message',function(e){"
                + "if(e.source===window&&e.data){if(e.data.cc==='pick')window.__ccPickOff=0;"
                + "else if(e.data.cc==='pickoff')window.__ccPickOff=1;}});}"
                + "window.__ccPicked=null;window.__ccPickOff=0;window.postMessage({cc:'pick'},'*')", null);
    }

    static void stopElementPick(WebView web) {
        if (web != null) web.evaluateJavascript("window.__ccPicked=null;window.__ccPickOff=0;window.postMessage({cc:'pickoff'},'*')", null);
    }

    public static Map<String, Object> parsePickedEvalResult(String evalResult) {
        if (evalResult == null || evalResult.isEmpty() || "null".equals(evalResult)) return null;
        try {
            Object outer = MiniJson.parse(evalResult);
            return (outer instanceof String json && !json.isEmpty()) ? MiniJson.asObj(MiniJson.parse(json)) : null;
        } catch (IllegalArgumentException e) { return null; }
    }

    static String cap(String text, int max) { return text == null ? "" : (text.length() <= max ? text : text.substring(0, max) + "…"); }

    static boolean isPersistableUrl(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        String low = url.trim().toLowerCase(Locale.ROOT);
        return (low.startsWith("http://") || low.startsWith("https://")) && !isForbiddenUrl(url);
    }

    static void flushCookies() {
        if (!ToolWebPane.isWebViewInitialized()) return;
        try { CookieManager.getInstance().flush(); } catch (RuntimeException ignored) { /* 无 WebView Provider 环境下忽略 */ }
    }

    static void safeDeliverFiles(android.webkit.ValueCallback<Uri[]> cb, Uri[] uris) {
        if (cb != null) { try { cb.onReceiveValue(uris); } catch (RuntimeException ignored) { /* WebView 已销毁或回调过期 */ } }
    }

    static void destroyWebView(WebView v, android.view.ViewGroup parent) {
        if (v == null) return;
        flushCookies(); v.stopLoading(); v.setWebChromeClient(null);
        v.setWebViewClient(new android.webkit.WebViewClient());
        if (parent != null) parent.removeView(v);
        v.destroy();
    }

    private static String loadVendorJs(Context ctx, String rel, boolean isEruda) {
        String hit = isEruda ? cachedEruda.get() : cachedPick.get();
        if (hit != null) return hit;
        try (InputStream in = ctx.getAssets().open("app/web/vendor/" + rel)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(isEruda ? 512 * 1024 : 8192);
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            if (isEruda) cachedEruda = new SoftReference<>(text); else cachedPick = new SoftReference<>(text);
            return text;
        } catch (Exception e) { return null; }
    }
}
