package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Layout;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.model.MessageQuoteAnchor;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiToast;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * 仿 ChatGPT 极简无框「选择文字」浮窗（平板居中悬浮卡 / 手机底部圆角抽屉，严格跟随 4 套皮肤令牌）：
 * - 列表项绝不开启选字（保 144Hz 滑动），仅在弹窗内用只读无键盘 EditText 提供原生水滴拖选与系统菜单「引用」；
 * - 去掉嵌套灰框与硬分割线，高度克制在屏幕 ~68% 内，底部双胶囊按选区长度动态切换「复制全文/引用整段 ↔ 复制/引用选中」；
 * - 优先剥离思考步骤与工具调用杂项，仅在纯工具消息上兜底展示。
 */
public final class MessageQuoteDialog {
    private static final int MENU_ID_QUOTE = 0x51700001;
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private MessageQuoteDialog() {}

    static void show(Activity act, NativeTheme theme, List<UiBlock> blocks, String msgId,
                     Consumer<String> onQuote, BiConsumer<String, String> onCopy) {
        show(act, theme, blocks, msgId, "", -1, onQuote, onCopy);
    }

    static void show(
        Activity act, NativeTheme theme, List<UiBlock> blocks, String msgId,
        String anchorBlockId, int anchorCharOffset,
        Consumer<String> onQuote, BiConsumer<String, String> onCopy
    ) {
        if (act == null || act.isFinishing() || msgId == null || msgId.isEmpty() || theme == null) return;
        MessageQuoteAnchor.Target target = MessageQuoteAnchor.resolve(blocks, msgId, anchorBlockId, anchorCharOffset);
        String text = target.text();
        if (text.isEmpty()) return;
        hideActivityIme(act);
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        boolean bottomSheet = useBottomSheetLayout(dm.widthPixels, theme.density);
        SkinRules rules = theme.tokens.rules;
        int cardBg = resolveCardSurfaceColor(theme);
        int softFill = theme.dark ? theme.tokens.bg3 : theme.tokens.bg2;
        int accentFill = rules.isCrispMono() ? theme.tokens.zyBlue : theme.tokens.accentBtn;
        int accentOn = rules.isCrispMono() ? 0xFFFFFFFF : theme.tokens.onAccent;
        int accentInk = rules.isCrispMono() ? theme.tokens.zyBlue : theme.accent;

        Dialog dlg = new Dialog(act, ThemeDialogHelper.resolveNoAnimDialogTheme(act, theme.dark));
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setCancelable(true);
        dlg.setCanceledOnTouchOutside(true);

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipToOutline(true);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        applyCardSurface(card, theme, cardBg, bottomSheet);

        // 1. 顶部小把手
        View grab = new View(act);
        grab.setBackground(pillBg(ThemeTokens.withAlpha(theme.fgMuted, theme.dark ? 0x58 : 0x44), theme.dpF(999f)));
        LinearLayout.LayoutParams glp = lp(theme.dp(36), theme.dp(4), 0, theme.dp(10), 0, theme.dp(2));
        glp.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(grab, glp);

        // 2. 无底线极简顶栏（标题 + 轻提示 + 全选胶囊 + 圆形关闭键）
        LinearLayout header = hRow(act);
        header.setPadding(theme.dp(22), theme.dp(8), theme.dp(16), theme.dp(6));
        LinearLayout titleWrap = hRow(act);
        TextView titleTv = makeText(act, theme, 16f, true, theme.fg);
        titleTv.setText(NativeTheme.t("选择文字"));
        titleWrap.addView(titleTv, new LinearLayout.LayoutParams(WC, WC));
        if (!bottomSheet) {
            TextView subTv = makeText(act, theme, 12f, false, theme.fgMuted);
            subTv.setText(NativeTheme.t("拖选片段或直接引用"));
            subTv.setSingleLine(true);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            titleWrap.addView(subTv, lp(WC, WC, theme.dp(9), 0, 0, 0));
        }
        header.addView(titleWrap, new LinearLayout.LayoutParams(0, WC, 1f));

        TextView selectAllBtn = makePillButton(act, theme, NativeTheme.t("全选"), softFill, theme.fgSub, 12f, 11, 28);
        header.addView(selectAllBtn, lp(WC, theme.dp(28), 0, 0, theme.dp(8), 0));
        header.addView(makeCloseButton(act, theme, softFill, dlg::dismiss), new LinearLayout.LayoutParams(theme.dp(30), theme.dp(30)));
        card.addView(header, new LinearLayout.LayoutParams(MP, WC));

        // 3. 无嵌套框阅读画布 + 底部柔渐隐（限高 ~68% 屏高，绝不通天撑满）
        FrameLayout bodyWrap = new FrameLayout(act);
        int maxScrollH = computeMaxScrollBodyHeightPx(dm.heightPixels, theme.density, bottomSheet);
        MaxHeightScrollView scroller = new MaxHeightScrollView(act, maxScrollH);
        scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroller.setVerticalScrollBarEnabled(false);

        final TextView[] refs = new TextView[3]; // 0=statusTv, 1=copyBtn, 2=quoteBtn
        final View[] selDotRef = new View[1];
        final IntConsumer syncSelectionUi = count -> {
            boolean hasSel = count > 0;
            if (selDotRef[0] != null) selDotRef[0].setVisibility(hasSel ? View.VISIBLE : View.GONE);
            if (refs[0] != null) {
                refs[0].setText(hasSel ? NativeTheme.f("已选 {0} 字", count) : NativeTheme.t("长按拖动可局部选词"));
            }
            if (refs[1] != null) refs[1].setText(NativeTheme.t(hasSel ? "复制" : "复制全文"));
            if (refs[2] != null) refs[2].setText(NativeTheme.t(hasSel ? "引用选中" : "引用整段"));
        };

        // 只读无软键盘 EditText：原生水滴手柄选字，严禁在 RecyclerView 使用且不调用 setTextIsSelectable
        SelectReaderEditText reader = makeReaderEdit(act, theme, accentInk, text, syncSelectionUi);
        scroller.addView(reader, new ViewGroup.LayoutParams(MP, WC));
        bodyWrap.addView(scroller, new FrameLayout.LayoutParams(MP, WC));

        View bottomFade = new View(act);
        bottomFade.setClickable(false); bottomFade.setFocusable(false);
        bottomFade.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[] { cardBg, cardBg & 0x00FFFFFF }));
        bodyWrap.addView(bottomFade, new FrameLayout.LayoutParams(MP, theme.dp(20), Gravity.BOTTOM));
        card.addView(bodyWrap, new LinearLayout.LayoutParams(MP, WC));

        // 4. 无底线动态双胶囊底栏
        LinearLayout footer = hRow(act); footer.setPadding(theme.dp(22), theme.dp(8), theme.dp(18), theme.dp(16));
        LinearLayout statusWrap = hRow(act);
        View selDot = new View(act); selDot.setBackground(ovalBg(accentInk)); selDot.setVisibility(View.GONE);
        statusWrap.addView(selDot, lp(theme.dp(6), theme.dp(6), 0, 0, theme.dp(6), 0));
        TextView statusTv = makeText(act, theme, 12f, false, theme.fgMuted);
        statusTv.setSingleLine(true); statusTv.setEllipsize(TextUtils.TruncateAt.END);
        statusWrap.addView(statusTv, new LinearLayout.LayoutParams(0, WC, 1f));
        LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(0, WC, 1f); swlp.rightMargin = theme.dp(10);
        footer.addView(statusWrap, swlp);

        TextView copyBtn = makePillButton(act, theme, NativeTheme.t("复制全文"), softFill, theme.fg, 13f, 15, 36);
        copyBtn.setOnClickListener(v -> {
            String picked = selectedOrAll(reader, text); reader.clearFocus(); dlg.dismiss();
            if (onCopy != null && !picked.isEmpty()) onCopy.accept(picked, NativeTheme.t("已选文字"));
        });
        footer.addView(copyBtn, lp(WC, theme.dp(36), 0, 0, theme.dp(8), 0));

        TextView quoteBtn = makePillButton(act, theme, NativeTheme.t("引用整段"), accentFill, accentOn, 13f, 16, 36);
        quoteBtn.setOnClickListener(v -> {
            String picked = selectedOrAll(reader, text); reader.clearFocus(); dlg.dismiss();
            if (onQuote != null && !picked.isEmpty()) onQuote.accept(picked);
        });
        footer.addView(quoteBtn, new LinearLayout.LayoutParams(WC, theme.dp(36)));
        card.addView(footer, new LinearLayout.LayoutParams(MP, WC));
        dlg.setOnDismissListener(d -> reader.clearFocus());

        selDotRef[0] = selDot; refs[0] = statusTv; refs[1] = copyBtn; refs[2] = quoteBtn;
        syncSelectionUi.accept(target.hasAnchor() ? countSelectedChars(text, target.selStart(), target.selEnd()) : 0);

        selectAllBtn.setOnClickListener(v -> {
            reader.requestFocus(); reader.selectAll();
            syncSelectionUi.accept(countSelectedChars(reader.getText(), reader.getSelectionStart(), reader.getSelectionEnd()));
        });
        wireSelectionMenu(reader, text, dlg, onQuote);

        attachAndShow(act, dlg, card, theme, dm, bottomSheet);
        if (target.hasAnchor()) scheduleInitialAnchor(scroller, reader, target, theme.dp(18), syncSelectionUi);
    }

    private static void scheduleInitialAnchor(
        ScrollView scroller, SelectReaderEditText reader, MessageQuoteAnchor.Target target,
        int topMarginPx, IntConsumer syncSelectionUi
    ) {
        final boolean[] applied = new boolean[1];
        Runnable apply = () -> {
            Layout layout = reader.getLayout();
            if (applied[0] || !reader.isAttachedToWindow() || layout == null || scroller.getHeight() <= 0) return;
            applied[0] = true;
            int s = Math.max(0, Math.min(reader.length(), target.selStart()));
            int e = Math.max(s, Math.min(reader.length(), target.selEnd()));
            if (e > s) {
                reader.requestFocus();
                reader.setSelection(s, e);
                syncSelectionUi.accept(countSelectedChars(reader.getText(), s, e));
            }
            int padTop = reader.getTotalPaddingTop();
            int lineTop = padTop + layout.getLineTop(layout.getLineForOffset(s));
            int lineBottom = padTop + layout.getLineBottom(layout.getLineForOffset(Math.max(s, e - 1)));
            int targetY = MessageQuoteAnchor.computeScrollY(
                lineTop, lineBottom, scroller.getHeight(), reader.getHeight(), topMarginPx);
            scroller.scrollTo(0, targetY);
            scroller.post(() -> { if (scroller.isAttachedToWindow()) scroller.scrollTo(0, targetY); });
        };
        reader.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                if (!applied[0]) apply.run();
                if (applied[0] || !reader.isAttachedToWindow()) {
                    ViewTreeObserver cur = reader.getViewTreeObserver();
                    if (cur.isAlive()) cur.removeOnGlobalLayoutListener(this);
                }
            }
        });
        reader.post(apply);
    }

    static void softenDialogBackdrop(Window w, NativeTheme theme) {
        if (w == null || theme == null) return;
        SkinRules r = theme.tokens.rules;
        w.setDimAmount(theme.dark ? 0.42f : ((r.isMinimal() || r.isCrispMono()) ? 0.18f : 0.20f));
    }

    public static boolean useBottomSheetLayout(int screenWidthPx, float density) {
        return screenWidthPx > 0 && density > 0f && (screenWidthPx / density) < 600f;
    }
    public static int computeMaxScrollBodyHeightPx(int screenHeightPx, float density, boolean bottomSheet) {
        float d = density > 0f ? density : 1f; int minH = Math.round(160f * d);
        if (screenHeightPx <= 0) return Math.round(360f * d);
        int reserved = Math.round((bottomSheet ? 150f : 168f) * d);
        return Math.max(minH, Math.min(Math.round(screenHeightPx * (bottomSheet ? 0.56f : 0.52f)), Math.max(minH, screenHeightPx - reserved)));
    }
    public static int countSelectedChars(CharSequence text, int selStart, int selEnd) {
        if (text == null || selStart < 0 || selEnd < 0 || selStart == selEnd) return 0;
        int s = Math.max(0, Math.min(text.length(), Math.min(selStart, selEnd)));
        int e = Math.max(0, Math.min(text.length(), Math.max(selStart, selEnd)));
        return s >= e ? 0 : text.subSequence(s, e).toString().trim().length();
    }
    public static String collectMessageText(List<UiBlock> blocks, String msgId) { return MessageQuoteAnchor.collectMessageText(blocks, msgId); }
    public static MessageQuoteAnchor.Target resolveAnchor(List<UiBlock> blocks, String msgId, String blockId, int charOff) { return MessageQuoteAnchor.resolve(blocks, msgId, blockId, charOff); }
    private static int resolveCardSurfaceColor(NativeTheme theme) {
        if (theme.dark) return theme.tokens.bg2;
        return (theme.tokens.rules.isCrispMono() || theme.tokens.rules.isMinimal()) ? 0xFFFFFFFF : theme.bg;
    }

    private static void applyCardSurface(View card, NativeTheme theme, int bgColor, boolean bottomSheet) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        float radius = theme.dpF(bottomSheet ? 24f : 26f);
        if (bottomSheet) gd.setCornerRadii(new float[] { radius, radius, radius, radius, 0f, 0f, 0f, 0f });
        else gd.setCornerRadius(radius);
        gd.setStroke(theme.borderPx(1f), ThemeTokens.withAlpha(theme.fg, theme.dark ? 0x1F : 0x12));
        card.setBackground(gd);
        if (!bottomSheet) ThemeDialogHelper.applyLowElevation(card, theme.dpF(12f), SkinVisuals.cardShadowColor(theme.tokens.rules, theme.dark));
    }

    private static void attachAndShow(
        Activity act, Dialog dlg, View card, NativeTheme theme, DisplayMetrics dm, boolean bottomSheet
    ) {
        FrameLayout outer = new FrameLayout(act);
        outer.setClipChildren(false); outer.setClipToPadding(false);
        if (bottomSheet) {
            outer.addView(card, new FrameLayout.LayoutParams(MP, WC, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
            dlg.setContentView(outer);
            ThemeDialogHelper.prepareBottomSheetDialog(dlg, theme.dark ? 0.44f : 0.24f);
            ThemeDialogHelper.applyBottomSheetInsets(card);
        } else {
            int cardW = Math.min(Math.round(dm.widthPixels * 0.86f), theme.dp(540)), m = theme.dp(16);
            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(cardW, WC, Gravity.CENTER);
            clp.setMargins(m, m, m, m); outer.addView(card, clp); dlg.setContentView(outer);
            Window w = dlg.getWindow();
            if (w != null) { w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT)); w.setLayout(WC, WC); w.setGravity(Gravity.CENTER); softenDialogBackdrop(w, theme); }
        }
        suppressDialogIme(dlg.getWindow());
        ThemeDialogHelper.showZeroAnim(dlg);
        UiToast.bindDialog(dlg);
    }

    /** 选字浮窗禁止绑定输入法，避免长按选词/复制时系统软键盘弹出。 */
    static void suppressDialogIme(Window w) {
        if (w == null) return;
        w.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
    }

    private static void hideActivityIme(Activity act) {
        View focus = act.getCurrentFocus();
        for (ViewParent p = focus != null ? focus.getParent() : null; p != null; p = p.getParent()) {
            if (p instanceof ComposerView cv) { cv.clearIdleFocus(); break; }
        }
        if (focus != null && focus.hasFocus()) focus.clearFocus();
        View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
        InputMethodManager imm = act.getSystemService(InputMethodManager.class);
        if (imm != null && (focus != null || decor != null)) {
            imm.hideSoftInputFromWindow((focus != null ? focus : decor).getWindowToken(), 0);
        }
    }

    private static SelectReaderEditText makeReaderEdit(
        Context ctx, NativeTheme theme, int accentInk, String text, IntConsumer syncSelectionUi
    ) {
        SelectReaderEditText reader = new SelectReaderEditText(ctx, syncSelectionUi);
        reader.setBackground(null);
        reader.setPadding(theme.dp(22), theme.dp(10), theme.dp(22), theme.dp(22));
        reader.setTextColor(theme.fg);
        reader.setHighlightColor(ThemeTokens.withAlpha(accentInk, theme.dark ? 0x4D : 0x33));
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cur = new GradientDrawable();
            cur.setShape(GradientDrawable.RECTANGLE); cur.setColor(accentInk);
            cur.setSize(Math.max(2, Math.round(2f * theme.density)), -1);
            reader.setTextCursorDrawable(cur);
        }
        reader.setTypeface(theme.readTypeface);
        reader.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(theme.bodySp));
        reader.setLineSpacing(theme.dpF(4f), 1.28f);
        reader.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        reader.setShowSoftInputOnFocus(false); reader.setCursorVisible(true); reader.setText(text);
        reader.setFilters(new InputFilter[] { (source, start, end, dest, dstart, dend) -> dest.subSequence(dstart, dend) });
        return reader;
    }

    private static void wireSelectionMenu(EditText reader, String text, Dialog dlg, Consumer<String> onQuote) {
        reader.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                menu.add(Menu.NONE, MENU_ID_QUOTE, 0, NativeTheme.t("引用"))
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
                return true;
            }
            @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) { return false; }
            @Override public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                if (item.getItemId() != MENU_ID_QUOTE) return false;
                String picked = selectedOrAll(reader, text);
                mode.finish();
                dlg.dismiss();
                if (onQuote != null && !picked.isEmpty()) onQuote.accept(picked);
                return true;
            }
            @Override public void onDestroyActionMode(ActionMode mode) {}
        });
    }

    private static ImageView makeCloseButton(Context ctx, NativeTheme theme, int bgColor, Runnable onClose) {
        ImageView closeBtn = new ImageView(ctx);
        closeBtn.setBackground(ovalBg(bgColor));
        int pad = theme.dp(7);
        closeBtn.setPadding(pad, pad, pad, pad);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeBtn.setContentDescription(NativeTheme.t("关闭"));
        closeBtn.setClickable(true); closeBtn.setFocusable(true); closeBtn.setStateListAnimator(null);
        ThemeIcons.applyTo(closeBtn, "ic_close", theme.fgSub);
        closeBtn.setOnClickListener(v -> onClose.run());
        return closeBtn;
    }

    private static LinearLayout hRow(Context ctx) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.HORIZONTAL); ll.setGravity(Gravity.CENTER_VERTICAL);
        return ll;
    }

    private static LinearLayout.LayoutParams lp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h); p.setMargins(l, t, r, b); return p;
    }

    private static GradientDrawable pillBg(int color, float radiusPx) {
        GradientDrawable gd = new GradientDrawable(); gd.setColor(color); gd.setCornerRadius(radiusPx); return gd;
    }

    private static GradientDrawable ovalBg(int color) {
        GradientDrawable gd = new GradientDrawable(); gd.setShape(GradientDrawable.OVAL); gd.setColor(color); return gd;
    }

    private static TextView makeText(Context ctx, NativeTheme theme, float sp, boolean bold, int color) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false); tv.setTextColor(color);
        tv.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp));
        return tv;
    }

    private static TextView makePillButton(
        Context ctx, NativeTheme theme, String label, int bgColor, int fgColor, float sp, int padHDp, int minHDp
    ) {
        TextView btn = makeText(ctx, theme, sp, true, fgColor);
        btn.setText(label); btn.setGravity(Gravity.CENTER); btn.setSingleLine(true);
        btn.setMinHeight(theme.dp(minHDp));
        int ph = theme.dp(padHDp); btn.setPadding(ph, 0, ph, 0);
        btn.setBackground(pillBg(bgColor, theme.dpF(999f)));
        btn.setClickable(true); btn.setFocusable(true); btn.setStateListAnimator(null);
        return btn;
    }

    private static String selectedOrAll(EditText reader, String fallback) {
        int a = reader.getSelectionStart(), b = reader.getSelectionEnd();
        CharSequence cs = reader.getText();
        if (cs != null && a >= 0 && b >= 0 && a != b) {
            int s = Math.min(a, b), e = Math.min(cs.length(), Math.max(a, b));
            String sub = s < e ? cs.subSequence(s, e).toString().trim() : "";
            if (!sub.isEmpty()) return sub;
        }
        return fallback;
    }

    private static final class MaxHeightScrollView extends ScrollView {
        private final int maxHeightPx;
        MaxHeightScrollView(Context ctx, int maxHeightPx) { super(ctx); this.maxHeightPx = maxHeightPx; }
        @Override protected void onMeasure(int ws, int hs) {
            super.onMeasure(ws, maxHeightPx > 0 ? MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST) : hs);
        }
    }

    private static final class SelectReaderEditText extends EditText {
        private final IntConsumer onSelectionCountChanged;
        SelectReaderEditText(Context ctx, IntConsumer cb) { super(ctx); this.onSelectionCountChanged = cb; }
        @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) { return null; }
        @Override public boolean onTextContextMenuItem(int id) {
            if (id == android.R.id.cut || id == android.R.id.paste || id == android.R.id.pasteAsPlainText) return false;
            return super.onTextContextMenuItem(id);
        }
        @Override protected void onSelectionChanged(int selStart, int selEnd) {
            super.onSelectionChanged(selStart, selEnd);
            if (onSelectionCountChanged != null) onSelectionCountChanged.accept(countSelectedChars(getText(), selStart, selEnd));
        }
    }
}
