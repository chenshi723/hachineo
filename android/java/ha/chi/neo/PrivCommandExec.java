package ha.chi.neo;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Priv 的特权命令流式执行与 Shizuku / 更新 / 通知 / 设备桥接分域处理助手。
 * 从 Priv.java 拆出以控制根包单文件体积，所有协议帧、安全校验与审计口径保持 100% 等价。
 */
final class PrivCommandExec {
    private PrivCommandExec() {}

    private static JSONObject fail(String msg) throws Exception { return new JSONObject().put("ok", false).put("message", msg); }

    private static String clip(String x) {
        return x.length() <= 3000 ? x : x.substring(0, 1500) + "\n…（" + Tr.f("共 {0} 字", x.length()) + "）…\n" + x.substring(x.length() - 1500);
    }

    /** 弹窗展示命令：仅在严格 3 参数的 sh/-c 形式下缩略为 argv[2]，其余完整拼出 argv 防额外参数隐藏（P1-02） */
    static String execDisplayText(String[] argv, String envStr) {
        boolean simpleSh = argv != null && argv.length == 3
            && ("/system/bin/sh".equals(argv[0]) || "sh".equals(argv[0]))
            && "-c".equals(argv[1]);
        String body = simpleSh ? argv[2] : (argv == null ? "" : String.join(" ", argv));
        return body + (envStr != null ? "\n\n[env] " + envStr : "");
    }

    /** 自保护检查文本：永远覆盖完整 argv 与 env，防止 sh -c "... $1" _ ha.chi.neo 绕过 touchesSelf/namesSelf（P1-02） */
    static String execCheckText(String[] argv, String envStr) {
        return (argv == null ? "" : String.join(" ", argv)) + (envStr != null ? "\n\n[env] " + envStr : "");
    }

    /** 返回负责转发 stdin 的线程（它在客户端关闭时结束）；没起进程就返回 null */
    static Thread exec(Context ctx, JSONObject req, InputStream in, OutputStream rawOut, int peerPid) throws Exception {
        DataOutputStream out = new DataOutputStream(rawOut);
        long t0 = System.currentTimeMillis();
        String who = PrivIo.caller(peerPid);
        if (!PrivBinderHelper.granted()) {
            PrivIo.audit(ctx, t0, who, req, 126, 0);
            PrivIo.frame(out, 4, (PrivBinderHelper.installed(ctx) ? (PrivBinderHelper.running() ? Tr.f("Shizuku 还没授权给 {0}（设置 → Shizuku 里点授权）", EngineMeta.currentAppLabel()) : Tr.t("Shizuku 没在运行，先打开 Shizuku 启动服务"))
                : Tr.t("没装 Shizuku（https://shizuku.rikka.app/）")).getBytes(StandardCharsets.UTF_8));
            PrivIo.frameExit(out, 126);
            return null;
        }
        JSONArray a = req.getJSONArray("argv");
        String[] argv = new String[a.length()];
        for (int i = 0; i < argv.length; i++) argv[i] = a.getString(i);
        String[] envp = null;
        JSONObject e = req.optJSONObject("env");
        if (e != null) {
            envp = new String[e.length()];
            Iterator<String> it = e.keys();
            for (int i = 0; it.hasNext(); i++) { String k = it.next(); envp[i] = k + "=" + e.getString(k); }
        }
        String envStr = e != null ? e.toString() : null;
        String text = execDisplayText(argv, envStr);
        String checkText = execCheckText(argv, envStr);
        boolean risky = PrivRules.risky(argv, envp != null, req.optString("cwd", "/")) && !(envp == null && PrivAuthGate.shotArmed(argv, req.optString("shot", null)))
            || PrivRules.namesSelf(checkText, ctx.getPackageName());   // 免问的 am force-stop 等点了本应用 / Shizuku 的名：也要问（审查 0601c + P1-02）
        // 免确认：无守卫放行跳过全部弹窗；否则按设置总开关或本会话放行，动到本应用/兄弟应用、Shizuku / Sui 的命令照样问
        boolean ng = PrivAuthGate.isNoGuardBypass(ctx);
        String rawSess = !ng && risky && ("agy".equals(who) || "claude".equals(who) || "codex".equals(who)) ? PrivAuthGate.sessToken(peerPid) : null;
        String sess = PrivAuthGate.isValidSessionToken(rawSess) ? rawSess : null;
        boolean self = !ng && risky && PrivAuthGate.touchesSelf(ctx, checkText);
        String pass = ng ? "无守卫放行" : (!risky || self ? null : PrivAuthGate.noAsk(ctx) ? "免确认" : PrivAuthGate.isSessionAllowed(sess) ? "本会话已允许" : null);
        if (pass != null) who = who + "·" + pass;
        else if (risky && !PrivAuthGate.ask(ctx, text, who, a + "\0" + req.optString("cwd", "/") + "\0" + e, PrivAuthGate.trustable(argv, req.optString("cwd", "/"), e), self ? null : sess, !self)) {
            PrivIo.audit(ctx, t0, who, req, 126, 0);
            PrivIo.frame(out, 4, Tr.t("特权命令未获允许（应用需在前台且无其他待确认项）。如需后台免确认，可在下次弹窗勾选「本会话都允许」，或在「设置 → 设备与权限」开启限时免确认。").getBytes(StandardCharsets.UTF_8));
            PrivIo.frameExit(out, 126);
            return null;
        }
        String dir = req.optString("cwd", "/");
        java.lang.Process p;
        try { p = PrivBinderHelper.newProcess(argv, envp, dir); }
        catch (Throwable t) { PrivIo.audit(ctx, t0, who, req, 127, 0); PrivIo.frame(out, 4, (Tr.t("起进程失败：") + t).getBytes(StandardCharsets.UTF_8)); PrivIo.frameExit(out, 127); return null; }

        Thread o1 = PrivIo.pump(p.getInputStream(), out, 1, p);
        Thread o2 = PrivIo.pump(p.getErrorStream(), out, 2, p);
        // 客户端 → 进程 stdin。零长帧是客户端的 stdin 到头了：只关进程的 stdin，命令照常跑完（sleep、安装这类不读 stdin 的不受影响）；
        // 套接字断了（客户端被杀、会话停了）才算取消：命令还在跑就停掉它。以前断开也只关 stdin，特权命令在后台接着跑（审查 v0.5.20 09-010）
        Thread inT = new Thread(() -> {
            DataInputStream din = new DataInputStream(in);
            OutputStream pin = p.getOutputStream();
            boolean open = true;
            try {
                while (true) {
                    int type = din.read();
                    if (type < 0) break;
                    int len = din.readInt();
                    if (len == 0) { if (open) { open = false; try { pin.close(); } catch (IOException ignored) { /* 忽略 stdin 关闭错误 */ } } continue; }
                    if (len < 0 || len > (1 << 24)) break;     // 负数或离谱的长度别去 new（审查 10-30 第九份 安卓低13）
                    byte[] b = new byte[len];
                    din.readFully(b);
                    // 进程自己先关了 stdin：写不进去不等于客户端走了，后面的帧照读、丢掉
                    if (type == 0 && open) try { pin.write(b); pin.flush(); } catch (IOException we) { open = false; }
                }
            } catch (IOException ignored) {
                // 客户端断开或读流结束
            } finally {
                if (open) try { pin.close(); } catch (IOException ignored) { /* 忽略收尾关闭错误 */ }
                PrivIo.stopIfAlive(p, "客户端断开");
            }
        }, "priv-stdin");
        inT.setDaemon(true);
        inT.start();
        int rc = p.waitFor();
        // 子进程已退出但孙进程继承管道时不无限阻塞 frameExit（最多等 2 秒收尾）
        o1.join(2000); o2.join(2000);
        try { p.getInputStream().close(); } catch (IOException ignored) { /* 忽略收尾关闭错误 */ }
        try { p.getErrorStream().close(); } catch (IOException ignored) { /* 忽略收尾关闭错误 */ }
        PrivIo.audit(ctx, t0, who, req, rc, System.currentTimeMillis() - t0);
        PrivIo.frameExit(out, rc);
        return inT;
    }

    /** Shizuku 一键安装 / 激活 / 配对 / 保活 / 自启分支 */
    static JSONObject handleShizukuOp(Context ctx, String op, JSONObject req, int peerPid) throws Exception {
        switch (op) {
            case "shz_install": ShizukuSetup.get(ctx).install(false); return PrivBinderHelper.status(ctx);
            case "shz_activate": {
                // 激活会打开无线调试、拉起 Shizuku：要用户在原生对话框里点头，脚本发一条没用（11-04 报告 A6）
                if (!PrivAuthGate.confirm(ctx, Tr.t("激活 Shizuku：会临时打开无线调试，用配对过的钥匙启动 Shizuku 服务。"), PrivIo.caller(peerPid), "shz_activate")) {
                    return PrivBinderHelper.status(ctx).put("ok", false).put("message", Tr.t("没有允许，没有激活 Shizuku"));
                }
                ShizukuSetup.get(ctx).activate(); return PrivBinderHelper.status(ctx);
            }
            case "shz_split_settings": return SplitPairingHost.request();
            case "shz_pair": ShizukuSetup.get(ctx).onCode(req.optString("code")); return PrivBinderHelper.status(ctx);
            case "shz_repair": {
                boolean started = ShizukuSetup.get(ctx).repair();
                JSONObject resp = PrivBinderHelper.status(ctx).put("ok", started);
                if (!started) resp.put("message", Tr.t("Shizuku 正在检查连接，请稍后再试"));
                return resp;
            }
            case "shz_adb_keepalive": {
                Object enable = req.opt("enable");
                if (!(enable instanceof Boolean)) return PrivBinderHelper.status(ctx).put("ok", false).put("message", Tr.t("请求参数不对"));
                boolean on = (Boolean) enable;
                String pageVisit = on ? PageConsent.consume(ctx, req.optString("pageTicket"), "shz_adb_keepalive", "1") : null;
                ShizukuSetup shz = ShizukuSetup.get(ctx);
                if (on && !shz.adbKeepalive()) {
                    if (Build.VERSION.SDK_INT < 30 || PrivBinderHelper.sui || !shz.hasWss() || !shz.prefs().getBoolean("paired", false)) {
                        return PrivBinderHelper.status(ctx).put("ok", false).put("message", Tr.t("先通过无线调试配对并授权 Shizuku"));
                    }
                    if (!PrivAuthGate.confirm(ctx, Tr.t("无线 ADB 保活会保持 USB 调试。断开 Wi-Fi 后仍可恢复 Shizuku，系统 ADB 端口可能在局域网可达。"),
                            PrivIo.caller(peerPid), "shz_adb_keepalive")) {
                        return PrivBinderHelper.status(ctx).put("ok", false).put("message", Tr.t("没有允许，无线 ADB 保活没有打开"));
                    }
                    shz.setAdbKeepalive(true, pageVisit);
                } else if (!on) { shz.setAdbKeepalive(false, null); }
                return PrivBinderHelper.status(ctx).put("ok", true);
            }
            case "shz_autostart": {
                // 打开 = 以后开机时不问就打开无线调试：和保活一样，要原生确认并签名存档；关掉随时可以
                boolean on = req.optBoolean("enable", true);
                String pageVisit = on ? PageConsent.consume(ctx, req.optString("pageTicket"), "shz_autostart", "1") : null;
                if (on && !ShizukuSetup.get(ctx).autostart() && !PrivAuthGate.confirm(ctx, Tr.t("开机后自动激活 Shizuku：每次开机会临时打开无线调试，用配对过的钥匙启动 Shizuku。"), PrivIo.caller(peerPid), "shz_autostart")) {
                    return PrivBinderHelper.status(ctx).put("ok", false).put("message", Tr.t("没有允许，自动激活没有打开"));
                }
                ShizukuSetup.get(ctx).setAutostart(on, pageVisit); return PrivBinderHelper.status(ctx);
            }
            default: return null;
        }
    }

    /** 设备工具（MCP）与终端 CLI 桥接（open_url / clip / device_status / a11y_settings） */
    static JSONObject handleDeviceBridgeOp(Context ctx, String op, JSONObject req, int peerPid) throws Exception {
        switch (op) {
            case "dev": {
                long t0 = System.currentTimeMillis();
                String who = PrivIo.caller(peerPid), tool = req.optString("tool");
                boolean ng = PrivAuthGate.isNoGuardBypass(ctx);
                JSONObject resp = DeviceTools.dispatchDev(ctx, req, who, (prompt, key) -> ng || PrivAuthGate.ask(ctx, prompt, who, key, false));
                PrivIo.audit(ctx, t0, who, new JSONObject().put("argv", new JSONArray().put("[" + Tr.t("设备工具") + "] " + tool)), resp.optBoolean("ok", true) ? 0 : 1, System.currentTimeMillis() - t0);
                return resp;
            }
            // 终端 / CLI 桥接（xdg-open / termux-open-url / termux-clipboard-get / termux-clipboard-set）：
            // 不受「设备工具」开关限制（那是给 AI MCP 用的），但同 uid 任意进程都能连套接字，
            // 默认坚持「仅前台 + 原生确认框 + 不允许免问 + 留审计记录」，仅「全部放行 + 无守卫放行」同时生效时跳过弹窗。
            case "open_url": {
                long t0 = System.currentTimeMillis();
                String who = PrivIo.caller(peerPid), url = req.optString("url", "").trim();
                android.net.Uri uri = DeviceTools.safeHttpUri(url);
                JSONObject resp;
                if (uri == null) resp = fail(Tr.t("url 只收 http / https"));
                else if (!PrivAuthGate.isNoGuardBypass(ctx) && !PrivAuthGate.ask(ctx, url, who, "cli:open_url", false)) resp = fail(Tr.f("用户没有允许打开（{0} 不在前台时也会直接拒绝）", EngineMeta.currentAppLabel()));
                else resp = DeviceTools.openUrl(ctx, url);
                // 审计只记 scheme://host，不落完整 URL（避免 OAuth 设备码 / query token 进日志）
                String auditTarget = uri == null ? "(invalid)" : uri.getScheme().toLowerCase(java.util.Locale.ROOT) + "://" + uri.getHost();
                PrivIo.audit(ctx, t0, who, new JSONObject().put("argv", new JSONArray().put("[open_url] " + auditTarget)), resp.optBoolean("ok", true) ? 0 : 1, System.currentTimeMillis() - t0);
                return resp;
            }
            case "clip_set": {
                long t0 = System.currentTimeMillis();
                String who = PrivIo.caller(peerPid), text = req.optString("text", "");
                JSONObject resp;
                if (text.length() > 200000) resp = fail(Tr.f("太长了（{0} 字），剪贴板一次最多放 20 万字", text.length()));
                else if (!PrivAuthGate.isNoGuardBypass(ctx) && !PrivAuthGate.ask(ctx, clip(text), who, "cli:clip_set", false)) resp = fail(Tr.f("用户没有允许写剪贴板（{0} 不在前台时也会直接拒绝）", EngineMeta.currentAppLabel()));
                else resp = DeviceTools.clipWrite(ctx, new JSONObject().put("text", text));
                // 审计只记字符数，不把剪贴板正文落盘（里边可能是验证码、密钥）
                PrivIo.audit(ctx, t0, who, new JSONObject().put("argv", new JSONArray().put("[clip_set] (" + text.length() + " chars)")), resp.optBoolean("ok", true) ? 0 : 1, System.currentTimeMillis() - t0);
                return resp;
            }
            case "clip_get": {
                long t0 = System.currentTimeMillis();
                String who = PrivIo.caller(peerPid);
                JSONObject resp;
                if (!PrivAuthGate.isNoGuardBypass(ctx) && !PrivAuthGate.ask(ctx, Tr.t("设备工具：读取剪贴板"), who, "cli:clip_get", false)) resp = fail(Tr.f("用户没有允许读剪贴板（{0} 不在前台时也会直接拒绝）", EngineMeta.currentAppLabel()));
                else resp = DeviceTools.clipRead(ctx);
                PrivIo.audit(ctx, t0, who, new JSONObject().put("argv", new JSONArray().put("[clip_get]")), resp.optBoolean("ok", true) ? 0 : 1, System.currentTimeMillis() - t0);
                return resp;
            }
            case "dev_status": return DeviceTools.status(ctx);
            // 定时任务的条件（充电 / 电量 / 仅 Wi-Fi）：平铺的几项，不受「设备工具」开关管（那是给 Claude 用的）。
            // 以前网关问的这个操作根本不存在，Wi-Fi 一直是「不知道」，仅 Wi-Fi 的任务照跑（#108 09-001）
            case "device_status": {
                try {
                    JSONObject d = DeviceTools.deviceStatus(ctx), b = d.optJSONObject("battery"), n = d.optJSONObject("network");
                    JSONObject resp = new JSONObject().put("ok", true);
                    if (b != null) resp.put("charging", b.optBoolean("charging")).put("battery", b.optInt("percent"));
                    if (n != null) resp.put("network", n.optString("type")).put("wifi", "wifi".equals(n.optString("type")) || (n.optBoolean("vpn") && PrivBinderHelper.vpnOverWifi(ctx)));
                    return resp;
                } catch (Exception e) { return fail(String.valueOf(e.getMessage())); }
            }
            case "dev_set": return DeviceTools.set(ctx, req);
            case "a11y_settings":
                ctx.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return new JSONObject().put("ok", true);
            default: return null;
        }
    }

    /** 更新域普通 JSON 分支（仅返回 JSON，不触碰套接字、鉴权与审计）。 */
    static JSONObject handleUpdateOp(Context ctx, String op, JSONObject req, int peerPid) throws Exception {
        switch (op) {
            case "upd_status": return Updater.get(ctx).status();
            case "upd_check": Updater.get(ctx).checkAsync(true); return Updater.get(ctx).status();
            case "upd_apply": {
                String item = req.optString("item"), ver = req.optString("version", "");
                // 换渠道还没完（可能在等确认降级）：这时的版本信息是临时的，先不接装 Antigravity CLI（10-31 七轮核验）
                // 没装的不存在降级（卸载后重装：界面改完设置紧接着就发这条）
                String cliLabel = EngineMeta.currentCliLabel();
                boolean isCli = "claude".equals(item) || "agy".equals(item) || "codex".equals(item);
                if (isCli && Updater.get(ctx).switchingNow() && Updater.get(ctx).claudeInstalled())
                    return fail(Tr.f("正在切换 {0} 的版本设置，稍后再试", cliLabel));
                // 不带版本号 = 装当前渠道查到的那一版：按那一版判（10-31 六轮核验）
                String chk = ver.trim().isEmpty() ? Updater.get(ctx).latestClaude() : ver;
                if (isCli && Updater.get(ctx).claudeDowngrade(chk)
                    && !PrivAuthGate.ask(ctx, Tr.f("把 {0} 降级到 {1}", cliLabel, chk), PrivIo.caller(peerPid), "upd:" + chk, false))
                    return fail(Tr.f("没有允许，{0} 没有降级", cliLabel));
                // 装的就是判过的这一版：别让 apply 再去读一次可能已被换掉的 claude.latest
                return Updater.get(ctx).apply(item, true, isCli && ver.trim().isEmpty() ? chk : ver);
            }
            case "upd_set": {
                // 换安装包方案（28 / 36）：只能 36 的机器切 28 会被拒，原因原样交给界面弹出来
                String no = req.has("flavor") ? Updater.get(ctx).setFlavor(req.optString("flavor")) : null;
                Updater.get(ctx).set(req, PrivIo.caller(peerPid));
                JSONObject resp = Updater.get(ctx).status();
                if (no != null) resp.put("ok", false).put("refused", true).put("message", no);
                return resp;
            }
            case "upd_verify": return Updater.get(ctx).verifyAsync(req.optBoolean("full", true));
            case "upd_repair": return Updater.get(ctx).repair();
            default: return null;
        }
    }

    /** 通知与工作岛域普通 JSON 分支（仅返回 JSON，不触碰套接字、鉴权与审计）。 */
    static JSONObject handleNotificationOp(Context ctx, String op, JSONObject req) throws Exception {
        switch (op) {
            case "notify_status": return Notify.get(ctx).status();
            case "notify_set": Notify.get(ctx).set(req); return Notify.get(ctx).status();
            case "notify_settings":
                ctx.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return new JSONObject().put("ok", true);
            case "island_status": return Notify.get(ctx).islandStatus();
            case "island_set": Notify.get(ctx).islandSet(req); return Notify.get(ctx).islandStatus();
            case "island_preview": return Notify.get(ctx).islandPreview();
            case "island_promo_settings": Notify.get(ctx).openIslandPromoSettings(); return new JSONObject().put("ok", true);
            case "island_overlay_settings": Notify.get(ctx).openIslandOverlaySettings(); return new JSONObject().put("ok", true);
            default: return null;
        }
    }
}
