package ha.chi.neo.ui.model;

/** Pages of raw tool/thinking entries, before any presentation folding. A null pin follows the tail. */
public final class ToolPageWindow {
    public static final int PAGE_SIZE = 12;
    public record Range(int start, int end) {}

    private ToolPageWindow() {}

    /** Intersect a manual page with the surviving entries; never fill a short page on append. */
    public static Range resolve(int size, Range pinned) {
        int n = Math.max(0, size);
        if (pinned != null) {
            int start = Math.max(0, pinned.start());
            int end = Math.min(n, pinned.end());
            if (start < end) return new Range(start, start + Math.min(PAGE_SIZE, end - start));
        }
        // Empty/invalid pin, or its entire page disappeared on shrink.
        return new Range(Math.max(0, n - PAGE_SIZE), n);
    }

    /** A click on the still-visible tail may race a queued append. It belongs to its displayed
     * range, not the next tail. Once a manual page is selected, only that page may issue a click. */
    public static boolean canTurn(int size, Range pin, ToolPageBlock button, long viewGen, boolean manualCommitPending) {
        if (manualCommitPending || button == null || button.viewGen() != viewGen || button.start() < 0 || button.end() > size
            || button.start() >= button.end() || button.end() - button.start() > PAGE_SIZE) return false;
        if (button.older() ? button.start() == 0 : button.end() == size) return false;
        if (pin == null) return button.older() && button.start() == Math.max(0, button.end() - PAGE_SIZE);
        return resolve(size, pin).equals(new Range(button.start(), button.end()));
    }

    /** Move from the displayed snapshot, not from a freshly computed tail when a stream appends. */
    public static Range move(int size, Range current, boolean older) {
        int n = Math.max(0, size);
        Range page = resolve(n, current);
        if (older && page.start() > 0) {
            return new Range(Math.max(0, page.start() - PAGE_SIZE), page.start());
        }
        if (!older && page.end() < n) {
            int start = page.end();
            page = new Range(start, start + Math.min(PAGE_SIZE, n - start));
        }
        // Resume following only if that draws the exact adjacent page. A short final page after
        // an append must not be backfilled with entries from the page we just left.
        return page.end() == n && page.start() == Math.max(0, n - PAGE_SIZE) ? null : page;
    }
}
