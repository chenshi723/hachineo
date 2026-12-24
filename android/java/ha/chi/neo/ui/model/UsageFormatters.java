package ha.chi.neo.ui.model;

import java.util.Locale;
import java.util.Map;

/**
 * Codex 动态限流窗口、额度余额（CreditsSnapshot）与上下文压缩阈值格式化工具（纯 JVM）。
 * 支持任意分钟窗口（5h / 7d / 任意分钟）、resetsAt 倒计时与压缩告警档位判定。
 */
public final class UsageFormatters {
    public static final float DEFAULT_COMPACT_THRESHOLD = 0.80f;
    public static final float ADVISORY_COMPACT_THRESHOLD = 0.70f;
    public static final float CRITICAL_COMPACT_THRESHOLD = 0.92f;

    private UsageFormatters() {}

    /** 上下文压缩告警档位。 */
    public enum CompactAlertTier {
        OK,
        ADVISORY,
        WARN,
        CRITICAL
    }

    /** 单条动态限流窗口快照（强约束 remainingPercent = 100 - usedPercent，避免语义倒置）。 */
    public record RateLimitWindow(
        int windowDurationMins,
        String durationLabel,
        int usedPercent,
        int remainingPercent,
        long resetsAtEpochSec,
        boolean binding
    ) {
        public RateLimitWindow {
            windowDurationMins = Math.max(0, windowDurationMins);
            usedPercent = clampPercent(usedPercent);
            remainingPercent = 100 - usedPercent;
            durationLabel = (durationLabel == null || durationLabel.isEmpty())
                ? formatWindowDuration(windowDurationMins)
                : durationLabel;
            resetsAtEpochSec = Math.max(0L, resetsAtEpochSec);
        }

        public static RateLimitWindow of(int windowDurationMins, int usedPercent, long resetsAtEpochSec, boolean binding) {
            int clamped = clampPercent(usedPercent);
            return new RateLimitWindow(
                windowDurationMins,
                formatWindowDuration(windowDurationMins),
                clamped,
                100 - clamped,
                resetsAtEpochSec,
                binding
            );
        }

        /** 解码 Codex account/rateLimits/read 返回的 RateLimitWindow 对象。 */
        public static RateLimitWindow fromJson(Map<String, Object> raw, boolean binding) {
            if (raw == null || raw.isEmpty()) return of(0, 0, 0L, binding);
            int mins = Math.max(0, MiniJson.numInt(raw, "windowDurationMins",
                MiniJson.numInt(raw, "window_duration_mins", 0)));
            int used = clampPercent(MiniJson.numInt(raw, "usedPercent",
                MiniJson.numInt(raw, "used_percent", 0)));
            long resetsAt = Math.max(0L, MiniJson.numLong(raw, "resetsAt",
                MiniJson.numLong(raw, "resets_at", 0L)));
            return of(mins, used, resetsAt, binding);
        }

        public String formatResetCountdown(long nowEpochSec) {
            return UsageFormatters.formatResetCountdown(resetsAtEpochSec, nowEpochSec);
        }
    }

    /** 账户 Credits 快照（对齐 codex-rs CreditsSnapshot { hasCredits, unlimited, balance }）。 */
    public record CreditsSnapshot(boolean hasCredits, boolean unlimited, String balance) {
        public static final CreditsSnapshot NONE = new CreditsSnapshot(false, false, "");

        public CreditsSnapshot {
            balance = UiBlock.safe(balance).trim();
        }

        public static CreditsSnapshot fromJson(Map<String, Object> raw) {
            if (raw == null || raw.isEmpty()) return NONE;
            boolean has = MiniJson.bool(raw, "hasCredits", MiniJson.bool(raw, "has_credits", false));
            boolean unlim = MiniJson.bool(raw, "unlimited", false);
            String bal = "";
            Object balObj = raw.get("balance");
            if (balObj instanceof String s) {
                bal = s.trim();
            } else if (balObj instanceof Number n) {
                bal = formatBalanceNumber(n.doubleValue());
            }
            return new CreditsSnapshot(has, unlim, bal);
        }
    }

    /** 上下文占用与压缩告警状态快照。 */
    public record ContextPressure(
        int totalTokens,
        int contextWindow,
        int usedPercent,
        float ratio,
        CompactAlertTier tier,
        boolean shouldPromptCompact
    ) {}

    /** 动态格式化限流窗口时长（如 45 -> "45m", 300 -> "5h", 1440 -> "24h" 或 "1d", 10080 -> "7d", 1500 -> "1d 1h"）。 */
    public static String formatWindowDuration(int mins) {
        if (mins <= 0) return "0m";
        if (mins < 60) return mins + "m";
        if (mins == 1440) return "24h";
        if (mins % 1440 == 0) return (mins / 1440) + "d";
        if (mins < 1440 && mins % 60 == 0) return (mins / 60) + "h";
        if (mins < 1440) {
            int h = mins / 60;
            int m = mins % 60;
            return h + "h " + m + "m";
        }
        int d = mins / 1440;
        int remMins = mins % 1440;
        int h = remMins / 60;
        int m = remMins % 60;
        if (m == 0) return d + "d " + h + "h";
        if (h == 0) return d + "d " + m + "m";
        return d + "d " + h + "h " + m + "m";
    }

    /** 计算 resetsAt 距当前的倒计时短文案（已过期返回 "0m"）。 */
    public static String formatResetCountdown(long resetsAtEpochSec, long nowEpochSec) {
        if (resetsAtEpochSec <= 0L) return "";
        long deltaSec = Math.max(0L, resetsAtEpochSec - Math.max(0L, nowEpochSec));
        if (deltaSec == 0L) return "0m";
        if (deltaSec < 60L) return "<1m";
        long totalMins = (deltaSec + 59L) / 60L;
        if (totalMins < 60L) return totalMins + "m";
        long totalHours = totalMins / 60L;
        long remMins = totalMins % 60L;
        if (totalHours < 24L) {
            return remMins == 0L ? (totalHours + "h") : (totalHours + "h " + remMins + "m");
        }
        long days = totalHours / 24L;
        long remHours = totalHours % 24L;
        return remHours == 0L ? (days + "d") : (days + "d " + remHours + "h");
    }

    /** 格式化 CreditsSnapshot 展示值（无额度返回 "--"，无限返回 "∞"，其余返回规范余额字符串）。 */
    public static String formatCredits(CreditsSnapshot snapshot) {
        if (snapshot == null || !snapshot.hasCredits()) return "--";
        if (snapshot.unlimited()) return "∞";
        return snapshot.balance().isEmpty() ? "0" : snapshot.balance();
    }

    /** 计算上下文占用比例（[0.0, 1.0+]，window <= 0 时返回 0）。 */
    public static float contextUsageRatio(int totalTokens, int contextWindow) {
        if (contextWindow <= 0 || totalTokens <= 0) return 0f;
        return (float) totalTokens / (float) contextWindow;
    }

    /** 判断是否达到上下文压缩提示阈值（默认 80%）。 */
    public static boolean shouldPromptCompact(int totalTokens, int contextWindow) {
        return shouldPromptCompact(totalTokens, contextWindow, DEFAULT_COMPACT_THRESHOLD);
    }

    /** 按自定义阈值（0 < threshold <= 1）判断是否应提示压缩上下文。 */
    public static boolean shouldPromptCompact(int totalTokens, int contextWindow, float threshold) {
        float t = threshold <= 0f ? DEFAULT_COMPACT_THRESHOLD : threshold;
        return contextWindow > 0 && contextUsageRatio(totalTokens, contextWindow) >= t;
    }

    /** 评估上下文压缩告警档位（OK / ADVISORY >=70% / WARN >=80% / CRITICAL >=92%）。 */
    public static CompactAlertTier evaluateCompactTier(int totalTokens, int contextWindow) {
        float ratio = contextUsageRatio(totalTokens, contextWindow);
        if (ratio >= CRITICAL_COMPACT_THRESHOLD) return CompactAlertTier.CRITICAL;
        if (ratio >= DEFAULT_COMPACT_THRESHOLD) return CompactAlertTier.WARN;
        if (ratio >= ADVISORY_COMPACT_THRESHOLD) return CompactAlertTier.ADVISORY;
        return CompactAlertTier.OK;
    }

    /** 汇总上下文占用与告警快照。 */
    public static ContextPressure evaluateContextPressure(int totalTokens, int contextWindow) {
        int safeTotal = Math.max(0, totalTokens);
        int safeWin = Math.max(0, contextWindow);
        float ratio = contextUsageRatio(safeTotal, safeWin);
        int pct = safeWin <= 0 ? 0 : clampPercent(Math.round(ratio * 100f));
        CompactAlertTier tier = evaluateCompactTier(safeTotal, safeWin);
        boolean prompt = tier == CompactAlertTier.WARN || tier == CompactAlertTier.CRITICAL;
        return new ContextPressure(safeTotal, safeWin, pct, ratio, tier, prompt);
    }

    /** 紧凑格式化 Token 数量（如 950 -> "950", 12400 -> "12.4k", 1200000 -> "1.2M"）。 */
    public static String formatCompactTokens(long tokens) {
        long n = Math.max(0L, tokens);
        if (n < 1_000L) return String.valueOf(n);
        if (n < 1_000_000L) {
            return trimTrailingZero(String.format(Locale.ROOT, "%.1fk", n / 1_000.0));
        }
        return trimTrailingZero(String.format(Locale.ROOT, "%.1fM", n / 1_000_000.0));
    }

    private static int clampPercent(int pct) {
        return Math.max(0, Math.min(100, pct));
    }

    private static String formatBalanceNumber(double v) {
        if (!Double.isFinite(v)) return "0";
        if (Math.rint(v) == v && Math.abs(v) < 1e15) return String.valueOf((long) v);
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String trimTrailingZero(String formatted) {
        if (formatted.endsWith(".0k")) return formatted.substring(0, formatted.length() - 3) + "k";
        if (formatted.endsWith(".0M")) return formatted.substring(0, formatted.length() - 3) + "M";
        return formatted;
    }
}
