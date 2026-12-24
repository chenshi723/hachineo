package ha.chi.neo.ui.model;

/**
 * Tier-1 纯 JVM 回归：MermaidDiagram 解析与缓存（flowchart/graph + sequenceDiagram + 不支持类型降级）。
 */
public final class MermaidDiagramTest {
    public static void main(String[] args) {
        testFlowchartShapesAndEdges();
        testFlowchartSubgraphAndDirections();
        testSequenceDiagram();
        testUnsupportedAndCache();
        System.out.println("PASS MermaidDiagramTest");
    }

    private static void testFlowchartShapesAndEdges() {
        String src = """
            flowchart TD
              %% comment line
              A[开始] --> B{是否通过?}
              B -->|是| C([完成])
              B -. 重试 .-> D((等待))
              D ==> E[(数据库)]
              E --- F(圆角节点)
            """;
        MermaidDiagram d = MermaidDiagram.parse(src);
        check(d.isRenderable(), "flowchart should be renderable");
        check(d.kind() == MermaidDiagram.Kind.FLOWCHART, "kind should be FLOWCHART");
        check(d.direction() == MermaidDiagram.Direction.TD, "dir TD");
        check(d.nodes().size() == 6, "expected 6 nodes, got " + d.nodes().size());
        check(d.edges().size() == 5, "expected 5 edges, got " + d.edges().size());
        check(d.nodes().get(0).shape() == MermaidDiagram.Shape.RECT, "A RECT");
        check(d.nodes().get(1).shape() == MermaidDiagram.Shape.DIAMOND, "B DIAMOND");
        check(d.nodes().get(2).shape() == MermaidDiagram.Shape.STADIUM, "C STADIUM");
        check(d.nodes().get(3).shape() == MermaidDiagram.Shape.CIRCLE, "D CIRCLE");
        check(d.nodes().get(4).shape() == MermaidDiagram.Shape.CYLINDER, "E CYLINDER");
        check(d.nodes().get(5).shape() == MermaidDiagram.Shape.ROUND, "F ROUND");
        check("是".equals(d.edges().get(1).label()), "pipe label");
        check(d.edges().get(2).style() == MermaidDiagram.EdgeStyle.DASHED && "重试".equals(d.edges().get(2).label()), "dashed label");
        check(d.edges().get(3).style() == MermaidDiagram.EdgeStyle.THICK, "thick edge");
        check(d.edges().get(4).style() == MermaidDiagram.EdgeStyle.LINE, "plain line");
    }

    private static void testFlowchartSubgraphAndDirections() {
        String src = """
            graph LR
              subgraph sg1 [网关层]
                A["收消息<br/>解析"] --> B & C
              end
              B --> D; C --> D
            """;
        MermaidDiagram d = MermaidDiagram.parse(src);
        check(d.isRenderable() && d.direction() == MermaidDiagram.Direction.LR, "LR dir");
        check(d.subgraphs().size() == 1 && "网关层".equals(d.subgraphs().get(0).title()), "subgraph title");
        check(d.nodes().get(0).label().contains("\n"), "br converted to newline");
        check("sg_0".equals(d.nodes().get(0).subgraphId()), "node bound to subgraph");
        check(d.edges().size() == 4, "A->B, A->C, B->D, C->D = 4 edges, got " + d.edges().size());
    }

    private static void testSequenceDiagram() {
        String src = """
            sequenceDiagram
              actor U as 用户
              participant G as 网关
              U->>G: 发送消息
              G-->>U: 流式输出
              G->>G: 记录日志
            """;
        MermaidDiagram d = MermaidDiagram.parse(src);
        check(d.isRenderable() && d.kind() == MermaidDiagram.Kind.SEQUENCE, "sequence kind");
        check(d.participants().size() == 2, "2 participants");
        check(d.participants().get(0).actor() && "用户".equals(d.participants().get(0).label()), "actor label");
        check(!d.participants().get(1).actor() && "网关".equals(d.participants().get(1).label()),
            "participant alias must not be swallowed by par keyword: " + d.participants().get(1).label());
        check(d.messages().size() == 3, "3 messages");
        check(!d.messages().get(0).dashed() && d.messages().get(1).dashed(), "solid vs dashed");
        check(d.messages().get(2).fromIdx() == d.messages().get(2).toIdx(), "self message");

        String aliasSrc = """
            sequenceDiagram
              participant U as 你
              participant App as HachiNeo 前端
              participant Android as 安卓端
              par 并行请求
                U->>App: 发起
              and
                Android->>App: 同步
              end
            """;
        MermaidDiagram d2 = MermaidDiagram.parse(aliasSrc);
        check(d2.isRenderable() && d2.participants().size() == 3, "3 aliased participants");
        check("你".equals(d2.participants().get(0).label()), "U alias -> 你");
        check("HachiNeo 前端".equals(d2.participants().get(1).label()), "App multi-word alias");
        check("安卓端".equals(d2.participants().get(2).label()), "Android alias not swallowed by and");
        check(d2.messages().size() == 2, "Android->>App message not swallowed by and keyword");
    }

    private static void testUnsupportedAndCache() {
        MermaidDiagram gantt = MermaidDiagram.parse("gantt\n  title Plan\n  section A\n  t1 :a1, 2026-01-01, 3d");
        check(!gantt.isRenderable() && gantt.kind() == MermaidDiagram.Kind.UNSUPPORTED, "gantt fallback");
        MermaidDiagram empty = MermaidDiagram.parse("   ");
        check(!empty.isRenderable(), "empty fallback");

        MermaidDiagram.clearCache();
        String key = "flowchart TD\nA --> B";
        MermaidDiagram first = MermaidDiagram.parseCached(key);
        MermaidDiagram second = MermaidDiagram.parseCached(key);
        check(first == second, "parseCached returns cached instance");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }
}
