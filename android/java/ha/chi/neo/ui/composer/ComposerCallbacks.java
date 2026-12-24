package ha.chi.neo.ui.composer;

import android.graphics.Bitmap;
import android.net.Uri;

import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.LiveStatusModels;

import java.util.List;
import java.util.function.Consumer;

/**
 * 原生输入区向宿主 ui/shell 派发所有业务动作的单向回调契约（严格遵守 ui/composer 禁依赖 ui/net 红线）。
 */
public interface ComposerCallbacks {
    void onSendMessage(String typedText, List<ComposerModels.AttachmentItem> attachments, String idem, String mode);
    void onAbortRun();
    void onPickFiles();
    void onTakePhoto();
    void onTakeScreenshot();
    void onQuickAllowPerm(String permId);
    void onBatchAllowPerms(List<String> permIds);
    void onJumpToPerm(String permId);
    void onStopBgTask(String taskId);
    void onQueuePromote(String queueId);
    void onQueueRemove(String queueId);
    void onQueueClear(List<String> queueIds);
    void onInterruptedContinue(LiveStatusModels.InterruptedRun run);
    void onInterruptedResend(LiveStatusModels.InterruptedRun run);
    void onInterruptedDismiss(String id);
    void onChangePermMode(String mode);
    void onLoadModelsCatalog(String browseProvider, Consumer<ComposerModels.ModelsCatalog> onLoaded);
    void onSelectSessionModel(String provider, String model, String effort, boolean reset);
    void onQuerySlashCommands(Consumer<List<ComposerModels.SlashCommandItem>> onLoaded);
    void onQueryFiles(String dir, String query, Consumer<ComposerCodec.FilesPage> onLoaded);
    void onOpenQuotaHint();
    default void onNewSession() {}
    default void onOpenCapabilities() {}
    default void onOpenUsagePage() { onOpenQuotaHint(); }
    default boolean onBrowseFiles() { return false; }
    default void onPreviewAttachment(ComposerModels.AttachmentItem att) {}
    default boolean onLoadAttachmentThumb(String path, int reqPx, Consumer<Bitmap> onLoaded) { return false; }
    default void onTakeScreenshotDelayed(int delaySec) {}
    default void onProjectClick() {}
    default void onReceiveContentUris(List<Uri> uris) {}
}
