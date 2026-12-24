package ha.chi.neo.ui.composer;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;

/**
 * ComposerModelSheet 通用行/标签/分段按钮/搜索框工厂。
 */
final class ComposerModelRowFactory {
    private ComposerModelRowFactory() {}

    static LinearLayout buildHeader(Context ctx, NativeTheme theme, String title, Runnable onClose) {
        LinearLayout header = vRow(ctx, LinearLayout.HORIZONTAL, Gravity.CENTER_VERTICAL);
        header.setPadding(0, theme.dp(2), 0, theme.dp(5));
        header.addView(ComposerPopups.makeUiText(ctx, theme, title, 15f, theme.fg, true),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(ComposerPopups.makeCloseIconBtn(ctx, theme, onClose),
            new LinearLayout.LayoutParams(theme.dp(28), theme.dp(28)));
        return header;
    }

    static ScrollView buildCappedListScroll(Context ctx, int listMaxH, LinearLayout listBox) {
        ScrollView listScroll = new ScrollView(ctx) {
            @Override protected void onMeasure(int wSpec, int hSpec) {
                int hm = MeasureSpec.getMode(hSpec), hs = MeasureSpec.getSize(hSpec);
                int cap = hm == MeasureSpec.UNSPECIFIED ? listMaxH : Math.min(hs, listMaxH);
                super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
            }
        };
        listScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        listScroll.setNestedScrollingEnabled(true);
        listScroll.addView(listBox);
        return listScroll;
    }

    static EditText buildSearchBox(Context ctx, NativeTheme theme, LinearLayout root) {
        LinearLayout box = vRow(ctx, LinearLayout.HORIZONTAL, Gravity.CENTER_VERTICAL);
        box.setPadding(theme.dp(10), 0, theme.dp(10), 0);
        GradientDrawable sbBg = new GradientDrawable();
        sbBg.setColor(ComposerPopups.panelColor(theme));
        sbBg.setCornerRadius(theme.dpF(10f));
        sbBg.setStroke(theme.borderPx(1f), theme.tokens.border);
        box.setBackground(sbBg);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, theme.dp(38));
        slp.bottomMargin = theme.dp(6);
        root.addView(box, slp);

        ImageView siv = new ImageView(ctx);
        siv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ThemeIcons.applyTo(siv, "ic_search", theme.tokens.fg3Decor);
        LinearLayout.LayoutParams silp = new LinearLayout.LayoutParams(theme.dp(15), theme.dp(15));
        silp.rightMargin = theme.dp(8);
        box.addView(siv, silp);

        EditText search = new EditText(ctx);
        search.setBackground(null);
        search.setHint(NativeTheme.t("搜索模型"));
        search.setHintTextColor(theme.tokens.fg3Decor);
        search.setTextColor(theme.fg);
        search.setTypeface(theme.uiTypeface);
        search.setIncludeFontPadding(false);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f));
        search.setSingleLine(true);
        search.setPadding(0, 0, 0, 0);
        ComposerAttachMenuHelper.applyAccentCursor(search, theme);
        box.addView(search, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return search;
    }

    static View buildResetCard(
        Context ctx, NativeTheme theme, GradientDrawable bg, String title, String sub, Runnable onClick
    ) {
        LinearLayout card = vRow(ctx, LinearLayout.VERTICAL, Gravity.NO_GRAVITY);
        card.setClickable(true); card.setFocusable(true); card.setStateListAnimator(null);
        card.setPadding(theme.dp(10), theme.dp(7), theme.dp(10), theme.dp(7));
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = theme.dp(4);
        card.setLayoutParams(lp);
        card.setOnClickListener(v -> onClick.run());
        card.addView(ComposerPopups.makeUiText(ctx, theme, title, 13.5f, theme.accent, true));
        if (!sub.isEmpty()) {
            TextView t2 = ComposerPopups.makeUiText(ctx, theme, sub, 11.5f, theme.tokens.fg3Decor, false);
            t2.setSingleLine(true); t2.setEllipsize(TextUtils.TruncateAt.END);
            t2.setPadding(0, theme.dp(2), 0, 0);
            card.addView(t2);
        }
        return card;
    }

    static View makeModelRow(
        Context ctx, NativeTheme theme, String title, String meta, String visionIcon, boolean active, Runnable onClick
    ) {
        return makeModelRow(ctx, theme, title, meta, visionIcon, active, false, onClick);
    }

    static View makeModelRow(
        Context ctx, NativeTheme theme, String title, String meta, String visionIcon,
        boolean active, boolean wide, Runnable onClick
    ) {
        boolean hasMeta = meta != null && !meta.isEmpty();
        boolean hasVision = visionIcon != null && !visionIcon.isEmpty();
        if (wide) {
            LinearLayout row = vRow(ctx, LinearLayout.HORIZONTAL, Gravity.CENTER_VERTICAL);
            row.setClickable(true); row.setFocusable(true); row.setStateListAnimator(null);
            row.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
            row.setBackground(ComposerPopups.pressableRowBg(theme, theme.tokens.accentSoft, active, 9f));
            row.setOnClickListener(v -> onClick.run());

            TextView tv = ComposerPopups.makeUiText(ctx, theme, title, 13.5f, active ? theme.accent : theme.fg, false);
            tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (hasMeta || hasVision) {
                LinearLayout right = vRow(ctx, LinearLayout.HORIZONTAL, Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.leftMargin = theme.dp(10);
                if (hasMeta) {
                    TextView mv = ComposerPopups.makeUiText(ctx, theme, meta, 11f, theme.tokens.fg3Decor, false);
                    mv.setSingleLine(true); mv.setEllipsize(TextUtils.TruncateAt.END);
                    mv.setMaxWidth(theme.dp(180));
                    right.addView(mv);
                }
                if (hasVision) {
                    ImageView iv = new ImageView(ctx);
                    iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                    ThemeIcons.applyTo(iv, visionIcon, theme.tokens.fg3Decor);
                    LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(theme.dp(12), theme.dp(12));
                    if (hasMeta) ilp.leftMargin = theme.dp(6);
                    right.addView(iv, ilp);
                }
                row.addView(right, rlp);
            }
            return row;
        }

        LinearLayout row = vRow(ctx, LinearLayout.VERTICAL, Gravity.NO_GRAVITY);
        row.setClickable(true); row.setFocusable(true); row.setStateListAnimator(null);
        row.setPadding(theme.dp(10), theme.dp(7), theme.dp(10), theme.dp(7));
        row.setBackground(ComposerPopups.pressableRowBg(theme, theme.tokens.accentSoft, active, 9f));
        row.setOnClickListener(v -> onClick.run());
        LinearLayout titleRow = vRow(ctx, LinearLayout.HORIZONTAL, Gravity.CENTER_VERTICAL);
        TextView tv = ComposerPopups.makeUiText(ctx, theme, title, 13.5f, active ? theme.accent : theme.fg, false);
        tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END);
        titleRow.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.setSelected(active);
        if (active && (!theme.tokens.rules.isMinimal() || theme.dark)) {
            View dot = new View(ctx);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(theme.accent);
            dot.setBackground(dotBg);
            int sz = theme.dp(6);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(sz, sz);
            dlp.leftMargin = theme.dp(6);
            titleRow.addView(dot, dlp);
        }
        row.addView(titleRow);
        if (hasMeta || hasVision) {
            LinearLayout subRow = vRow(ctx, LinearLayout.HORIZONTAL, Gravity.CENTER_VERTICAL);
            subRow.setPadding(0, theme.dp(1), 0, 0);
            if (hasMeta) {
                TextView mv = ComposerPopups.makeUiText(ctx, theme, meta, 11f, theme.tokens.fg3Decor, false);
                mv.setSingleLine(true); mv.setEllipsize(TextUtils.TruncateAt.END);
                subRow.addView(mv);
            }
            if (hasVision) {
                ImageView iv = new ImageView(ctx);
                iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                ThemeIcons.applyTo(iv, visionIcon, theme.tokens.fg3Decor);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(theme.dp(12), theme.dp(12));
                if (hasMeta) ilp.leftMargin = theme.dp(5);
                subRow.addView(iv, ilp);
            }
            row.addView(subRow);
        }
        return row;
    }

    static TextView makeSegmentBtn(Context ctx, NativeTheme theme, String text, boolean active) {
        TextView tv = ComposerPopups.makeUiText(ctx, theme, text, 12.5f, active ? theme.fg : theme.fgSub, false);
        if (active && Build.VERSION.SDK_INT >= 28) {
            tv.setTypeface(Typeface.create(theme.uiTypeface, 500, false));
        }
        tv.setGravity(Gravity.CENTER); tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(theme.dp(10), theme.dp(5), theme.dp(10), theme.dp(5));
        tv.setClickable(true); tv.setFocusable(true); tv.setStateListAnimator(null);
        if (active) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(ComposerPopups.panelColor(theme));
            bg.setCornerRadius(theme.dpF(8f));
            bg.setStroke(theme.borderPx(1f), theme.tokens.borderSubtle);
            tv.setBackground(bg);
            tv.setElevation(0f);
        } else {
            tv.setBackgroundColor(Color.TRANSPARENT); tv.setElevation(0f);
        }
        return tv;
    }

    static TextView makeProviderSegmentBtn(
        Context ctx, NativeTheme theme, String text, boolean active, boolean isCur, boolean usable
    ) {
        TextView tv = makeSegmentBtn(ctx, theme, text, active);
        if (!usable && !active) {
            tv.setAlpha(0.5f);
        }
        if (isCur && !active) {
            int sz = Math.max(4, theme.dp(5));
            GradientDrawable dot = new GradientDrawable();
            dot.setShape(GradientDrawable.OVAL);
            dot.setColor(theme.accent);
            dot.setBounds(0, 0, sz, sz);
            tv.setCompoundDrawablePadding(theme.dp(5));
            tv.setCompoundDrawablesRelative(null, null, dot, null);
        }
        return tv;
    }

    static TextView sectionLabel(Context ctx, NativeTheme theme, String text) {
        TextView tv = ComposerPopups.makeUiText(ctx, theme, text, 11.5f, theme.tokens.fg3Decor, false);
        tv.setPadding(theme.dp(2), theme.dp(6), theme.dp(2), theme.dp(3));
        return tv;
    }

    static LinearLayout vRow(Context ctx, int orient, int gravity) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(orient);
        if (gravity != Gravity.NO_GRAVITY) ll.setGravity(gravity);
        return ll;
    }
}
