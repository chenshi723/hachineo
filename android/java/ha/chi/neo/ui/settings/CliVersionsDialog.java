package ha.chi.neo.ui.settings;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.AsyncDifferConfig;
import androidx.recyclerview.widget.AsyncListDiffer;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.ListUpdateCallback;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FlowRow;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Antigravity CLI (agy) 可搜索版本选单弹窗（RecyclerView + AsyncListDiffer，已知问题二次确认）。 */
public final class CliVersionsDialog {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Context ctx, appCtx;
    private final NativeTheme theme;
    private final String currentVer, pinnedVer;
    private final Consumer<String> onVersionSelected;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> { Thread th = new Thread(r, "hachineo-cli-versions"); th.setDaemon(true); return th; });
    private final AtomicInteger loadGen = new AtomicInteger(0);
    private final FormControlsKit.GoldenDialog dialog;
    private final TextView refreshBtn, stateView, retryBtn;
    private final LinearLayout stateBox;
    private final RecyclerView listView;
    private final VersionAdapter adapter;
    private SettingsOpsModels.CliVersionsCatalog catalog = SettingsOpsModels.CliVersionsCatalog.EMPTY;
    private String query = "", lastError = "";
    private boolean loading;
    private volatile boolean dismissed;
    private Runnable onDismissCallback;
    private FormControlsKit.GoldenDialog confirmDialog;

    public CliVersionsDialog(Context ctx, NativeTheme theme, String currentVer, String pinnedVer, Consumer<String> onVersionSelected) {
        this.ctx = ctx; Context app = ctx.getApplicationContext(); this.appCtx = app != null ? app : ctx;
        this.theme = theme; this.currentVer = currentVer == null ? "" : currentVer.trim();
        this.pinnedVer = pinnedVer == null ? "" : pinnedVer.trim(); this.onVersionSelected = onVersionSelected;

        dialog = new FormControlsKit.GoldenDialog(ctx, theme, NativeTheme.isCodex() ? NativeTheme.t("Codex CLI 版本") : NativeTheme.t("Antigravity CLI (agy) 版本"), SkinPageMetrics.SHEET_MAX_W_DP);
        LinearLayout root = new LinearLayout(ctx); root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(12));

        LinearLayout topBar = new LinearLayout(ctx); topBar.setOrientation(LinearLayout.HORIZONTAL); topBar.setGravity(Gravity.CENTER_VERTICAL);
        FormControlsKit.SearchBox searchBox = new FormControlsKit.SearchBox(ctx, theme, NativeTheme.t("搜索版本号"));
        searchBox.setHeightDp(38); searchBox.editText().setHintTextColor(theme.fgMuted);
        searchBox.setOnTextChanged(q -> { query = q == null ? "" : q; applyFilter(); });
        topBar.addView(searchBox, new LinearLayout.LayoutParams(0, theme.dp(38), 1f));
        refreshBtn = PageShellKit.StyledButton.makeButton(ctx, theme, UiCopy.refresh(), "ghost", true, () -> loadVersions(true));
        topBar.addView(refreshBtn, lp(WC, WC, theme.dp(8), 0, 0, 0));
        root.addView(topBar, lp(MP, WC, 0, 0, 0, theme.dp(10)));

        FrameLayout listWrap = new FrameLayout(ctx); listWrap.setMinimumHeight(theme.dp(240));
        listView = new RecyclerView(ctx); listView.setLayoutManager(new LinearLayoutManager(ctx));
        listView.setOverScrollMode(View.OVER_SCROLL_NEVER); listView.setItemAnimator(null);
        adapter = new VersionAdapter(theme, this::onItemClicked); listView.setAdapter(adapter);
        listWrap.addView(listView, new FrameLayout.LayoutParams(MP, MP));

        stateBox = new LinearLayout(ctx); stateBox.setOrientation(LinearLayout.VERTICAL); stateBox.setGravity(Gravity.CENTER);
        stateBox.setPadding(theme.dp(16), theme.dp(28), theme.dp(16), theme.dp(28));
        stateView = makeTv(ctx, theme, 13.5f, false, theme.fgMuted); stateView.setGravity(Gravity.CENTER);
        stateBox.addView(stateView, new LinearLayout.LayoutParams(WC, WC));
        retryBtn = PageShellKit.StyledButton.makeButton(ctx, theme, UiCopy.retry(), "ghost", true, () -> loadVersions(true));
        retryBtn.setVisibility(View.GONE); stateBox.addView(retryBtn, lp(WC, WC, 0, theme.dp(10), 0, 0));
        listWrap.addView(stateBox, new FrameLayout.LayoutParams(MP, WC, Gravity.CENTER));
        root.addView(listWrap, new LinearLayout.LayoutParams(MP, 0, 1f));

        addNote(root, ctx, theme, NativeTheme.t("登录、会话和设置不受影响；版本越旧，越可能缺新功能。"), 10);
        addNote(root, ctx, theme, NativeTheme.t("「已验证」：维护者在真机上跑过这一版（下载、调用工具、接着上次的会话）。标了「有已知问题」的版本，自动更新不会装。"), 4);
        dialog.setBodyView(root);
        dialog.addFooterButton(UiCopy.close(), "ghost", this::dismiss);
        dialog.setOnDismiss(() -> { dismissConfirmDialog(); cleanup(); Runnable cb = onDismissCallback; if (cb != null) cb.run(); });
    }

    public void setOnDismiss(Runnable cb) { onDismissCallback = cb; }
    public boolean isShowing() { return !dismissed && dialog.isShowing(); }
    public void show() { if (!dismissed && canShowInContext(ctx)) { if (safeShow(dialog)) loadVersions(false); else cleanup(); } }
    public boolean onBackPressed() {
        if (confirmDialog != null && confirmDialog.isShowing()) { dismissConfirmDialog(); return true; }
        if (isShowing()) { dismiss(); return true; }
        return false;
    }
    public void dismiss() { dismissConfirmDialog(); safeDismiss(dialog); cleanup(); }

    private void cleanup() { if (!dismissed) { dismissed = true; loadGen.incrementAndGet(); mainHandler.removeCallbacksAndMessages(null); io.shutdownNow(); } }
    private void dismissConfirmDialog() { FormControlsKit.GoldenDialog d = confirmDialog; confirmDialog = null; safeDismiss(d); }

    private void loadVersions(boolean refresh) {
        if (dismissed) return;
        int myGen = loadGen.incrementAndGet();
        loading = true; lastError = ""; refreshBtn.setEnabled(false); refreshBtn.setAlpha(0.55f);
        if (catalog.items().isEmpty()) showState(UiCopy.reading(), false);
        try {
            io.execute(() -> {
                SettingsOpsClient.CliVersionsResult res = SettingsOpsClient.fetchCliVersions(appCtx, NativeHostBridge.lang(), refresh);
                mainHandler.post(() -> {
                    if (dismissed || myGen != loadGen.get()) return;
                    loading = false; refreshBtn.setEnabled(true); refreshBtn.setAlpha(1f);
                    if (res.ok() && res.catalog() != null) { catalog = res.catalog().withSelection(currentVer, pinnedVer); lastError = ""; }
                    else {
                        String msg = res.catalog() != null && !res.catalog().message().isEmpty() ? res.catalog().message() : res.error();
                        lastError = (msg == null || msg.isEmpty()) ? NativeTheme.t("取不到版本列表") : msg;
                    }
                    applyFilter();
                });
            });
        } catch (RejectedExecutionException ignored) { /* 弹窗关闭过程中忽略异步版本列表加载 */ }
    }

    private void applyFilter() {
        List<SettingsOpsModels.CliVersionItem> filtered = SettingsOpsModels.filterCliVersions(catalog.items(), query);
        adapter.submitList(filtered);
        if (!filtered.isEmpty()) { listView.setVisibility(View.VISIBLE); stateBox.setVisibility(View.GONE); return; }
        if (loading) showState(UiCopy.reading(), false);
        else if (!catalog.items().isEmpty()) showState(NativeTheme.t("没有匹配的版本"), false);
        else showState(lastError.isEmpty() ? NativeTheme.t("取不到版本列表") : lastError, true);
    }

    private void showState(String msg, boolean showRetry) {
        listView.setVisibility(View.GONE); stateBox.setVisibility(View.VISIBLE);
        stateView.setText(msg == null ? "" : msg); retryBtn.setVisibility(showRetry ? View.VISIBLE : View.GONE);
    }

    private void onItemClicked(SettingsOpsModels.CliVersionItem item) {
        if (dismissed || item == null || item.version().isEmpty()) return;
        if (item.hasKnownIssue()) { showBadVersionConfirm(item); return; }
        dismiss(); if (onVersionSelected != null) onVersionSelected.accept(item.version());
    }

    private void showBadVersionConfirm(SettingsOpsModels.CliVersionItem item) {
        if (dismissed || !canShowInContext(ctx)) return;
        dismissConfirmDialog();
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(ctx, theme, item.version(), 420);
        confirmDialog = dlg;
        TextView msg = makeTv(ctx, theme, 14f, false, theme.fgSub); msg.setLineSpacing(theme.dpF(3f), 1f);
        msg.setText(NativeTheme.f("{0} 有已知问题：{1}\n\n仍然换到这一版？", item.version(), item.knownIssue()));
        dlg.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(UiCopy.cancel(), "ghost", () -> safeDismiss(dlg));
        dlg.addFooterButton(NativeTheme.t("切换"), "danger", () -> {
            safeDismiss(dlg); dismiss(); if (onVersionSelected != null) onVersionSelected.accept(item.version());
        });
        dlg.setOnDismiss(() -> { if (confirmDialog == dlg) confirmDialog = null; });
        if (!safeShow(dlg) && confirmDialog == dlg) confirmDialog = null;
    }

    private static final class VersionAdapter extends RecyclerView.Adapter<VersionVH> {
        private static final DiffUtil.ItemCallback<SettingsOpsModels.CliVersionItem> DIFF = new DiffUtil.ItemCallback<>() {
            @Override public boolean areItemsTheSame(@NonNull SettingsOpsModels.CliVersionItem a, @NonNull SettingsOpsModels.CliVersionItem b) { return a.version().equals(b.version()); }
            @Override public boolean areContentsTheSame(@NonNull SettingsOpsModels.CliVersionItem a, @NonNull SettingsOpsModels.CliVersionItem b) { return a.equals(b); }
        };
        private final NativeTheme theme;
        private final Consumer<SettingsOpsModels.CliVersionItem> onClick;
        private final AsyncListDiffer<SettingsOpsModels.CliVersionItem> differ;

        VersionAdapter(NativeTheme theme, Consumer<SettingsOpsModels.CliVersionItem> onClick) {
            this.theme = theme; this.onClick = onClick;
            ListUpdateCallback cb = new ListUpdateCallback() {
                @Override public void onInserted(int p, int c) { notifyItemRangeInserted(p, c); }
                @Override public void onRemoved(int p, int c) { notifyItemRangeRemoved(p, c); }
                @Override public void onMoved(int f, int t) { notifyItemMoved(f, t); }
                @Override public void onChanged(int p, int c, Object pl) { notifyItemRangeChanged(p, c, pl); }
            };
            this.differ = new AsyncListDiffer<>(cb, new AsyncDifferConfig.Builder<>(DIFF).build());
        }
        void submitList(List<SettingsOpsModels.CliVersionItem> items) { differ.submitList(items == null || items.isEmpty() ? null : items); }
        @Override public int getItemCount() { return differ.getCurrentList().size(); }
        @NonNull @Override public VersionVH onCreateViewHolder(@NonNull ViewGroup parent, int vt) { return new VersionVH(parent.getContext(), theme, onClick); }
        @Override public void onBindViewHolder(@NonNull VersionVH holder, int pos) { holder.bind(differ.getCurrentList().get(pos), theme); }
    }

    private static final class VersionVH extends RecyclerView.ViewHolder {
        private final GradientDrawable bg = new GradientDrawable();
        private final TextView verTv, dateTv, verInfoTv, issueTv, notesTv;
        private final FlowRow badgeBar;
        private final PageShellKit.StatusPill curPill, pinPill, stablePill, latestPill, okPill, sdkPill, badPill;
        private SettingsOpsModels.CliVersionItem bound;

        VersionVH(Context ctx, NativeTheme t, Consumer<SettingsOpsModels.CliVersionItem> onClick) {
            super(new LinearLayout(ctx));
            LinearLayout card = (LinearLayout) itemView;
            card.setOrientation(LinearLayout.VERTICAL); card.setClickable(true); card.setFocusable(true);
            card.setBackground(bg); card.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
            RecyclerView.LayoutParams rlp = new RecyclerView.LayoutParams(MP, WC); rlp.bottomMargin = t.dp(8); card.setLayoutParams(rlp);
            card.setOnClickListener(v -> { if (bound != null && onClick != null) onClick.accept(bound); });

            LinearLayout head = new LinearLayout(ctx); head.setOrientation(LinearLayout.HORIZONTAL); head.setGravity(Gravity.CENTER_VERTICAL);
            verTv = makeTv(ctx, t, 14.5f, true, t.fg); verTv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
            verTv.setSingleLine(true); verTv.setEllipsize(TextUtils.TruncateAt.END); head.addView(verTv, new LinearLayout.LayoutParams(0, WC, 1f));
            dateTv = makeTv(ctx, t, 11.5f, false, t.fgMuted); dateTv.setSingleLine(true); head.addView(dateTv, lp(WC, WC, t.dp(8), 0, 0, 0));
            card.addView(head, new LinearLayout.LayoutParams(MP, WC));

            badgeBar = new FlowRow(ctx, t.dp(6), t.dp(5));
            curPill = new PageShellKit.StatusPill(ctx, t, "acc", NativeTheme.t("当前装的"), false);
            pinPill = new PageShellKit.StatusPill(ctx, t, "acc", NativeTheme.t("已固定"), false);
            stablePill = new PageShellKit.StatusPill(ctx, t, "neutral", "stable", false);
            latestPill = new PageShellKit.StatusPill(ctx, t, "neutral", "latest", false);
            okPill = new PageShellKit.StatusPill(ctx, t, "ok", NativeTheme.t("已验证"), true);
            sdkPill = new PageShellKit.StatusPill(ctx, t, "neutral", "", false);
            badPill = new PageShellKit.StatusPill(ctx, t, "err", NativeTheme.t("有已知问题"), true);
            for (View p : new View[] { curPill, pinPill, stablePill, latestPill, okPill, sdkPill, badPill }) badgeBar.addView(p, new ViewGroup.LayoutParams(WC, WC));
            card.addView(badgeBar, lp(MP, WC, 0, t.dp(6), 0, 0));

            verInfoTv = makeTv(ctx, t, 12f, false, t.fgMuted); verInfoTv.setLineSpacing(t.dpF(2f), 1f); card.addView(verInfoTv, lp(MP, WC, 0, t.dp(5), 0, 0));
            issueTv = makeTv(ctx, t, 12f, false, t.errColor); issueTv.setLineSpacing(t.dpF(2f), 1f); card.addView(issueTv, lp(MP, WC, 0, t.dp(4), 0, 0));
            notesTv = makeTv(ctx, t, 12f, false, t.fgSub); notesTv.setLineSpacing(t.dpF(2f), 1f); card.addView(notesTv, lp(MP, WC, 0, t.dp(4), 0, 0));
        }

        void bind(SettingsOpsModels.CliVersionItem it, NativeTheme t) {
            bound = it; SkinRules r = t.tokens.rules; boolean sel = it.current() || it.pinned();
            bg.setColor(sel ? ThemeTokens.withAlpha(t.accent, t.dark ? 0x24 : 0x14) : SkinPageMetrics.panelBgColor(t.tokens, t.dark));
            bg.setCornerRadius(t.dpF(10f));
            int sw = t.borderPx(sel ? 1.5f : (r.isSoftTonal() ? 0f : 1f));
            bg.setStroke(sw, sw > 0 ? (sel ? t.accent : t.border) : 0);

            verTv.setText(it.version()); setOpt(dateTv, it.date());
            curPill.setVisibility(it.current() ? View.VISIBLE : View.GONE); pinPill.setVisibility(it.pinned() ? View.VISIBLE : View.GONE);
            stablePill.setVisibility(it.stable() ? View.VISIBLE : View.GONE); latestPill.setVisibility(it.latest() ? View.VISIBLE : View.GONE);
            okPill.setVisibility(it.verified() ? View.VISIBLE : View.GONE); badPill.setVisibility(it.hasKnownIssue() ? View.VISIBLE : View.GONE);
            boolean showSdk = it.targetSdk() > 0; sdkPill.setVisibility(showSdk ? View.VISIBLE : View.GONE);
            if (showSdk) sdkPill.setStatus("neutral", "targetSdk " + it.targetSdk());
            badgeBar.setVisibility((it.current() || it.pinned() || it.stable() || it.latest() || it.verified() || showSdk || it.hasKnownIssue()) ? View.VISIBLE : View.GONE);

            setOpt(verInfoTv, buildVerifiedSummary(it.verifiedBy()));
            if (it.hasKnownIssue()) {
                String line = NativeTheme.f("有已知问题：{0}", it.knownIssue()) + (it.fixedIn().isEmpty() ? "" : " · " + NativeTheme.f("{0} 已修", it.fixedIn()));
                setOpt(issueTv, line);
            } else issueTv.setVisibility(View.GONE);
            setOpt(notesTv, it.notes());
        }

        private static String buildVerifiedSummary(List<SettingsOpsModels.VerifiedRecord> recs) {
            if (recs == null || recs.isEmpty()) return "";
            SettingsOpsModels.VerifiedRecord r = recs.get(0); StringBuilder sb = new StringBuilder();
            if (!r.device().isEmpty()) sb.append(r.device());
            if (!r.android().isEmpty()) { if (sb.length() > 0) sb.append(" · "); sb.append("Android ").append(r.android()); }
            if (r.targetSdk() > 0) { if (sb.length() > 0) sb.append(" · "); sb.append("targetSdk ").append(r.targetSdk()); }
            if (recs.size() > 1 && sb.length() > 0) sb.append(' ').append(NativeTheme.f("等 {0} 台", recs.size()));
            return sb.toString();
        }
        private static void setOpt(TextView tv, String s) { boolean show = s != null && !s.isEmpty(); tv.setText(show ? s : ""); tv.setVisibility(show ? View.VISIBLE : View.GONE); }
    }

    private static void addNote(LinearLayout parent, Context ctx, NativeTheme t, String text, int topDp) {
        TextView tv = makeTv(ctx, t, 11.5f, false, t.fgMuted); tv.setLineSpacing(t.dpF(2f), 1f); tv.setText(text);
        parent.addView(tv, lp(MP, WC, 0, t.dp(topDp), 0, 0));
    }
    static boolean canShowInContext(Context c) {
        while (c instanceof ContextWrapper cw && !(c instanceof Activity)) c = cw.getBaseContext();
        return !(c instanceof Activity act) ? c != null : (!act.isFinishing() && !act.isDestroyed());
    }
    static boolean safeShow(FormControlsKit.GoldenDialog dlg) {
        if (dlg == null) return false;
        try { dlg.show(); return dlg.isShowing(); } catch (IllegalArgumentException | WindowManager.BadTokenException ignored) { /* 宿主窗口已销毁时安全忽略 */ return false; }
    }
    static void safeDismiss(FormControlsKit.GoldenDialog dlg) {
        if (dlg == null) return;
        try { if (dlg.isShowing()) dlg.dismiss(); } catch (IllegalArgumentException ignored) { /* 窗口已脱离视图树时安全忽略 */ }
    }
    static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col) {
        TextView tv = new TextView(ctx); tv.setIncludeFontPadding(false); styleTv(tv, t, sp, bold, col); return tv;
    }
    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp)); tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface); tv.setTextColor(col);
    }
    static LinearLayout.LayoutParams lp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h); p.setMarginStart(ms); p.topMargin = mt; p.setMarginEnd(me); p.bottomMargin = mb; return p;
    }
}
