package ha.chi.neo;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 安装心跳文件（components/.runs/*.installing）的只读解析与新鲜度判定。
 *
 * 与 gateway/gw/components.mjs、gateway/gw/modules.mjs 两写端共用同一规范：
 * JSON 字段 {id, phase, moved, at, gw, boot}，其中 at 为单调毫秒（/proc/uptime 或 os.uptime()），
 * 与 Android SystemClock.elapsedRealtime() 同基准。
 *
 * 纯 JDK 实现（不依赖 org.json / android.*），便于在桌面 JVM 回归测试中跑全链路。
 * 宽限阈值（INSTALL_GRACE_MS）、进程身份与重启决策仍归 GatewayService 独占。
 */
final class InstallHeartbeat {
    static final int MAX_BYTES = 4096;
    static final String RUNS_SUBDIR = "components/.runs";
    static final String FILE_SUFFIX = ".installing";

    private static volatile String cachedBootId = null;

    private InstallHeartbeat() {}

    /** 允许放行探活失败的安装阶段：switch / backup / move / recover 均可能长时间占住事件循环。 */
    static boolean isInstallingPhase(String phase) {
        return "switch".equals(phase)
            || "backup".equals(phase)
            || "move".equals(phase)
            || "recover".equals(phase);
    }

    /** 心跳是否新鲜：at 必须为过去/当前单调时刻（0 < at <= now）且距今严格小于 graceMs。 */
    static boolean isFresh(long now, long at, long graceMs) {
        return at > 0 && at <= now && graceMs > 0 && now - at < graceMs;
    }

    /** 多条心跳取最新有效值：忽略未来时间（at > now）与非安装阶段。 */
    static long pickNewer(long now, long bestAt, long at, String phase) {
        return at > bestAt && at <= now && isInstallingPhase(phase) ? at : bestAt;
    }

    /** 解析心跳文本（单对象、格式化多行单对象或按行记录的多条乱序心跳），使用本机 boot_id 校验。 */
    static Long parseAt(String raw, long now) {
        return parseAt(raw, now, hostBoot());
    }

    /** 解析心跳文本并返回最新有效单调时间戳；可注入 expectedBoot 供跨 boot 测试使用。 */
    static Long parseAt(String raw, long now, String expectedBoot) {
        if (raw == null || raw.isEmpty()) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        if (isSingleTopLevelObject(trimmed)) {
            return parseSingleObject(trimmed, now, expectedBoot);
        }
        long best = 0;
        int start = 0, len = raw.length();
        while (start < len) {
            int nl = raw.indexOf('\n', start);
            int end = nl < 0 ? len : nl;
            String line = raw.substring(start, end).trim();
            if (!line.isEmpty() && isSingleTopLevelObject(line)) {
                Long got = parseSingleObject(line, now, expectedBoot);
                if (got != null && got > best) best = got;
            }
            if (nl < 0) break;
            start = nl + 1;
        }
        return best > 0 ? best : null;
    }

    /** 扫描 filesDir/components/.runs/*.installing（仅普通文件且 <= 4096 字节），取最新有效时间戳。 */
    static Long latestBeatAt(File filesDir, long now) {
        return latestBeatAt(filesDir, now, hostBoot());
    }

    /** 扫描安装心跳目录（可注入 expectedBoot），忽略目录/FIFO、超 4096 字节文件、损坏内容与跨 boot 记录。 */
    static Long latestBeatAt(File filesDir, long now, String expectedBoot) {
        if (filesDir == null) return null;
        File[] list = new File(filesDir, RUNS_SUBDIR).listFiles();
        if (list == null) return null;
        long best = 0;
        for (File f : list) {
            if (!f.getName().endsWith(FILE_SUFFIX) || !f.isFile()) continue; // FIFO / 目录跳过，防止阻塞监督线程
            try {
                byte[] buf = new byte[MAX_BYTES + 1];
                int total = 0, c;
                try (InputStream in = new FileInputStream(f)) {
                    while (total < buf.length && (c = in.read(buf, total, buf.length - total)) > 0) total += c;
                }
                if (total > MAX_BYTES) continue;
                Long t = parseAt(new String(buf, 0, total, StandardCharsets.UTF_8), now, expectedBoot);
                if (t != null && t > best) best = t;
            } catch (Exception ignored) {
                // 单文件读取失败不影响其余心跳文件扫描
            }
        }
        return best > 0 ? best : null;
    }

    /** 读取本机 /proc/sys/kernel/random/boot_id；读失败不缓存空串，避免后续永久失配。 */
    static String hostBoot() {
        String cached = cachedBootId;
        if (cached != null && !cached.isEmpty()) return cached;
        try {
            String read = new String(Files.readAllBytes(Paths.get("/proc/sys/kernel/random/boot_id")), StandardCharsets.UTF_8).trim();
            if (!read.isEmpty()) {
                cachedBootId = read;
                return read;
            }
        } catch (Exception ignored) {
            // 无 /proc/sys/kernel/random/boot_id 时回退空串且不缓存
        }
        return "";
    }

    /** 校验文本恰好是一个完整闭合的顶层 JSON 对象（拒绝截断残片或多对象拼接串字段）。 */
    private static boolean isSingleTopLevelObject(String s) {
        int n = s.length();
        if (n < 2 || s.charAt(0) != '{' || s.charAt(n - 1) != '}') return false;
        int depth = 0;
        boolean inStr = false;
        for (int i = 0; i < n; i++) {
            char ch = s.charAt(i);
            if (inStr) {
                if (ch == '\\') {
                    if (i + 1 >= n) return false;
                    i++;
                } else if (ch == '"') {
                    inStr = false;
                }
                continue;
            }
            if (ch == '"') {
                inStr = true;
            } else if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth < 0) return false;
                if (depth == 0 && i != n - 1) return false;
            }
        }
        return !inStr && depth == 0;
    }

    private static Long parseSingleObject(String s, long now, String expectedBoot) {
        int p = fieldPos(s, "at");
        if (p < 0) return null;
        p = skipWsColon(s, p + 4);
        if (p < 0) return null;
        int e = p;
        while (e < s.length() && s.charAt(e) >= '0' && s.charAt(e) <= '9') e++;
        if (e == p || !isValueTerminator(s, e)) return null;
        long t;
        try {
            t = Long.parseLong(s.substring(p, e));
        } catch (NumberFormatException x) {
            return null;
        }

        int q = fieldPos(s, "phase");
        if (q < 0) return null;
        q = skipWsColon(s, q + 7);
        if (q < 0 || q >= s.length() || s.charAt(q) != '"') return null;
        int qe = s.indexOf('"', q + 1);
        if (qe < 0 || !isValueTerminator(s, qe + 1)) return null;
        String phase = s.substring(q + 1, qe);

        // boot 校验：心跳带开机代号时必须与本机一致（跨重启旧文件拒收）；缺 boot 的旧格式兼容放行
        int b = fieldPos(s, "boot");
        if (b >= 0) {
            b = skipWsColon(s, b + 6);
            if (b < 0 || b >= s.length() || s.charAt(b) != '"') return null;
            int be = s.indexOf('"', b + 1);
            if (be < 0 || !isValueTerminator(s, be + 1)) return null;
            String want = expectedBoot == null ? "" : expectedBoot;
            if (!s.substring(b + 1, be).equals(want)) return null;
        }
        long got = pickNewer(now, 0, t, phase);
        return got > 0 ? got : null;
    }

    /** 找字段名（"name"）：只认 { 或 , 后面的 JSON 键，避免 id 值恰叫 at/boot/phase 误命中。 */
    private static int fieldPos(String s, String name) {
        String key = "\"" + name + "\"";
        int from = 0;
        while (true) {
            int i = s.indexOf(key, from);
            if (i < 0) return -1;
            int j = i - 1;
            while (j >= 0 && isWs(s.charAt(j))) j--;
            if (j < 0 || s.charAt(j) == '{' || s.charAt(j) == ',') return i;
            from = i + 1;
        }
    }

    private static int skipWsColon(String s, int i) {
        while (i < s.length() && isWs(s.charAt(i))) i++;
        if (i >= s.length() || s.charAt(i) != ':') return -1;
        i++;
        while (i < s.length() && isWs(s.charAt(i))) i++;
        return i;
    }

    private static boolean isValueTerminator(String s, int i) {
        while (i < s.length() && isWs(s.charAt(i))) i++;
        return i < s.length() && (s.charAt(i) == ',' || s.charAt(i) == '}');
    }

    private static boolean isWs(char ch) {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r';
    }
}
