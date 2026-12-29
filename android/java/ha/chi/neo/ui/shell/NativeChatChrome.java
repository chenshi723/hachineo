package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.LiveStatusQueries;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SpinRingDrawable;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiSessionTitles;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.IsolatedTextView;
import ha.chi.neo.ui.widgets.LivenessDotsView;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * 原生聊天页外框 Chrome 视图（≤ 360 行，工具条/回底钮/胶囊防抖拆入 ChatTopbarMenu）：
 * - 自适应顶栏（求索透明底边 + 安全区对齐左栏、运行态绿点副标题、#ctxbar）；
 * - 悬浮顶部胶囊、40×40dp 回底圆钮与 selectionBar。
 */
public final class NativeChatChrome {
    public static final int SUBTITLE_TOP_GAP_DP = 2;
    public static final float SUBTITLE_LINE_HEIGHT_MULT = 1.4f;
    private static final Map<View, NativeChatChrome> BY_ROOT =
        Collections.synchronizedMap(new WeakHashMap<>());

    private final Activity act;
    private final View root;
    private NativeTheme theme;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private final LinearLayout topBar;
    private final TopbarChromeDrawable topbarDrawable;
    private final ChatTopbarMenu topbarMenu;
    private final ChatTopbarMenu.JumpBottomHelper jumpBottom;
    private final ChatTopbarMenu.BannerHelper banner;
    private final NativeContextBarView contextBarView;
    private final ImageView menuBtn;
    private final IsolatedTextView titleView;
    private final View subDot;
    private final GradientDrawable subDotBg = new GradientDrawable();
    private final IsolatedTextView subtitleView;
    private NativeWelcomeHelper welcomeHelper;
    private final LinearLayout selectionBar;
    private final ImageView selCopyBtn, selQuoteBtn, selClearBtn;
    private Runnable onQuoteSelection;
    private final GradientDrawable selBg = new GradientDrawable();

    private ChatState lastChromeState;
    private LiveStatusModels.LiveSnapshot liveSnapshot = LiveStatusModels.LiveSnapshot.EMPTY;
    private String trackedRunId = "";
    private long lastViewGen = -1L;
    private boolean destroyed, hasPendingPerm, docked, lastSubDotVisible, overlayCovered;
    private final Runnable bannerTick = () -> {
        if (!destroyed && lastChromeState != null) applyBannerMode(lastChromeState);
    };
    private String lastTitle, lastSub;
    private String pageOverrideId = "", pageOverrideTitle = "", pageOverrideSub = "";
    private Runnable onCloseCenterPage;
    private int lastSubColor, lastLeftInset, lastTopInset, lastRightInset;

    NativeChatChrome(
        Activity act, NativeTheme theme, LinearLayout root,
        Runnable onBack, Runnable onNewChat, Runnable onOpenThemePicker,
        Runnable onOpenContextUsage, Runnable onOpenSessionInfo, Runnable onReload,
        Runnable onRetry, Runnable onJumpBottom, Runnable onCopySelection, Runnable onClearSelection
    ) {
        this.act = act;
        this.root = root;
        this.theme = theme;
        BY_ROOT.put(root, this);

        topBar = new LinearLayout(act);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topbarDrawable = new TopbarChromeDrawable(theme);
        root.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        menuBtn = ChatTopbarMenu.makeIconBtn(act, theme, "ic_menu", NativeTheme.t("打开菜单"), 38, 34, 7, () -> {
            if (docked && !pageOverrideId.isEmpty() && onCloseCenterPage != null) onCloseCenterPage.run();
            else if (onBack != null) onBack.run();
        });
        topBar.addView(menuBtn);

        LinearLayout titleCol = new LinearLayout(act);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tcp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tcp.leftMargin = theme.dp(2);
        tcp.rightMargin = theme.dp(4);
        topBar.addView(titleCol, tcp);

        titleView = makeHeaderLine(theme.uiSp(15f));
        titleView.setTypeface(theme.uiBoldTypeface);
        titleCol.addView(titleView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, singleLineHeightPx(titleView, 1f)));
        LinearLayout subRow = new LinearLayout(act);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srLp.topMargin = theme.dp(SUBTITLE_TOP_GAP_DP);
        titleCol.addView(subRow, srLp);
        subDotBg.setShape(GradientDrawable.OVAL);
        subDot = new View(act);
        subDot.setBackground(subDotBg);
        subDot.setVisibility(View.GONE);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(theme.dp(6), theme.dp(6));
        dotLp.rightMargin = theme.dp(5);
        subRow.addView(subDot, dotLp);
        subtitleView = makeHeaderLine(theme.uiSp(11.5f));
        subtitleView.setIncludeFontPadding(true); subtitleView.setLineSpacing(0f, SUBTITLE_LINE_HEIGHT_MULT); subtitleView.setTypeface(theme.uiTypeface);
        subRow.addView(subtitleView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, singleLineHeightPx(subtitleView, SUBTITLE_LINE_HEIGHT_MULT)));

        topbarMenu = new ChatTopbarMenu(
            act, theme, topBar, onNewChat, onOpenThemePicker, onOpenContextUsage, onOpenSessionInfo, onReload);
        topBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l;
            if (w > 0 && w != (or - ol)) syncTopbarGeometry();
        });
        jumpBottom = new ChatTopbarMenu.JumpBottomHelper(act, theme, onJumpBottom);
        banner = new ChatTopbarMenu.BannerHelper(act, theme, uiHandler, bannerTick, onRetry);

        contextBarView = new NativeContextBarView(act, theme);
        root.addView(contextBarView, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        selectionBar = new LinearLayout(act);
        selectionBar.setOrientation(LinearLayout.HORIZONTAL);
        selectionBar.setGravity(Gravity.CENTER_VERTICAL);
        selectionBar.setPadding(theme.dp(10), theme.dp(6), theme.dp(10), theme.dp(6));
        selectionBar.setElevation(0f);
        selectionBar.setVisibility(View.GONE);
        selectionBar.setBackground(selBg);

        selCopyBtn = ChatTopbarMenu.makeIconBtn(act, theme, "ic_copy", UiCopy.copy(), 36, 36, 8, onCopySelection);
        selQuoteBtn = ChatTopbarMenu.makeIconBtn(act, theme, "ic_tool_msg", NativeTheme.t("引用"), 36, 36, 8, () -> { if (onQuoteSelection != null) onQuoteSelection.run(); });
        selClearBtn = ChatTopbarMenu.makeIconBtn(act, theme, "ic_close", UiCopy.cancel(), 36, 36, 8, onClearSelection);
        LinearLayout.LayoutParams sclp = new LinearLayout.LayoutParams(theme.dp(36), theme.dp(36));
        sclp.leftMargin = theme.dp(6);
        selectionBar.addView(selCopyBtn); selectionBar.addView(selQuoteBtn, sclp); selectionBar.addView(selClearBtn, sclp);

        applyTopbarBackground();
        syncTopbarGeometry();
    }

    static void setDockedForHost(ViewGroup chatHost, boolean docked) {
        if (chatHost == null || chatHost.getChildCount() == 0) return;
        NativeChatChrome c = BY_ROOT.get(chatHost.getChildAt(0));
        if (c != null) c.setDocked(docked);
    }

    void setDocked(boolean docked) {
        if (this.docked == docked) return;
        this.docked = docked;
        topbarMenu.setDocked(docked);
        syncMenuBtnVisual();
        syncTopbarGeometry();
    }

    void setPageHeader(String pageId, String title, String sub, Runnable onClose) {
        this.pageOverrideId = pageId == null ? "" : pageId;
        this.pageOverrideTitle = title == null ? "" : title;
        this.pageOverrideSub = sub == null ? "" : sub;
        this.onCloseCenterPage = onClose;
        syncMenuBtnVisual();
        if (!pageOverrideId.isEmpty()) {
            contextBarView.setVisibility(View.GONE);
            subDot.setVisibility(View.GONE);
            UiMotion.setPulseRunning(subDot, false);
            lastSubDotVisible = false;
            lastTitle = pageOverrideTitle; titleView.setText(pageOverrideTitle);
            lastSub = pageOverrideSub; subtitleView.setText(pageOverrideSub);
            lastSubColor = theme.fgMuted; subtitleView.setTextColor(theme.fgMuted);
        } else if (lastChromeState != null) {
            renderChrome(lastChromeState);
        }
        syncTopbarGeometry();
    }

    private void syncMenuBtnVisual() {
        boolean showClosePage = docked && !pageOverrideId.isEmpty();
        menuBtn.setVisibility((!docked || showClosePage) ? View.VISIBLE : View.GONE);
        ThemeIcons.applyTo(menuBtn, showClosePage ? "ic_close" : "ic_menu", theme.fgSub);
        menuBtn.setContentDescription(NativeTheme.t(showClosePage ? "返回对话" : "打开菜单"));
    }

    private void applyTopbarBackground() {
        if (theme.tokens.rules.usePlainTopbarBg()) {
            topBar.setBackgroundColor(theme.bg);
        } else {
            topbarDrawable.applyTheme(theme);
            topBar.setBackground(topbarDrawable);
        }
    }

    private void syncTopbarGeometry() {
        int w = topBar.getWidth() > 0 ? topBar.getWidth() : act.getResources().getDisplayMetrics().widthPixels;
        boolean compact = w > 0 && w <= theme.dp(420);
        int padL = theme.dp((docked && pageOverrideId.isEmpty()) ? 16 : (compact ? 6 : 10)) + lastLeftInset;
        int padT = Math.max(0, lastTopInset - theme.dp(6));
        int padR = theme.dp(compact ? 6 : 10) + lastRightInset;
        int padB = theme.dp(2);
        if (topBar.getPaddingLeft() != padL || topBar.getPaddingTop() != padT
                || topBar.getPaddingRight() != padR || topBar.getPaddingBottom() != padB) {
            topBar.setPadding(padL, padT, padR, padB);
        }
        int menuW = theme.dp(compact ? 34 : 38);
        if (menuBtn.getLayoutParams() instanceof LinearLayout.LayoutParams mlp && mlp.width != menuW) {
            mlp.width = menuW;
            menuBtn.setLayoutParams(mlp);
        }
        if (topBar.getMinimumHeight() != 0) topBar.setMinimumHeight(0);
        topbarMenu.syncGap(w);
    }

    private IsolatedTextView makeHeaderLine(float sp) {
        IsolatedTextView tv = new IsolatedTextView(act);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setIncludeFontPadding(false);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        return tv;
    }

    public static int computeLockedLineHeightPx(int fmHeightPx, float fontSpacingPx, float textSizePx, float minLineMult) {
        int metric = Math.max(fmHeightPx, (int) Math.ceil(fontSpacingPx)), target = (int) Math.ceil(Math.max(0f, textSizePx) * Math.max(1f, minLineMult));
        return Math.max(1, Math.max(metric, target) + 2);
    }
    private static int singleLineHeightPx(IsolatedTextView tv, float minLineMult) {
        Paint.FontMetricsInt fm = tv.getPaint().getFontMetricsInt();
        return computeLockedLineHeightPx(fm.bottom - fm.top, tv.getPaint().getFontSpacing(), tv.getTextSize(), minLineMult);
    }
    private static void syncLockedLineHeight(IsolatedTextView tv, float minLineMult) {
        ViewGroup.LayoutParams lp = tv.getLayoutParams(); int h = singleLineHeightPx(tv, minLineMult);
        if (lp != null && lp.height != h) { lp.height = h; tv.setLayoutParams(lp); }
    }

    void attachOverlays(FrameLayout listHost) {
        welcomeHelper = new NativeWelcomeHelper(act, theme, listHost);
        banner.attachTo(listHost, theme);
        jumpBottom.attachTo(listHost, theme);

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        slp.bottomMargin = theme.dp(18);
        listHost.addView(selectionBar, slp);
    }

    public static boolean shouldAcceptViewGen(long incomingGen, long lastGen) { return incomingGen >= lastGen; }

    public static int computeReadingSidePad(int usableWidthPx, int maxReadWidthPx) {
        if (usableWidthPx <= 0 || maxReadWidthPx <= 0 || usableWidthPx <= maxReadWidthPx) return 0;
        return (usableWidthPx - maxReadWidthPx) / 2;
    }

    public static int computeJumpBottomRightMarginPx(int insetRightPx, int sidePadPx, int gapPx) {
        return Math.max(0, insetRightPx) + Math.max(0, sidePadPx) + Math.max(0, gapPx);
    }

    void applyLayoutInsets(int sidePad, int l, int t, int r, int b) { applyLayoutInsets(sidePad, l, t, r, b, false); }

    void applyLayoutInsets(int sidePad, int l, int t, int r, int b, boolean inMeasure) {
        int nl = Math.max(0, l), nt = Math.max(0, t), nr = Math.max(0, r), nb = Math.max(0, b);
        lastLeftInset = nl;
        lastTopInset = nt;
        lastRightInset = nr;
        syncTopbarGeometry();
        contextBarView.applyHorizontalInsets(nl, nr);
        if (welcomeHelper != null) welcomeHelper.applyInsets(nl + sidePad, nr + sidePad);
        int rm = computeJumpBottomRightMarginPx(nr, 0, theme.dp(ChatTopbarMenu.JUMP_END_GAP_DP));
        jumpBottom.applyMargins(rm, theme.dp(ChatTopbarMenu.JUMP_BOTTOM_MARGIN_DP) + nb, inMeasure);
        if (selectionBar.getLayoutParams() instanceof FrameLayout.LayoutParams slp) {
            int sbm = theme.dp(18) + nb;
            if (slp.bottomMargin != sbm) {
                slp.bottomMargin = sbm;
                if (!inMeasure) selectionBar.setLayoutParams(slp);
            }
        }
    }

    public static int resolveRawBannerMode(
        boolean hasError, boolean loadingOlder, boolean loadingInitial, boolean blocksEmpty, boolean closedSession
    ) {
        return ChatTopbarMenu.BannerHelper.resolveRawBannerMode(
            hasError, loadingOlder, loadingInitial, blocksEmpty, closedSession);
    }

    void setHasPendingPerm(boolean pending) { setLiveStatus(pending, liveSnapshot, trackedRunId); }

    void setLiveStatus(boolean pending, LiveStatusModels.LiveSnapshot snap, String trackedId) {
        LiveStatusModels.LiveSnapshot nextSnap = snap == null ? LiveStatusModels.LiveSnapshot.EMPTY : snap;
        String nextTracked = trackedId == null ? "" : trackedId;
        if (this.hasPendingPerm == pending && this.liveSnapshot == nextSnap && nextTracked.equals(this.trackedRunId)) return;
        this.hasPendingPerm = pending;
        this.liveSnapshot = nextSnap;
        this.trackedRunId = nextTracked;
        if (!destroyed && lastChromeState != null && pageOverrideId.isEmpty()) syncSubtitle(lastChromeState);
        if (!destroyed && lastChromeState != null && welcomeHelper != null) welcomeHelper.syncVisibility(theme, lastChromeState, hasPendingPerm, !liveSnapshot.runs().isEmpty());
    }

    void renderChrome(ChatState s) {
        if (destroyed || s == null || !shouldAcceptViewGen(s.viewGen(), lastViewGen)) return;
        if (s.viewGen() > lastViewGen) {
            lastViewGen = s.viewGen();
            resetBannerDebounce();
        }
        lastChromeState = s;

        if (pageOverrideId.isEmpty()) {
            boolean closedSession = s.sessionId().isEmpty() && s.title().isEmpty();
            String cleaned = closedSession ? "" : UiSessionTitles.displayTitle(s.title());
            String nextTitle = closedSession ? "" : (cleaned.isEmpty() ? NativeTheme.t("(无标题)") : cleaned);
            if (!nextTitle.equals(lastTitle)) { lastTitle = nextTitle; titleView.setText(nextTitle); }
            syncSubtitle(s);
            contextBarView.render(s.contextUsage(), theme, s.liveStreaming());
        }
        applyBannerMode(s);
        jumpBottom.setLatestMode(s.droppedFromBottom() > 0);
    }

    private void syncSubtitle(ChatState s) {
        boolean closed = s.sessionId().isEmpty() && s.title().isEmpty();
        LiveStatusQueries.ChatSubtitleStatus st = LiveStatusQueries.resolveChatSubtitle(
            closed, s.loadingInitial(), !s.error().isEmpty(), hasPendingPerm,
            s.liveStreaming(), s.sseConnected(), liveSnapshot, s.sessionId(), trackedRunId);
        boolean running = st.kind() == LiveStatusQueries.SubtitleKind.GENERATING;
        String nextSub = ShellLayoutHelper.formatSubtitle(st);
        int nextColor = ShellLayoutHelper.subtitleColor(st, theme);
        if (running != lastSubDotVisible) {
            lastSubDotVisible = running;
            subDot.setVisibility(running ? View.VISIBLE : View.GONE);
            UiMotion.setPulseRunning(subDot, running && !overlayCovered);
        }
        if (!nextSub.equals(lastSub)) { lastSub = nextSub; subtitleView.setText(nextSub); }
        if (nextColor != lastSubColor) { lastSubColor = nextColor; subtitleView.setTextColor(nextColor); }
    }

    void setOverlayCovered(boolean covered) {
        if (this.overlayCovered == covered) return;
        this.overlayCovered = covered;
        SpinRingDrawable.setOverlayPaused(covered);
        LivenessDotsView.setOverlayPaused(covered);
        UiMotion.setPulseRunning(subDot, lastSubDotVisible && !covered);
    }
    void resetBannerDebounce() { banner.reset(); lastChromeState = null; }
    void destroy() {
        destroyed = true;
        BY_ROOT.remove(root, this);
        SpinRingDrawable.setOverlayPaused(false);
        LivenessDotsView.setOverlayPaused(false);
        UiMotion.setPulseRunning(subDot, false);
        uiHandler.removeCallbacks(bannerTick);
        if (welcomeHelper != null) welcomeHelper.destroy();
        lastChromeState = null;
    }

    void configureWelcome(Runnable onSetup, Consumer<String> onUrl) {
        if (welcomeHelper != null) welcomeHelper.configure(onSetup, onUrl);
    }
    void onRunLifecycleEnded(String kind, boolean aborted, String runId) {
        if (welcomeHelper != null) welcomeHelper.onRunLifecycleEnded(kind, aborted, runId, hasPendingPerm);
    }

    void refreshWelcomeAndNotices() {
        if (welcomeHelper != null) welcomeHelper.refreshAsync();
    }
    void refreshWelcomeModelStatus() { if (welcomeHelper != null) welcomeHelper.refreshModelStatusAsync(false); }

    private void applyBannerMode(ChatState s) {
        if (destroyed || s == null) return;
        banner.update(s, theme);
        if (welcomeHelper != null) welcomeHelper.syncVisibility(theme, s, hasPendingPerm, !liveSnapshot.runs().isEmpty());
    }

    void setJumpBottomVisible(boolean v) { jumpBottom.setVisible(v); }
    void setSelectionBarVisible(boolean v) { int n = v ? View.VISIBLE : View.GONE; if (selectionBar.getVisibility() != n) selectionBar.setVisibility(n); }
    void setOnQuoteSelection(Runnable r) { this.onQuoteSelection = r; }
    boolean collapseTopbarMenu() { return topbarMenu.collapse(); }
    void setFilesAction(Runnable a) { topbarMenu.setFileAction(a); }
    void setTerminalAction(Runnable a) { topbarMenu.setTerminalAction(a); }
    void setBrowserAction(Runnable a) { topbarMenu.setBrowserAction(a); }
    void setFilesOpen(boolean o) { topbarMenu.setFilesOpen(o); }
    void applyTopbarConfig(java.util.List<String> o, java.util.List<String> p, java.util.List<String> f) { topbarMenu.applyConfig(o, p, f); }
    LinearLayout topBar() { return topBar; }
    NativeContextBarView contextBarView() { return contextBarView; }
    View jumpBottomBtn() { return jumpBottom.button; }
    LinearLayout selectionBar() { return selectionBar; }
    void setWelcomeImeTranslationY(float ty) { if (welcomeHelper != null) welcomeHelper.setImeTranslationY(ty); }
    public static boolean shouldSyncChatSubtitle(String pageOverrideId, boolean hasChromeState) { return hasChromeState && (pageOverrideId == null || pageOverrideId.isEmpty()); }
    void refreshContextBar(ChatState s) { if (!destroyed && s != null && pageOverrideId.isEmpty()) contextBarView.render(s.contextUsage(), theme, s.liveStreaming()); }
    void applyChromeTheme(NativeTheme nextTheme) {
        this.theme = nextTheme;
        applyTopbarBackground();
        syncTopbarGeometry();

        contextBarView.applyTheme(nextTheme);
        titleView.setTextColor(theme.fg);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(15f));
        titleView.setTypeface(theme.uiBoldTypeface);
        syncLockedLineHeight(titleView, 1f);
        subDotBg.setColor(theme.okColor);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        subtitleView.setTypeface(theme.uiTypeface);
        syncLockedLineHeight(subtitleView, SUBTITLE_LINE_HEIGHT_MULT);
        if (shouldSyncChatSubtitle(pageOverrideId, lastChromeState != null)) {
            renderChrome(lastChromeState);
        } else { lastSubColor = !pageOverrideId.isEmpty() ? theme.fgMuted : theme.fgSub; subtitleView.setTextColor(lastSubColor); }

        syncMenuBtnVisual();
        topbarMenu.applyTheme(nextTheme);
        jumpBottom.applyTheme(nextTheme);

        int cardStroke = theme.tokens.borderCardDp > 0f ? theme.borderPx(theme.tokens.borderCardDp) : 0;
        int strokeColor = theme.tokens.borderSubtle;
        banner.applyTheme(nextTheme, cardStroke, strokeColor);
        if (welcomeHelper != null) welcomeHelper.applyTheme(nextTheme);
        applyBannerMode(lastChromeState);
        selectionBar.setElevation(0f);
        selBg.setColor(theme.tokens.bg3);
        selBg.setCornerRadius(theme.dpF(22f));
        selBg.setStroke(cardStroke, strokeColor);
        selCopyBtn.setContentDescription(UiCopy.copy());
        selQuoteBtn.setContentDescription(NativeTheme.t("引用"));
        selClearBtn.setContentDescription(UiCopy.cancel());
        ThemeIcons.applyTo(selCopyBtn, "ic_copy", theme.accent);
        ThemeIcons.applyTo(selQuoteBtn, "ic_tool_msg", theme.accent);
        ThemeIcons.applyTo(selClearBtn, "ic_close", theme.fgSub);
    }
}
