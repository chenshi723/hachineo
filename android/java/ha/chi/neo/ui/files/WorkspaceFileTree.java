package ha.chi.neo.ui.files;

import ha.chi.neo.ui.model.WorkspaceFiles;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 展开按需取目录，折叠不再发请求；保留可见行之外的树结构而非 View。 */
final class WorkspaceFileTree {
    record Row(String path, WorkspaceFiles.Entry entry, int depth, boolean expanded,
               boolean loading, String error) {}

    private static final int MAX_ROWS = 2500;
    private static final int MAX_DEPTH = 24;
    private static final int MAX_CLOSED_BRANCHES = 48;

    private static final class Branch {
        boolean open, loading;
        WorkspaceFiles.Directory contents;
        String error = "";
    }
    private final Map<String, Branch> branches = new LinkedHashMap<>();
    private WorkspaceFiles.Directory root;
    private final Set<String> visiblePaths = new HashSet<>();
    private Map<String, Row> rowIndex = Collections.emptyMap();
    private boolean partial;

    boolean hasVisiblePath(String path) { return visiblePaths.contains(path); }
    Row findRow(String path) { return path == null || path.isEmpty() ? null : rowIndex.get(path); }

    WorkspaceFiles.Directory root() { return root; }
    boolean partial() { return partial; }
    boolean isOpen(String path) { Branch b = branches.get(path); return b != null && b.open; }

    void reset(WorkspaceFiles.Directory root) {
        this.root = root;
        branches.clear();
        visiblePaths.clear();
        rowIndex = Collections.emptyMap();
    }

    /** 返回 true 代表首次展开或重试，需要请求目录。 */
    boolean open(String path) {
        Branch branch = branches.computeIfAbsent(path, p -> new Branch());
        branch.open = true;
        if (branch.loading || branch.contents != null) return false;
        branch.loading = true;
        branch.error = "";
        return true;
    }

    void close(String path) {
        Branch b = branches.get(path);
        if (b != null) b.open = false;
    }

    void cancelLoads() {
        branches.entrySet().removeIf(e -> e.getValue().contents == null);
    }

    void completed(String path, WorkspaceFiles.Directory dir, String error) {
        Branch branch = branches.get(path);
        if (branch == null || !branch.loading) return;
        branch.loading = false;
        branch.contents = dir;
        branch.error = error;
    }

    List<Row> rows() {
        partial = false;
        visiblePaths.clear();
        if (root == null) { rowIndex = Collections.emptyMap(); return List.of(); }
        List<Row> rows = new ArrayList<>();
        Map<String, Row> idx = new HashMap<>();
        append(root, root.path(), 0, rows, idx);
        rowIndex = idx;
        // Open branches are needed to render the tree. Bound the cache for folders now hidden by collapse.
        if (branches.size() > MAX_CLOSED_BRANCHES) {
            int hidden = 0;
            for (var entry : branches.entrySet()) if (!entry.getValue().open || !visiblePaths.contains(entry.getKey())) hidden++;
            var it = branches.entrySet().iterator();
            while (hidden > MAX_CLOSED_BRANCHES && it.hasNext()) {
                var entry = it.next();
                if (!entry.getValue().loading && (!entry.getValue().open || !visiblePaths.contains(entry.getKey()))) {
                    it.remove();
                    hidden--;
                }
            }
        }
        return rows;
    }

    private void append(WorkspaceFiles.Directory dir, String visiblePath, int depth, List<Row> rows, Map<String, Row> idx) {
        partial |= dir.truncated();
        for (WorkspaceFiles.Entry entry : dir.entries()) {
            if (depth >= MAX_DEPTH || rows.size() >= MAX_ROWS) { partial = true; return; }
            String path = WorkspaceFiles.child(visiblePath, entry);
            if (!visiblePaths.add(path)) continue;
            Branch branch = entry.directory() ? branches.get(path) : null;
            boolean open = branch != null && branch.open;
            Row row = new Row(path, entry, depth, open, open && branch.loading, open ? branch.error : "");
            rows.add(row);
            idx.put(path, row);
            if (open && branch.contents != null) append(branch.contents, path, depth + 1, rows, idx);
        }
    }
}
