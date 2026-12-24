package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 折叠工具/思考步骤组块。 */
public record ToolGroupBlock(
    String blockId,
    String msgId,
    String role,
    String title,
    String summary,
    String status,
    boolean expanded,
    List<ToolEntry> items
) implements UiBlock {
    public ToolGroupBlock {
        blockId = UiBlock.safe(blockId);
        msgId = UiBlock.safe(msgId);
        role = UiBlock.safe(role);
        title = UiBlock.safe(title);
        summary = UiBlock.safe(summary);
        status = status == null || status.isEmpty() ? "done" : status;
        items = items == null ? List.of() : List.copyOf(items);
    }

    @Override public String blockType() { return "tool_group"; }

    public List<String> toolIds() {
        return toolIds(items);
    }

    /** Agent lookup for exactly the entries represented by this group or visible page. */
    public static List<String> toolIds(List<ToolEntry> entries) {
        if (entries.isEmpty()) return List.of();
        List<String> ids = new ArrayList<>(entries.size());
        for (ToolEntry entry : entries) if (!entry.id().isEmpty()) ids.add(entry.id());
        return List.copyOf(ids);
    }

    @Override
    public String fallbackPlainText() {
        return summary.isEmpty() ? title : (title + "：" + summary);
    }

    public ToolGroupBlock withExpanded(boolean next) {
        return next == expanded ? this : new ToolGroupBlock(blockId, msgId, role, title, summary, status, next, items);
    }

    public ToolGroupBlock withPatch(String nextTitle, String nextSummary, String nextStatus, List<ToolEntry> nextItems) {
        return new ToolGroupBlock(
            blockId, msgId, role,
            nextTitle != null ? nextTitle : title,
            nextSummary != null ? nextSummary : summary,
            nextStatus != null ? nextStatus : status,
            expanded,
            nextItems != null ? nextItems : items
        );
    }

    /** 应用跨页或后到的 tool_result 补丁，若无匹配条目返回 this（保持引用等价省 Diff）。 */
    public ToolGroupBlock applyToolResults(Map<String, ToolResultPatch> results) {
        if (results == null || results.isEmpty() || items.isEmpty()) return this;
        boolean changed = false;
        List<ToolEntry> updated = new ArrayList<>(items.size());
        for (ToolEntry e : items) {
            ToolResultPatch p = results.get(e.id());
            ToolEntry ne = e;
            if (p != null && ("running".equals(e.status()) || "background".equals(e.status())
                || "unknown".equals(e.status()) || e.outputPreview().isEmpty())) {
                ne = e.withResult(p.ok(), p.cancelled(), p.text());
                if (!ne.equals(e)) changed = true;
            }
            updated.add(ne);
        }
        if (!changed) return this;
        return new ToolGroupBlock(blockId, msgId, role, title, summary, computeGroupStatus(updated), expanded, updated);
    }

    /** 按 id 就地合并非空字段或追加新条目，重算组 status，无实质变更时返回 this。 */
    public ToolGroupBlock applyEntryPatchesFromMaps(List<Map<String, Object>> patches) {
        if (patches == null || patches.isEmpty()) return this;
        boolean changed = false;
        List<ToolEntry> updated = new ArrayList<>(items);
        for (Map<String, Object> p : patches) {
            if (p == null) continue;
            String pid = MiniJson.str(p, "id", "");
            if (pid.isEmpty()) continue;
            int idx = -1;
            for (int i = 0; i < updated.size(); i++) {
                if (pid.equals(updated.get(i).id())) { idx = i; break; }
            }
            if (idx >= 0) {
                ToolEntry cur = updated.get(idx);
                ToolEntry ne = new ToolEntry(
                    cur.id(),
                    nonEmpty(MiniJson.str(p, "kind", ""), cur.kind()),
                    nonEmpty(MiniJson.str(p, "name", ""), cur.name()),
                    presentStr(p, "summary", cur.summary()),
                    presentStr(p, "inputPreview", cur.inputPreview()),
                    presentStr(p, "outputPreview", cur.outputPreview()),
                    nonEmpty(MiniJson.str(p, "status", ""), cur.status())
                );
                if (!ne.equals(cur)) {
                    updated.set(idx, ne);
                    changed = true;
                }
            } else {
                updated.add(new ToolEntry(
                    pid,
                    MiniJson.str(p, "kind", "tool"),
                    MiniJson.str(p, "name", ""),
                    MiniJson.str(p, "summary", ""),
                    MiniJson.str(p, "inputPreview", ""),
                    MiniJson.str(p, "outputPreview", ""),
                    MiniJson.str(p, "status", "done")
                ));
                changed = true;
            }
        }
        if (!changed) return this;
        return new ToolGroupBlock(blockId, msgId, role, title, summary, computeGroupStatus(updated), expanded, updated);
    }

    public static String computeGroupStatus(List<ToolEntry> entries) {
        if (entries == null || entries.isEmpty()) return "done";
        boolean anyRunning = false, anyBg = false, anyErr = false, anyIntr = false, anyCancel = false, anyUnknown = false;
        for (ToolEntry e : entries) {
            if (e == null) continue;
            String s = e.status();
            if ("running".equals(s)) anyRunning = true;
            else if ("background".equals(s)) anyBg = true;
            else if ("error".equals(s) || "failed".equals(s)) anyErr = true;
            else if ("interrupted".equals(s)) anyIntr = true;
            else if ("cancelled".equals(s) || "stopped".equals(s)) anyCancel = true;
            else if ("unknown".equals(s)) anyUnknown = true;
        }
        if (anyRunning) return "running";
        if (anyBg) return "background";
        if (anyErr) return "error";
        if (anyIntr) return "interrupted";
        if (anyCancel) return "cancelled";
        if (anyUnknown) return "unknown";
        return "done";
    }

    private static String nonEmpty(String candidate, String fallback) {
        return candidate == null || candidate.isEmpty() ? fallback : candidate;
    }

    private static String presentStr(Map<String, Object> p, String key, String fallback) {
        Object v = p.get(key);
        return v instanceof String s ? s : fallback;
    }
}
