package ha.chi.neo.ui.web;

import android.app.Dialog;
import android.content.Context;
import android.os.Handler;
import android.webkit.WebStorage;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.PreviewHandoffPolicy;
import ha.chi.neo.ui.model.ToolBrowserPolicy;
import ha.chi.neo.ui.model.ToolDocument;
import ha.chi.neo.ui.net.ToolGatewayClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.UiCopy;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 本地 HTML 预览控制器：经 preview.mjs 签发随机端口能力 URL，再通过 BrowserPreviewProxy 映射到
 * 独立随机虚拟 Origin（https://<uuid>.preview.hachineo.invalid），彻底隔离 localhost Cookie/Storage；
 * 默认离线 CSP + WebRTC 冻结桩执行本地脚本，1.5s 轮询 mtime 热重载与被拦外链提示，可按需确认放行「联网」。
 */
public final class BrowserPreviewController {
    private static final int MAX_CAP_GONE_RETRIES = 2;
    private static final int MAX_BLOCKED_HOSTS = 20;
    private final Context ctx;
    private final Handler ui;
    private final ToolDocument file;
    private final TextView netBtn;
    private final BrowserWebViewHelper.DialogHost dialogs;
    private final Consumer<String> onLoadUrl;
    private final Runnable onReload;
    private final Runnable onNetStyleChanged;
    private final BiConsumer<String, Boolean> onStatus;
    private final BooleanSupplier isSelecting;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "native-browser-preview"); t.setDaemon(true); return t;
    });
    private final Runnable pollTask = this::poll;
    private final Set<String> blockedHosts = new LinkedHashSet<>();
    private ToolGatewayClient gateway;
    private volatile URI virtualOrigin;
    private volatile URI virtualPageUrl;
    private volatile BrowserPreviewProxy proxy;
    private volatile boolean netOn;
    private volatile boolean pageNetAllowed;
    private String previewCap = "";
    private double mtime;
    private long generation, externalOpenGen;
    private int blockedCount, capGoneRetries;
    private boolean blockedNotified, externalOpening, visible = true, disposed;

    BrowserPreviewController(
        Context ctx, Handler ui, ToolDocument file, TextView netBtn,
        BrowserWebViewHelper.DialogHost dialogs,
        Consumer<String> onLoadUrl, Runnable onReload, Runnable onNetStyleChanged,
        BiConsumer<String, Boolean> onStatus, BooleanSupplier isSelecting
    ) {
        this.ctx = ctx;
        this.ui = ui;
        this.file = file;
        this.netBtn = netBtn;
        this.dialogs = dialogs;
        this.onLoadUrl = onLoadUrl;
        this.onReload = onReload;
        this.onNetStyleChanged = onNetStyleChanged;
        this.onStatus = onStatus;
        this.isSelecting = isSelecting;
    }

    URI previewUrl() { return virtualPageUrl; }
    URI virtualOrigin() { return virtualOrigin; }
    URI virtualPageUrl() { return virtualPageUrl; }
    BrowserPreviewProxy proxy() { return proxy; }
    boolean isOffline() { return !netOn; }
    boolean isPageNetAllowed() { return pageNetAllowed; }

    void setPageNetAllowed(boolean allowed) {
        boolean changed = pageNetAllowed != allowed;
        pageNetAllowed = allowed;
        if (changed) {
            invalidateExternalOpen();
            ui.post(() -> { if (!disposed) syncNetButton(); });
        }
    }

    boolean matchesVirtualOrigin(String url) {
        BrowserPreviewProxy p = proxy;
        return p != null && p.matchesUrl(url);
    }

    /** M-2：联网授权只归当前获批 HTML 页；若导航到了同目录其他兄弟页，按离线页处理。 */
    boolean isApprovedPage(String activeUrl) {
        return isApprovedVirtualPage(netOn, virtualPageUrl, activeUrl);
    }

    public static boolean isApprovedVirtualPage(boolean netEnabled, URI virtualPage, String activeUrl) {
        if (!netEnabled || virtualPage == null || activeUrl == null || activeUrl.isEmpty()) return false;
        URI cur = ToolBrowserPolicy.webUrl(activeUrl.trim());
        return cur != null && ToolBrowserPolicy.sameOrigin(cur, virtualPage)
            && ToolBrowserPolicy.resourcePath(cur).equals(ToolBrowserPolicy.resourcePath(virtualPage));
    }

    /** 记录被拦截的外链主机（上限 20），并在主线程刷新顶栏「联网 •」与提示条。 */
    void recordBlockedHost(String host) {
        String clean = normalizeBlockedHost(host);
        if (clean.isEmpty() || disposed || pageNetAllowed) return;
        URI vo = virtualOrigin;
        if (vo != null && clean.equalsIgnoreCase(vo.getHost())) return;
        int count;
        List<String> snapshot;
        synchronized (blockedHosts) {
            if (blockedHosts.size() >= MAX_BLOCKED_HOSTS || !blockedHosts.add(clean)) return;
            count = blockedHosts.size();
            snapshot = new ArrayList<>(blockedHosts);
        }
        ui.post(() -> {
            if (disposed || pageNetAllowed) return;
            blockedCount = count;
            syncNetButton();
            if (!blockedNotified) {
                blockedNotified = true;
                onStatus.accept(NativeTheme.f(
                    "这个网页想连外网（{0}），已拦下。需要的话点上面的「联网」", formatHostStrings(snapshot)), false);
            }
        });
    }

    private static String normalizeBlockedHost(String host) {
        if (host == null) return "";
        String s = host.trim().toLowerCase(Locale.ROOT);
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty() || s.length() > 253) return "";
        if ("localhost".equals(s) || "127.0.0.1".equals(s) || "::1".equals(s) || "[::1]".equals(s)
                || s.equals("hachineo.invalid") || s.endsWith(".hachineo.invalid")) {
            return "";
        }
        return s;
    }

    void setVisible(boolean next) {
        boolean hiding = visible && !next;
        visible = next;
        if (hiding) invalidateExternalOpen();
        schedulePoll();
    }

    void invalidateExternalOpen() {
        externalOpenGen++;
        externalOpening = false;
    }

    /** 为当前本地 HTML 预览页签发独立短时回环只读能力 URL（绝不携带网关主凭据），供外部系统浏览器打开；离线页先弹风险确认。 */
    void openInExternalBrowser(NativeTheme theme, String activeUrl, Consumer<String> onReadyUrl, Runnable onFailed) {
        if (disposed || !visible || externalOpening || file == null || file.path().isEmpty()) return;
        final long confirmGen = ++externalOpenGen;
        final URI confirmPage = virtualPageUrl;
        final boolean confirmNet = pageNetAllowed;
        if (!confirmNet) {
            if (!dialogs.canShow()) return;
            Dialog dlg = ThemeCompactDialog.buildConfirm(
                ctx, theme, NativeTheme.t("用系统浏览器打开"),
                NativeTheme.t("用系统浏览器打开此离线预览？\n\n外部浏览器无法拦截页面自跳转，该页可读取上层（最多三层）邻近目录文件，仅对可信网页打开。"),
                UiCopy.open(), false, () -> launchExternalPreview(confirmGen, confirmPage, confirmNet, activeUrl, onReadyUrl, onFailed));
            dialogs.showManaged(dlg, null);
            return;
        }
        launchExternalPreview(confirmGen, confirmPage, confirmNet, activeUrl, onReadyUrl, onFailed);
    }

    private void launchExternalPreview(
        long reqGen, URI reqPage, boolean allowNet, String activeUrl, Consumer<String> onReadyUrl, Runnable onFailed
    ) {
        if (externalOpening || file == null || file.path().isEmpty()) return;
        if (!PreviewHandoffPolicy.canCommitExternalOpen(disposed, visible, reqGen, externalOpenGen, reqPage, virtualPageUrl, allowNet, pageNetAllowed)) {
            return;
        }
        externalOpening = true;
        final URI vOrigin = virtualOrigin;
        final String curUrl = activeUrl == null ? "" : activeUrl;
        final String curVirtualPath = PreviewHandoffPolicy.extractVirtualPreviewPath(vOrigin, curUrl);
        try {
            io.execute(() -> {
                String target = null;
                try (ToolGatewayClient client = new ToolGatewayClient(ctx)) {
                    Map<String, Object> reqBody = new HashMap<>();
                    reqBody.put("path", file.path());
                    reqBody.put("net", allowNet);
                    reqBody.put("external", true);
                    if (curVirtualPath != null) reqBody.put("currentPath", curVirtualPath);
                    var reply = client.json("POST", "/api/preview", reqBody, 10000);
                    Map<String, Object> obj = reply.ok() ? reply.object() : null;
                    URI granted = obj == null ? null : ToolBrowserPolicy.externalPreviewGrant(
                        MiniJson.str(obj, "url", ""), NativeHostBridge.gatewayPort());
                    if (obj != null && MiniJson.bool(obj, "resolvedCurrentPath", false)) {
                        target = PreviewHandoffPolicy.attachQueryAndFragment(granted, vOrigin, curUrl);
                    } else {
                        target = ToolBrowserPolicy.buildExternalPreviewTarget(granted, vOrigin, curUrl);
                    }
                } catch (IOException | RuntimeException ignored) {
                    /* 网关暂不可用或能力校验未通过时交由主线程统一提示 */
                }
                final String ready = target;
                ui.post(() -> {
                    if (reqGen == externalOpenGen) externalOpening = false;
                    if (!PreviewHandoffPolicy.canCommitExternalOpen(
                            disposed, visible, reqGen, externalOpenGen, reqPage, virtualPageUrl, allowNet, pageNetAllowed)) {
                        return;
                    }
                    if (ready != null && !ready.isEmpty()) {
                        if (onReadyUrl != null) onReadyUrl.accept(ready);
                    } else if (onFailed != null) {
                        onFailed.run();
                    }
                });
            });
        } catch (RejectedExecutionException ignored) {
            if (reqGen == externalOpenGen) externalOpening = false;
        }
    }

    void load(Boolean netOverride) {
        if (disposed) return;
        ui.removeCallbacks(pollTask);
        invalidateExternalOpen();
        long ticket = ++generation;
        if (gateway != null) { gateway.close(); gateway = null; }
        ToolGatewayClient binding = new ToolGatewayClient(ctx);
        gateway = binding;
        onStatus.accept(UiCopy.loading(), false);
        Map<String, Object> body = netOverride == null
            ? Map.of("path", file.path())
            : Map.of("path", file.path(), "net", netOverride);
        io.execute(() -> {
            try {
                var reply = binding.json("POST", "/api/preview", body, 15000);
                Map<String, Object> obj = reply.ok() ? reply.object() : null;
                URI granted = obj == null ? null : ToolBrowserPolicy.previewGrant(
                    MiniJson.str(obj, "url", ""), NativeHostBridge.gatewayPort());
                if (granted == null) throw new IOException("Preview unavailable");
                double stamp = BrowserToolPanel.parseMtime(obj);
                boolean net = MiniJson.bool(obj, "net", false);
                ui.post(() -> {
                    if (ticket != generation || disposed) return;
                    BrowserPreviewProxy nextProxy = new BrowserPreviewProxy(granted);
                    teardownProxy();
                    proxy = nextProxy;
                    virtualOrigin = nextProxy.virtualOrigin();
                    virtualPageUrl = nextProxy.virtualPageUrl();
                    previewCap = nextProxy.cap();
                    netOn = net;
                    pageNetAllowed = net;
                    synchronized (blockedHosts) { blockedHosts.clear(); }
                    blockedCount = 0;
                    blockedNotified = false;
                    mtime = stamp;
                    ToolWebPane.registerPreviewWorker(
                        nextProxy.virtualHost(),
                        req -> nextProxy.intercept(req, !pageNetAllowed),
                        () -> !pageNetAllowed
                    );
                    syncNetButton();
                    onLoadUrl.accept(virtualPageUrl.toASCIIString());
                    schedulePoll();
                });
            } catch (IOException | IllegalArgumentException err) {
                ui.post(() -> {
                    if (ticket == generation && !disposed) onStatus.accept(NativeTheme.t("网页未能打开"), true);
                });
            }
        });
    }

    void toggleNet(NativeTheme theme) {
        if (disposed || !dialogs.canShow()) return;
        if (netOn && pageNetAllowed) { load(false); return; }
        Dialog dlg = ThemeCompactDialog.buildConfirm(
            ctx, theme, NativeTheme.t("联网"),
            NativeTheme.t("允许此网页联网？\n\n联网后脚本可将上层（最多三层）邻近目录文件外发，仅对可信网页开启。"),
            UiCopy.allow(), false, () -> { if (!disposed) load(true); });
        dialogs.showManaged(dlg, null);
    }

    void syncNetButton() {
        if (netBtn == null) return;
        netBtn.setText(!pageNetAllowed && blockedCount > 0 ? NativeTheme.t("联网") + " •" : NativeTheme.t("联网"));
        netBtn.setSelected(pageNetAllowed);
        if (onNetStyleChanged != null) onNetStyleChanged.run();
    }

    private void poll() {
        if (disposed || !visible || gateway == null || virtualPageUrl == null) return;
        if (isSelecting.getAsBoolean()) { schedulePoll(); return; }
        ToolGatewayClient binding = gateway;
        long ticket = generation;
        String cap = previewCap;
        boolean offlineSnapshot = !pageNetAllowed;
        boolean checkState = !cap.isEmpty();
        io.execute(() -> {
            double stamp = 0.0;
            boolean gone = false;
            boolean stateOk = false;
            List<Object> blocked = null;
            try {
                var stat = binding.json("GET", file.statRequest(), null, 5000);
                if (stat.ok()) stamp = BrowserToolPanel.parseMtime(stat.object());
                if (checkState) {
                    var st = binding.json("GET", "/api/preview/state?cap=" + cap, null, 5000);
                    if (st.ok()) {
                        stateOk = true;
                        gone = MiniJson.bool(st.object(), "gone", false);
                        if (offlineSnapshot && st.object().get("blocked") instanceof List<?> list) {
                            @SuppressWarnings("unchecked")
                            List<Object> cast = (List<Object>) list;
                            blocked = cast;
                        }
                    }
                }
            } catch (IOException ignored) { /* 网关暂休眠时保留当前页面 */ }
            double changed = stamp;
            boolean capGone = gone;
            boolean healthy = stateOk && !gone;
            List<Object> hosts = blocked;
            ui.post(() -> {
                if (ticket != generation || disposed) return;
                if (healthy) capGoneRetries = 0;
                if (capGone) {
                    if (capGoneRetries < MAX_CAP_GONE_RETRIES) {
                        capGoneRetries++;
                        load(netOn ? true : null);
                    } else {
                        schedulePoll();
                    }
                    return;
                }
                if (hosts != null && !hosts.isEmpty()) {
                    for (Object h : hosts) recordBlockedHost(String.valueOf(h));
                }
                if (visible && !isSelecting.getAsBoolean() && changed > 0.0) {
                    if (mtime == 0.0) mtime = changed;
                    else if (changed != mtime) { mtime = changed; onReload.run(); }
                }
                schedulePoll();
            });
        });
    }

    private static String formatHostStrings(List<String> hosts) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(3, hosts.size());
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append("、");
            sb.append(hosts.get(i));
        }
        if (hosts.size() > 3) sb.append("…");
        return sb.toString();
    }

    private void schedulePoll() {
        ui.removeCallbacks(pollTask);
        if (visible && !disposed && virtualPageUrl != null) ui.postDelayed(pollTask, 1500);
    }

    private void teardownProxy() {
        BrowserPreviewProxy old = proxy;
        proxy = null;
        if (old != null) {
            ToolWebPane.unregisterPreviewWorker(old.virtualHost());
            if (ToolWebPane.isWebViewInitialized()) {
                try {
                    WebStorage.getInstance().deleteOrigin(old.virtualOrigin().toASCIIString());
                } catch (RuntimeException ignored) { /* 无 WebView Provider 环境下忽略虚拟 Origin 存储清理 */ }
            }
            old.close();
        }
    }

    void destroy() {
        if (disposed) return;
        disposed = true;
        generation++;
        invalidateExternalOpen();
        ui.removeCallbacks(pollTask);
        teardownProxy();
        virtualOrigin = null;
        virtualPageUrl = null;
        if (gateway != null) { gateway.close(); gateway = null; }
        io.shutdownNow();
    }
}
