package ha.chi.neo.ui.web;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebResourceResponse;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.ToolDocument;
import ha.chi.neo.ui.net.ToolGatewayClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;

/** A single file binding. The WebView reads only this file or its validated Office rendition. */
public final class DocumentToolPanel extends ToolPanel {
    private static final String ENTRY = "/document.html", DATA = "/api/document";
    private static final Map<String, ToolWebPane.BundledAsset> ASSETS = Map.of(
        ENTRY, asset("document.html", "text/html"),
        "/document.css", asset("document.css", "text/css"),
        "/document.js", asset("document.js", "text/javascript"),
        "/document-pdf.js", asset("document-pdf.js", "text/javascript"),
        "/document-office.js", asset("document-office.js", "text/javascript"));
    private static final Set<String> PDF = Set.of("/pdfjs/compat.mjs", "/pdfjs/pdf.min.mjs",
        "/pdfjs/pdf.worker.compat.mjs", "/pdfjs/pdf.worker.min.mjs", "/pdfjs/wasm/jbig2.wasm", "/pdfjs/wasm/openjpeg.wasm",
        "/pdfjs/wasm/qcms_bg.wasm", "/pdfjs/wasm/jbig2_nowasm_fallback.js", "/pdfjs/wasm/openjpeg_nowasm_fallback.js");
    private static final Set<String> WORD = Set.of("/office/docx-worker.js", "/office/mammoth.browser.min.js");
    private static final Set<String> SHEET = Set.of("/office/sheet-worker.js", "/office/xlsx.full.min.js", "/office/sheet-model.js");
    public enum LayoutAction { OPEN_WEB, CONVERT_PDF, OPEN_PDF }

    public static final class LayoutState {
        private final boolean nativePdf;
        private boolean pdfMode;
        private boolean retryVisible;
        private String converted = "";

        public LayoutState(boolean nativePdf) {
            this(nativePdf, nativePdf);
        }

        public LayoutState(boolean nativePdf, boolean initialPdfMode) {
            this.nativePdf = nativePdf;
            this.pdfMode = nativePdf || initialPdfMode;
        }

        public boolean isPdfMode() { return pdfMode; }
        public boolean isRetryVisible() { return retryVisible; }
        public String converted() { return converted; }

        public LayoutAction open() {
            retryVisible = false;
            if (pdfMode && !nativePdf && converted.isEmpty()) return LayoutAction.CONVERT_PDF;
            return pdfMode ? LayoutAction.OPEN_PDF : LayoutAction.OPEN_WEB;
        }

        public LayoutAction toggleLayout() {
            pdfMode = !pdfMode;
            return open();
        }

        public LayoutAction onConvertResult(boolean ok, String nextConverted) {
            if (!ok || nextConverted == null || nextConverted.isEmpty()) {
                retryVisible = true;
                return null;
            }
            converted = nextConverted;
            pdfMode = true;
            return open();
        }

        public void onOpenFailed() {
            retryVisible = true;
            if (pdfMode && !nativePdf) converted = "";
        }
    }

    private final ToolDocument file;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "native-document"));
    private final Runnable loadTimeout = () -> fail("");
    private final TextView convert, retry;
    private final LayoutState layout;
    private ToolGatewayClient reads, conversion;
    private ToolWebPane page;
    private boolean disposed, ready;
    private long epoch;

    public DocumentToolPanel(Context context, NativeTheme theme, ToolDocument file, Runnable onClose,
                             Runnable onPdfTools) {
        this(context, theme, file, onClose, onPdfTools, null);
    }

    public DocumentToolPanel(Context context, NativeTheme theme, ToolDocument file, Runnable onClose,
                             Runnable onPdfTools, Runnable onShare) {
        super(context, theme, file.name(), onClose);
        this.file = file;
        this.layout = new LayoutState(file.kind() == ToolDocument.Kind.PDF,
            file.kind() == ToolDocument.Kind.PDF || file.kind() == ToolDocument.Kind.OFFICE);
        if (onPdfTools != null) action("PDF", NativeTheme.t("PDF 工具箱"), onPdfTools);
        convert = action(NativeTheme.t("原版式"), NativeTheme.t("原版式"), this::switchLayout);
        convert.setVisibility(file.kind() == ToolDocument.Kind.DOCX || file.kind() == ToolDocument.Kind.SHEET ? VISIBLE : GONE);
        retry = action(UiCopy.retry(), UiCopy.retry(), this::open);
        retry.setVisibility(GONE);
        if (onShare != null) iconAction("ic_share", UiCopy.share(), onShare);
        open();
    }

    private void open() {
        if (disposed || conversion != null) return;
        LayoutAction act = layout.open();
        if (act == LayoutAction.CONVERT_PDF) { convert(); return; }
        boolean pdfMode = act == LayoutAction.OPEN_PDF;
        retirePage();
        retry.setVisibility(GONE);
        status(UiCopy.loading());
        Source source = new Source(pdfMode && file.kind() != ToolDocument.Kind.PDF ? layout.converted() : file.fileRequest(), pdfMode);
        String kind = pdfMode ? "pdf" : file.kind() == ToolDocument.Kind.DOCX ? "docx" : "sheet";
        Predicate<String> assets = verifiedAssets(kind);
        var client = new ToolGatewayClient(getContext());
        reads = client;
        long ticket = epoch;
        page = new ToolWebPane(getContext(), ENTRY, ASSETS, assets,
            (path, range) -> read(client, source, path, range), raw -> received(ticket, kind, raw),
            () -> { if (ticket == epoch) fail(""); }, ToolWebPane.Policy.DOCUMENT);
        body.addView(page);
        page.setActive(true);
        page.start(theme.bg);
        ui.postDelayed(loadTimeout, 15000L);
    }

    private static Predicate<String> verifiedAssets(String kind) {
        if (kind.equals("docx")) return WORD::contains;
        if (kind.equals("sheet")) return SHEET::contains;
        return path -> PDF.contains(path) || path.matches("/pdfjs/cmaps/[A-Za-z0-9_-]{1,64}\\.bcmap");
    }

    private record Source(String request, boolean pdf) {}

    private static WebResourceResponse read(ToolGatewayClient client, Source source, String path, String range) {
        if (!DATA.equals(path)) return ToolWebPane.response(403, "Forbidden");
        if (!source.pdf() && range != null) return ToolWebPane.response(416, "Range not supported");
        try {
            var result = client.stream(source.request(), range, source.pdf() ? ToolDocument.PDF_LIMIT : ToolDocument.OFFICE_LIMIT);
            if (result.body() == null) {
                int code = result.status();
                return ToolWebPane.response(code >= 400 && code <= 599 ? code : 502, "Document unavailable");
            }
            if (!source.pdf() && result.status() != 200) {
                result.body().close();
                return ToolWebPane.response(502, "Document unavailable");
            }
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Cache-Control", "no-store");
            headers.put("X-Content-Type-Options", "nosniff");
            headers.put("Content-Security-Policy", "sandbox; default-src 'none'");
            String length = Long.toString(result.length());
            if (source.pdf()) {
                headers.put("Content-Length", length);
                headers.put("Accept-Ranges", "bytes");
                if (result.status() == 206) headers.put("Content-Range", result.range());
            } else {
                // WebView generates Content-Length from InputStream.available() before adding our headers.
                // That describes buffered bytes, not the whole file. Pass the validated size separately.
                headers.put("X-Document-Length", length);
            }
            return new WebResourceResponse("application/octet-stream", null, result.status(),
                result.status() == 206 ? "Partial Content" : "OK", headers, result.body());
        } catch (IOException e) { return ToolWebPane.response(503, "Document unavailable"); }
    }

    private void received(long ticket, String kind, String raw) {
        if (disposed || ticket != epoch) return;
        Map<String, Object> data;
        try { data = MiniJson.asObj(MiniJson.parse(raw)); }
        catch (IllegalArgumentException error) { return; }
        switch (MiniJson.str(data, "type", "")) {
            case "ready" -> {
                if (ready) return;
                ready = true;
                ui.removeCallbacks(loadTimeout);
                ui.postDelayed(loadTimeout, 130000L);
                sendTheme();
                page.postMessage(JsonWriter.stringify(Map.of("type", "open", "kind", kind, "url", DATA)));
            }
            case "shown" -> {
                if (!ready) return;
                ui.removeCallbacks(loadTimeout);
                if (conversion == null) status("");
            }
            case "failed" -> { if (ready && conversion == null) fail(""); }
            default -> { /* The content cannot originate application actions. */ }
        }
    }

    private void switchLayout() {
        if (disposed || conversion != null) return;
        layout.toggleLayout();
        updateLayoutLabel();
        open();
    }

    private void convert() {
        if (disposed || conversion != null) return;
        retirePage();
        var job = new ToolGatewayClient(getContext());
        conversion = job;
        convert.setEnabled(false);
        retry.setVisibility(GONE);
        ui.removeCallbacks(loadTimeout);
        status(NativeTheme.t("正在用 LibreOffice 转成 PDF…"));
        worker.execute(() -> {
            String path = "", error = "";
            try (job) {
                var reply = job.json("POST", "/api/office/pdf", file.pathBody(), 250000);
                if (MiniJson.bool(reply.object(), "missing", false)) error = "主力网关还没有安装 LibreOffice";
                else if (reply.ok() && MiniJson.bool(reply.object(), "ok", false)) {
                    path = file.convertedRequest(MiniJson.str(reply.object(), "url", ""));
                }
            } catch (IOException | IllegalArgumentException failed) { /* Display a localized retry, not an upstream URL. */ }
            String next = path, problem = error;
            ui.post(() -> {
                if (disposed || conversion != job) return;
                conversion = null;
                convert.setEnabled(true);
                if (layout.onConvertResult(!next.isEmpty(), next) == null) { fail(problem); return; }
                updateLayoutLabel();
                open();
            });
        });
    }

    private void updateLayoutLabel() {
        String label = layout.isPdfMode() ? NativeTheme.t("网页版式") : NativeTheme.t("原版式");
        convert.setText(label);
        convert.setContentDescription(label);
        convert.setTooltipText(label);
    }

    private void fail(String error) {
        if (disposed) return;
        retirePage();
        layout.onOpenFailed();
        retry.setVisibility(VISIBLE);
        status(NativeTheme.t(error.isEmpty() ? "文档未能打开" : error));
    }

    @Override public void applyTheme(NativeTheme next) { super.applyTheme(next); sendTheme(); }
    private void sendTheme() {
        if (!ready || page == null) return;
        page.setToolBackground(theme.bg);
        page.postMessage(JsonWriter.stringify(Map.ofEntries(Map.entry("type", "theme"),
            Map.entry("bg", ThemeTokens.toLowerHex(theme.bg)), Map.entry("fg", ThemeTokens.toLowerHex(theme.fg)),
            Map.entry("line", ThemeTokens.toLowerHex(theme.border)), Map.entry("surface", ThemeTokens.toLowerHex(theme.tokens.bg2)),
            Map.entry("lang", NativeHostBridge.lang()), Map.entry("previous", NativeTheme.t("上一页")),
            Map.entry("next", NativeTheme.t("下一页")), Map.entry("password", NativeTheme.t("PDF 密码")),
            Map.entry("open", UiCopy.open()), Map.entry("empty", NativeTheme.t("文件是空的")),
            Map.entry("partial", NativeTheme.t("只显示开头的一部分")), Map.entry("worksheet", NativeTheme.t("工作表")))));
    }

    private void retirePage() {
        epoch++;
        ready = false;
        ui.removeCallbacks(loadTimeout);
        if (reads != null) { reads.close(); reads = null; }
        if (page != null) { page.destroy(); body.removeView(page); page = null; }
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (page != null) page.setActive(visibility == VISIBLE);
    }

    @Override public void destroy() {
        if (disposed) return;
        disposed = true;
        retirePage();
        ui.removeCallbacksAndMessages(null);
        if (conversion != null) { conversion.close(); conversion = null; }
        worker.shutdownNow();
    }

    private static ToolWebPane.BundledAsset asset(String name, String mime) {
        return new ToolWebPane.BundledAsset("native-documents/" + name, mime);
    }
}
