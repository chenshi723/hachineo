package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.theme.UiToast;

import java.util.ArrayList;
import java.util.List;

/**
 * 原生宿主事件、UiPrefsStore 偏好订阅与通知/分享接收器（抽离自 NativeWorkspaceShell，由原生宿主直管）。
 */
public final class NativeBridgeEventsHelper implements NativeHostBridge.BridgeShellReceiver {
    private final Activity act;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final WorkspaceColumns columns;
    private final NativeChatView chatView;
    private final ComposerView composerView;
    private final NativeWorkspaceController controller;
    private final NativeUiSyncHelper uiSync;
    private final UiPrefsStore.Listener prefsListener = this::onSurfacePrefChanged;
    private volatile boolean destroyed;

    NativeBridgeEventsHelper(
        Activity act,
        WorkspaceColumns columns,
        NativeChatView chatView,
        ComposerView composerView,
        NativeWorkspaceController controller,
        NativeUiSyncHelper uiSync
    ) {
        this.act = act;
        this.columns = columns;
        this.chatView = chatView;
        this.composerView = composerView;
        this.controller = controller;
        this.uiSync = uiSync;
        applyColdStartPrefs();
        UiPrefsStore.addListener(prefsListener);
        NativeHostBridge.registerBridgeShellReceiver(this);
    }

    void applyColdStartPrefs() {
        composerView.setEnterKeyMode(UiPrefsStore.getString(act, "cc.enterKey", ""));
        UiMotion.setMode(UiPrefsStore.getString(act, "cc.motion", "auto"));
        columns.setFoldPref(UiPrefsStore.getString(act, "cc_lay_fold", ""));
        NativeSessionMetaSync meta = controller.metaSync();
        meta.setQbWarnPref(UiPrefsStore.getString(act, "cc.qbWarn", ""));
        meta.setQbWarnedPref(UiPrefsStore.getString(act, "cc.qbWarned", ""));
    }

    private void onSurfacePrefChanged(String key, String value) {
        if (destroyed || key == null) return;
        Runnable apply = () -> {
            if (destroyed) return;
            switch (key) {
                case "cc.enterKey" -> composerView.setEnterKeyMode(value);
                case "cc.motion" -> UiMotion.setMode(value);
                case "cc.qbWarn" -> controller.metaSync().setQbWarnPref(value);
                case "cc.qbWarned" -> controller.metaSync().setQbWarnedPref(value);
                case "cc_lay_fold" -> columns.setFoldPref(value);
                case "cc.ui" -> { if (uiSync != null) uiSync.applyUiJson(value); }
                default -> { /* 其余偏好不需宿主联动 */ }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run();
        else ui.post(apply);
    }

    @Override
    public void openSessionFromNotification(String sessionId) {
        if (destroyed || sessionId == null || sessionId.isEmpty()) return;
        ui.post(() -> {
            if (!destroyed) {
                controller.onSwitchToSession(new SessionSummary(sessionId, "", 0L, 0L, false, 0, ""), "");
            }
        });
    }

    @Override
    public void insertDraftText(String text) {
        if (destroyed || text == null || text.isEmpty()) return;
        ui.post(() -> {
            if (destroyed) return;
            String cur = composerView.currentInputText();
            String merged = cur.isEmpty() ? text : (cur + (cur.endsWith(" ") ? "" : " ") + text);
            composerView.setInputText(merged, true);
        });
    }

    @Override
    public void attachSharedPaths(List<String> paths) {
        if (destroyed || paths == null || paths.isEmpty()) return;
        ui.post(() -> {
            if (destroyed) return;
            String owner = composerView.captureOwnerToken();
            for (String p : paths) {
                if (p != null && !p.isEmpty()) {
                    composerView.addAttachment(owner, new ComposerModels.AttachmentItem(p, "", "", 0L, false));
                }
            }
        });
    }

    @Override
    public String captureShareOwner() {
        return destroyed ? "" : composerView.captureOwnerToken();
    }

    @Override
    public void insertShareDraft(String ownerToken, String text) {
        if (destroyed || text == null || text.isEmpty()) return;
        final String owner = ownerToken == null ? "" : ownerToken;
        Runnable apply = () -> {
            if (destroyed) return;
            if (owner.isEmpty()) {
                String cur = composerView.currentInputText();
                String merged = cur.isEmpty() ? text : (cur + (cur.endsWith(" ") ? "" : " ") + text);
                composerView.setInputText(merged, true);
            } else {
                composerView.appendAwayDraftText(owner, text);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run();
        else ui.post(apply);
    }

    @Override
    public void adjustShareUploadingCount(String ownerToken, int delta) {
        if (destroyed || delta == 0) return;
        Runnable apply = () -> {
            if (!destroyed) composerView.adjustUploadingCount(ownerToken, delta);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run();
        else ui.post(apply);
    }

    @Override
    public void attachSharedItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
        if (destroyed || items == null || items.isEmpty()) return;
        final String owner = ownerToken == null ? "" : ownerToken;
        Runnable apply = () -> {
            if (destroyed) return;
            String targetOwner = owner.isEmpty() ? composerView.captureOwnerToken() : owner;
            List<ComposerModels.AttachmentItem> valid = new ArrayList<>(items.size());
            for (NativeHostBridge.UploadedGatewayFile it : items) {
                if (it != null && it.path() != null && !it.path().isEmpty()) {
                    valid.add(new ComposerModels.AttachmentItem(
                        it.path(), it.name(), it.kind(), it.size(), it.size() > ComposerModels.BIG_ATTACH_BYTES));
                }
            }
            if (valid.isEmpty()) return;
            if (!composerView.isCurrentOwner(targetOwner)) {
                composerView.draftStore().putAway(composerView.resolveStorageSessionId(targetOwner), "", valid);
                UiToast.show(act, chatView.currentTheme(), valid.size() == 1
                    ? NativeTheme.t("附件已放入原会话草稿")
                    : NativeTheme.f("{0} 个文件已附加到刚才那个会话的草稿", valid.size()));
                return;
            }
            for (ComposerModels.AttachmentItem item : valid) composerView.addAttachment(targetOwner, item);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run();
        else ui.post(apply);
    }

    @Override
    public void attachSharedItems(List<NativeHostBridge.UploadedGatewayFile> items) {
        attachSharedItems("", items);
    }

    void destroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        UiPrefsStore.removeListener(prefsListener);
        NativeHostBridge.unregisterBridgeShellReceiver(this);
    }
}
