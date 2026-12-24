package ha.chi.neo.ui.model;

/**
 * 原生聊天流统一块协议（纯 JVM 零 Android 依赖）。
 * 护栏 2 强契约：所有 UiBlock 实现必须提供永不为 null 的 fallbackPlainText()。
 */
public sealed interface UiBlock permits
    MsgHeaderBlock,
    ParagraphBlock,
    MsgProseBlock,
    CodeBlock,
    TableBlock,
    MathBlock,
    ImageBlock,
    UserImageGridBlock,
    UserBubbleClusterBlock,
    ToolGroupBlock,
    ToolStepRowBlock,
    ToolPageBlock,
    AgMarkBlock,
    PermCardBlock,
    NoteBlock,
    DividerBlock,
    MsgFooterBlock,
    UnknownBlock {

    String blockId();
    String msgId();
    String role();
    String blockType();

    /** 防爆舱纯文本兜底（永不返回 null）。 */
    String fallbackPlainText();

    static String safe(String s) {
        return s == null ? "" : s;
    }
}
