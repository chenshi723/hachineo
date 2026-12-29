package ha.chi.neo.ui.files;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import ha.chi.neo.ui.model.WorkspaceArchiveModels;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** WorkspaceArchivePanel 的视图骨架、主题染色、面包屑与预览/任务条渲染器。 */
final class WorkspaceArchiveChrome {
    interface Hooks {
        void onCreateClick();
        void onReloadClick();
        void onCloseClick();
        void onEncodingClick();
        void onCancelJobClick();
        void onRowClick(WorkspaceArchiveViews.RowItem item);
        void onCheckToggle(WorkspaceArchiveViews.RowItem item);
        void onHidePreviewClick();
        void onOpenPreviewClick();
        void onExtractPreviewClick();
        void onExtractSelectedClick();
        void onExtractAllClick();
        void onExitArchiveToFolder();
        void onOpenSubDir(String subDir);
    }

    private static final int MP = WorkspaceArchiveViews.MP;
    private static final int WC = WorkspaceArchiveViews.WC;

    final LinearLayout crumbsRow, actionBar, jobTrack;
    final HorizontalScrollView crumbsScroll;
    final PageShellKit.CardList jobStrip, previewBar;
    final PageShellKit.StatusPill metaPill;
    final PageShellKit.BannerView banner;
    final PageShellKit.EmptyState emptyState;
    final ImageView headerIcon, refreshBtn, closeBtn, previewCloseBtn;
    final TextView titleView, createBtn, encBtn, jobText, jobCancelBtn;
    final TextView previewName, previewMeta, previewOpenBtn, previewExtractBtn;
    final TextView countLabel, extractSelBtn, extractAllBtn;
    final View headerDivider, footDivider, jobFill;
    final RecyclerView listView;
    final WorkspaceArchiveViews.EntryAdapter adapter;
    private final GradientDrawable crumbBg = new GradientDrawable();
    private final GradientDrawable trackBg = new GradientDrawable();
    private final GradientDrawable fillBg = new GradientDrawable();
    private final Context ctx;
    private final Hooks hooks;

    WorkspaceArchiveChrome(LinearLayout root, Context ctx, NativeTheme theme, Hooks hooks) {
        this.ctx = ctx;
        this.hooks = hooks;

        LinearLayout hdr = WorkspaceArchiveViews.hRow(ctx);
        hdr.setMinimumHeight(theme.dp(44));
        hdr.setPadding(theme.dp(10), theme.dp(6), theme.dp(6), theme.dp(6));
        headerIcon = new ImageView(ctx);
        headerIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        hdr.addView(headerIcon, WorkspaceArchiveViews.llp(theme.dp(18), theme.dp(18), 0, 0, theme.dp(8), 0));
        titleView = WorkspaceArchiveViews.makeTv(ctx, theme, 14.5f, true, theme.fg, TextUtils.TruncateAt.END);
        hdr.addView(titleView, new LinearLayout.LayoutParams(0, WC, 1f));
        metaPill = new PageShellKit.StatusPill(ctx, theme, "neutral", "", false);
        hdr.addView(metaPill, WorkspaceArchiveViews.llp(WC, WC, theme.dp(6), 0, 0, 0));
        createBtn = WorkspaceArchiveViews.mkBtn(ctx, theme, "新建压缩包", "ghost", hooks::onCreateClick);
        hdr.addView(createBtn, WorkspaceArchiveViews.llp(WC, WC, theme.dp(6), 0, 0, 0));
        refreshBtn = WorkspaceArchiveViews.iconBtn(ctx, theme, "ic_refresh", "刷新", hooks::onReloadClick);
        hdr.addView(refreshBtn, WorkspaceArchiveViews.llp(theme.dp(32), theme.dp(32), theme.dp(4), 0, 0, 0));
        closeBtn = WorkspaceArchiveViews.iconBtn(ctx, theme, "ic_close", "关闭", hooks::onCloseClick);
        hdr.addView(closeBtn, WorkspaceArchiveViews.llp(theme.dp(32), theme.dp(32), theme.dp(2), 0, 0, 0));
        root.addView(hdr, new LinearLayout.LayoutParams(MP, WC));
        headerDivider = new View(ctx);
        root.addView(headerDivider, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));

        LinearLayout cb = WorkspaceArchiveViews.hRow(ctx);
        cb.setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6));
        crumbsScroll = new HorizontalScrollView(ctx);
        crumbsScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        crumbsScroll.setHorizontalScrollBarEnabled(false);
        crumbsRow = WorkspaceArchiveViews.hRow(ctx);
        crumbsScroll.addView(crumbsRow, new ViewGroup.LayoutParams(WC, MP));
        cb.addView(crumbsScroll, new LinearLayout.LayoutParams(0, theme.dp(32), 1f));
        encBtn = PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.t("自动") + " ▾", "subtle", true, hooks::onEncodingClick);
        cb.addView(encBtn, WorkspaceArchiveViews.llp(WC, WC, theme.dp(8), 0, 0, 0));
        root.addView(cb, new LinearLayout.LayoutParams(MP, WC));
        banner = new PageShellKit.BannerView(ctx, theme, "info", "");
        root.addView(banner, WorkspaceArchiveViews.llp(MP, WC, theme.dp(10), 0, theme.dp(10), theme.dp(6)));

        LinearLayout jobBox = WorkspaceArchiveViews.vBox(ctx);
        LinearLayout jobTop = WorkspaceArchiveViews.hRow(ctx);
        jobStrip = new PageShellKit.CardList(ctx, theme);
        jobStrip.setContentPaddingDp(12, 8);
        jobText = WorkspaceArchiveViews.makeTv(ctx, theme, 12.5f, true, theme.fg, TextUtils.TruncateAt.END);
        jobTop.addView(jobText, new LinearLayout.LayoutParams(0, WC, 1f));
        jobCancelBtn = WorkspaceArchiveViews.mkBtn(ctx, theme, "取消", "ghost", hooks::onCancelJobClick);
        jobTop.addView(jobCancelBtn, WorkspaceArchiveViews.llp(WC, WC, theme.dp(8), 0, 0, 0));
        jobBox.addView(jobTop, new LinearLayout.LayoutParams(MP, WC));
        jobTrack = WorkspaceArchiveViews.hRow(ctx);
        jobTrack.setWeightSum(100f);
        jobTrack.setBackground(trackBg);
        jobFill = new View(ctx);
        jobFill.setBackground(fillBg);
        jobTrack.addView(jobFill, new LinearLayout.LayoutParams(0, MP, 0f));
        jobBox.addView(jobTrack, WorkspaceArchiveViews.llp(MP, theme.dp(6), 0, theme.dp(6), 0, 0));
        jobStrip.addRow(jobBox);
        root.addView(jobStrip, WorkspaceArchiveViews.llp(MP, WC, theme.dp(10), 0, theme.dp(10), theme.dp(6)));

        FrameLayout host = new FrameLayout(ctx);
        listView = new RecyclerView(ctx);
        listView.setLayoutManager(new LinearLayoutManager(ctx));
        listView.setItemAnimator(null);
        listView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        listView.setHasFixedSize(true);
        listView.setClipToPadding(false);
        adapter = new WorkspaceArchiveViews.EntryAdapter(theme, hooks::onRowClick, hooks::onCheckToggle);
        listView.setAdapter(adapter);
        host.addView(listView, new FrameLayout.LayoutParams(MP, MP));
        emptyState = new PageShellKit.EmptyState(ctx, theme, "ic_archive", UiCopy.loading(), "");
        host.addView(emptyState, new FrameLayout.LayoutParams(MP, WC, Gravity.CENTER));
        root.addView(host, new LinearLayout.LayoutParams(MP, 0, 1f));

        LinearLayout pvBox = WorkspaceArchiveViews.vBox(ctx);
        LinearLayout pvTop = WorkspaceArchiveViews.hRow(ctx);
        LinearLayout pvBot = WorkspaceArchiveViews.hRow(ctx);
        previewBar = new PageShellKit.CardList(ctx, theme);
        previewBar.setContentPaddingDp(12, 8);
        previewName = WorkspaceArchiveViews.makeTv(ctx, theme, 13f, true, theme.fg, TextUtils.TruncateAt.MIDDLE);
        pvTop.addView(previewName, new LinearLayout.LayoutParams(0, WC, 1f));
        previewCloseBtn = WorkspaceArchiveViews.iconBtn(ctx, theme, "ic_close", "关闭", hooks::onHidePreviewClick);
        pvTop.addView(previewCloseBtn, WorkspaceArchiveViews.llp(theme.dp(28), theme.dp(28), theme.dp(6), 0, 0, 0));
        pvBox.addView(pvTop, new LinearLayout.LayoutParams(MP, WC));
        previewMeta = WorkspaceArchiveViews.makeTv(ctx, theme, 11.5f, false, theme.fgSub, null);
        previewMeta.setMaxLines(2);
        previewMeta.setEllipsize(TextUtils.TruncateAt.END);
        pvBot.addView(previewMeta, new LinearLayout.LayoutParams(0, WC, 1f));
        previewOpenBtn = WorkspaceArchiveViews.mkBtn(ctx, theme, "查看", "primary", hooks::onOpenPreviewClick);
        pvBot.addView(previewOpenBtn, WorkspaceArchiveViews.llp(WC, WC, theme.dp(8), 0, 0, 0));
        previewExtractBtn = WorkspaceArchiveViews.mkBtn(ctx, theme, "解压此项", "ghost", hooks::onExtractPreviewClick);
        pvBot.addView(previewExtractBtn, WorkspaceArchiveViews.llp(WC, WC, theme.dp(6), 0, 0, 0));
        pvBox.addView(pvBot, WorkspaceArchiveViews.llp(MP, WC, 0, theme.dp(6), 0, 0));
        previewBar.addRow(pvBox);
        root.addView(previewBar, WorkspaceArchiveViews.llp(MP, WC, theme.dp(10), theme.dp(4), theme.dp(10), theme.dp(6)));

        footDivider = new View(ctx);
        root.addView(footDivider, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));
        actionBar = WorkspaceArchiveViews.hRow(ctx);
        actionBar.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        countLabel = WorkspaceArchiveViews.makeTv(ctx, theme, 11.5f, false, theme.fgMuted, TextUtils.TruncateAt.END);
        actionBar.addView(countLabel, new LinearLayout.LayoutParams(0, WC, 1f));
        extractSelBtn = PageShellKit.StyledButton.makeButton(ctx, theme, NativeTheme.f("解压选中（{0}）", 0), "ghost", true, hooks::onExtractSelectedClick);
        actionBar.addView(extractSelBtn, WorkspaceArchiveViews.llp(WC, WC, theme.dp(8), 0, 0, 0));
        extractAllBtn = WorkspaceArchiveViews.mkBtn(ctx, theme, "全部解压…", "primary", hooks::onExtractAllClick);
        actionBar.addView(extractAllBtn, WorkspaceArchiveViews.llp(WC, WC, theme.dp(6), 0, 0, 0));
        root.addView(actionBar, new LinearLayout.LayoutParams(MP, WC));

        for (View v : new View[] { metaPill, encBtn, banner, jobStrip, emptyState, previewBar, footDivider, actionBar }) {
            v.setVisibility(View.GONE);
        }
    }

    void applyTheme(LinearLayout root, NativeTheme theme) {
        SkinRules r = theme.tokens.rules;
        root.setBackgroundColor(SkinPageMetrics.pageBgColor(theme.tokens, theme.dark));
        int div = theme.divider, csw = theme.borderPx(r.isSoftTonal() ? 0f : 1f);
        headerDivider.setBackgroundColor(div);
        footDivider.setBackgroundColor(div);
        ThemeIcons.applyTo(headerIcon, "ic_archive", theme.accent);
        WorkspaceArchiveViews.styleTv(titleView, theme, 14.5f, true, theme.fg);
        metaPill.applyTheme(theme);
        for (ImageView iv : new ImageView[] { refreshBtn, closeBtn, previewCloseBtn }) {
            ThemeIcons.applyTo(iv, (String) iv.getTag(), theme.fgSub);
            iv.setBackground(WorkspaceFilesPane.ripple(theme, 8, 0));
        }
        crumbBg.setColor(theme.tokens.bg2);
        crumbBg.setCornerRadius(theme.dpF(9f));
        crumbBg.setStroke(csw, csw > 0 ? theme.border : 0);
        crumbsScroll.setBackground(crumbBg);
        crumbsScroll.setPadding(theme.dp(8), theme.dp(4), theme.dp(8), theme.dp(4));
        banner.applyTheme(theme);
        jobStrip.applyTheme(theme);
        previewBar.applyTheme(theme);
        emptyState.applyTheme(theme);
        float br = theme.dpF(3f);
        trackBg.setColor(theme.tokens.bg3);
        trackBg.setCornerRadius(br);
        fillBg.setColor(theme.accent);
        fillBg.setCornerRadius(br);
        WorkspaceArchiveViews.styleTv(jobText, theme, 12.5f, true, theme.fg);
        WorkspaceArchiveViews.styleTv(previewName, theme, 13f, true, theme.fg);
        previewName.setTypeface(theme.monoTypeface);
        WorkspaceArchiveViews.styleTv(previewMeta, theme, 11.5f, false, theme.fgSub);
        WorkspaceArchiveViews.styleTv(countLabel, theme, 11.5f, false, theme.fgMuted);
        for (TextView b : new TextView[] { createBtn, jobCancelBtn, previewExtractBtn, extractSelBtn }) {
            PageShellKit.StyledButton.styleButton(b, theme, "ghost", true);
        }
        PageShellKit.StyledButton.styleButton(encBtn, theme, "subtle", true);
        PageShellKit.StyledButton.styleButton(previewOpenBtn, theme, "primary", true);
        PageShellKit.StyledButton.styleButton(extractAllBtn, theme, "primary", true);
        listView.setPadding(theme.dp(10), theme.dp(2), theme.dp(10), theme.dp(8));
        adapter.applyTheme(theme);
    }

    void updateHeader(
        boolean inArchive, boolean loading, boolean loadFailed, String archivePath, String encoding,
        WorkspaceArchiveModels.ArchiveInfo info, List<WorkspaceFiles.Entry> folderEntries
    ) {
        titleView.setText(inArchive ? WorkspaceFiles.name(archivePath) : NativeTheme.t("压缩包"));
        if (inArchive && info != null && (!info.format().isEmpty() || info.size() > 0L)) {
            String f = info.format().toUpperCase(Locale.ROOT);
            String sz = info.size() > 0L ? WorkspaceFiles.formatSize(info.size()) : "";
            metaPill.setStatus(info.encrypted() ? "warn" : "neutral", !f.isEmpty() && !sz.isEmpty() ? (f + " · " + sz) : (f + sz));
            metaPill.setVisibility(View.VISIBLE);
        } else if (!inArchive && !loading) {
            int n = 0;
            for (WorkspaceFiles.Entry e : folderEntries) if (WorkspaceArchiveViews.isFolderArchive(e)) n++;
            metaPill.setStatus("neutral", String.valueOf(n));
            metaPill.setVisibility(View.VISIBLE);
        } else {
            metaPill.setVisibility(View.GONE);
        }
        boolean showEnc = inArchive && info != null
            && (info.needsEncoding() || "zip".equalsIgnoreCase(info.format()) || !"auto".equals(encoding));
        encBtn.setVisibility(showEnc ? View.VISIBLE : View.GONE);
        if (showEnc) {
            String c = "auto".equals(encoding) && !info.detectedEncoding().isEmpty() ? info.detectedEncoding() : encoding;
            encBtn.setText(("auto".equalsIgnoreCase(c) ? NativeTheme.t("自动") : c.toUpperCase(Locale.ROOT)) + " ▾");
        }
        boolean showActions = inArchive && !loading && !loadFailed && info != null && info.ok();
        actionBar.setVisibility(showActions ? View.VISIBLE : View.GONE);
        footDivider.setVisibility(showActions ? View.VISIBLE : View.GONE);
    }

    void renderCrumbs(NativeTheme theme, boolean inArchive, boolean openedFromFolder, String folderPath, String subDir) {
        crumbsRow.removeAllViews();
        if (!inArchive) { addCrumb(theme, WorkspaceFiles.displayRoot(folderPath), true, null); return; }
        if (openedFromFolder) {
            addCrumb(theme, NativeTheme.t("压缩包"), false, hooks::onExitArchiveToFolder);
            addCrumb(theme, "/", false, null);
        }
        String[] parts = subDir.isEmpty() ? new String[0] : subDir.split("/");
        addCrumb(theme, NativeTheme.t("根目录"), parts.length == 0, () -> { if (!subDir.isEmpty()) hooks.onOpenSubDir(""); });
        StringBuilder acc = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty()) continue;
            addCrumb(theme, "/", false, null);
            if (acc.length() > 0) acc.append('/');
            acc.append(parts[i]);
            String tgt = acc.toString();
            boolean last = i == parts.length - 1;
            addCrumb(theme, parts[i], last, last ? null : () -> hooks.onOpenSubDir(tgt));
        }
        crumbsScroll.post(() -> crumbsScroll.fullScroll(View.FOCUS_RIGHT));
    }

    private void addCrumb(NativeTheme theme, String text, boolean cur, Runnable click) {
        boolean sep = "/".equals(text) && click == null && !cur;
        int col = sep ? ThemeTokens.withAlpha(theme.fgMuted, 130) : (cur ? theme.accent : theme.fgSub);
        TextView tv = WorkspaceArchiveViews.makeTv(ctx, theme, 12f, cur, col, null);
        tv.setText(text);
        tv.setSingleLine(true);
        int hp = theme.dp(sep ? 2 : 4), vp = theme.dp(sep ? 0 : 2);
        tv.setPadding(hp, vp, hp, vp);
        if (click != null) { tv.setClickable(true); tv.setFocusable(true); tv.setOnClickListener(v -> click.run()); }
        crumbsRow.addView(tv);
    }

    void renderEmpty(String ic, String title, String sub, String act, Runnable cb) {
        listView.setVisibility(View.GONE);
        emptyState.setVisibility(View.VISIBLE);
        emptyState.setContent(ic, title, sub);
        emptyState.setAction(act, cb);
    }

    void showList() { emptyState.setVisibility(View.GONE); listView.setVisibility(View.VISIBLE); }

    void syncActionBar(boolean inArchive, int shownCount, int totalCount, int checkedCount) {
        if (!inArchive) return;
        countLabel.setText(totalCount > shownCount ? NativeTheme.f("{0} / {1} 项", shownCount, totalCount) : NativeTheme.f("{0} 项", shownCount));
        extractSelBtn.setText(NativeTheme.f("解压选中（{0}）", checkedCount));
        extractSelBtn.setEnabled(checkedCount > 0);
        extractSelBtn.setAlpha(checkedCount > 0 ? 1f : 0.42f);
    }

    void showBanner(String k, String m, String a, Runnable cb) {
        banner.setBanner(k, m); banner.setAction(a, cb); banner.setVisibility(View.VISIBLE);
    }

    void clearBanner() { banner.setVisibility(View.GONE); }

    void showJobStrip(String kind, int pct, boolean canCancel) {
        int c = Math.max(0, Math.min(100, pct));
        jobText.setText(NativeTheme.t("extract".equals(kind) ? "解压中" : "压缩中") + " " + c + "%");
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) jobFill.getLayoutParams();
        lp.weight = c;
        jobFill.setLayoutParams(lp);
        jobCancelBtn.setEnabled(canCancel);
        jobCancelBtn.setAlpha(canCancel ? 1f : 0.45f);
        jobStrip.setVisibility(View.VISIBLE);
    }

    void hideJobStrip() { jobStrip.setVisibility(View.GONE); }

    void setJobCancelEnabled(boolean enabled) {
        jobCancelBtn.setEnabled(enabled);
        jobCancelBtn.setAlpha(enabled ? 1f : 0.45f);
    }
}
