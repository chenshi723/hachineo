package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeStreamEvent;

import java.util.List;

/**
 * 聊天控制器与流式派发辅助共享的全局事件监听接口（避免同包双向互引）。
 */
interface ChatGlobalListener {
    void onGlobalStreamEvent(NativeStreamEvent ev);
    default void onSseReconnectFullSync() {}
    void onSessionAdopted(String newSessionId);
    default void onSessionSwitched(String fromSid, String toSid) { onSessionAdopted(toSid); }
    default void onSessionPageTasks(String sid, List<LiveStatusModels.TaskItem> tasks, long fetchStartMs) {}
    void onAgentsUpdated();
    void onBookmarksUpdated();
    void onJumpLanded(int blockIndex, String toastMsg);
    default void onJumpLanded(int blockIndex, String targetBlockId, String toastMsg) { onJumpLanded(blockIndex, toastMsg); }
}
