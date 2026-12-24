package ha.chi.neo.ui.chat.core;

import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolPageBlock;
import ha.chi.neo.ui.model.ToolPageWindow;
import ha.chi.neo.ui.model.ToolPageWindow.Range;
import ha.chi.neo.ui.model.ToolResultPatch;
import ha.chi.neo.ui.model.ToolStepRowBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.widgets.ToolStepBatchHelper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Exercise the adapter's real projection and cache on the JVM (no RecyclerView or device). */
public final class ToolPageAdversarialTest {
    private static final int LIMIT = 12; // Product contract, deliberately independent of the implementation.
    private enum Shape { MIXED, READS, ANONYMOUS }

    private static void check(boolean ok, String context) {
        if (!ok) throw new AssertionError(context);
    }

    private static void eq(Object expected, Object actual, String context) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(context + ": expected " + expected + ", got " + actual);
        }
    }

    private static ToolEntry entry(int i, Shape shape) {
        String kind = "tool", name = "read_file", status = "done";
        if (shape == Shape.MIXED) {
            if (i % 193 == 0) name = "invoke_subagent";
            else if (i % 67 == 1) status = "error";
            else if (i % 13 == 4) status = "running";
            else if (i % 13 == 5) { kind = "thinking"; name = ""; }
            else if (i % 13 == 6) name = "run_command";
            else if (i % 13 >= 8) name = "edit_file";
        } else if (shape == Shape.ANONYMOUS && i % 6 >= 3) {
            name = "ask_question"; // test both anonymous folded runs and anonymous single rows
        }
        return new ToolEntry(shape == Shape.ANONYMOUS ? "" : "id-" + i, kind, name,
            "file-" + i + ".txt", "", "error".equals(status) ? "failed at " + i : "", status);
    }

    private static ToolGroupBlock group(int size, Shape shape) {
        List<ToolEntry> items = new ArrayList<>();
        for (int i = 0; i < size; i++) items.add(entry(i, shape));
        return new ToolGroupBlock("g", "m", "assistant", "", "", ToolGroupBlock.computeGroupStatus(items), true, items);
    }

    private static PermCardBlock perm(String id) {
        return new PermCardBlock("perm:" + id, "m", "assistant", id, "edit_file", "", "", "", false);
    }

    private record Page(List<ToolStepRowBlock> rows, List<ToolEntry> items, ToolPageBlock older, ToolPageBlock newer) {}

    private static final class Timeline {
        final PermCardBlock before = perm("before"), after = perm("after");
        ToolGroupBlock group;
        Range pin;
        Map<String, ChatAdapterDiffHelper.CachedGroupRows> cache = Map.of();

        Timeline(ToolGroupBlock group) { this.group = group; }
        int size() { return group.items().size(); }

        void click(ToolPageBlock button) {
            check(button != null, "attempted to navigate using an absent button");
            // Use the rendered button's range, not a freshly resolved tail (they can differ on append).
            check(ToolPageWindow.canTurn(size(), pin, button, 0L, false), "visible button rejected");
            pin = ToolPageWindow.move(size(), new Range(button.start(), button.end()), button.older());
        }

        Page render(int start, int end) {
            String at = "size=" + size() + " page=[" + start + "," + end + ") ";
            eq(new Range(start, end), ToolPageWindow.resolve(size(), pin), at + "resolved window");
            Map<String, ChatAdapterDiffHelper.CachedGroupRows> next = new HashMap<>();
            List<UiBlock> blocks = ChatAdapterDiffHelper.expandVirtualizedToolGroups(
                List.of(before, group, after), null, cache, next, pin == null ? Map.of() : Map.of(group.blockId(), pin));
            cache = next; // Carry the real projection's cache to the next render, just like the adapter.
            check(blocks.size() >= 3 && blocks.get(0) == before && blocks.get(blocks.size() - 1) == after,
                at + "independent permission cards lost or moved");
            check(blocks.get(1) instanceof ToolGroupBlock head && head.blockId().equals(group.blockId())
                && head.items().equals(group.items()), at + "group head missing or source truncated");

            Set<String> blockIds = new HashSet<>();
            for (UiBlock b : blocks) check(!b.blockId().isEmpty() && blockIds.add(b.blockId()), at + "invalid ID " + b.blockId());
            List<ToolStepRowBlock> rows = new ArrayList<>();
            List<ToolEntry> items = new ArrayList<>();
            ToolPageBlock older = null, newer = null;
            for (int i = 2; i < blocks.size() - 1; i++) {
                UiBlock b = blocks.get(i);
                if (b instanceof ToolPageBlock btn) {
                    eq(group.blockId(), btn.groupBlockId(), at + "button group");
                    eq(group.msgId(), btn.msgId(), at + "button message");
                    eq(group.role(), btn.role(), at + "button role");
                    eq(new Range(start, end), new Range(btn.start(), btn.end()), at + "button snapshot");
                    eq(btn.older() ? start : size() - end, btn.remaining(), at + "remaining raw entries");
                    eq(btn.older() ? ("更早的 " + start + " 步") : ("下一步 · " + (size() - end) + " 个步骤"),
                        btn.fallbackPlainText(), at + "web parity page button text");
                    if (btn.older()) { check(i == 2 && older == null, at + "older button position/count"); older = btn; }
                    else { check(i == blocks.size() - 2 && newer == null, at + "newer button position/count"); newer = btn; }
                } else if (b instanceof ToolStepRowBlock row) {
                    eq(group.blockId(), row.groupBlockId(), at + "row group");
                    eq(start + items.size(), row.startIndex(), at + "absolute raw start index");
                    check(!row.entries().isEmpty() && row.entries().size() <= LIMIT, at + "oversize or empty folded row");
                    if (row.entries().stream().anyMatch(ToolEntry::isError)) {
                        check(!row.isBatch() && row.entries().size() == 1, at + "failed tool buried in successful batch");
                    }
                    items.addAll(row.entries());
                    rows.add(row);
                } else throw new AssertionError(at + "unexpected block " + b.blockId());
            }
            eq(start > 0, older != null, at + "older available");
            eq(end < size(), newer != null, at + "newer available");
            if (!rows.isEmpty()) {
                eq(older == null, rows.get(0).first(), at + "first step must join guide line when older button precedes it");
                ToolStepRowBlock lastRow = rows.get(rows.size() - 1);
                check(lastRow.last(), at + "tail step must retain last flag");
                eq(newer != null, lastRow.hasTrailingPage(), at + "last step must join guide line when newer button follows it");
            }
            if (size() <= 1) { // empty and single-tool groups are not virtualized; the retained head owns the item.
                check(rows.isEmpty(), at + "single step duplicated on a virtual row");
                items.addAll(group.items());
            }
            check(items.size() <= LIMIT, at + "raw entries exceed the native page limit");
            eq(group.items().subList(start, end), items, at + "visible raw entries (including IDs and failures)");
            if (size() > 1) {
                var cached = cache.get(group.blockId());
                check(cached != null && cached.source() == group, at + "missing source in active cache");
                eq(new Range(start, end), cached.range(), at + "cache hit for the wrong range");
                eq(blocks.subList(2, blocks.size() - 1), cached.rows(), at + "cache retained hidden rows or omitted controls");
                check(rows.stream().filter(r -> !r.trailingAgentToolIds().isEmpty()).count() <= 1,
                    at + "more than one row owns the agent strip");
            }
            return new Page(rows, items, older, newer);
        }
    }

    private static final class Coverage {
        final Set<String> ids = new HashSet<>(), agentIds = new HashSet<>();

        void visit(Page p) {
            for (ToolEntry e : p.items()) check(ids.add(e.id()), "overlapping pages: " + e.id());
            for (ToolStepRowBlock r : p.rows()) {
                for (String id : r.trailingAgentToolIds()) check(agentIds.add(id), "duplicate agent lookup: " + id);
            }
        }

        void finish(ToolGroupBlock group) {
            eq(group.items().size(), ids.size(), "traversal missed raw IDs");
            for (ToolEntry e : group.items()) {
                check(ids.contains(e.id()), "unreachable " + e.status() + " step " + e.id());
                if (group.items().size() > 1 && e.name().equals("invoke_subagent")) {
                    check(agentIds.contains(e.id()), "agent not reachable from any page: " + e.id());
                }
            }
        }
    }

    private static void roundTrip(int size, Shape shape) {
        Timeline t = new Timeline(group(size, shape));
        int end = size, start = Math.max(0, end - LIMIT);
        Page p = t.render(start, end);
        if (size > 1) {
            Page again = t.render(start, end);
            eq(p.rows().size(), again.rows().size(), "unchanged page row count");
            for (int i = 0; i < p.rows().size(); i++) {
                check(p.rows().get(i) == again.rows().get(i), "same source and range rebuilt row " + i);
            }
        }
        Coverage back = new Coverage(), forward = new Coverage();
        while (true) {
            back.visit(p);
            if (start == 0) break;
            t.click(p.older());
            end = start;
            start = Math.max(0, end - LIMIT);
            p = t.render(start, end);
            if (shape == Shape.READS && end - start >= 3) {
                check(p.rows().stream().anyMatch(ToolStepRowBlock::isBatch), "continuous reads no longer fold within page");
            }
        }
        back.finish(t.group);
        while (true) {
            forward.visit(p);
            if (end == size) break;
            t.click(p.newer());
            start = end;
            end = Math.min(start + LIMIT, size);
            p = t.render(start, end);
        }
        forward.finish(t.group);
    }

    private static ToolGroupBlock append(ToolGroupBlock group, int total) {
        List<Map<String, Object>> patches = new ArrayList<>();
        for (int i = group.items().size(); i < total; i++) {
            ToolEntry e = entry(i, Shape.MIXED);
            patches.add(Map.of("id", e.id(), "kind", e.kind(), "name", e.name(), "summary", e.summary(),
                "outputPreview", e.outputPreview(), "status", e.status()));
        }
        return group.applyEntryPatchesFromMaps(patches);
    }

    private static void streaming() {
        Timeline t = new Timeline(group(2 * LIMIT + 1, Shape.MIXED));
        Page staleTail = t.render(LIMIT + 1, 2 * LIMIT + 1);
        t.group = append(t.group, 99);
        t.render(99 - LIMIT, 99); // no user pin: the tail follows the append
        t.click(staleTail.older()); // a click delivered after the append must still move from the range the button showed
        Page previous = t.render(1, 1 + LIMIT);
        t.click(previous.older());
        Page shortFirst = t.render(0, 1);
        for (int size : new int[]{100, 139, 177}) {
            t.group = append(t.group, size);
            Page pinned = t.render(0, 1);
            eq(shortFirst.items(), pinned.items(), "append changed a manually pinned short page");
            eq(shortFirst.rows().get(0).stepKey(), pinned.rows().get(0).stepKey(), "append changed pinned step key");
        }
        t.click(shortFirst.newer());
        Page p = t.render(1, 1 + LIMIT);
        for (int start = 1 + LIMIT; start < t.size(); start += LIMIT) {
            t.click(p.newer());
            p = t.render(start, Math.min(start + LIMIT, t.size()));
        }
    }

    private static void firstOverflowWhileStreaming() {
        Timeline t = new Timeline(group(11, Shape.MIXED));
        t.render(0, 11);
        t.group = append(t.group, 12);
        t.render(0, 12); // still no pagination controls
        t.group = append(t.group, 13);
        Page latest = t.render(1, 13); // steps 2–13
        t.click(latest.older());
        Page first = t.render(0, 1); // only step 1, not 12 overlapping steps
        t.group = append(t.group, 14);
        t.render(0, 1); // stay on step 1 even as step 14 arrives
        t.click(first.newer());
        Page middle = t.render(1, 13);
        t.click(middle.newer());
        t.render(13, 14);
    }

    private static void independentGroups() {
        ToolGroupBlock left = group(2 * LIMIT + 1, Shape.MIXED);
        ToolGroupBlock right = new ToolGroupBlock("g2", "m2", "assistant", "", "", "done", true, group(2 * LIMIT - 1, Shape.READS).items());
        PermCardBlock between = perm("between");
        List<UiBlock> both = List.of(left, between, right);
        Map<String, ChatAdapterDiffHelper.CachedGroupRows> initial = new HashMap<>(), changed = new HashMap<>();
        ChatAdapterDiffHelper.expandVirtualizedToolGroups(both, null, Map.of(), initial, Map.of());
        Map<String, Range> pinLeft = Map.of(left.blockId(), new Range(1, 1 + LIMIT));
        List<UiBlock> rows = ChatAdapterDiffHelper.expandVirtualizedToolGroups(both, null, initial, changed, pinLeft);
        eq(new Range(1, 1 + LIMIT), changed.get(left.blockId()).range(), "left group failed to change page");
        eq(new Range(LIMIT - 1, 2 * LIMIT - 1), changed.get(right.blockId()).range(), "left group pin changed the right group");
        var rightRows = initial.get(right.blockId()).rows();
        check(changed.get(right.blockId()).rows() == rightRows, "turning one group dropped the other cached page");
        int afterLeft = rows.indexOf(between);
        check(afterLeft >= 0 && rows.get(afterLeft) == between && rows.get(afterLeft + 1) == right,
            "paging lost the independent permission card between two groups");
        Map<String, ChatAdapterDiffHelper.CachedGroupRows> collapsed = new HashMap<>();
        List<UiBlock> hidden = ChatAdapterDiffHelper.expandVirtualizedToolGroups(
            List.of(left.withExpanded(false), between, right), null, changed, collapsed, pinLeft);
        check(!collapsed.containsKey(left.blockId()) && hidden.get(1) == between, "collapsed group kept stale controls or cache");
    }

    private static void mostlyThinking() {
        List<ToolEntry> entries = new ArrayList<>();
        for (int i = 0; i < 761; i++) entries.add(i == 5 ? entry(i, Shape.READS)
            : new ToolEntry("think-" + i, "thinking", "", "thought " + i, "", "", "done"));
        Timeline t = new Timeline(new ToolGroupBlock("g", "m", "assistant", "", "", "done", true, entries));
        Page p = t.render(t.size() - LIMIT, t.size());
        Coverage seen = new Coverage();
        seen.visit(p);
        for (int end = t.size() - LIMIT; end > 0; end -= LIMIT) {
            t.click(p.older());
            p = t.render(Math.max(0, end - LIMIT), end);
            seen.visit(p);
        }
        seen.finish(t.group); // one real tool must not cause hundreds of thinking entries to render inline
    }

    private static void lateFailure() {
        Timeline t = new Timeline(group(2 * LIMIT + 1, Shape.READS));
        t.click(t.render(LIMIT + 1, 2 * LIMIT + 1).older());
        Page old = t.render(1, 1 + LIMIT);
        t.group = t.group.applyToolResults(Map.of("id-7", new ToolResultPatch("id-7", false, false, "late failure")));
        Page patched = t.render(1, 1 + LIMIT); // same range and group ID but a new source with an error inside a former batch
        ToolEntry failed = patched.items().get(6);
        check(failed.isError() && failed.outputPreview().contains("late failure"), "cached batch masked a late failure");
        check(old.items().get(6).isDone(), "earlier projected page mutated by failure patch");
        t.click(patched.older());
        Page first = t.render(0, 1);
        t.click(first.newer());
        eq(failed, t.render(1, 1 + LIMIT).items().get(6), "failed tool lost after leaving and returning to page");
    }

    private record RowId(String stepKey, String blockId) {}
    private record LogicalRow(int start, boolean batch) {}

    private static void remember(Page p, Map<LogicalRow, RowId> known, Map<String, LogicalRow> byKey,
                                 Map<String, LogicalRow> byBlockId) {
        for (ToolStepRowBlock r : p.rows()) {
            LogicalRow logical = new LogicalRow(r.startIndex(), r.isBatch());
            RowId id = new RowId(r.stepKey(), r.blockId());
            check(!id.stepKey().isEmpty(), "anonymous row has no expansion key at " + logical);
            RowId prev = known.putIfAbsent(logical, id);
            if (prev != null) eq(prev, id, "anonymous key changed across renders: " + logical);
            for (LogicalRow old : new LogicalRow[]{byKey.putIfAbsent(id.stepKey(), logical), byBlockId.putIfAbsent(id.blockId(), logical)}) {
                if (old != null) eq(old, logical, "anonymous key aliased two different rows");
            }
        }
    }

    private static void anonymousChildCrossesFoldBoundary() {
        // Raw #80 successively belongs to a 3-read batch, a differently keyed 2-read batch,
        // then a single unbatched row. In all three places it must open the very same step.
        Timeline t = new Timeline(group(78 + LIMIT, Shape.ANONYMOUS));
        String remembered = null;
        for (int start : new int[]{78, 79, 80}) {
            t.group = group(start + LIMIT, Shape.ANONYMOUS);
            ToolStepRowBlock row = t.render(start, start + LIMIT).rows().get(0);
            int index = 80 - row.startIndex();
            ToolEntry child = row.entries().get(index);
            eq("file-80.txt", child.summary(), "expected test child at clipped batch edge");
            eq(start < 80, row.isBatch(), "fixture must cross the batch/single boundary");
            String key = row.isBatch() ? ToolStepBatchHelper.childStepKey(row.groupBlockId(), row.startIndex() + index, child)
                : row.stepKey();
            check(!key.isEmpty(), "empty anonymous child key");
            check(ChatExpandAnchorHelper.matchesToolStepOnRow(row, key), "anonymous child not locatable after refold");
            if (remembered != null) eq(remembered, key, "anonymous child expansion state lost on refold");
            remembered = key;
        }
        ToolEntry anon = entry(80, Shape.ANONYMOUS);
        check(!remembered.equals(ToolStepBatchHelper.childStepKey("otherGroup", 80, anon)), "anonymous key leaked across groups");
        check(!remembered.equals(ToolStepBatchHelper.childStepKey(t.group.blockId(), 81, anon)), "neighboring anonymous keys alias");
    }

    private static void anonymousKeys() {
        Timeline t = new Timeline(group(121, Shape.ANONYMOUS));
        Map<LogicalRow, RowId> known = new HashMap<>();
        Map<String, LogicalRow> byKey = new HashMap<>(), byBlockId = new HashMap<>();
        Page tail = t.render(121 - LIMIT, 121);
        remember(tail, known, byKey, byBlockId);
        t.group = group(122, Shape.ANONYMOUS); // the same row is now at a different page-relative offset
        Page p = t.render(122 - LIMIT, 122);
        remember(p, known, byKey, byBlockId);
        for (int end = 122 - LIMIT; end > 0; end -= LIMIT) {
            t.click(p.older());
            p = t.render(Math.max(0, end - LIMIT), end);
            remember(p, known, byKey, byBlockId);
        }
        for (int start = 122 % LIMIT; start < 122; start += LIMIT) {
            t.click(p.newer());
            p = t.render(start, start + LIMIT);
            remember(p, known, byKey, byBlockId);
        }
        check(known.keySet().stream().anyMatch(LogicalRow::batch), "anonymous read fixture did not exercise a batch");
        check(known.keySet().stream().anyMatch(k -> !k.batch()), "anonymous fixture did not exercise a single row");
    }

    private static void rejectStaleAndDoubleClicks() {
        Timeline t = new Timeline(group(120, Shape.MIXED));
        ToolPageBlock oldTail = t.render(120 - LIMIT, 120).older();
        check(ToolPageWindow.canTurn(121, null, oldTail, 0L, false), "queued append swallowed visible previous button");
        check(!ToolPageWindow.canTurn(120, null, oldTail, 1L, false), "equal group from old session acted on new session");
        t.click(oldTail);
        Page middle = t.render(120 - 2 * LIMIT, 120 - LIMIT);
        check(!ToolPageWindow.canTurn(120, t.pin, oldTail, 0L, false), "stale repeated click skipped a page");
        t.click(middle.newer());
        check(t.pin == null, "fixture did not restore follow mode");
        check(!ToolPageWindow.canTurn(120, null, middle.older(), 0L, true), "rapid opposite click accepted before new UI commit");
        check(!ToolPageWindow.canTurn(120, null, middle.newer(), 0L, false), "old next button accepted in tail mode");
        check(!ToolPageWindow.canTurn(99, null, oldTail, 0L, false), "truncated group accepted out-of-bounds snapshot");
    }

    public static void main(String[] args) {
        firstOverflowWhileStreaming();
        rejectStaleAndDoubleClicks();
        int[] lengths = {0, 1, 11, 12, 13, 23, 24, 25, 39, 40, 41, 79, 80, 81, 760, 1000, 1037};
        for (int n : lengths) {
            roundTrip(n, Shape.MIXED);
            roundTrip(n, Shape.READS);
            if (n > LIMIT) eq(new Range(Math.max(0, n - 2 * LIMIT), n - LIMIT),
                ToolPageWindow.resolve(n, ToolPageWindow.move(n, null, true)), "older from null (follow-tail) size=" + n);
        }
        independentGroups();
        mostlyThinking();
        streaming();
        lateFailure();
        anonymousKeys();
        anonymousChildCrossesFoldBoundary();
        System.out.println("PASS ToolPageAdversarialTest (" + (2 * lengths.length) + " round trips, thinking-heavy group, streaming, late failure, anonymous key stability)");
    }
}
