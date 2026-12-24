package ha.chi.neo.ui.chat.blocks;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.contract.BlockBinder;
import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.MermaidDiagram;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.widgets.MermaidCanvasView;

import java.util.List;

/**
 * Mermaid 流程图/时序图原生绑定器（零 WebView、零流式重排、点击全屏 Google Canvas 风格画布、不支持类型自动降级源码卡片）。
 */
public final class MermaidBinder implements BlockBinder<CodeBlock, LinearLayout> {
    private static final long COPY_RESET_MS = 1400L;

    private static final class HolderState {
        final LinearLayout headerBar;
        final View divider;
        final ImageView iconView;
        final TextView titleView, copyBtn, zoomBtn, fallbackHint, fallbackCode;
        final MermaidCanvasView canvasView;
        final GradientDrawable cardBg = new GradientDrawable();
        final GradientDrawable headBg = new GradientDrawable();
        final GradientDrawable copyBg = new GradientDrawable();
        final GradientDrawable zoomBg = new GradientDrawable();
        final float[] headRadii = new float[8];
        final Handler ui = new Handler(Looper.getMainLooper());
        NativeTheme theme;
        BlockHostCallbacks callbacks;
        CodeBlock block;
        boolean copyActive;
        final Runnable resetCopy;

        HolderState(LinearLayout headerBar, View divider, ImageView iconView, TextView titleView,
                    TextView copyBtn, TextView zoomBtn, MermaidCanvasView canvasView,
                    TextView fallbackHint, TextView fallbackCode) {
            this.headerBar = headerBar; this.divider = divider; this.iconView = iconView;
            this.titleView = titleView; this.copyBtn = copyBtn; this.zoomBtn = zoomBtn;
            this.canvasView = canvasView; this.fallbackHint = fallbackHint; this.fallbackCode = fallbackCode;
            this.resetCopy = () -> {
                copyActive = false;
                copyBtn.setText(NativeTheme.t("复制"));
                if (theme != null) copyBtn.setTextColor(theme.fgSub);
            };
        }
    }

    private NativeTheme theme;

    public MermaidBinder(NativeTheme theme) {
        this.theme = theme;
    }

    public void setTheme(NativeTheme theme) {
        this.theme = theme;
    }

    @Override
    public LinearLayout createContentView(Context ctx) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipToOutline(true);
        LinearLayout.LayoutParams outerLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        outerLp.setMargins(theme.dp(13), theme.dp(8), theme.dp(13), theme.dp(8));
        card.setLayoutParams(outerLp);

        LinearLayout headerBar = new LinearLayout(ctx);
        headerBar.setOrientation(LinearLayout.HORIZONTAL);
        headerBar.setGravity(Gravity.CENTER_VERTICAL);
        headerBar.setPadding(theme.dp(12), theme.dp(7), theme.dp(10), theme.dp(7));
        card.addView(headerBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ImageView iconView = new ImageView(ctx);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(theme.dp(14), theme.dp(14));
        ilp.rightMargin = theme.dp(6);
        headerBar.addView(iconView, ilp);

        TextView titleView = new TextView(ctx);
        titleView.setIncludeFontPadding(false);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        titleView.setTypeface(theme.uiBoldTypeface != null ? theme.uiBoldTypeface : theme.uiTypeface);
        headerBar.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView copyBtn = makeHeaderPill(ctx, NativeTheme.t("复制"));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(26));
        clp.rightMargin = theme.dp(6);
        headerBar.addView(copyBtn, clp);

        TextView zoomBtn = makeHeaderPill(ctx, NativeTheme.t("全屏查看"));
        headerBar.addView(zoomBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, theme.dp(26)));

        View divider = new View(ctx);
        card.addView(divider, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, theme.borderPx(1f)));

        MermaidCanvasView canvasView = new MermaidCanvasView(ctx);
        canvasView.setInteractive(false);
        canvasView.setShowDotGrid(true);
        card.addView(canvasView, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView fallbackHint = new TextView(ctx);
        fallbackHint.setIncludeFontPadding(false);
        fallbackHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        fallbackHint.setTypeface(theme.uiTypeface);
        fallbackHint.setPadding(theme.dp(12), theme.dp(8), theme.dp(12), theme.dp(2));
        fallbackHint.setVisibility(View.GONE);
        card.addView(fallbackHint, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView fallbackCode = new TextView(ctx);
        fallbackCode.setIncludeFontPadding(false);
        fallbackCode.setTypeface(theme.monoTypeface);
        fallbackCode.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        fallbackCode.setLineSpacing(theme.dpF(2f), 1.15f);
        fallbackCode.setPadding(theme.dp(12), theme.dp(6), theme.dp(12), theme.dp(10));
        fallbackCode.setMaxLines(14);
        fallbackCode.setVisibility(View.GONE);
        card.addView(fallbackCode, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        HolderState state = new HolderState(
            headerBar, divider, iconView, titleView, copyBtn, zoomBtn, canvasView, fallbackHint, fallbackCode);
        View.OnClickListener openPreview = v -> {
            if (state.callbacks != null && state.block != null) {
                state.callbacks.onMermaidClick(state.block);
            }
        };
        canvasView.setOnClickListener(openPreview);
        zoomBtn.setOnClickListener(openPreview);
        fallbackCode.setOnClickListener(openPreview);
        copyBtn.setOnClickListener(v -> {
            if (state.callbacks != null && state.block != null) {
                state.callbacks.onCopyText(state.block.code(), "mermaid");
                state.ui.removeCallbacks(state.resetCopy);
                state.copyActive = true;
                copyBtn.setText(NativeTheme.t("已复制"));
                if (state.theme != null) {
                    copyBtn.setTextColor(MermaidCanvasView.resolveAccentColor(state.theme.tokens));
                }
                state.ui.postDelayed(state.resetCopy, COPY_RESET_MS);
            }
        });
        View.OnLongClickListener longPress = v -> {
            if (state.callbacks != null && state.block != null) {
                state.callbacks.onLongPressMessage(state.block.msgId(), state.block.blockId(), -1);
            }
            return true;
        };
        card.setOnLongClickListener(longPress);
        canvasView.setOnLongClickListener(longPress);
        fallbackCode.setOnLongClickListener(longPress);
        card.setTag(state);
        return card;
    }

    private TextView makeHeaderPill(Context ctx, String label) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setIncludeFontPadding(false);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setTypeface(theme.uiBoldTypeface != null ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        tv.setPadding(theme.dp(10), 0, theme.dp(10), 0);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setStateListAnimator(null);
        return tv;
    }

    @Override
    public void bind(LinearLayout card, CodeBlock block, BlockBindContext ctx) {
        if (!(card.getTag() instanceof HolderState s)) {
            throw new IllegalStateException("MermaidBinder missing HolderState");
        }
        s.callbacks = ctx.callbacks();
        s.block = block;
        if (s.copyActive) {
            s.ui.removeCallbacks(s.resetCopy);
            s.copyActive = false;
            s.copyBtn.setText(NativeTheme.t("复制"));
        }

        if (s.theme != theme) {
            s.theme = theme;
            SkinRules rules = theme.tokens.rules;
            float r = theme.dpF(Math.max(12f, rules.codeBlockCornerDp()));
            int strokeW = theme.borderPx(1f);
            int strokeColor = rules.codeCardOutlineColor(theme.tokens);
            int accent = MermaidCanvasView.resolveAccentColor(theme.tokens);
            if (card.getPaddingLeft() != strokeW || card.getPaddingTop() != strokeW) {
                card.setPadding(strokeW, strokeW, strokeW, strokeW);
            }
            s.cardBg.setColor(MermaidCanvasView.resolveStageBgColor(theme.tokens, theme.dark));
            s.cardBg.setCornerRadius(r);
            s.cardBg.setStroke(strokeW, strokeColor);
            card.setBackground(s.cardBg);

            float innerR = Math.max(0f, r - strokeW);
            s.headRadii[0] = innerR; s.headRadii[1] = innerR; s.headRadii[2] = innerR; s.headRadii[3] = innerR;
            s.headRadii[4] = 0f; s.headRadii[5] = 0f; s.headRadii[6] = 0f; s.headRadii[7] = 0f;
            s.headBg.setColor(theme.codeHeaderBg);
            s.headBg.setCornerRadii(s.headRadii);
            s.headerBar.setBackground(s.headBg);
            s.divider.setBackgroundColor(strokeColor);

            ThemeIcons.applyTo(s.iconView, "ic_nodes", accent);
            s.titleView.setTypeface(theme.uiBoldTypeface != null ? theme.uiBoldTypeface : theme.uiTypeface);
            s.titleView.setTextColor(theme.fgSub);

            int pillSurface = theme.dark ? theme.tokens.bg3
                : (rules.isCrispMono() || rules.isMinimal() ? 0xFFFFFFFF : theme.bg);
            s.copyBg.setColor(pillSurface);
            s.copyBg.setCornerRadius(theme.dpF(999f));
            s.copyBg.setStroke(strokeW, ThemeTokens.withAlpha(theme.fg, theme.dark ? 0x22 : 0x16));
            s.copyBtn.setBackground(s.copyBg);
            s.copyBtn.setTypeface(theme.uiBoldTypeface != null ? theme.uiBoldTypeface : theme.uiTypeface);
            s.copyBtn.setTextColor(theme.fgSub);

            s.zoomBg.setColor(SkinRules.mixColors(accent, theme.codeHeaderBg, theme.dark ? 0.22f : 0.12f));
            s.zoomBg.setCornerRadius(theme.dpF(999f));
            s.zoomBg.setStroke(strokeW, ThemeTokens.withAlpha(accent, theme.dark ? 0x55 : 0x38));
            s.zoomBtn.setBackground(s.zoomBg);
            s.zoomBtn.setTypeface(theme.uiBoldTypeface != null ? theme.uiBoldTypeface : theme.uiTypeface);
            s.zoomBtn.setTextColor(accent);

            s.fallbackHint.setTypeface(theme.uiTypeface);
            s.fallbackHint.setTextColor(theme.fgMuted);
            s.fallbackCode.setTypeface(theme.monoTypeface);
            s.fallbackCode.setTextColor(theme.fgSub);
        }

        MermaidDiagram diag = MermaidDiagram.parseCached(block.code());
        if (diag.isRenderable()) {
            s.titleView.setText(diag.kind() == MermaidDiagram.Kind.SEQUENCE
                ? NativeTheme.t("时序图")
                : NativeTheme.t("流程图"));
            s.zoomBtn.setVisibility(View.VISIBLE);
            s.canvasView.setVisibility(View.VISIBLE);
            s.canvasView.setDiagram(diag, theme);
            s.fallbackHint.setVisibility(View.GONE);
            s.fallbackCode.setVisibility(View.GONE);
        } else {
            s.titleView.setText(NativeTheme.t("流程图源码"));
            s.zoomBtn.setVisibility(View.GONE);
            s.canvasView.setVisibility(View.GONE);
            s.fallbackHint.setText(NativeTheme.t("暂不支持该图表类型，已显示源码"));
            s.fallbackHint.setVisibility(View.VISIBLE);
            s.fallbackCode.setText(block.code());
            s.fallbackCode.setVisibility(View.VISIBLE);
        }
    }

    @Override
    public void bindPayload(LinearLayout card, CodeBlock block, List<Object> payloads, BlockBindContext ctx) {
        if (BlockBindContext.isSelectionOnlyPayload(payloads)) return;
        bind(card, block, ctx);
    }

    @Override
    public void unbind(LinearLayout card) {
        if (card.getTag() instanceof HolderState s) {
            s.ui.removeCallbacks(s.resetCopy);
            s.copyActive = false;
            s.callbacks = null;
            s.block = null;
        }
    }
}
