package ha.chi.neo.ui.model;

import java.util.List;
import java.util.Map;

/**
 * 纯 JVM /api/native/events 流事件解码唯一入口：
 * 保持单向依赖 StreamEventCodec → BlockCodec（事件层调用块层，块层不反向转发事件）。
 */
public final class StreamEventCodec {
    private StreamEventCodec() {}

    public static NativeStreamEvent decodeStreamEvent(String json) {
        return decodeStreamEventObj(MiniJson.asObj(MiniJson.parse(json)));
    }

    public static NativeStreamEvent decodeStreamEventObj(Map<String, Object> m) {
        String type = MiniJson.str(m, "type", "");
        return switch (type) {
            case "hello" -> {
                String boot = MiniJson.str(m, "boot", "");
                String bootId = MiniJson.str(m, "bootId", boot);
                long engineEpoch = Math.max(0L, MiniJson.numLong(m, "engineEpoch", 0L));
                yield new NativeStreamEvent.Hello(
                    boot,
                    MiniJson.str(m, "cid", ""),
                    reqOptLong(m, "busSeq", 0L, 0L),
                    reqOptInt(m, "schemaEpoch", 1, 1),
                    MiniJson.bool(m, "resume", false),
                    LiveStatusCodec.decodeSnapshotObj(m),
                    bootId,
                    engineEpoch
                );
            }
            case "sync" -> new NativeStreamEvent.Sync(reqOptInt(m, "schemaEpoch", 1, 1));
            case "patch_blocks" -> {
                String msgId = MiniJson.str(m, "msgId", "");
                if (msgId.isEmpty()) throw new IllegalArgumentException("patch_blocks missing msgId");
                yield new NativeStreamEvent.PatchBlocks(
                    MiniJson.str(m, "sessionId", ""),
                    MiniJson.str(m, "runId", ""),
                    msgId,
                    reqOptInt(m, "schemaEpoch", 1, 1),
                    reqOptInt(m, "fromIndex", 0, 0),
                    reqOptInt(m, "deleteCount", 0, 0),
                    decodeStrictBlocks(m.get("blocks"), msgId, "patch_blocks")
                );
            }
            case "update_block" -> {
                String blockId = MiniJson.str(m, "blockId", "");
                if (blockId.isEmpty() || !(m.get("patch") instanceof Map<?, ?>)) {
                    throw new IllegalArgumentException("Malformed update_block");
                }
                yield new NativeStreamEvent.UpdateBlock(
                    MiniJson.str(m, "sessionId", ""),
                    MiniJson.str(m, "runId", ""),
                    MiniJson.str(m, "msgId", ""),
                    reqOptInt(m, "schemaEpoch", 1, 1),
                    blockId,
                    MiniJson.asObj(m.get("patch"))
                );
            }
            case "reset_msg" -> {
                String msgId = MiniJson.str(m, "msgId", "");
                if (msgId.isEmpty()) throw new IllegalArgumentException("reset_msg missing msgId");
                yield new NativeStreamEvent.ResetMsg(
                    MiniJson.str(m, "sessionId", ""),
                    MiniJson.str(m, "runId", ""),
                    msgId,
                    reqOptInt(m, "schemaEpoch", 1, 1),
                    decodeStrictBlocks(m.get("blocks"), msgId, "reset_msg")
                );
            }
            case "reset_live" -> new NativeStreamEvent.ResetLive(reqOptInt(m, "schemaEpoch", 1, 1));
            case "session_created" -> new NativeStreamEvent.SessionCreated(
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "runId", ""),
                MiniJson.str(m, "cwd", "")
            );
            case "session_meta" -> new NativeStreamEvent.SessionMeta(
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "op", ""),
                MiniJson.str(m, "title", ""),
                MiniJson.numTimestampMs(m, "pinned", 0L),
                MiniJson.bool(m, "misc", false)
            );
            case "sessions_changed" -> new NativeStreamEvent.SessionsChanged(
                MiniJson.str(m, "op", ""),
                BlockCodec.decodeStrList(MiniJson.asArr(m.get("ids"))),
                MiniJson.str(m, "cwd", "")
            );
            case "session_gone" -> new NativeStreamEvent.SessionGone(MiniJson.str(m, "id", ""));
            case "run_start", "run_end" -> {
                Map<String, Object> u = MiniJson.asObj(m.get("usage"));
                int ctxTok = MiniJson.numInt(m, "contextTokens",
                    MiniJson.numInt(u, "context_tokens", MiniJson.numInt(u, "contextTokens", -1)));
                int ctxWin = Math.max(0, MiniJson.numInt(m, "contextWindow",
                    MiniJson.numInt(m, "context_window",
                        MiniJson.numInt(u, "contextWindow", MiniJson.numInt(u, "context_window", 0)))));
                int outTok = Math.max(0, MiniJson.numInt(m, "outputTokens",
                    MiniJson.numInt(u, "output_tokens", MiniJson.numInt(u, "outputTokens", 0))));
                long durMs = Math.max(0L, MiniJson.numLong(m, "durationMs", 0L));
                boolean ctxEst = MiniJson.bool(m, "contextEstimated",
                    MiniJson.bool(m, "context_estimated",
                        MiniJson.bool(u, "context_estimated", MiniJson.bool(u, "contextEstimated", false))));
                boolean ctxUnk = MiniJson.bool(m, "contextUnknown",
                    MiniJson.bool(m, "context_unknown",
                        MiniJson.bool(u, "context_unknown", MiniJson.bool(u, "contextUnknown", false))));
                yield new NativeStreamEvent.RunLifecycle(
                    type,
                    MiniJson.str(m, "sessionId", ""),
                    MiniJson.str(m, "runId", ""),
                    MiniJson.bool(m, "aborted", false),
                    durMs, ctxTok, ctxWin, outTok, ctxEst, ctxUnk
                );
            }
            case "state" -> new NativeStreamEvent.StateSnapshot(LiveStatusCodec.decodeSnapshotObj(m));
            case "tasks" -> new NativeStreamEvent.TasksUpdate(
                MiniJson.str(m, "sessionId", ""),
                LiveStatusCodec.decodeTaskItems(MiniJson.asArr(m.get("tasks")))
            );
            case "perm_mode" -> new NativeStreamEvent.PermModeChanged(
                MiniJson.str(m, "mode", ""),
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "runId", "")
            );
            case "session_model" -> new NativeStreamEvent.SessionModelChanged(
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "model", ""),
                MiniJson.str(m, "effort", ""),
                MiniJson.str(m, "provider", "")
            );
            case "bookmarks_changed" -> new NativeStreamEvent.BookmarksChanged(
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "op", "")
            );
            case "usage" -> new NativeStreamEvent.Usage(
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "runId", ""),
                MiniJson.numInt(m, "contextTokens", MiniJson.numInt(m, "used", MiniJson.numInt(m, "context_tokens", -1))),
                Math.max(0, MiniJson.numInt(m, "contextWindow", MiniJson.numInt(m, "context_window", 0))),
                MiniJson.bool(m, "estimated", MiniJson.bool(m, "approx", MiniJson.bool(m, "context_estimated", false)))
            );
            case "compacted" -> new NativeStreamEvent.Compacted(
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "runId", ""),
                MiniJson.numInt(m, "post", MiniJson.numInt(m, "postTokens", -1)),
                MiniJson.bool(m, "estimated", MiniJson.bool(m, "approx", false))
            );
            case "compacting" -> new NativeStreamEvent.Compacting(
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "runId", "")
            );
            case "session_switched" -> new NativeStreamEvent.SessionSwitched(
                MiniJson.str(m, "runId", ""),
                MiniJson.str(m, "fromSessionId", ""),
                MiniJson.str(m, "sessionId", "")
            );
            case "quota" -> new NativeStreamEvent.QuotaSignal();
            case "billing" -> new NativeStreamEvent.BillingSignal();
            case "sched", "sched_note" -> new NativeStreamEvent.SchedSignal(
                type,
                MiniJson.str(m, "taskId", MiniJson.str(m, "id", "")),
                MiniJson.str(m, "runId", ""),
                MiniJson.str(m, "status", MiniJson.str(m, "op", ""))
            );
            case "caps_updated" -> new NativeStreamEvent.CapsUpdated();
            case "run_tokens" -> new NativeStreamEvent.RunTokens(
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "runId", ""),
                MiniJson.numInt(m, "out", MiniJson.numInt(m, "outputTokens", 0))
            );
            case "ag" -> new NativeStreamEvent.AgEvent(
                MiniJson.str(m, "k", ""),
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "id", ""),
                MiniJson.str(m, "name", ""),
                MiniJson.str(m, "by", ""),
                MiniJson.str(m, "status", ""),
                MiniJson.str(m, "why", ""),
                MiniJson.str(m, "file", ""),
                MiniJson.numTimestampMs(m, "at", 0L)
            );
            case "sub_done", "bg_done" -> {
                String rawSt = MiniJson.str(m, "status", "");
                boolean ok = m.containsKey("ok")
                    ? MiniJson.bool(m, "ok", true)
                    : !("error".equals(rawSt) || "failed".equals(rawSt)
                        || "stopped".equals(rawSt) || "cancelled".equals(rawSt) || "canceled".equals(rawSt));
                String normSt = switch (rawSt) {
                    case "completed", "done" -> "done";
                    case "cancelled", "canceled" -> "cancelled";
                    case "stopped" -> "stopped";
                    case "error", "failed" -> "error";
                    case "" -> ok ? "done" : "error";
                    default -> rawSt;
                };
                yield new NativeStreamEvent.SubDoneEvent(
                    MiniJson.str(m, "sessionId", ""),
                    MiniJson.str(m, "id", ""),
                    MiniJson.str(m, "toolId", MiniJson.str(m, "parent", "")),
                    normSt,
                    ok,
                    MiniJson.str(m, "summary", ""),
                    MiniJson.str(m, "error", "")
                );
            }
            case "payload_too_large" -> decodePayloadTooLarge(m);
            case "error" -> {
                String code = MiniJson.str(m, "code", "");
                String kind = MiniJson.str(m, "kind", "");
                if ("payload_too_large".equals(kind) || "CODEX_PAYLOAD_TOO_LARGE".equals(code)) {
                    yield decodePayloadTooLarge(m);
                }
                yield new NativeStreamEvent.Heartbeat(type);
            }
            case "volume_warning" -> new NativeStreamEvent.VolumeWarning(
                MiniJson.str(m, "sessionId", ""),
                MiniJson.str(m, "runId", ""),
                Math.max(0L, MiniJson.numTimestampMs(m, "estimatedBytes", 0L)),
                Math.max(0L, MiniJson.numTimestampMs(m, "limitBytes", 0L)),
                m.get("ratio") instanceof Number n && Double.isFinite(n.doubleValue()) ? n.doubleValue() : 0.0,
                Math.max(0, MiniJson.numInt(m, "imageCount", 0)),
                Math.max(0L, MiniJson.numTimestampMs(m, "imageBytes", 0L)),
                MiniJson.str(m, "message", "")
            );
            default -> new NativeStreamEvent.Heartbeat(type);
        };
    }

    private static NativeStreamEvent.PayloadTooLarge decodePayloadTooLarge(Map<String, Object> m) {
        return new NativeStreamEvent.PayloadTooLarge(
            MiniJson.str(m, "sessionId", ""),
            MiniJson.str(m, "runId", ""),
            MiniJson.str(m, "code", "CODEX_PAYLOAD_TOO_LARGE"),
            MiniJson.str(m, "source", "local_proxy"),
            Math.max(0L, MiniJson.numTimestampMs(m, "limitBytes", 0L)),
            Math.max(0L, MiniJson.numTimestampMs(m, "actualBytes", 0L)),
            MiniJson.bool(m, "recoveryAvailable", true),
            MiniJson.str(m, "message", "")
        );
    }

    private static int reqOptInt(Map<String, Object> m, String key, int def, int minVal) {
        if (m == null || !m.containsKey(key) || m.get(key) == null) return def;
        Integer v = MiniJson.exactInt(m, key);
        if (v == null || v < minVal) throw new IllegalArgumentException("Invalid integer field " + key);
        return v;
    }

    private static long reqOptLong(Map<String, Object> m, String key, long def, long minVal) {
        if (m == null || !m.containsKey(key) || m.get(key) == null) return def;
        Long v = MiniJson.exactLong(m, key);
        if (v == null || v < minVal) throw new IllegalArgumentException("Invalid long field " + key);
        return v;
    }

    /** 破坏性补丁事件严格校验 blocks 数组类型、元素形状及 msgId 归属（B6-15 / B6-16）。 */
    @SuppressWarnings("unchecked")
    private static List<UiBlock> decodeStrictBlocks(Object raw, String targetMsgId, String evType) {
        if (!(raw instanceof List<?> arr)) {
            throw new IllegalArgumentException(evType + " missing or non-array blocks");
        }
        for (Object item : arr) {
            if (!(item instanceof Map<?, ?>)) {
                throw new IllegalArgumentException(evType + " contains non-object block");
            }
            String bm = MiniJson.str((Map<String, Object>) item, "msgId", "");
            if (!bm.isEmpty() && !bm.equals(targetMsgId)) {
                throw new IllegalArgumentException(evType + " block msgId mismatch: " + bm);
            }
        }
        return BlockCodec.decodeBlockList((List<Object>) arr);
    }
}
