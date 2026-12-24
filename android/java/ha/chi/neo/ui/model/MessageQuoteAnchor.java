package ha.chi.neo.ui.model;

import java.util.List;

/**
 * 纯 JVM 消息正文拼接与长按段落锚点解析：
 * - 统一跳过消息头/底栏/分割线，有正文时优先过滤思考与工具噪声；
 * - 将用户长按命中的块 ID 与块内字符偏移精确映射为弹窗文本中的自然段选区；
 * - 计算自动滚动 Y 坐标，确保长按段落落在视口偏上舒适阅读区。
 */
public final class MessageQuoteAnchor {
    public record Target(String text, int selStart, int selEnd) {
        public static final Target EMPTY = new Target("", -1, -1);

        public boolean hasAnchor() {
            return selStart >= 0 && selEnd > selStart && selEnd <= text.length();
        }
    }

    private MessageQuoteAnchor() {}

    public static String collectMessageText(List<UiBlock> blocks, String msgId) {
        return resolve(blocks, msgId, "", -1).text();
    }

    public static Target resolve(List<UiBlock> blocks, String msgId, String anchorBlockId, int anchorCharOffset) {
        if (blocks == null || blocks.isEmpty() || msgId == null || msgId.isEmpty()) return Target.EMPTY;
        Target prose = collectFiltered(blocks, msgId, anchorBlockId, anchorCharOffset, true);
        return prose.text().isEmpty()
            ? collectFiltered(blocks, msgId, anchorBlockId, anchorCharOffset, false)
            : prose;
    }

    private static Target collectFiltered(
        List<UiBlock> blocks, String msgId, String anchorBlockId, int anchorCharOffset, boolean skipMeta
    ) {
        StringBuilder sb = new StringBuilder();
        boolean hasBlockAnchor = anchorBlockId != null && !anchorBlockId.isEmpty();
        int hitStart = -1;
        int hitEnd = -1;
        int hitGlobalOff = -1;
        boolean hitProseFirstParaFallback = false;

        for (UiBlock b : blocks) {
            if (b == null || !msgId.equals(b.msgId())) continue;
            if (b instanceof MsgHeaderBlock || b instanceof MsgFooterBlock || b instanceof DividerBlock) continue;
            if (skipMeta && isMetaNoiseBlock(b)) continue;
            String plain = b.fallbackPlainText();
            if (plain == null) continue;
            int rawLen = plain.length();
            int lead = 0;
            while (lead < rawLen && plain.charAt(lead) <= ' ') lead++;
            int trail = rawLen;
            while (trail > lead && plain.charAt(trail - 1) <= ' ') trail--;
            if (lead >= trail) continue;

            if (sb.length() > 0) sb.append("\n\n");
            int blockStart = sb.length();
            sb.append(plain, lead, trail);
            int blockEnd = sb.length();

            if (hasBlockAnchor && hitStart < 0 && anchorBlockId.equals(b.blockId())) {
                hitStart = blockStart;
                hitEnd = blockEnd;
                if (anchorCharOffset >= 0) {
                    int localOff = Math.max(0, Math.min(blockEnd - blockStart, anchorCharOffset - lead));
                    hitGlobalOff = blockStart + localOff;
                } else if (b instanceof MsgProseBlock) {
                    hitProseFirstParaFallback = true;
                }
            }
        }

        String text = sb.toString();
        if (text.isEmpty()) return Target.EMPTY;
        if (hitStart < 0 || hitEnd <= hitStart) return new Target(text, -1, -1);

        if (hitGlobalOff >= 0) {
            int[] range = findParagraphRange(text, hitStart, hitEnd, hitGlobalOff);
            return new Target(text, range[0], range[1]);
        }
        if (hitProseFirstParaFallback) {
            int[] range = findParagraphRange(text, hitStart, hitEnd, hitStart);
            return new Target(text, range[0], range[1]);
        }
        return new Target(text, hitStart, hitEnd);
    }

    /** 在 [blockStart, blockEnd) 块范围内，围绕 globalOffset 定位单个自然段（以换行符分段并裁掉首尾空白）。 */
    public static int[] findParagraphRange(String text, int blockStart, int blockEnd, int globalOffset) {
        if (text == null || blockStart < 0 || blockEnd <= blockStart || blockEnd > text.length()) {
            return new int[] { -1, -1 };
        }
        int pos = Math.max(blockStart, Math.min(blockEnd - 1, globalOffset));
        if (isLineBreak(text.charAt(pos))) {
            int left = pos - 1;
            while (left >= blockStart && isLineBreak(text.charAt(left))) left--;
            if (left >= blockStart) {
                pos = left;
            } else {
                int right = pos + 1;
                while (right < blockEnd && isLineBreak(text.charAt(right))) right++;
                if (right < blockEnd) pos = right;
            }
        }

        int s = pos;
        while (s > blockStart && !isLineBreak(text.charAt(s - 1))) s--;
        int e = pos + 1;
        while (e < blockEnd && !isLineBreak(text.charAt(e))) e++;

        while (s < e && text.charAt(s) <= ' ') s++;
        while (e > s && text.charAt(e - 1) <= ' ') e--;
        if (s >= e) return new int[] { blockStart, blockEnd };
        return new int[] { s, e };
    }

    /** 纯 JVM 可测锚点滚动坐标：尽量将选中段放在视口上 ~20% 舒适位置，同时保证段首不被挤出顶部。 */
    public static int computeScrollY(
        int lineTopPx, int lineBottomPx, int viewportHeightPx, int contentHeightPx, int topMarginPx
    ) {
        if (viewportHeightPx <= 0 || contentHeightPx <= viewportHeightPx) return 0;
        int maxScroll = contentHeightPx - viewportHeightPx;
        int margin = Math.max(0, topMarginPx);
        int ideal = lineTopPx - Math.max(margin, Math.round(viewportHeightPx * 0.20f));
        int minForBottom = lineBottomPx - viewportHeightPx + margin;
        int chosen = Math.max(ideal, Math.min(lineTopPx - margin, minForBottom));
        return Math.max(0, Math.min(maxScroll, chosen));
    }

    private static boolean isLineBreak(char c) {
        return c == '\n' || c == '\r';
    }

    private static boolean isMetaNoiseBlock(UiBlock b) {
        return b instanceof ToolGroupBlock || b instanceof ToolStepRowBlock
            || b instanceof ToolPageBlock || b instanceof PermCardBlock || b instanceof AgMarkBlock;
    }
}
