package ha.chi.neo;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 独立的安装与更新下载器（R-95，自 Installer 抽离）：
 * - 独占候选源测速排序（rank / probe）、分段并行续传（fetchSegmented）、单线 Range 续传（fetchRange）、
 *   `.part` / `.part.seg` / `.sha256` 落盘与哈希/体积校验、慢速熔断与坏源隔离；
 * - 仅返回已通过长度与 sha256 校验的本地文件，不涉及 usr/usr.new/usr.old 目录切换或恢复事务；
 * - 严格单向依赖：Installer -> InstallDownload，不反向引用 Installer。
 */
final class InstallDownload {
    interface Progress { void step(String msg); void bytes(long done, long total); }

    private static final Progress NOOP_PROGRESS = new Progress() {
        @Override public void step(String msg) {}
        @Override public void bytes(long done, long total) {}
    };

    static final int PROBE = 256 << 10;
    static final long NO_RANGE = 1_000_000L;
    static final long SMALL_MAX = 32L << 20;
    static final int SEGS = 4;
    static final long MIN_SEG = 8L << 20;
    static final long SPACE_MARGIN_BYTES = 400L << 20;

    record Config(int segs, long minSeg, int probeBytes, long retryBaseMs, long segRetryBaseMs,
            long failoverSleepCapMs, long segJoinMs, long probeAfterFirstMs, long probeMaxWaitMs) {
        static final Config DEFAULT = new Config(SEGS, MIN_SEG, PROBE, 3000L, 2000L, 20000L, 300L, 3000L, 15000L);
    }

    /** 存储空间不够：消息直接给用户看，写清要多少、还剩多少 */
    static class NoSpace extends IOException {
        final long need, free;

        NoSpace(long need, long free) {
            super(String.format(Locale.ROOT,
                Tr.t("存储空间不够：安装需要约 %.1f GB，手机里目前只剩 %.1f GB。清理出空间后点「重试」即可（已下载的部分会保留）。"),
                need / 1073741824.0, free / 1073741824.0));
            this.need = need;
            this.free = free;
        }
    }

    /** 低速判定：每 30 秒一窗，这一窗不到 600 KB（平均 20 KB/s）就抛错，交给重试 / 换源 */
    static class SlowException extends IOException { SlowException(String m) { super(m); } }

    static class Slow {
        static final long WINDOW = 30_000L, MIN = 600L << 10;
        long t0, n;
        Slow() { this(monoMs()); }
        Slow(long startMs) { this.t0 = startMs; }
        void add(int r) throws IOException { add(r, monoMs()); }
        void add(int r, long now) throws IOException {
            n += r;
            if (now - t0 < WINDOW) return;
            if (n < MIN) throw newSlowException(Tr.f("太慢（30 秒只下了 {0} KB）", n >> 10));
            t0 = now;
            n = 0;
        }
        protected SlowException newSlowException(String msg) { return new SlowException(msg); }
    }

    private final File filesDir;
    private final Progress ui;
    private final Config cfg;
    private final Set<String> badHosts = new HashSet<>();
    private List<String> hostRank;
    private String lastHost;

    InstallDownload(File filesDir, Progress ui) { this(filesDir, ui, Config.DEFAULT); }

    InstallDownload(File filesDir, Progress ui, Config cfg) {
        this.filesDir = filesDir;
        this.ui = ui != null ? ui : NOOP_PROGRESS;
        this.cfg = cfg != null ? cfg : Config.DEFAULT;
    }

    String lastHost() { return lastHost; }
    List<String> hostRankSnapshot() { return hostRank == null ? null : Collections.unmodifiableList(new ArrayList<>(hostRank)); }
    Set<String> badHostsSnapshot() { return Collections.unmodifiableSet(new HashSet<>(badHosts)); }

    static String host(String url) {
        try { return new URL(url).getHost(); }
        catch (Exception e) { return url; }
    }

    static long devkitSpaceNeed(long size, long reusable, long tarBytes) {
        return Math.max(0L, size - reusable) + (tarBytes > 0 ? tarBytes : size * 3L) + SPACE_MARGIN_BYTES;
    }

    static long availableBytes(File dir) { return new android.os.StatFs(dir.getPath()).getAvailableBytes(); }
    static void ensureSpace(long need, long free) throws NoSpace { if (free < need) throw new NoSpace(need, free); }

    /**
     * download() 真正会复用的已下载字节（E-08）：已落盘的 done 只有长度与 sha256 都对得上才不用重下；
     * 否则 .part 只有旁边的 .sha256 tag 对得上当前版本才续传，tag 不对 download() 会删掉它重下。
     */
    static long reusableBytes(File done, long size, String sha) {
        try {
            if (sha != null && !sha.isEmpty()) {
                if (done.isFile() && size > 0 && done.length() == size && sha.equals(sha256(done))) return size;
                File tag = new File(done.getPath() + ".sha256"), part = new File(done.getPath() + ".part");
                if (tag.isFile() && part.isFile() && sha.equals(readTrimmed(tag))) return Math.min(part.length(), size);
            } else if (done.isFile() && size > 0 && done.length() == size) {
                return size;
            }
        } catch (Exception ignored) { /* 无法读取校验标记或文件时保守按 0 字节可复用处理 */ }
        return 0L;
    }

    static boolean ghProxyEnabled(File files) { return ha.chi.neo.ui.model.FirstRunInstallPlan.isGhProxyEnabled(files); }
    static boolean setGhProxyEnabled(File files, boolean on) { return ha.chi.neo.ui.model.FirstRunInstallPlan.setGhProxyEnabled(files, on); }
    boolean ghProxyEnabled() { return ghProxyEnabled(filesDir); }

    static String ghProxy(String url) {
        return url != null && url.startsWith("https://github.com/")
            ? "https://gh-proxy.com/" + url.substring("https://".length()) : null;
    }

    /** 通用下载：断点续传 + 多源测速/切换 + 分段并行 + sha256 核验（sha 为 null 则不校验） */
    File download(String url, String[] alts, File done, long size, String sha) throws IOException {
        if (done.isFile() && (size <= 0 || done.length() == size) && (sha == null || sha.equals(sha256(done)))) return done;
        File part = new File(done.getPath() + ".part");
        File tag = new File(done.getPath() + ".sha256");
        File seg = new File(part.getPath() + ".seg");
        if (done.getParentFile() != null) done.getParentFile().mkdirs();
        String id = sha != null ? sha : url;
        if (!tag.isFile() || !id.equals(readTrimmed(tag))) {
            part.delete();
            seg.delete();
            writeUtf8(tag, id + "\n");
        }
        List<String> cands = buildCandidates(url, alts, size);
        url = cands.get(0);
        if (cands.size() > 1) ui.step("  " + Tr.t("下载来源：") + host(url));
        ArrayDeque<String> left = new ArrayDeque<>(cands.subList(1, cands.size()));
        Set<String> tried = new HashSet<>();
        tried.add(url);
        boolean noRange = false;
        for (int attempt = 1; ; ) {
            for (; size <= 0 || part.length() < size || seg.isFile(); attempt++) {
                try {
                    if (size >= 2L * cfg.minSeg() && !noRange && (seg.isFile() || rangeOk(url))) {
                        fetchSegmented(url, part, seg, size);
                    } else {
                        fetchRange(url, part, size);
                        if (size <= 0) break;
                    }
                } catch (IOException e) {
                    if (Thread.currentThread().isInterrupted()) throw e;
                    String em = String.valueOf(e.getMessage());
                    if (!noRange && seg.isFile() && em.startsWith("HTTP ") && !em.startsWith("HTTP 206")) {
                        noRange = true;
                        seg.delete();
                        part.delete();
                        continue;
                    }
                    String next = left.peek();
                    if (next != null && attempt < 12) {
                        ui.step("  " + Tr.f("{0} 下载不顺（{1}），改从 {2} 续传…", host(url), e.getMessage(), host(next)));
                        left.add(url);
                        url = left.poll();
                        if (!tried.add(url)) sleepInterruptible(Math.min(attempt * cfg.segRetryBaseMs(), cfg.failoverSleepCapMs()));
                        continue;
                    }
                    if (next != null) throw e;
                    if (e instanceof SlowException) {
                        attempt--;
                        ui.step("  " + Tr.f("{0} 很慢（{1}），没有别的来源可换，接着下…", host(url), e.getMessage()));
                        continue;
                    }
                    if (attempt >= 8) throw e;
                    ui.step("  " + Tr.f("网络中断（{0}），{1} 秒后续传…", e.getMessage(), attempt * 3));
                    sleepInterruptible(attempt * cfg.retryBaseMs());
                }
            }
            if (sha == null) break;
            String got = sha256(part);
            if (sha.equals(got)) break;
            part.delete();
            seg.delete();
            IOException bad = new IOException(Tr.f("sha256 不符（期望 {0}…，实得 {1}…）", shaPrefix(sha), shaPrefix(got)));
            String next = left.poll();
            if (next == null || attempt >= 12) throw bad;
            ui.step("  " + Tr.f("{0} 下来的文件校验不对，改从 {1} 重下…", host(url), host(next)));
            badHosts.add(host(url));
            url = next;
            attempt++;
        }
        done.delete();
        if (!part.renameTo(done)) throw new IOException(Tr.t("换名失败: ") + part);
        tag.delete();
        lastHost = host(url);
        return done;
    }

    private List<String> buildCandidates(String url, String[] alts, long size) {
        List<String> cands = new ArrayList<>();
        cands.add(url);
        boolean useProxy = ghProxyEnabled();
        String proxy = useProxy ? ghProxy(url) : null;
        if (alts != null) {
            for (String a : alts) {
                if (a != null && !cands.contains(a)) {
                    cands.add(a);
                    if (proxy == null && useProxy) proxy = ghProxy(a);
                }
            }
        }
        if (cands.size() > 1 && (hostRank != null || size >= (long) cfg.probeBytes() * 4L)) {
            if (hostRank == null) ui.step("  " + Tr.t("测速中…"));
            cands = rank(cands, size);
        }
        if (proxy != null && !cands.contains(proxy)) cands.add(proxy);
        List<String> good = new ArrayList<>(), shunned = new ArrayList<>();
        for (String c : cands) (badHosts.contains(host(c)) ? shunned : good).add(c);
        if (!good.isEmpty()) {
            good.addAll(shunned);
            return good;
        }
        return cands;
    }

    // ── 来源测速 ────────────────────────────────────────────────────────
    List<String> rank(List<String> cands, long size) {
        if (hostRank != null) {
            List<String> r = new ArrayList<>(cands);
            Collections.sort(r, (a, b) -> Integer.compare(rankOf(a), rankOf(b)));
            return r;
        }
        final int n = cands.size();
        final long[] ms = new long[n];
        final boolean[] fin = new boolean[n];
        final Object lk = new Object();
        for (int i = 0; i < n; i++) {
            final int k = i;
            Thread t = new Thread(() -> {
                long v = probe(cands.get(k), size, cfg.probeBytes());
                synchronized (lk) { ms[k] = v; fin[k] = true; lk.notifyAll(); }
            }, "probe-" + i);
            t.setDaemon(true);
            t.start();
        }
        long t0 = monoMs(), firstOk = -1L;
        synchronized (lk) {
            for (;;) {
                boolean all = true;
                long now = monoMs();
                for (int i = 0; i < n; i++) {
                    all &= fin[i];
                    if (fin[i] && ms[i] > 0 && firstOk < 0) firstOk = now;
                }
                if (all || now - t0 >= cfg.probeMaxWaitMs() || (firstOk >= 0 && now - firstOk >= cfg.probeAfterFirstMs())) break;
                try { lk.wait(Math.min(250L, cfg.probeAfterFirstMs())); }
                catch (InterruptedException e) { break; }
            }
            List<Integer> ok = new ArrayList<>(), pending = new ArrayList<>(), down = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (!fin[i]) pending.add(i);
                else if (ms[i] > 0) ok.add(i);
                else if (ms[i] == -1) down.add(i);
            }
            Collections.sort(ok, (a, b) -> Long.compare(ms[a], ms[b]));
            List<String> r = new ArrayList<>();
            for (List<Integer> g : Arrays.asList(ok, pending, down)) for (int i : g) r.add(cands.get(i));
            StringBuilder log = new StringBuilder();
            for (int i = 0; i < n; i++) {
                log.append(host(cands.get(i))).append('=')
                    .append(!fin[i] ? "?" : ms[i] > 0 ? (ms[i] % NO_RANGE) + (ms[i] >= NO_RANGE ? "ms/no-range" : "ms")
                        : ms[i] == -1 ? "down" : "mismatch")
                    .append(' ');
            }
            logInfo("来源测速 " + log.toString().trim());
            if (r.isEmpty()) return cands;
            if (!ok.isEmpty()) {
                hostRank = new ArrayList<>();
                for (String u : r) hostRank.add(host(u));
            }
            return r;
        }
    }

    private int rankOf(String url) {
        int i = hostRank.indexOf(host(url));
        return i < 0 ? hostRank.size() : i;
    }

    /** 单调时钟（毫秒）：真机走 SystemClock.elapsedRealtime()，主机 JVM 单测桩退回 System.nanoTime() */
    static long monoMs() {
        try { return android.os.SystemClock.elapsedRealtime(); }
        catch (RuntimeException | LinkageError stub) { return System.nanoTime() / 1_000_000L; }
    }

    static long probe(String url, long size) { return probe(url, size, PROBE); }

    /** 要头 probeBytes 字节，返回收完的毫秒数（至少 1，不认 Range 的另加 NO_RANGE）；连不上/出错 -1；总大小与清单不符 -2 */
    static long probe(String url, long size, int probeBytes) {
        long t0 = monoMs();
        HttpURLConnection c = null;
        try {
            c = open(url);
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setRequestProperty("Range", "bytes=0-" + (probeBytes - 1));
            int code = code(c, url);
            if (code == 206) {
                String cr = c.getHeaderField("Content-Range");
                int slash = cr == null ? -1 : cr.lastIndexOf('/');
                if (size > 0 && slash >= 0 && !"*".equals(cr.substring(slash + 1).trim())
                        && Long.parseLong(cr.substring(slash + 1).trim()) != size) return -2L;
            } else if (code == 200) {
                long len = c.getContentLengthLong();
                if (size > 0 && len >= 0 && len != size) return -2L;
            } else {
                return -1L;
            }
            long want = size > 0 ? Math.min(probeBytes, size) : probeBytes, got = 0L;
            byte[] buf = new byte[1 << 15];
            try (InputStream in = c.getInputStream()) {
                for (int r; got < want && (r = in.read(buf)) > 0; ) got += r;
            }
            if (got < want) return -1L;
            return Math.max(1L, monoMs() - t0) + (code == 200 ? NO_RANGE : 0L);
        } catch (IOException | RuntimeException e) {
            return -1L;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static byte[] httpGetSmall(String url) throws IOException { return httpGetSmall(url, 0); }

    /** timeoutMs > 0：连接和读都按它掐（总预算剩多少给多少），0 = 默认的 20 / 60 秒 */
    static byte[] httpGetSmall(String url, int timeoutMs) throws IOException {
        HttpURLConnection c = open(url);
        if (timeoutMs > 0) { c.setConnectTimeout(timeoutMs); c.setReadTimeout(timeoutMs); }
        try {
            if (code(c, url) != 200) throw new IOException("HTTP " + c.getResponseCode() + " " + url);
            if (c.getContentLengthLong() > SMALL_MAX) throw new IOException(Tr.t("响应太大，不像清单文件：") + url);
            try (InputStream in = c.getInputStream()) { return readAllBytes(in, SMALL_MAX); }
        } finally { c.disconnect(); }
    }

    /** 认不认 Range：要 1 个字节，回 206 才算 */
    static boolean rangeOk(String url) {
        try {
            HttpURLConnection c = open(url);
            c.setRequestProperty("Range", "bytes=0-0");
            try { return c.getResponseCode() == 206; }
            finally { c.disconnect(); }
        } catch (IOException e) { return false; }
    }

    // ── 分段并行与单线 Range 续传 ────────────────────────────────────────
    void fetchSegmented(String url, File part, File segF, long size) throws IOException {
        long[][] segList = loadSegs(segF, part, size);
        if (segList == null) {
            long from = segF.isFile() ? 0 : Math.min(part.length(), size);
            if (segF.isFile()) { segF.delete(); part.delete(); }
            long left = size - from;
            int k = (int) Math.max(1L, Math.min(cfg.segs(), left / cfg.minSeg()));
            segList = new long[k][];
            for (int i = 0; i < k; i++) segList[i] = new long[] { from + left * i / k, from + left * (i + 1) / k - 1, 0L };
            saveSegs(segF, segList);
        }
        try (RandomAccessFile raf = new RandomAccessFile(part, "rw")) { raf.setLength(size); }
        final long[][] S = segList;
        final IOException[] err = new IOException[1];
        final AtomicBoolean aborted = new AtomicBoolean();
        final HttpURLConnection[] conns = new HttpURLConnection[S.length];
        final Thread[] ts = new Thread[S.length];
        Runnable cancelAll = () -> {
            aborted.set(true);
            for (Thread tj : ts) if (tj != null) tj.interrupt();
            for (int j = 0; j < conns.length; j++) {
                HttpURLConnection cj;
                synchronized (conns) { cj = conns[j]; conns[j] = null; }
                if (cj != null) disconnectAsync(cj, j);
            }
        };
        for (int i = 0; i < S.length; i++) {
            final int idx = i;
            final long[] sg = S[i];
            ts[i] = new Thread(() -> {
                for (int a = 0; !aborted.get() && !Thread.currentThread().isInterrupted(); a++) {
                    long done, total;
                    synchronized (S) { done = sg[2]; total = sg[1] - sg[0] + 1; }
                    if (done >= total) break;
                    try { fetchPiece(url, part, sg, S, conns, idx, aborted); }
                    catch (IOException e) {
                        if (aborted.get() || Thread.currentThread().isInterrupted()) return;
                        if (a >= 2) {
                            synchronized (err) { if (err[0] == null) err[0] = e; }
                            cancelAll.run();
                            return;
                        }
                        try { Thread.sleep(cfg.segRetryBaseMs() * (a + 1)); }
                        catch (InterruptedException ie) { return; }
                    } catch (RuntimeException e) {
                        if (aborted.get() || Thread.currentThread().isInterrupted()) return;
                        throw e;
                    }
                }
            }, "seg-" + i);
            ts[i].start();
        }
        try {
            for (boolean alive = true; alive; ) {
                alive = false;
                for (Thread t : ts) { t.join(cfg.segJoinMs()); alive |= t.isAlive(); }
                saveSegs(segF, S);
                long left = 0L;
                synchronized (S) { for (long[] sg : S) left += sg[1] - sg[0] + 1 - sg[2]; }
                ui.bytes(size - left, size);
            }
        } catch (InterruptedException e) {
            cancelAll.run();
            long deadline = monoMs() + 500L;
            for (Thread t : ts) {
                long rem = deadline - monoMs();
                if (rem <= 0L) break;
                try { t.join(rem); } catch (InterruptedException ignored) { /* 尽力等待工作线程退出 */ }
            }
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        synchronized (err) { if (err[0] != null) throw err[0]; }
        segF.delete();
    }

    private static long[][] loadSegs(File segF, File part, long size) {
        if (!segF.isFile() || part.length() != size) return null;
        try {
            String[] ls = readTrimmed(segF).split("\n");
            long[][] out = new long[ls.length][];
            for (int i = 0; i < ls.length; i++) {
                String[] t = ls[i].trim().split(" ");
                out[i] = new long[] { Long.parseLong(t[0]), Long.parseLong(t[1]), Long.parseLong(t[2]) };
            }
            return out.length > 0 && out[out.length - 1][1] == size - 1 ? out : null;
        } catch (IOException | RuntimeException e) { return null; }
    }

    private static void saveSegs(File f, long[][] segs) {
        StringBuilder b = new StringBuilder();
        synchronized (segs) {
            for (long[] s : segs) b.append(s[0]).append(' ').append(s[1]).append(' ').append(s[2]).append('\n');
        }
        try { writeUtf8(f, b.toString()); }
        catch (IOException ignored) { /* 进度检查点落盘失败不中断主下载流 */ }
    }

    private static void fetchPiece(String url, File part, long[] sg, Object lock,
            HttpURLConnection[] conns, int idx, AtomicBoolean aborted) throws IOException {
        long start, end, done;
        synchronized (lock) { start = sg[0]; end = sg[1]; done = sg[2]; }
        long total = end - start + 1;
        HttpURLConnection c = open(url);
        synchronized (conns) { conns[idx] = c; }
        if (aborted.get()) { c.disconnect(); throw new IOException("aborted"); }
        c.setRequestProperty("Range", "bytes=" + (start + done) + "-" + end);
        try {
            if (code(c, url) != 206) throw new IOException("HTTP " + c.getResponseCode());
            try (InputStream in = new BufferedInputStream(c.getInputStream(), 1 << 16);
                 RandomAccessFile raf = new RandomAccessFile(part, "rw")) {
                byte[] buf = new byte[1 << 16];
                Slow slow = new Slow();
                for (int r; (r = in.read(buf)) > 0; ) {
                    if (aborted.get() || Thread.currentThread().isInterrupted()) throw new IOException("interrupted");
                    slow.add(r);
                    int n = (int) Math.min(r, total - done);
                    raf.seek(start + done);
                    raf.write(buf, 0, n);
                    done += n;
                    synchronized (lock) { sg[2] = done; }
                    if (done >= total) break;
                }
            }
            if (done < total) throw new IOException(Tr.t("连接提前结束"));
        } finally {
            synchronized (conns) { if (conns[idx] == c) conns[idx] = null; }
            c.disconnect();
        }
    }

    /** 从 part 现有长度续传到结束；服务器不认 Range（回 200）就从头写 */
    void fetchRange(String url, File part, long size) throws IOException {
        long have = part.length();
        HttpURLConnection c = open(url);
        if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
        try {
            int code = code(c, url);
            boolean append = code == 206;
            if (code != 200 && code != 206) throw new IOException("HTTP " + code);
            if (!append) have = 0L;
            try (InputStream in = new BufferedInputStream(c.getInputStream(), 1 << 16);
                 OutputStream out = new FileOutputStream(part, append)) {
                byte[] buf = new byte[1 << 16];
                long tick = monoMs() - 1000L;
                Slow slow = new Slow();
                for (int r; (r = in.read(buf)) > 0; ) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("interrupted");
                    out.write(buf, 0, r);
                    have += r;
                    slow.add(r);
                    long now = monoMs();
                    if (now - tick >= 1000L) { tick = now; ui.bytes(have, size); }
                }
            }
            ui.bytes(have, size);
            if (size > 0 && have < size) throw new IOException(Tr.t("连接提前结束"));
        } finally { c.disconnect(); }
    }

    /** 取响应码；https 被重定向成了 http 就不认：内容有哈希兜底，但下了什么会被路上看见（审查 10-29 L14） */
    static int code(HttpURLConnection c, String url) throws IOException {
        int code = c.getResponseCode();
        if (url.startsWith("https:") && !"https".equals(c.getURL().getProtocol())) {
            throw new IOException(Tr.t("下载地址被重定向到了不加密的 http，没有下载"));
        }
        return code;
    }

    static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        return c;
    }
    static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 20];
            for (int r; (r = in.read(buf)) > 0; ) md.update(buf, 0, r);
            return hex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }
    static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }
    private static byte[] readAllBytes(InputStream in, long max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int r; (r = in.read(buf)) > 0; ) {
            if (b.size() + (long) r > max) throw new IOException(Tr.t("响应太大，不像清单文件"));
            b.write(buf, 0, r);
        }
        return b.toByteArray();
    }

    private static void disconnectAsync(HttpURLConnection c, int idx) {
        Thread d = new Thread(() -> {
            try { c.disconnect(); } catch (Exception ignored) { /* 取消时断开连接失败可忽略 */ }
        }, "dl-cancel-" + idx);
        d.setDaemon(true);
        d.start();
    }
    private static void sleepInterruptible(long ms) throws IOException {
        try { Thread.sleep(ms); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw new IOException(ie); }
    }
    private static String readTrimmed(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
    }
    private static void writeUtf8(File f, String s) throws IOException {
        try (OutputStream o = new FileOutputStream(f)) { o.write(s.getBytes(StandardCharsets.UTF_8)); }
    }
    private static String shaPrefix(String s) { return s.substring(0, Math.min(12, s.length())); }
    private static void logInfo(String msg) {
        try { android.util.Log.i("Installer", msg); }
        catch (RuntimeException | LinkageError ignored) { /* JVM 单测桩无 android.util.Log 实现 */ }
    }
}
