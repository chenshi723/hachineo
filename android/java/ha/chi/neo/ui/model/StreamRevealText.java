package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 纯 JVM 流式文本平滑揭示切分、结构比对与前缀对齐辅助（零 Android 依赖）：
 * - 按 Unicode 码点与字素簇安全切分（不劈断代理对、组合音标、变体选择符、肤色修饰与 ZWJ 表情序列）；
 * - 同步裁剪 InlineSpan 与 CodeToken，流式未完结代码块保持 closed=false 以避免污染高亮缓存；
 * - 识别 ui-blocks.js mergeProse / finalizeTextSegment 合并前后的相邻纯文本段以便无闪烁续播。
 */
public final class StreamRevealText {
    private static final int MAX_CLUSTER_EXTEND = 16;

    private StreamRevealText() {}

    /** 仅对流式活轮次（live:）的助手正文/合并散文/代码块执行平滑揭示；历史块、用户消息、工具卡、页头页脚等即时落位。 */
    public static boolean isPaceable(UiBlock block) {
        if (block == null || !"assistant".equals(block.role()) || !block.msgId().startsWith("live:")) {
            return false;
        }
        return block instanceof ParagraphBlock
            || block instanceof MsgProseBlock
            || block instanceof CodeBlock;
    }

    /** 属于 ui-blocks.js mergeProse 可合并范围的助手正文段落。 */
    public static boolean isMergeableProse(UiBlock block) {
        if (block == null || !"assistant".equals(block.role())) return false;
        if (block instanceof MsgProseBlock) return true;
        return block instanceof ParagraphBlock p && "body".equals(p.variant());
    }

    public static String textOf(UiBlock block) {
        if (block instanceof ParagraphBlock p) return p.text();
        if (block instanceof MsgProseBlock mp) return mp.text();
        if (block instanceof CodeBlock cb) return cb.code();
        return "";
    }

    public static int textLength(UiBlock block) {
        return textOf(block).length();
    }

    /** 判断两块在 RecyclerView 视图类型与外框排版属性上是否同构（决定能否走 O(1) 就地尾块刷新）。 */
    public static boolean sameStructure(UiBlock a, UiBlock b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (!Objects.equals(a.blockId(), b.blockId()) || !Objects.equals(a.blockType(), b.blockType())) {
            return false;
        }
        if (a instanceof ParagraphBlock pa && b instanceof ParagraphBlock pb) {
            return Objects.equals(pa.role(), pb.role()) && Objects.equals(pa.variant(), pb.variant())
                && pa.level() == pb.level() && pa.indent() == pb.indent()
                && pa.checked() == pb.checked() && Objects.equals(pa.marker(), pb.marker());
        }
        if (a instanceof CodeBlock ca && b instanceof CodeBlock cb) {
            return Objects.equals(ca.role(), cb.role()) && Objects.equals(ca.lang(), cb.lang());
        }
        return Objects.equals(a.role(), b.role());
    }

    /** 将目标 UTF-16 截断点向前微调到安全字素边界，防劈断代理对/组合字符/ZWJ 组合表情。 */
    public static int safeCutIndex(String text, int targetLen) {
        if (text == null || text.isEmpty() || targetLen <= 0) return 0;
        int len = text.length();
        if (targetLen >= len) return len;
        int cut = targetLen;
        int limit = Math.min(len, cut + MAX_CLUSTER_EXTEND);
        if (text.charAt(cut - 1) == '\r' && text.charAt(cut) == '\n') {
            cut++;
        } else if (Character.isHighSurrogate(text.charAt(cut - 1)) && Character.isLowSurrogate(text.charAt(cut))) {
            cut++;
        } else {
            // 若 targetLen 恰好落在 ZWJ（U+200D）之后，吞并其粘连的后续非换行码点，避免劈断家庭/职业等 ZWJ 表情簇
            while (cut < limit && text.charAt(cut - 1) == '\u200D') {
                int nextCp = Character.codePointAt(text, cut);
                if (nextCp == '\r' || nextCp == '\n') break;
                cut += Character.charCount(nextCp);
            }
        }
        while (cut < limit) {
            int cp = Character.codePointAt(text, cut);
            int cpLen = Character.charCount(cp);
            if (isExtendingClusterCp(cp)) {
                cut += cpLen;
                continue;
            }
            if (cp == 0x200D) {
                cut += cpLen;
                if (cut < limit) {
                    int joinedCp = Character.codePointAt(text, cut);
                    if (joinedCp != '\r' && joinedCp != '\n') cut += Character.charCount(joinedCp);
                }
                continue;
            }
            if (isRegionalIndicator(cp) && hasOddLeadingRegionalIndicators(text, cut)) {
                cut += cpLen;
                continue;
            }
            break;
        }
        if (cut < len && cut > 0 && text.charAt(cut - 1) == '\r' && text.charAt(cut) == '\n') cut++;
        return Math.min(len, cut);
    }

    private static boolean isExtendingClusterCp(int cp) {
        int type = Character.getType(cp);
        if (type == Character.NON_SPACING_MARK
            || type == Character.COMBINING_SPACING_MARK
            || type == Character.ENCLOSING_MARK) return true;
        return (cp >= 0xFE00 && cp <= 0xFE0F)
            || (cp >= 0xE0020 && cp <= 0xE007F)
            || (cp >= 0xE0100 && cp <= 0xE01EF)
            || (cp >= 0x1F3FB && cp <= 0x1F3FF);
    }

    private static boolean isRegionalIndicator(int cp) { return cp >= 0x1F1E6 && cp <= 0x1F1FF; }

    private static boolean hasOddLeadingRegionalIndicators(String text, int pos) {
        int count = 0;
        for (int idx = pos; idx > 0; ) {
            int prevCp = Character.codePointBefore(text, idx);
            if (!isRegionalIndicator(prevCp)) break;
            count++;
            idx -= Character.charCount(prevCp);
        }
        return (count & 1) == 1;
    }

    public static List<InlineSpan> clipInlineSpans(List<InlineSpan> spans, int cut) {
        if (spans == null || spans.isEmpty() || cut <= 0) return List.of();
        List<InlineSpan> out = null;
        for (int i = 0, n = spans.size(); i < n; i++) {
            InlineSpan sp = spans.get(i);
            if (sp == null || sp.start() >= cut) continue;
            int end = Math.min(sp.end(), cut);
            if (end <= sp.start()) continue;
            if (out == null) out = new ArrayList<>(Math.min(n, 16));
            out.add(end == sp.end() ? sp : new InlineSpan(sp.start(), end, sp.kind(), sp.arg()));
        }
        return out == null ? List.of() : List.copyOf(out);
    }

    public static List<CodeToken> clipCodeTokens(List<CodeToken> tokens, int cut) {
        if (tokens == null || tokens.isEmpty() || cut <= 0) return List.of();
        List<CodeToken> out = null;
        for (int i = 0, n = tokens.size(); i < n; i++) {
            CodeToken tk = tokens.get(i);
            if (tk == null || tk.start() >= cut) continue;
            int end = Math.min(tk.end(), cut);
            if (end <= tk.start()) continue;
            if (out == null) out = new ArrayList<>(Math.min(n, 32));
            out.add(end == tk.end() ? tk : new CodeToken(tk.start(), end, tk.cls()));
        }
        return out == null ? List.of() : List.copyOf(out);
    }

    /** 构造揭示至 targetLen 的前缀块；已完整揭示时直接返回原对象（零分配）。 */
    public static UiBlock sliceBlock(UiBlock block, int targetLen) {
        if (block == null) return null;
        String text = textOf(block);
        int cut = safeCutIndex(text, targetLen);
        if (cut >= text.length()) return block;
        String sub = text.substring(0, cut);
        if (block instanceof ParagraphBlock p) {
            return p.withText(sub, clipInlineSpans(p.spans(), cut));
        }
        if (block instanceof MsgProseBlock mp) {
            return new MsgProseBlock(mp.blockId(), mp.msgId(), mp.role(), sub, clipInlineSpans(mp.spans(), cut));
        }
        if (block instanceof CodeBlock cb) {
            return new CodeBlock(
                cb.blockId(), cb.msgId(), cb.role(), cb.lang(), sub,
                clipCodeTokens(cb.tokens(), cut), false, countLines(sub), false
            );
        }
        return block;
    }

    public static int countLines(String s) {
        if (s == null || s.isEmpty()) return 1;
        int lines = 1;
        for (int i = 0, n = s.length(); i < n; i++) if (s.charAt(i) == '\n') lines++;
        return lines;
    }

    public static int commonPrefixLen(String a, String b) {
        if (a == null || b == null) return 0;
        int n = Math.min(a.length(), b.length()), i = 0;
        while (i < n && a.charAt(i) == b.charAt(i)) i++;
        if (i > 0 && Character.isHighSurrogate(a.charAt(i - 1))
                && ((i < a.length() && Character.isLowSurrogate(a.charAt(i)))
                    || (i < b.length() && Character.isLowSurrogate(b.charAt(i))))) {
            i--;
        }
        return i;
    }

    public static int firstStructuralDiverge(List<UiBlock> a, List<UiBlock> b, int limit) {
        return StreamRevealAlign.firstStructuralDiverge(a, b, limit);
    }

    public static boolean sameContentPrefix(List<UiBlock> a, List<UiBlock> b, int count) {
        return StreamRevealAlign.sameContentPrefix(a, b, count);
    }

    public static boolean hasBarrierAhead(List<UiBlock> list, int fromIdx) {
        return StreamRevealAlign.hasBarrierAhead(list, fromIdx);
    }

    public static boolean hasUrgentBarrierAhead(List<UiBlock> list, int fromIdx) {
        return StreamRevealAlign.hasUrgentBarrierAhead(list, fromIdx);
    }

    public static int countPaceableRemaining(List<UiBlock> list, int frontierIdx, int revealedChars) {
        return StreamRevealAlign.countPaceableRemaining(list, frontierIdx, revealedChars);
    }

    public static int countAllQueuedPaceable(List<UiBlock> list, int frontierIdx, int revealedChars) {
        return StreamRevealAlign.countAllQueuedPaceable(list, frontierIdx, revealedChars);
    }

    public static boolean hasNewLiveAssistantText(List<UiBlock> prev, List<UiBlock> next) {
        return StreamRevealAlign.hasNewLiveAssistantText(prev, next);
    }

    public static String concatRevealedProse(List<UiBlock> blocks, int start, int endIdx, int tailRevealed, String msgId) {
        return StreamRevealAlign.concatRevealedProse(blocks, start, endIdx, tailRevealed, msgId);
    }

    public static int resolveReconcileIndex(List<UiBlock> prev, List<UiBlock> next, int diffIdx, int prevFrontierIdx) {
        return StreamRevealAlign.resolveReconcileIndex(prev, next, diffIdx, prevFrontierIdx);
    }

    public static int computeMatchedPrefix(List<UiBlock> prev, UiBlock nextAtRec, int recIdx, int prevFrontierIdx, int prevRevealed) {
        return StreamRevealAlign.computeMatchedPrefix(prev, nextAtRec, recIdx, prevFrontierIdx, prevRevealed);
    }

    /** 零分配检查 [0..cut) 已揭示前缀的文本及裁剪后 Span/Token 是否完全未变（区分纯尾部追加与行内语法闭合改写）。 */
    public static boolean sameRevealedSlice(UiBlock a, UiBlock b, int cut) {
        if (a == b || cut <= 0) return true;
        String ta = textOf(a), tb = textOf(b);
        if (ta.length() < cut || tb.length() < cut || !ta.regionMatches(0, tb, 0, cut)) return false;
        if (a instanceof ParagraphBlock pa && b instanceof ParagraphBlock pb) {
            return Objects.equals(clipInlineSpans(pa.spans(), cut), clipInlineSpans(pb.spans(), cut));
        }
        if (a instanceof MsgProseBlock ma && b instanceof MsgProseBlock mb) {
            return Objects.equals(clipInlineSpans(ma.spans(), cut), clipInlineSpans(mb.spans(), cut));
        }
        if (a instanceof CodeBlock ca && b instanceof CodeBlock cb) {
            return Objects.equals(clipCodeTokens(ca.tokens(), cut), clipCodeTokens(cb.tokens(), cut));
        }
        return true;
    }

    public static List<UiBlock> safeCopyBlocks(List<UiBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) return List.of();
        for (int i = 0, n = blocks.size(); i < n; i++) {
            if (blocks.get(i) == null) {
                List<UiBlock> cleaned = new ArrayList<>(n - 1);
                for (UiBlock b : blocks) if (b != null) cleaned.add(b);
                return List.copyOf(cleaned);
            }
        }
        return List.copyOf(blocks);
    }
}
