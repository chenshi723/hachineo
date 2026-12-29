package ha.chi.neo;

import android.app.Dialog;
import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.PopupWindow;

import ha.chi.neo.ui.model.DrawerCodec;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SessionTitleHelper;
import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.pages.TrashUiStyle;
import ha.chi.neo.ui.shell.NativeChatChrome;
import ha.chi.neo.ui.theme.DrawerCurveAnim;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiDialogDimAnim;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiOverlayAnim;
import ha.chi.neo.ui.theme.UiToast;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * UI 体验优化与双语精简纯 JVM 回归测试（Tier-2，覆盖 AGY & Codex 双变体）：
 * 1. 文件栏底部浮动 Toast 避让偏移；
 * 2. 会话附件路径标题去噪与活会话构造；
 * 3. 左侧栏 Material 3 经典 Emphasized 曲线（零回弹、极速起跑、利落离场、甩动提速、RTL 对称、遮罩联动）；
 * 4. 语言精简为仅简体中文 + 英文。
 */
public final class UiExperiencePolishTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static boolean hasMethod(Class<?> cls, String name, Class<?>... params) {
        try { cls.getMethod(name, params); return true; }
        catch (NoSuchMethodException e) { return false; }
    }

    public static void main(String[] args) {
        testLanguageTrimToZhAndEnOnly();
        testArea1BottomToastGeometry();
        testArea2TitleDenoise();
        testArea4DrawerSpringPhysicsAndScrimBinding();
        testDialogDimFadeAndAgentStepSummaries();
        testTrashUiPolishAndTopbarSubtitleMetrics();
        System.out.println("PASS UiExperiencePolishTest (" + passed + " assertions)");
    }

    private static void testLanguageTrimToZhAndEnOnly() {
        check(SettingsGeneralModels.LANGUAGES.size() == 2,
            "LANGUAGES contains only zh and en (got " + SettingsGeneralModels.LANGUAGES.size() + ")");
        check("zh".equals(SettingsGeneralModels.LANGUAGES.get(0).code())
                && "en".equals(SettingsGeneralModels.LANGUAGES.get(1).code()),
            "LANGUAGES exact order is zh -> en");
        check("zh".equals(Tr.resolveEffectiveLanguage("zh", Locale.US))
                && "en".equals(Tr.resolveEffectiveLanguage("en", Locale.SIMPLIFIED_CHINESE))
                && "zh".equals(Tr.resolveEffectiveLanguage("auto", Locale.SIMPLIFIED_CHINESE))
                && "zh".equals(Tr.resolveEffectiveLanguage("auto", Locale.TRADITIONAL_CHINESE))
                && "en".equals(Tr.resolveEffectiveLanguage("auto", Locale.JAPANESE))
                && "en".equals(Tr.resolveEffectiveLanguage("auto", Locale.FRENCH)),
            "Tr.resolveEffectiveLanguage supports only zh and en with non-zh fallback to en");
        check("".equals(Tr.normalizeStoredPref("ja")) && "".equals(Tr.normalizeStoredPref("zh-Hant"))
                && "zh".equals(Tr.normalizeStoredPref("zh")) && "en".equals(Tr.normalizeStoredPref("en"))
                && "auto".equals(Tr.normalizeStoredPref("auto")),
            "Tr.normalizeStoredPref rejects removed languages and accepts auto/zh/en");
    }

    private static void testArea1BottomToastGeometry() {
        check(UiToast.computeBottomOffsetPx(0, 3f) == 192,
            "UiToast.computeBottomOffsetPx clears 64dp bottom footer bar at 3x density");
        check(UiToast.computeBottomOffsetPx(48, 3f) == 240,
            "UiToast.computeBottomOffsetPx adds system navigation bar inset above footer clearance");
        check(UiToast.computeBottomOffsetPx(-20, 0f) == 64,
            "UiToast.computeBottomOffsetPx safely clamps negative inset and zero density");
        check(hasMethod(UiToast.class, "showBottom", Context.class, NativeTheme.class, CharSequence.class),
            "UiToast.showBottom(Context, NativeTheme, CharSequence) public API exists");
        check(hasMethod(UiToast.class, "showBottom", Context.class, NativeTheme.class, CharSequence.class, long.class),
            "UiToast.showBottom(Context, NativeTheme, CharSequence, long) public API exists");
    }

    private static void testArea2TitleDenoise() {
        check("HachiNeo-UI体验优化清单.md".equals(SessionTitleHelper.denoiseTitle(
                "@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224072022-HachiNeo-UI体验优化清单.md")),
            "denoiseTitle strips internal path and 14-digit upload stamp for readable doc");
        check("图片附件".equals(SessionTitleHelper.denoiseTitle(
                "@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224072022-IMG_20261224_072022.jpg")),
            "denoiseTitle maps generic camera image filename to 图片附件");
        check("视频附件".equals(SessionTitleHelper.denoiseTitle(
                "@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224072022-Screen_Recording_123.mp4")),
            "denoiseTitle maps generic screen recording to 视频附件");
        check("音频附件".equals(SessionTitleHelper.denoiseTitle(
                "@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224072022-recording_01.m4a")),
            "denoiseTitle maps generic audio filename to 音频附件");
        check("帮我检查这个报错".equals(SessionTitleHelper.denoiseTitle(
                "@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224-IMG_01.png 帮我检查这个报错")),
            "denoiseTitle keeps user prompt text when message has attachment + text");
        check("图片 · 文件".equals(SessionTitleHelper.denoiseTitle(
                "@/data/user/0/ha.chi.neo/files/home/workspace/uploads/a.png @/data/user/0/ha.chi.neo/files/home/workspace/uploads/b.pdf")),
            "denoiseTitle summarizes mixed multi-attachment messages");
        check("优化首页动画性能".equals(SessionTitleHelper.denoiseTitle("优化首页动画性能")),
            "denoiseTitle leaves normal user titles completely untouched");

        LiveStatusModels.ActiveRunInfo live = new LiveStatusModels.ActiveRunInfo(
            "r1", "", "s-live", "@/data/user/0/ha.chi.neo/files/home/workspace/uploads/20261224072022-清单.md",
            "/ws", "", 5000L, false, false, "auto", List.of(), List.of());
        SessionSummary liveSum = SessionTitleHelper.fromLiveRun(live);
        check("清单.md".equals(liveSum.title()), "fromLiveRun denoises attachment path title");
    }

    private static void testArea4DrawerSpringPhysicsAndScrimBinding() {
        check(DrawerCurveAnim.OPEN_BASE_DURATION_MS == 250L
                && DrawerCurveAnim.CLOSE_BASE_DURATION_MS == 220L
                && DrawerCurveAnim.MIN_DURATION_MS == 120L,
            "DrawerCurveAnim uses pure Android Decelerate(1.5) durations (250ms open / 220ms close)");

        // 1. Android SDK 原生 DecelerateInterpolator(1.5f) = 1 - (1 - t)^3：严格单调、零过冲、纯平滑减速、首帧利落不闪跳
        float prev = 0f, prevStep = Float.MAX_VALUE;
        for (int i = 1; i <= 100; i++) {
            float y = DrawerCurveAnim.evalAndroidDecelerate(i / 100f);
            float step = y - prev;
            check(y >= prev - 1e-5f && y <= 1f + 1e-5f,
                "Android Decelerate(1.5) is strictly monotonic with zero overshoot at step " + i + ": " + y);
            check(step <= prevStep + 1e-4f,
                "Android Decelerate(1.5) decelerates smoothly without hesitation or speedup at step " + i);
            prev = y; prevStep = step;
        }
        float firstFrame = DrawerCurveAnim.evalAndroidDecelerate(16.67f / DrawerCurveAnim.OPEN_BASE_DURATION_MS);
        check(firstFrame > 0.14f && firstFrame < 0.24f,
            "Android Decelerate(1.5) first 60fps frame is crisp without teleporting (14%-24%): " + firstFrame);

        // 2. Google Material 2 官方原版进场/退场/屏内曲线严格单调零过冲
        prev = 0f;
        for (int i = 1; i <= 100; i++) {
            float y = DrawerCurveAnim.evalLinearOutSlowIn(i / 100f);
            check(y >= prev - 1e-5f && y <= 1f + 1e-5f,
                "Material 2 LinearOutSlowIn is strictly monotonic with zero overshoot at step " + i + ": " + y);
            prev = y;
        }
        prev = 0f;
        for (int i = 1; i <= 100; i++) {
            float y = DrawerCurveAnim.evalFastOutLinearIn(i / 100f);
            check(y >= prev - 1e-5f && y <= 1f + 1e-5f,
                "Material 2 FastOutLinearIn is strictly monotonic with zero overshoot at step " + i + ": " + y);
            prev = y;
        }
        prev = 0f;
        for (int i = 1; i <= 100; i++) {
            float y = DrawerCurveAnim.evalFastOutSlowIn(i / 100f);
            check(y >= prev - 1e-5f && y <= 1f + 1e-5f,
                "Material 2 FastOutSlowIn is strictly monotonic with zero overshoot at step " + i + ": " + y);
            prev = y;
        }
        check(DrawerCurveAnim.evalLinearOutSlowIn(0.3f) > 0.50f, "LinearOutSlowIn responds briskly at t=0.3");

        // 3. 剩余路程线性等比例缩时与防瞬移连贯验证
        float width = 900f;
        long fullOpenMs = DrawerCurveAnim.computeDurationMs(-width, 0f, width, 0f, true);
        long halfOpenMs = DrawerCurveAnim.computeDurationMs(-width * 0.5f, 0f, width, 0f, true);
        long tinyRevertMs = DrawerCurveAnim.computeDurationMs(-width * 0.84f, -width, width, 0f, false);
        check(fullOpenMs == DrawerCurveAnim.OPEN_BASE_DURATION_MS
                && halfOpenMs == 125L
                && tinyRevertMs == DrawerCurveAnim.MIN_DURATION_MS,
            "drawer duration scales linearly by remaining distance within [120ms, base]: full="
                + fullOpenMs + ", half=" + halfOpenMs + ", revert=" + tinyRevertMs);

        // 模拟从 20% 展开松手：首帧步长约 18.4%（严格 <24%，彻底杜绝旧版 50%+ 瞬移）
        long swipeOpenMs = DrawerCurveAnim.computeDurationMs(-width * 0.8f, 0f, width, 1900f, true);
        float swipeFirstJump = 0.8f * DrawerCurveAnim.evalAndroidDecelerate(16.67f / swipeOpenMs);
        check(swipeFirstJump > 0.14f && swipeFirstJump < 0.24f,
            "swipe-open release stays visually continuous (<24% first-frame step): " + swipeFirstJump);

        long fullCloseMs = DrawerCurveAnim.computeDurationMs(0f, -width, width, 0f, false);
        long partialCloseMs = DrawerCurveAnim.computeDurationMs(-300f, -width, width, -2500f, false);
        check(fullCloseMs == DrawerCurveAnim.CLOSE_BASE_DURATION_MS
                && partialCloseMs < fullCloseMs && partialCloseMs >= DrawerCurveAnim.MIN_DURATION_MS,
            "close settle scales cleanly with Android Decelerate(1.5): full=" + fullCloseMs + ", partial=" + partialCloseMs);

        // 5. LTR/RTL 位移夹紧 & 遮罩透明度逐帧绑定
        check(DrawerCurveAnim.clampDrawerX(25f, width, false) == 0f
                && DrawerCurveAnim.clampDrawerX(-1200f, width, false) == -width
                && DrawerCurveAnim.clampDrawerX(-25f, width, true) == 0f
                && DrawerCurveAnim.clampDrawerX(1200f, width, true) == width,
            "clampDrawerX keeps both LTR and RTL strictly inside [closed, open]");

        check(Math.abs(DrawerCurveAnim.computeScrimAlpha(0f, width) - 1f) < 1e-4f
                && Math.abs(DrawerCurveAnim.computeScrimAlpha(-width, width)) < 1e-4f
                && Math.abs(DrawerCurveAnim.computeScrimAlpha(-width * 0.5f, width) - 0.5f) < 1e-4f
                && Math.abs(DrawerCurveAnim.computeScrimAlpha(width * 0.25f, width) - 0.75f) < 1e-4f
                && Math.abs(DrawerCurveAnim.computeScrimAlpha(width, width)) < 1e-4f,
            "computeScrimAlpha binds alpha strictly to drawer translation progress for LTR & RTL");

        // 6. UiMotion 公开契约与纯血 Android / Material 2 原版曲线访问方法
        check(hasMethod(UiMotion.class, "androidDecelerate")
                && hasMethod(UiMotion.class, "linearOutSlowIn")
                && hasMethod(UiMotion.class, "fastOutLinearIn")
                && hasMethod(UiMotion.class, "fastOutSlowIn")
                && hasMethod(UiMotion.class, "cancelDrawerAnim", View.class, View.class)
                && hasMethod(UiMotion.class, "drawerSlideOut", View.class, View.class, boolean.class, float.class, Runnable.class)
                && hasMethod(UiMotion.class, "drawerSettle", View.class, View.class, boolean.class, boolean.class, float.class, float.class, Runnable.class),
            "UiMotion exposes pure Android/M2 easing getters, cancelDrawerAnim, explicit-width drawerSlideOut, and velocity-aware drawerSettle");

        // 7. UiOverlayAnim 居中弹窗 / 满屏弹窗 / 底部卡片 / 锚定菜单风格与几何参数契约
        int mp = ViewGroup.LayoutParams.MATCH_PARENT, wc = ViewGroup.LayoutParams.WRAP_CONTENT;
        check(UiOverlayAnim.resolveDialogStyle(Gravity.CENTER, wc, wc) == UiOverlayAnim.Style.DIALOG_CENTER
                && UiOverlayAnim.resolveDialogStyle(Gravity.NO_GRAVITY, mp, mp) == UiOverlayAnim.Style.DIALOG_FULL
                && UiOverlayAnim.resolveDialogStyle(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, mp, wc) == UiOverlayAnim.Style.BOTTOM_SHEET,
            "UiOverlayAnim distinguishes centered card, full-screen dialog, and bottom sheet cleanly");
        check(UiOverlayAnim.computeSheetStartY(100, 3f) == 168f
                && UiOverlayAnim.computeSheetStartY(600, 3f) == 600f
                && UiOverlayAnim.computeSheetStartY(1600, 3f) == 960f
                && UiOverlayAnim.computeSheetExitY(100, 3f) == 144f
                && UiOverlayAnim.computeSheetExitY(1600, 3f) == 840f,
            "UiOverlayAnim clamps bottom sheet slide distance within tactile bounds");
        check(UiOverlayAnim.enterDurationMs(UiOverlayAnim.Style.BOTTOM_SHEET) == 260L
                && UiOverlayAnim.exitDurationMs(UiOverlayAnim.Style.BOTTOM_SHEET) == 160L
                && UiOverlayAnim.enterDurationMs(UiOverlayAnim.Style.DIALOG_CENTER) == 220L
                && UiOverlayAnim.exitDurationMs(UiOverlayAnim.Style.DIALOG_CENTER) == 140L
                && UiOverlayAnim.enterDurationMs(UiOverlayAnim.Style.POPUP_UP) == 190L,
            "UiOverlayAnim uses snappy M3 Emphasized enter/exit timings");
        check(hasMethod(ThemeDialogHelper.class, "createDialog", Context.class, int.class)
                && hasMethod(ThemeDialogHelper.class, "dismissImmediately", Dialog.class)
                && hasMethod(ThemeDialogHelper.class, "setPopupDirection", PopupWindow.class, boolean.class)
                && hasMethod(UiOverlayAnim.class, "dismissImmediately", Dialog.class),
            "ThemeDialogHelper & UiOverlayAnim expose createDialog, dismissImmediately, and setPopupDirection hooks");
    }

    private static void testDialogDimFadeAndAgentStepSummaries() {
        check(UiDialogDimAnim.clampDim(-0.5f) == 0f
                && UiDialogDimAnim.clampDim(Float.NaN) == 0f
                && UiDialogDimAnim.clampDim(Float.POSITIVE_INFINITY) == 0f
                && Math.abs(UiDialogDimAnim.clampDim(0.6f) - 0.6f) < 1e-6f
                && UiDialogDimAnim.clampDim(2.0f) == 1f,
            "UiDialogDimAnim.clampDim bounds non-finite and out-of-range dim values into [0, 1]");
        int dimFlag = WindowManager.LayoutParams.FLAG_DIM_BEHIND;
        check(UiDialogDimAnim.shouldAnimateDim(dimFlag, 0.6f)
                && !UiDialogDimAnim.shouldAnimateDim(dimFlag, 0f)
                && !UiDialogDimAnim.shouldAnimateDim(0, 0.6f),
            "UiDialogDimAnim.shouldAnimateDim requires FLAG_DIM_BEHIND and positive dimAmount");
        check(!UiDialogDimAnim.shouldEmitDimStep(0.30f, 0.301f, 0.60f)
                && UiDialogDimAnim.shouldEmitDimStep(0.30f, 0.31f, 0.60f)
                && UiDialogDimAnim.shouldEmitDimStep(0.599f, 0.60f, 0.60f)
                && UiDialogDimAnim.shouldEmitDimStep(0.001f, 0f, 0f),
            "UiDialogDimAnim.shouldEmitDimStep filters micro-jitter while preserving exact endpoints");

        String stepsJson = "{\"items\":["
            + "{\"role\":\"tool_use\",\"id\":\"s1\",\"name\":\"generate_image\",\"input\":{\"ImageName\":\"anime4c_cheap_ad\",\"AspectRatio\":\"3:4\"}},"
            + "{\"role\":\"tool_result\",\"id\":\"s2\",\"ok\":false,\"text\":\"HTTP 503 No capacity\"},"
            + "{\"role\":\"tool_use\",\"id\":\"s3\",\"name\":\"send_message\",\"input\":{\"Recipient\":\"a62a5007\",\"Message\":\"failed\"}},"
            + "{\"role\":\"tool_use\",\"id\":\"s4\",\"name\":\"invoke_subagent\",\"input\":{\"Role\":\"Artist Solo\"}},"
            + "{\"role\":\"assistant\",\"id\":\"s5\",\"text\":\"Reported error.\"}"
            + "],\"more\":false}";
        List<DrawerModels.AgentStepItem> steps = DrawerCodec.parseAgentSteps(stepsJson);
        check(steps.size() == 5, "parseAgentSteps parses all 5 Antigravity subagent steps");
        check("anime4c_cheap_ad".equals(steps.get(0).summary()), "generate_image extracts ImageName as summary");
        check(!steps.get(1).ok() && "HTTP 503 No capacity".equals(steps.get(1).text()), "failed tool_result preserves ok=false and text");
        check("a62a5007".equals(steps.get(2).summary()), "send_message extracts Recipient as summary");
        check("Artist Solo".equals(steps.get(3).summary()), "invoke_subagent extracts Role as summary");
        check("assistant".equals(steps.get(4).role()) && "Reported error.".equals(steps.get(4).text()), "assistant final report is preserved");
    }

    private static void testTrashUiPolishAndTopbarSubtitleMetrics() {
        // 1. Trash layout & capsule button geometry
        check(TrashUiStyle.PAGE_SIDE_DP == 14 && TrashUiStyle.CARD_GAP_DP == 10
                && TrashUiStyle.CARD_CORNER_DP == 14f && TrashUiStyle.CARD_PAD_V_DP == 13
                && TrashUiStyle.CARD_PAD_H_DP == 15 && TrashUiStyle.TITLE_SP == 15f
                && TrashUiStyle.META_SP == 12.5f && TrashUiStyle.META_BTN_GAP_DP == 11,
            "TrashUiStyle card margins, padding, corner radius, and typography match spec");
        check(TrashUiStyle.BTN_HEIGHT_DP == 30 && TrashUiStyle.BTN_CORNER_DP == 999f
                && TrashUiStyle.BTN_PAD_H_DP == 14 && TrashUiStyle.BTN_TEXT_SP == 12.5f
                && TrashUiStyle.BTN_GAP_DP == 8 && TrashUiStyle.BTN_WEIGHT == 500,
            "TrashUiStyle pill button dimensions and medium weight match spec");

        // 2. Light palette (fog-blue x matte-red)
        TrashUiStyle.ButtonPalette lr = TrashUiStyle.buttonPalette(TrashUiStyle.ButtonVariant.RESTORE, false);
        TrashUiStyle.ButtonPalette lb = TrashUiStyle.buttonPalette(TrashUiStyle.ButtonVariant.BACK, false);
        TrashUiStyle.ButtonPalette ld = TrashUiStyle.buttonPalette(TrashUiStyle.ButtonVariant.DANGER, false);
        check(lr.fill() == 0xFFF5F8FC && lr.stroke() == 0xFFD4E1F0 && lr.text() == 0xFF325E99 && lr.pressedFill() != lr.fill(),
            "Light RESTORE pill uses fog-blue fill/border/text with distinct pressed state");
        check(lb.fill() == 0xFFFFFFFF && lb.stroke() == 0xFFD4E1F0 && lb.text() == 0xFF325E99 && lb.pressedFill() != lb.fill(),
            "Light BACK pill uses white fill with fog-blue border/text and pressed state");
        check(ld.fill() == 0xFFFFFFFF && ld.stroke() == 0xFFEDD9D8 && ld.text() == 0xFFB24640 && ld.pressedFill() != ld.fill(),
            "Light DANGER pill uses white fill with matte-red border/text and pressed state");

        // 3. Dark palette adaptation
        TrashUiStyle.ButtonPalette dr = TrashUiStyle.buttonPalette(TrashUiStyle.ButtonVariant.RESTORE, true);
        TrashUiStyle.ButtonPalette db = TrashUiStyle.buttonPalette(TrashUiStyle.ButtonVariant.BACK, true);
        TrashUiStyle.ButtonPalette dd = TrashUiStyle.buttonPalette(TrashUiStyle.ButtonVariant.DANGER, true);
        check(dr.fill() == 0x1F609BE6 && dr.stroke() == 0x4778AFF5 && dr.text() == 0xFF8CB8EE && dr.pressedFill() != dr.fill(),
            "Dark RESTORE pill uses translucent blue fill/stroke with #8CB8EE text");
        check(db.fill() == 0x00000000 && db.stroke() == 0x4778AFF5 && db.text() == 0xFF8CB8EE && db.pressedFill() != db.fill(),
            "Dark BACK pill uses transparent idle fill with blue stroke/text");
        check(dd.fill() == 0x00000000 && dd.stroke() == 0x4DE07670 && dd.text() == 0xFFE08680 && dd.pressedFill() != dd.fill(),
            "Dark DANGER pill uses transparent idle fill with translucent matte-red stroke and #E08680 text");

        // 4. Card & text tokens in light & dark skins
        ThemeTokens lightTok = ThemePalettes.forWebSkin("shise", "#4176E6", false, 1f, false);
        ThemeTokens darkTok = ThemePalettes.forWebSkin("shise", "#4176E6", true, 1f, false);
        check(TrashUiStyle.cardBgColor(lightTok, false) == 0xFFFFFFFF
                && TrashUiStyle.cardBorderColor(lightTok, false) == 0xFFEBEBEB
                && TrashUiStyle.titleColor(lightTok, false) == 0xFF191919
                && TrashUiStyle.metaColor(lightTok, false) == 0xFF8E8E8E
                && TrashUiStyle.dotColor(lightTok, false) == 0xFFCCCCCC,
            "Light trash card surface, border, title, meta, and middle-dot colors match spec");
        check(TrashUiStyle.cardBgColor(darkTok, true) != 0xFFFFFFFF
                && TrashUiStyle.cardBorderColor(darkTok, true) == darkTok.borderSubtle
                && TrashUiStyle.titleColor(darkTok, true) == darkTok.fg
                && TrashUiStyle.metaColor(darkTok, true) == darkTok.fg3Decor,
            "Dark trash card adapts cleanly to dark ThemeTokens");

        // 5. Topbar title/subtitle 2dp gap and 1.4 line-height anti-clipping
        check(NativeChatChrome.SUBTITLE_TOP_GAP_DP == 2
                && Math.abs(NativeChatChrome.SUBTITLE_LINE_HEIGHT_MULT - 1.4f) < 1e-5f,
            "NativeChatChrome topbar uses 2dp subtitle gap and 1.4 line-height multiplier");
        check(NativeChatChrome.computeLockedLineHeightPx(34, 34f, 32f, 1.4f) == 47,
            "computeLockedLineHeightPx expands tight font metrics to at least ceil(textSize * 1.4) + 2");
        check(NativeChatChrome.computeLockedLineHeightPx(52, 48f, 32f, 1.4f) == 54,
            "computeLockedLineHeightPx respects taller handwritten font metrics without clipping");

        // 6. Structural guard: SessionsPageView uses unified SessionsChipStrip below searchBox and hides it in TRASH mode,
        //    while SessionsListAdapter preserves the bordered two-line session card (time + clickable size pill) and TrashUiStyle
        try {
            String spv = Files.readString(Path.of("android/java/ha/chi/neo/ui/pages/SessionsPageView.java"), StandardCharsets.UTF_8);
            check(spv.contains("new SessionsChipStrip(")
                    && spv.contains("chipStrip.setVisibility(GONE)")
                    && !spv.contains("selectBtn")
                    && !spv.contains("trashBtn"),
                "SessionsPageView keeps unified SessionsChipStrip below searchBox and hides it in TRASH mode");
            String sla = Files.readString(Path.of("android/java/ha/chi/neo/ui/pages/SessionsListAdapter.java"), StandardCharsets.UTF_8);
            check(sla.contains("rowBg.setColor(rs.fillColor())")
                    && !sla.contains("sizeBg")
                    && sla.contains("SessionsPageLogic.formatStamp(")
                    && sla.contains("TrashUiStyle.applyCardChrome("),
                "SessionsListAdapter preserves white rounded two-line session cards with clean borderless size text alongside TrashUiStyle");
            String spd = Files.readString(Path.of("android/java/ha/chi/neo/ui/pages/SessionsPageDialogs.java"), StandardCharsets.UTF_8);
            check(spd.contains("TrashUiStyle.CONFIRM_DIALOG_WIDTH_DP")
                    && spd.contains("TrashUiStyle.hideDialogCloseButton(")
                    && spd.contains("TrashUiStyle.styleDialogButton("),
                "SessionsPageDialogs applies B1 compact confirm dialog width, hides redundant close X, and uses low-saturation pill buttons");
            check(spv.contains("NativeDrawerClient.purgeTrash(appCtx, targets, all), \"/api/trash/purge\", \"\""),
                "SessionsPageView suppresses redundant deleted toast after Trash purge");
            String overlay = Files.readString(Path.of("android/java/ha/chi/neo/ui/theme/UiOverlayAnim.java"), StandardCharsets.UTF_8);
            String toast = Files.readString(Path.of("android/java/ha/chi/neo/ui/theme/UiToast.java"), StandardCharsets.UTF_8);
            check(toast.contains("public static void unbindDialog(Dialog dialog)")
                    && overlay.contains("UiToast.unbindDialog(this)")
                    && overlay.contains("UiToast.unbindDialog(dlg)"),
                "UiOverlayAnim unbinds dismissing dialogs from UiToast immediately so toasts never flash inside dying windows");
            String fck = Files.readString(Path.of("android/java/ha/chi/neo/ui/widgets/FormControlsKit.java"), StandardCharsets.UTF_8);
            String tdh = Files.readString(Path.of("android/java/ha/chi/neo/ui/theme/ThemeDialogHelper.java"), StandardCharsets.UTF_8);
            check(fck.contains("sv.setVerticalScrollBarEnabled(false);")
                    && tdh.contains("v.setVerticalScrollBarEnabled(false);"),
                "Dialog ScrollViews disable vertical scrollbar chrome while keeping smooth touch scrolling");
            String ach = Files.readString(Path.of("android/java/ha/chi/neo/ui/widgets/AgentCardHelper.java"), StandardCharsets.UTF_8);
            String nwa = Files.readString(Path.of("android/java/ha/chi/neo/ui/shell/NativeWorkspaceActions.java"), StandardCharsets.UTF_8);
            check(!ach.contains("onAgentClick.onOpenAgent(")
                    && !nwa.contains("showAgentStepsDialog("),
                "Subagent cards no longer open raw tool-step popup dialogs on tap");
        } catch (Exception e) {
            throw new AssertionError("Failed to read UI polish sources: " + e.getMessage(), e);
        }

        // 7. Confirm dialog B1 low-saturation pill tokens (light & dark)
        check(TrashUiStyle.CONFIRM_DIALOG_WIDTH_DP == 360
                && TrashUiStyle.DLG_BTN_HEIGHT_DP == 32
                && TrashUiStyle.DLG_BTN_PAD_H_DP == 15
                && TrashUiStyle.DLG_BTN_TEXT_SP == 13f,
            "TrashUiStyle confirm dialog B1 button geometry matches approved preview");
        TrashUiStyle.ButtonPalette ldc = TrashUiStyle.dialogButtonPalette(TrashUiStyle.DialogButtonVariant.CANCEL, false);
        TrashUiStyle.ButtonPalette ldd = TrashUiStyle.dialogButtonPalette(TrashUiStyle.DialogButtonVariant.DANGER, false);
        TrashUiStyle.ButtonPalette ddc = TrashUiStyle.dialogButtonPalette(TrashUiStyle.DialogButtonVariant.CANCEL, true);
        TrashUiStyle.ButtonPalette ddd = TrashUiStyle.dialogButtonPalette(TrashUiStyle.DialogButtonVariant.DANGER, true);
        check(ldc.fill() == 0xFFFFFFFF && ldc.stroke() == 0xFFE2E2E2 && ldc.text() == 0xFF555555,
            "Light confirm dialog CANCEL uses soft gray-bordered pill");
        check(ldd.fill() == 0xFFFDF5F5 && ldd.stroke() == 0xFFE8C5C3 && ldd.text() == 0xFFB24640 && ldd.pressedFill() != ldd.fill(),
            "Light confirm dialog DANGER uses misty-red fill with thin matte-red border and #B24640 text");
        check(ddc.fill() == 0x00000000 && ddc.stroke() == 0xFF3A3F47 && ddc.text() == 0xFFC5CBD3,
            "Dark confirm dialog CANCEL adapts to dark muted border/text");
        check(ddd.fill() == 0x24E07670 && ddd.stroke() == 0x57E07670 && ddd.text() == 0xFFE6948E && ddd.pressedFill() != ddd.fill(),
            "Dark confirm dialog DANGER uses translucent matte-red fill/border with #E6948E text");
    }
}
