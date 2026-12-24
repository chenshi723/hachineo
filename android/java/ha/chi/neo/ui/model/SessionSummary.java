package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 会话列表摘要模型（P0 列表壳与 P2 左栏抽屉共用基础 record）。
 */
public record SessionSummary(
    String id,
    String title,
    long mtime,
    long pinned,
    boolean misc,
    int sizeKb,
    String cwd,
    String engine
) {
    public SessionSummary {
        id = UiBlock.safe(id);
        title = UiBlock.safe(title);
        cwd = UiBlock.safe(cwd);
        engine = UiBlock.safe(engine).trim();
    }

    public SessionSummary(
        String id, String title, long mtime, long pinned, boolean misc, int sizeKb, String cwd
    ) {
        this(id, title, mtime, pinned, misc, sizeKb, cwd, "");
    }

    public record Page(List<SessionSummary> sessions, int total, String workspace) {}

    public static Page parsePage(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<Object> rawList = MiniJson.asArr(root.get("sessions"));
        List<SessionSummary> out = new ArrayList<>(rawList.size());
        for (Object item : rawList) {
            Map<String, Object> m = MiniJson.asObj(item);
            String id = MiniJson.str(m, "id", "");
            if (id.isEmpty()) continue;
            String title = MiniJson.str(m, "title", "").trim();
            if (title.isEmpty()) title = "(无标题)";
            long mtime = MiniJson.numTimestampMs(m, "mtime", 0L);
            long pinned = MiniJson.numTimestampMs(m, "pinned", 0L);
            boolean misc = MiniJson.bool(m, "misc", false);
            int sizeKb = MiniJson.numInt(m, "sizeKb", 0);
            String cwd = MiniJson.str(m, "cwd", "");
            String engine = MiniJson.str(m, "engine", "");
            out.add(new SessionSummary(id, title, mtime, pinned, misc, sizeKb, cwd, engine));
        }
        int total = MiniJson.numInt(root, "total", out.size());
        String ws = MiniJson.str(root, "workspace", "");
        return new Page(Collections.unmodifiableList(out), total, ws);
    }
}
