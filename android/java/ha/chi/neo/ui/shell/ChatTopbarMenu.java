package ha.chi.neo.ui.shell;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 顶栏右侧工具条（1:1 对齐主力 #tb-pins + #tb-tools + #btn-more）：
 * 支持 files / term / web / new 四键的常驻/收起/隐藏与排序同步，及回底按钮与顶部状态胶囊。
 */
final class ChatTopbarMenu {
    static final int JUMP_END_GAP_DP = 16;
    static final int JUMP_BOTTOM_MARGIN_DP = 14;
    static final List<String> DEFAULT_ORDER = List.of("files", "term", "web", "new");

    private final LinearLayout pinsStrip;
    private final LinearLayout toolsStrip;
    private final Map<String, ImageView> buttons = new LinkedHashMap<>();
    private final ImageView filesBtn, termBtn, webBtn, newBtn, moreBtn;
    private Runnable fileAction, terminalAction, browserAction, newChatAction;
    private boolean filesOpen, docked, expanded;
    private int lastWidthPx;
    private NativeTheme theme;
    private List<String> cfgOrder = DEFAULT_ORDER;
    private Set<String> cfgPin = Set.of();
    private Set<String> cfgOff = Set.of();

    ChatTopbarMenu(
        Context ctx,
        NativeTheme theme,
        LinearLayout topBar,
        Runnable onNewChat,
        Runnable onOpenThemePicker,
        Runnable onOpenContextUsage,
        Runnable onOpenSessionInfo,
        Runnable onReload
    ) {
        this.theme = theme;
        this.newChatAction = onNewChat;

        pinsStrip = new LinearLayout(ctx);
        pinsStrip.setOrientation(LinearLayout.HORIZONTAL);
        pinsStrip.setGravity(Gravity.CENTER_VERTICAL);
        topBar.addView(pinsStrip, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        toolsStrip = new LinearLayout(ctx);
        toolsStrip.setOrientation(LinearLayout.HORIZONTAL);
        toolsStrip.setGravity(Gravity.CENTER_VERTICAL);
        topBar.addView(toolsStrip, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        filesBtn = makeIconBtn(ctx, theme, "ic_folder", NativeTheme.t("浏览文件"), 34, 34, 7, () -> {
            if (fileAction != null) fileAction.run();
        });
        termBtn = makeIconBtn(ctx, theme, "ic_term", NativeTheme.t("终端"), 34, 34, 7, () -> {
            if (terminalAction != null) terminalAction.run();
        });
        webBtn = makeIconBtn(ctx, theme, "ic_tool_web", NativeTheme.t("浏览器"), 34, 34, 7, () -> {
            if (browserAction != null) browserAction.run();
        });
        newBtn = makeIconBtn(ctx, theme, "ic_plus", NativeTheme.t("新建会话"), 34, 34, 7, () -> {
            if (newChatAction != null) newChatAction.run();
        });

        buttons.put("files", filesBtn);
        buttons.put("term", termBtn);
        buttons.put("web", webBtn);
        buttons.put("new", newBtn);

        moreBtn = makeIconBtn(ctx, theme, "ic_more_horiz", NativeTheme.t("展开工具"), 36, 34, 7, () -> setExpanded(!expanded));
        topBar.addView(moreBtn);

        // 每次打开软件或新开/切换会话默认收起为 ⋯；点开后保持展开，由用户手动点击收起
        this.expanded = shouldStartExpanded();
        toolsStrip.setVisibility(View.GONE);
        lastWidthPx = ctx.getResources().getDisplayMetrics().widthPixels;
        relayoutTools();
        syncMoreButtonVisual();
    }

    /** 顶栏工具条纯 JVM 契约：每次启动默认收起，不持久化展开态。 */
    public static boolean shouldStartExpanded() { return false; }

    /** 顶栏工具条纯 JVM 契约：点开后保持展开由用户手动收起，仅在启动与新开/切换会话时复位关闭。 */
    public static boolean shouldAutoCollapseOnInteraction() { return false; }

    void setFileAction(Runnable action) { fileAction = action; relayoutTools(); }
    void setTerminalAction(Runnable action) { terminalAction = action; relayoutTools(); }
    void setBrowserAction(Runnable action) { browserAction = action; relayoutTools(); }

    void setDocked(boolean nextDocked) {
        if (this.docked == nextDocked) return;
        this.docked = nextDocked;
        relayoutTools();
    }

    void applyConfig(List<String> order, List<String> pin, List<String> off) {
        List<String> nextOrder = new ArrayList<>();
        if (order != null) for (String k : order) if (buttons.containsKey(k) && !nextOrder.contains(k)) nextOrder.add(k);
        for (String k : DEFAULT_ORDER) if (!nextOrder.contains(k)) nextOrder.add(k);
        Set<String> nextPin = new LinkedHashSet<>(), nextOff = new LinkedHashSet<>();
        if (pin != null) for (String k : pin) if (buttons.containsKey(k)) nextPin.add(k);
        if (off != null) for (String k : off) if (buttons.containsKey(k)) nextOff.add(k);
        cfgOrder = List.copyOf(nextOrder); cfgPin = Set.copyOf(nextPin); cfgOff = Set.copyOf(nextOff);
        relayoutTools();
    }

    private boolean isAvailable(String key) {
        return switch (key) {
            case "files" -> fileAction != null;
            case "term" -> terminalAction != null;
            case "web" -> browserAction != null;
            case "new" -> newChatAction != null;
            default -> false;
        };
    }

    private void relayoutTools() {
        pinsStrip.removeAllViews();
        toolsStrip.removeAllViews();
        int foldCount = 0;
        for (String key : cfgOrder) {
            ImageView btn = buttons.get(key);
            if (btn == null) continue;
            boolean off = cfgOff.contains(key) || !isAvailable(key);
            boolean pinned = cfgPin.contains(key) && !off;
            // 主力 style.css:1246 — 宽屏常驻左栏时隐藏收起区里的「新建」，常驻到 #tb-pins 时仍保留
            boolean hiddenByDock = docked && "new".equals(key) && !pinned;
            if (off || hiddenByDock) continue;
            if (pinned) pinsStrip.addView(btn);
            else { toolsStrip.addView(btn); foldCount++; }
        }
        pinsStrip.setVisibility(pinsStrip.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        moreBtn.setVisibility(foldCount > 0 ? View.VISIBLE : View.GONE);
        toolsStrip.setVisibility(foldCount > 0 && expanded ? View.VISIBLE : View.GONE);
        syncGap(lastWidthPx);
    }

    void syncGap(int widthPx) {
        if (theme == null) return;
        lastWidthPx = widthPx;
        boolean compact = widthPx > 0 && widthPx <= theme.dp(420);
        int gapPx = theme.dp(compact ? 2 : 6);
        int moreW = theme.dp(compact ? 34 : 36);
        if (moreBtn.getLayoutParams() instanceof LinearLayout.LayoutParams mlp && mlp.width != moreW) {
            mlp.width = moreW;
            moreBtn.setLayoutParams(mlp);
        }
        for (int i = 0; i < pinsStrip.getChildCount(); i++) setStartMargin(pinsStrip.getChildAt(i), i == 0 ? 0 : gapPx);
        boolean hasPins = pinsStrip.getChildCount() > 0;
        for (int i = 0; i < toolsStrip.getChildCount(); i++) setStartMargin(toolsStrip.getChildAt(i), (i == 0 && !hasPins) ? 0 : gapPx);
        setStartMargin(moreBtn, (hasPins || (expanded && toolsStrip.getChildCount() > 0)) ? gapPx : 0);
    }

    private static void setStartMargin(View v, int marginPx) {
        if (v != null && v.getLayoutParams() instanceof LinearLayout.LayoutParams lp
                && lp.getMarginStart() != marginPx) {
            lp.setMarginStart(marginPx);
            v.setLayoutParams(lp);
        }
    }

    void setFilesOpen(boolean open) {
        if (filesOpen == open) return;
        filesOpen = open;
        filesBtn.setSelected(open);
        ThemeIcons.applyTo(filesBtn, "ic_folder", open ? theme.accent : theme.fgSub);
    }

    boolean isExpanded() { return expanded; }

    boolean collapse() {
        if (!expanded) return false;
        setExpanded(false);
        return true;
    }

    void setExpanded(boolean open) {
        if (this.expanded == open) return;
        this.expanded = open;
        toolsStrip.setVisibility(open && toolsStrip.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        syncGap(lastWidthPx);
        syncMoreButtonVisual();
    }

    void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        this.theme = nextTheme;
        ThemeIcons.applyTo(filesBtn, "ic_folder", filesOpen ? theme.accent : theme.fgSub);
        ThemeIcons.applyTo(termBtn, "ic_term", theme.fgSub);
        ThemeIcons.applyTo(webBtn, "ic_tool_web", theme.fgSub);
        ThemeIcons.applyTo(newBtn, "ic_plus", theme.fgSub);
        setBtnDesc(filesBtn, NativeTheme.t("浏览文件"));
        setBtnDesc(termBtn, NativeTheme.t("终端"));
        setBtnDesc(webBtn, NativeTheme.t("浏览器"));
        setBtnDesc(newBtn, NativeTheme.t("新建会话"));
        syncMoreButtonVisual();
    }

    private static void setBtnDesc(View v, String desc) {
        v.setContentDescription(desc);
        v.setTooltipText(desc);
    }

    private void syncMoreButtonVisual() {
        if (theme == null) return;
        if (expanded) {
            ThemeIcons.applyTo(moreBtn, "ic_chev_down", theme.fgSub);
            moreBtn.setRotation(moreBtn.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? 90f : -90f);
        } else {
            ThemeIcons.applyTo(moreBtn, "ic_more_horiz", theme.fgSub);
            moreBtn.setRotation(0f);
        }
        String desc = NativeTheme.t(expanded ? "收起工具" : "展开工具");
        moreBtn.setContentDescription(desc); moreBtn.setTooltipText(desc);
    }

    static ImageView makeIconBtn(
        Context ctx, NativeTheme theme, String icon, String desc,
        int wDp, int hDp, int padDp, Runnable onClick
    ) {
        ImageView iv = new ImageView(ctx);
        int pad = theme.dp(padDp);
        iv.setLayoutParams(new LinearLayout.LayoutParams(theme.dp(wDp), theme.dp(hDp)));
        iv.setPadding(pad, pad, pad, pad);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setContentDescription(desc);
        iv.setTooltipText(desc);
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setStateListAnimator(null);
        ThemeIcons.applyTo(iv, icon, theme.fgSub);
        iv.setOnClickListener(v -> { if (onClick != null) onClick.run(); });
        return iv;
    }

    static final class JumpBottomHelper {
        final FrameLayout button;
        private final ImageView icon;
        private final View badgeDot;
        private final GradientDrawable bg = new GradientDrawable();
        private final GradientDrawable dotBg = new GradientDrawable();
        private boolean lastLatest;

        JumpBottomHelper(Context ctx, NativeTheme theme, Runnable onJumpBottom) {
            button = new FrameLayout(ctx);
            button.setVisibility(View.GONE);
            button.setClickable(true);
            button.setFocusable(true);
            button.setStateListAnimator(null);
            button.setContentDescription(NativeTheme.t("回到底部"));
            button.setBackground(bg);
            button.setOnClickListener(v -> { if (onJumpBottom != null) onJumpBottom.run(); });

            icon = new ImageView(ctx);
            icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            button.addView(icon, new FrameLayout.LayoutParams(theme.dp(20), theme.dp(20), Gravity.CENTER));

            dotBg.setShape(GradientDrawable.OVAL);
            badgeDot = new View(ctx);
            badgeDot.setBackground(dotBg);
            badgeDot.setVisibility(View.GONE);
            FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(theme.dp(9), theme.dp(9), Gravity.TOP | Gravity.END);
            dotLp.topMargin = theme.dp(2);
            dotLp.rightMargin = theme.dp(2);
            button.addView(badgeDot, dotLp);
        }

        void attachTo(FrameLayout host, NativeTheme theme) {
            int jSize = theme.dp(40);
            FrameLayout.LayoutParams jlp = new FrameLayout.LayoutParams(jSize, jSize, Gravity.BOTTOM | Gravity.END);
            jlp.setMargins(0, 0, theme.dp(JUMP_END_GAP_DP), theme.dp(JUMP_BOTTOM_MARGIN_DP));
            host.addView(button, jlp);
        }

        void setVisible(boolean visible) {
            int next = visible ? View.VISIBLE : View.GONE;
            if (button.getVisibility() != next) button.setVisibility(next);
        }

        void setLatestMode(boolean latestMode) {
            if (latestMode != lastLatest) {
                lastLatest = latestMode;
                badgeDot.setVisibility(latestMode ? View.VISIBLE : View.GONE);
                button.setContentDescription(NativeTheme.t(latestMode ? "回到最新" : "回到底部"));
            }
        }

        void applyMargins(int rightMarginPx, int bottomMarginPx, boolean inMeasure) {
            if (!(button.getLayoutParams() instanceof FrameLayout.LayoutParams jlp)) return;
            if (jlp.rightMargin != rightMarginPx || jlp.bottomMargin != bottomMarginPx) {
                jlp.rightMargin = rightMarginPx;
                jlp.bottomMargin = bottomMarginPx;
                if (!inMeasure) button.setLayoutParams(jlp);
            }
        }

        void applyTheme(NativeTheme theme) {
            button.setContentDescription(NativeTheme.t(lastLatest ? "回到最新" : "回到底部"));
            ThemeDialogHelper.applyLightShadow(button, 0f, SkinVisuals.jumpBottomShadowColor(theme.dark));
            bg.setColor(theme.tokens.bg2);
            bg.setCornerRadius(theme.dpF(20f));
            bg.setStroke(theme.borderPx(1f), theme.tokens.border);
            ThemeIcons.applyTo(icon, "ic_arrow_down", theme.fg);
            dotBg.setColor(theme.accent);
            dotBg.setStroke(Math.max(1, theme.dp(2)), theme.tokens.bg2);
        }
    }

    static final class BannerHelper {
        final TextView view;
        private final GradientDrawable bg = new GradientDrawable();
        private final BannerDebounce debounce = new BannerDebounce();
        private final Handler uiHandler;
        private final Runnable tick;
        private int lastMode = -1;
        private String lastText = "";
        private boolean lastClickable;

        BannerHelper(Context ctx, NativeTheme theme, Handler uiHandler, Runnable tick, Runnable onRetry) {
            this.uiHandler = uiHandler;
            this.tick = tick;
            view = new TextView(ctx);
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
            view.setTypeface(theme.uiTypeface);
            view.setIncludeFontPadding(false);
            view.setGravity(Gravity.CENTER);
            view.setPadding(theme.dp(14), theme.dp(6), theme.dp(14), theme.dp(6));
            view.setElevation(0f);
            view.setVisibility(View.GONE);
            view.setClickable(false);
            view.setEnabled(false);
            view.setBackground(bg);
            view.setOnClickListener(v -> { if (lastClickable && onRetry != null) onRetry.run(); });
        }

        void attachTo(FrameLayout host, NativeTheme theme) {
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            blp.topMargin = theme.dp(10);
            host.addView(view, blp);
        }

        void reset() { uiHandler.removeCallbacks(tick); debounce.reset(); }

        static int resolveRawBannerMode(
            boolean hasError, boolean loadingOlder, boolean loadingInitial, boolean blocksEmpty, boolean closedSession
        ) {
            if (hasError) return BannerDebounce.MODE_ERROR;
            if (closedSession) return BannerDebounce.MODE_GONE;
            if (loadingOlder) return BannerDebounce.MODE_LOADING_OLDER;
            if (!loadingInitial && blocksEmpty) return BannerDebounce.MODE_EMPTY;
            return BannerDebounce.MODE_GONE;
        }

        void update(ChatState s, NativeTheme theme) {
            if (s == null) return;
            uiHandler.removeCallbacks(tick);
            boolean hasError = !s.error().isEmpty();
            String errorText = hasError ? NativeTheme.f("加载失败：{0}（点此重试）", s.error()) : "";
            boolean closed = s.sessionId().isEmpty() && s.title().isEmpty();
            boolean welcome = theme.tokens.rules.isMinimal() && !theme.dark && s.isBlankNewConversation();
            int rawMode = resolveRawBannerMode(
                hasError, s.loadingOlder(), s.loadingInitial(), s.blocks().isEmpty(), closed || welcome);

            BannerDebounce.Decision decision = debounce.update(rawMode, SystemClock.uptimeMillis());
            int visibleMode = decision.visibleMode();
            String bannerText = visibleMode == BannerDebounce.MODE_ERROR ? errorText
                : visibleMode == BannerDebounce.MODE_LOADING_OLDER ? NativeTheme.t("正在加载更早历史…")
                : visibleMode == BannerDebounce.MODE_EMPTY ? NativeTheme.t("该会话暂无消息记录") : "";
            int bannerColor = visibleMode == BannerDebounce.MODE_ERROR ? theme.errColor
                : visibleMode == BannerDebounce.MODE_EMPTY ? theme.fgMuted : theme.fgSub;
            boolean clickable = visibleMode == BannerDebounce.MODE_ERROR;

            if (visibleMode != lastMode || !bannerText.equals(lastText) || clickable != lastClickable) {
                lastMode = visibleMode;
                lastText = bannerText;
                lastClickable = clickable;
                view.setClickable(clickable);
                view.setEnabled(clickable);
                if (visibleMode == BannerDebounce.MODE_GONE) {
                    view.setVisibility(View.GONE);
                } else {
                    view.setText(bannerText);
                    view.setTextColor(bannerColor);
                    view.setVisibility(View.VISIBLE);
                }
            }
            if (decision.nextCheckDelayMs() > 0L) uiHandler.postDelayed(tick, decision.nextCheckDelayMs());
        }

        void applyTheme(NativeTheme theme, int strokePx, int strokeColor) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
            view.setTypeface(theme.uiTypeface);
            bg.setColor(theme.tokens.bg2);
            bg.setCornerRadius(theme.dpF(16f));
            bg.setStroke(strokePx, strokeColor);
        }
    }
}
