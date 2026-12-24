package ha.chi.neo.ui.chat.contract;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MathBlock;

import java.util.List;

/** Block 绑定器向聊天宿主派发交互事件与读取宿主态的单向回调契约。 */
public interface BlockHostCallbacks {
    int HIDE_COPY = 1;
    int HIDE_RESEND = 2;
    int HIDE_SHARE = 4;
    int HIDE_MARK = 8;
    int HIDE_DEL = 16;

    void onCopyText(String text, String label);
    void onLinkClick(String url);
    void onImageClick(ImageBlock block);
    void onMathCardClick(MathBlock block);
    void onToggleToolGroup(String blockId);
    default void onToolPage(ha.chi.neo.ui.model.ToolPageBlock button) {}
    void onLongPressMessage(String msgId);
    /** 带触发块与块内字符偏移的长按消息入口（用于弹窗自动定位并默认选中长按段落）。 */
    default void onLongPressMessage(String msgId, String anchorBlockId, int anchorCharOffset) {
        onLongPressMessage(msgId);
    }
    boolean isToolGroupExpanded(String blockId);
    int getCodeScrollX(String blockId);
    void saveCodeScrollX(String blockId, int scrollX);

    /** P2：查询待确认权限完整元数据（含 ask_question 选项、suggestions 始终允许规则与敏感 guard）。 */
    default LiveStatusModels.PendingPermInfo getPendingPerm(String permId) {
        return null;
    }

    /** P2：查询当前工具组派出的子代理联络簿条目（供 AgentsCard 懒拉取入口展示）。 */
    default List<DrawerModels.AgentRecord> getAgentsForToolIds(List<String> toolIds) {
        return List.of();
    }

    /** P2：查询某条消息是否已加入书签。 */
    default boolean isMessageBookmarked(String msgId) {
        return false;
    }

    /** M2：查询长代码块是否已展开全部（默认折叠前 120 行）。 */
    default boolean isCodeExpanded(String blockId) {
        return false;
    }

    /** M2：持久化长代码块展开/收起状态。 */
    default void setCodeExpanded(String blockId, boolean expanded) {}

    /** M1/M3：查询或持久化工具步骤条目展开状态（避免 RecyclerView 复用丢失）。 */
    default boolean isToolStepExpanded(String entryId) {
        return false;
    }

    default void setToolStepExpanded(String entryId, boolean expanded) {}

    /** M1/M3：查询或持久化子代理条展开状态。 */
    default boolean isAgentsStripExpanded(String blockId) {
        return false;
    }

    default void setAgentsStripExpanded(String blockId, boolean expanded) {}

    /** R2.6：按角色返回消息底栏动作隐藏位掩码（HIDE_*）。 */
    default int getMsgActsHideMask(boolean isUser) {
        return 0;
    }

    /** R2.6：用户点击允许加载外链图片占位时通知宿主放行。 */
    default void onAllowExternalImage(String url) {}

    /** 点击 Mermaid 流程图卡片时打开全屏缩放/源码弹窗。 */
    default void onMermaidClick(ha.chi.neo.ui.model.CodeBlock block) {}
}
