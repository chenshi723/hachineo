package ha.chi.neo.ui.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 轻量级 Mermaid 图表数据模型与 LRU 缓存入口（支持 flowchart/graph 与 sequenceDiagram，零 Android 依赖）。
 */
public final class MermaidDiagram {
    public enum Kind { FLOWCHART, SEQUENCE, UNSUPPORTED }
    public enum Direction { TD, BT, LR, RL }
    public enum Shape { RECT, ROUND, STADIUM, DIAMOND, CIRCLE, CYLINDER }
    public enum EdgeStyle { SOLID, DASHED, THICK, LINE }

    public record Node(String id, String label, Shape shape, String subgraphId) {}
    public record Edge(String from, String to, String label, EdgeStyle style) {}
    public record Subgraph(String id, String title) {}
    public record Participant(String id, String label, boolean actor) {}
    public record SeqMessage(int fromIdx, int toIdx, String label, boolean dashed, boolean arrow) {}

    private static final int CACHE_MAX = 64;
    private static final Map<String, MermaidDiagram> CACHE = new LinkedHashMap<>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, MermaidDiagram> e) { return size() > CACHE_MAX; }
    };

    private final Kind kind;
    private final Direction direction;
    private final List<Node> nodes;
    private final List<Edge> edges;
    private final List<Subgraph> subgraphs;
    private final List<Participant> participants;
    private final List<SeqMessage> messages;
    private final String reason;

    MermaidDiagram(Kind kind, Direction direction, List<Node> nodes, List<Edge> edges,
                   List<Subgraph> subgraphs, List<Participant> participants,
                   List<SeqMessage> messages, String reason) {
        this.kind = kind;
        this.direction = direction;
        this.nodes = Collections.unmodifiableList(nodes);
        this.edges = Collections.unmodifiableList(edges);
        this.subgraphs = Collections.unmodifiableList(subgraphs);
        this.participants = Collections.unmodifiableList(participants);
        this.messages = Collections.unmodifiableList(messages);
        this.reason = reason == null ? "" : reason;
    }

    public Kind kind() { return kind; }
    public Direction direction() { return direction; }
    public List<Node> nodes() { return nodes; }
    public List<Edge> edges() { return edges; }
    public List<Subgraph> subgraphs() { return subgraphs; }
    public List<Participant> participants() { return participants; }
    public List<SeqMessage> messages() { return messages; }
    public String reason() { return reason; }
    public boolean isRenderable() { return kind != Kind.UNSUPPORTED; }

    public static MermaidDiagram parse(String source) {
        return MermaidParser.parse(source);
    }

    public static MermaidDiagram parseCached(String source) {
        String key = source == null ? "" : source;
        synchronized (CACHE) {
            MermaidDiagram hit = CACHE.get(key);
            if (hit != null) return hit;
        }
        MermaidDiagram parsed = MermaidParser.parse(key);
        synchronized (CACHE) { CACHE.put(key, parsed); }
        return parsed;
    }

    public static void clearCache() {
        synchronized (CACHE) { CACHE.clear(); }
    }
}
