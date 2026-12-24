package ha.chi.neo;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;
import org.json.JSONObject;

/**
 * Priv 的安全门禁、会话口令链/网关作证、限时免确认、无守卫放行与原生二次确认弹窗引擎。
 * 从 Priv.java 拆出以控制根包单文件体积，所有安全边界、锁顺序与并发语义保持 100% 等价。
 */
final class PrivAuthGate {
    // ── 高风险命令要用户点头（审查 v0513b 中-3）──
    // 套接字只认同一个 uid，可工具链里跑的一切（npm 的安装脚本、克隆来的 Makefile、模型跑的命令）都是这个 uid，
    // 环境变量谁都能伪造，分不出是 Claude、用户在终端，还是混进来的脚本；发请求的一方完全控制 argv。
    // 所以只有 PrivRules 逐词认得清的查看类命令直接跑，其余一律弹原生对话框问。
    // 「不再问」只对一字不差的同一条命令生效（不然用户放行一条，混进来的脚本跟着搭车）；同一时间只问一条；
    // 应用不在前台就直接拒绝（后台弹不出来，空等 60 秒还占线程）。问的时候设备工具不许动屏幕（见 DeviceTools.call），
    // 免得自己把「允许」点了。
    private static final ConcurrentHashMap<String, Long> TRUST = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Object[]> ASKS = new ConcurrentHashMap<>();

    // 「截屏给 Claude」是用户在界面上点的：界面经原生桥（带口令，外面的脚本拿不到）领一个一次性截屏码，
    // 网关直接经套接字把它连同请求递过来（不经命令行和环境变量，别的进程看不到）；码只放行 sh -c "screencap -p"，
    // 25 秒＋延时内最多两次（失败会重试一次）
    private static volatile String shotCode;
    private static volatile long shotUntil;
    private static final AtomicInteger shotLeft = new AtomicInteger();

    // ── 免确认 ──
    // 总开关（设置页，打开时原生对话框给免责说明、用户点头才生效）与「本会话都允许」的会话口令（只在内存里）
    private static final Set<String> SESS_OK = Collections.newSetFromMap(new ConcurrentHashMap<>());
    /** 免确认是限时的：同意时存的是到期时刻（和同意一起签名，改不了），到点自动关。旧版存的 "1" 当作已到期 */
    private static final Object NOASK_GATE = new Object();
    static final long NOASK_MAX = 7L * 24 * 3600 * 1000;
    private static volatile long renewalGeneration;
    private static final String RENEWAL_HINT = "expiredNoAskMinutes";

    private static final Set<String> GATEWAY_ONLY_OPS = Set.of(
        "upd_set", "upd_apply", "upd_verify", "upd_repair",
        "dev_set", "keepalive",
        "shz_install", "shz_autostart", "shz_adb_keepalive", "shz_split_settings", "shz_repair", "shz_pair",
        "open_app_settings", "notify_settings", "a11y_settings", "open_manager",
        "notify_set", "island_set", "island_preview", "island_promo_settings", "island_overlay_settings",
        "share_logs", "share_file", "private_backup"
    );

    private static final Set<String> FOREGROUND_ONLY_OPS = Set.of(
        "upd_set", "dev_set", "share_logs", "share_file", "private_backup"
    );

    private PrivAuthGate() {}

    static String armShot(int delaySec) {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        shotLeft.set(2);
        shotUntil = PrivBinderHelper.monoMs() + (Math.max(0, Math.min(30, delaySec)) + 25) * 1000L;
        return shotCode = sb.toString();
    }

    static boolean shotArmed(String[] argv, String code) {
        if (!(argv.length == 3 && "-c".equals(argv[1]) && "screencap -p".equals(argv[2]) && ("/system/bin/sh".equals(argv[0]) || "sh".equals(argv[0])))) return false;
        String want = shotCode;
        if (want == null || code == null || !MessageDigest.isEqual(want.getBytes(), code.getBytes())) return false;
        return PrivBinderHelper.monoMs() < shotUntil && shotLeft.getAndDecrement() > 0;
    }

    static boolean asking() { return !ASKS.isEmpty(); }

    static boolean isValidSessionToken(String tok) { return tok != null && tok.matches("[0-9a-f]{32}"); }
    static boolean isSessionAllowed(String sess) { return isSessionAllowed(SESS_OK, sess); }
    static boolean isSessionAllowed(Set<String> set, String sess) { return set != null && isValidSessionToken(sess) && set.contains(sess); }
    static boolean recordSessionAllowed(Set<String> set, String sess) {
        if (set == null || !isValidSessionToken(sess)) return false;
        if (set.size() > 64) set.clear();
        set.add(sess);
        return true;
    }

    static String screenPromptKey(String tool) {
        return DeviceTools.isScreenInput(tool) ? "dev:screen_input" : "dev:screen_read";
    }

    static String noAskDurationLabel(int minutes) {
        if (minutes % 1440 == 0) return Tr.f("{0} 天", minutes / 1440);
        return Tr.f("{0} 小时", minutes / 60);
    }

    private static SharedPreferences renewalHints(Context ctx) { return ctx.getSharedPreferences("priv", Context.MODE_PRIVATE); }
    private static void clearRenewal(Context ctx) { renewalGeneration++; renewalHints(ctx).edit().remove(RENEWAL_HINT).apply(); }
    private static int expiredDuration(Context ctx) {
        try {
            int minutes = renewalHints(ctx).getInt(RENEWAL_HINT, 0);
            return NoAskDuration.supports(minutes) ? minutes : 0;
        } catch (ClassCastException e) { return 0; }
    }

    static boolean noAsk(Context ctx) { return activeNoAskValue(ctx) != null; }
    static long noAskUntil(Context ctx) { return NoAskDuration.until(activeNoAskValue(ctx)); }

    /** 仅在「全部放行 + 无守卫放行」同时生效且未开启安全模式时跳过原生二次确认；任意异常按关闭处理。 */
    static boolean isNoGuardBypassInHome(File home) {
        if (home == null || new File(home, ".ccapp-safe-mode").isFile() || !new File(home, ".ccapp-noguard").isFile()) return false;
        File f = new File(home, "ccapp-settings.json");
        if (!f.isFile() || f.length() > (4 << 20)) return false;
        try {
            Map<String, Object> j = ha.chi.neo.ui.model.MiniJson.asObj(
                ha.chi.neo.ui.model.MiniJson.parse(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)));
            return "bypassPermissions".equals(ha.chi.neo.ui.model.MiniJson.str(j, "permissionMode", ""));
        } catch (Exception ignored) { /* 异常按关闭处理 */ return false; }
    }

    static boolean isNoGuardBypass(Context c) {
        File d = c == null ? null : c.getFilesDir();
        return d != null && isNoGuardBypassInHome(new File(d, "home"));
    }

    static String activeNoAskValue(Context ctx) {
        synchronized (NOASK_GATE) {
            String value = Consent.get(ctx, Consent.NOASK);
            if (value == null) return null;
            long until = NoAskDuration.until(value), now = System.currentTimeMillis();
            int minutes = NoAskDuration.minutes(value);
            if (until <= now || until > now + NOASK_MAX + 60000) {
                boolean expired = until > 0 && until <= now && minutes > 0;
                clearRenewal(ctx);
                Consent.revoke(ctx, Consent.NOASK);
                if (expired) renewalHints(ctx).edit().putInt(RENEWAL_HINT, minutes).apply();
                Log.w(Priv.TAG, "特权命令免确认到期，已关闭");
                return null;
            }
            return value;
        }
    }

    static JSONObject handleNoAskSwitch(Context ctx, JSONObject req, int peerPid) throws Exception {
        boolean on = req.optBoolean("enable", false);
        int hours = req.optInt("hours", 24);
        int minutes = req.optInt("minutes", hours >= 1 && hours <= 168 ? hours * 60 : NoAskDuration.DEFAULT);
        final int selected = NoAskDuration.supports(minutes) ? minutes : NoAskDuration.DEFAULT;
        String pageVisit = on ? PageConsent.consume(ctx, req.optString("pageTicket"), "noask", String.valueOf(selected)) : null;
        String until = Tr.f("{0} 后自动关闭，恢复逐条确认。", noAskDurationLabel(selected));
        if (on && !noAsk(ctx) && !confirm(ctx, Tr.t("特权命令不再逐条确认（风险自负）") + "\n\n"
                + Tr.f("打开后，{0}、终端和本机其他程序发来的特权命令都不再弹框问你，直接以 Shizuku（shell）身份执行，{1} 在后台时也一样。这类命令能装卸应用、改权限和系统设置。", EngineMeta.currentEngineDisplayName(), EngineMeta.currentAppLabel()) + "\n\n"
                + Tr.f("命令写错、模型判断失误、或者混进来的脚本，都可能造成数据丢失、应用异常甚至需要恢复出厂设置。打开即表示你了解并自行承担这些风险，{0} 及其作者不对由此造成的损失负责。", EngineMeta.currentAppLabel()) + "\n\n"
                + Tr.f("涉及 {0} 自身、Shizuku / Sui 的命令会尽量拦下来再问你，但拦不住所有写法（比如藏在脚本文件里的）。随时可以在设置里关掉。", EngineMeta.currentAppLabel()) + "\n\n"
                + until, PrivIo.caller(peerPid), "noask")) {
            return new JSONObject().put("ok", false).put("message", Tr.t("没有确认，仍然逐条询问"));
        }
        synchronized (NOASK_GATE) {
            if (!on || !noAsk(ctx)) {
                clearRenewal(ctx);
                if (on) Consent.grant(ctx, Consent.NOASK, NoAskDuration.value(selected, System.currentTimeMillis()), pageVisit);
                else Consent.revoke(ctx, Consent.NOASK);
            }
        }
        Log.w(Priv.TAG, "特权命令免确认 " + (on ? "打开" : "关闭"));
        return new JSONObject().put("ok", true).put("noask", on);
    }

    /** 动到本应用、Shizuku / Sui 自己的命令：开了免确认也照样问。规则见 PrivRules.touchesSelf */
    static boolean touchesSelf(Context ctx, String text) { return PrivRules.touchesSelf(text, ctx.getPackageName()); }

    /** 会话口令（32 位十六进制）。不认发起方自己的环境变量：同 uid 的进程都能读到别的会话的口令，再塞进自己的环境冒用（审查 0601 高-1）。 */
    static boolean isGatewayPeer(int pid) {
        return isGatewayPeerWith(pid, android.os.Process.myPid(), GatewayService::isGatewayPid, PrivAuthGate::ppid, PrivAuthGate::proc);
    }

    static boolean isGatewayPeerWith(
            int pid,
            int myPid,
            IntPredicate liveGwCheck,
            IntUnaryOperator ppidFn,
            BiFunction<Integer, String, String> procFn) {
        if (pid <= 0) return false;
        if (liveGwCheck != null && liveGwCheck.test(pid)) return true;
        if (myPid <= 0 || ppidFn == null || procFn == null) return false;
        if (ppidFn.applyAsInt(pid) != myPid) return false;
        String cmd = procFn.apply(pid, "cmdline");
        return cmd != null && cmd.contains("server.mjs");
    }

    static boolean devToolRequiresAsk(String tool) {
        return "clipboard_read".equals(tool)
            || "clipboard_write".equals(tool)
            || "open".equals(tool)
            || "share_file".equals(tool);
    }

    static boolean requiresGatewayPeer(String op) { return op != null && GATEWAY_ONLY_OPS.contains(op); }
    static boolean requiresForegroundOp(String op) { return op != null && FOREGROUND_ONLY_OPS.contains(op); }
    static String needForegroundMsg() { return Tr.f("请先把 {0} 切到前台", EngineMeta.currentAppLabel()); }

    static String hostOpGateError(String op, boolean gatewayPeer, boolean inForeground) {
        if (requiresGatewayPeer(op) && !gatewayPeer) return "只允许网关发起这项操作";
        if (requiresForegroundOp(op) && !inForeground) return needForegroundMsg();
        return null;
    }

    static String checkHostOpGate(String op, int pid) {
        boolean needGw = requiresGatewayPeer(op), needFg = requiresForegroundOp(op);
        if (!needGw && !needFg) return null;
        return hostOpGateError(op, !needGw || isGatewayPeer(pid), !needFg || foreground());
    }

    static String sessToken(int pid) { return chainToken(pid, android.os.Process.myPid()); }
    /** me：本应用的进程号（拆出来是为了能在宿主上测） */
    static String chainToken(int pid, int me) {
        return chainTokenWith(pid, me, PrivAuthGate::ppid, PrivAuthGate::proc, PrivAuthGate::witness);
    }

    static String chainTokenWith(
            int pid,
            int me,
            IntUnaryOperator ppidFn,
            BiFunction<Integer, String, String> procFn,
            BiFunction<Integer, Integer, String> witnessFn) {
        if (pid <= 1 || me <= 1 || ppidFn == null || procFn == null || witnessFn == null) return null;
        int below = 0, cur = pid;
        for (int i = 0; i < 64 && cur > 1; i++) {
            int pp = ppidFn.applyAsInt(cur);
            if (pp <= 0) return null;
            // 网关经引导起时命令行里是 boot.mjs 的原文，原文里也有 "server.mjs"（GatewayService.spawnGateway）；
            // 若 cur 或 below 开了 nodump 读不到 cmdline/environ，回退问网关作证（Wave 3 4.5 + C4-P0-07）
            if (pp == me) {
                if (below <= 0) return null;
                String cmd = procFn.apply(cur, "cmdline");
                if (cmd != null && cmd.contains("server.mjs")) {
                    String tok = envTokenWith(below, procFn);
                    if (isValidSessionToken(tok)) return tok;
                }
                String wt = witnessFn.apply(cur, below);
                return isValidSessionToken(wt) ? wt : null;
            }
            if (pp != 1) {
                String ppCmd = procFn.apply(pp, "cmdline");
                if (ppidFn.applyAsInt(pp) <= 0 || ppCmd == null || ppCmd.isEmpty()) {
                    String wt = witnessFn.apply(pp, cur);
                    return isValidSessionToken(wt) ? wt : null;
                }
            }
            below = cur; cur = pp;
        }
        return null;
    }

    /** 校验网关作证响应（C4-P0-07）：拒绝空口令、非法格式、无人值守/共享/错配标志或签名不符，杜绝跨会话串权。 */
    static String verifyWitnessJson(String body, String nonce, int anc, int top, Priv.WitnessMacVerifier verifier) {
        if (body == null || body.isEmpty() || nonce == null || nonce.isEmpty() || anc <= 1 || top <= 1 || verifier == null) return null;
        try {
            Map<String, Object> j = ha.chi.neo.ui.model.MiniJson.asObj(ha.chi.neo.ui.model.MiniJson.parse(body));
            if (j.isEmpty()) return null;
            if (Boolean.TRUE.equals(j.get("unattended")) || Boolean.TRUE.equals(j.get("shared"))
                    || Boolean.TRUE.equals(j.get("ambiguous")) || Boolean.TRUE.equals(j.get("pidMismatch"))) return null;
            if (j.containsKey("isolated") && !Boolean.TRUE.equals(j.get("isolated"))) return null;
            String tok = ha.chi.neo.ui.model.MiniJson.str(j, "tok", ""), mac = ha.chi.neo.ui.model.MiniJson.str(j, "mac", "");
            if (!isValidSessionToken(tok) || mac.isEmpty()) return null;
            return verifier.verify(nonce, anc, top, tok, mac) ? tok : null;
        } catch (Exception ignored) { /* 畸形作证响应按拒绝处理 */ return null; }
    }

    /** 问网关：anc（看不见的祖先）、top（它下面看得见的那个）是不是它起的某一轮会话，口令是什么。应答按派生钥匙验签 */
    static String witness(int anc, int top) {
        if (anc <= 1 || top <= 1) return null;
        try {
            byte[] nb = new byte[16];
            new SecureRandom().nextBytes(nb);
            StringBuilder n = new StringBuilder();
            for (byte x : nb) n.append(String.format("%02x", x));
            HttpURLConnection c = Env.gateway("/api/priv/witness?n=" + n + "&anc=" + anc + "&top=" + top);
            c.setConnectTimeout(800); c.setReadTimeout(1500);
            try {
                if (c.getResponseCode() != 200) return null;
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) { byte[] b = new byte[1024]; for (int k; bo.size() < 4096 && (k = in.read(b)) > 0; ) bo.write(b, 0, k); }
                String tok = verifyWitnessJson(new String(bo.toByteArray(), StandardCharsets.UTF_8), n.toString(), anc, top, Env::witnessOk);
                if (tok == null) Log.w(Priv.TAG, "网关作证未通过核验");
                return tok;
            } finally { c.disconnect(); }
        } catch (Exception e) { Log.w(Priv.TAG, "问网关作证失败：" + e.getMessage()); return null; }
    }

    /** /proc/<pid>/stat 的父进程号；进程名里可能有空格和括号，从最后一个 ')' 后面数 */
    static int ppid(int pid) {
        String s = proc(pid, "stat");
        int r = s.lastIndexOf(')');
        if (r < 0) return -1;
        try { return Integer.parseInt(s.substring(r + 2).split(" ")[1]); } catch (Exception e) { return -1; }
    }

    private static String envTokenWith(int pid, BiFunction<Integer, String, String> procFn) {
        String env = procFn.apply(pid, "environ");
        if (env == null || env.isEmpty()) return null;
        for (String kv : env.split("\0")) if (kv.startsWith("CCAPP_PRIV_SESS=")) {
            String v = kv.substring(16);
            return v.matches("[0-9a-f]{32}") ? v : null;
        }
        return null;
    }

    private static String proc(int pid, String f) {
        try { return new String(Files.readAllBytes(new File("/proc/" + pid + "/" + f).toPath()), StandardCharsets.UTF_8); }
        catch (Exception e) { return ""; }
    }

    static boolean trustable(String[] argv, String cwd, JSONObject env) {
        if (env != null || !"/".equals(cwd)) return false;
        // 直接起某个程序（不是 sh -c）：程序本身就是文件，内容随时能换
        if (!(argv.length == 3 && "-c".equals(argv[1]) && ("/system/bin/sh".equals(argv[0]) || "sh".equals(argv[0])))) return false;
        for (int i = 1; i < argv.length; i++) if (argv[i].indexOf('/') >= 0) return false;
        return true;
    }

    static boolean foreground() {
        ActivityManager.RunningAppProcessInfo i = new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(i);
        return i.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
    }

    /** 别的模块要用户点头时用（只给「允许这一次」） */
    static boolean confirm(Context ctx, String text, String who, String key) { return ask(ctx, text, who, key, false); }

    /** 将内部确认来路 key 映射到弹窗类型（P3-03：精确区分链接、其他打开动作、分享、读屏与降级，不误报为浏览器或 Shizuku） */
    static String dialogKind(boolean trustable, String key) {
        if (trustable || key == null) return "";
        return "noask".equals(key) ? "noask"
            : key.startsWith("apk:") ? "apk"
            : ("cli:open_url".equals(key) || "dev:open:url".equals(key)) ? "url"
            : ("dev:open".equals(key) || key.startsWith("dev:open:")) ? "dev_open"
            : ("cli:clip_set".equals(key) || "dev:clipboard_write".equals(key)) ? "clip_set"
            : ("cli:clip_get".equals(key) || "dev:clipboard_read".equals(key)) ? "clip_get"
            : "dev:share_file".equals(key) ? "share_file"
            : ("dev:screen".equals(key) || "dev:screen_read".equals(key) || "dev:screen_input".equals(key)) ? "screen"
            : (key.startsWith("upd:") || key.startsWith("devkit:")) ? "downgrade"
            : "";
    }

    /** trustable = false：只给「允许这一次」。命令里引用了文件（或工作目录不是根）时，信任的是文本不是文件内容，
     *  别人把文件换掉再原样发一遍就搭上车了（10-31 三轮复核） */
    static boolean ask(Context ctx, String cmd, String who, String key, boolean trustable) {
        return ask(ctx, cmd, who, key, trustable, null, false);
    }

    static boolean ask(Context ctx, String cmd, String who, String key, boolean trustable, String sess, boolean canRenew) {
        Long t = trustable ? TRUST.get(key) : null;
        if (t != null && PrivBinderHelper.monoMs() < t) return true;
        if (cmd.length() > 4000) return false;
        String id = Long.toHexString(System.nanoTime()) + Integer.toHexString((int) (Math.random() * 0x7fffffff));
        CountDownLatch done = new CountDownLatch(1);
        int expired;
        long generation;
        synchronized (NOASK_GATE) {
            expired = canRenew && !noAsk(ctx) ? expiredDuration(ctx) : 0;
            generation = renewalGeneration;
        }
        Object[] slot = { done, Boolean.FALSE, Boolean.FALSE, Boolean.FALSE, expired, generation };
        synchronized (ASKS) {
            if (!ASKS.isEmpty() || !foreground()) return false;
            ASKS.put(id, slot);
        }
        try {
            ctx.startActivity(MainActivity.internal(ctx, MainActivity.ACTION_PRIV_OK).putExtra("id", id)
                .putExtra("cmd", cmd).putExtra("who", who).putExtra("trust", trustable).putExtra("sess", isValidSessionToken(sess))
                .putExtra("kind", dialogKind(trustable, key))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            done.await(60, TimeUnit.SECONDS);
        } catch (Exception e) { Log.w(Priv.TAG, "问不了用户", e); }
        finally { ASKS.remove(id); MainActivity.dropPriv(id); }
        if (trustable && Boolean.TRUE.equals(slot[2])) {
            if (TRUST.size() > 64) TRUST.clear();
            TRUST.put(key, PrivBinderHelper.monoMs() + 10 * 60_000L);
        }
        if (Boolean.TRUE.equals(slot[1]) && Boolean.TRUE.equals(slot[3]) && recordSessionAllowed(SESS_OK, sess)) {
            Log.i(Priv.TAG, "这个会话后面的特权命令不再逐条问（" + who + "）");
        }
        return Boolean.TRUE.equals(slot[1]);
    }

    static int renewalDuration(String id) {
        Object[] slot = id == null ? null : ASKS.get(id);
        return slot != null && (long) slot[5] == renewalGeneration ? (int) slot[4] : 0;
    }

    static void renewAndAllow(Context ctx, Activity activity, String id, int minutes, Consumer<Boolean> complete) {
        Object[] slot = id == null ? null : ASKS.get(id);
        if (slot == null || renewalDuration(id) == 0 || !NoAskDuration.supports(minutes)) {
            complete.accept(false);
            return;
        }
        long generation = (long) slot[5];
        Consent.grantAfterVerification(activity, Consent.NOASK, NoAskDuration.value(minutes, System.currentTimeMillis()),
            () -> ASKS.get(id) == slot && renewalGeneration == generation
                && ((CountDownLatch) slot[0]).getCount() > 0,
            saved -> {
                if (saved) {
                    synchronized (NOASK_GATE) {
                        if (renewalGeneration == generation) clearRenewal(ctx);
                    }
                    answer(id, 1);
                }
                complete.accept(saved);
            });
    }

    /** 对话框的回答：how 0=拒绝 1=允许这一次 2=允许，这条命令 10 分钟内不再问 3=允许，这个会话后面的都不再问 */
    static void answer(String id, int how) {
        Object[] slot = id == null ? null : ASKS.get(id);
        if (slot == null) return;
        slot[2] = how == 2;
        slot[3] = how == 3;
        slot[1] = how > 0;
        ((CountDownLatch) slot[0]).countDown();
    }
}
