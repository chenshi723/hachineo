package ha.chi.neo;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 网关进程的 /proc 身份复核、.gateway.pid 原子落盘与回环端口监听证据（从 GatewayService 拆出控制单文件规模）。 */
final class GatewayProcGuard {
    private static final String GW_PID_FILE = ".gateway.pid";

    private GatewayProcGuard() {}

    /** 从 /proc/<pid>/stat 解析内核 starttime（jiffies，字段 22）；先定位最后一个 ')' 避开 comm 中的空格/括号 */
    static long parseStatStartTime(String stat) {
        if (stat == null || stat.isEmpty()) return -1;
        int rp = stat.lastIndexOf(')');
        if (rp < 0 || rp + 2 >= stat.length()) return -1;
        String[] fields = stat.substring(rp + 2).trim().split("\\s+");
        if (fields.length <= 19) return -1;
        try { return Long.parseLong(fields[19]); } catch (NumberFormatException e) { return -1; }
    }

    static long procStartTime(int pid) {
        if (pid <= 0) return -1;
        try {
            String s = new String(Files.readAllBytes(new File("/proc/" + pid + "/stat").toPath()), StandardCharsets.UTF_8);
            return parseStatStartTime(s);
        } catch (Exception e) { return -1; }
    }

    /** PR_SET_DUMPABLE=0 在安卓 hidepid=invisible 下会让 /proc/<pid> 隐藏返 ENOENT；
     *  改用 Os.kill(pid, 0)：存活且同 UID 返 0，进程已死抛 ESRCH，被其它 UID 复用抛 EPERM */
    static boolean alivePid(int pid) {
        if (pid <= 0) return false;
        try { android.system.Os.kill(pid, 0); return true; } catch (Exception e) { return false; }
    }

    static int procUid(int pid) {
        if (pid <= 0) return -1;
        try { return android.system.Os.stat("/proc/" + pid).st_uid; } catch (Exception e) { return -1; }
    }

    /** 原子落盘网关 pid:starttime（A-06）：startTime==0 表示 hidepid=invisible 下 /proc 不可读时的占位 */
    static void writeGatewayPid(File files, int pid, long startTime) {
        if (files == null || pid <= 0 || startTime < 0) return;
        File dst = new File(files, GW_PID_FILE);
        File tmp = null;
        byte[] data = (pid + ":" + startTime + "\n").getBytes(StandardCharsets.US_ASCII);
        try {
            tmp = File.createTempFile(GW_PID_FILE + ".", ".tmp", files);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
                out.getFD().sync();
            }
            android.system.Os.rename(tmp.getPath(), dst.getPath());
        } catch (Exception e) {
            Log.w(GatewayService.TAG, "原子写入网关 PID 失败: " + e.getMessage());
            if (tmp != null) tmp.delete();
        }
    }

    /** 读取 .gateway.pid：拒绝软链/FIFO/超大文件（防挂死与 OOM），并校验 PID 落在正 32 位整型范围内（防 int 截断成 -1/0/1）。 */
    static long[] readGatewayPid(File files) {
        if (files == null) return null;
        try {
            Path p = new File(files, GW_PID_FILE).toPath();
            BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.size() <= 0 || attrs.size() > 128) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream(64);
            byte[] buf = new byte[129];
            try (InputStream in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (bo.size() + n > 128) return null;
                    bo.write(buf, 0, n);
                }
            }
            String s = new String(bo.toByteArray(), StandardCharsets.US_ASCII).trim();
            int i = s.indexOf(':');
            if (i <= 0) return null;
            long pid = Long.parseLong(s.substring(0, i).trim());
            long st = Long.parseLong(s.substring(i + 1).trim());
            return pid > 0 && pid <= Integer.MAX_VALUE && st >= 0 ? new long[]{ pid, st } : null;
        } catch (Exception e) { return null; }
    }

    /**
     * .gateway.pid 兜底复核决策：
     *   > 0  两侧启动时刻可比对且同 UID（允许 SIGTERM + 复核后 SIGKILL）
     *   == 0 仅 /proc/<pid> 真正不可见（hidepid=invisible + PR_SET_DUMPABLE=0），仅允许礼貌 SIGTERM，绝不 SIGKILL
     *   < 0  拒绝（如 sstart==0 但 curSt>0 说明 /proc 可见却未过 isGatewayCmd 校验，必为无关复用进程）
     */
    static long selectPidFallback(long savedStart, long currentStart, int currentUid, int expectedUid) {
        if (savedStart > 0 && currentStart > 0) {
            return currentUid == expectedUid && sameStartTime(savedStart, currentStart) ? currentStart : -1L;
        }
        if (currentStart <= 0 && currentUid < 0) {
            return 0L;
        }
        return -1L;
    }

    /** 发 SIGTERM / SIGKILL 前核对进程启动时刻，防止 3 秒等待窗口内 PID 复用误杀无关进程（TLA P2） */
    static boolean sameStartTime(long expectedStart, long currentStart) {
        return expectedStart > 0 && currentStart == expectedStart;
    }

    /** SIGKILL 前的纯身份判定（供单测与 /proc 包装共用）。 */
    static boolean sameProcessAlive(boolean alive, int expectedUid, int actualUid, long expectedStart, long actualStart) {
        return alive && expectedUid == actualUid && sameStartTime(expectedStart, actualStart);
    }

    static boolean sameProcessAlive(int pid, long expectedStart, int uid) {
        boolean alive = alivePid(pid);
        int actualUid = alive ? procUid(pid) : -1;
        long actualStart = alive ? procStartTime(pid) : -1;
        return sameProcessAlive(alive, uid, actualUid, expectedStart, actualStart);
    }

    static boolean anySameAlive(Map<Integer, Long> pidStarts, int uid) {
        for (Map.Entry<Integer, Long> e : pidStarts.entrySet()) {
            long st = e.getValue();
            if (st > 0 ? sameProcessAlive(e.getKey(), st, uid) : alivePid(e.getKey())) return true;
        }
        return false;
    }

    /** 安装子进程的 cmdline：install-agy.sh / install-agy.mjs / install-codex.mjs / install-claude.mjs */
    static boolean isInstallerCmd(String cmd) {
        return cmd != null && (cmd.contains("install-agy") || cmd.contains("install-codex") || cmd.contains("install-claude"));
    }

    /** 第二轮清扫准入：带 CCAPP_TOKEN_FILE + 占网关端口 + 非安装子进程 */
    static boolean squattableLeftover(boolean hasTokenEnv, boolean holdsPort, String cmd) {
        return hasTokenEnv && holdsPort && !isInstallerCmd(cmd);
    }

    /** /proc/net/tcp{,6} 里监听网关端口的回环 LISTEN（0A）socket，返回 "socket:[inode]" 集合 */
    static void parseListenSocketInodes(Iterable<String> lines, boolean v6, int port, Set<String> out) {
        String hexPort = String.format("%04X", port);
        for (String ln : lines) {
            String[] p = ln.trim().split("\\s+");
            if (p.length < 10) continue;
            String[] la = p[1].split(":");
            if (la.length != 2 || !la[1].equalsIgnoreCase(hexPort) || !"0A".equalsIgnoreCase(p[3])) continue;
            String ip = la[0];
            boolean loopback = v6
                ? ip.equals("00000000000000000000000000000000")
                || ip.equals("00000000000000000000000001000000")
                || ip.equals("0000000000000000FFFF00000100007F")
                || ip.equals("0000000000000000FFFF00000200007F")
                : ip.equals("0100007F") || ip.equals("0200007F") || ip.equals("00000000");
            if (loopback) out.add("socket:[" + p[9] + "]");
        }
    }

    static Set<String> listenSocketInodes(int port) {
        Set<String> out = new HashSet<>();
        for (String f : new String[]{"/proc/net/tcp", "/proc/net/tcp6"}) {
            boolean v6 = f.endsWith("6");
            List<String> lines;
            try { lines = Files.readAllLines(new File(f).toPath()); } catch (Exception e) { continue; }
            parseListenSocketInodes(lines, v6, port, out);
        }
        return out;
    }

    static boolean pidHoldsSocket(int pid, Set<String> sockets) {
        if (sockets == null || sockets.isEmpty()) return false;
        File[] fds = new File("/proc/" + pid + "/fd").listFiles();
        for (File fd : fds == null ? new File[0] : fds) {
            try {
                String target = Files.readSymbolicLink(fd.toPath()).toString();
                if (sockets.contains(target)) return true;
            } catch (Exception ignored) { /* 进程退出或 fd 已关闭时跳过 */ }
        }
        return false;
    }

    static boolean holdsGatewayPort(int pid, int port) {
        return pidHoldsSocket(pid, listenSocketInodes(port));
    }
}
