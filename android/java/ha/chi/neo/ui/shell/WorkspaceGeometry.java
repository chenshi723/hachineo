package ha.chi.neo.ui.shell;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 像素级布局决策。横向坐标一律从逻辑 start 算；不把内容或触区放进铰链。 */
public final class WorkspaceGeometry {
    public record Span(int start, int end) {
        public int width() { return Math.max(0, end - start); }
        public int physicalStart(int total, boolean rtl) { return rtl ? total - end : start; }
    }

    public record Limits(int dockAt, int tripleAt, int divider, int minDrawer, int maxDrawer,
                         int minChat, int minFiles, int maxFiles) {}

    public record Plan(Span drawer, Span chat, Span files, boolean canDockDrawer,
                       boolean dragDrawer, boolean dragFiles, boolean filesOverlay,
                       Span terminal, boolean dragTerminal, boolean terminalOverlay, boolean filesOpen) {
        private Plan(Span drawer, Span chat, Span files, boolean canDockDrawer,
                     boolean dragDrawer, boolean dragFiles, boolean filesOverlay) {
            this(drawer, chat, files, canDockDrawer, dragDrawer, dragFiles, filesOverlay,
                EMPTY, false, false, files.width() > 0);
        }

        public boolean drawerDocked() { return drawer.width() > 0; }
        public boolean filesDocked() { return files.width() > 0 && !filesOverlay; }
        public boolean terminalDocked() { return terminal.width() > 0 && !terminalOverlay; }
        public boolean dragEnd() { return dragFiles || dragTerminal; }
        public Span end() { return terminalDocked() ? terminal : files; }
    }

    private static final Span EMPTY = new Span(0, 0);
    private WorkspaceGeometry() {}

    /** 将物理窗口内的折痕转到逻辑坐标；零宽折痕也保留一个非交互间隙。 */
    public static Span crease(int start, int end, int size, int minGap, boolean reverse) {
        if (end < start || end <= 0 || start >= size) return EMPTY;
        int extra = Math.max(0, Math.max(1, minGap) - (end - start));
        int left = Math.max(0, start - extra / 2);
        int right = Math.min(size, end + extra - extra / 2);
        return reverse ? new Span(size - right, size - left) : new Span(left, right);
    }

    public static List<Span> segments(int size, List<Span> creases) {
        if (creases.isEmpty()) return List.of(new Span(0, size));
        List<Span> sorted = new ArrayList<>(creases);
        sorted.sort(Comparator.comparingInt(Span::start));
        List<Span> result = new ArrayList<>();
        int pos = 0;
        for (Span gap : sorted) {
            if (gap.width() == 0 || gap.start() < 0 || gap.end() > size) continue;
            if (gap.start() > pos) result.add(new Span(pos, gap.start()));
            pos = Math.max(pos, gap.end());
        }
        if (pos < size) result.add(new Span(pos, size));
        return result;
    }

    public static Span tallestSegment(int height, List<Span> creases) {
        return widest(segments(height, creases));
    }

    /** null 表示自动：普通宽屏能容纳三栏或三折叠三扇足够宽时才默认露出文件栏。 */
    public static Plan plan(int width, List<Span> verticalFolds, Limits l, boolean wantDrawer,
                            Boolean wantFiles, int drawerWidth, int filesWidth, boolean preferFilesWidth) {
        return endPlan(width, segments(width, verticalFolds), l, wantDrawer, wantFiles,
            drawerWidth, filesWidth, preferFilesWidth, l.maxFiles());
    }

    /** The terminal temporarily owns the end pane. File navigation and width preferences stay intact. */
    public static Plan withTerminal(int width, List<Span> verticalFolds, Limits l, boolean wantDrawer,
                                    Boolean wantFiles, int drawerWidth, int filesWidth,
                                    boolean preferFilesWidth, int terminalWidth) {
        List<Span> parts = segments(width, verticalFolds);
        Plan behind = endPlan(width, parts, l, wantDrawer, wantFiles,
            drawerWidth, filesWidth, preferFilesWidth, l.maxFiles());
        Plan docked = endPlan(width, parts, l, wantDrawer, true, drawerWidth, terminalWidth, false, width);
        if (docked.filesDocked()) {
            return new Plan(docked.drawer(), docked.chat(), EMPTY, docked.canDockDrawer(), docked.dragDrawer(),
                false, false, docked.files(), docked.dragFiles(), false, behind.filesOpen());
        }
        return new Plan(behind.drawer(), behind.chat(), EMPTY, behind.canDockDrawer(), false, false, false,
            widest(parts), false, true, behind.filesOpen());
    }

    private static Plan endPlan(int width, List<Span> parts, Limits l, boolean wantDrawer, Boolean wantFiles,
                                int drawerWidth, int filesWidth, boolean preferFilesWidth, int maxEnd) {
        if (parts.size() != 1 || parts.get(0).width() != width) return folded(parts, l, wantDrawer, wantFiles);
        boolean three = width >= l.tripleAt() && width >= l.minDrawer() + l.minChat() + l.minFiles() + 2 * l.divider();
        boolean show = wantFiles == null ? three : wantFiles;
        boolean dockFiles = show && width >= l.dockAt() && width >= l.minChat() + l.minFiles() + l.divider();
        boolean canDockDrawer = width >= l.dockAt() && width >= l.minDrawer() + l.minChat() + l.divider()
            && (!dockFiles || three);
        boolean dockDrawer = canDockDrawer && wantDrawer;
        int free = width - (dockDrawer ? l.divider() : 0) - (dockFiles ? l.divider() : 0) - l.minChat();
        int leftFloor = dockDrawer ? l.minDrawer() : 0, rightFloor = dockFiles ? l.minFiles() : 0;
        int left = 0, right = 0;
        if (preferFilesWidth) {
            if (dockFiles) right = clamp(filesWidth, rightFloor, Math.min(maxEnd, free - leftFloor));
            if (dockDrawer) left = clamp(drawerWidth, leftFloor, Math.min(l.maxDrawer(), free - right));
        } else {
            if (dockDrawer) left = clamp(drawerWidth, leftFloor, Math.min(l.maxDrawer(), free - rightFloor));
            int available = free - left;
            int desired = filesWidth > 0 ? filesWidth : (available + l.minChat()) / 2;
            if (dockFiles) right = clamp(desired, rightFloor, Math.min(maxEnd, available));
        }
        Span chat = new Span(left + (dockDrawer ? l.divider() : 0), width - right - (dockFiles ? l.divider() : 0));
        return new Plan(dockDrawer ? new Span(0, left) : EMPTY, chat,
            dockFiles ? new Span(width - right, width) : show ? chat : EMPTY,
            canDockDrawer, dockDrawer, dockFiles, show && !dockFiles);
    }

    private static Plan folded(List<Span> parts, Limits l, boolean wantDrawer, Boolean wantFiles) {
        Span lead = EMPTY, chat = EMPTY, tail = EMPTY;
        // 三折叠的三个可用区域各给一栏；分隔处是物理铰链，不移动。
        for (int i = 1; i + 1 < parts.size(); i++) {
            Span a = widest(parts.subList(0, i)), b = parts.get(i), c = widest(parts.subList(i + 1, parts.size()));
            if (a.width() >= l.minDrawer() && b.width() >= l.minChat() && c.width() >= l.minFiles()) {
                lead = a; chat = b; tail = c;
                break;
            }
        }
        boolean triple = lead.width() > 0;
        boolean show = wantFiles == null ? triple : wantFiles;
        if (triple) return new Plan(wantDrawer ? lead : EMPTY, chat, show ? tail : EMPTY, true, false, false, false);

        // 双扇折叠优先留出完整的聊天区。开文件时侧栏让位，仍可从菜单临时打开。
        if (show) {
            for (int i = 1; i < parts.size(); i++) {
                Span a = widest(parts.subList(0, i)), b = parts.get(i);
                if (a.width() >= l.minChat() && b.width() >= l.minFiles()) {
                    return new Plan(EMPTY, a, b, false, false, false, false);
                }
            }
        }
        for (int i = 1; i < parts.size(); i++) {
            Span a = widest(parts.subList(0, i)), b = widest(parts.subList(i, parts.size()));
            if (a.width() >= l.minDrawer() && b.width() >= l.minChat()) {
                Span reading = wantDrawer ? b : widest(parts);
                return new Plan(wantDrawer ? a : EMPTY, reading, show ? reading : EMPTY, true, false, false, show);
            }
        }
        Span reading = widest(parts);
        return new Plan(EMPTY, reading, show ? reading : EMPTY, false, false, false, show);
    }

    private static Span widest(List<Span> spans) {
        Span best = EMPTY;
        for (Span span : spans) if (span.width() > best.width()) best = span;
        return best;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    /** 浮层抽屉跟手横滑阶段的面板水平位移（LTR 左出右入，RTL 自动镜像）。 */
    public static float swipeTranslationX(boolean opening, float progressPx, int drawerWidthPx, boolean rtl) {
        float w = Math.max(1f, drawerWidthPx);
        float p = Math.max(0f, Math.min(w, progressPx));
        float offset = opening ? (w - p) : p;
        return (rtl ? 1f : -1f) * offset;
    }

    /** 浮层抽屉跟手横滑阶段的遮罩透明度（展开 0→1，收回 1→0）。 */
    public static float swipeScrimAlpha(boolean opening, float progressPx, int drawerWidthPx) {
        float w = Math.max(1f, drawerWidthPx);
        float frac = Math.max(0f, Math.min(1f, progressPx / w));
        return opening ? frac : (1f - frac);
    }
}
