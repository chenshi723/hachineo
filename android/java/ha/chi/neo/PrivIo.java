package ha.chi.neo;

import android.content.Context;
import android.net.LocalSocket;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

/** Priv 套接字帧读写、流泵送、静默安装与特权命令审计日志助手（从 Priv.java 拆出以控制根文件体积）。 */
final class PrivIo {
    private static final int AUDIT_MAX = 1 << 20;

    private PrivIo() {}

    static String cleanInstallLog(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || "STARTED".equals(t) || "INSTALL_FAILED".equals(t)) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(t);
        }
        return sb.toString();
    }

    static String pipeInstall(Context ctx, File apk, boolean reopenUi, String version, String stageApk, String stageLog) {
        try {
            String pkg = ctx.getPackageName();
            String sha = Installer.sha256(apk);
            java.lang.Process p = Priv.newProcess(new String[]{"/system/bin/sh", "-c", "rm -f " + stageApk + " && cat > " + stageApk + " && chmod 644 " + stageApk}, null, "/");
            try (InputStream in = new FileInputStream(apk); OutputStream o = p.getOutputStream()) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            }
            if (!Priv.waitProcess(p, 30_000) || p.exitValue() != 0) {
                try { p.destroy(); } catch (Throwable ignored) { /* 清理超时进程 */ }
                Priv.runRc("rm -f " + stageApk);
                return Tr.t("[失败] 写不进 ") + stageApk;
            }
            String appLabel = EngineMeta.currentAppLabel(), noteTag = EngineMeta.currentSlug() + "-updated";
            String mainCmp = EngineMeta.mainActivityComponent(pkg), svcCmp = EngineMeta.gatewayServiceComponent(pkg);
            String note = "cmd notification post -t \"" + Priv.shq(Tr.f("{0} 已更新到 v{1}（系统不让它在后台自己启动）", appLabel, version)) + "\"";
            String notify = "{ " + note + " -c \"activity -n " + mainCmp + "\" " + noteTag + " \"" + Priv.shq(Tr.t("点此打开即可继续使用")) + "\""
                + " || " + note + " " + noteTag + " \"" + Priv.shq(Tr.f("打开 {0} 即可继续使用", appLabel)) + "\"; } >> " + stageLog + " 2>&1";
            String up = "dumpsys activity activities | grep -qE \"ResumedActivity.*" + pkg + "/\"";
            String postOk = "sleep 2; am start-foreground-service -n " + svcCmp + " >> " + stageLog + " 2>&1"
                + (reopenUi ? "; ok=; for i in 1 2 3; do am start -W -n " + mainCmp + " >> " + stageLog + " 2>&1; sleep 3; "
                     + "if " + up + "; then ok=1; break; fi; echo \"界面没起来（第 $i 次）\" >> " + stageLog + "; done; [ -n \"$ok\" ] || " + notify
                   : "; grep -q Error " + stageLog + " && " + notify)
                + "; rm -f " + stageLog;
            String job = "echo STARTED > " + stageLog + "; ok_pm=; "
                + "if [ \"$(sha256sum " + stageApk + " | cut -d\" \" -f1)\" = " + sha + " ]; then pm install -r " + stageApk + " >> " + stageLog + " 2>&1 && ok_pm=1; else echo \"Error: 安装包被换过\" >> " + stageLog + "; fi; "
                + "rm -f " + stageApk + "; "
                + "if [ -n \"$ok_pm\" ]; then " + postOk + "; else echo INSTALL_FAILED >> " + stageLog + "; sleep 90; rm -f " + stageLog + "; fi";
            String[] sr = Priv.runRc("setsid /system/bin/sh -c '" + job + "' < /dev/null > /dev/null 2>&1 &");
            if (!"0".equals(sr[0])) {
                Priv.runRc("rm -f " + stageApk + " " + stageLog);
                return Tr.t("[失败] ") + sr[1];
            }
            for (int i = 0; i < 75; i++) {
                Thread.sleep(1000);
                String[] r = Priv.runRc("cat " + stageLog);
                if (i >= 3 && (!"0".equals(r[0]) || r[1].isEmpty())) {
                    Priv.runRc("rm -f " + stageApk + " " + stageLog);
                    return Tr.t("[失败] ") + (r[1].isEmpty() ? "setsid install did not start" : r[1]);
                }
                if ("0".equals(r[0]) && (r[1].contains("Failure") || r[1].contains("Error") || r[1].contains("Exception") || r[1].contains("INSTALL_FAILED"))) {
                    Priv.runRc("rm -f " + stageApk + " " + stageLog);
                    String clean = cleanInstallLog(r[1]);
                    return clean.isEmpty() ? r[1].trim() : clean;
                }
            }
            String[] last = Priv.runRc("cat " + stageLog);
            Priv.runRc("rm -f " + stageApk + " " + stageLog);
            String clean = "0".equals(last[0]) ? cleanInstallLog(last[1]) : "";
            return !clean.isEmpty() ? clean : Tr.t("[失败] ") + (last[1].isEmpty() ? "pm install timeout" : last[1]);
        } catch (Throwable t) {
            if (stageApk != null || stageLog != null) {
                try { Priv.runRc("rm -f " + (stageApk != null ? stageApk : "") + " " + (stageLog != null ? stageLog : "")); }
                catch (Throwable ignored) { /* 异常退出尽力清理暂存文件 */ }
            }
            return Tr.t("[失败] ") + t;
        }
    }

    /** 发起方：看连上来的进程（priv.mjs）继承的环境变量，再看它的父进程是不是 cc-mem。 */
    static String caller(int pid) {
        if (pid <= 0) return "?";
        try {
            byte[] env = Files.readAllBytes(new File("/proc/" + pid + "/environ").toPath());
            String e = "\0" + new String(env, StandardCharsets.UTF_8) + "\0";
            String parent = "";
            try {
                String st = new String(Files.readAllBytes(new File("/proc/" + pid + "/stat").toPath()), StandardCharsets.UTF_8);
                String ppid = st.substring(st.lastIndexOf(')') + 2).split(" ")[1];
                parent = new String(Files.readAllBytes(new File("/proc/" + ppid + "/cmdline").toPath()), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                // 父进程已退出或不可读时跳过
            }
            return resolveCaller(e, parent, EngineMeta.currentIsCodex());
        } catch (Exception ignored) {
            // /proc/<pid> 不可读时按 other 记账
        }
        return "other";
    }

    static String resolveCaller(String e, String parent, boolean codexEngine) {
        if (parent != null && parent.contains("cc-mem")) return "cc-mem";
        if (e != null) {
            if (e.contains("\0CCAPP_RUN=1\0")) return (e.contains("\0CCAPP_ENGINE=codex\0") || codexEngine) ? "codex" : "agy";
            if (e.contains("\0CCAPP_TERMINAL=1\0")) return "terminal";
            if (e.contains("\0CCAPP_PORT=")) return "gateway";
        }
        return "other";
    }

    static synchronized void audit(Context ctx, long t0, String who, JSONObject req, int rc, long ms) {
        try {
            JSONArray a = req.optJSONArray("argv");
            StringBuilder cmd = new StringBuilder();
            if (a != null) {
                if (a.length() == 3 && "/system/bin/sh".equals(a.optString(0)) && "-c".equals(a.optString(1))) cmd.append(a.optString(2));
                else for (int i = 0; i < a.length(); i++) { if (i > 0) cmd.append(' '); cmd.append(a.optString(i)); }
            }
            String c = cmd.length() > 600 ? cmd.substring(0, 600) + "…" : cmd.toString();
            JSONObject o = new JSONObject().put("t", t0).put("by", who).put("cmd", c).put("rc", rc).put("ms", ms);
            File f = new File(ctx.getFilesDir(), Priv.AUDIT);
            f.getParentFile().mkdirs();
            if (f.length() > AUDIT_MAX) f.renameTo(new File(f.getPath() + ".1"));
            try (FileOutputStream w = new FileOutputStream(f, true)) { w.write((o + "\n").getBytes(StandardCharsets.UTF_8)); }
        } catch (Exception e) {
            Log.w(Priv.TAG, "审计日志没写成", e);
        }
    }

    /** 把客户端还在发的东西读干净，直到它关闭（最多等 5 秒）。 */
    static void drain(LocalSocket sock, InputStream in) {
        try {
            sock.setSoTimeout(5000);
            byte[] b = new byte[4096];
            while (in.read(b) >= 0) { }
        } catch (IOException ignored) {
            // 排空超时或客户端已断开
        }
    }

    static Thread pump(InputStream src, DataOutputStream out, int type, java.lang.Process p) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[16384];
            int n;
            try {
                while (true) {
                    try { if ((n = src.read(buf)) <= 0) return; } catch (IOException e) { return; }
                    // 输出送不回去 = 客户端已经走了：停掉还在跑的命令
                    try { synchronized (out) { out.writeByte(type); out.writeInt(n); out.write(buf, 0, n); out.flush(); } }
                    catch (IOException e) { stopIfAlive(p, "输出送不回客户端"); return; }
                }
            } finally {
                try { src.close(); } catch (IOException ignored) { /* 忽略收尾关闭错误 */ }
            }
        }, "priv-out" + type);
        t.start();
        return t;
    }

    static void stopIfAlive(java.lang.Process p, String why) {
        try {
            if (Priv.processAlive(p)) {
                Log.w(Priv.TAG, "特权命令还在跑，" + why + "，停掉");
                p.destroy();
            }
        } catch (Throwable ignored) {
            // 进程已在销毁瞬间退出
        }
    }

    static void frame(DataOutputStream out, int type, byte[] b) throws IOException {
        synchronized (out) { out.writeByte(type); out.writeInt(b.length); out.write(b); out.flush(); }
    }

    static void frameExit(DataOutputStream out, int rc) throws IOException {
        synchronized (out) { out.writeByte(3); out.writeInt(4); out.writeInt(rc); out.flush(); }
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c; (c = in.read()) >= 0 && c != '\n'; ) {
            if (b.size() >= (4 << 20)) throw new IOException("line too long");
            b.write(c);
        }
        return b.toString("UTF-8");
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return b.toByteArray();
    }
}
