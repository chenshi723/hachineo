package ha.chi.neo.ui.web;

import android.content.Context;
import android.net.Uri;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.net.DevBridgeClient;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/** An isolated surface for a trusted tool. No navigation, gateway origin, cookies or CCApp. */
final class ToolWebPane extends FrameLayout {
    // A fresh, unresolvable origin cannot inherit a worker or storage from any previous pane.
    private final String host = UUID.randomUUID() + ".tools.hachineo.invalid";
    private final String origin = "https://" + host;
    private static final String CSP = "default-src 'none'; style-src 'self' 'unsafe-inline';"
        + " frame-src 'none'; frame-ancestors 'none'; form-action 'none'; base-uri 'none';";
    // Allow the full 64 KiB stdin budget even when each control byte is a 6-character JSON escape.
    private static final int MAX_MESSAGE = 6 * 64 * 1024 + 1024;
    private static final Map<String, ToolWebPane> DOCUMENT_WORKERS = new ConcurrentHashMap<>();
    private record PreviewWorker(Function<WebResourceRequest, WebResourceResponse> handler, BooleanSupplier isOffline) {}
    private static final Map<String, PreviewWorker> PREVIEW_WORKERS = new ConcurrentHashMap<>();

    interface WebViewRuntimeHooks {
        void installServiceWorkerGuard();
        void applyWebContentsDebugging(boolean enabled);
    }

    private static final WebViewRuntimeHooks DEFAULT_RUNTIME_HOOKS = new WebViewRuntimeHooks() {
        @Override public void installServiceWorkerGuard() { installDevWorkerGuard(); }
        @Override public void applyWebContentsDebugging(boolean enabled) { WebView.setWebContentsDebuggingEnabled(enabled); }
    };
    private static final Object WEBVIEW_HARDEN_LOCK = new Object();
    private static final AtomicBoolean WEBVIEW_INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean WORKER_GUARD_INSTALLED = new AtomicBoolean(false);
    private static final AtomicBoolean HARDENED = new AtomicBoolean(false);
    private static volatile boolean webContentsDebuggingDesired;
    private static Boolean appliedWebContentsDebugging;
    private static volatile WebViewRuntimeHooks runtimeHooks = DEFAULT_RUNTIME_HOOKS;

    record BundledAsset(String name, String mime) {}
    interface ReadApi { WebResourceResponse read(String pathAndQuery, String range); }
    enum Policy {
        TERMINAL(" script-src 'self'; worker-src 'none'; img-src 'none'; font-src 'none';"),
        DOCUMENT(" script-src 'self' 'wasm-unsafe-eval'; worker-src 'self'; img-src data: blob:; font-src 'self' data: blob:;");
        final String directives;
        Policy(String directives) { this.directives = directives; }
    }

    private final String entry;
    private final Map<String, BundledAsset> bundled;
    private final Predicate<String> verified;
    private final ReadApi api;
    private final Policy policy;
    private final Map<String, String> assetHeaders;
    private final Runnable failed;
    private final Consumer<String> inbound;
    private volatile WebView web;
    private volatile boolean active;
    private WebMessagePort port;

    ToolWebPane(Context context, String entry, Map<String, BundledAsset> bundled, Set<String> verified,
                ReadApi api, Consumer<String> inbound, Runnable failed) {
        this(context, entry, bundled, verified, api, inbound, failed, Policy.TERMINAL);
    }

    ToolWebPane(Context context, String entry, Map<String, BundledAsset> bundled, Set<String> verified,
                ReadApi api, Consumer<String> inbound, Runnable failed, Policy policy) {
        this(context, entry, bundled, Set.copyOf(verified)::contains, api, inbound, failed, policy);
    }

    ToolWebPane(Context context, String entry, Map<String, BundledAsset> bundled, Predicate<String> verified,
                ReadApi api, Consumer<String> inbound, Runnable failed, Policy policy) {
        super(context);
        this.entry = entry;
        this.bundled = Map.copyOf(bundled);
        this.verified = verified;
        this.api = api;
        this.policy = policy;
        assetHeaders = Map.of("Content-Security-Policy", CSP + policy.directives + (api == null ? " connect-src 'none'" : " connect-src 'self'"),
            "X-Content-Type-Options", "nosniff", "Cache-Control", "no-store", "Referrer-Policy", "no-referrer",
            "X-DNS-Prefetch-Control", "off");
        this.inbound = inbound;
        this.failed = failed;
    }

    static boolean isWebViewInitialized() { return WEBVIEW_INITIALIZED.get(); }

    static boolean isWebContentsDebuggingDesired() { return webContentsDebuggingDesired; }

    /** Record desired WebView debugging state without loading Chromium when false on a cold native process. */
    static void setWebContentsDebuggingDesired(boolean desired) {
        synchronized (WEBVIEW_HARDEN_LOCK) {
            webContentsDebuggingDesired = desired;
            if (desired) {
                if (!Boolean.TRUE.equals(appliedWebContentsDebugging)) HARDENED.set(false);
                ensureWebViewHardenedLocked();
            } else if (WEBVIEW_INITIALIZED.get()) {
                if (!Boolean.FALSE.equals(appliedWebContentsDebugging)) HARDENED.set(false);
                boolean applied = applyWebDebugSafe(false);
                HARDENED.set(WORKER_GUARD_INSTALLED.get() && applied);
            }
        }
    }

    /** Idempotent, thread-safe lazy Chromium hardening invoked immediately before any WebView creation. */
    static void ensureWebViewHardened() {
        if (HARDENED.get()) return;
        synchronized (WEBVIEW_HARDEN_LOCK) {
            ensureWebViewHardenedLocked();
        }
    }

    private static void ensureWebViewHardenedLocked() {
        // Install global ServiceWorker guard (blocks external SW network loads while keeping verified document workers).
        // MainActivity writes 0 gateway cookies; do not globally disable CookieManager so BrowserToolPanel can use site cookies.
        if (!WORKER_GUARD_INSTALLED.get()) {
            try {
                runtimeHooks.installServiceWorkerGuard();
                WORKER_GUARD_INSTALLED.set(true);
            } catch (RuntimeException unavailable) { /* Optional tool creation can fail separately from startup. */ }
        }
        boolean applied = applyWebDebugSafe(webContentsDebuggingDesired);
        if (WORKER_GUARD_INSTALLED.get() || applied) {
            WEBVIEW_INITIALIZED.set(true);
        }
        HARDENED.set(WORKER_GUARD_INSTALLED.get() && applied);
    }

    private static boolean applyWebDebugSafe(boolean enabled) {
        if (Boolean.valueOf(enabled).equals(appliedWebContentsDebugging)) return true;
        try {
            runtimeHooks.applyWebContentsDebugging(enabled);
            appliedWebContentsDebugging = enabled;
            return true;
        } catch (RuntimeException unavailable) {
            /* WebView provider unavailable in this process/JVM; retry on next WebView entry. */
            return false;
        }
    }

    static void resetHardeningForTest(WebViewRuntimeHooks hooks) {
        synchronized (WEBVIEW_HARDEN_LOCK) {
            WEBVIEW_INITIALIZED.set(false);
            WORKER_GUARD_INSTALLED.set(false);
            HARDENED.set(false);
            webContentsDebuggingDesired = false;
            appliedWebContentsDebugging = null;
            runtimeHooks = hooks == null ? DEFAULT_RUNTIME_HOOKS : hooks;
        }
    }

    static boolean isBlockedWorkerTarget(String host, String rawUrl) {
        if (NativeHostBridge.isUiHost(host) || NativeHostBridge.isUiHostUrl(rawUrl)) return true;
        return BrowserWebViewHelper.isForbiddenUrl(rawUrl);
    }

    static void registerPreviewWorker(
        String host, Function<WebResourceRequest, WebResourceResponse> handler, BooleanSupplier isOffline
    ) {
        if (host == null || host.isEmpty() || handler == null) return;
        PREVIEW_WORKERS.put(host.toLowerCase(Locale.ROOT),
            new PreviewWorker(handler, isOffline == null ? () -> true : isOffline));
    }

    static void unregisterPreviewWorker(String host) {
        if (host == null || host.isEmpty()) return;
        PREVIEW_WORKERS.remove(host.toLowerCase(Locale.ROOT));
    }

    static boolean hasPreviewWorker(String host) {
        return host != null && !host.isEmpty() && PREVIEW_WORKERS.containsKey(host.toLowerCase(Locale.ROOT));
    }

    static boolean hasActiveOfflinePreview() {
        for (PreviewWorker pw : PREVIEW_WORKERS.values()) {
            if (pw != null && pw.isOffline().getAsBoolean()) return true;
        }
        return false;
    }

    private static String normalizePreviewHostKey(Uri u) {
        if (u == null || !"https".equalsIgnoreCase(u.getScheme())) return null;
        String auth = u.getEncodedAuthority();
        if (auth == null || auth.isEmpty()) return null;
        String low = auth.toLowerCase(Locale.ROOT);
        return low.endsWith(":443") ? low.substring(0, low.length() - 4) : low;
    }

    private static void installDevWorkerGuard() {
        ServiceWorkerController controller = ServiceWorkerController.getInstance();
        var settings = controller.getServiceWorkerWebSettings();
        settings.setBlockNetworkLoads(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        controller.setServiceWorkerClient(new ServiceWorkerClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                // Android also routes dedicated worker imports through this client:
                // 1. All Service-Worker registrations/fetches are blocked first;
                // 2. Verified document workers use their exact signed static allowlist;
                // 3. Registered HTML preview virtual hosts route through BrowserPreviewProxy;
                // 4. Internal/gateway origins are blocked; active offline/unapproved previews block external workers;
                // 5. Dedicated Web Workers for ordinary pages/dev servers in BrowserToolPanel pass through.
                if (request == null || header(request, "Service-Worker") != null) return blocked();
                Uri u = request.getUrl();
                String raw = u == null ? "" : u.toString();
                String authority = u == null ? null : u.getEncodedAuthority();
                ToolWebPane pane = authority == null ? null : DOCUMENT_WORKERS.get(authority);
                if (pane != null) {
                    if (pane.web == null) return blocked();
                    String path = pane.readPath(request);
                    return path != null && pane.verified.test(path) ? pane.readVerified(path) : blocked();
                }
                String previewKey = normalizePreviewHostKey(u);
                PreviewWorker preview = previewKey == null ? null : PREVIEW_WORKERS.get(previewKey);
                if (preview != null) {
                    WebResourceResponse resp = preview.handler().apply(request);
                    return resp != null ? resp : blocked();
                }
                String host = u == null ? null : u.getHost();
                if (isBlockedWorkerTarget(host, raw)) return blocked();
                if (hasActiveOfflinePreview() && !BrowserWebViewHelper.isLocalDataScheme(raw)) return blocked();
                return null;
            }
        });
    }

    void start(int background) {
        if (web != null) return;
        ensureWebViewHardened();
        WebView view;
        try { view = new WebView(getContext()); }
        catch (RuntimeException unavailable) { post(failed); return; }
        web = view;
        if (policy == Policy.DOCUMENT) DOCUMENT_WORKERS.put(host, this);
        view.setBackgroundColor(background);
        view.setFocusable(true);
        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        if (policy != Policy.TERMINAL) settings.setBlockNetworkLoads(true);
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptThirdPartyCookies(view, false);
        view.setWebViewClient(new Client());
        addView(view, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        view.loadUrl(origin + entry);
    }

    void setActive(boolean value) {
        active = value;
        WebView view = web;
        if (view == null) return;
        if (value) view.onResume();
        else {
            view.clearFocus();
            view.onPause(); // Per-view only; pauseTimers would also affect other tools.
        }
    }

    void setToolBackground(int color) { if (web != null) web.setBackgroundColor(color); }

    void postMessage(String message) {
        if (port != null) port.postMessage(new WebMessage(message));
    }

    void destroy() {
        WebView view = web;
        if (view == null) return;
        web = null;
        active = false;
        DOCUMENT_WORKERS.remove(host, this);
        closePort();
        if (view.getParent() instanceof ViewGroup parent) parent.removeView(view);
        view.destroy();
    }

    private void closePort() {
        if (port != null) {
            port.close();
            port = null;
        }
    }

    private String readPath(WebResourceRequest request) {
        Uri url = request.getUrl();
        if (!"GET".equals(request.getMethod()) || !"https".equals(url.getScheme())
                || !host.equals(url.getEncodedAuthority()) || url.getFragment() != null) return null;
        String path = url.getEncodedPath();
        return path == null || url.getEncodedQuery() == null ? path : path + "?" + url.getEncodedQuery();
    }

    private WebResourceResponse readVerified(String path) {
        if (web == null) return blocked();
        WebResourceResponse result = NativeHostBridge.fetchStatic(path);
        if ((result == null || result.getStatusCode() != 200) && web != null
                && DevBridgeClient.refreshAndProve(getContext()) == null) {
            closeQuietly(result);
            result = NativeHostBridge.fetchStatic(path);
        }
        if (web == null) {
            closeQuietly(result);
            return blocked();
        }
        if (result == null) return response(503, "Tool asset unavailable");
        if (policy == Policy.DOCUMENT && result.getStatusCode() == 200) {
            // Workers need their own CSP. Their code and all imports remain on the signed asset allowlist.
            result.setResponseHeaders(assetHeaders);
        }
        return result;
    }

    private static void closeQuietly(WebResourceResponse resp) {
        if (resp == null) return;
        java.io.InputStream data = resp.getData();
        if (data != null) {
            try { data.close(); } catch (IOException ignored) { /* 丢弃未交付响应流 */ }
        }
    }

    private static String header(WebResourceRequest request, String key) {
        Map<String, String> headers = request == null ? null : request.getRequestHeaders();
        if (headers == null) return null;
        for (var h : headers.entrySet()) if (key.equalsIgnoreCase(h.getKey())) return h.getValue();
        return null;
    }

    private final class Client extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { return true; }
        @Override public boolean shouldOverrideUrlLoading(WebView view, String url) { return true; }

        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            String path = readPath(request);
            if (view != web || path == null) return blocked();
            if (request.isForMainFrame() != entry.equals(path)) return blocked();
            BundledAsset asset = bundled.get(path);
            if (asset != null) {
                try {
                    // The thin host belongs to the signed dev APK; older gateways need not serve it.
                    return new WebResourceResponse(asset.mime(), "UTF-8", 200, "OK", assetHeaders,
                        getContext().getAssets().open(asset.name()));
                } catch (IOException missing) {
                    return response(500, "Tool asset unavailable");
                }
            }
            if (verified.test(path)) return readVerified(path);
            // WebResourceRequest has no POST body. Writes, if needed, use typed messages on the private port.
            return api != null && (active || policy == Policy.DOCUMENT) && path.startsWith("/api/")
                ? api.read(path, header(request, "Range")) : blocked();
        }

        @Override public void onPageFinished(WebView view, String url) {
            if (web != view || port != null || inbound == null || !(origin + entry).equals(url)) return;
            WebMessagePort[] channel = view.createWebMessageChannel();
            port = channel[0];
            port.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                @Override public void onMessage(WebMessagePort source, WebMessage message) {
                    String text = message.getData();
                    if (source == port && text != null && text.length() <= MAX_MESSAGE) inbound.accept(text);
                }
            });
            view.postWebMessage(new WebMessage("hachineo-tool", new WebMessagePort[]{channel[1]}), Uri.parse(origin));
        }

        @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            if (web == view) {
                // Renderer death is not a request to end a gateway process.
                destroy();
                failed.run();
            }
            return true;
        }
    }

    private static WebResourceResponse blocked() { return response(403, "Forbidden"); }

    static WebResourceResponse response(int status, String reason) {
        return new WebResourceResponse("text/plain", "UTF-8", status, reason,
            Map.of("Cache-Control", "no-store"), new ByteArrayInputStream(new byte[0]));
    }
}
