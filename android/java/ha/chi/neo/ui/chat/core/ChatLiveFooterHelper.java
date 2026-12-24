package ha.chi.neo.ui.chat.core;

import android.content.Context;
import android.view.ViewGroup;

import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ComposerTextUtil;
import ha.chi.neo.ui.model.DividerBlock;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.MsgHeaderBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.LivenessDotsView;

import java.util.List;
import java.util.Locale;

/**
 * 活跃流式尾项（VT_LIVE_FOOTER）模式决策与 ViewHolder 绑定辅助类：
 * - resolveLivenessMode 与 hasAssistantBlocksInLiveTurn 保持纯 JVM 可测（零 android.* 调用）。
 */
public final class ChatLiveFooterHelper {
    public enum FooterDiffOp { NONE, INSERT, REMOVE, CHANGE }
    public enum Phase { IDLE, WAITING, THINKING, TOOLING, STREAMING, COMPACTING }

    public record FooterState(LivenessDotsView.Mode mode, String label, boolean slow) {
        public FooterState(LivenessDotsView.Mode mode, String label) {
            this(mode, label, false);
        }

        public FooterState {
            mode = mode == null ? LivenessDotsView.Mode.HIDDEN : mode;
            label = label == null ? "" : label;
            slow = mode != LivenessDotsView.Mode.HIDDEN && slow;
        }

        public boolean showFooter() {
            return mode != LivenessDotsView.Mode.HIDDEN;
        }
    }

    public static final FooterState HIDDEN = new FooterState(LivenessDotsView.Mode.HIDDEN, "", false);
    public static final long STREAMING_SILENT_HINT_MS = 4_000L;
    public static final long STREAMING_SILENT_SLOW_MS = 30_000L;

    public static final class FooterViewHolder extends RecyclerView.ViewHolder {
        public final LivenessDotsView view;

        public FooterViewHolder(LivenessDotsView view) {
            super(view);
            this.view = view;
        }
    }

    private ChatLiveFooterHelper() {}

    public static FooterState normalize(FooterState state) {
        return state == null ? HIDDEN : state;
    }

    /** 纯 JVM 可测活跃模式判定：非流式 -> HIDDEN；有内容块 -> TAIL；仅等待输出 -> DOTS。 */
    public static LivenessDotsView.Mode resolveLivenessMode(boolean liveStreaming, boolean hasAssistantBlocks) {
        if (!liveStreaming) return LivenessDotsView.Mode.HIDDEN;
        return hasAssistantBlocks ? LivenessDotsView.Mode.TAIL : LivenessDotsView.Mode.DOTS;
    }

    /** 纯 JVM 可测完整尾块状态解析：压缩上下文时附带本地化状态提示。 */
    public static FooterState resolveState(ChatState state) {
        return resolveState(state, null, 0L);
    }

    /** 纯 JVM 可测多阶段活跃态解析（支持 WAITING「等待回复 · Ns」/ THINKING / TOOLING / STREAMING / COMPACTING）。 */
    public static FooterState resolveState(ChatState state, Phase phase, long elapsedSec) {
        boolean hasPhase = phase != null && phase != Phase.IDLE;
        if (state == null || (!state.liveStreaming() && !hasPhase)) return HIDDEN;
        boolean hasContent = hasAssistantBlocksInLiveTurn(state.blocks());
        boolean compacting = state.contextUsage().compacting() || phase == Phase.COMPACTING;
        LivenessDotsView.Mode mode = resolveLivenessMode(true, hasContent);
        if (phase == Phase.WAITING && !hasContent) {
            mode = LivenessDotsView.Mode.DOTS;
        } else if (phase == Phase.THINKING || phase == Phase.TOOLING || phase == Phase.STREAMING) {
            mode = hasContent ? LivenessDotsView.Mode.TAIL : LivenessDotsView.Mode.DOTS;
        }
        String label = "";
        if (compacting) {
            label = NativeTheme.t("正在压缩上下文…");
        } else if (phase == Phase.THINKING) {
            String sec = elapsedSec >= 3L ? (" · " + formatDur(elapsedSec * 1000L)) : "";
            label = NativeTheme.t("思考中") + sec;
        } else if (mode == LivenessDotsView.Mode.DOTS && elapsedSec > 0L) {
            label = NativeTheme.f("等待回复 · {0} 秒", elapsedSec);
        }
        boolean slow = !compacting && phase == Phase.WAITING && elapsedSec >= 30L;
        return new FooterState(mode, label, slow);
    }

    /** 纯 JVM 可测带后台任务字节与静默计时解析（C4 对齐 Web .run-phase / .run-phase.slow）。 */
    public static FooterState resolveState(
        ChatState state,
        Phase phase,
        long elapsedSec,
        List<LiveStatusModels.BgTaskInfo> bgTasks,
        long nowMs
    ) {
        return resolveState(state, phase, elapsedSec, bgTasks, nowMs, 0L);
    }

    /** 纯 JVM 可测带后台任务字节与流式静默计时解析：STREAMING 静默 >= 4s 时显示「正在处理 · Ns」，>= 30s 标慢。 */
    public static FooterState resolveState(
        ChatState state,
        Phase phase,
        long elapsedSec,
        List<LiveStatusModels.BgTaskInfo> bgTasks,
        long nowMs,
        long lastActivityAtMs
    ) {
        FooterState base = resolveState(state, phase, elapsedSec);
        if (base.mode() == LivenessDotsView.Mode.HIDDEN) return base;
        if (state.contextUsage().compacting() || phase == Phase.COMPACTING) return base;
        if (bgTasks != null && !bgTasks.isEmpty()) {
            int count = bgTasks.size();
            long totalBytes = 0L;
            long latestSilentActivityMs = 0L;
            boolean anySilentEligible = false;
            long earliestStartMs = Long.MAX_VALUE;
            for (LiveStatusModels.BgTaskInfo t : bgTasks) {
                if (t == null) continue;
                if (t.bytes() > 0L) totalBytes += t.bytes();
                if (t.startedAt() > 0L && t.startedAt() < earliestStartMs) earliestStartMs = t.startedAt();
                String type = t.type();
                boolean silentEligible = t.observable() && !t.oneShot()
                    && !"daemon".equals(type) && !"monitor".equals(type);
                if (silentEligible) {
                    anySilentEligible = true;
                    long act = t.lastActiveAt() > 0L ? t.lastActiveAt() : t.startedAt();
                    if (act > latestSilentActivityMs) latestSilentActivityMs = act;
                }
            }
            String cnt = count > 1 ? (" (" + count + ")") : "";
            String sz = totalBytes > 0L ? (" · " + ComposerTextUtil.formatBytes(totalBytes)) : "";
            long idleMs = (anySilentEligible && latestSilentActivityMs > 0L && nowMs > latestSilentActivityMs)
                ? (nowMs - latestSilentActivityMs) : 0L;
            String label;
            boolean slow;
            if (idleMs >= 90_000L) {
                label = NativeTheme.t("等待后台任务") + cnt + sz + " · " + NativeTheme.t("静默") + " " + formatDur(idleMs);
                slow = true;
            } else {
                long runMs = (earliestStartMs < Long.MAX_VALUE && nowMs > earliestStartMs)
                    ? (nowMs - earliestStartMs) : Math.max(0L, elapsedSec * 1000L);
                String sec = runMs >= 3000L ? (" · " + formatDur(runMs)) : "";
                label = NativeTheme.t("等待后台任务") + cnt + sz + sec;
                slow = base.slow();
            }
            return new FooterState(base.mode(), label, slow);
        }
        if (base.mode() == LivenessDotsView.Mode.TAIL && base.label().isEmpty() && phase == Phase.TOOLING) {
            return new FooterState(LivenessDotsView.Mode.TAIL, NativeTheme.t("等待工具返回…"), false);
        }
        if (base.mode() == LivenessDotsView.Mode.TAIL && base.label().isEmpty()
                && phase == Phase.STREAMING && lastActivityAtMs > 0L && nowMs > lastActivityAtMs) {
            long silentMs = nowMs - lastActivityAtMs;
            if (silentMs >= STREAMING_SILENT_HINT_MS) {
                return new FooterState(
                    LivenessDotsView.Mode.TAIL,
                    NativeTheme.t("正在处理") + " · " + formatDur(silentMs),
                    silentMs >= STREAMING_SILENT_SLOW_MS
                );
            }
        }
        return base;
    }

    /** 纯 JVM 可测耗时格式化（对齐 Web 03-perm-status.js fmtDur）。 */
    public static String formatDur(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        if (sec < 60L) return sec + "s";
        long m = sec / 60L;
        if (m < 60L) return String.format(Locale.US, "%dm %02ds", m, sec % 60L);
        return String.format(Locale.US, "%dh %02dm", m / 60L, m % 60L);
    }

    public static int adapterPositionForBlock(int blockIndex, int blockCount) {
        return (blockIndex >= 0 && blockIndex < blockCount) ? blockIndex : -1;
    }

    public static boolean isLiveFooterPosition(int pos, int blockCount, boolean showFooter) {
        return showFooter && blockCount >= 0 && pos == blockCount;
    }

    public static int itemCountFor(int blockCount, boolean showFooter) {
        return Math.max(0, blockCount) + (showFooter ? 1 : 0);
    }

    public static FooterDiffOp resolveFooterDiffOp(FooterState prev, FooterState next) {
        FooterState a = normalize(prev);
        FooterState b = normalize(next);
        if (a.equals(b)) return FooterDiffOp.NONE;
        if (!a.showFooter() && b.showFooter()) return FooterDiffOp.INSERT;
        if (a.showFooter() && !b.showFooter()) return FooterDiffOp.REMOVE;
        return FooterDiffOp.CHANGE;
    }

    public static FooterState applyFooterState(
        RecyclerView.Adapter<?> adapter,
        FooterState prev,
        FooterState next,
        int blockCount
    ) {
        FooterState target = normalize(next);
        FooterDiffOp op = resolveFooterDiffOp(prev, target);
        int pos = Math.max(0, blockCount);
        if (adapter != null) {
            switch (op) {
                case INSERT -> adapter.notifyItemInserted(pos);
                case REMOVE -> adapter.notifyItemRemoved(pos);
                case CHANGE -> adapter.notifyItemChanged(pos, "footer");
                case NONE -> {}
            }
        }
        return target;
    }

    /** 纯 JVM 可测当前活跃轮次是否已产出至少一个助手正文/代码块/工具组内容块。 */
    public static boolean hasAssistantBlocksInLiveTurn(List<UiBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) return false;
        for (int i = blocks.size() - 1; i >= 0; i--) {
            UiBlock b = blocks.get(i);
            if (b == null) continue;
            if ("user".equals(b.role())) break;
            if ("assistant".equals(b.role())
                && !(b instanceof MsgHeaderBlock)
                && !(b instanceof MsgFooterBlock)
                && !(b instanceof DividerBlock)) {
                return true;
            }
        }
        return false;
    }

    public static FooterViewHolder createHolder(Context ctx, NativeTheme theme) {
        LivenessDotsView v = new LivenessDotsView(ctx, theme);
        v.setLayoutParams(new RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        return new FooterViewHolder(v);
    }

    public static void bindHolder(
        FooterViewHolder holder,
        LivenessDotsView.Mode mode,
        String label,
        NativeTheme theme
    ) {
        bindHolder(holder, mode, label, theme, false);
    }

    public static void bindHolder(
        FooterViewHolder holder,
        LivenessDotsView.Mode mode,
        String label,
        NativeTheme theme,
        boolean slow
    ) {
        if (holder == null) return;
        holder.view.setTheme(theme);
        holder.view.setMode(mode, label, slow);
    }
}
