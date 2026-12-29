package ha.chi.neo.ui.files;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.Editable;
import android.text.Layout;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.ViewerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiCopy;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** WorkspaceEditorPane 的行高亮编辑框、文本插入、异步 I/O 封装与弹窗文案辅助方法。 */
final class WorkspaceEditorPaneHelper {
    static final int MAX_POPUP_DEL_LINES = 40;
    /** 进程级共享单线程草稿串行执行器，消除编辑器快速销毁重开时的跨实例草稿读旧/写覆盖竞态。 */
    static final ExecutorService SHARED_DRAFT_IO = newDaemon("hachineo-editor-draft");
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private WorkspaceEditorPaneHelper() {}

    static final class HighlightEditText extends EditText {
        private final Paint hiPaint = new Paint();
        private int[] lineStarts = new int[0];
        private int hiStartOff = -1;
        private int hiEndOff = -1;

        HighlightEditText(Context c) {
            super(c);
            hiPaint.setStyle(Paint.Style.FILL);
        }

        void setLineStarts(int[] s) { lineStarts = s == null ? new int[0] : s; }
        void setHighlightBandColor(int col) { hiPaint.setColor(col); invalidate(); }

        void setHighlightRange(int st, int en) {
            if (hiStartOff != st || hiEndOff != en) {
                hiStartOff = st;
                hiEndOff = en;
                invalidate();
            }
        }

        void clearHighlight() { setHighlightRange(-1, -1); }

        @Override
        protected void onDraw(Canvas canvas) {
            Layout l = getLayout();
            if (hiStartOff >= 0 && l != null) {
                int len = l.getText() == null ? 0 : l.getText().length();
                int st = Math.max(0, Math.min(hiStartOff, len));
                int en = Math.max(st, Math.min(hiEndOff, len));
                int y = getTotalPaddingTop();
                float top = y + l.getLineTop(l.getLineForOffset(st));
                float bottom = y + l.getLineBottom(l.getLineForOffset(en));
                canvas.drawRect(0f, top, getWidth(), bottom, hiPaint);
            }
            super.onDraw(canvas);
        }
    }

    static int[] computeLineStarts(CharSequence cs, long fileSize) {
        int len = cs == null ? 0 : cs.length();
        if (fileSize > ViewerModels.GUTTER_MAX_BYTES || len > ViewerModels.GUTTER_MAX_BYTES) return null;
        int lines = 1;
        for (int i = 0; i < len; i++) {
            if (cs.charAt(i) == '\n' && ++lines > ViewerModels.GUTTER_MAX_LINES) return null;
        }
        int[] starts = new int[lines];
        for (int i = 0, idx = 1; i < len; i++) {
            if (cs.charAt(i) == '\n') starts[idx++] = i + 1;
        }
        return starts;
    }

    static void insertSnippet(EditText editText, boolean readOnly, String prefix, String suffix) {
        Editable ed = readOnly ? null : editText.getText();
        if (ed == null) return;
        String pre = prefix == null ? "" : prefix;
        String suf = suffix == null ? "" : suffix;
        int len = ed.length();
        int a = Math.max(0, Math.min(editText.getSelectionStart(), len));
        int b = Math.max(0, Math.min(editText.getSelectionEnd(), len));
        int st = Math.min(a, b);
        int en = Math.max(a, b);
        if (st == en) {
            ed.insert(st, pre + suf);
            editText.setSelection(Math.min(ed.length(), st + pre.length()));
        } else {
            CharSequence sel = ed.subSequence(st, en);
            ed.replace(st, en, pre + sel + suf);
            editText.setSelection(st + pre.length(), Math.min(ed.length(), st + pre.length() + sel.length()));
        }
        editText.requestFocus();
    }

    static void insertLinePrefix(EditText editText, boolean readOnly, String prefix) {
        Editable ed = (readOnly || prefix == null || prefix.isEmpty()) ? null : editText.getText();
        if (ed == null) return;
        int pos = Math.max(0, Math.min(editText.getSelectionStart(), ed.length()));
        int ls = pos;
        while (ls > 0 && ed.charAt(ls - 1) != '\n') ls--;
        ed.insert(ls, prefix);
        editText.setSelection(Math.min(ed.length(), pos + prefix.length()));
        editText.requestFocus();
    }

    static TextView makeDialogTv(Context c, NativeTheme theme, float sp, boolean mono, int col, String text) {
        TextView tv = new TextView(c);
        tv.setIncludeFontPadding(false);
        tv.setTypeface(mono ? theme.monoTypeface : theme.uiTypeface);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp));
        tv.setTextColor(col);
        tv.setText(text);
        return tv;
    }

    static void populateHunkDialogBody(Context c, NativeTheme theme, LinearLayout body, ViewerModels.GitHunkMark mark) {
        List<String> dels = mark.deletedLines();
        String title = mark.kind() == ViewerModels.GitHunkMark.Kind.ADDED
            ? NativeTheme.f("第 {0} 行是新加的（上次提交里没有）", mark.startLine())
            : (mark.kind() == ViewerModels.GitHunkMark.Kind.DELETED
                ? NativeTheme.f("这里删掉了 {0} 行：", dels.size())
                : NativeTheme.t("改过；上次提交时是："));
        body.addView(makeDialogTv(c, theme, 13f, false, theme.fgSub, title), new LinearLayout.LayoutParams(MP, WC));
        if (dels.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        int lim = Math.min(dels.size(), MAX_POPUP_DEL_LINES);
        for (int i = 0; i < lim; i++) {
            if (i > 0) sb.append('\n');
            sb.append(dels.get(i));
        }
        if (dels.size() > lim) sb.append("\n…");
        TextView pre = makeDialogTv(c, theme, 12f, true, theme.fg, sb.toString());
        pre.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ThemeTokens.withAlpha(theme.errColor, theme.dark ? 0x26 : 0x1A));
        bg.setCornerRadius(theme.dpF(8f));
        bg.setStroke(theme.borderPx(1f), ThemeTokens.withAlpha(theme.errColor, 0x55));
        pre.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MP, WC);
        lp.topMargin = theme.dp(8);
        body.addView(pre, lp);
    }

    static String formatDraftBanner(long savedAt) {
        String when = savedAt > 0L
            ? DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(savedAt))
            : "";
        return firstLine(NativeTheme.f("上次有没保存的修改（{0}），要恢复吗？\n确定：恢复\n取消：丢掉草稿", when));
    }

    static String readOnlySaveMessage(String encodingLabel) {
        if (!encodingLabel.isEmpty() && !"UTF-8".equals(encodingLabel)) {
            return NativeTheme.f("这个文件是 {0} 编码，存回去会损坏原文，只能查看", encodingLabel);
        }
        return UiCopy.readOnly();
    }

    static String firstLine(String s) {
        int nl = s == null ? -1 : s.indexOf('\n');
        return nl >= 0 ? s.substring(0, nl) : (s == null ? "" : s);
    }

    static String conflictDialogBody(boolean gone) {
        String goneMsg = NativeTheme.t(
            "原文件已经不在了（被改名、移动或删除）。\n确定：按原来的名字另存一份\n取消：先不存，修改留在编辑器里");
        if (gone) return goneMsg;
        String changedRaw = NativeTheme.isCodex()
            ? NativeTheme.t("文件在你打开之后被改过了（可能是 Codex 改的）。\n确定：用你的版本覆盖\n取消：放弃你的修改，重新载入")
            : NativeTheme.t("文件在你打开之后被改过了（可能是 Antigravity 改的）。\n确定：用你的版本覆盖\n取消：放弃你的修改，重新载入");
        String[] ch = changedRaw.split("\n", -1);
        String[] gn = goneMsg.split("\n", -1);
        if (ch.length < 3 || gn.length < 3) return ch[0];
        int colon = ch[2].indexOf('：');
        if (colon < 0) colon = ch[2].indexOf(':');
        String reloadLine = colon >= 0
            ? (NativeTheme.t("重新载入") + ch[2].substring(colon))
            : (NativeTheme.t("重新载入") + "：" + ch[2]);
        return ch[0] + "\n" + ch[1] + "\n" + reloadLine + "\n" + gn[2];
    }

    @FunctionalInterface interface SaveEncoder { byte[] encode(String text, boolean bom, boolean crlf); }

    static boolean saveAsync(ExecutorService exec, Handler main, WorkspaceViewerBackend backend,
                             String savePath, String snapText, boolean bom, boolean crlf, long saveMtime,
                             boolean force, BiConsumer<ViewerModels.SaveOutcome, Integer> onResult) {
        return saveAsync(exec, main::post, backend, ViewerModels::encodeForSave,
            savePath, snapText, bom, crlf, saveMtime, force, onResult);
    }

    static boolean saveAsync(ExecutorService exec, Consumer<Runnable> uiPoster, WorkspaceViewerBackend backend,
                             SaveEncoder encoder, String savePath, String snapText, boolean bom, boolean crlf,
                             long saveMtime, boolean force, BiConsumer<ViewerModels.SaveOutcome, Integer> onResult) {
        return submit(exec, () -> {
            int payloadBytes = 0;
            ViewerModels.SaveOutcome out;
            try {
                byte[] payload = encoder.encode(snapText, bom, crlf);
                payloadBytes = payload == null ? 0 : payload.length;
                out = backend.save(savePath, payload, saveMtime, force);
            } catch (Throwable e) {
                String msg = (e.getMessage() == null || e.getMessage().isEmpty()) ? e.toString() : e.getMessage();
                out = new ViewerModels.SaveOutcome(false, 0L, "", msg);
            }
            ViewerModels.SaveOutcome res = out != null
                ? out
                : new ViewerModels.SaveOutcome(false, 0L, "", UiCopy.opFailed());
            final int bytesCount = payloadBytes;
            uiPoster.accept(() -> onResult.accept(res, bytesCount));
        });
    }

    static void reloadAsync(ExecutorService exec, Handler main, WorkspaceViewerBackend backend, String path,
                            BiConsumer<ViewerModels.DecodedText, WorkspaceViewerBackend.RawFileResult> onDecoded,
                            Consumer<String> onError) {
        submit(exec, () -> {
            try {
                WorkspaceViewerBackend.RawFileResult raw = backend.readRaw(path);
                if (raw == null || !raw.ok() || raw.tooLarge()) {
                    String err = (raw != null && !raw.error().isEmpty()) ? raw.error() : UiCopy.readFailed();
                    main.post(() -> onError.accept(err));
                    return;
                }
                ViewerModels.DecodedText dec = ViewerModels.decodeBytes(raw.bytes());
                main.post(() -> onDecoded.accept(dec, raw));
            } catch (Exception e) {
                String msg = e.getMessage() == null ? UiCopy.readFailed() : e.getMessage();
                main.post(() -> onError.accept(msg));
            }
        });
    }

    static void fetchGitHunksAsync(ExecutorService exec, Handler main, WorkspaceViewerBackend backend, String path,
                                   BooleanSupplier stillValid, Consumer<List<ViewerModels.GitHunkMark>> onMarks) {
        submit(exec, () -> {
            if (!stillValid.getAsBoolean()) return;
            String diff = "";
            try {
                diff = backend.gitDiff(path);
            } catch (Exception ignored) {
                /* 非 Git 仓库静默忽略 */
            }
            if (!stillValid.getAsBoolean()) return;
            List<ViewerModels.GitHunkMark> marks = ViewerModels.parseGitDiffHunks(diff);
            main.post(() -> {
                if (stillValid.getAsBoolean()) onMarks.accept(marks);
            });
        });
    }

    static void saveDraftAsync(ExecutorService exec, Context appCtx, BooleanSupplier isDestroyed,
                               String path, String text, long mtime, long now) {
        submit(exec, () -> {
            if (!isDestroyed.getAsBoolean()) {
                UiPrefsStore.saveDraft(appCtx, path, new ViewerModels.DraftPayload(text, mtime, now).toJson());
            }
        });
    }

    /** 编辑器销毁前的终态草稿落盘：不检查 destroyed，随有序 shutdown() 在后台线程完成写入。 */
    static void flushFinalDraftAsync(ExecutorService exec, Context appCtx,
                                     String path, String text, long mtime, long now) {
        submit(exec, () -> UiPrefsStore.saveDraft(
            appCtx, path, new ViewerModels.DraftPayload(text, mtime, now).toJson()));
    }

    static void loadDraftAsync(ExecutorService exec, Handler main, Context appCtx, String path,
                               BooleanSupplier stillValid, Consumer<ViewerModels.DraftPayload> onLoaded) {
        submit(exec, () -> {
            if (!stillValid.getAsBoolean()) return;
            ViewerModels.DraftPayload dp = ViewerModels.DraftPayload.fromJson(UiPrefsStore.getDraft(appCtx, path));
            if (dp != null) {
                main.post(() -> {
                    if (stillValid.getAsBoolean()) onLoaded.accept(dp);
                });
            }
        });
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

    static Activity findActivity(Context ctx) {
        for (Context c = ctx; c instanceof ContextWrapper cw; c = cw.getBaseContext()) {
            if (c instanceof Activity a) return a;
        }
        return ctx instanceof Activity a ? a : null;
    }
}
