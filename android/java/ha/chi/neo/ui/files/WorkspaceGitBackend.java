package ha.chi.neo.ui.files;

import ha.chi.neo.ui.model.WorkspaceGitModels;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 原生 Git 面板后端契约（由 ui/shell/NativeWorkspaceTools 桥接到 ui/net/WorkspaceGitClient，
 * 保持 ui/files 零 ui/net 依赖）。
 */
public interface WorkspaceGitBackend {
    WorkspaceGitModels.Status status(String dir, String trustFp) throws IOException;
    WorkspaceGitModels.BranchList branches(String dir, String trustFp) throws IOException;
    WorkspaceGitModels.DiffResult diff(String dir, String filePath, boolean staged, String trustFp) throws IOException;

    default WorkspaceGitModels.DiffResult diffCommit(String dir, String commitHash, String filePath, String trustFp) throws IOException {
        return diff(dir, filePath, false, trustFp);
    }

    WorkspaceGitModels.LogPage log(String dir, String filePath, int limit, int skip, String trustFp) throws IOException;
    WorkspaceGitModels.CommitDetail show(String dir, String hash, String trustFp) throws IOException;
    WorkspaceGitModels.OpResult initRepo(String dir) throws IOException;
    WorkspaceGitModels.OpResult fetch(String dir, String trustFp) throws IOException;
    WorkspaceGitModels.OpResult pull(String dir, String trustFp) throws IOException;
    WorkspaceGitModels.OpResult push(String dir, boolean setUpstream, String trustFp) throws IOException;
    WorkspaceGitModels.OpResult switchBranch(String dir, String branch, boolean create, String trustFp) throws IOException;
    WorkspaceGitModels.OpResult commit(String dir, String message, List<String> files, String trustFp) throws IOException;
    WorkspaceGitModels.OpResult discard(String dir, List<String> files, String trustFp) throws IOException;
    WorkspaceGitModels.Identity getIdentity(String dir, String trustFp) throws IOException;
    WorkspaceGitModels.OpResult setIdentity(String dir, String name, String email, boolean global, String trustFp) throws IOException;
    void trustRepo(String dir, String fp);

    /** Git 面板向宿主派发的导航、草稿插入与文件树状态缓存同步回调。 */
    interface Callbacks {
        void onClose();
        void onInsertDraft(String text);
        void onOpenFile(String absPath, int line);
        default void onGitStatusUpdated(String repoRoot, Map<String, String> relStatusMap) {}
    }
}
