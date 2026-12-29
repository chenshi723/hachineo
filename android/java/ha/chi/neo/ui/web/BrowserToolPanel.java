package ha.chi.neo.ui.web;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.ToolBrowserPolicy;
import ha.chi.neo.ui.model.ToolDocument;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

/**
 * 原生停靠完整 Chromium 浏览器与本地 HTML 实时预览面板（手机全屏，平板停靠右栏）：
 * - 支持完整 JS、Cookie、关键词搜索、历史记录记忆、Eruda 调试与元素拾取回填草稿；
 * - 严守边界：无原生 JS 桥，拦截 127.0.0.2、网关端口、*.hachineo.invalid、file/content 与危险 intent；
 * - 本地 HTML 预览经 BrowserPreviewController + BrowserPreviewProxy 隔离于独立随机虚拟 Origin 沙箱。
 */
public final class BrowserToolPanel extends ToolPanel {
    private static final String PREFS = "browser";
    private static final String KEY_LAST = "last";
    private static final String KEY_DEVTOOLS = "devtools";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable pickPollTask = this::pollPicked;
    private final ToolDocument file;
    private final Runnable onCode, onShare;
    private final Consumer<String> picked;
    private final BiPredicate<Intent, ValueCallback<Uri[]>> onFileChooser;
    private final BrowserWebViewHelper.DialogHost dialogs;
    private final BrowserPaneChrome chrome;
    private final ProgressBar previewProgress;
    private final BrowserPreviewController preview;
    private final ImageButton previous, next, picker, externalBtn, shareBtn, moreBtn;
    private final TextView devtoolsBtn, codeBtn;
    private WebView web;
    private ValueCallback<Uri[]> pendingFileCb;
    private volatile String currentUrl = "";
    private int pickPolls;
    private boolean devtools, selecting, mainFrameError, disposed;
    private boolean windowVisible = true, hostActive = true;

    public BrowserToolPanel(Context c, NativeTheme t, ToolDocument f, Runnable close, Runnable code, Consumer<String> picked) {
        this(c, t, f, close, code, picked, "", null, null);
    }
    public BrowserToolPanel(Context c, NativeTheme t, ToolDocument f, Runnable close, Runnable code, Consumer<String> picked, String url) {
        this(c, t, f, close, code, picked, url, null, null);
    }
    public BrowserToolPanel(Context c, NativeTheme t, ToolDocument f, Runnable close, Runnable code, Consumer<String> picked, String url, Runnable share) {
        this(c, t, f, close, code, picked, url, share, null);
    }

    public BrowserToolPanel(Context context, NativeTheme theme, ToolDocument file, Runnable close,
                            Runnable code, Consumer<String> picked, String initialUrl, Runnable onShare,
                            BiPredicate<Intent, ValueCallback<Uri[]>> onFileChooser) {
        super(context, theme, file == null ? NativeTheme.t("浏览器") : file.name(), close);
        this.file = file;
        this.onCode = code;
        this.onShare = onShare;
        this.picked = picked;
        this.onFileChooser = onFileChooser;
        this.dialogs = new BrowserWebViewHelper.DialogHost(context);
        this.devtools = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DEVTOOLS, false);
        previous = file != null ? null : iconAction("ic_chev_left", NativeTheme.t("后退"), this::goBack);
        next = file != null ? null : iconAction("ic_chev_right", NativeTheme.t("前进"), this::goForward);
        TextView netBtn = file == null ? null : action(NativeTheme.t("联网"), NativeTheme.t("联网"), this::togglePreviewNet);
        iconAction("ic_refresh", UiCopy.refresh(), this::reload);
        devtoolsBtn = action(file == null ? "</>" : NativeTheme.t("调试"), NativeTheme.t("开发者工具"), this::toggleDevtools);
        devtoolsBtn.setSelected(devtools);
        refreshAction(devtoolsBtn);
        picker = iconAction("ic_crosshair", NativeTheme.t("选取元素"), this::pick);
        picker.setEnabled(false);
        refreshIconAction(picker);
        externalBtn = iconAction("ic_open_in_new", NativeTheme.t("用系统浏览器打开"), this::systemBrowser);
        codeBtn = code != null ? action("</>", NativeTheme.t("代码"), code) : null;
        shareBtn = (file != null && onShare != null) ? iconAction("ic_share", UiCopy.share(), onShare) : null;
        moreBtn = file != null ? iconAction("ic_more_horiz", NativeTheme.t("更多操作"), this::showPreviewOverflow) : null;
        if (file == null) {
            chrome = new BrowserPaneChrome(context, theme, this::openAddress, ignored -> updateExternalState());
            previewProgress = null;
            preview = null;
            addBelowHeader(chrome.barWrap);
            chrome.attachEmptyTo(body);
        } else {
            chrome = null;
            previewProgress = BrowserPaneChrome.makeProgressBar(context, theme);
            BrowserPaneChrome.attachOverlayProgress(body, previewProgress, theme);
            preview = new BrowserPreviewController(
                context, ui, file, netBtn, dialogs, this::loadWebUrl, this::reloadWebOnly,
                () -> refreshAction(netBtn), this::status, () -> selecting);
            BrowserPaneChrome.syncPreviewHeaderLayout(
                theme, context.getResources().getDisplayMetrics().widthPixels, devtoolsBtn, codeBtn, shareBtn, moreBtn);
        }
        applyTheme(theme);
        updateNavButtons();
        updateExternalState();
        status("");
        if (preview != null) {
            preview.load(null);
        } else {
            String start = initialUrl == null ? "" : initialUrl.trim();
            if (start.isEmpty()) {
                String saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST, "");
                if (BrowserWebViewHelper.isPersistableUrl(saved)) start = saved;
            }
            if (!start.isEmpty()) { chrome.address.setText(start); openAddress(); }
            else ui.post(() -> { if (!disposed && chrome != null) chrome.focusAddress(); });
        }
    }

    private void showPreviewOverflow() {
        if (!disposed) BrowserPaneChrome.showPreviewOverflowMenu(
            getContext(), theme, moreBtn, dialogs, devtools, this::toggleDevtools, onCode, onShare);
    }

    private void syncPreviewNetForUrl(String url) {
        if (preview == null) return;
        boolean allowNet = preview.isApprovedPage(url);
        preview.setPageNetAllowed(allowNet);
        if (web != null) web.getSettings().setBlockNetworkLoads(!allowNet);
    }

    private boolean ensureWebView() {
        if (web != null) return true;
        dialogs.reopen();
        WebView created;
        try { created = BrowserWebViewHelper.createWebView(getContext(), file != null, theme); }
        catch (RuntimeException unavailable) { status(NativeTheme.t("网页未能打开"), true); return false; }
        created.setWebViewClient(createClient());
        created.setWebChromeClient(BrowserWebViewHelper.createChromeClient(
            dialogs, () -> theme, file == null ? "" : file.name(), this::onProgress,
            this::handleFileChooser, preview == null ? null : preview::recordBlockedHost));
        created.setDownloadListener((url, ua, cd, mime, len) -> {
            if (disposed) return;
            if (preview != null && BrowserWebViewHelper.isPreviewOriginUrl(url, preview.previewUrl())) {
                UiToast.show(getContext(), theme, NativeTheme.t("这个文件不能导出"));
                return;
            }
            dialogs.confirmOpenExternal(theme, url, preview != null && !preview.isApprovedPage(currentUrl),
                () -> status(NativeTheme.t("网页未能打开"), true));
        });
        body.addView(created, 0, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web = created;
        if (!windowVisible || !hostActive) created.onPause();
        if (chrome != null) chrome.setEmptyVisible(false);
        return true;
    }

    private WebViewClient createClient() {
        return new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                return handleNavigation(req != null && req.getUrl() != null ? req.getUrl().toString() : "");
            }
            @SuppressWarnings("deprecation")
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) { return handleNavigation(url); }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                String url = req != null && req.getUrl() != null ? req.getUrl().toString() : "";
                if (preview != null) {
                    BrowserPreviewProxy p = preview.proxy();
                    if (p != null && p.matchesUrl(url)) {
                        boolean reqOffline = req.isForMainFrame() ? !preview.isApprovedPage(url) : (!preview.isPageNetAllowed() || !preview.isApprovedPage(url));
                        return p.intercept(req, reqOffline);
                    }
                    if (p != null && p.isRawUpstreamUrl(url)) return BrowserWebViewHelper.blockedResponse();
                }
                if (BrowserWebViewHelper.isForbiddenUrl(url)) return BrowserWebViewHelper.blockedResponse();
                if (preview != null && !preview.isPageNetAllowed() && !BrowserWebViewHelper.isLocalDataScheme(url)) {
                    preview.recordBlockedHost(BrowserPreviewProxy.extractHost(url));
                    return BrowserWebViewHelper.blockedResponse();
                }
                return null;
            }
            @Override public void onPageStarted(WebView v, String url, Bitmap icon) {
                if (disposed) return;
                mainFrameError = false; syncPreviewNetForUrl(url);
                dialogs.resetFloodCounter(); stopPick(); onUrlChanged(url); status("");
            }
            @Override public void onPageFinished(WebView v, String url) {
                if (disposed) return;
                onUrlChanged(url); onProgress(100);
                boolean errPage = mainFrameError || (url != null && url.startsWith("chrome-error://"));
                picker.setEnabled(!errPage); refreshIconAction(picker);
                if (errPage) return;
                if (devtools) BrowserWebViewHelper.injectEruda(v, getContext(), theme.dark, () -> !disposed && web == v);
                if (file == null && BrowserWebViewHelper.isPersistableUrl(url)) {
                    getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LAST, url).apply();
                }
            }
            @Override public void doUpdateVisitedHistory(WebView v, String url, boolean isReload) {
                if (!disposed) onUrlChanged(url);
            }
            @Override public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                if (!disposed && req != null && req.isForMainFrame()) {
                    mainFrameError = true; picker.setEnabled(false); refreshIconAction(picker);
                    status(NativeTheme.t("网页未能打开"), true);
                }
            }
            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
                if (disposed) return true;
                dialogs.dismissAll(); cancelPendingFileChooser(); onProgress(0); stopPick(); tearDownWebView();
                if (chrome != null) chrome.setEmptyVisible(true);
                status(NativeTheme.t("网页未能打开"), true); updateNavButtons();
                return true;
            }
        };
    }

    private boolean handleNavigation(String url) {
        if (disposed || url == null || url.trim().isEmpty()) return true;
        String u = url.trim(), low = u.toLowerCase(Locale.ROOT);
        if (low.startsWith("javascript:") || low.startsWith("vbscript:")) return true;
        if (preview != null && preview.matchesVirtualOrigin(u)) { syncPreviewNetForUrl(u); return false; }
        if (BrowserWebViewHelper.isForbiddenUrl(u)) {
            status(forbiddenSelfUrlMsg(), true); return true;
        }
        if (preview != null) {
            if ("about:blank".equals(low)) return false;
            dialogs.confirmOpenExternal(theme, u, !preview.isApprovedPage(currentUrl),
                () -> status(NativeTheme.t("网页未能打开"), true));
            return true;
        }
        if (low.startsWith("http://") || low.startsWith("https://") || low.equals("about:blank")) return false;
        dialogs.confirmOpenExternal(theme, u, false,
            () -> status(NativeTheme.t("没有能打开它的应用：") + BrowserWebViewHelper.cap(u, 120), true));
        return true;
    }

    private boolean handleFileChooser(Intent intent, ValueCallback<Uri[]> cb) {
        if (disposed) return false;
        cancelPendingFileChooser();
        if (onFileChooser == null) return false;
        pendingFileCb = cb;
        if (onFileChooser.test(intent, cb)) return true;
        pendingFileCb = null; return false;
    }
    public void onFileChooserResult(int resultCode, Intent data) {
        ValueCallback<Uri[]> cb = pendingFileCb; pendingFileCb = null;
        BrowserWebViewHelper.safeDeliverFiles(cb, NativeHostBridge.extractPickedUris(getContext(), resultCode, data));
    }
    private void cancelPendingFileChooser() {
        ValueCallback<Uri[]> cb = pendingFileCb; pendingFileCb = null;
        BrowserWebViewHelper.safeDeliverFiles(cb, null);
    }

    private void openAddress() {
        if (chrome == null || disposed) return;
        String raw = chrome.trimmedAddress();
        if (raw.isEmpty()) { chrome.focusAddress(); return; }
        URI direct = ToolBrowserPolicy.address(raw);
        if (direct != null && BrowserWebViewHelper.isForbiddenUrl(direct.toASCIIString())) {
            status(forbiddenSelfUrlMsg(), true); return;
        }
        URI target = direct != null ? direct : ToolBrowserPolicy.resolveAddressOrSearch(raw);
        if (target == null) { status(NativeTheme.t("这个地址不能在内置浏览器里打开"), true); return; }
        String url = target.toASCIIString();
        if (BrowserWebViewHelper.isForbiddenUrl(url)) {
            status(forbiddenSelfUrlMsg(), true); return;
        }
        chrome.setAddressText(url); chrome.hideKeyboard(); loadWebUrl(url);
    }

    private void loadWebUrl(String url) {
        if (disposed) return;
        updateExternalState();
        if (!ensureWebView()) return;
        mainFrameError = false; syncPreviewNetForUrl(url); status(""); web.loadUrl(url); web.requestFocus();
    }
    private void reloadWebOnly() {
        if (disposed) return;
        if (web != null) { syncPreviewNetForUrl(currentUrl); web.reload(); }
        else if (preview != null) preview.load(null);
    }
    private void togglePreviewNet() { if (preview != null) preview.toggleNet(theme); }
    private void goBack() { if (chrome != null) chrome.hideKeyboard(); if (web != null && web.canGoBack()) web.goBack(); }
    private void goForward() { if (chrome != null) chrome.hideKeyboard(); if (web != null && web.canGoForward()) web.goForward(); }

    private void toggleDevtools() {
        devtools = !devtools;
        getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DEVTOOLS, devtools).apply();
        devtoolsBtn.setSelected(devtools); refreshAction(devtoolsBtn);
        if (web == null || mainFrameError) return;
        WebView target = web;
        if (devtools) BrowserWebViewHelper.injectEruda(target, getContext(), theme.dark, () -> !disposed && web == target);
        else BrowserWebViewHelper.destroyEruda(target);
    }

    private void pick() {
        if (web == null || disposed || mainFrameError) return;
        if (selecting) { stopPick(); return; }
        WebView target = web;
        selecting = true; pickPolls = 200;
        picker.setSelected(true); refreshIconAction(picker);
        status(NativeTheme.t("点一下网页里的某一块，它就会放进输入框"));
        BrowserWebViewHelper.startElementPick(target, getContext(), () -> selecting && !disposed && web == target, this::stopPick);
        ui.removeCallbacks(pickPollTask); ui.postDelayed(pickPollTask, 300);
    }

    private void pollPicked() {
        if (!selecting || disposed || web == null) return;
        if (--pickPolls < 0) { stopPick(); return; }
        web.evaluateJavascript(BrowserWebViewHelper.pickPollScript(), raw -> {
            if (!selecting || disposed) return;
            Map<String, Object> m = BrowserWebViewHelper.parsePickedEvalResult(raw);
            if (m != null) {
                if ("pickoff".equals(MiniJson.str(m, "cc", ""))) { stopPick(); return; }
                stopPick();
                String origin = file != null ? file.name() : ToolBrowserPolicy.safeDisplayOrigin(currentUrl);
                String snippet = ToolBrowserPolicy.selection(origin, MiniJson.str(m, "sel", ""),
                    MiniJson.str(m, "text", ""), MiniJson.str(m, "html", ""));
                if (!snippet.isEmpty() && picked != null) {
                    try { picked.accept(snippet); }
                    catch (IllegalStateException ignored) { /* 会话已切换或草稿超限 */ }
                }
                return;
            }
            ui.postDelayed(pickPollTask, 300);
        });
    }

    private void stopPick() {
        ui.removeCallbacks(pickPollTask);
        if (!selecting) return;
        selecting = false; picker.setSelected(false); refreshIconAction(picker);
        BrowserWebViewHelper.stopElementPick(web); status("");
    }

    private void reload() {
        if (preview != null) {
            if (web != null && preview.previewUrl() != null) { syncPreviewNetForUrl(currentUrl); web.reload(); }
            else preview.load(null);
        } else if (web != null && !currentUrl.isEmpty()) web.reload();
        else if (chrome != null) openAddress();
    }

    private void systemBrowser() {
        if (disposed) return;
        if (file != null) {
            if (preview != null) {
                preview.openInExternalBrowser(theme, currentUrl, this::launchExternalUrl, () -> status(NativeTheme.t("网页未能打开"), true));
            }
            return;
        }
        BrowserPaneChrome.openExternalFromAddressBar(getContext(), chrome == null ? "" : chrome.trimmedAddress(), currentUrl, m -> status(m, true));
    }
    private void launchExternalUrl(String url) {
        BrowserPaneChrome.openExternalWebDirect(getContext(), url,
            () -> status(NativeTheme.t("这台设备上没有能处理它的应用"), true), () -> status(NativeTheme.t("网页未能打开"), true));
    }

    private static String forbiddenSelfUrlMsg() {
        return NativeTheme.t("这个地址是 HachiNeo 自己用的，不能在内置浏览器里打开").replace("HachiNeo", NativeTheme.appLabel());
    }

    private void onUrlChanged(String url) {
        String next = url == null ? "" : url;
        if (!next.equals(currentUrl) && preview != null) preview.invalidateExternalOpen();
        currentUrl = next;
        if (chrome != null) chrome.setAddressText(currentUrl);
        updateNavButtons(); updateExternalState();
    }
    private void onProgress(int p) {
        if (chrome != null) chrome.setProgress(p);
        if (previewProgress != null) BrowserPaneChrome.updateProgressBar(previewProgress, p);
    }
    private void updateNavButtons() {
        if (previous == null || next == null) return;
        previous.setEnabled(web != null && web.canGoBack()); next.setEnabled(web != null && web.canGoForward());
        refreshIconAction(previous); refreshIconAction(next);
    }
    private void updateExternalState() {
        if (externalBtn == null) return;
        boolean en = file != null ? (preview != null && preview.previewUrl() != null)
            : ToolBrowserPolicy.canOpenWebExternally(chrome == null ? "" : chrome.trimmedAddress(), currentUrl, NativeHostBridge.gatewayPort());
        externalBtn.setEnabled(en); refreshIconAction(externalBtn);
    }

    private void syncActiveState() {
        boolean active = windowVisible && hostActive && !disposed;
        if (!active) { stopPick(); dialogs.dismissPopups(); }
        if (web != null) { if (active) web.onResume(); else { web.onPause(); BrowserWebViewHelper.flushCookies(); } }
        if (preview != null) preview.setVisible(active);
    }
    @Override public void setHostActive(boolean active) { if (hostActive != active) { hostActive = active; syncActiveState(); } }
    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w != oldw && file != null) BrowserPaneChrome.syncPreviewHeaderLayout(theme, w, devtoolsBtn, codeBtn, shareBtn, moreBtn);
    }
    @Override public boolean back() {
        if (selecting) { stopPick(); return true; }
        if (web != null && web.canGoBack()) { if (chrome != null) chrome.hideKeyboard(); web.goBack(); return true; }
        return false;
    }
    @Override public void applyTheme(NativeTheme nextTheme) {
        super.applyTheme(nextTheme);
        if (chrome != null) chrome.applyTheme(theme);
        if (previewProgress != null) BrowserPaneChrome.styleProgressBar(previewProgress, theme);
        BrowserWebViewHelper.applyWebViewBackground(web, theme);
        if (devtools) BrowserWebViewHelper.updateErudaTheme(web, theme.dark);
    }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = visibility == VISIBLE; syncActiveState();
    }

    private void tearDownWebView() {
        WebView v = web; web = null;
        picker.setSelected(false); picker.setEnabled(false); refreshIconAction(picker);
        BrowserWebViewHelper.destroyWebView(v, body);
    }

    @Override public void destroy() {
        if (disposed) return;
        disposed = true;
        ui.removeCallbacks(pickPollTask); dialogs.dismissAll(); cancelPendingFileChooser(); stopPick();
        if (preview != null) preview.destroy();
        tearDownWebView();
        ui.removeCallbacksAndMessages(null);
    }

    public static double parseMtime(Map<String, Object> m) {
        Object v = m == null ? null : m.get("mtime");
        return v instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() > 0.0 ? n.doubleValue() : 0.0;
    }
}
