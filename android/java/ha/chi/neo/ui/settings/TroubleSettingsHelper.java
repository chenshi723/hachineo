package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsOpsModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 「排障」分类页辅助模块：公共常量、子区块宿主契约、弹窗文案与通用视图样式工具。 */
final class TroubleSettingsHelper {
    static final String CAT_ID = "trouble";
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    static final int MAX_POLL_FAILS = 6;
    static final int B_SHARE = 0, B_ISSUE = 1, B_RESET = 2, B_ENV = 3;
    static final int B_CHECK = 4, B_FIX = 5, B_STAT = 6, B_DOC = 7;

    interface SectionHost {
        Context viewCtx();
        Context appCtx();
        SettingsHost settingsHost();
        Handler mainHandler();
        ExecutorService io();
        ExecutorService actionIo();
        int activeVisit();
        boolean isDestroyed();
        boolean isPollLive(int visit);
        boolean isCatVisible(int visit);
        boolean isBusy(int slot);
        void toastIfVisible(int visit, String msg);
        boolean submit(ExecutorService ex, Runnable task);
        <T> void runPolled(AtomicInteger gen, Runnable task, int visit, Supplier<T> work, BiConsumer<T, Integer> onLive);
        <T> boolean runGuarded(int slot, TextView btn, ExecutorService exec, Supplier<T> work, Consumer<T> onDone);
        void showConfirmDialog(String title, String bodyText, String okLabel, String okVariant, Runnable onConfirm);
    }

    private TroubleSettingsHelper() {}

    static String shareLogsConfirmBody() {
        return NativeTheme.t("导出诊断包并调用系统分享？\n\n包含：版本与机型、工具包与自检状态、近期脱敏日志、修复账本、网络连通结果。\n不含：密钥、凭据、邮箱、消息正文与会话记录。");
    }

    static String factoryResetConfirmBody() {
        String scope = NativeTheme.isCodex()
            ? NativeTheme.t("重置范围：Codex CLI 用户级配置（config.toml、rules、技能、命令、MCP）、应用与端侧设置、shell 启动文件；应用自带文件按安装包重铺，并退出安全模式。")
            : NativeTheme.t("重置范围：Antigravity CLI 用户级配置（CLAUDE.md、rules、技能、插件、命令、子代理、钩子、settings、MCP、记忆）、应用与端侧设置、shell 启动文件；应用自带文件按安装包重铺，并退出安全模式。");
        return NativeTheme.t("重置为初始配置（网关会短暂重启并中断当前运行任务）。")
            + "\n\n" + scope
            + "\n\n" + NativeTheme.t("保留内容：原配置备份至 ~/.ccapp-reset/<时间>；会话、工作区、工具包、组件及 ssh/git 配置不受影响。");
    }

    static void populateIssueDraftDialog(
            Context ctx,
            NativeTheme theme,
            SettingsHost host,
            FormControlsKit.GoldenDialog dlg,
            SettingsOpsModels.IssueDraft draft) {
        addText(ctx, theme, dlg.body(), NativeTheme.t("将打开 GitHub 的新建 Issue 页面，下面这些会预先填好，提交前还能改："),
            13f, false, theme.fgMuted, false, 0, 10);
        if (!draft.title().isEmpty()) {
            addText(ctx, theme, dlg.body(), draft.title(), 13.5f, true, theme.fg, false, 0, 8);
        }
        GradientDrawable bg = new GradientDrawable();
        LinearLayout box = vBox(ctx);
        box.setBackground(bg);
        styleCodeBox(box, bg, theme, true);
        String preview = draft.previewDeviceSection(1500) + (draft.truncated() ? ("\n" + NativeTheme.t("…（已截断）")) : "");
        addText(ctx, theme, box, preview, 12f, false, theme.fgSub, true, 0, 0);
        dlg.body().addView(box, lp(MP, WC, 0, 0, 0, theme.dp(12)));
        TextView cancelBtn = makeBtn(ctx, theme, UiCopy.cancel(), "ghost", false, dlg::dismiss);
        TextView copyBtn = makeBtn(ctx, theme, NativeTheme.t("复制全文"), "ghost", false,
            () -> host.copyText(NativeTheme.t("到 GitHub 反馈"), draft.body()));
        TextView openBtn = makeBtn(ctx, theme, NativeTheme.t("在浏览器打开"), "primary", false, () -> {
            dlg.dismiss();
            if (!draft.url().isEmpty()) host.openExternalUrl(draft.url());
        });
        dlg.body().addView(btnBar(ctx, theme.dp(4), theme.dp(8), cancelBtn, copyBtn, openBtn));
    }

    static String formatEnvSummary(SettingsOpsModels.EnvFacts envFacts, boolean envRunning) {
        StringBuilder sb = new StringBuilder();
        if (envRunning) sb.append(NativeTheme.t("正在自检…（要一两分钟）"));
        if (envFacts.hasResult()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(NativeTheme.f("上次 {0}：通过 {1} 项，失败 {2} 项",
                formatTime(envFacts.checkedAt()), envFacts.passCount(), envFacts.failCount()));
            if (envFacts.stale()) sb.append(" · ").append(NativeTheme.t("工具包或应用更新前测的"));
        } else if (!envRunning) {
            sb.append(NativeTheme.t("还没有自检结果"));
        }
        return sb.toString();
    }

    static String formatEnvError(String error) {
        String detail = "timeout".equals(error) ? NativeTheme.t("超时了")
            : ("empty".equals(error) ? NativeTheme.t("没有输出") : error);
        return NativeTheme.f("上次没跑出结果：{0}", detail);
    }

    static boolean isEnglishLocale() {
        String lang = NativeHostBridge.lang();
        return (lang != null && !lang.isEmpty())
            ? !lang.startsWith("zh")
            : !"zh".equalsIgnoreCase(appLocale().getLanguage());
    }

    static ExecutorService daemonPool(String name, int n) {
        return Executors.newFixedThreadPool(n, r -> {
            Thread th = new Thread(r, name);
            th.setDaemon(true);
            return th;
        });
    }

    static Locale appLocale() {
        String code = NativeHostBridge.lang();
        Locale loc = (code == null || code.isEmpty()) ? null : Locale.forLanguageTag(code);
        return (loc == null || loc.getLanguage().isEmpty()) ? Locale.getDefault() : loc;
    }

    static String formatTime(long ms) {
        return ms > 0L
            ? DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, appLocale()).format(new Date(ms))
            : "—";
    }

    static String tMap(Map<String, String> map, String key, String fallback) {
        String zh = map.get(key == null ? "" : key);
        return zh != null ? NativeTheme.t(zh) : (fallback == null ? "" : fallback);
    }

    static PageShellKit.CardList makeCard(Context ctx, NativeTheme theme) {
        PageShellKit.CardList c = new PageShellKit.CardList(ctx, theme);
        c.setContentPaddingDp(14, 2);
        return c;
    }

    static FormControlsKit.SettingBlock makeBlock(Context ctx, NativeTheme theme, boolean clamp) {
        FormControlsKit.SettingBlock b = new FormControlsKit.SettingBlock(ctx, theme, "", "");
        if (clamp) b.headerRow().setClampDescription(true);
        return b;
    }

    static FormControlsKit.SettingRow makeRow(Context ctx, NativeTheme theme, View ctrl, boolean compact) {
        FormControlsKit.SettingRow r = new FormControlsKit.SettingRow(ctx, theme, "", "", ctrl);
        r.setCompactControl(compact);
        r.setClampDescription(true);
        return r;
    }

    static void mountCard(
            NativeTheme theme, LinearLayout root, PageShellKit.CardList card, FormControlsKit.SettingBlock block, int mbDp) {
        card.addRow(block);
        root.addView(card, lp(MP, WC, 0, 0, 0, theme.dp(mbDp)));
    }

    static void addBody(NativeTheme theme, FormControlsKit.SettingBlock b, View v, int w, int topDp, int botDp) {
        v.setLayoutParams(lp(w, WC, 0, theme.dp(topDp), 0, theme.dp(botDp)));
        b.addBodyView(v);
    }

    static void addTitleRow(Context ctx, NativeTheme theme, LinearLayout card, String title, boolean bold, View trailing) {
        LinearLayout top = hRow(ctx);
        TextView mTv = makeTv(ctx, theme, 13f, bold, theme.fg);
        mTv.setText(title);
        top.addView(mTv, new LinearLayout.LayoutParams(0, WC, 1f));
        if (trailing != null) top.addView(trailing, lp(WC, WC, theme.dp(8), 0, 0, 0));
        card.addView(top, new LinearLayout.LayoutParams(MP, WC));
    }

    static void setCopy(FormControlsKit.SettingRow r, String tKey, String dKey) {
        r.setTitle(NativeTheme.t(tKey));
        r.setDescription(NativeTheme.t(dKey));
    }

    static TextView makeBtn(Context ctx, NativeTheme theme, String label, String var, boolean sm, Runnable cb) {
        return PageShellKit.StyledButton.makeButton(ctx, theme, label, var, sm, cb);
    }

    static TextView makeHiddenTv(Context ctx, NativeTheme theme, float sp, boolean bold, int col) {
        TextView tv = makeTv(ctx, theme, sp, bold, col);
        tv.setVisibility(View.GONE);
        return tv;
    }

    static TextView addText(
            Context ctx, NativeTheme theme, LinearLayout box, String text,
            float sp, boolean bold, int col, boolean mono, int topDp, int botDp) {
        TextView tv = makeTv(ctx, theme, sp, bold, col);
        if (mono) tv.setTypeface(theme.monoTypeface);
        tv.setLineSpacing(theme.dpF(2f), 1f);
        tv.setText(text);
        box.addView(tv, lp(MP, WC, 0, theme.dp(topDp), 0, theme.dp(botDp)));
        return tv;
    }

    static void styleBtns(NativeTheme t, String var, TextView... btns) {
        for (TextView b : btns) PageShellKit.StyledButton.styleButton(b, t, var, true);
    }

    static LinearLayout makeItemBox(Context ctx, NativeTheme theme, boolean bad) {
        LinearLayout box = vBox(ctx);
        GradientDrawable bg = new GradientDrawable();
        SkinRules r = theme.tokens.rules;
        bg.setColor(bad ? r.errBgColor(theme.tokens, theme.dark) : theme.tokens.bg2);
        bg.setCornerRadius(theme.dpF(10f));
        bg.setStroke(theme.borderPx(1f), bad ? r.errLineColor(theme.tokens, theme.dark) : theme.border);
        box.setBackground(bg);
        box.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        return box;
    }

    static void styleCodeBox(LinearLayout box, GradientDrawable bg, NativeTheme t, boolean codeTone) {
        SkinRules r = t.tokens.rules;
        bg.setColor(codeTone ? t.codeBg : t.tokens.bg2);
        bg.setCornerRadius(t.dpF(r.codeBlockCornerDp()));
        bg.setStroke(t.borderPx(1f), codeTone ? t.codeBorder : t.border);
        box.setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8));
    }

    static LinearLayout vBox(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout hRow(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static View btnBar(Context ctx, int topPx, int gapPx, View... btns) {
        GeneralDialogsHelper.WrapRow bar = new GeneralDialogsHelper.WrapRow(ctx, gapPx, gapPx);
        bar.setClipChildren(false);
        bar.setClipToPadding(false);
        bar.setLayoutParams(lp(MP, WC, 0, topPx, 0, 0));
        for (View b : btns) bar.addView(b, new ViewGroup.LayoutParams(WC, WC));
        return bar;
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
        return GeneralDialogsHelper.llp(w, h, ms, mt, me, mb);
    }
}
