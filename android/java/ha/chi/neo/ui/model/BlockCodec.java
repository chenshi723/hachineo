package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 原生块解码器（护栏 3）：基于 MiniJson 解码 /api/native/* 快照、块列表与黄金快照。
 * 未知 blockType 自动降级为 UnknownBlock，永不因协议新增字段崩溃。
 * 依赖方向单向锁定为 StreamEventCodec → BlockCodec（本类不反向依赖或转发流事件解码）。
 */
public final class BlockCodec {
    private BlockCodec() {}

    public static NativeSessionPage decodeSessionPage(String json) {
        return decodeSessionPageObj(MiniJson.asObj(MiniJson.parse(json)));
    }

    public static NativeSessionPage decodeSessionPageObj(Map<String, Object> root) {
        String id = MiniJson.str(root, "id", "");
        String title = MiniJson.str(root, "title", "");
        String cwd = MiniJson.str(root, "cwd", "");
        int epoch = MiniJson.numInt(root, "schemaEpoch", 1);
        List<UiBlock> blocks = decodeBlockList(MiniJson.asArr(root.get("blocks")));
        String cursor = MiniJson.str(root, "cursor", "0:0");
        boolean hasMore = MiniJson.bool(root, "hasMore", false);
        long size = MiniJson.numLong(root, "size", 0L);
        String liveRunId = MiniJson.str(root, "liveRunId", "");
        Map<String, ToolResultPatch> trMap = decodeToolResults(MiniJson.asObj(root.get("toolResults")));
        String busBoot = MiniJson.str(root, "busBoot", "");
        long busSeq = MiniJson.numLong(root, "busSeq", 0L);
        int contextTokens = MiniJson.numInt(root, "contextTokens", -1);
        long lastRunDurationMs = MiniJson.numLong(root, "lastRunDurationMs", 0L);
        int lastRunOutputTokens = MiniJson.numInt(root, "lastRunOutputTokens", 0);
        String nextCursor = MiniJson.str(root, "nextCursor", "");
        boolean hasMoreNewer = MiniJson.bool(root, "hasMoreNewer", false);
        boolean anchored = MiniJson.bool(root, "anchored", false);
        List<LiveStatusModels.TaskItem> tasks = LiveStatusCodec.decodeTaskItems(MiniJson.asArr(root.get("tasks")));
        boolean contextCleared = MiniJson.bool(root, "contextCleared", false);
        boolean contextEstimated = MiniJson.bool(root, "contextEstimated", false);
        boolean contextUnknown = MiniJson.bool(root, "contextUnknown", false);
        return new NativeSessionPage(id, title, cwd, epoch, blocks, cursor, hasMore, size, liveRunId, trMap,
            busBoot, busSeq, contextTokens, lastRunDurationMs, lastRunOutputTokens, nextCursor, hasMoreNewer, anchored, tasks,
            contextCleared, contextEstimated, contextUnknown);
    }

    public static List<UiBlock> decodeBlockList(List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<UiBlock> out = new ArrayList<>(arr.size());
        for (Object item : arr) {
            if (item instanceof Map<?, ?>) out.add(decodeBlock(MiniJson.asObj(item)));
        }
        return Collections.unmodifiableList(out);
    }

    public static UiBlock decodeBlock(Map<String, Object> m) {
        String blockId = MiniJson.str(m, "blockId", "");
        String msgId = MiniJson.str(m, "msgId", "");
        String role = MiniJson.str(m, "role", "assistant");
        String type = MiniJson.str(m, "type", "unknown");

        return switch (type) {
            case "msg_header" -> new MsgHeaderBlock(
                blockId, msgId, role,
                MiniJson.str(m, "label", ""),
                MiniJson.str(m, "badge", ""),
                MiniJson.bool(m, "streaming", false)
            );
            case "paragraph" -> new ParagraphBlock(
                blockId, msgId, role,
                MiniJson.str(m, "variant", "body"),
                MiniJson.numInt(m, "level", 0),
                MiniJson.numInt(m, "indent", 0),
                MiniJson.str(m, "marker", ""),
                MiniJson.bool(m, "checked", false),
                MiniJson.str(m, "text", ""),
                decodeSpans(MiniJson.asArr(m.get("spans")))
            );
            case "msg_prose" -> new MsgProseBlock(
                blockId, msgId, role,
                MiniJson.str(m, "text", ""),
                decodeSpans(MiniJson.asArr(m.get("spans")))
            );
            case "code" -> new CodeBlock(
                blockId, msgId, role,
                MiniJson.str(m, "lang", ""),
                MiniJson.str(m, "code", ""),
                decodeTokens(MiniJson.asArr(m.get("tokens"))),
                MiniJson.bool(m, "closed", true),
                MiniJson.numInt(m, "lineCount", 1),
                MiniJson.bool(m, "truncated", false)
            );
            case "table" -> new TableBlock(
                blockId, msgId, role,
                decodeStrList(MiniJson.asArr(m.get("headers"))),
                decodeStrTable(MiniJson.asArr(m.get("rows"))),
                decodeStrList(MiniJson.asArr(m.get("alignments")))
            );
            case "math" -> new MathBlock(
                blockId, msgId, role,
                MiniJson.str(m, "tex", ""),
                MiniJson.str(m, "unicode", ""),
                decodeSpans(MiniJson.asArr(m.get("spans"))),
                MiniJson.bool(m, "complex", false)
            );
            case "image" -> new ImageBlock(
                blockId, msgId, role,
                MiniJson.str(m, "path", ""),
                MiniJson.str(m, "url", ""),
                MiniJson.str(m, "alt", ""),
                MiniJson.numInt(m, "width", 0),
                MiniJson.numInt(m, "height", 0),
                MiniJson.bool(m, "missing", false)
            );
            case "tool_group" -> new ToolGroupBlock(
                blockId, msgId, role,
                MiniJson.str(m, "title", ""),
                MiniJson.str(m, "summary", ""),
                MiniJson.str(m, "status", "done"),
                MiniJson.bool(m, "expanded", false),
                decodeToolEntries(MiniJson.asArr(m.get("items")))
            );
            case "ag_mark" -> new AgMarkBlock(
                blockId, msgId, role,
                MiniJson.str(m, "name", ""),
                MiniJson.str(m, "status", "done"),
                MiniJson.str(m, "text", "")
            );
            case "perm_card" -> new PermCardBlock(
                blockId, msgId, role,
                MiniJson.str(m, "permId", ""),
                MiniJson.str(m, "toolName", ""),
                MiniJson.str(m, "summary", ""),
                MiniJson.str(m, "detail", ""),
                MiniJson.str(m, "decision", ""),
                MiniJson.bool(m, "resolved", false),
                MiniJson.numLong(m, "serverEpoch", MiniJson.numLong(m, "server_epoch", 0L)),
                (m.containsKey("hasAlways") && m.get("hasAlways") != null)
                    ? Boolean.valueOf(MiniJson.bool(m, "hasAlways", true)) : null,
                MiniJson.bool(m, "isHumanCheckpoint", false),
                MiniJson.str(m, "cwd", ""),
                MiniJson.str(m, "reason", ""),
                MiniJson.str(m, "bootId", "")
            );
            case "note" -> new NoteBlock(
                blockId, msgId, role,
                MiniJson.str(m, "noteKey", ""),
                MiniJson.str(m, "kind", "info"),
                MiniJson.str(m, "text", "")
            );
            case "divider" -> new DividerBlock(blockId, msgId, role);
            case "msg_footer" -> new MsgFooterBlock(
                blockId, msgId, role,
                MiniJson.str(m, "meta", ""),
                MiniJson.str(m, "copyText", ""),
                MiniJson.bool(m, "streaming", false),
                MiniJson.bool(m, "copyTextTruncated", false)
            );
            default -> {
                String fb = MiniJson.str(m, "text", "");
                if (fb.isEmpty()) fb = MiniJson.str(m, "summary", "");
                if (fb.isEmpty()) fb = MiniJson.str(m, "title", "");
                if (fb.isEmpty()) fb = "[" + type + "]";
                yield new UnknownBlock(blockId, msgId, role, type, fb);
            }
        };
    }

    public static List<InlineSpan> decodeSpans(List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<InlineSpan> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> m = MiniJson.asObj(o);
            int s = MiniJson.numInt(m, "s", MiniJson.numInt(m, "start", 0));
            int e = MiniJson.numInt(m, "e", MiniJson.numInt(m, "end", s));
            String k = MiniJson.str(m, "k", MiniJson.str(m, "kind", ""));
            String a = MiniJson.str(m, "a", MiniJson.str(m, "arg", ""));
            if (e > s && !k.isEmpty()) out.add(new InlineSpan(s, e, k, a));
        }
        return Collections.unmodifiableList(out);
    }

    public static List<CodeToken> decodeTokens(List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<CodeToken> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> m = MiniJson.asObj(o);
            int s = MiniJson.numInt(m, "s", MiniJson.numInt(m, "start", 0));
            int e = MiniJson.numInt(m, "e", MiniJson.numInt(m, "end", s));
            String c = MiniJson.str(m, "c", MiniJson.str(m, "cls", ""));
            if (e > s && !c.isEmpty()) out.add(new CodeToken(s, e, c));
        }
        return Collections.unmodifiableList(out);
    }

    public static List<ToolEntry> decodeToolEntries(List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<ToolEntry> out = new ArrayList<>(arr.size());
        for (Object o : arr) {
            Map<String, Object> m = MiniJson.asObj(o);
            out.add(new ToolEntry(
                MiniJson.str(m, "id", ""),
                MiniJson.str(m, "kind", "tool"),
                MiniJson.str(m, "name", ""),
                MiniJson.str(m, "summary", ""),
                MiniJson.str(m, "inputPreview", ""),
                MiniJson.str(m, "outputPreview", ""),
                MiniJson.str(m, "status", "done")
            ));
        }
        return Collections.unmodifiableList(out);
    }

    private static Map<String, ToolResultPatch> decodeToolResults(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyMap();
        Map<String, ToolResultPatch> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            Map<String, Object> v = MiniJson.asObj(e.getValue());
            out.put(e.getKey(), new ToolResultPatch(
                e.getKey(),
                MiniJson.bool(v, "ok", true),
                MiniJson.bool(v, "cancelled", false),
                MiniJson.str(v, "text", "")
            ));
        }
        return Collections.unmodifiableMap(out);
    }

    static List<String> decodeStrList(List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(arr.size());
        for (Object o : arr) out.add(o == null ? "" : String.valueOf(o));
        return Collections.unmodifiableList(out);
    }

    private static List<List<String>> decodeStrTable(List<Object> arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<List<String>> out = new ArrayList<>(arr.size());
        for (Object row : arr) out.add(decodeStrList(MiniJson.asArr(row)));
        return Collections.unmodifiableList(out);
    }
}
