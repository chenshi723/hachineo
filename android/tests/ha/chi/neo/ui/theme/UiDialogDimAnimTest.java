package ha.chi.neo.ui.theme;

import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.view.WindowManager;

import ha.chi.neo.ui.chat.core.ChatLightboxDialog;
import ha.chi.neo.ui.chat.core.LightboxZoomImageView;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * 弹窗窗内全屏 scrim alpha 动效（Option 1）纯 JVM 契约回归测试：
 * - 校验主路径全程 0 次 Window.setDimAmount()，彻底消除逐帧跨进程 WMS relayout IPC；
 * - 校验边到边安全区/IME 避让、外部点击取消状态机、updateTargetDim、叠加弹窗与静态单次兜底。
 */
public final class UiDialogDimAnimTest {
    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        testScrimHostingEligibility();
        testGravityAndInsetsLayout();
        testOutsideTouchStateMachine();
        testScrimControllerZeroSetDimAmountLifecycle();
        testStackedDialogsAndStaticFallback();
        testSourceGuardsNoPerFrameSetDimAmount();

        if (failed > 0) {
            System.err.println("FAIL UiDialogDimAnimTest (" + failed + " failed, " + passed + " passed)");
            System.exit(1);
        }
        System.out.println("PASS UiDialogDimAnimTest (" + passed + " assertions)");
    }

    private static void check(boolean cond, String msg) {
        if (cond) passed++;
        else { failed++; System.err.println("  FAIL: " + msg); }
    }

    private static void checkClose(float actual, float expected, String msg) {
        check(Math.abs(actual - expected) < 1e-4f, msg + " (actual=" + actual + ", expected=" + expected + ")");
    }

    private static void testScrimHostingEligibility() {
        int dimFlag = WindowManager.LayoutParams.FLAG_DIM_BEHIND;
        int notModal = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        int notFocus = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        int mp = ViewGroup.LayoutParams.MATCH_PARENT;
        int wc = ViewGroup.LayoutParams.WRAP_CONTENT;

        check(UiDialogScrimPolicy.isAlreadyFullscreen(mp, mp)
                && !UiDialogScrimPolicy.isAlreadyFullscreen(mp, wc)
                && !UiDialogScrimPolicy.isAlreadyFullscreen(wc, wc)
                && !UiDialogScrimPolicy.isAlreadyFullscreen(1200, wc),
            "isAlreadyFullscreen matches only MATCH_PARENT x MATCH_PARENT");

        check(UiDialogScrimPolicy.canHostInWindowScrim(false, true, true, dimFlag, false, true),
            "non-fullscreen SmoothDialog with transparent bg hosts in-window scrim");
        check(UiDialogScrimPolicy.canHostInWindowScrim(false, true, true, dimFlag, true, false),
            "already-fullscreen transparent Dialog hosts in-window scrim without CancelPolicy");
        check(!UiDialogScrimPolicy.canHostInWindowScrim(false, true, true, dimFlag, false, false),
            "non-fullscreen plain Dialog without CancelPolicy falls back safely");
        check(!UiDialogScrimPolicy.canHostInWindowScrim(true, true, true, dimFlag, true, true),
            "AlertDialog always falls back to static one-shot dim");
        check(!UiDialogScrimPolicy.canHostInWindowScrim(false, true, false, dimFlag, false, true),
            "opaque windowBackground (e.g. ChaosConsoleUi) falls back safely");
        check(!UiDialogScrimPolicy.canHostInWindowScrim(false, false, true, dimFlag, true, true),
            "missing android.R.id.content container falls back safely");
        check(!UiDialogScrimPolicy.canHostInWindowScrim(false, true, true, dimFlag | notModal, false, true),
            "FLAG_NOT_TOUCH_MODAL falls back safely");
        check(!UiDialogScrimPolicy.canHostInWindowScrim(false, true, true, dimFlag | notFocus, false, true),
            "FLAG_NOT_FOCUSABLE falls back safely");
    }

    private static void testGravityAndInsetsLayout() {
        check(UiDialogScrimPolicy.resolveContentGravity(Gravity.NO_GRAVITY) == Gravity.CENTER,
            "NO_GRAVITY normalizes to Gravity.CENTER");
        check(UiDialogScrimPolicy.resolveContentGravity(Gravity.BOTTOM) == (Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL),
            "Gravity.BOTTOM adds CENTER_HORIZONTAL");
        check(UiDialogScrimPolicy.resolveContentGravity(Gravity.TOP) == (Gravity.TOP | Gravity.CENTER_HORIZONTAL),
            "Gravity.TOP adds CENTER_HORIZONTAL");
        check(UiDialogScrimPolicy.resolveContentGravity(Gravity.START) == (Gravity.START | Gravity.CENTER_VERTICAL),
            "Gravity.START adds CENTER_VERTICAL");
        check(UiDialogScrimPolicy.resolveContentGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL)
                == (Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL),
            "explicit BOTTOM|CENTER_HORIZONTAL preserved");

        int adjResize = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
        int adjNothing = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        int adjUnspecified = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_UNSPECIFIED;

        check(Arrays.equals(
                UiDialogScrimPolicy.computeHostInsetsPadding(false, 35, adjResize, 80, 96, 40, 48, 900),
                new int[] { 80, 96, 40, 900 }),
            "centered ADJUST_RESIZE dialog applies cutout + status bar + IME padding");
        check(Arrays.equals(
                UiDialogScrimPolicy.computeHostInsetsPadding(false, 35, adjUnspecified, 0, 96, 0, 48, 720),
                new int[] { 0, 96, 0, 720 }),
            "centered ADJUST_UNSPECIFIED dialog lifts above IME");
        check(Arrays.equals(
                UiDialogScrimPolicy.computeHostInsetsPadding(false, 35, adjNothing, 0, 96, 0, 48, 900),
                new int[] { 0, 96, 0, 48 }),
            "centered ADJUST_NOTHING dialog ignores IME while respecting system bars");
        check(Arrays.equals(
                UiDialogScrimPolicy.computeHostInsetsPadding(true, 35, adjNothing, 0, 96, 0, 48, 900),
                new int[] { 0, 96, 0, 0 }),
            "API 30+ portrait bottom sheet stays flush behind nav bar while respecting status bar");
        check(Arrays.equals(
                UiDialogScrimPolicy.computeHostInsetsPadding(true, 35, adjNothing, 80, 96, 40, 48, 900),
                new int[] { 80, 96, 40, 0 }),
            "API 30+ landscape/split-screen bottom sheet avoids side cutouts and side nav bars");
        check(Arrays.equals(
                UiDialogScrimPolicy.computeHostInsetsPadding(true, 28, adjResize, 0, 72, 0, 48, 0),
                new int[] { 0, 72, 0, 0 }),
            "API 28 bottom sheet stays flush behind nav bar when IME closed");
        check(Arrays.equals(
                UiDialogScrimPolicy.computeHostInsetsPadding(true, 28, adjResize, 0, 72, 0, 48, 800),
                new int[] { 0, 72, 0, 752 }),
            "API 28 bottom sheet lifts by (ime - navBar) without double bottom padding");
        check(Arrays.equals(
                UiDialogScrimPolicy.computeHostInsetsPadding(false, 35, adjResize, -10, -5, -1, -2, -9),
                new int[] { 0, 0, 0, 0 }),
            "negative inset values clamp safely to 0");
    }

    private static void testOutsideTouchStateMachine() {
        check(!UiDialogScrimPolicy.isPointOutsideRect(50f, 50f, 0f, 0f, 0f, 0f)
                && !UiDialogScrimPolicy.isPointOutsideRect(Float.NaN, 50f, 10f, 10f, 100f, 100f)
                && !UiDialogScrimPolicy.isPointOutsideRect(10f, 10f, 10f, 10f, 100f, 100f)
                && !UiDialogScrimPolicy.isPointOutsideRect(100f, 100f, 10f, 10f, 100f, 100f)
                && UiDialogScrimPolicy.isPointOutsideRect(9.5f, 50f, 10f, 10f, 100f, 100f)
                && UiDialogScrimPolicy.isPointOutsideRect(50f, 100.5f, 10f, 10f, 100f, 100f),
            "isPointOutsideRect protects unmeasured/NaN rects and checks exact strict exterior");

        // Transformed hit-test: centered card [20..120, 40..140] scaled 0.9 around center (50,50) + ty=10 -> [25..115, 55..145]
        check(UiDialogScrimPolicy.isPointOutsideTransformedRect(22f, 90f, 20f, 40f, 120f, 140f, 0f, 10f, 0.9f, 0.9f, 50f, 50f)
                && !UiDialogScrimPolicy.isPointOutsideTransformedRect(26f, 90f, 20f, 40f, 120f, 140f, 0f, 10f, 0.9f, 0.9f, 50f, 50f)
                && UiDialogScrimPolicy.isPointOutsideTransformedRect(70f, 50f, 20f, 40f, 120f, 140f, 0f, 10f, 0.9f, 0.9f, 50f, 50f)
                && !UiDialogScrimPolicy.isPointOutsideTransformedRect(70f, 144f, 20f, 40f, 120f, 140f, 0f, 10f, 0.9f, 0.9f, 50f, 50f)
                && !UiDialogScrimPolicy.isPointOutsideTransformedRect(50f, 50f, 20f, 40f, 120f, 140f, Float.NaN, 0f, 0f, Float.NaN, 50f, 50f),
            "isPointOutsideTransformedRect maps scale+pivot+translation accurately and guards degenerate transforms");

        UiDialogScrimPolicy.OutsideTouchTracker tr = new UiDialogScrimPolicy.OutsideTouchTracker();
        // Outside tap while cancelable -> CANCEL
        check(tr.onTouch(MotionEvent.ACTION_DOWN, true, true) == UiDialogScrimPolicy.TOUCH_CONSUME
                && tr.onTouch(MotionEvent.ACTION_MOVE, true, true) == UiDialogScrimPolicy.TOUCH_CONSUME
                && tr.onTouch(MotionEvent.ACTION_UP, true, true) == UiDialogScrimPolicy.TOUCH_CANCEL,
            "outside DOWN + UP triggers TOUCH_CANCEL when cancelable");

        // Outside tap while NOT cancelable -> CONSUME consistently across DOWN, MOVE, UP (never leaks or cancels)
        check(tr.onTouch(MotionEvent.ACTION_DOWN, true, false) == UiDialogScrimPolicy.TOUCH_CONSUME
                && tr.onTouch(MotionEvent.ACTION_MOVE, true, false) == UiDialogScrimPolicy.TOUCH_CONSUME
                && tr.onTouch(MotionEvent.ACTION_UP, true, false) == UiDialogScrimPolicy.TOUCH_CONSUME,
            "outside tap consumes DOWN/MOVE/UP consistently without canceling when canceledOnTouchOutside=false");

        // Multi-touch (second finger down) disarms single-tap outside cancellation
        check(tr.onTouch(MotionEvent.ACTION_DOWN, true, true) == UiDialogScrimPolicy.TOUCH_CONSUME
                && tr.onTouch(MotionEvent.ACTION_POINTER_DOWN, false, true) == UiDialogScrimPolicy.TOUCH_CONSUME
                && tr.onTouch(MotionEvent.ACTION_UP, true, true) == UiDialogScrimPolicy.TOUCH_CONSUME,
            "ACTION_POINTER_DOWN disarms single-tap outside cancellation");

        // Touch starting inside card and dragging outside -> never cancels
        check(tr.onTouch(MotionEvent.ACTION_DOWN, false, true) == UiDialogScrimPolicy.TOUCH_PASS
                && tr.onTouch(MotionEvent.ACTION_MOVE, true, true) == UiDialogScrimPolicy.TOUCH_PASS
                && tr.onTouch(MotionEvent.ACTION_UP, true, true) == UiDialogScrimPolicy.TOUCH_CONSUME,
            "drag starting inside card and lifting outside never cancels dialog");

        // Touch starting outside and sliding into card -> never cancels
        check(tr.onTouch(MotionEvent.ACTION_DOWN, true, true) == UiDialogScrimPolicy.TOUCH_CONSUME
                && tr.onTouch(MotionEvent.ACTION_UP, false, true) == UiDialogScrimPolicy.TOUCH_PASS,
            "touch starting outside and releasing inside card never cancels");

        // Outside DOWN interrupted by ACTION_CANCEL -> disarms cleanly
        check(tr.onTouch(MotionEvent.ACTION_DOWN, true, true) == UiDialogScrimPolicy.TOUCH_CONSUME
                && tr.onTouch(MotionEvent.ACTION_CANCEL, true, true) == UiDialogScrimPolicy.TOUCH_PASS
                && tr.onTouch(MotionEvent.ACTION_UP, true, true) == UiDialogScrimPolicy.TOUCH_CONSUME,
            "ACTION_CANCEL disarms outside-touch cancellation");
    }

    private static void testScrimControllerZeroSetDimAmountLifecycle() {
        FakeDimTarget t = new FakeDimTarget();
        UiDialogScrimPolicy.DimController ctrl = new UiDialogScrimPolicy.DimController(true, t);

        // 1. Prepare + updateTargetDim while pending + startEnter + complete
        check(ctrl.prepareEnter(0.24f) && ctrl.phase() == UiDialogScrimPolicy.PHASE_ENTER_PENDING,
            "prepareEnter sets PHASE_ENTER_PENDING and zeroes scrim alpha");
        checkClose(t.alpha, 0f, "prepareEnter sets scrim alpha to 0");
        check(t.staticDimCalls == 0, "scrim mode makes 0 static setDimAmount calls on prepareEnter");

        check(ctrl.updateTargetDim(0.44f, true, 1000L),
            "updateTargetDimIfAnimating updates pending enter target");
        check(t.animStarts == 0, "updating pending enter target does not start premature animation");

        ctrl.startEnter(260L, 1000L);
        check(ctrl.phase() == UiDialogScrimPolicy.PHASE_ENTER_RUNNING && t.animStarts == 1
                && !t.lastExit && t.lastDuration == 260L,
            "startEnter launches GPU scrim enter alpha animation");
        checkClose(t.lastFrom, 0f, "enter starts at alpha=0");
        checkClose(t.lastTo, 0.44f, "enter targets updated dim 0.44");

        // Same target during enter is a strict no-op (no stutter)
        check(ctrl.updateTargetDim(0.44f, false, 1080L) && t.animStarts == 1,
            "redundant updateTargetDim with identical value is a no-op");

        // Retarget mid-enter: old completion callback must be ignored via animGen
        Runnable staleComplete = t.pendingComplete;
        t.alpha = 0.22f;
        check(ctrl.updateTargetDim(0.18f, true, 1100L) && t.animStarts == 2 && t.lastDuration == 160L,
            "retarget mid-enter uses remaining duration (260 - 100 = 160ms)");
        checkClose(t.lastFrom, 0.22f, "retarget starts smoothly from current scrim alpha");
        checkClose(t.lastTo, 0.18f, "retarget aims at 0.18");

        staleComplete.run();
        check(ctrl.phase() == UiDialogScrimPolicy.PHASE_ENTER_RUNNING,
            "stale onComplete from cancelled animation is ignored by animGen");

        t.completeActiveAnim();
        check(ctrl.phase() == UiDialogScrimPolicy.PHASE_IDLE, "enter completion transitions to PHASE_IDLE");
        checkClose(t.alpha, 0.18f, "enter completion lands at exact target alpha 0.18");

        // 2. Post-enter updateTargetDim on hosted scrim updates alpha directly (0 setDimAmount)
        check(!ctrl.updateTargetDim(0.32f, true, 1400L),
            "updateTargetDimIfAnimating returns false when PHASE_IDLE");
        check(ctrl.updateTargetDim(0.32f, false, 1400L),
            "updateTargetDim (hosted) updates settled scrim alpha directly");
        checkClose(t.alpha, 0.32f, "settled scrim alpha snaps to 0.32");

        // 3. Smooth exit from settled alpha
        ctrl.startExit(160L, 1500L);
        check(ctrl.phase() == UiDialogScrimPolicy.PHASE_EXIT_RUNNING && t.lastExit && t.lastDuration == 160L,
            "startExit launches exit fade with FastOutLinearIn duration");
        checkClose(t.lastFrom, 0.32f, "exit starts from current scrim alpha 0.32");
        checkClose(t.lastTo, 0f, "exit fades cleanly to 0");
        // updateTargetDim during exit does not fight exit animation
        int startsDuringExit = t.animStarts;
        check(ctrl.updateTargetDim(0.24f, false, 1550L) && !ctrl.updateTargetDim(0.24f, true, 1550L)
                && t.animStarts == startsDuringExit && ctrl.phase() == UiDialogScrimPolicy.PHASE_EXIT_RUNNING,
            "updateTargetDim during exit does not interrupt exit fade or trigger WMS fallback");
        t.completeActiveAnim();
        check(ctrl.phase() == UiDialogScrimPolicy.PHASE_IDLE, "exit completion transitions to PHASE_IDLE");
        checkClose(t.alpha, 0f, "exit completion lands at exact alpha 0");

        // 4. Mid-enter exit + pending-enter exit + cancel(restoreTarget) + zero-dim clear + re-show
        ctrl.prepareEnter(0.40f);
        ctrl.startExit(140L, 2000L);
        check(ctrl.phase() == UiDialogScrimPolicy.PHASE_IDLE && t.animStarts == startsDuringExit,
            "startExit while PHASE_ENTER_PENDING does not launch bogus 0->0 fade");

        ctrl.prepareEnter(0.40f);
        ctrl.startEnter(220L, 2100L);
        t.alpha = 0.15f;
        ctrl.startExit(140L, 2180L);
        check(ctrl.phase() == UiDialogScrimPolicy.PHASE_EXIT_RUNNING && t.lastExit,
            "mid-enter startExit interrupts enter smoothly");
        checkClose(t.lastFrom, 0.15f, "mid-enter exit starts from live midpoint alpha 0.15");
        ctrl.cancel(false);
        check(ctrl.phase() == UiDialogScrimPolicy.PHASE_IDLE, "cancel(false) resets to PHASE_IDLE");
        checkClose(t.alpha, 0f, "cancel(false) zeroes scrim alpha");
        checkClose(ctrl.targetDim(), 0.40f, "cancel(false) preserves targetDim for dialog re-show");

        // Re-show with restoreTarget=true cancel
        ctrl.prepareEnter(ctrl.targetDim());
        ctrl.startEnter(220L, 2500L);
        ctrl.cancel(true);
        check(ctrl.phase() == UiDialogScrimPolicy.PHASE_IDLE, "cancel(true) ends enter cleanly");
        checkClose(t.alpha, 0.40f, "cancel(true) snaps scrim alpha to targetDim");

        // Re-show when UiMotion is toggled off -> applyImmediate restores scrim alpha with 0 setDimAmount
        ctrl.applyImmediate(0.40f);
        check(ctrl.phase() == UiDialogScrimPolicy.PHASE_IDLE, "applyImmediate settles in PHASE_IDLE");
        checkClose(t.alpha, 0.40f, "applyImmediate restores scrim alpha immediately when UiMotion is disabled");
        checkClose(ctrl.targetDim(), 0.40f, "applyImmediate updates targetDim cleanly");

        // Explicit 0f dim clears scrim
        check(ctrl.updateTargetDim(0f, false, 2600L) && ctrl.targetDim() == 0f,
            "updateTargetDim(0f) clears scrim target");
        checkClose(t.alpha, 0f, "updateTargetDim(0f) sets scrim alpha to 0");

        check(t.staticDimCalls == 0,
            "entire scrim lifecycle (enter/retarget/exit/cancel/re-show/applyImmediate) invoked 0 Window.setDimAmount() calls");
    }

    private static void testStackedDialogsAndStaticFallback() {
        // 1. Stacked/nested dialogs remain completely isolated
        FakeDimTarget bottom = new FakeDimTarget();
        FakeDimTarget top = new FakeDimTarget();
        UiDialogScrimPolicy.DimController bottomCtrl = new UiDialogScrimPolicy.DimController(true, bottom);
        UiDialogScrimPolicy.DimController topCtrl = new UiDialogScrimPolicy.DimController(true, top);

        bottomCtrl.prepareEnter(0.42f);
        bottomCtrl.startEnter(220L, 100L);
        bottom.completeActiveAnim();

        topCtrl.prepareEnter(0.24f);
        topCtrl.startEnter(220L, 400L);
        top.completeActiveAnim();
        topCtrl.startExit(140L, 700L);
        top.completeActiveAnim();

        checkClose(top.alpha, 0f, "top stacked dialog scrim fades cleanly to 0");
        checkClose(bottom.alpha, 0.42f, "bottom stacked dialog scrim stays intact at 0.42");
        check(bottom.staticDimCalls == 0 && top.staticDimCalls == 0,
            "stacked dialogs invoke 0 Window.setDimAmount() calls");

        // 2. Static one-shot fallback (AlertDialog / opaque windowBackground)
        FakeDimTarget fb = new FakeDimTarget();
        UiDialogScrimPolicy.DimController fbCtrl = new UiDialogScrimPolicy.DimController(false, fb);
        check(!fbCtrl.prepareEnter(0.60f) && fb.staticDimCalls == 0,
            "fallback prepareEnter skips redundant setDimAmount when window already has dim");
        fbCtrl.startEnter(220L, 1000L);
        check(fb.animStarts == 0 && fb.staticDimCalls == 0,
            "fallback startEnter never runs per-frame setDimAmount animator");
        check(!fbCtrl.updateTargetDim(0.18f, true, 1050L),
            "fallback updateTargetDimIfAnimating returns false (not animating)");
        check(fbCtrl.updateTargetDim(0.60f, false, 1060L) && fb.staticDimCalls == 0,
            "fallback updateTargetDim with same value makes 0 calls");
        check(fbCtrl.updateTargetDim(0.18f, false, 1070L) && fb.staticDimCalls == 1,
            "fallback updateTargetDim with new value makes exactly 1 static setDimAmount call");
        checkClose(fb.lastStaticDim, 0.18f, "fallback static dim applied exact value 0.18");
        fbCtrl.updateTargetDim(0.18f, false, 1080L);
        fbCtrl.applyImmediate(0.18f);
        fbCtrl.startExit(140L, 1200L);
        fbCtrl.cancel(false);
        check(fb.animStarts == 0 && fb.staticDimCalls == 1,
            "fallback exit, cancel, and redundant applyImmediate never animate or re-invoke setDimAmount (total <= 1)");
        fbCtrl.applyImmediate(0.30f);
        check(fb.staticDimCalls == 2 && Math.abs(fb.lastStaticDim - 0.30f) < 1e-4f,
            "fallback applyImmediate applies a new dim value at most once");
    }

    private static void testSourceGuardsNoPerFrameSetDimAmount() throws Exception {
        String dimSrc = readRepoFile("android/java/ha/chi/neo/ui/theme/UiDialogDimAnim.java");
        check(!dimSrc.contains("ValueAnimator"),
            "UiDialogDimAnim.java must not use ValueAnimator for per-frame setDimAmount()");
        check(!dimSrc.contains("addUpdateListener"),
            "UiDialogDimAnim.java must not attach per-frame update listeners");
        check(dimSrc.contains("scrim.animate()") && dimSrc.contains("StaticWindowDimTarget"),
            "UiDialogDimAnim.java drives in-window scrim alpha via ViewPropertyAnimator with static fallback");

        String helperSrc = readRepoFile("android/java/ha/chi/neo/ui/theme/ThemeDialogHelper.java");
        check(helperSrc.contains("UiDialogDimAnim.isScrimHosted(dlg)")
                && helperSrc.contains("UiDialogDimAnim.updateTargetDimIfHosted(dlg, 0.18f)")
                && helperSrc.contains("lp.windowAnimations == animId"),
            "ThemeDialogHelper delegates hosted dialog dim updates and skips redundant setWindowAnimations IPCs");

        String overlaySrc = readRepoFile("android/java/ha/chi/neo/ui/theme/UiOverlayAnim.java");
        check(overlaySrc.contains("UiDialogDimAnim.applyImmediateIfHosted("),
            "UiOverlayAnim restores hosted scrim backdrop when UiMotion is disabled");

        String hostSrc = readRepoFile("android/java/ha/chi/neo/ui/theme/UiDialogScrimHost.java");
        check(hostSrc.contains("TAG_HOST_SPEC") && hostSrc.contains("isPointOutsideTransformedRect")
                && hostSrc.contains("applyLegacyEdgeToEdgeFlags")
                && hostSrc.contains("FLAG_LAYOUT_IN_SCREEN")
                && hostSrc.contains("FLAG_LAYOUT_INSET_DECOR")
                && hostSrc.contains("lp.setFitInsetsTypes(0)")
                && hostSrc.contains("lp.setFitInsetsSides(0)")
                && !hostSrc.contains("else if ((lp.flags & WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)"),
            "UiDialogScrimHost clears floating fitInsets/layout-in-screen clipping, keeps API 29 legacy edge-to-edge, HostSpec, and scale-aware hit-test");

        String themeDlgSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeThemeDialog.java");
        check(dimSrc.contains("syncSystemBarAppearance(Dialog dlg)")
                && themeDlgSrc.contains("UiDialogDimAnim.syncSystemBarAppearance(dialog)"),
            "NativeThemeDialog refreshes hosted dialog system bar appearance on live light/dark switches");

        // ChatLightboxDialog full-screen resource contract (XML DOM per-style verification, no brittle text contains; R2-L02)
        for (String stylePath : new String[] {
            "android/res/values/styles.xml",
            "android/res/values-night/styles.xml"
        }) {
            Map<String, String> items = parseStyleItems(readRepoFile(stylePath), "NoAnimFullscreenDialog");
            check("false".equals(items.get("android:windowIsFloating"))
                    && "true".equals(items.get("android:windowIsTranslucent"))
                    && "@android:color/transparent".equals(items.get("android:windowBackground"))
                    && "false".equals(items.get("android:windowLightStatusBar"))
                    && "@style/NoWindowAnim".equals(items.get("android:windowAnimationStyle")),
                stylePath + " defines non-floating translucent NoAnimFullscreenDialog with windowLightStatusBar=false and @style/NoWindowAnim");
        }
        // Self-check DOM parser rejects attributes moved to another style and accepts whitespace formatting variations
        Map<String, String> movedItems = parseStyleItems(
            "<resources><style name=\"Other\"><item name=\"android:windowIsFloating\">false</item></style>"
                + "<style name=\"NoAnimFullscreenDialog\"/></resources>",
            "NoAnimFullscreenDialog");
        check(movedItems.get("android:windowIsFloating") == null,
            "XML DOM style parser does not conflate items from other styles");
        Map<String, String> spacedItems = parseStyleItems(
            "<resources><style name=\"NoAnimFullscreenDialog\"><item   name = \"android:windowIsFloating\" > false </item></style></resources>",
            "NoAnimFullscreenDialog");
        check("false".equals(spacedItems.get("android:windowIsFloating")),
            "XML DOM style parser tolerates valid XML attribute and text whitespace");
        check(ThemeDialogHelper.resolveNoAnimFullscreenDialogTheme(null) == NativeTheme.resolveAlertDialogTheme(true),
            "resolveNoAnimFullscreenDialogTheme(null) falls back to dark dialog theme");

        // Behavioral window configuration model consumed by ChatLightboxDialog.show/configureWindow
        ChatLightboxDialog.WindowConfigSpec anim34 = ChatLightboxDialog.resolveWindowSpec(true, 34);
        ChatLightboxDialog.WindowConfigSpec static29 = ChatLightboxDialog.resolveWindowSpec(false, 29);
        ChatLightboxDialog.WindowConfigSpec anim28 = ChatLightboxDialog.resolveWindowSpec(true, 28);
        check(!anim34.useInWindowBackdrop() && anim34.dimBehind()
                && Math.abs(anim34.dimAmount() - ChatLightboxDialog.LIGHTBOX_BACKDROP_DIM) < 1e-6f
                && anim34.cutoutMode() == WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                && anim34.clearLightBars(),
            "Lightbox animated API 34 spec uses dim-behind scrim host and ALWAYS cutout mode");
        check(static29.useInWindowBackdrop() && !static29.dimBehind() && static29.dimAmount() == 0f
                && (static29.windowFlags() & WindowManager.LayoutParams.FLAG_DIM_BEHIND) == 0
                && static29.cutoutMode() == WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES,
            "Lightbox reduced-motion API 29 spec uses in-window backdrop and SHORT_EDGES cutout mode");
        check(anim28.cutoutMode() == WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES,
            "Lightbox API 28 spec uses SHORT_EDGES cutout mode");

        // ShareLifecycleGate: lock stays held until main-thread delivery and dismiss cancels late chooser
        ChatLightboxDialog.ShareLifecycleGate gate = new ChatLightboxDialog.ShareLifecycleGate();
        check(gate.tryAcquire() && gate.isBusy() && !gate.tryAcquire(),
            "ShareLifecycleGate prevents double-tap concurrent share before main-thread release");
        check(gate.canDeliverToUi(true, false) && !gate.canDeliverToUi(false, false) && !gate.canDeliverToUi(true, true),
            "ShareLifecycleGate requires alive dialog and active activity to deliver chooser");
        gate.onDismiss();
        check(!gate.isAlive() && !gate.canDeliverToUi(true, false),
            "ShareLifecycleGate blocks late share sheet after dialog dismissal");
        gate.release();
        check(!gate.isBusy() && !gate.tryAcquire(),
            "ShareLifecycleGate cannot re-acquire after dialog dismissal");

        // Continuity check across rectSize == viewSize boundary (1079.9 -> 1080.0 -> 1080.1)
        checkClose(LightboxZoomImageView.computePanClampDelta(-0.05f, 1079.85f, 1080f), 0.05f, "clamp continuous below viewSize");
        checkClose(LightboxZoomImageView.computePanClampDelta(0f, 1080f, 1080f), 0f, "clamp zero at exact viewSize");
        checkClose(LightboxZoomImageView.computePanClampDelta(0.05f, 1080.15f, 1080f), -0.05f, "clamp continuous above viewSize");
        int mp = ViewGroup.LayoutParams.MATCH_PARENT;
        check(UiDialogScrimPolicy.isAlreadyFullscreen(mp, mp)
                && UiDialogScrimPolicy.canHostInWindowScrim(false, true, true, anim34.windowFlags(), true, true)
                && UiDialogDimAnim.shouldAnimateDim(anim34.windowFlags(), anim34.dimAmount())
                && !UiDialogDimAnim.shouldAnimateDim(static29.windowFlags(), static29.dimAmount())
                && UiOverlayAnim.resolveDialogStyle(Gravity.NO_GRAVITY, mp, mp) == UiOverlayAnim.Style.DIALOG_FULL,
            "ChatLightboxDialog WindowConfigSpec resolves to alreadyFull in-window scrim when animated and DIALOG_FULL motion");
    }

    private static Map<String, String> parseStyleItems(String xml, String styleName) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        Document doc = dbf.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        Element root = doc.getDocumentElement();
        Map<String, String> out = new LinkedHashMap<>();
        if (root == null) return out;
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() != Node.ELEMENT_NODE || !"style".equals(n.getNodeName())) continue;
            Element styleEl = (Element) n;
            if (!styleName.equals(styleEl.getAttribute("name"))) continue;
            NodeList items = styleEl.getChildNodes();
            for (int j = 0; j < items.getLength(); j++) {
                Node itemNode = items.item(j);
                if (itemNode.getNodeType() != Node.ELEMENT_NODE || !"item".equals(itemNode.getNodeName())) continue;
                Element itemEl = (Element) itemNode;
                out.put(itemEl.getAttribute("name"), itemEl.getTextContent().trim());
            }
            break;
        }
        return out;
    }

    private static String readRepoFile(String relPath) throws IOException {
        String repoProp = System.getProperty("repo.root", "").trim();
        if (!repoProp.isEmpty()) {
            Path p = Paths.get(repoProp).resolve(relPath);
            if (Files.exists(p)) return Files.readString(p, StandardCharsets.UTF_8);
        }
        Path cur = Paths.get("").toAbsolutePath();
        while (cur != null) {
            Path candidate = cur.resolve(relPath);
            if (Files.exists(candidate)) return Files.readString(candidate, StandardCharsets.UTF_8);
            cur = cur.getParent();
        }
        throw new IOException("Cannot locate repo path: " + relPath);
    }

    private static final class FakeDimTarget implements UiDialogScrimPolicy.DimTarget {
        float alpha;
        float lastFrom;
        float lastTo;
        long lastDuration;
        boolean lastExit;
        int animStarts;
        int animCancels;
        int staticDimCalls;
        float lastStaticDim = -1f;
        Runnable pendingComplete;

        @Override public void setScrimAlphaImmediate(float a) { alpha = a; }

        @Override public void animateScrimAlpha(float from, float to, long durationMs, boolean exit, Runnable onComplete) {
            animStarts++;
            alpha = from;
            lastFrom = from;
            lastTo = to;
            lastDuration = durationMs;
            lastExit = exit;
            pendingComplete = onComplete;
        }

        @Override public void cancelScrimAnimation() {
            animCancels++;
            pendingComplete = null;
        }

        @Override public float currentScrimAlpha() { return alpha; }

        @Override public void applyStaticWindowDimOnce(float dim) {
            staticDimCalls++;
            lastStaticDim = dim;
        }

        void completeActiveAnim() {
            Runnable cb = pendingComplete;
            pendingComplete = null;
            if (cb != null) cb.run();
        }
    }
}
