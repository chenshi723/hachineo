package ha.chi.neo;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;
import org.json.JSONArray;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;

/**
 * 经 Shizuku 提权（以 shell 身份 uid 2000 执行命令）。
 *
 * 为什么绕一圈：Shizuku 的 binder 只在本应用的 Java 进程里，而终端里跑的 priv 是普通子进程（bash/node），
 * 拿不到 binder。所以本进程开一个本地套接字当中转：
 *
 *   priv 'cmd'（应用 uid 的子进程）→ 私有目录里的文件套接字 files/.priv.sock（$CCAPP_PRIV_SOCK）
 *     → 本类（核对对端 uid 必须是本应用自己）→ Shizuku.newProcess → shell 身份执行
 *
 * 安全：每个连接先查 SO_PEERCRED —— 不是本应用 uid 的一律断开，别的应用借不到这份权限。
 * 协议（一问一答）：客户端先发一行 JSON 请求；
 *   op=exec 之后双向走帧：[1 字节类型][4 字节长度 BE][数据]
 *     客户端 → 0=stdin（长度 0 表示 EOF）
 *     服务端 → 1=stdout 2=stderr 3=退出码(4 字节) 4=错误文本
 *   其余 op 回一行 JSON。
 *
 * 内部实现按职责拆至 PrivBinderHelper（Binder/保活/状态）、PrivAuthGate（门禁/会话作证/免确认/弹窗）、
 * PrivCommandExec（exec 流与分域处理）及 PrivIo（帧读写与审计日志），本类保持唯一入口与全量对外契约。
 */
final class Priv {
    /** 译文要拼进 sh -c '…' 的双引号里：单双引号换成全角，免得断开命令 */
    static String shq(String s) { return s.replace("'", "’").replace("\"", "”").replace("$", "＄").replace("`", "’"); }

    static final String TAG = EngineMeta.currentSlug() + "-priv";
    static final String MANAGER = "moe.shizuku.privileged.api";
    static final int REQ = 7331;
    static final String AUDIT = "home/priv-audit.jsonl";
    static final long NOASK_MAX = PrivAuthGate.NOASK_MAX;

    private static Context ctx;
    private static volatile boolean started;
    private static LocalSocket fsSock;   // 留着引用：被回收时会把监听的 fd 一起关掉

    static synchronized void start(Context c) {
        if (started) return;
        started = true;
        ctx = c.getApplicationContext();
        PrivBinderHelper.initListeners(ctx);
        Consent.dropLegacy(ctx);
        new Thread(Priv::serveFile, "priv-server-fs").start();
    }

    static File sockFile(Context c) { return new File(c.getFilesDir(), ".priv.sock"); }

    @FunctionalInterface interface SocketFactory<S> { S create() throws Exception; }
    @FunctionalInterface interface SocketStep<S> { void run(S sock) throws Exception; }
    @FunctionalInterface interface PeerUidReader<S> { int read(S sock) throws Exception; }

    private static void closeQuietly(AutoCloseable c) {
        if (c == null) return;
        try { c.close(); } catch (Throwable ignored) { /* 清理失败套接字不覆盖原始异常 */ }
    }

    private static void safeLogWarn(String msg) {
        try { Log.w(TAG, msg); } catch (Throwable ignored) { /* JVM 单测无 Android Log 实现时忽略 */ }
    }

    private static void safeLogErr(String msg, Throwable e) {
        try { Log.e(TAG, msg, e); } catch (Throwable ignored) { /* JVM 单测无 Android Log 实现时忽略 */ }
    }

    static synchronized void markStartFailedLocked() {
        started = false;
        fsSock = null;
    }

    static synchronized boolean isStarted() { return started; }
    static synchronized void setStartedForTest(boolean v) { started = v; }

    /** 创建并配置监听套接字；任一步失败时关闭已绑定套接字并重置启动状态，允许后续重试。 */
    static <S extends AutoCloseable> S initListeningSocket(SocketFactory<S> openAndBind, SocketStep<S> afterBind, Runnable onFailure) {
        S bound = null;
        try {
            bound = openAndBind.create();
            afterBind.run(bound);
            return bound;
        } catch (Throwable e) {
            closeQuietly(bound);
            if (onFailure != null) onFailure.run();
            safeLogErr("开不了文件套接字", e);
            return null;
        }
    }

    /** 校验对端 UID 并移交连接线程；读取凭据失败、UID 不符或线程移交失败时一律主动关闭连接。 */
    static <S extends AutoCloseable> boolean acceptAndHandoff(S sock, int myUid, PeerUidReader<S> uidReader, SocketStep<S> handoff) {
        if (sock == null) return false;
        boolean handedOff = false;
        try {
            int peer = uidReader.read(sock);
            if (peer != myUid) {
                safeLogWarn("拒绝外来连接 uid=" + peer);
                return false;
            }
            handoff.run(sock);
            handedOff = true;
            return true;
        } catch (Throwable e) {
            safeLogErr("连接鉴权或移交失败", e);
            return false;
        } finally {
            if (!handedOff) closeQuietly(sock);
        }
    }

    private static void serveFile() {
        File f = sockFile(ctx);
        LocalServerSocket[] ssHolder = new LocalServerSocket[1];
        LocalSocket bound = initListeningSocket(() -> {
            f.delete();                    // 上一个进程留下的套接字文件，不删 bind 会报地址已占用
            LocalSocket b = new LocalSocket();
            try {
                b.bind(new LocalSocketAddress(f.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            } catch (Throwable e) {
                closeQuietly(b);
                throw e;
            }
            return b;
        }, b -> {
            LocalServerSocket ss = new LocalServerSocket(b.getFileDescriptor());
            android.system.Os.chmod(f.getPath(), 0600);
            synchronized (Priv.class) { fsSock = b; }
            ssHolder[0] = ss;
        }, Priv::markStartFailedLocked);
        if (bound == null || ssHolder[0] == null) return;
        acceptLoop(ssHolder[0]);
    }

    // ── 状态与 Binder 执行（委托 PrivBinderHelper）──────────────────────
    static boolean sui() { return PrivBinderHelper.sui(); }
    static boolean installed() { return PrivBinderHelper.installed(ctx); }
    static boolean running() { return PrivBinderHelper.running(); }
    static boolean granted() { return PrivBinderHelper.granted(); }
    static void invalidateVerified() { PrivBinderHelper.invalidateVerified(); }
    static boolean verified() { return PrivBinderHelper.verified(); }
    static boolean isBinderNotExited(Throwable t) { return PrivBinderHelper.isBinderNotExited(t); }
    static boolean processAlive(java.lang.Process p) { return PrivBinderHelper.processAlive(p); }
    static boolean waitProcess(java.lang.Process p, long timeoutMs) throws InterruptedException { return PrivBinderHelper.waitProcess(p, timeoutMs); }
    static JSONObject status() throws Exception { return PrivBinderHelper.status(ctx); }
    static java.lang.Process newProcess(String[] argv, String[] envp, String dir) throws Exception { return PrivBinderHelper.newProcess(argv, envp, dir); }
    static String toFront(Context c, String text) { return PrivBinderHelper.toFront(c, text); }
    static boolean amStarted(String[] r) { return PrivBinderHelper.amStarted(r); }
    static String run(String cmd) { return PrivBinderHelper.run(cmd); }
    static String run(String cmd, long timeoutMs) { return PrivBinderHelper.run(cmd, timeoutMs); }
    static String[] runRc(String cmd) { return PrivBinderHelper.runRc(cmd); }
    static String[] runRc(String cmd, long timeoutMs) { return PrivBinderHelper.runRc(cmd, timeoutMs); }
    static String cleanInstallLog(String raw) { return PrivIo.cleanInstallLog(raw); }
    static String pipeInstall(File apk, boolean reopenUi, String version) { return PrivBinderHelper.pipeInstall(ctx, apk, reopenUi, version); }
    static String siblingPackage(boolean codex) { return PrivBinderHelper.siblingPackage(codex); }
    static String siblingAppLabel(boolean codex) { return PrivBinderHelper.siblingAppLabel(codex); }
    static String[][] keepAliveOffSteps(boolean siblingInstalled) { return PrivBinderHelper.keepAliveOffSteps(siblingInstalled); }
    static JSONObject keepAlive(boolean on) { return PrivBinderHelper.keepAlive(ctx, on); }

    // ── 套接字服务与 42 操作统一分派 ───────────────────────────────────
    private static void acceptLoop(LocalServerSocket ss) {
        int me = Process.myUid();
        while (true) {
            LocalSocket s;
            try {
                s = ss.accept();
            } catch (IOException e) {
                Log.e(TAG, "accept 出错", e);
                continue;
            }
            acceptAndHandoff(s, me, sock -> sock.getPeerCredentials().getUid(),
                sock -> new Thread(() -> handle(sock), "priv-conn").start());
        }
    }

    /** 单次连接分派回调（默认实现绑定真实宿主能力，生产仅提供套接字传输，单测可按需覆写以校验各回复协议仅提交一次）。 */
    static class DispatchHooks {
        String gateError(String op, int peerPid) { return PrivAuthGate.checkHostOpGate(op, peerPid); }
        void onExec(JSONObject req, int peerPid) throws Exception { throw new UnsupportedOperationException("exec"); }
        void onUsbOpen(JSONObject req) throws Exception { throw new UnsupportedOperationException("usb_open"); }
        JSONObject onUpdate(String op, JSONObject req, int peerPid) throws Exception { return handleUpdate(op, req, peerPid); }
        JSONObject onNotification(String op, JSONObject req) throws Exception { return handleNotification(op, req); }
        void onAudit(String op, JSONObject reqCopy, int peerPid, JSONObject resp) throws Exception {
            PrivIo.audit(ctx, System.currentTimeMillis(), PrivIo.caller(peerPid),
                new JSONObject().put("argv", new JSONArray().put("[" + op + "] " + reqCopy)),
                resp.optBoolean("ok", true) ? 0 : 1, 0);
        }
        void writeReply(JSONObject resp) throws Exception { throw new UnsupportedOperationException("writeReply"); }
    }

    private static JSONObject fail(String msg) throws Exception { return new JSONObject().put("ok", false).put("message", msg); }

    private static void handle(LocalSocket s) {
        try (LocalSocket sock = s) {
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();
            JSONObject req = new JSONObject(PrivIo.readLine(in));
            String op = req.optString("op");
            int peerPid = 0; try { peerPid = sock.getPeerCredentials().getPid(); } catch (IOException ignored) { /* 无法读取对端 PID 时按 0 处理 */ }
            dispatch(op, req, peerPid, new DispatchHooks() {
                @Override void onExec(JSONObject r, int pid) throws Exception {
                    Thread stdin = PrivCommandExec.exec(ctx, r, in, out, pid);
                    // 只关写方向，再等客户端自己关。直接 close 的话，客户端还没送完的 stdin 帧留在我们这边没读，
                    // 它下一次写就是 EPIPE —— Node 遇到写错误会当场销毁套接字，连已经到手的输出和退出码一起丢掉。
                    try { sock.shutdownOutput(); } catch (IOException ignored) { /* 对端可能已关闭 */ }
                    if (stdin != null) stdin.join(5000); else PrivIo.drain(sock, in);
                }
                @Override void onUsbOpen(JSONObject r) throws Exception { Usb.open(ctx, r, sock); }
                @Override void writeReply(JSONObject resp) throws Exception {
                    out.write((resp.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "处理请求出错", t);
        }
    }

    /** 宿主套接字 42 个操作的统一分派入口：外层独占鉴权、留痕与单次 JSON 回复；exec（帧流）与 usb_open（fd 交付）各自独立完成并立即返回。 */
    static void dispatch(String op, JSONObject req, int peerPid, DispatchHooks hooks) throws Exception {
        JSONObject resp;
        String gateErr = hooks.gateError(op, peerPid);
        if (gateErr != null) {
            resp = fail(gateErr);
        } else if ("dev_handshake".equals(op)) {
            resp = DeviceTools.handshake(ctx, req);
        } else if ("dev_revoke".equals(op)) {
            DeviceTools.revokeAllLeases(req.optString("reason", "manual"));
            resp = new JSONObject().put("ok", true).put("revocation_epoch", DeviceTools.revocationEpoch());
        } else switch (op) {
            case "exec": hooks.onExec(req, peerPid); return;
            case "usb_open": hooks.onUsbOpen(req); return;   // 自己回复（fd 随回复走）
            case "status": resp = status(); break;
            case "request":
                if (!running()) resp = fail(Tr.t("Shizuku 没在运行"));
                else if (granted()) resp = new JSONObject().put("ok", true).put("message", Tr.t("已授权"));
                else { PrivBinderHelper.lastPermission = "pending"; Shizuku.requestPermission(REQ); resp = new JSONObject().put("ok", true).put("message", Tr.t("已弹出授权请求")); }
                break;
            case "open_manager": {
                Intent i = ctx.getPackageManager().getLaunchIntentForPackage(MANAGER);
                if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(i); }
                resp = new JSONObject().put("ok", i != null);
                break;
            }
            case "keepalive": {
                boolean on = req.optBoolean("enable", true);
                String pageVisit = on ? PageConsent.consume(ctx, req.optString("pageTicket"), "keepalive", "1") : null;
                if (on && !Consent.on(ctx, Consent.KEEPALIVE) && !confirm(Tr.t("打开后台保活增强：") + "\n" + String.join("\n", PrivBinderHelper.keepAliveOn(ctx)), PrivIo.caller(peerPid), "keepalive")) {
                    resp = fail(Tr.t("没有允许，保活增强没有打开")); break;
                }
                if (on && !Consent.on(ctx, Consent.KEEPALIVE)) Consent.grant(ctx, Consent.KEEPALIVE, "1", pageVisit);
                resp = keepAlive(on);
                break;
            }
            case "noask": resp = PrivAuthGate.handleNoAskSwitch(ctx, req, peerPid); break;
            case "to_front": resp = new JSONObject().put("ok", true).put("via", toFront(ctx, req.optString("text"))); break;
            case "freeze_ack": ctx.getSharedPreferences("bg", Context.MODE_PRIVATE).edit().clear().apply(); resp = status(); break;
            case "open_app_settings": {      // 自启动、悬浮窗之类的开关都在应用详情页里
                ctx.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                resp = new JSONObject().put("ok", true);
                break;
            }
            case "battery": resp = Battery.snapshot(ctx); break;   // 耗电统计（网关每 5 分钟取一次）
            case "usb_list": resp = Usb.list(ctx); break;
            case "shz_install", "shz_activate", "shz_split_settings", "shz_pair", "shz_repair", "shz_adb_keepalive", "shz_autostart":
                resp = PrivCommandExec.handleShizukuOp(ctx, op, req, peerPid); break;
            case "upd_status", "upd_check", "upd_apply", "upd_set", "upd_verify", "upd_repair":
                resp = hooks.onUpdate(op, req, peerPid); break;
            case "notify_status", "notify_set", "notify_settings",
                 "island_status", "island_set", "island_preview", "island_promo_settings", "island_overlay_settings":
                resp = hooks.onNotification(op, req); break;
            case "share_logs": resp = Share.send(ctx, Share.bundleLogs(ctx), "application/zip"); break;
            case "factory_reset": {
                if (!foreground()) { resp = fail(PrivAuthGate.needForegroundMsg()); break; }
                ctx.startActivity(MainActivity.internal(ctx, MainActivity.ACTION_FACTORY_RESET).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                resp = new JSONObject().put("ok", true).put("asked", true);
                break;
            }
            case "private_backup": {
                // 只允许请求原生界面；密码、SAF 句柄和一次性生物认证始终留在 PrivateBackup，不经 socket。
                String mode = req.optString("mode");
                if (!"export".equals(mode) && !"import".equals(mode)) { resp = fail(Tr.t("请求参数不对")); break; }
                if (!foreground()) { resp = fail(PrivAuthGate.needForegroundMsg()); break; }
                ctx.startActivity(MainActivity.internal(ctx, MainActivity.ACTION_PRIVATE_BACKUP).putExtra("mode", mode).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                resp = new JSONObject().put("ok", true).put("asked", true);
                break;
            }
            case "share_file": {
                try {
                    File f = Share.shareable(ctx, new File(req.optString("path")));
                    String mime = req.optString("mime", "");
                    resp = Share.send(ctx, f, mime.isEmpty() ? Share.mimeOf(f) : mime);
                } catch (Exception e) { resp = fail(e.getMessage()); }
                break;
            }
            case "apk_install": resp = handleApkInstall(req, peerPid); break;
            case "dev", "open_url", "clip_set", "clip_get", "dev_status", "device_status", "dev_set", "a11y_settings":
                resp = PrivCommandExec.handleDeviceBridgeOp(ctx, op, req, peerPid); break;
            default: resp = fail(Tr.t("未知操作 ") + op);
        }
        // 改状态的应用内操作也留痕（10-31 四轮复核：以前只有 exec 进特权命令记录）
        if (op.startsWith("upd_") && !op.equals("upd_status") || op.startsWith("shz_") || op.equals("keepalive") || op.equals("dev_set") || op.equals("noask") || op.equals("apk_install")) {
            JSONObject r0 = new JSONObject(req.toString());
            r0.remove("code");       // 配对码不进记录
            r0.remove("pageTicket"); // 一次性页面票据不进审计日志
            hooks.onAudit(op, r0, peerPid, resp);
        }
        hooks.writeReply(resp);
    }

    /** 查看器里点「安装」：仅前台受理 + Share.guard(allowBrain=false) + 原生确认框 + 禁止安装本应用自身。 */
    private static JSONObject handleApkInstall(JSONObject req, int peerPid) throws Exception {
        if (!foreground()) return fail(PrivAuthGate.needForegroundMsg());
        File staged = null;
        try {
            File f = new File(req.optString("path")).getCanonicalFile();
            if (!f.isFile() || !f.getName().toLowerCase(Locale.ROOT).endsWith(".apk")) throw new IOException(Tr.t("不是 .apk 文件"));
            Share.guard(ctx, f);       // 凭据、私有目录里工作区以外的不碰，和分享同一道门禁（allowBrain=false）
            staged = Apk.stage(ctx, f);
            PackageInfo pi = Apk.archiveInfo(ctx, staged);
            if (pi == null) throw new IOException(Tr.t("不是有效的安装包"));
            // 自己的新版本走「设置 → 更新」：那边核签名、记状态，这里装了更新页的状态就对不上
            if (ctx.getPackageName().equals(pi.packageName)) throw new IOException(Tr.f("{0} 自己的新版本请到「设置 → 更新」里装", EngineMeta.currentAppLabel()));
            String text = Tr.f("安装应用「{0}」\n包名 {1}\n版本 {2}\n\n文件：{3}", Apk.label(ctx, pi, staged), pi.packageName, String.valueOf(pi.versionName), f.getPath());
            if (!confirm(text, PrivIo.caller(peerPid), "apk:" + f.getPath())) return fail(Tr.t("没有允许，没有安装"));
            Apk.install(ctx, staged, "file");      // 写进安装会话后就不再读这份，下面删掉
            return new JSONObject().put("ok", true);
        } catch (Exception e) { return fail(String.valueOf(e.getMessage())); }
        finally { if (staged != null) staged.delete(); }
    }

    /** 更新域普通 JSON 分支（保留声明于 Priv，供 Wave3SecurityTest 反射校验隔离边界）。 */
    private static JSONObject handleUpdate(String op, JSONObject req, int peerPid) throws Exception {
        return PrivCommandExec.handleUpdateOp(ctx, op, req, peerPid);
    }

    /** 通知与工作岛域普通 JSON 分支（保留声明于 Priv，供 Wave3SecurityTest 反射校验隔离边界）。 */
    private static JSONObject handleNotification(String op, JSONObject req) throws Exception {
        return PrivCommandExec.handleNotificationOp(ctx, op, req);
    }

    // ── 安全门禁、会话作证、免确认与弹窗确认（委托 PrivAuthGate）────────
    @FunctionalInterface
    interface WitnessMacVerifier { boolean verify(String nonce, int anc, int top, String tok, String mac); }

    static String armShot(int delaySec) { return PrivAuthGate.armShot(delaySec); }
    static boolean asking() { return PrivAuthGate.asking(); }
    static boolean isValidSessionToken(String tok) { return PrivAuthGate.isValidSessionToken(tok); }
    static boolean isSessionAllowed(Set<String> set, String sess) { return PrivAuthGate.isSessionAllowed(set, sess); }
    static boolean recordSessionAllowed(Set<String> set, String sess) { return PrivAuthGate.recordSessionAllowed(set, sess); }
    static String screenPromptKey(String tool) { return PrivAuthGate.screenPromptKey(tool); }
    static String noAskDurationLabel(int minutes) { return PrivAuthGate.noAskDurationLabel(minutes); }
    static boolean noAsk() { return PrivAuthGate.noAsk(ctx); }
    static long noAskUntil() { return PrivAuthGate.noAskUntil(ctx); }
    static boolean isNoGuardBypassInHome(File home) { return PrivAuthGate.isNoGuardBypassInHome(home); }
    static boolean isNoGuardBypass(Context c) { return PrivAuthGate.isNoGuardBypass(c); }
    static boolean touchesSelf(String text) { return PrivAuthGate.touchesSelf(ctx, text); }
    static boolean isGatewayPeer(int pid) { return PrivAuthGate.isGatewayPeer(pid); }
    static boolean isGatewayPeerWith(int pid, int myPid, IntPredicate liveGwCheck, IntUnaryOperator ppidFn, BiFunction<Integer, String, String> procFn) {
        return PrivAuthGate.isGatewayPeerWith(pid, myPid, liveGwCheck, ppidFn, procFn);
    }
    static boolean devToolRequiresAsk(String tool) { return PrivAuthGate.devToolRequiresAsk(tool); }
    static boolean requiresGatewayPeer(String op) { return PrivAuthGate.requiresGatewayPeer(op); }
    static boolean requiresForegroundOp(String op) { return PrivAuthGate.requiresForegroundOp(op); }
    static String hostOpGateError(String op, boolean gatewayPeer, boolean inForeground) { return PrivAuthGate.hostOpGateError(op, gatewayPeer, inForeground); }
    static String sessToken(int pid) { return PrivAuthGate.sessToken(pid); }
    static String chainToken(int pid, int me) { return PrivAuthGate.chainToken(pid, me); }
    static String chainTokenWith(int pid, int me, IntUnaryOperator ppidFn, BiFunction<Integer, String, String> procFn, BiFunction<Integer, Integer, String> witnessFn) {
        return PrivAuthGate.chainTokenWith(pid, me, ppidFn, procFn, witnessFn);
    }
    static String verifyWitnessJson(String body, String nonce, int anc, int top, WitnessMacVerifier verifier) {
        return PrivAuthGate.verifyWitnessJson(body, nonce, anc, top, verifier);
    }
    static String witness(int anc, int top) { return PrivAuthGate.witness(anc, top); }
    static int ppid(int pid) { return PrivAuthGate.ppid(pid); }
    static boolean foreground() { return PrivAuthGate.foreground(); }
    static boolean confirm(String text, String who, String key) { return PrivAuthGate.confirm(ctx, text, who, key); }
    static String dialogKind(boolean trustable, String key) { return PrivAuthGate.dialogKind(trustable, key); }
    static int renewalDuration(String id) { return PrivAuthGate.renewalDuration(id); }
    static void renewAndAllow(Activity activity, String id, int minutes, Consumer<Boolean> complete) { PrivAuthGate.renewAndAllow(ctx, activity, id, minutes, complete); }
    static void answer(String id, int how) { PrivAuthGate.answer(id, how); }
    static String execDisplayText(String[] argv, String envStr) { return PrivCommandExec.execDisplayText(argv, envStr); }
    static String execCheckText(String[] argv, String envStr) { return PrivCommandExec.execCheckText(argv, envStr); }
}
