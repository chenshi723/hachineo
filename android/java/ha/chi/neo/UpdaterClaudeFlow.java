package ha.chi.neo;

import android.system.Os;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Updater 的 CLI（Antigravity CLI / Codex CLI）版本探测、渠道切换、已知问题验签与安装协作者。
 * 串行探针继续沿用 Updater.claudeCheckLock，状态切写继续沿用 synchronized (u)。
 */
final class UpdaterClaudeFlow {
    private UpdaterClaudeFlow() {}

    static String claudeFileKey(String linkVer, File bin) {
        return linkVer + ":" + bin.length() + ":" + bin.lastModified();
    }

    static void refreshCurrentClaude(Updater u) {
        try {
            if (CodexFirstRunHelper.isCodexEngine()) {
                u.claude.current = CodexFirstRunHelper.installedCodexVersion(u.env.home);
                u.probedClaudeKey = "";
                u.probedClaudeVer = "";
                return;
            }
            File curLink = new File(u.env.home, ".local/share/hachineo/agy/current");
            File bin = new File(curLink, "agy");
            if (!bin.isFile()) {
                u.claude.current = "";
                u.probedClaudeKey = "";
                u.probedClaudeVer = "";
                return;
            }
            String linkVer = new File(Os.readlink(curLink.getPath())).getName();
            String fk = claudeFileKey(linkVer, bin);
            if (fk.equals(u.probedClaudeKey) && !u.probedClaudeVer.isEmpty()) {
                u.claude.current = u.probedClaudeVer;
            } else {
                u.claude.current = linkVer;
            }
        } catch (Exception e) {
            u.claude.current = "";
        }
    }

    /** who：发起方（Priv.caller 认的，只作对话框里的参考） */
    static void set(Updater u, JSONObject req, String who) {
        if (req.has("auto")) { u.prefs().edit().putBoolean("auto", req.optBoolean("auto", true)).apply(); u.syncAutoMarker(); }
        if (req.has("ghProxy")) u.setGhProxy(req.optBoolean("ghProxy", false));
        if (!UpdaterCodexHelper.isChannelSetSupported(AppConfig.APP_ENGINE)) return;
        String ch = req.optString("channel", ""), pv = req.optString("version", "").trim();
        boolean switched = (ch.equals("stable") || ch.equals("latest")) && !ch.equals(u.channel());
        String pin = u.pinVer();
        // 固定版本：换到 pinned、或换固定的版本号都算「明说要这一版」
        if (ch.equals("pinned") && pv.matches("\\d+\\.\\d+\\.\\d+[\\w.+-]*")
            && (!"pinned".equals(u.channel()) || !pv.equals(u.pinVer()))) {
            pin = pv;
            switched = true;
        }
        if (!switched) return;
        // 同一时间只换一次：上一次还在等确认就不接新的
        if (!u.switching.compareAndSet(false, true)) { Log.i(Updater.TAG, "上一次换渠道还没完，这次不接"); return; }
        final String toCh = ch, toPin = pin;
        final String prevCh = u.prefs().getString("channel", "stable"), prevPin = u.prefs().getString("pin", "");
        // 换渠道是用户明说要哪个版本：先探测目标版本、确认降级通过后再改偏好和 claude.*，避免 60s 确认窗内污染全局状态与并发 upd-check
        new Thread(() -> {
            boolean preserveError = false;
            try {
                String to;
                if ("pinned".equals(toCh)) {
                    u.refreshCurrent();
                    to = toPin;
                } else {
                    synchronized (u.claudeCheckLock) {
                        u.refreshCurrent();
                        to = probeClaudeOnline(u);
                    }
                }
                // 只按版本判，不看状态：「安装中」时状态不更新，以前借这个跳过确认直接写盘（10-31 七轮核验）
                boolean down = claudeDowngrade(u, to);
                // 换渠道 / 固定版本落到比已装的旧：和 upd_apply 指定旧版本一样要用户点头（10-31 四轮复核：这是降级的另一条路）
                if (down && !Priv.confirm(UpdaterCodexHelper.cliDowngradePrompt(to), who, "upd:" + to)) {
                    Log.i(Updater.TAG, "没有允许降级到 " + to + "，设置不变");
                } else if ("pinned".equals(toCh)) {
                    if (toPin.equals(u.claude.current)) {
                        u.prefs().edit().putString("channel", toCh).putString("pin", toPin).commit();
                        checkClaude(u);
                    } else {
                        // 固定到指定版本需要先真正切换成功再落盘偏好：否则上游不支持装旧版而报错时，界面却已显示「CLI：固定 x.y.z」，与实际装着的版本永久脱节
                        boolean okInstall;
                        synchronized (u) {
                            if ("downloading".equals(u.claude.state) || "installing".equals(u.claude.state)) okInstall = false;
                            else { u.claude.set("installing", ""); okInstall = true; }
                        }
                        if (okInstall && installClaude(u, toPin) && toPin.equals(u.claude.current)) {
                            u.prefs().edit().putString("channel", toCh).putString("pin", toPin).commit();
                            checkClaude(u);
                        } else {
                            u.prefs().edit().putString("channel", prevCh).putString("pin", prevPin).commit();
                            preserveError = true; // 保留 installClaude 写下的明确错误提示，不让后续 checkClaude 把错误冲掉
                        }
                    }
                } else {
                    u.prefs().edit().putString("channel", toCh).putString("pin", toPin).commit();
                    checkClaude(u);
                    if ("available".equals(u.claude.state)) u.apply("claude", true, to); // 装的就是确认过的这一版
                }
            } catch (Exception ex) {
                // 查不到版本（断网）：stable / latest 的选择照样记下（比已装的旧时 claudeOlder 会挡住自动更新）；固定版本不查网，到不了这里
                if (!"pinned".equals(toCh)) u.prefs().edit().putString("channel", toCh).commit();
                u.claude.set("error", UpdaterCodexHelper.cliUpdateCheckErrorPrefix() + ex.getMessage());
                preserveError = true;
            } finally {
                boolean needRecheck = u.pendingClaudeRecheck;
                u.pendingClaudeRecheck = false;
                u.switching.set(false);
                if (needRecheck && !preserveError) {
                    try { checkClaude(u); } catch (Exception ignored) { /* 延迟复查失败不覆盖已完成切换 */ }
                }
            }
        }, "upd-channel").start();
    }

    /** 只探测远端最新版本并刷新已装版本探针，不改写 claude.state/latestCh/claudeOlder */
    static String probeClaudeOnline(Updater u) throws Exception {
        File script = new File(u.env.app, "scripts/install-agy.mjs");
        if (!script.isFile() || !u.env.devkitReady()) return "";
        ProcessBuilder pb = u.env.proc(u.env.bin("node").getPath(), script.getPath(), "--check");
        pb.environment().remove("CCAPP_TOKEN_FILE");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        final byte[][] box = new byte[1][];
        Thread reader = new Thread(() -> {
            try { box[0] = Updater.readAll(p.getInputStream()); }
            catch (Exception ignored) { box[0] = new byte[0]; }
        }, "upd-agy-check-io");
        reader.setDaemon(true);
        reader.start();
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            try { reader.join(1000); } catch (InterruptedException ignored) { /* 超时强杀后尽快返回 */ }
            throw new IOException("check timed out (30s)");
        }
        int rc = p.exitValue();
        try { reader.join(2000); } catch (InterruptedException ignored) { /* 读线程已尽最大努力回收 */ }
        String out = new String(box[0] != null ? box[0] : new byte[0], StandardCharsets.UTF_8).trim();
        JSONObject j = null;
        try { j = new JSONObject(out.substring(out.lastIndexOf('{'))); } catch (Exception ignored) { /* 非 JSON 输出由后续分支报错 */ }
        if (j != null) {
            String inst = j.optString("installed", "").trim();
            try {
                File curLink = new File(u.env.home, ".local/share/hachineo/agy/current");
                File bin = new File(curLink, "agy");
                if (!inst.isEmpty() && bin.isFile()) {
                    String linkVer = new File(Os.readlink(curLink.getPath())).getName();
                    u.probedClaudeKey = claudeFileKey(linkVer, bin);
                    u.probedClaudeVer = inst;
                    u.claude.current = inst;
                } else if (inst.isEmpty() && !bin.isFile()) {
                    u.probedClaudeKey = "";
                    u.probedClaudeVer = "";
                    u.claude.current = "";
                }
            } catch (Exception ignored) { /* 刷新本地探针缓存失败不影响远端版本结果 */ }
        }
        if (j == null || !j.optBoolean("ok", false)) {
            throw new IOException(j != null ? j.optString("error", "check failed") : ("exit " + rc));
        }
        return j.optString("latest", "").trim();
    }

    private static void clearClaudeMissingLocked(Updater u) {
        Updater.requireLock(u);
        u.claude.latest = "";
        u.latestCh = "";
        u.claudeHeld = false;
        u.claudeOlder = false;
        if (!"installing".equals(u.claude.state)) u.claude.set("missing", "");
    }

    static void checkClaude(Updater u) throws Exception {
        synchronized (u.claudeCheckLock) {
            if (CodexFirstRunHelper.isCodexEngine()) {
                synchronized (u) { u.claudeHeld = false; u.claudeOlder = false; }
                CodexFirstRunHelper.checkCodexUpdate(u.env, u.claude);
                return;
            }
            // HachiNeo：通过 install-agy.mjs --check 检查官方 Antigravity CLI (agy) 版本与可用性
            synchronized (u) {
                u.claudeHeld = false;
                u.claudeOlder = false;
                u.refreshCurrent();
                if (u.env.claudeOff() && !u.env.claudeReady()) {
                    clearClaudeMissingLocked(u);
                    return;
                }
            }
            File script = new File(u.env.app, "scripts/install-agy.mjs");
            if (!script.isFile() || !u.env.devkitReady()) {
                synchronized (u) {
                    if (u.env.claudeOff() && !u.env.claudeReady()) {
                        clearClaudeMissingLocked(u);
                        return;
                    }
                    if (u.pinned()) {
                        String pin = u.pinVer();
                        u.claudeOlder = !u.claude.current.isEmpty() && Updater.cmpVer(pin, u.claude.current) < 0;
                        u.claude.latest = pin;
                        u.latestCh = "pinned";
                        if (!"installing".equals(u.claude.state)) {
                            if (pin.equals(u.claude.current)) u.claude.set("uptodate", Tr.f("已固定 {0}", pin));
                            else u.claude.set("available", Tr.f("固定到 {0}", pin));
                        }
                        return;
                    }
                    if (!"installing".equals(u.claude.state)) {
                        u.claude.set(u.env.claudeReady() ? "uptodate" : "available", "");
                    }
                }
                return;
            }
            String v = "";
            Exception checkErr = null;
            try {
                v = probeClaudeOnline(u);
            } catch (Exception ex) {
                checkErr = ex;
            }
            synchronized (u) {
                u.refreshCurrent();
                if (u.env.claudeOff() && !u.env.claudeReady()) {
                    clearClaudeMissingLocked(u);
                    return;
                }
            }
            // C-07：尊重 pinned 固定版本（对齐 cccodroid）；查不到在线新版也不报错，且 autoApply 绝不升级到 latest
            if (u.pinned()) {
                String pin = u.pinVer();
                boolean mismatch = new File(u.env.home, ".local/share/hachineo/agy/current/.mismatch").isFile();
                synchronized (u) {
                    u.refreshCurrent();
                    if (u.env.claudeOff() && !u.env.claudeReady()) {
                        clearClaudeMissingLocked(u);
                        return;
                    }
                    u.claudeOlder = !u.claude.current.isEmpty() && Updater.cmpVer(pin, u.claude.current) < 0;
                    u.claude.latest = pin;
                    u.latestCh = "pinned";
                    if (!"installing".equals(u.claude.state)) {
                        String info = !v.isEmpty() && Updater.cmpVer(v, pin) != 0
                            ? Tr.f("已固定 {0} · stable 已到 {1}", pin, v)
                            : Tr.f("已固定 {0}", pin);
                        if (pin.equals(u.claude.current)) u.claude.set("uptodate", info);
                        else u.claude.set("available", Tr.f("固定到 {0}", pin));
                        if (mismatch) u.claude.set("available", Tr.t("这一版与清单的 sha256 对不上，点更新重新下载"));
                    }
                }
                return;
            }
            if (checkErr != null) throw checkErr;
            // 渠道新版被标成有问题时（E-07）：自动更新不装它（claudeHeld），界面上也写明原因；用户自己点更新仍可装
            String badReason = v.isEmpty() ? null : knownBad(u, v);
            boolean mismatch = new File(u.env.home, ".local/share/hachineo/agy/current/.mismatch").isFile();
            synchronized (u) {
                u.refreshCurrent();
                if (u.env.claudeOff() && !u.env.claudeReady()) {
                    clearClaudeMissingLocked(u);
                    return;
                }
                if (!v.isEmpty()) u.claude.latest = v;
                u.latestCh = u.channel();
                u.claudeHeld = badReason != null;
                // 渠道版本比已装的旧（例如切回 stable）：自动更新不装旧的，等用户自己点
                u.claudeOlder = !v.isEmpty() && !u.claude.current.isEmpty() && Updater.cmpVer(v, u.claude.current) < 0;
                if (!"installing".equals(u.claude.state)) {
                    if (u.claude.current.isEmpty()) u.claude.set("available", badReason != null ? badReason : "");
                    else if (v.isEmpty() || Updater.cmpVer(v, u.claude.current) <= 0) u.claude.set("uptodate", "");
                    else u.claude.set("available", badReason != null ? badReason : "");
                }
                if (!"installing".equals(u.claude.state) && mismatch) {
                    u.claude.set("available", Tr.t("这一版与清单的 sha256 对不上，点更新重新下载"));
                }
            }
        }
    }

    /**
     * 维护者标成「有已知问题」的 agy 版本（scripts/claude-verified.mjs 发布、网关 gw/ccverified.mjs 验过签存在 home 里的那份）。
     * 返回原因（按界面语言，中文以外都用英文），没标就返回 null。文件不在、读不了都当没标：只少一道提醒，不挡更新
     */
    private static String knownBad(Updater u, String v) {
        try {
            File f = new File(u.env.home, ".cache/cccodroid/claude-verified.json");
            File sf = new File(f.getPath() + ".sig");
            if (!f.isFile() || !sf.isFile() || f.length() > (4 << 20)) return null;
            // 网关存的是验过签的原样字节加 .sig：这里再验一遍，同 uid 写进来的假记录不认（审查 11-05 安全 1）
            byte[] body = Files.readAllBytes(f.toPath());
            if (!Ed25519.verifyIndex(body, new String(Files.readAllBytes(sf.toPath()), StandardCharsets.UTF_8))) return null;
            JSONObject bad = new JSONObject(new String(body, StandardCharsets.UTF_8)).optJSONObject("bad");
            JSONObject e = bad == null ? null : bad.optJSONObject(v);
            if (e == null) return null;
            String zh = e.optString("zh", ""), en = e.optString("en", "");
            return Tr.lang().startsWith("zh") && !zh.isEmpty() ? zh : !en.isEmpty() ? en : zh;
        } catch (Exception ex) {
            return null;
        }
    }

    /** 指定的版本比已装的旧（降级）：经套接字谁都能发，降回有漏洞的旧版要用户点头（见 Priv「upd_apply」） */
    static boolean claudeDowngrade(Updater u, String version) {
        if (CodexFirstRunHelper.isCodexEngine()) return false;
        // 已装的版本现读：首装、终端里手动装过之后，内存里记的可能还是空的或旧的（10-31 八轮核验）
        u.refreshCurrent();
        String v = version == null ? "" : version.trim();
        // 渠道名（stable / latest）：换到别的渠道、或者认不出这个渠道现在是哪一版，都按可能降级处理
        if (v.equals("stable") || v.equals("latest")) {
            return !u.claude.current.isEmpty()
                && (!v.equals(u.channel()) || !v.equals(u.latestCh) || u.claude.latest.isEmpty() || claudeDowngrade(u, u.claude.latest));
        }
        return v.matches("\\d+\\.\\d+\\.\\d+[\\w.+-]*") && !u.claude.current.isEmpty() && Updater.cmpVer(v, u.claude.current) < 0;
    }

    /** 卸载之后（MainActivity.uninstallUi）：状态改成「未安装」（调用方已持 Updater 锁） */
    static void claudeRemovedLocked(Updater u) {
        Updater.requireLock(u);
        u.refreshCurrent();
        u.claude.latest = "";
        u.latestCh = "";
        u.claudeHeld = false;
        u.claudeOlder = false;
        u.claude.set("missing", "");
    }

    static boolean installClaude(Updater u, String ver) {
        if (CodexFirstRunHelper.isCodexEngine()) return CodexFirstRunHelper.reinstallCodex(u.env, u.installer(u.claude), u.claude);
        u.claude.set("installing", "");
        u.claude.done = 0;
        u.claude.total = 0;
        try {
            int rc = u.installer(u.claude).run(u.env.bin("bash").getPath(), new File(u.env.app, "scripts/install-agy.sh").getPath(), ver);
            u.probedClaudeKey = "";
            u.probedClaudeVer = "";
            u.refreshCurrent();
            if (rc != 0) throw new IOException(Tr.t("install-agy.sh 返回 ") + rc);
            u.env.claudeOffFlag().delete(); // 装上了：以后照常跟着更新走
            u.claude.set("uptodate", Tr.f("已更新到 {0}（下一轮对话起生效）", u.claude.current));
            return true;
        } catch (Exception e) {
            u.claude.set("error", e.getMessage());
            return false;
        }
    }
}
