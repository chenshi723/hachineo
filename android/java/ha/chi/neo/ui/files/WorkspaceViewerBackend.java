package ha.chi.neo.ui.files;

import ha.chi.neo.ui.model.ViewerModels;

import java.io.IOException;

/**
 * 原生文件查看器/编辑器后端契约（由 ui/shell 桥接到 ui/net/WorkspaceViewerClient，
 * 严格保持 ui/files 零 ui/net 与 ui/shell 依赖）。
 */
public interface WorkspaceViewerBackend {
    byte[] EMPTY_BYTES = new byte[0];

    record StatResult(
        boolean ok, String path, boolean dir, String kind, long size, long mtime, boolean readonly, int statusCode, String error
    ) {
        public StatResult {
            path = path == null ? "" : path;
            kind = kind == null ? "" : kind;
            error = error == null ? "" : error;
        }
    }

    record RawFileResult(
        boolean ok, byte[] bytes, String contentType, long mtime, boolean tooLarge, long contentLength, int statusCode, String error
    ) {
        public RawFileResult {
            bytes = bytes == null ? EMPTY_BYTES : bytes;
            contentType = contentType == null ? "" : contentType;
            error = error == null ? "" : error;
            contentLength = tooLarge
                ? Math.max(contentLength, ViewerModels.MAX_VIEW_BYTES + 1L)
                : (contentLength > 0L ? contentLength : bytes.length);
        }

        public RawFileResult(boolean ok, byte[] bytes, String contentType, long mtime, boolean tooLarge, int statusCode, String error) {
            this(ok, bytes, contentType, mtime, tooLarge,
                tooLarge ? ViewerModels.MAX_VIEW_BYTES + 1L : (bytes == null ? 0L : bytes.length),
                statusCode, error);
        }

        public long size() { return contentLength > 0L ? contentLength : (tooLarge ? ViewerModels.MAX_VIEW_BYTES + 1L : bytes.length); }
    }

    record SimpleResult(boolean ok, String message, int statusCode) {
        public SimpleResult { message = message == null ? "" : message; }
    }

    StatResult stat(String path) throws IOException;
    RawFileResult readRaw(String path) throws IOException;
    ViewerModels.SaveOutcome save(String path, byte[] bytes, long mtime, boolean force) throws IOException;
    String gitDiff(String path) throws IOException;
    SimpleResult installApk(String path) throws IOException;

    /** UI 线程宿主回调（HTML 预览/安全外链、压缩包跳转、分享、另存、插入 @路径、提示与保存同步）。 */
    interface Callbacks {
        void openHtmlPreview(String htmlPath);
        void openExternalUrl(String url);
        void openArchive(String archivePath);
        void shareFile(String path, String mime);
        void saveAsFile(String path, String mime);
        void insertPathRef(String path);
        void toast(String msg);
        void onFileSaved(String path);
        default void openFullDiff(String path) {}
        default void onClose() {}
    }
}
