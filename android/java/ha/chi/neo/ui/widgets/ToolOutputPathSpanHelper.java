package ha.chi.neo.ui.widgets;

import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.UnderlineSpan;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 工具输出路径区间解析与轻量坐标命中分发（不引 ClickableSpan / LinkMovementMethod，不抢占 RecyclerView 纵向滚动）。
 */
public final class ToolOutputPathSpanHelper {
    public record Range(int start, int end, String target) {}

    private static final int MAX_SCAN_CHARS = 16_000;
    private static final int MAX_RANGES = 200;
    private static final String[] ROOTS = { "/storage/", "/sdcard/", "/data/", "/mnt/" };

    private ToolOutputPathSpanHelper() {}

    public static List<Range> findRanges(String text) {
        return findRanges(text, 0, text == null ? 0 : text.length());
    }

    public static List<Range> findRanges(String text, int from, int to) {
        if (text == null || text.isEmpty() || to <= from) return List.of();
        int startBound = Math.max(0, from);
        int endBound = Math.min(text.length(), Math.min(to, startBound + MAX_SCAN_CHARS));
        List<Range> out = new ArrayList<>();
        int i = startBound;
        while (i < endBound && out.size() < MAX_RANGES) {
            if (isFileUrlAt(text, i, endBound) && isBoundaryBefore(text, i, startBound)) {
                int j = scanPathTokenEnd(text, i, endBound);
                int cleanEnd = trimTrailingPunct(text, i, j, true);
                if (cleanEnd > i + 8) {
                    String target = text.substring(i, cleanEnd);
                    out.add(new Range(i - startBound, cleanEnd - startBound, target));
                    i = cleanEnd;
                    continue;
                }
            }
            String root = matchRootAt(text, i, endBound);
            if (root != null && isBoundaryBefore(text, i, startBound)) {
                int j = scanPathTokenEnd(text, i, endBound);
                int cleanEnd = trimTrailingPunct(text, i, j, false);
                if (cleanEnd > i + root.length()) {
                    String target = text.substring(i, cleanEnd);
                    out.add(new Range(i - startBound, cleanEnd - startBound, target));
                    i = cleanEnd;
                    continue;
                }
            }
            i++;
        }
        return out;
    }

    public static void applySpans(SpannableStringBuilder sb, int lineStart, int lineEnd, String raw, int linkColor) {
        if (sb == null || raw == null || lineEnd <= lineStart) return;
        List<Range> ranges = findRanges(raw, lineStart, lineEnd);
        for (int i = 0; i < ranges.size(); i++) {
            Range r = ranges.get(i);
            int s = lineStart + r.start();
            int e = lineStart + r.end();
            if (e > s && e <= sb.length()) {
                sb.setSpan(new ForegroundColorSpan(linkColor), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new UnderlineSpan(), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
    }

    public static String extractStartLineSuffix(String raw, int colonIdx) {
        if (raw == null || colonIdx < 0 || colonIdx + 1 >= raw.length()) return "";
        String tail = raw.substring(colonIdx + 1);
        int dash = tail.indexOf('-');
        String line = dash > 0 ? tail.substring(0, dash) : tail;
        return line.isEmpty() ? "" : (":" + line);
    }

    public static void clear(TextView tv) {
        if (tv != null) tv.setOnTouchListener(null);
    }

    public static void attach(TextView tv, String raw, Consumer<String> onLinkClick) {
        if (tv == null) return;
        if (onLinkClick == null || raw == null || raw.isEmpty()) {
            tv.setOnTouchListener(null);
            return;
        }
        List<Range> ranges = findRanges(raw);
        if (ranges.isEmpty()) {
            tv.setOnTouchListener(null);
            return;
        }
        final int touchSlop = ViewConfiguration.get(tv.getContext()).getScaledTouchSlop();
        final long longPressMs = ViewConfiguration.getLongPressTimeout();
        tv.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            private long downAt;
            private boolean tracking;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int act = event.getActionMasked();
                if (act == MotionEvent.ACTION_DOWN) {
                    downX = event.getX();
                    downY = event.getY();
                    downAt = event.getEventTime();
                    tracking = hitTest(tv, ranges, downX, downY) != null;
                    return tracking;
                }
                if (act == MotionEvent.ACTION_MOVE) {
                    if (tracking && Math.hypot(event.getX() - downX, event.getY() - downY) > touchSlop) {
                        tracking = false;
                    }
                    return false;
                }
                if (act == MotionEvent.ACTION_UP) {
                    if (!tracking) return false;
                    tracking = false;
                    if (event.getEventTime() - downAt < longPressMs) {
                        String target = hitTest(tv, ranges, event.getX(), event.getY());
                        if (target != null) {
                            onLinkClick.accept(target);
                        }
                    }
                    return true;
                }
                if (act == MotionEvent.ACTION_CANCEL) {
                    tracking = false;
                }
                return false;
            }
        });
    }

    private static String hitTest(TextView tv, List<Range> ranges, float x, float y) {
        Layout layout = tv.getLayout();
        CharSequence txt = tv.getText();
        if (layout == null || txt == null || txt.length() == 0) return null;
        float lx = x - tv.getTotalPaddingLeft() + tv.getScrollX();
        float ly = y - tv.getTotalPaddingTop() + tv.getScrollY();
        if (ly < 0f || ly > layout.getHeight()) return null;
        int line = layout.getLineForVertical(Math.round(ly));
        if (ly < layout.getLineTop(line) || ly > layout.getLineBottom(line)) return null;
        if (lx < layout.getLineLeft(line) || lx > layout.getLineRight(line)) return null;
        int off = layout.getOffsetForHorizontal(line, lx);
        if (off < 0) return null;
        for (int i = 0; i < ranges.size(); i++) {
            Range r = ranges.get(i);
            if (off >= r.start() && off < r.end()) return r.target();
        }
        return null;
    }

    private static boolean isFileUrlAt(String s, int i, int end) {
        return i + 8 <= end && s.regionMatches(true, i, "file:///", 0, 8)
            || (i + 18 <= end && s.regionMatches(true, i, "file://localhost/", 0, 17));
    }

    private static String matchRootAt(String s, int i, int end) {
        for (String r : ROOTS) {
            if (i + r.length() <= end && s.regionMatches(i, r, 0, r.length())) return r;
        }
        return null;
    }

    private static boolean isBoundaryBefore(String s, int i, int startBound) {
        if (i <= startBound) return true;
        char p = s.charAt(i - 1);
        return Character.isWhitespace(p)
            || "(\uff08\u3010\u300c\u300a:\uff1a,\uff0c\u3001;'\"`\u201c\u2018[{*=".indexOf(p) >= 0;
    }

    private static int scanPathTokenEnd(String s, int start, int end) {
        int j = start;
        while (j < end) {
            char c = s.charAt(j);
            if (Character.isWhitespace(c) || c == '\0'
                || "<>\"'`)\uff09]}\u3011\u300d\u300b\u201d\u2019\uff0c\u3002\uff1b\u3001\uff01\uff1f".indexOf(c) >= 0) {
                break;
            }
            j++;
        }
        return j;
    }

    private static int trimTrailingPunct(String s, int start, int end, boolean fileUrl) {
        int e = end;
        while (e > start) {
            char c = s.charAt(e - 1);
            if (c == '.' || c == ',' || c == ';' || c == ':' || c == '!' || c == '?' || (fileUrl && c == '*')) {
                e--;
            } else {
                break;
            }
        }
        return e;
    }
}
