package ha.chi.neo;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.net.ConnectivityManager;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 三样东西的更新：应用本体（APK）、开发工具包（devkit）、Antigravity CLI。默认自动。
 *
 *   Antigravity CLI：装进新的版本目录再切 current 指针 —— 正在跑的 agy 用的还是旧文件，不受影响，所以全程静默。
 *   APK：下载、核对签名与本应用一致。有 Shizuku 且空闲、界面不在前台时静默装；否则发通知，点一下走系统安装确认。
 *   工具包：按已装的模块下，会替换整个 $PREFIX。自动模式只在不计流量的网络上预先下载；
 *           下次冷启动且没有任务在跑时替换（或用户在设置页点"安装"）。
 *
 * 本类作为状态宿主、定时调度与总控入口，具体子流程分别委托给 UpdaterAppFlow、UpdaterClaudeFlow、
 * UpdaterDevkitStaging、UpdaterDevkitOps、UpdaterVersionHelper、UpdaterCodexHelper 与 UpdaterRepairGuard。
 */
final class Updater {
    static final String TAG = "hachineo-upd";
    static final String REPO = "chenshi723/hachineo";
    /** HachiNeo 暂无镜像线路，置空：更新只走 GitHub；将来架了镜像再填上，fetchLists / checkApp / devkitMirror 自动启用 */
    static final String MIRROR = null;
    /** 同一份 APK 与发布列表的直连线路，同样置空 */
    static final String DL = null;
    /** 工具包与本 APK 的接口版本：lock.json 里的 compat（缺省 1）对不上就不装，防止新工具包配旧外壳 */
    static final int DEVKIT_COMPAT = 1;
    static final String CH = "updates";
    static final long AUTO_EVERY = 6 * 3600_000L;
    static final long IDENTIFY_BUDGET_MS = 30000;
    private static final String APP_TAG_RE = "v\\d+(\\.\\d+)*(?:-[0-9A-Za-z.+-]+)?";
    static final long REPAIR_LOOP_GUARD_MS = UpdaterRepairGuard.REPAIR_LOOP_GUARD_MS;
    static final String PREF_REPAIR_SHA = UpdaterRepairGuard.PREF_REPAIR_SHA,
        PREF_REPAIR_TAG = UpdaterRepairGuard.PREF_REPAIR_TAG,
        PREF_REPAIR_AT = UpdaterRepairGuard.PREF_REPAIR_AT,
        PREF_REPAIR_VERIFY_FAIL_AT = UpdaterRepairGuard.PREF_REPAIR_VERIFY_FAIL_AT;
    /** 发布证书（证书 DER 的 SHA-256，同 Apk.signer）。按 AppConfig.APP_ENGINE 严格隔离 HachiNeo / Codnexture */
    static final String[] SIGNERS = UpdaterCodexHelper.allowedSigners(AppConfig.APP_ENGINE);

    private static Updater inst;
    static synchronized Updater get(Context c) { if (inst == null) inst = new Updater(c.getApplicationContext()); return inst; }
    static synchronized Updater peek() { return inst; }
    private static boolean appUpdateBlocked() { return UpdaterCodexHelper.isAppSelfUpdateBlocked(AppConfig.APP_ENGINE); }
    boolean isAppUpdateBlocked() { return appUpdateBlocked(); }
    static void requireLock(Updater u) {
        if (u == null || !Thread.holdsLock(u)) throw new IllegalStateException("Updater monitor lock required");
    }
    boolean isStagedFromPrefsLocked() { requireLock(this); return stagedFromPrefs; }
    void setStagedFromPrefsLocked(boolean v) { requireLock(this); stagedFromPrefs = v; }
    private static String appRepo() { return UpdaterCodexHelper.appUpdateRepo(AppConfig.APP_ENGINE); }

    final Context ctx;
    final Env env;
    // 兼容 ID 表（S3-19，禁止批量改名）：界面名 "Antigravity CLI (agy)"，协议/持久化主 ID 为 "claude"（apply 与 Priv 同时接受别名 "agy"）
    final Item app = new Item("app", AppConfig.APP_LABEL);
    final Item devkit = new Item("devkit", "开发工具包");
    final Item claude = new Item("claude", CodexFirstRunHelper.isCodexEngine() ? "Codex CLI" : "Antigravity CLI (agy)");
    volatile boolean checking;
    private volatile boolean checkedOnce;
    volatile String lastError = "";
    /** APK 已下好但因为工具包在忙而推迟安装；user=用户点的（走系统确认），否则静默规则 */
    volatile boolean appWaiting, appWaitingUser;
    /** 最近一次校验的结果（给界面看） */
    volatile JSONObject lastVerify;
    volatile boolean repairing;
    volatile boolean devkitLaunching;
    long devkitVerifyGen;
    String devkitVerifyTaskId = "";
    final Object claudeCheckLock = new Object();
    volatile boolean pendingClaudeRecheck = false;
    volatile String latestCh = "";
    final AtomicBoolean switching = new AtomicBoolean();
    volatile String probedClaudeKey = "", probedClaudeVer = "";
    volatile boolean claudeHeld;
    volatile boolean claudeOlder;
    private Thread loopThread;
    volatile boolean loopOn;
    private boolean stagedFromPrefs;
    long appInstallGen;
    String appInstallTaskId = "";
    boolean appRecheckAfterInFlight;
    volatile boolean recheckDevkit, devkitRepairLoopBlocked;

    static final class Item {
        final String id, name;
        volatile String current = "", latest = "", state = "unknown", message = "";
        volatile long done, total;
        volatile String url, alt, alt2, sha, base, tarSha;
        volatile boolean silentFail;
        volatile long size, need;
        volatile File file;
        volatile byte[] modules;
        volatile String modSha;
        volatile List<String> moduleIds;
        volatile UpdateFreshness freshness;
        Item(String id, String name) { this.id = id; this.name = name; }
        JSONObject json() throws Exception {
            JSONObject o = new JSONObject().put("id", id).put("name", Tr.t(name)).put("current", current).put("latest", latest)
                .put("state", state).put("message", message).put("done", done).put("total", total);
            if (freshness != null) freshness.writeFieldsTo(o);
            return o;
        }
        void set(String st, String msg) { state = st; message = msg == null ? "" : msg; Log.i(TAG, id + " → " + st + " " + message); }
    }

    /** 确保「更新」渠道存在（0.6.9 审计 13-09） */
    static void ensureChannel(Context c) {
        Tr.init(c);
        NotificationChannel ch = new NotificationChannel(CH, Tr.t("更新"), NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription(Tr.t("新版本已下载、等你点一下安装"));
        c.getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    private Updater(Context c) {
        ctx = c;
        env = new Env(c);
        app.silentFail = prefs().getBoolean("appSilentFail", false);
        ensureChannel(c);
        refreshCurrent();
        UpdaterDevkitStaging.restoreStagedDevkit(this);
        UpdaterAppFlow.restoreStagedApp(this, appUpdateBlocked());
        if (appUpdateBlocked()) { app.latest = app.current; app.url = null; app.set("uptodate", ""); }
        UpdaterAppFlow.sweepOldApks(this);
        syncAutoMarker();
    }

    // ── 配置与状态 ───────────────────────────────────────────────────────
    SharedPreferences prefs() { return ctx.getSharedPreferences("upd", Context.MODE_PRIVATE); }
    boolean auto() { return prefs().getBoolean("auto", true); }

    void syncAutoMarker() {
        File f = new File(env.files, ".upd-auto-off");
        if (!auto()) {
            try { f.getParentFile().mkdirs(); Files.write(f.toPath(), "1\n".getBytes(StandardCharsets.UTF_8)); }
            catch (Exception e) { Log.w(TAG, "write .upd-auto-off failed", e); }
        } else {
            f.delete();
        }
    }

    boolean ghProxy() { return InstallDownload.ghProxyEnabled(env.files); }

    void setGhProxy(boolean on) {
        if (!InstallDownload.setGhProxyEnabled(env.files, on) && on) {
            Log.w(TAG, "write .gh-proxy failed");
        }
    }

    String channel() { return prefs().getString("channel", "stable"); }
    String pinVer() { return prefs().getString("pin", ""); }
    String latestClaude() { return claude.latest; }
    boolean switchingNow() { return switching.get(); }
    boolean claudeInstalled() { refreshCurrent(); return !claude.current.isEmpty(); }
    boolean pinned() { return "pinned".equals(channel()) && !pinVer().isEmpty(); }
    String flavor() { return ctx.getApplicationInfo().targetSdkVersion >= 29 ? "36" : "28"; }
    String flavorPref() { return prefs().getString("flavor", "auto"); }
    String only36() { return prefs().getString("only36", ""); }

    String wantFlavor() {
        if (!only36().isEmpty()) return "36";
        String p = flavorPref();
        return "28".equals(p) || "36".equals(p) ? p : flavor();
    }

    static String apkName(String flavor) { return UpdaterCodexHelper.apkName(AppConfig.APP_ENGINE, flavor); }
    static boolean sdkTooOld(String msg) { return msg != null && msg.contains("DEPRECATED_SDK_VERSION"); }

    JSONObject status() throws Exception {
        refreshCurrent();
        JSONArray a = new JSONArray();
        for (Item i : new Item[]{app, devkit, claude}) a.put(i.json());
        return new JSONObject().put("ok", true).put("auto", auto()).put("ghProxy", ghProxy()).put("channel", channel()).put("pin", pinVer())
            .put("flavor", appUpdateBlocked() ? "" : flavor()).put("flavorPref", flavorPref()).put("only36", only36()).put("wantFlavor", appUpdateBlocked() ? "" : wantFlavor())
            .put("lastCheck", prefs().getLong("lastCheck", 0)).put("lastAutoCheck", prefs().getLong("lastAutoCheck", 0)).put("checkedOnce", checkedOnce).put("checking", checking).put("error", lastError).put("items", a)
            .put("verify", lastVerify == null ? JSONObject.NULL : lastVerify);
    }

    synchronized String setFlavor(String want) {
        if (appUpdateBlocked()) return null;
        return UpdaterAppFlow.setFlavorLocked(this, want);
    }

    void set(JSONObject req, String who) { UpdaterClaudeFlow.set(this, req, who); }

    void refreshCurrent() {
        try { app.current = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName; }
        catch (Exception ignored) { /* 宿主单测无 PackageManager 时跳过 */ }
        String b = installedDevkitBase();
        devkit.current = !b.isEmpty() ? tagOf(b) : !installedDevkitSha().isEmpty() ? Tr.t("本地安装") : env.devkitReady() ? Tr.t("未知") : "";
        UpdaterClaudeFlow.refreshCurrentClaude(this);
    }

    String installedDevkitBase() { return env.devkitInfo().optString("base", ""); }
    String installedDevkitSha() { return env.devkitInfo().optString("sha256", ""); }

    Installer installer(Item it) {
        return new Installer(env, new Installer.Progress() {
            public void step(String m) { Log.i(TAG, it.id + ": " + m); if (m.startsWith("  ")) it.message = m.trim(); }
            public void bytes(long d, long t) { it.done = d; it.total = t; }
        });
    }

    // ── 检查与自动更新 ───────────────────────────────────────────────────
    /** 后台线程里跑。manual=true：用户点的"检查更新"——只查不自动装大件；auto 模式下顺带按规则自动下载/安装 */
    void checkAsync(boolean manual) {
        synchronized (this) {
            if (checking) return;
            checking = true;
        }
        new Thread(() -> {
            try { check(manual); } finally { checking = false; }
        }, "upd-check").start();
    }

    private void check(boolean manual) {
        try {
            lastError = "";
            refreshCurrent();
            boolean appBlocked = appUpdateBlocked();
            boolean sameAppRepo = appRepo().equals(REPO);
            if (appBlocked) synchronized (this) { app.latest = app.current; app.url = null; app.set("uptodate", ""); }
            String[] ghErr = new String[1];
            boolean[] ghRateLimited = new boolean[1];
            JSONArray[] lists = fetchLists(ghErr, ghRateLimited);
            JSONArray rels = lists[0];
            boolean mirror = false;
            if (rels == null) {
                lastError = ghRateLimited[0] ? ghErr[0] : Tr.t("连不上 GitHub：") + ghErr[0];
                rels = lists[1];
                mirror = rels != null;
                synchronized (this) {
                    if ("verifying".equals(devkit.state)) recheckDevkit = true;
                    else if (canOverwriteDevkitOnCheck(devkit.state) && !"damaged".equals(devkit.state) && !devkitRepairLoopBlocked) {
                        UpdaterCodexHelper.onDevkitGitHubUnreachable(devkit, UpdaterDevkitStaging.pinnedInstalled(this), ghRateLimited[0], lastError);
                    }
                }
            }
            if (!appBlocked) {
                String[] appErr = ghErr;
                boolean[] appRl = ghRateLimited;
                JSONArray appRels = rels;
                boolean appMirror = mirror;
                if (!sameAppRepo) {
                    appErr = new String[1];
                    appRl = new boolean[1];
                    appMirror = false;
                    appRels = UpdaterCodexHelper.fetchAppReleases(feedFor(appRepo()), appRepo(), UpdaterCodexHelper.appFeedCacheDir(env.home, AppConfig.APP_ENGINE), appErr, appRl);
                }
                if (appRels == null) {
                    synchronized (this) { if (canOverwriteAppOnCheck(app.state, appWaiting, devkitMoving())) UpdaterCodexHelper.onAppFetchError(app, appRl[0], appErr[0]); }
                } else try {
                    checkApp(appRels);
                    if (appMirror && !"error".equals(app.state)) {
                        app.message = app.message.isEmpty() ? Tr.t("来自 hachineo.net 镜像") : app.message + Tr.t(" · 来自 hachineo.net 镜像");
                    }
                } catch (Exception e) {
                    synchronized (this) { if (canOverwriteAppOnCheck(app.state, appWaiting, devkitMoving())) app.set("error", e.getMessage()); }
                }
            }
            if (rels != null) {
                if (!env.devkitReady()) {
                    synchronized (this) {
                        if (canOverwriteDevkitOnCheck(devkit.state)) devkit.set("uptodate", Tr.t("首次安装进行中"));
                    }
                } else if (!mirror) {
                    try { checkDevkit(rels); }
                    catch (Exception e) {
                        synchronized (this) {
                            if (canOverwriteDevkitOnCheck(devkit.state) && !"damaged".equals(devkit.state) && !devkitRepairLoopBlocked) {
                                devkit.set("error", e.getMessage());
                            }
                        }
                    }
                }
            }
            if (switching.get()) {
                pendingClaudeRecheck = true;
            } else {
                try { UpdaterClaudeFlow.checkClaude(this); } catch (Exception e) {
                    synchronized (this) {
                        boolean cliReady = CodexFirstRunHelper.isCodexEngine() ? env.codexReady() : env.claudeReady();
                        if (canOverwriteClaudeOnCheck(claude.state) && !(env.claudeOff() && !cliReady)) {
                            claude.set("error", UpdaterCodexHelper.cliUpdateCheckErrorPrefix() + e.getMessage());
                        }
                    }
                }
            }
            long now = System.currentTimeMillis();
            SharedPreferences.Editor ed = prefs().edit().putLong("lastCheck", now);
            if (!manual) ed.putLong("lastAutoCheck", now);
            ed.apply();
            if (auto() && !manual && env.devkitReady()) autoApply();
            UpdaterAppFlow.releaseApp(this);
        } finally {
            checkedOnce = true;
        }
    }

    private JSONArray[] fetchLists(String[] ghErr, boolean[] ghRateLimited) {
        String apiUrl = feedFor(REPO);
        return UpdateFeed.fetchLists(
            apiUrl, UpdateFeed.staticFallbackFor(apiUrl, REPO), REPO,
            MIRROR == null ? null : MIRROR + "/dl/releases.json",
            DL == null ? null : DL + "/dl/releases.json",
            new File(env.home, ".cache/hachineo"), ghErr, ghRateLimited
        );
    }

    /** 发布列表地址。仅在可调试包里认 .config/cccodroid/update-feed（审查 v0.5.9 B1） */
    String feedFor(String repo) {
        File f = new File(env.home, ".config/cccodroid/update-feed");
        boolean debuggable = (ctx.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        try {
            if (debuggable && f.isFile()) {
                String u = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                if (!u.isEmpty()) return u;
            }
        } catch (Exception ignored) { /* 读取覆盖源失败时回退默认 GitHub API */ }
        return UpdateFeed.defaultApiUrl(repo);
    }

    static String latestApp(JSONArray rels) { return UpdaterVersionHelper.latestApp(rels, APP_TAG_RE); }

    // 和 apply 同一把锁：apply 占槽与这里改目标不会交错（05-008）
    private synchronized void checkApp(JSONArray rels) throws Exception {
        if ("downloading".equals(app.state) || "installing".equals(app.state) || !appInstallTaskId.isEmpty() || appWaiting
            || "ready".equals(app.state) && devkitMoving()) return;
        appInstallGen++;
        String want = wantFlavor(), name = apkName(want);
        UpdaterCodexHelper.AppReleaseMatch m = UpdaterCodexHelper.findAppRelease(rels, APP_TAG_RE, name);
        if (!m.found()) {
            UpdaterCodexHelper.clearDownloadTarget(app);
            UpdaterCodexHelper.onAppReleaseNotFound(app, m, !want.equals(flavor()), name);
            return;
        }
        app.latest = m.version;
        int c = cmpVer(app.latest, app.current);
        boolean swap = c == 0 && !want.equals(flavor());
        app.freshness = UpdateFreshness.onRemoteVerified(app.current, !app.current.isEmpty(), app.latest, c > 0 || swap, System.currentTimeMillis());
        if (c < 0 || c == 0 && !swap) { UpdaterCodexHelper.clearDownloadTarget(app); app.set("uptodate", ""); return; }
        UpdaterCodexHelper.AssetInfo a = m.asset;
        app.url = a.downloadUrl;
        String gh = "https://github.com/" + appRepo() + "/releases/download/" + m.tag + "/" + name;
        app.alt = app.url.equals(gh) ? (MIRROR == null ? null : MIRROR + "/dl/" + m.tag + "/" + name) : gh;
        app.alt2 = DL == null ? null : DL + "/dl/" + m.tag + "/" + name;
        app.size = a.size;
        app.sha = a.digest.startsWith("sha256:") ? a.digest.substring(7).toLowerCase(Locale.ROOT) : null;
        if (!UpdaterVersionHelper.isSha(app.sha)) { UpdaterCodexHelper.clearDownloadTarget(app); app.set("error", Tr.f("v{0} 的 {1} 没有 sha256 校验值，不下载", app.latest, name)); return; }
        app.file = new File(env.files, "updates/" + UpdaterCodexHelper.stagedApkPrefix(AppConfig.APP_ENGINE) + app.latest + "-" + want + ".apk");
        String note = swap ? Tr.f("换成 targetSdk {0} 的安装包", want) : m.release.prerelease ? Tr.t("预览版") : "";
        app.set(isReadyApk(app.file, app.size, app.sha) ? "ready" : "available", note);
    }

    static boolean hasZipHeader(File f) { return UpdaterVersionHelper.hasZipHeader(f); }
    static boolean isReadyApk(File f, long expectedSize, String expectedSha) { return UpdaterVersionHelper.isReadyApk(f, expectedSize, expectedSha); }

    private void autoApply() {
        if (!loopOn) return;
        boolean unmetered = !ctx.getSystemService(ConnectivityManager.class).isActiveNetworkMetered();
        if ("available".equals(claude.state) && unmetered && !claudeHeld && !claudeOlder && !switching.get()) {
            String v = claude.latest;
            if (!v.isEmpty() && !claudeDowngrade(v)) apply("claude", false, v);
        }
        if (!appUpdateBlocked() && "available".equals(app.state)) apply("app", false);
        else if (!appUpdateBlocked() && "ready".equals(app.state)) UpdaterAppFlow.maybeSilentInstallApp(this);
        if ("available".equals(devkit.state) && unmetered) apply("devkit", false);
        else if ("ready".equals(devkit.state)) UpdaterAppFlow.notifyReady(this, devkit);
    }

    synchronized void loop() {
        loopOn = true;
        if (loopThread != null && loopThread.isAlive()) return;
        loopThread = new Thread(() -> {
            UpdaterVersionHelper.sleep(20_000);
            while (true) {
                long autoAge = System.currentTimeMillis() - prefs().getLong("lastAutoCheck", 0);
                if (loopOn && auto() && autoAge > AUTO_EVERY) checkAsync(false);
                else if (loopOn && auto() && env.devkitReady() && !checkedOnce) checkAsync(true);
                long wait = (loopOn && auto() && autoAge >= 0 && autoAge < AUTO_EVERY)
                    ? Math.max(60_000L, Math.min(30 * 60_000L, AUTO_EVERY - autoAge))
                    : 30 * 60_000L;
                UpdaterVersionHelper.sleep(wait);
            }
        }, "upd-loop");
        loopThread.start();
    }

    void stopLoop() { loopOn = false; }

    // ── 应用与子流程门面 ─────────────────────────────────────────────────
    JSONObject apply(String id, boolean user) { return apply(id, user, ""); }

    synchronized JSONObject apply(String id, boolean user, String version) {
        Item it = id.equals("app") ? app : id.equals("devkit") ? devkit : (id.equals("claude") || id.equals("agy") || id.equals("codex")) ? claude : null;
        if (it == null) {
            try { return new JSONObject().put("ok", false).put("message", Tr.t("未知项 ") + id); }
            catch (Exception ignored) { return new JSONObject(); }
        }
        if (it == app && appUpdateBlocked()) {
            try { return new JSONObject().put("ok", false).put("message", Tr.t("已是最新")); }
            catch (Exception ignored) { return new JSONObject(); }
        }
        return UpdaterAppFlow.applyLocked(this, it, id, user, version);
    }

    void installApp() {
        if (appUpdateBlocked()) return;
        UpdaterAppFlow.installAppBody(this);
    }

    void onInstallResult(String what, boolean ok, String msg) { UpdaterAppFlow.onInstallResult(this, what, ok, msg); }
    boolean claudeDowngrade(String version) { return UpdaterClaudeFlow.claudeDowngrade(this, version); }
    synchronized void claudeRemoved() { UpdaterClaudeFlow.claudeRemovedLocked(this); }
    static String claudeApplyVer(String ver, String latest, boolean off, String channel, String pin) { return UpdaterVersionHelper.claudeApplyVer(ver, latest, off, channel, pin); }

    // ── Devkit 暂存 / 计划 / 校验 / 修复门面 ─────────────────────────────
    synchronized void dropStagedIfInstalled() { UpdaterDevkitStaging.dropStagedIfInstalledLocked(this); }
    synchronized boolean dropStagedIfOutdated() { return UpdaterDevkitStaging.dropStagedIfOutdatedLocked(this); }
    static Set<String> reusableModuleFiles(JSONObject mj) { return DevkitPlan.reusableModuleFiles(mj); }
    static String devkitMirror(String base, String file) { return DevkitPlan.devkitMirror(base, file, Installer.DEVKIT_MIRROR); }
    static JSONObject devkitPin(Context c) { return UpdaterDevkitStaging.devkitPin(c); }
    JSONObject identifyDevkit(String sha) { return UpdaterDevkitStaging.identifyDevkit(this, sha); }
    String devkitIncompatible(JSONObject id) { return UpdaterDevkitStaging.devkitIncompatible(this, id); }
    static String tagOf(String base) { return DevkitPlan.tagOf(base); }
    static String devkitFloorOf(String installedTag, String pinTag) { return UpdaterVersionHelper.devkitFloorOf(installedTag, pinTag); }
    static boolean stagedDevkitOutdated(String stagedTag, String floorTag) { return UpdaterVersionHelper.stagedDevkitOutdated(stagedTag, floorTag); }
    static boolean stagedKeepsOver(String stagedTag, String bestTag) { return UpdaterVersionHelper.stagedKeepsOver(stagedTag, bestTag); }
    static String downgradeFloorForInstall(String targetTag, String installedTag, String pinTag, boolean repairing) { return UpdaterVersionHelper.downgradeFloorForInstall(targetTag, installedTag, pinTag, repairing); }
    private void checkDevkit(JSONArray rels) throws Exception { UpdaterDevkitStaging.checkDevkit(this, rels); }
    synchronized void markDevkitUpToDateIfIdleLocked() { UpdaterDevkitStaging.markDevkitUpToDateIfIdleLocked(this); }
    synchronized void commitPlanLocked(DevkitPlan plan, String state, String msg) { UpdaterDevkitStaging.commitPlanLocked(this, plan, state, msg); }
    synchronized boolean commitCheckPlanLocked(DevkitPlan plan, String msg) { return UpdaterDevkitStaging.commitCheckPlanLocked(this, plan, msg); }
    synchronized boolean commitRepairPlanLocked(long expectedGen, DevkitPlan plan) { return UpdaterDevkitStaging.commitRepairPlanLocked(this, expectedGen, plan); }
    static boolean lockSigned(String base, byte[] lockBytes) { return UpdaterDevkitStaging.lockSigned(base, lockBytes, 0); }
    static boolean lockSigned(String base, byte[] lockBytes, long deadline) { return UpdaterDevkitStaging.lockSigned(base, lockBytes, deadline); }
    boolean devkitStaged() { return "ready".equals(devkit.state) && devkit.file != null && devkit.file.isFile(); }
    void cancelDevkitLaunch() { synchronized (this) { devkitLaunching = false; } UpdaterAppFlow.releaseApp(this); }
    void applyLocalDevkit(Installer ins, Installer.Source src, long total, boolean gzip, String sha, JSONObject id) throws Exception { UpdaterDevkitOps.applyLocalDevkit(this, ins, src, total, gzip, sha, id); }
    void applyDevkit(Installer ins) throws Exception { applyDevkit(ins, true); }
    boolean applyDevkit(Installer ins, boolean interactive) throws Exception { return UpdaterDevkitOps.applyDevkit(this, ins, interactive); }
    JSONObject verifyAsync(boolean full) { return UpdaterDevkitOps.verifyAsync(this, full); }
    JSONObject repair() { return UpdaterDevkitOps.repair(this); }
    static boolean isSameDevkitRepairLoop(String cs, String ct, String rs, String rt, long ra, long now) { return UpdaterRepairGuard.isSameDevkitRepairLoop(cs, ct, rs, rt, ra, now); }
    static boolean shouldBlockRepeatRepair(String ps, String pt, String rs, String rt, long ra, long fa, long now) { return UpdaterRepairGuard.shouldBlockRepeatRepair(ps, pt, rs, rt, ra, fa, now); }
    void clearDevkitRepairGuard() { devkitRepairLoopBlocked = false; UpdaterRepairGuard.clear(ctx, ctx != null ? prefs() : null); }

    // ── 状态守卫与通用小工具 ─────────────────────────────────────────────
    static boolean isDevkitMovingState(String state) { return "downloading".equals(state) || "installing".equals(state) || "verifying".equals(state); }
    static boolean canCommitVerifyResult(long startedGen, long currentGen, String currentState) { return startedGen == currentGen && "verifying".equals(currentState); }
    static boolean canOverwriteAppOnCheck(String state, boolean waiting, boolean devkitMoving) { return !"downloading".equals(state) && !"installing".equals(state) && !waiting && !("ready".equals(state) && devkitMoving); }
    static boolean canOverwriteDevkitOnCheck(String state) { return !isDevkitMovingState(state) && !"ready".equals(state); }
    static boolean canOverwriteClaudeOnCheck(String state) { return !"installing".equals(state) && !"downloading".equals(state); }
    boolean devkitMoving() { return isDevkitMovingState(devkit.state) || devkitLaunching; }
    static boolean pingGateway() { return UpdaterVersionHelper.pingGateway(); }
    static boolean gatewayBusy() { return UpdaterVersionHelper.gatewayBusy(); }
    static int cmpVer(String a, String b) { return UpdaterVersionHelper.cmpVer(a, b); }
    static byte[] readAll(InputStream in) throws IOException { return UpdaterVersionHelper.readAll(in); }
}
