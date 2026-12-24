package ha.chi.neo;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.webkit.WebChromeClient;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.concurrent.CountDownLatch;

/**
 * 启动流程：存储权限 → 开发工具包 → 官方 Claude Code → 网关代码 → 前台服务 → 界面。
 * 每一步都能重入：装到一半被杀，下次打开从缺的那一步接着来。
 */
public class MainActivity extends Activity {

    static final String ACTION_APPLY_DEVKIT = AppConfig.APP_PKG + ".APPLY_DEVKIT";
    // 内部动作的口令：MainActivity 是导出的（启动器、分享要用），别的应用也能发这些 action 让我们去下 650MB 工具包、
    // 重装 APK（审查 v0.5.5 Android-M2）。我们自己发的 Intent / PendingIntent 都带上这个口令，对不上的一律不理。
    // 口令不再明文落盘（0.6.10 审计 200-1-06）：由 Android Keystore 里不可导出的 HMAC 密钥派生，跨进程重启 / 应用更新都不变
    // （通知里的 PendingIntent 才一直有效）。Keystore 用不了就退回「本次启动随机、只放内存」—— 那种情况下旧通知点了不响应，
    // 但口令无论如何不写回磁盘。旧版本存在 shared_prefs 里的明文 k 启动时删掉
    static final String IK = "cc.ik";
    private static final String IK_ALIAS = "cc-ik";
    private static final Object IK_LOCK = new Object();
    private static volatile String ikCache;
    static String intentKey(android.content.Context c) {
        String cached = ikCache;
        if (cached != null) return cached;
        synchronized (IK_LOCK) {
            if (ikCache != null) return ikCache;
            android.content.SharedPreferences sp = c.getSharedPreferences("intent", MODE_PRIVATE);
            if (sp.contains("k")) sp.edit().remove("k").commit();   // 旧版的明文口令作废
            String k = ikFromKeystore();
            if (k == null) {
                byte[] b = new byte[24]; new java.security.SecureRandom().nextBytes(b);
                StringBuilder h = new StringBuilder(); for (byte x : b) h.append(String.format("%02x", x & 0xff));
                k = h.toString();
            }
            return ikCache = k;
        }
    }
    /** 从 Keystore 的 HMAC 密钥派生口令；设备不支持 / 密钥损坏时返回 null，由调用方退回内存随机 */
    private static String ikFromKeystore() {
        try {
            java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            javax.crypto.SecretKey key = (javax.crypto.SecretKey) ks.getKey(IK_ALIAS, null);
            if (key == null) {
                javax.crypto.KeyGenerator g = javax.crypto.KeyGenerator.getInstance(
                    android.security.keystore.KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore");
                g.init(new android.security.keystore.KeyGenParameterSpec.Builder(
                    IK_ALIAS, android.security.keystore.KeyProperties.PURPOSE_SIGN).build());
                key = g.generateKey();
            }
            javax.crypto.Mac m = javax.crypto.Mac.getInstance("HmacSHA256");
            m.init(key);
            byte[] d = m.doFinal("cc.ik.v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder h = new StringBuilder();
            for (byte x : d) h.append(String.format("%02x", x & 0xff));
            return h.toString();
        } catch (Throwable e) { return null; }
    }
    static Intent internal(android.content.Context c, String action) {
        return new Intent(c, MainActivity.class).setAction(action).putExtra(IK, intentKey(c));
    }
    private boolean fromUs(Intent i) {
        String k = i.getStringExtra(IK);
        return k != null && java.security.MessageDigest.isEqual(k.getBytes(), intentKey(this).getBytes());
    }
    static final String ACTION_UPDATE = AppConfig.APP_PKG + ".UPDATE";
    /** 设置页「恢复初始设置」：网关只能请求弹框（Priv 的 factory_reset），执行要用户在这里点 */
    static final String ACTION_FACTORY_RESET = AppConfig.APP_PKG + ".FACTORY_RESET";
    /** 整体私有备份也只允许请求原生界面；密码与一次性生物认证始终留在原生层。 */
    static final String ACTION_PRIVATE_BACKUP = AppConfig.APP_PKG + ".PRIVATE_BACKUP";
    static final String ACTION_SHIZUKU = AppConfig.APP_PKG + ".SHIZUKU";
    static final String ACTION_A11Y_OK = AppConfig.APP_PKG + ".A11Y_OK";
    static final String ACTION_PRIV_OK = AppConfig.APP_PKG + ".PRIV_OK";
    static final String ACTION_CONSENT = AppConfig.APP_PKG + ".CONSENT";
    /** 配对通知的 fullScreenIntent：只为让通知常驻顶部，真被拉起（锁屏时）也什么都不做 */
    static final String ACTION_SHIZUKU_NOOP = AppConfig.APP_PKG + ".SHIZUKU_NOOP";
    /** 主界面（聊天）在前台吗：通知只在用户没盯着聊天时发 */
    static volatile boolean visible;
    /** 本应用主界面在前台吗：静默更新、读剪贴板这类按「用户在不在用本应用」判断（11-04 报告 A4） */
    static boolean appForeground() { return visible; }

    /**
     * 启动/首装到原生壳的唯一成功提交闸门（R-93，纯 JVM 可测）：
     * - 每次进入首装/换工具包/重试都推进单调 epoch 并复位 committed，过期工作线程的迟到回调一律拒收；
     * - 同一 epoch 内最多提交一次成功（先挂载原生壳，再清空 pending 后派发，防重复挂载或冷分享重复投递）；
     * - 销毁后拒收任何提交与派发；boot 期间即时确认类 Intent 绕过 pending 队列，不覆盖冷分享。
     */
    static final class BootCommitGate<T> {
        private int epoch;
        private boolean committed;
        private boolean destroyed;
        private T pending;

        synchronized int beginSetup() {
            if (destroyed) return -1;
            epoch++;
            committed = false;
            return epoch;
        }

        synchronized int currentEpoch() { return epoch; }
        synchronized boolean isBooted() { return committed && !destroyed; }
        synchronized boolean isDestroyed() { return destroyed; }

        synchronized void setInitialPending(T initial) {
            if (!destroyed) pending = initial;
        }

        synchronized void markDestroyed() {
            destroyed = true;
            pending = null;
        }

        /** @return true 表示应立即派发；false 表示已销毁或已暂存入 pending（待成功提交后统一派发） */
        synchronized boolean onIncomingIntent(T intent, java.util.function.Predicate<T> immediateWhileBooting) {
            if (destroyed) return false;
            if (committed || (immediateWhileBooting != null && immediateWhileBooting.test(intent))) {
                return true;
            }
            pending = intent;
            return false;
        }

        /** 唯一成功提交点：严格校验 epoch、未销毁且未重复提交；挂载壳后先清空 pending 再派发。 */
        boolean tryCommitSuccess(
            int expectedEpoch, Runnable mountNativeShell, java.util.function.Consumer<T> dispatchPending
        ) {
            synchronized (this) {
                if (destroyed || committed || expectedEpoch <= 0 || expectedEpoch != epoch) return false;
            }
            if (mountNativeShell != null) mountNativeShell.run();
            T toDispatch;
            synchronized (this) {
                if (destroyed || committed || expectedEpoch != epoch) return false;
                committed = true;
                toDispatch = pending;
                pending = null;
            }
            if (toDispatch != null && dispatchPending != null) dispatchPending.accept(toDispatch);
            return true;
        }
    }

    private Env env;
    private ha.chi.neo.ui.shell.NativeWorkspaceShell p0Shell;
    private MainBridgeShareHelper bridgeShare;
    private Bundle savedShellState;
    private android.app.AlertDialog gatewayBlockedDlg;
    /** 恢复等待页也会收到正常生命周期回调；收口前不得让 Notify/Consent/SharedPreferences 缓存半切换数据。 */
    private boolean backupRecoveryInFlight, backupRecoveryResumed;
    private boolean pendingPermsAfterResume, pendingWhatsNewAfterResume;
    private boolean allFilesKnown, lastAllFilesGranted;
    private final BootCommitGate<Intent> bootGate = new BootCommitGate<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private FirstRunView firstRunView;
    static final int REQ_DEVKIT = 10;
    /** 首装选本地文件时，boot 线程在这等系统文件选择器回来；null = 是设置页更新卡片发起的 */
    private volatile CountDownLatch pickWait;
    private volatile Uri picked;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        savedShellState = b;
        bootGate.setInitialPending(getIntent());
        // 有恢复事务待收尾时先画原生等待页，在后台等跨进程锁；避免在 onCreate 主线程阻塞。
        if (PrivateBackup.hasPending(this)) {
            backupRecoveryInFlight = true;
            android.widget.TextView waiting = new android.widget.TextView(this);
            waiting.setPadding(48, 96, 48, 48);
            waiting.setText(EngineMeta.currentAppLabel() + "\n\n正在完成上次数据恢复，请稍候…");
            setContentView(waiting);
            new Thread(() -> {
                boolean r = false; Exception failure = null;
                try { r = PrivateBackup.recoverAtStartup(this); } catch (Exception e) { failure = e; }
                final boolean retained = r; final Exception error = failure;
                ui.post(() -> { if (!isDestroyed()) afterBackupRecovery(retained, error); });
            }, "backup-startup-recovery").start();
            return;
        }
        try { afterBackupRecovery(PrivateBackup.recoverAtStartup(this), null); }
        catch (Exception e) { afterBackupRecovery(false, e); }
    }

    /** 必须在 Tr/uiDark/syncSplash 之前完成恢复：它们会缓存 SharedPreferences，不能让未提交数据回滚后再写回。 */
    private void afterBackupRecovery(boolean retained, Exception failure) {
        if (failure != null) {
            backupRecoveryInFlight = true;   // 错误页也不能在后续 onResume/onStop 里启动数据组件
            Tr.init(this);
            android.util.Log.e("hachineo-backup", "启动时恢复事务回滚失败（" + failure.getClass().getSimpleName() + "）");
            android.widget.TextView error = new android.widget.TextView(this);
            error.setPadding(48, 96, 48, 48);
            error.setText(Tr.t("上次私有备份恢复没有完成，自动回滚也失败了。为避免带着半新半旧的数据运行，应用已停止启动。请保留数据并导出诊断信息，不要反复尝试导入。"));
            setContentView(error);
            return;
        }
        Tr.init(this);
        if (retained) PrivateBackup.retainedWarning(this);
        // 安装页、对话框按界面里选的外观（浅 / 深 / 跟随系统）上色，别再"界面浅色、启动页深色"
        setTheme(uiDark() ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        // 启动画面结束就直接拿掉，不做淡出：淡出那半秒它压在安装页上，深浅不一致时就是一块颜色不对的区域
        if (Build.VERSION.SDK_INT >= 31) getSplashScreen().setOnExitAnimationListener(v -> v.remove());
        syncSplash();
        env = new Env(this);
        allFilesKnown = true;
        lastAllFilesGranted = hasExternalStorageAccess();
        mountFirstRunView(env.devkitReady() && !secondaryUser(this));
        java.util.List<String> want = new java.util.ArrayList<>();
        // targetSdk ≥ 30 时这两个存储权限已经不管用（分区存储），改由 askAllFiles 要「所有文件访问」，不挡启动
        if (getApplicationInfo().targetSdkVersion < 30 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            want.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            want.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (want.isEmpty()) boot();
        else requestPermissions(want.toArray(new String[0]), 1);
        if (backupRecoveryInFlight) {
            backupRecoveryInFlight = false;
            if (backupRecoveryResumed) { backupRecoveryResumed = false; resumeAfterBackupRecovery(); }
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (!backupRecoveryInFlight && p0Shell != null) p0Shell.onSaveInstanceState(outState);
    }

    private void teardownNativeShell() {
        if (bridgeShare != null) { bridgeShare.destroy(); bridgeShare = null; }
        if (p0Shell != null) { p0Shell.destroy(); p0Shell = null; }
        dismissGatewayBlocked();
        if (Env.onBoot == myOnBoot) Env.onBoot = null;
        if (GatewayService.onSquat == mySquat) GatewayService.onSquat = null;
    }

    private void detachFirstRunView() {
        FirstRunView fv = firstRunView;
        firstRunView = null;
        if (fv != null) fv.detach();
    }

    /** 三处首装/换工具包成功交付的唯一主线程提交点：检查销毁、按 epoch 防重、先清 pending 再派发。 */
    private void commitSetupSuccess(int expectedEpoch) {
        if (isDestroyed()) { bootGate.markDestroyed(); return; }
        bootGate.tryCommitSuccess(expectedEpoch, this::showNative, this::handle);
    }

    private int enterSetupUi(boolean quick) {
        int epoch = bootGate.beginSetup();
        mountFirstRunView(quick);
        return epoch;
    }

    @Override protected void onDestroy() {
        DeviceTools.revokeAllLeases("exit");
        if (!backupRecoveryInFlight) PageConsent.visible(this, false);
        bootGate.markDestroyed();
        detachFirstRunView();
        teardownNativeShell();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
    private java.util.function.Consumer<String> myOnBoot;
    private Runnable mySquat;

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (code == 1) { syncAllFilesAccess(); boot(); }   // 没给也照样跑：工作区退回私有目录
        else if (code == 2 && bootGate.isBooted()) askAllFiles();   // 通知权限问完，接着问共享存储（两个系统框别叠在一起）
        else if (code == 3) { syncAllFilesAccess(); if (visible && p0Shell != null) p0Shell.onHostResume(); }
    }

    private boolean askedNotifySession = false;

    static boolean shouldRequestNotifyPerm(int sdkInt, int targetSdk, boolean granted, boolean askedSession, boolean askedPref) {
        return sdkInt >= 33 && targetSdk >= 33 && !granted && !askedSession && !askedPref;
    }

    /** 首装下载开始前前置请求通知权限（不阻断首装流程，避免切后台时前台服务和进度通知被吞） */
    private void preRequestNotifyPerm() {
        if (isFinishing() || isDestroyed()) return;
        SharedPreferences sp = getSharedPreferences("ui", MODE_PRIVATE);
        boolean granted = Build.VERSION.SDK_INT < 33
            || checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        if (shouldRequestNotifyPerm(Build.VERSION.SDK_INT, getApplicationInfo().targetSdkVersion,
                granted, askedNotifySession, sp.getBoolean("askedNotifyPerm", false))) {
            try {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);
                askedNotifySession = true;
                sp.edit().putBoolean("askedNotifyPerm", true).apply();
            } catch (RuntimeException ignored) { /* 窗口尚未就绪时延后到 askPerms 再问 */ }
        }
    }

    /**
     * 装在分身 / 第二空间 / 安全文件夹 / 工作资料里：私有目录是 /data/user/<N>/ha.chi.neo，
     * 比等长改写的 21 字节长，工具链里写死的 /data/data/ha.chi.neo 又指向主用户、跨用户被拒，跑不起来。
     * files/.force-secondary-user 存在时也当成这种情况（调试界面用）。
     */
    static boolean secondaryUser(Context c) {
        String fp = c.getFilesDir().getAbsolutePath();
        return android.os.Process.myUid() / 100000 != 0
            || !(fp.startsWith("/data/user/0/") || fp.startsWith("/data/data/"))
            || new File(c.getFilesDir(), ".force-secondary-user").exists();
    }

    private void boot() {
        if (secondaryUser(this)) {
            say(Tr.f("✗ {0} 只能装在手机的主空间里。", EngineMeta.currentAppLabel()));
            say(Tr.f("分身、第二空间、安全文件夹、工作资料里的应用目录路径不同，开发工具包跑不起来（Termux 也有同样的限制）。请卸载这里的 {0}，在主空间安装。", EngineMeta.currentAppLabel()));
            ui.post(() -> { if (!isDestroyed() && firstRunView != null) firstRunView.showFailureActions(false, true); });
            return;
        }
        final int setupEpoch = bootGate.beginSetup();
        if (setupEpoch <= 0) return;
        // 首装下载开始前（API 33+ 且未授权、未在本会话/历史请求过）前置请求通知权限，不阻断安装线程
        if (!env.devkitReady()) preRequestNotifyPerm();
        // 先起前台服务再干活：安装要下载几百 MB，期间用户一切走，
        // 没有前台服务的进程几秒内就会被冻结/回收（实测切一下前台下载就断了）。
        GatewayService.start(this);
        new Thread(() -> {
            try {
                Installer.Progress bootProgress = new Installer.Progress() {
                    public void step(String m) { say(m); }
                    public void bytes(long d, long t) { progress(d, t); }
                };
                Installer ins = new Installer(env, bootProgress);
                // 上次换工具包被打断（APK 升级重启、进程被杀）：先收拾到一致状态，再判断装没装好。
                // 只在真有残局时才停网关：界面被系统回收后重新打开也会走到这里，那时网关可能正在跑任务，
                // 无条件停一下就把用户的任务杀了。正在替换工具包（另一个界面实例发起的）时也别插手
                Updater upd0 = Updater.get(this);
                if (!upd0.devkitMoving() && ins.needsRecovery()) {
                    GatewayService.pause(true);
                    try {
                        if (ins.recover()) {
                            say(Tr.t("✓ 开发工具包已恢复到一致状态"));
                            Ledger.add(env, "recover", true, ins.recovered != null ? ins.recovered : Tr.t("收拾了上次中断留下的目录"), null);
                        }
                    } catch (Exception e) {
                        Ledger.add(env, "recover", false, Tr.t("启动时恢复失败：") + e.getMessage(), null);
                        throw e;
                    } finally { GatewayService.pause(false); }
                }
                Updater.get(this).dropStagedIfInstalled();
                Updater.get(this).dropStagedIfOutdated();
                ins.dropTrash();                  // 卸载删到一半被打断的残骸
                // 界面与网关先部署：0.6.7 起 first-run 的 bash 预加载的 exec-shim-bionic 在 APK 原生库目录里，不再依赖这一步；先部署照旧无害
                deployAssets();
                if (!env.devkitReady()) {
                    installFirstDevkit(ins);
                    say(Tr.t("✓ 开发工具包就绪"));
                    Ledger.add(env, "install", true, Tr.t("首次安装开发工具包"), null);
                    // 旧版在首装期间可能已经按「全部模块」下好了一份同版本的更新：装好以后它就是多余的，别在下面被当成更新装上
                    Updater.get(this).dropStagedIfInstalled();
                    Updater.get(this).dropStagedIfOutdated();
                }
                if (CodexFirstRunHelper.isCodexEngine()) {
                    if (!CodexFirstRunHelper.isCodexUninstalled(env) && CodexFirstRunHelper.ensureCodexInstalled(env, ins, bootProgress)) {
                        say(Tr.t("✓ Codex CLI 就绪"));
                    }
                } else if (!env.claudeReady() && !env.claudeOff()) {      // 用户自己卸的不装回，等他在设置里选版本
                    Updater u0 = Updater.get(this);
                    ins.installClaude(new File(env.app, "scripts/install-agy.sh"), u0.pinned() ? u0.pinVer() : "latest".equals(u0.channel()) ? "latest" : "stable");
                    say(Tr.t("✓ Antigravity CLI (agy) 就绪"));
                }
                // 上次自动下好的工具包更新：趁现在（刚打开、没有任务）装上
                Updater upd = Updater.get(this);
                upd.dropStagedIfInstalled();
                upd.dropStagedIfOutdated();
                if (!GatewayService.migratingDevkit && upd.auto() && upd.devkitStaged()) {
                    // 先等网关答话再问它忙不忙：刚起的网关回话慢，读超时会被当成「忙」，更新就一直装不上
                    for (int i = 0; i < 40 && !Updater.pingGateway(); i++) Thread.sleep(250);
                    if (!Updater.gatewayBusy()) {
                        say(Tr.t("安装已下载的开发工具包更新…"));
                        try {
                            if (upd.applyDevkit(ins, false)) say(Tr.t("✓ 开发工具包已更新"));
                        } catch (Exception e) {
                            if (!env.devkitReady()) throw e;
                            android.util.Log.w("hachineo-setup", "启动时更新工具包未完成，继续使用当前版本", e);
                            say("⚠ " + humanize(e));
                        }
                    } else say(Tr.t("开发工具包更新已下载；有任务在跑，等空闲时再装（也可在设置页手动装）"));
                }
                askBatteryExemption();
                say(Tr.t("等待网关…"));
                int wr = waitGateway(true);
                if (wr == WAIT_BLOCKED) { if (GatewayService.gwBlocked != null) say("✗ " + GatewayService.gwBlocked); ui.post(() -> { if (!isDestroyed() && firstRunView != null) firstRunView.showFailureActions(true, true); }); return; }
                ui.post(() -> commitSetupSuccess(setupEpoch));
                // 后台快速自检：只看文件在不在，缺了就提示修复
                if (!upd.devkitMoving() && !upd.devkitStaged()) upd.verifyAsync(false);
            } catch (Exception e) {
                android.util.Log.e("hachineo-setup", "安装失败", e);
                say("✗ " + humanize(e));
                say(Tr.t("（下载过的部分都留着。处理好之后点「重试」，会从这一步接着来）"));
                ui.post(() -> { if (!isDestroyed() && firstRunView != null) firstRunView.showFailureActions(true, true); });
            }
        }, "boot").start();
    }

    /** 安装失败的原因用人话说：原始异常常是一串英文，用户看不出该干什么（原文仍进 logcat） */
    static String humanize(Throwable e) {
        String raw = String.valueOf(e.getMessage());
        for (Throwable c = e; c != null; c = c.getCause()) {
            String m = String.valueOf(c.getMessage());
            if (c instanceof Installer.NoSpace) return m;
            if (m.contains("ENOSPC") || m.contains("No space left")) return Tr.t("存储空间不够，写到一半满了。清理出 3 GB 左右的空间后点「重试」。");
            if (c instanceof java.net.UnknownHostException)
                return Tr.t("连不上网络（找不到服务器）。检查 Wi-Fi / 移动数据是否能上网；开着 VPN 或代理的话，试试关掉或换个节点。");
            if (c instanceof java.net.SocketTimeoutException || c instanceof java.net.ConnectException || c instanceof javax.net.ssl.SSLException
                || m.contains("unexpected end of stream") || m.contains("Connection reset"))
                return Tr.f("网络不稳，下载中断了（{0}）。换个网络或稍后点「重试」，已下载的部分会接着续传。", c.getClass().getSimpleName());
            if (m.contains("sha256"))
                return Tr.t("下载的文件没通过校验（可能被网络或代理改了内容），坏的那份已经删掉。点「重试」会重新下载。");
            if (m.contains("HTTP 403") || m.contains("HTTP 429"))
                return Tr.f("下载服务器暂时拒绝了请求（{0}），多半是访问太频繁。过几分钟再点「重试」。", m);
        }
        return raw;
    }

    /** 原生确认弹窗不依赖 WebView：在 boot / 替换工具包（booted=false）期间收到也必须立即处理，避免工作线程等 Priv.confirm 与 onNewIntent 死锁 */
    static boolean immediateWhileBooting(String action) {
        return ACTION_PRIV_OK.equals(action) || ACTION_CONSENT.equals(action) || ACTION_A11Y_OK.equals(action);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (backupRecoveryInFlight) { bootGate.setInitialPending(i); return; }   // 保留等待期间最新动作，不能被最初启动 Intent 覆盖
        if (bootGate.onIncomingIntent(i, it -> immediateWhileBooting(it == null ? null : it.getAction()))) {
            handle(i);
        }
    }

    /** 帧率心跳：小米上应用自己的帧率靠广播告诉 PowerKeeper；它重启或名单被重置后，靠这里补回来 */
    private final Runnable fpsBeat = new Runnable() {
        @Override public void run() { FrameRate.apply(MainActivity.this); ui.postDelayed(this, 30000); }
    };

    @Override protected void onResume() {
        super.onResume();
        if (backupRecoveryInFlight) { backupRecoveryResumed = true; return; }
        resumeAfterBackupRecovery();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !backupRecoveryInFlight) FrameRate.apply(this);
    }

    private void resumeAfterBackupRecovery() {
        visible = true;
        SplitPairingHost.onResume(this); PageConsent.onActivityResume(this); applyLandBars(); Battery.foreground(true); FrameRate.apply(this);
        // 在后台从常驻通知点了「停止」、界面还活着：回来时把网关服务拉起来（审查 #105 06-007）
        if (bootGate.isBooted() && !GatewayService.serviceUp()) GatewayService.start(this);
        syncAllFilesAccess();
        CodexAnonStats.maybePingAsync(this);
        if (p0Shell != null) p0Shell.onHostResume();
        Consent.runNext(this);   // 上次排着的锁屏签名（界面当时正在关、没问成）
        if (visible && p0Shell != null) {
            if (pendingPermsAfterResume) askPerms();
            if (pendingWhatsNewAfterResume) maybeShowWhatsNew();
        }
        ui.removeCallbacks(fpsBeat); ui.postDelayed(fpsBeat, 30000);
        getSystemService(android.app.NotificationManager.class).cancel(41);    // Priv.toFront 的「点此回来」
        Notify.get(this).onForeground();         // 确认卡就在眼前，通知撤掉
    }

    private boolean hasExternalStorageAccess() {
        return ha.chi.neo.ui.model.WorkspaceFiles.hasFullExternalStorageAccess(
            Build.VERSION.SDK_INT, getApplicationInfo().targetSdkVersion,
            Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager(),
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED);
    }

    private void syncAllFilesAccess() {
        boolean now = hasExternalStorageAccess(), wasPending = pendingAllFilesGrant;
        boolean grantedNow = MainActivityDialogHelper.didAllFilesBecomeGranted(allFilesKnown, lastAllFilesGranted, now);
        allFilesKnown = true; lastAllFilesGranted = now; pendingAllFilesGrant = false;
        if (grantedNow || (wasPending && now)) {
            if (env != null) env.shared();
            if (!bootGate.isBooted()) return;
            if (env != null && new File(env.home, ".run-active").exists()) { pendingAllFilesGrant = true; return; }
            NativeHostBridge.markGatewayRestarting(); GatewayService.restart(this);
        }
    }

    @Override protected void onPause() {
        if (backupRecoveryInFlight) { backupRecoveryResumed = false; super.onPause(); return; }
        ui.removeCallbacks(fpsBeat); Battery.foreground(false); super.onPause();
        // 分屏 / 自由窗口里换个窗口点一下也会走到 onPause，可聊天还看得见：不算到后台，也不补发通知
        // （0.6.10 审计 200-13-07）。真正看不见了由 onStop 收尾。
        if (!isInMultiWindowMode()) { visible = false; Notify.get(this).onBackground(); }
    }

    @Override protected void onStop() {
        if (backupRecoveryInFlight) { backupRecoveryResumed = false; super.onStop(); return; }
        PageConsent.onLeaveOrStop(this);
        super.onStop();
        SplitPairingHost.onStop(this);
        // 分屏里被整个切走 / 熄屏时 onPause 没记过账，这里补上；转屏重建不算到后台
        boolean was = visible;
        visible = false;
        if (p0Shell != null && !isChangingConfigurations()) p0Shell.onHostStop();
        if (!isChangingConfigurations()) DeviceTools.revokeAllLeases("background");
        if (was && !isChangingConfigurations()) Notify.get(this).onBackground();   // 还有没答的确认：现在补发通知
    }

    // ── 外观：界面定浅 / 深，系统夜间模式由 NativeTheme 跟随 ──
    /** 界面里选的外观：theme prefs 每次定下来都存一份；没存过（第一次装）= 跟随系统 */
    private boolean uiDark() { return ha.chi.neo.ui.theme.UiPaletteCompat.night(this); }
    /** 安卓 13+：下一次启动的启动画面按界面里选的外观上色（选「跟随系统」就交还系统）。系统记住这个选择，进程没起来时也生效 */
    private void syncSplash() {
        if (Build.VERSION.SDK_INT < 33) return;
        String p = getSharedPreferences("ui", MODE_PRIVATE).getString("theme", "auto");
        int id = "auto".equals(p) ? 0 : getResources().getIdentifier("dark".equals(p) ? "LaunchDark" : "LaunchLight", "style", getPackageName());
        try { getSplashScreen().setSplashScreenTheme(id); } catch (Exception ignored) {}
    }
    /** 状态栏 / 导航栏跟着界面换色；浅色时图标改深色 */
    void applyBars(boolean dark) {
        android.view.Window w = getWindow();
        int bg = ha.chi.neo.ui.theme.UiPaletteCompat.pal(this, dark, "bg");
        // 状态栏保持透明（见 edgeToEdge），只换图标深浅；安卓 11+ 导航栏也透明，页面底色透上来
        if (android.os.Build.VERSION.SDK_INT < 30) w.setNavigationBarColor(bg);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            int m = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                  | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            android.view.WindowInsetsController c = w.getInsetsController();
            if (c != null) c.setSystemBarsAppearance(dark ? 0 : m, m);
        } else {
            View d = w.getDecorView();
            int f = d.getSystemUiVisibility();
            int m = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            d.setSystemUiVisibility(dark ? f & ~m : f | m);
        }
    }
    /** 手机横屏（高不到 500dp、不在分屏里）藏掉状态栏：370 来高的屏，状态栏要占掉近一成；从顶上下拉可以临时唤出。
     *  其余情况照常显示。藏起来以后系统报的顶部占位变 0，--safe-t 跟着归零，顶栏自己顶上去 */
    private void applyLandBars() {
        if (android.os.Build.VERSION.SDK_INT < 30) return;
        android.content.res.Configuration c = getResources().getConfiguration();
        boolean hide = c.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE && c.screenHeightDp < 500 && !isInMultiWindowMode();
        android.view.WindowInsetsController ic = getWindow().getInsetsController();
        if (ic == null) return;
        if (hide) {
            ic.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            ic.hide(android.view.WindowInsets.Type.statusBars());
        } else ic.show(android.view.WindowInsets.Type.statusBars());
    }
    @Override public void onMultiWindowModeChanged(boolean on, android.content.res.Configuration cfg) {
        super.onMultiWindowModeChanged(on, cfg);
        if (backupRecoveryInFlight) return;
        SplitPairingHost.onMultiWindow(this, on);
        applyLandBars();
        FrameRate.apply(this);
        if (p0Shell != null) p0Shell.onHostConfigChanged();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        if (backupRecoveryInFlight) return;
        applyLandBars();
        FrameRate.apply(this);
        if (firstRunView != null) firstRunView.requestApplyInsets();
        if (p0Shell != null) p0Shell.onHostConfigChanged();
    }

    private void confirmWebDebug() {
        if (isDestroyed()) return;
        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
            .setTitle(Tr.t("打开网页调试？"))
            .setMessage(Tr.f("发现 ~/.webdebug：有人要打开 {0} 界面的网页调试。打开后，连上这台设备的调试工具能看到界面里的一切，包括网关令牌。\n\n不是你自己建的这个文件，就点「取消」，并删掉它。", EngineMeta.currentAppLabel()))
            .setPositiveButton(Tr.t("允许"), (x, w) -> { Consent.grant(this, Consent.WEBDEBUG, "1"); ha.chi.neo.ui.web.ToolPanel.setWebContentsDebuggingDesired(true); })
            .setNegativeButton(Tr.t("取消"), null)
            .create();
        guard(d, android.content.DialogInterface.BUTTON_POSITIVE);
    }

    boolean guardDialog(android.app.AlertDialog d, int... buttons) { return guard(d, buttons); }
    boolean guardBackup(android.app.AlertDialog d) { return guard(d, android.content.DialogInterface.BUTTON_POSITIVE); }

    // ── 敏感确认框：显示期间设备工具不许动屏幕（DeviceTools.call），按钮一秒后才能点、被别的窗口盖住时不收触摸 ──
    private static final java.util.concurrent.atomic.AtomicInteger GUARDED = new java.util.concurrent.atomic.AtomicInteger();
    static boolean guarding() { return GUARDED.get() > 0; }
    private boolean guard(android.app.AlertDialog d, int... buttons) {
        GUARDED.incrementAndGet();
        final boolean[] gone = { false };
        d.setOnShowListener((x) -> {
            for (int b : buttons) {
                android.widget.Button btn = d.getButton(b);
                if (btn == null) continue;
                btn.setFilterTouchesWhenObscured(true);
                btn.setEnabled(false);
                ui.postDelayed(() -> btn.setEnabled(true), 1000);
            }
        });
        d.getWindow().getDecorView().addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(android.view.View v) {}
            @Override public void onViewDetachedFromWindow(android.view.View v) { if (!gone[0]) { gone[0] = true; GUARDED.decrementAndGet(); } }
        });
        try { d.show(); } catch (RuntimeException ex) { if (!gone[0]) { gone[0] = true; GUARDED.decrementAndGet(); } android.util.Log.w("HachiNeo", "确认框弹不出来", ex); return false; }
        return true;
    }

    /** 根据 Priv.dialogKind 生成原生确认框的标题、正文与确认按钮文案（委托 MainActivityDialogHelper，便于单测直接覆盖） */
    static String[] privDialogCopy(String kind, boolean apk, String cmd) {
        return MainActivityDialogHelper.privDialogCopy(kind, apk, cmd);
    }

    /** Priv.ask 等不到回答（超时）时收起对话框 */
    static void dropPriv(String id) { PrivDialogHelper.dropPriv(id); }

    /** 通知或设置页递过来的动作 */
    private void handle(Intent i) {
        String a = i == null ? null : i.getAction();
        if (a == null) return;
        if (Intent.ACTION_SEND.equals(a) || Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            if (bridgeShare != null) bridgeShare.onNewIntent(i);
            return;
        }
        if ((a.startsWith(AppConfig.APP_PKG + ".") || a.startsWith(AppConfig.MAIN_PKG + ".")) && !fromUs(i)) { android.util.Log.w("HachiNeo", "忽略外来的内部动作 " + a); return; }
        if (ACTION_APPLY_DEVKIT.equals(a) || ACTION_UPDATE.equals(a) && "devkit".equals(i.getStringExtra("item"))) applyDevkitUi();
        else if (ACTION_UPDATE.equals(a)) {
            // 通知点进来的安装请求没接住（文件没了、状态对不上）：至少给一句提示，不再静默返回（#123-2）
            org.json.JSONObject r = Updater.get(this).apply(i.getStringExtra("item"), true);
            String msg = r == null ? "" : r.optString("message", "");
            if (r != null && !r.optBoolean("ok", true) && !msg.isEmpty())
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show();
        }
        else if (SplitPairingNotice.ACTION_ACK.equals(a)) SplitPairingNotice.dismiss(this);
        else if (ACTION_SHIZUKU.equals(a)) ShizukuSetup.get(this).activate();
        else if (ACTION_FACTORY_RESET.equals(a)) askFactoryReset();
        else if (ACTION_PRIVATE_BACKUP.equals(a)) PrivateBackup.request(this, i.getStringExtra("mode"));
        else if (ACTION_A11Y_OK.equals(a)) PrivDialogHelper.confirmA11y(this, i.getStringExtra("mode"), i.getBooleanExtra("on", false), i.getStringExtra("pageVisit"));
        else if (ACTION_CONSENT.equals(a)) Consent.runNext(this);
        else if (ACTION_PRIV_OK.equals(a)) PrivDialogHelper.confirmPriv(this, i.getStringExtra("id"), i.getStringExtra("cmd"), i.getStringExtra("who"), i.getBooleanExtra("trust", false), i.getBooleanExtra("sess", false), i.getStringExtra("kind"), "noask".equals(i.getStringExtra("kind")), "apk".equals(i.getStringExtra("kind")));
        else if (Notify.ACTION_OPEN.equals(a)) {
            if (bridgeShare != null) bridgeShare.onNewIntent(i);
        }
    }

    static boolean isOwnAuthority(String authority, String host, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String p = pkg.toLowerCase(java.util.Locale.ROOT);
        if (matchesOwnHost(host, p)) return true;
        if (authority == null || authority.isEmpty()) return false;
        int at = authority.lastIndexOf('@');
        String stripped = at >= 0 ? authority.substring(at + 1) : authority;
        int colon = stripped.indexOf(':');
        if (colon >= 0) stripped = stripped.substring(0, colon);
        return matchesOwnHost(stripped, p);
    }

    private static boolean matchesOwnHost(String h, String pLower) {
        if (h == null || h.isEmpty()) return false;
        String s = h.toLowerCase(java.util.Locale.ROOT);
        return s.equals(pLower) || s.startsWith(pLower + ".");
    }

    // ── 工具包从哪装：GitHub / 本地文件 ──────────────────
    /** 首装：让用户选来源，照着走。本地文件没选就回到选择 */
    private void installFirstDevkit(Installer ins) throws Exception {
        org.json.JSONObject pin = Updater.devkitPin(this);
        if (pin == null || pin.optJSONObject("gz") == null) throw new java.io.IOException(Tr.t("APK 里的工具包清单坏了"));
        String file = pin.getJSONObject("gz").getString("file"), base = pin.getString("base");
        String gh = base + file;
        while (true) {
            String c = chooseDevkitSource(pin);
            if ("github".equals(c)) {
                // 模块化工具包（钉子里有 modules.json）：取清单、按钉子核 sha256，让用户勾模块，再按块装
                org.json.JSONObject pm = pin.optJSONObject("modules");
                if (pm != null) {
                    String mf = pm.optString("file", "modules.json"), mgh = base + mf;
                    File mj = ins.download(mgh, (String) null, new File(env.files, mf), pm.optLong("bytes"), pm.optString("sha256"));
                    byte[] bytes = java.nio.file.Files.readAllBytes(mj.toPath());
                    java.util.List<String> want = chooseModules(new org.json.JSONObject(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)));
                    ins.installModules(bytes, want, base, pin.getJSONObject("gz").getString("sha256"), false);
                    mj.delete();
                    return;
                }
                File gz = ins.downloadDevkit(pin, gh, null);
                ins.installDevkit(gz.getPath());
                gz.delete();      // 解完就删，腾出 650 MB
                return;
            }
            Uri uri = pickDevkitBlocking();
            if (uri == null) { say(Tr.t("没选文件")); continue; }
            if (installLocal(ins, uri, false)) return;
        }
    }

    /** 在安装页上摆出来源选择，等用户点一个。返回 github / local */
    private String chooseDevkitSource(org.json.JSONObject pin) throws InterruptedException {
        final String[] pick = {null};
        CountDownLatch done = new CountDownLatch(1);
        SharedPreferences sp = getSharedPreferences("ui", MODE_PRIVATE);
        String last = sp.getString("devkitSrc", "");
        org.json.JSONObject gz = pin.optJSONObject("gz");
        File part = new File(env.files, (gz != null ? gz.optString("file") : "") + ".part");
        ui.post(() -> {
            if (isDestroyed() || firstRunView == null) return;
            firstRunView.showSourceChooser(pin, part, last, uiDark(), choice -> {
                if (pick[0] != null) return;
                pick[0] = choice;
                sp.edit().putString("devkitSrc", choice).apply();
                done.countDown();
            });
        });
        awaitAlive(done);
        return pick[0];
    }

    /** 首装默认勾上的模块：Claude 写代码最常用的两样。其余按需在扩展页加装 */
    static final java.util.Set<String> DEFAULT_MODULES = new java.util.HashSet<>(java.util.Arrays.asList("cli", "build"));

    /** 首装勾选表：基础必装（灰着），共享运行库按勾选自动带上；底下实时算合计下载 / 占用。返回勾上的模块 id */
    private java.util.List<String> chooseModules(org.json.JSONObject mj) throws Exception {
        final java.util.List<String> out = new java.util.ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        ui.post(() -> {
            if (isDestroyed() || firstRunView == null) return;
            firstRunView.showModuleChooser(mj, DEFAULT_MODULES, uiDark(), selected -> {
                if (done.getCount() == 0) return;
                out.addAll(selected);
                done.countDown();
            });
        });
        awaitAlive(done);
        return out;
    }

    private static Intent devkitPickIntent() {
        return new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
    }

    /** 首装：弹系统文件选择器并等它回来；没选返回 null */
    private Uri pickDevkitBlocking() throws InterruptedException {
        CountDownLatch l = new CountDownLatch(1);
        picked = null;
        pickWait = l;
        ui.post(() -> {
            try { startActivityForResult(devkitPickIntent(), REQ_DEVKIT); }
            catch (Exception e) { say("✗ " + e.getMessage()); l.countDown(); }
        });
        try { awaitAlive(l); } finally { pickWait = null; }
        return picked;
    }

    private InputStream openUri(Uri u) throws java.io.IOException {
        if ("file".equals(u.getScheme())) return new java.io.FileInputStream(u.getPath());
        InputStream in = getContentResolver().openInputStream(u);
        if (in == null) throw new java.io.IOException(Tr.t("读不了这个文件"));
        return in;
    }

    private long sizeOf(Uri u) {
        if (u == null) return -1;
        if ("file".equals(u.getScheme())) return new File(u.getPath()).length();
        try (android.database.Cursor c = getContentResolver().query(u, new String[]{android.provider.OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) {}
        return -1;
    }

    /** 后台线程里弹一个确认框并等结果 */
    private boolean askBlocking(String msg, String yes) throws InterruptedException {
        final boolean[] ok = {false};
        CountDownLatch l = new CountDownLatch(1);
        // 和 confirmPriv 一样过 guard：按钮一秒后才能点、被盖住时不收触摸（问的是装不装来源不明的工具包，11-04 报告 A4）
        ui.post(() -> {
            android.app.AlertDialog d = new android.app.AlertDialog.Builder(this).setMessage(msg)
                .setPositiveButton(yes, (x, w) -> ok[0] = true)
                .setNegativeButton(Tr.t("取消"), null)
                .setOnDismissListener(x -> l.countDown()).create();
            if (!guard(d, android.content.DialogInterface.BUTTON_POSITIVE)) l.countDown();
        });
        awaitAlive(l);
        return ok[0];
    }

    /**
     * 本地工具包：先读一遍算 sha256、对照已发布的清单认身份；认不出就明说风险、让用户决定；认出来但不兼容就不装。
     * 第二遍解包时再按清单的 tar sha256 边解边核，两遍之间文件被换掉也会被拦下。
     * @param replacing true = 更新卡片发起、替换已装的（要停网关）；false = 首装
     * @return false = 用户取消
     */
    private boolean installLocal(Installer ins, Uri uri, boolean replacing) throws Exception {
        Updater upd = Updater.get(this);
        long total = sizeOf(uri);
        Installer.Source src = () -> openUri(uri);
        String[] scan = ins.scanLocal(src, total);
        say("sha256 " + scan[0]);
        say(Tr.t("对照已发布的工具包…"));
        org.json.JSONObject id = upd.identifyDevkit(scan[0]);
        if (id == null) {
            if (!askBlocking(Tr.f("这个文件不是已发布的工具包（也可能是现在没网、查不到清单）。\n\nsha256 前 12 位：{0}\n\n只在它是你自己构建的、或者确定来源可靠时才继续：工具包里的程序能读写 {1} 里的一切。", scan[0].substring(0, 12), EngineMeta.currentAppLabel()),
                    Tr.t("仍然安装"))) { say(Tr.t("已取消")); return false; }
            say("⚠ " + Tr.t("没核对上来源，按你的确认继续"));
        } else {
            String why = upd.devkitIncompatible(id);
            if (why != null) throw new java.io.IOException(why);
            say(Tr.f("✓ 是已发布的 {0}", id.optString("tag")));
        }
        boolean gzip = "gz".equals(scan[1]);
        if (replacing) upd.applyLocalDevkit(ins, src, total, gzip, scan[0], id);
        else ins.installDevkit(src.open(), total, gzip, id != null ? id.optString("base") : "",
            id != null && !id.optString("sha256").isEmpty() ? id.optString("sha256") : scan[0], id != null ? id.optString("tarSha256", null) : null);
        return true;
    }

    /** 更新卡片的「从本地文件安装」：选好文件后切到进度页，认身份、替换，装完回到界面 */
    private void applyLocalDevkitUi(Uri uri) {
        Updater upd = Updater.get(this);
        if (!DEVKIT_APPLYING.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                if (Updater.gatewayBusy() || upd.devkitMoving()) {
                    ui.post(() -> android.widget.Toast.makeText(this, Tr.t("有任务正在跑，等它结束再更新开发工具包"), android.widget.Toast.LENGTH_LONG).show());
                    return;
                }
                final int[] setupEpoch = { -1 };
                CountDownLatch shown = new CountDownLatch(1);
                ui.post(() -> {
                    if (!isDestroyed()) {
                        teardownNativeShell();
                        setupEpoch[0] = enterSetupUi(false);
                    }
                    shown.countDown();
                });
                try {
                    if (!awaitShown(shown) || setupEpoch[0] <= 0) return;
                    say(Tr.t("从本地文件安装开发工具包…"));
                    boolean done = installLocal(new Installer(env, new Installer.Progress() {
                        public void step(String m) { say(m); }
                        public void bytes(long d, long t) { progress(d, t); }
                    }), uri, true);
                    if (done) say(Tr.t("✓ 开发工具包已更新，等待网关…"));
                } catch (Exception e) {
                    say("✗ " + e.getMessage());
                    say(Tr.t("（旧的工具包已经不在了的话，划掉应用重新打开会重新安装）"));
                    try { Thread.sleep(4000); } catch (InterruptedException ignored) {}
                }
                try { waitGateway(true); } catch (InterruptedException ignored) {}
                final int epoch = setupEpoch[0];
                ui.post(() -> commitSetupSuccess(epoch));
            } finally { DEVKIT_APPLYING.set(false); }
        }, "devkit-local").start();
    }

    /** 设置页「从本地文件安装开发工具包」入口（由 NativeSettingsOverlay -> NativeHostBridge 调入） */
    void requestPickDevkitFromUi() {
        ui.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            pickWait = null;
            try { startActivityForResult(devkitPickIntent(), REQ_DEVKIT); }
            catch (Exception ignored) { /* 无可用文档选择器时忽略 */ }
        });
    }

    /** 设置页「卸载」入口（严格白名单：devkit / claude / agy / codex） */
    void requestUninstallFromUi(String item) {
        if ("devkit".equals(item) || "claude".equals(item) || "agy".equals(item) || "codex".equals(item)) {
            uninstallUi(item);
        }
    }

    /** 同步主题偏好到闪屏、Activity 主题与系统栏 */
    void syncThemePrefs() {
        Runnable task = () -> {
            if (isFinishing() || isDestroyed()) return;
            syncSplash();
            boolean dark = uiDark();
            setTheme(dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
            applyBars(dark);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) task.run();
        else ui.post(task);
    }

    /**
     * 卸载开发工具包 / Claude Code（设置页，确认框页面里弹过了）。会话、工作区、登录、设置都在 home 里，不动。
     * · 工具包：网关靠里面的 node 跑，卸了只能回首装 —— 切回安装页、停网关、删掉，再走一遍启动流程（重选来源和模块）
     * · Claude Code：只删程序、记下「用户卸了」，不自动装回；界面照常用，设置里那一项显示「未安装 · 安装…」，由用户选版本
     */
    private void uninstallUi(String item) {
        new Thread(() -> {
            if (Updater.gatewayBusy() || Updater.get(this).devkitMoving()) {
                toast(Tr.t("有任务正在跑，等它结束再卸载"));
                return;
            }
            Installer ins = new Installer(env, new Installer.Progress() {
                public void step(String m) { say(m); }
                public void bytes(long d, long t) { progress(d, t); }
            });
            if ("claude".equals(item) || "agy".equals(item) || "codex".equals(item)) {
                try {
                    ins.uninstallClaude();
                    Ledger.add(env, "uninstall", true, Tr.f("卸载 {0}", EngineMeta.currentCliLabel()), null);
                    Updater.get(this).claudeRemoved();
                    toast(Tr.f("已卸载 {0}。要用时到 设置 → 更新 里点「安装…」", EngineMeta.currentCliLabel()));
                } catch (Exception e) {
                    Ledger.add(env, "uninstall", false, e.getMessage(), null);
                    toast("✗ " + e.getMessage());
                }
                return;
            }
            if (!DEVKIT_APPLYING.compareAndSet(false, true)) {
                toast(Tr.t("有任务正在跑，等它结束再卸载"));
                return;
            }
            try {
                CountDownLatch shown = new CountDownLatch(1);
                ui.post(() -> {
                    if (!isDestroyed()) {
                        teardownNativeShell();
                        enterSetupUi(false);
                    }
                    shown.countDown();
                });
                try {
                    if (!awaitShown(shown)) return;
                    say(Tr.t("卸载开发工具包…"));
                    GatewayService.pause(true);
                    try { ins.uninstallDevkit(); Updater.get(this).clearDevkitRepairGuard(); }
                    finally { GatewayService.pause(false); }
                    Ledger.add(env, "uninstall", true, Tr.t("卸载开发工具包"), null);
                    say(Tr.t("✓ 已卸载。接下来重新安装开发工具包："));
                } catch (Exception e) {
                    Ledger.add(env, "uninstall", false, e.getMessage(), null);
                    say("✗ " + e.getMessage());
                }
                ui.post(() -> { if (!isDestroyed()) boot(); });
            } finally { DEVKIT_APPLYING.set(false); }
        }, "uninstall").start();
    }

    /** 等进度页换上来。界面在这之前被销毁的话（onDestroy 清掉了还没执行的 post），永远等不到：
     *  不再干等，返回 false 让调用的放弃（DeepSeek 复核 b7 高-1：以前 DEVKIT_APPLYING 会永久卡在 true） */
    /** boot 线程等界面上的选择：界面没了就别干等（onDestroy 会清掉还没执行的 post，倒数永远不会到），抛出去让这条线程结束（11-04 报告 A4） */
    private void awaitAlive(CountDownLatch l) throws InterruptedException {
        while (!l.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) if (isDestroyed()) throw new InterruptedException("界面已关闭");
    }
    private boolean awaitShown(CountDownLatch l) throws InterruptedException {
        while (!l.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) if (isDestroyed()) return false;
        return true;
    }

    private void toast(String m) { ui.post(() -> android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_LONG).show()); }

    /** 替换工具包：网关要停，界面切回进度页，装完再回来 */
    // 已经在替换了：再来的请求（连点「安装」、两条 Priv 连接）不另起一份（审查 #105 05-007）
    private static final java.util.concurrent.atomic.AtomicBoolean DEVKIT_APPLYING = new java.util.concurrent.atomic.AtomicBoolean();
    private void applyDevkitUi() {
        Updater upd = Updater.get(this);
        if (!upd.devkitStaged()) { upd.apply("devkit", true); return; }     // 还没下：先下，下完会再走到这里
        if (!DEVKIT_APPLYING.compareAndSet(false, true)) return;
        new Thread(() -> { try { applyDevkitRun(upd); } finally { DEVKIT_APPLYING.set(false); } }, "devkit-apply").start();
    }
    private void applyDevkitRun(Updater upd) {
        if (Updater.gatewayBusy()) {
            upd.cancelDevkitLaunch();
            ui.post(() -> android.widget.Toast.makeText(this, Tr.t("有任务正在跑，等它结束再更新开发工具包"), android.widget.Toast.LENGTH_LONG).show());
            return;
        }
        final int[] setupEpoch = { -1 };
        CountDownLatch shown = new CountDownLatch(1);
        ui.post(() -> {
            if (!isDestroyed()) {
                teardownNativeShell();
                setupEpoch[0] = enterSetupUi(false);
            }
            shown.countDown();
        });
        try {
            if (!awaitShown(shown) || setupEpoch[0] <= 0) { upd.cancelDevkitLaunch(); return; }
            say(Tr.t("更新开发工具包…"));
            upd.applyDevkit(new Installer(env, new Installer.Progress() {
                public void step(String m) { say(m); }
                public void bytes(long d, long t) { progress(d, t); }
            }));
            say(Tr.t("✓ 开发工具包已更新，等待网关…"));
        } catch (Exception e) {
            say("✗ " + e.getMessage());
            say(Tr.t("（旧的工具包已经不在了的话，划掉应用重新打开会重新安装）"));
        }
        try { waitGateway(true); } catch (InterruptedException ignored) {}
        final int epoch = setupEpoch[0];
        ui.post(() -> commitSetupSuccess(epoch));
    }

    static final long WAIT_GATEWAY_TIMEOUT_MS = GatewayWaitLoop.WAIT_GATEWAY_TIMEOUT_MS;
    static final int WAIT_READY = GatewayWaitLoop.WAIT_READY, WAIT_BLOCKED = GatewayWaitLoop.WAIT_BLOCKED,
        WAIT_DESTROYED = GatewayWaitLoop.WAIT_DESTROYED, WAIT_TIMEOUT = GatewayWaitLoop.WAIT_TIMEOUT;

    /** 真实等待网关循环（供旧单测注入时钟/探活/取回进度；取回运行库期间暂停超时计时） */
    static int runGatewayWaitLoop(
        boolean show,
        java.util.function.LongSupplier clockMs,
        java.util.function.BooleanSupplier destroyed,
        java.util.function.BooleanSupplier pingOk,
        java.util.function.Supplier<String> blockedReason,
        java.util.function.Supplier<String> fetchStep,
        java.util.function.LongSupplier fetchDone,
        java.util.function.LongSupplier fetchTotal,
        java.util.function.Consumer<String> onSay,
        java.util.function.BiConsumer<Long, Long> onProgress,
        Runnable onSleep
    ) throws InterruptedException {
        return GatewayWaitLoop.run(show, clockMs, destroyed, pingOk, blockedReason,
            () -> false, () -> 0L, fetchStep, fetchDone, fetchTotal, onSay, onProgress, onSleep);
    }

    /** 真实等待网关循环（含跨包工具包迁移态与心跳安全上限，迁移期间暂停/重置 60s 超时并展示实时进度） */
    static int runGatewayWaitLoop(
        boolean show,
        java.util.function.LongSupplier clockMs,
        java.util.function.BooleanSupplier destroyed,
        java.util.function.BooleanSupplier pingOk,
        java.util.function.Supplier<String> blockedReason,
        java.util.function.BooleanSupplier migrating,
        java.util.function.LongSupplier migrateHeartbeatMs,
        java.util.function.Supplier<String> fetchStep,
        java.util.function.LongSupplier fetchDone,
        java.util.function.LongSupplier fetchTotal,
        java.util.function.Consumer<String> onSay,
        java.util.function.BiConsumer<Long, Long> onProgress,
        Runnable onSleep
    ) throws InterruptedException {
        return GatewayWaitLoop.run(show, clockMs, destroyed, pingOk, blockedReason,
            migrating, migrateHeartbeatMs, fetchStep, fetchDone, fetchTotal, onSay, onProgress, onSleep);
    }

    /** 等网关答话，最多约 60 秒。联网取回运行库或跨包迁移工具包期间暂停超时并透传实时进度（带迁移安全上限）。 */
    private int waitGateway(boolean show) throws InterruptedException {
        final InterruptedException[] sleepErr = { null };
        final GatewayStatusProbe.Tracker probeTracker = new GatewayStatusProbe.Tracker();
        int res = runGatewayWaitLoop(
            show,
            android.os.SystemClock::elapsedRealtime,
            this::isDestroyed,
            () -> ping(probeTracker),
            () -> probeTracker.blockedReason() != null ? probeTracker.blockedReason() : GatewayService.gwBlocked,
            () -> GatewayService.migratingDevkit,
            () -> GatewayService.devkitMigrateHeartbeatMs,
            () -> GatewayService.gwFetchStep,
            () -> GatewayService.gwFetchDone,
            () -> GatewayService.gwFetchTotal,
            this::say,
            this::progress,
            () -> {
                try { Thread.sleep(500); }
                catch (InterruptedException ie) {
                    sleepErr[0] = ie;
                    Thread.currentThread().interrupt();
                }
            }
        );
        if (sleepErr[0] != null) throw sleepErr[0];
        return res;
    }

    /** assets/app → files/app。经 AppFiles.ensureSynced 加锁原子核对，避免与 GatewayService.spawnGateway 并发升级时双铺或误报篡改（A-09） */
    private void deployAssets() throws Exception {
        AppFiles.SyncResult res = AppFiles.ensureSynced(this, env, false,
            () -> GatewayService.pause(true),
            () -> {
                // 守护线程若恰好在 pause 前一刻已经在拉 node，这里再杀一次，保证起来的一定是新文件。
                // 必须用 pauseKick：pause(true) 是引用计数，再调一次却没有配对的 pause(false) 会让网关永远停在暂停里
                GatewayService.pauseKick();
                GatewayService.pause(false);
            });
        if (res.kind == AppFiles.SyncResult.RESTORED) {
            say(Tr.t("界面与网关的文件被改动过，已按安装包还原"));
        } else if (res.kind == AppFiles.SyncResult.FIRST_INSTALL || res.kind == AppFiles.SyncResult.UPDATED) {
            say(Tr.t("部署界面与网关 ") + (res.detail == null ? "" : res.detail));
        }
    }

    /** 电池优化会在锁屏后冻结我们 —— 只问一次，用户拒绝就不再打扰 */
    @SuppressLint("BatteryLife")
    private void askBatteryExemption() {
        PowerManager pm = getSystemService(PowerManager.class);
        SharedPreferences sp = getSharedPreferences("ui", MODE_PRIVATE);
        if (pm.isIgnoringBatteryOptimizations(getPackageName()) || sp.getBoolean("askedBattery", false)) return;
        ui.post(() -> {
            // 界面在前台、真弹出来了才记「问过」：后台起 Activity 会被系统拦（36 包更严），以前先记后弹，被拦一次就永远不再问（11-04 报告 A4）
            if (!visible || isFinishing() || isDestroyed()) return;
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
                sp.edit().putBoolean("askedBattery", true).apply();
            } catch (Exception ignored) {}
        });
    }

    /**
     * 通知被关时引导去设置页开。targetSdk 28 的应用不能自己弹通知权限框（requestPermissions 会被系统直接忽略），
     * 本该由系统在"界面在前台时建第一个通知渠道"那一刻代问 —— 但我们的渠道由前台服务建，常常错过时机，
     * 之后系统就再也不问，通知被整个屏蔽（实测 Android 14：发了 15 条、显示 0 条）。只问一次。
     */
    private void askPerms() {
        if (!MainActivityDialogHelper.canShowUi(this, visible)) {
            pendingPermsAfterResume = true;
            return;
        }
        pendingPermsAfterResume = false;
        if (!askNotifications()) askAllFiles();
    }

    /** @return 这次弹了东西（或因窗口不可用已挂起，不再继续叠加弹窗） */
    private boolean askNotifications() {
        if (!MainActivityDialogHelper.canShowUi(this, visible)) {
            pendingPermsAfterResume = true;
            return true;
        }
        android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
        SharedPreferences sp = getSharedPreferences("ui", MODE_PRIVATE);
        boolean granted = Build.VERSION.SDK_INT < 33
            || checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        // targetSdk ≥ 33 的包可以直接弹系统的通知权限框（28 的包不行，见上）
        if (shouldRequestNotifyPerm(Build.VERSION.SDK_INT, getApplicationInfo().targetSdkVersion,
                granted, askedNotifySession, sp.getBoolean("askedNotifyPerm", false))) {
            try {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);
                askedNotifySession = true;
                sp.edit().putBoolean("askedNotifyPerm", true).apply();
            } catch (RuntimeException e) { pendingPermsAfterResume = true; }
            return true;
        }
        // 本会话已经请求过系统通知权限（如首装前置弹窗），不再立刻弹引导框骚扰用户
        if (askedNotifySession) return false;
        if (nm.areNotificationsEnabled() || sp.getBoolean("askedNotifySettings", false)) return false;
        if (MainActivityDialogHelper.showNotifySettingsDialog(this)) sp.edit().putBoolean("askedNotifySettings", true).apply();
        else pendingPermsAfterResume = true;
        return true;
    }

    /**
     * targetSdk ≥ 30：共享目录 /sdcard/hachineo（交付 APK、截图、本地工具包）要「所有文件访问」。
     * 问一次，带去系统设置页（Shizuku 授权了也不代为打开，见下）。给了以后自动重启网关刷新 CCAPP_SHARED
     */
    private boolean pendingAllFilesGrant;
    private void askAllFiles() {
        if (getApplicationInfo().targetSdkVersion < 30 || Build.VERSION.SDK_INT < 30 || android.os.Environment.isExternalStorageManager()) return;
        SharedPreferences sp = getSharedPreferences("ui", MODE_PRIVATE);
        if (sp.getBoolean("askedAllFiles", false)) return;
        if (!MainActivityDialogHelper.canShowUi(this, visible)) {
            pendingPermsAfterResume = true;
            return;
        }
        // Shizuku 授权了也先问（审查 v0.5.9 B2）：以前直接 appops 给，绕过了系统的专用同意界面
        if (MainActivityDialogHelper.showAllFilesDialog(this, () -> pendingAllFilesGrant = true)) {
            sp.edit().putBoolean("askedAllFiles", true).apply();
        } else {
            pendingPermsAfterResume = true;
        }
    }

    private boolean ping(GatewayStatusProbe.Tracker tracker) {
        GatewayStatusProbe.Result res = GatewayStatusProbe.probe(CodexFirstRunHelper.isCodexEngine());
        return tracker.record(res, reason -> GatewayService.gwBlocked = reason);
    }

    // ── 系统栏：铺满窗口，安全区四边避让 ─────────────────────────────
    /** 计算安装/启动页边到边四边内边距：[padLeft, padTop, padRight, padBot]（API 30+ 已由 systemBars|displayCutout 合并；API 28–29 叠加 DisplayCutout） */
    static int[] computeEdgeInsets(int sdkInt, int sysL, int sysT, int sysR, int sysB,
                                   int cutL, int cutT, int cutR, int cutB) {
        int padLeft = sysL, padTop = sysT, padRight = sysR, padBot = sysB;
        if (sdkInt >= 28 && sdkInt < 30) {
            padLeft = Math.max(padLeft, cutL);
            padTop = Math.max(padTop, cutT);
            padRight = Math.max(padRight, cutR);
            padBot = Math.max(padBot, cutB);
        }
        return new int[] { padLeft, padTop, padRight, padBot };
    }

    private void edgeToEdge(View targetRoot) {
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        View d = getWindow().getDecorView();
        int f = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
        // 安卓 11+ 连导航栏底下也画（只是「画到底下」，导航栏照常显示）；导航栏底色透明，三键导航也不另加半透明遮罩
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            f |= View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarContrastEnforced(false);
        }
        d.setSystemUiVisibility(d.getSystemUiVisibility() | f);
        targetRoot.setOnApplyWindowInsetsListener((v, in) -> {
            int sysL, sysT, sysR, sysB, cutL = 0, cutT = 0, cutR = 0, cutB = 0;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sys = in.getInsets(
                    android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
                sysL = sys.left; sysT = sys.top; sysR = sys.right; sysB = sys.bottom;
            } else {
                sysL = in.getSystemWindowInsetLeft();
                sysT = in.getSystemWindowInsetTop();
                sysR = in.getSystemWindowInsetRight();
                sysB = in.getSystemWindowInsetBottom();
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    android.view.DisplayCutout dc = in.getDisplayCutout();
                    if (dc != null) {
                        cutL = dc.getSafeInsetLeft();
                        cutT = dc.getSafeInsetTop();
                        cutR = dc.getSafeInsetRight();
                        cutB = dc.getSafeInsetBottom();
                    }
                }
            }
            int[] res = computeEdgeInsets(android.os.Build.VERSION.SDK_INT, sysL, sysT, sysR, sysB,
                cutL, cutT, cutR, cutB);
            v.setPadding(res[0], res[1], res[2], res[3]);
            return in.consumeSystemWindowInsets();
        });
    }

    // ── 界面：首装引导视图装配（渲染与进度采样归 FirstRunView） ────────
    private void mountFirstRunView(boolean quick) {
        detachFirstRunView();
        boolean dark = uiDark();
        firstRunView = new FirstRunView(this, quick, dark, new FirstRunView.Callbacks() {
            @Override public void onRetry() { boot(); }
            @Override public void onExportDiagnostics() { showDiagnosticsDialog(); }
        });
        View setupRoot = firstRunView.rootView();
        setContentView(setupRoot);
        applyBars(dark);
        // 每次重建 root 都要重新挂系统栏监听：以前只在 onCreate 挂，重试 / 换工具包重建后安全区就不跟着变了（11-04 报告 A4）
        edgeToEdge(setupRoot);
        setupRoot.requestApplyInsets();
    }

    private void showDiagnosticsDialog() {
        MainActivityDialogHelper.showDiagnosticsDialog(this, () -> new Thread(() -> {
            try { Share.send(this, Share.bundleLogs(this), "application/zip"); }
            catch (Exception e) { say(Tr.t("✗ 诊断包没打成：") + e.getMessage()); }
        }, "stuck").start(), this::askFactoryReset);
    }

    private void say(String m) {
        android.util.Log.i("hachineo-setup", m);      // 安装 / 更新出问题时，logcat 里能看到走到了哪一步
        ui.post(() -> {
            if (!isDestroyed() && firstRunView != null) firstRunView.appendLog(m);
        });
    }

    private void progress(long d, long t) {
        FirstRunView fv = firstRunView;
        if (fv == null || fv.isDetached()) return;
        FirstRunView.ProgressTracker.Snapshot snap = fv.sampleProgress(d, t);
        ui.post(() -> {
            if (!isDestroyed() && firstRunView == fv && !fv.isDetached()) fv.applyProgress(snap);
        });
    }

    private void showNative() {
        // 后台线程（首装、替换工具包）收尾时界面可能已经被划掉：别在死掉的界面上重建壳层或抢占回调
        if (isFinishing() || isDestroyed()) return;
        askPerms();
        // 网页调试默认关（延迟至首次按需打开工具 WebView 时生效，冷启动零 Chromium 初始化）；~/.webdebug 需经原生同意对话框且仅当前有效
        boolean wantDbg = new File(env.home, ".webdebug").exists();
        if (!wantDbg) Consent.revoke(this, Consent.WEBDEBUG);
        ha.chi.neo.ui.web.ToolPanel.setWebContentsDebuggingDesired(wantDbg && Consent.on(this, Consent.WEBDEBUG));
        if (wantDbg && !Consent.on(this, Consent.WEBDEBUG)) ui.post(this::confirmWebDebug);
        teardownNativeShell();
        p0Shell = new ha.chi.neo.ui.shell.NativeWorkspaceShell(this);
        if (savedShellState != null) {
            p0Shell.onRestoreInstanceState(savedShellState);
            savedShellState = null;
        }
        setContentView(p0Shell);
        applyBars(uiDark());
        getWindow().setBackgroundDrawable(null);
        detachFirstRunView();
        bridgeShare = new MainBridgeShareHelper(this, ui, this::fromUs, this::guard);
        Env.onBoot = myOnBoot = (v) -> {
            NativeHostBridge.notifyGatewayReady();
            ui.post(() -> {
                dismissGatewayBlocked();
                syncAllFilesAccess();
                if (p0Shell != null) p0Shell.onHostResume();
            });
        };
        GatewayService.onSquat = mySquat = () -> ui.post(this::showGatewayBlockedDialog);
        if (GatewayService.gwBlocked != null) ui.post(this::showGatewayBlockedDialog);
        Thread proveT = new Thread(() -> NativeHostBridge.proveGateway(true), "native-prove");
        proveT.setDaemon(true);
        proveT.start();
        maybeShowWhatsNew();
    }

    private void showGatewayBlockedDialog() {
        if (isFinishing() || isDestroyed()) return;
        if (gatewayBlockedDlg != null && gatewayBlockedDlg.isShowing()) return;
        String why = GatewayService.gwBlocked;
        String msg = why != null ? why : Tr.f("端口 {0} 被别的应用占着，网关起不来。重启手机，或卸载最近装的可疑应用", Env.port());
        gatewayBlockedDlg = MainActivityDialogHelper.showGatewayBlockedDialog(this, msg, () -> new Thread(() -> {
            try { Share.send(this, Share.bundleLogs(this), "application/zip"); }
            catch (Exception e) { toast(Tr.t("✗ 诊断包没打成：") + e.getMessage()); }
        }, "gw-blocked-logs").start(), this::askFactoryReset, d -> { if (gatewayBlockedDlg == d) gatewayBlockedDlg = null; });
    }

    private void dismissGatewayBlocked() {
        android.app.AlertDialog d = gatewayBlockedDlg;
        gatewayBlockedDlg = null;
        if (d != null && d.isShowing()) {
            try { d.dismiss(); }
            catch (Exception ignored) { /* 窗口可能已随宿主销毁 */ }
        }
    }

    private void maybeShowWhatsNew() {
        if (p0Shell == null) return;
        String raw = WhatsNew.pending(this, Tr.lang());
        if (raw == null || raw.isEmpty() || "[]".equals(raw)) { pendingWhatsNewAfterResume = false; return; }
        if (!MainActivityDialogHelper.canShowUi(this, visible)) { pendingWhatsNewAfterResume = true; return; }
        final boolean[] shown = { false };
        try {
            p0Shell.showWhatsNew(raw, () -> { shown[0] = true; WhatsNew.seen(this); });
        } catch (Exception ignored) { /* 更新日志 JSON 解析或弹窗失败时跳过 */ }
        pendingWhatsNewAfterResume = !shown[0];
    }

    // ── 恢复初始设置（FactoryReset）：入口在设置页排障栏、启动页「导出诊断包」、网关阻塞弹窗 ──
    private volatile boolean resetting;
    /** 原生确认框：说清会挪走什么、留什么、留底在哪；勾上才连厂商配置和密钥一起挪。按钮一秒后才能点（guard） */
    void askFactoryReset() {
        if (resetting || isFinishing() || isDestroyed()) return;
        guard(MainActivityDialogHelper.buildFactoryResetDialog(this, this::doFactoryReset),
            android.content.DialogInterface.BUTTON_POSITIVE);
    }
    private void doFactoryReset(boolean keys) {
        if (resetting) return;
        resetting = true;
        say(Tr.t("正在恢复初始设置…"));
        android.widget.Toast.makeText(this, Tr.t("正在恢复初始设置…"), android.widget.Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String msg;
            try { File bak = FactoryReset.run(this, keys); msg = Tr.f("已恢复初始设置。原来的配置留底在 {0}", bak.getPath()); }
            catch (FactoryReset.Partial e) { msg = Tr.f("已恢复初始设置，但有几项没挪成：{0}。留底在 {1}", e.getMessage(), e.backup.getPath()); }
            catch (Exception e) { android.util.Log.e("hachineo-reset", "恢复初始设置失败", e); msg = Tr.t("恢复初始设置失败：") + e.getMessage(); }
            say(msg);
            final String m = msg;
            if (!GatewayService.serviceUp()) GatewayService.start(this);
            try { waitGateway(false); } catch (InterruptedException ignored) {}
            ui.post(() -> {
                resetting = false;
                if (isFinishing() || isDestroyed()) return;
                MainActivityDialogHelper.showFactoryResetResult(this, m);
                if (bootGate.isBooted() && p0Shell != null) showNative();
            });
        }, "factory-reset").start();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req == PrivateBackup.REQ_EXPORT || req == PrivateBackup.REQ_IMPORT) { PrivateBackup.onResult(this, req, res, data); return; }
        if (p0Shell != null && p0Shell.onActivityResult(req, res, data)) return;
        if (ha.chi.neo.ui.shell.NativeSaveAsHelper.onActivityResult(this, req, res, data)) return;
        if (req == REQ_DEVKIT) {
            Uri u = res == RESULT_OK && data != null ? data.getData() : null;
            CountDownLatch w = pickWait;
            if (w != null) { picked = u; w.countDown(); }
            else if (u != null) applyLocalDevkitUi(u);
        }
    }

    /** 兼容入口：统一委托给 ToolPanel.ensureWebViewHardened()，避免覆盖工具面板的完整 ServiceWorker 守卫。 */
    static void guardServiceWorkers() {
        ha.chi.neo.ui.web.ToolPanel.ensureWebViewHardened();
    }

    /** P2-1：将 WebView FileChooser accept 中的扩展名（如 .png/.jpg）转为合法 MIME 列表，避免无效 type 导致系统选择器无响应或全灰。 */
    static String[] normalizeAcceptMimeTypes(String[] acceptTypes, java.util.function.Function<String, String> extToMime) {
        if (acceptTypes == null || acceptTypes.length == 0) return new String[0];
        java.util.LinkedHashSet<String> mimes = new java.util.LinkedHashSet<>();
        for (String entry : acceptTypes) {
            if (entry == null) continue;
            for (String raw : entry.split(",")) {
                String tok = raw.trim().toLowerCase(java.util.Locale.ROOT);
                if (tok.isEmpty()) continue;
                int semi = tok.indexOf(';');
                if (semi >= 0) tok = tok.substring(0, semi).trim();
                if (tok.isEmpty()) continue;
                if ("*/*".equals(tok) || "*".equals(tok)) return new String[0];
                if (tok.startsWith(".")) {
                    String ext = tok.substring(1);
                    String mapped = ext.isEmpty() || extToMime == null ? null : extToMime.apply(ext);
                    if (mapped != null && mapped.indexOf('/') > 0) mimes.add(mapped.trim().toLowerCase(java.util.Locale.ROOT));
                    else return new String[0];
                } else if (tok.matches("[a-z0-9.+-]+/(?:\\*|[a-z0-9.+-]+)")) {
                    mimes.add(tok);
                } else {
                    String mapped = extToMime == null ? null : extToMime.apply(tok);
                    if (mapped != null && mapped.indexOf('/') > 0) mimes.add(mapped.trim().toLowerCase(java.util.Locale.ROOT));
                    else return new String[0];
                }
            }
        }
        return mimes.toArray(new String[0]);
    }

    static Intent chooserIntent(WebChromeClient.FileChooserParams p) {
        boolean multi = p != null && p.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE;
        try {
            Intent i = p != null ? p.createIntent() : null;
            if (i == null) i = NativeHostBridge.pickFilesIntent(multi);
            i.setType("*/*");
            String[] mimes = p == null ? new String[0]
                : normalizeAcceptMimeTypes(p.getAcceptTypes(), ext -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext));
            if (mimes.length > 0) i.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
            else i.removeExtra(Intent.EXTRA_MIME_TYPES);
            if (multi) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            return i;
        } catch (RuntimeException e) {
            return NativeHostBridge.pickFilesIntent(multi);
        }
    }
    /** 本应用自己的 content URI、或指向应用私有目录的 file URI：系统选择器回来的结果里出现这两种一律不认
     *  （0.6.10 审计 199-1-02）。恶意 ACTION_GET_CONTENT 应用可以塞回 content://ha.chi.neo.docs/workspace/…，
     *  界面会以本应用身份把工作区里任意文件读出来交给页面（再随对话送去模型）。正常应用给的云盘 / 共享存储 URI 不受影响。 */
    private static boolean ownUri(android.content.Context c, Uri u) {
        if (u == null) return false;
        if (isOwnAuthority(u.getAuthority(), u.getHost(), c.getPackageName())) return true;
        if ("file".equalsIgnoreCase(u.getScheme())) {
            try {
                File cf = new File(u.getPath()).getCanonicalFile();
                String p = cf.getPath(), pkg = c.getPackageName();
                if (p.equals("/data/data/" + pkg) || p.startsWith("/data/data/" + pkg + File.separator)) return true;
                for (File d : new File[]{c.getDataDir(), c.createDeviceProtectedStorageContext().getDataDir()}) {
                    if (Share.underDir(cf, d)) return true;
                }
                return false;
            } catch (Exception e) { return true; }   // 路径解不开的不认
        }
        return false;
    }

    /** 系统的 parseResult() 只读 getData()：一次选了多个时文件在 ClipData 里，它会返回空，结果一个都附加不上 */
    static Uri[] chooserResult(android.content.Context c, int res, Intent data) {
        if (res != RESULT_OK || data == null) return null;
        android.content.ClipData clip = data.getClipData();
        if (clip != null && clip.getItemCount() > 0) {
            java.util.ArrayList<Uri> out = new java.util.ArrayList<>();
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null && !ownUri(c, u)) out.add(u);
            }
            if (!out.isEmpty()) return out.toArray(new Uri[0]);
        }
        Uri one = data.getData();
        return one != null && !ownUri(c, one) ? new Uri[] { one } : null;
    }

    @Override public void onBackPressed() {
        if (p0Shell != null && p0Shell.onBackPressed()) return;
        moveTaskToBack(true);   // 返回键不结束界面，网关本来也不靠界面活着
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (p0Shell != null) p0Shell.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_CRITICAL) ha.chi.neo.ui.shell.NativeWorkspaceShell.trimUiCaches();
        CodexLifecycleBridge.notifyTrimMemory(this, level);
    }
}
