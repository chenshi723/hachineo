package ha.chi.neo.ui.model;

/** 代码语法高亮 token（UTF-16 字符下标 + 规范化色类）。 */
public record CodeToken(int start, int end, String cls) {
    public CodeToken {
        start = Math.max(0, start);
        end = Math.max(start, end);
        cls = cls == null ? "" : cls;
    }
}
