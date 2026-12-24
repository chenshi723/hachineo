package ha.chi.neo.ui.composer;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * 贴靠输入框上方的轻量 @ 文件 / / 斜杠命令补全浮层（零动画，不抢占 EditText 焦点）。
 */
final class ComposerCompletionView extends LinearLayout {
    private final Context ctx;
    private NativeTheme theme;
    private NativeTheme lastAppliedTheme;
    private final ComposerShadowDrawable rootBg = new ComposerShadowDrawable();
    private final TextView headView;
    private final TextView headCountView;
    private final View headDivider;
    private final LinearLayout rowsBox;
    private final ScrollView scroll;

    ComposerCompletionView(Context ctx, NativeTheme theme) {
        super(ctx);
        this.ctx = ctx;
        this.theme = theme;
        setOrientation(VERTICAL);
        setVisibility(GONE);
        setBackground(rootBg);

        LinearLayout headRow = new LinearLayout(ctx);
        headRow.setOrientation(HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        headRow.setPadding(theme.dp(12), theme.dp(8), theme.dp(12), theme.dp(8));

        headView = new TextView(ctx);
        headView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
        headView.setIncludeFontPadding(false);
        headView.setMaxLines(1);
        headView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        headRow.addView(headView, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        headCountView = new TextView(ctx);
        headCountView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
        headCountView.setIncludeFontPadding(false);
        headCountView.setSingleLine(true);
        headCountView.setFontFeatureSettings("tnum");
        LayoutParams hclp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hclp.leftMargin = theme.dp(8);
        headRow.addView(headCountView, hclp);
        addView(headRow);

        headDivider = new View(ctx);
        addView(headDivider, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, theme.borderPx(1f)));

        scroll = new ScrollView(ctx);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        rowsBox = new LinearLayout(ctx);
        rowsBox.setOrientation(VERTICAL);
        rowsBox.setPadding(theme.dp(5), theme.dp(5), theme.dp(5), theme.dp(5));
        scroll.addView(rowsBox);
        addView(scroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LayoutParams rootLp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rootLp.bottomMargin = theme.dp(6);
        setLayoutParams(rootLp);
        applyTheme(theme);
    }

    void applyTheme(NativeTheme next) {
        if (next == null || next == lastAppliedTheme) return;
        this.theme = next;
        this.lastAppliedTheme = next;

        SkinRules rules = theme.tokens.rules;
        float cornerPx = theme.dpF(14f);
        float strokePx = theme.borderPx(1f);

        rootBg.configure(theme.tokens.bg2, theme.tokens.border, 0, false, strokePx, cornerPx, 0, 0f, 0f);
        rootBg.applyPaddingTo(this, 0, 0, 0, 0);
        ThemeDialogHelper.applyLightShadow(
            this, theme.dpF(4f), rules.cardShadowColor(theme.dark));

        headView.setTextColor(theme.tokens.fg3Decor);
        headView.setTypeface(theme.uiTypeface);
        headView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
        headCountView.setTextColor(theme.tokens.fg3Decor);
        headCountView.setTypeface(theme.uiTypeface);
        headCountView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
        headDivider.setBackgroundColor(theme.tokens.border);
    }

    void hide() {
        setVisibility(GONE);
        rowsBox.removeAllViews();
    }

    boolean isShowing() {
        return getVisibility() == VISIBLE;
    }

    void showSlashCommands(
        String query,
        List<ComposerModels.SlashCommandItem> all,
        Consumer<ComposerModels.SlashCommandItem> onPick
    ) {
        showSlashCommands(query, all, onPick, null);
    }

    void showSlashCommands(
        String query,
        List<ComposerModels.SlashCommandItem> all,
        Consumer<ComposerModels.SlashCommandItem> onPick,
        Runnable onManageCommands
    ) {
        rowsBox.removeAllViews();
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT);
        List<ComposerModels.SlashCommandItem> custom = new ArrayList<>();
        List<ComposerModels.SlashCommandItem> builtin = new ArrayList<>();
        for (ComposerModels.SlashCommandItem c : all) {
            if (!q.isEmpty()
                && !c.name().toLowerCase(Locale.ROOT).contains(q)
                && !c.desc().toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            if (c.custom()) custom.add(c);
            else builtin.add(c);
        }
        List<ComposerModels.SlashCommandItem> matched = new ArrayList<>(custom.size() + builtin.size());
        matched.addAll(custom);
        matched.addAll(builtin);

        int count = 0;
        String lastCat = "";
        if (q.isEmpty()) {
            String cat = NativeTheme.t("常用指令");
            if (!cat.equals(lastCat)) {
                addGroupHeader(cat);
                lastCat = cat;
            }
            count++;
            addRow(NativeTheme.t("管理常用指令…"), "", NativeTheme.t("把常发的长提示存成 /指令"),
                false, true, false, false, count == 1, () -> {
                    if (onManageCommands != null) onManageCommands.run();
                });
        }
        for (ComposerModels.SlashCommandItem c : matched) {
            if (count >= 24) break;
            count++;
            String cat = c.cat().isEmpty() ? "" : NativeTheme.t(c.cat());
            if (!cat.isEmpty() && !cat.equals(lastCat)) {
                addGroupHeader(cat);
                lastCat = cat;
            }
            String desc = c.desc().isEmpty() ? c.hint() : NativeTheme.t(c.desc());
            addRow("/" + c.name(), "", desc, true, true, false, false, count == 1, () -> onPick.accept(c));
        }

        headView.setText(q.isEmpty()
            ? NativeTheme.t("斜杠命令")
            : NativeTheme.f("斜杠命令 · 匹配 \"{0}\"", query));
        headCountView.setText(NativeTheme.f("{0} 项", count));
        if (count == 0) {
            addEmptyRow();
            constrainHeight(1);
        } else {
            constrainHeight(count);
        }
        setVisibility(VISIBLE);
    }

    void showFiles(
        ComposerCodec.FilesPage page,
        String query,
        Consumer<String> onEnterDir,
        Consumer<String> onPickFile
    ) {
        rowsBox.removeAllViews();
        if (page == null) {
            hide();
            return;
        }
        int count = 0;
        boolean hasQuery = query != null && !query.isEmpty();
        if (!hasQuery && !page.parent().isEmpty() && !page.parent().equals(page.path())) {
            count++;
            addRow("..", NativeTheme.t("目录"), page.parent(), true, false, true, true, count == 1,
                () -> onEnterDir.accept(page.parent()));
        }
        String base = page.path().endsWith("/") ? page.path().substring(0, page.path().length() - 1) : page.path();
        for (ComposerModels.FileEntryItem e : page.entries()) {
            if (count >= 30) break;
            count++;
            String full = base + "/" + e.name();
            if (e.dir()) {
                addRow(e.name() + "/", NativeTheme.t("目录"), "", true, false, true, true, count == 1,
                    () -> onEnterDir.accept(full));
            } else {
                addRow(e.name(), NativeTheme.t("文件"), "", true, false, false, true, count == 1,
                    () -> onPickFile.accept(full));
            }
        }
        headView.setText(NativeTheme.f("引用文件 · {0}", page.path()));
        headCountView.setText(NativeTheme.f("{0} 项", count));
        if (count == 0) {
            addEmptyRow();
            constrainHeight(1);
        } else {
            constrainHeight(count);
        }
        setVisibility(VISIBLE);
    }

    private void constrainHeight(int rows) {
        int maxH = theme.dp(Math.min(200, Math.max(44, rows * 40)));
        LayoutParams lp = (LayoutParams) scroll.getLayoutParams();
        lp.height = rows > 5 ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT;
        scroll.setLayoutParams(lp);
    }

    private void addGroupHeader(String cat) {
        TextView g = new TextView(ctx);
        g.setText(cat);
        g.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(10.5f));
        g.setTextColor(theme.tokens.fg3Decor);
        g.setTypeface(theme.uiTypeface);
        g.setIncludeFontPadding(false);
        g.setSingleLine(true);
        g.setEllipsize(TextUtils.TruncateAt.END);
        g.setPadding(theme.dp(10), theme.dp(7), theme.dp(10), theme.dp(3));
        rowsBox.addView(g);
    }

    private void addEmptyRow() {
        TextView empty = new TextView(ctx);
        empty.setText(NativeTheme.t("没有匹配项"));
        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13.5f));
        empty.setTextColor(theme.tokens.fg3Decor);
        empty.setTypeface(theme.uiTypeface);
        empty.setIncludeFontPadding(false);
        empty.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        rowsBox.addView(empty);
    }

    private void addRow(
        String primary,
        String tag,
        String desc,
        boolean mono,
        boolean isCmd,
        boolean dir,
        boolean isFileMode,
        boolean active,
        Runnable onClick
    ) {
        SkinRules rules = theme.tokens.rules;
        float rowRadius = theme.dpF(9f);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        row.setClickable(true);
        row.setFocusable(true);
        row.setStateListAnimator(null);
        row.setOnClickListener(v -> onClick.run());

        if (active) {
            GradientDrawable actBg = new GradientDrawable();
            actBg.setColor(theme.tokens.bg4);
            actBg.setCornerRadius(rowRadius);
            row.setBackground(actBg);
        } else {
            GradientDrawable pressedBg = new GradientDrawable();
            pressedBg.setColor(theme.tokens.bg4);
            pressedBg.setCornerRadius(rowRadius);
            GradientDrawable idleBg = new GradientDrawable();
            idleBg.setColor(Color.TRANSPARENT);
            idleBg.setCornerRadius(rowRadius);
            StateListDrawable sld = new StateListDrawable();
            sld.addState(new int[] { android.R.attr.state_pressed }, pressedBg);
            sld.addState(new int[] { android.R.attr.state_focused }, pressedBg);
            sld.addState(new int[0], idleBg);
            row.setBackground(sld);
        }

        int primaryCol = isCmd ? rules.purpleColor(theme.tokens, theme.dark) : theme.fg;
        if (!isCmd && !mono) primaryCol = theme.fg;

        if (dir) {
            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(iv, "ic_folder", theme.fgSub);
            LayoutParams ilp = new LayoutParams(theme.dp(15), theme.dp(15));
            ilp.rightMargin = theme.dp(8);
            row.addView(iv, ilp);
        }

        TextView p = new TextView(ctx);
        p.setText(primary);
        p.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(mono ? 12.5f : 13.5f));
        p.setTextColor(primaryCol);
        p.setTypeface(mono ? theme.monoTypeface : theme.uiTypeface);
        p.setIncludeFontPadding(false);
        p.setMaxLines(1);
        p.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(p);

        if (isFileMode && tag != null && !tag.isEmpty()) {
            TextView t = new TextView(ctx);
            t.setText(tag);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(10f));
            t.setTextColor(theme.tokens.fg3Decor);
            t.setTypeface(theme.uiTypeface);
            t.setIncludeFontPadding(false);
            t.setSingleLine(true);
            t.setPadding(theme.dp(5), theme.dp(1), theme.dp(5), theme.dp(1));
            GradientDrawable tagBg = new GradientDrawable();
            tagBg.setColor(Color.TRANSPARENT);
            tagBg.setCornerRadius(theme.dpF(5f));
            tagBg.setStroke(theme.borderPx(1f), theme.tokens.border);
            t.setBackground(tagBg);
            LayoutParams tlp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = theme.dp(8);
            row.addView(t, tlp);
        }

        if (desc != null && !desc.isEmpty()) {
            TextView d = new TextView(ctx);
            d.setText(desc);
            d.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
            d.setTextColor(theme.tokens.fg3Decor);
            d.setTypeface(theme.uiTypeface);
            d.setIncludeFontPadding(false);
            d.setGravity(Gravity.END);
            d.setMaxLines(1);
            d.setEllipsize(TextUtils.TruncateAt.END);
            LayoutParams dlp = new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            dlp.leftMargin = theme.dp(9);
            row.addView(d, dlp);
        } else {
            row.addView(new View(ctx), new LayoutParams(0, 1, 1f));
        }

        rowsBox.addView(row);
    }
}
