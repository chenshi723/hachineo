package ha.chi.neo.ui.model;

/** 未知未来块类型的安全降级模型（护栏 2 & 护栏 3：永不崩溃，必有非空兜底文本）。 */
public record UnknownBlock(
    String blockId,
    String msgId,
    String role,
    String rawType,
    String fallbackText
) implements UiBlock {
    public UnknownBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        rawType = rawType == null || rawType.isEmpty() ? "unknown" : rawType;
        fallbackText = fallbackText == null || fallbackText.isEmpty() ? ("[" + rawType + "]") : fallbackText;
    }

    @Override public String blockType() { return rawType; }
    @Override public String fallbackPlainText() { return fallbackText; }
}
