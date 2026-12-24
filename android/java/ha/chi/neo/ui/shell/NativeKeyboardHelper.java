package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.view.DisplayCutout;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.view.WindowManager;

import androidx.annotation.NonNull;

import ha.chi.neo.ui.theme.UiMotion;

import java.util.List;

/**
 * P2 144Hz 软键盘与全面屏 WindowInsets 协调器：
 * - 统一配置透明状态栏与导航栏（edge-to-edge 无双色接缝）；
 * - API >= 30：运行期动态设 SOFT_INPUT_ADJUST_NOTHING，仅把纯软键盘净顶起高度作为 root paddingBottom，
 *   系统安全区 Insets 通过 InsetsListener 拆分路由到顶栏/抽屉/输入区；
 * - API 26~29：沿用 adjustResize 由 root 吸收全部 Insets，并向 InsetsListener 传零防止重复撑高输入区。
 */
public final class NativeKeyboardHelper {
    public interface InsetsListener {
        void onSystemInsets(int left, int top, int right, int bottom);
    }

    /** API 30+ 软键盘 120/144Hz GPU 平移委托：动画帧仅改 translationY（0 measure/layout），结束一次性落 padding。 */
    public interface ImeAnimationDelegate {
        int computeListLiftPx(int startLift, int endLift);
        void onImeTranslation(float composerTy, float listTy);
    }

    private NativeKeyboardHelper() {}

    /** 纯 JVM 可测软键盘净顶起高度计算（剥离底部系统手势条高度，避免二重抬升）。 */
    public static int computeImeLiftBottom(int sysBottom, int imeBottom) {
        return Math.max(0, imeBottom - Math.max(0, sysBottom));
    }

    /** 纯 JVM 可测列表跟随抬升计算（兼容 8 参旧签名，默认 remainingBelowPx=0）。 */
    public static int computeImeListLiftPx(
        int startLift, int endLift, boolean stickingToBottom, int childCount,
        boolean canScrollUp, int scrollOffsetPx, int lastBottomPx, int rvHeightPx
    ) {
        return computeImeListLiftPx(
            startLift, endLift, stickingToBottom, childCount,
            canScrollUp, scrollOffsetPx, 0, lastBottomPx, rvHeightPx
        );
    }

    /** 纯 JVM 可测列表跟随抬升计算：区分打开/关闭方向，收起时扣除 remainingBelowPx 避免 320dp 贴底容差内倒跳。 */
    public static int computeImeListLiftPx(
        int startLift, int endLift, boolean stickingToBottom, int childCount,
        boolean canScrollUp, int scrollOffsetPx, int remainingBelowPx, int lastBottomPx, int rvHeightPx
    ) {
        int span = Math.abs(endLift - startLift);
        if (span == 0 || !stickingToBottom || childCount <= 0) return 0;
        if (endLift < startLift) {
            if (!canScrollUp) return 0;
            int gapAfterBelow = Math.max(0, span - Math.max(0, remainingBelowPx));
            return Math.min(gapAfterBelow, Math.max(0, scrollOffsetPx));
        }
        if (canScrollUp) return span;
        return Math.max(0, Math.min(span, lastBottomPx - (rvHeightPx - span)));
    }

    /** 折叠屏底部留白场景下，按有效压缩跨度反推等效列表抬升量，避免在 onImeTranslation 二次缩小时失真。 */
    public static int scaleListLiftForProtectedSpace(int startLift, int endLift, int protectedSpace, int effLift) {
        if (effLift <= 0) return 0;
        int effSpan = Math.abs(Math.max(0, endLift - protectedSpace) - Math.max(0, startLift - protectedSpace));
        if (effSpan <= 0) return 0;
        return Math.round(effLift * (Math.abs(endLift - startLift) / (float) effSpan));
    }

    /** 纯 JVM 可测 API 30+ 软键盘 120Hz 平移动画状态机（每帧零堆分配）。 */
    public static final class ImeAnimController {
        public static final long PRE_ANIM_SETTLE_DELAY_MS = 80L;

        public interface Host {
            int getPaddingBottom();
            boolean isLaidOut();
            boolean isMotionEnabled();
            void applyPaddingBottom(int bottom);
            void scheduleSettle(Runnable task, long delayMs);
            void cancelSettle(Runnable task);
            int computeListLiftPx(int startLift, int endLift);
            void onImeTranslation(float composerTy, float listTy);
        }

        private final Host host;
        private final boolean hasDelegate;
        private final Runnable settleTask;

        private boolean imeAnimating, opening, phaseConfigured, targetConfirmed, layoutAppliedInAnim, progressStarted, hasPreAnimTarget;
        private int preAnimTargetLift, basePad, endLift, lastCurLift, interruptedCurLift, lastSysBottom;
        private float listRatio, interruptedListRatio;
        private Object activeAnim;

        public ImeAnimController(Host host) { this(host, true); }

        public ImeAnimController(Host host, boolean hasDelegate) {
            this.host = host;
            this.hasDelegate = hasDelegate;
            this.settleTask = () -> {
                if (!imeAnimating && hasPreAnimTarget) {
                    hasPreAnimTarget = false;
                    applyPad(preAnimTargetLift);
                    if (hasDelegate) host.onImeTranslation(0f, 0f);
                }
            };
        }

        public boolean isImeAnimating() { return imeAnimating; }
        public void cancelPendingSettle() { host.cancelSettle(settleTask); hasPreAnimTarget = false; }

        public void onApplyInsets(int sysBottom, int lift) {
            if (sysBottom >= 0) lastSysBottom = sysBottom;
            if (!imeAnimating) {
                int curPad = host.getPaddingBottom();
                basePad = curPad;
                if (!hasDelegate || lift == curPad || !host.isLaidOut() || !host.isMotionEnabled()) {
                    host.cancelSettle(settleTask);
                    hasPreAnimTarget = false;
                    applyPad(lift);
                    if (hasDelegate) host.onImeTranslation(0f, 0f);
                    return;
                }
                preAnimTargetLift = lift;
                hasPreAnimTarget = true;
                host.scheduleSettle(settleTask, PRE_ANIM_SETTLE_DELAY_MS);
                return;
            }
            host.cancelSettle(settleTask);
            hasPreAnimTarget = false;
            int pad = host.getPaddingBottom();
            basePad = pad;
            if (layoutAppliedInAnim && lift >= pad) {
                endLift = lift;
                opening = lift > pad;
                targetConfirmed = true;
                if (progressStarted) emitTranslation(lastCurLift);
                return;
            }
            if ((phaseConfigured && (!targetConfirmed || endLift != lift))
                || (!phaseConfigured && (lift != pad || interruptedListRatio > 0f))) {
                configurePhase(lift, true);
            }
        }

        public void onPrepare(Object animToken) { onPrepare(animToken, -1); }

        public void onPrepare(Object animToken, int sysBottom) {
            if (sysBottom >= 0) lastSysBottom = sysBottom;
            if (!hasDelegate) return;
            host.cancelSettle(settleTask);
            boolean interrupted = imeAnimating && progressStarted;
            interruptedListRatio = (interrupted && listRatio > 0f) ? listRatio : 0f;
            interruptedCurLift = interrupted ? lastCurLift : 0;
            activeAnim = animToken;
            imeAnimating = true;
            layoutAppliedInAnim = opening = phaseConfigured = targetConfirmed = progressStarted = false;
            basePad = host.getPaddingBottom();
            endLift = hasPreAnimTarget ? preAnimTargetLift : basePad;
            lastCurLift = basePad;
            listRatio = 0f;
        }

        public void onStart(Object animToken, int boundsLowerBottom, int boundsUpperBottom) {
            onStart(animToken, boundsLowerBottom, boundsUpperBottom, -1);
        }

        public void onStart(Object animToken, int boundsLowerBottom, int boundsUpperBottom, int sysBottom) {
            if (sysBottom >= 0) lastSysBottom = sysBottom;
            if (!imeAnimating || !hasDelegate) return;
            if (activeAnim != null && animToken != null && activeAnim != animToken) return;
            if (phaseConfigured && targetConfirmed) {
                hasPreAnimTarget = false;
                return;
            }
            int pad = host.getPaddingBottom();
            basePad = pad;
            boolean hasBounds = boundsLowerBottom > 0 || boundsUpperBottom > 0;
            int lowerLift = hasBounds ? computeImeLiftBottom(lastSysBottom, boundsLowerBottom) : 0;
            int upperLift = hasBounds ? computeImeLiftBottom(lastSysBottom, boundsUpperBottom) : 0;
            if (hasPreAnimTarget) {
                int target = preAnimTargetLift;
                hasPreAnimTarget = false;
                if (!hasBounds || target == lowerLift || target == upperLift) {
                    if (target != pad || interruptedListRatio > 0f) configurePhase(target, true);
                    return;
                }
            }
            if (!hasBounds) return;
            int target = (Math.abs(upperLift - pad) >= Math.abs(pad - lowerLift)) ? upperLift : lowerLift;
            if (target != pad) configurePhase(target, true);
        }

        public boolean onProgress(int sysBottom, int curLift, boolean hasImeAnimation) {
            if (sysBottom >= 0) lastSysBottom = sysBottom;
            if (!hasDelegate || !imeAnimating || !hasImeAnimation) {
                if (!imeAnimating) {
                    host.cancelSettle(settleTask);
                    hasPreAnimTarget = false;
                    applyPad(curLift);
                }
                return false;
            }
            progressStarted = true;
            lastCurLift = curLift;
            int pad = host.getPaddingBottom();
            basePad = pad;
            if (curLift < pad) {
                int target = (targetConfirmed && endLift <= curLift) ? endLift : 0;
                configurePhase(target, targetConfirmed && target == endLift);
            } else if (!targetConfirmed) {
                if (!phaseConfigured && curLift > pad) {
                    if (interruptedListRatio > 0f && curLift <= interruptedCurLift) {
                        listRatio = interruptedListRatio;
                        opening = false;
                        endLift = pad;
                        phaseConfigured = true;
                    } else {
                        configurePhase(curLift, false);
                    }
                } else if (phaseConfigured && opening && !layoutAppliedInAnim && curLift > endLift) {
                    configurePhase(curLift, false);
                }
            }
            emitTranslation(curLift);
            return true;
        }

        public void onEnd(Object animToken, int latestLift) {
            if (activeAnim != null && animToken != null && activeAnim != animToken) return;
            host.cancelSettle(settleTask);
            int fallbackLift = hasPreAnimTarget ? preAnimTargetLift : endLift;
            imeAnimating = opening = phaseConfigured = targetConfirmed = layoutAppliedInAnim = progressStarted = hasPreAnimTarget = false;
            lastCurLift = interruptedCurLift = 0;
            listRatio = interruptedListRatio = 0f;
            activeAnim = null;
            int finalLift = latestLift >= 0 ? latestLift : fallbackLift;
            if (hasDelegate) host.onImeTranslation(0f, 0f);
            applyPad(finalLift);
        }

        private void configurePhase(int targetLift, boolean confirmed) {
            int pad = host.getPaddingBottom();
            basePad = pad;
            int span = Math.abs(targetLift - pad);
            if (span == 0 && opening && progressStarted && listRatio > 0f) {
                interruptedListRatio = listRatio;
            }
            endLift = targetLift;
            opening = targetLift > pad;
            targetConfirmed = confirmed;
            if (span > 0) {
                int listLift = host.computeListLiftPx(pad, targetLift);
                listRatio = Math.max(0f, Math.min(1f, listLift / (float) span));
                if (confirmed) interruptedListRatio = 0f;
            } else {
                listRatio = interruptedListRatio;
            }
            phaseConfigured = true;
            if (targetLift < pad) {
                applyPad(targetLift);
                layoutAppliedInAnim = true;
                float delta = progressStarted ? Math.max(0f, lastCurLift - targetLift) : span;
                host.onImeTranslation(-delta, -delta * listRatio);
            } else if (progressStarted) {
                emitTranslation(lastCurLift);
            }
        }

        private void applyPad(int bottom) { basePad = bottom; host.applyPaddingBottom(bottom); }

        private void emitTranslation(int curLift) {
            float delta = Math.max(0f, curLift - basePad);
            host.onImeTranslation(-delta, -delta * listRatio);
        }
    }

    public static void attach(Activity act, View root) { attach(act, root, null, null); }
    public static void attach(Activity act, View root, InsetsListener listener) { attach(act, root, listener, null); }

    public static void attach(Activity act, View root, InsetsListener listener, ImeAnimationDelegate imeDelegate) {
        if (act == null || root == null) return;
        root.setFitsSystemWindows(false);
        configureSystemBars(act.getWindow());

        if (Build.VERSION.SDK_INT >= 30) {
            act.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
            attachApi30(act, root, listener, imeDelegate);
        } else attachLegacy(root, listener);
        root.requestApplyInsets();
    }

    private static void configureSystemBars(Window w) {
        if (w == null) return;
        w.setStatusBarColor(Color.TRANSPARENT);
        View decor = w.getDecorView();
        int vis = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
        if (Build.VERSION.SDK_INT >= 30) {
            vis |= View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            w.setNavigationBarColor(Color.TRANSPARENT);
            w.setNavigationBarContrastEnforced(false);
        }
        decor.setSystemUiVisibility(decor.getSystemUiVisibility() | vis);
    }

    private static void attachApi30(Activity act, View root, InsetsListener listener, ImeAnimationDelegate imeDelegate) {
        if (Build.VERSION.SDK_INT < 30) return;
        act.getWindow().setDecorFitsSystemWindows(false);

        final ImeAnimController controller = new ImeAnimController(new ImeAnimController.Host() {
            @Override public int getPaddingBottom() { return root.getPaddingBottom(); }
            @Override public boolean isLaidOut() { return root.getHeight() > 0; }
            @Override public boolean isMotionEnabled() { return UiMotion.enabled(); }
            @Override public void applyPaddingBottom(int bottom) { applyPaddingIfChanged(root, 0, 0, 0, bottom); }
            @Override public void scheduleSettle(Runnable task, long delayMs) { root.removeCallbacks(task); root.postDelayed(task, delayMs); }
            @Override public void cancelSettle(Runnable task) { root.removeCallbacks(task); }
            @Override public int computeListLiftPx(int startLift, int endLift) { return imeDelegate != null ? imeDelegate.computeListLiftPx(startLift, endLift) : 0; }
            @Override public void onImeTranslation(float composerTy, float listTy) { if (imeDelegate != null) imeDelegate.onImeTranslation(composerTy, listTy); }
        }, imeDelegate != null);

        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(@NonNull View v) {}
            @Override public void onViewDetachedFromWindow(@NonNull View v) { controller.cancelPendingSettle(); }
        });

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets sys = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            int lift = computeImeLiftBottom(sys.bottom, ime.bottom);
            if (listener != null) listener.onSystemInsets(sys.left, sys.top, sys.right, sys.bottom);
            controller.onApplyInsets(sys.bottom, lift);
            return WindowInsets.CONSUMED;
        });

        root.setWindowInsetsAnimationCallback(new WindowInsetsAnimation.Callback(
            WindowInsetsAnimation.Callback.DISPATCH_MODE_STOP) {
            @Override public void onPrepare(@NonNull WindowInsetsAnimation animation) {
                if ((animation.getTypeMask() & WindowInsets.Type.ime()) != 0) controller.onPrepare(animation, rootSysBottom(root));
            }

            @NonNull @Override public WindowInsetsAnimation.Bounds onStart(
                @NonNull WindowInsetsAnimation animation, @NonNull WindowInsetsAnimation.Bounds bounds
            ) {
                if ((animation.getTypeMask() & WindowInsets.Type.ime()) != 0) {
                    controller.onStart(animation, bounds.getLowerBound().bottom, bounds.getUpperBound().bottom, rootSysBottom(root));
                }
                return bounds;
            }

            @NonNull
            @Override
            public WindowInsets onProgress(
                @NonNull WindowInsets insets,
                @NonNull List<WindowInsetsAnimation> runningAnimations
            ) {
                boolean hasIme = false;
                for (int i = 0, n = runningAnimations.size(); i < n; i++) {
                    if ((runningAnimations.get(i).getTypeMask() & WindowInsets.Type.ime()) != 0) { hasIme = true; break; }
                }
                Insets sys = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                int curLift = computeImeLiftBottom(sys.bottom, ime.bottom);
                if (!controller.onProgress(sys.bottom, curLift, hasIme) && !controller.isImeAnimating()) {
                    if (listener != null) listener.onSystemInsets(sys.left, sys.top, sys.right, sys.bottom);
                }
                return insets;
            }

            @Override
            public void onEnd(@NonNull WindowInsetsAnimation animation) {
                if ((animation.getTypeMask() & WindowInsets.Type.ime()) == 0) return;
                int latestLift = -1;
                WindowInsets latest = root.getRootWindowInsets();
                if (latest != null) {
                    Insets sys = latest.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    Insets ime = latest.getInsets(WindowInsets.Type.ime());
                    latestLift = computeImeLiftBottom(sys.bottom, ime.bottom);
                }
                controller.onEnd(animation, latestLift);
            }
        });
    }

    private static int rootSysBottom(View root) {
        if (Build.VERSION.SDK_INT < 30 || root == null) return -1;
        WindowInsets wi = root.getRootWindowInsets();
        if (wi == null) return -1;
        return wi.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()).bottom;
    }

    @SuppressWarnings("deprecation")
    private static void attachLegacy(View root, InsetsListener listener) {
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l = insets.getSystemWindowInsetLeft();
            int t = insets.getSystemWindowInsetTop();
            int r = insets.getSystemWindowInsetRight();
            int b = insets.getSystemWindowInsetBottom();
            if (Build.VERSION.SDK_INT >= 28) {
                DisplayCutout cut = insets.getDisplayCutout();
                if (cut != null) {
                    l = Math.max(l, cut.getSafeInsetLeft());
                    t = Math.max(t, cut.getSafeInsetTop());
                    r = Math.max(r, cut.getSafeInsetRight());
                    b = Math.max(b, cut.getSafeInsetBottom());
                }
            }
            applyPaddingIfChanged(v, l, t, r, b);
            if (listener != null) listener.onSystemInsets(0, 0, 0, 0);
            return insets.consumeSystemWindowInsets();
        });
    }

    private static void applyPaddingIfChanged(View v, int l, int t, int r, int b) {
        if (v.getPaddingLeft() != l || v.getPaddingTop() != t
            || v.getPaddingRight() != r || v.getPaddingBottom() != b) {
            v.setPadding(l, t, r, b);
        }
    }
}
