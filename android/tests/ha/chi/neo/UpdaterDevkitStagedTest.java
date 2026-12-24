package ha.chi.neo;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * 开发工具包预下载暂存（devkitStaged）、降级判据与启动期原生确认弹窗回归测试：
 *   1. 升级 APK 抬高 devkitPin 后，旧版预下的 devkitStaged（如 11.21.1 < 11.21.2）必须判为过期丢弃，避免启动卡死死循环；
 *   2. 线上发布更新的 best（如 11.21.2）必须能替换掉本地尚未安装的较旧 ready 暂存包（11.21.1），同版本或更新的暂存则保留；
 *   3. 实际安装与修复判据：同版本修复（repairing=true）及高于真实已装版本的本地安装（10.28 -> 11.21.1）绝不误判为降级；
 *   4. MainActivity 在 booted=false（冷启动 / 替换工具包进度页）期间收到 ACTION_PRIV_OK / ACTION_CONSENT / ACTION_A11Y_OK 必须立即处理防死锁。
 */
public class UpdaterDevkitStagedTest {
    static int fail = 0;

    static void eq(String what, Object got, Object want) {
        boolean ok = got == null ? want == null : got.equals(want);
        if (!ok) fail++;
        System.out.println((ok ? "✓ " : "✗ ") + what + "（得到 " + got + "，期望 " + want + "）");
    }

    public static void main(String[] args) {
        eq("基线：已装 10.28 + 钉子 11.21.2 取 11.21.2",
            Updater.devkitFloorOf("devkit-2026.10.28", "devkit-2026.11.21.2"), "devkit-2026.11.21.2");
        eq("基线：已装 12.01 + 钉子 11.21.2 取 12.01",
            Updater.devkitFloorOf("devkit-2026.12.01", "devkit-2026.11.21.2"), "devkit-2026.12.01");
        eq("基线：已装未知 + 钉子 11.21.2 取 11.21.2",
            Updater.devkitFloorOf("", "devkit-2026.11.21.2"), "devkit-2026.11.21.2");

        String floor = Updater.devkitFloorOf("devkit-2026.10.28", "devkit-2026.11.21.2");
        eq("暂存 11.21.1 比新 APK 基线 11.21.2 旧：判过期丢弃",
            Updater.stagedDevkitOutdated("devkit-2026.11.21.1", floor), true);
        eq("暂存 11.21.2 等于新 APK 基线 11.21.2：不过期，保留待装",
            Updater.stagedDevkitOutdated("devkit-2026.11.21.2", floor), false);
        eq("暂存 12.01 高于基线 11.21.2：不过期，保留待装",
            Updater.stagedDevkitOutdated("devkit-2026.12.01", floor), false);
        eq("暂存标签损坏或为空：判过期丢弃",
            Updater.stagedDevkitOutdated("", floor), true);

        eq("暂存 11.21.1 遇到线上 11.21.2：不挡住，允许覆盖为新版计划",
            Updater.stagedKeepsOver("devkit-2026.11.21.1", "devkit-2026.11.21.2"), false);
        eq("暂存 11.21.2 遇到线上 11.21.2：已是最新暂存，继续保留",
            Updater.stagedKeepsOver("devkit-2026.11.21.2", "devkit-2026.11.21.2"), true);
        eq("暂存 12.01 遇到线上 11.21.2：暂存更新，继续保留",
            Updater.stagedKeepsOver("devkit-2026.12.01", "devkit-2026.11.21.2"), true);

        eq("修复：已装 10.28 < 钉子 11.21.2 时重装同版 10.28 不算降级",
            Updater.downgradeFloorForInstall("devkit-2026.10.28", "devkit-2026.10.28", "devkit-2026.11.21.2", true), null);
        eq("本地升级：已装 10.28 时手动装 11.21.1（虽低于钉子 11.21.2）是升级不算降级",
            Updater.downgradeFloorForInstall("devkit-2026.11.21.1", "devkit-2026.10.28", "devkit-2026.11.21.2", false), null);
        eq("真实降级：已装 10.28 时装 09.15 必须返回真实已装版本 10.28 弹确认",
            Updater.downgradeFloorForInstall("devkit-2026.09.15", "devkit-2026.10.28", "devkit-2026.11.21.2", false), "devkit-2026.10.28");
        eq("未知已装版本时装比钉子旧的 10.28：以钉子 11.21.2 兜底确认",
            Updater.downgradeFloorForInstall("devkit-2026.10.28", "", "devkit-2026.11.21.2", false), "devkit-2026.11.21.2");
        eq("未知已装版本时修复钉子同版 11.21.2：不算降级",
            Updater.downgradeFloorForInstall("devkit-2026.11.21.2", "", "devkit-2026.11.21.2", true), null);
        eq("未识别出自制包 tag（空串）：交由自制包风险确认处理，不走降级分支",
            Updater.downgradeFloorForInstall("", "devkit-2026.10.28", "devkit-2026.11.21.2", false), null);

        eq("booted=false 期间 ACTION_PRIV_OK 立即处理",
            MainActivity.immediateWhileBooting(MainActivity.ACTION_PRIV_OK), true);
        eq("booted=false 期间 ACTION_CONSENT 立即处理",
            MainActivity.immediateWhileBooting(MainActivity.ACTION_CONSENT), true);
        eq("booted=false 期间 ACTION_A11Y_OK 立即处理",
            MainActivity.immediateWhileBooting(MainActivity.ACTION_A11Y_OK), true);
        eq("booted=false 期间 ACTION_APPLY_DEVKIT 仍排队等启动完成",
            MainActivity.immediateWhileBooting(MainActivity.ACTION_APPLY_DEVKIT), false);
        eq("booted=false 期间 ACTION_UPDATE 仍排队等启动完成",
            MainActivity.immediateWhileBooting(MainActivity.ACTION_UPDATE), false);
        eq("booted=false 期间 null action 不即时处理",
            MainActivity.immediateWhileBooting(null), false);

        // 审计 12-04 P1-10：卸载 agy 后（claudeOff）latest 为空，点「安装」不带版本号也不能回「先检查更新」死锁
        eq("卸载后无 latest、渠道 stable：回落装 stable",
            Updater.claudeApplyVer("", "", true, "stable", ""), "stable");
        eq("卸载后无 latest、渠道 latest：回落装 latest",
            Updater.claudeApplyVer(null, "", true, "latest", ""), "latest");
        eq("卸载后无 latest、固定 1.2.3：装固定的那版",
            Updater.claudeApplyVer("", "", true, "pinned", "1.2.3"), "1.2.3");
        eq("卸载后渠道设置异常：兜底 stable",
            Updater.claudeApplyVer("", "", true, "pinned", ""), "stable");
        eq("未卸载且没查过：仍要先检查（返回空）",
            Updater.claudeApplyVer("", "", false, "stable", ""), "");
        eq("不带版本号但已查到 latest：装查到的那版",
            Updater.claudeApplyVer(" ", "2.0.1", true, "stable", ""), "2.0.1");
        eq("显式版本号优先",
            Updater.claudeApplyVer(" latest ", "2.0.1", false, "stable", ""), "latest");

        // beta05 Item 1：同一版修复后仍校验异常的防无限重下守卫
        long t0 = 1_700_000_000_000L;
        eq("修复防循环：同 sha 且 24h 内修后复检失败应拦截重复修复",
            Updater.shouldBlockRepeatRepair("shaA", "devkit-2026.12.14", "shaA", "devkit-2026.12.14", t0, t0 + 5_000L, t0 + 60_000L), true);
        eq("修复防循环：不同 sha 不拦截（允许新版修复/升级）",
            Updater.shouldBlockRepeatRepair("shaB", "devkit-2026.12.15", "shaA", "devkit-2026.12.14", t0, t0 + 5_000L, t0 + 60_000L), false);
        eq("修复防循环：尚无修后复检失败记录（verifyFailAt=0）不拦截",
            Updater.shouldBlockRepeatRepair("shaA", "devkit-2026.12.14", "shaA", "devkit-2026.12.14", t0, 0L, t0 + 60_000L), false);
        eq("修复防循环：早于本次修复时间的旧复检失败不拦截",
            Updater.shouldBlockRepeatRepair("shaA", "devkit-2026.12.14", "shaA", "devkit-2026.12.14", t0, t0 - 1_000L, t0 + 60_000L), false);
        eq("修复防循环：超过 24h 守卫窗口后放行",
            Updater.shouldBlockRepeatRepair("shaA", "devkit-2026.12.14", "shaA", "devkit-2026.12.14", t0, t0 + 5_000L, t0 + Updater.REPAIR_LOOP_GUARD_MS + 1L), false);
        eq("修复防循环：无 sha 时按 tag 兜底识别同版本",
            Updater.isSameDevkitRepairLoop("", "devkit-2026.12.14", "", "devkit-2026.12.14", t0, t0 + 10_000L), true);
        eq("修复防循环：无 sha 且不同 tag 不误拦",
            Updater.isSameDevkitRepairLoop("", "devkit-2026.12.15", "", "devkit-2026.12.14", t0, t0 + 10_000L), false);

        try {
            testDevkitPlanProjectionAndImmutability();
        } catch (Exception e) {
            fail++;
            System.out.println("✗ DevkitPlan 不可变投影回归测试异常：" + e);
            e.printStackTrace(System.out);
        }

        try {
            testUpdaterPlanCommitAndConcurrencyTransactions();
        } catch (Exception e) {
            fail++;
            System.out.println("✗ Updater 计划提交与并发复核回归测试异常：" + e);
            e.printStackTrace(System.out);
        }

        try {
            testClaudeRemovedClearsStaleLatest();
        } catch (Exception e) {
            fail++;
            System.out.println("✗ claudeRemoved 回归测试异常：" + e);
            e.printStackTrace(System.out);
        }

        try {
            testUpdaterApplyClaudeChannelFallback();
        } catch (Exception e) {
            fail++;
            System.out.println("✗ Updater.apply claude/agy 渠道回落测试异常：" + e);
            e.printStackTrace(System.out);
        }

        try {
            testSharedVersionOrderVectors();
        } catch (Exception e) {
            fail++;
            System.out.println("✗ 共享版本排序向量对拍异常：" + e);
            e.printStackTrace(System.out);
        }

        if (fail > 0) {
            System.err.println("UpdaterDevkitStagedTest FAILED: " + fail);
            System.exit(1);
        }
        System.out.println("UpdaterDevkitStagedTest: all passed");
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

    /**
     * 在独立子优先类加载器里跑真实的 Updater.claudeRemoved()（仅替换 android.util.Log 与 org.json.JSONObject 桩）：
     * 卸载 agy 后 claudeRemoved() 必须清掉残留的 claude.latest 与 latestCh 并置 state="missing"，
     * 确保后续不带版本号调用 claudeApplyVer("", u.claude.latest, true, "stable", "") 回落到 "stable" 而非旧版本。
     */
    private static void testClaudeRemovedClearsStaleLatest() throws Exception {
        Path tmp = Files.createTempDirectory("upd-claude-removed-");
        try {
            Path stubSrc = tmp.resolve("src");
            Path stubOut = tmp.resolve("stubs");
            Path homeDir = Files.createDirectories(tmp.resolve("home"));
            Path usrDir = Files.createDirectories(tmp.resolve("usr"));
            Path filesDir = Files.createDirectories(tmp.resolve("files"));

            Path logJava = stubSrc.resolve("android/util/Log.java");
            Path jsonJava = stubSrc.resolve("org/json/JSONObject.java");
            Files.createDirectories(logJava.getParent());
            Files.createDirectories(jsonJava.getParent());
            Files.createDirectories(stubOut);
            Files.write(logJava, (
                "package android.util;\n"
                + "public final class Log {\n"
                + "  public static int i(String t, String m) { return 0; }\n"
                + "  public static int w(String t, String m) { return 0; }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));
            Files.write(jsonJava, (
                "package org.json;\n"
                + "public class JSONObject {\n"
                + "  public JSONObject() {}\n"
                + "  public JSONObject(String s) {}\n"
                + "  public String optString(String k, String d) { return d; }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));

            JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
            if (jc == null) throw new IllegalStateException("JDK JavaCompiler unavailable");
            int rc = jc.run(null, null, null, "-d", stubOut.toString(), logJava.toString(), jsonJava.toString());
            if (rc != 0) throw new IllegalStateException("stub compile failed: " + rc);

            URL outUrl = UpdaterDevkitStagedTest.class.getProtectionDomain().getCodeSource().getLocation();
            URL[] urls = new URL[] { stubOut.toUri().toURL(), outUrl };
            try (URLClassLoader cl = new URLClassLoader(urls, UpdaterDevkitStagedTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null && ("android.util.Log".equals(name)
                            || "org.json.JSONObject".equals(name)
                            || name.startsWith("ha.chi.neo."))) {
                            try { c = findClass(name); } catch (ClassNotFoundException ignored) {}
                        }
                        if (c == null) return super.loadClass(name, resolve);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                }
            }) {
                Class<?> updCls = cl.loadClass("ha.chi.neo.Updater");
                Class<?> itemCls = cl.loadClass("ha.chi.neo.Updater$Item");
                Class<?> envCls = cl.loadClass("ha.chi.neo.Env");

                Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
                unsafeField.setAccessible(true);
                Object unsafe = unsafeField.get(null);
                Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);

                Object env = alloc.invoke(unsafe, envCls);
                setField(env, "home", homeDir.toFile());
                setField(env, "usr", usrDir.toFile());
                setField(env, "files", filesDir.toFile());

                Constructor<?> itemCtor = itemCls.getDeclaredConstructor(String.class, String.class);
                itemCtor.setAccessible(true);
                Object appItem = itemCtor.newInstance("app", "HachiNeo");
                Object devkitItem = itemCtor.newInstance("devkit", "devkit");
                Object claudeItem = itemCtor.newInstance("claude", "Antigravity CLI (agy)");
                setField(claudeItem, "current", "2.1.0");
                setField(claudeItem, "latest", "2.1.5");
                setField(claudeItem, "state", "available");

                Object u = alloc.invoke(unsafe, updCls);
                setField(u, "env", env);
                setField(u, "app", appItem);
                setField(u, "devkit", devkitItem);
                setField(u, "claude", claudeItem);
                setField(u, "latestCh", "stable");
                setField(u, "claudeHeld", true);
                setField(u, "claudeOlder", true);
                setField(u, "probedClaudeKey", "old-key");
                setField(u, "probedClaudeVer", "2.1.0");

                Method removed = updCls.getDeclaredMethod("claudeRemoved");
                removed.setAccessible(true);
                removed.invoke(u);

                String afterLatest = (String) getField(claudeItem, "latest");
                String afterCurrent = (String) getField(claudeItem, "current");
                String afterState = (String) getField(claudeItem, "state");
                String afterLatestCh = (String) getField(u, "latestCh");
                boolean afterHeld = (Boolean) getField(u, "claudeHeld");
                boolean afterOlder = (Boolean) getField(u, "claudeOlder");

                eq("claudeRemoved 清空残留 claude.latest", afterLatest, "");
                eq("claudeRemoved 刷新已装 claude.current 为空", afterCurrent, "");
                eq("claudeRemoved 清空 latestCh", afterLatestCh, "");
                eq("claudeRemoved 复位 claudeHeld", afterHeld, false);
                eq("claudeRemoved 复位 claudeOlder", afterOlder, false);
                eq("claudeRemoved 将 claude.state 置为 missing", afterState, "missing");

                Method applyVer = updCls.getDeclaredMethod(
                    "claudeApplyVer", String.class, String.class, boolean.class, String.class, String.class);
                applyVer.setAccessible(true);
                String nextVer = (String) applyVer.invoke(null, "", afterLatest, true, "stable", "");
                eq("claudeRemoved 后调 claudeApplyVer(\"\", u.claude.latest, true, \"stable\", \"\") 回落为 stable",
                    nextVer, "stable");
                String pinnedVer = (String) applyVer.invoke(null, "", afterLatest, true, "pinned", "2.1.0");
                eq("claudeRemoved 后固定渠道回落到 pin 版本", pinnedVer, "2.1.0");
            }
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    /**
     * 在独立子优先类加载器里直接调用真实 Updater.apply("claude"/"agy", true, ver)（仅替换 Log / JSONObject / Installer 桩）：
     *   1. claudeOff=true + claude.latest="" 时按 channel("stable"/"latest"/"pinned"+pin) 回落，不报「先检查更新」，且把解析后的版本交给 installClaude；
     *   2. claudeOff=false + claude.latest="" 时返回 ok=false「先检查更新」；
     *   3. 非法版本号干净拒绝，不启动安装线程。
     */
    private static void testUpdaterApplyClaudeChannelFallback() throws Exception {
        Path tmp = Files.createTempDirectory("upd-apply-claude-");
        try {
            Path stubSrc = tmp.resolve("src");
            Path stubOut = tmp.resolve("stubs");
            Path homeDir = Files.createDirectories(tmp.resolve("home"));
            Path usrDir = Files.createDirectories(tmp.resolve("usr"));
            Path filesDir = Files.createDirectories(tmp.resolve("files"));
            Path appDir = Files.createDirectories(tmp.resolve("app"));
            Files.createDirectories(stubOut);

            Path logJava = stubSrc.resolve("android/util/Log.java");
            Path jsonJava = stubSrc.resolve("org/json/JSONObject.java");
            Path instJava = stubSrc.resolve("ha/chi/neo/Installer.java");
            Path ctxJava = stubSrc.resolve("ha/chi/neo/TestUpdaterContext.java");
            Files.createDirectories(logJava.getParent());
            Files.createDirectories(jsonJava.getParent());
            Files.createDirectories(instJava.getParent());

            Files.write(logJava, (
                "package android.util;\n"
                + "public final class Log {\n"
                + "  public static int i(String t, String m) { return 0; }\n"
                + "  public static int w(String t, String m) { return 0; }\n"
                + "  public static int e(String t, String m) { return 0; }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));
            Files.write(jsonJava, (
                "package org.json;\n"
                + "import java.util.HashMap;\n"
                + "import java.util.Map;\n"
                + "public class JSONObject {\n"
                + "  public static final Object NULL = new Object();\n"
                + "  private final Map<String, Object> m = new HashMap<>();\n"
                + "  public JSONObject() {}\n"
                + "  public JSONObject(String s) {}\n"
                + "  public JSONObject put(String k, boolean v) { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, Object v) { m.put(k, v); return this; }\n"
                + "  public boolean optBoolean(String k) { return optBoolean(k, false); }\n"
                + "  public boolean optBoolean(String k, boolean d) { Object v = m.get(k); return v instanceof Boolean b ? b : d; }\n"
                + "  public String optString(String k) { return optString(k, \"\"); }\n"
                + "  public String optString(String k, String d) { Object v = m.get(k); return v == null ? d : String.valueOf(v); }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));
            Files.write(instJava, (
                "package ha.chi.neo;\n"
                + "import java.util.concurrent.CountDownLatch;\n"
                + "import java.util.concurrent.atomic.AtomicInteger;\n"
                + "import java.util.concurrent.atomic.AtomicReference;\n"
                + "final class Installer {\n"
                + "  static final String DEVKIT_MIRROR = null;\n"
                + "  interface Progress { void step(String m); void bytes(long d, long t); }\n"
                + "  interface Source { java.io.InputStream open() throws java.io.IOException; }\n"
                + "  static final AtomicInteger RUN_COUNT = new AtomicInteger();\n"
                + "  static final AtomicReference<String> LAST_VER = new AtomicReference<>(\"\");\n"
                + "  static volatile CountDownLatch LATCH = null;\n"
                + "  String lastHost;\n"
                + "  Installer(Env env, Progress p) {}\n"
                + "  int run(String... cmd) {\n"
                + "    RUN_COUNT.incrementAndGet();\n"
                + "    LAST_VER.set(cmd != null && cmd.length > 0 ? cmd[cmd.length - 1] : \"\");\n"
                + "    CountDownLatch l = LATCH;\n"
                + "    if (l != null) l.countDown();\n"
                + "    return 1;\n"
                + "  }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));
            Files.write(ctxJava, (
                "package ha.chi.neo;\n"
                + "import android.content.ContextWrapper;\n"
                + "import android.content.SharedPreferences;\n"
                + "import java.util.HashMap;\n"
                + "import java.util.Map;\n"
                + "import java.util.Set;\n"
                + "public final class TestUpdaterContext extends ContextWrapper {\n"
                + "  public final Map<String, String> prefsMap = new HashMap<>();\n"
                + "  public TestUpdaterContext() { super(null); }\n"
                + "  @Override public SharedPreferences getSharedPreferences(String name, int mode) {\n"
                + "    return new SharedPreferences() {\n"
                + "      @Override public Map<String, ?> getAll() { return new HashMap<>(prefsMap); }\n"
                + "      @Override public String getString(String k, String d) { return prefsMap.getOrDefault(k, d); }\n"
                + "      @Override public Set<String> getStringSet(String k, Set<String> d) { return d; }\n"
                + "      @Override public int getInt(String k, int d) { return d; }\n"
                + "      @Override public long getLong(String k, long d) { return d; }\n"
                + "      @Override public float getFloat(String k, float d) { return d; }\n"
                + "      @Override public boolean getBoolean(String k, boolean d) { return d; }\n"
                + "      @Override public boolean contains(String k) { return prefsMap.containsKey(k); }\n"
                + "      @Override public Editor edit() { return null; }\n"
                + "      @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}\n"
                + "      @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}\n"
                + "    };\n"
                + "  }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));

            JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
            if (jc == null) throw new IllegalStateException("JDK JavaCompiler unavailable");
            int rc = jc.run(null, null, null, "-cp", System.getProperty("java.class.path"), "-d", stubOut.toString(),
                logJava.toString(), jsonJava.toString(), instJava.toString(), ctxJava.toString());
            if (rc != 0) throw new IllegalStateException("apply stub compile failed: " + rc);

            URL outUrl = UpdaterDevkitStagedTest.class.getProtectionDomain().getCodeSource().getLocation();
            URL[] urls = new URL[] { stubOut.toUri().toURL(), outUrl };
            try (URLClassLoader cl = new URLClassLoader(urls, UpdaterDevkitStagedTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null && ("android.util.Log".equals(name)
                            || "org.json.JSONObject".equals(name)
                            || name.startsWith("ha.chi.neo."))) {
                            try { c = findClass(name); } catch (ClassNotFoundException ignored) {}
                        }
                        if (c == null) return super.loadClass(name, resolve);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                }
            }) {
                Class<?> updCls = cl.loadClass("ha.chi.neo.Updater");
                Class<?> itemCls = cl.loadClass("ha.chi.neo.Updater$Item");
                Class<?> envCls = cl.loadClass("ha.chi.neo.Env");
                Class<?> instCls = cl.loadClass("ha.chi.neo.Installer");
                Class<?> ctxCls = cl.loadClass("ha.chi.neo.TestUpdaterContext");

                Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
                unsafeField.setAccessible(true);
                Object unsafe = unsafeField.get(null);
                Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);

                Object env = alloc.invoke(unsafe, envCls);
                setField(env, "home", homeDir.toFile());
                setField(env, "usr", usrDir.toFile());
                setField(env, "files", filesDir.toFile());
                setField(env, "app", appDir.toFile());

                Object fakeCtx = alloc.invoke(unsafe, ctxCls);
                @SuppressWarnings("unchecked")
                java.util.Map<String, String> prefsMap = new java.util.HashMap<>();
                setField(fakeCtx, "prefsMap", prefsMap);

                Constructor<?> itemCtor = itemCls.getDeclaredConstructor(String.class, String.class);
                itemCtor.setAccessible(true);
                Object appItem = itemCtor.newInstance("app", "HachiNeo");
                Object devkitItem = itemCtor.newInstance("devkit", "devkit");
                Object claudeItem = itemCtor.newInstance("claude", "Antigravity CLI (agy)");

                Object u = alloc.invoke(unsafe, updCls);
                setField(u, "ctx", fakeCtx);
                setField(u, "env", env);
                setField(u, "app", appItem);
                setField(u, "devkit", devkitItem);
                setField(u, "claude", claudeItem);

                Method applyM = updCls.getDeclaredMethod("apply", String.class, boolean.class, String.class);
                applyM.setAccessible(true);
                Method optBool = cl.loadClass("org.json.JSONObject").getMethod("optBoolean", String.class);
                Method optStr = cl.loadClass("org.json.JSONObject").getMethod("optString", String.class);
                Field latchField = instCls.getDeclaredField("LATCH");
                Field lastVerField = instCls.getDeclaredField("LAST_VER");
                Field runCountField = instCls.getDeclaredField("RUN_COUNT");
                latchField.setAccessible(true);
                lastVerField.setAccessible(true);
                runCountField.setAccessible(true);
                java.util.concurrent.atomic.AtomicInteger runCount = (java.util.concurrent.atomic.AtomicInteger) runCountField.get(null);
                @SuppressWarnings("unchecked")
                java.util.concurrent.atomic.AtomicReference<String> lastVer = (java.util.concurrent.atomic.AtomicReference<String>) lastVerField.get(null);

                File offFlag = new File(filesDir.toFile(), ".agy-uninstalled");

                // 1. claudeOff=true + latest="" + channel=stable -> apply("claude", true, "") resolves "stable"
                Files.writeString(offFlag.toPath(), "1");
                prefsMap.clear();
                prefsMap.put("channel", "stable");
                setField(claudeItem, "current", "");
                setField(claudeItem, "latest", "");
                setField(claudeItem, "state", "missing");
                java.util.concurrent.CountDownLatch l1 = new java.util.concurrent.CountDownLatch(1);
                latchField.set(null, l1);
                Object r1 = applyM.invoke(u, "claude", true, "");
                eq("apply(claude, claudeOff=true, stable) ok=true", optBool.invoke(r1, "ok"), true);
                eq("apply(claude, claudeOff=true, stable) 解析为 stable 且不报先检查更新",
                    optStr.invoke(r1, "message"), "开始安装 Antigravity CLI stable");
                eq("apply(claude, claudeOff=true, stable) 异步触发 installClaude(stable)",
                    l1.await(5, java.util.concurrent.TimeUnit.SECONDS) && "stable".equals(lastVer.get()), true);
                waitClaudeIdle(claudeItem);

                // 2. claudeOff=true + latest="" + channel=latest -> apply("agy", true, "") resolves "latest"
                prefsMap.clear();
                prefsMap.put("channel", "latest");
                setField(claudeItem, "state", "missing");
                java.util.concurrent.CountDownLatch l2 = new java.util.concurrent.CountDownLatch(1);
                latchField.set(null, l2);
                Object r2 = applyM.invoke(u, "agy", true, "");
                eq("apply(agy, claudeOff=true, latest) ok=true", optBool.invoke(r2, "ok"), true);
                eq("apply(agy, claudeOff=true, latest) 解析为 latest",
                    optStr.invoke(r2, "message"), "开始安装 Antigravity CLI latest");
                eq("apply(agy, claudeOff=true, latest) 异步触发 installClaude(latest)",
                    l2.await(5, java.util.concurrent.TimeUnit.SECONDS) && "latest".equals(lastVer.get()), true);
                waitClaudeIdle(claudeItem);

                // 3. claudeOff=true + latest="" + channel=pinned + pin=2.1.0 -> resolves "2.1.0"
                prefsMap.clear();
                prefsMap.put("channel", "pinned");
                prefsMap.put("pin", "2.1.0");
                setField(claudeItem, "state", "missing");
                java.util.concurrent.CountDownLatch l3 = new java.util.concurrent.CountDownLatch(1);
                latchField.set(null, l3);
                Object r3 = applyM.invoke(u, "agy", true, "");
                eq("apply(agy, claudeOff=true, pinned 2.1.0) ok=true", optBool.invoke(r3, "ok"), true);
                eq("apply(agy, claudeOff=true, pinned 2.1.0) 解析为 2.1.0",
                    optStr.invoke(r3, "message"), "开始安装 Antigravity CLI 2.1.0");
                eq("apply(agy, claudeOff=true, pinned 2.1.0) 异步触发 installClaude(2.1.0)",
                    l3.await(5, java.util.concurrent.TimeUnit.SECONDS) && "2.1.0".equals(lastVer.get()), true);
                waitClaudeIdle(claudeItem);

                // 4. claudeOff=false + latest="" -> returns ok=false "先检查更新" without launching install
                Files.deleteIfExists(offFlag.toPath());
                int runsBeforeNoOff = runCount.get();
                setField(claudeItem, "state", "unknown");
                setField(claudeItem, "latest", "");
                Object r4a = applyM.invoke(u, "claude", true, "");
                Object r4b = applyM.invoke(u, "agy", true, "");
                eq("apply(claude, claudeOff=false, latest='') ok=false", optBool.invoke(r4a, "ok"), false);
                eq("apply(claude, claudeOff=false, latest='') 返回先检查更新", optStr.invoke(r4a, "message"), "先检查更新");
                eq("apply(agy, claudeOff=false, latest='') ok=false", optBool.invoke(r4b, "ok"), false);
                eq("apply(agy, claudeOff=false, latest='') 返回先检查更新", optStr.invoke(r4b, "message"), "先检查更新");
                eq("claudeOff=false 未触发 installClaude", runCount.get(), runsBeforeNoOff);

                // 5. Invalid version strings rejected cleanly without launching install
                int runsBeforeBad = runCount.get();
                for (String badVer : new String[] { "bad-ver", "1.2", "../1.0.0", "1.0.0;id" }) {
                    Object rb = applyM.invoke(u, "claude", true, badVer);
                    boolean ok = (Boolean) optBool.invoke(rb, "ok");
                    String msg = (String) optStr.invoke(rb, "message");
                    eq("apply 拒绝非法版本号 [" + badVer + "]", !ok && msg.contains("版本号不对"), true);
                }
                eq("非法版本号不触发 installClaude", runCount.get(), runsBeforeBad);
            }
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    /**
     * R-94：验证不可变 DevkitPlan 投影与防篡改契约（纯 JVM，无 android.jar/org.json 运行时依赖）：
     *   1. 整包（带 tar 与缺 tar）、模块化投影、模块回退整包字段与固定预期完全一致；
     *   2. 输入 byte[] / List 后续修改及返回值修改均不得影响快照内容，moduleIds 不可变；
     *   3. 缺组件与整包升级模块筛选（selectModuleIds）、归属/兼容判定与空间估算一致。
     */
    private static void testDevkitPlanProjectionAndImmutability() {
        File filesDir = new File("/tmp/hachineo-plan-test");
        String tag = "devkit-2026.12.15";
        String base = DevkitPlan.releaseBaseUrl("chenshi723/hachineo", tag);
        eq("releaseBaseUrl 拼接", base, "https://github.com/chenshi723/hachineo/releases/download/devkit-2026.12.15/");
        eq("tagOf 解析带斜杠 base", DevkitPlan.tagOf(base), tag);
        eq("tagOf 解析无斜杠 base", DevkitPlan.tagOf(base.substring(0, base.length() - 1)), tag);
        eq("tagOf 异常路径返回空串", DevkitPlan.tagOf("https://example.com/no-tag"), "");
        eq("devkitMirror 空镜像返回 null", DevkitPlan.devkitMirror(base, "devkit.tar.gz", null), null);
        eq("devkitMirror 非空镜像拼接", DevkitPlan.devkitMirror(base, "devkit.tar.gz", "https://m.example/"),
            "https://m.example/devkit-2026.12.15/devkit.tar.gz");

        // 1. 整包（含 tar 元信息）
        DevkitPlan.ArchiveSpec withTar = new DevkitPlan.ArchiveSpec(
            tag, base, "devkit-arm64.tar.gz", "aaa111", 100L << 20,
            true, "bbb222", 350L << 20, "https://m.example/devkit-2026.12.15/devkit-arm64.tar.gz");
        DevkitPlan fullPlan = DevkitPlan.project(withTar, filesDir, null);
        eq("整包 tag", fullPlan.tag, tag);
        eq("整包 base", fullPlan.base, base);
        eq("整包 sha", fullPlan.sha, "aaa111");
        eq("整包 tarSha", fullPlan.tarSha, "bbb222");
        eq("整包 size", fullPlan.size, 100L << 20);
        eq("整包 need 取 tarBytes", fullPlan.need, 350L << 20);
        eq("整包 url", fullPlan.url, base + "devkit-arm64.tar.gz");
        eq("整包 alt", fullPlan.alt, "https://m.example/devkit-2026.12.15/devkit-arm64.tar.gz");
        eq("整包 file", fullPlan.file, new File(filesDir, "devkit-arm64.tar.gz"));
        eq("整包 isModular=false", fullPlan.isModular(), false);
        eq("整包 modulesBytes=null", fullPlan.modulesBytes(), null);
        eq("整包 modSha=null", fullPlan.modSha(), null);
        eq("整包 moduleIds=null", fullPlan.moduleIds(), null);
        eq("整包 formattedSizeMb", fullPlan.formattedSizeMb(), "100 MB");
        eq("整包 requiredSpaceBytes", fullPlan.requiredSpaceBytes(), (100L << 20) + (350L << 20) + (300L << 20));

        // 2. 整包（缺 tar 元信息 -> need 按 gz * 4，tarSha 为 null）
        DevkitPlan.ArchiveSpec noTar = new DevkitPlan.ArchiveSpec(
            "", base, "devkit-arm64.tar.gz", "aaa111", 80L << 20,
            false, "should-ignore", 999L, null);
        DevkitPlan noTarPlan = DevkitPlan.forArchive(noTar, filesDir);
        eq("缺 tar 时从 base 推导 tag", noTarPlan.tag, tag);
        eq("缺 tar 时 tarSha 置 null", noTarPlan.tarSha, null);
        eq("缺 tar 时 need=gz*4", noTarPlan.need, 320L << 20);
        eq("缺 tar 时 alt=null", noTarPlan.alt, null);

        // 3. 模块化投影 + 防御性复制/不可变性校验
        byte[] rawJson = "{\"release\":\"devkit-2026.12.15\",\"modules\":[]}".getBytes(StandardCharsets.UTF_8);
        byte[] expectedCopy = java.util.Arrays.copyOf(rawJson, rawJson.length);
        java.util.List<String> inputIds = new java.util.ArrayList<>(java.util.Arrays.asList("cli", "build"));
        DevkitPlan.ModulesSnapshot snap = DevkitPlan.modulesSnapshot(
            rawJson, "modsha999", inputIds, 42L << 20, 140L << 20, filesDir, tag);
        // 后续修改入参数组与列表不得污染快照
        rawJson[0] = 'X';
        inputIds.add("tampered");
        DevkitPlan modPlan = DevkitPlan.project(withTar, filesDir, snap);
        eq("模块计划保留整包 sha 身份", modPlan.sha, "aaa111");
        eq("模块计划保留整包 tarSha", modPlan.tarSha, "bbb222");
        eq("模块计划保留整包 url（apply 判空依赖）", modPlan.url, base + "devkit-arm64.tar.gz");
        eq("模块计划保留整包 alt", modPlan.alt, "https://m.example/devkit-2026.12.15/devkit-arm64.tar.gz");
        eq("模块计划 size 切为模块总下载量", modPlan.size, 42L << 20);
        eq("模块计划 need 切为模块总解压量", modPlan.need, 140L << 20);
        eq("模块计划 file 切为 modules-<tag>.json", modPlan.file, new File(filesDir, "modules-devkit-2026.12.15.json"));
        eq("模块计划 isModular=true", modPlan.isModular(), true);
        eq("模块计划 modSha", modPlan.modSha(), "modsha999");
        eq("模块计划 bytes 不受入参篡改影响", java.util.Arrays.equals(modPlan.modulesBytes(), expectedCopy), true);
        eq("模块计划 moduleIds 不受入参篡改影响", modPlan.moduleIds(), java.util.Arrays.asList("cli", "build"));
        byte[] leaked = modPlan.modulesBytes();
        leaked[0] = 'Z';
        eq("模块计划返回副本被改后不影响快照", java.util.Arrays.equals(modPlan.modulesBytes(), expectedCopy), true);
        boolean idsImmutable = false;
        try {
            modPlan.moduleIds().add("mut");
        } catch (UnsupportedOperationException expected) {
            idsImmutable = true;
        }
        eq("模块计划 moduleIds 禁止修改", idsImmutable, true);

        // 4. 启动期 staged 恢复投影（整包与模块）
        File stagedModFile = new File(filesDir, "modules-" + tag + ".json");
        DevkitPlan restoredMod = DevkitPlan.fromStaged(
            base, "aaa111", "bbb222", expectedCopy.length, null, stagedModFile, expectedCopy, "modsha999",
            java.util.Arrays.asList("cli"));
        eq("staged 模块恢复 tag", restoredMod.tag, tag);
        eq("staged 模块恢复 isModular=true", restoredMod.isModular(), true);
        eq("staged 模块恢复 url", restoredMod.url, base + "modules-" + tag + ".json");
        eq("staged 模块恢复 moduleIds", restoredMod.moduleIds(), java.util.Arrays.asList("cli"));

        File stagedFullFile = new File(filesDir, "devkit-arm64.tar.gz");
        DevkitPlan restoredFull = DevkitPlan.fromStaged(
            base, "aaa111", "bbb222", 12345L, null, stagedFullFile, null, null, null);
        eq("staged 整包恢复 isModular=false", restoredFull.isModular(), false);
        eq("staged 整包恢复 size", restoredFull.size, 12345L);

        // 5. 缺组件与整包升级模块选择（selectModuleIds）
        java.util.List<DevkitPlan.ModuleCandidate> catalog = java.util.Arrays.asList(
            new DevkitPlan.ModuleCandidate("base", "base", true),
            new DevkitPlan.ModuleCandidate("lib-clang", "shared", true),
            new DevkitPlan.ModuleCandidate("cli", "module", true),
            new DevkitPlan.ModuleCandidate("build", "module", true),
            new DevkitPlan.ModuleCandidate("go", "module", false)
        );
        eq("整包老用户升级：仅选 kind=module 且 full=true（排除 base/shared/full=false）",
            DevkitPlan.selectModuleIds(catalog, java.util.Collections.emptySet(), false),
            java.util.Arrays.asList("cli", "build"));
        java.util.Set<String> installed = new java.util.HashSet<>(java.util.Arrays.asList("cli", "go"));
        eq("模块化用户（缺 build 组件）：仅保留已装 cli 与 go，不补装未装模块",
            DevkitPlan.selectModuleIds(catalog, installed, true),
            java.util.Arrays.asList("cli", "go"));
        eq("模块化用户全部组件缺失：返回空列表不崩溃",
            DevkitPlan.selectModuleIds(catalog, java.util.Collections.emptySet(), true),
            java.util.Collections.emptyList());

        // 6. 兼容与 modules.json 归属判定
        eq("兼容：包名与 compat 一致", DevkitPlan.isCompatible("ha.chi.neo", 1, "ha.chi.neo", 1), true);
        eq("不兼容：包名不符", DevkitPlan.isCompatible("ha.chi.neo", 1, "ha.chi.other", 1), false);
        eq("不兼容：compat 版本不符", DevkitPlan.isCompatible("ha.chi.neo", 1, "ha.chi.neo", 2), false);
        eq("modules.json 带 release 且匹配 tag", DevkitPlan.isModulesReleaseAllowed(true, tag, tag, "s1", null), true);
        eq("modules.json 带 release 但张冠李戴拒绝", DevkitPlan.isModulesReleaseAllowed(true, "devkit-2026.01.01", tag, "s1", "s1"), false);
        eq("modules.json 无 release 但匹配钉子 sha", DevkitPlan.isModulesReleaseAllowed(false, "", tag, "pinsha", "pinsha"), true);
        eq("modules.json 无 release 且不匹配钉子 sha 拒绝", DevkitPlan.isModulesReleaseAllowed(false, "", tag, "other", "pinsha"), false);
    }

    /**
     * R-94：在独立子优先类加载器里实测 Updater 唯一提交点与并发/过期事务保护：
     *   1. commitPlanLocked：模块 → 整包切换清空全部旧模块字段，且拷贝与入参隔离；
     *   2. commitCheckPlanLocked：verifying 设 recheckDevkit=true、downloading/installing/devkitLaunching 拒写、
     *      ready 新暂存拒绝旧结果、ready 旧暂存被新版替换时保留复用分块并删除过期分块；
     *   3. markDevkitUpToDateIfIdleLocked：不覆盖 damaged 状态；
     *   4. commitRepairPlanLocked：匹配代次/状态才提交，旧代次或非修复态拒写；
     *   5. repair() 实测：并发点击返回「进行中」不 bump 代次、不兼容/坏签名核验失败不发布未核计划并复位 repairing 与释放 appWaiting。
     */
    private static void testUpdaterPlanCommitAndConcurrencyTransactions() throws Exception {
        Path tmp = Files.createTempDirectory("upd-plan-tx-");
        try {
            Path stubSrc = tmp.resolve("src");
            Path stubOut = tmp.resolve("stubs");
            Path homeDir = Files.createDirectories(tmp.resolve("home"));
            Path usrDir = Files.createDirectories(tmp.resolve("usr"));
            Path filesDir = Files.createDirectories(tmp.resolve("files"));
            Path appDir = Files.createDirectories(tmp.resolve("app"));
            Files.createDirectories(stubOut);

            Path logJava = stubSrc.resolve("android/util/Log.java");
            Path jsonObjJava = stubSrc.resolve("org/json/JSONObject.java");
            Path jsonArrJava = stubSrc.resolve("org/json/JSONArray.java");
            Path jsonExJava = stubSrc.resolve("org/json/JSONException.java");
            Path instJava = stubSrc.resolve("ha/chi/neo/Installer.java");
            Path ctxJava = stubSrc.resolve("ha/chi/neo/TestPlanContext.java");
            Files.createDirectories(logJava.getParent());
            Files.createDirectories(jsonObjJava.getParent());
            Files.createDirectories(instJava.getParent());

            Files.write(logJava, (
                "package android.util;\n"
                + "public final class Log {\n"
                + "  public static int i(String t, String m) { return 0; }\n"
                + "  public static int w(String t, String m) { return 0; }\n"
                + "  public static int e(String t, String m) { return 0; }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));
            Files.write(jsonExJava, (
                "package org.json;\n"
                + "public class JSONException extends Exception {\n"
                + "  public JSONException(String m) { super(m); }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));
            Files.write(jsonArrJava, (
                "package org.json;\n"
                + "import java.util.*;\n"
                + "public class JSONArray {\n"
                + "  private final List<Object> xs = new ArrayList<>();\n"
                + "  public JSONArray() {}\n"
                + "  public JSONArray(Collection<?> c) { if (c != null) xs.addAll(c); }\n"
                + "  public JSONArray put(Object v) { xs.add(v); return this; }\n"
                + "  public int length() { return xs.size(); }\n"
                + "  public String getString(int i) throws JSONException { return String.valueOf(xs.get(i)); }\n"
                + "  public JSONObject optJSONObject(int i) { Object v = i >= 0 && i < xs.size() ? xs.get(i) : null; return v instanceof JSONObject ? (JSONObject) v : null; }\n"
                + "  public JSONObject getJSONObject(int i) throws JSONException { JSONObject o = optJSONObject(i); if (o == null) throw new JSONException(\"idx \" + i); return o; }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));
            Files.write(jsonObjJava, (
                "package org.json;\n"
                + "import java.util.*;\n"
                + "public class JSONObject {\n"
                + "  public static final Object NULL = new Object();\n"
                + "  private final Map<String, Object> m = new LinkedHashMap<>();\n"
                + "  public JSONObject() {}\n"
                + "  public JSONObject(String s) throws JSONException {\n"
                + "    String t = s == null ? \"\" : s.trim();\n"
                + "    if (!t.startsWith(\"{\") || !t.endsWith(\"}\")) throw new JSONException(\"bad json\");\n"
                + "    Object parsed = parseValue(t, new int[]{0});\n"
                + "    if (parsed instanceof JSONObject o) m.putAll(o.m);\n"
                + "  }\n"
                + "  private static void skipWs(String s, int[] p) { while (p[0] < s.length() && Character.isWhitespace(s.charAt(p[0]))) p[0]++; }\n"
                + "  private static String parseStr(String s, int[] p) throws JSONException {\n"
                + "    p[0]++; StringBuilder sb = new StringBuilder();\n"
                + "    while (p[0] < s.length()) {\n"
                + "      char c = s.charAt(p[0]++);\n"
                + "      if (c == '\"') return sb.toString();\n"
                + "      if (c == '\\\\' && p[0] < s.length()) sb.append(s.charAt(p[0]++));\n"
                + "      else sb.append(c);\n"
                + "    }\n"
                + "    throw new JSONException(\"unterminated string\");\n"
                + "  }\n"
                + "  private static Object parseValue(String s, int[] p) throws JSONException {\n"
                + "    skipWs(s, p); char c = s.charAt(p[0]);\n"
                + "    if (c == '{') {\n"
                + "      p[0]++; JSONObject o = new JSONObject(); skipWs(s, p);\n"
                + "      if (s.charAt(p[0]) == '}') { p[0]++; return o; }\n"
                + "      while (true) {\n"
                + "        skipWs(s, p); String k = parseStr(s, p); skipWs(s, p); p[0]++;\n"
                + "        o.m.put(k, parseValue(s, p)); skipWs(s, p);\n"
                + "        char sep = s.charAt(p[0]++); if (sep == '}') return o;\n"
                + "      }\n"
                + "    }\n"
                + "    if (c == '[') {\n"
                + "      p[0]++; JSONArray a = new JSONArray(); skipWs(s, p);\n"
                + "      if (s.charAt(p[0]) == ']') { p[0]++; return a; }\n"
                + "      while (true) {\n"
                + "        a.put(parseValue(s, p)); skipWs(s, p);\n"
                + "        char sep = s.charAt(p[0]++); if (sep == ']') return a;\n"
                + "      }\n"
                + "    }\n"
                + "    if (c == '\"') return parseStr(s, p);\n"
                + "    int st = p[0];\n"
                + "    while (p[0] < s.length() && \",}]\".indexOf(s.charAt(p[0])) < 0 && !Character.isWhitespace(s.charAt(p[0]))) p[0]++;\n"
                + "    String tok = s.substring(st, p[0]);\n"
                + "    if (\"true\".equals(tok)) return Boolean.TRUE;\n"
                + "    if (\"false\".equals(tok)) return Boolean.FALSE;\n"
                + "    if (\"null\".equals(tok)) return null;\n"
                + "    return Long.parseLong(tok);\n"
                + "  }\n"
                + "  public JSONObject put(String k, boolean v) { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, int v) { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, long v) { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, Object v) { m.put(k, v); return this; }\n"
                + "  public boolean has(String k) { return m.containsKey(k); }\n"
                + "  public boolean optBoolean(String k) { return optBoolean(k, false); }\n"
                + "  public boolean optBoolean(String k, boolean d) { Object v = m.get(k); return v instanceof Boolean b ? b : d; }\n"
                + "  public int optInt(String k, int d) { Object v = m.get(k); return v instanceof Number n ? n.intValue() : d; }\n"
                + "  public long optLong(String k) { return optLong(k, 0L); }\n"
                + "  public long optLong(String k, long d) { Object v = m.get(k); return v instanceof Number n ? n.longValue() : d; }\n"
                + "  public long getLong(String k) throws JSONException { Object v = m.get(k); if (v instanceof Number n) return n.longValue(); throw new JSONException(k); }\n"
                + "  public String getString(String k) throws JSONException { Object v = m.get(k); if (v == null) throw new JSONException(k); return String.valueOf(v); }\n"
                + "  public String optString(String k) { return optString(k, \"\"); }\n"
                + "  public String optString(String k, String d) { Object v = m.get(k); return v == null ? d : String.valueOf(v); }\n"
                + "  public JSONObject getJSONObject(String k) throws JSONException { Object v = m.get(k); if (v instanceof JSONObject o) return o; throw new JSONException(k); }\n"
                + "  public JSONObject optJSONObject(String k) { Object v = m.get(k); return v instanceof JSONObject o ? o : null; }\n"
                + "  public JSONArray optJSONArray(String k) { Object v = m.get(k); return v instanceof JSONArray a ? a : null; }\n"
                + "  @Override public String toString() { return \"{}\"; }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));
            Files.write(instJava, (
                "package ha.chi.neo;\n"
                + "import java.io.*;\n"
                + "import java.nio.charset.StandardCharsets;\n"
                + "import java.util.HashMap;\n"
                + "import java.util.Map;\n"
                + "import org.json.JSONObject;\n"
                + "final class Installer {\n"
                + "  static final String DEVKIT_MIRROR = null;\n"
                + "  static final Map<String, byte[]> HTTP_MAP = new HashMap<>();\n"
                + "  static volatile JSONObject CUR_MODULES = null;\n"
                + "  interface Progress { void step(String m); void bytes(long d, long t); }\n"
                + "  interface Source { InputStream open() throws IOException; }\n"
                + "  String lastHost;\n"
                + "  Installer(Env env, Progress p) {}\n"
                + "  JSONObject readModules() { return CUR_MODULES; }\n"
                + "  static byte[] httpGetSmall(String url, int timeoutMs) throws IOException {\n"
                + "    byte[] b = HTTP_MAP.get(url);\n"
                + "    if (b == null) throw new IOException(\"404 \" + url);\n"
                + "    return b;\n"
                + "  }\n"
                + "  static String hex(byte[] d) { StringBuilder sb = new StringBuilder(); for (byte b : d) sb.append(String.format(\"%02x\", b)); return sb.toString(); }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));
            Files.write(ctxJava, (
                "package ha.chi.neo;\n"
                + "import android.content.ContextWrapper;\n"
                + "import android.content.SharedPreferences;\n"
                + "import java.util.*;\n"
                + "public final class TestPlanContext extends ContextWrapper {\n"
                + "  public final Map<String, String> prefsMap = new HashMap<>();\n"
                + "  public final Map<String, Long> longPrefs = new HashMap<>();\n"
                + "  public String pkgName = \"ha.chi.neo\";\n"
                + "  public TestPlanContext() { super(null); }\n"
                + "  @Override public String getPackageName() { return pkgName; }\n"
                + "  @Override public Object getSystemService(String name) { return null; }\n"
                + "  @Override public SharedPreferences getSharedPreferences(String name, int mode) {\n"
                + "    return new SharedPreferences() {\n"
                + "      @Override public Map<String, ?> getAll() { return new HashMap<>(prefsMap); }\n"
                + "      @Override public String getString(String k, String d) { return prefsMap.getOrDefault(k, d); }\n"
                + "      @Override public Set<String> getStringSet(String k, Set<String> d) { return d; }\n"
                + "      @Override public int getInt(String k, int d) { return d; }\n"
                + "      @Override public long getLong(String k, long d) { return longPrefs.getOrDefault(k, d); }\n"
                + "      @Override public float getFloat(String k, float d) { return d; }\n"
                + "      @Override public boolean getBoolean(String k, boolean d) { return d; }\n"
                + "      @Override public boolean contains(String k) { return prefsMap.containsKey(k) || longPrefs.containsKey(k); }\n"
                + "      @Override public Editor edit() {\n"
                + "        return new Editor() {\n"
                + "          @Override public Editor putString(String k, String v) { prefsMap.put(k, v); return this; }\n"
                + "          @Override public Editor putStringSet(String k, Set<String> v) { return this; }\n"
                + "          @Override public Editor putInt(String k, int v) { return this; }\n"
                + "          @Override public Editor putLong(String k, long v) { longPrefs.put(k, v); return this; }\n"
                + "          @Override public Editor putFloat(String k, float v) { return this; }\n"
                + "          @Override public Editor putBoolean(String k, boolean v) { return this; }\n"
                + "          @Override public Editor remove(String k) { prefsMap.remove(k); longPrefs.remove(k); return this; }\n"
                + "          @Override public Editor clear() { prefsMap.clear(); longPrefs.clear(); return this; }\n"
                + "          @Override public boolean commit() { return true; }\n"
                + "          @Override public void apply() {}\n"
                + "        };\n"
                + "      }\n"
                + "      @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}\n"
                + "      @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}\n"
                + "    };\n"
                + "  }\n"
                + "}\n"
            ).getBytes(StandardCharsets.UTF_8));

            JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
            if (jc == null) throw new IllegalStateException("JDK JavaCompiler unavailable");
            int rc = jc.run(null, null, null, "-cp", System.getProperty("java.class.path"), "-d", stubOut.toString(),
                logJava.toString(), jsonExJava.toString(), jsonArrJava.toString(), jsonObjJava.toString(),
                instJava.toString(), ctxJava.toString());
            if (rc != 0) throw new IllegalStateException("plan tx stub compile failed: " + rc);

            URL outUrl = UpdaterDevkitStagedTest.class.getProtectionDomain().getCodeSource().getLocation();
            URL[] urls = new URL[] { stubOut.toUri().toURL(), outUrl };
            try (URLClassLoader cl = new URLClassLoader(urls, UpdaterDevkitStagedTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null && ("android.util.Log".equals(name)
                            || name.startsWith("org.json.")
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
                Class<?> planCls = cl.loadClass("ha.chi.neo.DevkitPlan");
                Class<?> specCls = cl.loadClass("ha.chi.neo.DevkitPlan$ArchiveSpec");
                Class<?> modCls = cl.loadClass("ha.chi.neo.DevkitPlan$ModulesSnapshot");
                Class<?> itemCls = cl.loadClass("ha.chi.neo.Updater$Item");
                Class<?> envCls = cl.loadClass("ha.chi.neo.Env");
                Class<?> instCls = cl.loadClass("ha.chi.neo.Installer");
                Class<?> ctxCls = cl.loadClass("ha.chi.neo.TestPlanContext");
                Class<?> jsonCls = cl.loadClass("org.json.JSONObject");

                Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
                unsafeField.setAccessible(true);
                Object unsafe = unsafeField.get(null);
                Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);

                Object env = alloc.invoke(unsafe, envCls);
                setField(env, "home", homeDir.toFile());
                setField(env, "usr", usrDir.toFile());
                setField(env, "files", filesDir.toFile());
                setField(env, "app", appDir.toFile());

                Object fakeCtx = alloc.invoke(unsafe, ctxCls);
                setField(fakeCtx, "prefsMap", new java.util.HashMap<String, String>());
                setField(fakeCtx, "longPrefs", new java.util.HashMap<String, Long>());
                setField(fakeCtx, "pkgName", "ha.chi.neo");

                Constructor<?> itemCtor = itemCls.getDeclaredConstructor(String.class, String.class);
                itemCtor.setAccessible(true);
                Object appItem = itemCtor.newInstance("app", "hachineo");
                Object devkitItem = itemCtor.newInstance("devkit", "开发工具包");
                Object claudeItem = itemCtor.newInstance("claude", "Antigravity CLI (agy)");

                Object u = alloc.invoke(unsafe, updCls);
                setField(u, "ctx", fakeCtx);
                setField(u, "env", env);
                setField(u, "app", appItem);
                setField(u, "devkit", devkitItem);
                setField(u, "claude", claudeItem);

                Constructor<?> specCtor = specCls.getDeclaredConstructor(
                    String.class, String.class, String.class, String.class, long.class,
                    boolean.class, String.class, long.class, String.class);
                specCtor.setAccessible(true);
                Method modSnapM = planCls.getDeclaredMethod("modulesSnapshot",
                    byte[].class, String.class, java.util.Collection.class, long.class, long.class, File.class, String.class);
                modSnapM.setAccessible(true);
                Method projectM = planCls.getDeclaredMethod("project", specCls, File.class, modCls);
                projectM.setAccessible(true);
                Method commitPlanM = updCls.getDeclaredMethod("commitPlanLocked", planCls, String.class, String.class);
                commitPlanM.setAccessible(true);
                Method commitCheckM = updCls.getDeclaredMethod("commitCheckPlanLocked", planCls, String.class);
                commitCheckM.setAccessible(true);
                Method commitRepairM = updCls.getDeclaredMethod("commitRepairPlanLocked", long.class, planCls);
                commitRepairM.setAccessible(true);
                Method markUpToDateM = updCls.getDeclaredMethod("markDevkitUpToDateIfIdleLocked");
                markUpToDateM.setAccessible(true);
                Method repairM = updCls.getDeclaredMethod("repair");
                repairM.setAccessible(true);
                Method applyM = updCls.getDeclaredMethod("apply", String.class, boolean.class, String.class);
                applyM.setAccessible(true);
                Method optBool = jsonCls.getMethod("optBoolean", String.class);
                Method optStr = jsonCls.getMethod("optString", String.class);

                String base1 = "https://github.com/chenshi723/hachineo/releases/download/devkit-2026.11.21.1/";
                String base2 = "https://github.com/chenshi723/hachineo/releases/download/devkit-2026.11.21.2/";
                Object spec1 = specCtor.newInstance("devkit-2026.11.21.1", base1, "devkit.tar.gz", "sha1", 100L << 20, true, "tsha1", 300L << 20, null);
                Object spec2 = specCtor.newInstance("devkit-2026.11.21.2", base2, "devkit.tar.gz", "sha2", 120L << 20, true, "tsha2", 360L << 20, null);
                byte[] mjOld = ("{\"modules\":[{\"gz\":{\"file\":\"keep.tar.gz\",\"sha256\":\"k1\"}},"
                    + "{\"gz\":{\"file\":\"old.tar.gz\",\"sha256\":\"o1\"}}]}").getBytes(StandardCharsets.UTF_8);
                byte[] mjNew = ("{\"modules\":[{\"gz\":{\"file\":\"keep.tar.gz\",\"sha256\":\"k1\"}},"
                    + "{\"gz\":{\"file\":\"new.tar.gz\",\"sha256\":\"n2\"}}]}").getBytes(StandardCharsets.UTF_8);
                Object mod1 = modSnapM.invoke(null, mjOld, "msha1", java.util.Arrays.asList("cli", "build"), 50L << 20, 150L << 20, filesDir.toFile(), "devkit-2026.11.21.1");
                Object mod2 = modSnapM.invoke(null, mjNew, "msha2", java.util.Arrays.asList("cli"), 30L << 20, 90L << 20, filesDir.toFile(), "devkit-2026.11.21.2");
                Object modPlan1 = projectM.invoke(null, spec1, filesDir.toFile(), mod1);
                Object modPlan2 = projectM.invoke(null, spec2, filesDir.toFile(), mod2);
                Object fullPlan2 = projectM.invoke(null, spec2, filesDir.toFile(), null);

                // 1. 模块 -> 整包切换：commitPlanLocked 必须彻底清空旧模块字段
                commitPlanM.invoke(u, modPlan1, "available", "50 MB");
                eq("提交模块计划后 modSha 非空", getField(devkitItem, "modSha"), "msha1");
                eq("提交模块计划后 moduleIds 匹配", getField(devkitItem, "moduleIds"), java.util.Arrays.asList("cli", "build"));
                commitPlanM.invoke(u, fullPlan2, "available", "120 MB");
                eq("模块→整包切换清空 modules", getField(devkitItem, "modules"), null);
                eq("模块→整包切换清空 modSha", getField(devkitItem, "modSha"), null);
                eq("模块→整包切换清空 moduleIds", getField(devkitItem, "moduleIds"), null);
                eq("模块→整包切换写入整包 file", getField(devkitItem, "file"), new File(filesDir.toFile(), "devkit.tar.gz"));
                eq("模块→整包切换写入整包 size", getField(devkitItem, "size"), 120L << 20);

                // 2. commitCheckPlanLocked：verifying / downloading / installing / devkitLaunching 避让
                setField(u, "recheckDevkit", false);
                setField(devkitItem, "state", "verifying");
                eq("verifying 期间 check 提交被拦截", commitCheckM.invoke(u, modPlan2, "30 MB"), false);
                eq("verifying 期间置 recheckDevkit=true", getField(u, "recheckDevkit"), true);

                setField(devkitItem, "state", "downloading");
                eq("downloading 期间 check 提交被拦截", commitCheckM.invoke(u, modPlan2, "30 MB"), false);
                setField(devkitItem, "state", "installing");
                eq("installing 期间 check 提交被拦截", commitCheckM.invoke(u, modPlan2, "30 MB"), false);

                commitPlanM.invoke(u, modPlan1, "ready", "");
                setField(u, "devkitLaunching", true);
                eq("devkitLaunching=true 期间 check 提交不得清掉 ready 暂存", commitCheckM.invoke(u, modPlan2, "30 MB"), false);
                eq("devkitLaunching 拦截后原版本不变", getField(devkitItem, "latest"), "devkit-2026.11.21.1");
                setField(u, "devkitLaunching", false);

                // 3. ready 暂存包版本比对：新版暂存拒收过期旧结果；旧版暂存被新版覆盖时保留可复用分块、删过期分块
                commitPlanM.invoke(u, modPlan2, "ready", "");
                eq("已暂存 11.21.2 拒绝旧版 11.21.1 覆盖", commitCheckM.invoke(u, modPlan1, "50 MB"), false);
                eq("拒绝旧版后仍保留 11.21.2", getField(devkitItem, "latest"), "devkit-2026.11.21.2");

                File keepGz = new File(filesDir.toFile(), "keep.tar.gz");
                File oldGz = new File(filesDir.toFile(), "old.tar.gz");
                Files.writeString(keepGz.toPath(), "keep");
                Files.writeString(oldGz.toPath(), "old");
                commitPlanM.invoke(u, modPlan1, "ready", "");
                eq("已暂存 11.21.1 允许被新版 11.21.2 覆盖", commitCheckM.invoke(u, modPlan2, "30 MB"), true);
                eq("新版覆盖后切为 available", getField(devkitItem, "state"), "available");
                eq("新版覆盖后 latest 更新为 11.21.2", getField(devkitItem, "latest"), "devkit-2026.11.21.2");
                eq("新版覆盖保留同 file:sha256 可复用分块", keepGz.isFile(), true);
                eq("新版覆盖删除过期旧分块", oldGz.exists(), false);

                // 4. markDevkitUpToDateIfIdleLocked：相同版本受损（damaged）不被冲成 uptodate
                setField(devkitItem, "state", "damaged");
                markUpToDateM.invoke(u);
                eq("damaged 状态不被空/旧列表检查覆盖为 uptodate", getField(devkitItem, "state"), "damaged");
                setField(devkitItem, "state", "unknown");
                markUpToDateM.invoke(u);
                eq("unknown 空闲态可置为 uptodate", getField(devkitItem, "state"), "uptodate");

                // 5. commitRepairPlanLocked：代次与状态锁内复核
                setField(u, "devkitVerifyGen", 10L);
                setField(devkitItem, "state", "downloading");
                setField(u, "repairing", true);
                eq("repair 旧代次(9 != 10) 拒绝提交", commitRepairM.invoke(u, 9L, fullPlan2), false);
                setField(u, "repairing", false);
                eq("repairing=false 拒绝提交", commitRepairM.invoke(u, 10L, fullPlan2), false);
                setField(u, "repairing", true);
                eq("repair 匹配代次与状态成功提交", commitRepairM.invoke(u, 10L, fullPlan2), true);
                eq("repair 提交写入整包计划并清空模块", getField(devkitItem, "modules") == null && "devkit-2026.11.21.2".equals(getField(devkitItem, "latest")), true);

                // 6. repair() 并发点击防护：进行中直接返回「进行中」且不递增代次
                long genBeforeBusy = (Long) getField(u, "devkitVerifyGen");
                setField(devkitItem, "state", "downloading");
                Object rBusy = repairM.invoke(u);
                eq("repair 并发点击 ok=true", optBool.invoke(rBusy, "ok"), true);
                eq("repair 并发点击返回进行中", optStr.invoke(rBusy, "message"), "进行中");
                eq("repair 并发点击不递增 devkitVerifyGen", getField(u, "devkitVerifyGen"), genBeforeBusy);

                // 7. repair() 失败释放：不兼容 lock -> 不发布未核计划、复位 repairing、置 error、释放 appWaiting
                Files.writeString(new File(usrDir.toFile(), ".devkit-ok").toPath(),
                    "{\"base\":\"" + base2 + "\",\"sha256\":\"sha2\"}");
                Field httpMapF = instCls.getDeclaredField("HTTP_MAP");
                httpMapF.setAccessible(true);
                @SuppressWarnings("unchecked")
                java.util.Map<String, byte[]> httpMap = (java.util.Map<String, byte[]>) httpMapF.get(null);
                httpMap.clear();
                httpMap.put(base2 + "devkit.lock.json",
                    ("{\"release\":\"devkit-2026.11.21.2\",\"target\":\"ha.chi.other\",\"compat\":1,"
                    + "\"gz\":{\"file\":\"bad.tar.gz\",\"sha256\":\"badsha\",\"bytes\":1024}}").getBytes(StandardCharsets.UTF_8));
                setField(u, "repairing", false);
                setField(devkitItem, "state", "damaged");
                setField(devkitItem, "url", null);
                setField(u, "appWaiting", true);
                setField(appItem, "state", "uptodate");
                Object rIncompat = repairM.invoke(u);
                eq("repair 不兼容返回 ok=false", optBool.invoke(rIncompat, "ok"), false);
                eq("repair 不兼容不发布未核 url", getField(devkitItem, "url"), null);
                eq("repair 不兼容复位 repairing=false", getField(u, "repairing"), false);
                eq("repair 不兼容置 state=error", getField(devkitItem, "state"), "error");
                eq("repair 失败释放 appWaiting", getField(u, "appWaiting"), false);

                // 8. repair() 签名核验失败：不发布未核计划、清掉历史计划、复位 repairing、释放 appWaiting
                httpMap.put(base2 + "devkit.lock.json",
                    ("{\"release\":\"devkit-2026.11.21.2\",\"target\":\"ha.chi.neo\",\"compat\":1,"
                    + "\"gz\":{\"file\":\"unverified.tar.gz\",\"sha256\":\"unvsha\",\"bytes\":1024}}").getBytes(StandardCharsets.UTF_8));
                setField(devkitItem, "state", "damaged");
                setField(devkitItem, "url", "https://stale.example/old.tar.gz");
                setField(u, "appWaiting", true);
                Object rBadSig = repairM.invoke(u);
                eq("repair 签名未核实返回 ok=false", optBool.invoke(rBadSig, "ok"), false);
                eq("repair 签名未核实清掉旧/未核 url", getField(devkitItem, "url"), null);
                eq("repair 签名未核实复位 repairing=false", getField(u, "repairing"), false);
                eq("repair 签名未核实置 state=error", getField(devkitItem, "state"), "error");
                eq("repair 签名未核实释放 appWaiting", getField(u, "appWaiting"), false);

                // 9. S3-19 兼容 ID 守卫：未知 ID 拒绝
                Object rUnknown = applyM.invoke(u, "unknown-item", true, "");
                eq("apply 拒绝未知 item ID", optBool.invoke(rUnknown, "ok"), false);

                // 10. beta05 修复循环守卫：刚修过同版本且复检仍失败时，repair() 直接拦截且不发网络/不留 repairing=true
                @SuppressWarnings("unchecked")
                java.util.Map<String, String> pStr = (java.util.Map<String, String>) getField(fakeCtx, "prefsMap");
                java.util.Map<String, Long> pLong = new java.util.HashMap<>();
                setField(fakeCtx, "longPrefs", pLong);
                long nowMs = System.currentTimeMillis();
                pStr.put(Updater.PREF_REPAIR_SHA, "sha2");
                pStr.put(Updater.PREF_REPAIR_TAG, "devkit-2026.11.21.2");
                pLong.put(Updater.PREF_REPAIR_AT, nowMs - 60_000L);
                pLong.put(Updater.PREF_REPAIR_VERIFY_FAIL_AT, nowMs - 30_000L);
                httpMap.clear();
                setField(u, "repairing", false);
                setField(devkitItem, "state", "damaged");
                setField(u, "appWaiting", true);
                Object rLoop = repairM.invoke(u);
                eq("repair 同版本循环拦截返回 ok=false", optBool.invoke(rLoop, "ok"), false);
                eq("repair 同版本循环拦截标记 repairLoopBlocked=true", optBool.invoke(rLoop, "repairLoopBlocked"), true);
                eq("repair 同版本循环拦截提示包含版本号与防循环说明",
                    String.valueOf(optStr.invoke(rLoop, "message")).contains("devkit-2026.11.21.2")
                        && String.valueOf(optStr.invoke(rLoop, "message")).contains("不再重复下载同一版本"), true);
                eq("repair 同版本循环拦截复位 repairing=false", getField(u, "repairing"), false);
                eq("repair 同版本循环拦截置 state=error", getField(devkitItem, "state"), "error");
                eq("repair 同版本循环拦截释放 appWaiting", getField(u, "appWaiting"), false);
                eq("repair 同版本循环拦截置 devkitRepairLoopBlocked=true", getField(u, "devkitRepairLoopBlocked"), true);

                // 11. beta05 审计收口 [P0-1 / P1-4 / P2-1]：修复循环 error 状态经受后续同版本 checkDevkit 与 markDevkitUpToDateIfIdleLocked 不回翻 uptodate；
                //     真正新版本仍可切 available；clearDevkitRepairGuard 清内存与 prefs；通知 ID 独立为 22 且空安全
                String loopMsg = String.valueOf(getField(devkitItem, "message"));
                markUpToDateM.invoke(u);
                eq("修复循环 error 不被 markDevkitUpToDateIfIdleLocked 翻成 uptodate", getField(devkitItem, "state"), "error");
                Class<?> jsonArrCls = cl.loadClass("org.json.JSONArray");
                Method checkDevkitM = updCls.getDeclaredMethod("checkDevkit", jsonArrCls);
                checkDevkitM.setAccessible(true);
                Field repoF = updCls.getDeclaredField("REPO");
                repoF.setAccessible(true);
                String repoStr = String.valueOf(repoF.get(null));
                Method relBaseM = planCls.getDeclaredMethod("releaseBaseUrl", String.class, String.class);
                relBaseM.setAccessible(true);
                String rel2Base = String.valueOf(relBaseM.invoke(null, repoStr, "devkit-2026.11.21.2"));
                httpMap.put(rel2Base + "devkit.lock.json",
                    ("{\"release\":\"devkit-2026.11.21.2\",\"target\":\"ha.chi.neo\",\"compat\":1,"
                    + "\"gz\":{\"file\":\"devkit.tar.gz\",\"sha256\":\"sha2\",\"bytes\":1024}}").getBytes(StandardCharsets.UTF_8));
                Object sameRels = jsonArrCls.getDeclaredConstructor().newInstance();
                Object relObj = jsonCls.getDeclaredConstructor(String.class).newInstance("{\"tag_name\":\"devkit-2026.11.21.2\",\"draft\":false}");
                jsonArrCls.getMethod("put", Object.class).invoke(sameRels, relObj);
                checkDevkitM.invoke(u, sameRels);
                eq("同版本 checkDevkit 不把修复循环 error 翻回 uptodate", getField(devkitItem, "state"), "error");
                eq("同版本 checkDevkit 保留修复循环提示语", getField(devkitItem, "message"), loopMsg);

                // 真正新版本仍允许切为 available
                Object spec3 = specCtor.newInstance("devkit-2026.11.21.3", base2, "devkit.tar.gz", "sha3", 130L << 20, true, "tsha3", 380L << 20, null);
                Object fullPlan3 = projectM.invoke(null, spec3, filesDir.toFile(), null);
                eq("真正新版本允许从修复循环 error 切为 available", commitCheckM.invoke(u, fullPlan3, "130 MB"), true);
                eq("真正新版本切为 available", getField(devkitItem, "state"), "available");

                // clearDevkitRepairGuard 清空内存标记与 SharedPreferences 记录
                Method clearGuardM = updCls.getDeclaredMethod("clearDevkitRepairGuard");
                clearGuardM.setAccessible(true);
                clearGuardM.invoke(u);
                eq("clearDevkitRepairGuard 复位 devkitRepairLoopBlocked=false", getField(u, "devkitRepairLoopBlocked"), false);
                eq("clearDevkitRepairGuard 清理 prefs 中修复记录", pStr.containsKey(Updater.PREF_REPAIR_SHA) || pLong.containsKey(Updater.PREF_REPAIR_AT), false);

                // P1-4: 独立损坏通知 ID = 22（不撞 20）且 ctx/NotificationManager 为 null 不抛异常
                Class<?> guardCls = cl.loadClass("ha.chi.neo.UpdaterRepairGuard");
                Field notifIdF = guardCls.getDeclaredField("DEVKIT_DAMAGED_NOTIFY_ID");
                notifIdF.setAccessible(true);
                eq("UpdaterRepairGuard 损坏通知 ID 独立为 22", notifIdF.getInt(null), 22);
                Method notifyM = guardCls.getDeclaredMethod("notifyOrCancelDamaged",
                    android.content.Context.class, String.class, boolean.class, boolean.class, int.class, boolean.class, jsonCls);
                notifyM.setAccessible(true);
                notifyM.invoke(null, null, "upd", false, true, 0, false, null);
                notifyM.invoke(null, fakeCtx, "upd", false, true, 0, false, null);
                notifyM.invoke(null, fakeCtx, "upd", false, true, 2, false, jsonCls.getDeclaredConstructor().newInstance());
                notifyM.invoke(null, fakeCtx, "upd", false, true, 2, true, null);
                eq("UpdaterRepairGuard 通知/取消在 null ctx 与 null NotificationManager 下安全无异常", true, true);
            }

            // 12. beta05 审计收口 [P0-2]：NativeHostBridge.markGatewayRestarting 拦截重启前垂死旧网关，新凭据就绪后放行
            Field tfField = Env.class.getDeclaredField("tokenFile");
            tfField.setAccessible(true);
            File origTokenFile = (File) tfField.get(null);
            Field bcField = Env.class.getDeclaredField("bootCookie");
            bcField.setAccessible(true);
            String origBootCookie = (String) bcField.get(null);
            String origSpawnKey = Env.spawnKey;
            File tmpTok = Files.createTempFile("upd-p02-tok-", ".tmp").toFile();
            int[] readyHits = new int[1];
            Runnable readyListener = () -> readyHits[0]++;
            try {
                Files.writeString(tmpTok.toPath(), "p02-gw-token", StandardCharsets.UTF_8);
                tfField.set(null, tmpTok);
                Env.spawnKey = "p02-spawn-old";
                bcField.set(null, "p02-cookie-old");
                NativeHostBridge.addBridgeReadyListener(readyListener);
                NativeHostBridge.notifyGatewayReady();
                eq("P0-2 初始旧网关就绪触发监听", readyHits[0], 1);
                eq("P0-2 初始旧网关凭据已核验", NativeHostBridge.hasProvedGatewayCredentials(), true);

                NativeHostBridge.markGatewayRestarting();
                eq("P0-2 markGatewayRestarting 立即失效旧凭据", NativeHostBridge.hasProvedGatewayCredentials(), false);
                NativeHostBridge.notifyGatewayReady();
                eq("P0-2 垂死旧网关同 cookie/spawnKey 不触发 bridgeReady", readyHits[0], 1);
                eq("P0-2 垂死旧网关不置已核验", NativeHostBridge.hasProvedGatewayCredentials(), false);

                Env.spawnKey = "p02-spawn-new";
                bcField.set(null, "p02-cookie-new");
                NativeHostBridge.notifyGatewayReady();
                eq("P0-2 新网关新 cookie/spawnKey 正常触发 bridgeReady", readyHits[0], 2);
                eq("P0-2 新网关恢复已核验状态", NativeHostBridge.hasProvedGatewayCredentials(), true);
            } finally {
                NativeHostBridge.removeBridgeReadyListener(readyListener);
                bcField.set(null, origBootCookie);
                Env.spawnKey = origSpawnKey;
                tfField.set(null, origTokenFile);
                Env.resetBoot();
                tmpTok.delete();
            }
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void waitClaudeIdle(Object claudeItem) throws Exception {
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline) {
            if (!"installing".equals(getField(claudeItem, "state"))) return;
            Thread.sleep(10);
        }
    }

    /**
     * R-98：读取 scripts/version-order-vectors.json 与 JS version-order.mjs 共享同一批测试向量，
     * 对拍 Updater.cmpVer 在正式版、预发版、固定版本、多段数值、缺段与相等语义范围内完全一致。
     */
    private static void testSharedVersionOrderVectors() throws Exception {
        Path vecPath = resolveRepoFile("scripts/version-order-vectors.json");
        String rawJson = Files.readString(vecPath, StandardCharsets.UTF_8);
        java.util.Map<String, Object> root = ha.chi.neo.ui.model.MiniJson.asObj(ha.chi.neo.ui.model.MiniJson.parse(rawJson));
        java.util.List<Object> pairs = ha.chi.neo.ui.model.MiniJson.asArr(root.get("pairs"));
        eq("R-98 共享版本向量 pairs 数量充足", pairs.size() >= 25, true);
        for (Object item : pairs) {
            java.util.Map<String, Object> v = ha.chi.neo.ui.model.MiniJson.asObj(item);
            String id = ha.chi.neo.ui.model.MiniJson.str(v, "id", "unnamed");
            String a = ha.chi.neo.ui.model.MiniJson.str(v, "a", "");
            String b = ha.chi.neo.ui.model.MiniJson.str(v, "b", "");
            int want = (int) ha.chi.neo.ui.model.MiniJson.numLong(v, "expected", 0L);
            int got = Integer.signum(Updater.cmpVer(a, b));
            eq("R-98 Updater.cmpVer[" + id + "](" + a + ", " + b + ")", got, want);
            int rev = Integer.signum(Updater.cmpVer(b, a));
            eq("R-98 Updater.cmpVer 对称[" + id + "]", rev, -want);
            eq("R-98 Updater.cmpVer 自反[" + id + "]", Integer.signum(Updater.cmpVer(a, a)), 0);
        }
        java.util.List<Object> chains = ha.chi.neo.ui.model.MiniJson.asArr(root.get("orderedChains"));
        eq("R-98 共享版本有序链非空", chains.size() >= 2, true);
        for (Object item : chains) {
            java.util.Map<String, Object> ch = ha.chi.neo.ui.model.MiniJson.asObj(item);
            String id = ha.chi.neo.ui.model.MiniJson.str(ch, "id", "unnamed");
            java.util.List<Object> vs = ha.chi.neo.ui.model.MiniJson.asArr(ch.get("versions"));
            for (int i = 0; i < vs.size(); i++) {
                String vi = String.valueOf(vs.get(i));
                for (int j = i + 1; j < vs.size(); j++) {
                    String vj = String.valueOf(vs.get(j));
                    if (Integer.signum(Updater.cmpVer(vi, vj)) != -1) {
                        eq("R-98 有序链[" + id + "] " + vi + " < " + vj, Updater.cmpVer(vi, vj), -1);
                    }
                }
            }
            eq("R-98 有序链[" + id + "] 传递性全部通过(" + vs.size() + " 项)", true, true);
        }
    }

    private static Path resolveRepoFile(String rel) throws java.io.IOException {
        String root = System.getProperty("repo.root", "").trim();
        if (!root.isEmpty()) {
            Path p = java.nio.file.Paths.get(root).resolve(rel);
            if (Files.exists(p)) return p;
        }
        Path cur = java.nio.file.Paths.get("").toAbsolutePath();
        while (cur != null) {
            Path p = cur.resolve(rel);
            if (Files.exists(p)) return p;
            cur = cur.getParent();
        }
        throw new java.io.IOException("Cannot locate repo file: " + rel);
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }
}
