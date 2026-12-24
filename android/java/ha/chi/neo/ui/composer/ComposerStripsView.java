package ha.chi.neo.ui.composer;

import android.content.Context;
import android.widget.LinearLayout;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.List;

/**
 * 输入框上方 4 条纯原生交互状态带协调器（委托 ComposerPermStripView 与 ComposerRunStripView）：
 * 1. #intr-card（中断恢复卡）
 * 2. #queue-strip（待发排队消息列表）
 * 3. #run-strip（任务清单折叠进度条 + 后台任务列表）
 * 4. 权限快捷条
 */
final class ComposerStripsView extends LinearLayout {
    private final ComposerPermStripView permStrip;
    private final ComposerRunStripView runStrip;

    ComposerStripsView(Context ctx, NativeTheme theme, ComposerCallbacks callbacks) {
        super(ctx);
        setOrientation(VERTICAL);

        permStrip = new ComposerPermStripView(ctx, theme, callbacks);
        runStrip = new ComposerRunStripView(ctx, theme, callbacks);

        addView(permStrip.intrCard());
        addView(runStrip.queueStrip());
        addView(runStrip.runStrip());
        addView(permStrip.permBar());
    }

    void setTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        permStrip.setTheme(nextTheme);
        runStrip.setTheme(nextTheme);
    }

    void resetForSession() {
        runStrip.resetForSession();
        permStrip.clearInterruptedClicks();
        permStrip.updatePerms(List.of());
        permStrip.updateInterrupted(null);
    }

    void releaseInterruptedClick(String runId) { permStrip.releaseInterruptedClick(runId); }

    void destroy() {
        runStrip.destroy();
    }

    void updateState(
        List<LiveStatusModels.PendingPermInfo> perms,
        List<LiveStatusModels.TaskItem> tasks,
        List<LiveStatusModels.BgTaskInfo> bgList,
        List<LiveStatusModels.QueueEntry> queue,
        LiveStatusModels.InterruptedRun intr,
        boolean busy,
        boolean sealed
    ) {
        permStrip.updatePerms(perms);
        runStrip.updateState(tasks, bgList, queue, busy, sealed);
        permStrip.updateInterrupted(intr);
    }
}
