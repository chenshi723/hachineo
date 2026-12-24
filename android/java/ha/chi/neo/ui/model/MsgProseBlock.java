package ha.chi.neo.ui.model;

import java.util.List;

/**
 * 相邻纯文本段可选合并块（显式建模于 ui/model/，供跨段连贯排版与自由选字使用）。
 */
public record MsgProseBlock(
    String blockId,
    String msgId,
    String role,
    String text,
    List<InlineSpan> spans
) implements UiBlock {
    public MsgProseBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        text = UiBlock.safe(text);
        spans = spans == null ? List.of() : List.copyOf(spans);
    }

    @Override public String blockType() { return "msg_prose"; }

    @Override public String fallbackPlainText() { return text; }
}
