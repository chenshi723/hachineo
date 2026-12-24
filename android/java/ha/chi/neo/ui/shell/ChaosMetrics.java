package ha.chi.neo.ui.shell;

import android.os.Build;
import android.view.FrameMetrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 正式包内置的本地手动混沌压测全指标采样桶、红/黄/绿灯量化判级器与「AI 手术刀工单」生成器：
 * - 完整记录 FrameMetrics 10 阶段纳秒耗时（unknown/input/anim/meas/draw/sync/issue/swap/gpu/total）；
 * - 记录 144Hz (>6.94ms) / 120Hz (>8.33ms) / 60Hz (>16.67ms) / 冻帧 (>150ms, >700ms)；
 * - 按《全链路地狱级混沌压测方案》第 2 节与第 3 节严格输出自动判级与一键复制 Markdown 工单。
 */
final class ChaosMetrics {
    static final String GRADE_GREEN = "GREEN";
    static final String GRADE_YELLOW = "YELLOW";
    static final String GRADE_RED = "RED";

    private ChaosMetrics() {}

    static final class Bucket {
        final String id;
        final String label;
        final List<Double> totals = new ArrayList<>(240);
        double peakUnknown, peakInput, peakAnim, peakMeasure, peakDraw, peakSync, peakIssue, peakSwap, peakGpu;
        double peakWorkMs;
        int over6ms, over8ms, over16ms, over150ms, over700ms;
        int viewsBefore, viewsAfter;
        double pssBeforeMb, pssPeakMb, pssAfterMb, heapBeforeMb, heapAfterMb;
        int fallbacks, corruptChars, ghostCount, parcelBytes;
        long lastVsyncNs = -1L;
        boolean checkLeak;
        boolean checkIdle;
        boolean checkParcel;
        String grade = GRADE_GREEN;
        final List<String> redReasons = new ArrayList<>();
        final List<String> yellowReasons = new ArrayList<>();
        List<String> topHotspots = List.of();
        List<String> poisons = List.of();

        Bucket(String id, String label) {
            this.id = id;
            this.label = label;
        }

        void recordFrame(FrameMetrics fm) {
            if (Build.VERSION.SDK_INT >= 26) {
                long vsync = fm.getMetric(FrameMetrics.VSYNC_TIMESTAMP);
                if (vsync > 0L && vsync == lastVsyncNs) return;
                lastVsyncNs = vsync;
            }
            double tot = fm.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000.0;
            if (tot <= 0.0 || tot > 10_000.0) return;
            totals.add(tot);
            if (tot > 6.94) over6ms++;
            if (tot > 8.33) over8ms++;
            if (tot > 16.67) over16ms++;
            if (tot > 150.0) over150ms++;
            if (tot > 700.0) over700ms++;
            peakUnknown = Math.max(peakUnknown, fm.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION) / 1_000_000.0);
            peakInput = Math.max(peakInput, fm.getMetric(FrameMetrics.INPUT_HANDLING_DURATION) / 1_000_000.0);
            peakAnim = Math.max(peakAnim, fm.getMetric(FrameMetrics.ANIMATION_DURATION) / 1_000_000.0);
            peakMeasure = Math.max(peakMeasure, fm.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION) / 1_000_000.0);
            peakDraw = Math.max(peakDraw, fm.getMetric(FrameMetrics.DRAW_DURATION) / 1_000_000.0);
            peakSync = Math.max(peakSync, fm.getMetric(FrameMetrics.SYNC_DURATION) / 1_000_000.0);
            peakIssue = Math.max(peakIssue, fm.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION) / 1_000_000.0);
            peakSwap = Math.max(peakSwap, fm.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION) / 1_000_000.0);
            if (Build.VERSION.SDK_INT >= 31) {
                long gpuNs = fm.getMetric(FrameMetrics.GPU_DURATION);
                if (gpuNs > 0L) peakGpu = Math.max(peakGpu, gpuNs / 1_000_000.0);
            }
        }

        void recordWorkMs(double ms) {
            if (ms > peakWorkMs) peakWorkMs = ms;
        }

        double p50() { return pct(0.50); }
        double p95() { return pct(0.95); }
        double p99() { return pct(0.99); }
        double max() { return totals.isEmpty() ? 0.0 : Collections.max(totals); }

        double jankPct(float refreshHz) {
            if (totals.isEmpty()) return 0.0;
            int jank = refreshHz >= 100f ? over8ms : over16ms;
            return (jank * 100.0) / totals.size();
        }

        double pssLeakMb() { return Math.max(0.0, pssAfterMb - pssBeforeMb); }

        void evaluate(float refreshHz, String circuitTrip) {
            redReasons.clear();
            yellowReasons.clear();
            boolean hiHz = refreshHz >= 100f;
            double p95 = p95();
            double jank = jankPct(refreshHz);

            if (circuitTrip != null && !circuitTrip.isEmpty()) {
                redReasons.add("触发防连坐熔断：" + circuitTrip);
            }
            if (checkIdle) {
                if (totals.size() > 2) redReasons.add("静置窗口仍发生 " + totals.size() + " 帧绘制（原因见请求记录，非冗余判定）");
                else if (totals.size() > 0) yellowReasons.add("静置窗口出现 " + totals.size() + " 帧残余刷新");
            } else if (!totals.isEmpty()) {
                double greenLimit = hiHz ? 8.33 : 16.67;
                double redLimit = hiHz ? 16.67 : 28.0;
                if (p95 >= redLimit) {
                    redReasons.add(String.format(Locale.ROOT, "P95 帧耗时 %.2fms 突破红线（标准 <%.2fms）", p95, greenLimit));
                } else if (p95 >= greenLimit) {
                    yellowReasons.add(String.format(Locale.ROOT, "P95 帧耗时 %.2fms 需削峰（绿灯 <%.2fms）", p95, greenLimit));
                }
                if (totals.size() >= 20) {
                    if (jank > 10.0) {
                        redReasons.add(String.format(Locale.ROOT, "劣化掉帧占比 %.1f%% > 10%%", jank));
                    } else if (jank >= 4.5) {
                        yellowReasons.add(String.format(Locale.ROOT, "劣化掉帧占比 %.1f%%（4.5%%~10%%）", jank));
                    }
                }
                if (over700ms > 0) redReasons.add("出现 " + over700ms + " 次 >700ms 严重冻帧");
                if (over150ms > 6) redReasons.add("出现 " + over150ms + " 次 >150ms 卡顿冻帧");
                else if (over150ms > 2) yellowReasons.add("出现 " + over150ms + " 次 >150ms 冻帧（绿灯 <=2）");
            }
            if (checkLeak) {
                double leak = pssLeakMb();
                if (leak > 60.0) redReasons.add(String.format(Locale.ROOT, "GC 后 PSS 净增 +%.1fMB > 60MB", leak));
                else if (leak >= 20.0) yellowReasons.add(String.format(Locale.ROOT, "GC 后 PSS 净增 +%.1fMB（20~60MB）", leak));
            }
            if (checkParcel && parcelBytes > 0) {
                double kb = parcelBytes / 1024.0;
                if (kb > 350.0) redReasons.add(String.format(Locale.ROOT, "onSaveInstanceState Parcel %.1fKB > 350KB 爆仓红线", kb));
                else if (kb >= 128.0) yellowReasons.add(String.format(Locale.ROOT, "onSaveInstanceState Parcel %.1fKB（128~350KB）", kb));
            }
            if (fallbacks > 0) redReasons.add("触发防爆舱降级 " + fallbacks + " 处");
            if (corruptChars > 0) redReasons.add("捕获 UTF-8 乱码符 \\uFFFD 共 " + corruptChars + " 处");
            if (ghostCount > 0) redReasons.add("检测到幽灵串台 / 重复 / 丢消息 " + ghostCount + " 次");

            if (!redReasons.isEmpty()) grade = GRADE_RED;
            else if (!yellowReasons.isEmpty()) grade = GRADE_YELLOW;
            else grade = GRADE_GREEN;
        }

        Map<String, Object> toMap(float refreshHz) {
            List<Double> sorted = new ArrayList<>(totals);
            Collections.sort(sorted);
            int n = sorted.size();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", label);
            m.put("grade", grade);
            m.put("frames", n);
            m.put("p50Ms", r2(pctSorted(sorted, 0.50)));
            m.put("p90Ms", r2(pctSorted(sorted, 0.90)));
            m.put("p95Ms", r2(pctSorted(sorted, 0.95)));
            m.put("p99Ms", r2(pctSorted(sorted, 0.99)));
            m.put("maxMs", r2(n == 0 ? 0.0 : sorted.get(n - 1)));
            m.put("jankPct", r2(jankPct(refreshHz)));
            m.put("over6ms", over6ms);
            m.put("over8ms", over8ms);
            m.put("over16ms", over16ms);
            m.put("over150ms", over150ms);
            m.put("over700ms", over700ms);
            m.put("peakUnknownMs", r2(peakUnknown));
            m.put("peakInputMs", r2(peakInput));
            m.put("peakAnimMs", r2(peakAnim));
            m.put("peakMeasureMs", r2(peakMeasure));
            m.put("peakDrawMs", r2(peakDraw));
            m.put("peakSyncMs", r2(peakSync));
            m.put("peakIssueMs", r2(peakIssue));
            m.put("peakSwapMs", r2(peakSwap));
            m.put("peakGpuMs", r2(peakGpu));
            m.put("peakWorkMs", r2(peakWorkMs));
            m.put("viewsBefore", viewsBefore);
            m.put("viewsAfter", viewsAfter);
            m.put("pssBeforeMb", r2(pssBeforeMb));
            m.put("pssPeakMb", r2(pssPeakMb));
            m.put("pssAfterMb", r2(pssAfterMb));
            m.put("heapAfterMb", r2(heapAfterMb));
            m.put("fallbacks", fallbacks);
            m.put("corruptChars", corruptChars);
            m.put("ghostCount", ghostCount);
            m.put("parcelBytes", parcelBytes);
            m.put("hotspots", topHotspots);
            m.put("redReasons", redReasons);
            m.put("yellowReasons", yellowReasons);
            return m;
        }

        private double pct(double p) {
            if (totals.isEmpty()) return 0.0;
            List<Double> s = new ArrayList<>(totals);
            Collections.sort(s);
            return pctSorted(s, p);
        }

        private static double pctSorted(List<Double> s, double p) {
            if (s.isEmpty()) return 0.0;
            return s.get(Math.min(s.size() - 1, (int) Math.floor(s.size() * p)));
        }

        private static double r2(double v) { return Math.round(v * 100.0) / 100.0; }
    }

    static String gradeIcon(String g) {
        if (GRADE_RED.equals(g)) return "🔴";
        if (GRADE_YELLOW.equals(g)) return "🟡";
        return "🟢";
    }

    static String formatBucketSummary(Bucket b, float refreshHz) {
        StringBuilder line = new StringBuilder();
        line.append(gradeIcon(b.grade)).append(' ').append(b.label)
            .append(" [").append(b.id).append("]\n");
        line.append(String.format(Locale.ROOT,
            "frames=%d  p50=%.2fms  p95=%.2fms  max=%.2fms  jank=%.1f%% (>150ms:%d)\n",
            b.totals.size(), b.p50(), b.p95(), b.max(), b.jankPct(refreshHz), b.over150ms));
        line.append(String.format(Locale.ROOT,
            "anim=%.1f meas=%.1f draw=%.1f issue=%.1f gpu=%.1f work=%.1f | V:%d->%d PSS:%.0f->%.0fMB",
            b.peakAnim, b.peakMeasure, b.peakDraw, b.peakIssue, b.peakGpu, b.peakWorkMs,
            b.viewsBefore, b.viewsAfter, b.pssBeforeMb, b.pssAfterMb));
        if (b.checkParcel && b.parcelBytes >= 0) {
            line.append(String.format(Locale.ROOT, " Parcel:%.1fKB", b.parcelBytes / 1024.0));
        }
        if (b.fallbacks > 0 || b.corruptChars > 0 || b.ghostCount > 0) {
            line.append(" | fb=").append(b.fallbacks).append(" utf8Bad=").append(b.corruptChars).append(" ghost=").append(b.ghostCount);
        }
        if (!b.topHotspots.isEmpty()) line.append("\nTop1: ").append(b.topHotspots.get(0));
        for (String r : b.redReasons) line.append("\n  🔴 ").append(r);
        for (String y : b.yellowReasons) line.append("\n  🟡 ").append(y);
        return line.toString();
    }

    /** 严格按《全链路地狱级混沌压测方案》第 3 节生成一键复制「AI 手术刀修复工单」。 */
    static String formatAiTicket(
        String presetName, long seed, boolean debuggable, float refreshHz,
        double basePssMb, double peakPssMb, double endPssMb, float peakTempC,
        String circuitTrip, List<Bucket> buckets, List<String> poisons
    ) {
        List<Bucket> reds = new ArrayList<>();
        List<Bucket> yellows = new ArrayList<>();
        for (Bucket b : buckets) {
            if (GRADE_RED.equals(b.grade)) reds.add(b);
            else if (GRADE_YELLOW.equals(b.grade)) yellows.add(b);
        }
        StringBuilder sb = new StringBuilder(2048);
        sb.append("### 🚨 HachiNeo 地狱压测故障诊断工单\n");
        if (debuggable) {
            sb.append("> ⚠️ **警告**：当前运行于 Debuggable 包，帧耗时存在调试开销失真，请以非 Debuggable Release/Profileable 包为最终基准。\n");
        }
        sb.append("- **压测档位 & 随机种子**：").append(presetName).append(" | Seed: `").append(seed).append("`\n");
        sb.append(String.format(Locale.ROOT,
            "- **构建类型与设备环境**：%s | Android %s (SDK %d) | 刷新率 %.0fHz | 峰值电池温度 %.1f°C\n",
            debuggable ? "Debuggable" : "Release/Profileable",
            Build.VERSION.RELEASE, Build.VERSION.SDK_INT, refreshHz, peakTempC));
        if (circuitTrip != null && !circuitTrip.isEmpty()) {
            sb.append("- **熔断触发**：🔴 ").append(circuitTrip).append('\n');
        }

        sb.append("- **红/黄灯越界指标汇总**：\n");
        int idx = 1;
        for (Bucket b : reds) {
            for (String r : b.redReasons) {
                sb.append("  ").append(idx++).append(". 🔴 `").append(b.id).append("` (").append(b.label)
                  .append(")：").append(r).append(String.format(Locale.ROOT,
                      " [p95=%.2fms max=%.2fms anim=%.2f meas=%.2f draw=%.2f issue=%.2f gpu=%.2f views=%d->%d]\n",
                      b.p95(), b.max(), b.peakAnim, b.peakMeasure, b.peakDraw, b.peakIssue, b.peakGpu,
                      b.viewsBefore, b.viewsAfter));
            }
        }
        for (Bucket b : yellows) {
            for (String y : b.yellowReasons) {
                sb.append("  ").append(idx++).append(". 🟡 `").append(b.id).append("` (").append(b.label)
                  .append(")：").append(y).append('\n');
            }
        }
        if (idx == 1) sb.append("  1. 🟢 全部 ").append(buckets.size()).append(" 关均达绿灯标准，无红/黄灯越界！\n");

        Bucket worst = pickWorstBucket(buckets);
        sb.append("- **主线程高频卡顿火焰采样 Top 3（最慢关卡 `")
          .append(worst != null ? worst.id : "-").append("`）**：\n");
        if (worst != null && !worst.topHotspots.isEmpty()) {
            for (int i = 0; i < worst.topHotspots.size(); i++) {
                sb.append("  ").append(i + 1).append(". `").append(worst.topHotspots.get(i)).append("`\n");
            }
        } else {
            sb.append("  1. （未捕获到主线程持续阻塞热点，耗时主要在 RenderThread/GPU 或瞬时完成）\n");
        }

        double netPss = endPssMb - basePssMb;
        String leakTag = netPss > 60 ? "🔴" : (netPss >= 20 ? "🟡" : "🟢");
        sb.append("- **内存快照对比**：\n");
        sb.append(String.format(Locale.ROOT,
            "  - App PSS：`%.1f MB (基线)` -> `%.1f MB (峰值)` -> `%.1f MB (GC 后，净变 %+.1f MB %s)`\n",
            basePssMb, peakPssMb, endPssMb, netPss, leakTag));

        sb.append("- **黑匣子最后 5 条异常 / 毒丸现场记录**：\n");
        if (poisons == null || poisons.isEmpty()) {
            sb.append("  - 无异常 / 毒丸崩溃记录\n");
        } else {
            int start = Math.max(0, poisons.size() - 5);
            for (int i = start; i < poisons.size(); i++) {
                sb.append("  - ").append(poisons.get(i)).append('\n');
            }
        }

        sb.append("\n---\n**给 Agent 的修复约束指令**：\n");
        sb.append("请仅针对上方排名第 1 的红灯瓶颈给出**最小侵入式修复方案**（严禁顺手重构无关业务逻辑）。");
        sb.append("修改完成后，请指导我使用相同 Seed `").append(seed).append("` 重跑本关卡做前后数字对比；若指标未显著下降则立即回滚本轮改动。\n");
        return sb.toString();
    }

    private static Bucket pickWorstBucket(List<Bucket> buckets) {
        Bucket best = null;
        for (Bucket b : buckets) {
            if (b.topHotspots.isEmpty()) continue;
            if (best == null || b.max() > best.max()) best = b;
        }
        return best;
    }
}
