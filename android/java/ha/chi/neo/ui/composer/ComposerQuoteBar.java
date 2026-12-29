package ha.chi.neo.ui.composer;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;

/**
 * 输入框上方的极简划词引用预览条（复用主题 quoteBar / quoteBg，不改变原有输入栏与底栏排版）。
 */
public final class ComposerQuoteBar extends LinearLayout {
    private static final int MAX_QUOTE_CHARS = 4000;

    private final Runnable onChanged;
    private final GradientDrawable bg = new GradientDrawable();
    private final GradientDrawable barBg = new GradientDrawable();
    private final View leftBar;
    private final TextView tagView;
    private final TextView bodyView;
    private final ImageView closeBtn;

    private NativeTheme theme;
    private String quoteText = "";

    ComposerQuoteBar(Context ctx, NativeTheme theme, Runnable onChanged) {
        super(ctx);
        this.theme = theme;
        this.onChanged = onChanged;
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setVisibility(GONE);
        setBackground(bg);

        LayoutParams rootLp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rootLp.bottomMargin = theme.dp(6);
        setLayoutParams(rootLp);
        setPadding(theme.dp(8), theme.dp(6), theme.dp(6), theme.dp(6));

        leftBar = new View(ctx);
        leftBar.setBackground(barBg);
        LayoutParams barLp = new LayoutParams(theme.dp(3), ViewGroup.LayoutParams.MATCH_PARENT);
        barLp.setMarginEnd(theme.dp(8));
        addView(leftBar, barLp);

        LinearLayout textCol = new LinearLayout(ctx);
        textCol.setOrientation(VERTICAL);
        addView(textCol, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tagView = new TextView(ctx);
        tagView.setText(NativeTheme.t("引用"));
        tagView.setIncludeFontPadding(false);
        tagView.setMaxLines(1);
        textCol.addView(tagView);

        bodyView = new TextView(ctx);
        bodyView.setIncludeFontPadding(false);
        bodyView.setMaxLines(2);
        bodyView.setEllipsize(TextUtils.TruncateAt.END);
        LayoutParams blp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = theme.dp(2);
        textCol.addView(bodyView, blp);

        closeBtn = new ImageView(ctx);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeBtn.setContentDescription(UiCopy.cancel());
        closeBtn.setPadding(theme.dp(6), theme.dp(6), theme.dp(6), theme.dp(6));
        closeBtn.setOnClickListener(v -> clear());
        LayoutParams clp = new LayoutParams(theme.dp(28), theme.dp(28));
        clp.setMarginStart(theme.dp(4));
        addView(closeBtn, clp);

        applyTheme(theme);
    }

    void setQuote(String raw) {
        String clean = sanitizeQuote(raw);
        if (clean.isEmpty()) {
            clear();
            return;
        }
        quoteText = clean;
        bodyView.setText(clean.replace('\n', ' '));
        setVisibility(VISIBLE);
        if (onChanged != null) onChanged.run();
    }

    void clear() {
        if (quoteText.isEmpty() && getVisibility() == GONE) return;
        quoteText = "";
        bodyView.setText("");
        setVisibility(GONE);
        if (onChanged != null) onChanged.run();
    }

    boolean isEmpty() {
        return quoteText.isEmpty();
    }

    String composeSendText(String typed) {
        return formatQuotedSend(quoteText, typed);
    }

    void applyTheme(NativeTheme next) {
        if (next == null) return;
        this.theme = next;
        boolean soft = theme.tokens.rules.isSoftTonal();
        boolean crisp = theme.tokens.rules.isCrispMono();
        boolean borderless = soft || crisp;
        bg.setColor(soft ? theme.tokens.bg3 : (crisp ? theme.tokens.bg2 : theme.quoteBg));
        bg.setCornerRadius(theme.dpF(soft ? 14f : (crisp ? 12f : 10f)));
        bg.setStroke(borderless ? 0 : theme.borderPx(1f), borderless ? 0 : theme.tokens.borderSubtle);
        barBg.setColor(theme.quoteBar);
        barBg.setCornerRadius(theme.dpF(2f));

        tagView.setText(NativeTheme.t("引用"));
        tagView.setTextColor(crisp ? theme.tokens.zyBlue : theme.accent);
        tagView.setTypeface(theme.uiBoldTypeface);
        tagView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(10.5f));

        bodyView.setTextColor(theme.fgSub);
        bodyView.setTypeface(theme.uiTypeface);
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        closeBtn.setContentDescription(UiCopy.cancel());
        ThemeIcons.applyTo(closeBtn, "ic_close", theme.fgMuted);
    }

    public static String sanitizeQuote(String raw) {
        if (raw == null) return "";
        String norm = raw.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (norm.length() > MAX_QUOTE_CHARS) norm = norm.substring(0, MAX_QUOTE_CHARS).trim();
        return norm;
    }

    /** 将引用正文格式化为标准 Markdown blockquote，再拼上用户追问 */
    public static String formatQuotedSend(String quote, String typed) {
        String q = sanitizeQuote(quote);
        String body = typed == null ? "" : typed;
        if (q.isEmpty()) return body;
        String[] lines = q.split("\n", -1);
        StringBuilder sb = new StringBuilder(q.length() + body.length() + lines.length * 3 + 4);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append("> ").append(lines[i]);
        }
        if (!body.trim().isEmpty()) {
            sb.append("\n\n").append(body);
        }
        return sb.toString();
    }
}
