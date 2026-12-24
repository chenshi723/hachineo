package ha.chi.neo.ui.chat.contract;

/** 业务动作下沉槽（供 P2 权限确认 / 重发 / 书签动作扩展）。 */
public interface BlockActionSink {
    void onBlockAction(String action, String blockId, String payload);
}
