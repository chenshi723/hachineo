package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 正式包内置的本地手动混沌压测自保底座（压测未手动触发时不启动，应用启动仅检查是否残留崩溃 WAL）：
 * - 基于 MappedByteBuffer (mmap) 的预写式崩溃遗言黑匣子 (<cacheDir>/hell-blackbox.wal) + UncaughtExceptionHandler；
 * - 250ms 防同归于尽熔断器（PSS > 850MB / Heap > 82% / 主线程阻塞 >= 3500ms / 电池 >= 44.5℃）；
 * - 轻量主线程卡顿火焰栈采样器（每 12ms 采样主线程真实调用栈，统计 Top 3 热点方法与行号）；
 * - 沙盒目录强隔离（仅操作 <cacheDir>/hell-sandbox/，退出自动递归清空，绝不触碰 files/home/）。
 */
final class ChaosBlackbox {
    private static final int WAL_SIZE = 16 * 1024;
    private static final String WAL_NAME = "hell-blackbox.wal";
    private static final String SANDBOX_NAME = "hell-sandbox";
    private static final double MAX_PSS_MB = 850.0;
    private static final double MAX_HEAP_RATIO = 0.82;
    private static final long ANR_HALT_MS = 3500L;
    private static final float MAX_TEMP_C = 44.5f;

    private final Context appCtx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Thread mainThread = Looper.getMainLooper().getThread();
    private final Consumer<String> onCircuitTrip;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean samplingFlame = new AtomicBoolean(false);
    private final AtomicLong lastUiBeatMs = new AtomicLong(0L);
    private final Map<String, Integer> stackCounts = new HashMap<>(128);
    private final List<String> poisonRing = new ArrayList<>(8);

    private volatile String currentStage = "init";
    private volatile long currentSeed;
    private volatile double latestPssMb;
    private volatile double peakPssMb;
    private volatile float peakTempC;
    private volatile int totalFlameSamples;
    private volatile String tripReason = "";

    private RandomAccessFile walFile;
    private MappedByteBuffer walBuf;
    private Thread.UncaughtExceptionHandler prevUeh;
    private Thread guardThread;
    private Thread flameThread;

    private final Runnable uiHeartBeat = new Runnable() {
        @Override public void run() {
            if (!running.get()) return;
            lastUiBeatMs.set(SystemClock.uptimeMillis());
            ui.postDelayed(this, samplingFlame.get() ? 10L : 100L);
        }
    };

    ChaosBlackbox(Context ctx, long seed, Consumer<String> onCircuitTrip) {
        this.appCtx = ctx.getApplicationContext();
        this.currentSeed = seed;
        this.onCircuitTrip = onCircuitTrip;
    }

    static void cleanSandbox(Context ctx) {
        if (ctx == null) return;
        File dir = new File(ctx.getApplicationContext().getCacheDir(), SANDBOX_NAME);
        deleteRec(dir);
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRec(c);
        }
        f.delete();
    }

    /** 检查上次压测是否异常阵亡（WAL 残留 ACTIVE / CRASHED），返回诊断遗言并置回 CLEAN。 */
    static String consumeCrashReport(Context ctx) {
        if (ctx == null) return "";
        return consumeCrashReportInDir(ctx.getApplicationContext().getCacheDir());
    }

    static String consumeCrashReportInDir(File cacheDir) {
        if (cacheDir == null) return "";
        File f = new File(cacheDir, WAL_NAME);
        if (!f.isFile() || f.length() < 8) return "";
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            byte[] raw = new byte[(int) Math.min(WAL_SIZE, raf.length())];
            raf.readFully(raw);
            int end = raw.length;
            for (int i = 0; i < raw.length; i++) {
                if (raw[i] == 0) { end = i; break; }
            }
            String txt = new String(raw, 0, end, StandardCharsets.UTF_8).trim();
            if (txt.startsWith("STATE=ACTIVE") || txt.startsWith("STATE=CRASHED")) {
                raf.seek(0);
                byte[] clean = "STATE=CLEAN\n".getBytes(StandardCharsets.UTF_8);
                raf.write(clean);
                raf.write(0);
                return txt;
            }
        } catch (Throwable ignored) {
            /* 黑匣子读取失败时静默忽略，不影响正常启动 */
        }
        return "";
    }

    void start() {
        if (!running.compareAndSet(false, true)) return;
        tripReason = "";
        latestPssMb = 0.0;
        peakPssMb = 0.0;
        peakTempC = readBatteryTempC(appCtx);
        lastUiBeatMs.set(SystemClock.uptimeMillis());
        openWal();
        installCrashHook();
        ui.post(uiHeartBeat);

        guardThread = new Thread(this::guardLoop, "hachineo-chaos-guard");
        guardThread.setDaemon(true);
        guardThread.start();

        flameThread = new Thread(this::flameLoop, "hachineo-chaos-flame");
        flameThread.setDaemon(true);
        flameThread.start();
    }

    void setStage(String stage) {
        this.currentStage = stage == null ? "" : stage;
        resetFlameWindow();
        flushWal("ACTIVE", "");
    }

    void setFlameEnabled(boolean on) {
        samplingFlame.set(on);
        if (on) {
            lastUiBeatMs.set(SystemClock.uptimeMillis());
            ui.removeCallbacks(uiHeartBeat);
            ui.post(uiHeartBeat);
        }
    }

    void resetFlameWindow() {
        synchronized (stackCounts) {
            stackCounts.clear();
            totalFlameSamples = 0;
        }
    }

    void recordPoison(String entry) {
        if (entry == null || entry.isEmpty()) return;
        String clipped = entry.length() > 220 ? (entry.substring(0, 220) + "…") : entry;
        synchronized (poisonRing) {
            if (poisonRing.size() >= 6) poisonRing.remove(0);
            poisonRing.add(clipped);
        }
    }

    List<String> snapshotPoisons() {
        synchronized (poisonRing) { return new ArrayList<>(poisonRing); }
    }

    List<String> topHotspots(int limit) {
        synchronized (stackCounts) {
            if (stackCounts.isEmpty() || totalFlameSamples <= 0) return List.of();
            List<Map.Entry<String, Integer>> list = new ArrayList<>(stackCounts.entrySet());
            list.sort(Comparator.comparingInt((Map.Entry<String, Integer> e) -> e.getValue()).reversed());
            List<String> out = new ArrayList<>(Math.min(limit, list.size()));
            int total = Math.max(1, totalFlameSamples);
            for (int i = 0; i < Math.min(limit, list.size()); i++) {
                Map.Entry<String, Integer> e = list.get(i);
                double pct = (e.getValue() * 100.0) / total;
                out.add(String.format(Locale.ROOT, "%.1f%% -> %s (%d)", pct, e.getKey(), e.getValue()));
            }
            return out;
        }
    }

    double latestPssMb() { return latestPssMb; }
    double peakPssMb() { return peakPssMb; }
    float peakTempC() { return peakTempC; }
    String tripReason() { return tripReason; }
    boolean isTripped() { return !tripReason.isEmpty(); }

    void stopClean() {
        if (!running.compareAndSet(true, false)) return;
        samplingFlame.set(false);
        ui.removeCallbacks(uiHeartBeat);
        restoreCrashHook();
        if (guardThread != null) guardThread.interrupt();
        if (flameThread != null) flameThread.interrupt();
        flushWal("CLEAN", "");
        closeWal();
        cleanSandbox(appCtx);
    }

    static double readPssMb() {
        try {
            Debug.MemoryInfo mi = new Debug.MemoryInfo();
            Debug.getMemoryInfo(mi);
            return mi.getTotalPss() / 1024.0;
        } catch (Throwable ignored) {
            return readHeapUsedMb();
        }
    }

    static double readHeapUsedMb() {
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0);
    }

    static double readHeapRatio() {
        Runtime rt = Runtime.getRuntime();
        long max = Math.max(1L, rt.maxMemory());
        return (double) (rt.totalMemory() - rt.freeMemory()) / (double) max;
    }

    static float readBatteryTempC(Context ctx) {
        if (ctx == null) return 0f;
        try {
            Intent i = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) {
                int tenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
                return tenths / 10f;
            }
        } catch (Throwable ignored) {
            /* 电池广播不可用时返回 0 */
        }
        return 0f;
    }

    static boolean isAppDebuggable(Activity act) {
        if (act == null) return false;
        try {
            return (act.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void guardLoop() {
        int ticks = 0;
        while (running.get()) {
            try { Thread.sleep(100L); } catch (InterruptedException e) { break; }
            if (!running.get()) break;
            ticks++;
            long lag = SystemClock.uptimeMillis() - lastUiBeatMs.get();
            if (lag >= ANR_HALT_MS) {
                String dump = captureMainStackSummary();
                recordPoison("ANR濒死(" + lag + "ms): " + dump);
                trip("主线程连续阻塞 " + lag + "ms（逼近 5000ms ANR 线）| " + dump);
                break;
            }
            if (ticks % 2 == 0) {
                double pss = readPssMb();
                latestPssMb = pss;
                if (pss > peakPssMb) peakPssMb = pss;
                double heapR = readHeapRatio();
                float temp = readBatteryTempC(appCtx);
                if (temp > peakTempC) peakTempC = temp;
                flushWal("ACTIVE", "");
                if (pss > MAX_PSS_MB) {
                    trip(String.format(Locale.ROOT, "TOTAL PSS %.1f MB 超过安全红线 %.0f MB", pss, MAX_PSS_MB));
                    break;
                }
                if (heapR > MAX_HEAP_RATIO) {
                    trip(String.format(Locale.ROOT, "Java Heap 占用 %.1f%% 超过安全红线 82%%", heapR * 100.0));
                    break;
                }
                if (temp >= MAX_TEMP_C) {
                    trip(String.format(Locale.ROOT, "电池温度 %.1f°C 超过热失控红线 %.1f°C", temp, MAX_TEMP_C));
                    break;
                }
            }
        }
    }

    private void flameLoop() {
        while (running.get()) {
            try { Thread.sleep(10L); } catch (InterruptedException e) { break; }
            if (!running.get() || !samplingFlame.get()) continue;
            // 仅主线程实际停滞 >=14ms（真实卡顿帧）时触发堆栈采样，避免流畅 120/144Hz 帧被 ART SuspendThread 自污染
            if (SystemClock.uptimeMillis() - lastUiBeatMs.get() < 14L) continue;
            StackTraceElement[] st = mainThread.getStackTrace();
            if (st == null || st.length == 0) continue;
            String top = pickHotFrame(st);
            if (top == null) continue;
            synchronized (stackCounts) {
                totalFlameSamples++;
                Integer prev = stackCounts.get(top);
                stackCounts.put(top, prev == null ? 1 : (prev + 1));
            }
        }
    }

    private static String pickHotFrame(StackTraceElement[] st) {
        String first = st[0].getClassName() + "." + st[0].getMethodName();
        if (first.contains("MessageQueue.nativePollOnce") || first.contains("Object.wait")) return null;
        String leaf = st[0].getClassName().substring(st[0].getClassName().lastIndexOf('.') + 1) + "." + st[0].getMethodName();
        String fallback = null;
        for (StackTraceElement e : st) {
            String cn = e.getClassName();
            if (cn.startsWith("ha.chi.neo.")) {
                if (cn.contains("ChaosBlackbox") || cn.contains("NativePerfBench")) continue;
                String app = cn + "." + e.getMethodName() + "(" + e.getFileName() + ":" + e.getLineNumber() + ")";
                return e == st[0] ? app : (leaf + " <- " + app);
            }
            if (fallback == null && (cn.startsWith("android.text.") || cn.startsWith("androidx.recyclerview.")
                    || cn.startsWith("android.view.") || cn.startsWith("android.widget."))) {
                fallback = cn + "." + e.getMethodName() + "(" + e.getFileName() + ":" + e.getLineNumber() + ")";
            }
        }
        return fallback;
    }

    private String captureMainStackSummary() {
        StackTraceElement[] st = mainThread.getStackTrace();
        if (st == null || st.length == 0) return "(empty)";
        StringBuilder sb = new StringBuilder();
        int n = Math.min(4, st.length);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(" <- ");
            sb.append(st[i].getClassName()).append('.').append(st[i].getMethodName())
              .append(':').append(st[i].getLineNumber());
        }
        return sb.toString();
    }

    private void trip(String reason) {
        if (!tripReason.isEmpty()) return;
        tripReason = reason;
        flushWal("TRIPPED", reason);
        if (onCircuitTrip != null) ui.post(() -> onCircuitTrip.accept(reason));
    }

    private void openWal() {
        try {
            File f = new File(appCtx.getCacheDir(), WAL_NAME);
            walFile = new RandomAccessFile(f, "rw");
            walFile.setLength(WAL_SIZE);
            walBuf = walFile.getChannel().map(FileChannel.MapMode.READ_WRITE, 0, WAL_SIZE);
        } catch (Throwable ignored) {
            walBuf = null;
        }
    }

    private synchronized void flushWal(String state, String extra) {
        if (walBuf == null) return;
        try {
            StringBuilder sb = new StringBuilder(512);
            sb.append("STATE=").append(state).append('\n');
            sb.append("STAGE=").append(currentStage).append('\n');
            sb.append("SEED=").append(currentSeed).append('\n');
            sb.append("TIME=").append(System.currentTimeMillis()).append('\n');
            sb.append(String.format(Locale.ROOT, "PSS=%.1fMB HEAP=%.1f%% TEMP=%.1fC\n",
                peakPssMb, readHeapRatio() * 100.0, peakTempC));
            if (extra != null && !extra.isEmpty()) sb.append("REASON=").append(extra).append('\n');
            List<String> hot = topHotspots(3);
            for (int i = 0; i < hot.size(); i++) sb.append("HOT").append(i + 1).append('=').append(hot.get(i)).append('\n');
            List<String> ps = snapshotPoisons();
            for (String p : ps) sb.append("POISON=").append(p).append('\n');
            byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
            int len = Math.min(bytes.length, WAL_SIZE - 1);
            walBuf.position(0);
            walBuf.put(bytes, 0, len);
            walBuf.put((byte) 0);
        } catch (Throwable ignored) {
            /* mmap 写入异常不阻塞监控线程 */
        }
    }

    private void closeWal() {
        walBuf = null;
        try {
            if (walFile != null) walFile.close();
        } catch (Throwable ignored) {
            /* 关闭文件句柄忽略清理异常 */
        }
        walFile = null;
    }

    private void installCrashHook() {
        prevUeh = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
            if (running.get()) {
                StringBuilder sb = new StringBuilder();
                sb.append(ex.getClass().getName()).append(": ").append(ex.getMessage());
                StackTraceElement[] st = ex.getStackTrace();
                for (int i = 0; i < Math.min(10, st.length); i++) {
                    sb.append("\n  at ").append(st[i]);
                }
                flushWal("CRASHED", sb.toString());
            }
            if (prevUeh != null) prevUeh.uncaughtException(t, ex);
        });
    }

    private void restoreCrashHook() {
        if (prevUeh != null) {
            Thread.setDefaultUncaughtExceptionHandler(prevUeh);
            prevUeh = null;
        }
    }
}
