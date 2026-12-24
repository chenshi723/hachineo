package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 实时状态快照（hello / state / tasks / perm）解码器。
 */
public final class LiveStatusCodec {
    private LiveStatusCodec() {}

    public static LiveStatusModels.LiveSnapshot decodeSnapshotObj(Map<String, Object> m) {
        if (m == null || m.isEmpty()) return LiveStatusModels.LiveSnapshot.EMPTY;

        List<Object> rawRuns = MiniJson.asArr(m.get("runs"));
        List<LiveStatusModels.ActiveRunInfo> runs = new ArrayList<>(rawRuns.size());
        for (Object o : rawRuns) {
            Map<String, Object> rm = MiniJson.asObj(o);
            String id = MiniJson.str(rm, "id", "");
            if (id.isEmpty()) continue;
            runs.add(new LiveStatusModels.ActiveRunInfo(
                id, MiniJson.str(rm, "cid", ""), MiniJson.str(rm, "sessionId", ""),
                MiniJson.str(rm, "text", ""), MiniJson.str(rm, "cwd", ""), MiniJson.str(rm, "follow", ""),
                MiniJson.numTimestampMs(rm, "startedAt", 0L), MiniJson.bool(rm, "idle", false),
                MiniJson.bool(rm, "sealed", false), MiniJson.str(rm, "permMode", ""),
                decodePerms(id, MiniJson.asArr(rm.get("perms"))), decodeBgList(MiniJson.asArr(rm.get("bgList")))
            ));
        }

        List<Object> rawQueue = MiniJson.asArr(m.get("queue"));
        List<LiveStatusModels.QueueEntry> queue = new ArrayList<>(rawQueue.size());
        for (Object o : rawQueue) {
            Map<String, Object> qm = MiniJson.asObj(o);
            String id = MiniJson.str(qm, "id", "");
            if (id.isEmpty()) continue;
            queue.add(new LiveStatusModels.QueueEntry(
                id, MiniJson.str(qm, "cid", ""), MiniJson.str(qm, "text", ""),
                MiniJson.str(qm, "sessionId", ""), MiniJson.str(qm, "follow", ""),
                MiniJson.numTimestampMs(qm, "at", 0L), MiniJson.bool(qm, "held", false),
                MiniJson.bool(qm, "intr", false), MiniJson.bool(qm, "sched", false),
                MiniJson.bool(qm, "storageHold", false)
            ));
        }

        List<Object> rawIntr = MiniJson.asArr(m.get("interrupted"));
        List<LiveStatusModels.InterruptedRun> intr = new ArrayList<>(rawIntr.size());
        for (Object o : rawIntr) {
            Map<String, Object> im = MiniJson.asObj(o);
            String id = MiniJson.str(im, "id", "");
            if (id.isEmpty()) continue;
            String why = MiniJson.str(im, "why", "");
            boolean unstarted = MiniJson.bool(im, "unstarted", false) || "unstarted".equals(why) || (im.containsKey("started") && !MiniJson.bool(im, "started", true));
            boolean card = MiniJson.bool(im, "card", false) || "card".equals(why);
            Map<String, Object> req = MiniJson.asObj(im.get("req"));
            intr.add(new LiveStatusModels.InterruptedRun(
                id, MiniJson.str(im, "sessionId", ""), MiniJson.str(im, "text", ""),
                MiniJson.str(im, "cause", ""), MiniJson.numTimestampMs(im, "at", 0L),
                unstarted, card, MiniJson.bool(im, "textCut", false),
                decodeStrList(MiniJson.asArr(im.get("sideTools"))),
                MiniJson.str(req, "projectId", ""), decodeStrMap(MiniJson.asObj(req.get("pin")))
            ));
        }

        Map<String, Object> rawAcpBg = MiniJson.asObj(m.get("acpBg"));
        Map<String, List<LiveStatusModels.BgTaskInfo>> acpBg = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : rawAcpBg.entrySet()) {
            List<LiveStatusModels.BgTaskInfo> list = decodeBgList(MiniJson.asArr(e.getValue()));
            if (!list.isEmpty()) acpBg.put(e.getKey(), list);
        }

        return new LiveStatusModels.LiveSnapshot(
            runs, queue, intr, acpBg, MiniJson.numInt(m, "maxParallel", 3),
            MiniJson.str(m, "provider", ""), MiniJson.str(m, "model", ""), MiniJson.str(m, "lastSessionId", ""),
            MiniJson.str(m, "permMode", ""), MiniJson.str(m, "bootId", MiniJson.str(m, "boot", "")),
            Math.max(0L, MiniJson.numLong(m, "engineEpoch", 0L)), MiniJson.bool(m, "noGuard", false)
        );
    }

    public static List<LiveStatusModels.TaskItem> decodeTaskItems(List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<LiveStatusModels.TaskItem> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> m = MiniJson.asObj(o);
            String id = MiniJson.str(m, "id", "");
            String subj = MiniJson.str(m, "subject", "");
            if (id.isEmpty() && subj.isEmpty()) continue;
            out.add(new LiveStatusModels.TaskItem(
                id, subj, MiniJson.str(m, "active", MiniJson.str(m, "activeForm", "")),
                MiniJson.str(m, "status", "pending"), decodeStrList(MiniJson.asArr(m.get("blocked")))
            ));
        }
        return Collections.unmodifiableList(out);
    }

    public static List<LiveStatusModels.PendingPermInfo> decodePerms(String runId, List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<LiveStatusModels.PendingPermInfo> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            LiveStatusModels.PendingPermInfo p = decodeSinglePerm(runId, MiniJson.asObj(o));
            if (p != null) out.add(p);
        }
        return Collections.unmodifiableList(out);
    }

    public static LiveStatusModels.PendingPermInfo decodeSinglePerm(String runId, Map<String, Object> m) {
        String id = MiniJson.str(m, "id", "");
        if (id.isEmpty()) return null;
        String tool = MiniJson.str(m, "tool", MiniJson.str(m, "name", "权限确认"));
        String baseTool = normalizeBaseTool(tool);
        Map<String, Object> input = MiniJson.asObj(m.get("input"));

        boolean isCodexAsk = "item/tool/requestUserInput".equals(baseTool)
            || "mcpServer/elicitation/request".equals(baseTool);
        boolean isAsk = "AskUserQuestion".equals(baseTool) || "ask_question".equals(baseTool) || isCodexAsk;
        boolean isPlan = "ExitPlanMode".equals(baseTool) || "exit_plan_mode".equals(baseTool);

        List<String> suggestions = new ArrayList<>();
        boolean suggestsEdits = false;
        for (Object so : MiniJson.asArr(m.get("suggestions"))) {
            Map<String, Object> sm = MiniJson.asObj(so);
            String stype = MiniJson.str(sm, "type", "");
            if ("setMode".equals(stype) && "acceptEdits".equals(MiniJson.str(sm, "mode", ""))) suggestsEdits = true;
            if ("addRules".equals(stype)) {
                for (Object ro : MiniJson.asArr(sm.get("rules"))) {
                    Map<String, Object> rm = MiniJson.asObj(ro);
                    String tn = MiniJson.str(rm, "toolName", ""), rc = MiniJson.str(rm, "ruleContent", "");
                    if (!tn.isEmpty()) suggestions.add(rc.isEmpty() ? tn : (tn + "(" + rc + ")"));
                }
            }
        }

        Object rawGuard = m.get("guard");
        boolean guardPresent = rawGuard != null && !Boolean.FALSE.equals(rawGuard);
        Map<String, Object> guard = MiniJson.asObj(rawGuard);
        String guardCat = MiniJson.str(guard, "cat", "");
        String guardWhat = MiniJson.str(guard, "what", MiniJson.str(guard, "risk", ""));
        if (guardPresent && guardCat.isEmpty()) {
            // 上游携带了 guard 字段但形态不完整/不可识别：保守降级为不可批量/不可快捷放行（B6-18）
            guardCat = "unknown";
            if (guardWhat.isEmpty() && rawGuard instanceof String s) guardWhat = s;
        }

        List<LiveStatusModels.PermQuestion> questions = isAsk
            ? decodeQuestions(MiniJson.asArr(input.get("questions")))
            : List.of();

        String summary = summarizePermInput(baseTool, input), detail = buildPermDetail(baseTool, input, isPlan, isAsk);
        long serverEpoch = MiniJson.numLong(m, "serverEpoch", MiniJson.numLong(m, "server_epoch", 0L));
        boolean hasAlways = m.get("hasAlways") == null || MiniJson.bool(m, "hasAlways", true);
        boolean isHumanCheckpoint = MiniJson.bool(m, "isHumanCheckpoint", false) || "item/permissions/requestApproval".equals(baseTool)
            || MiniJson.bool(input, "missingDiff", false) || (input.containsKey("diffAvailable") && !MiniJson.bool(input, "diffAvailable", true));
        String cwd = MiniJson.str(m, "cwd", ""), reason = MiniJson.str(m, "reason", ""), bootId = MiniJson.str(m, "bootId", "");
        if (cwd.isEmpty()) cwd = firstNonEmpty(input, "cwd", "dir", "workingDirectory");
        if (reason.isEmpty()) reason = firstNonEmpty(input, "reason");
        return new LiveStatusModels.PendingPermInfo(
            id, runId == null ? "" : runId, tool, baseTool, summary, detail, MiniJson.str(m, "blockedPath", ""), reason,
            suggestions, suggestsEdits, guardCat, guardWhat, isAsk, isPlan, questions,
            MiniJson.bool(m, "answersUnsupported", false), serverEpoch, hasAlways, isHumanCheckpoint, cwd, bootId
        );
    }

    private static Map<String, String> decodeStrMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) if (e.getKey() != null && e.getValue() != null) out.put(e.getKey(), String.valueOf(e.getValue()));
        return out;
    }

    private static List<LiveStatusModels.PermQuestion> decodeQuestions(List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<LiveStatusModels.PermQuestion> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> qm = MiniJson.asObj(o);
            String qText = MiniJson.str(qm, "question", MiniJson.str(qm, "header", ""));
            if (qText.isEmpty()) continue;
            boolean multi = MiniJson.bool(qm, "multiSelect", MiniJson.bool(qm, "is_multi_select", false));
            List<LiveStatusModels.PermOption> opts = new ArrayList<>();
            for (Object oo : MiniJson.asArr(qm.get("options"))) {
                if (oo instanceof String s) { if (!s.isEmpty()) opts.add(new LiveStatusModels.PermOption(s, "")); }
                else if (oo instanceof Map<?, ?>) {
                    Map<String, Object> om = MiniJson.asObj(oo);
                    String lbl = MiniJson.str(om, "label", "");
                    if (!lbl.isEmpty()) opts.add(new LiveStatusModels.PermOption(lbl, MiniJson.str(om, "description", "")));
                }
            }
            String desc = MiniJson.str(qm, "description", "");
            boolean required = MiniJson.bool(qm, "required", false);
            boolean hasDefault = qm.containsKey("default") && qm.get("default") != null;
            String defaultVal = hasDefault ? LiveStatusModels.formatQuestionDefault(qm.get("default")) : "";
            out.add(new LiveStatusModels.PermQuestion(qText, opts, multi, desc, required, defaultVal, hasDefault));
        }
        return Collections.unmodifiableList(out);
    }

    private static List<LiveStatusModels.BgTaskInfo> decodeBgList(List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<LiveStatusModels.BgTaskInfo> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> m = MiniJson.asObj(o);
            String id = MiniJson.str(m, "id", "");
            if (id.isEmpty()) continue;
            long bytes = MiniJson.numLong(m, "bytes", 0L);
            boolean observable = (!m.containsKey("observable") || MiniJson.bool(m, "observable", true))
                && (MiniJson.bool(m, "observable", false) || !MiniJson.str(m, "logPath", "").isEmpty() || bytes > 0L);
            out.add(new LiveStatusModels.BgTaskInfo(
                id, MiniJson.str(m, "type", ""), MiniJson.str(m, "desc", ""), MiniJson.str(m, "progress", ""), bytes,
                MiniJson.numTimestampMs(m, "startedAt", 0L), MiniJson.numTimestampMs(m, "lastActiveAt", 0L),
                MiniJson.numTimestampMs(m, "expiresAt", 0L), MiniJson.bool(m, "oneShot", false), observable
            ));
        }
        return Collections.unmodifiableList(out);
    }

    private static String normalizeBaseTool(String tool) {
        String s = tool == null ? "" : tool.trim();
        if (s.toLowerCase().startsWith("run ")) s = s.substring(4).trim();
        int paren = s.lastIndexOf('(');
        if (paren > 0 && s.endsWith(")")) s = s.substring(0, paren).trim();
        return s;
    }

    private static String summarizePermInput(String baseTool, Map<String, Object> i) {
        Map<String, Object> m = i == null ? Map.of() : i;
        if (baseTool.regionMatches(true, 0, "mcp:", 0, 4)) {
            String mr = firstNonEmpty(m, "reason", "message", "description");
            if (!mr.isEmpty()) return mr;
            String ms = firstNonEmpty(m, "server", "serverName"), mt = firstNonEmpty(m, "tool", "toolName");
            return (!ms.isEmpty() && !mt.isEmpty()) ? (ms + "/" + mt) : (!ms.isEmpty() ? ms : (!mt.isEmpty() ? mt : baseTool.substring(4)));
        }
        if (m.isEmpty()) return "";
        if ("Bash".equals(baseTool) || "run_command".equals(baseTool) || "run_shell".equals(baseTool)) return firstNonEmpty(m, "toolSummary", "description", "CommandLine", "command");
        if ("UserConfig".equalsIgnoreCase(baseTool)) {
            List<String> parts = new ArrayList<>();
            List<Object> ch = MiniJson.asArr(m.get("changes")), prc = MiniJson.asArr(m.get("procs"));
            for (Object c : ch) {
                String r = firstNonEmpty(MiniJson.asObj(c), "rel", "path", "filePath", "file_path");
                if (!r.isEmpty()) {
                    String disp = (r.startsWith("~/") || r.startsWith("/")) ? r : ("~/" + r);
                    parts.add(ch.size() > 1 ? (disp + " (+" + (ch.size() - 1) + ")") : disp);
                    break;
                }
            }
            if (!prc.isEmpty()) parts.add(prc.size() + " 个后台进程");
            return String.join(" · ", parts);
        }
        if ("item/permissions/requestApproval".equals(baseTool)) {
            String rsn = firstNonEmpty(m, "reason");
            if (!rsn.isEmpty()) return rsn;
            Object po = m.get("permissions");
            List<String> ps = new ArrayList<>();
            if (po instanceof List<?> l) { for (Object x : l) if (x != null && !String.valueOf(x).isEmpty()) ps.add(String.valueOf(x)); }
            else if (po instanceof Map<?, ?> pm) { for (var e : pm.entrySet()) if (e.getKey() != null && e.getValue() != null && !Boolean.FALSE.equals(e.getValue()) && !"".equals(e.getValue())) ps.add(String.valueOf(e.getKey())); }
            return !ps.isEmpty() ? String.join(", ", ps) : firstNonEmpty(m, "scope");
        }
        List<Object> qs = MiniJson.asArr(m.get("questions"));
        if ("item/tool/requestUserInput".equals(baseTool) || !qs.isEmpty()) {
            Object f = qs.isEmpty() ? null : qs.get(0);
            String q0 = f == null ? "" : (f instanceof Map<?, ?> ? firstNonEmpty(MiniJson.asObj(f), "question", "header", "prompt") : String.valueOf(f).trim());
            String qt = !q0.isEmpty() ? q0 : firstNonEmpty(m, "question", "prompt", "header");
            if (!qt.isEmpty()) return qs.size() > 1 ? (qt + " (+" + (qs.size() - 1) + ")") : qt;
            if ("item/tool/requestUserInput".equals(baseTool)) return "";
        }
        List<Object> changes = MiniJson.asArr(m.get("changes"));
        for (Object c : changes) {
            String p = firstNonEmpty(MiniJson.asObj(c), "path", "filePath", "file_path", "rel");
            if (!p.isEmpty()) return changes.size() > 1 ? (p + " (+" + (changes.size() - 1) + ")") : p;
        }
        return firstNonEmpty(m, "Path", "TargetFile", "AbsolutePath", "ScriptPath", "DirectoryPath", "file_path",
            "path", "grantRoot", "grant_root", "dir", "Url", "url", "Query", "query", "Pattern", "pattern",
            "reason", "message", "title", "serverName");
    }

    private static String buildPermDetail(String baseTool, Map<String, Object> i, boolean isPlan, boolean isAsk) {
        if (i == null || i.isEmpty()) return "";
        if (isPlan) return firstNonEmpty(i, "plan", "Plan");
        if ("Bash".equals(baseTool) || "run_command".equals(baseTool) || "run_shell".equals(baseTool)) return firstNonEmpty(i, "CommandLine", "command");
        return JsonWriter.stringifyBounded(i, (isAsk || "ApplyPatch".equals(baseTool)) ? 16000 : 1600);
    }

    private static String firstNonEmpty(Map<String, Object> m, String... keys) {
        for (String k : keys) { String v = MiniJson.str(m, k, ""); if (!v.isEmpty()) return v; }
        return "";
    }

    private static List<String> decodeStrList(List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(arr.size());
        for (Object o : arr) if (o != null) out.add(String.valueOf(o));
        return Collections.unmodifiableList(out);
    }
}
