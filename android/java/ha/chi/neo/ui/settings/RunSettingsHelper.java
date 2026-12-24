package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.widgets.FlowRow;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 「后台与并行」分类页辅助模块：厂商防冻结引导卡片、文案格式化与通用控件样式。 */
final class RunSettingsHelper {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private static final Map<String, String> BG_GUIDE_KEYS = Map.of(
        "nubia", "红魔 / 努比亚：应用信息 → 应用的电池用量 → 电池优化 → <b>后台运行：允许</b>（<b>自启动</b>也选允许，开机激活 Shizuku、更新后自动恢复都靠它）",
        "zte", "中兴：应用信息 → 应用的电池用量 → 电池优化 → <b>后台运行：允许</b>，<b>自启动：允许</b>",
        "xiaomi", "小米 / 红米：应用信息 → <b>省电策略：无限制</b>，<b>自启动</b>打开（常见路径，可能因系统版本不同）",
        "oppo", "OPPO / 一加 / 真我：应用信息 → 耗电管理 → <b>允许后台行为</b>、<b>允许自启动</b>（常见路径）",
        "vivo", "vivo / iQOO：设置 → 电池 → 后台耗电管理 → HachiNeo <b>允许后台高耗电</b>；i管家里允许<b>自启动</b>（常见路径）",
        "huawei", "华为 / 荣耀：设置 → 应用启动管理 → HachiNeo 关闭「自动管理」，手动允许<b>自启动</b>和<b>后台活动</b>（常见路径）");

    private RunSettingsHelper() {}

    static final class BgFreezeCard {
        private final PageShellKit.CardList bgCard;
        private final FormControlsKit.SettingBlock bgBlock;
        private final PageShellKit.BannerView bgBanner;
        private final TextView bgGuideView, bgOpenBtn, bgAckBtn;
        private NativeTheme theme;

        BgFreezeCard(Context ctx, NativeTheme theme, Runnable onOpenSettings, Runnable onAckFreeze) {
            this.theme = theme;
            bgCard = new PageShellKit.CardList(ctx, theme);
            bgCard.setContentPaddingDp(14, 2);
            bgCard.setVisibility(View.GONE);
            bgBlock = new FormControlsKit.SettingBlock(ctx, theme, "", "");
            bgBanner = new PageShellKit.BannerView(ctx, theme, "warn", "");
            bgBlock.addBodyView(bgBanner);
            bgGuideView = makeTv(ctx, theme, 12.5f, false, theme.fgSub);
            bgGuideView.setLineSpacing(theme.dpF(2f), 1f);
            bgBlock.addBodyView(withMargins(bgGuideView, 0, theme.dp(8), 0, 0));
            bgOpenBtn = smBtn(ctx, theme, "primary", onOpenSettings);
            bgAckBtn = smBtn(ctx, theme, "ghost", onAckFreeze);
            bgBlock.addBodyView(btnBar(ctx, theme.dp(10), theme.dp(8), bgOpenBtn, bgAckBtn));
            bgCard.addRow(bgBlock);
        }

        PageShellKit.CardList view() { return bgCard; }
        void setAckEnabled(boolean enabled) { bgAckBtn.setEnabled(enabled); }

        void refreshTexts() {
            bgBlock.headerRow().setTitle(NativeTheme.t("后台运行"));
            bgOpenBtn.setText(NativeTheme.t("去系统设置"));
            bgAckBtn.setText(NativeTheme.t("已设置好，清除提示"));
        }

        void applyTheme(NativeTheme next, SettingsDeviceModels.BgFreezeGuide frozenGuide) {
            theme = next;
            bgCard.applyTheme(next);
            bgBlock.applyTheme(next);
            bgBanner.applyTheme(next);
            styleTv(bgGuideView, next, 12.5f, false, next.fgSub);
            PageShellKit.StyledButton.styleButton(bgOpenBtn, next, "primary", true);
            PageShellKit.StyledButton.styleButton(bgAckBtn, next, "ghost", true);
            if (frozenGuide.isFrozen()) {
                bgGuideView.setText(FormControlsKit.RichInlineText.parse(next, vendorGuideMarkup(resolveVendorKey(frozenGuide))));
            }
        }

        void render(SettingsDeviceModels.BgFreezeGuide frozenGuide) {
            boolean show = frozenGuide != null && frozenGuide.isFrozen();
            bgCard.setVisibility(show ? View.VISIBLE : View.GONE);
            if (!show) return;
            bgBanner.setBanner("warn", formatFrozenBanner(frozenGuide));
            bgGuideView.setText(FormControlsKit.RichInlineText.parse(theme, vendorGuideMarkup(resolveVendorKey(frozenGuide))));
        }
    }

    static String formatFrozenBanner(SettingsDeviceModels.BgFreezeGuide frozenGuide) {
        String at = frozenGuide.atMs() > 0L
            ? DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, appLocale()).format(new Date(frozenGuide.atMs()))
            : "";
        return NativeTheme.f("检测到 HachiNeo 在后台被系统冻结过 {0} 次（最近一次约 {1} 秒，{2}）。",
                frozenGuide.count(), frozenGuide.durationSec(), at).replace("HachiNeo", NativeTheme.appLabel())
            + NativeTheme.t("冻结期间网关和正在跑的任务全部停住，回到前台才继续。前台服务挡不住这类厂商冻结器。");
    }

    static String formatMemStatus(SettingsDeviceModels.MemStatus st) {
        List<SettingsDeviceModels.MemAppEntry> stop = st.stoppableApps();
        List<String> names = new ArrayList<>(Math.min(8, stop.size()));
        for (int i = 0; i < Math.min(8, stop.size()); i++) names.add(stop.get(i).pkg());
        return NativeTheme.f("可用 {0} / 共 {1}。可停的后台应用 {2} 个，约占 {3}：{4}",
            SettingsDeviceModels.formatGb(st.availableBytes()), SettingsDeviceModels.formatGb(st.totalBytes()),
            stop.size(), SettingsDeviceModels.formatGb(st.stoppablePssBytes()),
            String.join(NativeTheme.t("、"), names) + (stop.size() > 8 ? " …" : ""));
    }

    static String formatMemClear(SettingsDeviceModels.MemClearResult r) {
        String okMsg = !r.stopped().isEmpty()
            ? NativeTheme.f("✓ 停了 {0} 个，可用内存 {1} → {2}", r.stopped().size(),
                SettingsDeviceModels.formatGb(r.availableBefore()), SettingsDeviceModels.formatGb(r.availableAfter()))
            : (r.failed().isEmpty() ? NativeTheme.t("没有可停的后台应用") : "");
        String failMsg = r.failed().isEmpty() ? "" : NativeTheme.f("{0} 个没停下：{1}", r.failed().size(), firstEight(r.failed()));
        return !okMsg.isEmpty() && !failMsg.isEmpty() ? okMsg + "；" + failMsg : (!okMsg.isEmpty() ? okMsg : failMsg);
    }

    static SettingsDeviceModels.ExecModeStatus mergeExecStatus(
            SettingsDeviceModels.ExecModeStatus prev, SettingsDeviceModels.ExecModeStatus next) {
        return new SettingsDeviceModels.ExecModeStatus(
            next.pref(), prev.active(), prev.must(), prev.targetSdk(), prev.ldso(),
            prev.pid() > 0L ? prev.pid() : next.pid(), true, prev.modes(), next.restarting(), next.note());
    }

    static int resultColor(NativeTheme t, String kind) {
        return "ok".equals(kind) ? t.okColor : ("err".equals(kind) ? t.errColor : t.fgMuted);
    }

    static TextView smBtn(Context ctx, NativeTheme theme, String var, Runnable cb) {
        return PageShellKit.StyledButton.makeButton(ctx, theme, "", var, true, cb);
    }

    static ExecutorService daemonIo(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread th = new Thread(r, name);
            th.setDaemon(true);
            return th;
        });
    }

    static void styleInputBg(NativeTheme theme, GradientDrawable bg, boolean focused) {
        SkinRules r = theme.tokens.rules;
        bg.setColor(SkinPageMetrics.inputBgColor(theme.tokens, theme.dark));
        bg.setCornerRadius(theme.dpF(r.isSoftTonal() ? 12f : 9f));
        int sw = theme.borderPx(focused ? 1.5f : (r.isSoftTonal() ? 0f : 1f));
        bg.setStroke(sw, sw > 0 ? (focused ? theme.accent : theme.border) : 0);
    }

    static void styleEditText(EditText et, NativeTheme t, GradientDrawable bg, boolean focused) {
        styleInputBg(t, bg, focused);
        et.setPadding(t.dp(10), t.dp(7), t.dp(10), t.dp(7));
        et.setTextColor(t.fg);
        et.setHintTextColor(t.fgMuted);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(13.5f));
        et.setTypeface(t.uiTypeface);
        FormControlsKit.applyAccentCursor(et, t);
    }

    static Locale appLocale() {
        String code = NativeHostBridge.lang();
        Locale loc = (code == null || code.isEmpty()) ? null : Locale.forLanguageTag(code);
        return (loc == null || loc.getLanguage().isEmpty()) ? Locale.getDefault() : loc;
    }

    static String resolveVendorKey(SettingsDeviceModels.BgFreezeGuide fz) {
        if (fz != null && fz.vendorKey() != null && !"default".equals(fz.vendorKey())) return fz.vendorKey();
        String k = SettingsDeviceModels.detectVendorKey(Build.MANUFACTURER);
        return !"default".equals(k) ? k : SettingsDeviceModels.detectVendorKey(Build.BRAND);
    }

    static String vendorGuideMarkup(String vk) {
        String k = BG_GUIDE_KEYS.get(vk);
        String out = k != null ? NativeTheme.t(k)
            : (("samsung".equals(vk) || "meizu".equals(vk)) && NativeHostBridge.lang() != null && NativeHostBridge.lang().startsWith("zh")
                ? SettingsDeviceModels.bgFreezeGuideText(vk)
                : NativeTheme.t("在系统设置里给 HachiNeo 允许后台运行、关闭电池优化、允许自启动（各家叫法不同）。"));
        return out.replace("HachiNeo", NativeTheme.appLabel());
    }

    static CharSequence memDescriptionSpanned(NativeTheme t) {
        return FormControlsKit.RichInlineText.parse(t, NativeTheme.t("允许停止非白名单后台应用（需 Shizuku）") + "<br>"
            + NativeTheme.t("运行重负载命令（<code>cc-mem run -- 命令</code>）前清理后台应用；保留前台、分屏、常驻通知应用（代理/音乐）、桌面、输入法、无障碍、VPN、Shizuku 与白名单。"));
    }

    static String firstEight(List<String> list) {
        return String.join(NativeTheme.t("、"), list.subList(0, Math.min(8, list.size()))) + (list.size() > 8 ? " …" : "");
    }

    static LinearLayout hRow(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static View btnBar(Context ctx, int topPx, int gapPx, View... btns) {
        FlowRow bar = new FlowRow(ctx, gapPx, gapPx);
        bar.setPadding(0, topPx, 0, 0);
        bar.setLayoutParams(new LinearLayout.LayoutParams(MP, WC));
        for (View b : btns) bar.addView(b, new ViewGroup.LayoutParams(WC, WC));
        return bar;
    }

    static View withMargins(View v, int l, int t, int r, int b) {
        v.setLayoutParams(lp(MP, WC, l, t, r, b));
        return v;
    }

    static TextView makeTv(Context ctx, NativeTheme t, float sp, boolean bold, int col) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        styleTv(tv, t, sp, bold, col);
        return tv;
    }

    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        tv.setTextColor(col);
    }

    static LinearLayout.LayoutParams lp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMarginStart(ms);
        p.topMargin = mt;
        p.setMarginEnd(me);
        p.bottomMargin = mb;
        return p;
    }
}
