package ha.chi.neo;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Parcelable;
import android.util.Log;

import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.theme.UiToast;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * P4 单包生产宿主（MainActivity + NativeWorkspaceShell）的系统分享接收与通知直达会话处理器。
 * 冷启动或网关重启期间暂存 pending Intent，待本地网关通过 NativeHostBridge.proveGateway(true) 完成身份核验后再安全派发。
 */
final class MainBridgeShareHelper {
    interface DialogGuard {
        boolean guard(AlertDialog d, int... buttons);
    }

    interface ShareSink {
        String captureOwner();
        void insertDraft(String ownerToken, String text);
        void adjustUploading(String ownerToken, int delta);
        void attachItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items);
    }

    interface ShareUploader {
        NativeActionClient.UploadResult upload(Uri uri);
    }

    private final MainActivity act;
    private final Handler ui;
    private final Consumer<Runnable> uiPoster;
    private final BooleanSupplier hostAlive;
    private final Predicate<Intent> fromUs;
    private final DialogGuard dialogGuard;
    private final ShareSink shareSink;
    private final ShareUploader shareUploader;
    private final Runnable readyListener = this::onGatewayReady;

    private Intent pendingIntent;
    private volatile boolean destroyed;

    MainBridgeShareHelper(
        MainActivity act,
        Handler ui,
        Predicate<Intent> fromUs,
        DialogGuard dialogGuard
    ) {
        this.act = act;
        this.ui = ui;
        this.uiPoster = ui::post;
        this.hostAlive = () -> act != null && !act.isFinishing() && !act.isDestroyed();
        this.fromUs = fromUs;
        this.dialogGuard = dialogGuard;
        this.shareSink = createDefaultSink();
        this.shareUploader = uri -> {
            String name = NativeHostBridge.readContentDisplayName(act, uri);
            return NativeActionClient.uploadUriStream(act, uri, name);
        };
        NativeHostBridge.addBridgeReadyListener(readyListener);
    }

    MainBridgeShareHelper(
        Consumer<Runnable> uiPoster,
        BooleanSupplier hostAlive,
        ShareSink shareSink,
        ShareUploader shareUploader
    ) {
        this.act = null;
        this.ui = null;
        this.uiPoster = uiPoster;
        this.hostAlive = hostAlive;
        this.fromUs = i -> false;
        this.dialogGuard = (d, b) -> false;
        this.shareSink = shareSink;
        this.shareUploader = shareUploader;
    }

    void onNewIntent(Intent i) {
        if (destroyed || !isActionableIntent(i)) return;
        if (NativeHostBridge.hasProvedGatewayCredentials()) {
            dispatchIntent(i);
        } else {
            pendingIntent = i;
        }
    }

    void onGatewayReady() {
        ui.post(() -> {
            if (destroyed || act.isFinishing() || act.isDestroyed()) return;
            if (!NativeHostBridge.hasProvedGatewayCredentials()) return;
            Intent next = pendingIntent;
            pendingIntent = null;
            if (next != null) dispatchIntent(next);
        });
    }

    void destroy() {
        destroyed = true;
        pendingIntent = null;
        NativeHostBridge.removeBridgeReadyListener(readyListener);
    }

    private static boolean isActionableIntent(Intent i) {
        String a = i == null ? null : i.getAction();
        return Intent.ACTION_SEND.equals(a) || Intent.ACTION_SEND_MULTIPLE.equals(a) || Notify.ACTION_OPEN.equals(a);
    }

    private void dispatchIntent(Intent i) {
        if (destroyed || act.isFinishing() || act.isDestroyed() || i == null) return;
        String a = i.getAction();
        if (a == null) return;
        if (Intent.ACTION_SEND.equals(a) || Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            receiveShare(i);
            return;
        }
        if ((a.startsWith(AppConfig.APP_PKG + ".") || a.startsWith(AppConfig.MAIN_PKG + ".")) && !fromUs.test(i)) {
            Log.w("HachiNeo", "忽略外来的内部动作 " + a);
            return;
        }
        if (Notify.ACTION_OPEN.equals(a)) {
            i.setAction(null);
            String sid = i.getStringExtra("session");
            if (sid != null && sid.matches("[0-9A-Za-z-]{8,64}")) {
                deliverOpenSession(sid);
            }
        }
    }

    private void receiveShare(Intent i) {
        ArrayList<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
            try {
                ArrayList<Uri> list = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (list != null) {
                    for (Uri u : list) if (u != null) uris.add(u);
                }
            } catch (Throwable ignored) { /* 忽略恶意或畸形 Parcelable */ }
        } else {
            try {
                Parcelable p = i.getParcelableExtra(Intent.EXTRA_STREAM);
                if (p instanceof Uri u) uris.add(u);
            } catch (Throwable ignored) { /* 忽略恶意或畸形 Parcelable */ }
        }
        CharSequence cs0 = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
        String text0 = cs0 == null ? null : cs0.toString();
        final String text = text0 != null && text0.length() > (1 << 20) ? text0.substring(0, 1 << 20) : text0;
        if (uris.size() > 32) {
            int more = uris.size() - 32;
            uris.subList(32, uris.size()).clear();
            UiToast.showLong(act, Tr.f("一次最多收 32 个文件，其余 {0} 个没收", more));
        }
        i.setAction(null);
        if (uris.isEmpty() && (text == null || text.isEmpty())) return;

        String from = resolveReferrerLabel();
        if (uris.isEmpty()) {
            if (from != null) {
                UiToast.showLong(act, Tr.f("收到来自「{0}」的分享，发之前看一眼", from));
            }
            shareSink.insertDraft(shareSink.captureOwner(), text);
            return;
        }
        String who = from != null ? from : Tr.t("来源不明的应用");
        AlertDialog d = new AlertDialog.Builder(act)
            .setTitle(Tr.t("收下分享的文件？"))
            .setMessage(Tr.f("「{0}」要放 {1} 个文件进工作区的 uploads/。收下后附在输入框里，发不发由你定；从附件栏移除时会删掉拷进来的这份。", who, uris.size()))
            .setPositiveButton(Tr.t("收下"), (x, w) -> acceptSharedUris(uris, text))
            .setNegativeButton(Tr.t("不收"), null)
            .create();
        dialogGuard.guard(d, DialogInterface.BUTTON_POSITIVE);
    }

    Thread acceptSharedUris(List<Uri> uris, String text) {
        final String ownerToken = shareSink.captureOwner();
        if (text != null && !text.isEmpty()) shareSink.insertDraft(ownerToken, text);
        return uploadAndAttachShares(ownerToken, uris);
    }

    private String resolveReferrerLabel() {
        try {
            Uri ref = act.getReferrer();
            String pkg = ref != null && "android-app".equals(ref.getScheme()) ? ref.getHost() : null;
            if (pkg != null && !pkg.equals(act.getPackageName())) {
                PackageManager pm = act.getPackageManager();
                try { return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0))); }
                catch (Exception ignored) { return pkg; }
            }
        } catch (Exception ignored) { /* 无法获取来源应用时退回未知 */ }
        return null;
    }

    private Thread uploadAndAttachShares(String ownerToken, List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return null;
        final String safeOwner = ownerToken == null ? "" : ownerToken;
        shareSink.adjustUploading(safeOwner, 1);
        Thread worker = new Thread(() -> {
            List<NativeHostBridge.UploadedGatewayFile> uploaded = new ArrayList<>();
            try {
                for (Uri u : uris) {
                    if (destroyed) return;
                    NativeActionClient.UploadResult res = shareUploader.upload(u);
                    if (res.ok() && res.item() != null) {
                        uploaded.add(new NativeHostBridge.UploadedGatewayFile(
                            res.item().path(), res.item().name(), res.item().kind(), res.item().size()));
                    } else {
                        String err = res.error() == null ? "error" : res.error();
                        uiPoster.accept(() -> {
                            if (!destroyed && act != null) {
                                UiToast.showLong(act, Tr.f("分享的文件没收下：{0}", err));
                            }
                        });
                    }
                }
            } finally {
                uiPoster.accept(() -> {
                    if (!destroyed && hostAlive.getAsBoolean()) {
                        shareSink.adjustUploading(safeOwner, -1);
                        if (!uploaded.isEmpty()) {
                            shareSink.attachItems(safeOwner, uploaded);
                        }
                    }
                });
            }
        }, "bridge-share-in");
        worker.setDaemon(true);
        worker.start();
        return worker;
    }

    static ShareSink createDefaultSink() {
        return new ShareSink() {
            @Override public String captureOwner() {
                NativeHostBridge.BridgeShellReceiver receiver = NativeHostBridge.bridgeShellReceiver();
                return receiver != null ? receiver.captureShareOwner() : "";
            }
            @Override public void insertDraft(String ownerToken, String text) {
                NativeHostBridge.BridgeShellReceiver receiver = NativeHostBridge.bridgeShellReceiver();
                if (receiver != null) receiver.insertShareDraft(ownerToken, text);
            }
            @Override public void adjustUploading(String ownerToken, int delta) {
                NativeHostBridge.BridgeShellReceiver receiver = NativeHostBridge.bridgeShellReceiver();
                if (receiver != null) receiver.adjustShareUploadingCount(ownerToken, delta);
            }
            @Override public void attachItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                NativeHostBridge.BridgeShellReceiver receiver = NativeHostBridge.bridgeShellReceiver();
                if (receiver != null) receiver.attachSharedItems(ownerToken, items);
            }
        };
    }

    private void deliverOpenSession(String sid) {
        NativeHostBridge.BridgeShellReceiver receiver = NativeHostBridge.bridgeShellReceiver();
        if (receiver != null) receiver.openSessionFromNotification(sid);
    }
}
