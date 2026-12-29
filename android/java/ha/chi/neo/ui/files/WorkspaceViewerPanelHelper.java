package ha.chi.neo.ui.files;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import ha.chi.neo.ui.model.ViewerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** WorkspaceViewerPanel 的异步加载流水线、溢出菜单弹窗、标题圆点行与通用布局/线程工具。 */
final class WorkspaceViewerPanelHelper {
    static final String PREF_MD_MODE = "cc.vw.mdmode";
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    record LoadedText(ViewerModels.FileKind kind, ViewerModels.DecodedText decoded, long effSize, long effMtime,
                      String mime, boolean ro, boolean effRo, ViewerModels.DraftPayload draft,
                      boolean startPreview, List<WorkspaceViewerMdHelper.MdChunkItem> initialChunks) {}

    interface LoadCallbacks {
        void onError(String err, Runnable retry);
        void onDir(String path);
        void onInfoCard(ViewerModels.FileKind kind, long size, String mime, boolean ro, boolean sniffedBin);
        void onTextLoaded(LoadedText loaded);
    }

    private WorkspaceViewerPanelHelper() {}

    static boolean loadFileAsync(ExecutorService io, Handler main, Context appCtx, WorkspaceViewerBackend backend,
                                 String path, String nameHint, String arcPath, int line, boolean clearDraftOnSuccess,
                                 boolean keepMdPreview, BooleanSupplier stillValid, LoadCallbacks cb, Runnable retry) {
        return submit(io, () -> {
            try {
                WorkspaceViewerBackend.StatResult st = backend.stat(path);
                if (!stillValid.getAsBoolean()) return;
                if (st == null || !st.ok()) {
                    String err = (st != null && !st.error().isEmpty()) ? st.error() : UiCopy.readFailed();
                    main.post(() -> { if (stillValid.getAsBoolean()) cb.onError(err, retry); });
                    return;
                }
                if (st.dir()) {
                    main.post(() -> { if (stillValid.getAsBoolean()) cb.onDir(path); });
                    return;
                }
                long sz = Math.max(0L, st.size());
                long mt = Math.max(0L, st.mtime());
                boolean ro = st.readonly() || !arcPath.isEmpty();
                ViewerModels.FileKind kind = ViewerModels.classify(nameHint, "", st.kind(), sz);
                if (kind == ViewerModels.FileKind.TEXT
                        || kind == ViewerModels.FileKind.MARKDOWN
                        || kind == ViewerModels.FileKind.HTML) {
                    loadTextPayload(main, appCtx, backend, path, kind, sz, mt, ro, line,
                        clearDraftOnSuccess, keepMdPreview, stillValid, cb, retry);
                } else {
                    main.post(() -> { if (stillValid.getAsBoolean()) cb.onInfoCard(kind, sz, "", ro, false); });
                }
            } catch (Exception e) {
                String err = safeErr(e);
                main.post(() -> { if (stillValid.getAsBoolean()) cb.onError(err, retry); });
            }
        });
    }

    static void loadTextFallbackAsync(ExecutorService io, Handler main, Context appCtx, WorkspaceViewerBackend backend,
                                      String path, long sz, long mt, boolean ro,
                                      BooleanSupplier stillValid, LoadCallbacks cb, Runnable retry) {
        submit(io, () -> {
            try {
                loadTextPayload(main, appCtx, backend, path, ViewerModels.FileKind.TEXT, sz, mt, ro, 0,
                    false, false, stillValid, cb, retry);
            } catch (Exception e) {
                String err = safeErr(e);
                main.post(() -> { if (stillValid.getAsBoolean()) cb.onError(err, retry); });
            }
        });
    }

    private static void loadTextPayload(Handler main, Context appCtx, WorkspaceViewerBackend backend, String path,
                                        ViewerModels.FileKind kind, long statSize, long statMtime, boolean ro,
                                        int line, boolean clearDraftOnSuccess, boolean keepMdPreview,
                                        BooleanSupplier stillValid, LoadCallbacks cb, Runnable retry) throws Exception {
        WorkspaceViewerBackend.RawFileResult raw = backend.readRaw(path);
        if (!stillValid.getAsBoolean()) return;
        if (raw == null) {
            main.post(() -> { if (stillValid.getAsBoolean()) cb.onError(UiCopy.readFailed(), retry); });
            return;
        }
        if (raw.tooLarge()) {
            long bigSz = Math.max(statSize, raw.size());
            main.post(() -> {
                if (stillValid.getAsBoolean()) {
                    cb.onInfoCard(ViewerModels.FileKind.TOO_LARGE, bigSz, raw.contentType(), ro, false);
                }
            });
            return;
        }
        if (!raw.ok()) {
            String err = raw.error().isEmpty() ? UiCopy.readFailed() : raw.error();
            main.post(() -> { if (stillValid.getAsBoolean()) cb.onError(err, retry); });
            return;
        }
        ViewerModels.DecodedText decoded = ViewerModels.decodeBytes(raw.bytes());
        if (!stillValid.getAsBoolean()) return;
        if (decoded.binary()) {
            main.post(() -> {
                if (stillValid.getAsBoolean()) {
                    cb.onInfoCard(ViewerModels.FileKind.BINARY, raw.bytes().length, raw.contentType(), ro, true);
                }
            });
            return;
        }
        long effSize = raw.bytes().length;
        long effMtime = raw.mtime() > 0L ? raw.mtime() : statMtime;
        boolean effRo = ro || decoded.readonly();
        ViewerModels.DraftPayload dp = (!clearDraftOnSuccess && !effRo && !path.isEmpty())
            ? ViewerModels.DraftPayload.fromJson(UiPrefsStore.getDraft(appCtx, path))
            : null;
        boolean hasDiffDraft = dp != null && !dp.text().equals(decoded.text());
        boolean preferPreview = effRo || !"edit".equals(UiPrefsStore.getString(appCtx, PREF_MD_MODE, "preview"));
        boolean startPreview = kind == ViewerModels.FileKind.MARKDOWN && line <= 0
            && (keepMdPreview || (!hasDiffDraft && preferPreview));
        List<WorkspaceViewerMdHelper.MdChunkItem> initialChunks = startPreview
            ? WorkspaceViewerMdHelper.parseMarkdownChunks(decoded.text())
            : null;
        LoadedText loaded = new LoadedText(
            kind, decoded, effSize, effMtime, raw.contentType(), ro, effRo, dp, startPreview, initialChunks);
        main.post(() -> { if (stillValid.getAsBoolean()) cb.onTextLoaded(loaded); });
    }

    static boolean installApkAsync(ExecutorService apkIo, Handler main, WorkspaceViewerBackend backend,
                                   String apkPath, Consumer<WorkspaceViewerBackend.SimpleResult> onDone) {
        return submit(apkIo, () -> {
            WorkspaceViewerBackend.SimpleResult res;
            try {
                res = backend.installApk(apkPath);
            } catch (Exception e) {
                res = new WorkspaceViewerBackend.SimpleResult(false, safeErr(e), 0);
            }
            WorkspaceViewerBackend.SimpleResult out = res != null
                ? res
                : new WorkspaceViewerBackend.SimpleResult(false, NativeTheme.t("安装失败"), 0);
            main.post(() -> onDone.accept(out));
        });
    }

    static PopupWindow showOverflowPopup(Context ctx, NativeTheme theme, View anchor,
                                         Consumer<LinearLayout> populateRows, Consumer<PopupWindow> onDismissed) {
        LinearLayout menu = vCol(ctx);
        menu.setMinimumWidth(theme.dp(176));
        PageShellKit.applyCardChrome(menu, theme, new GradientDrawable(), 6, 6);
        populateRows.accept(menu);
        PopupWindow pop = new PopupWindow(menu, WC, WC, true);
        ThemeDialogHelper.preparePopupWindow(pop, ctx, new ColorDrawable(Color.TRANSPARENT));
        menu.measure(
            View.MeasureSpec.makeMeasureSpec(theme.dp(240), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        pop.setOnDismissListener(() -> onDismissed.accept(pop));
        pop.showAsDropDown(anchor, -Math.max(0, menu.getMeasuredWidth() - anchor.getWidth()), theme.dp(4));
        return pop;
    }

    static void addMenuRow(Context ctx, NativeTheme theme, LinearLayout menu,
                           String icon, String label, Runnable dismissPopup, Runnable action) {
        LinearLayout row = hRow(ctx);
        row.setMinimumHeight(theme.dp(38));
        row.setPadding(theme.dp(10), theme.dp(6), theme.dp(12), theme.dp(6));
        row.setBackground(WorkspaceFilesPane.ripple(theme, 8, 0));
        row.setClickable(true);
        row.setFocusable(true);
        ImageView iv = iconView(ctx);
        ThemeIcons.applyTo(iv, icon, theme.fgSub);
        row.addView(iv, llp(theme.dp(16), theme.dp(16), 0, 0, theme.dp(10), 0, 0f));
        TextView tv = makeTv(ctx, true, TextUtils.TruncateAt.END);
        styleTv(tv, theme, 13.5f, false, false, theme.fg);
        tv.setText(label);
        row.addView(tv, ww());
        row.setOnClickListener(v -> {
            dismissPopup.run();
            action.run();
        });
        menu.addView(row, mw());
    }

    static void addTextDocMenuRows(Context ctx, NativeTheme theme, LinearLayout menu,
                                   WorkspaceEditorPane editorPane, boolean canDiff,
                                   Runnable dismissPopup, Runnable onDiff, Runnable onReload) {
        addMenuRow(ctx, theme, menu, "ic_tool_read",
            NativeTheme.t("换行") + (editorPane.isWrap() ? " ✓" : ""), dismissPopup, editorPane::toggleWrap);
        if (!editorPane.isReadOnly() && canDiff) {
            addMenuRow(ctx, theme, menu, "ic_git_branch", NativeTheme.t("对比"), dismissPopup, onDiff);
        }
        addMenuRow(ctx, theme, menu, "ic_refresh", NativeTheme.t("重新载入"), dismissPopup, onReload);
    }

    static void dismissPopupSafe(PopupWindow pop) {
        if (pop == null) return;
        try {
            if (pop.isShowing()) pop.dismiss();
        } catch (Exception ignored) {
            /* 浮层已销毁 */
        }
    }

    static TextView makeApkPathView(Context ctx, NativeTheme theme, String targetPath) {
        TextView pathTv = makeTv(ctx, false, null);
        styleTv(pathTv, theme, 12f, false, true, theme.fgMuted);
        pathTv.setText(targetPath);
        return pathTv;
    }

    static final class TitleDotRow extends ViewGroup {
        private final View title;
        private final View dot;

        TitleDotRow(Context c, View title, View dot) {
            super(c);
            this.title = title;
            this.dot = dot;
            addView(title);
            addView(dot);
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            int avail = MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED
                ? Integer.MAX_VALUE
                : Math.max(0, MeasureSpec.getSize(ws));
            int dw = 0, dh = 0;
            int u = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            if (dot.getVisibility() == VISIBLE) {
                dot.measure(MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST), u);
                dw = dot.getMeasuredWidth();
                dh = dot.getMeasuredHeight();
            }
            int titleMode = avail == Integer.MAX_VALUE ? MeasureSpec.UNSPECIFIED : MeasureSpec.AT_MOST;
            title.measure(MeasureSpec.makeMeasureSpec(Math.max(0, avail - dw), titleMode), u);
            setMeasuredDimension(
                resolveSize(title.getMeasuredWidth() + dw, ws),
                resolveSize(Math.max(title.getMeasuredHeight(), dh), hs));
        }

        @Override
        protected void onLayout(boolean ch, int l, int t, int r, int b) {
            int h = b - t;
            int tw = title.getMeasuredWidth();
            int th = title.getMeasuredHeight();
            int ty = (h - th) / 2;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            int tx = rtl ? (r - l - tw) : 0;
            title.layout(tx, ty, tx + tw, ty + th);
            if (dot.getVisibility() == VISIBLE) {
                int dw = dot.getMeasuredWidth();
                int dh = dot.getMeasuredHeight();
                int dy = (h - dh) / 2;
                int dx = rtl ? (tx - dw) : (tx + tw);
                dot.layout(dx, dy, dx + dw, dy + dh);
            }
        }
    }

    static String iconForKind(ViewerModels.FileKind k) {
        return switch (k) {
            case MARKDOWN, TEXT -> "ic_tool_read";
            case HTML -> "ic_tool_web";
            case APK -> "ic_cube";
            case ARCHIVE -> "ic_archive";
            case IMAGE -> "ic_tool_img";
            case AUDIO -> "ic_media_audio";
            case VIDEO -> "ic_media_video";
            default -> "ic_file";
        };
    }

    static String kindLabel(ViewerModels.FileKind k) {
        return switch (k) {
            case MARKDOWN -> "Markdown";
            case HTML -> "HTML";
            case APK -> "APK";
            case PDF -> "PDF";
            case OFFICE -> "Office";
            case ARCHIVE -> NativeTheme.t("压缩包");
            case IMAGE -> NativeTheme.t("图片");
            case AUDIO -> "Audio";
            case VIDEO -> "Video";
            case BINARY -> NativeTheme.t("二进制");
            default -> NativeTheme.t("文件");
        };
    }

    static LinearLayout hRow(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setBaselineAligned(false);
        return l;
    }

    static LinearLayout vCol(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static ImageView iconView(Context c) {
        ImageView iv = new ImageView(c);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        return iv;
    }

    static ImageView iconBtn(Context c, NativeTheme t, String ic, String desc, Runnable cb) {
        ImageView iv = iconView(c);
        int p = t.dp(7);
        iv.setPadding(p, p, p, p);
        iv.setContentDescription(desc);
        iv.setTooltipText(desc);
        iv.setFocusable(true);
        iv.setOnClickListener(v -> cb.run());
        ThemeIcons.applyTo(iv, ic, t.fgSub);
        return iv;
    }

    static TextView makeTv(Context c, boolean single, TextUtils.TruncateAt ellip) {
        TextView tv = new TextView(c);
        tv.setIncludeFontPadding(false);
        tv.setSingleLine(single);
        if (ellip != null) tv.setEllipsize(ellip);
        return tv;
    }

    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, boolean mono, int col) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(mono ? t.monoTypeface : (bold ? t.uiBoldTypeface : t.uiTypeface));
        tv.setTextColor(col);
    }

    static View div(Context c, NativeTheme t) {
        View d = new View(c);
        d.setLayoutParams(new LinearLayout.LayoutParams(MP, t.borderPx(1f)));
        return d;
    }

    static LinearLayout.LayoutParams mw() { return new LinearLayout.LayoutParams(MP, WC); }
    static LinearLayout.LayoutParams ww() { return new LinearLayout.LayoutParams(WC, WC); }

    static LinearLayout.LayoutParams llp(int w, int h, int ms, int mt, int me, int mb, float wt) {
        LinearLayout.LayoutParams l = wt > 0f
            ? new LinearLayout.LayoutParams(w, h, wt)
            : new LinearLayout.LayoutParams(w, h);
        l.setMarginStart(ms);
        l.topMargin = mt;
        l.setMarginEnd(me);
        l.bottomMargin = mb;
        return l;
    }

    static ExecutorService newDaemon(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    static boolean submit(ExecutorService exec, Runnable task) {
        if (exec.isShutdown()) return false;
        try {
            exec.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            /* 执行器已关闭 */
            return false;
        }
    }

    static String safeErr(Exception e) {
        String m = e == null ? "" : e.getMessage();
        return (m == null || m.isEmpty()) ? UiCopy.opFailed() : m;
    }

    static Activity findActivity(Context ctx) {
        for (Context c = ctx; c instanceof ContextWrapper cw; c = cw.getBaseContext()) {
            if (c instanceof Activity a) return a;
        }
        return ctx instanceof Activity a ? a : null;
    }
}
