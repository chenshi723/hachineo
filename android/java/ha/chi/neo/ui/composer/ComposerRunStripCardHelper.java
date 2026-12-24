package ha.chi.neo.ui.composer;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.ArrayList;
import java.util.List;

/**
 * ComposerRunStripView 辅助构造器：承载任务行、后台标签/停止按钮样式及排队消息条行构建。
 */
final class ComposerRunStripCardHelper {
    private ComposerRunStripCardHelper() {}

    static FrameLayout buildTaskProgressBar(Context ctx, NativeTheme theme, int done, int total, boolean allDone) {
        FrameLayout track = new FrameLayout(ctx);
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setColor(theme.tokens.bg3);
        trackBg.setCornerRadius(theme.dpF(2f));
        track.setBackground(trackBg);
        int barW = theme.dp(54);
        int barH = theme.dp(4);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(barW, barH);
        tlp.leftMargin = theme.dp(6);
        track.setLayoutParams(tlp);

        int pct = total > 0 ? Math.max(0, Math.min(100, Math.round(done * 100f / total))) : 0;
        int fillW = Math.round(barW * pct / 100f);
        if (fillW > 0) {
            View fill = new View(ctx);
            GradientDrawable fillBg = new GradientDrawable();
            fillBg.setColor(allDone ? theme.okColor : theme.accent);
            fillBg.setCornerRadius(theme.dpF(2f));
            fill.setBackground(fillBg);
            track.addView(fill, new FrameLayout.LayoutParams(fillW, barH));
        }
        return track;
    }

    static View buildTaskRow(Context ctx, NativeTheme theme, LiveStatusModels.TaskItem t) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(theme.dp(2), theme.dp(3), 0, 0);

        String st = t.status();
        if ("completed".equals(st)) {
            row.addView(ComposerPermStripView.makeIconView(ctx, theme, "ic_check", theme.okColor, 13), rightGapLp(theme, 8));
        } else if ("in_progress".equals(st)) {
            row.addView(ComposerPermStripView.makeIconView(ctx, theme, "ic_half", theme.accent, 13), rightGapLp(theme, 8));
        } else {
            row.addView(ComposerPermStripView.makeIconView(ctx, theme, "ic_ring", theme.tokens.fg3Decor, 13), rightGapLp(theme, 8));
        }

        int txtCol = "completed".equals(st) ? theme.tokens.fg3Decor
            : ("in_progress".equals(st) ? theme.accent : theme.fgSub);
        TextView tv = ComposerPermStripView.makeLabel(ctx, theme, t.displayText(), 12f, txtCol, false);
        if ("completed".equals(st)) {
            tv.setPaintFlags(tv.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        }
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!"completed".equals(st) && t.blocked() != null && !t.blocked().isEmpty()) {
            StringBuilder ids = new StringBuilder();
            for (int i = 0; i < t.blocked().size(); i++) {
                if (i > 0) ids.append(' ');
                ids.append('#').append(t.blocked().get(i));
            }
            TextView blk = ComposerPermStripView.makeLabel(ctx, theme,
                NativeTheme.f("等 {0}", ids.toString()), 11.5f, theme.tokens.fg3Decor, false);
            row.addView(blk, ComposerPermStripView.marginLeftLp(theme, 6));
        }
        return row;
    }

    static TextView buildBgKindTag(Context ctx, NativeTheme theme, String label) {
        TextView kindTag = ComposerPermStripView.makeLabel(ctx, theme, label, 11f, theme.fgSub, false);
        kindTag.setSingleLine(true);
        kindTag.setPadding(theme.dp(6), theme.dp(1), theme.dp(6), theme.dp(1));
        GradientDrawable tagBg = new GradientDrawable();
        tagBg.setColor(theme.tokens.bg3);
        tagBg.setCornerRadius(theme.dpF(6f));
        kindTag.setBackground(tagBg);
        return kindTag;
    }

    static TextView styleBgStopButton(NativeTheme theme, TextView stop, Runnable onClick) {
        stop.setIncludeFontPadding(false);
        stop.setSingleLine(true);
        stop.setGravity(Gravity.CENTER);
        stop.setClickable(true);
        stop.setFocusable(true);
        stop.setStateListAnimator(null);
        stop.setPadding(theme.dp(10), theme.dp(3), theme.dp(10), theme.dp(3));
        GradientDrawable stopBg = new GradientDrawable();
        stopBg.setColor(theme.tokens.bg3);
        stopBg.setCornerRadius(theme.dpF(8f));
        stopBg.setStroke(theme.borderPx(1f), theme.tokens.border);
        stop.setBackground(stopBg);
        stop.setOnClickListener(v -> onClick.run());
        return stop;
    }

    static void populateQueueStrip(
        Context ctx,
        NativeTheme theme,
        LinearLayout queueStrip,
        List<LiveStatusModels.QueueEntry> queue,
        boolean busy,
        boolean sealed,
        ComposerCallbacks callbacks
    ) {
        if (queue.isEmpty()) {
            if (queueStrip.getChildCount() > 0) queueStrip.removeAllViews();
            if (queueStrip.getVisibility() != View.GONE) queueStrip.setVisibility(View.GONE);
            return;
        }
        queueStrip.removeAllViews();
        queueStrip.setVisibility(View.VISIBLE);
        boolean anyHeld = false;
        for (LiveStatusModels.QueueEntry q : queue) {
            if (q.held()) { anyHeld = true; break; }
        }
        queueStrip.setBackground(null);
        queueStrip.setPadding(theme.dp(2), theme.dp(4), theme.dp(2), theme.dp(4));

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        String summary = anyHeld
            ? NativeTheme.f("点了停止，{0} 条已挂起，不会自动发出 · 点 ⚡ 发出", queue.size())
            : busy
                ? NativeTheme.f("待发 {0} 条 · 当前这一轮结束后依次发出", queue.size())
                : sealed
                    ? NativeTheme.f("待发 {0} 条 · 后台任务运行中", queue.size())
                    : NativeTheme.f("排队中 {0} 条", queue.size());
        TextView htv = ComposerPermStripView.makeLabel(ctx, theme, summary, 11.5f, theme.fgMuted, false);
        head.addView(htv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        List<String> allIds = new ArrayList<>(queue.size());
        for (LiveStatusModels.QueueEntry q : queue) allIds.add(q.id());
        TextView clearLink = makeUnderlinedLink(ctx, theme, NativeTheme.t("全部清除"), theme.fgMuted, () -> {
            if (callbacks != null) callbacks.onQueueClear(allIds);
        });
        head.addView(clearLink, ComposerPermStripView.marginLeftLp(theme, 8));
        queueStrip.addView(head, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int limit = Math.min(queue.size(), 4);
        for (int i = 0; i < limit; i++) {
            queueStrip.addView(buildQueueRow(ctx, theme, queue.get(i), callbacks));
        }
    }

    private static View buildQueueRow(
        Context ctx, NativeTheme theme, LiveStatusModels.QueueEntry q, ComposerCallbacks callbacks
    ) {
        LinearLayout item = new LinearLayout(ctx);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setGravity(Gravity.END);
        item.setPadding(0, theme.dp(6), 0, theme.dp(2));

        TextView bubble = ComposerPermStripView.makeLabel(ctx, theme, q.text().trim(), 14f, theme.fg, false);
        bubble.setSingleLine(false);
        bubble.setMaxLines(6);
        bubble.setEllipsize(TextUtils.TruncateAt.END);
        bubble.setLineSpacing(0f, 1.38f);
        bubble.setAlpha(0.75f);
        bubble.setPadding(theme.dp(14), theme.dp(10), theme.dp(14), theme.dp(10));
        int maxW = Math.min(theme.dp(680), Math.round(ctx.getResources().getDisplayMetrics().widthPixels * 0.85f));
        bubble.setMaxWidth(maxW);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.tokens.userBubble);
        bg.setCornerRadius(theme.dpF(theme.tokens.cornerBubbleDp));
        bg.setStroke(theme.borderPx(1f), theme.tokens.userBorder, theme.dpF(4f), theme.dpF(3f));
        bubble.setBackground(bg);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.END;
        item.addView(bubble, blp);

        LinearLayout acts = new LinearLayout(ctx);
        acts.setOrientation(LinearLayout.HORIZONTAL);
        acts.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        acts.setPadding(0, theme.dp(4), 0, 0);
        TextView nowLink = makeUnderlinedLink(ctx, theme, NativeTheme.t("立即发送"), theme.accent, () -> {
            if (callbacks != null) callbacks.onQueuePromote(q.id());
        });
        TextView rmLink = makeUnderlinedLink(ctx, theme, NativeTheme.t("撤销"), theme.fgMuted, () -> {
            if (callbacks != null) callbacks.onQueueRemove(q.id());
        });
        acts.addView(nowLink);
        acts.addView(rmLink, ComposerPermStripView.marginLeftLp(theme, 12));
        item.addView(acts, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return item;
    }

    private static TextView makeUnderlinedLink(
        Context ctx, NativeTheme theme, String text, int color, Runnable onClick
    ) {
        TextView tv = ComposerPermStripView.makeLabel(ctx, theme, text, 11.5f, color, false);
        tv.setPaintFlags(tv.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
        tv.setPadding(theme.dp(4), theme.dp(2), theme.dp(4), theme.dp(2));
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setStateListAnimator(null);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    static LinearLayout.LayoutParams rightGapLp(NativeTheme theme, int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = theme.dp(dpVal);
        return lp;
    }
}
