package com.local.droidhand;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.net.LocalServerSocket;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 独立虚拟屏核心（V1.3 / Wave 1-3）。
 *
 * <p>由 droidhand.py 通过 priv（Shizuku shell）以 app_process 启动，运行在 uid 2000：
 * shell 持有 CAPTURE_VIDEO_OUTPUT / INTERNAL_SYSTEM_WINDOW / ADD_TRUSTED_DISPLAY，
 * 只有它才能创建能被其他 App 使用的 PUBLIC 虚拟屏并把应用启动到副屏。
 *
 * <p>特性：
 * - 单进程多槽位（最多 3 个 DisplaySlot），每槽位隔离锁、ImageReader、paddedFrame、编码缓存；
 * - 复用单个 paddedFrame + Canvas 一步完成去 padding / crop / downscale，降低峰值内存；
 * - Keep-Alive（2500ms 空闲超时、单连接最多 100 请求、TCP_NODELAY、单写合并、304 空包体）；
 * - 进程内 IActivityManager.startActivityAsUser 反射直启动（保留 am start 兜底）；
 * - 进程内 KeyCharacterMap 文本注入、pinch/drag/curved swipe/metaState/display 0 按键；
 * - uid 2000 剪贴板读写、应用快捷方式查询、专用无障碍 IME 租约切换与自动恢复。
 */
public final class VsCore {

    public static final String BOOTSTRAP_PREFIX = "DROIDHAND_VSCREEN_BOOTSTRAP ";
    public static final String STARTED_PREFIX = "DROIDHAND_VSCREEN_STARTED ";
    public static final String ERROR_PREFIX = "DROIDHAND_VSCREEN_ERROR ";

    private static final String TAG = "DroidHandVs";
    private static final String DROIDHAND_IME_ID = "com.local.droidhand/.DroidHandImeService";
    private static final String PREV_IME_FILE = "/data/local/tmp/droidhand_prev_ime";
    private static final int DEFAULT_WIDTH = 1080;
    private static final int DEFAULT_HEIGHT = 2340;
    private static final int DEFAULT_DPI = 420;
    private static final int FAST_WIDTH = 720;
    private static final int FAST_HEIGHT = 1560;
    private static final int FAST_DPI = 280;
    private static final int MAX_CLIPBOARD_CHARS = 65536;

    private static final Object LIFECYCLE_LOCK = new Object();
    private static final Object IME_LOCK = new Object();
    private static final SlotRegistry slotRegistry = new SlotRegistry(SlotRegistry.MAX_SLOTS);
    private static final CoreInput coreInput = new CoreInput();
    private static final CoreLaunch coreLaunch = new CoreLaunch();

    private static Context context;
    private static ThreadPoolExecutor clientPool;
    private static CoreProtocol coreProtocol;
    private static ServerSocket server;
    private static LocalServerSocket instanceLockSocket;
    private static Handler mainHandler;
    private static ScheduledExecutorService imeWatchdog;
    private static ScheduledFuture<?> imeRestoreFuture;

    private static int defaultWidth = DEFAULT_WIDTH;
    private static int defaultHeight = DEFAULT_HEIGHT;
    private static int defaultDensity = DEFAULT_DPI;
    private static String defaultPreset = "";
    private static boolean defaultIndependentPower = false;
    private static int port = -1;
    private static String token = "";
    private static String coreId = "";
    private static long idleExitSeconds;
    private static volatile boolean running;
    private static volatile long lastActivityAt;
    private static volatile String lastError = "";
    private static volatile long lastErrorAt;
    private static long startedAt;
    private static volatile String startupStage = "START";

    private static String previousIme = "";
    private static long imeLeaseExpiresAt = 0L;

    private VsCore() {
    }

    public static void main(String[] args) {
        boolean launch = false;
        boolean serverMode = false;
        for (String arg : args) {
            if ("--launch".equals(arg)) {
                launch = true;
            } else if ("--server".equals(arg)) {
                serverMode = true;
            }
        }
        if (launch == serverMode) {
            System.out.println(ERROR_PREFIX + "ARGS usage: VsCore --launch|--server");
            System.exit(2);
            return;
        }
        try {
            if (launch) {
                doLaunch(args);
                System.exit(0);
                return;
            }
            doServer(args);
        } catch (Throwable t) {
            String message = t.getClass().getSimpleName() + ": " + t.getMessage();
            System.out.println(ERROR_PREFIX + startupStage + " " + message.replace('\n', ' '));
            System.out.flush();
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // 启动父进程：setsid 拉起常驻 server，读取 bootstrap 后退出
    // ------------------------------------------------------------------

    private static void doLaunch(String[] args) throws Exception {
        startupStage = "LAUNCH";
        String classPath = System.getProperty("java.class.path", "");
        if (classPath.isEmpty() || !classPath.endsWith(".apk")) {
            throw new IllegalArgumentException("INVALID_CLASSPATH");
        }
        File apk = new File(classPath);
        String canonical = apk.getCanonicalPath();
        if (!canonical.equals(classPath) || !apk.isFile()) {
            throw new IllegalArgumentException("INVALID_CLASSPATH");
        }

        List<String> command = new ArrayList<>();
        command.add("/system/bin/setsid");
        command.add("/system/bin/app_process");
        command.add("-Djava.class.path=" + canonical);
        command.add("/system/bin");
        command.add(VsCore.class.getName());
        command.add("--server");
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--launch".equals(arg) || "--server".equals(arg)) {
                continue;
            }
            if ("--independent-power".equals(arg)) {
                command.add(arg);
                continue;
            }
            if ("--width".equals(arg) || "--height".equals(arg)
                    || "--dpi".equals(arg) || "--idle-exit".equals(arg)
                    || "--preset".equals(arg) || "--max-slots".equals(arg)) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("MISSING_ARG_VALUE " + arg);
                }
                command.add(arg);
                command.add(args[++i]);
                continue;
            }
            if (arg.startsWith("--width=") || arg.startsWith("--height=")
                    || arg.startsWith("--dpi=") || arg.startsWith("--idle-exit=")
                    || arg.startsWith("--preset=") || arg.startsWith("--max-slots=")) {
                command.add(arg);
                continue;
            }
            throw new IllegalArgumentException("UNKNOWN_ARG " + arg);
        }

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectInput(new File("/dev/null"));
        builder.redirectErrorStream(true);
        Process child = builder.start();
        boolean started = false;
        try {
            String bootstrap = readBootstrap(child, 25000L);
            started = true;
            System.out.println(STARTED_PREFIX + bootstrap);
            System.out.flush();
        } finally {
            if (!started) {
                try {
                    child.destroy();
                } catch (Throwable ignored) {
                }
                try {
                    child.destroyForcibly();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String readBootstrap(Process child, long timeoutMs) throws Exception {
        InputStream input = child.getInputStream();
        ByteArrayOutputStream logs = new ByteArrayOutputStream();
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        final String eofSentinel = new String("<<EOF>>");
        Thread readerThread = new Thread(() -> {
            try (InputStream in = input) {
                ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
                int b;
                while ((b = in.read()) != -1) {
                    if (b == '\n') {
                        lines.offer(new String(lineBuf.toByteArray(), StandardCharsets.UTF_8));
                        lineBuf.reset();
                    } else if (b != '\r' && lineBuf.size() < 4096) {
                        lineBuf.write(b);
                    }
                }
                if (lineBuf.size() > 0) {
                    lines.offer(new String(lineBuf.toByteArray(), StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
            } finally {
                lines.offer(eofSentinel);
            }
        }, "droidhand-vscreen-bootstrap");
        readerThread.setDaemon(true);
        readerThread.start();

        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (true) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0L) {
                break;
            }
            String raw = lines.poll(remaining, TimeUnit.MILLISECONDS);
            if (raw == null) {
                break;
            }
            if (raw == eofSentinel) {
                throw new IOException("CORE_EXITED " + logText(logs));
            }
            String text = raw.trim();
            if (text.startsWith(BOOTSTRAP_PREFIX)) {
                return text.substring(BOOTSTRAP_PREFIX.length());
            }
            if (text.startsWith(ERROR_PREFIX)) {
                throw new IOException(text.substring(ERROR_PREFIX.length()).trim());
            }
            if (!text.isEmpty() && logs.size() < 8192) {
                byte[] bytes = (text + "\n").getBytes(StandardCharsets.UTF_8);
                logs.write(bytes, 0, Math.min(bytes.length, 8192 - logs.size()));
            }
        }
        throw new IOException("BOOTSTRAP_TIMEOUT " + logText(logs));
    }

    private static String logText(ByteArrayOutputStream logs) {
        String text = new String(logs.toByteArray(), StandardCharsets.UTF_8).trim();
        return text.isEmpty() ? "(no output)" : text.replace('\n', ' ');
    }

    // ------------------------------------------------------------------
    // 常驻服务
    // ------------------------------------------------------------------

    private static void doServer(String[] args) throws Exception {
        defaultPreset = strArg(args, "--preset", "").trim().toLowerCase(Locale.ROOT);
        boolean fastPreset = "fast".equals(defaultPreset);
        int baseWidth = fastPreset ? FAST_WIDTH : DEFAULT_WIDTH;
        int baseHeight = fastPreset ? FAST_HEIGHT : DEFAULT_HEIGHT;
        int baseDpi = fastPreset ? FAST_DPI : DEFAULT_DPI;
        if (!defaultPreset.isEmpty() && !fastPreset && !"default".equals(defaultPreset)) {
            throw new IllegalArgumentException("UNKNOWN_PRESET " + defaultPreset);
        }

        defaultWidth = hasArg(args, "--width") ? intArg(args, "--width", baseWidth) : baseWidth;
        defaultHeight = hasArg(args, "--height") ? intArg(args, "--height", baseHeight) : baseHeight;
        defaultDensity = hasArg(args, "--dpi") ? intArg(args, "--dpi", baseDpi) : baseDpi;
        idleExitSeconds = longArg(args, "--idle-exit", 0L);
        int configuredMaxSlots = intArg(args, "--max-slots", SlotRegistry.MAX_SLOTS);
        defaultIndependentPower = hasFlag(args, "--independent-power");

        SlotRegistry.validateDisplayParams(defaultWidth, defaultHeight, defaultDensity);
        if (configuredMaxSlots < 1 || configuredMaxSlots > SlotRegistry.MAX_SLOTS) {
            throw new IllegalArgumentException("INVALID_MAX_SLOTS " + configuredMaxSlots);
        }
        slotRegistry.configure(configuredMaxSlots);

        startupStage = "SINGLETON";
        try {
            instanceLockSocket = new LocalServerSocket(
                    "droidhand_vscore_" + android.os.Process.myUid());
        } catch (IOException e) {
            throw new IllegalStateException("ALREADY_RUNNING", e);
        }

        startupStage = "LOOPER";
        if (Looper.getMainLooper() == null) {
            try {
                Looper.prepareMainLooper();
            } catch (IllegalStateException already) {
                // 已经有主 Looper，继续。
            }
        }
        mainHandler = new Handler(Looper.getMainLooper());
        startupStage = "CONTEXT";
        context = systemContext();
        // DisplayManagerService 校验 createVirtualDisplay 的 packageName 必须属于调用 uid。
        // 系统 Context 的包名是 android(uid 1000)，而本进程是 shell(2000)，要用 shell 包上下文。
        String ownerPackage = android.os.Process.myUid() == 2000 ? "com.android.shell" : "android";
        try {
            Context pkgContext = context.createPackageContext(ownerPackage, 0);
            if (pkgContext != null) {
                context = pkgContext;
            }
        } catch (Throwable t) {
            rememberError(t);
        }
        String actualPkg = "";
        try {
            actualPkg = context.getPackageName();
        } catch (Throwable ignored) {
        }
        if (!ownerPackage.equals(actualPkg)) {
            context = wrapPackageContext(context, ownerPackage);
        }

        loadPersistedPreviousIme();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                restoreImeIfNeeded();
            } catch (Throwable ignored) {
            }
        }, "droidhand-ime-shutdown-hook"));

        startupStage = "DISPLAY";
        slotRegistry.initDisplayManager(
                context,
                mainHandler,
                () -> running,
                VsCore::rememberError,
                VsCore::handleSystemSlotStopped);
        running = true;
        SlotRegistry.DisplaySlot firstSlot = createDisplaySlot(
                defaultWidth, defaultHeight, defaultDensity, defaultIndependentPower);

        startupStage = "TOKEN";
        token = randomToken();
        coreId = UUID.randomUUID().toString();
        startupStage = "LISTENER";
        server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        lastActivityAt = SystemClock.elapsedRealtime();
        startedAt = System.currentTimeMillis();
        clientPool = new ThreadPoolExecutor(
                4,
                16,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32),
                r -> {
                    Thread t = new Thread(r, "droidhand-vscreen-worker");
                    t.setDaemon(true);
                    return t;
                });
        imeWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "droidhand-ime-watchdog");
            t.setDaemon(true);
            return t;
        });
        coreProtocol = new CoreProtocol(
                token,
                () -> port,
                () -> running,
                clientPool,
                createProtocolHandlers());

        startAcceptLoop();
        startWatchdog();

        JSONObject boot = statusJson(firstSlot.displayId);
        boot.put("token", token);
        System.out.println(BOOTSTRAP_PREFIX + boot);
        System.out.flush();
        // 父进程读完 bootstrap 后管道不再有人读；服务端后续只走 HTTP 并脱离原 stdout/stderr FD。
        System.setOut(new PrintStream(nullStream()));
        System.setErr(new PrintStream(nullStream()));
        redirectStdFdsToDevNull();
        Looper.loop();
    }

    private static void redirectStdFdsToDevNull() {
        FileDescriptor devNull = null;
        try {
            devNull = Os.open("/dev/null", OsConstants.O_RDWR, 0);
            Os.dup2(devNull, 1);
            Os.dup2(devNull, 2);
        } catch (Throwable ignored) {
        } finally {
            if (devNull != null) {
                try {
                    Os.close(devNull);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static OutputStream nullStream() {
        return new OutputStream() {
            @Override
            public void write(int b) {
            }

            @Override
            public void write(byte[] b, int off, int len) {
            }
        };
    }

    private static Context wrapPackageContext(Context base, final String ownerPackage) {
        return new ContextWrapper(base) {
            @Override
            public String getPackageName() {
                return ownerPackage;
            }

            @Override
            public String getOpPackageName() {
                return ownerPackage;
            }

            @Override
            public Context getApplicationContext() {
                return this;
            }
        };
    }

    private static Context systemContext() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Throwable first = null;
        try {
            Object thread = activityThread.getMethod("systemMain").invoke(null);
            if (thread != null) {
                Object ctx = thread.getClass().getMethod("getSystemContext").invoke(thread);
                if (ctx instanceof Context) {
                    return (Context) ctx;
                }
            }
        } catch (Throwable t) {
            first = t;
        }
        try {
            Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
            if (thread == null) {
                Constructor<?> constructor = activityThread.getDeclaredConstructor();
                constructor.setAccessible(true);
                thread = constructor.newInstance();
                setInstanceBoolean(thread, "mSystemThread", true);
                setStatic(activityThread, "sCurrentActivityThread", thread);
            }
            Object ctx = thread.getClass().getMethod("getSystemContext").invoke(thread);
            if (ctx instanceof Context) {
                return (Context) ctx;
            }
        } catch (Throwable t) {
            if (first != null) {
                t.addSuppressed(first);
            }
            throw new IllegalStateException("SYSTEM_CONTEXT_UNAVAILABLE", t);
        }
        throw new IllegalStateException("SYSTEM_CONTEXT_UNAVAILABLE");
    }

    private static void setStatic(Class<?> type, String name, Object value) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static void setInstanceBoolean(Object target, String name, boolean value)
            throws Exception {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                Field field = cls.getDeclaredField(name);
                field.setAccessible(true);
                field.setBoolean(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static SlotRegistry.DisplaySlot createDisplaySlot(
            int w, int h, int dpi, boolean independentPower) throws Exception {
        return slotRegistry.createSlot(
                context,
                mainHandler,
                w,
                h,
                dpi,
                independentPower,
                () -> running,
                (slot, reader) -> CoreFrames.onImageAvailable(slot, reader, VsCore::rememberError),
                VsCore::rememberError,
                VsCore::handleSystemSlotStopped);
    }

    private static void handleSystemSlotStopped(int targetDisplayId, String reason) {
        SlotRegistry.DetachResult result = slotRegistry.detachAndRelease(targetDisplayId);
        if (result.wasRemoved() && result.isEmpty() && running) {
            shutdown(reason);
        }
    }

    private static void startAcceptLoop() {
        Thread accept = new Thread(() -> {
            while (running) {
                Socket socket;
                try {
                    ServerSocket current = server;
                    if (current == null) {
                        break;
                    }
                    socket = current.accept();
                    try {
                        socket.setTcpNoDelay(true);
                    } catch (Throwable ignored) {
                        // 套接字选项设置失败不影响请求分发
                    }
                } catch (Throwable t) {
                    if (!running) {
                        break;
                    }
                    try {
                        Thread.sleep(50L);
                    } catch (InterruptedException ie) {
                        break;
                    }
                    continue;
                }
                ThreadPoolExecutor pool = clientPool;
                CoreProtocol protocol = coreProtocol;
                if (pool == null || protocol == null) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                        // 服务关闭阶段的套接字释放异常可忽略
                    }
                    break;
                }
                try {
                    pool.execute(() -> protocol.handle(socket));
                } catch (RejectedExecutionException rejected) {
                    try (Socket s = socket) {
                        s.setSoTimeout(500);
                        WireFormat.sendJson(
                                s.getOutputStream(), 503, error("server_busy"), null, false);
                    } catch (Throwable ignored) {
                        // 繁忙拒绝响应写回失败时直接关闭连接
                    }
                } catch (Throwable t) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                        // 提交异常后尽力关闭连接
                    }
                }
            }
        }, "droidhand-vscreen-http");
        accept.setDaemon(true);
        accept.start();
    }

    private static void startWatchdog() {
        Thread watchdog = new Thread(() -> {
            while (running) {
                long sleepMs = 1000L;
                if (idleExitSeconds > 0) {
                    long idleLimitMs = idleExitSeconds * 1000L;
                    long elapsedMs = SystemClock.elapsedRealtime() - lastActivityAt;
                    long remainingMs = idleLimitMs - elapsedMs;
                    if (remainingMs <= 0L) {
                        if (coreProtocol == null || coreProtocol.inFlightCount() == 0) {
                            shutdown("idle_timeout");
                            return;
                        }
                        sleepMs = 100L;
                    } else {
                        sleepMs = Math.max(50L, Math.min(2000L, remainingMs));
                    }
                }
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "droidhand-vscreen-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    // ------------------------------------------------------------------
    // 核心协议回调装配（委托 CoreProtocol，退出写权留在 VsCore）
    // ------------------------------------------------------------------

    static final class InvalidParameterException extends Exception {
        InvalidParameterException(String message) {
            super(message);
        }
    }

    private static CoreProtocol.Handlers createProtocolHandlers() {
        return new CoreProtocol.Handlers() {
            @Override public int primaryDisplayId() { return slotRegistry.primaryDisplayId(); }
            @Override public int slotsCount() { return slotRegistry.size(); }
            @Override public boolean hasActiveSlots() { return !slotRegistry.isEmpty(); }
            @Override public String coreId() { return coreId; }
            @Override public void touchActivity() { VsCore.touchActivity(); }
            @Override public long idleRemainingSeconds() { return VsCore.idleRemainingSeconds(); }
            @Override public JSONObject status(int d) throws JSONException { return statusJson(d); }
            @Override public boolean snapshot(CoreProtocol.Request req,
                                              CoreFrames.FrameResponseWriter w,
                                              boolean keepAlive) throws Exception {
                return VsCore.snapshot(req, w, keepAlive);
            }
            @Override public JSONObject waitSettle(CoreProtocol.Request r) throws Exception { return VsCore.waitSettle(r); }
            @Override public JSONObject launch(CoreProtocol.Request r) throws Exception { return dispatchLaunch(r); }
            @Override public JSONObject startActivity(CoreProtocol.Request r) throws Exception { return dispatchStartActivity(r); }
            @Override public JSONObject input(CoreProtocol.Request r) throws Exception { return dispatchInput(r); }
            @Override public JSONObject clipboardGet() throws JSONException { return VsCore.clipboardGet(); }
            @Override public JSONObject clipboardSet(CoreProtocol.Request r) throws JSONException { return VsCore.clipboardSet(r); }
            @Override public JSONObject shortcuts(CoreProtocol.Request r) throws Exception {
                return coreLaunch.getShortcuts(r.param("package"));
            }
            @Override public JSONObject imeSwitch(CoreProtocol.Request r) throws Exception { return VsCore.imeSwitch(r); }
            @Override public JSONObject imeRestore() throws Exception { return VsCore.imeRestore(); }
            @Override public JSONObject imeStatus() throws JSONException { return imeStatusJson(); }
            @Override public JSONObject slotsList() throws JSONException { return slotRegistry.slotsListJson(); }
            @Override public JSONObject slotCreate(CoreProtocol.Request r) throws Exception { return VsCore.slotCreate(r); }
            @Override public JSONObject slotDestroy(CoreProtocol.Request r) throws Exception { return VsCore.slotDestroy(r); }
            @Override public JSONObject slotIdle(CoreProtocol.Request r) throws Exception { return VsCore.slotIdle(r); }
            @Override public void requestShutdown(String reason) { scheduleShutdown(reason); }
            @Override public void reportError(Throwable t) { rememberError(t); }
        };
    }

    private static void rememberError(Throwable t) {
        if (t == null) {
            return;
        }
        lastErrorAt = System.currentTimeMillis();
        StringBuilder text = new StringBuilder(t.getClass().getSimpleName());
        text.append(": ").append(t.getMessage());
        StackTraceElement[] trace = t.getStackTrace();
        for (int i = 0; i < trace.length && i < 4; i++) {
            text.append(" @").append(trace[i]);
        }
        Throwable cause = t.getCause();
        if (cause != null && cause != t) {
            text.append(" cause=").append(cause.getClass().getSimpleName())
                    .append(": ").append(cause.getMessage());
        }
        lastError = text.toString();
    }

    private static void touchActivity() {
        lastActivityAt = SystemClock.elapsedRealtime();
    }

    private static long idleRemainingSeconds() {
        if (idleExitSeconds <= 0) {
            return -1;
        }
        long elapsed = (SystemClock.elapsedRealtime() - lastActivityAt) / 1000L;
        return Math.max(0L, idleExitSeconds - elapsed);
    }

    private static JSONObject statusJson(int requestedDisplayId) throws JSONException {
        JSONObject result = ok();
        result.put("service", "droidhand-vscreen");
        result.put("active", running);
        SlotRegistry.DisplaySlot slot = slotRegistry.resolveSlot(requestedDisplayId);
        if (slot != null) {
            result.put("display_id", slot.displayId);
            result.put("width", slot.slotWidth);
            result.put("height", slot.slotHeight);
            result.put("density", slot.slotDensity);
            CoreFrames.putFrameSummary(slot, result);
            result.put("missing_display_flags", slot.missingFlags);
            result.put("display_paused", slot.displayPaused);
            result.put("idle_surface", slot.idleSurface);
            result.put("display_state", SlotRegistry.displayState(slot));
        } else {
            result.put("display_id", slotRegistry.primaryDisplayId());
            result.put("width", defaultWidth);
            result.put("height", defaultHeight);
            result.put("density", defaultDensity);
            result.put("frame_seq", 0);
            result.put("has_frame", false);
            result.put("frame_age_ms", -1);
            result.put("missing_display_flags", "");
            result.put("display_paused", false);
            result.put("idle_surface", false);
            result.put("display_state", "unknown");
        }
        result.put("port", port);
        result.put("pid", android.os.Process.myPid());
        result.put("uid", android.os.Process.myUid());
        result.put("core_id", coreId);
        result.put("started_at", startedAt);
        result.put("uptime_ms", startedAt == 0 ? 0 : System.currentTimeMillis() - startedAt);
        result.put("idle_exit_s", idleExitSeconds);
        result.put("idle_remaining_s", idleRemainingSeconds());
        result.put("last_error", lastError);
        result.put("last_error_at", lastErrorAt);
        result.put("interactive", isInteractive());
        result.put("max_slots", slotRegistry.maxSlots());
        result.put("preset", defaultPreset);
        result.put("independent_power", defaultIndependentPower);
        result.put("slots", slotRegistry.slotsSummaryArray());
        synchronized (IME_LOCK) {
            long rem = imeLeaseExpiresAt > 0L
                    ? Math.max(0L, imeLeaseExpiresAt - SystemClock.elapsedRealtime())
                    : 0L;
            result.put("ime_lease_remaining_ms", rem);
        }
        return result;
    }

    // ------------------------------------------------------------------
    // 多槽位管理
    // ------------------------------------------------------------------

    private static JSONObject slotCreate(CoreProtocol.Request req) throws Exception {
        String preset = req.param("preset").trim().toLowerCase(Locale.ROOT);
        boolean fast = "fast".equals(preset);
        int baseW = fast ? FAST_WIDTH : defaultWidth;
        int baseH = fast ? FAST_HEIGHT : defaultHeight;
        int baseDpi = fast ? FAST_DPI : defaultDensity;
        int w = req.hasParam("width") ? req.intParam("width", baseW) : baseW;
        int h = req.hasParam("height") ? req.intParam("height", baseH) : baseH;
        int dpi = req.hasParam("dpi") ? req.intParam("dpi", baseDpi) : baseDpi;
        boolean indep = req.boolParam("independent_power", defaultIndependentPower);
        try {
            SlotRegistry.validateDisplayParams(w, h, dpi);
        } catch (IllegalArgumentException e) {
            throw new InvalidParameterException(e.getMessage());
        }
        try {
            SlotRegistry.DisplaySlot created = createDisplaySlot(w, h, dpi, indep);
            JSONObject res = ok();
            res.put("created", true);
            res.put("port", port);
            res.put("pid", android.os.Process.myPid());
            res.put("core_id", coreId);
            res.put("display_id", created.displayId);
            res.put("width", created.slotWidth);
            res.put("height", created.slotHeight);
            res.put("density", created.slotDensity);
            res.put("independent_power", created.independentPower);
            res.put("slots_count", slotRegistry.size());
            return res;
        } catch (IllegalStateException e) {
            if ("SLOT_LIMIT_REACHED".equals(e.getMessage())) {
                JSONObject err = error("slot_limit_reached");
                err.put("max_slots", slotRegistry.maxSlots());
                return err;
            }
            throw e;
        }
    }

    private static JSONObject slotDestroy(CoreProtocol.Request req) throws Exception {
        int requested = req.requestedDisplayId();
        SlotRegistry.DetachResult result = slotRegistry.detachAndRelease(requested);
        if (!result.wasRemoved()) {
            JSONObject err = error("display_not_found");
            if (result.targetDisplayId > 0) {
                err.put("display_id", result.targetDisplayId);
            }
            return err;
        }
        JSONObject res = ok();
        res.put("display_id", result.targetDisplayId);
        res.put("destroyed", true);
        res.put("remaining_slots", result.remainingSlots);
        res.put("primary_display_id", result.primaryDisplayId);
        return res;
    }

    private static JSONObject slotIdle(CoreProtocol.Request req) throws Exception {
        int requested = req.requestedDisplayId();
        boolean idle = req.boolParam("idle", true);
        return slotRegistry.setSlotIdle(requested, idle);
    }

    // ------------------------------------------------------------------
    // 截图与帧等待
    // ------------------------------------------------------------------

    private static JSONObject waitSettle(CoreProtocol.Request req) throws Exception {
        int requested = req.requestedDisplayId();
        SlotRegistry.DisplaySlot slot = slotRegistry.resolveSlot(requested);
        if (slot == null) {
            return error("display_not_found");
        }
        int quietMs = Math.max(0, Math.min(req.intParam("quiet_ms", 180), 5000));
        int timeoutMs = Math.max(50, Math.min(req.intParam("timeout_ms", 1500), 25000));
        long afterSeq = req.longParam("after_seq", 0L);
        return CoreFrames.waitSettle(slot, quietMs, timeoutMs, afterSeq, () -> running);
    }

    private static boolean snapshot(CoreProtocol.Request req,
                                    CoreFrames.FrameResponseWriter writer,
                                    boolean keepAlive) throws Exception {
        int requestedDisplay = req.requestedDisplayId();
        SlotRegistry.DisplaySlot slot = slotRegistry.resolveSlot(requestedDisplay);
        if (slot == null) {
            return writer.sendJsonKeepAlive(404, error("display_not_found"), keepAlive);
        }
        int max = req.intParam("max", 0);
        if (max < 0) {
            throw new InvalidParameterException("max must be >= 0");
        }
        boolean grid = req.boolParam("grid", false);
        String format = req.param("format");
        boolean jpeg = "jpg".equalsIgnoreCase(format) || "jpeg".equalsIgnoreCase(format);
        if (format.isEmpty()) {
            jpeg = true;
        }
        int quality = Math.max(30, Math.min(req.intParam("quality", 85), 100));
        boolean b64 = req.boolParam("b64", false);
        String cropParam = req.param("crop").trim();
        long sinceSeq = req.longParam("since_seq", 0L);
        String ifNoneMatch = req.headers == null ? "" : req.headers.get("if-none-match");
        CoreFrames.SnapshotRequest snapReq = new CoreFrames.SnapshotRequest(
                max, grid, jpeg, quality, b64, cropParam, sinceSeq, ifNoneMatch);
        return CoreFrames.snapshot(
                slot, snapReq, () -> running, VsCore::rememberError, writer, keepAlive);
    }

    // ------------------------------------------------------------------
    // 应用启动与快捷方式（委托 CoreLaunch）
    // ------------------------------------------------------------------

    private static JSONObject dispatchLaunch(CoreProtocol.Request req) throws Exception {
        int requestedDisplay = req.requestedDisplayId();
        String component = req.param("component");
        String pkg = req.param("package");
        boolean multipleTask = req.boolParam("multiple_task", false);
        return coreLaunch.launchPackage(
                context, slotRegistry, requestedDisplay, component, pkg,
                multipleTask, VsCore::rememberError);
    }

    private static JSONObject dispatchStartActivity(CoreProtocol.Request req) throws Exception {
        int requestedDisplay = req.requestedDisplayId();
        return coreLaunch.startActivityEndpoint(
                context,
                slotRegistry,
                requestedDisplay,
                req.param("uri"),
                req.param("action"),
                req.param("component"),
                req.param("package"),
                req.param("mime"),
                req.boolParam("multiple_task", false),
                req.body,
                VsCore::rememberError);
    }

    // ------------------------------------------------------------------
    // 剪贴板读写（uid 2000，严禁记录任何剪贴板文本）
    // ------------------------------------------------------------------

    private static ClipboardManager getClipboardManagerOnMain() {
        if (context == null || mainHandler == null) {
            return null;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        }
        final AtomicReference<ClipboardManager> ref = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                ref.set((ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE));
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

    private static JSONObject clipboardGet() throws JSONException {
        try {
            ClipboardManager cm = getClipboardManagerOnMain();
            if (cm == null) {
                return error("clipboard_unavailable");
            }
            ClipData clip = cm.getPrimaryClip();
            ClipDescription desc = cm.getPrimaryClipDescription();
            boolean sensitive = false;
            if (Build.VERSION.SDK_INT >= 33 && desc != null && desc.getExtras() != null) {
                sensitive = desc.getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false);
            }
            String text = "";
            if (clip != null && clip.getItemCount() > 0) {
                CharSequence cs = clip.getItemAt(0).coerceToText(context);
                if (cs != null) {
                    text = cs.toString();
                }
            }
            if (text.length() > MAX_CLIPBOARD_CHARS) {
                return error("clipboard_too_large");
            }
            JSONObject res = ok();
            res.put("text", text);
            res.put("chars", text.length());
            res.put("sensitive", sensitive);
            return res;
        } catch (Throwable t) {
            return error("clipboard_read_failed");
        }
    }

    private static JSONObject clipboardSet(CoreProtocol.Request req) throws JSONException {
        if (!req.hasRawParam("text")) {
            return error("missing_text");
        }
        String text = req.param("text");
        if (text.length() > MAX_CLIPBOARD_CHARS) {
            return error("clipboard_too_large");
        }
        boolean sensitive = req.boolParam("sensitive", false);
        try {
            ClipboardManager cm = getClipboardManagerOnMain();
            if (cm == null) {
                return error("clipboard_unavailable");
            }
            if (text.isEmpty()) {
                try {
                    cm.clearPrimaryClip();
                } catch (Throwable ignored) {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""));
                }
            } else {
                ClipData clip = ClipData.newPlainText("DroidHand", text);
                if (sensitive && Build.VERSION.SDK_INT >= 33) {
                    PersistableBundle extras = new PersistableBundle();
                    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                    clip.getDescription().setExtras(extras);
                }
                cm.setPrimaryClip(clip);
            }
            JSONObject res = ok();
            res.put("chars", text.length());
            res.put("cleared", text.isEmpty());
            res.put("sensitive", sensitive);
            return res;
        } catch (Throwable t) {
            return error("clipboard_write_failed");
        }
    }

    // ------------------------------------------------------------------
    // 专用无障碍 IME 租约切换与自动恢复
    // ------------------------------------------------------------------

    private static String readActiveIme() {
        try {
            if (context != null) {
                String v = Settings.Secure.getString(
                        context.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
                if (v != null && !v.trim().isEmpty()) {
                    return v.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            CoreExec.ExecResult er = CoreExec.exec(2000L, "/system/bin/settings",
                    "get", "secure", "default_input_method");
            if (er.exit == 0 && !er.output.isEmpty() && !"null".equalsIgnoreCase(er.output.trim())) {
                return er.output.trim();
            }
        } catch (Throwable ignored) {
            // settings 命令兜底失败时返回空串
        }
        return "";
    }

    private static void loadPersistedPreviousIme() {
        File file = new File(PREV_IME_FILE);
        if (!file.isFile()) {
            return;
        }
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[256];
            int n = fis.read(buf);
            if (n > 0) {
                String saved = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
                if (!saved.isEmpty() && !DROIDHAND_IME_ID.equals(saved)) {
                    previousIme = saved;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void persistPreviousIme(String imeId) {
        if (imeId == null || imeId.isEmpty() || DROIDHAND_IME_ID.equals(imeId)) {
            return;
        }
        try (FileOutputStream fos = new FileOutputStream(PREV_IME_FILE)) {
            fos.write(imeId.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try {
                Os.chmod(PREV_IME_FILE, 0600);
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    private static void clearPersistedPreviousIme() {
        try {
            new File(PREV_IME_FILE).delete();
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject imeSwitch(CoreProtocol.Request req) throws Exception {
        long leaseMs = Math.max(1000L, Math.min(req.longParam("lease_ms", 8000L), 30000L));
        synchronized (IME_LOCK) {
            String current = readActiveIme();
            if (!current.isEmpty() && !DROIDHAND_IME_ID.equals(current)) {
                previousIme = current;
                persistPreviousIme(current);
            } else if (previousIme.isEmpty()) {
                loadPersistedPreviousIme();
            }

            CoreExec.ExecResult enableRes = CoreExec.exec(3000L, "/system/bin/ime", "enable", DROIDHAND_IME_ID);
            CoreExec.ExecResult setRes = CoreExec.exec(3000L, "/system/bin/ime", "set", DROIDHAND_IME_ID);
            if (setRes.exit != 0) {
                JSONObject err = error("ime_switch_failed");
                err.put("enable_exit", enableRes.exit);
                err.put("set_exit", setRes.exit);
                err.put("output", CoreExec.trim(setRes.output, 400));
                return err;
            }

            imeLeaseExpiresAt = SystemClock.elapsedRealtime() + leaseMs;
            scheduleImeAutoRestore(leaseMs);

            JSONObject res = ok();
            res.put("active_ime", DROIDHAND_IME_ID);
            res.put("previous_ime", previousIme);
            res.put("lease_remaining_ms", leaseMs);
            return res;
        }
    }

    private static void scheduleImeAutoRestore(long delayMs) {
        if (imeRestoreFuture != null) {
            imeRestoreFuture.cancel(false);
            imeRestoreFuture = null;
        }
        if (imeWatchdog == null || imeWatchdog.isShutdown()) {
            return;
        }
        imeRestoreFuture = imeWatchdog.schedule(() -> {
            synchronized (IME_LOCK) {
                if (imeLeaseExpiresAt > 0L
                        && SystemClock.elapsedRealtime() >= imeLeaseExpiresAt - 20L) {
                    restoreImeLocked();
                }
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private static JSONObject imeRestore() throws Exception {
        synchronized (IME_LOCK) {
            boolean restored = restoreImeLocked();
            String current = readActiveIme();
            JSONObject res = ok();
            res.put("restored", restored);
            res.put("active_ime", current);
            res.put("previous_ime", previousIme);
            res.put("lease_remaining_ms", 0L);
            return res;
        }
    }

    private static void restoreImeIfNeeded() {
        synchronized (IME_LOCK) {
            restoreImeLocked();
        }
    }

    private static boolean restoreImeLocked() {
        imeLeaseExpiresAt = 0L;
        if (imeRestoreFuture != null) {
            imeRestoreFuture.cancel(false);
            imeRestoreFuture = null;
        }
        if (previousIme.isEmpty()) {
            loadPersistedPreviousIme();
        }
        if (previousIme.isEmpty() || DROIDHAND_IME_ID.equals(previousIme)) {
            return false;
        }
        String current = readActiveIme();
        if (previousIme.equals(current)) {
            clearPersistedPreviousIme();
            return true;
        }
        try {
            CoreExec.ExecResult er = CoreExec.exec(3000L, "/system/bin/ime", "set", previousIme);
            if (er.exit == 0) {
                clearPersistedPreviousIme();
                return true;
            }
        } catch (Throwable t) {
            rememberError(t);
        }
        return false;
    }

    private static JSONObject imeStatusJson() throws JSONException {
        synchronized (IME_LOCK) {
            String active = readActiveIme();
            long rem = imeLeaseExpiresAt > 0L
                    ? Math.max(0L, imeLeaseExpiresAt - SystemClock.elapsedRealtime())
                    : 0L;
            JSONObject res = ok();
            res.put("active_ime", active);
            res.put("previous_ime", previousIme);
            res.put("lease_remaining_ms", rem);
            res.put("droidhand_ime_active", DROIDHAND_IME_ID.equals(active));
            return res;
        }
    }

    // ------------------------------------------------------------------
    // 输入注入（委托 CoreInput）
    // ------------------------------------------------------------------

    private static JSONObject dispatchInput(CoreProtocol.Request req) throws Exception {
        CoreInput.InputParams p = new CoreInput.InputParams();
        p.requestedDisplay = req.requestedDisplayId();
        String action = req.param("action").toLowerCase(Locale.ROOT);
        if (action.isEmpty()) {
            action = req.param("command").toLowerCase(Locale.ROOT);
        }
        p.action = action;
        if ("tap".equals(action) || "longpress".equals(action) || "long_press".equals(action)) {
            p.x = req.intParam("x", Integer.MIN_VALUE);
            p.y = req.intParam("y", Integer.MIN_VALUE);
            if (!"tap".equals(action)) {
                p.duration = req.intParam("duration", 800);
            }
        } else if ("swipe".equals(action)) {
            p.x1 = req.intParam("x1", Integer.MIN_VALUE);
            p.y1 = req.intParam("y1", Integer.MIN_VALUE);
            p.x2 = req.intParam("x2", Integer.MIN_VALUE);
            p.y2 = req.intParam("y2", Integer.MIN_VALUE);
            p.duration = req.intParam("duration", 300);
            p.curve = req.floatParam("curve", 0f);
            p.hasCtrlPt = req.hasParam("cx") && req.hasParam("cy");
            p.ctrlX = req.floatParam("cx", 0f);
            p.ctrlY = req.floatParam("cy", 0f);
        } else if ("drag".equals(action)) {
            p.x1 = req.intParam("x1", Integer.MIN_VALUE);
            p.y1 = req.intParam("y1", Integer.MIN_VALUE);
            p.x2 = req.intParam("x2", Integer.MIN_VALUE);
            p.y2 = req.intParam("y2", Integer.MIN_VALUE);
            p.holdStart = req.intParam("hold_start", 300);
            p.dwellEnd = req.intParam("dwell_end", 150);
            p.duration = req.intParam("duration", 500);
        } else if ("pinch".equals(action)) {
            p.cx = req.intParam("cx", Integer.MIN_VALUE);
            p.cy = req.intParam("cy", Integer.MIN_VALUE);
            p.scale = req.floatParam("scale", 0f);
            p.startDist = req.floatParam("start_dist", -1f);
            p.endDist = req.floatParam("end_dist", -1f);
            p.angle = req.floatParam("angle", 0f);
            p.duration = req.intParam("duration", 300);
        } else if ("key".equals(action)) {
            p.keySpec = req.param("key");
            p.explicitMeta = req.intParam("meta_state", req.intParam("meta", 0));
        } else if ("text".equals(action)) {
            p.text = req.param("text");
        }
        return coreInput.inject(context, slotRegistry, p, VsCore::rememberError);
    }

    private static void scheduleShutdown(String reason) {
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(250L);
            } catch (InterruptedException ignored) {
            }
            shutdown(reason);
        }, "droidhand-vscreen-destroy");
        thread.setDaemon(true);
        thread.start();
    }

    private static void shutdown(String reason) {
        synchronized (LIFECYCLE_LOCK) {
            if (!running) {
                return;
            }
            running = false;
        }
        try {
            restoreImeIfNeeded();
        } catch (Throwable ignored) {
        }
        try {
            if (imeWatchdog != null) {
                imeWatchdog.shutdownNow();
                imeWatchdog = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            ServerSocket current = server;
            server = null;
            if (current != null) {
                current.close();
            }
        } catch (Throwable ignored) {
        }
        slotRegistry.unregisterDisplayListener();
        slotRegistry.drainAllAndRelease();
        try {
            ThreadPoolExecutor pool = clientPool;
            clientPool = null;
            if (pool != null) {
                pool.shutdownNow();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (instanceLockSocket != null) {
                instanceLockSocket.close();
                instanceLockSocket = null;
            }
        } catch (Throwable ignored) {
        }
        System.exit(0);
    }

    // ------------------------------------------------------------------
    // 参数与 HTTP 工具
    // ------------------------------------------------------------------

    private static boolean hasFlag(String[] args, String key) {
        for (int i = 0; i < args.length; i++) {
            if (key.equals(args[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasArg(String[] args, String key) {
        for (int i = 0; i < args.length; i++) {
            if (key.equals(args[i]) || args[i].startsWith(key + "=")) {
                return true;
            }
        }
        return false;
    }

    private static String strArg(String[] args, String key, String fallback) {
        for (int i = 0; i < args.length; i++) {
            if (key.equals(args[i])) {
                return i + 1 < args.length ? args[i + 1] : fallback;
            }
            if (args[i].startsWith(key + "=")) {
                return args[i].substring(key.length() + 1);
            }
        }
        return fallback;
    }

    private static int intArg(String[] args, String key, int fallback) {
        for (int i = 0; i < args.length; i++) {
            if (key.equals(args[i])) {
                if (i + 1 < args.length) {
                    try {
                        return Integer.parseInt(args[i + 1]);
                    } catch (NumberFormatException e) {
                        return fallback;
                    }
                }
                return fallback;
            }
            if (args[i].startsWith(key + "=")) {
                try {
                    return Integer.parseInt(args[i].substring(key.length() + 1));
                } catch (NumberFormatException e) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    private static long longArg(String[] args, String key, long fallback) {
        for (int i = 0; i < args.length; i++) {
            if (key.equals(args[i])) {
                if (i + 1 < args.length) {
                    try {
                        return Long.parseLong(args[i + 1]);
                    } catch (NumberFormatException e) {
                        return fallback;
                    }
                }
                return fallback;
            }
            if (args[i].startsWith(key + "=")) {
                try {
                    return Long.parseLong(args[i].substring(key.length() + 1));
                } catch (NumberFormatException e) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    private static boolean isInteractive() {
        try {
            PowerManager manager =
                    (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return manager != null && manager.isInteractive();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String randomToken() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            out.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return out.toString();
    }

    private static JSONObject ok() {
        return Json.ok();
    }

    private static JSONObject error(String code) {
        return Json.error(code);
    }
}
