package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.Locale;

/**
 * 纯静态上下文用量与额度展示文案格式化辅助（与 NativeContextBarView / QuotaPopoverHelper / NativeDetailDialogs 共用）。
 * 严格区分四态：全新空会话（0%）、真实用量、压缩后估算（约）、压缩后未知（— · 用量待更新，绝不伪装成 0%）。
 */
final class ContextUsageFormat {
    private ContextUsageFormat() {}

    static String formatCombinedBarText(
        ContextUsageState u, ComposerModels.QuotaBrief quota, boolean liveStreaming
    ) {
        String ctxPart = "";
        if (u != null) {
            if (u.compacting() && !u.hasBarData()) {
                ctxPart = NativeTheme.t("正在压缩上下文…");
            } else if (u.hasBarData()) {
                int line = u.effectiveCompactLine();
                String usedStr = formatCompactTokens(u.contextTokens());
                boolean est = u.estimated();
                if (line > 0) {
                    String scaleStr = formatCompactTokens(line);
                    if (u.compacting()) {
                        ctxPart = (est
                            ? NativeTheme.f("上下文约 {0} / 压缩线 {1}", usedStr, scaleStr)
                            : NativeTheme.t("上下文") + " " + usedStr + " / " + NativeTheme.t("压缩线") + " " + scaleStr)
                            + " · " + NativeTheme.t("正在压缩上下文…");
                    } else if (liveStreaming && u.contextTokens() >= line) {
                        ctxPart = est
                            ? NativeTheme.f("上下文约 {0} / 压缩线 {1} · 轮末压缩", usedStr, scaleStr)
                            : NativeTheme.f("上下文 {0} / 压缩线 {1} · 轮末压缩", usedStr, scaleStr);
                    } else {
                        ctxPart = est
                            ? NativeTheme.f("上下文约 {0} / 压缩线 {1} · {2}%", usedStr, scaleStr, u.percent())
                            : NativeTheme.f("上下文 {0} / 压缩线 {1} · {2}%", usedStr, scaleStr, u.percent());
                    }
                } else {
                    String scaleStr = formatCompactTokens(u.effectiveScale());
                    if (u.compacting()) {
                        ctxPart = (est
                            ? NativeTheme.f("上下文约 {0} / {1}", usedStr, scaleStr)
                            : NativeTheme.t("上下文") + " " + usedStr + " / " + scaleStr)
                            + " · " + NativeTheme.t("正在压缩上下文…");
                    } else {
                        ctxPart = est
                            ? NativeTheme.f("上下文约 {0} / {1} · {2}%", usedStr, scaleStr, u.percent())
                            : NativeTheme.t("上下文") + " " + usedStr + " / " + scaleStr + " · " + u.percent() + "%";
                    }
                }
            } else if (u.contextTokens() > 0) {
                String usedStr = formatCompactTokens(u.contextTokens());
                ctxPart = u.estimated()
                    ? NativeTheme.f("上下文约 {0} · 容量未知", usedStr)
                    : NativeTheme.f("上下文 {0} · 容量未知", usedStr);
            } else if (u.unknownAfterCompact()) {
                int line = u.effectiveCompactLine();
                if (line > 0) {
                    ctxPart = NativeTheme.f("上下文 — / 压缩线 {0} · 用量待更新", formatCompactTokens(line));
                } else if (u.contextWindow() > 0) {
                    ctxPart = NativeTheme.f("上下文 — / {0} · 用量待更新", formatCompactTokens(u.contextWindow()));
                } else {
                    ctxPart = NativeTheme.t("上下文 — · 用量待更新");
                }
            } else if (u.hasDisplayData()) {
                int line = u.effectiveCompactLine();
                if (line > 0) {
                    ctxPart = NativeTheme.f("上下文 {0} / 压缩线 {1} · {2}%", "0", formatCompactTokens(line), 0);
                } else if (u.contextWindow() > 0) {
                    ctxPart = NativeTheme.t("上下文") + " 0 / " + formatCompactTokens(u.contextWindow()) + " · 0%";
                }
            }
        }

        String qPart = formatQuotaPart(quota);
        if (!ctxPart.isEmpty() && !qPart.isEmpty()) return ctxPart + " · " + qPart;
        return !ctxPart.isEmpty() ? ctxPart : qPart;
    }

    static String formatQuotaPart(ComposerModels.QuotaBrief quota) {
        if (quota == null || !quota.hasData()) return "";
        String base;
        if (quota.fiveHourPct() >= 0.0 || quota.sevenDayPct() >= 0.0) {
            StringBuilder qsb = new StringBuilder();
            if (quota.fiveHourPct() >= 0.0) {
                qsb.append(NativeTheme.t("5 小时已用")).append(' ').append(Math.round(quota.fiveHourPct())).append('%');
            }
            if (quota.sevenDayPct() >= 0.0) {
                if (qsb.length() > 0) qsb.append(" · ");
                qsb.append(NativeTheme.t("每周已用")).append(' ').append(Math.round(quota.sevenDayPct())).append('%');
            }
            base = qsb.toString();
        } else {
            base = UiCopy.localizeQuotaSummary(quota.shortLabel());
        }
        return quota.stale() && !base.isEmpty() ? base + " · " + NativeTheme.t("缓存") : base;
    }

    static String formatUsageLabel(ContextUsageState u) {
        if (u == null || (!u.compacting() && !u.hasBarData())) return "";
        if (u.compacting()) return NativeTheme.t("正在压缩上下文…");
        String used = u.estimated()
            ? NativeTheme.f("约 {0}", formatTokens(u.contextTokens()))
            : formatTokens(u.contextTokens());
        return used + " / " + formatTokens(u.effectiveScale());
    }

    static String formatDisplayLabel(ContextUsageState u) {
        if (u == null) return "";
        if (u.compacting()) return NativeTheme.t("正在压缩上下文…");
        if (u.hasBarData()) return formatUsageLabel(u);
        if (u.contextTokens() > 0) {
            String used = formatTokens(u.contextTokens());
            return u.estimated()
                ? NativeTheme.f("上下文约 {0} · 容量未知", used)
                : NativeTheme.f("上下文 {0} · 容量未知", used);
        }
        return u.unknownAfterCompact() ? NativeTheme.t("上下文 — · 用量待更新") : "";
    }

    static String formatPercentText(ContextUsageState u) {
        return (u == null || !u.hasBarData()) ? "" : (u.percent() + "%");
    }

    static String formatPopoverHeadline(ContextUsageState u) {
        if (u == null || !u.hasDisplayData()) return "—";
        if (u.compacting()) {
            if (u.contextTokens() >= 0) {
                String used = formatCompactTokens(u.contextTokens());
                String prefix = u.estimated() ? NativeTheme.f("约 {0}", used) : used;
                return prefix + " · " + NativeTheme.t("正在压缩");
            }
            return NativeTheme.t("正在压缩");
        }
        if (u.unknownAfterCompact()) return "— · " + NativeTheme.t("用量待更新");
        if (u.contextTokens() >= 0) {
            String used = formatCompactTokens(u.contextTokens());
            String prefix = u.estimated() ? NativeTheme.f("约 {0}", used) : used;
            if (u.percent() >= 0) {
                return u.estimated()
                    ? (prefix + " · " + u.percent() + "% (" + NativeTheme.t("估算") + ")")
                    : (prefix + " · " + u.percent() + "%");
            }
            return u.estimated() ? (prefix + " (" + NativeTheme.t("估算") + ")") : prefix;
        }
        return "—";
    }

    static String formatTokens(int tokens) {
        if (tokens < 1000) return String.valueOf(Math.max(0, tokens));
        return tokens < 1_000_000 ? String.format(Locale.ROOT, "%.1fk", tokens / 1000.0)
            : String.format(Locale.ROOT, "%.2fM", tokens / 1_000_000.0);
    }

    static String formatCompactTokens(int tokens) {
        if (tokens < 1000) return String.valueOf(Math.max(0, tokens));
        if (tokens < 9950) return String.format(Locale.ROOT, "%.1fk", tokens / 1000.0);
        return tokens < 999_500 ? (Math.round(tokens / 1000.0) + "k")
            : String.format(Locale.ROOT, "%.2fM", tokens / 1_000_000.0);
    }
}
