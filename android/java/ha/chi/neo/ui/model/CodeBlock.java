package ha.chi.neo.ui.model;

import java.util.List;

/** 围栏代码块（携带 vendor/hljs 预计算高亮 span 与闭合状态）。 */
public record CodeBlock(
    String blockId,
    String msgId,
    String role,
    String lang,
    String code,
    List<CodeToken> tokens,
    boolean closed,
    int lineCount,
    boolean truncated
) implements UiBlock {
    public CodeBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        lang = UiBlock.safe(lang);
        code = UiBlock.safe(code);
        tokens = tokens == null ? List.of() : List.copyOf(tokens);
        lineCount = Math.max(1, lineCount);
    }

    @Override public String blockType() { return "code"; }

    @Override
    public String fallbackPlainText() {
        return lang.isEmpty() ? code : ("[" + lang + "]\n" + code);
    }
}
