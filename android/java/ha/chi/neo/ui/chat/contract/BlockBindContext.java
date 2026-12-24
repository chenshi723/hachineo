package ha.chi.neo.ui.chat.contract;

import java.util.List;

/** 单次绑定传入 BlockBinder 的不可变上下文（含防爆舱崩溃上报、跨块选字高亮区间、连续气泡合并标记与工作目录 cwd）。 */
public record BlockBindContext(
    BlockHostCallbacks callbacks,
    ImageFetcher imageFetcher,
    BlockActionSink actionSink,
    boolean devMode,
    int schemaEpoch,
    int selectionStart,
    int selectionEnd,
    Runnable onRenderCrash,
    int groupFlags,
    String cwd
) {
    public static final int GROUP_NONE = 0;
    public static final int GROUP_JOIN_PREV = 1;
    public static final int GROUP_JOIN_NEXT = 2;
    public static final int GROUP_COMPACT_USER_IMAGES = 4;

    public BlockBindContext {
        cwd = cwd == null ? "" : cwd;
    }

    public BlockBindContext(
        BlockHostCallbacks callbacks,
        ImageFetcher imageFetcher,
        BlockActionSink actionSink,
        boolean devMode,
        int schemaEpoch,
        int selectionStart,
        int selectionEnd,
        Runnable onRenderCrash
    ) {
        this(
            callbacks, imageFetcher, actionSink, devMode,
            schemaEpoch, selectionStart, selectionEnd, onRenderCrash, GROUP_NONE, ""
        );
    }

    public BlockBindContext(
        BlockHostCallbacks callbacks,
        ImageFetcher imageFetcher,
        BlockActionSink actionSink,
        boolean devMode,
        int schemaEpoch,
        int selectionStart,
        int selectionEnd,
        Runnable onRenderCrash,
        int groupFlags
    ) {
        this(
            callbacks, imageFetcher, actionSink, devMode,
            schemaEpoch, selectionStart, selectionEnd, onRenderCrash, groupFlags, ""
        );
    }

    public boolean hasSelection() {
        return selectionEnd > selectionStart && selectionStart >= 0;
    }

    public boolean joinPrev() {
        return (groupFlags & GROUP_JOIN_PREV) != 0;
    }

    public boolean joinNext() {
        return (groupFlags & GROUP_JOIN_NEXT) != 0;
    }

    public boolean compactUserImages() {
        return (groupFlags & GROUP_COMPACT_USER_IMAGES) != 0;
    }

    public static boolean hasSelectionPayload(List<Object> payloads) {
        if (payloads == null || payloads.isEmpty()) return false;
        for (Object p : payloads) {
            if ("sel".equals(p)) return true;
        }
        return false;
    }

    public static final String PAYLOAD_STREAM_REVEAL = "stream_reveal";

    /** 仅当载荷全部为 "sel" 时返回 true，避免合并了 update/theme 载荷时跳过整块重绑。 */
    public static boolean isSelectionOnlyPayload(List<Object> payloads) {
        if (payloads == null || payloads.isEmpty()) return false;
        for (Object p : payloads) {
            if (!"sel".equals(p)) return false;
        }
        return true;
    }

    /** 仅当载荷全部为流式逐帧揭示载荷时返回 true，避免与 theme/update 合并时跳过外观重绑。 */
    public static boolean isStreamRevealOnlyPayload(List<Object> payloads) {
        if (payloads == null || payloads.isEmpty()) return false;
        for (Object p : payloads) {
            if (!PAYLOAD_STREAM_REVEAL.equals(p)) return false;
        }
        return true;
    }
}
