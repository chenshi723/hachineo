package ha.chi.neo.ui.model;

/**
 * 纯 JVM 会话上下文用量状态（零 Android 依赖）。
 * 追踪当前上下文 token 数、模型窗口上限、自动压缩线、压缩进行中状态，
 * 并严格区分四态：全新空会话、真实用量、压缩后估算值与压缩后未知。
 */
public record ContextUsageState(
    int contextTokens,
    int contextWindow,
    int compactLine,
    boolean compacting,
    boolean estimated,
    boolean unknownAfterCompact
) {
    public static final ContextUsageState EMPTY = new ContextUsageState(-1, 0, 0, false, false, false);

    public ContextUsageState(int contextTokens, int contextWindow, int compactLine, boolean compacting) {
        this(contextTokens, contextWindow, compactLine, compacting, false, false);
    }

    public ContextUsageState {
        contextTokens = contextTokens < 0 ? -1 : contextTokens;
        contextWindow = Math.max(0, contextWindow);
        compactLine = Math.max(0, compactLine);
        estimated = contextTokens >= 0 && estimated;
        unknownAfterCompact = contextTokens < 0 && unknownAfterCompact;
    }

    public enum Level { NORMAL, WARN, DANGER }

    public enum UsageSource { NONE, ACTUAL, ESTIMATED, UNKNOWN_AFTER_COMPACT }

    public UsageSource usageSource() {
        if (contextTokens >= 0) return estimated ? UsageSource.ESTIMATED : UsageSource.ACTUAL;
        return unknownAfterCompact ? UsageSource.UNKNOWN_AFTER_COMPACT : UsageSource.NONE;
    }

    public int effectiveCompactLine() {
        return (compactLine > 0 && contextWindow > 0)
            ? Math.min(compactLine, contextWindow)
            : compactLine;
    }

    public int effectiveScale() {
        int line = effectiveCompactLine();
        return line > 0 ? line : contextWindow;
    }

    public boolean hasBarData() {
        return effectiveScale() > 0 && contextTokens >= 0;
    }

    public boolean hasDisplayData() {
        return hasBarData() || contextTokens > 0 || compacting || unknownAfterCompact
            || compactLine > 0 || contextWindow > 0;
    }

    public int percent() {
        return hasBarData()
            ? Math.min(100, Math.max(0, Math.round(contextTokens * 100f / effectiveScale())))
            : -1;
    }

    public Level level() {
        if (!hasBarData()) return Level.NORMAL;
        int line = effectiveCompactLine();
        if (percent() >= 100 || (line > 0 && contextTokens >= line)) return Level.DANGER;
        if (percent() >= 85) return Level.WARN;
        return Level.NORMAL;
    }

    public ContextUsageState withPageTokens(int tokens) {
        return withPageTokens(tokens, false, false, false);
    }

    public ContextUsageState withPageTokens(int tokens, boolean clearIfMissing) {
        return withPageTokens(tokens, clearIfMissing, false, clearIfMissing);
    }

    public ContextUsageState withPageTokens(int tokens, boolean clearIfMissing, boolean est, boolean unknownFlag) {
        if (tokens >= 0) {
            return new ContextUsageState(tokens, contextWindow, compactLine, compacting, est, false);
        }
        if (!clearIfMissing) {
            return (unknownFlag && contextTokens < 0 && !unknownAfterCompact)
                ? new ContextUsageState(-1, contextWindow, compactLine, compacting, false, true)
                : this;
        }
        boolean nextUnk = unknownFlag || clearIfMissing;
        if (contextTokens < 0 && !estimated && unknownAfterCompact == nextUnk) return this;
        return new ContextUsageState(-1, contextWindow, compactLine, compacting, false, nextUnk);
    }

    public ContextUsageState withUsageEvent(int tokens, int window) {
        return withUsageEvent(tokens, window, false);
    }

    public ContextUsageState withUsageEvent(int tokens, int window, boolean est) {
        int nextWin = window > 0 ? window : contextWindow;
        if (tokens >= 0) {
            return new ContextUsageState(tokens, nextWin, compactLine, false, est, false);
        }
        return new ContextUsageState(contextTokens, nextWin, compactLine, false, estimated, unknownAfterCompact);
    }

    public ContextUsageState withCompacted(int postTokens) {
        return withCompacted(postTokens, false);
    }

    public ContextUsageState withCompacted(int postTokens, boolean est) {
        if (postTokens >= 0) {
            return new ContextUsageState(postTokens, contextWindow, compactLine, false, est, false);
        }
        return new ContextUsageState(-1, contextWindow, compactLine, false, false, true);
    }

    public ContextUsageState withCompacting(boolean flag) {
        return new ContextUsageState(contextTokens, contextWindow, compactLine, flag, estimated, unknownAfterCompact);
    }

    public ContextUsageState withModelLimits(int window, int line) {
        return new ContextUsageState(
            contextTokens,
            window >= 0 ? window : contextWindow,
            line >= 0 ? line : compactLine,
            compacting,
            estimated,
            unknownAfterCompact
        );
    }
}
