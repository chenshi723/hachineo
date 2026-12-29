package ha.chi.neo.ui.composer;

import android.app.Dialog;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import ha.chi.neo.ui.model.CodexEffortResolver;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;
import org.json.JSONArray;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * E2：#model-pick 模型与思考强度选择面板（< 560dp 贴底 Bottom Sheet，>= 560dp 锚定 modelLabel 上方 420dp Popover）。
 */
final class ComposerModelSheet {
    private static final String PREFS_NAME = "composer_model_prefs";
    private static final String KEY_RECENT = "recent_models";
    private static final int MAX_RECENT = 5;

    private ComposerModelSheet() {}

    static void show(
        Context ctx, NativeTheme theme, View anchor,
        ComposerModels.SessionModelInfo curInfo, ComposerModels.QuotaBrief quota, ComposerCallbacks cb
    ) {
        if (ctx == null || theme == null) return;
        ComposerAttachMenuHelper.dismissImeAndRunWhenSettled(ctx, anchor, () -> {
            int availW = ComposerPopups.availWidthPx(ctx, anchor);
            int availH = ComposerPopups.availHeightPx(ctx, anchor);
            boolean asSheet = anchor == null || ComposerPopups.useBottomSheet(availW, theme.density);

            int popW = Math.min(theme.dp(420), availW - theme.dp(24));
            int maxH = asSheet
                ? Math.round(availH * 0.8f)
                : Math.min(Math.round(popW * 1.618f), Math.max(theme.dp(260), availH - theme.dp(72)));
            if (!asSheet && anchor != null) {
                int[] loc = new int[2];
                anchor.getLocationInWindow(loc);
                if (loc[1] > theme.dp(180)) maxH = Math.min(maxH, loc[1] - theme.dp(24));
            }
            final int capH = maxH;
            LinearLayout panel = ComposerPopups.makeCappedPanel(ctx, capH);
            panel.setBackground(asSheet ? ComposerPopups.sheetTopPanelBg(theme)
                : ComposerPopups.popoverPanelBg(theme, ComposerPopups.panelColor(theme), 16f));
            panel.setPadding(theme.dp(14), theme.dp(10), theme.dp(14), theme.dp(asSheet ? 14 : 12));
            panel.setFocusable(true);
            panel.setFocusableInTouchMode(true);
            panel.requestFocus();

            final boolean[] alive = { true };
            final Runnable[] dismissRef = new Runnable[1];

            ScrollView outerScroll = new ScrollView(ctx);
            outerScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            outerScroll.setVerticalScrollBarEnabled(false);
            LinearLayout root = ComposerModelRowFactory.vRow(ctx, LinearLayout.VERTICAL, Gravity.NO_GRAVITY);
            root.addView(ComposerModelRowFactory.buildHeader(
                ctx, theme, NativeTheme.isCodex() ? NativeTheme.t("模型与推理力度") : NativeTheme.t("模型与思考强度"), () -> dismiss(alive, dismissRef)));
            outerScroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            panel.addView(outerScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout followBox = ComposerModelRowFactory.vRow(ctx, LinearLayout.VERTICAL, Gravity.NO_GRAVITY);
            root.addView(followBox);
            root.addView(ComposerModelRowFactory.sectionLabel(ctx, theme, NativeTheme.isCodex() ? NativeTheme.t("推理力度") : NativeTheme.t("思考强度")));
            LinearLayout[] effHolder = new LinearLayout[1];
            root.addView(ComposerPopups.makeSegRow(ctx, theme, effHolder));

            TextView provLbl = ComposerModelRowFactory.sectionLabel(ctx, theme, NativeTheme.t("接口"));
            provLbl.setVisibility(View.GONE);
            root.addView(provLbl);
            LinearLayout[] provHolder = new LinearLayout[1];
            HorizontalScrollView provScroll = ComposerPopups.makeSegRow(ctx, theme, provHolder);
            provScroll.setVisibility(View.GONE);
            root.addView(provScroll);
            TextView provHint = ComposerPopups.makeUiText(
                ctx, theme, NativeTheme.t("接口设置里填的"), 11.5f, theme.tokens.fg3Decor, false);
            provHint.setPadding(theme.dp(4), theme.dp(4), theme.dp(4), 0);
            provHint.setVisibility(View.GONE);
            root.addView(provHint);

            root.addView(ComposerModelRowFactory.sectionLabel(ctx, theme, NativeTheme.t("模型")));
            EditText search = ComposerModelRowFactory.buildSearchBox(ctx, theme, root);

            final int listMaxH = ComposerModelSheetHelper.computeListMaxHeightPx(theme, availH, capH);
            LinearLayout listBox = ComposerModelRowFactory.vRow(ctx, LinearLayout.VERTICAL, Gravity.NO_GRAVITY);
            ScrollView listScroll = ComposerModelRowFactory.buildCappedListScroll(ctx, listMaxH, listBox);
            root.addView(listScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView loading = ComposerPopups.makeUiText(ctx, theme, NativeTheme.t("正在读取模型清单…"), 13f, theme.fgMuted, false);
            loading.setPadding(theme.dp(4), theme.dp(8), theme.dp(4), theme.dp(8));
            listBox.addView(loading);

            if (asSheet) {
                Dialog dlg = ComposerPopups.showBottomSheetDialog(ctx, theme, panel);
                dlg.setOnDismissListener(d -> alive[0] = false);
                dismissRef[0] = () -> { alive[0] = false; dlg.dismiss(); };
            } else {
                Drawable bg = panel.getBackground();
                PopupWindow pop = new PopupWindow(panel, popW, ViewGroup.LayoutParams.WRAP_CONTENT, true);
                pop.setInputMethodMode(PopupWindow.INPUT_METHOD_NEEDED);
                pop.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
                dismissRef[0] = () -> { alive[0] = false; pop.dismiss(); };
                ComposerPopups.showAnchoredPopup(pop, panel, ctx, theme, anchor, popW, capH, 8, bg, () -> alive[0] = false);
            }
            wireCatalog(ctx, theme, !asSheet, curInfo, cb, followBox, effHolder[0], provLbl, provScroll, provHolder[0], provHint, search, listBox, alive, dismissRef);
        });
    }

    private static void wireCatalog(
        Context ctx, NativeTheme theme, boolean wide, ComposerModels.SessionModelInfo initialInfo, ComposerCallbacks cb,
        LinearLayout followBox, LinearLayout effTrough, TextView provLbl, HorizontalScrollView provScroll,
        LinearLayout provTrough, TextView provHint, EditText search, LinearLayout listBox, boolean[] alive, Runnable[] dismissRef
    ) {
        final ComposerModels.SessionModelInfo[] liveInfo = { initialInfo };
        final ComposerModels.ModelsCatalog[] stateCat = new ComposerModels.ModelsCatalog[1];
        final String[] browseProv = { initialInfo != null ? initialInfo.provider() : "" };
        final String[] selEff = { initialInfo != null ? initialInfo.effort() : "" };
        final int[] loadSeq = { 0 };
        final boolean[] loadingProv = { true };

        Runnable[] render = new Runnable[1];
        render[0] = () -> {
            ComposerModels.ModelsCatalog cat = stateCat[0];
            if (cat == null) return;

            renderFollowBox(ctx, theme, followBox, liveInfo[0], cat, cb, alive, dismissRef);

            effTrough.removeAllViews();
            String activeSlug = !cat.current().isEmpty() ? cat.current() : cat.defaultModel();
            List<String> availEff = resolveEffortsForModel(activeSlug, cat);
            List<String> levels = new ArrayList<>();
            levels.add("");
            levels.addAll(availEff);
            for (String lv : levels) {
                TextView btn = ComposerModelRowFactory.makeSegmentBtn(
                    ctx, theme, lv.isEmpty() ? UiCopy.defaultLabel() : lv, lv.equals(selEff[0]));
                btn.setOnClickListener(v -> {
                    String effective = resolveCodexEffort(ctx, theme, lv, activeSlug, availEff);
                    selEff[0] = effective;
                    liveInfo[0] = ComposerModelSheetHelper.withEffortUpdated(liveInfo[0], cat, effective);
                    render[0].run();
                    if (cb != null) cb.onSelectSessionModel("", null, effective, false);
                });
                effTrough.addView(btn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }

            String curProv = (liveInfo[0] != null && !liveInfo[0].provider().isEmpty()) ? liveInfo[0].provider() : cat.provider();
            String globalProv = (liveInfo[0] != null && !liveInfo[0].inheritedProvider().isEmpty()) ? liveInfo[0].inheritedProvider() : cat.provider();
            List<ComposerModels.ProviderBrief> usable = new ArrayList<>();
            for (ComposerModels.ProviderBrief p : cat.providers()) {
                if ((p.usable() && !p.hidden())
                    || p.id().equals(browseProv[0]) || p.id().equals(curProv) || p.id().equals(globalProv)) {
                    usable.add(p);
                }
            }
            boolean showProv = usable.size() >= 2;
            provLbl.setVisibility(showProv ? View.VISIBLE : View.GONE);
            provScroll.setVisibility(showProv ? View.VISIBLE : View.GONE);
            provHint.setVisibility(showProv && ComposerModelSheetHelper.shouldShowProviderHint(usable, browseProv[0])
                ? View.VISIBLE : View.GONE);
            if (showProv) {
                provTrough.removeAllViews();
                for (ComposerModels.ProviderBrief p : usable) {
                    TextView pb = ComposerModelRowFactory.makeProviderSegmentBtn(
                        ctx, theme, ComposerModelSheetHelper.resolveProviderLabel(p),
                        p.id().equals(browseProv[0]), p.id().equals(curProv), p.usable());
                    pb.setOnClickListener(v -> {
                        if (p.id().equals(browseProv[0]) && (loadingProv[0] || stateCat[0] != null)) return;
                        browseProv[0] = p.id();
                        final int reqSeq = ++loadSeq[0];
                        loadingProv[0] = true;
                        stateCat[0] = null;
                        provHint.setVisibility(ComposerModelSheetHelper.shouldShowProviderHint(usable, browseProv[0])
                            ? View.VISIBLE : View.GONE);
                        listBox.removeAllViews();
                        TextView ld = ComposerPopups.makeUiText(
                            ctx, theme, NativeTheme.t("切换接口清单中…"), 13f, theme.fgMuted, false);
                        ld.setPadding(theme.dp(4), theme.dp(8), theme.dp(4), theme.dp(8));
                        listBox.addView(ld);
                        if (cb != null) {
                            cb.onLoadModelsCatalog(p.id(), next -> {
                                if (!alive[0] || reqSeq != loadSeq[0]) return;
                                loadingProv[0] = false;
                                if (next == null) {
                                    listBox.removeAllViews();
                                    listBox.addView(ComposerPopups.makeUiText(ctx, theme,
                                        NativeTheme.t("未能拉取模型清单，请检查网关连接。"), 13f, theme.errColor, false));
                                    return;
                                }
                                stateCat[0] = next;
                                render[0].run();
                            });
                        }
                    });
                    provTrough.addView(pb, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
            }

            renderModelRows(ctx, theme, wide, listBox, cat, browseProv[0], selEff[0], search.getText().toString(), alive, dismissRef, cb);
        };

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (!loadingProv[0] && stateCat[0] != null) {
                    renderModelRows(ctx, theme, wide, listBox, stateCat[0], browseProv[0], selEff[0], s.toString(), alive, dismissRef, cb);
                }
            }
        });

        final int initSeq = ++loadSeq[0];
        if (cb != null) cb.onLoadModelsCatalog("", cat -> {
            if (!alive[0] || initSeq != loadSeq[0]) return;
            loadingProv[0] = false;
            if (cat == null) {
                listBox.removeAllViews();
                listBox.addView(ComposerPopups.makeUiText(ctx, theme, NativeTheme.t("未能拉取模型清单，请检查网关连接。"), 13f, theme.errColor, false));
                return;
            }
            stateCat[0] = cat;
            if (browseProv[0].isEmpty()) browseProv[0] = cat.effectiveListProvider();
            if (selEff[0].isEmpty() && !cat.effort().isEmpty()) selEff[0] = cat.effort();
            render[0].run();
        });
    }

    private static void renderFollowBox(
        Context ctx, NativeTheme theme, LinearLayout followBox,
        ComposerModels.SessionModelInfo curInfo, ComposerModels.ModelsCatalog cat,
        ComposerCallbacks cb, boolean[] alive, Runnable[] dismissRef
    ) {
        followBox.removeAllViews();
        if (curInfo != null && curInfo.own()) {
            followBox.addView(makeResetCard(ctx, theme, curInfo, cat, () -> {
                dismiss(alive, dismissRef);
                if (cb != null) cb.onSelectSessionModel("", "", "", true);
            }));
        } else {
            followBox.addView(ComposerModelSheetHelper.makeFollowHintView(ctx, theme, curInfo, cat));
        }
    }

    private static View makeResetCard(
        Context ctx, NativeTheme theme, ComposerModels.SessionModelInfo curInfo, ComposerModels.ModelsCatalog cat, Runnable onClick
    ) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ComposerPopups.panelColor(theme));
        bg.setCornerRadius(theme.dpF(10f));
        bg.setStroke(theme.borderPx(1f), theme.tokens.border, theme.dpF(4f), theme.dpF(3f));
        return ComposerModelRowFactory.buildResetCard(
            ctx, theme, bg, NativeTheme.t("改回跟随默认"), globalDefaultSummary(curInfo, cat), onClick);
    }

    static String globalDefaultSummary(ComposerModels.SessionModelInfo curInfo, ComposerModels.ModelsCatalog cat) {
        return ComposerModelSheetHelper.globalDefaultSummary(curInfo, cat);
    }

    static String resolvePickProvider(ComposerModels.ModelsCatalog cat, String browseProv) {
        if (cat != null && !cat.listProvider().isEmpty()) return cat.listProvider();
        if (browseProv != null && !browseProv.isEmpty()) return browseProv;
        return cat != null ? cat.provider() : "";
    }

    static boolean isViewingActiveProvider(ComposerModels.ModelsCatalog cat, String browseProv) {
        if (cat == null) return false;
        String listProv = resolvePickProvider(cat, browseProv);
        String sessProv = !cat.provider().isEmpty() ? cat.provider() : listProv;
        return listProv.isEmpty() || listProv.equals(sessProv);
    }

    private static void renderModelRows(
        Context ctx, NativeTheme theme, boolean wide, LinearLayout listBox, ComposerModels.ModelsCatalog cat,
        String browseProv, String curEffort, String kwRaw, boolean[] alive, Runnable[] dismissRef, ComposerCallbacks cb
    ) {
        listBox.removeAllViews();
        String kw = kwRaw == null ? "" : kwRaw.trim().toLowerCase(Locale.ROOT);
        String snapProv = resolvePickProvider(cat, browseProv);
        boolean sameProv = isViewingActiveProvider(cat, browseProv);
        String curId = sameProv ? cat.current() : "";

        if (kw.isEmpty()) {
            if (cat.nativeModels()) {
                String defMeta = cat.defaultModel().isEmpty()
                    ? (NativeTheme.isCodex() ? NativeTheme.t("（默认，由 Codex 决定）") : NativeTheme.t("（默认，由 Antigravity 决定）"))
                    : NativeTheme.f("（默认：{0}）", cat.defaultModel());
                listBox.addView(makeModelRow(ctx, theme, wide, UiCopy.defaultLabel(), defMeta, false, curId.isEmpty() && sameProv, () -> {
                    dismiss(alive, dismissRef);
                    if (cb != null) cb.onSelectSessionModel(snapProv, "", null, false);
                }));
            }
            List<ComposerModels.ModelItem> recent = resolveRecentModels(ctx, curId, cat.models());
            if (!recent.isEmpty()) {
                listBox.addView(ComposerModelRowFactory.sectionLabel(ctx, theme, NativeTheme.t("最近用过")));
                for (ComposerModels.ModelItem m : recent) {
                    listBox.addView(makeItemRow(ctx, theme, wide, m, m.id().equals(curId),
                        () -> pickModel(ctx, theme, snapProv, m.id(), curEffort, cat, alive, dismissRef, cb)));
                }
                listBox.addView(ComposerModelRowFactory.sectionLabel(ctx, theme, NativeTheme.f("全部 {0} 个", cat.models().size())));
            }
        }

        int shown = 0;
        for (ComposerModels.ModelItem m : cat.models()) {
            if (!kw.isEmpty() && !m.id().toLowerCase(Locale.ROOT).contains(kw) && !m.name().toLowerCase(Locale.ROOT).contains(kw)) continue;
            if (++shown > 120) break;
            listBox.addView(makeItemRow(ctx, theme, wide, m, m.id().equals(curId),
                () -> pickModel(ctx, theme, snapProv, m.id(), curEffort, cat, alive, dismissRef, cb)));
        }
        if (shown == 0 && !cat.nativeModels()) {
            TextView empty = ComposerPopups.makeUiText(ctx, theme, NativeTheme.t("没有匹配的模型"), 13f, theme.fgMuted, false);
            empty.setPadding(theme.dp(4), theme.dp(10), theme.dp(4), theme.dp(10));
            listBox.addView(empty);
        }
        TextView note = ComposerPopups.makeUiText(ctx, theme,
            NativeTheme.t("只改这个会话，从下一条消息起生效；没单独选过的会话跟着设置里的默认走。"), 11f, theme.tokens.fg3Decor, false);
        note.setPadding(theme.dp(4), theme.dp(8), theme.dp(4), theme.dp(2));
        listBox.addView(note);
    }

    private static void pickModel(
        Context ctx, NativeTheme theme, String browseProv, String modelId, String curEffort,
        ComposerModels.ModelsCatalog cat, boolean[] alive, Runnable[] dismissRef, ComposerCallbacks cb
    ) {
        String nextEff = null;
        if (NativeTheme.isCodex() && curEffort != null && !curEffort.isEmpty()) {
            List<String> supported = resolveEffortsForModel(modelId, cat);
            CodexEffortResolver.WireResolution res = CodexEffortResolver.resolveWire(curEffort, modelId, supported);
            if (res.downgraded()) {
                nextEff = res.effectiveWire();
                UiToast.show(ctx, theme, NativeTheme.f("当前模型不支持 {0}，已自动调整为 {1}", res.preferredWire(), res.effectiveWire()));
            }
        }
        recordRecentId(ctx, modelId);
        dismiss(alive, dismissRef);
        if (cb != null) cb.onSelectSessionModel(browseProv, modelId, nextEff, false);
    }

    private static View makeItemRow(Context ctx, NativeTheme theme, boolean wide, ComposerModels.ModelItem m, boolean active, Runnable onClick) {
        return makeModelRow(ctx, theme, wide, m.id(), ComposerModelSheetHelper.formatItemMeta(m), m.supportsImage(), active, onClick);
    }

    private static View makeModelRow(Context ctx, NativeTheme theme, boolean wide, String title, String meta, boolean vision, boolean active, Runnable onClick) {
        return ComposerModelRowFactory.makeModelRow(ctx, theme, title, meta, vision ? "ic_tool_img" : null, active, wide, onClick);
    }

    static List<ComposerModels.ModelItem> resolveRecentModels(Context ctx, String curId, List<ComposerModels.ModelItem> models) {
        Set<String> ids = new LinkedHashSet<>();
        if (curId != null && !curId.isEmpty()) ids.add(curId);
        ids.addAll(loadRecentIds(ctx));
        List<ComposerModels.ModelItem> out = new ArrayList<>();
        for (String id : ids) {
            for (ComposerModels.ModelItem m : models) if (id.equals(m.id())) { out.add(m); break; }
            if (out.size() >= MAX_RECENT) break;
        }
        return out;
    }

    static List<String> loadRecentIds(Context ctx) {
        if (ctx == null) return List.of();
        try {
            JSONArray arr = new JSONArray(ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_RECENT, "[]"));
            List<String> out = new ArrayList<>(MAX_RECENT);
            for (int i = 0; i < arr.length() && out.size() < MAX_RECENT; i++) {
                String id = arr.optString(i, "");
                if (!id.isEmpty() && !out.contains(id)) out.add(id);
            }
            return out;
        } catch (Exception ignored) { /* 容忍损坏缓存，回退空列表 */ return List.of(); }
    }

    static void recordRecentId(Context ctx, String id) {
        if (ctx == null || id == null || id.isEmpty()) return;
        try {
            List<String> cur = loadRecentIds(ctx);
            JSONArray next = new JSONArray();
            next.put(id);
            for (String prev : cur) if (!id.equals(prev) && next.length() < MAX_RECENT) next.put(prev);
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_RECENT, next.toString()).apply();
        } catch (Exception ignored) { /* 忽略持久化失败，不影响选型 */ }
    }

    private static List<String> resolveEffortsForModel(String modelId, ComposerModels.ModelsCatalog cat) {
        if (cat == null) return List.of();
        ComposerModels.ModelItem item = cat.findModel(modelId);
        if (item != null && !item.effortLevels().isEmpty()) return item.effortLevels();
        return NativeTheme.isCodex()
            ? CodexEffortResolver.supportedEffortsForModel(modelId, cat.effortLevels())
            : cat.effortLevels();
    }

    private static String resolveCodexEffort(
        Context ctx, NativeTheme theme, String preferred, String slug, List<String> supportedLevels
    ) {
        if (!NativeTheme.isCodex() || preferred == null || preferred.isEmpty()) {
            return preferred == null ? "" : preferred;
        }
        CodexEffortResolver.WireResolution res = CodexEffortResolver.resolveWire(preferred, slug, supportedLevels);
        if (res.downgraded()) {
            UiToast.show(ctx, theme, NativeTheme.f("当前模型不支持 {0}，已自动调整为 {1}", res.preferredWire(), res.effectiveWire()));
        }
        return res.effectiveWire();
    }

    private static void dismiss(boolean[] alive, Runnable[] ref) {
        alive[0] = false;
        if (ref[0] != null) ref[0].run();
    }
}
