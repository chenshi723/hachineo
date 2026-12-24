package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.MermaidDiagram;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.widgets.MermaidCanvasView;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 仿 Google Gemini Canvas + NotebookLM 宽屏 Mermaid 交互画布弹窗（4 皮肤深浅色全适配，零 WebView）：
 * - MATCH_PARENT 透明宿主绕开系统 AlertDialog 宽度裁切，平板 88%×82% 宽屏圆角悬浮画布，手机贴边全览；
 * - 顶栏左标题 + 中「预览 / 源码」分段胶囊 + 右「复制」与圆形关闭键，去掉冗余底栏；
 * - 右下角悬浮极简缩放胶囊「− | 100% | +」（点比例数字或双击画布一键居中复原）。
 */
public final class MermaidPreviewDialog {
    public record ModalBounds(int widthPx, int heightPx, boolean wide) {}

    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final long COPY_RESET_MS = 1400L;

    private MermaidPreviewDialog() {}

    public static ModalBounds computeModalBounds(int screenWidthPx, int screenHeightPx, float density) {
        float d = density > 0f ? density : 1f;
        int sw = Math.max(1, screenWidthPx), sh = Math.max(1, screenHeightPx);
        boolean wide = (sw / d) >= 600f;
        if (wide) {
            int w = Math.max(Math.min(sw - Math.round(32f * d), Math.round(540f * d)),
                Math.min(Math.round(sw * 0.88f), Math.round(1040f * d)));
            int h = Math.max(Math.min(sh - Math.round(48f * d), Math.round(400f * d)),
                Math.min(Math.round(sh * 0.82f), Math.round(700f * d)));
            return new ModalBounds(Math.min(sw, Math.max(1, w)), Math.min(sh, Math.max(1, h)), true);
        }
        return new ModalBounds(Math.max(1, sw - Math.round(16f * d)), Math.max(1, Math.round(sh * 0.84f)), false);
    }

    public static ModalBounds computeDynamicModalBounds(
        int hostWidthPx, int hostHeightPx, int insetH, int insetV, float density
    ) {
        int availW = Math.max(1, hostWidthPx - Math.max(0, insetH));
        int availH = Math.max(1, hostHeightPx - Math.max(0, insetV));
        ModalBounds base = computeModalBounds(availW, availH, density);
        int pad = Math.round(16f * (density > 0f ? density : 1f));
        return new ModalBounds(
            Math.min(base.widthPx(), Math.max(1, availW - pad)),
            Math.min(base.heightPx(), Math.max(1, availH - pad)),
            base.wide());
    }

    public static boolean shouldShowMetaPill(int cardWidthPx, float density) {
        return (cardWidthPx / (density > 0f ? density : 1f)) >= 760f;
    }

    public static String formatMetaSummary(MermaidDiagram diag) {
        if (diag == null || !diag.isRenderable()) return "";
        if (diag.kind() == MermaidDiagram.Kind.SEQUENCE) {
            return NativeTheme.f("{0} 参与者 · {1} 消息", diag.participants().size(), diag.messages().size());
        }
        return NativeTheme.f("{0} 节点 · {1} 连线", diag.nodes().size(), diag.edges().size());
    }

    static void show(Activity act, CodeBlock block, NativeTheme theme, BiConsumer<String, String> onCopy) {
        if (act == null || act.isFinishing() || act.isDestroyed() || block == null || theme == null) return;
        MermaidDiagram diag = MermaidDiagram.parseCached(block.code());
        boolean renderable = diag.isRenderable();

        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        ModalBounds bounds = computeModalBounds(dm.widthPixels, dm.heightPixels, theme.density);
        int cardBg = resolveCardSurfaceColor(theme);
        int softFill = theme.dark ? theme.tokens.bg3 : theme.tokens.bg2;
        int accent = MermaidCanvasView.resolveAccentColor(theme.tokens);
        int accentSoft = SkinRules.mixColors(accent, cardBg, theme.dark ? 0.20f : 0.11f);
        int borderCol = ThemeTokens.withAlpha(theme.fg, theme.dark ? 0x22 : 0x14);

        Dialog dlg = new Dialog(act, ThemeDialogHelper.resolveNoAnimDialogTheme(act, theme.dark));
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setCancelable(true); dlg.setCanceledOnTouchOutside(true);

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL); card.setClickable(true); card.setClipToOutline(true);
        ThemeDialogHelper.applyLowElevation(card, theme.dpF(14f), SkinVisuals.cardShadowColor(theme.tokens.rules, theme.dark));

        // 1. 舞台（点阵画布 + 源码区 + 左下轻提示 + 右下 NotebookLM 缩放胶囊）
        FrameLayout stage = new FrameLayout(act);
        stage.setBackgroundColor(MermaidCanvasView.resolveStageBgColor(theme.tokens, theme.dark));

        MermaidCanvasView canvasView = new MermaidCanvasView(act);
        canvasView.setInteractive(true); canvasView.setShowDotGrid(true);
        if (renderable) canvasView.setDiagram(diag, theme);
        canvasView.setVisibility(renderable ? View.VISIBLE : View.GONE);
        stage.addView(canvasView, new FrameLayout.LayoutParams(MP, MP));
        ScrollView srcScroll = buildSourceScroll(act, theme, block.code(), cardBg, renderable);
        stage.addView(srcScroll, new FrameLayout.LayoutParams(MP, MP));

        TextView hintPill = makeText(act, theme, 11.5f, false, theme.fgMuted);
        hintPill.setText(NativeTheme.t("双指缩放 · 拖动平移 · 双击复原")); hintPill.setSingleLine(true);
        hintPill.setBackground(pillBg(ThemeTokens.withAlpha(cardBg, theme.dark ? 0xD8 : 0xDC), theme.dpF(999f), theme.borderPx(1f), borderCol));
        hintPill.setPadding(theme.dp(12), theme.dp(6), theme.dp(12), theme.dp(6));
        stage.addView(hintPill, flp(WC, WC, Gravity.START | Gravity.BOTTOM, theme.dp(18), 0, 0, theme.dp(16)));
        LinearLayout zoomPill = buildZoomPill(act, theme, canvasView, cardBg, borderCol, renderable);
        stage.addView(zoomPill, flp(WC, theme.dp(36), Gravity.END | Gravity.BOTTOM, 0, 0, theme.dp(16), theme.dp(14)));

        // 2. 顶栏（防重叠水平三段：左图标与标题 | 中「预览/源码」分段胶囊 | 右「复制」与关闭圆键）
        LinearLayout header = hRow(act); header.setBackgroundColor(cardBg);
        boolean[] showingSourceState = { !renderable };
        boolean[] curWideState = { !bounds.wide() };
        TitleRefs titleRefs = buildTitleGroup(act, theme, diag, renderable, softFill, accent, accentSoft);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, WC, 1f); leftLp.setMarginEnd(theme.dp(8));
        header.addView(titleRefs.root, leftLp);

        if (renderable) {
            LinearLayout segTrack = buildSegmentedSwitcher(act, theme, bounds.wide(), softFill, cardBg, showingSource -> {
                showingSourceState[0] = showingSource;
                canvasView.setVisibility(showingSource ? View.GONE : View.VISIBLE);
                srcScroll.setVisibility(showingSource ? View.VISIBLE : View.GONE);
                zoomPill.setVisibility(showingSource ? View.GONE : View.VISIBLE);
                hintPill.setVisibility((curWideState[0] && !showingSource) ? View.VISIBLE : View.GONE);
            });
            LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(WC, WC); segLp.setMarginEnd(theme.dp(8));
            header.addView(segTrack, segLp);
        }

        Handler ui = new Handler(Looper.getMainLooper());
        Runnable[] resetCopyRef = new Runnable[1];
        LinearLayout rightGroup = hRow(act); rightGroup.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        CopyRefs copyRefs = buildCopyAction(act, theme, softFill, accent, block.code(), onCopy, ui, resetCopyRef);
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(WC, theme.dp(32)); copyLp.setMarginEnd(theme.dp(8));
        rightGroup.addView(copyRefs.btn, copyLp);
        rightGroup.addView(makeCloseButton(act, theme, softFill, dlg::dismiss), new LinearLayout.LayoutParams(theme.dp(32), theme.dp(32)));
        header.addView(rightGroup, new LinearLayout.LayoutParams(WC, WC));

        Consumer<ModalBounds> syncResponsiveUi = next -> {
            boolean wide = next.wide(), showMeta = shouldShowMetaPill(next.widthPx(), theme.density);
            if (curWideState[0] != wide) {
                curWideState[0] = wide;
                card.setBackground(pillBg(cardBg, theme.dpF(wide ? 24f : 20f), theme.borderPx(1f), borderCol));
                int padH = theme.dp(wide ? 18 : 12), padV = theme.dp(10);
                header.setPadding(padH, padV, padH, padV);
                titleRefs.badge.setVisibility(wide ? View.VISIBLE : View.GONE);
                titleRefs.titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(wide ? 15f : 14f));
                copyRefs.label.setVisibility(wide ? View.VISIBLE : View.GONE);
                copyRefs.btn.setPadding(theme.dp(wide ? 11 : 8), 0, theme.dp(wide ? 12 : 8), 0);
            }
            if (titleRefs.metaTv != null) {
                titleRefs.metaTv.setVisibility(showMeta ? View.VISIBLE : View.GONE);
                titleRefs.titleTv.setMaxWidth(showMeta ? theme.dp(150) : Integer.MAX_VALUE);
            }
            hintPill.setVisibility((wide && !showingSourceState[0] && renderable) ? View.VISIBLE : View.GONE);
            if (rightGroup.getLayoutParams() instanceof LinearLayout.LayoutParams rlp) {
                boolean balanced = showMeta && renderable;
                int wantW = balanced ? 0 : WC; float wantWeight = balanced ? 1f : 0f;
                if (rlp.width != wantW || rlp.weight != wantWeight) {
                    rlp.width = wantW; rlp.weight = wantWeight; rightGroup.setLayoutParams(rlp);
                }
            }
        };
        syncResponsiveUi.accept(bounds);

        card.addView(header, new LinearLayout.LayoutParams(MP, WC));
        View divider = new View(act); divider.setBackgroundColor(theme.divider);
        card.addView(divider, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));
        card.addView(stage, new LinearLayout.LayoutParams(MP, 0, 1f));

        dlg.setOnDismissListener(d -> { if (resetCopyRef[0] != null) ui.removeCallbacks(resetCopyRef[0]); });
        attachAndShow(act, dlg, card, theme, bounds, syncResponsiveUi);
    }

    private record TitleRefs(LinearLayout root, View badge, TextView titleTv, TextView metaTv) {}
    private record CopyRefs(View btn, TextView label) {}

    private static TitleRefs buildTitleGroup(
        Context ctx, NativeTheme theme, MermaidDiagram diag, boolean renderable, int softFill, int accent, int accentSoft
    ) {
        LinearLayout left = hRow(ctx);
        FrameLayout badge = new FrameLayout(ctx);
        badge.setBackground(pillBg(accentSoft, theme.dpF(10f), 0, 0));
        badge.addView(iconView(ctx, "ic_nodes", accent), new FrameLayout.LayoutParams(theme.dp(16), theme.dp(16), Gravity.CENTER));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(theme.dp(30), theme.dp(30)); blp.setMarginEnd(theme.dp(9));
        left.addView(badge, blp);

        String title = renderable
            ? (diag.kind() == MermaidDiagram.Kind.SEQUENCE ? NativeTheme.t("时序图") : NativeTheme.t("流程图"))
            : NativeTheme.t("流程图源码");
        TextView titleTv = makeText(ctx, theme, 15f, true, theme.fg);
        titleTv.setText(title); titleTv.setSingleLine(true); titleTv.setEllipsize(TextUtils.TruncateAt.END);
        left.addView(titleTv, new LinearLayout.LayoutParams(WC, WC));

        String meta = formatMetaSummary(diag);
        TextView metaTv = null;
        if (!meta.isEmpty()) {
            metaTv = makeText(ctx, theme, 11.5f, false, theme.fgMuted);
            metaTv.setText(meta); metaTv.setSingleLine(true); metaTv.setEllipsize(TextUtils.TruncateAt.END);
            metaTv.setBackground(pillBg(softFill, theme.dpF(999f), 0, 0));
            metaTv.setPadding(theme.dp(8), theme.dp(3), theme.dp(8), theme.dp(3));
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(WC, WC); mlp.setMarginStart(theme.dp(9));
            left.addView(metaTv, mlp);
        }
        return new TitleRefs(left, badge, titleTv, metaTv);
    }

    private static ScrollView buildSourceScroll(Context ctx, NativeTheme theme, String code, int bgColor, boolean initiallyHidden) {
        ScrollView srcScroll = new ScrollView(ctx);
        srcScroll.setOverScrollMode(View.OVER_SCROLL_NEVER); srcScroll.setBackgroundColor(bgColor);
        srcScroll.setPadding(theme.dp(20), theme.dp(16), theme.dp(20), theme.dp(20));
        srcScroll.setVisibility(initiallyHidden ? View.GONE : View.VISIBLE);
        TextView srcText = new TextView(ctx);
        srcText.setText(code == null ? "" : code); srcText.setIncludeFontPadding(false);
        srcText.setTypeface(theme.monoTypeface); srcText.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(13f));
        srcText.setTextColor(theme.fg); srcText.setLineSpacing(theme.dpF(3f), 1.25f);
        srcScroll.addView(srcText, new FrameLayout.LayoutParams(MP, WC));
        return srcScroll;
    }

    private static LinearLayout buildZoomPill(
        Context ctx, NativeTheme theme, MermaidCanvasView canvasView, int cardBg, int borderCol, boolean visible
    ) {
        LinearLayout pill = hRow(ctx);
        pill.setBackground(pillBg(ThemeTokens.withAlpha(cardBg, theme.dark ? 0xF2 : 0xF6),
            theme.dpF(999f), theme.borderPx(1f), borderCol));
        pill.setPadding(theme.dp(6), 0, theme.dp(6), 0);
        ThemeDialogHelper.applyLowElevation(pill, theme.dpF(6f), SkinVisuals.cardShadowColor(theme.tokens.rules, theme.dark));
        pill.setVisibility(visible ? View.VISIBLE : View.GONE);
        pill.addView(makeZoomBtn(ctx, theme, "−", () -> canvasView.zoomBy(0.8f)), new LinearLayout.LayoutParams(theme.dp(32), theme.dp(32)));
        TextView pctTv = makeText(ctx, theme, 12f, true, theme.fgSub);
        pctTv.setText("100%"); pctTv.setGravity(Gravity.CENTER); pctTv.setSingleLine(true); pctTv.setMinWidth(theme.dp(48));
        clickable(pctTv, canvasView::resetTransform);
        pill.addView(pctTv, new LinearLayout.LayoutParams(WC, theme.dp(32)));
        pill.addView(makeZoomBtn(ctx, theme, "+", () -> canvasView.zoomBy(1.25f)), new LinearLayout.LayoutParams(theme.dp(32), theme.dp(32)));
        canvasView.setZoomListener(pct -> pctTv.setText(pct + "%"));
        return pill;
    }

    private static LinearLayout buildSegmentedSwitcher(
        Context ctx, NativeTheme theme, boolean wide, int trackBg, int cardBg, Consumer<Boolean> onModeChange
    ) {
        LinearLayout track = hRow(ctx);
        track.setBackground(pillBg(trackBg, theme.dpF(999f), 0, 0));
        int p = theme.dp(3); track.setPadding(p, p, p, p);
        TextView previewTab = makeSegTab(ctx, theme, NativeTheme.t("预览"), wide);
        TextView codeTab = makeSegTab(ctx, theme, NativeTheme.t("源码"), wide);
        track.addView(previewTab, new LinearLayout.LayoutParams(WC, theme.dp(28)));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(WC, theme.dp(28)); clp.setMarginStart(theme.dp(2));
        track.addView(codeTab, clp);

        SkinRules rules = theme.tokens.rules;
        int activeFill = rules.isSoftTonal() ? theme.tokens.sc : (theme.dark ? theme.tokens.bg4 : cardBg);
        int activeFg = rules.isSoftTonal() ? theme.tokens.onSc : theme.fg;
        int activeStroke = rules.isSoftTonal() ? 0 : ThemeTokens.withAlpha(theme.fg, theme.dark ? 0x1A : 0x10);
        boolean[] showingSource = { false };
        Runnable sync = () -> {
            styleSegTab(previewTab, theme, !showingSource[0], activeFill, activeFg, activeStroke);
            styleSegTab(codeTab, theme, showingSource[0], activeFill, activeFg, activeStroke);
        };
        sync.run();
        clickable(previewTab, () -> { if (showingSource[0]) { showingSource[0] = false; sync.run(); onModeChange.accept(false); } });
        clickable(codeTab, () -> { if (!showingSource[0]) { showingSource[0] = true; sync.run(); onModeChange.accept(true); } });
        return track;
    }

    private static CopyRefs buildCopyAction(
        Context ctx, NativeTheme theme, int softFill, int accent,
        String code, BiConsumer<String, String> onCopy, Handler ui, Runnable[] resetRef
    ) {
        LinearLayout btn = hRow(ctx); btn.setGravity(Gravity.CENTER);
        btn.setBackground(pillBg(softFill, theme.dpF(999f), 0, 0));
        ImageView iv = iconView(ctx, "ic_copy", theme.fgSub);
        btn.addView(iv, new LinearLayout.LayoutParams(theme.dp(14), theme.dp(14)));
        TextView label = makeText(ctx, theme, 12.5f, true, theme.fg);
        label.setText(NativeTheme.t("复制")); label.setSingleLine(true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(WC, WC); llp.setMarginStart(theme.dp(5));
        btn.addView(label, llp);

        Runnable reset = () -> { ThemeIcons.applyTo(iv, "ic_copy", theme.fgSub); label.setText(NativeTheme.t("复制")); label.setTextColor(theme.fg); };
        resetRef[0] = reset;
        clickable(btn, () -> {
            if (onCopy != null) onCopy.accept(code, "mermaid");
            ui.removeCallbacks(reset);
            ThemeIcons.applyTo(iv, "ic_check", accent); label.setText(NativeTheme.t("已复制")); label.setTextColor(accent);
            ui.postDelayed(reset, COPY_RESET_MS);
        });
        return new CopyRefs(btn, label);
    }

    private static void attachAndShow(
        Activity act, Dialog dlg, View card, NativeTheme theme, ModalBounds initialBounds, Consumer<ModalBounds> onResize
    ) {
        FrameLayout outer = new FrameLayout(act);
        outer.setClipChildren(false); outer.setClipToPadding(false);
        outer.setOnClickListener(v -> dlg.dismiss());
        outer.addView(card, new FrameLayout.LayoutParams(initialBounds.widthPx(), initialBounds.heightPx(), Gravity.CENTER));
        dlg.setContentView(outer);

        final int[] lastInsets = { 0, 0, 0, 0 };
        Runnable applyBounds = () -> {
            DisplayMetrics curDm = act.getResources().getDisplayMetrics();
            int hostW = outer.getWidth() > 0 ? outer.getWidth() : curDm.widthPixels;
            int hostH = outer.getHeight() > 0 ? outer.getHeight() : curDm.heightPixels;
            ModalBounds cur = computeDynamicModalBounds(
                hostW, hostH, lastInsets[0] + lastInsets[2], lastInsets[1] + lastInsets[3], theme.density);
            ViewGroup.LayoutParams lp0 = card.getLayoutParams();
            if (lp0 != null && (lp0.width != cur.widthPx() || lp0.height != cur.heightPx())) {
                lp0.width = cur.widthPx(); lp0.height = cur.heightPx(); card.setLayoutParams(lp0);
            }
            if (onResize != null) onResize.accept(cur);
        };
        outer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) outer.post(applyBounds);
        });

        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(MP, MP); w.setGravity(Gravity.CENTER);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND | WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setDimAmount(theme.dark ? 0.44f : 0.18f);
            WindowCompat.setDecorFitsSystemWindows(w, false);
            w.setStatusBarColor(Color.TRANSPARENT); w.setNavigationBarColor(Color.TRANSPARENT);
            ViewCompat.setOnApplyWindowInsetsListener(outer, (v, insets) -> {
                Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                lastInsets[0] = bars.left; lastInsets[1] = bars.top; lastInsets[2] = bars.right; lastInsets[3] = bars.bottom;
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                applyBounds.run();
                return insets;
            });
            ViewCompat.requestApplyInsets(outer);
        }
        ThemeDialogHelper.showZeroAnim(dlg); UiToast.bindDialog(dlg);
    }

    private static int resolveCardSurfaceColor(NativeTheme theme) {
        if (theme.dark) return theme.tokens.bg2;
        SkinRules r = theme.tokens.rules;
        return (r.isCrispMono() || r.isMinimal()) ? 0xFFFFFFFF : theme.bg;
    }

    private static TextView makeZoomBtn(Context ctx, NativeTheme theme, String glyph, Runnable onClick) {
        TextView tv = makeText(ctx, theme, 16f, true, theme.fg);
        tv.setText(glyph); tv.setGravity(Gravity.CENTER); clickable(tv, onClick); return tv;
    }

    private static TextView makeSegTab(Context ctx, NativeTheme theme, String text, boolean wide) {
        TextView tv = makeText(ctx, theme, wide ? 12.5f : 12f, true, theme.fgSub);
        tv.setText(text); tv.setGravity(Gravity.CENTER); tv.setSingleLine(true);
        int ph = theme.dp(wide ? 14 : 11); tv.setPadding(ph, 0, ph, 0); return tv;
    }

    private static void styleSegTab(
        TextView tv, NativeTheme theme, boolean active, int activeFill, int activeFg, int activeStroke
    ) {
        tv.setBackground(active ? pillBg(activeFill, theme.dpF(999f), activeStroke != 0 ? theme.borderPx(1f) : 0, activeStroke) : null);
        tv.setTextColor(active ? activeFg : theme.fgSub);
        tv.setTypeface(active && theme.uiBoldTypeface != null ? theme.uiBoldTypeface : theme.uiTypeface);
    }

    private static ImageView makeCloseButton(Context ctx, NativeTheme theme, int bgColor, Runnable onClose) {
        ImageView closeBtn = new ImageView(ctx);
        GradientDrawable oval = new GradientDrawable(); oval.setShape(GradientDrawable.OVAL); oval.setColor(bgColor);
        closeBtn.setBackground(oval);
        int pad = theme.dp(8); closeBtn.setPadding(pad, pad, pad, pad);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeBtn.setContentDescription(NativeTheme.t("关闭"));
        ThemeIcons.applyTo(closeBtn, "ic_close", theme.fgSub);
        clickable(closeBtn, onClose);
        return closeBtn;
    }

    private static void clickable(View v, Runnable onClick) {
        v.setClickable(true); v.setFocusable(true); v.setStateListAnimator(null); v.setOnClickListener(view -> onClick.run());
    }

    private static ImageView iconView(Context ctx, String iconName, int tint) {
        ImageView iv = new ImageView(ctx); iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        ThemeIcons.applyTo(iv, iconName, tint); return iv;
    }

    private static LinearLayout hRow(Context ctx) {
        LinearLayout ll = new LinearLayout(ctx); ll.setOrientation(LinearLayout.HORIZONTAL); ll.setGravity(Gravity.CENTER_VERTICAL); return ll;
    }

    private static FrameLayout.LayoutParams flp(int w, int h, int gravity, int l, int t, int r, int b) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h, gravity); p.setMargins(l, t, r, b); return p;
    }

    private static GradientDrawable pillBg(int color, float radiusPx, int strokeW, int strokeColor) {
        GradientDrawable gd = new GradientDrawable(); gd.setColor(color); gd.setCornerRadius(radiusPx);
        if (strokeW > 0 && strokeColor != 0) gd.setStroke(strokeW, strokeColor);
        return gd;
    }

    private static TextView makeText(Context ctx, NativeTheme theme, float sp, boolean bold, int color) {
        TextView tv = new TextView(ctx); tv.setIncludeFontPadding(false); tv.setTextColor(color);
        tv.setTypeface(bold && theme.uiBoldTypeface != null ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp)); return tv;
    }
}
