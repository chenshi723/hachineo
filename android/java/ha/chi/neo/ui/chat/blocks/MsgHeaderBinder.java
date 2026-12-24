package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.BlockShellFrame;

import java.util.List;
import java.util.Objects;

/** 消息头绑定器（独立积木，严禁引用同级 Block）。 */
public final class MsgHeaderBinder implements BlockBinder<MsgHeaderBlock, LinearLayout> {
    private static final class StyleState {
        final View dot;
        final TextView label, badge;
        final BlockShellFrame.CollapsibleContent collapse = new BlockShellFrame.CollapsibleContent();
        final GradientDrawable dotBg = new GradientDrawable();
        final GradientDrawable badgeBg = new GradientDrawable();
        NativeTheme theme;
        float fontScale;
        boolean useSerif;
        String skin = "";
        int dotColor;
        boolean badgePlain;
        boolean badgeStyled;
        boolean badgeVisible;
        String lastLabel = "";
        String lastBadge = "";

        StyleState(View dot, TextView label, TextView badge) {
            this.dot = dot; this.label = label; this.badge = badge;
            dotBg.setShape(GradientDrawable.OVAL);
        }
    }

    private NativeTheme theme;

    public MsgHeaderBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(false);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(theme.dp(13), theme.dp(12), theme.dp(13), theme.dp(2));
        row.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View dot = new View(ctx);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(theme.dp(6), theme.dp(6));
        dlp.setMarginEnd(theme.dp(7));
        row.addView(dot, dlp);

        TextView label = new TextView(ctx);
        label.setIncludeFontPadding(false);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * NativeFontLoader.uiFontSizeAdjust());
        label.setTypeface(theme.uiBoldTypeface);
        label.setLetterSpacing(0.035f);
        label.setMaxLines(1);
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView badge = new TextView(ctx);
        badge.setIncludeFontPadding(false);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * NativeFontLoader.uiFontSizeAdjust());
        badge.setTypeface(theme.uiTypeface);
        badge.setGravity(Gravity.END);
        badge.setMaxLines(1);
        badge.setVisibility(View.GONE);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.setMarginStart(theme.dp(8));
        row.addView(badge, blp);

        StyleState state = new StyleState(dot, label, badge);
        dot.setBackground(state.dotBg);
        row.setTag(state);
        return row;
    }

    @Override
    public void bind(LinearLayout row, MsgHeaderBlock block, BlockBindContext ctx) {
        if (!(row.getTag() instanceof StyleState state)) {
            throw new IllegalStateException("MsgHeaderBinder missing StyleState");
        }
        TextView label = state.label;
        TextView badge = state.badge;

        boolean isUser = "user".equals(block.role());
        boolean restored = state.collapse.sync(row, isUser);
        if (isUser) return;

        boolean themeChanged = state.theme != theme
            || Float.compare(state.fontScale, theme.fontScale) != 0
            || state.useSerif != theme.useSerif
            || !Objects.equals(state.skin, theme.skin);
        boolean typoChanged = state.theme == null
            || state.theme.uiTypeface != theme.uiTypeface
            || Float.compare(state.fontScale, theme.fontScale) != 0
            || Float.compare(state.theme.bodySp, theme.bodySp) != 0
            || Float.compare(state.theme.density, theme.density) != 0;

        if (restored || typoChanged) {
            row.setPadding(theme.dp(13), theme.dp(12), theme.dp(13), theme.dp(2));
        }

        boolean isSystem = "system".equals(block.role());
        int dotColor = isSystem ? theme.tokens.rules.purpleColor(theme.tokens, theme.dark) : theme.accent;

        if (themeChanged || state.dotColor != dotColor) {
            state.dotBg.setColor(dotColor);
            state.dotColor = dotColor;
        }
        if (themeChanged) {
            label.setTextColor(theme.tokens.fg3Decor);
            if (typoChanged) {
                label.setTypeface(theme.uiBoldTypeface);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * NativeFontLoader.uiFontSizeAdjust());
                badge.setTypeface(theme.uiTypeface);
            }
            state.badgeStyled = false;
        }

        boolean liveSysTurn = isSystem && block.msgId().startsWith("live:") && "命令".equals(block.label());
        String defLabel = NativeTheme.isCodex() ? "Codex" : "Antigravity";
        String rawLabel = liveSysTurn ? defLabel : (block.label().isEmpty() ? defLabel : (NativeTheme.isCodex() && "Antigravity".equals(block.label()) ? "Codex" : block.label()));
        String text = ("Antigravity".equals(rawLabel) || "Codex".equals(rawLabel)) ? rawLabel : NativeTheme.t(rawLabel);
        if (!text.equals(state.lastLabel)) {
            state.lastLabel = text;
            label.setText(text);
        }

        String badgeStr = block.displayBadge(theme.tokens.rules.isMinimal() && !theme.dark);
        boolean plainDuration = "assistant".equals(block.role()) || isSystem;
        if (badgeStr.isEmpty()) {
            if (state.badgeVisible) {
                state.badgeVisible = false;
                badge.setVisibility(View.GONE);
            }
        } else {
            if (!state.badgeVisible) {
                state.badgeVisible = true;
                badge.setVisibility(View.VISIBLE);
            }
            if (!badgeStr.equals(state.lastBadge)) {
                state.lastBadge = badgeStr;
                badge.setText(badgeStr);
            }
            if (themeChanged || !state.badgeStyled || state.badgePlain != plainDuration) {
                if (plainDuration) {
                    if (badge.getBackground() != null) badge.setBackground(null);
                    if (badge.getPaddingLeft() != 0 || badge.getPaddingTop() != 0) badge.setPadding(0, 0, 0, 0);
                    if (typoChanged || !state.badgePlain) {
                        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * NativeFontLoader.uiFontSizeAdjust());
                    }
                    badge.setTextColor(theme.tokens.fg3Decor);
                } else {
                    badge.setBackground(state.badgeBg);
                    badge.setPadding(theme.dp(7), theme.dp(1), theme.dp(7), theme.dp(1));
                    badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
                    badge.setTextColor(theme.fgMuted);
                    state.badgeBg.setColor(theme.tokens.bg3);
                    state.badgeBg.setCornerRadius(theme.dpF(Math.min(6f, Math.max(0f, theme.tokens.cornerChipDp))));
                    state.badgeBg.setStroke(0, 0);
                }
                state.badgePlain = plainDuration;
                state.badgeStyled = true;
            }
        }
        state.theme = theme;
        state.fontScale = theme.fontScale;
        state.useSerif = theme.useSerif;
        state.skin = theme.skin;
    }

    @Override
    public void bindPayload(LinearLayout row, MsgHeaderBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) {
            if (row.getTag() instanceof StyleState s) s.collapse.reapplySelectionOnly(row);
            return;
        }
        bind(row, block, ctx);
    }
}
