package ha.chi.neo.ui.widgets;

import ha.chi.neo.ui.theme.SkinRules;

/**
 * 纯行几何排版计算器（零 Android 视图依赖、零对象分配，支持纯 JVM 单元测试）：
 * - 基于 LineLayoutAccess 抽象精确计算行内代码胶囊、跨块选字高亮与链接下划线的逐行视觉包围盒；
 * - 支持 LTR、纯 RTL 与混合 BiDi 文本分段（runMatchesPara 判断主/次水平坐标），
 *   替代 onLayout 中的 Layout.getSelectionPath + Region.setPath + RegionIterator 栅格化开销。
 */
public final class ParagraphGeometry {
    private ParagraphGeometry() {}

    /** 最小原语行布局访问抽象（可由 Android Layout 适配器或纯 JVM 测试桩实现）。 */
    public interface LineLayoutAccess {
        int getLineCount();
        int getLineForOffset(int offset);
        int getLineStart(int line);
        int getLineEnd(int line);
        int getLineVisibleEnd(int line);
        int getLineTop(int line);
        int getLineBottom(int line);
        int getLineBaseline(int line);
        float getLineLeft(int line);
        float getLineRight(int line);
        int getParagraphDirection(int line);
        boolean isRtlCharAt(int offset);
        float getPrimaryHorizontal(int offset);
        float getSecondaryHorizontal(int offset);
        boolean isLowSurrogateAt(int offset);
        float measureText(int start, int end);
        default boolean isLineUniformLtr(int line) { return false; }
    }

    /** 零 GC 几何输出接收器：每次 emit 仅传递原始 float/int 参数，绝不分配矩形对象。 */
    public interface BoxSink {
        void onBox(float left, float right, int line);
    }

    /**
     * 计算区间 [start, end) 在各视觉行上的水平包围盒并逐段回调 sink。
     * 全程零堆分配，兼容硬换行边界、行尾空白折叠、代理对及混合 BiDi 段落。
     */
    public static void emitRangeBoxes(
            LineLayoutAccess layout, int textLen, int start, int end, BoxSink sink) {
        if (layout == null || sink == null || textLen <= 0) return;
        int lineCount = layout.getLineCount();
        if (lineCount <= 0) return;

        int s = Math.max(0, Math.min(textLen, start));
        int e = Math.max(s, Math.min(textLen, end));
        if (e <= s) return;

        int startLine = Math.max(0, Math.min(lineCount - 1, layout.getLineForOffset(s)));
        int endLine = Math.max(startLine, Math.min(lineCount - 1, layout.getLineForOffset(e - 1)));

        for (int line = startLine; line <= endLine; line++) {
            int lineStart = layout.getLineStart(line);
            int lineEnd = layout.getLineEnd(line);
            int lineVisEnd = layout.getLineVisibleEnd(line);
            int segS = Math.max(s, lineStart);
            int segE = Math.min(e, lineVisEnd);
            if (segE <= segS) continue;

            int paraDir = layout.getParagraphDirection(line);
            boolean paraRtl = paraDir == -1;
            boolean lineUniformDir = layout.isLineUniformLtr(line);
            if (!lineUniformDir) {
                lineUniformDir = true;
                for (int k = lineStart; k < lineVisEnd; k++) {
                    if (layout.isRtlCharAt(k) != paraRtl) {
                        lineUniformDir = false;
                        break;
                    }
                }
            }

            int rStart = segS;
            while (rStart < segE) {
                boolean rtl = lineUniformDir ? paraRtl : layout.isRtlCharAt(rStart);
                int rEnd;
                if (lineUniformDir) {
                    rEnd = segE;
                } else {
                    rEnd = rStart + 1;
                    while (rEnd < segE && layout.isRtlCharAt(rEnd) == rtl) {
                        rEnd++;
                    }
                }

                boolean runMatchesPara = (rtl == paraRtl);
                float xStart;
                if (rStart == lineStart && lineUniformDir) {
                    xStart = rtl ? layout.getLineRight(line) : layout.getLineLeft(line);
                } else {
                    xStart = runMatchesPara
                        ? layout.getPrimaryHorizontal(rStart)
                        : layout.getSecondaryHorizontal(rStart);
                }

                float xEnd;
                if (rEnd < lineEnd) {
                    xEnd = runMatchesPara
                        ? layout.getPrimaryHorizontal(rEnd)
                        : layout.getSecondaryHorizontal(rEnd);
                } else if (lineUniformDir) {
                    xEnd = rtl ? layout.getLineLeft(line) : layout.getLineRight(line);
                } else {
                    int chStart = rEnd - 1;
                    if (chStart > rStart && layout.isLowSurrogateAt(chStart)) {
                        chStart--;
                    }
                    float anchorX = (chStart == rStart)
                        ? xStart
                        : (runMatchesPara
                            ? layout.getPrimaryHorizontal(chStart)
                            : layout.getSecondaryHorizontal(chStart));
                    float w = layout.measureText(chStart, rEnd);
                    xEnd = anchorX + (rtl ? -w : w);
                }

                float left = Math.min(xStart, xEnd);
                float right = Math.max(xStart, xEnd);
                if (right > left) {
                    sink.onBox(left, right, line);
                }
                rStart = rEnd;
            }
        }
    }

    /**
     * 纯 JVM 可测链接下划线 Y 坐标计算：基线下方偏移并对末行（includeFontPadding=false）做防裁切钳位。
     */
    public static float computeLinkUnderlineY(
            int baseline, int lineBottom, int descent, float minOffsetPx, float strokeWidthPx) {
        float desired = baseline + Math.max(minOffsetPx, Math.max(0, descent) * 0.42f);
        float maxSafeY = lineBottom - Math.max(0.5f, strokeWidthPx * 0.5f);
        return Math.max((float) baseline, Math.min(maxSafeY, desired));
    }

    /** 纯 JVM 可测行内 code 胶囊圆角（拾色 6dp、其余 5dp）。 */
    public static float inlineCodeCornerDp(String skin) {
        return SkinRules.forSkin(skin).inlineCodeCornerDp();
    }

    /** 纯 JVM 可测行内 code 描边宽度（全皮肤 0dp）。 */
    public static float inlineCodeBorderDp(String skin) {
        return SkinRules.forSkin(skin).inlineCodeBorderDp();
    }

    /** 纯 JVM 可测行内 code 水平内边距（对齐 Web padding: 1.5px 5px）。 */
    public static float inlineCodePadHDp() {
        return 5f;
    }

    /** 纯 JVM 可测行内 code 垂直内边距（对齐 Web padding: 1.5px 5px）。 */
    public static float inlineCodePadVDp() {
        return 1.5f;
    }

    /** 纯 JVM 可测 Zalgo 极端组合音标 DoS 防护：单基字符最多保留 6 枚连续组合音标，正常文本零拷贝直通。 */
    public static String sanitizeCombiningFlood(String s) {
        if (s == null || s.length() < 8) return s;
        int n = s.length();
        int run = 0;
        int firstOverflow = -1;
        for (int i = 0; i < n; i++) {
            char ch = s.charAt(i);
            if (ch >= 0x0300 && isCombiningMark(ch)) {
                if (++run > 6) { firstOverflow = i; break; }
            } else {
                run = 0;
            }
        }
        if (firstOverflow < 0) return s;
        StringBuilder sb = new StringBuilder(n);
        sb.append(s, 0, firstOverflow);
        run = 7;
        for (int i = firstOverflow + 1; i < n; i++) {
            char ch = s.charAt(i);
            if (ch >= 0x0300 && isCombiningMark(ch)) {
                if (++run <= 6) sb.append(ch);
            } else {
                run = 0;
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static boolean isCombiningMark(char ch) {
        int type = Character.getType(ch);
        return type == Character.NON_SPACING_MARK
            || type == Character.COMBINING_SPACING_MARK
            || type == Character.ENCLOSING_MARK;
    }
}
