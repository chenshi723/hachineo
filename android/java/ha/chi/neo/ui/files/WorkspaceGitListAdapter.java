package ha.chi.neo.ui.files;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;
import ha.chi.neo.ui.model.WorkspaceGitModels;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.widgets.PageShellKit;

/** WorkspaceGitPanel 的改动/历史/分支统一虚拟化列表适配器。 */
final class WorkspaceGitListAdapter extends ListAdapter<WorkspaceGitListAdapter.ListRow, WorkspaceGitListAdapter.VH> {
    static final int ROW_CHANGE = 0;
    static final int ROW_LOG = 1;
    static final int ROW_BRANCH = 2;
    static final int ROW_SECTION = 3;
    static final int ROW_MORE = 4;

    record ListRow(int kind, String key, WorkspaceGitModels.FileChange change, boolean checked,
                   WorkspaceGitModels.LogEntry log, WorkspaceGitModels.Branch branch, String label) {}

    interface RowCallbacks {
        void onToggleCheck(String path);
        void onOpenChangeDiff(String path);
        void onDiscardChange(WorkspaceGitModels.FileChange change);
        void onOpenCommit(String hash);
        void onSwitchBranch(WorkspaceGitModels.Branch branch);
        void onLoadMoreHistory();
    }

    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private static final DiffUtil.ItemCallback<ListRow> DIFF = new DiffUtil.ItemCallback<>() {
        @Override
        public boolean areItemsTheSame(@NonNull ListRow a, @NonNull ListRow b) {
            return a.kind() == b.kind() && a.key().equals(b.key());
        }

        @Override
        public boolean areContentsTheSame(@NonNull ListRow a, @NonNull ListRow b) {
            return a.equals(b);
        }
    };

    private final RowCallbacks callbacks;
    NativeTheme theme;

    WorkspaceGitListAdapter(NativeTheme theme, RowCallbacks callbacks) {
        super(DIFF);
        this.theme = theme;
        this.callbacks = callbacks;
    }

    static ListRow secRow(String k, String zh) {
        return new ListRow(ROW_SECTION, k, null, false, null, null, NativeTheme.t(zh));
    }

    @Override
    public int getItemViewType(int pos) {
        return getItem(pos).kind();
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int type) {
        return new VH(parent.getContext());
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int pos) {
        h.bind(getItem(pos), theme);
    }

    final class VH extends RecyclerView.ViewHolder {
        final LinearLayout row;
        final LinearLayout textCol;
        final TextView box;
        final TextView badge;
        final TextView mainTv;
        final TextView subTv;
        final TextView actBtn;
        final GradientDrawable boxBg = new GradientDrawable();
        final GradientDrawable cardBg = new GradientDrawable();
        ListRow bound;

        VH(Context c) {
            super(WorkspaceGitPanelViews.hRow(c));
            row = (LinearLayout) itemView;
            row.setLayoutParams(new RecyclerView.LayoutParams(MP, WC));
            box = WorkspaceGitDiffView.tv(c, true);
            box.setGravity(Gravity.CENTER);
            box.setBackground(boxBg);
            badge = WorkspaceGitDiffView.tv(c, true);
            badge.setGravity(Gravity.CENTER);
            textCol = WorkspaceGitPanelViews.vCol(c);
            mainTv = WorkspaceGitDiffView.tv(c, false);
            subTv = WorkspaceGitPanelViews.ellipTv(c, true);
            textCol.addView(mainTv, WorkspaceGitPanelViews.mw());
            textCol.addView(subTv, WorkspaceGitPanelViews.mw());
            actBtn = PageShellKit.StyledButton.makeButton(c, theme, "", "ghost", true, this::onActionClick);
            row.addView(box, WorkspaceGitPanelViews.ww());
            row.addView(badge, WorkspaceGitPanelViews.ww());
            row.addView(textCol, new LinearLayout.LayoutParams(0, WC, 1f));
            row.addView(actBtn, WorkspaceGitPanelViews.ww());
            box.setOnClickListener(v -> {
                if (bound != null && bound.kind() == ROW_CHANGE) {
                    callbacks.onToggleCheck(bound.change().path());
                }
            });
            row.setOnClickListener(v -> onRowClick());
        }

        private void onActionClick() {
            if (bound == null) return;
            if (bound.kind() == ROW_CHANGE) callbacks.onDiscardChange(bound.change());
            else if (bound.kind() == ROW_BRANCH) callbacks.onSwitchBranch(bound.branch());
            else if (bound.kind() == ROW_MORE) callbacks.onLoadMoreHistory();
        }

        private void onRowClick() {
            if (bound == null) return;
            if (bound.kind() == ROW_CHANGE) callbacks.onOpenChangeDiff(bound.change().path());
            else if (bound.kind() == ROW_LOG) callbacks.onOpenCommit(bound.log().hash());
            else if (bound.kind() == ROW_BRANCH) callbacks.onSwitchBranch(bound.branch());
        }

        void bind(ListRow r, NativeTheme t) {
            bound = r;
            int k = r.kind();
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) row.getLayoutParams();
            box.setVisibility(View.GONE);
            badge.setVisibility(View.GONE);
            subTv.setVisibility(View.GONE);
            actBtn.setVisibility(View.GONE);
            textCol.setVisibility(View.VISIBLE);
            if (k == ROW_SECTION || k == ROW_MORE) {
                bindSectionOrMore(r, k, mlp, t);
                return;
            }
            row.setClickable(true);
            row.setGravity(Gravity.CENTER_VERTICAL);
            mlp.topMargin = 0;
            mlp.bottomMargin = t.dp(5);
            SkinRules sr = t.tokens.rules;
            int sw = t.borderPx(SkinPageMetrics.cardStrokeDp(sr));
            cardBg.setColor(SkinPageMetrics.panelBgColor(t.tokens, t.dark));
            cardBg.setCornerRadius(t.dpF(9f));
            cardBg.setStroke(sw, sw > 0 ? SkinPageMetrics.cardStrokeColor(t.tokens) : 0);
            row.setBackground(cardBg);
            row.setPadding(t.dp(9), t.dp(8), t.dp(9), t.dp(8));
            mainTv.setSingleLine(true);
            mainTv.setEllipsize(k == ROW_CHANGE ? TextUtils.TruncateAt.MIDDLE : TextUtils.TruncateAt.END);
            if (k == ROW_CHANGE) bindChange(r, t);
            else if (k == ROW_LOG) bindLog(r.log(), t);
            else bindBranch(r.branch(), t);
        }

        private void bindSectionOrMore(ListRow r, int k, ViewGroup.MarginLayoutParams mlp, NativeTheme t) {
            row.setBackground(null);
            row.setClickable(false);
            row.setGravity(k == ROW_MORE ? Gravity.CENTER : Gravity.START);
            mlp.topMargin = t.dp(k == ROW_MORE ? 6 : 8);
            mlp.bottomMargin = t.dp(k == ROW_MORE ? 8 : 3);
            row.setPadding(t.dp(2), 0, t.dp(2), 0);
            if (k == ROW_SECTION) {
                mainTv.setSingleLine(false);
                mainTv.setEllipsize(null);
                WorkspaceGitDiffView.styleTv(mainTv, t, 11.5f, true, false, t.fgMuted);
                mainTv.setText(r.label());
            } else {
                textCol.setVisibility(View.GONE);
                actBtn.setVisibility(View.VISIBLE);
                actBtn.setText(r.label());
                PageShellKit.StyledButton.styleButton(actBtn, t, "ghost", true);
                WorkspaceGitPanelViews.ms(actBtn, 0);
            }
        }

        private void bindChange(ListRow r, NativeTheme t) {
            WorkspaceGitModels.FileChange f = r.change();
            box.setVisibility(View.VISIBLE);
            WorkspaceGitPanelViews.styleCheck(box, boxBg, r.checked(), t);
            box.getLayoutParams().width = t.dp(18);
            box.getLayoutParams().height = t.dp(18);
            badge.setVisibility(View.VISIBLE);
            WorkspaceGitDiffView.styleTv(badge, t, 12f, true, true, WorkspaceGitDiffView.statusColor(t, f.status()));
            badge.setText(f.status());
            badge.setMinWidth(t.dp(18));
            WorkspaceGitPanelViews.ms(badge, t.dp(7));
            WorkspaceGitDiffView.styleTv(mainTv, t, 12.5f, false, true, t.fg);
            mainTv.setText(f.displayPath());
            WorkspaceGitPanelViews.ms(textCol, t.dp(4));
            actBtn.setVisibility(View.VISIBLE);
            actBtn.setText(NativeTheme.t("撤销"));
            PageShellKit.StyledButton.styleButton(actBtn, t, "ghost", true);
            WorkspaceGitPanelViews.ms(actBtn, t.dp(6));
        }

        private void bindLog(WorkspaceGitModels.LogEntry e, NativeTheme t) {
            String refs = e.refs().isEmpty()
                ? ""
                : ("[" + String.join(", ", e.refs()).replace("HEAD -> ", "") + "] ");
            WorkspaceGitPanelViews.ms(textCol, 0);
            WorkspaceGitDiffView.styleTv(mainTv, t, 13f, false, false, t.fg);
            mainTv.setText(refs + e.subject());
            subTv.setVisibility(View.VISIBLE);
            WorkspaceGitDiffView.styleTv(subTv, t, 11f, false, true, t.fgMuted);
            subTv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
            ((ViewGroup.MarginLayoutParams) subTv.getLayoutParams()).topMargin = t.dp(3);
            String w = !e.relDate().isEmpty() ? e.relDate() : formatRelTime(e.timestampMs());
            subTv.setText(e.shortHash() + " · " + e.author() + (w.isEmpty() ? "" : " · " + w));
        }

        private void bindBranch(WorkspaceGitModels.Branch b, NativeTheme t) {
            badge.setVisibility(View.VISIBLE);
            WorkspaceGitDiffView.styleTv(badge, t, 13f, true, false, t.accent);
            badge.setText(b.current() ? "✓" : "");
            badge.setMinWidth(t.dp(18));
            WorkspaceGitPanelViews.ms(badge, 0);
            WorkspaceGitPanelViews.ms(textCol, t.dp(4));
            WorkspaceGitDiffView.styleTv(mainTv, t, 13f, b.current(), true, b.current() ? t.accent : t.fg);
            mainTv.setText(b.name());
            String meta = (b.upstream()
                + (b.ahead() > 0 ? " ↑" + b.ahead() : "")
                + (b.behind() > 0 ? " ↓" + b.behind() : "")).trim();
            WorkspaceGitDiffView.styleTv(subTv, t, 11f, false, true, t.fgMuted);
            subTv.setText(meta);
            subTv.setVisibility(meta.isEmpty() ? View.GONE : View.VISIBLE);
            actBtn.setVisibility(b.current() ? View.GONE : View.VISIBLE);
            if (!b.current()) {
                actBtn.setText(NativeTheme.t(b.remote() ? "检出" : "切换"));
                PageShellKit.StyledButton.styleButton(actBtn, t, "ghost", true);
                WorkspaceGitPanelViews.ms(actBtn, t.dp(6));
            }
        }
    }

    static String formatRelTime(long tsMs) {
        if (tsMs <= 0L) return "";
        long s = Math.max(0L, (System.currentTimeMillis() - tsMs) / 1000L);
        if (s < 60L) return s + "s";
        if (s < 3600L) return (s / 60L) + "m";
        if (s < 86400L) return (s / 3600L) + "h";
        return (s / 86400L) + "d";
    }
}
