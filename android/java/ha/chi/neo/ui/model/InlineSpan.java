package ha.chi.neo.ui.model;

/** 行内富文本跨度（UTF-16 字符下标，与 Java String / Android Spannable 1:1 对齐）。 */
public record InlineSpan(int start, int end, String kind, String arg) {
    public InlineSpan {
        start = Math.max(0, start);
        end = Math.max(start, end);
        kind = kind == null ? "" : kind;
        arg = arg == null ? "" : arg;
    }
}
