package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 左栏抽屉数据（全文搜索、回收站、书签、子代理联络簿与子代理步骤）JSON 解码器。
 */
public final class DrawerCodec {
    private DrawerCodec() {}

    public static DrawerModels.SearchResultPage parseSearchResults(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        String q = MiniJson.str(root, "q", "");
        List<Object> raw = MiniJson.asArr(root.get("results"));
        List<DrawerModels.SearchHit> out = new ArrayList<>(raw.size());
        for (Object o : raw) {
            Map<String, Object> m = MiniJson.asObj(o);
            String id = MiniJson.str(m, "id", "");
            if (id.isEmpty()) continue;
            out.add(new DrawerModels.SearchHit(
                id,
                MiniJson.str(m, "title", ""),
                MiniJson.str(m, "snippet", ""),
                MiniJson.numInt(m, "count", 0),
                MiniJson.bool(m, "inTitle", false),
                MiniJson.numTimestampMs(m, "mtime", 0L),
                MiniJson.numTimestampMs(m, "pinned", 0L),
                MiniJson.numInt(m, "sizeKb", 0),
                MiniJson.str(m, "cwd", "")
            ));
        }
        return new DrawerModels.SearchResultPage(q, out, MiniJson.numInt(root, "total", out.size()));
    }

    public static DrawerModels.TrashPage parseTrashPage(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<Object> raw = MiniJson.asArr(root.get("items"));
        List<DrawerModels.TrashItem> out = new ArrayList<>(raw.size());
        for (Object o : raw) {
            Map<String, Object> m = MiniJson.asObj(o);
            String id = MiniJson.str(m, "id", "");
            if (id.isEmpty()) continue;
            out.add(new DrawerModels.TrashItem(
                id,
                MiniJson.str(m, "title", id),
                MiniJson.numTimestampMs(m, "deletedAt", 0L),
                MiniJson.numLong(m, "size", 0L),
                MiniJson.bool(m, "purgePending", false)
            ));
        }
        return new DrawerModels.TrashPage(out, MiniJson.numInt(root, "keepDays", 30));
    }

    public static List<DrawerModels.BookmarkItem> parseBookmarks(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<Object> raw = MiniJson.asArr(root.get("items"));
        List<DrawerModels.BookmarkItem> out = new ArrayList<>(raw.size());
        for (Object o : raw) {
            Map<String, Object> m = MiniJson.asObj(o);
            String id = MiniJson.str(m, "id", "");
            if (id.isEmpty()) continue;
            out.add(new DrawerModels.BookmarkItem(
                id,
                MiniJson.str(m, "sid", ""),
                MiniJson.str(m, "title", ""),
                MiniJson.str(m, "uuid", ""),
                MiniJson.numLong(m, "off", -1L),
                MiniJson.numInt(m, "para", 0),
                MiniJson.str(m, "role", "assistant"),
                MiniJson.str(m, "excerpt", ""),
                MiniJson.numTimestampMs(m, "at", 0L)
            ));
        }
        return Collections.unmodifiableList(out);
    }

    /** 归并 /api/session/:id/agents 的 spawn/done/resume/msg/msg_ok/summary 联络簿记录。 */
    public static List<DrawerModels.AgentRecord> parseAgentsLedger(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<Object> recs = MiniJson.asArr(root.get("records"));
        Map<String, MutableAgent> byId = new LinkedHashMap<>();
        Map<String, MutableTrace> msgsByMid = new LinkedHashMap<>();
        List<MutableTrace> orderedMsgs = new ArrayList<>();
        Map<String, String> summaryByAgent = new LinkedHashMap<>();
        String globalSummaryFile = "";
        for (Object o : recs) {
            Map<String, Object> r = MiniJson.asObj(o);
            String k = MiniJson.str(r, "k", "");
            long at = MiniJson.numTimestampMs(r, "at", 0L);
            if ("msg".equals(k)) {
                String mid = MiniJson.str(r, "mid", "");
                MutableTrace existing = !mid.isEmpty() ? msgsByMid.get(mid) : null;
                String file = MiniJson.str(r, "file", "");
                if (existing != null) {
                    if (!file.isEmpty() && existing.file.isEmpty()) existing.file = file;
                } else {
                    MutableTrace tr = new MutableTrace(
                        mid, k, MiniJson.str(r, "from", ""), MiniJson.str(r, "to", ""),
                        MiniJson.str(r, "why", ""), file, at
                    );
                    if (!mid.isEmpty()) msgsByMid.put(mid, tr);
                    orderedMsgs.add(tr);
                }
                continue;
            }
            if ("msg_ok".equals(k)) {
                String mid = MiniJson.str(r, "mid", "");
                MutableTrace tr = !mid.isEmpty() ? msgsByMid.get(mid) : null;
                if (tr != null && !tr.acked) {
                    tr.acked = true;
                    tr.ok = MiniJson.bool(r, "ok", true);
                    tr.err = MiniJson.str(r, "err", "");
                }
                continue;
            }
            if ("summary".equals(k)) {
                String file = MiniJson.str(r, "file", "");
                if (!file.isEmpty()) {
                    List<Object> ids = MiniJson.asArr(r.get("ids"));
                    if (ids.isEmpty()) {
                        globalSummaryFile = file;
                    } else {
                        for (Object idObj : ids) {
                            String aid = idObj == null ? "" : String.valueOf(idObj);
                            if (!aid.isEmpty()) summaryByAgent.put(aid, file);
                        }
                    }
                }
                continue;
            }
            String id = MiniJson.str(r, "id", "");
            if (id.isEmpty()) continue;
            if ("spawn".equals(k)) {
                MutableAgent a = byId.computeIfAbsent(id, x -> new MutableAgent(id));
                if (a.tool.isEmpty()) a.tool = MiniJson.str(r, "tool", id);
                if (a.name.isEmpty()) a.name = MiniJson.str(r, "name", "agent");
                if (a.parent.isEmpty()) a.parent = MiniJson.str(r, "parent", "");
                if (a.by.isEmpty()) a.by = MiniJson.str(r, "by", "main");
                a.depth = Math.max(1, MiniJson.numInt(r, "depth", 1));
                if (a.at == 0L) a.at = at;
                if (a.runAt == 0L) a.runAt = at;
                if (a.status.isEmpty()) a.status = "running";
                String file = MiniJson.str(r, "file", "");
                if (!file.isEmpty() && a.brief.isEmpty()) a.brief = file;
            } else if ("done".equals(k)) {
                MutableAgent a = byId.computeIfAbsent(id, x -> new MutableAgent(id));
                if (at >= a.lastAt) {
                    a.lastAt = at;
                    a.status = MiniJson.str(r, "status", "done");
                    a.endAt = at;
                    a.why = MiniJson.str(r, "why", "");
                    String file = MiniJson.str(r, "file", "");
                    if (!file.isEmpty()) a.report = file;
                    a.steps = Math.max(a.steps, MiniJson.numInt(r, "steps", 0));
                    a.now = "";
                }
            } else if ("resume".equals(k)) {
                MutableAgent a = byId.computeIfAbsent(id, x -> new MutableAgent(id));
                if (at >= a.lastAt) {
                    a.lastAt = at;
                    a.status = "running";
                    a.runAt = at;
                    a.endAt = 0L;
                }
            }
        }
        Map<String, List<DrawerModels.AgentTraceItem>> tracesByAgent = new HashMap<>();
        for (MutableTrace tr : orderedMsgs) {
            DrawerModels.AgentTraceItem item = new DrawerModels.AgentTraceItem(
                tr.mid, tr.kind, tr.from, tr.to, tr.why, tr.file, tr.ok, tr.err, tr.at
            );
            if (!tr.from.isEmpty()) {
                tracesByAgent.computeIfAbsent(tr.from, x -> new ArrayList<>()).add(item);
            }
            if (!tr.to.isEmpty() && !tr.to.equals(tr.from)) {
                tracesByAgent.computeIfAbsent(tr.to, x -> new ArrayList<>()).add(item);
            }
        }
        List<DrawerModels.AgentRecord> out = new ArrayList<>(byId.size());
        for (MutableAgent a : byId.values()) {
            List<DrawerModels.AgentTraceItem> trace = tracesByAgent.getOrDefault(a.id, List.of());
            String sumFile = summaryByAgent.getOrDefault(a.id, globalSummaryFile);
            out.add(new DrawerModels.AgentRecord(
                a.id, a.tool, a.name, a.parent, a.by, a.depth,
                a.status.isEmpty() ? "done" : a.status,
                a.at, a.runAt, a.endAt, a.steps, a.now, a.why, a.brief, a.report, trace, sumFile
            ));
        }
        return Collections.unmodifiableList(out);
    }

    /** 解析 /api/session/:id/agent?tool= 返回的子代理执行过程步骤列表。 */
    public static List<DrawerModels.AgentStepItem> parseAgentSteps(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<Object> items = MiniJson.asArr(root.get("items"));
        List<DrawerModels.AgentStepItem> out = new ArrayList<>(items.size());
        for (Object o : items) {
            Map<String, Object> m = MiniJson.asObj(o);
            String role = MiniJson.str(m, "role", "");
            String id = MiniJson.str(m, "id", "");
            String name = MiniJson.str(m, "name", "");
            String text = MiniJson.str(m, "text", "");
            if ("tool_use".equals(role)) {
                Map<String, Object> inp = MiniJson.asObj(m.get("input"));
                String sum = firstNonEmpty(inp, "toolSummary", "description", "CommandLine", "command",
                    "Path", "TargetFile", "file_path", "path", "Query", "query", "Pattern", "pattern",
                    "ImageName", "Role", "Recipient", "URL", "url");
                if (text.isEmpty() && !inp.isEmpty()) text = JsonWriter.stringify(inp);
                out.add(new DrawerModels.AgentStepItem(role, id, name, sum, text, true, false));
            } else if ("tool_result".equals(role)) {
                out.add(new DrawerModels.AgentStepItem(
                    role, id, name, "", text,
                    MiniJson.bool(m, "ok", true),
                    MiniJson.bool(m, "cancelled", false)
                ));
            } else if ("assistant".equals(role) && !text.isEmpty()) {
                out.add(new DrawerModels.AgentStepItem(role, id, "回复", "", text, true, false));
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static String firstNonEmpty(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            String v = MiniJson.str(m, k, "");
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    private static final class MutableAgent {
        final String id;
        String tool = "";
        String name = "";
        String parent = "";
        String by = "main";
        int depth = 1;
        String status = "";
        long at;
        long runAt;
        long endAt;
        long lastAt;
        int steps;
        String now = "";
        String why = "";
        String brief = "";
        String report = "";

        MutableAgent(String id) {
            this.id = id;
        }
    }

    private static final class MutableTrace {
        final String mid, kind, from, to, why;
        String file;
        final long at;
        boolean ok = true;
        boolean acked;
        String err = "";

        MutableTrace(String mid, String kind, String from, String to, String why, String file, long at) {
            this.mid = mid;
            this.kind = kind;
            this.from = from;
            this.to = to;
            this.why = why;
            this.file = file;
            this.at = at;
        }
    }
}
