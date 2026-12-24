package ha.chi.neo.ui.model;

/**
 * 终端隐藏态 WebView 延迟卸载与内存压力即时回收控制器（纯 JVM、零 Android 依赖）：
 * - 隐藏终端（releaseNow=false）后保留约 45 秒热缓存，超时且仍隐藏、代次一致时仅卸载本地 WebView 画布；
 * - 超时前重新打开终端则递增代次并取消延迟释放任务，保持秒开体验；
 * - 系统内存吃紧（onTrimMemory）且当前隐藏时立即释放画布，当前可见时绝不强拆；
 * - 整个释放链路绝不终止或干扰网关后台 PTY 进程，重开时可重新挂载并无缝恢复会话。
 */
public final class TerminalCanvasLifecycle {
    public static final long HIDDEN_RELEASE_DELAY_MS = 45_000L;

    public record ShowPlan(boolean newlyVisible, boolean cancelPendingRelease, boolean needMount) {}

    public record HidePlan(
        boolean changed,
        boolean cancelPendingRelease,
        boolean unmountNow,
        boolean scheduleDelayedRelease,
        long releaseGeneration
    ) {
        public static final HidePlan NOOP = new HidePlan(false, false, false, false, 0L);
    }

    public record ReleasePlan(boolean unmountNow, boolean cancelPendingRelease) {
        public static final ReleasePlan NOOP = new ReleasePlan(false, false);
    }

    private boolean visible;
    private boolean destroyed;
    private boolean canvasMounted;
    private boolean disposedOnHide;
    private long visibilityGeneration;
    private long scheduledReleaseGeneration;

    public boolean isVisible() { return visible; }
    public boolean isDestroyed() { return destroyed; }
    public boolean isCanvasMounted() { return canvasMounted; }
    public boolean isDisposedOnHide() { return disposedOnHide; }
    public long visibilityGeneration() { return visibilityGeneration; }
    public long scheduledReleaseGeneration() { return scheduledReleaseGeneration; }
    public boolean hasPendingRelease() { return scheduledReleaseGeneration != 0L; }

    public void onCanvasMounted() {
        if (!destroyed) canvasMounted = true;
    }

    public void onCanvasUnmounted() {
        canvasMounted = false;
        if (!visible) scheduledReleaseGeneration = 0L;
    }

    /** 读取并清空 disposedOnHide 标记（供终端重连 reconcile 区分热切换与画布重建）。 */
    public boolean consumeDisposedOnHide() {
        boolean prev = disposedOnHide;
        disposedOnHide = false;
        return prev;
    }

    /** 窗口不可见时推进代次，防止在途旧列表响应回写污染。 */
    public void onWindowHiddenWhileVisible() {
        if (!destroyed && visible) visibilityGeneration++;
    }

    /** 打开或重新显示终端：递增代次并取消待执行的延迟释放。 */
    public ShowPlan onShow() {
        if (destroyed) return new ShowPlan(false, false, false);
        if (visible) return new ShowPlan(false, false, !canvasMounted);
        visible = true;
        visibilityGeneration++;
        boolean cancelPending = scheduledReleaseGeneration != 0L;
        scheduledReleaseGeneration = 0L;
        return new ShowPlan(true, cancelPending, !canvasMounted);
    }

    /**
     * 隐藏终端：
     * - 已隐藏时幂等返回 NOOP；
     * - releaseNow=true 时立即卸载画布；
     * - releaseNow=false 且画布已挂载时保留热缓存，返回带当前代次的延迟释放计划。
     */
    public HidePlan onHide(boolean releaseNow) {
        if (destroyed || !visible) return HidePlan.NOOP;
        visible = false;
        visibilityGeneration++;
        boolean cancelOld = scheduledReleaseGeneration != 0L;
        scheduledReleaseGeneration = 0L;
        if (releaseNow) {
            disposedOnHide = true;
            boolean doUnmount = canvasMounted;
            canvasMounted = false;
            return new HidePlan(true, cancelOld, doUnmount, false, 0L);
        }
        disposedOnHide = false;
        if (canvasMounted) {
            scheduledReleaseGeneration = visibilityGeneration;
            return new HidePlan(true, cancelOld, false, true, visibilityGeneration);
        }
        return new HidePlan(true, cancelOld, false, false, 0L);
    }

    /** 延迟释放定时器到期：仅在未销毁、仍隐藏、画布仍在且代次精确匹配时卸载画布。 */
    public ReleasePlan onDelayedReleaseTimeout(long expectedGeneration) {
        if (destroyed || visible || !canvasMounted) return ReleasePlan.NOOP;
        if (expectedGeneration <= 0L
            || expectedGeneration != visibilityGeneration
            || expectedGeneration != scheduledReleaseGeneration) {
            return ReleasePlan.NOOP;
        }
        scheduledReleaseGeneration = 0L;
        disposedOnHide = true;
        canvasMounted = false;
        return new ReleasePlan(true, false);
    }

    /** 幂等卸载隐藏态画布（当前可见或已卸载时安全空转，绝不强拆可见终端）。 */
    public ReleasePlan releaseHiddenCanvas() {
        if (destroyed || visible) return ReleasePlan.NOOP;
        boolean cancelPending = scheduledReleaseGeneration != 0L;
        scheduledReleaseGeneration = 0L;
        if (!canvasMounted) {
            return cancelPending ? new ReleasePlan(false, true) : ReleasePlan.NOOP;
        }
        disposedOnHide = true;
        canvasMounted = false;
        return new ReleasePlan(true, cancelPending);
    }

    /** 响应系统内存吃紧：仅在高压且隐藏态立即回收画布，可见态绝不强拆。 */
    public ReleasePlan onTrimMemory(boolean highPressure) {
        if (!highPressure) return ReleasePlan.NOOP;
        return releaseHiddenCanvas();
    }

    /** 宿主销毁：停止全部延迟回调并卸载残留画布，后续事件一律拒收。 */
    public ReleasePlan onDestroy() {
        destroyed = true;
        visible = false;
        visibilityGeneration++;
        boolean cancelPending = scheduledReleaseGeneration != 0L;
        scheduledReleaseGeneration = 0L;
        boolean doUnmount = canvasMounted;
        canvasMounted = false;
        return new ReleasePlan(doUnmount, cancelPending);
    }
}
