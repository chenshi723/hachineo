package ha.chi.neo;

import ha.chi.neo.ui.chat.blocks.ParagraphBinder;
import ha.chi.neo.ui.chat.core.ChatAdapter;
import ha.chi.neo.ui.chat.core.ChatLightboxDialog;
import ha.chi.neo.ui.chat.core.ChatPaginationController;
import ha.chi.neo.ui.chat.core.SafeBlockBinder;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.UnknownBlock;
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

        // 9. M2 纯静态契约：ChatLightboxDialog 顶栏 Insets 内边距
        int[] lbPad = ChatLightboxDialog.computeLightboxTopBarPadding(48, 48, 36, 20, 96, 12);
        check(lbPad.length == 4 && lbPad[0] == 68 && lbPad[1] == 144 && lbPad[2] == 60 && lbPad[3] == 36, "lightbox topBar pad");
        int[] lbZero = ChatLightboxDialog.computeLightboxTopBarPadding(48, 48, 36, -5, -10, 0);
        check(lbZero[0] == 48 && lbZero[1] == 48 && lbZero[2] == 48 && lbZero[3] == 36, "lightbox negative insets clamped");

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
