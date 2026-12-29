package ha.chi.neo.ui.files;

import ha.chi.neo.ui.model.WorkspaceFiles;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 当前工作区目录视图结构与乐观删除快照。 */
final class WorkspaceFileTree {
    record Row(String path, WorkspaceFiles.Entry entry, int depth, boolean expanded,
               boolean loading, String error) {}
    record RemovedEntry(String parentPath, int index, WorkspaceFiles.Entry entry) {}

    private static final int MAX_ROWS = 2500;

    private WorkspaceFiles.Directory root;
    private final Set<String> visiblePaths = new HashSet<>();
    private Map<String, Row> rowIndex = Collections.emptyMap();
    private boolean partial;

    boolean hasVisiblePath(String path) { return visiblePaths.contains(path); }
    Row findRow(String path) { return path == null || path.isEmpty() ? null : rowIndex.get(path); }

    WorkspaceFiles.Directory root() { return root; }
    boolean partial() { return partial; }

    void reset(WorkspaceFiles.Directory root) {
        this.root = root;
        visiblePaths.clear();
        rowIndex = Collections.emptyMap();
    }

    void cancelLoads() {}

    /** 乐观删除：同步从当前目录中移除指定路径并返回可回滚快照（供失败恢复，互不覆盖并发删除）。 */
    List<RemovedEntry> removePaths(Collection<String> targetPaths) {
        if (root == null || targetPaths == null || targetPaths.isEmpty()) return List.of();
        Set<String> targets = new HashSet<>(targetPaths);
        List<RemovedEntry> removed = new ArrayList<>();
        root = filterDirectory(root, targets, removed);
        if (!removed.isEmpty()) rows();
        return removed;
    }

    /** 失败回滚：按原位置把删除失败的条目恢复回对应目录，不覆写同一目录内其他已成功删除的项。 */
    boolean restoreRemoved(List<RemovedEntry> removed) {
        if (root == null || removed == null || removed.isEmpty()) return false;
        boolean changed = false;
        for (RemovedEntry item : removed) {
            if (item == null || item.entry() == null) continue;
            if (root.path().equals(item.parentPath())) {
                WorkspaceFiles.Directory next = insertEntry(root, item.index(), item.entry());
                if (next != root) { root = next; changed = true; }
            }
        }
        if (changed) rows();
        return changed;
    }

    private static WorkspaceFiles.Directory filterDirectory(
        WorkspaceFiles.Directory dir, Set<String> targets, List<RemovedEntry> removed
    ) {
        List<WorkspaceFiles.Entry> entries = dir.entries();
        List<WorkspaceFiles.Entry> kept = null;
        for (int i = 0; i < entries.size(); i++) {
            WorkspaceFiles.Entry e = entries.get(i);
            String full = WorkspaceFiles.child(dir.path(), e);
            if (targets.contains(full)) {
                if (kept == null) kept = new ArrayList<>(entries.subList(0, i));
                removed.add(new RemovedEntry(dir.path(), i, e));
            } else if (kept != null) {
                kept.add(e);
            }
        }
        if (kept == null) return dir;
        return new WorkspaceFiles.Directory(dir.path(), dir.parent(), kept, dir.roots(), dir.truncated());
    }

    private static WorkspaceFiles.Directory insertEntry(
        WorkspaceFiles.Directory dir, int index, WorkspaceFiles.Entry entry
    ) {
        List<WorkspaceFiles.Entry> entries = dir.entries();
        for (WorkspaceFiles.Entry cur : entries) {
            if (cur.name().equals(entry.name())) return dir;
        }
        List<WorkspaceFiles.Entry> next = new ArrayList<>(entries.size() + 1);
        next.addAll(entries);
        next.add(Math.max(0, Math.min(index, next.size())), entry);
        return new WorkspaceFiles.Directory(dir.path(), dir.parent(), next, dir.roots(), dir.truncated());
    }

    List<Row> rows() {
        partial = false;
        visiblePaths.clear();
        if (root == null) { rowIndex = Collections.emptyMap(); return List.of(); }
        List<Row> rows = new ArrayList<>();
        Map<String, Row> idx = new HashMap<>();
        append(root, root.path(), 0, rows, idx);
        rowIndex = idx;
        return rows;
    }

    private void append(WorkspaceFiles.Directory dir, String visiblePath, int depth, List<Row> rows, Map<String, Row> idx) {
        partial |= dir.truncated();
        for (WorkspaceFiles.Entry entry : dir.entries()) {
            if (rows.size() >= MAX_ROWS) { partial = true; return; }
            String path = WorkspaceFiles.child(visiblePath, entry);
            if (!visiblePaths.add(path)) continue;
            Row row = new Row(path, entry, depth, false, false, "");
            rows.add(row);
            idx.put(path, row);
        }
    }
}
