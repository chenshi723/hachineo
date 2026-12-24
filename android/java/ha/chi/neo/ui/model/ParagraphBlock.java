package ha.chi.neo.ui.model;

import java.util.List;

/** 富文本段落块（正文 / 标题 / 引用 / 列表 / 任务清单 + 行内 span）。 */
public record ParagraphBlock(
    String blockId,
    String msgId,
    String role,
    String variant,
    int level,
    int indent,
    String marker,
    boolean checked,
    String text,
    List<InlineSpan> spans
) implements UiBlock {
    public ParagraphBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        variant = variant == null || variant.isEmpty() ? "body" : variant;
        marker = UiBlock.safe(marker);
        text = UiBlock.safe(text);
        spans = spans == null ? List.of() : List.copyOf(spans);
    }

    @Override public String blockType() { return "paragraph"; }

    @Override
    public String fallbackPlainText() {
        if (!marker.isEmpty()) return marker + " " + text;
        return text;
    }

    public ParagraphBlock withText(String nextText, List<InlineSpan> nextSpans) {
        return new ParagraphBlock(
            blockId, msgId, role, variant, level, indent, marker, checked,
            nextText != null ? nextText : text,
            nextSpans != null ? nextSpans : spans
        );
    }
}
