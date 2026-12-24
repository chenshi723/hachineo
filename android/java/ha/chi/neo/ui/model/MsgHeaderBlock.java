package ha.chi.neo.ui.model;

/** 消息头块（用户 / Antigravity / 系统标签 + 流式呼吸状态）。 */
public record MsgHeaderBlock(
    String blockId,
    String msgId,
    String role,
    String label,
    String badge,
    boolean streaming
) implements UiBlock {
    public MsgHeaderBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        label = UiBlock.safe(label);
        badge = UiBlock.safe(badge);
    }

    @Override public String blockType() { return "msg_header"; }

    @Override
    public String fallbackPlainText() {
        return label.isEmpty() ? role : label;
    }

    public String displayBadge(boolean minimalLight) {
        return minimalLight && "assistant".equals(role) && "等待中".equals(badge) ? "" : badge;
    }

    public MsgHeaderBlock withStreaming(boolean nextStreaming, String nextBadge) {
        return new MsgHeaderBlock(blockId, msgId, role, label, nextBadge != null ? nextBadge : badge, nextStreaming);
    }
}
