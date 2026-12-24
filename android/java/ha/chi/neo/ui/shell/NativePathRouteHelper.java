package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import ha.chi.neo.ui.theme.UiToast;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.chat.core.ChatLightboxDialog;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.PathTarget;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.net.WorkspaceFileClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 统一本地路径 / file:// 路由、原生只读代码预览、APK 安装、音视频打开、分享与 SAF 导出助手。
 */
public final class NativePathRouteHelper {
    private static final long CACHE_TTL_MS = 24L * 60 * 60 * 1000L;
    private static volatile Handler mainHandler;
    private static final ExecutorService IO = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "path-route-io");
        t.setDaemon(true);
        return t;
    });

    private static Handler main() {
        Handler h = mainHandler;
        return h != null ? h : (mainHandler = new Handler(Looper.getMainLooper()));
    }

    private NativePathRouteHelper() {}

    static final ChatLightboxDialog.ShareDelegate LIGHTBOX_SHARE = new ChatLightboxDialog.ShareDelegate() {
        @Override public boolean isBridgeOnly() { return NativeHostBridge.bridgeOnly(); }
        @Override public File prepareLocalShareFile(Context appCtx, File localFile) throws Exception { return NativeHostBridge.prepareLocalShareFile(appCtx, localFile); }
        @Override public String sanitizeShareFileName(String rawName) { return NativeHostBridge.sanitizeShareFileName(rawName); }
        @Override public void sendSharedFile(Context uiCtx, File staged, String mime) throws Exception { NativeHostBridge.sendSharedFile(uiCtx, staged, mime); }
    };

    public static PathTarget resolveLocalFallback(NativeChatView.LinkAction link) {
        if (link == null) return null;
        if (!link.exactPath().isEmpty()) return PathTarget.ofExactPath(link.exactPath(), link.line());
        String raw = link.target();
        if (raw == null || raw.isEmpty()) return null;
        return raw.regionMatches(true, 0, "file://", 0, 7) ? PathTarget.parse(raw, 0) : PathTarget.parseClassifiedLocal(raw, 0);
    }

    static void openLocalFallback(Activity act, NativeChatView.LinkAction link, NativeImageLoader imageLoader, NativeTheme theme) {
        if (act == null || link == null) return;
        routeLocalTarget(act, resolveLocalFallback(link), imageLoader, theme);
    }

    static void openLocalFallback(Activity act, String rawPath, NativeImageLoader imageLoader, NativeTheme theme) {
        if (act == null || rawPath == null || rawPath.isEmpty()) return;
        PathTarget target = rawPath.regionMatches(true, 0, "file://", 0, 7)
            ? PathTarget.parse(rawPath, 0) : PathTarget.parseClassifiedLocal(rawPath, 0);
        routeLocalTarget(act, target, imageLoader, theme);
    }

    private static void routeLocalTarget(Activity act, PathTarget target, NativeImageLoader imageLoader, NativeTheme theme) {
        if (target == null || target.path().isEmpty()) {
            toast(act, NativeTheme.t("这台设备上没有能处理它的应用"));
            return;
        }
        switch (target.kind()) {
            case IMAGE -> ChatLightboxDialog.show(act, new ImageBlock("link:" + target.path().hashCode(), "",
                "assistant", target.path(), "", target.path(), 0, 0, false), imageLoader, theme, LIGHTBOX_SHARE);
            case APK -> installApk(act, target.path());
            case MEDIA -> openMedia(act, target.path(), target.mimeHint());
            case DIRECTORY -> openDirFallback(act, theme, target.path(), imageLoader);
            case DOCUMENT, ARCHIVE -> {
                File f = new File(target.path());
                if (f.isDirectory()) openDirFallback(act, theme, target.path(), imageLoader);
                else openMedia(act, target.path(), target.mimeHint());
            }
            case TEXT_OR_CODE -> {
                File f = new File(target.path());
                if (f.isDirectory()) openDirFallback(act, theme, target.path(), imageLoader);
                else openNativeTextPreview(act, theme, target.path(), target.line(), null);
            }
        }
    }

    private static void openDirFallback(Activity act, NativeTheme theme, String path, NativeImageLoader imageLoader) {
        IO.execute(() -> {
            try {
                WorkspaceFiles.Directory dir = new WorkspaceFileClient(act).list(path);
                main().post(() -> {
                    if (act.isFinishing() || act.isDestroyed()) return;
                    if (dir.entries().isEmpty()) { toast(act, path); return; }
                    NativeDetailDialogs.showDirFallbackDialog(act, theme, dir,
                        e -> openLocalFallback(act, WorkspaceFiles.child(dir.path(), e), imageLoader, theme));
                });
            } catch (Exception e) {
                main().post(() -> toast(act, NativeTheme.f("加载失败：{0}", safeErr(e))));
            }
        });
    }

    static void installApk(Activity act, String path) {
        openStagedView(act, "apk", path, "application/vnd.android.package-archive");
    }

    static void openMedia(Activity act, String path, String mime) {
        String useMime = (mime == null || mime.isEmpty()) ? PathTarget.guessMime(path) : mime;
        openStagedView(act, "media", path, useMime.isEmpty() ? "*/*" : useMime);
    }

    private static void openStagedView(Activity act, String subDir, String path, String finalMime) {
        if (act == null || path == null || path.isEmpty()) return;
        IO.execute(() -> {
            try {
                Uri uri = NativeHostBridge.shareUriFor(act, stageShareFile(act, subDir, path));
                main().post(() -> {
                    if (act.isFinishing() || act.isDestroyed()) return;
                    try {
                        act.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, finalMime)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK));
                    } catch (ActivityNotFoundException | SecurityException | IllegalArgumentException e) {
                        toast(act, NativeTheme.t("这台设备上没有能处理它的应用"));
                    }
                });
            } catch (Exception e) {
                main().post(() -> toast(act, NativeTheme.f("加载失败：{0}", safeErr(e))));
            }
        });
    }

    static void shareFile(Activity act, String path, String mime) {
        if (act == null || path == null || path.isEmpty()) return;
        final String mimeHint = (mime == null || mime.isEmpty()) ? "" : mime;
        IO.execute(() -> {
            try {
                File staged = null;
                if (!NativeHostBridge.bridgeOnly()) {
                    File local = new File(path);
                    if (local.isFile() && local.canRead()) staged = NativeHostBridge.prepareLocalShareFile(act, local);
                }
                final File finalStaged = staged != null ? staged : stageShareFile(act, "files", path);
                main().post(() -> {
                    if (act.isFinishing() || act.isDestroyed()) return;
                    try {
                        NativeHostBridge.sendSharedFile(act, finalStaged, mimeHint);
                    } catch (ActivityNotFoundException | SecurityException | IllegalArgumentException e) {
                        toast(act, NativeTheme.t("这台设备上没有能处理它的应用"));
                    } catch (Exception e) {
                        toast(act, NativeTheme.f("加载失败：{0}", safeErr(e)));
                    }
                });
            } catch (Exception e) {
                main().post(() -> toast(act, NativeTheme.f("加载失败：{0}", safeErr(e))));
            }
        });
    }

    static boolean startSaveAs(Activity act, int reqCode, String path, String mime) {
        if (act == null || path == null || path.trim().isEmpty()) return false;
        String useMime = (mime == null || mime.isEmpty()) ? PathTarget.guessMime(path) : mime;
        if (useMime.isEmpty()) useMime = "application/octet-stream";
        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(useMime)
                .putExtra(Intent.EXTRA_TITLE, WorkspaceFiles.name(path));
            act.startActivityForResult(intent, reqCode);
            return true;
        } catch (RuntimeException e) {
            toast(act, NativeTheme.t("这台设备上没有能处理它的应用"));
            return false;
        }
    }

    @FunctionalInterface public interface StreamOpener { OutputStream open() throws IOException; }

    public static void writeOnSuccess(int status, InputStream in, StreamOpener sink) throws IOException {
        if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
        try (OutputStream out = sink.open()) {
            if (out == null) throw new IOException("Cannot open destination stream");
            if (in != null) pump(in, out);
            out.flush();
        }
    }

    static void finishSaveAs(Activity act, String sourcePath, int res, Intent data) {
        if (act == null || sourcePath == null || sourcePath.isEmpty()) return;
        if (res != Activity.RESULT_OK || data == null || data.getData() == null) return;
        Uri dest = data.getData();
        IO.execute(() -> {
            boolean startedEmpty = NativeSaveAsHelper.querySize(act.getContentResolver(), dest) == 0L;
            try {
                copyPathToStream(act, sourcePath, () -> act.getContentResolver().openOutputStream(dest, "w"));
                main().post(() -> toast(act, NativeTheme.t("已保存")));
            } catch (Exception e) {
                NativeSaveAsHelper.cleanupFailedDestination(act.getContentResolver(), dest, startedEmpty);
                main().post(() -> toast(act, NativeTheme.f("加载失败：{0}", safeErr(e))));
            }
        });
    }

    static void openNativeTextPreview(Activity act, NativeTheme theme, String path, int line, Runnable onOpenEditor) {
        if (act == null || path == null || path.isEmpty()) return;
        IO.execute(() -> {
            try {
                WorkspaceFiles.Document doc = new WorkspaceFileClient(act).file(path);
                main().post(() -> {
                    if (act.isFinishing() || act.isDestroyed()) return;
                    showTextPreviewDialog(act, theme, path, doc, line, onOpenEditor);
                });
            } catch (Exception e) {
                main().post(() -> toast(act, NativeTheme.f("加载失败：{0}", safeErr(e))));
            }
        });
    }

    private static void showTextPreviewDialog(Activity act, NativeTheme theme, String path,
                                              WorkspaceFiles.Document doc, int line, Runnable onOpenEditor) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(act, null);
        String text = doc.block().code();
        ScrollView sv = new ScrollView(act);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        TextView tv = new TextView(act);
        int pad = t.dp(16);
        tv.setPadding(pad, t.dp(12), pad, t.dp(16));
        tv.setTypeface(t.monoTypeface != null ? t.monoTypeface : Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12.5f));
        tv.setTextColor(t.fg);
        tv.setIncludeFontPadding(false);
        tv.setLineSpacing(t.dpF(3f), 1f);

        int[] range = lineRange(text, line);
        if (range != null) {
            SpannableStringBuilder ssb = new SpannableStringBuilder(text);
            int hl = (t.accent & 0x00FFFFFF) | 0x33000000;
            ssb.setSpan(new BackgroundColorSpan(hl), range[0], range[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            tv.setText(ssb);
        } else {
            tv.setText(text);
        }
        sv.addView(tv, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        String title = WorkspaceFiles.name(path) + (doc.partial() ? " (truncated)" : "");
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(act, t, title, 560);
        gd.setBodyView(sv);
        gd.addFooterButton(NativeTheme.t("关闭"), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("复制"), "subtle", () -> {
            gd.dismiss();
            ChatLivenessSync.copyText(act, text, WorkspaceFiles.name(path));
        });
        if (onOpenEditor != null) {
            gd.addFooterButton(NativeTheme.t("编辑代码"), "primary", () -> { gd.dismiss(); onOpenEditor.run(); });
        } else {
            gd.addFooterButton(NativeTheme.t("分享"), "primary", () -> { gd.dismiss(); shareFile(act, path, ""); });
        }
        gd.show();
        if (range != null) {
            final int start = range[0];
            sv.post(() -> {
                Layout layout = tv.getLayout();
                if (layout == null) return;
                int lineIdx = layout.getLineForOffset(Math.min(start, Math.max(0, tv.length())));
                int top = layout.getLineTop(Math.max(0, lineIdx - 2));
                sv.scrollTo(0, Math.max(0, top));
            });
        }
    }

    @FunctionalInterface private interface ArchiveOp { void run() throws Exception; }

    static void compressItems(Activity act, List<String> items, String destPath, Runnable onDone) {
        if (act == null || items == null || items.isEmpty() || destPath == null || destPath.isEmpty()) return;
        runArchiveOp(act, () -> new WorkspaceFileClient(act).createZipArchive(items, destPath),
            NativeTheme.t("压缩成功"), "压缩", onDone);
    }

    static void extractArchive(Activity act, String path, String destDir, Runnable onDone) {
        if (act == null || path == null || path.isEmpty() || destDir == null || destDir.isEmpty()) return;
        runArchiveOp(act, () -> new WorkspaceFileClient(act).extractArchive(path, destDir),
            NativeTheme.f("{0} 完成", NativeTheme.t("解压")), "解压", onDone);
    }

    private static void runArchiveOp(Activity act, ArchiveOp op, String okMsg, String verbKey, Runnable onDone) {
        IO.execute(() -> {
            try {
                op.run();
                main().post(() -> {
                    if (act.isFinishing() || act.isDestroyed()) return;
                    toast(act, okMsg);
                    if (onDone != null) onDone.run();
                });
            } catch (Exception e) {
                main().post(() -> {
                    if (!act.isFinishing() && !act.isDestroyed()) {
                        toast(act, NativeTheme.f("{0} 失败", NativeTheme.t(verbKey)) + "：" + safeErr(e));
                    }
                });
            }
        });
    }

    private static File stageShareFile(Activity act, String subDir, String path) throws IOException {
        File dir = new File(act.getFilesDir(), "cache/share/" + subDir);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create cache dir");
        long cutoff = System.currentTimeMillis() - CACHE_TTL_MS;
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) if (f.lastModified() < cutoff) deleteRecursivelyQuiet(f);
        String base = NativeHostBridge.sanitizeShareFileName(WorkspaceFiles.name(path));
        java.security.SecureRandom rng = new java.security.SecureRandom();
        File sub;
        do { sub = new File(dir, Long.toString(System.currentTimeMillis(), 36) + "-" + Integer.toHexString(rng.nextInt())); } while (sub.exists());
        if (!sub.mkdirs()) throw new IOException("Cannot create share subdir");
        File dest = new File(sub, base);
        boolean ok = false;
        try {
            copyPathToStream(act, path, () -> new FileOutputStream(dest));
            ok = true;
            return dest;
        } finally { if (!ok) deleteRecursivelyQuiet(sub); }
    }

    private static void deleteRecursivelyQuiet(File target) {
        if (target == null || !target.exists()) return;
        File[] children = target.isDirectory() ? target.listFiles() : null;
        if (children != null) for (File c : children) deleteRecursivelyQuiet(c);
        if (!target.delete()) { /* Best-effort cleanup of expired/incomplete share file. */ }
    }

    private static void copyPathToStream(Activity act, String path, StreamOpener sink) throws IOException {
        String apiPath = "/api/file?path=" + URLEncoder.encode(path, "UTF-8") + "&download=1";
        boolean renewed = false;
        if (!NativeHostBridge.hasGatewayCredentials()) {
            refreshOrThrow(act);
            renewed = true;
        }
        int status = streamFromGateway(apiPath, sink);
        if (!renewed && (status == 401 || status == 403)) {
            refreshOrThrow(act);
            status = streamFromGateway(apiPath, sink);
        }
        if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
    }

    private static void refreshOrThrow(Activity act) throws IOException { String err = DevBridgeClient.refreshAndProve(act); if (err != null) throw new IOException(err); }

    private static int streamFromGateway(String apiPath, StreamOpener sink) throws IOException {
        HttpURLConnection conn = NativeHostBridge.openGateway("GET", apiPath, null);
        try {
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(30000);
            conn.setUseCaches(false);
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                try (InputStream in = conn.getInputStream()) {
                    writeOnSuccess(code, in, sink);
                }
            }
            return code;
        } finally {
            conn.disconnect();
        }
    }

    private static void pump(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[32768];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n > 0) out.write(buf, 0, n);
        }
    }

    private static int[] lineRange(String text, int targetLine) {
        if (targetLine <= 0 || text == null || text.isEmpty()) return null;
        int cur = 1;
        int start = 0;
        int n = text.length();
        while (cur < targetLine && start < n) {
            int nl = text.indexOf('\n', start);
            if (nl < 0) return null;
            start = nl + 1;
            cur++;
        }
        if (start >= n) return null;
        int end = text.indexOf('\n', start);
        if (end < 0) end = n;
        return new int[] { start, Math.max(start, end) };
    }

    private static String safeErr(Exception e) { String m = e.getMessage(); return m == null || m.trim().isEmpty() ? NativeTheme.t("读取失败") : m.trim(); }
    private static void toast(Activity act, String msg) { if (act != null && msg != null && !msg.isEmpty()) UiToast.show(act, msg); }
}
