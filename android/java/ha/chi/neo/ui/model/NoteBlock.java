package ha.chi.neo.ui.model;

/** 提示/压缩分界/报错/未完成提醒块（支持 noteKey 原地 update_block 覆盖）。 */
public record NoteBlock(
    String blockId,
    String msgId,
    String role,
    String noteKey,
    String kind,
    String text
) implements UiBlock {
    public NoteBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        noteKey = UiBlock.safe(noteKey);
        kind = kind == null || kind.isEmpty() ? "info" : kind;
        text = UiBlock.safe(text);
    }

    @Override public String blockType() { return "note"; }

    @Override public String fallbackPlainText() { return text; }

    public NoteBlock withPatch(String nextText, String nextKind) {
        return new NoteBlock(
            blockId, msgId, role, noteKey,
            nextKind != null && !nextKind.isEmpty() ? nextKind : kind,
            nextText != null ? nextText : text
        );
    }
}
