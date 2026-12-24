package ha.chi.neo;

import java.io.IOException;
import java.net.ServerSocket;

/**
 * G1/A6：GatewayService.squatted() 第二轮清扫只凭 CCAPP_TOKEN_FILE 环境变量就 SIGKILL，
 * 正在安装 agy 的子进程（install-agy.sh / 下载）也会被杀，安装失败 rc=137（agycodroid 1.0.2 同类事故原样重现）。
 * 修复方向：清扫准入必须同时有端口证据——候选进程占着网关端口（/proc/net/tcp{,6} + /proc/<pid>/fd），
 * 且 cmdline 不是安装子进程；只带标记、不占端口的进程（安装子进程、网关后代）一律不碰。
 * 纯逻辑回归：用安卓桩（android.jar）编译运行，不碰安卓运行时；端口证据在 JVM 上用真实 ServerSocket 验。
 */
public class GatewaySquattedTest {
    static int fail = 0;
    static void eq(String what, boolean got, boolean want) {
        boolean ok = got == want;
        if (!ok) fail++;
        System.out.println((ok ? "✓ " : "✗ ") + what + "（得到 " + got + "，期望 " + want + "）");
    }

    public static void main(String[] a) throws IOException {
        // ── 安装子进程的 cmdline：认得出来就挡一道 ──
        eq("G1 install-agy.sh 是安装子进程",
            GatewayService.isInstallerCmd("bash /data/usr/bin/install-agy.sh --yes"), true);
        eq("G1 install-agy.mjs --check 是安装子进程",
            GatewayService.isInstallerCmd("node /data/usr/bin/install-agy.mjs --check"), true);
        eq("G1 install-claude.mjs 是安装子进程",
            GatewayService.isInstallerCmd("node /data/usr/bin/install-claude.mjs"), true);
        eq("G1 网关本体不是安装子进程",
            GatewayService.isInstallerCmd("node --input-type=module -e /data/files/app 9893"), false);
        eq("G1 claude 子进程不是安装子进程",
            GatewayService.isInstallerCmd("node /data/usr/bin/claude.mjs"), false);

        // ── 清扫准入：标记 + 占端口 + 非安装，三者缺一不可 ──
        eq("G1 标记+占端口+非安装：可清扫（冒牌网关）",
            GatewayService.squattableLeftover(true, true, "node /tmp/evil-gw.mjs"), true);
        eq("G1 只带标记、不占端口：不可清扫（安装子进程/网关后代）",
            GatewayService.squattableLeftover(true, false, "bash /data/usr/bin/install-agy.sh"), false);
        eq("G1 占端口但 cmdline 是安装子进程：不可清扫（安装器万一起本地服务也不杀）",
            GatewayService.squattableLeftover(true, true, "bash /data/usr/bin/install-agy.sh"), false);
        eq("G1 占端口但没带标记：不可清扫（别的应用，别碰）",
            GatewayService.squattableLeftover(false, true, "node /tmp/other.mjs"), false);
        eq("G1 既无标记又不占端口：不可清扫",
            GatewayService.squattableLeftover(false, false, "node /tmp/other.mjs"), false);

        // ── 端口解析纯逻辑（Android 10+ 真机 SELinux 禁止 untrusted_app 读 /proc/net/tcp{,6}，样本解析两端必跑）──
        java.util.Set<String> parsed = new java.util.HashSet<>();
        GatewayService.parseListenSocketInodes(java.util.Arrays.asList(
            "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode",
            "   0: 0100007F:26A5 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10305        0 11111 1 00000000",
            "   1: 0100007F:26A5 0100007F:9999 01 00000000:00000000 00:00000000 00000000 10305        0 22222 1 00000000"
        ), false, 9893, parsed);
        GatewayService.parseListenSocketInodes(java.util.Arrays.asList(
            "   0: 0000000000000000FFFF00000200007F:26A5 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000 10305        0 33333 1 00000000"
        ), true, 9893, parsed);
        eq("G1 /proc/net/tcp{,6} 解析：命中 127.0.0.1 LISTEN 与 ::ffff:127.0.0.2 LISTEN，排除 ESTABLISHED",
            parsed.contains("socket:[11111]") && parsed.contains("socket:[33333]") && !parsed.contains("socket:[22222]"), true);

        // ── 端口证据（真 socket）：宿主机允许读 /proc/net/tcp{,6} 时（桌面 CI）跑端到端断言 ──
        boolean procNetReadable = java.nio.file.Files.isReadable(java.nio.file.Paths.get("/proc/net/tcp"))
            || java.nio.file.Files.isReadable(java.nio.file.Paths.get("/proc/net/tcp6"));
        if (procNetReadable) {
            long pid = ProcessHandle.current().pid();
            try (ServerSocket ss = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))) {
                int port = ss.getLocalPort();
                eq("G1 本进程监听 127.0.0.1 端口：端口证据为真",
                    GatewayService.holdsGatewayPort((int) pid, port), true);
                eq("G1 本进程没监听的端口：端口证据为假",
                    GatewayService.holdsGatewayPort((int) pid, port == 1 ? 2 : 1), false);
            }
        }

        // ── TLA P2：SIGTERM/SIGKILL 前核对进程启动时刻，防 PID 复用误杀 ──
        eq("TLA-P2 启动时刻一致且为正：判定同一进程",
            GatewayService.sameStartTime(123456L, 123456L), true);
        eq("TLA-P2 启动时刻变更（PID 已复用）：拒绝继续发信号",
            GatewayService.sameStartTime(123456L, 123999L), false);
        eq("TLA-P2 启动时刻未知（<=0）：fail-closed 不发信号",
            GatewayService.sameStartTime(0L, 0L) || GatewayService.sameStartTime(-1L, -1L) || GatewayService.sameStartTime(123456L, -1L), false);

        // ── hidepid=invisible 兜底 + SIGKILL 身份复核 ──
        eq("SIGKILL 复核：存活 + 同 UID + 同启动时刻才放行",
            GatewayService.sameProcessAlive(true, 10305, 10305, 999L, 999L), true);
        eq("SIGKILL 复核：UID 变化或启动时刻未知（hidepid 兜底 0）禁止强杀",
            GatewayService.sameProcessAlive(true, 10305, 10306, 999L, 999L)
                || GatewayService.sameProcessAlive(true, 10305, 10305, 0L, 0L)
                || GatewayService.sameProcessAlive(false, 10305, 10305, 999L, 999L), false);
        java.io.File tmpDir = java.nio.file.Files.createTempDirectory("gw-pid-hidepid").toFile();
        try {
            java.nio.file.Files.write(new java.io.File(tmpDir, ".gateway.pid").toPath(),
                "4321:0\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            long[] parsedPid = GatewayService.readGatewayPid(tmpDir);
            eq("hidepid 兜底：readGatewayPid 接受 startTime=0 占位",
                parsedPid != null && parsedPid[0] == 4321L && parsedPid[1] == 0L, true);
            // 对抗回归：拒绝超 32 位 int 溢出 PID（避免截断成 -1/0/1）与软链/超大文件
            java.nio.file.Files.write(new java.io.File(tmpDir, ".gateway.pid").toPath(),
                "4294967295:0\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            eq("对抗回归：readGatewayPid 拒绝 4294967295 (int 截断为 -1)",
                GatewayService.readGatewayPid(tmpDir) == null, true);
            java.nio.file.Files.write(new java.io.File(tmpDir, ".gateway.pid").toPath(),
                "4294967297:0\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            eq("对抗回归：readGatewayPid 拒绝 4294967297 (int 截断为 1)",
                GatewayService.readGatewayPid(tmpDir) == null, true);
            java.io.File big = new java.io.File(tmpDir, "big.bin");
            java.nio.file.Files.write(big.toPath(), new byte[256]);
            java.io.File pidFile = new java.io.File(tmpDir, ".gateway.pid");
            pidFile.delete();
            java.nio.file.Files.createSymbolicLink(pidFile.toPath(), big.toPath());
            eq("对抗回归：readGatewayPid 拒绝软链防挂死/OOM",
                GatewayService.readGatewayPid(tmpDir) == null, true);
            pidFile.delete();
            big.delete();
        } finally {
            new java.io.File(tmpDir, ".gateway.pid").delete();
            tmpDir.delete();
        }

        // ── 对抗回归：selectPidFallback 绝不把可见无关复用进程的 curSt 写进 gwStart 误授权 SIGKILL ──
        eq("对抗回归：sstart=0 但 curSt>0（进程可见却未过 isGatewayCmd）直接拒绝",
            GatewayProcGuard.selectPidFallback(0L, 65185660L, 10305, 10305) < 0, true);
        eq("对抗回归：真正 hidepid=invisible（curSt<=0 && curUid<0）固定返回 0L（仅 SIGTERM，不 SIGKILL）",
            GatewayProcGuard.selectPidFallback(0L, -1L, -1, 10305) == 0L, true);
        eq("对抗回归：两侧启动时刻一致且同 UID 才返回 curSt",
            GatewayProcGuard.selectPidFallback(999L, 999L, 10305, 10305) == 999L, true);
        eq("对抗回归：启动时刻不一致或跨 UID 拒绝",
            GatewayProcGuard.selectPidFallback(999L, 1000L, 10305, 10305) < 0
                && GatewayProcGuard.selectPidFallback(999L, 999L, 10306, 10305) < 0, true);

        // ── pause / gwBlocked / restart 并发与防死锁回归 ──
        eq("初始未暂停", GatewayService.isPaused(), false);
        GatewayService.pause(true, "upd-1");
        eq("pause(true) 暂停生效", GatewayService.isPaused(), true);
        GatewayService.pause(true, "upd-2");
        eq("嵌套 pause(true) 保持暂停", GatewayService.isPaused(), true);
        GatewayService.pause(false);
        eq("单次 pause(false) 在嵌套计数 > 0 时保持暂停", GatewayService.isPaused(), true);
        GatewayService.pause(false);
        eq("计数归零后解除暂停", !GatewayService.isPaused(), true);

        // 并发压力回归：多线程并发交替 pause(true)/pause(false) 不得把 paused 永久锁死在 true
        Thread t1 = new Thread(() -> {
            for (int i = 0; i < 400; i++) {
                GatewayService.pause(true, "r" + i);
                GatewayService.pause(false);
            }
        });
        Thread t2 = new Thread(() -> {
            for (int i = 0; i < 400; i++) {
                GatewayService.pause(true, "e" + i);
                GatewayService.pause(false);
            }
        });
        t1.start();
        t2.start();
        try { t1.join(5000); t2.join(5000); } catch (InterruptedException ignored) { /* 等待压测线程结束 */ }
        eq("并发 pause 压测结束后无残留 paused 死锁",
            !GatewayService.isPaused() && GatewayService.gwBlocked == null, true);

        // paused 时 restart() 提前返回不解除暂停
        GatewayService.pause(true, "lock-restart");
        GatewayService.restart(null);
        eq("paused 时 restart(null) 提前返回不解除暂停", GatewayService.isPaused(), true);
        GatewayService.pause(false);

        if (fail > 0) { System.out.println(fail + " 条失败"); System.exit(1); }
        System.out.println("全部通过");
    }
}
