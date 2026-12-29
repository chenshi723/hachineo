package ha.chi.neo.ui.composer;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 任务清单/后台任务条（runStrip）与待发排队条（queueStrip）视图控制器。
 */
final class ComposerRunStripView {
    private final Context ctx;
    private final ComposerCallbacks callbacks;
    private NativeTheme theme;

    private final LinearLayout runStrip;
    private final LinearLayout queueStrip;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<BgMetaRef> bgMetaRefs = new ArrayList<>();
    private final Runnable bgTick = new Runnable() {
        @Override public void run() {
            if (!bgTickActive || bgMetaRefs.isEmpty()) return;
            refreshBgMetaTexts(System.currentTimeMillis());
            ui.postDelayed(this, 1000L);
        }
    };
    private boolean bgTickActive;

    private boolean tasksExpanded;
    private boolean bgExpanded;
    private String dismissedTasksSig = "";

    private List<LiveStatusModels.TaskItem> lastTasks = List.of();
    private List<LiveStatusModels.BgTaskInfo> lastBg = List.of();
    private List<LiveStatusModels.QueueEntry> lastQueue = List.of();
    private boolean lastBusy;
    private boolean lastSealed;

    ComposerRunStripView(Context ctx, NativeTheme theme, ComposerCallbacks callbacks) {
        this.ctx = ctx;
        this.theme = theme;
        this.callbacks = callbacks;
        this.runStrip = ComposerPermStripView.makeStripContainer(ctx, theme);
        this.runStrip.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { startBgTimerIfNeeded(); }
            @Override public void onViewDetachedFromWindow(View v) { stopBgTimer(); }
        });
        this.queueStrip = ComposerPermStripView.makeStripContainer(ctx, theme);
    }

    LinearLayout runStrip() { return runStrip; }
    LinearLayout queueStrip() { return queueStrip; }

    void setTheme(NativeTheme nextTheme) {
        if (nextTheme == null || nextTheme == theme) return;
        this.theme = nextTheme;
        rebuildRunStrip();
        rebuildQueueStrip();
    }

    void resetForSession() {
        tasksExpanded = false;
        bgExpanded = false;
        dismissedTasksSig = "";
        stopBgTimer();
        updateState(List.of(), List.of(), List.of(), false, false);
    }

    void destroy() {
        stopBgTimer();
        ui.removeCallbacksAndMessages(null);
    }

    void updateState(
        List<LiveStatusModels.TaskItem> tasks,
        List<LiveStatusModels.BgTaskInfo> bgList,
        List<LiveStatusModels.QueueEntry> queue,
        boolean busy,
        boolean sealed
    ) {
        List<LiveStatusModels.TaskItem> nt = tasks == null ? List.of() : tasks;
        List<LiveStatusModels.BgTaskInfo> nb = bgList == null ? List.of() : bgList;
        List<LiveStatusModels.QueueEntry> nq = queue == null ? List.of() : queue;

        if (!Objects.equals(nt, lastTasks) || !Objects.equals(nb, lastBg)) {
            lastTasks = nt;
            lastBg = nb;
            rebuildRunStrip();
        }
        if (!Objects.equals(nq, lastQueue) || busy != lastBusy || sealed != lastSealed) {
            lastQueue = nq;
            lastBusy = busy;
            lastSealed = sealed;
            rebuildQueueStrip();
        }
    }

    private void rebuildRunStrip() {
        runStrip.removeAllViews();
        bgMetaRefs.clear();
        String sig = tasksSignature(lastTasks);
        boolean showTasks = !lastTasks.isEmpty() && !sig.equals(dismissedTasksSig);
        boolean showBg = !lastBg.isEmpty();
        if (!showTasks && !showBg) {
            stopBgTimer();
            runStrip.setVisibility(View.GONE);
            return;
        }
        runStrip.setVisibility(View.VISIBLE);
        ComposerPermStripView.styleCard(runStrip, theme, theme.tokens.border, 6);

        boolean foldBgIntoTasks = showTasks && !tasksExpanded;

        if (showTasks) {
            int done = 0;
            LiveStatusModels.TaskItem current = null;
            for (LiveStatusModels.TaskItem t : lastTasks) {
                if ("completed".equals(t.status())) done++;
                else if (current == null || "in_progress".equals(t.status())) current = t;
            }
            boolean allDone = done == lastTasks.size();

            LinearLayout head = new LinearLayout(ctx);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.setStateListAnimator(null);
            head.setOnClickListener(v -> {
                tasksExpanded = !tasksExpanded;
                rebuildRunStrip();
            });

            ImageView leadIv = ComposerPermStripView.makeIconView(ctx, theme,
                allDone ? "ic_check" : "ic_tool_list", allDone ? theme.okColor : theme.accent, 15);
            head.addView(leadIv, rightGapLp(8));

            String countTxt = (allDone ? NativeTheme.t("清单完成") : NativeTheme.t("清单"))
                + " " + done + "/" + lastTasks.size();
            TextView countTv = ComposerPermStripView.makeLabel(ctx, theme, countTxt, 12f,
                allDone ? theme.okColor : theme.fgSub, false);
            countTv.setSingleLine(true);
            countTv.setFontFeatureSettings("tnum");
            head.addView(countTv);

            head.addView(ComposerRunStripCardHelper.buildTaskProgressBar(ctx, theme, done, lastTasks.size(), allDone));

            if (!tasksExpanded && current != null) {
                TextView tv = ComposerPermStripView.makeLabel(ctx, theme, current.displayText(), 12.5f, theme.fg, false);
                tv.setMaxLines(1);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                tlp.leftMargin = theme.dp(8);
                head.addView(tv, tlp);
            } else {
                head.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1f));
            }

            if (foldBgIntoTasks && showBg) {
                TextView moreTv = ComposerPermStripView.makeLabel(ctx, theme,
                    NativeTheme.f("另有 {0} 项", lastBg.size()), 11.5f, theme.tokens.fg3Decor, false);
                moreTv.setSingleLine(true);
                head.addView(moreTv, ComposerPermStripView.marginLeftLp(theme, 6));
            }

            if (!allDone) {
                ImageView chev = ComposerPermStripView.makeIconView(ctx, theme,
                    tasksExpanded ? "ic_chev_up" : "ic_chev_down", theme.tokens.fg3Decor, 14);
                head.addView(chev, ComposerPermStripView.marginLeftLp(theme, 6));
            }

            ImageView closeBtn = ComposerPermStripView.makeBorderlessIconBtn(ctx, theme,
                "ic_close", theme.tokens.fg3Decor, UiCopy.close());
            closeBtn.setOnClickListener(v -> {
                dismissedTasksSig = sig;
                rebuildRunStrip();
            });
            head.addView(closeBtn, ComposerPermStripView.marginLeftLp(theme, 4));
            runStrip.addView(head);

            if (tasksExpanded) {
                for (LiveStatusModels.TaskItem t : lastTasks) {
                    runStrip.addView(ComposerRunStripCardHelper.buildTaskRow(ctx, theme, t));
                }
            }
        }

        if (showBg && !foldBgIntoTasks) {
            long nowMs = System.currentTimeMillis();
            if (lastBg.size() == 1 || bgExpanded) {
                if (lastBg.size() > 1) {
                    LinearLayout bHead = new LinearLayout(ctx);
                    bHead.setOrientation(LinearLayout.HORIZONTAL);
                    bHead.setGravity(Gravity.CENTER_VERTICAL);
                    bHead.setPadding(0, showTasks ? theme.dp(6) : 0, 0, theme.dp(2));
                    bHead.setStateListAnimator(null);
                    bHead.setOnClickListener(v -> { bgExpanded = false; rebuildRunStrip(); });
                    bHead.addView(ComposerPermStripView.makeIconView(ctx, theme, "ic_hourglass", theme.accent, 14), rightGapLp(8));
                    bHead.addView(ComposerPermStripView.makeLabel(ctx, theme,
                        NativeTheme.f("后台在跑 {0} 个", lastBg.size()), 12f, theme.fgSub, false),
                        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    bHead.addView(ComposerPermStripView.makeIconView(ctx, theme, "ic_chev_up", theme.tokens.fg3Decor, 14),
                        ComposerPermStripView.marginLeftLp(theme, 6));
                    runStrip.addView(bHead);
                }
                for (int i = 0; i < lastBg.size(); i++) {
                    runStrip.addView(buildBgRow(lastBg.get(i), showTasks || lastBg.size() > 1 || i > 0, nowMs));
                }
            } else {
                LiveStatusModels.BgTaskInfo last = lastBg.get(lastBg.size() - 1);
                LinearLayout sum = new LinearLayout(ctx);
                sum.setOrientation(LinearLayout.HORIZONTAL);
                sum.setGravity(Gravity.CENTER_VERTICAL);
                sum.setPadding(0, showTasks ? theme.dp(6) : 0, 0, 0);
                sum.setStateListAnimator(null);
                sum.setOnClickListener(v -> { bgExpanded = true; rebuildRunStrip(); });

                sum.addView(ComposerPermStripView.makeIconView(ctx, theme, "ic_hourglass", theme.accent, 14), rightGapLp(8));

                TextView countLabel = ComposerPermStripView.makeLabel(ctx, theme,
                    NativeTheme.f("后台在跑 {0} 个", lastBg.size()), 12f, theme.fgSub, false);
                countLabel.setSingleLine(true);
                countLabel.setFontFeatureSettings("tnum");
                sum.addView(countLabel, rightGapLp(8));

                String desc = last.desc().isEmpty() ? last.id() : last.desc();
                TextView descLabel = ComposerPermStripView.makeLabel(ctx, theme, desc, 12.5f, theme.fg, false);
                descLabel.setMaxLines(1);
                descLabel.setEllipsize(TextUtils.TruncateAt.END);
                sum.addView(descLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView metaLabel = ComposerPermStripView.makeLabel(ctx, theme,
                    formatBgMeta(last, nowMs), 11.5f, theme.tokens.fg3Decor, false);
                metaLabel.setSingleLine(true);
                metaLabel.setFontFeatureSettings("tnum");
                if (metaLabel.getText().length() == 0) metaLabel.setVisibility(View.GONE);
                sum.addView(metaLabel, ComposerPermStripView.marginLeftLp(theme, 8));
                bgMetaRefs.add(new BgMetaRef(last, metaLabel));

                sum.addView(ComposerPermStripView.makeIconView(ctx, theme, "ic_chev_down", theme.tokens.fg3Decor, 14),
                    ComposerPermStripView.marginLeftLp(theme, 6));
                runStrip.addView(sum);
            }
            startBgTimerIfNeeded();
        } else {
            stopBgTimer();
        }
    }

    private View buildBgRow(LiveStatusModels.BgTaskInfo bg, boolean topPad, long nowMs) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        if (topPad) row.setPadding(0, theme.dp(4), 0, 0);

        row.addView(ComposerRunStripCardHelper.buildBgKindTag(ctx, theme, bgKindLabel(bg.type())), rightGapLp(8));

        String desc = bg.desc().isEmpty() ? bg.id() : bg.desc();
        TextView tv = ComposerPermStripView.makeLabel(ctx, theme, desc, 12.5f, theme.fg, false);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView metaTv = ComposerPermStripView.makeLabel(ctx, theme,
            formatBgMeta(bg, nowMs), 11.5f, theme.tokens.fg3Decor, false);
        metaTv.setSingleLine(true);
        metaTv.setFontFeatureSettings("tnum");
        if (metaTv.getText().length() == 0) metaTv.setVisibility(View.GONE);
        row.addView(metaTv, ComposerPermStripView.marginLeftLp(theme, 8));
        bgMetaRefs.add(new BgMetaRef(bg, metaTv));

        TextView stop = ComposerPermStripView.makeLabel(ctx, theme, NativeTheme.t("停止"), 12f, theme.fg, false);
        ComposerRunStripCardHelper.styleBgStopButton(theme, stop, () -> {
            if (callbacks != null) callbacks.onStopBgTask(bg.id());
        });
        row.addView(stop, ComposerPermStripView.marginLeftLp(theme, 8));
        return row;
    }

    private void startBgTimerIfNeeded() {
        if (bgMetaRefs.isEmpty()) { stopBgTimer(); return; }
        if (!bgTickActive) { bgTickActive = true; ui.postDelayed(bgTick, 1000L); }
    }

    private void stopBgTimer() { bgTickActive = false; ui.removeCallbacks(bgTick); }

    private void refreshBgMetaTexts(long nowMs) {
        for (int i = 0; i < bgMetaRefs.size(); i++) {
            BgMetaRef ref = bgMetaRefs.get(i);
            String next = formatBgMeta(ref.bg, nowMs);
            int vis = next.isEmpty() ? View.GONE : View.VISIBLE;
            if (ref.view.getVisibility() != vis) ref.view.setVisibility(vis);
            if (!next.isEmpty() && !next.contentEquals(ref.view.getText())) ref.view.setText(next);
        }
    }

    static String bgKindLabel(String rawType) {
        String k = rawType == null ? "" : rawType.toLowerCase(Locale.ROOT);
        if (k.isEmpty() || k.contains("agent")) return NativeTheme.t("子代理");
        if (k.contains("workflow")) return NativeTheme.t("工作流");
        if (k.contains("daemon")) return NativeTheme.t("常驻");
        if (k.contains("monitor")) return NativeTheme.t("定时");
        if (k.contains("bash") || k.contains("shell")) return NativeTheme.t("命令");
        return rawType;
    }

    static String formatBgMeta(LiveStatusModels.BgTaskInfo bg, long nowMs) {
        if (bg == null) return "";
        StringBuilder sb = new StringBuilder();
        if (bg.bytes() > 0L) sb.append(formatBytes(bg.bytes()));
        if (!bg.progress().isEmpty()) {
            String pr = bg.progress().trim();
            if (!pr.isEmpty()) {
                if (pr.length() > 28) pr = pr.substring(0, 28) + "…";
                if (sb.length() > 0) sb.append(" · ");
                sb.append(pr);
            }
        }
        if (bg.oneShot() && bg.expiresAt() > 0L) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(NativeTheme.f("剩 {0}", ComposerMetaBar.formatDuration(Math.max(0L, bg.expiresAt() - nowMs))));
        } else if (bg.startedAt() > 0L) {
            long idleMs = (bg.observable() && bg.lastActiveAt() > 0L) ? Math.max(0L, nowMs - bg.lastActiveAt()) : 0L;
            String type = bg.type() == null ? "" : bg.type().toLowerCase(Locale.ROOT);
            boolean showIdle = !bg.oneShot()
                && !"daemon".equals(type) && !"monitor".equals(type)
                && bg.observable() && idleMs >= 90_000L;
            if (sb.length() > 0) sb.append(" · ");
            if (showIdle) {
                sb.append(NativeTheme.f("静默 {0}", ComposerMetaBar.formatDuration(idleMs)));
            } else {
                sb.append(NativeTheme.f("已用 {0}", ComposerMetaBar.formatDuration(Math.max(0L, nowMs - bg.startedAt()))));
            }
        }
        return sb.toString();
    }

    static String formatBytes(long bytes) {
        if (bytes <= 0L) return "";
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1048576L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1073741824L) return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
        return String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0);
    }

    private record BgMetaRef(LiveStatusModels.BgTaskInfo bg, TextView view) {}

    private void rebuildQueueStrip() {
        ComposerRunStripCardHelper.populateQueueStrip(
            ctx, theme, queueStrip, lastQueue, lastBusy, lastSealed, callbacks);
    }

    private LinearLayout.LayoutParams rightGapLp(int dpVal) {
        return ComposerRunStripCardHelper.rightGapLp(theme, dpVal);
    }

    private static String tasksSignature(List<LiveStatusModels.TaskItem> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("ids:");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(list.get(i).id());
        }
        return sb.toString();
    }
}
