package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.model.PathTarget;

import java.io.File;

/**
 * 纯 JVM 链接目标分类器（从 NativeChatView 抽出，供 P1VisualFixesTest 与 NativeChatView 共用）。
 */
public final class LinkClassifier {
    public interface LinkRef {
        String target();
        String exactPath();
        int line();
    }

    enum Kind { EXTERNAL, LOCAL_IMAGE, LOCAL_FILE, UNSUPPORTED }

    record Result(Kind kind, String target, String exactPath, int line) implements LinkRef {
        Result(Kind kind, String target) { this(kind, target, "", 0); }
    }

    private LinkClassifier() {}

    static Result classify(String url) {
        if (url == null || url.isEmpty()) {
            return new Result(Kind.UNSUPPORTED, "");
        }
        if (startsWithIgnoreCase(url, "http://")
                || startsWithIgnoreCase(url, "https://")
                || startsWithIgnoreCase(url, "mailto:")) {
            return new Result(Kind.EXTERNAL, url);
        }
        PathTarget target;
        if (url.startsWith("/")) {
            target = new File(url).exists()
                ? PathTarget.ofExactPath(url, 0)
                : PathTarget.parseBareLocal(url);
        } else {
            target = PathTarget.parse(url, 0);
        }
        if (target == null || target.path().isEmpty()) {
            return new Result(Kind.UNSUPPORTED, url);
        }
        if (target.isImage()) {
            return new Result(Kind.LOCAL_IMAGE, target.path(), target.path(), target.line());
        }
        String out = target.line() > 0 ? target.path() + ":" + target.line() : target.path();
        return new Result(Kind.LOCAL_FILE, out, target.path(), target.line());
    }

    private static boolean startsWithIgnoreCase(String s, String prefix) {
        return s.length() >= prefix.length()
            && s.regionMatches(true, 0, prefix, 0, prefix.length());
    }
}
