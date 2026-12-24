package ha.chi.neo.ui.model;

/**
 * 纯 JVM 流式播放速率控制器（零 Android 依赖），思路同音视频抖动缓冲（jitter buffer）：
 * - 到达速率：连续时间泄漏积分器 R = S / W（tau=2.5s），与分包方式无关，不会因 30ms 内连到两包而估出上千 cps；
 * - 自适应缓冲深度：跟踪上游真实突发间隔（快升慢降），按间隔决定蓄水池深度 H（0.65s~1.9s），
 *   让一包放完时下一包刚好到，而不是放完卡住、再一口气冲完；
 * - 缓冲偏低时按水位柔性降速（不是撞到 0），缓冲偏高时缓慢追赶；连续时间惯性阻尼，60~144Hz 轨迹一致；
 * - 状态跨整轮保留（一轮内排空不清零），只在轮次结束 / 强制落定时 reset。
 */
public final class StreamRevealPacer {
    public static final double TARGET_BUFFER_SEC = 0.65;
    public static final double EXCESS_TAU_SEC = 0.75;
    public static final double HIGH_EXCESS_KNEE = 500.0;
    public static final double HIGH_EXCESS_TAU_SEC = 0.28;
    public static final double MIN_CRUISE_CPS = 42.0;
    public static final double SINGLE_BURST_FLOOR_CPS = 46.0;
    public static final double MIN_TRICKLE_CPS = 14.0;
    public static final double MAX_LIVE_CPS = 1800.0;
    public static final double ENDING_TAU_SHORT_SEC = 0.40;
    public static final double ENDING_TAU_LONG_SEC = 0.055;
    public static final double ENDING_MIN_CPS = 190.0;
    public static final double RATE_TAU_SEC = 2.5;
    public static final double MAX_BUFFER_SEC = 1.9;
    private static final double SPLIT_GAP_SEC = 0.12;
    private static final double GAP_FORGET_SEC = 6.0;
    private static final double ACCEL_TAU_MS = 260.0;
    private static final double DECEL_TAU_MS = 300.0;
    private static final double END_ACCEL_TAU_MS = 140.0;
    private static final double END_ACCEL_LONG_TAU_MS = 40.0;
    private static final double END_DECEL_TAU_MS = 260.0;

    private double currentCps;
    private boolean hasArrival;
    private double rateS, rateW;
    private double sinceArrivalSec;
    private double gapEstSec;
    private int burstGaps;

    public void reset() {
        currentCps = 0.0;
        hasArrival = false;
        rateS = 0.0;
        rateW = 0.0;
        sinceArrivalSec = 0.0;
        gapEstSec = 0.0;
        burstGaps = 0;
    }

    public boolean hasArrival() { return hasArrival; }
    public double currentCps() { return currentCps; }
    public double estimatedArrivalCps() { return hasArrival ? clamp(rateS / Math.max(0.25, rateW), 20.0, MAX_LIVE_CPS) : 0.0; }

    /** 当前目标缓冲深度（秒）：尚未观察到真实突发间隔前沿用 650ms，之后按间隔自适应。 */
    public double bufferSec() {
        if (burstGaps == 0) return TARGET_BUFFER_SEC;
        return clamp(0.20 + 0.95 * gapEstSec, TARGET_BUFFER_SEC, MAX_BUFFER_SEC);
    }

    /** 补偿缓冲排空后等待下一包的真实空闲耗时（首包到达前的思考等待期自动忽略）。 */
    public void onIdleElapsed(double idleMs) {
        if (!hasArrival || !Double.isFinite(idleMs) || idleMs <= 0.0) return;
        advanceTime(Math.min(10_000.0, idleMs) / 1000.0);
    }

    /** 记录新到达的可步进字符数与当前全轮排队余量，更新上游流速与突发间隔估计。 */
    public void onArrival(int addedChars, int totalQueued) {
        if (addedChars <= 0 || totalQueued <= 0) return;
        int added = Math.min(addedChars, StreamRevealPlan.MAX_SMOOTH_BACKLOG);
        if (!hasArrival) {
            int boundedTotal = Math.min(totalQueued, StreamRevealPlan.MAX_SMOOTH_BACKLOG);
            double initRate = clamp(boundedTotal / TARGET_BUFFER_SEC, 55.0, 320.0);
            hasArrival = true;
            rateW = 1.0;
            rateS = initRate;
            if (currentCps < MIN_CRUISE_CPS) currentCps = initRate * 0.85;
        } else {
            double gap = sinceArrivalSec;
            if (gap >= SPLIT_GAP_SEC) {
                burstGaps++;
                double g = Math.min(2.5, gap);
                if (burstGaps == 1 || g > gapEstSec) gapEstSec += (burstGaps == 1 ? 1.0 : 0.6) * (g - gapEstSec);
            }
            if (gap < gapEstSec) gapEstSec += (1.0 - Math.exp(-gap / GAP_FORGET_SEC)) * (gap - gapEstSec);
            rateS += added;
        }
        sinceArrivalSec = 0.0;
    }

    /** 超大积压截断后收敛瞬时速度上界，避免截断前峰值拖尾过冲。 */
    public void onBacklogClamped(int clampedQueued) {
        double cap = Math.max(ENDING_MIN_CPS, Math.max(estimatedArrivalCps() * 1.4, clampedQueued / TARGET_BUFFER_SEC));
        if (currentCps > cap) currentCps = cap;
    }

    /** 推进 dtMs 并返回经惯性阻尼平滑后的本步播放速率（字符/秒）。 */
    public double stepCps(double dtMs, int effectiveQueued, boolean ending) {
        if (effectiveQueued <= 0) return 0.0;
        double dt = Double.isFinite(dtMs) ? clamp(dtMs, 1.0, 100.0) : 16.0;
        advanceTime(dt / 1000.0);
        double rate = hasArrival ? estimatedArrivalCps() : clamp(effectiveQueued / TARGET_BUFFER_SEC, 55.0, 320.0);

        if (ending) {
            double endTau = effectiveQueued > 600 ? ENDING_TAU_LONG_SEC : ENDING_TAU_SHORT_SEC;
            double desired = Math.max(Math.max(ENDING_MIN_CPS, rate * 1.25), effectiveQueued / endTau);
            if (currentCps <= 0.0) {
                currentCps = Math.max(ENDING_MIN_CPS, Math.min(desired, 320.0));
            } else {
                double accel = effectiveQueued > 600 ? END_ACCEL_LONG_TAU_MS : END_ACCEL_TAU_MS;
                currentCps = Math.max(ENDING_MIN_CPS, approach(currentCps, desired, dt, accel, END_DECEL_TAU_MS));
            }
            return currentCps;
        }

        boolean bursty = burstGaps > 0;
        double floor = bursty ? MIN_TRICKLE_CPS : SINGLE_BURST_FLOOR_CPS;
        double cruise = Math.max(bursty ? MIN_TRICKLE_CPS * 2.0 : MIN_CRUISE_CPS, rate);
        double horizon = bufferSec();
        double targetQ = cruise * horizon;
        double desired;
        if (effectiveQueued >= targetQ) {
            double excess = effectiveQueued - targetQ;
            double extra = excess / (bursty ? Math.max(EXCESS_TAU_SEC, horizon) : EXCESS_TAU_SEC);
            if (excess > HIGH_EXCESS_KNEE) extra += (excess - HIGH_EXCESS_KNEE) / HIGH_EXCESS_TAU_SEC;
            desired = cruise + extra;
        } else {
            double ratio = clamp(effectiveQueued / Math.max(1.0, targetQ), 0.0, 1.0);
            desired = floor + (cruise - floor) * Math.pow(ratio, bursty ? 0.6 : 0.85);
        }
        desired = clamp(desired, floor, MAX_LIVE_CPS);
        currentCps = currentCps <= 0.0 ? desired : approach(currentCps, desired, dt, ACCEL_TAU_MS, DECEL_TAU_MS);
        currentCps = clamp(currentCps, floor, MAX_LIVE_CPS);
        return currentCps;
    }

    private void advanceTime(double dtSec) {
        if (!hasArrival || dtSec <= 0.0) return;
        double d = Math.exp(-dtSec / RATE_TAU_SEC);
        rateS *= d;
        rateW = rateW * d + RATE_TAU_SEC * (1.0 - d);
        sinceArrivalSec += dtSec;
    }

    private static double approach(double cur, double target, double dtMs, double accelTau, double decelTau) {
        double tau = target >= cur ? accelTau : decelTau;
        return cur + (1.0 - Math.exp(-dtMs / tau)) * (target - cur);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
