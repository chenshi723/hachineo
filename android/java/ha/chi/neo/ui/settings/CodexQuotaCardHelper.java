package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.CodexEffortResolver;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.model.UsageModels;
import ha.chi.neo.ui.net.SettingsProviderClient.ModelOption;
import ha.chi.neo.ui.net.SettingsProviderClient.ModelsCatalog;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.QuotaMeter;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Codnexture 账户配额条解析/渲染、退出确认弹窗与按模型推理力度筛选协作者。
 * 与 ProviderDeviceCodeCard / ProviderEngineSwitchHelper / ProviderSettingsPane 分工以严守 <= 450 行红线。
 */
public final class CodexQuotaCardHelper {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private CodexQuotaCardHelper() {}

    public record RateWindow(String label, UsageModels.QuotaWindow window) {}

    public record RateLimitsSnapshot(String planType, List<RateWindow> windows, long updatedAtMs) {
        public static final RateLimitsSnapshot EMPTY = new RateLimitsSnapshot("", List.of(), 0L);
        public boolean hasWindows() { return windows != null && !windows.isEmpty(); }
    }

    /** 从 /api/codex/login/status 或 /api/login/status JSON 提取主/副限流窗口。 */
    public static RateLimitsSnapshot parseRateLimits(String json) {
        if (json == null || json.isBlank()) return RateLimitsSnapshot.EMPTY;
        try {
            Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
            if (root.isEmpty()) return RateLimitsSnapshot.EMPTY;
            Map<String, Object> lim = MiniJson.asObj(root.get("limits"));
            if (lim.isEmpty()) lim = MiniJson.asObj(root.get("rateLimits"));
            if (lim.isEmpty()) return RateLimitsSnapshot.EMPTY;
            Map<String, Object> snap = MiniJson.asObj(lim.get("rateLimits"));
            if (snap.isEmpty()) snap = lim;
            String plan = MiniJson.str(snap, "planType", MiniJson.str(root, "plan", "")).trim();
            long updatedAt = MiniJson.numTimestampMs(lim, "updatedAt",
                MiniJson.numTimestampMs(lim, "at", MiniJson.numTimestampMs(root, "updatedAt", 0L)));
            List<RateWindow> out = new ArrayList<>(2);
            addWindow(out, MiniJson.asObj(snap.get("primary")), "primary", "5 小时");
            addWindow(out, MiniJson.asObj(snap.get("secondary")), "secondary", "每周");
            if (out.isEmpty()) {
                addWindow(out, MiniJson.asObj(lim.get("fiveHour")), "5h", "5 小时");
                addWindow(out, MiniJson.asObj(lim.get("sevenDay")), "wk", "每周");
            }
            return new RateLimitsSnapshot(plan, List.copyOf(out), updatedAt);
        } catch (RuntimeException ignored) {
            /* 限流 JSON 异常时安全回退空快照 */
            return RateLimitsSnapshot.EMPTY;
        }
    }

    private static void addWindow(List<RateWindow> out, Map<String, Object> w, String id, String defaultLabel) {
        if (w.isEmpty()) return;
        double used = extractUsedPct(w);
        if (used < 0.0) return;
        double rem = Math.max(0.0, 100.0 - used);
        long resetsAt = MiniJson.numLong(w, "resetsAt", MiniJson.numLong(w, "resets_at", 0L));
        if (resetsAt > 10_000_000_000L) resetsAt = resetsAt / 1000L;
        String dur = MiniJson.str(w, "durationLabel", "").trim();
        String lbl = formatWindowLabel(dur, defaultLabel);
        out.add(new RateWindow(lbl, new UsageModels.QuotaWindow(id, used, rem, resetsAt)));
    }

    private static double extractUsedPct(Map<String, Object> w) {
        for (String k : new String[] { "usedPercent", "used_percent", "used", "percent" }) {
            if (w.get(k) instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() >= 0.0) {
                return n.doubleValue();
            }
        }
        return -1.0;
    }

    private static String formatWindowLabel(String dur, String fallback) {
        if ("5h".equalsIgnoreCase(dur)) return "5 小时";
        if ("7d".equalsIgnoreCase(dur) || "1w".equalsIgnoreCase(dur)) return "每周";
        return dur.isEmpty() ? fallback : dur;
    }

    static void renderRateLimitsBox(Context ctx, NativeTheme t, LinearLayout box, RateLimitsSnapshot snap) {
        if (box == null || t == null) return;
        box.removeAllViews();
        if (snap == null || !snap.hasWindows()) {
            box.setVisibility(View.VISIBLE);
            box.addView(ProviderLoginCard.makeTv(
                ctx, t, 12f, false, t.fgMuted, false,
                NativeTheme.t("按 ChatGPT / Codex 账户订阅档位使用，本机 Token 统计见「用量」页")
            ));
            return;
        }
        box.setVisibility(View.VISIBLE);
        float cr = t.dpF(3f);
        for (RateWindow rw : snap.windows()) {
            UsageModels.QuotaWindow w = rw.window();
            int pct = QuotaMeter.displayPercent(w);
            LinearLayout row = ProviderLoginCard.hBox(ctx);
            TextView lTv = ProviderLoginCard.makeTv(ctx, t, 12f, false, t.fgSub, false, NativeTheme.t(rw.label()));
            lTv.setMinWidth(t.dp(52));
            row.addView(lTv, ProviderLoginCard.mlp(WC, WC, 0, 0, t.dp(8), 0));
            QuotaMeter bar = new QuotaMeter(ctx, QuotaMeter.WidthMode.MIN_VISIBLE);
            bar.bindQuota(t, w, cr, QuotaMeter.WidthMode.MIN_VISIBLE);
            row.addView(bar, new LinearLayout.LayoutParams(0, t.dp(6), 1f));
            TextView vTv = ProviderLoginCard.makeTv(
                ctx, t, 12f, false, QuotaMeter.valueTextColor(t, pct), true, NativeTheme.f("已用 {0}%", pct)
            );
            vTv.setGravity(Gravity.END);
            row.addView(vTv, ProviderLoginCard.mlp(WC, WC, t.dp(8), 0, 0, 0));
            box.addView(row, ProviderLoginCard.mlp(MP, WC, 0, t.dp(3), 0, 0));
            if (w.resetsAtSec() > 0L) {
                String rs = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, ProviderLoginCard.appLocale())
                    .format(new Date(w.resetsAtSec() * 1000L));
                box.addView(ProviderLoginCard.makeTv(
                    ctx, t, 11.5f, false, t.fgMuted, false, NativeTheme.f("{0} 重置", rs)
                ), ProviderLoginCard.mlp(MP, WC, 0, t.dp(1), 0, t.dp(2)));
            }
        }
        if (snap.updatedAtMs() > 0L) {
            long ago = Math.max(0L, Math.round((System.currentTimeMillis() - snap.updatedAtMs()) / 60_000.0));
            String ts = ago < 1L ? NativeTheme.t("额度刚刚更新") : NativeTheme.f("额度更新于 {0} 分钟前（每轮对话后刷新）", ago);
            box.addView(ProviderLoginCard.makeTv(ctx, t, 11.5f, false, t.fgMuted, false, ts),
                ProviderLoginCard.mlp(MP, WC, 0, t.dp(4), 0, 0));
        }
    }

    static FormControlsKit.GoldenDialog showLogoutConfirm(Context ctx, NativeTheme t, Runnable onConfirm) {
        FormControlsKit.GoldenDialog dlg = FormControlsKit.GoldenDialog.compact(ctx, t, NativeTheme.t("退出登录"), 420);
        TextView msg = ProviderLoginCard.makeTv(
            ctx, t, 14f, false, t.fgSub, false, NativeTheme.t("退出这台设备上的 ChatGPT / Codex 账户登录？")
        );
        msg.setLineSpacing(t.dpF(3f), 1f);
        dlg.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        dlg.addFooterButton(UiCopy.cancel(), "ghost", dlg::dismiss);
        dlg.addFooterButton(NativeTheme.t("退出登录"), "danger", () -> { dlg.dismiss(); if (onConfirm != null) onConfirm.run(); });
        dlg.show();
        return dlg;
    }

    static final String ADD_CUSTOM_PICK_VALUE = "__add_custom__";
    record PickOpt(String value, String label) {}

    static PopupWindow showPickerPopup(
        View anchor, NativeTheme theme, List<PickOpt> opts, String selected,
        Runnable onDismissBeforePick, Consumer<String> onPick, Runnable onPopupDismiss
    ) {
        if (anchor == null || !anchor.isAttachedToWindow() || opts.isEmpty()) return null;
        Context c = anchor.getContext();
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(theme.dp(6), theme.dp(6), theme.dp(6), theme.dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.panelBgColor(theme.tokens, theme.dark));
        bg.setCornerRadius(theme.dpF(12f));
        bg.setStroke(theme.borderPx(1f), theme.border);
        card.setBackground(bg);
        ScrollView sv = new ScrollView(c);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list, new ViewGroup.LayoutParams(MP, WC));
        card.addView(sv, new LinearLayout.LayoutParams(MP, WC));
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int popW = Math.min(theme.dp(290), dm.widthPixels - theme.dp(16));
        int maxH = Math.min(theme.dp(360), dm.heightPixels - theme.dp(32));
        PopupWindow pop = new PopupWindow(card, popW, WC, true);
        ThemeDialogHelper.preparePopupWindow(pop, c, null, 0f);
        String sel = selected == null ? "" : selected;
        for (PickOpt opt : opts) {
            if (opt.value() == null) {
                boolean hdr = opts.size() > 1;
                TextView tv = ProviderLoginCard.makeTv(c, theme, hdr ? 11.5f : 13f, hdr, theme.fgMuted, false, opt.label());
                tv.setPadding(theme.dp(10), theme.dp(hdr ? 6 : 9), theme.dp(10), theme.dp(hdr ? 4 : 9));
                list.addView(tv, new LinearLayout.LayoutParams(MP, WC));
                continue;
            }
            boolean on = sel.equals(opt.value());
            LinearLayout row = ProviderLoginCard.hBox(c);
            row.setClickable(true); row.setFocusable(true); row.setStateListAnimator(null);
            row.setPadding(theme.dp(10), theme.dp(9), theme.dp(10), theme.dp(9));
            TextView lbl = ProviderLoginCard.makeTv(c, theme, 13.5f, on, on ? theme.accent : theme.fg, false, opt.label());
            lbl.setSingleLine(true); lbl.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));
            if (on) {
                ImageView ck = new ImageView(c);
                ThemeIcons.applyTo(ck, "ic_check", theme.accent);
                row.addView(ck, ProviderLoginCard.mlp(theme.dp(15), theme.dp(15), theme.dp(8), 0, 0, 0));
            }
            row.setOnClickListener(v -> {
                if (onDismissBeforePick != null) onDismissBeforePick.run();
                onPick.accept(opt.value());
            });
            list.addView(row, new LinearLayout.LayoutParams(MP, WC));
        }
        card.measure(
            View.MeasureSpec.makeMeasureSpec(popW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
        int h = Math.min(maxH, card.getMeasuredHeight());
        pop.setHeight(h);
        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        int x = Math.max(theme.dp(8), Math.min(loc[0] + anchor.getWidth() - popW, dm.widthPixels - popW - theme.dp(8)));
        int y = loc[1] + anchor.getHeight() + theme.dp(2);
        if (y + h > dm.heightPixels - theme.dp(8)) y = Math.max(theme.dp(8), loc[1] - h - theme.dp(2));
        if (onPopupDismiss != null) pop.setOnDismissListener(onPopupDismiss::run);
        pop.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
        return pop;
    }

    static EditText makeRelayInput(Context ctx, String hint, boolean secret, boolean multiLine) {
        EditText et = new EditText(ctx);
        et.setIncludeFontPadding(false);
        et.setHint(hint);
        if (multiLine) {
            et.setSingleLine(false); et.setMinLines(2); et.setMaxLines(4);
            et.setGravity(Gravity.TOP | Gravity.START);
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        } else {
            et.setSingleLine(true);
            et.setInputType(secret ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI));
        }
        return et;
    }

    static void styleRelayInput(EditText et, GradientDrawable bg, NativeTheme t, boolean mono) {
        bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(8f));
        bg.setStroke(t.borderPx(1f), t.border);
        et.setBackground(bg);
        et.setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8));
        et.setTextColor(t.fg);
        et.setHintTextColor(t.fgMuted);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(13f));
        et.setTypeface(mono ? t.monoTypeface : t.uiTypeface);
        FormControlsKit.applyAccentCursor(et, t);
    }

    /** 判断该厂商在模型清单为空时是否应显示“去配置 API Key / 地址”提示。 */
    public static boolean needsEmptyModelsHint(String providerId) {
        String id = UiBlock.safe(providerId).trim();
        return "openai".equals(id) || "codex-custom".equals(id) || "codex-openai".equals(id) || id.startsWith("codex-custom-");
    }

    static String emptyModelsHintText(boolean isCodex) {
        return isCodex
            ? NativeTheme.t("该接口还没配好，到上方配置卡片填上接口地址、模型名和 API Key 即可。")
            : NativeTheme.t("OpenAI 兼容接口还没配好，到下方配置卡片填上接口地址、模型名和 API Key 即可。");
    }

    static String nativeModelDescMarkup(String defaultModel) {
        boolean cx = NativeHostBridge.isCodex();
        String dm = (defaultModel == null || defaultModel.isEmpty())
            ? (cx ? NativeTheme.t("Codex 内置默认") : NativeTheme.t("Antigravity 内置默认")) : defaultModel;
        String tpl = cx
            ? NativeTheme.t("没指定模型 → <b>由 Codex 自己决定</b>（当前默认 <code>{0}</code>）。")
            : NativeTheme.t("没指定模型 → <b>由 Antigravity 自己决定</b>（官方账户当前默认 <code>{0}</code>）。");
        return FormControlsKit.RichInlineText.substituteSafe(tpl, dm)
            + NativeTheme.t("<br>上面的清单就是账户里能用的全部型号，挑一个即锁定。");
    }

    static String emptyModelsDescMarkup() {
        return NativeHostBridge.isCodex()
            ? NativeTheme.t("该厂商由 Codex 自己决定模型，没有可切换的清单。")
            : NativeTheme.t("该厂商由 Antigravity 自己决定模型，没有可切换的清单。要指定就改 <code>ccapp-providers.json</code> 的 <code>defaultModel</code>。");
    }

    static String providerOptionLabel(ProviderEntry p, boolean en) {
        return (p.active() ? "● " : "") + p.localizedLabel(en)
            + (p.supportsLogin() || p.hasKey() ? "" : (en ? " · no key yet" : NativeTheme.t(" · 未配 Key")));
    }

    static String nativeDefaultLabel(ModelsCatalog c) {
        if (!c.defaultModel().isEmpty()) return NativeTheme.f("（默认：{0}）", c.defaultModel());
        return NativeTheme.isCodex() ? NativeTheme.t("（默认，由 Codex 决定）") : NativeTheme.t("（默认，由 Antigravity 决定）");
    }

    static String modelButtonLabel(ModelsCatalog c, String curId) {
        if (!c.current().isEmpty()) return c.current();
        if (c.nativeModels()) return nativeDefaultLabel(c);
        return !curId.isEmpty() ? curId : NativeTheme.t("（该厂商不提供模型清单）");
    }

    /** 构造切换默认模型时的设置补丁（Codex 下按目标模型支持列表自动降级不兼容的推理力度）。 */
    public static Map<String, Object> buildModelPickPatch(
        boolean isCodex, ModelsCatalog cat, String pickedModel, String curEffort, Consumer<String> onToast
    ) {
        Map<String, Object> patch = new LinkedHashMap<>();
        String picked = UiBlock.safe(pickedModel);
        patch.put("model", picked);
        String eff = UiBlock.safe(curEffort).trim();
        if (isCodex && !eff.isEmpty()) {
            String targetSlug = picked.isEmpty() && cat != null ? cat.defaultModel() : picked;
            List<String> avail = resolveSupportedEfforts(true, cat, targetSlug);
            CodexEffortResolver.WireResolution res = CodexEffortResolver.resolveWire(eff, targetSlug, avail);
            if (res.downgraded()) {
                patch.put("effort", res.effectiveWire());
                if (onToast != null) {
                    onToast.accept(NativeTheme.f("当前模型不支持 {0}，已自动调整为 {1}", res.preferredWire(), res.effectiveWire()));
                }
            }
        }
        return patch;
    }

    /** 计算设置页指定模型在当前引擎下支持的推理力度列表（优先模型自身声明，再按 CodexEffortResolver 约束）。 */
    public static List<String> resolveSupportedEfforts(boolean isCodex, ModelsCatalog cat, String modelId) {
        if (cat == null) return List.of();
        if (!isCodex) return cat.effortLevels();
        String slug = (modelId == null || modelId.isEmpty()) ? cat.effectiveCurrentId() : modelId;
        ModelOption opt = cat.findModel(slug);
        if (opt != null && !opt.effortLevels().isEmpty()) {
            return opt.effortLevels();
        }
        return CodexEffortResolver.supportedEffortsForModel(slug, cat.effortLevels());
    }
}
