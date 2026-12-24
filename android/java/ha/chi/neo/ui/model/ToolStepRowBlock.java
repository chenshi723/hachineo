package ha.chi.neo.ui.model;

import java.util.List;

/**
 * 展开态多步工具组的单行虚拟化块（客户端视图投影目标，纯 JVM 零 Android 依赖）：
 * - 将 50~500 步工具组拆为独立 RecyclerView 条目，避免单 ViewHolder 同帧实例化数百 View；
 * - 视觉上保留左侧 1dp 竖向导引线与 6dp 步间距，与折叠前 1:1 像素一致。
 */
public record ToolStepRowBlock(
    String blockId,
    String msgId,
    String role,
    String groupBlockId,
    String stepKey,
    boolean isBatch,
    String category,
    boolean allImages,
    List<ToolEntry> entries,
    int startIndex,
    boolean first,
    boolean last,
    List<String> trailingAgentToolIds,
    boolean hasTrailingPage
) implements UiBlock {
    public ToolStepRowBlock(
        String blockId, String msgId, String role, String groupBlockId,
        String stepKey, boolean isBatch, String category, boolean allImages,
        List<ToolEntry> entries, int startIndex, boolean first, boolean last,
        List<String> trailingAgentToolIds
    ) {
        this(blockId, msgId, role, groupBlockId, stepKey, isBatch, category, allImages,
            entries, startIndex, first, last, trailingAgentToolIds, false);
    }

    public ToolStepRowBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = role == null || role.isEmpty() ? "assistant" : role;
        groupBlockId = UiBlock.safe(groupBlockId);
        stepKey = UiBlock.safe(stepKey);
        category = UiBlock.safe(category);
        entries = entries == null ? List.of() : List.copyOf(entries);
        trailingAgentToolIds = last && trailingAgentToolIds != null ? List.copyOf(trailingAgentToolIds) : List.of();
    }

    @Override public String blockType() { return "tool_step_row"; }

    @Override
    public String fallbackPlainText() {
        if (entries.isEmpty()) return "";
        ToolEntry firstEntry = entries.get(0);
        if (entries.size() == 1) {
            return firstEntry.summary().isEmpty() ? firstEntry.name() : firstEntry.summary();
        }
        return firstEntry.name() + " (" + entries.size() + ")";
    }
}
