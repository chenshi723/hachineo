package ha.chi.neo.ui.model;

/** 水平分隔线块。 */
public record DividerBlock(
    String blockId,
    String msgId,
    String role
) implements UiBlock {
    public DividerBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
    }

    @Override public String blockType() { return "divider"; }
    @Override public String fallbackPlainText() { return "────────"; }
}
