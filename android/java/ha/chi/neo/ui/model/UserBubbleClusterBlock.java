package ha.chi.neo.ui.model;

import java.util.List;

/** 用户同条消息多段合并单气泡块（客户端视图聚簇目标）。 */
public record UserBubbleClusterBlock(
    String blockId,
    String msgId,
    String role,
    List<ParagraphBlock> items
) implements UiBlock {
    public UserBubbleClusterBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = role == null || role.isEmpty() ? "user" : role;
        items = items == null ? List.of() : List.copyOf(items);
    }

    @Override public String blockType() { return "user_bubble_cluster"; }

    @Override
    public String fallbackPlainText() {
        if (items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(items.get(i).fallbackPlainText());
        }
        return sb.toString();
    }
}
