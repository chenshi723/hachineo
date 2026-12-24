package ha.chi.neo.ui.model;

import java.util.List;

/** 块级数学公式块（常用公式原生 Unicode + 上下标渲染；复杂矩阵/多重积分卡片按需打开离线 KaTeX 预览）。 */
public record MathBlock(
    String blockId,
    String msgId,
    String role,
    String tex,
    String unicode,
    List<InlineSpan> spans,
    boolean complex
) implements UiBlock {
    public MathBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        tex = UiBlock.safe(tex);
        unicode = unicode == null || unicode.isEmpty() ? tex : unicode;
        spans = spans == null ? List.of() : List.copyOf(spans);
    }

    @Override public String blockType() { return "math"; }

    @Override public String fallbackPlainText() { return unicode.isEmpty() ? tex : unicode; }
}
