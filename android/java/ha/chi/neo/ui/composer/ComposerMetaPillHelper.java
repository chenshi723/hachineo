package ha.chi.neo.ui.composer;

import android.content.Context;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.util.Locale;

/**
 * ComposerMetaBar 胶囊视图构建、主题着色及模型/额度徽标同步助手。
 */
final class ComposerMetaPillHelper {
    private ComposerMetaPillHelper() {}

    static ImageView initProjectPillViews(
        Context ctx, NativeTheme theme, LinearLayout projectPill, TextView projectLabel
    ) {
        projectPill.setOrientation(LinearLayout.HORIZONTAL);
        projectPill.setGravity(Gravity.CENTER_VERTICAL);
        projectPill.setPadding(theme.dp(1), theme.dp(1), theme.dp(1), theme.dp(1));
        projectPill.setVisibility(View.GONE);

        ImageView projectIcon = new ImageView(ctx);
        projectIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams pilp = new LinearLayout.LayoutParams(theme.dp(11), theme.dp(11));
        pilp.rightMargin = theme.dp(3);
        projectPill.addView(projectIcon, pilp);

        projectLabel.setMaxWidth(theme.dp(140));
        projectLabel.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        projectPill.addView(projectLabel, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return projectIcon;
    }

    static ImageView initPermBtnViews(
        Context ctx, NativeTheme theme, LinearLayout permBtn, TextView permLabel
    ) {
        permBtn.setOrientation(LinearLayout.HORIZONTAL);
        permBtn.setGravity(Gravity.CENTER_VERTICAL);
        permBtn.setPadding(theme.dp(1), theme.dp(1), theme.dp(1), theme.dp(1));
        permBtn.setClickable(true);
        permBtn.setFocusable(true);
        permBtn.setStateListAnimator(null);

        ImageView permWarnIcon = new ImageView(ctx);
        permWarnIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        permWarnIcon.setVisibility(View.GONE);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(theme.dp(11), theme.dp(11));
        wlp.rightMargin = theme.dp(2);
        permBtn.addView(permWarnIcon, wlp);
        permLabel.setEllipsize(TextUtils.TruncateAt.END);
        permBtn.addView(permLabel, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return permWarnIcon;
    }

    static void updateModelLabel(TextView modelLabel, ComposerModels.SessionModelInfo info) {
        updateModelLabel(modelLabel, info, null, "");
    }

    static void updateModelLabel(TextView modelLabel, ComposerModels.SessionModelInfo info, NativeTheme theme) {
        updateModelLabel(modelLabel, info, theme, "");
    }

    static boolean isOpenAiProvider(ComposerModels.SessionModelInfo info) {
        return info != null && "openai".equals(info.provider());
    }

    static String formatModelLabelText(ComposerModels.SessionModelInfo info, String fallbackModel) {
        String raw = info.effectiveModelName(fallbackModel);
        String name = "默认".equals(raw) ? NativeTheme.t("默认") : ComposerModels.prettyModelName(raw);
        if (name.length() > 26) name = name.substring(0, 26) + "…";
        StringBuilder sb = new StringBuilder();
        if (isOpenAiProvider(info)) sb.append("OpenAI · ");
        sb.append(name);
        if (!info.effortRun().isEmpty()) sb.append(" · ").append(info.effortRun());
        return sb.toString();
    }

    static void updateModelLabel(
        TextView modelLabel, ComposerModels.SessionModelInfo info, NativeTheme theme, String fallbackModel
    ) {
        String raw = info.effectiveModelName(fallbackModel);
        String name = "默认".equals(raw) ? NativeTheme.t("默认") : ComposerModels.prettyModelName(raw);
        if (name.length() > 26) name = name.substring(0, 26) + "…";
        boolean isOpenAi = isOpenAiProvider(info);
        if (!isOpenAi && info.effortRun().isEmpty()) {
            modelLabel.setText(name);
            return;
        }
        SpannableStringBuilder sb = new SpannableStringBuilder();
        if (isOpenAi) {
            int pStart = sb.length();
            sb.append("OpenAI · ");
            if (theme != null) {
                sb.setSpan(new ForegroundColorSpan(theme.tokens.fg3Decor), pStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        sb.append(name);
        if (!info.effortRun().isEmpty()) {
            int sepStart = sb.length();
            sb.append(" · ");
            int sepEnd = sb.length();
            sb.append(info.effortRun());
            if (theme != null) {
                sb.setSpan(new ForegroundColorSpan(theme.tokens.fg3Decor), sepStart, sepEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        modelLabel.setText(sb);
    }

    static String formatTokens(int n) {
        if (n <= 0) return "0";
        if (n < 1000) return String.valueOf(n);
        if (n < 999_500) {
            if (n < 9950) return String.format(Locale.ROOT, "%.1fk", n / 1000.0);
            return Math.round(n / 1000.0) + "k";
        }
        return String.format(Locale.ROOT, "%.2fM", n / 1_000_000.0);
    }

    static String formatTurnStats(long durationMs, int outputTokens) {
        String dur = durationMs > 0L ? ComposerMetaBar.formatDuration(durationMs, true) : "";
        String tok = outputTokens > 0 ? ("↓" + formatTokens(outputTokens) + " tok") : "";
        if (!dur.isEmpty() && !tok.isEmpty()) return dur + " · " + tok;
        return !dur.isEmpty() ? dur : tok;
    }

    static String formatLiveRunStats(long elapsedMs, int outputTokens) {
        String dur = ComposerMetaBar.formatDuration(Math.max(0L, elapsedMs));
        if (outputTokens > 0) return dur + " · ↓" + formatTokens(outputTokens) + " tok";
        return dur;
    }

    /**
     * 底部统计防拉扯文案解析：新轮次刚发消息尚未产出新 token/结果时保留上一轮旧文案不动，
     * 等新轮次吐出 token 或整轮结束后再原地替换；切换会话时由 resetTurnStats 清空 heldText。
     */
    static String resolveStatsDisplayText(
        boolean runActive, long elapsedMs, long turnDurationMs, int turnOutputTokens, String heldText
    ) {
        String safeHeld = heldText == null ? "" : heldText;
        if (runActive) {
            if (turnOutputTokens > 0) return formatLiveRunStats(Math.max(0L, elapsedMs), turnOutputTokens);
            return safeHeld;
        }
        String idle = formatTurnStats(turnDurationMs, turnOutputTokens);
        return idle.isEmpty() ? safeHeld : idle;
    }

    static void applyBasePillTheme(
        NativeTheme theme,
        ImageView projectIcon,
        TextView projectLabel,
        TextView modelLabel,
        TextView runTimerLabel,
        TextView permLabel,
        TextView... seps
    ) {
        float hintSp = 10.5f * NativeFontLoader.uiFontSizeAdjust();
        int muted = theme.tokens.fg3Decor;
        ThemeIcons.applyTo(projectIcon, "ic_folder", theme.tokens.accent);
        projectLabel.setTextColor(theme.tokens.accent);
        projectLabel.setTypeface(theme.uiTypeface);
        projectLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, hintSp);

        for (TextView sep : seps) {
            sep.setTextColor(muted);
            sep.setTypeface(theme.uiTypeface);
            sep.setTextSize(TypedValue.COMPLEX_UNIT_SP, hintSp);
            sep.setPadding(theme.dp(4), 0, theme.dp(4), 0);
        }

        modelLabel.setTextColor(theme.tokens.accent);
        modelLabel.setTypeface(theme.uiTypeface);
        modelLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, hintSp);

        runTimerLabel.setTextColor(muted);
        runTimerLabel.setTypeface(theme.monoTypeface);
        runTimerLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f * NativeFontLoader.uiFontSizeAdjust());
        runTimerLabel.setPadding(theme.dp(1), theme.dp(1), theme.dp(1), theme.dp(1));

        permLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, hintSp);
    }

    static void setVis(View v, int vis) {
        if (v.getVisibility() != vis) v.setVisibility(vis);
    }

    static TextView makeSep(Context ctx, NativeTheme theme) {
        TextView tv = makeText(ctx, theme, "·", 10.5f);
        tv.setPadding(theme.dp(4), 0, theme.dp(4), 0);
        tv.setTextColor(theme.tokens.fg3Decor);
        return tv;
    }

    static TextView makeClickableText(Context ctx, NativeTheme theme, String text, float cssSp) {
        TextView tv = makeText(ctx, theme, text, cssSp);
        tv.setPadding(theme.dp(1), theme.dp(1), theme.dp(1), theme.dp(1));
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setStateListAnimator(null);
        return tv;
    }

    static TextView makeText(Context ctx, NativeTheme theme, String text, float cssSp) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, cssSp * NativeFontLoader.uiFontSizeAdjust());
        tv.setTypeface(theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        tv.setSingleLine(true);
        return tv;
    }

    static String extractProjectName(String dir) {
        if (dir == null) return "";
        String s = dir.trim();
        while (s.length() > 1 && (s.endsWith("/") || s.endsWith("\\"))) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty()) return "";
        int idx = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        return idx >= 0 && idx + 1 < s.length() ? s.substring(idx + 1) : s;
    }
}
