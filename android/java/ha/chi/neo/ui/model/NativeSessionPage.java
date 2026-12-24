package ha.chi.neo.ui.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** /api/native/session/:id 单页分页响应（含复合游标、跨页 tool_result 表与原子事件水位）。 */
public record NativeSessionPage(
    String id,
    String title,
    String cwd,
    int schemaEpoch,
    List<UiBlock> blocks,
    String cursor,
    boolean hasMore,
    long size,
    String liveRunId,
    Map<String, ToolResultPatch> toolResults,
    String busBoot,
    long busSeq,
    int contextTokens,
    long lastRunDurationMs,
    int lastRunOutputTokens,
    String nextCursor,
    boolean hasMoreNewer,
    boolean anchored,
    List<LiveStatusModels.TaskItem> tasks,
    boolean contextCleared,
    boolean contextEstimated,
    boolean contextUnknown
) {
    public NativeSessionPage(
        String id, String title, String cwd, int schemaEpoch, List<UiBlock> blocks,
        String cursor, boolean hasMore, long size, String liveRunId, Map<String, ToolResultPatch> toolResults,
        String busBoot, long busSeq, int contextTokens, long lastRunDurationMs, int lastRunOutputTokens,
        String nextCursor, boolean hasMoreNewer, boolean anchored, List<LiveStatusModels.TaskItem> tasks,
        boolean contextCleared
    ) {
        this(id, title, cwd, schemaEpoch, blocks, cursor, hasMore, size, liveRunId, toolResults,
            busBoot, busSeq, contextTokens, lastRunDurationMs, lastRunOutputTokens, nextCursor, hasMoreNewer, anchored, tasks,
            contextCleared, false, false);
    }

    public NativeSessionPage(
        String id, String title, String cwd, int schemaEpoch, List<UiBlock> blocks,
        String cursor, boolean hasMore, long size, String liveRunId, Map<String, ToolResultPatch> toolResults,
        String busBoot, long busSeq, int contextTokens, long lastRunDurationMs, int lastRunOutputTokens,
        String nextCursor, boolean hasMoreNewer, boolean anchored, List<LiveStatusModels.TaskItem> tasks
    ) {
        this(id, title, cwd, schemaEpoch, blocks, cursor, hasMore, size, liveRunId, toolResults,
            busBoot, busSeq, contextTokens, lastRunDurationMs, lastRunOutputTokens, nextCursor, hasMoreNewer, anchored, tasks,
            false, false, false);
    }

    public NativeSessionPage(
        String id, String title, String cwd, int schemaEpoch, List<UiBlock> blocks,
        String cursor, boolean hasMore, long size, String liveRunId, Map<String, ToolResultPatch> toolResults,
        String busBoot, long busSeq, int contextTokens, long lastRunDurationMs, int lastRunOutputTokens
    ) {
        this(id, title, cwd, schemaEpoch, blocks, cursor, hasMore, size, liveRunId, toolResults,
            busBoot, busSeq, contextTokens, lastRunDurationMs, lastRunOutputTokens, "", false, false, List.of(), false, false, false);
    }

    public NativeSessionPage(
        String id,
        String title,
        String cwd,
        int schemaEpoch,
        List<UiBlock> blocks,
        String cursor,
        boolean hasMore,
        long size,
        String liveRunId,
        Map<String, ToolResultPatch> toolResults,
        String busBoot,
        long busSeq,
        int contextTokens
    ) {
        this(id, title, cwd, schemaEpoch, blocks, cursor, hasMore, size, liveRunId, toolResults, busBoot, busSeq, contextTokens, 0L, 0, "", false, false, List.of(), false, false, false);
    }

    public NativeSessionPage(
        String id,
        String title,
        String cwd,
        int schemaEpoch,
        List<UiBlock> blocks,
        String cursor,
        boolean hasMore,
        long size,
        String liveRunId,
        Map<String, ToolResultPatch> toolResults,
        String busBoot,
        long busSeq
    ) {
        this(id, title, cwd, schemaEpoch, blocks, cursor, hasMore, size, liveRunId, toolResults, busBoot, busSeq, -1, 0L, 0, "", false, false, List.of(), false, false, false);
    }

    public NativeSessionPage(
        String id,
        String title,
        String cwd,
        int schemaEpoch,
        List<UiBlock> blocks,
        String cursor,
        boolean hasMore,
        long size,
        String liveRunId,
        Map<String, ToolResultPatch> toolResults
    ) {
        this(id, title, cwd, schemaEpoch, blocks, cursor, hasMore, size, liveRunId, toolResults, "", 0L, -1, 0L, 0, "", false, false, List.of(), false, false, false);
    }

    public NativeSessionPage {
        id = UiBlock.safe(id);
        title = UiBlock.safe(title);
        cwd = UiBlock.safe(cwd);
        schemaEpoch = Math.max(1, schemaEpoch);
        blocks = blocks == null ? List.of() : List.copyOf(blocks);
        cursor = cursor == null || cursor.isEmpty() ? "0:0" : cursor;
        liveRunId = UiBlock.safe(liveRunId);
        toolResults = toolResults == null
            ? Collections.emptyMap()
            : Collections.unmodifiableMap(new LinkedHashMap<>(toolResults));
        busBoot = UiBlock.safe(busBoot);
        busSeq = Math.max(0L, busSeq);
        contextTokens = contextTokens < 0 ? -1 : contextTokens;
        lastRunDurationMs = Math.max(0L, lastRunDurationMs);
        lastRunOutputTokens = Math.max(0, lastRunOutputTokens);
        nextCursor = UiBlock.safe(nextCursor);
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
        contextEstimated = contextTokens >= 0 && contextEstimated;
        contextUnknown = contextTokens < 0 && contextUnknown;
    }
}
