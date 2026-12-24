package ha.chi.neo.ui.model;

/** 客户端投影的工具步骤翻页按钮；[start, end) 是生成按钮时显示的页，而非目标页。 */
public record ToolPageBlock(
    String blockId, String msgId, String role, String groupBlockId,
    boolean older, int remaining, int start, int end, long viewGen
) implements UiBlock {
    public ToolPageBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = role == null || role.isEmpty() ? "assistant" : role;
        groupBlockId = UiBlock.safe(groupBlockId);
    }

    @Override public String blockType() { return "tool_page"; }

    @Override public String fallbackPlainText() {
        return older
            ? "更早的 " + remaining + " 步"
            : "下一步 · " + remaining + " 个步骤";
    }
}
