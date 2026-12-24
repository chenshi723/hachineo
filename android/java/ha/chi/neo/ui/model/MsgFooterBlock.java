package ha.chi.neo.ui.model;

/** 消息底栏块（元信息、快速复制正文与消息间距）。 */
public record MsgFooterBlock(
    String blockId,
    String msgId,
    String role,
    String meta,
    String copyText,
    boolean streaming,
    boolean copyTextTruncated
) implements UiBlock {
    public MsgFooterBlock(String blockId, String msgId, String role, String meta, String copyText, boolean streaming) {
        this(blockId, msgId, role, meta, copyText, streaming, false);
    }

    public MsgFooterBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        meta = UiBlock.safe(meta);
        copyText = UiBlock.safe(copyText);
    }

    @Override public String blockType() { return "msg_footer"; }
    @Override public String fallbackPlainText() { return meta; }

    public MsgFooterBlock withPatch(String nextMeta, Boolean nextStreaming) {
        return new MsgFooterBlock(
            blockId, msgId, role,
            nextMeta != null ? nextMeta : meta,
            copyText,
            nextStreaming != null ? nextStreaming : streaming,
            copyTextTruncated
        );
    }
}
