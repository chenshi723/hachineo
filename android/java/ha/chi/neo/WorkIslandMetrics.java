package ha.chi.neo;

import java.util.ArrayList;
import java.util.List;

/**
 * Android 17（API 37+）工作岛三栏指标仪表盘（Notification.MetricStyle）的纯数据构造器：
 * 独立于 Android 运行时，便于纯 JVM 单测并控制 WorkIsland.java 体积。
 */
final class WorkIslandMetrics {
    private WorkIslandMetrics() {}

    /** 单栏指标描述（stopwatch=true 时交由系统原生秒表 TimeDifference 自动跳动）。 */
    static final class MetricSpec {
        final String value;
        final String label;
        final boolean stopwatch;

        MetricSpec(String value, String label, boolean stopwatch) {
            this.value = value;
            this.label = label;
            this.stopwatch = stopwatch;
        }
    }

    static boolean hasActiveStopwatch(List<MetricSpec> specs, long since) {
        if (since <= 0L || specs == null) return false;
        for (MetricSpec s : specs) {
            if (s != null && s.stopwatch) return true;
        }
        return false;
    }

    /** MetricStyle 顶栏标题（简洁品牌 + 当前任务/状态，不与大指标数字重复）。 */
    static String headerTitle(String title, String state, boolean done, int todoTotal) {
        String app = (AppConfig.APP_LABEL != null && !AppConfig.APP_LABEL.isEmpty())
            ? AppConfig.APP_LABEL : WorkIsland.TAG;
        if (done) return app + " · " + ("error".equals(state) ? Tr.t("出错了") : Tr.t("任务完成"));
        if ("error".equals(state)) return app + " · " + Tr.t("出错了");
        if ("waiting".equals(state)) return app + " · " + Tr.t("等你确认");
        String base = title == null ? "" : title.trim();
        if (todoTotal > 0 && !base.isEmpty()) return app + " · " + clip(base, 14);
        return app + " · " + Tr.t("执行中");
    }

    /** 从后台任务文案（如「后台任务还在跑（13 个）…」或「Background tasks running (13)…）」）提取并行后台任务数。 */
    static int extractBgTaskCount(String text) {
        if (text == null || (!text.contains("后台任务") && !text.contains("Background"))) return 0;
        int open = text.indexOf('（');
        if (open < 0) open = text.indexOf('(');
        if (open < 0) return 0;
        int n = 0;
        boolean found = false;
        for (int i = open + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                found = true;
                n = n * 10 + (c - '0');
                if (n > 9999) return 9999;
            } else if (found) {
                break;
            }
        }
        return found ? n : 0;
    }

    /** 从完成文案（如「用时 12 秒」「Took 12s」）提取纯时长值用于指标卡展示。 */
    static String extractDoneDuration(String text) {
        if (text == null) return "";
        String s = text.trim();
        if (s.startsWith("用时 ")) return clip(s.substring(3).trim(), 10);
        if (s.startsWith("Took ")) return clip(s.substring(5).trim(), 10);
        return "";
    }

    /** 生成 Android 17 MetricStyle 的 2–3 栏大字号指标列表（主指标置于索引 0）。 */
    static List<MetricSpec> buildSpecs(String title, String text, long since, boolean done,
                                       String state, int todoDone, int todoTotal) {
        List<MetricSpec> out = new ArrayList<>(3);
        int bgCount = extractBgTaskCount(text);
        if (done) {
            boolean err = "error".equals(state);
            if (todoTotal > 0) {
                int d = Math.max(0, Math.min(todoDone, todoTotal));
                out.add(new MetricSpec(d + "/" + todoTotal, Tr.t("步骤进度"), false));
            } else {
                out.add(new MetricSpec(err ? Tr.t("出错了") : Tr.t("已完成"), Tr.t("当前状态"), false));
            }
            String dur = extractDoneDuration(text);
            if (!dur.isEmpty()) out.add(new MetricSpec(dur, Tr.t("总用时"), false));
            if (todoTotal > 0) {
                out.add(new MetricSpec(
                    err ? Tr.t("出错了") : "100%",
                    err ? Tr.t("当前状态") : Tr.t("完成度"),
                    false));
            }
            return out;
        }
        if (todoTotal > 0) {
            int d = Math.max(0, Math.min(todoDone, todoTotal));
            out.add(new MetricSpec(d + "/" + todoTotal, Tr.t("步骤进度"), false));
            if (since > 0L && !"error".equals(state)) out.add(new MetricSpec("", Tr.t("已用时"), true));
            if ("waiting".equals(state)) {
                out.add(new MetricSpec(Tr.t("待确认"), Tr.t("当前状态"), false));
            } else if (bgCount > 0) {
                out.add(new MetricSpec(Tr.f("{0} 个", bgCount), Tr.t("后台任务"), false));
            } else {
                int pct = Math.round(100f * d / (float) todoTotal);
                out.add(new MetricSpec(pct + "%", Tr.t("完成度"), false));
            }
            return out;
        }
        String stage = (title == null || title.trim().isEmpty()) ? Tr.t("运行中") : clip(title, 8);
        out.add(new MetricSpec(stage, Tr.t("当前阶段"), false));
        if (since > 0L && !"error".equals(state)) out.add(new MetricSpec("", Tr.t("已用时"), true));
        if ("waiting".equals(state)) {
            out.add(new MetricSpec(Tr.t("待确认"), Tr.t("当前状态"), false));
        } else if (bgCount > 0) {
            out.add(new MetricSpec(Tr.f("{0} 个", bgCount), Tr.t("后台任务"), false));
        }
        return out;
    }

    private static String clip(String s, int n) {
        if (s == null) return "";
        s = s.trim();
        return s.length() <= n ? s : s.substring(0, n - 1) + "…";
    }
}
