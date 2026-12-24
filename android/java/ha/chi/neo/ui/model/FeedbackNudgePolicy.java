package ha.chi.neo.ui.model;

/**
 * 第 3 轮任务完成后的一次性轻反馈提示策略（纯 JVM，零 android.* 依赖）：
 * - 仅统计正常完成的 AI 轮次（run_end 且未中断），按 runKey 去重；
 * - 达到 MIN_TURNS 且用户未点击过任一按钮/关闭，且界面空闲无顶栏提示与权限审批时展示；
 * - 一旦点击任一动作或关闭即永久标记 dismissed，零弹窗打断、零遥测。
 */
public final class FeedbackNudgePolicy {
    public static final int MIN_TURNS = 3;
    public static final String PREF_TURNS = "feedback_nudge_turns";
    public static final String PREF_DISMISSED = "feedback_nudge_dismissed";

    private FeedbackNudgePolicy() {}

    public static boolean isCompletedRunEvent(String kind, boolean aborted) {
        return !aborted && ("run_end".equals(kind) || "done".equals(kind));
    }

    public static int nextTurnCount(int currentTurns, boolean dismissed, String runKey, String lastCountedRunKey) {
        int safe = Math.max(0, currentTurns);
        if (dismissed || safe >= MIN_TURNS) return safe;
        if (runKey != null && !runKey.isEmpty() && runKey.equals(lastCountedRunKey)) return safe;
        return safe + 1;
    }

    public static boolean shouldShow(
        int completedTurns, boolean dismissed, boolean hasActiveNotice, boolean hasTopBanner,
        boolean blankConversation, boolean loadingInitial, boolean liveStreaming, boolean hasPendingPerm
    ) {
        if (dismissed || completedTurns < MIN_TURNS) return false;
        if (hasActiveNotice || hasTopBanner || blankConversation || loadingInitial || liveStreaming || hasPendingPerm) {
            return false;
        }
        return true;
    }
}
