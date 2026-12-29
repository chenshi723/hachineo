package ha.chi.neo;

import ha.chi.neo.ui.chat.blocks.ParagraphBinder;
import ha.chi.neo.ui.chat.core.ChatAdapter;
import ha.chi.neo.ui.chat.core.ChatLightboxDialog;
import ha.chi.neo.ui.chat.core.ChatPaginationController;
import ha.chi.neo.ui.chat.core.LightboxZoomImageView;
import ha.chi.neo.ui.chat.core.SafeBlockBinder;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.UnknownBlock;
import ha.chi.neo.ui.theme.UiDialogDimAnim;
import ha.chi.neo.ui.widgets.BlockShellFrame;
import ha.chi.neo.ui.widgets.UserBubbleDrawable;
import ha.chi.neo.ui.widgets.UserBubbleHelper;

import java.util.List;

/**
 * 护栏 2：防爆舱复位与安全兜底单测（Tier-2，随 sh scripts/java-tests.sh 执行）。
 */
public final class P1SafeBinderTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        // 1. 开发版熔断 → 复用复位不污染下一项
        BlockShellFrame.CircuitState cs = new BlockShellFrame.CircuitState();
        cs.resetForBind(true);
        check(cs.contentVisible && !cs.fallbackVisible && !cs.devBadgeVisible && !cs.tripped, "resetForBind normal");

        cs.trip("code", "fallback code", true);
        check(!cs.contentVisible && cs.fallbackVisible && cs.devBadgeVisible && cs.tripped, "dev trip shows badge & fallback");
        check("[降级: code]".equals(cs.devBadgeText), "dev badge text exact");
        check("fallback code".equals(cs.fallbackText), "fallback text exact");

        // 模拟 ViewHolder 被复用到下一个健康块：resetForBind 必须完全清零残留降级态
        cs.resetForBind(true);
        check(cs.contentVisible && !cs.fallbackVisible && !cs.devBadgeVisible && !cs.tripped, "recycle reset clears contamination");
        check(cs.devBadgeText.isEmpty() && cs.fallbackText.isEmpty(), "recycle reset clears texts");

        // 2. 正式版熔断：隐藏红色开发角标，仅显低调纯文本兜底
        cs.trip("table", "col1 | col2", false);
        check(!cs.contentVisible && cs.fallbackVisible && !cs.devBadgeVisible && cs.tripped, "prod trip hides dev badge");

        // 3. null / 空文本兜底绝不为 null
        cs.trip(null, null, true);
        check("[unknown]".equals(cs.fallbackText) && "[降级: unknown]".equals(cs.devBadgeText), "null safe fallback");

        // 4. createContentView 失败（hasContent=false）：保持降级壳可见
        cs.resetForBind(false);
        check(!cs.contentVisible && cs.fallbackVisible && cs.tripped, "null content stays in fallback mode");

        // 5. SafeBlockBinder.safeFallbackText 防护
        check("[空块]".equals(SafeBlockBinder.safeFallbackText(null)), "safeFallbackText handles null");
        UnknownBlock unk = new UnknownBlock("u1", "m1", "assistant", "future_v9", "自定义兜底");
        check("自定义兜底".equals(SafeBlockBinder.safeFallbackText(unk)), "safeFallbackText UnknownBlock");
        ParagraphBlock pb = new ParagraphBlock("p1", "m1", "assistant", "list", 0, 0, "•", false, "条目正文", List.of());
        check("• 条目正文".equals(SafeBlockBinder.safeFallbackText(pb)), "safeFallbackText ParagraphBlock");

        // 6. Wave 1 (RC-6): SafeBlockBinder.shouldUsePayload 防爆舱熔断护盾
        check(SafeBlockBinder.shouldUsePayload(true, false, true), "payload allowed when not tripped & same block");
        check(!SafeBlockBinder.shouldUsePayload(false, false, true), "no payload -> full bind");
        check(!SafeBlockBinder.shouldUsePayload(true, true, true), "wasTripped -> must force full bind");
        check(!SafeBlockBinder.shouldUsePayload(true, false, false), "different blockId -> must force full bind");
        check(!SafeBlockBinder.shouldUsePayload(true, true, false), "tripped + different blockId -> full bind");

        // 7. Wave 1 (RC-5): FrameRate.parseValidRate 过滤 HyperOS 智能档代号与越界值
        check(FrameRate.parseValidRate("1") == 0, "HyperOS adaptive code 1 rejected");
        check(FrameRate.parseValidRate("0") == 0, "0 rejected");
        check(FrameRate.parseValidRate("-5") == 0, "negative rejected");
        check(FrameRate.parseValidRate("NaN") == 0, "NaN rejected");
        check(FrameRate.parseValidRate("Infinity") == 0, "Infinity rejected");
        check(FrameRate.parseValidRate("29.4") == 0, "below 30Hz rejected");
        check(FrameRate.parseValidRate("481") == 0, "above 480Hz rejected");
        check(FrameRate.parseValidRate(null) == 0 && FrameRate.parseValidRate("") == 0 && FrameRate.parseValidRate("bad") == 0, "null/empty/non-num rejected");
        check(FrameRate.parseValidRate("60") == 60, "60Hz accepted");
        check(FrameRate.parseValidRate("120.4") == 120, "120.4 rounded to 120");
        check(FrameRate.parseValidRate("144") == 144, "144Hz accepted");

        // 8. M2/Wave 4 纯静态契约：ParagraphBinder 用户气泡限宽（Web 85% 比例与 680dp / maxCap 封顶）
        check(ParagraphBinder.computeUserBubbleMaxWidthPx(1000, 2040) == 850, "85% of 1000 = 850");
        check(ParagraphBinder.computeUserBubbleMaxWidthPx(2580, 2040) == 2040, "capped at 680dp (2040px)");
        check(ParagraphBinder.computeUserBubbleMaxWidthPx(500, 2040) == 425, "narrow drawer width 425");
        check(ParagraphBinder.computeUserBubbleMaxWidthPx(0, 2040) == 1, "zero width clamped to 1");
        check(UserBubbleHelper.computeUserBubbleMaxWidthPx(1000, 2040) == 850, "UserBubbleHelper matches 85%");

        // 9. M2 纯静态契约：ChatLightboxDialog 顶栏 Insets 内边距与全屏遮罩暗度
        int[] lbPad = ChatLightboxDialog.computeLightboxTopBarPadding(48, 48, 36, 20, 96, 12);
        check(lbPad.length == 4 && lbPad[0] == 68 && lbPad[1] == 144 && lbPad[2] == 60 && lbPad[3] == 36, "lightbox topBar pad");
        int[] lbZero = ChatLightboxDialog.computeLightboxTopBarPadding(48, 48, 36, -5, -10, 0);
        check(lbZero[0] == 48 && lbZero[1] == 48 && lbZero[2] == 48 && lbZero[3] == 36, "lightbox negative insets clamped");
        check(ChatLightboxDialog.LIGHTBOX_BACKDROP_COLOR == 0xF0000000
                && Math.abs(ChatLightboxDialog.LIGHTBOX_BACKDROP_DIM - (240f / 255f)) < 1e-6f
                && UiDialogDimAnim.shouldAnimateDim(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND, ChatLightboxDialog.LIGHTBOX_BACKDROP_DIM),
            "lightbox backdrop color/dim matches 0xF0000000 and qualifies for in-window scrim");
        // 9b. LightboxZoomImageView 120Hz 慢速外扩缩放与边界夹紧纯数学契约
        float simScale = 1f;
        for (int i = 0; i < 30; i++) {
            simScale = LightboxZoomImageView.computeNextScale(simScale, 1.005f);
            check(!LightboxZoomImageView.shouldResetOnScale(simScale), "slow 120Hz pinch-out frame " + i + " must not reset");
        }
        check(simScale > 1.15f && simScale < 1.17f, "30 frames of 1.005x reaches ~1.16x smoothly");
        check(LightboxZoomImageView.shouldResetOnScale(1f)
                && LightboxZoomImageView.shouldSnapResetOnScaleEnd(1.005f)
                && !LightboxZoomImageView.shouldSnapResetOnScaleEnd(1.02f),
            "scale reset only snaps <=1.01 on scaleEnd, never mid-pinch");
        check(LightboxZoomImageView.computeNextScale(2f, Float.NaN) == 2f
                && LightboxZoomImageView.computeNextScale(2f, -1f) == 2f
                && LightboxZoomImageView.computeNextScale(2f, 5f) == 4f
                && LightboxZoomImageView.computeNextScale(2f, 0.2f) == 1f,
            "scale guards non-finite/negative factors and clamps to [1, 4]");
        check(LightboxZoomImageView.computePanClampDelta(180f, 1800f, 2400f) == 0f
                && LightboxZoomImageView.computePanClampDelta(-40f, 992f, 1080f) == 40f
                && LightboxZoomImageView.computePanClampDelta(120f, 1152f, 1080f) == -72f
                && LightboxZoomImageView.computePanClampDelta(35f, 2035f, 1080f) == -35f
                && LightboxZoomImageView.computePanClampDelta(-950f, 1050f, 1080f) == 30f
                && LightboxZoomImageView.computePanClampDelta(-200f, 1800f, 1080f) == 0f,
            "pan clamp is jump-free for asymmetric padding and prevents off-screen drag or edge gaps");

        // 9c. LightboxZoomImageView 双指抬起无缝接管单指平移（零跳变 + 活跃触点 ID 跟踪）
        check(LightboxZoomImageView.resolvePointerUpHandoffIndex(2, 0, true) == 1
                && LightboxZoomImageView.resolvePointerUpHandoffIndex(2, 1, true) == 0
                && LightboxZoomImageView.resolvePointerUpHandoffIndex(2, 0, false) == -1
                && LightboxZoomImageView.resolvePointerUpHandoffIndex(3, 0, true) == -1
                && LightboxZoomImageView.resolvePointerUpHandoffIndex(1, 0, true) == -1
                && LightboxZoomImageView.resolvePointerUpHandoffIndex(2, -1, true) == -1
                && LightboxZoomImageView.resolvePointerUpHandoffIndex(2, 2, true) == -1,
            "resolvePointerUpHandoffIndex hands off only on zoomed 2->1 pointer up");
        LightboxZoomImageView.PanState pan = new LightboxZoomImageView.PanState();
        float[] delta = new float[2];
        // 未缩放 DOWN -> 双指捏合放大 -> 抬起主指(idx=0) -> 剩余指(id=7)无缝零跳变接管平移
        pan.onDown(3, 300f, 400f, false);
        check(!pan.isDragging() && pan.activePointerId() == LightboxZoomImageView.PanState.INVALID_POINTER,
            "unzoomed DOWN does not start dragging");
        pan.onPointerDown();
        check(pan.onPointerUp(2, 0, 7, 820f, 610f, true)
                && pan.isDragging() && pan.activePointerId() == 7
                && pan.lastX() == 820f && pan.lastY() == 610f,
            "lifting pointer 0 after pinch hands off to surviving pointer 7");
        check(pan.onMove(0, 832f, 602f, false, delta) && delta[0] == 12f && delta[1] == -8f,
            "first MOVE after handoff produces exact zero-jump delta");
        // 已缩放单指平移 -> 第二指按下 -> 捏合移位 -> 抬起第二指(idx=1) -> 主指按新坐标重锚零跳变
        pan.onDown(5, 300f, 400f, true);
        check(pan.onMove(0, 315f, 420f, false, delta) && delta[0] == 15f && delta[1] == 20f,
            "single-finger zoomed pan tracks delta");
        pan.onPointerDown();
        check(!pan.isDragging() && !pan.onMove(0, 100f, 400f, false, delta),
            "ACTION_POINTER_DOWN suspends single-finger pan during pinch");
        check(pan.onPointerUp(2, 1, 5, 100f, 400f, true)
                && pan.onMove(0, 105f, 402f, false, delta) && delta[0] == 5f && delta[1] == 2f,
            "lifting second finger re-anchors surviving primary pointer to post-pinch position without jump");
        // 3 指 -> 2 指维持非单指拖移，2 指 -> 1 指才无缝接管；缩放回落 1x 则拒绝接管
        check(!pan.onPointerUp(3, 2, 5, 110f, 405f, true) && !pan.isDragging(),
            "3->2 pointer up keeps single-finger pan disabled while 2 fingers remain");
        check(pan.onPointerUp(2, 1, 5, 120f, 410f, true) && pan.isDragging(),
            "2->1 pointer up resumes single-finger pan");
        check(!pan.onMove(0, 150f, 440f, true, delta) && pan.lastX() == 120f && pan.lastY() == 410f,
            "scalingInProgress suppresses pan without corrupting anchor");
        check(!pan.onPointerUp(2, 0, 9, 200f, 200f, false) && !pan.isDragging(),
            "pointer up after snap-reset to 1x stays non-dragging");
        // 异常触点丢失 / NaN / INVALID_POINTER / UP 复位守卫
        pan.onDown(8, 250f, 350f, true);
        check(!pan.onMove(-1, Float.NaN, Float.NaN, false, delta)
                && !pan.isDragging() && pan.activePointerId() == LightboxZoomImageView.PanState.INVALID_POINTER,
            "missing active pointer index resets pan safely");
        pan.onDown(LightboxZoomImageView.PanState.INVALID_POINTER, 10f, 20f, true);
        check(!pan.isDragging(), "INVALID_POINTER DOWN rejected");
        pan.onDown(8, 10f, 20f, true);
        pan.reset();
        check(!pan.isDragging() && pan.activePointerId() == LightboxZoomImageView.PanState.INVALID_POINTER,
            "UP/CANCEL reset clears active pointer");

        // 9d. LightboxZoomImageView DoubleTapState（防 120Hz 慢拖误复位、异位连点误复位与 CANCEL 撤防）
        LightboxZoomImageView.DoubleTapState dt = new LightboxZoomImageView.DoubleTapState(24f, 240f);
        check(!dt.onDown(1000L, 500f, 500f) && dt.hasPendingTap(), "Tap 1 arms double-tap candidate");
        dt.onMove(503f, 502f); // tiny finger jitter <= touchSlop
        dt.onUp(503f, 502f);
        check(dt.hasPendingTap() && dt.onDown(1279L, 518f, 512f) && !dt.hasPendingTap(),
            "Tap 2 within 280ms and doubleTapSlop fires reset and clears state");
        check(!dt.onDown(1350L, 518f, 512f), "Tap 3 right after reset cannot chain-trigger");
        // 120Hz 慢速平移：12 帧每帧 +3px（单帧 < 4px，累计 36px > 24px touchSlop）必须撤防双击
        dt.reset();
        check(!dt.onDown(2000L, 500f, 500f), "slow pan 1 DOWN");
        for (int f = 1; f <= 12; f++) dt.onMove(500f + f * 3f, 500f);
        dt.onUp(536f, 500f);
        check(!dt.hasPendingTap() && !dt.onDown(2200L, 515f, 500f),
            "120Hz slow pan (3px/frame x 12 = 36px) disarms double-tap so quick next pan never resets zoom");
        // 异位连点：屏幕对角线两次快点不触发复位
        dt.reset();
        dt.onDown(3000L, 100f, 200f);
        dt.onUp(100f, 200f);
        check(!dt.onDown(3150L, 900f, 1400f) && dt.hasPendingTap(),
            "distant second tap beyond doubleTapSlop does not reset zoom");
        // 超时边界与时钟回退、CANCEL 撤防、ACTION_UP 越界与 NaN 防护
        dt.reset();
        dt.onDown(4000L, 300f, 300f);
        dt.onUp(300f, 300f);
        check(!dt.onDown(4280L, 300f, 300f), "exact 280ms timeout does not trigger double-tap");
        check(!dt.onDown(4100L, 300f, 300f), "backwards eventTime does not trigger double-tap");
        dt.reset();
        check(!dt.hasPendingTap() && !dt.onDown(4150L, 300f, 300f), "CANCEL reset disarms pending tap");
        dt.onUp(340f, 300f); // jumped 40px on UP
        check(!dt.hasPendingTap(), "ACTION_UP beyond touchSlop disarms pending tap");
        check(!dt.onDown(4200L, Float.NaN, 300f) && !dt.hasPendingTap(), "NaN coordinate rejected safely");

        // 9e. ChatLightboxDialog 手机横屏状态栏配置策略与标题栏动态限宽
        int land = android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        int port = android.content.res.Configuration.ORIENTATION_PORTRAIT;
        check(ChatLightboxDialog.shouldHideStatusBarForConfig(land, 411, false)
                && ChatLightboxDialog.shouldHideStatusBarForConfig(land, 499, false)
                && !ChatLightboxDialog.shouldHideStatusBarForConfig(land, 500, false)
                && !ChatLightboxDialog.shouldHideStatusBarForConfig(land, 720, false)
                && !ChatLightboxDialog.shouldHideStatusBarForConfig(land, 411, true)
                && !ChatLightboxDialog.shouldHideStatusBarForConfig(port, 411, false)
                && !ChatLightboxDialog.shouldHideStatusBarForConfig(land, 0, false)
                && !ChatLightboxDialog.shouldHideStatusBarForConfig(land, -10, false),
            "shouldHideStatusBarForConfig matches MainActivity.applyLandBars (phone landscape <500dp, non-multi-window)");
        check(ChatLightboxDialog.computeCaptionMaxWidth(2400, 120, 144, 540, 300) == 1111
                && ChatLightboxDialog.computeCaptionMaxWidth(1080, 0, 0, 540, 300) == 540
                && ChatLightboxDialog.computeCaptionMaxWidth(780, 0, 0, 540, 300) == 240
                && ChatLightboxDialog.computeCaptionMaxWidth(400, 0, 0, 540, 300) == 200
                && ChatLightboxDialog.computeCaptionMaxWidth(0, 0, 0, 540, 300) == 1,
            "computeCaptionMaxWidth adapts to rotation and narrow split-screen without clipping Share/Close");

        // 10. 自由选字长按浮层已移除，ChatSelectionOverlay 仅保留鼠/笔跨块拖选

        // 11. M2 纯静态契约：ChatAdapter 64ms 延迟清屏条件
        check(ChatAdapter.shouldDeferInitialClear(true, true, true), "defer only when loadingInitial+empty+hasExisting");
        check(!ChatAdapter.shouldDeferInitialClear(false, true, true), "no defer when loadingInitial=false");
        check(!ChatAdapter.shouldDeferInitialClear(true, false, true), "no defer when blocks non-empty");
        check(!ChatAdapter.shouldDeferInitialClear(true, true, false), "no defer when no existing items");

        // 12. M2 纯静态契约：ChatPaginationController 48dp 像素贴底判定
        check(ChatPaginationController.isNearBottomPx(3000, 1000, 1900, 144, true), "100px <= 144px threshold -> near bottom");
        check(ChatPaginationController.isNearBottomPx(3000, 1000, 1856, 144, true), "exact 144px boundary -> near bottom");
        check(!ChatPaginationController.isNearBottomPx(3000, 1000, 1855, 144, true), "145px > 144px threshold -> not near bottom");
        check(ChatPaginationController.isNearBottomPx(3000, 1000, 0, 144, false), "cannot scroll down -> near bottom");
        check(ChatPaginationController.isNearBottomPx(0, 1000, 0, 144, true), "empty range -> near bottom");

        // 13. Wave 4 纯静态契约：UserBubbleDrawable.BubbleConfig 8 参尾角与 RTL 脏检查
        UserBubbleDrawable.BubbleConfig bcfg = new UserBubbleDrawable.BubbleConfig();
        check(bcfg.update(0xFF111111, 0, 0f, 60f, 18f, false, false, false), "8-arg initial update true");
        check(!bcfg.update(0xFF111111, 0, 0f, 60f, 18f, false, false, false), "8-arg repeat update false");
        check(bcfg.update(0xFF111111, 0, 0f, 60f, 0f, false, false, false), "tailCornerPx change dirty");
        check(!bcfg.update(0xFF111111, 0, 0f, 60f, 0f, false, false, false), "tailCornerPx stabilized");
        check(bcfg.update(0xFF111111, 0, 0f, 60f, 0f, false, false, true), "rtl change dirty");
        check(!bcfg.update(0xFF111111, 0, 0f, 60f, 0f, false, false, true), "rtl stabilized");

        // 14. 引用/提示竖条两端半圆胶囊圆角契约
        check(Float.compare(UserBubbleHelper.computeQuoteBarCornerPx(10f, 9), 4.5f) == 0, "3x 9px bar -> 4.5px pill cap");
        check(Float.compare(UserBubbleHelper.computeQuoteBarCornerPx(10f, 8), 4.0f) == 0, "2.75x 8px bar -> 4.0px pill cap");
        check(Float.compare(UserBubbleHelper.computeQuoteBarCornerPx(0f, 9), 0f) == 0, "sharp skin cornerCardDp=0 -> 0px");
        check(Float.compare(UserBubbleHelper.computeQuoteBarCornerPx(10f, 0), 0f) == 0, "zero width -> 0px");

        System.out.println("PASS P1SafeBinderTest (" + passed + " assertions)");
    }
}
