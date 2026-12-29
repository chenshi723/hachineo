package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.graphics.Rect;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.UiPrefsStore;

import java.util.ArrayList;
import java.util.List;

/** Positions the native workspace panels; window geometry stays out of the content controllers. */
public final class WorkspaceColumns extends FrameLayout {
    private static final int FILES_DEFAULT_DP = 340;
    private static final int FILES_MIN_DP = 280;
    private static final int FILES_MAX_DP = 680;
    private static final int SPLIT_HIT_DP = 10;
    private static final String KEY_FILES_WIDTH = "native_files_w";
    private static final String KEY_TERMINAL_WIDTH = "native_terminal_w";
    private static final String KEY_TOOL_WIDTH = "native_tool_w";
    private static final String KEY_PREFER_FILES = "native_split_end";
    private static final WorkspaceGeometry.Span EMPTY = new WorkspaceGeometry.Span(0, 0);

    private final Activity act;
    private final View drawer, chat, files, drawerOverlay, drawerLine, endLine;
    private View terminal, tool;
    private record FocusState(int accessibility, int descendants, int focusable, boolean inTouchMode) {
        FocusState(View v) {
            this(v.getImportantForAccessibility(), v instanceof ViewGroup group ? group.getDescendantFocusability() : 0,
                v.getFocusable(), v.isFocusableInTouchMode());
        }
        void apply(View v, boolean covered) {
            v.setImportantForAccessibility(covered ? IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS : accessibility);
            if (covered) { v.setFocusableInTouchMode(false); v.setFocusable(NOT_FOCUSABLE); }
            else if (inTouchMode) v.setFocusableInTouchMode(true);
            else v.setFocusable(focusable);
            if (v instanceof ViewGroup group) group.setDescendantFocusability(covered ? FOCUS_BLOCK_DESCENDANTS : descendants);
        }
    }
    private final FocusState chatFocus, drawerFocus, filesFocus, leftFocus, rightFocus;
    private boolean terminalOpen, terminalModal, chatOccluded;
    private final WorkspaceSplitter leftSplitter, rightSplitter;
    interface PlacementListener { void onMeasure(WorkspaceGeometry.Plan plan, boolean geometryChanged); }
    private final PlacementListener placementChanged;
    private final int[] origin = new int[2];
    private final NativeHostBridge.FoldHandle fold;
    private NativeTheme theme;
    private WorkspaceGeometry.Limits limits;
    private List<Rect> folds = List.of();
    private List<WorkspaceGeometry.Span> verticalFolds = List.of();
    private WorkspaceGeometry.Span readingHeight = EMPTY;
    private WorkspaceGeometry.Plan plan;
    private int measuredW, measuredH, foldX, foldY, keyboardLift;
    private int drawerDp, filesDp, terminalDp, toolDp, dragDp;
    private String foldPref = "1";
    private boolean foldsDirty = true, rtl, drawerOpen = true, destroyed, preferFiles;
    private Boolean showFiles;
    private boolean dragActive, draggingEnd;

    WorkspaceColumns(Activity act, NativeTheme theme, View drawer, View chat, View files,
                     View drawerOverlay, int initialDrawerDp, PlacementListener placementChanged) {
        super(act);
        this.act = act;
        this.drawer = drawer;
        this.chat = chat;
        this.files = files;
        this.drawerOverlay = drawerOverlay;
        chatFocus = new FocusState(chat);
        drawerFocus = new FocusState(drawer);
        filesFocus = new FocusState(files);
        this.placementChanged = placementChanged;
        drawerDp = initialDrawerDp;
        var prefs = NativeHostBridge.readUiPrefs(act);
        filesDp = Math.max(FILES_MIN_DP, Math.min(FILES_MAX_DP, savedDp(prefs.get(KEY_FILES_WIDTH), FILES_DEFAULT_DP)));
        terminalDp = Math.max(0, savedDp(prefs.get(KEY_TERMINAL_WIDTH), 0));
        toolDp = Math.max(0, savedDp(prefs.get(KEY_TOOL_WIDTH), 0));
        preferFiles = "1".equals(prefs.get(KEY_PREFER_FILES));
        String spFold = UiPrefsStore.getString(act, "cc_lay_fold", "");
        foldPref = (spFold != null && !spFold.isEmpty()) ? spFold : prefs.getOrDefault("cc_lay_fold", "1");
        addView(drawer);
        addView(chat);
        addView(files);
        drawerLine = new View(act);
        endLine = new View(act);
        addView(drawerLine);
        addView(endLine);
        leftSplitter = new WorkspaceSplitter(act, false, () -> plan.drawer().width(),
            px -> dragWidth(false, px), () -> commitWidth(false), () -> resetWidth(false));
        rightSplitter = new WorkspaceSplitter(act, true, () -> plan.end().width(),
            px -> dragWidth(true, px), () -> commitWidth(true), () -> resetWidth(true));
        leftSplitter.setContentDescription(NativeTheme.t("调整会话栏宽度"));
        rightSplitter.setContentDescription(NativeTheme.t("调整文件栏宽度"));
        leftFocus = new FocusState(leftSplitter);
        rightFocus = new FocusState(rightSplitter);
        addView(leftSplitter);
        addView(rightSplitter);
        addView(drawerOverlay);
        applyTheme(theme);
        fold = NativeHostBridge.attachFold(act, next -> {
            if (destroyed || folds.equals(next)) return;
            if (next != null && !next.isEmpty()) NativeHostBridge.writeUiPref(act, "cc_lay_fold_seen", "1");
            cancelDrag();
            folds = next;
            foldsDirty = true;
            requestLayout();
        });
    }

    void applyTheme(NativeTheme next) {
        theme = next;
        limits = new WorkspaceGeometry.Limits(theme.dp(840), theme.dp(1000),
            theme.borderPx(Math.max(1, theme.tokens.rules.dockedDrawerDividerDp())),
            theme.dp(ThemePrefs.MIN_DRAWER_W_DP), theme.dp(ThemePrefs.MAX_DRAWER_W_DP),
            theme.dp(340), theme.dp(FILES_MIN_DP), theme.dp(FILES_MAX_DP));
        leftSplitter.applyTheme(theme);
        rightSplitter.applyTheme(theme);
        drawerLine.setBackgroundColor(theme.tokens.rules.hideDockedDrawerDivider() ? 0 : theme.divider);
        endLine.setBackgroundColor(theme.divider);
        foldsDirty = true;
        requestLayout();
    }

    WorkspaceGeometry.Span readingHeight() { return readingHeight; }
    int spaceBelowChat() { return Math.max(0, measuredH + keyboardLift - readingHeight.end()); }
    int windowWidth() { return measuredW; }
    int windowHeight() { return measuredH; }
    int drawerWidthDp() { return drawerDp; }
    void attachTerminal(View pane) { terminal = pane; attachEndView(pane); }

    private void attachEndView(View pane) {
        // Divider hit targets sit above the docked tool. The modal version has no shadow.
        pane.setOutlineProvider(null);
        addView(pane, indexOfChild(files) + 1);
    }

    void setTool(View pane) {
        if (tool != null) removeView(tool);
        tool = pane;
        if (pane != null) attachEndView(pane);
        endChanged();
    }

    private View endView() { return tool != null ? tool : terminal; }
    private boolean endOpen() { return tool != null || terminalOpen; }

    void setTerminalOpen(boolean open) {
        if (terminalOpen == open) return;
        terminalOpen = open;
        endChanged();
    }

    private void endChanged() {
        cancelDrag();
        String label = tool != null ? "调整工具栏宽度" : terminalOpen ? "调整终端宽度" : "调整文件栏宽度";
        rightSplitter.setContentDescription(NativeTheme.t(label));
        if (!endOpen()) setTerminalModal(false);
        requestLayout();
    }

    void setTerminalModal(boolean covered) {
        if (terminalModal == covered) return;
        terminalModal = covered;
        drawerFocus.apply(drawer, covered);
        filesFocus.apply(files, covered);
        leftFocus.apply(leftSplitter, covered);
        rightFocus.apply(rightSplitter, covered);
        if (covered) cancelDrag();
        setMotionEventSplittingEnabled(!covered);
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        // On a fold, a modal terminal can leave the other leaf visible but not interactive.
        if (terminalModal && event.getActionMasked() == MotionEvent.ACTION_DOWN) return outsideTerminal(event);
        return super.onInterceptTouchEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (terminalModal && event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) && outsideTerminal(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    private boolean outsideTerminal(MotionEvent event) {
        View end = endView();
        return end == null || event.getX() < end.getLeft() || event.getX() >= end.getRight()
            || event.getY() < end.getTop() || event.getY() >= end.getBottom();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        return terminalModal || super.onTouchEvent(event);
    }

    void setDrawerOpen(boolean open) {
        if (drawerOpen == open) return;
        drawerOpen = open;
        requestLayout();
    }

    boolean hasFileOverlay() { return plan != null && plan.filesOverlay(); }
    Boolean requestedFilesOpen() { return showFiles; }

    boolean willOverlayFiles() {
        return measuredW > 0 && WorkspaceGeometry.plan(measuredW, verticalFolds, limits, drawerOpen, true,
            theme.dp(drawerDp), theme.dp(filesDp), preferFiles).filesOverlay();
    }

    boolean willOverlayTerminal() { return willOverlayEnd(terminalDp); }
    boolean willOverlayTool() { return willOverlayEnd(toolDp); }
    private boolean willOverlayEnd(int dp) {
        return !WorkspaceGeometry.withTerminal(measuredW, verticalFolds, limits, drawerOpen, showFiles,
            theme.dp(drawerDp), theme.dp(filesDp), preferFiles, theme.dp(dp)).terminalDocked();
    }

    void setChatOccluded(boolean covered) {
        if (chatOccluded != covered) {
            chatOccluded = covered;
            chatFocus.apply(chat, covered);
            if (covered) chat.clearFocus();
        }
        if (covered && !terminalModal && !hasFocus()) files.requestFocus();
    }

    void setFilesOpen(boolean open) {
        if (showFiles != null && showFiles == open) return;
        showFiles = open;
        cancelDrag();
        requestLayout();
    }

    private void dragWidth(boolean end, int px) {
        if (plan == null || (end ? !plan.dragEnd() : !plan.dragDrawer())) return;
        dragActive = true;
        draggingEnd = end;
        dragDp = Math.max(1, Math.round(px / theme.density));
        requestLayout();
    }

    private void commitWidth(boolean end) {
        if (!dragActive || draggingEnd != end) return;
        WorkspaceGeometry.Plan committed = computePlan(measuredW);
        dragActive = false;
        int width = end ? committed.end().width() : committed.drawer().width();
        if (width > 0) saveWidth(end, Math.round(width / theme.density));
        requestLayout();
    }

    private void resetWidth(boolean end) {
        cancelDrag();
        saveWidth(end, end ? (endOpen() ? 0 : FILES_DEFAULT_DP) : ThemePrefs.DEFAULT_DRAWER_W_DP);
        requestLayout();
    }

    private void saveWidth(boolean end, int dp) {
        if (end && tool != null) {
            toolDp = dp;
            NativeHostBridge.writeUiPref(act, KEY_TOOL_WIDTH, dp == 0 ? null : String.valueOf(dp));
            return;
        }
        if (end && terminalOpen) {
            terminalDp = dp;
            NativeHostBridge.writeUiPref(act, KEY_TERMINAL_WIDTH, dp == 0 ? null : String.valueOf(dp));
            return;
        }
        if (end) {
            filesDp = Math.max(FILES_MIN_DP, Math.min(FILES_MAX_DP, dp));
            NativeHostBridge.writeUiPref(act, KEY_FILES_WIDTH, String.valueOf(filesDp));
        } else {
            drawerDp = ThemePrefs.clampDrawerWidthDp(dp);
            ThemePrefs.saveDrawerWidthDp(act, drawerDp);
        }
        if (!endOpen()) {
            preferFiles = end;
            NativeHostBridge.writeUiPref(act, KEY_PREFER_FILES, end ? "1" : "0");
        }
    }

    private static int savedDp(String raw, int fallback) {
        try { return Integer.parseInt(raw); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private WorkspaceGeometry.Plan computePlan(int width) {
        int lead = theme.dp(dragActive && !draggingEnd ? dragDp : drawerDp);
        if (endOpen()) {
            int end = tool == null ? terminalDp : toolDp;
            return WorkspaceGeometry.withTerminal(width, verticalFolds, limits, drawerOpen, showFiles,
                lead, theme.dp(filesDp), preferFiles, theme.dp(dragActive && draggingEnd ? dragDp : end));
        }
        return WorkspaceGeometry.plan(width, verticalFolds, limits, drawerOpen, showFiles,
            lead, theme.dp(dragActive && draggingEnd ? dragDp : filesDp), dragActive ? draggingEnd : preferFiles);
    }

    private void cancelDrag() {
        leftSplitter.finish(false);
        rightSplitter.finish(false);
        dragActive = false;
    }

    public static boolean isFoldLayoutEnabled(String foldPref) { return !"0".equals(foldPref); }
    public static <T> List<T> effectiveFolds(List<T> rawFolds, String foldPref) {
        return (!isFoldLayoutEnabled(foldPref) || rawFolds == null || rawFolds.isEmpty()) ? List.of() : rawFolds;
    }
    void setFoldPref(String pref) {
        String next = (pref == null || pref.isEmpty()) ? "1" : pref;
        if (next.equals(foldPref)) return;
        foldPref = next; foldsDirty = true; cancelDrag(); requestLayout();
    }

    private void updateFolds(int w, int h, boolean nextRtl) {
        // The parent uses bottom padding for IME, but fold bounds are in the full window.
        List<Rect> activeFolds = effectiveFolds(folds, foldPref);
        int lift = getParent() instanceof View parent ? parent.getPaddingBottom() : 0;
        if (activeFolds.isEmpty()) { origin[0] = 0; origin[1] = 0; }
        else if (getParent() instanceof View parent) {
            // FrameLayout uses top/start with no child margins; derive the next origin, not our old frame.
            parent.getLocationInWindow(origin);
            origin[0] += parent.getPaddingLeft();
            origin[1] += parent.getPaddingTop();
        } else getLocationInWindow(origin);
        if (!foldsDirty && w == measuredW && h == measuredH && lift == keyboardLift && rtl == nextRtl
                && origin[0] == foldX && origin[1] == foldY) return;
        if (w != measuredW || rtl != nextRtl) cancelDrag();
        foldsDirty = false;
        measuredW = w;
        measuredH = h;
        keyboardLift = lift;
        rtl = nextRtl;
        foldX = origin[0];
        foldY = origin[1];
        if (activeFolds.isEmpty()) {
            verticalFolds = List.of();
            readingHeight = new WorkspaceGeometry.Span(0, h);
            return;
        }
        List<WorkspaceGeometry.Span> across = new ArrayList<>(), down = new ArrayList<>();
        for (Rect rect : activeFolds) {
            int gap = theme.dp(4);
            if (rect.height() >= rect.width() && rect.height() >= (h + lift) / 2) {
                across.add(WorkspaceGeometry.crease(rect.left - foldX, rect.right - foldX, w, gap, rtl));
            } else if (rect.width() >= w / 2) {
                var crease = WorkspaceGeometry.crease(rect.top - foldY, rect.bottom - foldY, h + lift, gap, false);
                if (crease.start() < h && crease.width() > 0) {
                    down.add(new WorkspaceGeometry.Span(crease.start(), Math.min(h, crease.end())));
                }
            }
        }
        verticalFolds = List.copyOf(across);
        readingHeight = WorkspaceGeometry.tallestSegment(h, down);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec), h = MeasureSpec.getSize(heightSpec);
        if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) w = getSuggestedMinimumWidth();
        if (MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED) h = getSuggestedMinimumHeight();
        setMeasuredDimension(w, h);
        WorkspaceGeometry.Span priorHeight = readingHeight;
        int priorBottomGap = measuredH - priorHeight.end();
        boolean nextRtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        boolean changed = w != measuredW || rtl != nextRtl;
        updateFolds(w, h, nextRtl);
        WorkspaceGeometry.Plan previous = plan;
        plan = computePlan(w);
        View end = endOpen() ? endView() : null;
        if (end != null) end.setTranslationZ(plan.terminalOverlay() ? 1f : 0f);
        if (dragActive && (draggingEnd ? !plan.dragEnd() : !plan.dragDrawer())) cancelDrag();
        placementChanged.onMeasure(plan, changed || terminalEdgeChanged(previous, w)
            || priorHeight.start() != readingHeight.start() || priorBottomGap != h - readingHeight.end());
        measure(drawer, plan.drawer().width());
        measure(chat, plan.chat().width());
        measure(files, plan.files().width());
        measure(drawerLine, plan.dragDrawer() ? limits.divider() : 0);
        measure(endLine, plan.dragEnd() ? limits.divider() : 0);
        measure(leftSplitter, plan.dragDrawer() ? theme.dp(SPLIT_HIT_DP) : 0);
        measure(rightSplitter, plan.dragEnd() ? theme.dp(SPLIT_HIT_DP) : 0);
        if (drawerOverlay.getVisibility() != GONE) measure(drawerOverlay, plan.chat().width());
        // Tools own visibility and lifecycle; measure without changing them.
        if (end != null && end.getVisibility() != GONE) measureExact(end, plan.terminal().width());
    }

    private boolean terminalEdgeChanged(WorkspaceGeometry.Plan previous, int width) {
        if (previous == null) return false;
        if (previous.terminalOverlay() || plan.terminalOverlay()) return !previous.terminal().equals(plan.terminal());
        return (previous.terminal().end() == width) != (plan.terminal().end() == width);
    }

    // The layout always reserves the physical hinge, including when IME reduces the available height.
    private void measure(View child, int width) {
        int next = width > 0 && readingHeight.width() > 0 ? VISIBLE : GONE;
        if (child.getVisibility() != next) child.setVisibility(next);
        if (next == VISIBLE) measureExact(child, width);
    }

    private void measureExact(View child, int width) {
        child.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(readingHeight.width(), MeasureSpec.EXACTLY));
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        if (!effectiveFolds(folds, foldPref).isEmpty()) {
            getLocationInWindow(origin);
            if (origin[0] != foldX || origin[1] != foldY) {
                foldsDirty = true;
                post(this::requestLayout);
            }
        }
        place(drawer, plan.drawer().start());
        place(chat, plan.chat().start());
        place(files, plan.files().start());
        if (endOpen() && endView() != null) place(endView(), plan.terminal().start());
        place(drawerLine, plan.drawer().end());
        place(endLine, plan.end().start() - limits.divider());
        place(leftSplitter, plan.drawer().end() + limits.divider() / 2 - leftSplitter.getMeasuredWidth() / 2);
        place(rightSplitter, plan.end().start() - limits.divider() / 2 - rightSplitter.getMeasuredWidth() / 2);
        place(drawerOverlay, plan.chat().start());
    }

    private void place(View child, int start) {
        if (child.getVisibility() == GONE) return;
        int width = child.getMeasuredWidth();
        int x = rtl ? measuredW - start - width : start;
        child.layout(x, readingHeight.start(), x + width, readingHeight.end());
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!destroyed) fold.start();
    }

    @Override protected void onDetachedFromWindow() {
        fold.stop();
        folds = List.of();
        foldsDirty = true;
        cancelDrag();
        super.onDetachedFromWindow();
    }

    void destroy() {
        destroyed = true;
        cancelDrag();
        fold.stop();
    }
}
