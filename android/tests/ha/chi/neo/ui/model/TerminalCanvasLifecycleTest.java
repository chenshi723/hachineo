package ha.chi.neo.ui.model;

/**
 * 纯 JVM 回归测试：覆盖 TerminalCanvasLifecycle 隐藏态延迟卸载、热重开取消、快速开关代次防误拆、
 * 隐藏/可见态 onTrimMemory、幂等 releaseHiddenCanvas 与销毁后不泄漏语义。
 */
public final class TerminalCanvasLifecycleTest {
    private static int checks;

    public static void main(String[] args) {
        testDelayConstantWithinGraceWindow();
        testHideThenTimeoutReleasesAndReopenRemounts();
        testReopenBeforeTimeoutCancelsPendingRelease();
        testRapidTogglePreventsStaleGenerationRelease();
        testHiddenTrimMemoryReleasesImmediately();
        testVisibleTrimMemoryNeverUnmounts();
        testHideReleaseNowAndIdempotentDoubleHide();
        testDestroyStopsPendingAndRejectsLaterEvents();
        System.out.println("PASS TerminalCanvasLifecycleTest (" + checks + " assertions)");
    }

    private static void testDelayConstantWithinGraceWindow() {
        long ms = TerminalCanvasLifecycle.HIDDEN_RELEASE_DELAY_MS;
        check(ms >= 30_000L && ms <= 60_000L, "延迟卸载时长应落在 30-60 秒区间: " + ms);
        checkEq(45_000L, ms, "默认延迟卸载应为 45 秒");
    }

    private static void testHideThenTimeoutReleasesAndReopenRemounts() {
        TerminalCanvasLifecycle lc = new TerminalCanvasLifecycle();
        check(!lc.isVisible() && !lc.isCanvasMounted() && !lc.hasPendingRelease(), "初始态未可见、未挂载、无挂起任务");

        TerminalCanvasLifecycle.ShowPlan show1 = lc.onShow();
        check(show1.newlyVisible() && !show1.cancelPendingRelease() && show1.needMount(), "首次打开需要挂载画布");
        lc.onCanvasMounted();
        check(lc.isVisible() && lc.isCanvasMounted(), "挂载后处于可见且已挂载态");

        TerminalCanvasLifecycle.HidePlan hide1 = lc.onHide(false);
        check(hide1.changed() && !hide1.unmountNow() && hide1.scheduleDelayedRelease(), "普通隐藏应保留热缓存并安排延迟释放");
        checkEq(lc.visibilityGeneration(), hide1.releaseGeneration(), "释放代次应等于当前隐藏代次");
        check(lc.isCanvasMounted() && lc.hasPendingRelease() && !lc.isDisposedOnHide(), "超时前画布保持挂载");

        // 延迟超时命中同代次：卸载隐藏 WebView 画布（不干扰网关 PTY）
        TerminalCanvasLifecycle.ReleasePlan timeout = lc.onDelayedReleaseTimeout(hide1.releaseGeneration());
        check(timeout.unmountNow() && !timeout.cancelPendingRelease(), "代次一致且仍隐藏时应卸载画布");
        check(!lc.isCanvasMounted() && !lc.hasPendingRelease() && lc.isDisposedOnHide(), "超时卸载后画布清空并标记 disposedOnHide");

        // 幂等重复触发与 releaseHiddenCanvas 均应安全空转
        TerminalCanvasLifecycle.ReleasePlan dupTimeout = lc.onDelayedReleaseTimeout(hide1.releaseGeneration());
        check(!dupTimeout.unmountNow() && !dupTimeout.cancelPendingRelease(), "重复超时应空转");
        TerminalCanvasLifecycle.ReleasePlan dupRelease = lc.releaseHiddenCanvas();
        check(!dupRelease.unmountNow() && !dupRelease.cancelPendingRelease(), "已卸载态调用 releaseHiddenCanvas 应空转");

        // 重新打开终端：要求重新挂载画布，且可读取一次 disposedOnHide 以走网关重建重连
        TerminalCanvasLifecycle.ShowPlan show2 = lc.onShow();
        check(show2.newlyVisible() && !show2.cancelPendingRelease() && show2.needMount(), "超时卸载后重开需重新挂载画布");
        check(lc.consumeDisposedOnHide(), "consumeDisposedOnHide 首次应返回 true");
        check(!lc.consumeDisposedOnHide(), "consumeDisposedOnHide 消费后应复位为 false");
    }

    private static void testReopenBeforeTimeoutCancelsPendingRelease() {
        TerminalCanvasLifecycle lc = new TerminalCanvasLifecycle();
        lc.onShow();
        lc.onCanvasMounted();

        TerminalCanvasLifecycle.HidePlan hide = lc.onHide(false);
        long oldGen = hide.releaseGeneration();
        check(hide.scheduleDelayedRelease() && oldGen > 0L, "隐藏后记录待释放代次");

        // 超时前重新打开：递增代次、取消待执行释放任务、复用热画布秒开
        TerminalCanvasLifecycle.ShowPlan reopen = lc.onShow();
        check(reopen.newlyVisible() && reopen.cancelPendingRelease() && !reopen.needMount(), "超时前重开应取消延迟释放并复用画布");
        check(lc.visibilityGeneration() > oldGen, "重开应递增代次");
        check(lc.isCanvasMounted() && !lc.hasPendingRelease() && !lc.isDisposedOnHide(), "重开后热画布仍在且无挂起释放");

        // 即使旧定时器因竞态仍回调，也不得卸载可见画布
        TerminalCanvasLifecycle.ReleasePlan stale = lc.onDelayedReleaseTimeout(oldGen);
        check(!stale.unmountNow() && !stale.cancelPendingRelease(), "旧定时器竞态回流必须忽略");
        check(lc.isVisible() && lc.isCanvasMounted(), "可见画布必须完好无损");
    }

    private static void testRapidTogglePreventsStaleGenerationRelease() {
        TerminalCanvasLifecycle lc = new TerminalCanvasLifecycle();
        lc.onShow();
        lc.onCanvasMounted();

        // 第 1 次隐藏 -> 旧代次 g1
        long g1 = lc.onHide(false).releaseGeneration();
        // 快速重开
        TerminalCanvasLifecycle.ShowPlan reopen = lc.onShow();
        check(reopen.cancelPendingRelease() && !reopen.needMount(), "快速重开取消 g1 释放");
        // 再次快速隐藏 -> 新代次 g2
        TerminalCanvasLifecycle.HidePlan hide2 = lc.onHide(false);
        long g2 = hide2.releaseGeneration();
        check(hide2.scheduleDelayedRelease() && g2 > g1, "第二次隐藏产生更新代次 g2");

        // 模拟旧代次 g1 的延迟回调在“当前恰好又处于隐藏态”时误触发：绝不能提前拆掉 g2 的热缓存
        TerminalCanvasLifecycle.ReleasePlan stale = lc.onDelayedReleaseTimeout(g1);
        check(!stale.unmountNow(), "旧代次 g1 绝不能误卸载新隐藏窗口 g2 的画布");
        check(lc.isCanvasMounted() && lc.hasPendingRelease(), "g2 的热缓存与挂起任务必须保留");
        checkEq(g2, lc.scheduledReleaseGeneration(), "挂起代次仍为 g2");

        // 非法代次 0 或未来代次同样不得误触发
        check(!lc.onDelayedReleaseTimeout(0L).unmountNow(), "0 代次忽略");
        check(!lc.onDelayedReleaseTimeout(g2 + 1L).unmountNow(), "未来代次忽略");
        check(lc.isCanvasMounted(), "误代次后画布仍在");

        // 只有最新代次 g2 到期才卸载
        TerminalCanvasLifecycle.ReleasePlan exact = lc.onDelayedReleaseTimeout(g2);
        check(exact.unmountNow(), "最新代次 g2 到期应卸载画布");
        check(!lc.isCanvasMounted() && !lc.hasPendingRelease(), "g2 到期后画布已卸载");
    }

    private static void testHiddenTrimMemoryReleasesImmediately() {
        TerminalCanvasLifecycle lc = new TerminalCanvasLifecycle();
        lc.onShow();
        lc.onCanvasMounted();
        long hideGen = lc.onHide(false).releaseGeneration();

        // 非高压档（如仅切换 UI_HIDDEN）不主动回收
        TerminalCanvasLifecycle.ReleasePlan low = lc.onTrimMemory(false);
        check(!low.unmountNow() && !low.cancelPendingRelease(), "非高压内存回调不应卸载");
        check(lc.isCanvasMounted() && lc.hasPendingRelease(), "非高压回调后热缓存与延迟任务仍在");

        // 高压内存吃紧 + 终端当前隐藏：立即释放画布并取消原延迟任务
        TerminalCanvasLifecycle.ReleasePlan high = lc.onTrimMemory(true);
        check(high.unmountNow() && high.cancelPendingRelease(), "隐藏态高压 onTrimMemory 应立即卸载并取消延迟定时器");
        check(!lc.isCanvasMounted() && !lc.hasPendingRelease() && lc.isDisposedOnHide(), "释放后状态一致");

        // 再次高压或旧定时器回流均为幂等空转
        check(!lc.onTrimMemory(true).unmountNow(), "二次高压内存回收幂等空转");
        check(!lc.onDelayedReleaseTimeout(hideGen).unmountNow(), "已回收后旧定时器空转");

        // 重新打开后无缝挂载恢复
        TerminalCanvasLifecycle.ShowPlan show = lc.onShow();
        check(show.newlyVisible() && show.needMount(), "内存回收后重开需重新挂载");
        check(lc.consumeDisposedOnHide(), "重开时感知画布曾被回收以触发会话对齐");
    }

    private static void testVisibleTrimMemoryNeverUnmounts() {
        TerminalCanvasLifecycle lc = new TerminalCanvasLifecycle();
        lc.onShow();
        lc.onCanvasMounted();

        TerminalCanvasLifecycle.ReleasePlan trim = lc.onTrimMemory(true);
        check(!trim.unmountNow() && !trim.cancelPendingRelease(), "可见态高压 onTrimMemory 绝不能强拆画布");
        TerminalCanvasLifecycle.ReleasePlan direct = lc.releaseHiddenCanvas();
        check(!direct.unmountNow() && !direct.cancelPendingRelease(), "可见态调用 releaseHiddenCanvas 必须安全空转");
        check(lc.isVisible() && lc.isCanvasMounted() && !lc.isDisposedOnHide(), "可见终端画布状态完全不受影响");

        long genBeforeWindowHide = lc.visibilityGeneration();
        lc.onWindowHiddenWhileVisible();
        check(lc.visibilityGeneration() == genBeforeWindowHide + 1L, "可见态窗口退后台应推进代次防止旧响应回写");
    }

    private static void testHideReleaseNowAndIdempotentDoubleHide() {
        TerminalCanvasLifecycle lc = new TerminalCanvasLifecycle();
        // 未打开直接 hide -> NOOP
        check(!lc.onHide(false).changed(), "未打开时 hide(false) 应 NOOP");
        check(!lc.onHide(true).changed(), "未打开时 hide(true) 应 NOOP");

        lc.onShow();
        lc.onCanvasMounted();
        // 已打开重复 onShow -> newlyVisible=false, needMount=false
        TerminalCanvasLifecycle.ShowPlan dupShow = lc.onShow();
        check(!dupShow.newlyVisible() && !dupShow.needMount(), "已可见重复 onShow 不应重复挂载");

        // hide(true) 立即释放且不挂定时器
        TerminalCanvasLifecycle.HidePlan immediate = lc.onHide(true);
        check(immediate.changed() && immediate.unmountNow() && !immediate.scheduleDelayedRelease(), "hide(true) 应立即卸载且不安排延迟任务");
        check(!lc.isVisible() && !lc.isCanvasMounted() && lc.isDisposedOnHide(), "立即卸载后状态正确");

        // 已隐藏后再次调用 hide(true) 必须 NOOP（证明延迟回调不能调 hide(true)）
        check(!lc.onHide(true).changed(), "已隐藏态再调 hide(true) 应返回 NOOP");

        // 打开但画布尚未挂载成功就 hide(false)：不安排多余延迟任务
        lc.onShow();
        TerminalCanvasLifecycle.HidePlan unmountedHide = lc.onHide(false);
        check(unmountedHide.changed() && !unmountedHide.unmountNow() && !unmountedHide.scheduleDelayedRelease(),
            "未挂载画布时 hide(false) 不应安排延迟卸载");
    }

    private static void testDestroyStopsPendingAndRejectsLaterEvents() {
        TerminalCanvasLifecycle lc = new TerminalCanvasLifecycle();
        lc.onShow();
        lc.onCanvasMounted();
        long hideGen = lc.onHide(false).releaseGeneration();

        TerminalCanvasLifecycle.ReleasePlan destroyed = lc.onDestroy();
        check(destroyed.unmountNow() && destroyed.cancelPendingRelease(), "销毁时应取消挂起任务并卸载画布");
        check(lc.isDestroyed() && !lc.isVisible() && !lc.isCanvasMounted() && !lc.hasPendingRelease(), "销毁后无残留状态");

        // 销毁后任何生命周期事件都必须安全拒收，杜绝泄漏与误挂载
        lc.onCanvasMounted();
        check(!lc.isCanvasMounted(), "销毁后 onCanvasMounted 不得生效");
        TerminalCanvasLifecycle.ShowPlan showAfter = lc.onShow();
        check(!showAfter.newlyVisible() && !showAfter.needMount(), "销毁后 onShow 拒收");
        check(!lc.onHide(true).changed(), "销毁后 onHide 拒收");
        check(!lc.onDelayedReleaseTimeout(hideGen).unmountNow(), "销毁后延迟回调拒收");
        check(!lc.releaseHiddenCanvas().unmountNow(), "销毁后 releaseHiddenCanvas 拒收");
        check(!lc.onTrimMemory(true).unmountNow(), "销毁后 onTrimMemory 拒收");
    }

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
        }
    }
}
