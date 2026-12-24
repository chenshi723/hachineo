package ha.chi.neo.ui.files;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;
import ha.chi.neo.ui.model.WorkspaceGitModels;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 虚拟化逐行 Git Diff 查看器（RecyclerView + DiffUtil，支持 2/3 列行号、自动换行切换与 4 皮肤共享弹窗）。 */
public final class WorkspaceGitDiffView extends LinearLayout {
    public interface Actions {
        void onBack();
        default void onOpenFile(String relPath, int line) {}
        default void onDiscardFile(String relPath) {}
        default void onFileHistory(String relPath) {}
        default void onSelectCommitFile(String relPath) {}
        default void onShowFullCommitDiff() {}
    }

    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int TYPE_COMMIT = 0, TYPE_FILE = 1, TYPE_LINE = 2, TYPE_NOTE = 3;
    private record Row(int type, String id, WorkspaceGitModels.CommitDetail commit, WorkspaceGitModels.DiffFile file,
                       WorkspaceGitModels.DiffLine line, boolean combined, String filePath, String note) {}

    private final Actions actions;
    private final TextView backBtn, wrapBtn, openBtn, histBtn, discardBtn, fullCommitBtn;
    private final View barDivider;
    private final DiffHScroll hScroll;
    private final RecyclerView list;
    private final DiffAdapter adapter;
    private NativeTheme theme;
    private boolean wrap = true, workingTree;
    private String activeFile = "";
    private int maxLineChars;

    public WorkspaceGitDiffView(Context ctx, NativeTheme theme, Actions actions) {
        super(ctx);
        this.theme = theme; this.actions = actions == null ? () -> {} : actions;
        setOrientation(VERTICAL);
        HorizontalScrollView barScroll = new HorizontalScrollView(ctx);
        barScroll.setHorizontalScrollBarEnabled(false); barScroll.setOverScrollMode(OVER_SCROLL_NEVER);
        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(HORIZONTAL); bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6));
        backBtn = barBtn(ctx, theme, NativeTheme.t("← 返回改动列表"), "ghost", 0, this.actions::onBack);
        wrapBtn = barBtn(ctx, theme, NativeTheme.t("换行"), "primary", 6, () -> setWrap(!wrap));
        openBtn = barBtn(ctx, theme, NativeTheme.t("打开"), "ghost", 6, () -> { if (!activeFile.isEmpty()) this.actions.onOpenFile(activeFile, 0); });
        histBtn = barBtn(ctx, theme, NativeTheme.t("这个文件的历史"), "ghost", 6, () -> { if (!activeFile.isEmpty()) this.actions.onFileHistory(activeFile); });
        discardBtn = barBtn(ctx, theme, NativeTheme.t("撤销"), "ghost", 6, () -> { if (!activeFile.isEmpty()) this.actions.onDiscardFile(activeFile); });
        fullCommitBtn = barBtn(ctx, theme, NativeTheme.t("看整次提交的对比"), "ghost", 6, this.actions::onShowFullCommitDiff);
        for (TextView b : new TextView[] { backBtn, wrapBtn, openBtn, histBtn, discardBtn, fullCommitBtn }) bar.addView(b);
        barScroll.addView(bar, new ViewGroup.LayoutParams(WC, WC));
        addView(barScroll, new LayoutParams(MP, WC));
        barDivider = new View(ctx); addView(barDivider, new LayoutParams(MP, theme.borderPx(1f)));
        hScroll = new DiffHScroll(ctx);
        list = new RecyclerView(ctx); list.setLayoutManager(new LinearLayoutManager(ctx));
        adapter = new DiffAdapter(theme); list.setAdapter(adapter);
        list.setItemAnimator(null); list.setOverScrollMode(OVER_SCROLL_NEVER);
        list.setClipToPadding(false); list.setPadding(0, theme.dp(4), 0, theme.dp(16));
        hScroll.addView(list, new ViewGroup.LayoutParams(MP, MP));
        addView(hScroll, new LayoutParams(MP, 0, 1f));
        hideCtxBtns(); applyTheme(theme);
    }

    private static TextView barBtn(Context ctx, NativeTheme t, String label, String var, int msDp, Runnable cb) {
        TextView tv = PageShellKit.StyledButton.makeButton(ctx, t, label, var, true, cb);
        LayoutParams lp = new LayoutParams(WC, WC); lp.setMarginStart(t.dp(msDp)); tv.setLayoutParams(lp); return tv;
    }
    private void hideCtxBtns() { openBtn.setVisibility(GONE); histBtn.setVisibility(GONE); discardBtn.setVisibility(GONE); fullCommitBtn.setVisibility(GONE); }
    public boolean isWrap() { return wrap; }

    public void setWrap(boolean next) {
        if (wrap == next) return;
        wrap = next; adapter.wrap = next; syncWrapBtn(); hScroll.scrollTo(0, 0); syncListWidth();
        if (adapter.getItemCount() > 0) adapter.notifyItemRangeChanged(0, adapter.getItemCount(), "wrap");
    }

    public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next; adapter.theme = next; setBackgroundColor(SkinPageMetrics.pageBgColor(next.tokens, next.dark)); barDivider.setBackgroundColor(next.divider);
        for (TextView b : new TextView[] { backBtn, openBtn, histBtn, discardBtn, fullCommitBtn }) PageShellKit.StyledButton.styleButton(b, next, "ghost", true);
        syncWrapBtn(); syncListWidth();
        if (adapter.getItemCount() > 0) adapter.notifyItemRangeChanged(0, adapter.getItemCount(), "theme");
    }

    private void syncWrapBtn() { PageShellKit.StyledButton.styleButton(wrapBtn, theme, wrap ? "primary" : "ghost", true); }
    public void showLoading(String backLabel) { showNote(backLabel, "loading", NativeTheme.t("读取中…")); }
    public void showError(String backLabel, String message) { showNote(backLabel, "err", message == null ? NativeTheme.t("操作失败") : message); }
    private void showNote(String backLabel, String id, String msg) {
        backBtn.setText(backLabel == null ? NativeTheme.t("返回") : backLabel);
        hideCtxBtns(); wrapBtn.setVisibility(GONE); activeFile = ""; workingTree = false; maxLineChars = 0; syncListWidth();
        adapter.submitList(List.of(new Row(TYPE_NOTE, id, null, null, null, false, "", msg)));
    }
    public void showDiff(List<WorkspaceGitModels.DiffFile> files, boolean truncated, String backLabel,
                         String singleFilePath, boolean workingTree, boolean canDiscard) {
        this.workingTree = workingTree; this.activeFile = singleFilePath == null ? "" : singleFilePath;
        backBtn.setText(backLabel == null ? NativeTheme.t("← 返回改动列表") : backLabel);
        hideCtxBtns(); wrapBtn.setVisibility(VISIBLE);
        boolean single = workingTree && !activeFile.isEmpty();
        openBtn.setVisibility(single ? VISIBLE : GONE); histBtn.setVisibility(single ? VISIBLE : GONE);
        discardBtn.setVisibility(single && canDiscard ? VISIBLE : GONE);
        List<Row> rows = new ArrayList<>();
        int maxC = 0;
        if (files == null || files.isEmpty()) rows.add(new Row(TYPE_NOTE, "empty", null, null, null, false, "", NativeTheme.t("没有差异")));
        else {
            maxC = appendFileRows(rows, files, activeFile, true);
            if (truncated) rows.add(new Row(TYPE_NOTE, "trunc", null, null, null, false, "", NativeTheme.t("改动太多，只显示了前一部分")));
        }
        submitRows(rows, maxC);
    }

    public void showCommit(WorkspaceGitModels.CommitDetail detail, String backLabel) {
        workingTree = false; activeFile = "";
        backBtn.setText(backLabel == null ? NativeTheme.t("← 返回历史") : backLabel);
        hideCtxBtns(); fullCommitBtn.setVisibility(detail != null ? VISIBLE : GONE);
        List<Row> rows = new ArrayList<>();
        int maxC = 0;
        if (detail != null) {
            rows.add(new Row(TYPE_COMMIT, "c:" + detail.hash(), detail, null, null, false, "", ""));
            maxC = appendFileRows(rows, detail.files(), "", false);
        }
        boolean hasLines = false; for (Row r : rows) if (r.type() == TYPE_LINE) { hasLines = true; break; }
        wrapBtn.setVisibility(hasLines ? VISIBLE : GONE); submitRows(rows, maxC);
    }

    private static int appendFileRows(List<Row> rows, List<WorkspaceGitModels.DiffFile> files, String fallbackPath, boolean showBinaryNote) {
        int maxC = 0;
        for (int fi = 0; fi < files.size(); fi++) {
            WorkspaceGitModels.DiffFile f = files.get(fi);
            String fp = f.path().isEmpty() ? fallbackPath : f.path();
            rows.add(new Row(TYPE_FILE, "f:" + fi + ":" + fp, null, f, null, f.combined(), fp, ""));
            if (showBinaryNote && f.binary()) { rows.add(new Row(TYPE_NOTE, "bin:" + fi, null, null, null, false, fp, NativeTheme.t("二进制文件，无法逐行对比"))); continue; }
            for (int li = 0; li < f.lines().size(); li++) {
                WorkspaceGitModels.DiffLine dl = f.lines().get(li);
                maxC = Math.max(maxC, dl.text().length() + (dl.truncated() ? 8 : 0));
                rows.add(new Row(TYPE_LINE, "l:" + fi + ":" + li, null, null, dl, f.combined(), fp, ""));
            }
        }
        return maxC;
    }

    private void submitRows(List<Row> rows, int maxC) {
        maxLineChars = maxC; hScroll.scrollTo(0, 0); syncListWidth();
        adapter.submitList(rows, () -> list.scrollToPosition(0));
    }

    private void syncListWidth() {
        int vp = hScroll.viewportW; ViewGroup.LayoutParams lp = list.getLayoutParams();
        if (lp == null) return;
        int wanted;
        if (wrap || maxLineChars <= 0) wanted = vp > 0 ? vp : MP;
        else {
            Paint p = new Paint(); p.setTypeface(theme.monoTypeface);
            p.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f), getResources().getDisplayMetrics()));
            int needed = theme.dp(120) + Math.round(Math.min(maxLineChars, 480) * Math.max(theme.dpF(6.5f), p.measureText("M")));
            wanted = Math.max(vp, Math.min(needed, Math.max(vp, theme.dp(2400))));
        }
        if (lp.width != wanted) { lp.width = wanted; list.setLayoutParams(lp); }
    }

    private final class DiffHScroll extends HorizontalScrollView {
        int viewportW;
        DiffHScroll(Context ctx) { super(ctx); setFillViewport(true); setOverScrollMode(OVER_SCROLL_NEVER); setHorizontalScrollBarEnabled(true); }
        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            if (w > 0 && w != viewportW) { viewportW = w; post(WorkspaceGitDiffView.this::syncListWidth); }
        }
    }

    private final class DiffAdapter extends ListAdapter<Row, RecyclerView.ViewHolder> {
        private static final DiffUtil.ItemCallback<Row> DIFF = new DiffUtil.ItemCallback<>() {
            @Override public boolean areItemsTheSame(@NonNull Row a, @NonNull Row b) { return a.type() == b.type() && a.id().equals(b.id()); }
            @Override public boolean areContentsTheSame(@NonNull Row a, @NonNull Row b) { return a.equals(b); }
        };
        NativeTheme theme; boolean wrap = true;
        DiffAdapter(NativeTheme t) { super(DIFF); this.theme = t; }
        @Override public int getItemViewType(int pos) { return getItem(pos).type(); }
        @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            Context c = parent.getContext();
            return switch (type) { case TYPE_COMMIT -> new CommitVH(c); case TYPE_FILE -> new FileVH(c); case TYPE_LINE -> new LineVH(c); default -> new NoteVH(c); };
        }
        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
            Row r = getItem(pos);
            if (h instanceof CommitVH vh) vh.bind(r.commit(), theme);
            else if (h instanceof FileVH vh) vh.bind(r.file(), r.filePath(), theme);
            else if (h instanceof LineVH vh) vh.bind(r, theme, wrap);
            else if (h instanceof NoteVH vh) vh.bind(r.note(), theme);
        }
    }

    private static final class CommitVH extends RecyclerView.ViewHolder {
        private final LinearLayout card; private final TextView subject, body, meta;
        private final GradientDrawable gd = new GradientDrawable();
        CommitVH(Context c) {
            super(new LinearLayout(c));
            LinearLayout root = (LinearLayout) itemView; root.setOrientation(VERTICAL); root.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
            card = new LinearLayout(c); card.setOrientation(VERTICAL);
            subject = tv(c, false); body = tv(c, false); meta = tv(c, true);
            card.addView(subject, new LayoutParams(MP, WC)); card.addView(body, new LayoutParams(MP, WC)); card.addView(meta, new LayoutParams(MP, WC));
            root.addView(card, new LayoutParams(MP, WC));
        }
        void bind(WorkspaceGitModels.CommitDetail d, NativeTheme t) {
            int h = t.dp(10); itemView.setPadding(h, t.dp(4), h, t.dp(8)); PageShellKit.applyCardChrome(card, t, gd, 12, 10);
            styleTv(subject, t, 14.5f, true, false, t.fg); styleTv(body, t, 12.5f, false, false, t.fgSub); styleTv(meta, t, 11.5f, false, true, t.fgMuted);
            subject.setText(d.subject()); body.setText(d.body()); body.setVisibility(d.body().isEmpty() ? GONE : VISIBLE);
            ((MarginLayoutParams) body.getLayoutParams()).topMargin = t.dp(4); ((MarginLayoutParams) meta.getLayoutParams()).topMargin = t.dp(6);
            String sh = d.hash().length() > 12 ? d.hash().substring(0, 12) : d.shortHash();
            meta.setText(sh + " · " + d.author() + (d.date().isEmpty() ? "" : " · " + d.date()));
        }
    }

    private final class FileVH extends RecyclerView.ViewHolder {
        private final TextView badge, path, adds, dels, open; private final GradientDrawable bg = new GradientDrawable();
        private String boundPath = ""; private boolean clickableDiff;
        FileVH(Context c) {
            super(new LinearLayout(c));
            LinearLayout row = (LinearLayout) itemView; row.setOrientation(HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
            row.setLayoutParams(new RecyclerView.LayoutParams(MP, WC)); row.setBackground(bg);
            badge = tv(c, true); badge.setGravity(Gravity.CENTER); path = tv(c, true); path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            adds = tv(c, true); dels = tv(c, true);
            open = PageShellKit.StyledButton.makeButton(c, theme, NativeTheme.t("打开"), "ghost", true, () -> { if (!boundPath.isEmpty()) actions.onOpenFile(boundPath, 0); });
            row.addView(badge, new LayoutParams(WC, WC)); row.addView(path, new LayoutParams(0, WC, 1f));
            row.addView(adds, new LayoutParams(WC, WC)); row.addView(dels, new LayoutParams(WC, WC)); row.addView(open, new LayoutParams(WC, WC));
            row.setOnClickListener(v -> { if (clickableDiff && !boundPath.isEmpty()) actions.onSelectCommitFile(boundPath); });
        }
        void bind(WorkspaceGitModels.DiffFile f, String fp, NativeTheme t) {
            boundPath = fp; clickableDiff = !workingTree && f.lines().isEmpty(); itemView.setClickable(clickableDiff);
            itemView.setPadding(t.dp(10), t.dp(7), t.dp(10), t.dp(7)); ((MarginLayoutParams) itemView.getLayoutParams()).topMargin = t.dp(6);
            bg.setColor(t.tokens.bg2); bg.setStroke(t.borderPx(1f), t.divider);
            styleTv(badge, t, 11.5f, true, true, statusColor(t, f.status()));
            badge.setText(f.status().isEmpty() ? "M" : f.status()); badge.setMinWidth(t.dp(18));
            styleTv(path, t, 12.5f, true, true, t.fg); path.setText(f.oldPath().isEmpty() ? fp : (f.oldPath() + " → " + fp));
            ((MarginLayoutParams) path.getLayoutParams()).setMarginStart(t.dp(6));
            if (f.binary()) {
                styleTv(adds, t, 11f, false, true, t.fgMuted); adds.setText(NativeTheme.t("二进制")); adds.setVisibility(VISIBLE); dels.setVisibility(GONE);
            } else {
                styleTv(adds, t, 11.5f, false, true, t.okColor); styleTv(dels, t, 11.5f, false, true, t.errColor);
                adds.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS); dels.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
                adds.setText("+" + f.adds()); dels.setText("-" + f.dels());
                boolean show = f.adds() > 0 || f.dels() > 0 || !f.lines().isEmpty();
                adds.setVisibility(show ? VISIBLE : GONE); dels.setVisibility(show ? VISIBLE : GONE);
            }
            ((MarginLayoutParams) adds.getLayoutParams()).setMarginStart(t.dp(6)); ((MarginLayoutParams) dels.getLayoutParams()).setMarginStart(t.dp(5));
            boolean inlineOpen = workingTree && activeFile.isEmpty() && !fp.isEmpty(); open.setVisibility(inlineOpen ? VISIBLE : GONE);
            if (inlineOpen) { PageShellKit.StyledButton.styleButton(open, t, "ghost", true); ((MarginLayoutParams) open.getLayoutParams()).setMarginStart(t.dp(6)); }
        }
    }

    private final class LineVH extends RecyclerView.ViewHolder {
        private final TextView no1, no2, no3, sign, code; private String boundPath = ""; private int boundLine;
        LineVH(Context c) {
            super(new LinearLayout(c));
            LinearLayout row = (LinearLayout) itemView; row.setOrientation(HORIZONTAL); row.setGravity(Gravity.TOP);
            row.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
            no1 = gutterTv(c); no2 = gutterTv(c); no3 = gutterTv(c);
            sign = tv(c, true); sign.setGravity(Gravity.CENTER_HORIZONTAL); sign.setLayoutParams(new LayoutParams(WC, WC)); code = tv(c, false);
            row.addView(no1); row.addView(no2); row.addView(no3); row.addView(sign); row.addView(code, new LayoutParams(0, WC, 1f));
            row.setOnClickListener(v -> { if (workingTree && boundLine > 0 && !boundPath.isEmpty()) actions.onOpenFile(boundPath, boundLine); });
        }
        void bind(Row r, NativeTheme t, boolean wrapLines) {
            WorkspaceGitModels.DiffLine dl = r.line(); boundPath = r.filePath(); boundLine = dl.newLine();
            itemView.setClickable(workingTree && boundLine > 0 && !boundPath.isEmpty());
            itemView.setPadding(t.dp(4), t.dp(1.5f), t.dp(8), t.dp(1.5f));
            int colW = t.dp(r.combined() ? 32 : 36), padE = t.dp(4), signW = t.dp(14);
            for (TextView g : new TextView[] { no1, no2, no3 }) {
                styleTv(g, t, 11f, false, true, t.codeLineNo); g.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
                g.setPadding(0, 0, padE, 0);
                ViewGroup.LayoutParams glp = g.getLayoutParams();
                if (glp.width != colW) { glp.width = colW; g.requestLayout(); }
            }
            no2.setVisibility(r.combined() ? VISIBLE : GONE);
            ViewGroup.LayoutParams slp = sign.getLayoutParams();
            if (slp.width != signW) { slp.width = signW; sign.requestLayout(); }
            char k = dl.kind(); int bg = 0, codeFg = t.fg, signFg = t.fgMuted; String signTxt = "";
            if (k == '+') { bg = ThemeTokens.withAlpha(t.okColor, t.dark ? 0x29 : 0x22); signFg = t.okColor; signTxt = "+"; }
            else if (k == '-') { bg = ThemeTokens.withAlpha(t.errColor, t.dark ? 0x29 : 0x20); signFg = t.errColor; signTxt = "-"; }
            else if (k == '@') { bg = t.tokens.bg3; codeFg = t.accent; }
            else if (k == 'm') { bg = t.tokens.bg2; codeFg = t.fgMuted; signTxt = "·"; }
            itemView.setBackgroundColor(bg);
            no1.setText(k == '@' ? "⋯" : num(dl.oldLine())); no2.setText(r.combined() ? num(dl.oldLine2()) : ""); no3.setText(num(dl.newLine()));
            styleTv(sign, t, 11.5f, true, true, signFg); sign.setText(signTxt);
            styleTv(code, t, 12f, false, true, codeFg); code.setSingleLine(!wrapLines);
            code.setText(dl.truncated() ? (dl.text() + " " + NativeTheme.t("…（已截断）")) : dl.text());
        }
        private static TextView gutterTv(Context c) { TextView tv = tv(c, true); tv.setGravity(Gravity.END); tv.setLayoutParams(new LayoutParams(WC, WC)); return tv; }
        private static String num(int n) { return n > 0 ? String.valueOf(n) : ""; }
    }

    private static final class NoteVH extends RecyclerView.ViewHolder {
        NoteVH(Context c) { super(tv(c, false)); itemView.setLayoutParams(new RecyclerView.LayoutParams(MP, WC)); }
        void bind(String msg, NativeTheme t) {
            TextView tv = (TextView) itemView;
            styleTv(tv, t, 12.5f, false, false, t.fgMuted);
            tv.setPadding(t.dp(14), t.dp(14), t.dp(14), t.dp(14));
            tv.setText(msg);
        }
    }

    static int statusColor(NativeTheme t, String st) {
        if ("A".equals(st) || "U".equals(st) || "?".equals(st)) return t.okColor;
        return ("D".equals(st) || "!".equals(st)) ? t.errColor : t.warnColor;
    }

    static void styleInputBox(EditText et, NativeTheme t, boolean singleLine) {
        SkinRules r = t.tokens.rules; GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark)); bg.setCornerRadius(t.dpF(10f));
        int sw = t.borderPx(SkinPageMetrics.searchStrokeDp(r)); bg.setStroke(sw, sw > 0 ? t.border : 0);
        et.setBackground(bg); et.setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8));
        et.setTextColor(t.fg); et.setHintTextColor(t.tokens.fg3Decor); et.setTypeface(t.uiTypeface);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(13.5f)); et.setIncludeFontPadding(false); et.setSingleLine(singleLine);
        FormControlsKit.applyAccentCursor(et, t);
    }

    static TextView tv(Context c, boolean single) { TextView t = new TextView(c); t.setIncludeFontPadding(false); if (single) t.setSingleLine(true); return t; }
    static void styleTv(TextView v, NativeTheme t, float sp, boolean bold, boolean mono, int col) {
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp)); v.setTypeface(mono ? t.monoTypeface : (bold ? t.uiBoldTypeface : t.uiTypeface)); v.setTextColor(col);
    }
    private static TextView bodyTv(Activity a, NativeTheme t, String text, float sp, boolean mono, int col) {
        TextView v = tv(a, false); styleTv(v, t, sp, false, mono, col); v.setText(text == null ? "" : text); return v;
    }
    private static LayoutParams lpTop(NativeTheme t, int topDp) { LayoutParams lp = new LayoutParams(MP, WC); lp.topMargin = t.dp(topDp); return lp; }

    public static Dialog showUntrustedDialog(Activity act, NativeTheme theme, WorkspaceGitModels.UntrustedRepo repo, Runnable onTrustConfirm) {
        if (act == null || act.isFinishing() || repo == null) return null;
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(act, theme, NativeTheme.t("信任这个 Git 仓库？"), 480);
        String warn = repo.message().isEmpty() ? NativeTheme.t("这个仓库自己的配置会在这一步执行命令。只有信得过这个仓库时才继续。") : repo.message();
        gd.body().addView(new PageShellKit.BannerView(act, theme, "warn", warn), lpTop(theme, 0));
        gd.body().addView(bodyTv(act, theme, NativeTheme.t("目录") + ": " + repo.dir() + (repo.fp().isEmpty() ? "" : ("\nFP: " + repo.fp())), 12f, true, theme.fgSub), lpTop(theme, 10));
        if (!repo.risks().isEmpty()) {
            StringBuilder sb = new StringBuilder(); int lim = Math.min(12, repo.risks().size());
            for (int i = 0; i < lim; i++) sb.append(i > 0 ? "\n• " : "• ").append(WorkspaceGitModels.sanitizeRisk(repo.risks().get(i)));
            if (repo.risks().size() > lim) sb.append("\n…");
            gd.body().addView(bodyTv(act, theme, sb.toString(), 12f, true, theme.errColor), lpTop(theme, 10));
        }
        gd.body().addView(bodyTv(act, theme, NativeTheme.t("这些命令来自仓库里的配置文件。从网上下载、别人给的仓库，先在终端里看清楚再继续。继续？"), 12.5f, false, theme.fgMuted), lpTop(theme, 10));
        gd.addFooterButton(NativeTheme.t("取消"), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("继续"), "danger", () -> { gd.dismiss(); if (onTrustConfirm != null) onTrustConfirm.run(); });
        gd.show(); return gd.dialog();
    }

    public static boolean isValidGitEmail(String email) {
        if (email == null) return false;
        int at = email.indexOf('@');
        if (at <= 0 || at >= email.length() - 1 || email.indexOf('@', at + 1) >= 0) return false;
        for (int i = 0; i < email.length(); i++) {
            char c = email.charAt(i);
            if (c <= ' ' || Character.isWhitespace(c) || c == '<' || c == '>') return false;
        }
        return true;
    }

    public static Dialog showIdentityDialog(Activity act, NativeTheme theme, WorkspaceGitModels.Identity current, BiConsumer<String, String> onSave) {
        if (act == null || act.isFinishing()) return null;
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(act, theme, NativeTheme.t("保存并提交"), 440);
        gd.body().setFocusableInTouchMode(true);
        gd.body().addView(bodyTv(act, theme, NativeTheme.t("第一次提交要先告诉 git 你的名字和邮箱（写进提交记录，存在本机）。"), 13f, false, theme.fgSub), lpTop(theme, 0));
        EditText nameEt = new EditText(act); nameEt.setHint(NativeTheme.t("名字"));
        if (current != null && !current.name().isEmpty()) nameEt.setText(current.name());
        styleInputBox(nameEt, theme, true); nameEt.clearFocus(); gd.body().addView(nameEt, lpTop(theme, 10));
        EditText mailEt = new EditText(act); mailEt.setHint(NativeTheme.t("邮箱"));
        mailEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        if (current != null && !current.email().isEmpty()) mailEt.setText(current.email());
        styleInputBox(mailEt, theme, true); mailEt.clearFocus(); gd.body().addView(mailEt, lpTop(theme, 8));
        gd.addFooterButton(NativeTheme.t("取消"), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("保存并提交"), "primary", () -> {
            String n = nameEt.getText() == null ? "" : nameEt.getText().toString().trim();
            String e = mailEt.getText() == null ? "" : mailEt.getText().toString().trim();
            if (n.isEmpty() || e.isEmpty()) { UiToast.show(act, theme, NativeTheme.t("名字和邮箱都要填")); return; }
            if (!isValidGitEmail(e)) { UiToast.show(act, theme, NativeTheme.t("邮箱") + ": name@example.com"); return; }
            gd.dismiss(); if (onSave != null) onSave.accept(n, e);
        });
        gd.show(); return gd.dialog();
    }

    public static Dialog showDiscardConfirmDialog(Activity act, NativeTheme theme, List<String> files, Runnable onConfirm) {
        if (act == null || act.isFinishing() || files == null || files.isEmpty()) return null;
        String msg = files.size() == 1 ? NativeTheme.f("把 {0} 改回上次提交时的样子？这个文件没提交的改动会丢掉。", files.get(0))
            : NativeTheme.f("{0} 个文件有改动", files.size()) + "\n" + String.join("\n", files.subList(0, Math.min(10, files.size()))) + (files.size() > 10 ? "\n…" : "");
        return showConfirmDialog(act, theme, NativeTheme.t("撤销改动"), msg, NativeTheme.t("撤销改动"), true, onConfirm);
    }

    public static Dialog showDivergedHelpDialog(Activity act, NativeTheme theme, String branch, String upstream, Consumer<String> onInsertDraft) { return showDivergedHelpDialog(act, theme, branch, branch, upstream, onInsertDraft); }
    static Dialog showDivergedHelpDialog(Activity act, NativeTheme theme, String repoRoot, String branch, String upstream, Consumer<String> onInsertDraft) {
        if (act == null || act.isFinishing()) return null;
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(act, theme, NativeTheme.t("拉取"), 460);
        gd.body().addView(new PageShellKit.BannerView(act, theme, "warn", NativeTheme.isCodex() ? NativeTheme.t("本地和远端各有新提交（分叉了），没法直接快进。可以让 Codex 帮你合并或变基。") : NativeTheme.t("本地和远端各有新提交（分叉了），没法直接快进。可以让 Claude 帮你合并或变基。")), lpTop(theme, 0));
        String br = (branch == null ? "" : branch) + (upstream == null || upstream.isEmpty() ? "" : (" → " + upstream));
        if (!br.isEmpty()) gd.body().addView(bodyTv(act, theme, br, 12.5f, true, theme.fgSub), lpTop(theme, 10));
        gd.body().addView(bodyTv(act, theme, NativeTheme.isCodex() ? NativeTheme.t("让 Codex 帮你把远端的提交合并进来？") : NativeTheme.t("让 Claude 帮你把远端的提交合并进来？"), 13f, false, theme.fg), lpTop(theme, 10));
        gd.addFooterButton(NativeTheme.t("取消"), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("继续"), "primary", () -> {
            gd.dismiss(); String target = repoRoot != null && !repoRoot.isEmpty() ? repoRoot : (branch == null ? "" : branch);
            if (onInsertDraft != null) onInsertDraft.accept(NativeTheme.f("{0} 的当前分支和远端分叉了。请先 git fetch，说明两边各有哪些提交，然后把远端的提交合并进来（能变基就变基，有冲突先停下来问我），最后告诉我结果，不要推送。", target));
        });
        gd.show(); return gd.dialog();
    }
    static Dialog showConfirmDialog(Activity act, NativeTheme theme, String title, String message, String okLabel, boolean danger, Runnable onConfirm) {
        if (act == null || act.isFinishing()) return null;
        FormControlsKit.GoldenDialog gd = FormControlsKit.GoldenDialog.compact(act, theme, title, 440);
        gd.body().addView(bodyTv(act, theme, message, 13.5f, false, theme.fgSub), lpTop(theme, 0));
        gd.addFooterButton(NativeTheme.t("取消"), "ghost", gd::dismiss);
        gd.addFooterButton(okLabel, danger ? "danger" : "primary", () -> { gd.dismiss(); if (onConfirm != null) onConfirm.run(); });
        gd.show(); return gd.dialog();
    }
    static Dialog showNewBranchDialog(Activity act, NativeTheme theme, Consumer<String> onCreate) {
        if (act == null || act.isFinishing()) return null;
        FormControlsKit.GoldenDialog gd = new FormControlsKit.GoldenDialog(act, theme, NativeTheme.t("切换或新建分支"), 440);
        gd.body().setFocusableInTouchMode(true);
        EditText input = new EditText(act); input.setHint(NativeTheme.t("新分支名，如 fix/login"));
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        styleInputBox(input, theme, true); input.clearFocus(); gd.body().addView(input, lpTop(theme, 0));
        gd.body().addView(bodyTv(act, theme, NativeTheme.t("新分支从当前提交开始；没提交的改动会跟着带过去。"), 12f, false, theme.fgMuted), lpTop(theme, 8));
        gd.addFooterButton(NativeTheme.t("取消"), "ghost", gd::dismiss);
        gd.addFooterButton(NativeTheme.t("新建并切过去"), "primary", () -> {
            String name = input.getText() == null ? "" : input.getText().toString().trim();
            if (name.isEmpty()) { UiToast.show(act, theme, NativeTheme.t("填一个分支名")); return; }
            gd.dismiss(); if (onCreate != null) onCreate.accept(name);
        });
        gd.show(); return gd.dialog();
    }
}
