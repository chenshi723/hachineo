package ha.chi.neo.ui.files;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import ha.chi.neo.ui.model.WorkspaceGitModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

/** WorkspaceGitPanel 的视图层级构造、主题渲染与通用布局工厂。 */
final class WorkspaceGitPanelViews {
    interface Hooks {
        void onRefresh();
        void onClose();
        void onSwitchTab(String tab);
        void onFetch();
        void onPull();
        void onPush();
        void onToggleSelectAll();
        void onClearHistoryFilter();
        void onNewBranch();
        void onAiCommit();
        void onCommit();
    }

    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    final ImageView hdrIcon;
    final ImageView refreshBtn;
    final ImageView closeBtn;
    final TextView hdrTitle;
    final TextView hdrSub;
    final TextView branchPill;
    final TextView upstreamTv;
    final TextView fetchBtn;
    final TextView pullBtn;
    final TextView pushBtn;
    final TextView selectAllBox;
    final TextView selectAllTv;
    final TextView selectHintTv;
    final TextView filterLabel;
    final TextView filterClearBtn;
    final TextView newBranchBtn;
    final TextView aiBtn;
    final TextView commitBtn;
    final PageShellKit.StatusPill statePill;
    final FormControlsKit.SegmentedBar tabs;
    final PageShellKit.EmptyState emptyState;
    final LinearLayout syncBar;
    final LinearLayout tabBody;
    final LinearLayout selectBar;
    final LinearLayout filterBar;
    final LinearLayout branchTopBar;
    final LinearLayout commitBox;
    final View hdrDiv;
    final View syncDiv;
    final View commitDiv;
    final EditText commitInput;
    final RecyclerView listView;
    final WorkspaceGitDiffView diffView;
    final GradientDrawable branchBg = new GradientDrawable();
    final GradientDrawable selectBoxBg = new GradientDrawable();

    WorkspaceGitPanelViews(Context ctx, LinearLayout root, NativeTheme theme,
                           WorkspaceGitListAdapter adapter, Hooks hooks,
                           WorkspaceGitDiffView.Actions diffActions) {
        root.setOrientation(LinearLayout.VERTICAL);
        root.setClickable(true);
        root.setFocusableInTouchMode(true);

        LinearLayout hdr = hRow(ctx);
        hdr.setMinimumHeight(theme.dp(44));
        hdr.setPadding(theme.dp(10), theme.dp(4), theme.dp(6), theme.dp(6));
        hdrIcon = iconView(ctx);
        hdr.addView(hdrIcon, lp(theme.dp(18), theme.dp(18), 0, 0, theme.dp(8), 0, 0f));

        LinearLayout tCol = vCol(ctx);
        hdrTitle = WorkspaceGitDiffView.tv(ctx, true);
        hdrTitle.setText(NativeTheme.t("Git"));
        hdrSub = ellipTv(ctx, true);
        tCol.addView(hdrTitle, mw());
        tCol.addView(hdrSub, mw());
        hdr.addView(tCol, new LinearLayout.LayoutParams(0, WC, 1f));

        refreshBtn = iconBtn(ctx, theme, "ic_refresh", UiCopy.refresh(), hooks::onRefresh);
        closeBtn = iconBtn(ctx, theme, "ic_close", UiCopy.close(), hooks::onClose);
        hdr.addView(refreshBtn, new LinearLayout.LayoutParams(theme.dp(34), theme.dp(34)));
        hdr.addView(closeBtn, new LinearLayout.LayoutParams(theme.dp(34), theme.dp(34)));
        root.addView(hdr, mw());
        hdrDiv = div(ctx, theme);
        root.addView(hdrDiv);

        syncBar = vCol(ctx);
        syncBar.setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6));
        syncBar.setVisibility(View.GONE);
        LinearLayout brRow = hRow(ctx);
        branchPill = ellipTv(ctx, true);
        branchPill.setBackground(branchBg);
        branchPill.setClickable(true);
        branchPill.setFocusable(true);
        branchPill.setOnClickListener(v -> hooks.onSwitchTab("branches"));
        statePill = new PageShellKit.StatusPill(ctx, theme, "warn", "", false);
        statePill.setVisibility(View.GONE);
        upstreamTv = ellipTv(ctx, true);
        brRow.addView(branchPill, ww());
        brRow.addView(statePill, lp(WC, WC, theme.dp(6), 0, 0, 0, 0f));
        brRow.addView(upstreamTv, lp(0, WC, theme.dp(6), 0, 0, 0, 1f));
        syncBar.addView(brRow, mw());

        LinearLayout actRow = hRow(ctx);
        fetchBtn = addBtn(actRow, theme, NativeTheme.t("抓取"), "ghost", 0, hooks::onFetch);
        pullBtn = addBtn(actRow, theme, NativeTheme.t("拉取"), "ghost", 6, hooks::onPull);
        pushBtn = addBtn(actRow, theme, NativeTheme.t("推送"), "primary", 6, hooks::onPush);
        syncBar.addView(actRow, lp(MP, WC, 0, theme.dp(6), 0, 0, 0f));
        root.addView(syncBar, mw());
        syncDiv = div(ctx, theme);
        syncDiv.setVisibility(View.GONE);
        root.addView(syncDiv);

        tabs = new FormControlsKit.SegmentedBar(ctx, theme);
        tabs.setOptions(
            new String[] { "changes", "history", "branches" },
            new String[] { NativeTheme.t("改动"), NativeTheme.t("历史"), NativeTheme.t("分支") }
        );
        tabs.setSelected("changes");
        tabs.setOnSelect(hooks::onSwitchTab);
        tabs.setVisibility(View.GONE);
        root.addView(tabs, lp(MP, WC, theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6), 0f));

        tabBody = vCol(ctx);
        selectBar = strip(ctx, theme, 12, 4);
        selectAllBox = WorkspaceGitDiffView.tv(ctx, true);
        selectAllBox.setGravity(Gravity.CENTER);
        selectAllBox.setBackground(selectBoxBg);
        selectAllTv = WorkspaceGitDiffView.tv(ctx, true);
        selectHintTv = ellipTv(ctx, true);
        LinearLayout selWrap = hRow(ctx);
        selWrap.setClickable(true);
        selWrap.setFocusable(true);
        selWrap.setOnClickListener(v -> hooks.onToggleSelectAll());
        selWrap.addView(selectAllBox, lp(theme.dp(16), theme.dp(16), 0, 0, theme.dp(6), 0, 0f));
        selWrap.addView(selectAllTv, ww());
        selectBar.addView(selWrap, ww());
        selectBar.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1f));
        selectBar.addView(selectHintTv, lp(WC, WC, theme.dp(8), 0, 0, 0, 0f));
        tabBody.addView(selectBar, mw());

        filterBar = strip(ctx, theme, 12, 4);
        filterLabel = ellipTv(ctx, false);
        filterBar.addView(filterLabel, new LinearLayout.LayoutParams(0, WC, 1f));
        filterClearBtn = addBtn(filterBar, theme, NativeTheme.t("看全部"), "ghost", 8, hooks::onClearHistoryFilter);
        tabBody.addView(filterBar, mw());

        branchTopBar = strip(ctx, theme, 10, 4);
        newBranchBtn = addBtn(
            branchTopBar, theme, "+ " + NativeTheme.t("新建并切过去"), "primary", 0, hooks::onNewBranch);
        tabBody.addView(branchTopBar, mw());

        emptyState = new PageShellKit.EmptyState(ctx, theme, "ic_git_branch", "", "");
        emptyState.setVisibility(View.GONE);
        tabBody.addView(emptyState, new LinearLayout.LayoutParams(MP, 0, 1f));

        listView = new RecyclerView(ctx);
        listView.setLayoutManager(new LinearLayoutManager(ctx));
        listView.setAdapter(adapter);
        listView.setItemAnimator(null);
        listView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        listView.setClipToPadding(false);
        listView.setPadding(theme.dp(10), theme.dp(2), theme.dp(10), theme.dp(8));
        tabBody.addView(listView, new LinearLayout.LayoutParams(MP, 0, 1f));

        commitBox = vCol(ctx);
        commitBox.setVisibility(View.GONE);
        commitDiv = div(ctx, theme);
        commitBox.addView(commitDiv);
        LinearLayout cIn = vCol(ctx);
        cIn.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        commitInput = new EditText(ctx);
        commitInput.setHint(NativeTheme.t("提交说明：这次改了什么（必填）"));
        commitInput.setMinLines(2);
        commitInput.setMaxLines(4);
        commitInput.setGravity(Gravity.TOP | Gravity.START);
        commitInput.clearFocus();
        cIn.addView(commitInput, mw());

        LinearLayout cBtns = hRow(ctx);
        String aiLabel = NativeTheme.isCodex()
            ? NativeTheme.t("让 Codex 写说明并提交")
            : NativeTheme.t("让 Antigravity 写说明并提交");
        aiBtn = PageShellKit.StyledButton.makeButton(ctx, theme, aiLabel, "ghost", true, hooks::onAiCommit);
        cBtns.addView(aiBtn, new LinearLayout.LayoutParams(0, WC, 1f));
        commitBtn = addBtn(cBtns, theme, "", "primary", 8, hooks::onCommit);
        cIn.addView(cBtns, lp(MP, WC, 0, theme.dp(6), 0, 0, 0f));
        commitBox.addView(cIn, mw());
        tabBody.addView(commitBox, mw());

        diffView = new WorkspaceGitDiffView(ctx, theme, diffActions);
        diffView.setVisibility(View.GONE);
        root.addView(tabBody, new LinearLayout.LayoutParams(MP, 0, 1f));
        root.addView(diffView, new LinearLayout.LayoutParams(MP, 0, 1f));
    }

    void applyTheme(LinearLayout root, NativeTheme next) {
        SkinRules r = next.tokens.rules;
        int pageBg = SkinPageMetrics.pageBgColor(next.tokens, next.dark);
        int panelBg = SkinPageMetrics.panelBgColor(next.tokens, next.dark);
        int sw = next.borderPx(SkinPageMetrics.cardStrokeDp(r));
        root.setBackgroundColor(pageBg);
        for (View d : new View[] { hdrDiv, syncDiv, commitDiv }) d.setBackgroundColor(next.divider);
        ThemeIcons.applyTo(hdrIcon, "ic_git_branch", next.accent);
        for (ImageView b : new ImageView[] { refreshBtn, closeBtn }) {
            b.setBackground(WorkspaceFilesPane.ripple(next, 8, 0));
        }
        ThemeIcons.applyTo(refreshBtn, "ic_refresh", next.fgSub);
        ThemeIcons.applyTo(closeBtn, "ic_close", next.fgSub);
        WorkspaceGitDiffView.styleTv(hdrTitle, next, 14.5f, true, false, next.fg);
        WorkspaceGitDiffView.styleTv(hdrSub, next, 11.5f, false, false, next.fgMuted);
        syncBar.setBackgroundColor(panelBg);
        branchBg.setColor(pageBg);
        branchBg.setCornerRadius(next.dpF(8f));
        branchBg.setStroke(sw, sw > 0 ? SkinPageMetrics.cardStrokeColor(next.tokens) : 0);
        branchPill.setPadding(next.dp(8), next.dp(3), next.dp(8), next.dp(3));
        WorkspaceGitDiffView.styleTv(branchPill, next, 12.5f, true, true, next.fg);
        WorkspaceGitDiffView.styleTv(upstreamTv, next, 11.5f, false, true, next.fgMuted);
        statePill.applyTheme(next);
        tabs.applyTheme(next);
        emptyState.applyTheme(next);
        for (TextView b : new TextView[] { fetchBtn, pullBtn, filterClearBtn, aiBtn }) {
            PageShellKit.StyledButton.styleButton(b, next, "ghost", true);
        }
        for (TextView b : new TextView[] { pushBtn, newBranchBtn, commitBtn }) {
            PageShellKit.StyledButton.styleButton(b, next, "primary", true);
        }
        WorkspaceGitDiffView.styleTv(selectAllTv, next, 12f, false, false, next.fgSub);
        WorkspaceGitDiffView.styleTv(selectHintTv, next, 11.5f, false, false, next.fgMuted);
        WorkspaceGitDiffView.styleTv(filterLabel, next, 12f, false, true, next.fgSub);
        WorkspaceGitDiffView.styleInputBox(commitInput, next, false);
        Drawable sp = ThemeIcons.get(root.getContext(), "ic_spark", aiBtn.getCurrentTextColor());
        if (sp != null) {
            int sz = next.dp(14);
            sp.setBounds(0, 0, sz, sz);
            aiBtn.setCompoundDrawablesRelative(sp, null, null, null);
            aiBtn.setCompoundDrawablePadding(next.dp(5));
        }
    }

    void hideChrome() {
        syncBar.setVisibility(View.GONE);
        syncDiv.setVisibility(View.GONE);
        tabs.setVisibility(View.GONE);
        commitBox.setVisibility(View.GONE);
    }

    void renderSyncBar(WorkspaceGitModels.Status status, String busyOp) {
        if (status == null) {
            syncBar.setVisibility(View.GONE);
            syncDiv.setVisibility(View.GONE);
            return;
        }
        syncBar.setVisibility(View.VISIBLE);
        syncDiv.setVisibility(View.VISIBLE);
        branchPill.setText("⎇ " + (status.branch().isEmpty() ? "HEAD" : status.branch()));
        boolean stFlag = status.merging() || status.rebasing() || status.detached();
        statePill.setVisibility(stFlag ? View.VISIBLE : View.GONE);
        if (stFlag) {
            String kind = status.merging() || status.rebasing() ? "err" : "warn";
            String label = status.merging() ? "MERGE" : (status.rebasing() ? "REBASE" : "HEAD");
            statePill.setStatus(kind, label);
        }
        String upBase = status.upstream().isEmpty()
            ? NativeTheme.t("还没关联远端分支")
            : ("→ " + status.upstream());
        String ahead = status.ahead() > 0 ? " ↑" + status.ahead() : "";
        String behind = status.behind() > 0 ? " ↓" + status.behind() : "";
        upstreamTv.setText(upBase + ahead + behind);
        boolean busy = busyOp != null;
        fetchBtn.setText(NativeTheme.t("抓取") + ("fetch".equals(busyOp) ? " …" : ""));
        pullBtn.setText(NativeTheme.t("拉取") + behind + ("pull".equals(busyOp) ? " …" : ""));
        pushBtn.setText(NativeTheme.t("推送") + ahead + ("push".equals(busyOp) ? " …" : ""));
        setEnabledVisual(fetchBtn, !busy);
        setEnabledVisual(pullBtn, !busy && !status.upstream().isEmpty());
        setEnabledVisual(pushBtn, !busy);
    }

    void syncSelectAllUi(NativeTheme theme, int selectedCount, int totalCount, boolean busy) {
        styleCheck(selectAllBox, selectBoxBg, totalCount > 0 && selectedCount == totalCount, theme);
        selectAllTv.setText(NativeTheme.t("全选") + " (" + selectedCount + "/" + totalCount + ")");
        selectHintTv.setText(NativeTheme.t("点文件看改了哪几行"));
        commitBtn.setText(NativeTheme.f("提交选中的 {0} 个文件", selectedCount));
        setEnabledVisual(commitBtn, selectedCount > 0 && !busy);
        setEnabledVisual(aiBtn, selectedCount > 0);
    }

    void showEmpty(String ic, String title, String sub, String actionLabel, Runnable action) {
        listView.setVisibility(View.GONE);
        emptyState.setVisibility(View.VISIBLE);
        emptyState.setContent(ic, title, sub);
        emptyState.setAction(actionLabel, action);
    }

    void hideEmpty() {
        emptyState.setVisibility(View.GONE);
        listView.setVisibility(View.VISIBLE);
    }

    static void ms(View v, int px) {
        ((ViewGroup.MarginLayoutParams) v.getLayoutParams()).setMarginStart(px);
    }

    static LinearLayout.LayoutParams mw() { return new LinearLayout.LayoutParams(MP, WC); }
    static LinearLayout.LayoutParams ww() { return new LinearLayout.LayoutParams(WC, WC); }

    static void styleCheck(TextView tv, GradientDrawable bg, boolean ck, NativeTheme t) {
        bg.setCornerRadius(t.dpF(4f));
        bg.setColor(ck ? t.accent : 0);
        bg.setStroke(t.borderPx(1.5f), ck ? t.accent : t.fgMuted);
        tv.setText(ck ? "✓" : "");
        WorkspaceGitDiffView.styleTv(tv, t, 10.5f, true, false, t.tokens.onAccent);
    }

    static TextView addBtn(LinearLayout row, NativeTheme t, String l, String v, int msDp, Runnable cb) {
        TextView b = PageShellKit.StyledButton.makeButton(row.getContext(), t, l, v, true, cb);
        row.addView(b, lp(WC, WC, t.dp(msDp), 0, 0, 0, 0f));
        return b;
    }

    static LinearLayout strip(Context c, NativeTheme t, int ph, int pv) {
        LinearLayout l = hRow(c);
        l.setPadding(t.dp(ph), t.dp(pv), t.dp(ph), t.dp(pv));
        l.setVisibility(View.GONE);
        return l;
    }

    static void setEnabledVisual(View v, boolean en) {
        v.setEnabled(en);
        v.setAlpha(en ? 1f : 0.42f);
    }

    static LinearLayout hRow(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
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

    static ImageView iconBtn(Context c, NativeTheme t, String ic, String d, Runnable cb) {
        ImageView iv = iconView(c);
        int p = t.dp(7);
        iv.setPadding(p, p, p, p);
        iv.setContentDescription(d);
        iv.setTooltipText(d);
        iv.setFocusable(true);
        iv.setOnClickListener(v -> cb.run());
        ThemeIcons.applyTo(iv, ic, t.fgSub);
        return iv;
    }

    static TextView ellipTv(Context c, boolean end) {
        TextView v = WorkspaceGitDiffView.tv(c, true);
        v.setEllipsize(end ? TextUtils.TruncateAt.END : TextUtils.TruncateAt.MIDDLE);
        return v;
    }

    static View div(Context c, NativeTheme t) {
        View d = new View(c);
        d.setLayoutParams(new LinearLayout.LayoutParams(MP, t.borderPx(1f)));
        return d;
    }

    static LinearLayout.LayoutParams lp(int w, int h, int ms, int mt, int me, int mb, float wt) {
        LinearLayout.LayoutParams l = wt > 0f
            ? new LinearLayout.LayoutParams(w, h, wt)
            : new LinearLayout.LayoutParams(w, h);
        l.setMarginStart(ms);
        l.topMargin = mt;
        l.setMarginEnd(me);
        l.bottomMargin = mb;
        return l;
    }
}
