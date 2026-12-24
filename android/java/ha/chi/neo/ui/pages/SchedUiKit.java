package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import ha.chi.neo.ui.model.SchedModels;
import ha.chi.neo.ui.net.NativeSchedClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.FormControlsKit;
import java.util.List;

/** 定时任务页共用 UI 控件工厂、文案辅助与锚点弹出菜单。 */
final class SchedUiKit {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    record MenuOpt(String label, String icon, boolean danger, boolean selected, boolean enabled, Runnable action) {}

    private SchedUiKit() {}

    static String formatListSubtitle(SchedModels.SchedList schedData) {
        if (schedData == null) {
            return "";
        }
        int onCnt = 0;
        long nx = 0L;
        for (SchedModels.SchedTask t : schedData.tasks()) {
            if (t.on()) {
                onCnt++;
                if (t.nextAt() > 0L && (nx == 0L || t.nextAt() < nx)) {
                    nx = t.nextAt();
                }
            }
        }
        String base = NativeTheme.f("{0} 个开着", onCnt);
        if (nx > 0L) {
            return base + " · " + NativeTheme.f("下次 {0}", NativeSchedClient.whenText(nx));
        }
        return base;
    }

    static String allowLoginConfirmMessage() {
        if (NativeTheme.isCodex()) {
            return NativeTheme.t("用订阅账户跑定时任务？\n\n定时任务会在没人看着的时候自动跑。无人值守使用以 OpenAI / Codex 条款为准，请自己确认你的用法符合条款；条款以后收紧，这一项可能要关掉。");
        }
        return NativeTheme.t("用订阅账户跑定时任务？\n\n定时任务会在没人看着的时候自动跑。无人值守使用以 Google Antigravity 条款为准，请自己确认你的用法符合条款；条款以后收紧，这一项可能要关掉。");
    }

    static FormControlsKit.ToggleSwitch makeToggle(
            Context c, NativeTheme theme, boolean on, boolean enabled, String desc) {
        FormControlsKit.ToggleSwitch s = new FormControlsKit.ToggleSwitch(c, theme);
        s.setChecked(on);
        s.setEnabled(enabled);
        s.setContentDescription(desc);
        return s;
    }

    static View makeProjectDot(Context c, NativeTheme theme, String hex) {
        View v = new View(c);
        int col = theme.accent;
        if (SchedModels.isHexColor(hex)) {
            try {
                col = Color.parseColor(hex);
            } catch (IllegalArgumentException ignored) {
                /* 非法色值回退 */
            }
        }
        v.setBackground(roundBg(theme, col, 2f, 0, 0));
        return v;
    }

    static TextView emptyTv(Context c, NativeTheme theme, String text) {
        TextView v = tv(c, theme, 13.5f, false, theme.fgMuted, text);
        v.setGravity(Gravity.CENTER);
        v.setPadding(0, theme.dp(16), 0, theme.dp(16));
        return v;
    }

    static GradientDrawable roundBg(NativeTheme theme, int fill, float radDp, float strokeDp, int strokeCol) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(theme.dpF(radDp));
        if (strokeDp > 0f) {
            g.setStroke(theme.borderPx(strokeDp), strokeCol);
        }
        return g;
    }

    static TextView tv(Context c, NativeTheme t, float sp, boolean bold, int col, String text) {
        TextView v = new TextView(c);
        v.setIncludeFontPadding(false);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        v.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        v.setTextColor(col);
        if (text != null) {
            v.setText(text);
        }
        return v;
    }

    static ImageView iv(Context c) {
        ImageView v = new ImageView(c);
        v.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        return v;
    }

    static LinearLayout hBox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setBaselineAligned(false);
        return l;
    }

    static LinearLayout vBox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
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

    static EditText makeEdit(Context c, NativeTheme t, String hint, boolean mono) {
        EditText et = new EditText(c);
        et.setIncludeFontPadding(false);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(mono ? 13.5f : 14f));
        et.setTypeface(mono ? t.monoTypeface : t.uiTypeface);
        et.setTextColor(t.fg);
        et.setHintTextColor(t.tokens.fg3Decor);
        if (hint != null) {
            et.setHint(hint);
        }
        et.setPadding(t.dp(11), t.dp(8), t.dp(11), t.dp(8));
        styleInput(et, t);
        FormControlsKit.applyAccentCursor(et, t);
        return et;
    }

    static TextView makePickerBtn(Context c, NativeTheme t, String label, View.OnClickListener onClick) {
        TextView v = tv(c, t, 13.5f, false, t.fg, label);
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
        v.setPadding(t.dp(10), t.dp(7), t.dp(10), t.dp(7));
        v.setClickable(true);
        v.setFocusable(true);
        v.setStateListAnimator(null);
        styleInput(v, t);
        v.setCompoundDrawablesWithIntrinsicBounds(null, null, ThemeIcons.get(c, "ic_chev_down", t.fgMuted), null);
        v.setCompoundDrawablePadding(t.dp(6));
        v.setOnClickListener(onClick);
        return v;
    }

    static void styleInput(View v, NativeTheme t) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.inputBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(10f));
        bg.setStroke(t.borderPx(1f), t.border);
        v.setBackground(bg);
    }

    static PopupWindow showMenuPopup(View anchor, NativeTheme t, List<MenuOpt> items) {
        if (anchor == null || !anchor.isAttachedToWindow()) {
            return null;
        }
        Context c = anchor.getContext();
        ScrollView sv = new ScrollView(c);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout card = vBox(c);
        card.setPadding(t.dp(6), t.dp(6), t.dp(6), t.dp(6));
        sv.addView(card, new FrameLayout.LayoutParams(MP, WC));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(SkinPageMetrics.panelBgColor(t.tokens, t.dark));
        bg.setCornerRadius(t.dpF(12f));
        bg.setStroke(t.borderPx(1f), t.border);
        sv.setBackground(bg);

        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int popW = Math.min(t.dp(260), dm.widthPixels - t.dp(24));
        PopupWindow pop = new PopupWindow(sv, popW, WC, true);
        for (MenuOpt mo : items) {
            LinearLayout row = hBox(c);
            row.setPadding(t.dp(10), t.dp(9), t.dp(10), t.dp(9));
            row.setEnabled(mo.enabled());
            row.setClickable(mo.enabled());
            row.setFocusable(mo.enabled());
            row.setAlpha(mo.enabled() ? 1f : 0.45f);
            String icName = !mo.icon().isEmpty() ? mo.icon() : (mo.selected() ? "ic_check" : "");
            if (!icName.isEmpty()) {
                ImageView ic = iv(c);
                int tint = mo.danger() ? t.errColor : (mo.selected() ? t.accent : t.fgSub);
                ThemeIcons.applyTo(ic, icName, tint);
                row.addView(ic, llp(t.dp(16), t.dp(16), 0, 0, t.dp(9), 0));
            }
            int lblCol = mo.danger() ? t.errColor : (mo.selected() ? t.accent : t.fg);
            TextView lbl = tv(c, t, 13.5f, mo.selected(), lblCol, mo.label());
            lbl.setSingleLine(true);
            lbl.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));
            if (mo.enabled()) {
                row.setOnClickListener(v -> {
                    pop.dismiss();
                    mo.action().run();
                });
            }
            card.addView(row);
        }

        ThemeDialogHelper.preparePopupWindow(pop, c, null, 0f);
        int maxH = Math.min(t.dp(340), dm.heightPixels - t.dp(48));
        sv.measure(
                View.MeasureSpec.makeMeasureSpec(popW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
        pop.setHeight(Math.min(maxH, sv.getMeasuredHeight()));
        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        int x = Math.max(t.dp(8), Math.min(loc[0] + anchor.getWidth() - popW, dm.widthPixels - popW - t.dp(8)));
        int y = loc[1] + anchor.getHeight() + t.dp(2);
        if (y + pop.getHeight() > dm.heightPixels - t.dp(8)) {
            y = Math.max(t.dp(8), loc[1] - pop.getHeight() - t.dp(2));
        }
        pop.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
        return pop;
    }
}
