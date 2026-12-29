package ha.chi.neo.ui.composer;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.util.Locale;

/** 输入区底部锁定单行无框元信息条：全屏幕尺寸统一单行不折行、固定行高零跳动，挤不下时按优先级平滑省略，绝不留悬空分隔符。 */
final class ComposerMetaBar extends ViewGroup {
    private NativeTheme theme;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final LinearLayout projectPill, permBtn;
    private final ImageView projectIcon, permWarnIcon;
    private final TextView projectLabel, sep1, modelLabel, sep3, permLabel, sep4, runTimerLabel, sep5, draftRecoveryLabel;
    private final View[] allViews;
    private Runnable onDraftRecoveryClick;

    private int measuredRowW, measuredRowH;

    private ComposerModels.SessionModelInfo modelInfo = ComposerModels.SessionModelInfo.EMPTY;
    private String fallbackModel = "";
    private ComposerModels.QuotaBrief quotaBrief = ComposerModels.QuotaBrief.EMPTY;
    private String permMode = "default", projectName = "", boundProjectName = "", heldStatsText = "";
    private boolean hasProjectsAvailable, chatSessionActive, runActive, timerRunning;
    private long runStartedAtMs, turnDurationMs;
    private int turnOutputTokens;

    private NativeTheme lastTheme;
    private String lastAppliedPerm = "";
    private boolean noGuard, lastAppliedNoGuard, permStyleInit, wideTypography, typographyInit;

    private final Runnable timerTick = new Runnable() {
        @Override public void run() {
            if (!timerRunning || !hasLiveTokensToTick()) { timerRunning = false; return; }
            syncRunStatsDisplay();
            if (timerRunning) ui.postDelayed(this, 1000L);
        }
    };

    ComposerMetaBar(Context ctx, NativeTheme theme, ComposerCallbacks callbacks) {
        super(ctx);
        this.theme = theme;
        setPadding(theme.dp(4), 0, theme.dp(4), 0);
        setMinimumHeight(theme.dp(16));

        projectPill = new LinearLayout(ctx);
        projectLabel = ComposerMetaPillHelper.makeText(ctx, theme, "", ComposerMetaLayout.COMPACT_MAIN_SP);
        projectIcon = ComposerMetaPillHelper.initProjectPillViews(ctx, theme, projectPill, projectLabel);
        projectPill.setClickable(true);
        projectPill.setFocusable(true);
        projectPill.setStateListAnimator(null);
        projectPill.setOnClickListener(v -> {
            ComposerAttachMenuHelper.clearFocusAndHideIme(getContext(), projectPill);
            if (callbacks != null) callbacks.onProjectClick();
        });
        addView(projectPill);

        sep1 = ComposerMetaPillHelper.makeSep(ctx, theme);
        sep1.setVisibility(GONE);
        addView(sep1);

        modelLabel = ComposerMetaPillHelper.makeClickableText(ctx, theme, NativeTheme.t("默认模型"), ComposerMetaLayout.COMPACT_MAIN_SP);
        modelLabel.setEllipsize(TextUtils.TruncateAt.END);
        modelLabel.setOnClickListener(v -> ComposerPopups.showModelPicker(ctx, this.theme, modelLabel, modelInfo, quotaBrief, callbacks));
        addView(modelLabel);

        sep3 = ComposerMetaPillHelper.makeSep(ctx, theme);
        addView(sep3);

        permBtn = new LinearLayout(ctx);
        permBtn.setOnClickListener(v -> ComposerPopups.showPermModeDialog(ctx, this.theme, permBtn, permMode, callbacks));
        permLabel = ComposerMetaPillHelper.makeText(ctx, theme, NativeTheme.t(LiveStatusModels.permissionModeLabel(permMode)), ComposerMetaLayout.COMPACT_MAIN_SP);
        permWarnIcon = ComposerMetaPillHelper.initPermBtnViews(ctx, theme, permBtn, permLabel);
        addView(permBtn);

        sep4 = ComposerMetaPillHelper.makeSep(ctx, theme);
        sep4.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        sep4.setVisibility(GONE);
        addView(sep4);

        runTimerLabel = ComposerMetaPillHelper.makeText(ctx, theme, "", ComposerMetaLayout.COMPACT_STATS_SP);
        runTimerLabel.setFontFeatureSettings("tnum");
        runTimerLabel.setEllipsize(TextUtils.TruncateAt.END);
        runTimerLabel.setVisibility(GONE);
        addView(runTimerLabel);

        sep5 = ComposerMetaPillHelper.makeSep(ctx, theme);
        sep5.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        sep5.setVisibility(GONE);
        addView(sep5);

        draftRecoveryLabel = ComposerMetaPillHelper.makeClickableText(ctx, theme, "", ComposerMetaLayout.COMPACT_MAIN_SP);
        draftRecoveryLabel.setEllipsize(TextUtils.TruncateAt.END);
        draftRecoveryLabel.setVisibility(GONE);
        draftRecoveryLabel.setOnClickListener(v -> {
            if (onDraftRecoveryClick != null) onDraftRecoveryClick.run();
        });
        addView(draftRecoveryLabel);

        allViews = new View[] { projectPill, sep1, modelLabel, sep3, permBtn, sep4, runTimerLabel, sep5, draftRecoveryLabel };

        applyTheme(theme);
    }

    void setRecoveryLink(String label, boolean visible, Runnable onClick) {
        this.onDraftRecoveryClick = onClick;
        if (visible && label != null && !label.isEmpty()) {
            draftRecoveryLabel.setText(label);
            ComposerMetaPillHelper.setVis(draftRecoveryLabel, VISIBLE);
        } else {
            ComposerMetaPillHelper.setVis(draftRecoveryLabel, GONE);
        }
        syncTailSeps();
    }

    public void updateWorkspaceDir(String dir) {
        String next = ComposerMetaPillHelper.extractProjectName(dir);
        if (next.equals(projectName)) return;
        projectName = next;
        syncProjectVisibility();
    }

    void setChatSessionActive(boolean active) {
        if (this.chatSessionActive == active) return;
        this.chatSessionActive = active;
        syncProjectVisibility();
    }

    void setBoundProject(String boundName, boolean hasProjects) {
        String safe = boundName == null ? "" : boundName.trim();
        if (safe.equals(this.boundProjectName) && this.hasProjectsAvailable == hasProjects) return;
        this.boundProjectName = safe;
        this.hasProjectsAvailable = hasProjects;
        syncProjectVisibility();
    }

    private void syncProjectVisibility() {
        boolean show = !chatSessionActive && !projectName.isEmpty();
        String shown = projectName;
        if (!boundProjectName.isEmpty()) {
            shown = boundProjectName;
            show = true;
        } else if (!show && hasProjectsAvailable) {
            shown = NativeTheme.t("+ 项目");
            show = true;
        }
        if (show) projectLabel.setText(shown);
        int vis = show ? VISIBLE : GONE;
        ComposerMetaPillHelper.setVis(projectPill, vis);
        ComposerMetaPillHelper.setVis(sep1, vis);
    }

    void resetTurnStats() {
        this.runActive = false;
        this.runStartedAtMs = 0L;
        this.turnDurationMs = 0L;
        this.turnOutputTokens = 0;
        this.heldStatsText = "";
        stopTimer();
        ComposerMetaPillHelper.setVis(runTimerLabel, GONE);
        syncTailSeps();
    }

    void setTurnStats(long durationMs, int outputTokens) {
        this.turnDurationMs = Math.max(0L, durationMs);
        this.turnOutputTokens = Math.max(0, outputTokens);
        syncRunStatsDisplay();
    }

    void updateRunTimer(boolean active, long startedAtMs) {
        if (active && startedAtMs > 0L) {
            this.runActive = true;
            this.runStartedAtMs = startedAtMs;
        } else {
            this.runActive = false;
            this.runStartedAtMs = 0L;
            stopTimer();
        }
        syncRunStatsDisplay();
    }

    private boolean hasLiveTokensToTick() {
        return runActive && runStartedAtMs > 0L && turnOutputTokens > 0;
    }

    private void syncRunStatsDisplay() {
        boolean liveTick = hasLiveTokensToTick();
        long elapsed = liveTick ? Math.max(0L, System.currentTimeMillis() - runStartedAtMs) : 0L;
        String next = ComposerMetaPillHelper.resolveStatsDisplayText(
            runActive, elapsed, turnDurationMs, turnOutputTokens, heldStatsText);
        if (next.isEmpty()) {
            ComposerMetaPillHelper.setVis(runTimerLabel, GONE);
        } else {
            heldStatsText = next;
            if (!next.contentEquals(runTimerLabel.getText())) runTimerLabel.setText(next);
            ComposerMetaPillHelper.setVis(runTimerLabel, VISIBLE);
        }
        syncTailSeps();
        if (liveTick) {
            if (!timerRunning) { timerRunning = true; ui.postDelayed(timerTick, 1000L); }
        } else {
            stopTimer();
        }
    }

    private void syncTailSeps() {
        boolean hasTimer = runTimerLabel.getVisibility() == VISIBLE;
        boolean hasDraft = draftRecoveryLabel.getVisibility() == VISIBLE;
        ComposerMetaPillHelper.setVis(sep4, ComposerMetaLayout.sep4Visible(hasTimer, hasDraft) ? VISIBLE : GONE);
        ComposerMetaPillHelper.setVis(sep5, ComposerMetaLayout.sep5Visible(hasTimer, hasDraft) ? VISIBLE : GONE);
    }

    private void stopTimer() {
        timerRunning = false;
        ui.removeCallbacks(timerTick);
    }

    void destroy() {
        stopTimer();
        ui.removeCallbacksAndMessages(null);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (hasLiveTokensToTick() && !timerRunning) {
            syncRunStatsDisplay();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopTimer();
        super.onDetachedFromWindow();
    }

    void updateModelAndQuota(ComposerModels.SessionModelInfo info, ComposerModels.QuotaBrief quota) {
        updateModelAndQuota(info, quota, fallbackModel);
    }

    void updateModelAndQuota(ComposerModels.SessionModelInfo info, ComposerModels.QuotaBrief quota, String serverModelFallback) {
        if (serverModelFallback != null) this.fallbackModel = serverModelFallback;
        if (info != null) {
            this.modelInfo = info;
            ComposerMetaPillHelper.updateModelLabel(modelLabel, info, theme, fallbackModel);
        }
        if (quota != null) {
            this.quotaBrief = quota;
        }
    }

    void updatePermMode(String mode) { updatePermMode(mode, this.noGuard); }

    void updatePermMode(String mode, boolean noGuardBypass) {
        String nextMode = (mode == null || mode.isEmpty()) ? this.permMode : mode;
        boolean changed = !nextMode.equals(this.permMode) || this.noGuard != noGuardBypass || !permStyleInit;
        this.permMode = nextMode;
        this.noGuard = noGuardBypass;
        if (changed) updatePermLabelText();
        syncPermStyle();
    }

    private void updatePermLabelText() {
        boolean fullNoGuard = "bypassPermissions".equals(permMode) && noGuard;
        permLabel.setText(fullNoGuard ? NativeTheme.t("无守卫放行") : NativeTheme.t(LiveStatusModels.permissionModeLabel(permMode)));
    }

    void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null || nextTheme == lastTheme) return;
        this.theme = nextTheme;
        this.lastTheme = nextTheme;
        ComposerMetaPillHelper.applyBasePillTheme(theme, projectIcon, projectLabel, modelLabel,
            runTimerLabel, permLabel, draftRecoveryLabel, sep1, sep3, sep4, sep5);
        ComposerMetaPillHelper.updateModelLabel(modelLabel, modelInfo, theme, fallbackModel);
        typographyInit = false;
        applyTypographyScale(wideTypography);
        permStyleInit = false;
        updatePermLabelText();
        syncPermStyle();
        syncProjectVisibility();
    }

    private void applyTypographyScale(boolean wide) {
        wideTypography = wide;
        typographyInit = true;
        ComposerMetaPillHelper.applyTypographyScale(theme, wide, this, projectIcon, permWarnIcon,
            projectLabel, modelLabel, runTimerLabel, permLabel, draftRecoveryLabel, sep1, sep3, sep4, sep5);
        permLabel.setTypeface(theme.uiBoldTypeface);
        cachedPermBoldLineH = permLabel.getLineHeight();
        if (!"bypassPermissions".equals(permMode)) permLabel.setTypeface(theme.uiTypeface);
        layoutBuf.updateFloors(
            theme.dp(wide ? 48 : 40), theme.dp(wide ? 72 : 60), theme.dp(wide ? 48 : 40),
            theme.dp(wide ? 60 : 50), theme.dp(wide ? 60 : 50));
    }

    private int cachedPermBoldLineH;
    private final ComposerMetaLayout.Scratch layoutBuf = new ComposerMetaLayout.Scratch();

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int widthMode = MeasureSpec.getMode(widthMeasureSpec);
        int widthSize = MeasureSpec.getSize(widthMeasureSpec);
        int padL = getPaddingLeft(), padR = getPaddingRight();
        int availW = widthMode == MeasureSpec.UNSPECIFIED ? Integer.MAX_VALUE : Math.max(0, widthSize - padL - padR);
        boolean nextWide = ComposerMetaLayout.isWideTypography(availW, theme.density);
        if (!typographyInit || nextWide != wideTypography) applyTypographyScale(nextWide);
        int padV = projectPill.getPaddingTop() + projectPill.getPaddingBottom();
        int slotH = ComposerMetaLayout.computeSingleRowHeight(
            ComposerMetaPillHelper.minRowHeightPx(theme, wideTypography),
            slotHeight(modelLabel), cachedPermBoldLineH + padV,
            ComposerMetaPillHelper.iconSizePx(theme, wideTypography) + padV,
            slotHeight(draftRecoveryLabel), slotHeight(runTimerLabel), theme.dp(2));

        measureRow(allViews, ComposerMetaLayout.SHRINK_ORDER, layoutBuf.floors, availW, slotH, layoutBuf.measureTmp);
        measuredRowW = layoutBuf.measureTmp[0];
        measuredRowH = layoutBuf.measureTmp[1];
        setMeasuredDimension(resolveSize(measuredRowW + padL + padR, widthMeasureSpec),
            resolveSize(Math.max(getSuggestedMinimumHeight(), measuredRowH + getPaddingTop() + getPaddingBottom()), heightMeasureSpec));
    }

    private void measureRow(View[] views, int[] shrinkOrder, int[] shrinkFloors, int availW, int slotH, int[] outWH) {
        int n = views.length;
        int childHSpec = MeasureSpec.makeMeasureSpec(slotH, MeasureSpec.AT_MOST);
        for (int i = 0; i < n; i++) {
            View child = views[i];
            boolean vis = child.getVisibility() != GONE;
            layoutBuf.vis[i] = vis;
            if (!vis) { layoutBuf.natW[i] = 0; continue; }
            measureChildMax(child, availW, childHSpec);
            layoutBuf.natW[i] = child.getMeasuredWidth();
        }
        ComposerMetaLayout.budgetRowWidths(n, layoutBuf.natW, layoutBuf.vis, shrinkOrder, shrinkFloors, availW, layoutBuf.w);
        int totalW = 0;
        for (int i = 0; i < n; i++) {
            if (!layoutBuf.vis[i]) continue;
            View child = views[i];
            if (layoutBuf.w[i] < layoutBuf.natW[i]) {
                int w = layoutBuf.w[i];
                child.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), childHSpec);
                if (w > 0 && child instanceof TextView tv) {
                    Layout ly = tv.getLayout();
                    if (ly != null && ly.getLineCount() > 0 && ly.getEllipsisCount(0) > 0) {
                        int tightW = (int) Math.ceil(ly.getLineWidth(0)) + tv.getCompoundPaddingLeft() + tv.getCompoundPaddingRight() + 1;
                        if (tightW > 0 && tightW < w) {
                            tv.measure(MeasureSpec.makeMeasureSpec(tightW, MeasureSpec.EXACTLY), childHSpec);
                        }
                    }
                }
            }
            totalW += child.getMeasuredWidth();
        }
        outWH[0] = availW == Integer.MAX_VALUE ? totalW : Math.min(availW, totalW);
        outWH[1] = slotH;
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int padL = getPaddingLeft();
        int availW = Math.max(0, (r - l) - padL - getPaddingRight());
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        layoutRow(allViews, getPaddingTop(), measuredRowH, measuredRowW, availW, padL, rtl);
    }

    private static void measureChildMax(View child, int maxW, int childHSpec) {
        int wSpec = maxW == Integer.MAX_VALUE
            ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            : MeasureSpec.makeMeasureSpec(Math.max(0, maxW), MeasureSpec.AT_MOST);
        child.measure(wSpec, childHSpec);
    }

    private static int slotHeight(TextView tv) {
        int lh = tv.getLineHeight();
        return lh > 0 ? lh + tv.getPaddingTop() + tv.getPaddingBottom() : 0;
    }

    private void layoutRow(View[] views, int y, int rh, int rw, int availW, int padL, boolean rtl) {
        int n = views.length;
        for (int i = 0; i < n; i++) {
            View child = views[i];
            boolean vis = child.getVisibility() != GONE;
            layoutBuf.vis[i] = vis;
            layoutBuf.w[i] = vis ? child.getMeasuredWidth() : 0;
            layoutBuf.h[i] = vis ? child.getMeasuredHeight() : 0;
        }
        ComposerMetaLayout.placeRow(n, layoutBuf.w, layoutBuf.h, layoutBuf.vis, y, rh, rw, availW, padL, rtl,
            layoutBuf.l, layoutBuf.t, layoutBuf.r, layoutBuf.b);
        for (int i = 0; i < n; i++) {
            if (layoutBuf.vis[i]) views[i].layout(layoutBuf.l[i], layoutBuf.t[i], layoutBuf.r[i], layoutBuf.b[i]);
        }
    }

    private void syncPermStyle() {
        if (permStyleInit && permMode.equals(lastAppliedPerm) && noGuard == lastAppliedNoGuard) return;
        permStyleInit = true;
        lastAppliedPerm = permMode;
        lastAppliedNoGuard = noGuard;
        boolean danger = "bypassPermissions".equals(permMode);
        permBtn.setBackground(null);
        permBtn.setPadding(theme.dp(1), theme.dp(1), theme.dp(1), theme.dp(1));
        if (danger) {
            permWarnIcon.setVisibility(VISIBLE);
            ThemeIcons.applyTo(permWarnIcon, "ic_warn", theme.tokens.errColor);
            permLabel.setTextColor(theme.tokens.errColor);
            permLabel.setTypeface(theme.uiBoldTypeface);
        } else {
            permWarnIcon.setVisibility(GONE);
            permLabel.setTextColor(theme.tokens.fg3Decor);
            permLabel.setTypeface(theme.uiTypeface);
        }
    }

    static String formatDuration(long ms) {
        return formatDuration(ms, false);
    }

    static String formatDuration(long ms, boolean fine) {
        if (ms <= 0L) return "0s";
        double s = Math.max(0.0, ms / 1000.0);
        if (s < (fine ? 59.95 : 60.0)) {
            return fine
                ? String.format(Locale.ROOT, "%.1fs", s)
                : ((long) Math.floor(s)) + "s";
        }
        long totalSec = fine ? Math.round(s) : (long) Math.floor(s);
        long m = totalSec / 60L;
        if (m < 60L) return m + "m " + String.format(Locale.ROOT, "%02d", totalSec % 60L) + "s";
        return (m / 60L) + "h " + String.format(Locale.ROOT, "%02d", m % 60L) + "m";
    }
}
