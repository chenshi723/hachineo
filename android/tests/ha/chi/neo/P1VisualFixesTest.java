package ha.chi.neo;

import android.graphics.Bitmap;

import androidx.recyclerview.widget.ListUpdateCallback;

import ha.chi.neo.ui.chat.blocks.ParagraphBinder;
import ha.chi.neo.ui.chat.contract.BlockBindContext;
import ha.chi.neo.ui.chat.core.ChatAdapter;
import ha.chi.neo.ui.chat.core.ChatPaginationController;
import ha.chi.neo.ui.chat.core.ChatViewTypes;
import ha.chi.neo.ui.chat.core.PrependAwareUpdateCallback;
import ha.chi.neo.ui.model.CodeToken;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.MsgFooterBlock;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.shell.BannerDebounce;
import ha.chi.neo.ui.shell.NativeChatChrome;
import ha.chi.neo.ui.shell.NativeChatView;
import ha.chi.neo.ui.shell.NativeImageLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.BlockShellFrame;
import ha.chi.neo.ui.widgets.CodeBlockSlicer;
import ha.chi.neo.ui.widgets.CodeBlockView;
import ha.chi.neo.ui.widgets.EdgeFadeOverlay;
import ha.chi.neo.ui.widgets.ImageBlockView;
import ha.chi.neo.ui.widgets.IsolatedTextView;
import ha.chi.neo.ui.widgets.ParagraphGeometry;
import ha.chi.neo.ui.widgets.ParagraphTextView;
import ha.chi.neo.ui.widgets.RichTextFormatter;
import ha.chi.neo.ui.widgets.TableBlockView;
import ha.chi.neo.ui.widgets.ToolOutputPathSpanHelper;
import ha.chi.neo.ui.widgets.UserBubbleDrawable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * P1 视觉/交互/性能修复回归单测（Tier-2，随 sh scripts/java-tests.sh 执行）。
 * 覆盖 I1（边距保留与熔断）、I2（行号起始偏移）、I3（行内代码胶囊防重叠）、I4（本地链接分类）、I5（ARGB_8888）。
 */
public final class P1VisualFixesTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkClose(float actual, float expected, float eps, String msg) {
        if (Float.isNaN(actual) || Math.abs(actual - expected) > eps) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    public static void main(String[] args) {
        testI1BlockShellMarginsAndCircuit();
        testI2CodeBlockLogicalLineStarts();
        testI3ParagraphPillOverlaps();
        testI4LinkTargetClassification();
        testI5PreferredBitmapConfig();
        testM1LinkUnderlineY();
        testM2NativeImageLoaderSizingAndBudget();
        testM3UserBubbleGroupFlags();
        testM3BlockBindContextGroupFlags();
        testR1BannerDebounceStateMachine();
        testR1PrependCommitDecisionAndThreshold();
        testR2RichTextCacheAndFormattingPolicy();
        testR2ParagraphGeometryGuard();
        testR2ImageZeroRelayoutHelpers();
        testR1TableViewportAndColumnSizing();
        testR2SessionOpenAndChromeGuards();
        testR3Chain3ARichTextPrewarmPolicy();
        testR3Chain3BParagraphGeometry();
        testR3Chain3CViewTypeAndMarginGuard();
        testR3Chain3DIsolatedTextViewRelayoutGate();
        testR3Chain3EPrependCallbackAndUserBubbleFlags();
        testM1ThemeContrastAndAlertDialog();
        testM1EdgeFadeOverlayColorAndConstants();
        testM1CodeBlockSlicer120Lines();
        testAdversarialToolOutputPathSpans();
        testR2B03LinkActionExactPathCompat();

        System.out.println("PASS P1VisualFixesTest (" + passed + " assertions)");
    }

    private static void testI1BlockShellMarginsAndCircuit() {
        int[] cardMargins = BlockShellFrame.resolveContentMargins(true, 14, 6, 14, 6);
        check(Arrays.equals(cardMargins, new int[] { 14, 6, 14, 6 }),
            "resolveContentMargins preserves card margins (14,6,14,6)");

        int[] toolMargins = BlockShellFrame.resolveContentMargins(true, 14, 5, 14, 5);
        check(Arrays.equals(toolMargins, new int[] { 14, 5, 14, 5 }),
            "resolveContentMargins preserves tool group margins (14,5,14,5)");

        int[] noMargins = BlockShellFrame.resolveContentMargins(false, 14, 6, 14, 6);
        check(Arrays.equals(noMargins, new int[] { 0, 0, 0, 0 }),
            "resolveContentMargins zeroes null/non-margin layout params");

        int[] explicitZero = BlockShellFrame.resolveContentMargins(true, 0, 0, 0, 0);
        check(Arrays.equals(explicitZero, new int[] { 0, 0, 0, 0 }),
            "resolveContentMargins handles explicit zero margins");

        BlockShellFrame.CircuitState cs = new BlockShellFrame.CircuitState();
        cs.resetForBind(true);
        check(!cs.tripped && cs.contentVisible && !cs.fallbackVisible && !cs.devBadgeVisible,
            "CircuitState resetForBind(true) healthy state");

        cs.trip("image", "本机读不到图片：/sdcard/a.jpg", true);
        check(cs.tripped && !cs.contentVisible && cs.fallbackVisible && cs.devBadgeVisible,
            "CircuitState trip(dev) activates fallback and badge");
        check("[降级: image]".equals(cs.devBadgeText), "CircuitState devBadgeText matches");
        check("本机读不到图片：/sdcard/a.jpg".equals(cs.fallbackText), "CircuitState fallbackText matches");

        cs.resetForBind(true);
        check(!cs.tripped && cs.contentVisible && !cs.fallbackVisible && !cs.devBadgeVisible,
            "CircuitState resetForBind(true) clears prior trip");
        check(cs.fallbackText.isEmpty() && cs.devBadgeText.isEmpty(),
            "CircuitState resetForBind clears texts");

        cs.trip("code", "", false);
        check(cs.tripped && cs.fallbackVisible && !cs.devBadgeVisible && "[code]".equals(cs.fallbackText),
            "CircuitState prod trip hides dev badge and synthesizes [code] fallback");

        cs.resetForBind(false);
        check(cs.tripped && !cs.contentVisible && cs.fallbackVisible,
            "CircuitState resetForBind(false) stays tripped without content");
    }

    private static void testI2CodeBlockLogicalLineStarts() {
        check(Arrays.equals(CodeBlockView.computeLogicalLineStarts(null), new int[] { 0 }),
            "null code -> [0]");
        check(Arrays.equals(CodeBlockView.computeLogicalLineStarts(""), new int[] { 0 }),
            "empty code -> [0]");
        check(Arrays.equals(CodeBlockView.computeLogicalLineStarts("single line"), new int[] { 0 }),
            "single line without newline -> [0]");
        check(Arrays.equals(CodeBlockView.computeLogicalLineStarts("a\nb\n"), new int[] { 0, 2, 4 }),
            "trailing newline -> [0, 2, 4]");
        check(Arrays.equals(CodeBlockView.computeLogicalLineStarts("\n\n\n"), new int[] { 0, 1, 2, 3 }),
            "consecutive empty lines -> [0, 1, 2, 3]");

        // 复现录屏 sec_11.png / sec_33.png 中 13 行含中文与 ⚠️ 警示符的 text 代码块（含第 12 空行与第 13 行 ⚠️ 隐私说明）
        String recording13Lines = String.join("\n",
            "黄河之滨，古风新韵，一镜穿越千年！",
            "00:00 航拍开场：黄河大峡谷晨雾与金色浪涛",
            "00:18 实景转场：古村石阶、青砖飞檐与老槐树",
            "00:35 人文特写：非遗传承人手工制陶与剪纸",
            "00:52 地理定位：沿河古渡口遗址与后院 30 米实景对照",
            "01:10 延时摄影：黄昏落日与灯笼渐亮",
            "01:28 航拍拉升：夜景灯光勾勒河湾轮廓",
            "01:45 美食片段：黄河鲤鱼与手工面制作",
            "02:02 访谈切片：老船工口述渡口往事",
            "02:20 结尾彩蛋：4K 实景照对比与拍摄参数表",
            "标签：#黄河 #人文地理 #航拍 #4K",
            "",
            "⚠️ 隐私说明：本片段已隐去门牌与车牌信息 🎬"
        );
        int[] starts = CodeBlockView.computeLogicalLineStarts(recording13Lines);
        check(starts.length == 13, "recording 13-line block produces 13 line starts");
        check(starts[0] == 0, "line 1 starts at 0");
        check(recording13Lines.substring(starts[11], starts[12]).equals("\n"),
            "line 12 is blank line before line 13");
        check(recording13Lines.startsWith("⚠️ 隐私说明：本片段已隐去门牌与车牌信息 🎬", starts[12]),
            "line 13 start offset aligns exactly with ⚠️ 隐私说明");
        for (int i = 1; i < starts.length; i++) {
            check(starts[i] > starts[i - 1], "line starts strictly increasing at line " + (i + 1));
            check(recording13Lines.charAt(starts[i] - 1) == '\n',
                "preceding char of line " + (i + 1) + " is newline");
        }
    }

    private static void testI3ParagraphPillOverlaps() {
        // 1. 边界安全（null / 不足两个胶囊）
        ParagraphTextView.resolvePillOverlaps(null, 8, 3f);
        float[] single = new float[] { 10f, 0f, 50f, 20f };
        ParagraphTextView.resolvePillOverlaps(single, 4, 3f);
        checkClose(single[2], 50f, 0.001f, "single pill untouched");

        // 2. 相邻单空格胶囊（如 `1080×1920` `30fps` `26 MB`）重叠裁剪
        float minGap = 3.75f;
        float[] adjacent = new float[] {
            10f, 2f, 96f, 28f,     // pill 0
            91f, 2f, 146f, 28f,    // pill 1 overlaps pill 0 by 5px
            141f, 2f, 198f, 28f    // pill 2 overlaps pill 1 by 5px
        };
        ParagraphTextView.resolvePillOverlaps(adjacent, adjacent.length, minGap);
        check(adjacent[2] <= adjacent[4] - minGap + 0.01f,
            "pill 0 right separated from pill 1 left by >= minGap");
        check(adjacent[6] <= adjacent[8] - minGap + 0.01f,
            "pill 1 right separated from pill 2 left by >= minGap");
        check(adjacent[2] > adjacent[0] && adjacent[6] > adjacent[4] && adjacent[10] > adjacent[8],
            "all adjacent pills keep positive width");

        // 3. 零间距胶囊（right == nextLeft）被干净拉开至 >= minGap
        float[] zeroGap = new float[] {
            10f, 4f, 60f, 24f,
            60f, 4f, 110f, 24f
        };
        ParagraphTextView.resolvePillOverlaps(zeroGap, zeroGap.length, 4f);
        checkClose(zeroGap[2], 58f, 0.01f, "zero-gap left pill trimmed by half gap");
        checkClose(zeroGap[4], 62f, 0.01f, "zero-gap right pill shifted by half gap");
        check(zeroGap[4] - zeroGap[2] >= 4f - 0.01f, "zero-gap pills separated by minGap");

        // 4. BiDi 从右向左顺序（rects[0..3] 在 rects[4..7] 右侧）
        float[] bidi = new float[] {
            100f, 0f, 160f, 24f,   // visual right pill stored first
            40f, 0f, 105f, 24f     // visual left pill stored second
        };
        ParagraphTextView.resolvePillOverlaps(bidi, bidi.length, 4f);
        check(bidi[6] <= bidi[0] - 4f + 0.01f,
            "BiDi visual-left pill right edge separated from visual-right pill left edge");
        checkClose(bidi[2], 160f, 0.01f, "BiDi visual-right outer edge untouched");
        checkClose(bidi[4], 40f, 0.01f, "BiDi visual-left outer edge untouched");

        // 5. 多行不重叠胶囊（垂直不重叠，或仅 1px 接边）完全不被改动
        float[] multiLine = new float[] {
            10f, 0f, 120f, 24f,
            10f, 23.5f, 120f, 48f, // vertical overlap = 0.5f <= 1f -> untouched
            10f, 52f, 120f, 76f
        };
        float[] expectedMulti = Arrays.copyOf(multiLine, multiLine.length);
        ParagraphTextView.resolvePillOverlaps(multiLine, multiLine.length, 6f);
        check(Arrays.equals(multiLine, expectedMulti),
            "non-overlapping multi-line pill rects left untouched");

        // 6. 极窄退化胶囊大幅重叠时，左右边界不发生倒挂（left < right）
        float[] degenerate = new float[] {
            10f, 0f, 12f, 20f,     // 2px wide
            10.5f, 0f, 12.5f, 20f  // heavily overlapping 2px wide
        };
        ParagraphTextView.resolvePillOverlaps(degenerate, degenerate.length, 6f);
        check(degenerate[2] >= degenerate[0] && degenerate[6] >= degenerate[4],
            "degenerate narrow pills never invert left > right");
        check(!Float.isNaN(degenerate[2]) && !Float.isNaN(degenerate[4]),
            "degenerate narrow pills remain finite");
    }

    private static void testI4LinkTargetClassification() {
        // 外部链接与大小写 scheme
        NativeChatView.LinkAction https = NativeChatView.classifyLinkTarget("https://www.bilibili.com/video/BV1xx?p=1");
        check(https.kind() == NativeChatView.LinkKind.EXTERNAL
                && "https://www.bilibili.com/video/BV1xx?p=1".equals(https.target()),
            "https:// classified as EXTERNAL");

        NativeChatView.LinkAction http = NativeChatView.classifyLinkTarget("http://example.com/test");
        check(http.kind() == NativeChatView.LinkKind.EXTERNAL
                && "http://example.com/test".equals(http.target()),
            "http:// classified as EXTERNAL");

        NativeChatView.LinkAction mailto = NativeChatView.classifyLinkTarget("mailto:test@example.com");
        check(mailto.kind() == NativeChatView.LinkKind.EXTERNAL
                && "mailto:test@example.com".equals(mailto.target()),
            "mailto: classified as EXTERNAL");

        NativeChatView.LinkAction upperHttps = NativeChatView.classifyLinkTarget("HTTPS://Example.COM/Path");
        check(upperHttps.kind() == NativeChatView.LinkKind.EXTERNAL, "HTTPS:// uppercase classified as EXTERNAL");

        NativeChatView.LinkAction upperHttp = NativeChatView.classifyLinkTarget("HTTP://example.com");
        check(upperHttp.kind() == NativeChatView.LinkKind.EXTERNAL, "HTTP:// uppercase classified as EXTERNAL");

        NativeChatView.LinkAction upperMail = NativeChatView.classifyLinkTarget("MailTo:User@Example.com");
        check(upperMail.kind() == NativeChatView.LinkKind.EXTERNAL, "MailTo: mixed-case classified as EXTERNAL");

        // 本地图片（含扩展名大小写、query/fragment 剥离、多格式）
        NativeChatView.LinkAction jpg = NativeChatView.classifyLinkTarget("/path/a.jpg");
        check(jpg.kind() == NativeChatView.LinkKind.LOCAL_IMAGE && "/path/a.jpg".equals(jpg.target()),
            "/path/a.jpg classified as LOCAL_IMAGE");

        NativeChatView.LinkAction upperPng = NativeChatView.classifyLinkTarget("/path/a.PNG?t=123#frag");
        check(upperPng.kind() == NativeChatView.LinkKind.LOCAL_IMAGE && "/path/a.PNG".equals(upperPng.target()),
            "/path/a.PNG?t=123#frag strips query/fragment -> LOCAL_IMAGE");

        NativeChatView.LinkAction webp = NativeChatView.classifyLinkTarget("/path/a.webp");
        check(webp.kind() == NativeChatView.LinkKind.LOCAL_IMAGE && "/path/a.webp".equals(webp.target()),
            "/path/a.webp classified as LOCAL_IMAGE");

        NativeChatView.LinkAction avif = NativeChatView.classifyLinkTarget("/path/a.avif");
        check(avif.kind() == NativeChatView.LinkKind.LOCAL_IMAGE, "/path/a.avif classified as LOCAL_IMAGE");

        NativeChatView.LinkAction fileImg = NativeChatView.classifyLinkTarget("file:///sdcard/dir%20name/pic.jpeg?x=1");
        check(fileImg.kind() == NativeChatView.LinkKind.LOCAL_IMAGE
                && "/sdcard/dir name/pic.jpeg".equals(fileImg.target()),
            "file:///sdcard/dir%20name/pic.jpeg?x=1 decodes UTF-8 and strips query");

        NativeChatView.LinkAction upperFileImg = NativeChatView.classifyLinkTarget("FILE:///sdcard/%E4%B8%AD%E6%96%87/shot.GIF#view");
        check(upperFileImg.kind() == NativeChatView.LinkKind.LOCAL_IMAGE
                && "/sdcard/中文/shot.GIF".equals(upperFileImg.target()),
            "FILE:// uppercase with UTF-8 percent-encoding classified as LOCAL_IMAGE");

        // 本地文件 / 目录
        NativeChatView.LinkAction filePy = NativeChatView.classifyLinkTarget("file://localhost/tmp/file%201.py");
        check(filePy.kind() == NativeChatView.LinkKind.LOCAL_FILE
                && "/tmp/file 1.py".equals(filePy.target()),
            "file://localhost/tmp/file%201.py decoded -> LOCAL_FILE");

        NativeChatView.LinkAction dirLink = NativeChatView.classifyLinkTarget("/dir/weizhuang-compare");
        check(dirLink.kind() == NativeChatView.LinkKind.LOCAL_FILE
                && "/dir/weizhuang-compare".equals(dirLink.target()),
            "/dir/weizhuang-compare -> LOCAL_FILE");

        NativeChatView.LinkAction scriptSection = NativeChatView.classifyLinkTarget("/path/bili_upload.py?raw=1#section");
        check(scriptSection.kind() == NativeChatView.LinkKind.LOCAL_FILE
                && "/path/bili_upload.py".equals(scriptSection.target()),
            "/path/bili_upload.py?raw=1#section strips query and non-line fragment -> LOCAL_FILE");

        NativeChatView.LinkAction scriptLine = NativeChatView.classifyLinkTarget("/path/bili_upload.py?raw=1#L10");
        check(scriptLine.kind() == NativeChatView.LinkKind.LOCAL_FILE
                && "/path/bili_upload.py:10".equals(scriptLine.target()),
            "/path/bili_upload.py?raw=1#L10 preserves #L10 -> /path/bili_upload.py:10");

        NativeChatView.LinkAction hashRange = NativeChatView.classifyLinkTarget("file:///sdcard/notes.md#L10-L20");
        check(hashRange.kind() == NativeChatView.LinkKind.LOCAL_FILE
                && "/sdcard/notes.md:10".equals(hashRange.target()),
            "file:///sdcard/notes.md#L10-L20 preserves line 10 -> /sdcard/notes.md:10");

        NativeChatView.LinkAction hashHeading = NativeChatView.classifyLinkTarget("file:///sdcard/notes.md#heading");
        check(hashHeading.kind() == NativeChatView.LinkKind.LOCAL_FILE
                && "/sdcard/notes.md".equals(hashHeading.target()),
            "file:///sdcard/notes.md#heading strips non-line fragment -> /sdcard/notes.md");

        NativeChatView.LinkAction colonLine = NativeChatView.classifyLinkTarget("/sdcard/MainActivity.java:2000:12");
        check(colonLine.kind() == NativeChatView.LinkKind.LOCAL_FILE
                && "/sdcard/MainActivity.java:2000".equals(colonLine.target()),
            "/sdcard/MainActivity.java:2000:12 preserves line 2000");

        // 空值与不支持 scheme
        NativeChatView.LinkAction empty = NativeChatView.classifyLinkTarget("");
        check(empty.kind() == NativeChatView.LinkKind.UNSUPPORTED && "".equals(empty.target()),
            "empty string -> UNSUPPORTED");

        NativeChatView.LinkAction nil = NativeChatView.classifyLinkTarget(null);
        check(nil.kind() == NativeChatView.LinkKind.UNSUPPORTED && "".equals(nil.target()),
            "null -> UNSUPPORTED");

        NativeChatView.LinkAction js = NativeChatView.classifyLinkTarget("javascript:alert(1)");
        check(js.kind() == NativeChatView.LinkKind.UNSUPPORTED
                && "javascript:alert(1)".equals(js.target()),
            "javascript:alert(1) -> UNSUPPORTED");
    }

    private static void testI5PreferredBitmapConfig() {
        Bitmap.Config cfg = NativeImageLoader.preferredBitmapConfig();
        check(cfg == Bitmap.Config.ARGB_8888, "preferredBitmapConfig is ARGB_8888");
        check(cfg != Bitmap.Config.RGB_565, "preferredBitmapConfig is not RGB_565");
    }

    private static void testM1LinkUnderlineY() {
        // 1. 常规行：descent * 0.42f 大于 minOffsetPx，且远高于 lineBottom 安全边界
        float normal = ParagraphTextView.computeLinkUnderlineY(40, 56, 14, 5.0f, 2.75f);
        checkClose(normal, 40f + 14f * 0.42f, 0.001f,
            "normal line uses descent * 0.42 when larger than minOffsetPx");
        check(normal + 2.75f * 0.5f <= 56f + 0.001f,
            "normal line underline stroke stays within lineBottom");

        // 2. minOffsetPx 占主导（descent 较小时保底 2dp 偏移）
        float minOffset = ParagraphTextView.computeLinkUnderlineY(40, 56, 6, 5.0f, 2.75f);
        checkClose(minOffset, 45.0f, 0.001f,
            "normal line respects minOffsetPx when descent*0.42 is smaller");

        // 3. 末行 includeFontPadding=false：lineBottom 贴近基线，必须按 strokeWidth/2 安全钳位不裁切
        float lastLine = ParagraphTextView.computeLinkUnderlineY(40, 45, 12, 5.0f, 2.75f);
        float expectedMaxSafe = 45f - 2.75f * 0.5f;
        checkClose(lastLine, expectedMaxSafe, 0.001f,
            "last line with includeFontPadding=false clamps to lineBottom - strokeWidth*0.5");
        check(lastLine + 2.75f * 0.5f <= 45f + 0.001f,
            "last line stroke bottom never exceeds lineBottom");
        check(lastLine >= 40f, "clamped underline never goes above baseline");

        // 4. 极细线宽下钳位保底 0.5f 边距（maxSafeY = lineBottom - max(0.5f, strokeWidthPx * 0.5f)）
        float thinStroke = ParagraphTextView.computeLinkUnderlineY(40, 43, 12, 5.0f, 0.2f);
        checkClose(thinStroke, 42.5f, 0.001f,
            "thin stroke clamps using 0.5f minimum half-stroke guard");

        // 5. 极大线宽导致 maxSafeY < baseline 时，底线夹回 baseline 不倒挂
        float thickStroke = ParagraphTextView.computeLinkUnderlineY(40, 41, 10, 4.0f, 6.0f);
        checkClose(thickStroke, 40.0f, 0.001f,
            "excessive stroke clamps back to baseline instead of going above baseline");

        // 6. descent = 0 与负 descent 边界
        float zeroDescent = ParagraphTextView.computeLinkUnderlineY(30, 44, 0, 4.0f, 2.0f);
        checkClose(zeroDescent, 34.0f, 0.001f, "zero descent falls back to minOffsetPx");

        float negDescent = ParagraphTextView.computeLinkUnderlineY(30, 44, -8, 4.0f, 2.0f);
        checkClose(negDescent, 34.0f, 0.001f, "negative descent clamped at 0 uses minOffsetPx");

        float negDescentZeroOffset = ParagraphTextView.computeLinkUnderlineY(30, 44, -8, 0.0f, 2.0f);
        checkClose(negDescentZeroOffset, 30.0f, 0.001f,
            "negative descent with zero minOffsetPx stays at baseline");
    }

    private static void testM2NativeImageLoaderSizingAndBudget() {
        final int mb = 1024 * 1024;

        // 1. computeCacheBudgetBytes: 32MB 下限、64MB 上限、maxHeap/6 动态缩放与 <=0 兜底
        check(NativeImageLoader.computeCacheBudgetBytes(0L) == 32 * mb, "budget <=0 fallback (0) -> 32MB");
        check(NativeImageLoader.computeCacheBudgetBytes(-1L) == 32 * mb, "budget <=0 fallback (-1) -> 32MB");
        check(NativeImageLoader.computeCacheBudgetBytes(Long.MIN_VALUE) == 32 * mb,
            "budget Long.MIN_VALUE -> 32MB");
        check(NativeImageLoader.computeCacheBudgetBytes(128L * mb) == 32 * mb,
            "budget 128MB heap floored to 32MB");
        check(NativeImageLoader.computeCacheBudgetBytes(192L * mb) == 32 * mb,
            "budget 192MB heap -> exact 32MB");
        check(NativeImageLoader.computeCacheBudgetBytes(240L * mb) == 40 * mb,
            "budget 240MB heap -> 40MB (maxHeap/6)");
        check(NativeImageLoader.computeCacheBudgetBytes(384L * mb) == 64 * mb,
            "budget 384MB heap -> exact 64MB");
        check(NativeImageLoader.computeCacheBudgetBytes(512L * mb) == 64 * mb,
            "budget 512MB heap capped at 64MB");
        check(NativeImageLoader.computeCacheBudgetBytes(Long.MAX_VALUE) == 64 * mb,
            "budget Long.MAX_VALUE capped at 64MB");

        // 2. computeScaledDimensions: 横图、竖图、12MP、小图不放大、<=0 边界
        check(Arrays.equals(NativeImageLoader.computeScaledDimensions(4000, 2000, 1000, 1000), new int[] { 1000, 500 }),
            "landscape 4000x2000 into 1000x1000 -> 1000x500");
        check(Arrays.equals(NativeImageLoader.computeScaledDimensions(2000, 4000, 1000, 1000), new int[] { 500, 1000 }),
            "portrait 2000x4000 into 1000x1000 -> 500x1000");
        check(Arrays.equals(NativeImageLoader.computeScaledDimensions(4000, 3000, 1200, 1200), new int[] { 1200, 900 }),
            "12MP 4000x3000 into 1200x1200 -> 1200x900");
        check(Arrays.equals(NativeImageLoader.computeScaledDimensions(4000, 3000, 1600, 900), new int[] { 1200, 900 }),
            "12MP 4000x3000 into 1600x900 fits height -> 1200x900");
        check(Arrays.equals(NativeImageLoader.computeScaledDimensions(320, 240, 1200, 1200), new int[] { 320, 240 }),
            "small image 320x240 is never upscaled");
        check(Arrays.equals(NativeImageLoader.computeScaledDimensions(1000, 800, 1000, 800), new int[] { 1000, 800 }),
            "exact fit image kept unchanged");
        check(Arrays.equals(NativeImageLoader.computeScaledDimensions(0, 500, 1000, 1000), new int[] { 1, 500 }),
            "zero outW clamped to >=1");
        check(Arrays.equals(NativeImageLoader.computeScaledDimensions(800, 600, 0, 1000), new int[] { 800, 600 }),
            "zero reqW returns original >=1 dimensions");
        check(Arrays.equals(NativeImageLoader.computeScaledDimensions(-10, -20, -5, -5), new int[] { 1, 1 }),
            "all negative dimensions clamp to 1x1");

        // 3. computeFitSampleSize: 2 的幂次采样 + 全景/超长图单轴边界
        check(NativeImageLoader.computeFitSampleSize(1000, 1000, 1000, 1000) == 1,
            "1000x1000 target 1000x1000 -> sampleSize 1");
        check(NativeImageLoader.computeFitSampleSize(2000, 2000, 1000, 1000) == 2,
            "2000x2000 target 1000x1000 -> sampleSize 2");
        check(NativeImageLoader.computeFitSampleSize(4000, 3000, 1000, 750) == 4,
            "12MP 4000x3000 target 1000x750 -> sampleSize 4");
        check(NativeImageLoader.computeFitSampleSize(6000, 1000, 1200, 200) == 4,
            "panorama 6000x1000 with scaled target 1200x200 -> sampleSize 4");
        check(NativeImageLoader.computeFitSampleSize(6000, 800, 1200, 1200) == 1,
            "panorama 6000x800 against square 1200x1200 hits height single-axis guard -> sampleSize 1");
        check(NativeImageLoader.computeFitSampleSize(1000, 6000, 250, 1500) == 4,
            "tall 1000x6000 target 250x1500 -> sampleSize 4");
        check(NativeImageLoader.computeFitSampleSize(800, 6000, 1200, 1200) == 1,
            "tall 800x6000 against square 1200x1200 hits width single-axis guard -> sampleSize 1");
        check(NativeImageLoader.computeFitSampleSize(0, 1000, 500, 500) == 1,
            "non-positive outW -> sampleSize 1");
        check(NativeImageLoader.computeFitSampleSize(4000, 3000, 0, 500) == 1,
            "non-positive targetW -> sampleSize 1");
        int samplePow2 = NativeImageLoader.computeFitSampleSize(8000, 6000, 500, 375);
        check(samplePow2 >= 1 && (samplePow2 & (samplePow2 - 1)) == 0,
            "computeFitSampleSize always returns a power of 2");
    }

    private static ParagraphBlock userPara(String blockId, String msgId, String variant) {
        return new ParagraphBlock(blockId, msgId, "user", variant, 0, 0, "", false, "文本", List.of());
    }

    private static ParagraphBlock assistantPara(String blockId, String msgId) {
        return new ParagraphBlock(blockId, msgId, "assistant", "body", 0, 0, "", false, "回复", List.of());
    }

    private static void testM3UserBubbleGroupFlags() {
        // 1. null / 空列表 / 越界
        check(ChatAdapter.computeUserBubbleGroupFlags(null, 0) == BlockBindContext.GROUP_NONE,
            "null list -> GROUP_NONE");
        check(ChatAdapter.computeUserBubbleGroupFlags(List.of(), 0) == BlockBindContext.GROUP_NONE,
            "empty list -> GROUP_NONE");

        List<UiBlock> solo = List.of(userPara("b1", "m1", "body"));
        check(ChatAdapter.computeUserBubbleGroupFlags(solo, -1) == BlockBindContext.GROUP_NONE,
            "negative position -> GROUP_NONE");
        check(ChatAdapter.computeUserBubbleGroupFlags(solo, 1) == BlockBindContext.GROUP_NONE,
            "out-of-bounds position -> GROUP_NONE");
        check(ChatAdapter.computeUserBubbleGroupFlags(solo, 0) == BlockBindContext.GROUP_NONE,
            "solo user paragraph -> GROUP_NONE");

        // 2. 2 段连续用户消息
        List<UiBlock> pair = List.of(
            userPara("b1", "m1", "body"),
            userPara("b2", "m1", "body")
        );
        check(ChatAdapter.computeUserBubbleGroupFlags(pair, 0) == BlockBindContext.GROUP_JOIN_NEXT,
            "2-item user bubble top -> GROUP_JOIN_NEXT");
        check(ChatAdapter.computeUserBubbleGroupFlags(pair, 1) == BlockBindContext.GROUP_JOIN_PREV,
            "2-item user bubble bot -> GROUP_JOIN_PREV");

        // 3. 3 段连续用户消息：top / mid / bot
        List<UiBlock> triple = List.of(
            userPara("b1", "m1", "body"),
            userPara("b2", "m1", "body"),
            userPara("b3", "m1", "body")
        );
        check(ChatAdapter.computeUserBubbleGroupFlags(triple, 0) == BlockBindContext.GROUP_JOIN_NEXT,
            "3-item user bubble top -> GROUP_JOIN_NEXT");
        check(ChatAdapter.computeUserBubbleGroupFlags(triple, 1)
                == (BlockBindContext.GROUP_JOIN_PREV | BlockBindContext.GROUP_JOIN_NEXT),
            "3-item user bubble mid -> GROUP_JOIN_PREV | GROUP_JOIN_NEXT");
        check(ChatAdapter.computeUserBubbleGroupFlags(triple, 2) == BlockBindContext.GROUP_JOIN_PREV,
            "3-item user bubble bot -> GROUP_JOIN_PREV");

        // 4. quote 变体不合并且打断相邻普通段
        List<UiBlock> brokenByQuote = List.of(
            userPara("b1", "m1", "body"),
            userPara("b2", "m1", "quote"),
            userPara("b3", "m1", "body")
        );
        check(ChatAdapter.computeUserBubbleGroupFlags(brokenByQuote, 0) == BlockBindContext.GROUP_NONE,
            "paragraph before user quote -> GROUP_NONE");
        check(ChatAdapter.computeUserBubbleGroupFlags(brokenByQuote, 1) == BlockBindContext.GROUP_NONE,
            "user quote block -> GROUP_NONE");
        check(ChatAdapter.computeUserBubbleGroupFlags(brokenByQuote, 2) == BlockBindContext.GROUP_NONE,
            "paragraph after user quote -> GROUP_NONE");

        // 5. assistant 角色打断（即使 msgId 相同）
        List<UiBlock> brokenByRole = List.of(
            userPara("b1", "m1", "body"),
            assistantPara("b2", "m1"),
            userPara("b3", "m1", "body")
        );
        check(ChatAdapter.computeUserBubbleGroupFlags(brokenByRole, 0) == BlockBindContext.GROUP_NONE,
            "user paragraph before assistant -> GROUP_NONE");
        check(ChatAdapter.computeUserBubbleGroupFlags(brokenByRole, 1) == BlockBindContext.GROUP_NONE,
            "assistant paragraph -> GROUP_NONE");
        check(ChatAdapter.computeUserBubbleGroupFlags(brokenByRole, 2) == BlockBindContext.GROUP_NONE,
            "user paragraph after assistant -> GROUP_NONE");

        // 6. 非 ParagraphBlock（如 ImageBlock）打断相邻
        List<UiBlock> brokenByImage = List.of(
            userPara("b1", "m1", "body"),
            new ImageBlock("img1", "m1", "user", "/sdcard/a.jpg", "", "图", 800, 600, false),
            userPara("b2", "m1", "body")
        );
        check(ChatAdapter.computeUserBubbleGroupFlags(brokenByImage, 0) == BlockBindContext.GROUP_NONE,
            "user paragraph before user ImageBlock -> GROUP_NONE");
        check(ChatAdapter.computeUserBubbleGroupFlags(brokenByImage, 1) == BlockBindContext.GROUP_NONE,
            "user ImageBlock -> GROUP_NONE");
        check(ChatAdapter.computeUserBubbleGroupFlags(brokenByImage, 2) == BlockBindContext.GROUP_NONE,
            "user paragraph after user ImageBlock -> GROUP_NONE");

        // 7. 空/null msgId 禁止跨段合并
        List<UiBlock> emptyMsgIds = List.of(
            userPara("b1", "", "body"),
            userPara("b2", null, "body")
        );
        check(ChatAdapter.computeUserBubbleGroupFlags(emptyMsgIds, 0) == BlockBindContext.GROUP_NONE,
            "empty msgId -> GROUP_NONE");
        check(ChatAdapter.computeUserBubbleGroupFlags(emptyMsgIds, 1) == BlockBindContext.GROUP_NONE,
            "null msgId -> GROUP_NONE");

        // 8. 不同 msgId 各自成组、彼此不连
        List<UiBlock> msgBoundary = List.of(
            userPara("b1", "m1", "body"),
            userPara("b2", "m1", "body"),
            userPara("b3", "m2", "body"),
            userPara("b4", "m2", "body")
        );
        check(ChatAdapter.computeUserBubbleGroupFlags(msgBoundary, 0) == BlockBindContext.GROUP_JOIN_NEXT,
            "msg m1 first -> GROUP_JOIN_NEXT");
        check(ChatAdapter.computeUserBubbleGroupFlags(msgBoundary, 1) == BlockBindContext.GROUP_JOIN_PREV,
            "msg m1 last does not join m2 -> GROUP_JOIN_PREV");
        check(ChatAdapter.computeUserBubbleGroupFlags(msgBoundary, 2) == BlockBindContext.GROUP_JOIN_NEXT,
            "msg m2 first does not join m1 -> GROUP_JOIN_NEXT");
        check(ChatAdapter.computeUserBubbleGroupFlags(msgBoundary, 3) == BlockBindContext.GROUP_JOIN_PREV,
            "msg m2 last -> GROUP_JOIN_PREV");
    }

    private static void testM3BlockBindContextGroupFlags() {
        Runnable noop = () -> {};
        BlockBindContext legacy = new BlockBindContext(null, null, null, true, 2, 1, 5, noop);
        check(legacy.groupFlags() == BlockBindContext.GROUP_NONE,
            "8-arg BlockBindContext defaults groupFlags to GROUP_NONE");
        check(!legacy.joinPrev() && !legacy.joinNext(),
            "8-arg BlockBindContext joinPrev/joinNext both false");
        check(legacy.hasSelection() && legacy.devMode() && legacy.schemaEpoch() == 2,
            "8-arg BlockBindContext preserves selection/devMode/schemaEpoch");

        BlockBindContext none = new BlockBindContext(null, null, null, false, 1, -1, -1, noop, BlockBindContext.GROUP_NONE);
        check(!none.joinPrev() && !none.joinNext() && !none.hasSelection(),
            "9-arg GROUP_NONE -> joinPrev=false, joinNext=false");

        BlockBindContext prevOnly = new BlockBindContext(null, null, null, false, 1, -1, -1, noop, BlockBindContext.GROUP_JOIN_PREV);
        check(prevOnly.joinPrev() && !prevOnly.joinNext(),
            "9-arg GROUP_JOIN_PREV -> joinPrev=true, joinNext=false");

        BlockBindContext nextOnly = new BlockBindContext(null, null, null, false, 1, -1, -1, noop, BlockBindContext.GROUP_JOIN_NEXT);
        check(!nextOnly.joinPrev() && nextOnly.joinNext(),
            "9-arg GROUP_JOIN_NEXT -> joinPrev=false, joinNext=true");

        BlockBindContext both = new BlockBindContext(
            null, null, null, false, 1, -1, -1, noop,
            BlockBindContext.GROUP_JOIN_PREV | BlockBindContext.GROUP_JOIN_NEXT
        );
        check(both.joinPrev() && both.joinNext(),
            "9-arg GROUP_JOIN_PREV|GROUP_JOIN_NEXT -> joinPrev=true, joinNext=true");
    }

    private static void testR1BannerDebounceStateMachine() {
        check(BannerDebounce.SHOW_DELAY_MS == 280L, "BannerDebounce SHOW_DELAY_MS == 280");
        check(BannerDebounce.MIN_VISIBLE_MS == 400L, "BannerDebounce MIN_VISIBLE_MS == 400");

        // 1. Fast prepend (<280ms): t=0 loading -> t=50 gone NEVER shows MODE_LOADING_OLDER
        BannerDebounce fast = new BannerDebounce();
        BannerDebounce.Decision f0 = fast.update(BannerDebounce.MODE_LOADING_OLDER, 0L);
        check(f0.visibleMode() == BannerDebounce.MODE_GONE && f0.nextCheckDelayMs() == 280L,
            "fast prepend t=0 loading -> MODE_GONE with 280ms delay");
        BannerDebounce.Decision f1 = fast.update(BannerDebounce.MODE_GONE, 50L);
        check(f1.visibleMode() == BannerDebounce.MODE_GONE && f1.nextCheckDelayMs() == -1L,
            "fast prepend t=50 gone -> stays MODE_GONE with no pending check");

        // 2. Slow prepend (>=280ms) + minimum visible duration (400ms)
        BannerDebounce slow = new BannerDebounce();
        BannerDebounce.Decision s0 = slow.update(BannerDebounce.MODE_LOADING_OLDER, 0L);
        check(s0.visibleMode() == BannerDebounce.MODE_GONE && s0.nextCheckDelayMs() == 280L,
            "slow prepend t=0 loading -> MODE_GONE (280ms)");
        BannerDebounce.Decision s1 = slow.update(BannerDebounce.MODE_LOADING_OLDER, 279L);
        check(s1.visibleMode() == BannerDebounce.MODE_GONE && s1.nextCheckDelayMs() == 1L,
            "slow prepend t=279 loading -> still MODE_GONE (1ms remaining)");
        BannerDebounce.Decision s2 = slow.update(BannerDebounce.MODE_LOADING_OLDER, 280L);
        check(s2.visibleMode() == BannerDebounce.MODE_LOADING_OLDER && s2.nextCheckDelayMs() == -1L,
            "slow prepend t=280 loading -> transitions to MODE_LOADING_OLDER");
        BannerDebounce.Decision s3 = slow.update(BannerDebounce.MODE_GONE, 320L);
        check(s3.visibleMode() == BannerDebounce.MODE_LOADING_OLDER && s3.nextCheckDelayMs() == 360L,
            "min visible hold t=320 gone -> stays MODE_LOADING_OLDER with 360ms remaining");
        BannerDebounce.Decision s4 = slow.update(BannerDebounce.MODE_GONE, 679L);
        check(s4.visibleMode() == BannerDebounce.MODE_LOADING_OLDER && s4.nextCheckDelayMs() == 1L,
            "min visible hold t=679 gone -> stays MODE_LOADING_OLDER with 1ms remaining");
        BannerDebounce.Decision s5 = slow.update(BannerDebounce.MODE_GONE, 680L);
        check(s5.visibleMode() == BannerDebounce.MODE_GONE && s5.nextCheckDelayMs() == -1L,
            "min visible hold t=680 gone -> transitions to MODE_GONE");

        // 3. Immediate override: MODE_ERROR and MODE_EMPTY return immediately at t=0 and reset loading state
        BannerDebounce errDb = new BannerDebounce();
        BannerDebounce.Decision errImm = errDb.update(BannerDebounce.MODE_ERROR, 0L);
        check(errImm.visibleMode() == BannerDebounce.MODE_ERROR && errImm.nextCheckDelayMs() == -1L,
            "MODE_ERROR returns immediately at t=0");
        errDb.update(BannerDebounce.MODE_LOADING_OLDER, 100L);
        errDb.update(BannerDebounce.MODE_LOADING_OLDER, 380L);
        BannerDebounce.Decision errOverride = errDb.update(BannerDebounce.MODE_ERROR, 400L);
        check(errOverride.visibleMode() == BannerDebounce.MODE_ERROR && errOverride.nextCheckDelayMs() == -1L,
            "MODE_ERROR overrides shown loading immediately");
        BannerDebounce.Decision afterErr = errDb.update(BannerDebounce.MODE_GONE, 410L);
        check(afterErr.visibleMode() == BannerDebounce.MODE_GONE && afterErr.nextCheckDelayMs() == -1L,
            "MODE_ERROR resets active/shown loading state");

        BannerDebounce emptyDb = new BannerDebounce();
        BannerDebounce.Decision emptyImm = emptyDb.update(BannerDebounce.MODE_EMPTY, 0L);
        check(emptyImm.visibleMode() == BannerDebounce.MODE_EMPTY && emptyImm.nextCheckDelayMs() == -1L,
            "MODE_EMPTY returns immediately at t=0");
        emptyDb.update(BannerDebounce.MODE_LOADING_OLDER, 100L);
        emptyDb.update(BannerDebounce.MODE_LOADING_OLDER, 380L);
        BannerDebounce.Decision emptyOverride = emptyDb.update(BannerDebounce.MODE_EMPTY, 400L);
        check(emptyOverride.visibleMode() == BannerDebounce.MODE_EMPTY && emptyOverride.nextCheckDelayMs() == -1L,
            "MODE_EMPTY overrides shown loading immediately");
        BannerDebounce.Decision afterEmpty = emptyDb.update(BannerDebounce.MODE_GONE, 410L);
        check(afterEmpty.visibleMode() == BannerDebounce.MODE_GONE && afterEmpty.nextCheckDelayMs() == -1L,
            "MODE_EMPTY resets active/shown loading state");

        // 4. reset() clears active/shown timers on session switch
        BannerDebounce resetDb = new BannerDebounce();
        resetDb.update(BannerDebounce.MODE_LOADING_OLDER, 0L);
        resetDb.update(BannerDebounce.MODE_LOADING_OLDER, 280L);
        resetDb.reset();
        BannerDebounce.Decision afterResetGone = resetDb.update(BannerDebounce.MODE_GONE, 290L);
        check(afterResetGone.visibleMode() == BannerDebounce.MODE_GONE && afterResetGone.nextCheckDelayMs() == -1L,
            "reset() clears shown state so MODE_GONE is immediate");
        BannerDebounce.Decision afterResetLoad = resetDb.update(BannerDebounce.MODE_LOADING_OLDER, 300L);
        check(afterResetLoad.visibleMode() == BannerDebounce.MODE_GONE && afterResetLoad.nextCheckDelayMs() == 280L,
            "reset() restarts 280ms debounce window for new session");
    }

    private static void testR1PrependCommitDecisionAndThreshold() {
        check(ChatPaginationController.LOAD_OLDER_THRESHOLD >= 30,
            "LOAD_OLDER_THRESHOLD >= 30 for 144Hz fling runway");

        // 1. Empty list resets cleanly (returns NONE regardless of pending flags)
        check(ChatPaginationController.decidePrependCommit(0, true, true, true, true, true, true, true)
                == ChatPaginationController.PrependDecision.NONE,
            "empty list returns NONE even when pending flags are set");

        // 2. Initial scroll-to-end takes precedence over prepend
        check(ChatPaginationController.decidePrependCommit(40, true, true, true, true, true, false, false)
                == ChatPaginationController.PrependDecision.SCROLL_BOTTOM,
            "pendingInitialScrollToEnd takes precedence over prepend");

        // 3. Pure top prepend with attached children and valid anchor -> PRESERVE_NATIVE
        check(ChatPaginationController.decidePrependCommit(120, false, true, true, true, true, false, false)
                == ChatPaginationController.PrependDecision.PRESERVE_NATIVE,
            "pure top prepend with attached children & anchor -> PRESERVE_NATIVE");

        // 4. Fallbacks: top disruption / zero children / missing anchor
        check(ChatPaginationController.decidePrependCommit(120, false, true, false, true, true, false, false)
                == ChatPaginationController.PrependDecision.SCROLL_FALLBACK,
            "disrupted or non-top insert with anchor -> SCROLL_FALLBACK");
        check(ChatPaginationController.decidePrependCommit(120, false, true, true, false, true, false, false)
                == ChatPaginationController.PrependDecision.SCROLL_FALLBACK,
            "zero attached children with anchor -> SCROLL_FALLBACK");
        check(ChatPaginationController.decidePrependCommit(120, false, true, true, true, false, false, false)
                == ChatPaginationController.PrependDecision.NONE,
            "missing anchor blockId -> NONE (no invalid jump)");

        // 5. Non-prepend live streaming follow
        check(ChatPaginationController.decidePrependCommit(120, false, false, false, true, false, true, true)
                == ChatPaginationController.PrependDecision.SCROLL_BOTTOM,
            "stickToBottom + liveStreaming -> SCROLL_BOTTOM");
        check(ChatPaginationController.decidePrependCommit(120, false, false, false, true, false, false, true)
                == ChatPaginationController.PrependDecision.NONE,
            "not sticking + liveStreaming -> NONE");
        check(ChatPaginationController.decidePrependCommit(120, false, false, false, true, false, true, false)
                == ChatPaginationController.PrependDecision.NONE,
            "stickToBottom + non-streaming -> NONE");
    }

    private static void testR2RichTextCacheAndFormattingPolicy() {
        // 1. LruCacheMap: access-order refresh and bounded eviction at maxEntries
        RichTextFormatter.LruCacheMap<String, Integer> lru = new RichTextFormatter.LruCacheMap<>(2);
        lru.put("a", 1);
        lru.put("b", 2);
        check(lru.get("a") == 1, "LruCacheMap get('a') hits and refreshes access order");
        lru.put("c", 3);
        check(lru.size() == 2 && lru.containsKey("a") && !lru.containsKey("b") && lru.containsKey("c"),
            "LruCacheMap evicts least-recently-used 'b' when exceeding maxEntries=2");

        RichTextFormatter.LruCacheMap<String, Integer> minCap = new RichTextFormatter.LruCacheMap<>(0);
        minCap.put("x", 10);
        minCap.put("y", 20);
        check(minCap.size() == 1 && minCap.containsKey("y"),
            "LruCacheMap clamps maxEntries to >=1");

        // 2. FormatKey equality & defensive List.copyOf(spans) immutability
        List<InlineSpan> mutableSpans = new ArrayList<>();
        mutableSpans.add(new InlineSpan(0, 4, "code", ""));
        RichTextFormatter.FormatKey k1 = new RichTextFormatter.FormatKey("hello", mutableSpans, 0x1111, 0x2222, 0x3333);
        mutableSpans.add(new InlineSpan(1, 3, "bold", ""));
        RichTextFormatter.FormatKey k2 = new RichTextFormatter.FormatKey(
            "hello", List.of(new InlineSpan(0, 4, "code", "")), 0x1111, 0x2222, 0x3333
        );
        check(k1.equals(k2) && k1.hashCode() == k2.hashCode(),
            "FormatKey defensive copies spans and matches identical FormatKey");
        check(k1.spans().size() == 1, "FormatKey spans unaffected by caller list mutation");
        boolean immutableThrew = false;
        try {
            k1.spans().add(new InlineSpan(0, 1, "italic", ""));
        } catch (UnsupportedOperationException expected) {
            immutableThrew = true;
        }
        check(immutableThrew, "FormatKey spans list is unmodifiable");

        check(!k1.equals(new RichTextFormatter.FormatKey("world", List.of(new InlineSpan(0, 4, "code", "")), 0x1111, 0x2222, 0x3333)),
            "FormatKey differs on raw text");
        check(!k1.equals(new RichTextFormatter.FormatKey("hello", List.of(new InlineSpan(0, 4, "bold", "")), 0x1111, 0x2222, 0x3333)),
            "FormatKey differs on spans");
        check(!k1.equals(new RichTextFormatter.FormatKey("hello", List.of(new InlineSpan(0, 4, "code", "")), 0x9999, 0x2222, 0x3333)),
            "FormatKey differs on inlineCodeFg");
        check(!k1.equals(new RichTextFormatter.FormatKey("hello", List.of(new InlineSpan(0, 4, "code", "")), 0x1111, 0x9999, 0x3333)),
            "FormatKey differs on accent");
        check(!k1.equals(new RichTextFormatter.FormatKey("hello", List.of(new InlineSpan(0, 4, "code", "")), 0x1111, 0x2222, 0x9999)),
            "FormatKey differs on fg");
        check(new RichTextFormatter.FormatKey(null, null, 1, 2, 3)
                .equals(new RichTextFormatter.FormatKey("", List.of(), 1, 2, 3)),
            "FormatKey normalizes null raw and null spans");

        // 3. RichTextFormatter.shouldCache policy
        List<InlineSpan> validSpans = List.of(new InlineSpan(0, 3, "bold", ""));
        check(!RichTextFormatter.shouldCache(null, validSpans), "shouldCache skips null raw");
        check(!RichTextFormatter.shouldCache("", validSpans), "shouldCache skips empty raw");
        check(!RichTextFormatter.shouldCache("abc", null), "shouldCache skips null spans");
        check(!RichTextFormatter.shouldCache("abc", List.of()), "shouldCache skips empty spans");
        check(!RichTextFormatter.shouldCache("a".repeat(8193), validSpans), "shouldCache skips >8192 char strings");
        check(RichTextFormatter.shouldCache("a".repeat(8192), validSpans), "shouldCache accepts 8192 char boundary");
        check(RichTextFormatter.shouldCache("hello", validSpans), "shouldCache accepts valid spanned string");
    }

    private static void testR2ParagraphGeometryGuard() {
        check(!ParagraphTextView.needsGeometryPass(null, -1, -1, null),
            "needsGeometryPass false when all inputs empty/unset");
        check(!ParagraphTextView.needsGeometryPass(new int[0], 5, 5, List.of()),
            "needsGeometryPass false when codeRanges empty, selStart==selEnd, linkSpans empty");
        check(!ParagraphTextView.needsGeometryPass(new int[] { 1 }, -1, 5,
                List.of(new InlineSpan(0, 3, "bold", ""), new InlineSpan(2, 2, "link", "https://a.com"))),
            "needsGeometryPass false for single range element, negative selStart, non-link & zero-length link");

        check(ParagraphTextView.needsGeometryPass(new int[] { 0, 4 }, -1, -1, List.of()),
            "needsGeometryPass true when codeRanges.length >= 2");
        check(ParagraphTextView.needsGeometryPass(null, 2, 6, null),
            "needsGeometryPass true when selEnd > selStart and selStart >= 0");
        check(ParagraphTextView.needsGeometryPass(null, -1, -1,
                Arrays.asList(null, new InlineSpan(0, 5, "link", "https://example.com"))),
            "needsGeometryPass true when a valid link span is present");
    }

    private static void testR2ImageZeroRelayoutHelpers() {
        // 1. ImageBlockView.shouldRelayoutOnDeliver
        check(!ImageBlockView.shouldRelayoutOnDeliver(800, 600),
            "shouldRelayoutOnDeliver false when width and height > 0");
        check(!ImageBlockView.shouldRelayoutOnDeliver(1, 1),
            "shouldRelayoutOnDeliver false for 1x1 positive dimensions");
        check(ImageBlockView.shouldRelayoutOnDeliver(0, 0),
            "shouldRelayoutOnDeliver true when 0x0");
        check(ImageBlockView.shouldRelayoutOnDeliver(800, 0),
            "shouldRelayoutOnDeliver true when height <= 0");
        check(ImageBlockView.shouldRelayoutOnDeliver(0, 600),
            "shouldRelayoutOnDeliver true when width <= 0");
        check(ImageBlockView.shouldRelayoutOnDeliver(-1, 600),
            "shouldRelayoutOnDeliver true when width negative");

        // 2. ImageBlockView.shouldSwapBitmap pointer-equality dedup
        Object bmpA = new Object();
        Object bmpB = new Object();
        check(!ImageBlockView.shouldSwapBitmap(null, null), "shouldSwapBitmap false for null == null");
        check(!ImageBlockView.shouldSwapBitmap(bmpA, bmpA), "shouldSwapBitmap false for identical bitmap ref");
        check(ImageBlockView.shouldSwapBitmap(null, bmpA), "shouldSwapBitmap true for null -> bmpA");
        check(ImageBlockView.shouldSwapBitmap(bmpA, null), "shouldSwapBitmap true for bmpA -> null");
        check(ImageBlockView.shouldSwapBitmap(bmpA, bmpB), "shouldSwapBitmap true for bmpA -> bmpB");

        // 3. UserBubbleDrawable.BubbleConfig pure-JVM dirty check contract
        UserBubbleDrawable.BubbleConfig cfg = new UserBubbleDrawable.BubbleConfig();
        check(cfg.update(0xFF111111, 0xFF222222, 2f, 16f, false, false),
            "BubbleConfig.update returns true on initial configure");
        check(!cfg.update(0xFF111111, 0xFF222222, 2f, 16f, false, false),
            "BubbleConfig.update returns false on identical re-config");
        check(cfg.update(0xFF333333, 0xFF222222, 2f, 16f, false, false),
            "BubbleConfig.update returns true when fillColor changes");
        check(!cfg.update(0xFF333333, 0xFF222222, 2f, 16f, false, false),
            "BubbleConfig.update returns false after fillColor stabilized");
        check(cfg.update(0xFF333333, 0xFF444444, 2f, 16f, false, false),
            "BubbleConfig.update returns true when borderColor changes");
        check(cfg.update(0xFF333333, 0xFF444444, 3f, 16f, false, false),
            "BubbleConfig.update returns true when strokeWidthPx changes");
        check(cfg.update(0xFF333333, 0xFF444444, 3f, 20f, false, false),
            "BubbleConfig.update returns true when cornerRadiusPx changes");
        check(cfg.update(0xFF333333, 0xFF444444, 3f, 20f, true, false),
            "BubbleConfig.update returns true when joinPrev changes");
        check(cfg.update(0xFF333333, 0xFF444444, 3f, 20f, true, true),
            "BubbleConfig.update returns true when joinNext changes");
        check(!cfg.update(0xFF333333, 0xFF444444, 3f, 20f, true, true),
            "BubbleConfig.update returns false when joinNext stabilized");

        // 4. ImageBlockView.shouldSuppressBeginBindRelayout
        check(ImageBlockView.shouldSuppressBeginBindRelayout(false, true, false),
            "shouldSuppressBeginBindRelayout true only when !layoutChanged && laidOut && !nextStatusVisible");
        check(!ImageBlockView.shouldSuppressBeginBindRelayout(false, true, true),
            "shouldSuppressBeginBindRelayout false when nextStatusVisible == true");
        check(!ImageBlockView.shouldSuppressBeginBindRelayout(true, true, false),
            "shouldSuppressBeginBindRelayout false when layoutChanged == true");
        check(!ImageBlockView.shouldSuppressBeginBindRelayout(false, false, false),
            "shouldSuppressBeginBindRelayout false when laidOut == false");
        check(!ImageBlockView.shouldSuppressBeginBindRelayout(true, false, true),
            "shouldSuppressBeginBindRelayout false when layoutChanged && !laidOut && nextStatusVisible");

        // 5. UserBubbleDrawable.BubbleConfig Float.NaN stability via Float.compare
        UserBubbleDrawable.BubbleConfig nanCfg = new UserBubbleDrawable.BubbleConfig();
        check(nanCfg.update(0xFF111111, 0xFF222222, Float.NaN, Float.NaN, false, false),
            "BubbleConfig.update returns true on initial Float.NaN config");
        check(!nanCfg.update(0xFF111111, 0xFF222222, Float.NaN, Float.NaN, false, false),
            "BubbleConfig.update returns false on repeated Float.NaN config (Float.compare stability)");
        check(nanCfg.update(0xFF111111, 0xFF222222, 2f, Float.NaN, false, false),
            "BubbleConfig.update returns true when strokeWidthPx changes from NaN to finite");
        check(!nanCfg.update(0xFF111111, 0xFF222222, 2f, Float.NaN, false, false),
            "BubbleConfig.update returns false when strokeWidthPx finite and cornerRadiusPx stays NaN");
    }

    private static void testR1TableViewportAndColumnSizing() {
        // 1. resolveViewportWidth: landscape (860dp - 28dp - padding), portrait, UNSPECIFIED, size<=0, min>=1
        int landscapeSpec = 860 - 28; // e.g. 832dp in 1dp=1px or scaled px (e.g. 832 * 3 = 2496)
        check(TableBlockView.resolveViewportWidth(false, landscapeSpec, 0, 1200) == 832,
            "resolveViewportWidth uses MeasureSpec size when specified with 0 padding");
        check(TableBlockView.resolveViewportWidth(false, 832 * 3, 24, 3600) == 832 * 3 - 24,
            "resolveViewportWidth subtracts horizontal padding in landscape");
        check(TableBlockView.resolveViewportWidth(false, 412 * 3 - 28 * 3, 16, 1200) == 412 * 3 - 28 * 3 - 16,
            "resolveViewportWidth handles portrait width with padding subtraction");
        check(TableBlockView.resolveViewportWidth(true, 2000, 10, 1052) == 1052,
            "resolveViewportWidth falls back when MeasureSpec is UNSPECIFIED");
        check(TableBlockView.resolveViewportWidth(false, 0, 10, 900) == 900,
            "resolveViewportWidth falls back when widthSpecSize <= 0");
        check(TableBlockView.resolveViewportWidth(false, -50, 10, 900) == 900,
            "resolveViewportWidth falls back when widthSpecSize < 0");
        check(TableBlockView.resolveViewportWidth(false, 10, 24, 900) == 1,
            "resolveViewportWidth clamps to >= 1 when padding exceeds specSize");
        check(TableBlockView.resolveViewportWidth(true, 0, 0, 0) == 1,
            "resolveViewportWidth clamps fallbackWidth <= 0 to >= 1");

        // 2. computeColumnWidthsAndTotal: narrow tables stretch to availWidth (<= viewportWidth) in landscape & portrait
        int[] narrowLandscape = new int[] { 120, 160, 140 }; // sum = 420 < 832
        int totalLandscape = TableBlockView.computeColumnWidthsAndTotal(narrowLandscape, 832);
        check(totalLandscape == 832,
            "narrow table in landscape stretches exactly to availWidth (832)");
        int sumLandscapeCols = narrowLandscape[0] + narrowLandscape[1] + narrowLandscape[2];
        check(sumLandscapeCols == 832 && narrowLandscape[0] == 120 + 137 && narrowLandscape[1] == 160 + 137
                && narrowLandscape[2] == 140 + 138,
            "narrow table distributes remainder pixels to last column without overflow");

        int[] narrowPortrait = new int[] { 100, 120 }; // sum = 220 < 384
        int totalPortrait = TableBlockView.computeColumnWidthsAndTotal(narrowPortrait, 384);
        check(totalPortrait == 384 && (narrowPortrait[0] + narrowPortrait[1]) == 384,
            "narrow table in portrait stretches exactly to availWidth (384) with zero overflow");

        // 3. computeColumnWidthsAndTotal: wide table (sumW > availWidth) preserves natural widths for horizontal scroll
        int[] wide = new int[] { 240, 240, 240, 240 }; // sum = 960 > 832
        int[] wideBefore = Arrays.copyOf(wide, wide.length);
        int totalWide = TableBlockView.computeColumnWidthsAndTotal(wide, 832);
        check(totalWide == 960 && totalWide > 832,
            "wide table preserves natural sumW > availWidth for horizontal scroll");
        check(Arrays.equals(wide, wideBefore),
            "wide table column widths remain untouched");

        // 4. Boundary cases: null / empty / exact fit
        check(TableBlockView.computeColumnWidthsAndTotal(null, 800) == 0,
            "computeColumnWidthsAndTotal handles null");
        check(TableBlockView.computeColumnWidthsAndTotal(new int[0], 800) == 0,
            "computeColumnWidthsAndTotal handles empty array");
        int[] exact = new int[] { 200, 300 };
        check(TableBlockView.computeColumnWidthsAndTotal(exact, 500) == 500
                && exact[0] == 200 && exact[1] == 300,
            "exact fit table remains unchanged");
    }

    private static void testR2SessionOpenAndChromeGuards() {
        // 1. ChatAdapter.normalizeForDiffer
        check(ChatAdapter.normalizeForDiffer(null) == null,
            "normalizeForDiffer(null) -> null");
        check(ChatAdapter.normalizeForDiffer(List.of()) == null,
            "normalizeForDiffer(empty) -> null for synchronous AsyncListDiffer clear/insert");
        List<UiBlock> nonEmpty = List.of(assistantPara("b1", "m1"));
        check(ChatAdapter.normalizeForDiffer(nonEmpty) == nonEmpty,
            "normalizeForDiffer preserves non-empty list reference as-is");

        // 2. ChatPaginationController.decidePrependCommit: 0 -> 120 initial load followed by 120 -> 150 pure top prepend
        check(ChatPaginationController.decidePrependCommit(0, true, false, false, false, false, true, false)
                == ChatPaginationController.PrependDecision.NONE,
            "0 items initial state -> NONE");
        check(ChatPaginationController.decidePrependCommit(120, true, false, false, false, false, true, false)
                == ChatPaginationController.PrependDecision.SCROLL_BOTTOM,
            "0 -> 120 initial load -> SCROLL_BOTTOM");
        check(ChatPaginationController.decidePrependCommit(150, false, true, true, true, true, false, false)
                == ChatPaginationController.PrependDecision.PRESERVE_NATIVE,
            "120 -> 150 pure top prepend preserves native anchor without scroll jump");

        // 3. NativeChatChrome.shouldAcceptViewGen monotonic guard
        check(!NativeChatChrome.shouldAcceptViewGen(4L, 5L),
            "shouldAcceptViewGen rejects stale incomingGen < lastGen");
        check(NativeChatChrome.shouldAcceptViewGen(5L, 5L),
            "shouldAcceptViewGen accepts equal incomingGen == lastGen");
        check(NativeChatChrome.shouldAcceptViewGen(6L, 5L),
            "shouldAcceptViewGen accepts newer incomingGen > lastGen");

        // 4. NativeChatChrome.resolveRawBannerMode
        check(NativeChatChrome.resolveRawBannerMode(false, false, false, true, true)
                == BannerDebounce.MODE_GONE,
            "closedSession=true (no error) suppresses MODE_EMPTY and returns MODE_GONE");
        check(NativeChatChrome.resolveRawBannerMode(false, true, false, true, true)
                == BannerDebounce.MODE_GONE,
            "closedSession=true suppresses MODE_LOADING_OLDER and returns MODE_GONE");
        check(NativeChatChrome.resolveRawBannerMode(false, false, false, true, false)
                == BannerDebounce.MODE_EMPTY,
            "open empty conversation (closedSession=false) returns MODE_EMPTY");
        check(NativeChatChrome.resolveRawBannerMode(false, false, true, true, false)
                == BannerDebounce.MODE_GONE,
            "open loadingInitial returns MODE_GONE");
        check(NativeChatChrome.resolveRawBannerMode(false, true, false, false, false)
                == BannerDebounce.MODE_LOADING_OLDER,
            "open loadingOlder returns MODE_LOADING_OLDER");
        check(NativeChatChrome.resolveRawBannerMode(true, false, false, true, true)
                == BannerDebounce.MODE_ERROR,
            "hasError still returns MODE_ERROR even when closedSession=true");
    }

    private static void testR3Chain3ARichTextPrewarmPolicy() {
        // 1. MAX_CACHE_ENTRIES >= 640 (1024) and 640+ distinct keys stay cached without eviction thrashing
        check(RichTextFormatter.MAX_CACHE_ENTRIES >= 640,
            "RichTextFormatter.MAX_CACHE_ENTRIES >= 640");
        check(RichTextFormatter.MAX_CACHE_ENTRIES == 1024,
            "RichTextFormatter.MAX_CACHE_ENTRIES == 1024");

        RichTextFormatter.LruCacheMap<RichTextFormatter.FormatKey, Integer> cache =
            new RichTextFormatter.LruCacheMap<>(RichTextFormatter.MAX_CACHE_ENTRIES);
        List<InlineSpan> bold = List.of(new InlineSpan(0, 4, "bold", ""));
        for (int i = 0; i < 700; i++) {
            cache.put(new RichTextFormatter.FormatKey("block-" + i, bold, 1, 2, 3), i);
        }
        check(cache.size() == 700,
            "700 (>640) distinct FormatKeys stay cached without eviction");
        for (int i = 0; i < 700; i++) {
            Integer val = cache.get(new RichTextFormatter.FormatKey("block-" + i, bold, 1, 2, 3));
            if (val == null || val != i) {
                throw new AssertionError("FAIL: expected cached key block-" + i);
            }
        }
        passed++;
        for (int i = 700; i < 1024; i++) {
            cache.put(new RichTextFormatter.FormatKey("block-" + i, bold, 1, 2, 3), i);
        }
        check(cache.size() == 1024,
            "1024 distinct keys fit within MAX_CACHE_ENTRIES");
        cache.put(new RichTextFormatter.FormatKey("block-1024", bold, 1, 2, 3), 1024);
        check(cache.size() == 1024
                && !cache.containsKey(new RichTextFormatter.FormatKey("block-0", bold, 1, 2, 3)),
            "1025th key evicts oldest entry while bounding size to 1024");

        // 2. shouldCache policy
        check(RichTextFormatter.shouldCache("hello", bold), "shouldCache true for valid spanned text");
        check(!RichTextFormatter.shouldCache(null, bold), "shouldCache false for null");
        check(!RichTextFormatter.shouldCache("", bold), "shouldCache false for empty");
        check(!RichTextFormatter.shouldCache("hello", List.of()), "shouldCache false for empty spans");

        // 3. shouldPrecompute boundary checks
        check(RichTextFormatter.MIN_PRECOMPUTE_LEN == 32, "MIN_PRECOMPUTE_LEN == 32");
        check(!RichTextFormatter.shouldPrecompute(null), "shouldPrecompute(null) -> false");
        check(!RichTextFormatter.shouldPrecompute(""), "shouldPrecompute(\"\") -> false");
        check(!RichTextFormatter.shouldPrecompute("a".repeat(31)), "shouldPrecompute(len=31) -> false");
        check(RichTextFormatter.shouldPrecompute("a".repeat(32)), "shouldPrecompute(len=32) -> true");
        check(RichTextFormatter.shouldPrecompute("a".repeat(512)), "shouldPrecompute(len=512) -> true");
        check(RichTextFormatter.shouldPrecompute("a".repeat(8192)), "shouldPrecompute(len=8192) -> true");
        check(!RichTextFormatter.shouldPrecompute("a".repeat(8193)), "shouldPrecompute(len=8193) -> false");

        // 4. styleKeyForParagraph mapping
        check(RichTextFormatter.styleKeyForParagraph("assistant", "body", 0) == RichTextFormatter.STYLE_BODY,
            "styleKeyForParagraph body -> STYLE_BODY");
        check(RichTextFormatter.styleKeyForParagraph("user", "body", 0) == RichTextFormatter.STYLE_BODY,
            "styleKeyForParagraph user body -> STYLE_BODY");
        check(RichTextFormatter.styleKeyForParagraph("assistant", "list", 0) == RichTextFormatter.STYLE_BODY,
            "styleKeyForParagraph list -> STYLE_BODY");
        check(RichTextFormatter.styleKeyForParagraph("assistant", "quote", 0) == RichTextFormatter.STYLE_QUOTE,
            "styleKeyForParagraph quote -> STYLE_QUOTE");
        check(RichTextFormatter.styleKeyForParagraph("user", "quote", 0) == RichTextFormatter.STYLE_QUOTE,
            "styleKeyForParagraph user quote -> STYLE_QUOTE");
        check(RichTextFormatter.styleKeyForParagraph("assistant", "heading", 1) == RichTextFormatter.STYLE_H1,
            "styleKeyForParagraph heading 1 -> STYLE_H1");
        check(RichTextFormatter.styleKeyForParagraph("assistant", "heading", 2) == RichTextFormatter.STYLE_H2,
            "styleKeyForParagraph heading 2 -> STYLE_H2");
        check(RichTextFormatter.styleKeyForParagraph("assistant", "heading", 3) == RichTextFormatter.STYLE_H3,
            "styleKeyForParagraph heading 3 -> STYLE_H3");
        check(RichTextFormatter.styleKeyForParagraph("assistant", "heading", 4) == RichTextFormatter.STYLE_H4,
            "styleKeyForParagraph heading 4 -> STYLE_H4");
        check(RichTextFormatter.styleKeyForParagraph("assistant", "heading", 6) == RichTextFormatter.STYLE_H4,
            "styleKeyForParagraph heading 6 defaults -> STYLE_H4");
    }

    private static final class FakeLineLayout implements ParagraphGeometry.LineLayoutAccess {
        static final class Line {
            final int start;
            final int end;
            final int visEnd;
            final int top;
            final int bottom;
            final int baseline;
            final float left;
            final float right;
            final int paraDir;

            Line(int start, int end, int visEnd, int top, int bottom, int baseline,
                 float left, float right, int paraDir) {
                this.start = start;
                this.end = end;
                this.visEnd = visEnd;
                this.top = top;
                this.bottom = bottom;
                this.baseline = baseline;
                this.left = left;
                this.right = right;
                this.paraDir = paraDir;
            }
        }

        private final String text;
        private final List<Line> lines;
        private final boolean[] rtlChars;
        private final float[] charWidths;
        private final float[] primaryX;
        private final float[] secondaryX;

        FakeLineLayout(String text, List<Line> lines, boolean[] rtlChars,
                       float[] charWidths, float[] primaryX, float[] secondaryX) {
            this.text = text;
            this.lines = lines;
            this.rtlChars = rtlChars;
            this.charWidths = charWidths;
            this.primaryX = primaryX;
            this.secondaryX = secondaryX;
        }

        @Override public int getLineCount() { return lines.size(); }

        @Override public int getLineForOffset(int offset) {
            for (int i = 0; i < lines.size(); i++) {
                Line ln = lines.get(i);
                if (offset < ln.end || i == lines.size() - 1) return i;
            }
            return Math.max(0, lines.size() - 1);
        }

        @Override public int getLineStart(int line) { return lines.get(line).start; }
        @Override public int getLineEnd(int line) { return lines.get(line).end; }
        @Override public int getLineVisibleEnd(int line) { return lines.get(line).visEnd; }
        @Override public int getLineTop(int line) { return lines.get(line).top; }
        @Override public int getLineBottom(int line) { return lines.get(line).bottom; }
        @Override public int getLineBaseline(int line) { return lines.get(line).baseline; }
        @Override public float getLineLeft(int line) { return lines.get(line).left; }
        @Override public float getLineRight(int line) { return lines.get(line).right; }
        @Override public int getParagraphDirection(int line) { return lines.get(line).paraDir; }
        @Override public boolean isRtlCharAt(int offset) { return rtlChars[offset]; }
        @Override public float getPrimaryHorizontal(int offset) { return primaryX[offset]; }
        @Override public float getSecondaryHorizontal(int offset) { return secondaryX[offset]; }

        @Override public boolean isLowSurrogateAt(int offset) {
            return offset >= 0 && offset < text.length() && Character.isLowSurrogate(text.charAt(offset));
        }

        @Override public float measureText(int start, int end) {
            float sum = 0f;
            for (int i = start; i < end; i++) sum += charWidths[i];
            return sum;
        }
    }

    private static FakeLineLayout makeUniformLayout(String text, int[][] lineBounds, float charW, int paraDir) {
        int n = text.length();
        boolean rtl = paraDir == -1;
        boolean[] rtlChars = new boolean[n];
        Arrays.fill(rtlChars, rtl);
        float[] widths = new float[n];
        Arrays.fill(widths, charW);
        float[] primary = new float[n + 1];
        float[] secondary = new float[n + 1];
        List<FakeLineLayout.Line> lines = new ArrayList<>();
        for (int li = 0; li < lineBounds.length; li++) {
            int s = lineBounds[li][0];
            int e = lineBounds[li][1];
            int ve = lineBounds[li][2];
            float lineW = (ve - s) * charW;
            lines.add(new FakeLineLayout.Line(s, e, ve, li * 20, li * 20 + 18, li * 20 + 14, 0f, lineW, paraDir));
            for (int k = s; k <= ve; k++) {
                float x = rtl ? (lineW - (k - s) * charW) : ((k - s) * charW);
                primary[k] = x;
                secondary[k] = x;
            }
        }
        return new FakeLineLayout(text, lines, rtlChars, widths, primary, secondary);
    }

    private static final class ReusableBoxRecorder implements ParagraphGeometry.BoxSink {
        final float[] boxData = new float[64];
        final int[] boxLines = new int[32];
        int count;

        void reset() { count = 0; }

        @Override
        public void onBox(float left, float right, int line) {
            boxData[count * 2] = left;
            boxData[count * 2 + 1] = right;
            boxLines[count] = line;
            count++;
        }
    }

    private static void testR3Chain3BParagraphGeometry() {
        ReusableBoxRecorder sink = new ReusableBoxRecorder();

        // 1. Single-line LTR exact bounds + computeLinkUnderlineY
        FakeLineLayout ltr1 = makeUniformLayout("hello world", new int[][] { { 0, 11, 11 } }, 10f, 1);
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(ltr1, 11, 6, 11, sink);
        check(sink.count == 1 && sink.boxLines[0] == 0, "single-line LTR emits 1 box on line 0");
        checkClose(sink.boxData[0], 60f, 0.001f, "single-line LTR left X");
        checkClose(sink.boxData[1], 110f, 0.001f, "single-line LTR right X");
        checkClose(ParagraphGeometry.computeLinkUnderlineY(14, 18, 4, 2f, 2f), 16f, 0.001f,
            "ParagraphGeometry.computeLinkUnderlineY computes baseline + minOffsetPx when below maxSafeY");
        checkClose(ParagraphGeometry.computeLinkUnderlineY(14, 18, 10, 2f, 2f), 17f, 0.001f,
            "ParagraphGeometry.computeLinkUnderlineY clamps to lineBottom - strokeWidth*0.5");

        // 2. Multi-line wrap including hard-wrap boundary (e == lineEnd == lineStart(1)) & trailing space (lineVisEnd < lineEnd)
        String multiText = "abcd \nefgh";
        FakeLineLayout multiLtr = makeUniformLayout(
            multiText,
            new int[][] { { 0, 6, 4 }, { 6, 10, 10 } }, // line 0 has "abcd" visible, " \n" invisible
            10f,
            1
        );
        // Range [0, 6) ends at exact lineEnd/lineStart(1): must NOT spill onto line 1
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(multiLtr, multiText.length(), 0, 6, sink);
        check(sink.count == 1 && sink.boxLines[0] == 0,
            "hard-wrap boundary e==lineEnd==lineStart(1) emits only on line 0");
        checkClose(sink.boxData[0], 0f, 0.001f, "line 0 start X");
        checkClose(sink.boxData[1], 40f, 0.001f, "line 0 clamps to lineVisEnd (excludes trailing space/newline)");

        // Range [4, 6) covers only invisible trailing whitespace/newline -> emits 0 boxes
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(multiLtr, multiText.length(), 4, 6, sink);
        check(sink.count == 0, "trailing whitespace-only range (segE <= segS) emits 0 boxes");

        // Multi-line range [2, 8) spans line 0 [2,4) and line 1 [6,8)
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(multiLtr, multiText.length(), 2, 8, sink);
        check(sink.count == 2 && sink.boxLines[0] == 0 && sink.boxLines[1] == 1,
            "multi-line span emits 2 boxes across line 0 and line 1");
        checkClose(sink.boxData[0], 20f, 0.001f, "multi-line line 0 left");
        checkClose(sink.boxData[1], 40f, 0.001f, "multi-line line 0 right");
        checkClose(sink.boxData[2], 0f, 0.001f, "multi-line line 1 left");
        checkClose(sink.boxData[3], 20f, 0.001f, "multi-line line 1 right");

        // 3. CJK text & surrogate-pair boundary (emoji "😀" is 2 UTF-16 chars at [2, 4))
        String cjkEmoji = "中文😀好";
        check(cjkEmoji.length() == 5 && Character.isLowSurrogate(cjkEmoji.charAt(3)),
            "fixture has surrogate pair at indices 2..3");
        FakeLineLayout cjkLayout = makeUniformLayout(cjkEmoji, new int[][] { { 0, 5, 5 } }, 12f, 1);
        check(!cjkLayout.isLowSurrogateAt(2) && cjkLayout.isLowSurrogateAt(3),
            "isLowSurrogateAt detects surrogate boundary");
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(cjkLayout, cjkEmoji.length(), 2, 4, sink);
        check(sink.count == 1, "surrogate pair range emits 1 box");
        checkClose(sink.boxData[0], 24f, 0.001f, "surrogate pair left X");
        checkClose(sink.boxData[1], 48f, 0.001f, "surrogate pair right X");

        // 4. Pure RTL (paraDir == -1) line bounds
        FakeLineLayout rtlPure = makeUniformLayout("אבגדה", new int[][] { { 0, 5, 5 } }, 10f, -1);
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(rtlPure, 5, 0, 2, sink); // first 2 RTL chars sit on visual right [30, 50]
        check(sink.count == 1 && sink.boxLines[0] == 0, "pure RTL emits 1 box");
        checkClose(sink.boxData[0], 30f, 0.001f, "pure RTL prefix left X");
        checkClose(sink.boxData[1], 50f, 0.001f, "pure RTL prefix right X");

        sink.reset();
        ParagraphGeometry.emitRangeBoxes(rtlPure, 5, 3, 5, sink); // last 2 RTL chars sit on visual left [0, 20]
        check(sink.count == 1, "pure RTL suffix emits 1 box");
        checkClose(sink.boxData[0], 0f, 0.001f, "pure RTL suffix left X");
        checkClose(sink.boxData[1], 20f, 0.001f, "pure RTL suffix right X");

        // 5. Mixed BiDi inside LTR paragraph: LTR [0,3) + RTL [3,6) + LTR [6,9) with surrogate pair at [7,9)
        String mixedInLtr = "abcאבגd😀";
        boolean[] rtlInLtr = new boolean[] { false, false, false, true, true, true, false, false, false };
        float[] widthsInLtr = new float[] { 10f, 10f, 10f, 10f, 10f, 10f, 10f, 10f, 10f };
        // primary follows paraDir (+1), secondary follows -paraDir (-1)
        float[] primLtr = new float[] { 0f, 10f, 20f, 30f, 50f, 40f, 60f, 70f, 80f, 90f };
        float[] secLtr  = new float[] { 0f, 10f, 20f, 60f, 50f, 40f, 30f, 70f, 80f, 90f };
        FakeLineLayout mixedLtrLayout = new FakeLineLayout(
            mixedInLtr,
            List.of(new FakeLineLayout.Line(0, 9, 9, 0, 20, 15, 0f, 90f, 1)),
            rtlInLtr, widthsInLtr, primLtr, secLtr
        );
        // Sub-range inside RTL run [3, 5) must use secondaryHorizontal (60 -> 40), not primary (30 -> 40)
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(mixedLtrLayout, 9, 3, 5, sink);
        check(sink.count == 1, "mixed LTR->RTL subrange [3,5) emits 1 box");
        checkClose(sink.boxData[0], 40f, 0.001f, "mixed LTR->RTL [3,5) left X via secondaryHorizontal");
        checkClose(sink.boxData[1], 60f, 0.001f, "mixed LTR->RTL [3,5) right X via secondaryHorizontal");

        // Full span [1, 8) across LTR + RTL + LTR splits into 3 contiguous directional runs
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(mixedLtrLayout, 9, 1, 8, sink);
        check(sink.count == 3, "mixed LTR+RTL+LTR [1,8) splits into 3 directional runs");
        checkClose(sink.boxData[0], 10f, 0.001f, "run 0 LTR left");
        checkClose(sink.boxData[1], 30f, 0.001f, "run 0 LTR right");
        checkClose(sink.boxData[2], 30f, 0.001f, "run 1 RTL left");
        checkClose(sink.boxData[3], 60f, 0.001f, "run 1 RTL right");
        checkClose(sink.boxData[4], 60f, 0.001f, "run 2 LTR left");
        checkClose(sink.boxData[5], 80f, 0.001f, "run 2 LTR right");

        // Mixed-BiDi wrap at rEnd == lineEnd with chStart > rStart (6..9) and chStart == rStart (surrogate 7..9)
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(mixedLtrLayout, 9, 6, 9, sink);
        check(sink.count == 1, "mixed BiDi lineEnd wrap chStart > rStart emits 1 box");
        checkClose(sink.boxData[0], 60f, 0.001f, "mixed BiDi lineEnd [6,9) left X");
        checkClose(sink.boxData[1], 90f, 0.001f, "mixed BiDi lineEnd [6,9) right X via surrogate anchor");

        sink.reset();
        ParagraphGeometry.emitRangeBoxes(mixedLtrLayout, 9, 7, 9, sink);
        check(sink.count == 1, "mixed BiDi lineEnd surrogate wrap chStart == rStart emits 1 box");
        checkClose(sink.boxData[0], 70f, 0.001f, "mixed BiDi lineEnd surrogate [7,9) left X");
        checkClose(sink.boxData[1], 90f, 0.001f, "mixed BiDi lineEnd surrogate [7,9) right X");

        // 6. Mixed BiDi inside RTL paragraph: RTL [0,3) + LTR [3,6) + RTL [6,9)
        String mixedInRtl = "אבגabcדהו";
        boolean[] rtlInRtl = new boolean[] { true, true, true, false, false, false, true, true, true };
        float[] widthsInRtl = new float[] { 10f, 10f, 10f, 10f, 10f, 10f, 10f, 10f, 10f };
        // paraDir = -1: primary follows RTL, secondary follows LTR
        float[] primRtl = new float[] { 90f, 80f, 70f, 60f, 40f, 50f, 30f, 20f, 10f, 0f };
        float[] secRtl  = new float[] { 90f, 80f, 70f, 30f, 40f, 50f, 60f, 20f, 10f, 0f };
        FakeLineLayout mixedRtlLayout = new FakeLineLayout(
            mixedInRtl,
            List.of(new FakeLineLayout.Line(0, 9, 9, 0, 20, 15, 0f, 90f, -1)),
            rtlInRtl, widthsInRtl, primRtl, secRtl
        );
        // Sub-range inside LTR run [3, 5) must use secondaryHorizontal (30 -> 50)
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(mixedRtlLayout, 9, 3, 5, sink);
        check(sink.count == 1, "mixed RTL->LTR subrange [3,5) emits 1 box");
        checkClose(sink.boxData[0], 30f, 0.001f, "mixed RTL->LTR [3,5) left X via secondaryHorizontal");
        checkClose(sink.boxData[1], 50f, 0.001f, "mixed RTL->LTR [3,5) right X via secondaryHorizontal");

        // Mixed-BiDi RTL wrap at rEnd == lineEnd: chStart > rStart ([6,9)) and chStart == rStart ([8,9))
        sink.reset();
        ParagraphGeometry.emitRangeBoxes(mixedRtlLayout, 9, 6, 9, sink);
        check(sink.count == 1, "mixed RTL lineEnd wrap chStart > rStart emits 1 box");
        checkClose(sink.boxData[0], 0f, 0.001f, "mixed RTL lineEnd [6,9) left X");
        checkClose(sink.boxData[1], 30f, 0.001f, "mixed RTL lineEnd [6,9) right X");

        sink.reset();
        ParagraphGeometry.emitRangeBoxes(mixedRtlLayout, 9, 8, 9, sink);
        check(sink.count == 1, "mixed RTL lineEnd single-char chStart == rStart emits 1 box");
        checkClose(sink.boxData[0], 0f, 0.001f, "mixed RTL lineEnd [8,9) left X");
        checkClose(sink.boxData[1], 10f, 0.001f, "mixed RTL lineEnd [8,9) right X");

        // 7. Reusable BoxSink repeated-call verification (buffer reuse without new BoxSink instance)
        for (int iter = 0; iter < 50; iter++) {
            sink.reset();
            ParagraphGeometry.emitRangeBoxes(mixedLtrLayout, 9, 0, 9, sink);
            if (sink.count != 3) {
                throw new AssertionError("FAIL: expected 3 runs on reusable sink iter=" + iter);
            }
        }
        passed++;
    }

    private static void testR3Chain3CViewTypeAndMarginGuard() {
        // 1. ChatViewTypes.paragraphViewType segregation
        check(ChatViewTypes.paragraphViewType("user", "body") == ChatViewTypes.VT_PARA_USER,
            "user body -> VT_PARA_USER");
        check(ChatViewTypes.paragraphViewType("user", "quote") == ChatViewTypes.VT_PARA_QUOTE,
            "user quote -> VT_PARA_QUOTE (not user bubble)");
        check(ChatViewTypes.paragraphViewType("assistant", "quote") == ChatViewTypes.VT_PARA_QUOTE,
            "assistant quote -> VT_PARA_QUOTE");
        check(ChatViewTypes.paragraphViewType("assistant", "heading") == ChatViewTypes.VT_PARA_HEADING,
            "assistant heading -> VT_PARA_HEADING");
        check(ChatViewTypes.paragraphViewType("assistant", "list") == ChatViewTypes.VT_PARA_LIST,
            "assistant list -> VT_PARA_LIST");
        check(ChatViewTypes.paragraphViewType("assistant", "task") == ChatViewTypes.VT_PARA_LIST,
            "assistant task -> VT_PARA_LIST");
        check(ChatViewTypes.paragraphViewType("assistant", "body") == ChatViewTypes.VT_PARAGRAPH,
            "assistant body -> VT_PARAGRAPH");
        check(ChatViewTypes.paragraphViewType("assistant", "") == ChatViewTypes.VT_PARAGRAPH,
            "assistant empty variant -> VT_PARAGRAPH");

        // Distinctness check across all 5 ViewTypes
        int[] vts = new int[] {
            ChatViewTypes.VT_PARAGRAPH,
            ChatViewTypes.VT_PARA_USER,
            ChatViewTypes.VT_PARA_HEADING,
            ChatViewTypes.VT_PARA_LIST,
            ChatViewTypes.VT_PARA_QUOTE
        };
        for (int i = 0; i < vts.length; i++) {
            for (int j = i + 1; j < vts.length; j++) {
                if (vts[i] == vts[j]) {
                    throw new AssertionError("FAIL: duplicate paragraph ViewType " + vts[i]);
                }
            }
        }
        passed++;

        // 2. ParagraphBinder.shouldRequestLayoutOnMarginChange
        check(!ParagraphBinder.shouldRequestLayoutOnMarginChange(false, true, true),
            "shouldRequestLayoutOnMarginChange false when !changed");
        check(!ParagraphBinder.shouldRequestLayoutOnMarginChange(true, false, true),
            "shouldRequestLayoutOnMarginChange false when !isLaidOut (unbound/prefetch holder)");
        check(!ParagraphBinder.shouldRequestLayoutOnMarginChange(true, true, false),
            "shouldRequestLayoutOnMarginChange false when !isAttached");
        check(!ParagraphBinder.shouldRequestLayoutOnMarginChange(true, false, false),
            "shouldRequestLayoutOnMarginChange false when !isLaidOut && !isAttached");
        check(ParagraphBinder.shouldRequestLayoutOnMarginChange(true, true, true),
            "shouldRequestLayoutOnMarginChange true only when changed && isLaidOut && isAttached");
    }

    private static void testR3Chain3DIsolatedTextViewRelayoutGate() {
        final int matchParent = -1;
        final int wrapContent = -2;
        check(IsolatedTextView.canIsolateTextRelayout(true, true, 400, 48, matchParent, 48),
            "canIsolateTextRelayout true when laidOut, hasLayout, width>0, height>0, MATCH_PARENT, lpHeight>0");
        check(!IsolatedTextView.canIsolateTextRelayout(false, true, 400, 48, matchParent, 48),
            "canIsolateTextRelayout false before layout");
        check(!IsolatedTextView.canIsolateTextRelayout(true, false, 400, 48, matchParent, 48),
            "canIsolateTextRelayout false when !hasLayout");
        check(!IsolatedTextView.canIsolateTextRelayout(true, true, 0, 48, matchParent, 48),
            "canIsolateTextRelayout false when width <= 0");
        check(!IsolatedTextView.canIsolateTextRelayout(true, true, 400, 0, matchParent, 48),
            "canIsolateTextRelayout false when height <= 0");
        check(!IsolatedTextView.canIsolateTextRelayout(true, true, 400, 48, wrapContent, 48),
            "canIsolateTextRelayout false when lpWidth == WRAP_CONTENT");
        check(!IsolatedTextView.canIsolateTextRelayout(true, true, 400, 48, 400, 48),
            "canIsolateTextRelayout false when lpWidth != MATCH_PARENT");
        check(!IsolatedTextView.canIsolateTextRelayout(true, true, 400, 48, matchParent, wrapContent),
            "canIsolateTextRelayout false when lpHeight == WRAP_CONTENT");
        check(!IsolatedTextView.canIsolateTextRelayout(true, true, 400, 48, matchParent, 0),
            "canIsolateTextRelayout false when lpHeight <= 0");
    }

    private static List<Integer> oracleChangedUserBubbleIndices(List<UiBlock> prev, List<UiBlock> cur) {
        List<Integer> out = new ArrayList<>();
        if (prev == null || cur == null || prev.isEmpty() || cur.isEmpty()) return out;
        Map<String, Integer> oldPos = new HashMap<>(prev.size() * 2);
        for (int j = 0; j < prev.size(); j++) {
            String bid = prev.get(j).blockId();
            if (!bid.isEmpty()) oldPos.put(bid, j);
        }
        for (int i = 0; i < cur.size(); i++) {
            UiBlock b = cur.get(i);
            if (!(b instanceof ParagraphBlock pb) || !"user".equals(pb.role())
                    || "quote".equals(pb.variant()) || pb.msgId().isEmpty()) {
                continue;
            }
            Integer oldIdx = oldPos.get(b.blockId());
            if (oldIdx == null) continue;
            UiBlock oldB = prev.get(oldIdx);
            if (!(oldB instanceof ParagraphBlock oldPb) || !"user".equals(oldPb.role())
                    || "quote".equals(oldPb.variant()) || oldPb.msgId().isEmpty()) {
                continue;
            }
            if (ChatAdapter.computeUserBubbleGroupFlags(prev, oldIdx)
                    != ChatAdapter.computeUserBubbleGroupFlags(cur, i)) {
                out.add(i);
            }
        }
        return out;
    }

    private static List<UiBlock> build610MixedList() {
        List<UiBlock> list = new ArrayList<>(610);
        for (int i = 0; i < 610; i++) {
            if (i % 5 == 0) {
                list.add(userPara("b-" + i, "m-" + (i / 5), "body"));
            } else if (i % 5 == 4) {
                list.add(new MsgFooterBlock("b-" + i, "m-" + (i / 5), "assistant", "1s", "ok", false));
            } else {
                list.add(assistantPara("b-" + i, "m-" + (i / 5)));
            }
        }
        return list;
    }

    private static void testR3Chain3EPrependCallbackAndUserBubbleFlags() {
        // 1. PrependAwareUpdateCallback: pure top prepend, tail append, multi-op, reset
        List<String> delegated = new ArrayList<>();
        ListUpdateCallback delegate = new ListUpdateCallback() {
            @Override public void onInserted(int position, int count) { delegated.add("I:" + position + ":" + count); }
            @Override public void onRemoved(int position, int count) { delegated.add("R:" + position + ":" + count); }
            @Override public void onMoved(int fromPosition, int toPosition) { delegated.add("M:" + fromPosition + ":" + toPosition); }
            @Override public void onChanged(int position, int count, Object payload) { delegated.add("C:" + position + ":" + count); }
        };
        PrependAwareUpdateCallback cb = new PrependAwareUpdateCallback(delegate, () -> 5);
        cb.onInserted(0, 30);
        check(cb.isSinglePureInsert(), "top prepend sets isSinglePureInsert == true");
        check(cb.lastInsertPos() == 0 && cb.lastInsertCount() == 30,
            "top prepend records pos=0, count=30");
        check(cb.consumePureTopPrepend(), "top prepend consumePureTopPrepend == true");
        check(!cb.isSinglePureInsert() && cb.lastInsertPos() == -1 && cb.lastInsertCount() == 0,
            "consumePureTopPrepend resets batch counters");
        check(delegated.size() == 1 && "I:0:30".equals(delegated.get(0)),
            "delegate receives onInserted(0, 30)");

        // Tail append (position > anchorPreCommitPos)
        cb.reset();
        cb.onInserted(640, 1);
        check(cb.isSinglePureInsert() && cb.lastInsertPos() == 640 && cb.lastInsertCount() == 1,
            "tail append sets isSinglePureInsert=true, pos=640, count=1");
        check(!cb.consumePureTopPrepend(), "tail append consumePureTopPrepend == false");

        // Multi-op (insert + change / insert + remove)
        cb.reset();
        cb.onInserted(0, 10);
        cb.onChanged(10, 1, "update");
        check(!cb.isSinglePureInsert(), "insert + change sets isSinglePureInsert == false");
        check(cb.consumePureTopPrepend(), "pureTopPrepend remains true on insert(0) + change");

        cb.reset();
        cb.onInserted(0, 10);
        cb.onRemoved(10, 1);
        check(!cb.isSinglePureInsert(), "insert + remove sets isSinglePureInsert == false");
        check(cb.consumePureTopPrepend(), "insert(0) + remove after anchor(5) still pureTopPrepend");

        cb.reset();
        cb.onInserted(0, 10);
        cb.onRemoved(2, 1);
        check(!cb.isSinglePureInsert() && !cb.consumePureTopPrepend(),
            "remove at pos<=anchor disrupts top prepend");

        // 2. ChatViewTypes.collectChangedUserBubbleIndices: Top prepend 610 -> 640
        // Case A: User message split across page boundary -> index 30 gets GROUP_JOIN_PREV
        List<UiBlock> prevSplit = build610MixedList();
        prevSplit.set(0, userPara("b-0", "m-split", "body"));
        List<UiBlock> curSplit = new ArrayList<>(640);
        for (int i = 0; i < 29; i++) {
            curSplit.add(assistantPara("old-" + i, "m-old-" + (i / 3)));
        }
        curSplit.add(userPara("old-29", "m-split", "body"));
        curSplit.addAll(prevSplit);
        List<Integer> splitChanged = ChatViewTypes.collectChangedUserBubbleIndices(
            prevSplit, curSplit, true, 0, 30);
        check(splitChanged.equals(List.of(30)),
            "610->640 prepend across split user message detects GROUP_JOIN_PREV change at index 30");
        check(splitChanged.equals(oracleChangedUserBubbleIndices(prevSplit, curSplit)),
            "610->640 split prepend matches O(N) oracle");

        // Case B: Separated by assistant/footer block -> emits nothing
        List<UiBlock> curSeparated = new ArrayList<>(640);
        for (int i = 0; i < 29; i++) {
            curSeparated.add(assistantPara("sep-" + i, "m-sep-" + (i / 3)));
        }
        curSeparated.add(new MsgFooterBlock("sep-29", "m-sep-9", "assistant", "1s", "ok", false));
        curSeparated.addAll(prevSplit);
        List<Integer> sepChanged = ChatViewTypes.collectChangedUserBubbleIndices(
            prevSplit, curSeparated, true, 0, 30);
        check(sepChanged.isEmpty(),
            "610->640 prepend separated by footer emits nothing");
        check(sepChanged.equals(oracleChangedUserBubbleIndices(prevSplit, curSeparated)),
            "610->640 separated prepend matches O(N) oracle");

        // 3. Tail append: detects GROUP_JOIN_NEXT change on pos - 1
        List<UiBlock> prevTail = new ArrayList<>(build610MixedList());
        prevTail.set(609, userPara("u-tail-1", "m-tail", "body"));
        List<UiBlock> curTail = new ArrayList<>(prevTail);
        curTail.add(userPara("u-tail-2", "m-tail", "body"));
        List<Integer> tailChanged = ChatViewTypes.collectChangedUserBubbleIndices(
            prevTail, curTail, true, 610, 1);
        check(tailChanged.equals(List.of(609)),
            "tail append detects GROUP_JOIN_NEXT change at pos-1 (609)");
        check(tailChanged.equals(oracleChangedUserBubbleIndices(prevTail, curTail)),
            "tail append matches O(N) oracle");

        // 4. Multi-op / remove / body -> quote variant change in middle of 640-block list
        List<UiBlock> prev640 = new ArrayList<>(640);
        for (int i = 0; i < 640; i++) {
            if (i >= 300 && i <= 302) {
                prev640.add(userPara("u-" + i, "m-mid", "body"));
            } else if (i % 7 == 0) {
                prev640.add(userPara("u-" + i, "m-" + (i / 7), "body"));
            } else {
                prev640.add(assistantPara("a-" + i, "m-" + (i / 7)));
            }
        }
        // Variant change: body -> quote at index 301
        List<UiBlock> quote640 = new ArrayList<>(prev640);
        quote640.set(301, userPara("u-301", "m-mid", "quote"));
        List<Integer> quoteChanged = ChatViewTypes.collectChangedUserBubbleIndices(
            prev640, quote640, false, -1, 0);
        check(quoteChanged.equals(List.of(300, 302))
                && quoteChanged.equals(oracleChangedUserBubbleIndices(prev640, quote640)),
            "640-block body->quote variant change matches O(N) oracle ([300, 302])");

        // Remove at index 10 + middle variant change at 301 (shifted to 300)
        List<UiBlock> multiOpCur = new ArrayList<>(quote640);
        multiOpCur.remove(10);
        List<Integer> multiChanged = ChatViewTypes.collectChangedUserBubbleIndices(
            prev640, multiOpCur, false, -1, 0);
        check(multiChanged.equals(oracleChangedUserBubbleIndices(prev640, multiOpCur)),
            "multi-op remove + body->quote change in 640-block list matches O(N) oracle");

        // Remove middle user paragraph (301) so 300 and 302 stay joined (0 flag changes)
        List<UiBlock> removeMid = new ArrayList<>(prev640);
        removeMid.remove(301);
        check(ChatViewTypes.collectChangedUserBubbleIndices(prev640, removeMid, false, -1, 0)
                .equals(oracleChangedUserBubbleIndices(prev640, removeMid)),
            "remove middle paragraph of 3-item user bubble matches O(N) oracle");

        // Identical list early exit
        check(ChatViewTypes.collectChangedUserBubbleIndices(
                prev640, new ArrayList<>(prev640), false, -1, 0).isEmpty(),
            "identical 640-block list early-exits with empty list");

        // Prefix/suffix overlap edge case (unique blockIds, prefix & suffix meet without crossing)
        List<UiBlock> overlapPrev = List.of(
            userPara("ov-1", "m-ov", "body"),
            userPara("ov-2", "m-ov", "body"),
            userPara("ov-3", "m-ov", "body")
        );
        List<UiBlock> overlapCur = List.of(
            userPara("ov-1", "m-ov", "body"),
            userPara("ov-2", "m-ov", "body"),
            assistantPara("ov-mid", "m-mid"),
            userPara("ov-3", "m-ov", "body")
        );
        check(ChatViewTypes.collectChangedUserBubbleIndices(overlapPrev, overlapCur, false, -1, 0)
                .equals(oracleChangedUserBubbleIndices(overlapPrev, overlapCur)),
            "prefix/suffix overlap edge case matches O(N) oracle");
    }

    private static void testM1ThemeContrastAndAlertDialog() {
        checkClose((float) NativeTheme.contrastRatioHex("#FFFFFF", "#000000"), 21.0f, 0.05f,
            "black vs white contrast ~21:1");
        checkClose((float) NativeTheme.contrastRatioHex("#000000", "#000000"), 1.0f, 0.01f,
            "identical color contrast == 1:1");
        checkClose((float) NativeTheme.contrastRatioHex("#FFAABBCC", "#112233"),
            (float) NativeTheme.contrastRatioHex("#112233", "#AABBCC"), 0.001f,
            "contrastRatioHex is symmetric and strips alpha");

        for (NativeTheme.Preset preset : NativeTheme.Preset.values()) {
            for (boolean dark : new boolean[] { false, true }) {
                String tag = preset.name() + (dark ? "-dark" : "-light");
                String bg = NativeTheme.bgHex(preset, dark);
                String surface = NativeTheme.surfaceHex(preset, dark);
                String codeBg = NativeTheme.codeBgHex(preset, dark);
                String fgMuted = NativeTheme.fgMutedHex(preset, dark);
                String lineNo = NativeTheme.codeLineNoHex(preset, dark);
                String comment = NativeTheme.hlCommentHex(dark);

                check(NativeTheme.contrastRatioHex(fgMuted, bg) >= 4.5,
                    tag + " fgMuted vs bg >= 4.5");
                check(NativeTheme.contrastRatioHex(fgMuted, surface) >= 4.5,
                    tag + " fgMuted vs surface >= 4.5");
                check(NativeTheme.contrastRatioHex(lineNo, codeBg) >= 4.5,
                    tag + " codeLineNo vs codeBg >= 4.5");
                check(NativeTheme.contrastRatioHex(comment, codeBg) >= 4.5,
                    tag + " hlComment vs codeBg >= 4.5");
            }
        }

        int darkDlg = NativeTheme.resolveAlertDialogTheme(true);
        int lightDlg = NativeTheme.resolveAlertDialogTheme(false);
        check(darkDlg == android.R.style.Theme_Material_Dialog_Alert,
            "resolveAlertDialogTheme(true) -> Theme_Material_Dialog_Alert");
        check(lightDlg == android.R.style.Theme_Material_Light_Dialog_Alert,
            "resolveAlertDialogTheme(false) -> Theme_Material_Light_Dialog_Alert");
        check(darkDlg != lightDlg, "dark and light alert dialog themes differ");
    }

    private static void testM1EdgeFadeOverlayColorAndConstants() {
        check(EdgeFadeOverlay.FADE_HEIGHT_DP == 18, "EdgeFadeOverlay FADE_HEIGHT_DP == 18");
        check(EdgeFadeOverlay.transparentEdgeColor(0xFFF6F2E9) == 0x00F6F2E9,
            "transparentEdgeColor clears alpha on light bg");
        check(EdgeFadeOverlay.transparentEdgeColor(0xFF111214) == 0x00111214,
            "transparentEdgeColor clears alpha on dark bg");
        check(EdgeFadeOverlay.transparentEdgeColor(0x80ABCDEF) == 0x00ABCDEF,
            "transparentEdgeColor clears partial alpha");
        check(EdgeFadeOverlay.transparentEdgeColor(0) == 0,
            "transparentEdgeColor keeps zero as zero");
    }

    private static void testM1CodeBlockSlicer120Lines() {
        check(CodeBlockSlicer.DEFAULT_COLLAPSE_LINES == 120,
            "CodeBlockSlicer DEFAULT_COLLAPSE_LINES == 120");

        CodeBlockSlicer.SliceResult nil = CodeBlockSlicer.sliceDisplayLines(null, null, 120);
        check(!nil.truncated() && nil.totalLines() == 1 && nil.shownLines() == 1 && "".equals(nil.displayCode()),
            "null code -> 1 line, untruncated");

        // Exact 120 lines -> untruncated
        List<String> lines120 = new ArrayList<>(120);
        for (int i = 1; i <= 120; i++) lines120.add("line-" + i);
        String code120 = String.join("\n", lines120);
        CodeBlockSlicer.SliceResult r120 = CodeBlockSlicer.sliceDisplayLines(code120, List.of(), 120);
        check(!r120.truncated() && r120.totalLines() == 120 && r120.shownLines() == 120
                && code120.equals(r120.displayCode()),
            "exact 120 lines stays untruncated");
        check(CodeBlockView.computeLogicalLineStarts(r120.displayCode()).length == 120,
            "exact 120 lines produces 120 logical line starts");

        // 120 lines + trailing newline (= 121 logical lines) -> truncated to exact 120 lines with 0 phantom 121st line
        String code120TrailingNl = code120 + "\n";
        CodeBlockSlicer.SliceResult rTrailing = CodeBlockSlicer.sliceDisplayLines(code120TrailingNl, List.of(), 120);
        check(rTrailing.truncated() && rTrailing.totalLines() == 121 && rTrailing.shownLines() == 120,
            "120 lines + trailing newline truncates 121 -> 120");
        check(code120.equals(rTrailing.displayCode()) && !rTrailing.displayCode().endsWith("\n"),
            "truncated displayCode cuts before 120th newline without trailing newline");
        check(CodeBlockView.computeLogicalLineStarts(rTrailing.displayCode()).length == 120,
            "truncated displayCode has exact 120 logical line starts (0 phantom empty line)");

        // 200 lines with tokens: inside, boundary-spanning, and out-of-bounds
        List<String> lines200 = new ArrayList<>(200);
        for (int i = 1; i <= 200; i++) lines200.add("row_" + i);
        String code200 = String.join("\n", lines200);
        int cutLen = code120.length();
        // Verify exact cut offset for row_1..row_120
        List<String> expected120 = new ArrayList<>(120);
        for (int i = 1; i <= 120; i++) expected120.add("row_" + i);
        String expectedStr120 = String.join("\n", expected120);
        int exactCut = expectedStr120.length();
        List<CodeToken> tokens = List.of(
            new CodeToken(0, 5, "keyword"),
            new CodeToken(exactCut - 3, exactCut + 5, "string"),
            new CodeToken(exactCut, exactCut + 4, "comment"),
            new CodeToken(exactCut + 10, exactCut + 20, "number")
        );
        CodeBlockSlicer.SliceResult r200 = CodeBlockSlicer.sliceDisplayLines(code200, tokens, 120);
        check(r200.truncated() && r200.totalLines() == 200 && r200.shownLines() == 120,
            "200 lines truncates to 120");
        check(expectedStr120.equals(r200.displayCode()),
            "200-line displayCode equals exact first 120 lines");
        check(CodeBlockView.computeLogicalLineStarts(r200.displayCode()).length == 120,
            "200-line slice has exact 120 line starts");
        check(r200.displayTokens().size() == 2,
            "out-of-bounds tokens dropped, inside & spanning tokens kept");
        check(r200.displayTokens().get(0).equals(new CodeToken(0, 5, "keyword")),
            "inside token kept intact");
        check(r200.displayTokens().get(1).equals(new CodeToken(exactCut - 3, exactCut, "string")),
            "spanning token clamped to cutLen");
        check(cutLen > 0, "sanity");

        // maxLines = 1 edge cases
        CodeBlockSlicer.SliceResult one = CodeBlockSlicer.sliceDisplayLines("a\nb", List.of(new CodeToken(0, 3, "attr")), 1);
        check(one.truncated() && "a".equals(one.displayCode()) && one.shownLines() == 1
                && CodeBlockView.computeLogicalLineStarts(one.displayCode()).length == 1
                && one.displayTokens().equals(List.of(new CodeToken(0, 1, "attr"))),
            "maxLines=1 cuts before first newline and clamps token");
        CodeBlockSlicer.SliceResult emptyFirst = CodeBlockSlicer.sliceDisplayLines("\nb", List.of(new CodeToken(0, 2, "attr")), 1);
        check(emptyFirst.truncated() && "".equals(emptyFirst.displayCode())
                && CodeBlockView.computeLogicalLineStarts(emptyFirst.displayCode()).length == 1
                && emptyFirst.displayTokens().isEmpty(),
            "maxLines=1 with leading newline produces empty displayCode and empty tokens");
    }

    private static void testAdversarialToolOutputPathSpans() {
        List<ToolOutputPathSpanHelper.Range> bracket = ToolOutputPathSpanHelper.findRanges(
            "See [/data/data/ha.chi.neo/a.java:42]");
        check(bracket.size() == 1 && "/data/data/ha.chi.neo/a.java:42".equals(bracket.get(0).target()),
            "ToolOutputPathSpanHelper stops before closing ]");

        List<ToolOutputPathSpanHelper.Range> curly = ToolOutputPathSpanHelper.findRanges(
            "path={/sdcard/foo/bar.md}");
        check(curly.size() == 1 && "/sdcard/foo/bar.md".equals(curly.get(0).target()),
            "ToolOutputPathSpanHelper stops before closing }");

        List<ToolOutputPathSpanHelper.Range> cjk = ToolOutputPathSpanHelper.findRanges(
            "【/sdcard/a.md】、「/sdcard/b.kt:9」、《/sdcard/c.txt》");
        check(cjk.size() == 3
                && "/sdcard/a.md".equals(cjk.get(0).target())
                && "/sdcard/b.kt:9".equals(cjk.get(1).target())
                && "/sdcard/c.txt".equals(cjk.get(2).target()),
            "ToolOutputPathSpanHelper parses paths inside 【】「」《》 without trailing delimiters");

        List<ToolOutputPathSpanHelper.Range> errPunct = ToolOutputPathSpanHelper.findRanges(
            "Error: 读取失败 /sdcard/foo.java:10！\nerror: 缺失 /sdcard/bar.java:20？");
        check(errPunct.size() == 2
                && "/sdcard/foo.java:10".equals(errPunct.get(0).target())
                && "/sdcard/bar.java:20".equals(errPunct.get(1).target()),
            "ToolOutputPathSpanHelper stops before ！ and ？ on Error:/error: lines");

        List<ToolOutputPathSpanHelper.Range> quoted = ToolOutputPathSpanHelper.findRanges(
            "打开 \"/sdcard/a.txt\" 和 '/sdcard/b.txt' 与 [file:///sdcard/notes.md#L10-L20]");
        check(quoted.size() == 3
                && "/sdcard/a.txt".equals(quoted.get(0).target())
                && "/sdcard/b.txt".equals(quoted.get(1).target())
                && "file:///sdcard/notes.md#L10-L20".equals(quoted.get(2).target()),
            "ToolOutputPathSpanHelper stops before quotes and closing bracket on file:// URL");
    }

    private static void testR2B03LinkActionExactPathCompat() {
        NativeChatView.LinkAction colon = NativeChatView.classifyLinkTarget("file:///workspace/time%3A12");
        check(colon.kind() == NativeChatView.LinkKind.LOCAL_FILE
                && "/workspace/time:12".equals(colon.target())
                && "/workspace/time:12".equals(colon.exactPath())
                && colon.line() == 0,
            "R2B-03 classifyLinkTarget preserves exactPath=/workspace/time:12 with line=0");

        NativeChatView.LinkAction colonLine = NativeChatView.classifyLinkTarget("file:///workspace/time%3A12#L5");
        check(colonLine.kind() == NativeChatView.LinkKind.LOCAL_FILE
                && "/workspace/time:12:5".equals(colonLine.target())
                && "/workspace/time:12".equals(colonLine.exactPath())
                && colonLine.line() == 5,
            "R2B-03 classifyLinkTarget keeps target():5 compat while exactPath/line prevent re-stripping");

        NativeChatView.LinkAction compat2 = new NativeChatView.LinkAction(
            NativeChatView.LinkKind.LOCAL_FILE, "/sdcard/a.txt");
        check("".equals(compat2.exactPath()) && compat2.line() == 0,
            "R2B-03 2-arg LinkAction constructor preserves default exactPath/line");
    }
}
