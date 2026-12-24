package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * APK 更新任务统一认领、不可变快照、锁外耗时校验、并发竞态与锁断言回归测试：
 *   1. 自动静默安装与手动安装并发竞态：短锁内仅一方成功认领，另一方直接退让，绝不双重安装；
 *   2. 耗时签名/哈希校验在锁外执行（断言 !Thread.holdsLock(u)），期间 setFlavor 立即获取锁并递增代次；
 *   3. 方案切换并发：正在校验旧 28 包时切换到 36，提交前代次/方案校验拦截旧提交，不调安装、清理旧包并补查新方案；
 *   4. 工具包并发占用：锁外校验期间 devkit 进入 moving 状态时，提交前改为推迟等待（保留 user 语义），devkit 结束后释放安装；
 *   5. 锁断言与 stagedFromPrefs 收口：未持 Updater 锁调用 *Locked 与 stagedFromPrefs 访问器必抛 IllegalStateException。
 */
public class UpdaterAppInstallConcurrencyTest {
    static int fail = 0;

    static void check(String what, boolean ok) {
        if (!ok) fail++;
        System.out.println((ok ? "✓ " : "✗ ") + what);
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("upd-app-install-race-");
        try {
            runAllInIsolatedLoader(tmp);
        } finally {
            try (java.util.stream.Stream<Path> s = Files.walk(tmp)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.delete(p); } catch (Exception ignored) { /* 清理测试临时目录 */ }
                });
            }
        }
        if (fail > 0) {
            System.err.println("UpdaterAppInstallConcurrencyTest FAILED: " + fail);
            System.exit(1);
        }
        System.out.println("UpdaterAppInstallConcurrencyTest: all passed");
    }

    private static void runAllInIsolatedLoader(Path tmp) throws Exception {
        Path stubSrc = tmp.resolve("src");
        Path stubOut = Files.createDirectories(tmp.resolve("stubs"));
        Path homeDir = Files.createDirectories(tmp.resolve("home"));
        Path usrDir = Files.createDirectories(tmp.resolve("usr"));
        Path filesDir = Files.createDirectories(tmp.resolve("files"));
        Path updatesDir = Files.createDirectories(filesDir.resolve("updates"));

        Path logJava = stubSrc.resolve("android/util/Log.java");
        Path jsonJava = stubSrc.resolve("org/json/JSONObject.java");
        Path ctxJava = stubSrc.resolve("ha/chi/neo/TestAppInstallContext.java");
        Files.createDirectories(logJava.getParent());
        Files.createDirectories(jsonJava.getParent());
        Files.createDirectories(ctxJava.getParent());

        Files.writeString(logJava,
            "package android.util;\n"
            + "public final class Log {\n"
            + "  public static int i(String t, String m) { return 0; }\n"
            + "  public static int w(String t, String m) { return 0; }\n"
            + "  public static int e(String t, String m) { return 0; }\n"
            + "}\n");
        Files.writeString(jsonJava,
            "package org.json;\n"
            + "import java.util.*;\n"
            + "public class JSONObject {\n"
            + "  public static final Object NULL = new Object();\n"
            + "  private final Map<String, Object> m = new HashMap<>();\n"
            + "  public JSONObject() {}\n"
            + "  public JSONObject(String s) {}\n"
            + "  public JSONObject put(String k, boolean v) { m.put(k, v); return this; }\n"
            + "  public JSONObject put(String k, long v) { m.put(k, v); return this; }\n"
            + "  public JSONObject put(String k, Object v) { m.put(k, v); return this; }\n"
            + "  public boolean optBoolean(String k) { return optBoolean(k, false); }\n"
            + "  public boolean optBoolean(String k, boolean d) { Object v = m.get(k); return v instanceof Boolean b ? b : d; }\n"
            + "  public String optString(String k) { return optString(k, \"\"); }\n"
            + "  public String optString(String k, String d) { Object v = m.get(k); return v == null ? d : String.valueOf(v); }\n"
            + "  public long optLong(String k) { Object v = m.get(k); return v instanceof Number n ? n.longValue() : 0L; }\n"
            + "}\n");
        Files.writeString(ctxJava,
            "package ha.chi.neo;\n"
            + "import android.content.ContextWrapper;\n"
            + "import android.content.SharedPreferences;\n"
            + "import android.content.pm.ApplicationInfo;\n"
            + "import java.util.*;\n"
            + "import java.util.concurrent.ConcurrentHashMap;\n"
            + "public final class TestAppInstallContext extends ContextWrapper {\n"
            + "  public Map<String, Object> prefsMap;\n"
            + "  public ApplicationInfo appInfo;\n"
            + "  public TestAppInstallContext() { super(null); }\n"
            + "  @Override public ApplicationInfo getApplicationInfo() { return appInfo; }\n"
            + "  @Override public SharedPreferences getSharedPreferences(String name, int mode) {\n"
            + "    return new SharedPreferences() {\n"
            + "      @Override public Map<String, ?> getAll() { return new HashMap<>(prefsMap); }\n"
            + "      @Override public String getString(String k, String d) { Object v = prefsMap.get(k); return v instanceof String s ? s : d; }\n"
            + "      @Override public Set<String> getStringSet(String k, Set<String> d) { return d; }\n"
            + "      @Override public int getInt(String k, int d) { Object v = prefsMap.get(k); return v instanceof Integer i ? i : d; }\n"
            + "      @Override public long getLong(String k, long d) { Object v = prefsMap.get(k); return v instanceof Long l ? l : d; }\n"
            + "      @Override public float getFloat(String k, float d) { return d; }\n"
            + "      @Override public boolean getBoolean(String k, boolean d) { Object v = prefsMap.get(k); return v instanceof Boolean b ? b : d; }\n"
            + "      @Override public boolean contains(String k) { return prefsMap.containsKey(k); }\n"
            + "      @Override public Editor edit() {\n"
            + "        return new Editor() {\n"
            + "          private final Map<String, Object> pending = new HashMap<>();\n"
            + "          private final Set<String> removed = new HashSet<>();\n"
            + "          @Override public Editor putString(String k, String v) { pending.put(k, v); return this; }\n"
            + "          @Override public Editor putStringSet(String k, Set<String> v) { pending.put(k, v); return this; }\n"
            + "          @Override public Editor putInt(String k, int v) { pending.put(k, v); return this; }\n"
            + "          @Override public Editor putLong(String k, long v) { pending.put(k, v); return this; }\n"
            + "          @Override public Editor putFloat(String k, float v) { pending.put(k, v); return this; }\n"
            + "          @Override public Editor putBoolean(String k, boolean v) { pending.put(k, v); return this; }\n"
            + "          @Override public Editor remove(String k) { removed.add(k); return this; }\n"
            + "          @Override public Editor clear() { prefsMap.clear(); return this; }\n"
            + "          @Override public boolean commit() { apply(); return true; }\n"
            + "          @Override public void apply() { for (String k : removed) prefsMap.remove(k); prefsMap.putAll(pending); }\n"
            + "        };\n"
            + "      }\n"
            + "      @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}\n"
            + "      @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}\n"
            + "    };\n"
            + "  }\n"
            + "}\n");

        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        if (jc == null) throw new IllegalStateException("JDK JavaCompiler unavailable");
        int rc = jc.run(null, null, null, "-cp", System.getProperty("java.class.path"), "-d", stubOut.toString(),
            logJava.toString(), jsonJava.toString(), ctxJava.toString());
        if (rc != 0) throw new IllegalStateException("stub compile failed: " + rc);

        URL outUrl = UpdaterAppInstallConcurrencyTest.class.getProtectionDomain().getCodeSource().getLocation();
        URL[] urls = new URL[] { stubOut.toUri().toURL(), outUrl };
        try (URLClassLoader cl = new URLClassLoader(urls, UpdaterAppInstallConcurrencyTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> c = findLoadedClass(name);
                    if (c == null && ("android.util.Log".equals(name)
                        || "org.json.JSONObject".equals(name)
                        || name.startsWith("ha.chi.neo."))) {
                        try { c = findClass(name); } catch (ClassNotFoundException ignored) { /* 委派父加载器 */ }
                    }
                    if (c == null) return super.loadClass(name, resolve);
                    if (resolve) resolveClass(c);
                    return c;
                }
            }
        }) {
            Class<?> updCls = cl.loadClass("ha.chi.neo.Updater");
            Class<?> itemCls = cl.loadClass("ha.chi.neo.Updater$Item");
            Class<?> flowCls = cl.loadClass("ha.chi.neo.UpdaterAppFlow");
            Class<?> taskCls = cl.loadClass("ha.chi.neo.AppInstallTask");
            Class<?> execCls = cl.loadClass("ha.chi.neo.AppInstallTask$Executor");
            Class<?> devkitStagingCls = cl.loadClass("ha.chi.neo.UpdaterDevkitStaging");
            Class<?> envCls = cl.loadClass("ha.chi.neo.Env");
            Class<?> ctxCls = cl.loadClass("ha.chi.neo.TestAppInstallContext");
            Class<?> updCodexCls = cl.loadClass("ha.chi.neo.UpdaterCodexHelper");

            Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            Object unsafe = unsafeField.get(null);
            Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);

            Method installAppBodyM = flowCls.getDeclaredMethod("installAppBody", updCls, execCls);
            installAppBodyM.setAccessible(true);
            Method maybeSilentM = flowCls.getDeclaredMethod("maybeSilentInstallApp", updCls, execCls);
            maybeSilentM.setAccessible(true);
            Method setFlavorM = flowCls.getDeclaredMethod("setFlavorLocked", updCls, String.class, execCls);
            setFlavorM.setAccessible(true);
            Method releaseAppM = flowCls.getDeclaredMethod("releaseApp", updCls, execCls);
            releaseAppM.setAccessible(true);
            Method isStagedFromPrefsM = updCls.getDeclaredMethod("isStagedFromPrefsLocked");
            isStagedFromPrefsM.setAccessible(true);
            Method setStagedFromPrefsM = updCls.getDeclaredMethod("setStagedFromPrefsLocked", boolean.class);
            setStagedFromPrefsM.setAccessible(true);
            Method markDevkitUpToDateM = devkitStagingCls.getDeclaredMethod("markDevkitUpToDateIfIdleLocked", updCls);
            markDevkitUpToDateM.setAccessible(true);

            // ── 场景 1：自动静默安装 vs 手动安装并发竞态（只能认领一次、锁外验签不持锁）──
            {
                File apk28 = updatesDir.resolve("hachineo-0.3.9-28.apk").toFile();
                byte[] apkBytes = "PK\u0003\u0004fake-apk-payload-race".getBytes(StandardCharsets.UTF_8);
                Files.write(apk28.toPath(), apkBytes);
                String sha = sha256Hex(apkBytes);

                Object u = newUpdater(alloc, unsafe, updCls, itemCls, envCls, ctxCls, homeDir, usrDir, filesDir, apk28, sha, "0.3.9");
                CountDownLatch inVerify = new CountDownLatch(1);
                CountDownLatch releaseVerify = new CountDownLatch(1);
                AtomicInteger verifyCount = new AtomicInteger();
                AtomicInteger pipeCount = new AtomicInteger();
                AtomicInteger sysCount = new AtomicInteger();
                AtomicBoolean heldLockInVerify = new AtomicBoolean(false);
                AtomicBoolean heldLockInSha = new AtomicBoolean(false);

                Object exec = makeExecutor(cl, execCls, (method, mArgs) -> {
                    switch (method) {
                        case "verifySigner":
                            if (Thread.holdsLock(u)) heldLockInVerify.set(true);
                            verifyCount.incrementAndGet();
                            inVerify.countDown();
                            releaseVerify.await(5, TimeUnit.SECONDS);
                            return null;
                        case "computeSha256":
                            if (Thread.holdsLock(u)) heldLockInSha.set(true);
                            return sha;
                        case "canSilentInstall": return true;
                        case "isAppForeground": return false;
                        case "pipeInstall":
                            pipeCount.incrementAndGet();
                            return "Success";
                        case "systemInstall":
                            sysCount.incrementAndGet();
                            return null;
                        default: return null;
                    }
                });

                Thread autoThread = new Thread(() -> {
                    try { maybeSilentM.invoke(null, u, exec); } catch (Exception e) { throw new RuntimeException(e); }
                }, "test-auto-install");
                autoThread.start();
                check("自动/手动竞态：自动安装已进入锁外验签阶段", inVerify.await(3, TimeUnit.SECONDS));

                // 在自动安装正处锁外验签时，手动安装并发撞入
                Thread manualThread = new Thread(() -> {
                    try { installAppBodyM.invoke(null, u, exec); } catch (Exception e) { throw new RuntimeException(e); }
                }, "test-manual-install");
                manualThread.start();
                manualThread.join(3000);
                check("自动/手动竞态：手动安装线程未被长锁阻塞，立即退让返回", !manualThread.isAlive());
                releaseVerify.countDown();
                autoThread.join(3000);

                check("自动/手动竞态：验签与哈希均未持有 Updater 锁", !heldLockInVerify.get() && !heldLockInSha.get());
                check("自动/手动竞态：仅执行 1 次验签与 1 次安装，无双重安装",
                    verifyCount.get() == 1 && pipeCount.get() == 1 && sysCount.get() == 0);
                check("自动/手动竞态：完成后任务认领槽清空且状态为 uptodate",
                    "".equals(getField(u, "appInstallTaskId")) && "uptodate".equals(getField(getField(u, "app"), "state")));
            }

            // ── 场景 2：方案切换（setFlavor）与在途锁外验签并发 ──
            {
                File apk28 = updatesDir.resolve("hachineo-0.3.9-28.apk").toFile();
                byte[] apkBytes = "PK\u0003\u0004fake-apk-flavor-28".getBytes(StandardCharsets.UTF_8);
                Files.write(apk28.toPath(), apkBytes);
                String sha = sha256Hex(apkBytes);

                Object u = newUpdater(alloc, unsafe, updCls, itemCls, envCls, ctxCls, homeDir, usrDir, filesDir, apk28, sha, "0.3.9");
                CountDownLatch inVerify = new CountDownLatch(1);
                CountDownLatch releaseVerify = new CountDownLatch(1);
                AtomicInteger pipeCount = new AtomicInteger();
                AtomicInteger sysCount = new AtomicInteger();
                AtomicInteger recheckCount = new AtomicInteger();

                Object exec = makeExecutor(cl, execCls, (method, mArgs) -> {
                    switch (method) {
                        case "verifySigner":
                            inVerify.countDown();
                            releaseVerify.await(5, TimeUnit.SECONDS);
                            return null;
                        case "computeSha256": return sha;
                        case "canSilentInstall": return true;
                        case "isAppForeground": return false;
                        case "pipeInstall":
                            pipeCount.incrementAndGet();
                            return "Success";
                        case "systemInstall":
                            sysCount.incrementAndGet();
                            return null;
                        case "triggerCheckAsync":
                            recheckCount.incrementAndGet();
                            return null;
                        default: return null;
                    }
                });

                Thread installThread = new Thread(() -> {
                    try { installAppBodyM.invoke(null, u, exec); } catch (Exception e) { throw new RuntimeException(e); }
                }, "test-flavor-race");
                installThread.start();
                check("方案切换竞态：28 包安装任务已进入锁外验签", inVerify.await(3, TimeUnit.SECONDS));

                // 在锁外验签期间切换方案到 36（不能卡在长锁里）
                String switchErr;
                synchronized (u) {
                    switchErr = (String) setFlavorM.invoke(null, u, "36", exec);
                }
                check("方案切换竞态：setFlavor(36) 在验签期间立即获取短锁并返回成功", switchErr == null);
                check("方案切换竞态：验签期间未强删在读旧文件", apk28.isFile());

                releaseVerify.countDown();
                installThread.join(3000);

                check("方案切换竞态：提交前代次校验拦截旧 28 包，绝不执行 pipeInstall 或 systemInstall",
                    pipeCount.get() == 0 && sysCount.get() == 0);
                check("方案切换竞态：作废旧认领后清理旧 28 包、复位状态为 unknown 并触发补查新方案",
                    "".equals(getField(u, "appInstallTaskId"))
                        && "unknown".equals(getField(getField(u, "app"), "state"))
                        && !apk28.exists()
                        && recheckCount.get() == 1);
            }

            // ── 场景 3：锁外校验期间 devkit 进入 moving -> 提交前改为推迟等待，保留自动/手动语义并在 devkit 结束后放行 ──
            {
                File apk28 = updatesDir.resolve("hachineo-0.3.9-28.apk").toFile();
                byte[] apkBytes = "PK\u0003\u0004fake-apk-devkit-defer".getBytes(StandardCharsets.UTF_8);
                Files.write(apk28.toPath(), apkBytes);
                String sha = sha256Hex(apkBytes);

                Object u = newUpdater(alloc, unsafe, updCls, itemCls, envCls, ctxCls, homeDir, usrDir, filesDir, apk28, sha, "0.3.9");
                CountDownLatch inVerify = new CountDownLatch(1);
                CountDownLatch releaseVerify = new CountDownLatch(1);
                AtomicInteger pipeCount = new AtomicInteger();

                Object exec = makeExecutor(cl, execCls, (method, mArgs) -> {
                    switch (method) {
                        case "verifySigner":
                            inVerify.countDown();
                            releaseVerify.await(5, TimeUnit.SECONDS);
                            return null;
                        case "computeSha256": return sha;
                        case "canSilentInstall": return true;
                        case "isAppForeground": return false;
                        case "pipeInstall":
                            pipeCount.incrementAndGet();
                            return "Success";
                        default: return null;
                    }
                });

                Thread autoThread = new Thread(() -> {
                    try { maybeSilentM.invoke(null, u, exec); } catch (Exception e) { throw new RuntimeException(e); }
                }, "test-auto-defer");
                autoThread.start();
                check("工具包并发推迟：自动安装进入锁外验签", inVerify.await(3, TimeUnit.SECONDS));

                // 验签期间 devkit 开始安装
                synchronized (u) {
                    setField(getField(u, "devkit"), "state", "installing");
                }
                releaseVerify.countDown();
                autoThread.join(3000);

                check("工具包并发推迟：提交前发现 devkitMoving 放弃安装、挂起 appWaiting 且保持 appWaitingUser=false",
                    pipeCount.get() == 0
                        && (Boolean) getField(u, "appWaiting")
                        && !(Boolean) getField(u, "appWaitingUser")
                        && "".equals(getField(u, "appInstallTaskId"))
                        && "ready".equals(getField(getField(u, "app"), "state")));

                // devkit 完成后释放等待的 APK，完成静默安装
                synchronized (u) {
                    setField(getField(u, "devkit"), "state", "uptodate");
                }
                releaseAppM.invoke(null, u, exec);
                check("工具包完成后放行：自动安装顺利重新认领并完成",
                    pipeCount.get() == 1
                        && !(Boolean) getField(u, "appWaiting")
                        && "uptodate".equals(getField(getField(u, "app"), "state")));
            }

            // ── 场景 4：开源双变体均放行认领（无 BetaGate 阻断）──
            {
                Method blockedM = updCodexCls.getDeclaredMethod("isAppSelfUpdateBlocked", String.class);
                blockedM.setAccessible(true);
                check("开源版 HachiNeo 与 Codnexture 均不阻断应用自更新",
                    !(Boolean) blockedM.invoke(null, "agy") && !(Boolean) blockedM.invoke(null, "codex"));
                File apk28 = updatesDir.resolve("hachineo-0.3.9-28.apk").toFile();
                byte[] apkBytes = "PK\u0003\u0004open-claim".getBytes(StandardCharsets.UTF_8);
                Files.write(apk28.toPath(), apkBytes);
                Object u = newUpdater(alloc, unsafe, updCls, itemCls, envCls, ctxCls, homeDir, usrDir, filesDir, apk28, sha256Hex(apkBytes), "0.3.9");
                Method claimM = taskCls.getDeclaredMethod("claimLocked", updCls, boolean.class);
                claimM.setAccessible(true);
                Object cr;
                synchronized (u) { cr = claimM.invoke(null, u, true); }
                check("开源版 claimLocked 正常认领",
                    "CLAIMED".equals(String.valueOf(getField(cr, "status"))));
            }

            // ── 场景 5：*Locked 锁断言与 stagedFromPrefs 收口校验 ──
            {
                Object u = newUpdater(alloc, unsafe, updCls, itemCls, envCls, ctxCls, homeDir, usrDir, filesDir, null, null, "0.3.9");
                check("未持锁调用 isStagedFromPrefsLocked 抛 IllegalStateException",
                    throwsIllegalState(() -> isStagedFromPrefsM.invoke(u)));
                check("未持锁调用 setStagedFromPrefsLocked 抛 IllegalStateException",
                    throwsIllegalState(() -> setStagedFromPrefsM.invoke(u, true)));
                check("未持锁调用 setFlavorLocked 抛 IllegalStateException",
                    throwsIllegalState(() -> setFlavorM.invoke(null, u, "36", makeExecutor(cl, execCls, (m, a) -> null))));
                check("未持锁调用 markDevkitUpToDateIfIdleLocked 抛 IllegalStateException",
                    throwsIllegalState(() -> markDevkitUpToDateM.invoke(null, u)));
                synchronized (u) {
                    setStagedFromPrefsM.invoke(u, true);
                    boolean v1 = (Boolean) isStagedFromPrefsM.invoke(u);
                    setStagedFromPrefsM.invoke(u, false);
                    boolean v2 = (Boolean) isStagedFromPrefsM.invoke(u);
                    check("持锁读写 stagedFromPrefs 访问器正常生效", v1 && !v2);
                }
            }
        }
    }

    @FunctionalInterface
    private interface ExecDispatch {
        Object call(String method, Object[] args) throws Exception;
    }

    private static Object makeExecutor(ClassLoader cl, Class<?> execCls, ExecDispatch fn) {
        return Proxy.newProxyInstance(cl, new Class<?>[] { execCls }, (proxy, method, args) -> {
            String name = method.getName();
            if ("toString".equals(name)) return "TestExecutor";
            Object res = fn.call(name, args);
            if (res == null && method.getReturnType() == boolean.class) return false;
            return res;
        });
    }

    private static Object newUpdater(
        Method alloc, Object unsafe, Class<?> updCls, Class<?> itemCls, Class<?> envCls, Class<?> ctxCls,
        Path homeDir, Path usrDir, Path filesDir, File apkFile, String sha, String latest
    ) throws Exception {
        Object env = alloc.invoke(unsafe, envCls);
        setField(env, "home", homeDir.toFile());
        setField(env, "usr", usrDir.toFile());
        setField(env, "files", filesDir.toFile());

        Object ctx = alloc.invoke(unsafe, ctxCls);
        setField(ctx, "prefsMap", new java.util.concurrent.ConcurrentHashMap<String, Object>());
        Class<?> appInfoCls = Class.forName("android.content.pm.ApplicationInfo");
        Object appInfo = alloc.invoke(unsafe, appInfoCls);
        appInfoCls.getField("targetSdkVersion").setInt(appInfo, 28);
        setField(ctx, "appInfo", appInfo);
        Constructor<?> itemCtor = itemCls.getDeclaredConstructor(String.class, String.class);
        itemCtor.setAccessible(true);
        Object appItem = itemCtor.newInstance("app", "HachiNeo");
        Object devkitItem = itemCtor.newInstance("devkit", "devkit");
        Object claudeItem = itemCtor.newInstance("claude", "CLI");

        setField(appItem, "current", "0.3.8");
        setField(appItem, "latest", latest);
        setField(appItem, "file", apkFile);
        setField(appItem, "sha", sha);
        setField(appItem, "url", "https://example.invalid/app.apk");
        setField(appItem, "state", apkFile != null ? "ready" : "unknown");
        setField(devkitItem, "state", "uptodate");

        Object u = alloc.invoke(unsafe, updCls);
        setField(u, "ctx", ctx);
        setField(u, "env", env);
        setField(u, "app", appItem);
        setField(u, "devkit", devkitItem);
        setField(u, "claude", claudeItem);
        setField(u, "loopOn", true);
        setField(u, "appInstallTaskId", "");
        setField(u, "devkitVerifyTaskId", "");
        return u;
    }

    @FunctionalInterface
    private interface ThrowingRunnable { void run() throws Exception; }

    private static boolean throwsIllegalState(ThrowingRunnable r) {
        try {
            r.run();
            return false;
        } catch (InvocationTargetException e) {
            return e.getCause() instanceof IllegalStateException;
        } catch (IllegalStateException e) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void setField(Object target, String name, Object val) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static String sha256Hex(byte[] b) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte x : d) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }
}
