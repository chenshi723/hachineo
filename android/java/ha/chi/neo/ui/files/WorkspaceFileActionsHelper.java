package ha.chi.neo.ui.files;

import android.content.Context;
import android.view.View;

import ha.chi.neo.ui.model.PathTarget;
import ha.chi.neo.ui.model.WorkspaceFiles;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 文件面板单击路由、行操作菜单（下载导出/分享/压缩/解压/安装/音视频）与弹窗助手。
 * 严格遵守 ui/files 包依赖边界：不引用 ui/net 或 ui/web，所有外部操作经 HostActions 回调 ui/shell。
 */
final class WorkspaceFileActionsHelper {
    interface RowOps {
        void openFolder(String path);
        void rename(String path, String currentName, boolean dir);
        void delete(String path, boolean dir);
        void showDialog(FormControlsKit.GoldenDialog gd);
    }

    private WorkspaceFileActionsHelper() {}

    static boolean openFileRow(WorkspaceFileTree.Row row,
                               WorkspaceFilesController.HostActions host,
                               Predicate<String> toolOpener) {
        if (row == null) return false;
        String path = row.path();
        if (PathTarget.isApkPath(path)) {
            host.installApk(path);
            return true;
        }
        if (row.entry().isImage() && host.openImage(path)) return true;
        if (row.entry().isArchive() && host.openArchive(path)) return true;
        if (PathTarget.isMediaPath(path)) {
            host.openMedia(path, PathTarget.guessMime(path));
            return true;
        }
        return toolOpener != null && toolOpener.test(path);
    }

    static String selectionOpenLabelKey(WorkspaceFileTree.Row selected) {
        if (selected == null) return "打开";
        if (PathTarget.isApkPath(selected.path())) return "安装应用";
        if (selected.entry().isArchive()) return "打开压缩包";
        if (selected.entry().textCandidate()) return "打开 / 编辑";
        return "打开";
    }

    static void showRowMenu(
        Context ctx, NativeTheme theme, View anchor, WorkspaceFileTree.Row row,
        WorkspaceFilesController.HostActions host, RowOps ops, WorkspaceFileDialogs.DialogHolder holder
    ) {
        if (ctx == null || row == null) return;
        String path = row.path(), name = row.entry().name(), mime = PathTarget.guessMime(path);
        List<WorkspaceFileDialogs.ActionSpec> items = buildRowMenuItems(ctx, theme, row, host, ops, holder);
        String parentHint = WorkspaceFileDialogs.compactDisplayPath(WorkspaceFiles.parent(path));
        WorkspaceFileMenuPopover.showActionMenu(ctx, theme, anchor, name, parentHint, rowHeaderIcon(row, mime), items, holder);
    }

    static FormControlsKit.GoldenDialog buildRowMenu(
        Context ctx, NativeTheme theme, WorkspaceFileTree.Row row,
        WorkspaceFilesController.HostActions host, RowOps ops, WorkspaceFileDialogs.DialogHolder holder
    ) {
        if (ctx == null || row == null) return null;
        String path = row.path(), name = row.entry().name(), mime = PathTarget.guessMime(path);
        List<WorkspaceFileDialogs.ActionSpec> items = buildRowMenuItems(ctx, theme, row, host, ops, holder);
        String parentHint = WorkspaceFileDialogs.compactDisplayPath(WorkspaceFiles.parent(path));
        return WorkspaceFileDialogs.buildActionMenu(ctx, theme, name, parentHint, rowHeaderIcon(row, mime), items, holder);
    }

    private static List<WorkspaceFileDialogs.ActionSpec> buildRowMenuItems(
        Context ctx, NativeTheme theme, WorkspaceFileTree.Row row,
        WorkspaceFilesController.HostActions host, RowOps ops, WorkspaceFileDialogs.DialogHolder holder
    ) {
        boolean dir = row.entry().directory();
        String path = row.path();
        String name = row.entry().name();
        String mime = PathTarget.guessMime(path);
        List<WorkspaceFileDialogs.ActionSpec> items = new ArrayList<>();

        if (dir) {
            addItem(items, "ic_folder", NativeTheme.t("进入目录"), false, () -> ops.openFolder(path));
        } else if (PathTarget.isApkPath(path)) {
            addItem(items, "ic_open_in_new", NativeTheme.t("安装应用"), false, () -> host.installApk(path));
        } else if (row.entry().isArchive()) {
            addItem(items, "ic_archive", NativeTheme.t("打开压缩包"), false, () -> host.openArchive(path));
            addTransitionItem(items, "ic_folder_plus", NativeTheme.t("解压"), false, () -> promptExtract(ctx, theme, path, name, host, ops, holder));
        } else if (PathTarget.isMediaPath(path)) {
            addItem(items, "ic_play", NativeTheme.t("播放音视频"), false, () -> host.openMedia(path, mime));
        } else if (row.entry().textCandidate()) {
            addItem(items, "ic_file", NativeTheme.t("编辑代码"), false, () -> host.openCodeEditor(path));
        }

        addItem(items, "ic_clip", NativeTheme.t("引用路径到输入框"), false, () -> host.insertPath(path));
        if (dir) {
            addItem(items, "ic_term", NativeTheme.t("在此打开终端"), false, () -> host.openTerminal(path));
        } else {
            addItem(items, "ic_download", NativeTheme.t("保存到…"), false, () -> host.saveAsFile(path, mime));
            addItem(items, "ic_share", UiCopy.share(), false, () -> host.shareFile(path, mime));
        }
        addTransitionItem(items, "ic_archive", NativeTheme.t("压缩"), false, () -> promptCompress(ctx, theme, path, name, host, ops, holder));
        addTransitionItem(items, "ic_tool_edit", NativeTheme.t("重命名"), false, () -> ops.rename(path, name, dir));
        addTransitionItem(items, "ic_trash", UiCopy.delete(), true, () -> ops.delete(path, dir));
        return items;
    }

    private static String rowHeaderIcon(WorkspaceFileTree.Row row, String mime) {
        if (row.entry().directory()) return "ic_folder";
        if (row.entry().isArchive()) return "ic_archive";
        if (mime != null && mime.startsWith("video/")) return "ic_media_video";
        if (mime != null && mime.startsWith("audio/")) return "ic_media_audio";
        return "ic_file";
    }

    private static void promptCompress(Context ctx, NativeTheme theme, String path, String name,
                                       WorkspaceFilesController.HostActions host, RowOps ops,
                                       WorkspaceFileDialogs.DialogHolder holder) {
        String defName = name + ".zip";
        String parent = WorkspaceFiles.parent(path);
        WorkspaceFileDialogTransition.showNamePrompt(ctx, theme, "压缩", defName, parent, "ic_archive", false, rawName -> {
            String fileName = rawName.toLowerCase(Locale.ROOT).endsWith(".zip") ? rawName : (rawName + ".zip");
            String dest = joinChild(parent, fileName);
            host.compressItems(List.of(path), dest);
        }, holder);
    }

    private static void promptExtract(Context ctx, NativeTheme theme, String path, String name,
                                      WorkspaceFilesController.HostActions host, RowOps ops,
                                      WorkspaceFileDialogs.DialogHolder holder) {
        String defFolder = stripArchiveExt(name);
        String parent = WorkspaceFiles.parent(path);
        WorkspaceFileDialogTransition.showNamePrompt(ctx, theme, "解压", defFolder, parent, "ic_folder_plus", true, folderName -> {
            String destDir = joinChild(parent, folderName);
            host.extractArchive(path, destDir);
        }, holder);
    }

    private static String stripArchiveExt(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String ext : new String[] { ".tar.gz", ".tar.bz2", ".tar.xz" }) {
            if (lower.endsWith(ext) && name.length() > ext.length()) {
                return name.substring(0, name.length() - ext.length());
            }
        }
        int dot = name.lastIndexOf('.');
        if (dot > 0) return name.substring(0, dot);
        return name + "_unpacked";
    }

    private static String joinChild(String parent, String name) {
        if (parent == null || parent.isEmpty() || "/".equals(parent)) return "/" + name;
        return parent.endsWith("/") ? (parent + name) : (parent + "/" + name);
    }

    static String buildMultiInsertPayload(Collection<String> picked, Function<String, WorkspaceFileTree.Row> findRow) {
        if (picked == null || picked.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String p : picked) {
            if (sb.length() > 0) sb.append(' ');
            WorkspaceFileTree.Row r = findRow == null ? null : findRow.apply(p);
            sb.append('@').append(r != null && r.entry().directory() ? (p + "/") : p);
        }
        return sb.length() > 1 ? sb.substring(1) : "";
    }

    static List<WorkspaceFileTree.Row> filterRows(List<WorkspaceFileTree.Row> all, String q) {
        if (q == null || q.isEmpty()) return all;
        List<WorkspaceFileTree.Row> out = new ArrayList<>();
        for (WorkspaceFileTree.Row r : all) if (r.entry().name().toLowerCase(Locale.ROOT).contains(q)) out.add(r);
        return out;
    }

    record BatchDeleteOutcome(List<String> failedPaths, String firstError) {}

    /** 逐项执行删除：记录每个失败项以便局部回滚，不误恢复已成功删除的其他文件。 */
    static BatchDeleteOutcome executeDeletes(WorkspaceFilesController.Source source, List<String> targets) {
        List<String> failed = new ArrayList<>();
        String firstErr = "";
        for (String p : targets) {
            try { source.delete(p); }
            catch (Exception e) {
                failed.add(p);
                if (firstErr.isEmpty()) {
                    String d = e.getMessage();
                    firstErr = (d == null || d.trim().isEmpty()) ? NativeTheme.t("删除失败") : d;
                }
            }
        }
        return new BatchDeleteOutcome(failed, firstErr);
    }

    static List<WorkspaceFileTree.RemovedEntry> selectFailedEntries(
        List<WorkspaceFileTree.RemovedEntry> snapshot, List<String> failedPaths
    ) {
        if (snapshot == null || snapshot.isEmpty() || failedPaths == null || failedPaths.isEmpty()) return List.of();
        Set<String> failedSet = new HashSet<>(failedPaths);
        List<WorkspaceFileTree.RemovedEntry> out = new ArrayList<>();
        for (WorkspaceFileTree.RemovedEntry item : snapshot) {
            String full = WorkspaceFiles.child(item.parentPath(), item.entry());
            if (failedSet.contains(full)) out.add(item);
        }
        return out;
    }

    private static void addItem(List<WorkspaceFileDialogs.ActionSpec> items, String icon, String label,
                                boolean danger, Runnable action) {
        items.add(new WorkspaceFileDialogs.ActionSpec(icon, label, danger, false, action));
    }

    private static void addTransitionItem(List<WorkspaceFileDialogs.ActionSpec> items, String icon, String label,
                                          boolean danger, Runnable action) {
        items.add(new WorkspaceFileDialogs.ActionSpec(icon, label, danger, true, action));
    }
}
