package ha.chi.neo.ui.composer;

import android.graphics.Color;
import android.text.Editable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * ComposerView 排版内边距、分割线、草稿同步、单快照发送准备与失败恢复辅助器。
 */
public final class ComposerLayoutHelper {
    public enum SendStatus { READY, BLOCKED_UPLOADING, EMPTY }

    public record SendPreparation(
        SendStatus status,
        ComposerUploadTracker.SendSnapshot snapshot,
        String idem,
        int uploadingCount
    ) {}

    public enum RestoreOutcome { PUT_AWAY, RESTORED_IN_PLACE, OFFERED_RECOVERY }

    private ComposerLayoutHelper() {}

    static void applyReadingPadding(
        LinearLayout innerColumn, NativeTheme theme, int widthPx, int maxReadW, int insetL, int insetR, int insetB
    ) {
        int usableW = Math.max(0, widthPx - insetL - insetR);
        int readPad = usableW > maxReadW ? (usableW - maxReadW) / 2 : 0;
        int padL = insetL + readPad + theme.dp(12), padT = theme.dp(10);
        int padR = insetR + readPad + theme.dp(12), padB = theme.dp(8) + insetB;
        if (innerColumn.getPaddingLeft() != padL || innerColumn.getPaddingTop() != padT
            || innerColumn.getPaddingRight() != padR || innerColumn.getPaddingBottom() != padB) {
            innerColumn.setPadding(padL, padT, padR, padB);
        }
    }

    static void applyTopDivider(View topDivider, NativeTheme theme, boolean showTopBorder) {
        int lineH = Math.max(1, theme.dp(1));
        ViewGroup.LayoutParams dlp = topDivider.getLayoutParams();
        if (dlp != null && dlp.height != lineH) {
            dlp.height = lineH;
            topDivider.setLayoutParams(dlp);
        }
        topDivider.setVisibility(View.VISIBLE);
        topDivider.setBackgroundColor(showTopBorder ? theme.tokens.border : Color.TRANSPARENT);
    }

    static void insertAtTrigger(ComposerPillBar pillBar) {
        EditText edit = pillBar.inputEdit();
        Editable ed = edit.getText();
        String cur = ed == null ? "" : ed.toString();
        int rawStart = edit.getSelectionStart(), rawEnd = edit.getSelectionEnd();
        int start = rawStart < 0 ? cur.length() : Math.min(rawStart, cur.length());
        int end = rawEnd < 0 ? start : Math.min(rawEnd, cur.length());
        if (start > end) { int tmp = start; start = end; end = tmp; }
        String ins = (start > 0 && !Character.isWhitespace(cur.charAt(start - 1))) ? " @" : "@";
        pillBar.setInputTextAtCaret(cur.substring(0, start) + ins + cur.substring(end), start + ins.length());
        edit.requestFocus();
    }

    static String buildSlashCommandText(String cur, String cmd) {
        String trimmed = cur == null ? "" : cur.replaceFirst("^\\s+", "");
        return trimmed.isEmpty() ? (cmd + " ") : (cmd + " " + trimmed);
    }

    public static RestoreOutcome restoreFailedSend(
        DraftStore draftStore,
        ComposerUploadTracker.OwnerResolution owner,
        boolean currentComposerEmpty,
        BiConsumer<String, List<ComposerModels.AttachmentItem>> restoreInPlace,
        BiConsumer<String, List<ComposerModels.AttachmentItem>> offerRecovery,
        String typed,
        List<ComposerModels.AttachmentItem> atts
    ) {
        String safeTyped = typed == null ? "" : typed;
        List<ComposerModels.AttachmentItem> safeAtts = atts == null ? List.of() : List.copyOf(atts);
        if (owner == null || !owner.matchesCurrent()) {
            String targetSid = owner == null ? "" : owner.storageSessionId();
            draftStore.putAway(targetSid, safeTyped, safeAtts);
            return RestoreOutcome.PUT_AWAY;
        }
        if (currentComposerEmpty) {
            if (restoreInPlace != null) restoreInPlace.accept(safeTyped, safeAtts);
            return RestoreOutcome.RESTORED_IN_PLACE;
        }
        if (offerRecovery != null) offerRecovery.accept(safeTyped, safeAtts);
        return RestoreOutcome.OFFERED_RECOVERY;
    }

    static String loadDraftForSession(
        DraftStore draftStore, ComposerPillBar pillBar, ComposerAttachmentBar attachmentBar, String sid
    ) {
        ComposerModels.DraftSlot d = draftStore.get(sid);
        pillBar.setInputText(d == null ? "" : d.text(), true, false);
        attachmentBar.setItems(d == null ? List.of() : d.attachments());
        String lastNonEmpty = pillBar.getInputText();
        attachmentBar.hideRecovery();
        ComposerModels.LostSlot lost = draftStore.getAliveLost(sid);
        if (lost != null && pillBar.getInputText().trim().isEmpty() && attachmentBar.isEmpty()) {
            attachmentBar.offerRecovery(NativeTheme.t("找回上次未确认消息"), lost.text(), lost.attachments());
        }
        return lastNonEmpty;
    }

    static void restoreRecoveryContent(
        ComposerPillBar pillBar, ComposerAttachmentBar attachmentBar, String text, List<ComposerModels.AttachmentItem> atts
    ) {
        String add = text == null ? "" : text;
        if (!add.trim().isEmpty()) {
            String cur = pillBar.getInputText();
            pillBar.setInputText(cur.trim().isEmpty() ? add : (cur + "\n\n" + add), true, false);
        }
        if (atts != null) for (ComposerModels.AttachmentItem a : atts) attachmentBar.addItem(a);
    }

    static String trackUserEdit(ComposerAttachmentBar attachmentBar, String v, String lastNonEmptyTyped) {
        if (!v.isEmpty()) {
            String next = (v.length() >= lastNonEmptyTyped.length() || !lastNonEmptyTyped.startsWith(v))
                ? v : lastNonEmptyTyped;
            if (!v.trim().isEmpty()) attachmentBar.hideRecovery();
            return next;
        }
        if (lastNonEmptyTyped.trim().length() >= 8) {
            attachmentBar.offerRecovery(NativeTheme.t("↩ 恢复刚清空的草稿"), lastNonEmptyTyped, List.of());
            return "";
        }
        return lastNonEmptyTyped;
    }

    /**
     * 基于单次不可变快照校验在途上传、复用幂等键并写入 lost 留底；严禁重读输入框或附件栏。
     */
    public static SendPreparation prepareSend(
        DraftStore draftStore,
        ComposerUploadTracker uploadTracker,
        ComposerUploadTracker.SendSnapshot snapshot
    ) {
        int uploading = uploadTracker == null ? 0 : uploadTracker.uploadingCountForCurrent();
        if (uploading > 0) {
            return new SendPreparation(SendStatus.BLOCKED_UPLOADING, snapshot, "", uploading);
        }
        if (snapshot == null || snapshot.isEmpty()) {
            return new SendPreparation(SendStatus.EMPTY, snapshot, "", 0);
        }
        String sid = snapshot.ownerSessionId();
        String idem = draftStore.reuseIdemIfSame(sid, snapshot.typed(), snapshot.attachments());
        if (idem == null || idem.isEmpty()) {
            idem = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        draftStore.keepSent(sid, snapshot.typed(), snapshot.attachments(), idem);
        return new SendPreparation(SendStatus.READY, snapshot, idem, 0);
    }

    /**
     * 先留底（keepSent 成功）再清空 UI，最后以同一份不可变快照派发发送回调。
     */
    public static SendPreparation commitSend(
        DraftStore draftStore,
        ComposerUploadTracker uploadTracker,
        ComposerUploadTracker.SendSnapshot snapshot,
        Runnable onClearUi,
        Consumer<SendPreparation> onDispatch,
        IntConsumer onBlockedByUploads
    ) {
        SendPreparation prep = prepareSend(draftStore, uploadTracker, snapshot);
        if (prep.status() == SendStatus.BLOCKED_UPLOADING) {
            if (onBlockedByUploads != null) onBlockedByUploads.accept(prep.uploadingCount());
            return prep;
        }
        if (prep.status() != SendStatus.READY) return prep;
        if (onClearUi != null) onClearUi.run();
        if (onDispatch != null) onDispatch.accept(prep);
        return prep;
    }
}
