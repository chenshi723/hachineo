package ha.chi.neo.ui.web;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.net.TerminalGatewayClient.Session;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.List;
import java.util.function.Consumer;

/** 1:1 对齐主力 #term 顶栏：[×] [bash 1 × ...] [以文本查看] [＋]；正常态零冗余行。 */
final class TerminalPaneChrome extends LinearLayout {
    private final LinearLayout bar, tabRow, statusRow;
    private final HorizontalScrollView tabRail;
    private final FrameLayout body;
    private final ImageView closeBtn, textBtn, addBtn;
    private final TextView status, retry;
    private final Consumer<String> onSelect, onKill;
    private NativeTheme theme;
    private List<Session> sessions = List.of();
    private String selected = "";
    private boolean ready;

    TerminalPaneChrome(Context ctx, Runnable onClose, Runnable onRetry,
                       Runnable onTextView, Runnable onAdd,
                       Consumer<String> onSelect, Consumer<String> onKill) {
        super(ctx);
        this.onSelect = onSelect;
        this.onKill = onKill;
        setOrientation(VERTICAL);

        bar = new LinearLayout(ctx);
        bar.setOrientation(HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setFocusableInTouchMode(true);
        addView(bar, fill());

        closeBtn = iconBtn("ic_close", "关闭", onClose);
        bar.addView(closeBtn);

        tabRail = new HorizontalScrollView(ctx);
        tabRail.setOverScrollMode(View.OVER_SCROLL_NEVER);
        tabRail.setHorizontalScrollBarEnabled(false);
        tabRow = new LinearLayout(ctx);
        tabRow.setOrientation(HORIZONTAL);
        tabRow.setGravity(Gravity.CENTER_VERTICAL);
        tabRail.addView(tabRow);
        LayoutParams railLp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        railLp.setMarginStart(4);
        railLp.setMarginEnd(4);
        bar.addView(tabRail, railLp);

        textBtn = iconBtn("ic_term_text", "以文本查看（可选中复制）", onTextView);
        addBtn = iconBtn("ic_plus", "新终端", onAdd);
        bar.addView(textBtn);
        bar.addView(addBtn);
        textBtn.setEnabled(false);
        addBtn.setEnabled(false);

        statusRow = new LinearLayout(ctx);
        statusRow.setOrientation(HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        status = new TextView(ctx);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusRow.addView(status, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        retry = new TextView(ctx);
        retry.setText(UiCopy.retry());
        retry.setContentDescription(UiCopy.retry());
        retry.setGravity(Gravity.CENTER);
        retry.setSingleLine();
        retry.setFocusable(true);
        retry.setOnClickListener(v -> onRetry.run());
        statusRow.addView(retry);
        addView(statusRow, fill());
        statusRow.setVisibility(GONE);

        body = new FrameLayout(ctx);
        addView(body, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
    }

    FrameLayout body() { return body; }
    void requestBarFocus() { bar.requestFocus(); }

    void applyTheme(NativeTheme next) {
        theme = next;
        setBackgroundColor(theme.bg);
        bar.setBackgroundColor(theme.bg);
        bar.setPadding(theme.dp(6), theme.dp(4), theme.dp(6), theme.dp(4));
        bar.setMinimumHeight(theme.dp(44));
        statusRow.setBackgroundColor(theme.tokens.bg2);
        statusRow.setPadding(theme.dp(10), theme.dp(2), theme.dp(6), theme.dp(2));
        status.setMinHeight(theme.dp(30));
        status.setGravity(Gravity.CENTER_VERTICAL);
        styleLabel(status, theme.fgSub, 12f, false);
        styleLabel(retry, theme.accent, 12.5f, true);
        retry.setPadding(theme.dp(10), theme.dp(4), theme.dp(10), theme.dp(4));
        retry.setBackground(pillRipple(theme, 7, 0));
        int btnSize = theme.dp(36);
        int pad = theme.dp(8);
        for (ImageView iv : new ImageView[] { closeBtn, textBtn, addBtn }) {
            iv.setLayoutParams(new LayoutParams(btnSize, btnSize));
            iv.setPadding(pad, pad, pad, pad);
            ThemeIcons.applyTo(iv, (String) iv.getTag(), theme.fgSub);
            iv.setBackground(pillRipple(theme, 8, 0));
        }
        renderTabs();
    }

    void status(String text, boolean allowRetry) {
        status.setText(text);
        retry.setVisibility(allowRetry ? VISIBLE : GONE);
        statusRow.setVisibility(allowRetry || !text.isEmpty() ? VISIBLE : GONE);
    }

    void streamStatus(String text) { if (retry.getVisibility() != VISIBLE) status(text, false); }
    void toast(String text) { UiToast.show(getContext(), theme, text); }

    void sessions(List<Session> next, String selectedId, boolean enabled) {
        if (sessions.equals(next) && selected.equals(selectedId) && ready == enabled) return;
        sessions = next;
        selected = selectedId;
        ready = enabled;
        addBtn.setEnabled(ready);
        addBtn.setAlpha(ready ? 1f : .4f);
        boolean hasCur = ready && !selected.isEmpty();
        textBtn.setEnabled(hasCur);
        textBtn.setAlpha(hasCur ? 1f : .4f);
        renderTabs();
    }

    private void renderTabs() {
        if (theme == null) return;
        tabRow.removeAllViews();
        View active = null;
        float radius = theme.dpF(8f);
        int borderPx = theme.borderPx(1f);
        for (int i = 0; i < sessions.size(); i++) {
            Session session = sessions.get(i);
            boolean current = selected.equals(session.id());
            LinearLayout pill = new LinearLayout(getContext());
            pill.setOrientation(HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(theme.dp(10), theme.dp(5), theme.dp(5), theme.dp(5));
            pill.setMinimumHeight(theme.dp(32));
            pill.setFocusable(true);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(theme.tokens.bg2);
            bg.setCornerRadius(radius);
            bg.setStroke(borderPx, current ? theme.accent : theme.tokens.border);
            pill.setBackground(bg);

            TextView name = new TextView(getContext());
            String label = session.title().trim().isEmpty() ? NativeTheme.t("终端") : session.title();
            name.setText(label);
            name.setSingleLine();
            name.setEllipsize(TextUtils.TruncateAt.END);
            name.setMaxWidth(theme.dp(140));
            styleLabel(name, current ? theme.fg : theme.fgSub, 12.5f, false);
            if (!session.alive()) {
                name.setPaintFlags(name.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
                name.setAlpha(.6f);
            }
            pill.addView(name);

            TextView closeX = new TextView(getContext());
            closeX.setText("×");
            closeX.setContentDescription(UiCopy.close());
            closeX.setGravity(Gravity.CENTER);
            closeX.setPadding(theme.dp(6), 0, theme.dp(4), 0);
            styleLabel(closeX, theme.fgMuted, 14.5f, false);
            closeX.setOnClickListener(v -> { if (ready) onKill.accept(session.id()); });
            pill.addView(closeX);

            pill.setSelected(current);
            pill.setEnabled(ready);
            pill.setOnClickListener(v -> onSelect.accept(session.id()));
            LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.setMarginStart(theme.dp(5));
            tabRow.addView(pill, lp);
            if (current) active = pill;
        }
        if (active != null) {
            View tab = active;
            tabRail.post(() -> {
                if (tab.getParent() != tabRow) return;
                int x = tabRail.getScrollX(), width = tabRail.getWidth();
                if (tab.getLeft() < x) tabRail.scrollTo(tab.getLeft(), 0);
                else if (tab.getRight() > x + width) tabRail.scrollTo(tab.getRight() - width, 0);
            });
        }
    }

    private ImageView iconBtn(String icon, String desc, Runnable click) {
        ImageView iv = new ImageView(getContext());
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setTag(icon);
        iv.setContentDescription(NativeTheme.t(desc));
        iv.setTooltipText(NativeTheme.t(desc));
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setOnClickListener(v -> click.run());
        return iv;
    }

    private void styleLabel(TextView view, int color, float sp, boolean bold) {
        view.setIncludeFontPadding(false);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp));
        view.setTextColor(color);
        view.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
    }

    private static RippleDrawable pillRipple(NativeTheme theme, int radiusDp, int fillColor) {
        float r = theme.dpF(radiusDp);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xffffffff);
        mask.setCornerRadius(r);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(fillColor);
        fill.setCornerRadius(r);
        return new RippleDrawable(ColorStateList.valueOf(ThemeTokens.withAlpha(theme.fg, 22)), fill, mask);
    }

    private static LayoutParams fill() { return new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT); }
}
