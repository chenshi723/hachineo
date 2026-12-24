package ha.chi.neo.ui.widgets;

import ha.chi.neo.ui.model.CodeToken;

import java.util.ArrayList;
import java.util.List;

/**
 * 纯 JVM 可测超长代码块首屏行数截断器：
 * 默认首屏最多展示 120 个逻辑行，在第 120 个 '\n' 之前精确截断（不产生第 121 个空行）并同步裁剪越界 CodeToken。
 */
public final class CodeBlockSlicer {
    public static final int DEFAULT_COLLAPSE_LINES = 120;
    public static final int MAX_COLLAPSED_CHARS = 5_000;
    public static final int MAX_EXPANDED_CHARS = 48_000;
    public static final int MAX_SINGLE_LINE_CHARS = 1_200;

    public record SliceResult(
        String displayCode,
        List<CodeToken> displayTokens,
        int totalLines,
        int shownLines,
        boolean truncated
    ) {}

    public record DisplaySlice(
        String displayCode,
        List<CodeToken> displayTokens,
        int totalLines,
        int shownLines,
        boolean truncated,
        boolean collapsible
    ) {}

    private CodeBlockSlicer() {}

    /**
     * O(输出长度) 超长代码块与极端单行毒丸安全切片：
     * - 正常短代码块（<=120 行、<=5,000 字符、单行 <=1,200 字符）零拷贝原样返回；
     * - 超长块默认折叠到首屏预算（<=120 行且 <=5,000 字符），展开态封顶 48,000 字符；
     * - 极端单行压缩代码（如 30 万字符单行）严格截断至 1,200 字符防 StaticLayout ANR，复制仍取原文。
     */
    public static DisplaySlice sliceForDisplay(
        String code, List<CodeToken> tokens, int reportedLineCount, boolean expanded
    ) {
        String src = code == null ? "" : code;
        List<CodeToken> safeTokens = tokens == null ? List.of() : tokens;
        int len = src.length();
        if (len == 0) return new DisplaySlice("", List.of(), 1, 1, false, false);

        int lineCap = expanded ? Integer.MAX_VALUE : DEFAULT_COLLAPSE_LINES;
        int charCap = expanded ? MAX_EXPANDED_CHARS : MAX_COLLAPSED_CHARS;
        int scanLimit = Math.min(len, charCap);

        int lines = 1;
        int lineChars = 0;
        int lastNl = -1;
        int cutPos = -1;
        boolean singleLineClamped = false;

        for (int i = 0; i < scanLimit; i++) {
            char ch = src.charAt(i);
            if (ch == '\n') {
                if (lines >= lineCap) {
                    cutPos = i;
                    break;
                }
                lines++;
                lineChars = 0;
                lastNl = i;
            } else {
                lineChars++;
                if (lineChars > MAX_SINGLE_LINE_CHARS) {
                    cutPos = i;
                    singleLineClamped = true;
                    break;
                }
            }
        }
        boolean hitCharCap = (cutPos < 0 && len > charCap);
        if (hitCharCap) {
            cutPos = (lastNl > charCap / 2) ? lastNl : charCap;
        }

        if (cutPos < 0) {
            boolean collapsible = expanded && (len > MAX_COLLAPSED_CHARS || lines > DEFAULT_COLLAPSE_LINES);
            int total = Math.max(lines, reportedLineCount);
            return new DisplaySlice(src, safeTokens, total, lines, false, collapsible);
        }

        String prefix = src.substring(0, cutPos);
        String display = singleLineClamped
            ? (prefix + "\n… [" + len + " chars]")
            : prefix;
        List<CodeToken> clipped = clipTokens(safeTokens, cutPos);
        int shown = (hitCharCap && cutPos == lastNl) ? Math.max(1, lines - 1) : lines;
        int estTotal = reportedLineCount > shown
            ? reportedLineCount
            : (singleLineClamped ? shown : (int) Math.max(shown + 1, (long) shown * len / Math.max(1, cutPos)));
        boolean collapsible = !singleLineClamped && (len > MAX_COLLAPSED_CHARS || estTotal > DEFAULT_COLLAPSE_LINES);
        return new DisplaySlice(display, clipped, estTotal, shown, true, collapsible);
    }

    /** 供单测与轻量调用方使用的纯文本安全截断入口。 */
    public static String clampForDisplay(String code) {
        if (code == null || code.isEmpty()) return "";
        return sliceForDisplay(code, List.of(), 0, false).displayCode();
    }

    private static List<CodeToken> clipTokens(List<CodeToken> safeTokens, int cutLen) {
        if (safeTokens.isEmpty() || cutLen <= 0) return List.of();
        List<CodeToken> clipped = new ArrayList<>(Math.min(safeTokens.size(), 256));
        for (int i = 0, n = safeTokens.size(); i < n; i++) {
            CodeToken tok = safeTokens.get(i);
            if (tok == null) continue;
            int s = tok.start();
            if (s >= cutLen) continue;
            int e = tok.end();
            if (e <= s) continue;
            clipped.add(e <= cutLen ? tok : new CodeToken(s, cutLen, tok.cls()));
        }
        return clipped.isEmpty() ? List.of() : List.copyOf(clipped);
    }

    public static SliceResult sliceDisplayLines(String code, List<CodeToken> tokens, int maxLines) {
        String src = code == null ? "" : code;
        List<CodeToken> safeTokens = tokens == null ? List.of() : tokens;
        int len = src.length();
        int newlineCount = 0;
        int cutLen = -1;
        for (int i = 0; i < len; i++) {
            if (src.charAt(i) == '\n') {
                newlineCount++;
                if (maxLines > 0 && newlineCount == maxLines) {
                    cutLen = i;
                }
            }
        }
        int totalLines = newlineCount + 1;
        if (maxLines <= 0 || totalLines <= maxLines || cutLen < 0) {
            return new SliceResult(src, safeTokens, totalLines, totalLines, false);
        }

        String displayCode = src.substring(0, cutLen);
        List<CodeToken> displayTokens;
        if (safeTokens.isEmpty() || cutLen == 0) {
            displayTokens = List.of();
        } else {
            List<CodeToken> clipped = new ArrayList<>();
            for (CodeToken tok : safeTokens) {
                if (tok == null) continue;
                int s = tok.start();
                if (s >= cutLen) continue;
                int e = tok.end();
                if (e <= s) continue;
                if (e <= cutLen) {
                    clipped.add(tok);
                } else {
                    clipped.add(new CodeToken(s, cutLen, tok.cls()));
                }
            }
            displayTokens = List.copyOf(clipped);
        }
        return new SliceResult(displayCode, displayTokens, totalLines, maxLines, true);
    }
}
