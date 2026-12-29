package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.AsyncDifferConfig;
import androidx.recyclerview.widget.AsyncListDiffer;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.ListUpdateCallback;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.SettingsProviderModels;
import ha.chi.neo.ui.model.SettingsProviderModels.ExtraModel;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.net.SettingsProviderClient;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * OpenAI 兼容端点「拉取模型」交互与多选弹窗辅助（GoldenDialog 460dp + 实时搜索 + 去重回填）。
 */
public final class ProviderFetchModelsHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int ONE_MIB = 1_048_576, ONE_KIB = 1024;

    private record PickerRow(ExtraModel model, boolean configured, boolean selected, boolean selectable) {}

    private ProviderFetchModelsHelper() {}

    static void fetchAndPick(
        Context ctx, NativeTheme theme, SettingsHost host, ProviderKeyCard.Callbacks cb, ProviderEntry p,
        EditText baseUrlEt, EditText apiKeyEt, EditText defaultModelEt, EditText contextWindowEt, EditText extraModelsEt,
        BooleanSupplier isStale, BooleanSupplier isBusy, Consumer<Boolean> setBusy, Handler mainHandler
    ) {
        if (ctx == null || theme == null || cb == null || p == null || isStale.getAsBoolean() || isBusy.getAsBoolean()) return;
        String baseUrl = txt(baseUrlEt).trim();
        String apiKey = txt(apiKeyEt).trim();
        if (baseUrl.isEmpty() || (apiKey.isEmpty() && !p.hasKey())) {
            if (host != null) host.toast(NativeTheme.t("请先填接口地址和 API Key"));
            return;
        }
        if (apiKey.isEmpty() && p.hasKey() && !baseUrl.replaceAll("/+$", "").equals(p.baseUrl().trim().replaceAll("/+$", ""))) {
            if (host != null) host.toast(NativeTheme.t("换了接口地址，请先填新 Key 或先保存"));
            return;
        }

        setBusy.accept(true);
        final int visit = cb.currentVisitToken();
        final Context appCtx = ctx.getApplicationContext();
        cb.execIo(() -> {
            SettingsProviderClient.FetchModelsResult fetched;
            try { fetched = SettingsProviderClient.fetchUpstreamModels(appCtx, p.id(), baseUrl, apiKey); }
            catch (RuntimeException e) { fetched = new SettingsProviderClient.FetchModelsResult(false, List.of(), "", e.getMessage()); }
            final SettingsProviderClient.FetchModelsResult res = fetched != null
                ? fetched : new SettingsProviderClient.FetchModelsResult(false, List.of(), "", "");
            mainHandler.post(() -> {
                setBusy.accept(false);
                if (isStale.getAsBoolean() || !cb.isPaneVisible(visit)) return;
                if (!res.ok()) {
                    String err = !res.message().isEmpty() ? res.message()
                        : (!res.error().isEmpty() && !"?".equals(res.error()) ? res.error() : NativeTheme.t("拉取失败"));
                    if (host != null) host.toast(err);
                    return;
                }
                List<ExtraModel> deduped = dedupModels(res.models());
                if (deduped.isEmpty()) {
                    if (host != null) host.toast(NativeTheme.t("接口未返回可用模型"));
                    return;
                }
                showPickerDialog(ctx, theme, host, cb, deduped, defaultModelEt, contextWindowEt, extraModelsEt, isStale);
            });
        });
    }

    private static void showPickerDialog(
        Context ctx, NativeTheme theme, SettingsHost host, ProviderKeyCard.Callbacks cb,
        List<ExtraModel> models, EditText defaultModelEt, EditText contextWindowEt, EditText extraModelsEt, BooleanSupplier isStale
    ) {
        if (isStale.getAsBoolean() || !CliVersionsDialog.canShowInContext(ctx)) return;
        Map<String, ExtraModel> byId = new LinkedHashMap<>(models.size());
        for (ExtraModel m : models) byId.put(m.id(), m);
        String initDef = txt(defaultModelEt).trim(), initCw = txt(contextWindowEt).trim();
        Set<String> configuredIds = collectConfiguredIds(initDef, txt(extraModelsEt));
        Set<String> selectedIds = new LinkedHashSet<>();
        String[] queryHolder = { "" };

        FormControlsKit.GoldenDialog dlg = new FormControlsKit.GoldenDialog(ctx, theme, NativeTheme.t("选择要添加的模型"), 460);
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(theme.dp(16), theme.dp(12), theme.dp(16), theme.dp(10));

        FormControlsKit.SearchBox searchBox = new FormControlsKit.SearchBox(ctx, theme, NativeTheme.t("搜索模型名"));
        searchBox.setHeightDp(38);
        searchBox.editText().setHintTextColor(theme.fgMuted);
        root.addView(searchBox, ProviderLoginCard.mlp(MP, theme.dp(38), 0, 0, 0, theme.dp(8)));

        TextView subTv = ProviderLoginCard.makeTv(ctx, theme, 12.5f, false, theme.fgMuted, false, "");
        root.addView(subTv, ProviderLoginCard.mlp(MP, WC, 0, 0, 0, theme.dp(8)));

        FrameLayout listWrap = new FrameLayout(ctx);
        listWrap.setMinimumHeight(theme.dp(240));
        RecyclerView listView = new RecyclerView(ctx);
        listView.setLayoutManager(new LinearLayoutManager(ctx));
        listView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        listView.setItemAnimator(null);
        listWrap.addView(listView, new FrameLayout.LayoutParams(MP, MP));

        TextView emptyTv = ProviderLoginCard.makeTv(ctx, theme, 13.5f, false, theme.fgMuted, false, NativeTheme.t("没有匹配的模型"));
        emptyTv.setGravity(Gravity.CENTER);
        emptyTv.setPadding(theme.dp(16), theme.dp(28), theme.dp(16), theme.dp(28));
        emptyTv.setVisibility(View.GONE);
        listWrap.addView(emptyTv, new FrameLayout.LayoutParams(MP, WC, Gravity.CENTER));
        root.addView(listWrap, new LinearLayout.LayoutParams(MP, 0, 1f));

        dlg.setBodyView(root);
        dlg.addFooterButton(UiCopy.cancel(), "ghost", () -> CliVersionsDialog.safeDismiss(dlg));
        final TextView[] addBtnHolder = new TextView[1];
        final Runnable[] refreshHolder = new Runnable[1];

        ModelPickerAdapter adapter = new ModelPickerAdapter(theme, row -> {
            if (row == null || !row.selectable()) return;
            String id = row.model().id();
            if (!selectedIds.remove(id)) selectedIds.add(id);
            if (refreshHolder[0] != null) refreshHolder[0].run();
        });
        listView.setAdapter(adapter);

        refreshHolder[0] = () -> {
            List<PickerRow> rows = new ArrayList<>();
            boolean hasVisibleCtxWin = contextWindowEt != null && contextWindowEt.getVisibility() == View.VISIBLE;
            for (ExtraModel m : models) {
                if (!matchesQuery(m.id(), queryHolder[0])) continue;
                String id = m.id();
                boolean cfg = configuredIds.contains(id);
                boolean canPick = !cfg || canBackfillDefaultWindow(m, initDef, initCw, hasVisibleCtxWin);
                rows.add(new PickerRow(m, cfg, selectedIds.contains(id), canPick));
            }
            adapter.submitList(rows);
            boolean empty = rows.isEmpty();
            emptyTv.setVisibility(empty ? View.VISIBLE : View.GONE);
            listView.setVisibility(empty ? View.GONE : View.VISIBLE);
            subTv.setText(NativeTheme.f("共 {0} 个模型，已选 {1} 个", models.size(), selectedIds.size()));
            if (addBtnHolder[0] != null) {
                boolean hasSel = !selectedIds.isEmpty();
                addBtnHolder[0].setEnabled(hasSel);
                addBtnHolder[0].setAlpha(hasSel ? 1f : 0.45f);
            }
        };

        addBtnHolder[0] = dlg.addFooterButton(NativeTheme.t("加入选中"), "primary", () -> {
            if (selectedIds.isEmpty()) return;
            if (isStale.getAsBoolean()) { CliVersionsDialog.safeDismiss(dlg); return; }
            List<ExtraModel> picked = new ArrayList<>(selectedIds.size());
            for (String id : selectedIds) {
                ExtraModel m = byId.get(id);
                if (m != null) picked.add(m);
            }
            String curDef = txt(defaultModelEt), curCw = txt(contextWindowEt), curExtra = txt(extraModelsEt);
            int added = countNewModels(curDef, curExtra, picked);
            String[] merged = mergePickedModels(curDef, curCw, curExtra, picked);
            boolean hasVisibleCtxWin = contextWindowEt != null && contextWindowEt.getVisibility() == View.VISIBLE;
            boolean cwChanged = hasVisibleCtxWin && !merged[2].isEmpty() && !merged[2].equals(curCw.trim());
            if (defaultModelEt != null && !merged[0].equals(curDef)) defaultModelEt.setText(merged[0]);
            if (extraModelsEt != null && !merged[1].equals(curExtra)) extraModelsEt.setText(merged[1]);
            if (cwChanged) contextWindowEt.setText(merged[2]);
            CliVersionsDialog.safeDismiss(dlg);
            if (host != null) {
                if (added > 0) host.toast(NativeTheme.f("已填入 {0} 个模型，点「保存」后生效", added));
                else if (cwChanged) host.toast(NativeTheme.t("已回填上下文窗口，点「保存」后生效"));
            }
        });

        searchBox.setOnTextChanged(q -> { queryHolder[0] = q == null ? "" : q; refreshHolder[0].run(); });

        refreshHolder[0].run();
        cb.trackDialog(dlg);
        CliVersionsDialog.safeShow(dlg);
    }

    /** 将勾选模型合并到表单的默认模型与更多模型文本（纯逻辑，直接可单测）。 */
    public static String[] mergePickedModels(String currentDefault, String currentExtra, List<ExtraModel> picked) {
        String[] full = mergePickedModels(currentDefault, "", currentExtra, picked);
        return new String[] { full[0], full[1] };
    }

    /** 将勾选模型合并到 [newDefault, newExtra, newContextWindow]；默认模型为空或命中已填默认模型且窗口为空时同步回填有效窗口。 */
    public static String[] mergePickedModels(
        String currentDefault, String currentContextWindow, String currentExtra, List<ExtraModel> picked
    ) {
        String def = currentDefault == null ? "" : currentDefault.trim();
        String ctxWin = currentContextWindow == null ? "" : currentContextWindow.trim();
        List<String> lines = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (!def.isEmpty()) seen.add(def);
        if (currentExtra != null && !currentExtra.isEmpty()) {
            for (String raw : currentExtra.split("\n", -1)) {
                String ln = raw.trim();
                if (ln.isEmpty()) continue;
                lines.add(ln);
                String mid = firstToken(ln);
                if (!mid.isEmpty()) seen.add(mid);
            }
        }
        if (picked != null) {
            for (ExtraModel m : picked) {
                if (m == null || m.id().isEmpty()) continue;
                if (!seen.add(m.id())) {
                    if (m.id().equals(def) && ctxWin.isEmpty() && isValidContextWindow(m.contextWindow())) ctxWin = formatWindowSpec(m.contextWindow());
                    continue;
                }
                if (def.isEmpty()) {
                    def = m.id();
                    if (ctxWin.isEmpty() && isValidContextWindow(m.contextWindow())) ctxWin = formatWindowSpec(m.contextWindow());
                } else {
                    lines.add(formatExtraModelLine(m));
                }
            }
        }
        return new String[] { def, String.join("\n", lines), ctxWin };
    }

    static boolean isValidContextWindow(int cw) { return cw >= SettingsProviderModels.CTX_WINDOW_MIN && cw <= SettingsProviderModels.CTX_WINDOW_MAX; }

    public static boolean canBackfillDefaultWindow(ExtraModel m, String curDef, String curCw, boolean hasCtxWinField) {
        String def = curDef == null ? "" : curDef.trim(), cw = curCw == null ? "" : curCw.trim();
        return hasCtxWinField && m != null && cw.isEmpty() && !def.isEmpty() && m.id().equals(def) && isValidContextWindow(m.contextWindow());
    }

    static int countNewModels(String currentDefault, String currentExtra, List<ExtraModel> picked) {
        if (picked == null || picked.isEmpty()) return 0;
        Set<String> existing = collectConfiguredIds(currentDefault, currentExtra);
        int count = 0;
        for (ExtraModel m : picked) if (m != null && !m.id().isEmpty() && existing.add(m.id())) count++;
        return count;
    }

    static Set<String> collectConfiguredIds(String currentDefault, String currentExtra) {
        Set<String> out = new LinkedHashSet<>();
        String def = currentDefault == null ? "" : currentDefault.trim();
        if (!def.isEmpty()) out.add(def);
        if (currentExtra != null && !currentExtra.isEmpty()) {
            for (String raw : currentExtra.split("\n", -1)) {
                String ln = raw.trim();
                if (ln.isEmpty()) continue;
                String mid = firstToken(ln);
                if (!mid.isEmpty()) out.add(mid);
            }
        }
        return out;
    }

    static String formatExtraModelLine(ExtraModel m) {
        return isValidContextWindow(m.contextWindow()) ? (m.id() + " " + formatWindowSpec(m.contextWindow())) : m.id();
    }

    static String formatWindowSpec(int cw) {
        if (cw % ONE_MIB == 0) return (cw / ONE_MIB) + "m";
        if (cw % ONE_KIB == 0) return (cw / ONE_KIB) + "k";
        return String.valueOf(cw);
    }

    static String formatWindowBadge(int cw) {
        if (cw < SettingsProviderModels.CTX_WINDOW_MIN) return "";
        if (cw % ONE_MIB == 0) return (cw / ONE_MIB) + "m";
        if (cw % ONE_KIB == 0) return (cw / ONE_KIB) + "k";
        if (cw >= 1_000_000 && cw % 1_000_000 == 0) return (cw / 1_000_000) + "m";
        if (cw >= 1_000 && cw % 1_000 == 0) return (cw / 1_000) + "k";
        return String.valueOf(cw);
    }

    private static List<ExtraModel> dedupModels(List<ExtraModel> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        Map<String, ExtraModel> seen = new LinkedHashMap<>(raw.size());
        for (ExtraModel m : raw) {
            if (m == null || m.id().isEmpty()) continue;
            ExtraModel prev = seen.get(m.id());
            if (prev == null || (prev.contextWindow() <= 0 && m.contextWindow() > 0)) seen.put(m.id(), m);
        }
        return new ArrayList<>(seen.values());
    }

    private static boolean matchesQuery(String modelId, String rawQuery) {
        String q = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return true;
        String hay = modelId.toLowerCase(Locale.ROOT);
        for (String tok : q.split("\\s+")) {
            if (!tok.isEmpty() && !hay.contains(tok)) return false;
        }
        return true;
    }

    private static String firstToken(String trimmedLine) {
        for (int i = 0; i < trimmedLine.length(); i++) {
            if (Character.isWhitespace(trimmedLine.charAt(i))) return trimmedLine.substring(0, i);
        }
        return trimmedLine;
    }

    private static String txt(EditText et) { return et == null || et.getText() == null ? "" : et.getText().toString(); }

    private static final class ModelPickerAdapter extends RecyclerView.Adapter<ModelRowVH> {
        private static final DiffUtil.ItemCallback<PickerRow> DIFF = new DiffUtil.ItemCallback<>() {
            @Override public boolean areItemsTheSame(@NonNull PickerRow a, @NonNull PickerRow b) { return a.model().id().equals(b.model().id()); }
            @Override public boolean areContentsTheSame(@NonNull PickerRow a, @NonNull PickerRow b) { return a.equals(b); }
        };
        private final NativeTheme theme;
        private final Consumer<PickerRow> onClick;
        private final AsyncListDiffer<PickerRow> differ;

        ModelPickerAdapter(NativeTheme theme, Consumer<PickerRow> onClick) {
            this.theme = theme;
            this.onClick = onClick;
            ListUpdateCallback cb = new ListUpdateCallback() {
                @Override public void onInserted(int p, int c) { notifyItemRangeInserted(p, c); }
                @Override public void onRemoved(int p, int c) { notifyItemRangeRemoved(p, c); }
                @Override public void onMoved(int f, int t) { notifyItemMoved(f, t); }
                @Override public void onChanged(int p, int c, Object pl) { notifyItemRangeChanged(p, c, pl); }
            };
            this.differ = new AsyncListDiffer<>(cb, new AsyncDifferConfig.Builder<>(DIFF).build());
        }

        void submitList(List<PickerRow> rows) { differ.submitList(rows == null || rows.isEmpty() ? null : rows); }
        @Override public int getItemCount() { return differ.getCurrentList().size(); }
        @NonNull @Override public ModelRowVH onCreateViewHolder(@NonNull ViewGroup parent, int vt) { return new ModelRowVH(parent.getContext(), theme, onClick); }
        @Override public void onBindViewHolder(@NonNull ModelRowVH holder, int pos) { holder.bind(differ.getCurrentList().get(pos), theme); }
    }

    private static final class ModelRowVH extends RecyclerView.ViewHolder {
        private final GradientDrawable rowBg = new GradientDrawable(), checkBg = new GradientDrawable();
        private final Typeface monoBold;
        private final FrameLayout checkBox;
        private final ImageView checkIv;
        private final TextView idTv;
        private final PageShellKit.StatusPill winPill, cfgPill;
        private PickerRow bound;

        ModelRowVH(Context ctx, NativeTheme t, Consumer<PickerRow> onClick) {
            super(new LinearLayout(ctx));
            this.monoBold = Typeface.create(t.monoTypeface, Typeface.BOLD);
            LinearLayout row = (LinearLayout) itemView;
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBaselineAligned(false);
            row.setClickable(true);
            row.setFocusable(true);
            row.setStateListAnimator(null);
            row.setBackground(rowBg);
            row.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
            RecyclerView.LayoutParams rlp = new RecyclerView.LayoutParams(MP, WC);
            rlp.bottomMargin = t.dp(6);
            row.setLayoutParams(rlp);
            row.setOnClickListener(v -> { if (bound != null && bound.selectable() && onClick != null) onClick.accept(bound); });

            checkBox = new FrameLayout(ctx);
            checkBox.setBackground(checkBg);
            checkIv = new ImageView(ctx);
            checkIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            checkBox.addView(checkIv, new FrameLayout.LayoutParams(t.dp(13), t.dp(13), Gravity.CENTER));
            row.addView(checkBox, ProviderLoginCard.mlp(t.dp(20), t.dp(20), 0, 0, t.dp(10), 0));

            idTv = new TextView(ctx);
            idTv.setIncludeFontPadding(false);
            idTv.setMaxLines(2);
            idTv.setEllipsize(TextUtils.TruncateAt.END);
            idTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(13.5f));
            idTv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
            row.addView(idTv, new LinearLayout.LayoutParams(0, WC, 1f));

            winPill = new PageShellKit.StatusPill(ctx, t, "neutral", "", false);
            row.addView(winPill, ProviderLoginCard.mlp(WC, WC, t.dp(8), 0, 0, 0));

            cfgPill = new PageShellKit.StatusPill(ctx, t, "ok", NativeTheme.t("已配置"), false);
            row.addView(cfgPill, ProviderLoginCard.mlp(WC, WC, t.dp(6), 0, 0, 0));
        }

        void bind(PickerRow r, NativeTheme t) {
            bound = r;
            boolean sel = r.selected(), cfg = r.configured(), locked = !r.selectable();
            SkinRules rules = t.tokens.rules;
            rowBg.setColor(sel ? ThemeTokens.withAlpha(t.accent, t.dark ? 0x24 : 0x14) : SkinPageMetrics.panelBgColor(t.tokens, t.dark));
            rowBg.setCornerRadius(t.dpF(10f));
            int sw = t.borderPx(sel ? 1.5f : (rules.isSoftTonal() ? 0f : 1f));
            rowBg.setStroke(sw, sw > 0 ? (sel ? t.accent : t.border) : 0);
            itemView.setClickable(!locked);
            itemView.setAlpha(locked ? 0.72f : 1f);

            checkBg.setCornerRadius(t.dpF(6f));
            if (sel) {
                checkBg.setColor(t.accent);
                checkBg.setStroke(0, 0);
                ThemeIcons.applyTo(checkIv, "ic_check", t.tokens.onAccent);
                checkIv.setVisibility(View.VISIBLE);
            } else if (locked) {
                checkBg.setColor(t.tokens.bg3);
                checkBg.setStroke(t.borderPx(1f), t.border);
                ThemeIcons.applyTo(checkIv, "ic_check", t.fgMuted);
                checkIv.setVisibility(View.VISIBLE);
            } else {
                checkBg.setColor(0);
                checkBg.setStroke(t.borderPx(1.5f), t.border);
                checkIv.setVisibility(View.GONE);
            }

            idTv.setText(r.model().id());
            idTv.setTypeface(sel ? monoBold : t.monoTypeface);
            idTv.setTextColor(sel ? t.accent : (locked ? t.fgMuted : t.fg));

            String winTag = formatWindowBadge(r.model().contextWindow());
            if (!winTag.isEmpty()) {
                winPill.setStatus("neutral", winTag);
                winPill.setVisibility(View.VISIBLE);
            } else {
                winPill.setVisibility(View.GONE);
            }
            cfgPill.setVisibility(cfg ? View.VISIBLE : View.GONE);
        }
    }
}
