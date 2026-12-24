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
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import ha.chi.neo.ui.model.ViewerModels;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.ArrayList;
import java.util.List;

/** WorkspaceViewerPanel 的视图树构造、主题应用与面板状态同步器（全部滚动容器均设 OVER_SCROLL_NEVER）。 */
final class WorkspaceViewerPanelViews {
    interface Hooks {
        void onSave();
        void onShowMore();
        void onClose();
        void onArchiveBack();
        void onMdTabSelected(String id);
        void onHtmlPreview();
    }

    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    final ImageView hdrIcon;
    final ImageView moreBtn;
    final ImageView closeBtn;
    final ImageView infoIcon;
    final TextView titleTv;
    final TextView dirtyDotTv;
    final TextView metaTv;
    final TextView saveBtn;
    final TextView archiveBackBtn;
    final TextView archiveNameTv;
    final TextView htmlPreviewBtn;
    final TextView infoTitleTv;
    final TextView infoMetaTv;
    final TextView infoDescTv;
    final PageShellKit.StatusPill statusPill;
    final PageShellKit.EmptyState emptyState;
    final FormControlsKit.SegmentedBar mdTabs;
    final LinearLayout archiveBar;
    final LinearLayout modeStrip;
    final LinearLayout editorWrap;
    final LinearLayout mdFormatRow;
    final LinearLayout infoCard;
    final HorizontalScrollView mdFormatScroll;
    final ScrollView infoScroll;
    final WorkspaceFilesChromeHelper.FlowWrapLayout infoActions;
    final View hdrDiv;
    final View archiveDiv;
    final View modeDiv;
    final View mdFormatDiv;
    final RecyclerView mdPreviewList;
    final GradientDrawable infoCardBg = new GradientDrawable();
    final GradientDrawable infoIconBg = new GradientDrawable();
    final List<TextView> mdFmtButtons = new ArrayList<>(8);

    WorkspaceViewerPanelViews(Context ctx, FrameLayout root, NativeTheme theme,
                              WorkspaceEditorPane editorPane, WorkspaceViewerMdHelper.MdChunkAdapter mdAdapter,
                              Hooks hooks) {
        root.setClickable(true);
        root.setFocusableInTouchMode(true);

        LinearLayout col = WorkspaceViewerPanelHelper.vCol(ctx);
        LinearLayout hdr = WorkspaceViewerPanelHelper.hRow(ctx);
        LinearLayout titleCol = WorkspaceViewerPanelHelper.vCol(ctx);
        LinearLayout metaRow = WorkspaceViewerPanelHelper.hRow(ctx);
        hdr.setMinimumHeight(theme.dp(44));
        hdr.setPadding(theme.dp(10), theme.dp(4), theme.dp(6), theme.dp(6));
        hdrIcon = WorkspaceViewerPanelHelper.iconView(ctx);
        hdr.addView(hdrIcon, WorkspaceViewerPanelHelper.llp(theme.dp(18), theme.dp(18), 0, 0, theme.dp(8), 0, 0f));

        titleTv = WorkspaceViewerPanelHelper.makeTv(ctx, true, TextUtils.TruncateAt.MIDDLE);
        dirtyDotTv = WorkspaceViewerPanelHelper.makeTv(ctx, true, null);
        dirtyDotTv.setText(" •");
        dirtyDotTv.setVisibility(View.GONE);
        statusPill = new PageShellKit.StatusPill(ctx, theme, "neutral", "", false);
        statusPill.setVisibility(View.GONE);
        metaTv = WorkspaceViewerPanelHelper.makeTv(ctx, true, TextUtils.TruncateAt.END);
        metaRow.addView(statusPill, WorkspaceViewerPanelHelper.llp(WC, WC, 0, 0, theme.dp(6), 0, 0f));
        metaRow.addView(metaTv, WorkspaceViewerPanelHelper.llp(0, WC, 0, 0, 0, 0, 1f));
        titleCol.addView(new WorkspaceViewerPanelHelper.TitleDotRow(ctx, titleTv, dirtyDotTv),
            WorkspaceViewerPanelHelper.mw());
        titleCol.addView(metaRow, WorkspaceViewerPanelHelper.llp(MP, WC, 0, theme.dp(2), 0, 0, 0f));
        hdr.addView(titleCol, WorkspaceViewerPanelHelper.llp(0, WC, 0, 0, theme.dp(4), 0, 1f));

        saveBtn = PageShellKit.StyledButton.makeButton(
            ctx, theme, NativeTheme.t("保存"), "primary", true, hooks::onSave);
        saveBtn.setVisibility(View.GONE);
        hdr.addView(saveBtn, WorkspaceViewerPanelHelper.llp(WC, WC, theme.dp(4), 0, theme.dp(2), 0, 0f));
        moreBtn = WorkspaceViewerPanelHelper.iconBtn(ctx, theme, "ic_more_horiz", NativeTheme.t("更多"), hooks::onShowMore);
        closeBtn = WorkspaceViewerPanelHelper.iconBtn(ctx, theme, "ic_close", NativeTheme.t("关闭"), hooks::onClose);
        hdr.addView(moreBtn, new LinearLayout.LayoutParams(theme.dp(34), theme.dp(34)));
        hdr.addView(closeBtn, new LinearLayout.LayoutParams(theme.dp(34), theme.dp(34)));
        col.addView(hdr, WorkspaceViewerPanelHelper.mw());
        hdrDiv = WorkspaceViewerPanelHelper.div(ctx, theme);
        col.addView(hdrDiv);

        archiveBar = WorkspaceViewerPanelHelper.hRow(ctx);
        archiveBar.setPadding(theme.dp(10), theme.dp(5), theme.dp(10), theme.dp(5));
        archiveBar.setVisibility(View.GONE);
        archiveBackBtn = WorkspaceViewerPanelHelper.makeTv(ctx, true, null);
        archiveBackBtn.setText("← " + NativeTheme.t("返回压缩包"));
        archiveBackBtn.setPadding(theme.dp(4), theme.dp(3), theme.dp(4), theme.dp(3));
        archiveBackBtn.setClickable(true);
        archiveBackBtn.setFocusable(true);
        archiveBackBtn.setOnClickListener(v -> hooks.onArchiveBack());
        archiveNameTv = WorkspaceViewerPanelHelper.makeTv(ctx, true, TextUtils.TruncateAt.MIDDLE);
        archiveBar.addView(archiveBackBtn, WorkspaceViewerPanelHelper.ww());
        archiveBar.addView(archiveNameTv, WorkspaceViewerPanelHelper.llp(0, WC, theme.dp(8), 0, 0, 0, 1f));
        col.addView(archiveBar, WorkspaceViewerPanelHelper.mw());
        archiveDiv = WorkspaceViewerPanelHelper.div(ctx, theme);
        archiveDiv.setVisibility(View.GONE);
        col.addView(archiveDiv);

        modeStrip = WorkspaceViewerPanelHelper.hRow(ctx);
        modeStrip.setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6));
        modeStrip.setVisibility(View.GONE);
        mdTabs = new FormControlsKit.SegmentedBar(ctx, theme);
        mdTabs.setOnSelect(hooks::onMdTabSelected);
        mdTabs.setOptions(
            new String[] { "preview", "edit" },
            new String[] { NativeTheme.t("预览"), NativeTheme.t("编辑") });
        htmlPreviewBtn = PageShellKit.StyledButton.makeButton(
            ctx, theme, NativeTheme.t("预览") + " HTML", "primary", true, hooks::onHtmlPreview);
        htmlPreviewBtn.setVisibility(View.GONE);
        modeStrip.addView(mdTabs, WorkspaceViewerPanelHelper.ww());
        modeStrip.addView(htmlPreviewBtn, WorkspaceViewerPanelHelper.ww());
        col.addView(modeStrip, WorkspaceViewerPanelHelper.mw());
        modeDiv = WorkspaceViewerPanelHelper.div(ctx, theme);
        modeDiv.setVisibility(View.GONE);
        col.addView(modeDiv);

        FrameLayout bodyStack = new FrameLayout(ctx);
        emptyState = new PageShellKit.EmptyState(ctx, theme, "ic_file", "", "");
        emptyState.setVisibility(View.GONE);
        bodyStack.addView(emptyState, new FrameLayout.LayoutParams(MP, WC, Gravity.CENTER));

        mdPreviewList = new RecyclerView(ctx);
        mdPreviewList.setLayoutManager(new LinearLayoutManager(ctx));
        mdPreviewList.setItemAnimator(null);
        mdPreviewList.setOverScrollMode(View.OVER_SCROLL_NEVER);
        mdPreviewList.setClipToPadding(false);
        mdPreviewList.setAdapter(mdAdapter);
        mdPreviewList.setVisibility(View.GONE);
        bodyStack.addView(mdPreviewList, new FrameLayout.LayoutParams(MP, MP));

        editorWrap = WorkspaceViewerPanelHelper.vCol(ctx);
        editorWrap.setVisibility(View.GONE);
        editorWrap.addView(editorPane, WorkspaceViewerPanelHelper.llp(MP, 0, 0, 0, 0, 0, 1f));
        mdFormatDiv = WorkspaceViewerPanelHelper.div(ctx, theme);
        mdFormatDiv.setVisibility(View.GONE);
        editorWrap.addView(mdFormatDiv);
        mdFormatScroll = new HorizontalScrollView(ctx);
        mdFormatScroll.setHorizontalScrollBarEnabled(false);
        mdFormatScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        mdFormatScroll.setVisibility(View.GONE);
        mdFormatRow = WorkspaceViewerPanelHelper.hRow(ctx);
        WorkspaceViewerMdHelper.buildMdFormatBar(ctx, theme, mdFormatRow, mdFmtButtons, editorPane);
        mdFormatScroll.addView(mdFormatRow, new FrameLayout.LayoutParams(WC, WC));
        editorWrap.addView(mdFormatScroll, WorkspaceViewerPanelHelper.mw());
        bodyStack.addView(editorWrap, new FrameLayout.LayoutParams(MP, MP));

        infoScroll = new ScrollView(ctx);
        infoScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        infoScroll.setVisibility(View.GONE);
        LinearLayout infoWrap = WorkspaceViewerPanelHelper.vCol(ctx);
        LinearLayout infoHead = WorkspaceViewerPanelHelper.hRow(ctx);
        LinearLayout infoMetaCol = WorkspaceViewerPanelHelper.vCol(ctx);
        infoWrap.setPadding(theme.dp(14), theme.dp(18), theme.dp(14), theme.dp(24));
        infoWrap.setClipChildren(false);
        infoWrap.setClipToPadding(false);
        infoCard = WorkspaceViewerPanelHelper.vCol(ctx);
        infoCard.setClipChildren(false);
        infoCard.setClipToPadding(false);
        FrameLayout infoIconBox = new FrameLayout(ctx);
        infoIconBox.setBackground(infoIconBg);
        infoIcon = WorkspaceViewerPanelHelper.iconView(ctx);
        infoIconBox.addView(infoIcon, new FrameLayout.LayoutParams(theme.dp(22), theme.dp(22), Gravity.CENTER));
        infoHead.addView(infoIconBox, WorkspaceViewerPanelHelper.llp(theme.dp(40), theme.dp(40), 0, 0, theme.dp(12), 0, 0f));
        infoTitleTv = WorkspaceViewerPanelHelper.makeTv(ctx, false, TextUtils.TruncateAt.MIDDLE);
        infoTitleTv.setMaxLines(2);
        infoMetaTv = WorkspaceViewerPanelHelper.makeTv(ctx, false, null);
        infoMetaCol.addView(infoTitleTv, WorkspaceViewerPanelHelper.mw());
        infoMetaCol.addView(infoMetaTv, WorkspaceViewerPanelHelper.llp(MP, WC, 0, theme.dp(3), 0, 0, 0f));
        infoHead.addView(infoMetaCol, WorkspaceViewerPanelHelper.llp(0, WC, 0, 0, 0, 0, 1f));
        infoCard.addView(infoHead, WorkspaceViewerPanelHelper.mw());
        infoDescTv = WorkspaceViewerPanelHelper.makeTv(ctx, false, null);
        infoCard.addView(infoDescTv, WorkspaceViewerPanelHelper.llp(MP, WC, 0, theme.dp(12), 0, 0, 0f));
        infoActions = new WorkspaceFilesChromeHelper.FlowWrapLayout(ctx);
        infoCard.addView(infoActions, WorkspaceViewerPanelHelper.llp(MP, WC, 0, theme.dp(14), 0, 0, 0f));
        infoWrap.addView(infoCard, WorkspaceViewerPanelHelper.mw());
        infoScroll.addView(infoWrap, new FrameLayout.LayoutParams(MP, WC));
        bodyStack.addView(infoScroll, new FrameLayout.LayoutParams(MP, MP));

        col.addView(bodyStack, WorkspaceViewerPanelHelper.llp(MP, 0, 0, 0, 0, 0, 1f));
        root.addView(col, new FrameLayout.LayoutParams(MP, MP));
    }

    void applyTheme(FrameLayout root, NativeTheme next, ViewerModels.FileKind currentKind,
                    WorkspaceViewerMdHelper.MdChunkAdapter mdAdapter, WorkspaceEditorPane editorPane) {
        SkinRules r = next.tokens.rules;
        int panelBg = SkinPageMetrics.panelBgColor(next.tokens, next.dark);
        int divCol = next.divider;
        root.setBackgroundColor(SkinPageMetrics.pageBgColor(next.tokens, next.dark));
        for (View d : new View[] { hdrDiv, archiveDiv, modeDiv, mdFormatDiv }) {
            d.setBackgroundColor(divCol);
            ViewGroup.LayoutParams lp = d.getLayoutParams();
            if (lp != null) lp.height = next.borderPx(1f);
        }
        ThemeIcons.applyTo(hdrIcon, WorkspaceViewerPanelHelper.iconForKind(currentKind), next.accent);
        WorkspaceViewerPanelHelper.styleTv(titleTv, next, 14f, true, false, next.fg);
        WorkspaceViewerPanelHelper.styleTv(dirtyDotTv, next, 14f, true, false, next.accent);
        WorkspaceViewerPanelHelper.styleTv(metaTv, next, 11.5f, false, false, next.fgMuted);
        statusPill.applyTheme(next);
        PageShellKit.StyledButton.styleButton(saveBtn, next, "primary", true);
        for (ImageView b : new ImageView[] { moreBtn, closeBtn }) {
            b.setBackground(WorkspaceFilesPane.ripple(next, 8, 0));
        }
        ThemeIcons.applyTo(moreBtn, "ic_more_horiz", next.fgSub);
        ThemeIcons.applyTo(closeBtn, "ic_close", next.fgSub);
        archiveBar.setBackgroundColor(panelBg);
        archiveBackBtn.setBackground(WorkspaceFilesPane.ripple(next, 6, 0));
        WorkspaceViewerPanelHelper.styleTv(archiveBackBtn, next, 12.5f, true, false, next.accent);
        WorkspaceViewerPanelHelper.styleTv(archiveNameTv, next, 11.5f, false, true, next.fgMuted);
        modeStrip.setBackgroundColor(panelBg);
        mdTabs.applyTheme(next);
        PageShellKit.StyledButton.styleButton(htmlPreviewBtn, next, "primary", true);
        emptyState.applyTheme(next);
        mdPreviewList.setPadding(next.dp(14), next.dp(10), next.dp(14), next.dp(24));
        mdAdapter.applyTheme(next);
        editorPane.applyTheme(next);
        mdFormatScroll.setBackgroundColor(panelBg);
        mdFormatRow.setPadding(next.dp(8), next.dp(6), next.dp(8), next.dp(6));
        for (TextView b : mdFmtButtons) PageShellKit.StyledButton.styleButton(b, next, "subtle", true);
        PageShellKit.applyCardChrome(infoCard, next, infoCardBg, 16, 16);
        infoIconBg.setColor(SkinPageMetrics.sectionIconBgColor(next.tokens, next.accent));
        infoIconBg.setCornerRadius(next.dpF(SkinPageMetrics.sectionIconCornerDp(r)));
        ThemeIcons.applyTo(infoIcon, WorkspaceViewerPanelHelper.iconForKind(currentKind), next.accent);
        WorkspaceViewerPanelHelper.styleTv(infoTitleTv, next, 15f, true, false, next.fg);
        WorkspaceViewerPanelHelper.styleTv(infoMetaTv, next, 12f, false, true, next.fgMuted);
        WorkspaceViewerPanelHelper.styleTv(infoDescTv, next, 13f, false, false, next.fgSub);
        infoActions.setGap(next.dp(8));
    }

    void syncHeaderState(NativeTheme theme, ViewerModels.FileKind currentKind, String title,
                         boolean hasTextDoc, boolean dirty, boolean saving, boolean ro, boolean hostReadOnly,
                         long fileSize, String encLabel, boolean compactHeader) {
        ThemeIcons.applyTo(hdrIcon, WorkspaceViewerPanelHelper.iconForKind(currentKind), theme.accent);
        titleTv.setText(title);
        dirtyDotTv.setVisibility(dirty ? View.VISIBLE : View.GONE);
        saveBtn.setVisibility(hasTextDoc && !ro && (dirty || saving) ? View.VISIBLE : View.GONE);
        saveBtn.setEnabled(!saving);
        saveBtn.setAlpha(saving ? 0.5f : 1f);
        saveBtn.setText(saving ? (NativeTheme.t("保存") + "…") : NativeTheme.t("保存"));
        String baseMeta = fileSize > 0L
            ? WorkspaceFiles.formatSize(fileSize)
            : WorkspaceViewerPanelHelper.kindLabel(currentKind);
        String pillKind = null, pillText = "";
        if (hasTextDoc) {
            String enc = encLabel.isEmpty() ? "UTF-8" : encLabel;
            pillKind = (ro || !"UTF-8".equals(enc)) ? "warn" : "neutral";
            pillText = ro ? (enc + " · " + NativeTheme.t("只读")) : enc;
        } else if (hostReadOnly) {
            pillKind = "warn";
            pillText = NativeTheme.t("只读");
        }
        if (pillKind != null && !compactHeader) {
            statusPill.setStatus(pillKind, pillText);
            statusPill.setVisibility(View.VISIBLE);
            metaTv.setText(baseMeta);
        } else {
            statusPill.setVisibility(View.GONE);
            metaTv.setText(pillText.isEmpty() ? baseMeta : (baseMeta + " · " + pillText));
        }
        if (editorWrap.getVisibility() == View.VISIBLE) {
            boolean showBar = currentKind == ViewerModels.FileKind.MARKDOWN && !ro;
            mdFormatDiv.setVisibility(showBar ? View.VISIBLE : View.GONE);
            mdFormatScroll.setVisibility(showBar ? View.VISIBLE : View.GONE);
        }
    }

    void showEmpty(String icon, String title, String sub, String actionLabel, Runnable action) {
        mdPreviewList.setVisibility(View.GONE);
        editorWrap.setVisibility(View.GONE);
        infoScroll.setVisibility(View.GONE);
        emptyState.setVisibility(View.VISIBLE);
        emptyState.setContent(icon, title, sub);
        emptyState.setAction(actionLabel, action);
    }

    void showMdPreviewPane(boolean emptyDoc) {
        editorWrap.setVisibility(View.GONE);
        infoScroll.setVisibility(View.GONE);
        if (emptyDoc) {
            mdPreviewList.setVisibility(View.GONE);
            emptyState.setVisibility(View.VISIBLE);
            emptyState.setContent("ic_tool_read", NativeTheme.t("（文档是空的）"), "");
            emptyState.setAction(null, null);
        } else {
            emptyState.setVisibility(View.GONE);
            mdPreviewList.setVisibility(View.VISIBLE);
        }
    }

    void prepareMdPreview(boolean isEmpty, boolean hasCachedChunks, String title,
                          WorkspaceViewerMdHelper.MdChunkAdapter mdAdapter) {
        editorWrap.setVisibility(View.GONE);
        infoScroll.setVisibility(View.GONE);
        if (isEmpty) {
            mdAdapter.submit(List.of());
            showMdPreviewPane(true);
        } else if (!hasCachedChunks) {
            showEmpty("ic_tool_read", NativeTheme.t("读取中…"), title, null, null);
        } else {
            emptyState.setVisibility(View.GONE);
            mdPreviewList.setVisibility(View.VISIBLE);
        }
    }

    boolean applyLoadedMode(ViewerModels.FileKind kind, boolean effRo, boolean startPreview,
                            List<WorkspaceViewerMdHelper.MdChunkItem> initialChunks,
                            WorkspaceViewerMdHelper.MdChunkAdapter mdAdapter, boolean editorReadOnly) {
        syncModeStrip(kind, effRo, startPreview);
        if (kind == ViewerModels.FileKind.MARKDOWN && startPreview) {
            mdAdapter.submit(initialChunks);
            mdPreviewList.scrollToPosition(0);
            showMdPreviewPane(initialChunks == null || initialChunks.isEmpty());
            return true;
        }
        showEditorPane(kind == ViewerModels.FileKind.MARKDOWN && !editorReadOnly);
        return false;
    }

    void showEditorPane(boolean showMdFormatBar) {
        emptyState.setVisibility(View.GONE);
        mdPreviewList.setVisibility(View.GONE);
        infoScroll.setVisibility(View.GONE);
        editorWrap.setVisibility(View.VISIBLE);
        mdFormatDiv.setVisibility(showMdFormatBar ? View.VISIBLE : View.GONE);
        mdFormatScroll.setVisibility(showMdFormatBar ? View.VISIBLE : View.GONE);
    }

    void showInfoPane() {
        hideModeStrip();
        emptyState.setVisibility(View.GONE);
        mdPreviewList.setVisibility(View.GONE);
        editorWrap.setVisibility(View.GONE);
        infoScroll.setVisibility(View.VISIBLE);
    }

    void resetForLoad(WorkspaceEditorPane editorPane, WorkspaceViewerMdHelper.MdChunkAdapter mdAdapter,
                      String archiveBackPath) {
        editorPane.clearDocument();
        mdAdapter.submit(List.of());
        mdPreviewList.scrollToPosition(0);
        syncArchiveBar(archiveBackPath);
        hideModeStrip();
    }

    void syncArchiveBar(String archiveBackPath) {
        boolean show = !archiveBackPath.isEmpty();
        archiveBar.setVisibility(show ? View.VISIBLE : View.GONE);
        archiveDiv.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) archiveNameTv.setText(ViewerModels.basenameOf(archiveBackPath));
    }

    void syncModeStrip(ViewerModels.FileKind kind, boolean ro, boolean startPreview) {
        if (kind == ViewerModels.FileKind.MARKDOWN) {
            mdTabs.setOptions(
                new String[] { "preview", "edit" },
                new String[] { NativeTheme.t("预览"), NativeTheme.t(ro ? "源码" : "编辑") });
            mdTabs.setSelected(startPreview ? "preview" : "edit");
            mdTabs.setVisibility(View.VISIBLE);
            htmlPreviewBtn.setVisibility(View.GONE);
            modeStrip.setVisibility(View.VISIBLE);
            modeDiv.setVisibility(View.VISIBLE);
        } else if (kind == ViewerModels.FileKind.HTML && !ro) {
            mdTabs.setVisibility(View.GONE);
            htmlPreviewBtn.setVisibility(View.VISIBLE);
            modeStrip.setVisibility(View.VISIBLE);
            modeDiv.setVisibility(View.VISIBLE);
        } else {
            hideModeStrip();
        }
    }

    void hideModeStrip() {
        modeStrip.setVisibility(View.GONE);
        modeDiv.setVisibility(View.GONE);
        mdTabs.setVisibility(View.GONE);
        htmlPreviewBtn.setVisibility(View.GONE);
    }

    void populateInfoHeader(NativeTheme theme, ViewerModels.FileKind kind, String title,
                            long size, String mime, boolean hostReadOnly, boolean binarySniffed) {
        ThemeIcons.applyTo(infoIcon, WorkspaceViewerPanelHelper.iconForKind(kind), theme.accent);
        infoTitleTv.setText(title);
        StringBuilder meta = new StringBuilder(WorkspaceFiles.formatSize(size));
        String kLbl = WorkspaceViewerPanelHelper.kindLabel(kind);
        if (!kLbl.isEmpty()) meta.append(" · ").append(kLbl);
        if (!mime.isEmpty()) meta.append(" · ").append(mime);
        if (hostReadOnly) meta.append(" · ").append(NativeTheme.t("只读"));
        infoMetaTv.setText(meta.toString());
        String desc = kind == ViewerModels.FileKind.TOO_LARGE
            ? NativeTheme.f("文件太大（{0}），只能下载查看。", WorkspaceFiles.formatSize(size))
            : (binarySniffed ? NativeTheme.t("二进制文件，不支持按文本打开。") : NativeTheme.t("这种文件没有内置预览。"));
        infoDescTv.setText(desc);
        infoActions.removeAllViews();
    }

    TextView addInfoAction(Context ctx, NativeTheme theme, String label, String variant, Runnable onClick) {
        TextView btn = PageShellKit.StyledButton.makeButton(ctx, theme, label, variant, true, onClick);
        infoActions.addView(btn, new ViewGroup.LayoutParams(WC, WC));
        return btn;
    }

    static void syncApkBtn(TextView apkInstallBtn, boolean enabled) {
        if (apkInstallBtn == null) return;
        apkInstallBtn.setEnabled(enabled);
        apkInstallBtn.setAlpha(enabled ? 1f : 0.5f);
        apkInstallBtn.setText(enabled ? (NativeTheme.t("安装") + " APK") : (NativeTheme.t("安装中") + "…"));
    }
}
