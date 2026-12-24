package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Small lexer for the native file pane; colors common syntax without loading JS or invoking a parser. */
final class PreviewCodeTokens {
    private static final int MAX_TOKENS = 1600;
    private static final Set<String> C_STYLE = Set.of("c", "h", "cc", "cpp", "hpp", "cxx", "java", "kt", "kts",
        "js", "mjs", "cjs", "ts", "jsx", "tsx", "rs", "go", "cs", "swift", "dart", "zig", "php", "gradle", "css");
    private static final Set<String> HASH_STYLE = Set.of("sh", "bash", "zsh", "fish", "py", "rb", "yml", "yaml", "toml", "ini",
        "r", "ps1", "pl", "gd", "conf", "properties");
    private static final Set<String> FAMILIES_WITH_DASH_COMMENTS = Set.of("sql", "lua");
    private static final Set<String> DATA_STYLE = Set.of("json", "jsonl", "yaml", "yml", "toml");
    private static final Set<String> MARKUP_STYLE = Set.of("xml", "html", "htm", "svg", "vue", "svelte");
    private static final Set<String> KEYWORDS = Set.of("abstract", "as", "break", "case", "catch", "class", "const", "continue", "def",
        "default", "do", "else", "elif", "enum", "except", "extends", "export", "finally", "fn", "for", "from", "fun", "func",
        "function", "if", "implements", "import", "in", "interface", "lambda", "let", "match", "new", "package", "private",
        "protected", "public", "return", "static", "struct", "super", "switch", "this", "throw", "trait", "try", "type",
        "use", "val", "var", "void", "when", "while", "with", "yield", "async", "await", "select", "where", "insert", "update");
    private static final Set<String> LITERALS = Set.of("true", "false", "null", "undefined", "nil", "None", "True", "False");

    private PreviewCodeTokens() {}

    static List<CodeToken> scan(String lang, String text) {
        boolean cStyle = C_STYLE.contains(lang), hash = HASH_STYLE.contains(lang),
            dash = FAMILIES_WITH_DASH_COMMENTS.contains(lang), data = DATA_STYLE.contains(lang), markup = MARKUP_STYLE.contains(lang);
        if (!cStyle && !hash && !dash && !data && !markup) return List.of();
        List<CodeToken> out = new ArrayList<>();
        for (int pos = 0, size = text.length(); pos < size && out.size() < MAX_TOKENS;) {
            int start = pos++;
            char c = text.charAt(start);
            String cls = "";
            if ((hash && c == '#') || (cStyle && text.startsWith("//", start)) || (dash && text.startsWith("--", start))) {
                pos = lineEnd(text, pos);
                cls = "comment";
            } else if (cStyle && text.startsWith("/*", start)) {
                pos = endAfter(text, start + 2, "*/");
                cls = "comment";
            } else if (markup && text.startsWith("<!--", start)) {
                pos = endAfter(text, start + 4, "-->");
                cls = "comment";
            } else if (markup && c == '<') {
                if (pos < size && text.charAt(pos) == '/') pos++;
                while (pos < size && (word(text.charAt(pos)) || text.charAt(pos) == '-' || text.charAt(pos) == ':')) pos++;
                cls = "meta";
            } else if (c == '\'' || c == '"' || (cStyle && c == '`')) {
                pos = stringEnd(text, pos, c);
                cls = "string";
            } else if (c >= '0' && c <= '9') {
                while (pos < size && (word(text.charAt(pos)) || text.charAt(pos) == '.')) pos++;
                cls = "number";
            } else if (word(c)) {
                while (pos < size && word(text.charAt(pos))) pos++;
                if (pos - start <= 14 && !markup) {
                    String token = text.substring(start, pos);
                    if (LITERALS.contains(token)) cls = "literal";
                    else if (!data && KEYWORDS.contains(token)) cls = "keyword";
                }
            }
            if (!cls.isEmpty()) out.add(new CodeToken(start, pos, cls));
        }
        return out;
    }

    private static boolean word(char c) { return c == '_' || Character.isLetterOrDigit(c); }
    private static int lineEnd(String text, int start) {
        int pos = text.indexOf('\n', start);
        return pos < 0 ? text.length() : pos;
    }
    private static int endAfter(String text, int start, String suffix) {
        int pos = text.indexOf(suffix, start);
        return pos < 0 ? text.length() : pos + suffix.length();
    }
    private static int stringEnd(String text, int pos, char quote) {
        while (pos < text.length()) {
            char c = text.charAt(pos++);
            if (c == quote || (c == '\n' && quote != '`')) break;
            if (c == '\\' && pos < text.length()) pos++;
        }
        return pos;
    }
}
