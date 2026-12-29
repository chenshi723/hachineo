package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ExtCoreModels;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 扩展页共用布局容器、控件工厂、筛选条与文案辅助（从 ExtPageView 拆分，保持单文件 <= 450 行）。 */
final class ExtPageHelper {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private ExtPageHelper() {}

    static String normalizeAnchor(String raw) {
        if (raw == null || raw.isBlank()) return "";
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "mod", "modules", "devkit" -> "mod";
            case "comp", "components" -> "comp";
            case "gh", "github" -> "gh";
            case "plugin", "plugins" -> "plugin";
            case "ucmd", "cmd", "cmds", "commands" -> "ucmd";
            case "skill", "skills" -> "skill";
            case "mcp" -> "mcp";
            case "tool", "tools", "perm" -> "tool";
            case "agent", "agents", "subagent", "subagents" -> "agent";
            default -> "";
        };
    }

    static List<PageShellKit.FilterChipStrip.ChipSpec> buildPluginFilterSpecs(List<ExtCoreModels.PluginItem> plugins) {
        int on = 0;
        int off = 0;
        Map<String, Integer> mkts = new LinkedHashMap<>();
        for (ExtCoreModels.PluginItem p : plugins) {
            if (p.enabled()) on++;
            else off++;
            if (!p.marketplace().isEmpty()) {
                mkts.put(p.marketplace(), mkts.getOrDefault(p.marketplace(), 0) + 1);
            }
        }
        List<PageShellKit.FilterChipStrip.ChipSpec> specs = new ArrayList<>();
        specs.add(new PageShellKit.FilterChipStrip.ChipSpec("", NativeTheme.t("全部"), plugins.size()));
        if (on > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("on", NativeTheme.t("已启用"), on));
        if (off > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("off", NativeTheme.t("已停用"), off));
        for (Map.Entry<String, Integer> e : mkts.entrySet()) {
            specs.add(new PageShellKit.FilterChipStrip.ChipSpec("m:" + e.getKey(), e.getKey(), e.getValue()));
        }
        return specs;
    }

    static List<PageShellKit.FilterChipStrip.ChipSpec> buildSkillFilterSpecs(List<ExtCoreModels.SkillItem> skills) {
        int off = 0, comp = 0, plugin = 0, user = 0;
        for (ExtCoreModels.SkillItem s : skills) {
            String tg = s.categoryTag();
            if ("official".equals(tg)) off++;
            else if ("comp".equals(tg)) comp++;
            else if ("plugin".equals(tg)) plugin++;
            else user++;
        }
        List<PageShellKit.FilterChipStrip.ChipSpec> specs = new ArrayList<>();
        specs.add(new PageShellKit.FilterChipStrip.ChipSpec("", NativeTheme.t("全部"), skills.size()));
        if (off > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("official", NativeTheme.t("官方"), off));
        if (plugin > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("plugin", NativeTheme.t("插件自带"), plugin));
        if (comp > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("comp", NativeTheme.t("组件自带"), comp));
        if (user > 0) specs.add(new PageShellKit.FilterChipStrip.ChipSpec("user", NativeTheme.t("自己装的"), user));
        return specs;
    }

    static View makeSwatch(Context ctx, NativeTheme t, int color, String label) {
        LinearLayout r = hBox(ctx);
        r.setGravity(Gravity.CENTER_VERTICAL);
        View sw = new View(ctx);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(t.dpF(3f));
        sw.setBackground(gd);
        r.addView(sw, llp(t.dp(9), t.dp(9), 0, 0, t.dp(6), 0));
        TextView v = tv(ctx, t, 12f, false, t.fgSub, label);
        v.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        r.addView(v);
        return r;
    }

    static View makeErrRow(Context ctx, NativeTheme t, String msg, Runnable retry) {
        LinearLayout err = vBox(ctx);
        err.setPadding(0, t.dp(10), 0, t.dp(10));
        addLine(err, t, 12.5f, t.errColor, msg, 0);
        WrapRow acts = new WrapRow(ctx, t.dp(6), t.dp(6));
        addActBtn(acts, ctx, t, UiCopy.retry(), "ghost", true, retry);
        err.addView(acts, llp(MP, WC, 0, t.dp(6), 0, 0));
        return err;
    }

    static void addNoticeRow(PageShellKit.CardList list, Context ctx, NativeTheme t, String msg) {
        TextView v = tv(ctx, t, 12.5f, false, t.tokens.fg3Decor, msg);
        v.setPadding(0, t.dp(10), 0, t.dp(10));
        list.addRow(v);
    }

    static String applyFilterChips(
        PageShellKit.FilterChipStrip strip,
        List<PageShellKit.FilterChipStrip.ChipSpec> specs,
        List<PageShellKit.FilterChipStrip.ChipSpec> prev,
        String cur
    ) {
        String next = "";
        for (PageShellKit.FilterChipStrip.ChipSpec s : specs) {
            if (s.id().equals(cur)) {
                next = cur;
                break;
            }
        }
        if (specs.size() <= 2 && next.isEmpty()) {
            strip.setVisibility(View.GONE);
            return "";
        }
        strip.setVisibility(View.VISIBLE);
        if (!specs.equals(prev)) strip.setChips(specs);
        if (!next.equals(strip.getActiveId())) strip.setActive(next);
        return next;
    }

    static String skillModeLabel(String mode) {
        return switch (mode == null ? "on" : mode) {
            case "name-only" -> NativeTheme.t("只露名字");
            case "user-invocable-only" -> NativeTheme.t("只能你调用");
            case "off" -> NativeTheme.t("关");
            default -> NativeTheme.t("开");
        };
    }

    static String offTip() {
        return NativeTheme.isCodex()
            ? NativeTheme.t("停用后不会在工具快照里推荐它（自带 MCP 与技能会同步停用），命令文件还在，随时可以启用。")
            : NativeTheme.t("停用后不会在工具快照里推荐它（自带 MCP 会同步停用），命令文件还在，随时可以启用。");
    }

    static String joinList(List<String> items) {
        return String.join(NativeTheme.t("、"), items);
    }

    static LinearLayout vBox(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout hBox(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setBaselineAligned(false);
        return l;
    }

    static LinearLayout.LayoutParams llp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }

    static TextView tv(Context ctx, NativeTheme t, float sp, boolean bold, int col, String text) {
        TextView v = new TextView(ctx);
        v.setIncludeFontPadding(false);
        styleTv(v, t, sp, bold, col);
        v.setText(text == null ? "" : text);
        return v;
    }

    static void styleTv(TextView v, NativeTheme t, float sp, boolean bold, int col) {
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        v.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        v.setTextColor(col);
    }

    static TextView addLine(LinearLayout host, NativeTheme t, float sp, int col, String text, int topDp) {
        TextView v = tv(host.getContext(), t, sp, false, col, text);
        host.addView(v, llp(MP, WC, 0, t.dp(topDp), 0, 0));
        return v;
    }

    static void addActBtn(WrapRow row, Context ctx, NativeTheme t, String lbl, String var, boolean en, Runnable fn) {
        TextView b = PageShellKit.StyledButton.makeButton(ctx, t, lbl, var, true, en ? fn : null);
        b.setEnabled(en);
        b.setAlpha(en ? 1f : 0.45f);
        row.addView(b);
    }

    static EditText styledEdit(Context ctx, NativeTheme t, String hint, boolean mono, int lines) {
        EditText et = new EditText(ctx);
        et.setIncludeFontPadding(false);
        et.setHint(hint == null ? "" : hint);
        et.setTextColor(t.fg);
        et.setHintTextColor(t.tokens.fg3Decor);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(13.5f));
        et.setTypeface(mono ? t.monoTypeface : t.uiTypeface);
        FormControlsKit.applyAccentCursor(et, t);
        if (lines <= 1) {
            et.setSingleLine(true);
        } else {
            et.setSingleLine(false);
            et.setMinLines(lines);
            et.setGravity(Gravity.TOP | Gravity.START);
        }
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(10f));
        bg.setStroke(t.borderPx(1f), t.border);
        et.setBackground(bg);
        et.setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8));
        return et;
    }

    static FormControlsKit.GoldenDialog buildConfirmDialog(
        Context ctx, NativeTheme t, String title, String message, String okLabel, String variant, Runnable onOk
    ) {
        FormControlsKit.GoldenDialog d = FormControlsKit.GoldenDialog.compact(ctx, t, title);
        TextView msg = tv(ctx, t, 14f, false, t.fgSub, message);
        msg.setLineSpacing(t.dpF(3f), 1f);
        d.body().addView(msg, new LinearLayout.LayoutParams(MP, WC));
        d.addFooterButton(UiCopy.cancel(), "ghost", d::dismiss);
        d.addFooterButton(okLabel, variant, () -> { d.dismiss(); if (onOk != null) onOk.run(); });
        return d;
    }

    static void safeDismiss(FormControlsKit.GoldenDialog d) {
        if (d == null) return;
        try { if (d.isShowing()) d.dismiss(); } catch (IllegalArgumentException ignored) { /* teardown */ }
    }

    static final class WrapRow extends ViewGroup {
        private final int hGap, vGap;
        private boolean pushLastToEnd;

        WrapRow(Context ctx, int hGap, int vGap) {
            super(ctx);
            this.hGap = hGap;
            this.vGap = vGap;
        }

        void setPushLastToEnd(boolean push) {
            if (pushLastToEnd != push) {
                pushLastToEnd = push;
                requestLayout();
            }
        }

        @Override protected void onMeasure(int ws, int hs) {
            int maxW = MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED ? Integer.MAX_VALUE : MeasureSpec.getSize(ws);
            int x = 0;
            int y = 0;
            int rowH = 0;
            int usedW = 0;
            int cwS = MeasureSpec.makeMeasureSpec(Math.max(0, maxW), MeasureSpec.AT_MOST);
            int chS = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (ch.getVisibility() == GONE) continue;
                ch.measure(cwS, chS);
                int w = ch.getMeasuredWidth();
                int h = ch.getMeasuredHeight();
                if (x > 0 && x + hGap + w > maxW) {
                    y += rowH + vGap;
                    x = 0;
                    rowH = 0;
                }
                x += (x > 0 ? hGap : 0) + w;
                rowH = Math.max(rowH, h);
                usedW = Math.max(usedW, x);
            }
            setMeasuredDimension(
                resolveSize(maxW == Integer.MAX_VALUE ? usedW : maxW, ws),
                resolveSize(y + rowH, hs));
        }

        @Override protected void onLayout(boolean chg, int l, int t, int r, int b) {
            int maxW = r - l;
            int y = 0;
            int n = getChildCount();
            int i = 0;
            int lastVis = n - 1;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            while (lastVis >= 0 && getChildAt(lastVis).getVisibility() == GONE) lastVis--;
            while (i < n) {
                int rowStart = i;
                int x = 0;
                int rowH = 0;
                while (i < n) {
                    View ch = getChildAt(i);
                    if (ch.getVisibility() == GONE) {
                        i++;
                        continue;
                    }
                    int w = ch.getMeasuredWidth();
                    int h = ch.getMeasuredHeight();
                    if (x > 0 && x + hGap + w > maxW) break;
                    x += (x > 0 ? hGap : 0) + w;
                    rowH = Math.max(rowH, h);
                    i++;
                }
                if (rowH == 0) continue;
                for (int j = rowStart, cur = 0; j < i; j++) {
                    View ch = getChildAt(j);
                    if (ch.getVisibility() == GONE) continue;
                    int w = ch.getMeasuredWidth();
                    int h = ch.getMeasuredHeight();
                    int cx = cur > 0 ? cur + hGap : 0;
                    int cy = y + (rowH - h) / 2;
                    if (pushLastToEnd && j == lastVis && cur > 0) cx = Math.max(cx, maxW - w);
                    int left = rtl ? (maxW - cx - w) : cx;
                    ch.layout(left, cy, left + w, cy + h);
                    cur = cx + w;
                }
                y += rowH + vGap;
            }
        }
    }
}
