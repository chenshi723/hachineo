package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 定时任务表单弹窗专用 UI 控件、内联模板与下拉选单辅助。 */
final class SchedTaskDialogUi {
    private static final int MP = SchedUiKit.MP;
    private static final int WC = SchedUiKit.WC;

    private SchedTaskDialogUi() {}

    static PopupWindow showPickPopup(
            View anchor, NativeTheme theme, List<String[]> opts, String cur, Consumer<String> onPick) {
        if (anchor == null || !anchor.isAttachedToWindow()) {
            return null;
        }
        Context c = anchor.getContext();
        ScrollView sv = new ScrollView(c);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout card = SchedUiKit.vBox(c);
        card.setPadding(theme.dp(6), theme.dp(6), theme.dp(6), theme.dp(6));
        sv.addView(card, new FrameLayout.LayoutParams(MP, WC));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.panelBgColor(theme.tokens, theme.dark));
        bg.setCornerRadius(theme.dpF(12f));
        bg.setStroke(theme.borderPx(1f), theme.border);
        sv.setBackground(bg);

        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int popW = Math.min(theme.dp(260), dm.widthPixels - theme.dp(24));
        PopupWindow pop = new PopupWindow(sv, popW, WC, true);
        for (String[] pair : opts) {
            boolean sel = pair[0].equals(cur);
            LinearLayout row = SchedUiKit.hBox(c);
            row.setPadding(theme.dp(10), theme.dp(9), theme.dp(10), theme.dp(9));
            row.setClickable(true);
            row.setFocusable(true);
            if (sel) {
                ImageView ic = SchedUiKit.iv(c);
                ThemeIcons.applyTo(ic, "ic_check", theme.accent);
                row.addView(ic, SchedUiKit.llp(theme.dp(16), theme.dp(16), 0, 0, theme.dp(9), 0));
            }
            TextView lbl = SchedUiKit.tv(c, theme, 13.5f, sel, sel ? theme.accent : theme.fg, pair[1]);
            lbl.setSingleLine(true);
            lbl.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));
            row.setOnClickListener(v -> {
                pop.dismiss();
                onPick.accept(pair[0]);
            });
            card.addView(row);
        }

        ThemeDialogHelper.preparePopupWindow(pop, c, null, 0f);
        int maxH = Math.min(theme.dp(340), dm.heightPixels - theme.dp(48));
        sv.measure(
                View.MeasureSpec.makeMeasureSpec(popW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
        pop.setHeight(Math.min(maxH, sv.getMeasuredHeight()));
        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        int x = Math.max(
                theme.dp(8), Math.min(loc[0] + anchor.getWidth() - popW, dm.widthPixels - popW - theme.dp(8)));
        int y = loc[1] + anchor.getHeight() + theme.dp(2);
        if (y + pop.getHeight() > dm.heightPixels - theme.dp(8)) {
            y = Math.max(theme.dp(8), loc[1] - pop.getHeight() - theme.dp(2));
        }
        pop.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
        return pop;
    }

    static void addInlineTemplate(Context ctx, NativeTheme theme, LinearLayout host, String key, View... ctls) {
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout row = SchedUiKit.hBox(ctx);
        String tpl = NativeTheme.t(key);
        int pos = 0;
        for (int i = 0; i < ctls.length; i++) {
            String ph = "{" + i + "}";
            int idx = tpl.indexOf(ph, pos);
            if (idx < 0) {
                continue;
            }
            String pre = tpl.substring(pos, idx).trim();
            if (!pre.isEmpty()) {
                row.addView(
                        SchedUiKit.tv(ctx, theme, 13.5f, false, theme.fgSub, pre),
                        SchedUiKit.llp(WC, WC, 0, 0, theme.dp(6), 0));
            }
            row.addView(ctls[i], SchedUiKit.llp(WC, WC, 0, 0, theme.dp(6), 0));
            pos = idx + ph.length();
        }
        String tail = tpl.substring(pos).trim();
        if (!tail.isEmpty()) {
            row.addView(SchedUiKit.tv(ctx, theme, 13.5f, false, theme.fgSub, tail));
        }
        hsv.addView(row, new HorizontalScrollView.LayoutParams(WC, WC));
        host.addView(hsv);
    }

    static LinearLayout radioGroup(
            Context ctx, NativeTheme theme, String[][] opts, String cur, Consumer<String> onSel) {
        LinearLayout box = SchedUiKit.vBox(ctx);
        List<LinearLayout> cards = new ArrayList<>();
        List<View> dots = new ArrayList<>();
        for (int i = 0; i < opts.length; i++) {
            final int idx = i;
            final String val = opts[i][0];
            LinearLayout card = SchedUiKit.hBox(ctx);
            card.setGravity(Gravity.TOP);
            card.setPadding(theme.dp(10), theme.dp(9), theme.dp(12), theme.dp(9));
            card.setClickable(true);
            card.setFocusable(true);
            View dot = new View(ctx);
            card.addView(dot, SchedUiKit.llp(theme.dp(16), theme.dp(16), 0, theme.dp(2), theme.dp(10), 0));
            LinearLayout col = SchedUiKit.vBox(ctx);
            col.addView(SchedUiKit.tv(ctx, theme, 13.5f, true, theme.fg, opts[i][1]));
            col.addView(
                    SchedUiKit.tv(ctx, theme, 12f, false, theme.fgMuted, opts[i][2]),
                    SchedUiKit.llp(MP, WC, 0, theme.dp(2), 0, 0));
            card.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));
            cards.add(card);
            dots.add(dot);
            card.setOnClickListener(v -> {
                for (int j = 0; j < cards.size(); j++) {
                    styleRadio(theme, cards.get(j), dots.get(j), j == idx);
                }
                onSel.accept(val);
            });
            styleRadio(theme, card, dot, val.equals(cur));
            box.addView(card, SchedUiKit.llp(MP, WC, 0, i == 0 ? 0 : theme.dp(6), 0, 0));
        }
        return box;
    }

    private static void styleRadio(NativeTheme theme, LinearLayout c, View d, boolean on) {
        GradientDrawable bg = new GradientDrawable();
        int fill = on
                ? ThemeTokens.withAlpha(theme.accent, theme.dark ? 0x26 : 0x16)
                : SkinPageMetrics.panelBgColor(theme.tokens, theme.dark);
        bg.setColor(fill);
        bg.setCornerRadius(theme.dpF(12f));
        bg.setStroke(theme.borderPx(on ? 1.5f : 1f), on ? theme.accent : theme.border);
        c.setBackground(bg);

        GradientDrawable dg = new GradientDrawable();
        dg.setShape(GradientDrawable.OVAL);
        dg.setColor(0);
        dg.setStroke(theme.dp(on ? 5 : 2), on ? theme.accent : theme.fgMuted);
        d.setBackground(dg);
    }

    static void styleDayBtn(NativeTheme theme, TextView b, boolean on) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(on ? theme.accent : SkinPageMetrics.panelBgColor(theme.tokens, theme.dark));
        bg.setCornerRadius(theme.dpF(8f));
        bg.setStroke(theme.borderPx(1f), on ? theme.accent : theme.border);
        b.setBackground(bg);
        b.setTextColor(on ? theme.tokens.onAccent : theme.fgSub);
    }

    static EditText edit(Context ctx, NativeTheme theme, String val, String hint, boolean mono, boolean single) {
        EditText e = SchedUiKit.makeEdit(ctx, theme, hint, mono);
        if (single) {
            e.setSingleLine(true);
        }
        e.setText(val);
        return e;
    }

    static FormControlsKit.SegmentedBar makeSeg(
            Context ctx, NativeTheme theme, String[] ids, String[] keys, String sel, Consumer<String> onSel) {
        String[] ls = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            ls[i] = NativeTheme.t(keys[i]);
        }
        FormControlsKit.SegmentedBar s = new FormControlsKit.SegmentedBar(ctx, theme);
        s.setOptions(ids, ls);
        s.setSelected(sel);
        s.setOnSelect(onSel);
        return s;
    }

    static FormControlsKit.SettingRow compactRow(
            Context ctx, NativeTheme theme, String tk, String dk, View ctl) {
        FormControlsKit.SettingRow r = new FormControlsKit.SettingRow(
                ctx, theme, NativeTheme.t(tk), dk == null ? null : NativeTheme.t(dk), ctl);
        r.setCompactControl(true);
        return r;
    }

    static FormControlsKit.ToggleSwitch makeSw(Context ctx, NativeTheme theme, boolean on) {
        FormControlsKit.ToggleSwitch s = new FormControlsKit.ToggleSwitch(ctx, theme);
        s.setChecked(on);
        return s;
    }

    static void lbl(Context ctx, NativeTheme theme, LinearLayout p, String k, boolean gap) {
        TextView tv = SchedUiKit.tv(ctx, theme, 13f, true, theme.fgSub, NativeTheme.t(k));
        p.addView(tv, SchedUiKit.llp(MP, WC, 0, gap ? theme.dp(13) : 0, 0, theme.dp(5)));
    }

    static void hint(Context ctx, NativeTheme theme, LinearLayout p, String k) {
        TextView h = SchedUiKit.tv(ctx, theme, 12f, false, theme.fgMuted, NativeTheme.t(k));
        h.setLineSpacing(theme.dpF(2f), 1f);
        p.addView(h, SchedUiKit.llp(MP, WC, 0, theme.dp(5), 0, 0));
    }

    static String textOf(EditText et) {
        return et == null || et.getText() == null ? "" : et.getText().toString();
    }
}
