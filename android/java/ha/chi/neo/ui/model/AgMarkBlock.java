package ha.chi.neo.ui.model;

/** 子代理完成/状态内联标记块（对齐 Web .ag-mark）。 */
public record AgMarkBlock(
    String blockId,
    String msgId,
    String role,
    String name,
    String status,
    String text
) implements UiBlock {
    public AgMarkBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = role == null || role.isEmpty() ? "assistant" : role;
        name = UiBlock.safe(name);
        status = status == null || status.isEmpty() ? "done" : status;
        text = UiBlock.safe(text);
    }

    @Override public String blockType() { return "ag_mark"; }

    @Override
    public String fallbackPlainText() {
        if (!text.isEmpty()) return text;
        String suffix = "done".equals(status) ? "完成" : ("stopped".equals(status) ? "已停止" : "失败");
        return name.isEmpty() ? suffix : ("← " + name + " " + suffix);
    }
}
