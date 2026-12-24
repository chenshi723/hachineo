package ha.chi.neo.ui.files;

import ha.chi.neo.ui.model.WorkspaceArchiveModels;
import ha.chi.neo.ui.model.WorkspaceFiles;

import java.io.IOException;
import java.util.List;

/**
 * 压缩包面板后端桥接契约（由 ui/shell 注入 WorkspaceFileClient 实现，保持 ui/files 零 ui/net 依赖）。
 */
public interface WorkspaceArchiveBackend {
    record JobStatus(String id, String state, String error, boolean wrongPassword, int pct, String dest) {
        public JobStatus {
            id = id == null ? "" : id;
            state = state == null ? "" : state;
            error = error == null ? "" : error;
            pct = Math.max(0, Math.min(100, pct));
            dest = dest == null ? "" : dest;
        }

        public boolean isRunning() { return "running".equals(state); }
        public boolean isDone() { return "done".equals(state); }
        public boolean isCancelled() { return "cancelled".equals(state) || "canceled".equals(state); }
    }

    record OpenResult(WorkspaceArchiveModels.ArchiveInfo info, WorkspaceArchiveModels.EntryPage page) {}

    interface Callbacks {
        void onClose();
        void onOpenExtractedDir(String dirPath);
        void onOpenPreviewFile(String tempPath, String entryName, String archivePath);
        void onFilesMutated();
    }

    WorkspaceArchiveModels.ArchiveInfo info(String path, String password) throws IOException;

    WorkspaceArchiveModels.EntryPage list(String path, String subDir, String password, String encoding) throws IOException;

    default OpenResult open(String path, String subDir, String password, String encoding) throws IOException {
        WorkspaceArchiveModels.ArchiveInfo inf = info(path, password);
        if (inf != null && (!inf.error().isEmpty() || inf.headerEncrypted() || inf.wrongPassword())) {
            return new OpenResult(inf, null);
        }
        return new OpenResult(inf, list(path, subDir, password, encoding));
    }

    WorkspaceArchiveModels.PreviewResult preview(String path, String entryPath, String password, String encoding) throws IOException;

    JobStatus startExtract(WorkspaceArchiveModels.ExtractRequest req) throws IOException;

    JobStatus startCreate(WorkspaceArchiveModels.CreateRequest req) throws IOException;

    JobStatus pollJob(String jobId) throws IOException;

    boolean cancelJob(String jobId) throws IOException;

    List<WorkspaceFiles.Entry> listFolder(String folderPath) throws IOException;
}
