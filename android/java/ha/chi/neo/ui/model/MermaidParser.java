package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯 JVM Mermaid 语法解析实现（服务于 MermaidDiagram）。
 */
final class MermaidParser {
    private static final Pattern FLOW_HDR = Pattern.compile("^(?:flowchart|graph)(?:\\s+(TD|TB|BT|LR|RL))?\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SUBGRAPH_RE = Pattern.compile("^subgraph\\s+([^\\[]+?)(?:\\s*\\[(.*)\\])?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern EDGE_OP = Pattern.compile(
        "\\s*(?:--\\s+([^\\n]+?)\\s+-->|==\\s+([^\\n]+?)\\s+==>|-.\\s+([^\\n]+?)\\s+.->|--\\s+([^\\n]+?)\\s+---"
        + "|(-{2,}>|={2,}>|-\\.+->|-{3,})(?:\\s*\\|([^|]*)\\|)?)\\s*"
    );
    private static final Pattern SEQ_PART = Pattern.compile("^(participant|actor)\\s+(\\S+)(?:\\s+as\\s+(.+))?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SEQ_MSG = Pattern.compile("^([^:\\-\\s][^:\\-]*?)\\s*(-->>|->>|-->|->|--x|-x|--\\)|-\\))[+-]?\\s*([^:]+?)(?:\\s*:\\s*(.*))?$");

    private MermaidParser() {}

    static MermaidDiagram parse(String source) {
        if (source == null || source.trim().isEmpty()) return unsupported("内容为空");
        List<String> lines = cleanLines(source);
        if (lines.isEmpty()) return unsupported("内容为空");
        String header = lines.get(0);
        Matcher fm = FLOW_HDR.matcher(header);
        if (fm.find()) return parseFlowchart(lines, parseDirection(fm.group(1)));
        if (header.toLowerCase(Locale.ROOT).startsWith("sequencediagram")) return parseSequence(lines);
        return unsupported(header.split("\\s+")[0]);
    }

    private static MermaidDiagram unsupported(String reason) {
        return new MermaidDiagram(MermaidDiagram.Kind.UNSUPPORTED, MermaidDiagram.Direction.TD,
            List.of(), List.of(), List.of(), List.of(), List.of(), reason);
    }

    private static MermaidDiagram.Direction parseDirection(String raw) {
        if (raw == null) return MermaidDiagram.Direction.TD;
        return switch (raw.toUpperCase(Locale.ROOT)) {
            case "BT" -> MermaidDiagram.Direction.BT;
            case "LR" -> MermaidDiagram.Direction.LR;
            case "RL" -> MermaidDiagram.Direction.RL;
            default -> MermaidDiagram.Direction.TD;
        };
    }

    private static List<String> cleanLines(String source) {
        List<String> out = new ArrayList<>();
        String[] raw = source.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        boolean inFrontMatter = false;
        for (int i = 0; i < raw.length; i++) {
            String t = raw[i].trim();
            if (i == 0 && "---".equals(t)) { inFrontMatter = true; continue; }
            if (inFrontMatter) { if ("---".equals(t)) inFrontMatter = false; continue; }
            int cmt = t.indexOf("%%");
            if (cmt >= 0) t = t.substring(0, cmt).trim();
            if (t.isEmpty()) continue;
            for (String stmt : splitSemicolons(t)) {
                String s = stmt.trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }

    private static List<String> splitSemicolons(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        boolean inQuote = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') inQuote = !inQuote;
            else if (!inQuote) {
                if (ch == '[' || ch == '(' || ch == '{') depth++;
                else if (ch == ']' || ch == ')' || ch == '}') depth = Math.max(0, depth - 1);
                else if (ch == ';' && depth == 0) { out.add(cur.toString()); cur.setLength(0); continue; }
            }
            cur.append(ch);
        }
        out.add(cur.toString());
        return out;
    }

    private static MermaidDiagram parseFlowchart(List<String> lines, MermaidDiagram.Direction dir) {
        Map<String, MermaidDiagram.Node> nodeMap = new LinkedHashMap<>();
        List<MermaidDiagram.Edge> edges = new ArrayList<>();
        List<MermaidDiagram.Subgraph> subgraphs = new ArrayList<>();
        List<String> sgStack = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            String low = line.toLowerCase(Locale.ROOT);
            if (low.startsWith("style ") || low.startsWith("classdef ") || low.startsWith("class ")
                    || low.startsWith("click ") || low.startsWith("linkstyle ") || low.startsWith("direction ")) {
                continue;
            }
            if ("end".equals(low)) {
                if (!sgStack.isEmpty()) sgStack.remove(sgStack.size() - 1);
                continue;
            }
            Matcher sm = SUBGRAPH_RE.matcher(line);
            if (sm.matches()) {
                String rawId = cleanText(sm.group(1));
                String title = sm.group(2) != null ? cleanText(sm.group(2)) : rawId;
                String sgId = "sg_" + subgraphs.size();
                subgraphs.add(new MermaidDiagram.Subgraph(sgId, title.isEmpty() ? rawId : title));
                sgStack.add(sgId);
                continue;
            }
            String curSg = sgStack.isEmpty() ? "" : sgStack.get(sgStack.size() - 1);
            parseFlowStatement(line, curSg, nodeMap, edges);
        }
        if (nodeMap.isEmpty()) return unsupported("flowchart");
        return new MermaidDiagram(MermaidDiagram.Kind.FLOWCHART, dir, new ArrayList<>(nodeMap.values()),
            edges, subgraphs, List.of(), List.of(), "");
    }

    private static void parseFlowStatement(
        String line, String sgId, Map<String, MermaidDiagram.Node> nodes, List<MermaidDiagram.Edge> edges
    ) {
        Matcher m = EDGE_OP.matcher(line);
        List<String> segs = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<MermaidDiagram.EdgeStyle> styles = new ArrayList<>();
        int last = 0;
        while (m.find()) {
            segs.add(line.substring(last, m.start()).trim());
            MermaidDiagram.EdgeStyle st;
            String lbl;
            if (m.group(1) != null) { st = MermaidDiagram.EdgeStyle.SOLID; lbl = m.group(1); }
            else if (m.group(2) != null) { st = MermaidDiagram.EdgeStyle.THICK; lbl = m.group(2); }
            else if (m.group(3) != null) { st = MermaidDiagram.EdgeStyle.DASHED; lbl = m.group(3); }
            else if (m.group(4) != null) { st = MermaidDiagram.EdgeStyle.LINE; lbl = m.group(4); }
            else {
                String op = m.group(5) == null ? "-->" : m.group(5);
                st = op.startsWith("==") ? MermaidDiagram.EdgeStyle.THICK
                    : (op.startsWith("-.") ? MermaidDiagram.EdgeStyle.DASHED
                        : (!op.endsWith(">") ? MermaidDiagram.EdgeStyle.LINE : MermaidDiagram.EdgeStyle.SOLID));
                lbl = m.group(6) == null ? "" : m.group(6);
            }
            styles.add(st);
            labels.add(cleanText(lbl));
            last = m.end();
        }
        segs.add(line.substring(last).trim());
        List<List<String>> groups = new ArrayList<>(segs.size());
        for (String seg : segs) {
            if (seg.isEmpty()) { groups.add(List.of()); continue; }
            List<String> ids = new ArrayList<>();
            for (String part : seg.split("\\s*&\\s*")) {
                String id = registerNode(part.trim(), sgId, nodes);
                if (!id.isEmpty()) ids.add(id);
            }
            groups.add(ids);
        }
        for (int i = 0; i < styles.size(); i++) {
            for (String from : groups.get(i)) {
                for (String to : groups.get(i + 1)) {
                    edges.add(new MermaidDiagram.Edge(from, to, labels.get(i), styles.get(i)));
                }
            }
        }
    }

    private static String registerNode(String raw, String sgId, Map<String, MermaidDiagram.Node> nodes) {
        if (raw.isEmpty()) return "";
        int cls = raw.indexOf(":::");
        if (cls > 0) raw = raw.substring(0, cls).trim();
        int open = -1;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '[' || c == '(' || c == '{') { open = i; break; }
        }
        String id = (open > 0 ? raw.substring(0, open) : raw).trim();
        if (id.isEmpty() || id.contains(" ")) return "";
        MermaidDiagram.Shape shape = MermaidDiagram.Shape.RECT;
        String label = id;
        boolean hasExplicit = false;
        if (open > 0 && open < raw.length() - 1) {
            String tail = raw.substring(open).trim();
            hasExplicit = true;
            if (tail.startsWith("([") && tail.endsWith("])")) { shape = MermaidDiagram.Shape.STADIUM; label = tail.substring(2, tail.length() - 2); }
            else if (tail.startsWith("[(") && tail.endsWith(")]")) { shape = MermaidDiagram.Shape.CYLINDER; label = tail.substring(2, tail.length() - 2); }
            else if (tail.startsWith("((") && tail.endsWith("))")) { shape = MermaidDiagram.Shape.CIRCLE; label = tail.substring(2, tail.length() - 2); }
            else if (tail.startsWith("{{") && tail.endsWith("}}")) { shape = MermaidDiagram.Shape.DIAMOND; label = tail.substring(2, tail.length() - 2); }
            else if (tail.startsWith("{") && tail.endsWith("}")) { shape = MermaidDiagram.Shape.DIAMOND; label = tail.substring(1, tail.length() - 1); }
            else if (tail.startsWith("(") && tail.endsWith(")")) { shape = MermaidDiagram.Shape.ROUND; label = tail.substring(1, tail.length() - 1); }
            else if (tail.startsWith("[") && tail.endsWith("]")) { shape = MermaidDiagram.Shape.RECT; label = tail.substring(1, tail.length() - 1); }
            else hasExplicit = false;
        }
        label = cleanText(label);
        if (label.isEmpty()) label = id;
        MermaidDiagram.Node prev = nodes.get(id);
        if (prev == null) {
            nodes.put(id, new MermaidDiagram.Node(id, label, shape, sgId));
        } else if (hasExplicit) {
            nodes.put(id, new MermaidDiagram.Node(id, label, shape, prev.subgraphId().isEmpty() ? sgId : prev.subgraphId()));
        }
        return id;
    }

    private static MermaidDiagram parseSequence(List<String> lines) {
        Map<String, Integer> partIdx = new LinkedHashMap<>();
        List<MermaidDiagram.Participant> parts = new ArrayList<>();
        List<MermaidDiagram.SeqMessage> msgs = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            String low = line.toLowerCase(Locale.ROOT);
            if (isSeqKeyword(low, "note") || isSeqKeyword(low, "loop") || isSeqKeyword(low, "alt")
                    || isSeqKeyword(low, "else") || isSeqKeyword(low, "opt") || isSeqKeyword(low, "par")
                    || isSeqKeyword(low, "and") || isSeqKeyword(low, "rect") || "end".equals(low)
                    || isSeqKeyword(low, "activate") || isSeqKeyword(low, "deactivate")
                    || "autonumber".equals(low) || isSeqKeyword(low, "title")) {
                continue;
            }
            Matcher pm = SEQ_PART.matcher(line);
            if (pm.matches()) {
                boolean actor = "actor".equalsIgnoreCase(pm.group(1));
                String id = pm.group(2).trim();
                String label = pm.group(3) != null ? cleanText(pm.group(3)) : id;
                if (!partIdx.containsKey(id)) {
                    partIdx.put(id, parts.size());
                    parts.add(new MermaidDiagram.Participant(id, label.isEmpty() ? id : label, actor));
                }
                continue;
            }
            Matcher mm = SEQ_MSG.matcher(line);
            if (mm.matches()) {
                String from = mm.group(1).trim();
                String op = mm.group(2).trim();
                String to = mm.group(3).trim();
                String label = cleanText(mm.group(4));
                int fi = ensurePart(from, partIdx, parts);
                int ti = ensurePart(to, partIdx, parts);
                boolean dashed = op.startsWith("--");
                boolean arrow = op.contains(">") || op.contains("x") || op.contains(")");
                msgs.add(new MermaidDiagram.SeqMessage(fi, ti, label, dashed, arrow));
            }
        }
        if (parts.isEmpty() || msgs.isEmpty()) return unsupported("sequenceDiagram");
        return new MermaidDiagram(MermaidDiagram.Kind.SEQUENCE, MermaidDiagram.Direction.TD,
            List.of(), List.of(), List.of(), parts, msgs, "");
    }

    private static int ensurePart(String id, Map<String, Integer> idx, List<MermaidDiagram.Participant> parts) {
        Integer hit = idx.get(id);
        if (hit != null) return hit;
        int n = parts.size();
        idx.put(id, n);
        parts.add(new MermaidDiagram.Participant(id, id, false));
        return n;
    }

    private static boolean isSeqKeyword(String low, String kw) {
        if (low.equals(kw)) return true;
        if (low.length() <= kw.length() || !low.startsWith(kw)) return false;
        char next = low.charAt(kw.length());
        return next == ' ' || next == '\t' || next == ':';
    }

    private static String cleanText(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return s.replaceAll("(?i)<br\\s*/?>", "\n").trim();
    }
}
