package ha.chi.neo.ui.composer;

import android.text.Editable;
import android.widget.EditText;
import ha.chi.neo.ui.theme.UiToast;

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerTextUtil;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.List;

/**
 * 协调输入区 @ 文件引用与 / 斜杠命令补全状态、目录跳转与光标前 token 替换。
 */
final class ComposerCompletionController {
    interface Host {
        void applyReplacedText(String text, int nextCaret);
    }

    private final EditText edit;
    private final ComposerCompletionView view;
    private final ComposerCallbacks callbacks;
    private final Host host;

    private String workspaceDir = "";
    private String browseDir = "";
    private ComposerModels.CompletionMatch activeMatch;
    private int fileQuerySeq;
    private int slashQuerySeq;
    private List<ComposerModels.SlashCommandItem> cachedSlashCmds = List.of();

    ComposerCompletionController(
        EditText edit,
        ComposerCompletionView view,
        ComposerCallbacks callbacks,
        Host host
    ) {
        this.edit = edit;
        this.view = view;
        this.callbacks = callbacks;
        this.host = host;
    }

    String workspaceDir() { return workspaceDir; }

    void setWorkspaceDir(String dir) {
        if (dir == null || dir.isEmpty() || dir.equals(workspaceDir)) return;
        workspaceDir = dir;
        browseDir = dir;
        invalidateSlashCache();
    }

    void resetBrowseDir() {
        workspaceDir = "";
        browseDir = "";
        invalidateSlashCache();
    }

    private void invalidateSlashCache() {
        cachedSlashCmds = List.of();
        slashQuerySeq++;
    }

    void hide() {
        activeMatch = null;
        view.hide();
    }

    boolean isOpen() { return view.isShowing(); }

    boolean dismissIfOpen() {
        if (view.isShowing()) {
            hide();
            return true;
        }
        return false;
    }

    void evaluate() {
        Editable ed = edit.getText();
        evaluate(ed == null ? null : ed.toString());
    }

    void evaluate(String text) {
        if (text == null) {
            hide();
            return;
        }
        int caret = Math.max(0, edit.getSelectionStart());
        ComposerModels.CompletionMatch m = ComposerTextUtil.detectCompletionToken(text, caret);
        activeMatch = m;
        if (m == null) {
            view.hide();
            return;
        }
        if ("cmd".equals(m.mode())) {
            if (!cachedSlashCmds.isEmpty()) {
                view.showSlashCommands(m.query(), cachedSlashCmds, this::pickSlash, this::openManageCommands);
            } else if (callbacks != null) {
                final int seq = ++slashQuerySeq;
                callbacks.onQuerySlashCommands(list -> {
                    if (seq != slashQuerySeq) return;
                    cachedSlashCmds = list == null ? List.of() : list;
                    if (activeMatch != null && "cmd".equals(activeMatch.mode())) {
                        view.showSlashCommands(activeMatch.query(), cachedSlashCmds, this::pickSlash, this::openManageCommands);
                    }
                });
            }
            return;
        }
        if ("file".equals(m.mode()) && callbacks != null) {
            final int seq = ++fileQuerySeq;
            callbacks.onQueryFiles(browseDir, m.query(), page -> {
                if (seq != fileQuerySeq || activeMatch == null || !"file".equals(activeMatch.mode())) return;
                if (page == null) {
                    UiToast.show(edit.getContext(), NativeTheme.t("文件列表加载失败"));
                    view.hide();
                    return;
                }
                browseDir = page.path();
                view.showFiles(page, activeMatch.query(), this::enterDir, this::pickFile);
            });
        }
    }

    private void openManageCommands() {
        invalidateSlashCache();
        hide();
        if (callbacks != null) callbacks.onOpenCapabilities();
    }

    private void pickSlash(ComposerModels.SlashCommandItem item) {
        replaceToken("/" + item.name() + " ");
        hide();
    }

    private void enterDir(String nextDir) {
        browseDir = nextDir;
        replaceToken("@");
        evaluate();
    }

    private void pickFile(String fullPath) {
        replaceToken(ComposerTextUtil.formatAtPath(fullPath) + " ");
        hide();
    }

    private void replaceToken(String replacement) {
        if (activeMatch == null) return;
        ComposerModels.ReplaceResult r = ComposerTextUtil.replaceCompletionToken(
            edit.getText().toString(), activeMatch, replacement);
        if (host != null) host.applyReplacedText(r.text(), r.nextCaret());
    }
}
