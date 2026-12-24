package ha.chi.neo.ui.web;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.ToolBrowserPolicy;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * 延迟 Chromium / WebView 初始化契约与运行时回归测试：
 * 1. 纯原生冷启动路径（MainActivity.onCreate / showNative / NativeWorkspaceTools 构造）零 WebView/Chromium 初始化；
 * 2. android/java/ 下全部 new WebView(...) / setWebContentsDebuggingEnabled / CookieManager / ServiceWorkerController 守卫完备；
 * 3. ToolWebPane.ensureWebViewHardened() 与 setWebContentsDebuggingDesired() 幂等、线程安全、失败可重试；
 * 4. installDevWorkerGuard()（isBlockedWorkerTarget）完整覆盖 MainActivity.isUiHost 所拦截的全部主机变形（含 127.0.0.1 回退）。
 */
public final class LazyWebViewHardeningTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static Path repoRoot() {
        String prop = System.getProperty("repo.root", ".");
        return Paths.get(prop).toAbsolutePath().normalize();
    }

    private static String readRepoFile(String rel) throws IOException {
        return Files.readString(repoRoot().resolve(rel), StandardCharsets.UTF_8);
    }

    /** 剥离 Java 注释与字符串字面量，防止注释/测试字符串造成源码扫描误判。 */
    private static String stripJavaCommentsAndStrings(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            char d = (i + 1 < n) ? src.charAt(i + 1) : 0;
            if (c == '/' && d == '/') {
                while (i < n && src.charAt(i) != '\n') { out.append(' '); i++; }
                continue;
            }
            if (c == '/' && d == '*') {
                out.append("  "); i += 2;
                while (i < n && !(src.charAt(i) == '*' && i + 1 < n && src.charAt(i + 1) == '/')) {
                    out.append(src.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                if (i < n) { out.append("  "); i += 2; }
                continue;
            }
            if (c == '"' || c == '\'') {
                char q = c; out.append(' '); i++;
                while (i < n && src.charAt(i) != q) {
                    if (src.charAt(i) == '\\') { out.append("  "); i += 2; continue; }
                    out.append(src.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                if (i < n) { out.append(' '); i++; }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** 提取 Java 类中指定方法签名之后的完整方法体（大括号配平）。 */
    private static String extractMethodBody(String code, String signaturePrefix) {
        int sig = code.indexOf(signaturePrefix);
        check(sig >= 0, "method signature not found: " + signaturePrefix);
        int open = code.indexOf('{', sig);
        check(open > sig, "method opening brace not found: " + signaturePrefix);
        int depth = 1, i = open + 1;
        while (i < code.length() && depth > 0) {
            char c = code.charAt(i++);
            if (c == '{') depth++;
            else if (c == '}') depth--;
        }
        check(depth == 0, "unbalanced braces in method: " + signaturePrefix);
        return code.substring(open, i);
    }

    public static void main(String[] args) throws Exception {
        testSourceColdStartAndWebViewAudit();
        testRuntimeLazyHardeningStateMachine();
        testRuntimeConcurrentIdempotency();
        testRuntimeFailureRecovery();
        testWorkerGuardCoversAllUiHosts();
        testPreviewWorkerRegistrationAndOfflineLifecycle();
        System.out.println("PASS LazyWebViewHardeningTest (" + checks + " assertions)");
    }

    private static void testSourceColdStartAndWebViewAudit() throws IOException {
        String mainCode = stripJavaCommentsAndStrings(readRepoFile("android/java/ha/chi/neo/MainActivity.java"));
        String onCreateBody = extractMethodBody(mainCode, "protected void onCreate(Bundle");
        check(!onCreateBody.contains("guardServiceWorkers(")
                && !onCreateBody.contains("ServiceWorkerController")
                && !onCreateBody.contains("CookieManager")
                && !onCreateBody.contains("setWebContentsDebuggingEnabled")
                && !onCreateBody.contains("initializeDevProcess")
                && !onCreateBody.contains("new WebView("),
            "MainActivity.onCreate() must not eagerly initialize Chromium/WebView");

        String showNativeBody = extractMethodBody(mainCode, "private void showNative()");
        check(!showNativeBody.contains("WebView.setWebContentsDebuggingEnabled(")
                && !showNativeBody.contains("initializeDevProcess(")
                && !showNativeBody.contains("guardServiceWorkers(")
                && !showNativeBody.contains("ServiceWorkerController")
                && !showNativeBody.contains("CookieManager")
                && !showNativeBody.contains("new WebView("),
            "MainActivity.showNative() must not eagerly initialize Chromium/WebView");
        check(showNativeBody.contains("ToolPanel.setWebContentsDebuggingDesired("),
            "MainActivity.showNative() records desired webdebug via ToolPanel.setWebContentsDebuggingDesired");

        String confirmDbgBody = extractMethodBody(mainCode, "private void confirmWebDebug()");
        check(confirmDbgBody.contains("ToolPanel.setWebContentsDebuggingDesired(true)")
                && !confirmDbgBody.contains("WebView.setWebContentsDebuggingEnabled("),
            "MainActivity.confirmWebDebug() routes opt-in through ToolPanel.setWebContentsDebuggingDesired(true)");

        String toolsCode = stripJavaCommentsAndStrings(readRepoFile("android/java/ha/chi/neo/ui/shell/NativeWorkspaceTools.java"));
        String toolsCtor = extractMethodBody(toolsCode, "NativeWorkspaceTools(Activity act");
        check(!toolsCtor.contains("initializeDevProcess(")
                && !toolsCtor.contains("ensureWebViewHardened(")
                && !toolsCtor.contains("new WebView("),
            "NativeWorkspaceTools constructor must not eagerly initialize Chromium on shell creation");

        Path javaDir = repoRoot().resolve("android/java");
        Set<String> newWebViewFiles = new LinkedHashSet<>();
        Set<String> webDebugFiles = new LinkedHashSet<>();
        Set<String> swControllerFiles = new LinkedHashSet<>();
        Set<String> cookieMgrFiles = new LinkedHashSet<>();

        try (Stream<Path> walk = Files.walk(javaDir)) {
            List<Path> files = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
            for (Path p : files) {
                String rel = repoRoot().relativize(p).toString().replace('\\', '/');
                String code = stripJavaCommentsAndStrings(Files.readString(p, StandardCharsets.UTF_8));
                if (code.contains("new WebView(")) {
                    newWebViewFiles.add(rel);
                    int idx = 0;
                    while ((idx = code.indexOf("new WebView(", idx)) >= 0) {
                        int windowStart = Math.max(0, idx - 600);
                        String before = code.substring(windowStart, idx);
                        check(before.contains("ensureWebViewHardened()"),
                            rel + " must invoke ensureWebViewHardened() right before new WebView(");
                        idx += "new WebView(".length();
                    }
                }
                if (code.contains("setWebContentsDebuggingEnabled(")) {
                    webDebugFiles.add(rel);
                }
                if (code.contains("ServiceWorkerController.getInstance(")) {
                    swControllerFiles.add(rel);
                }
                if (code.contains("CookieManager.getInstance(")) {
                    cookieMgrFiles.add(rel);
                }
            }
        }

        check(newWebViewFiles.equals(Set.of(
                "android/java/ha/chi/neo/ui/web/BrowserWebViewHelper.java",
                "android/java/ha/chi/neo/ui/web/MathPreviewDialog.java",
                "android/java/ha/chi/neo/ui/web/ToolWebPane.java")),
            "All new WebView( call sites audited and guarded: " + newWebViewFiles);
        check(webDebugFiles.equals(Set.of("android/java/ha/chi/neo/ui/web/ToolWebPane.java")),
            "WebView.setWebContentsDebuggingEnabled( is centralized exclusively in ToolWebPane: " + webDebugFiles);
        check(swControllerFiles.equals(Set.of(
                "android/java/ha/chi/neo/ui/web/ToolWebPane.java")),
            "ServiceWorkerController.getInstance() is centralized exclusively in ToolWebPane: " + swControllerFiles);
        check(cookieMgrFiles.equals(Set.of(
                "android/java/ha/chi/neo/ui/web/BrowserWebViewHelper.java",
                "android/java/ha/chi/neo/ui/web/ToolWebPane.java")),
            "CookieManager.getInstance() limited to guarded WebView tool files: " + cookieMgrFiles);

        String browserHelperCode = stripJavaCommentsAndStrings(
            readRepoFile("android/java/ha/chi/neo/ui/web/BrowserWebViewHelper.java"));
        String flushBody = extractMethodBody(browserHelperCode, "static void flushCookies()");
        check(flushBody.contains("ToolWebPane.isWebViewInitialized()"),
            "BrowserWebViewHelper.flushCookies() guards against initializing Chromium before first WebView");

        String toolWebCode = stripJavaCommentsAndStrings(
            readRepoFile("android/java/ha/chi/neo/ui/web/ToolWebPane.java"));
        String swGuardBody = extractMethodBody(toolWebCode, "private static void installDevWorkerGuard()");
        check(swGuardBody.contains("isBlockedWorkerTarget("),
            "ToolWebPane.installDevWorkerGuard() routes host/URL check through isBlockedWorkerTarget()");
    }

    private static void testRuntimeLazyHardeningStateMachine() {
        AtomicInteger swCalls = new AtomicInteger(0);
        List<Boolean> dbgCalls = Collections.synchronizedList(new ArrayList<>());
        ToolWebPane.WebViewRuntimeHooks fakeHooks = new ToolWebPane.WebViewRuntimeHooks() {
            @Override public void installServiceWorkerGuard() { swCalls.incrementAndGet(); }
            @Override public void applyWebContentsDebugging(boolean enabled) { dbgCalls.add(enabled); }
        };
        try {
            ToolWebPane.resetHardeningForTest(fakeHooks);
            check(!ToolPanel.isWebViewInitialized() && !ToolPanel.isWebContentsDebuggingDesired(),
                "Initial state has webViewInitialized=false and desiredDebug=false");

            // Cold start with ~/.webdebug absent: ZERO Chromium calls
            ToolPanel.setWebContentsDebuggingDesired(false);
            ToolPanel.setWebContentsDebuggingDesired(false);
            check(swCalls.get() == 0 && dbgCalls.isEmpty() && !ToolPanel.isWebViewInitialized(),
                "setWebContentsDebuggingDesired(false) before WebView init triggers zero Chromium calls");

            // First WebView entry lazily hardens Chromium once
            ToolPanel.ensureWebViewHardened();
            check(swCalls.get() == 1 && dbgCalls.equals(List.of(Boolean.FALSE)) && ToolPanel.isWebViewInitialized(),
                "First ensureWebViewHardened() installs SW guard once and applies desired=false once");

            // Repeated ensureWebViewHardened() is a pure no-op
            ToolPanel.ensureWebViewHardened();
            ToolPanel.initializeDevProcess();
            check(swCalls.get() == 1 && dbgCalls.equals(List.of(Boolean.FALSE)),
                "Repeated ensureWebViewHardened/initializeDevProcess is strictly idempotent");

            // Opting in after WebView init toggles debugging without reinstalling SW guard
            ToolPanel.setWebContentsDebuggingDesired(true);
            check(swCalls.get() == 1 && dbgCalls.equals(List.of(Boolean.FALSE, Boolean.TRUE))
                    && ToolPanel.isWebContentsDebuggingDesired(),
                "setWebContentsDebuggingDesired(true) enables debugging without reinstalling SW guard");

            // Re-setting true is idempotent
            ToolPanel.setWebContentsDebuggingDesired(true);
            check(dbgCalls.equals(List.of(Boolean.FALSE, Boolean.TRUE)),
                "Duplicate setWebContentsDebuggingDesired(true) avoids redundant WebView IPC");

            // Revoking debugging after WebView was already initialized DOES apply false
            ToolPanel.setWebContentsDebuggingDesired(false);
            check(swCalls.get() == 1 && dbgCalls.equals(List.of(Boolean.FALSE, Boolean.TRUE, Boolean.FALSE))
                    && !ToolPanel.isWebContentsDebuggingDesired(),
                "setWebContentsDebuggingDesired(false) disables debugging when WebView was already initialized");

            // Cold-start opt-in: desired=true immediately hardens + enables debugging
            swCalls.set(0);
            dbgCalls.clear();
            ToolWebPane.resetHardeningForTest(fakeHooks);
            ToolPanel.setWebContentsDebuggingDesired(true);
            check(swCalls.get() == 1 && dbgCalls.equals(List.of(Boolean.TRUE)) && ToolPanel.isWebViewInitialized(),
                "setWebContentsDebuggingDesired(true) on cold process immediately installs SW guard + enables debugging");
            ToolPanel.ensureWebViewHardened();
            check(swCalls.get() == 1 && dbgCalls.equals(List.of(Boolean.TRUE)),
                "ensureWebViewHardened() after desired=true opt-in is a no-op");
        } finally {
            ToolWebPane.resetHardeningForTest(null);
        }
    }

    private static void testRuntimeConcurrentIdempotency() throws Exception {
        AtomicInteger swCalls = new AtomicInteger(0);
        AtomicInteger dbgCalls = new AtomicInteger(0);
        ToolWebPane.WebViewRuntimeHooks slowHooks = new ToolWebPane.WebViewRuntimeHooks() {
            @Override public void installServiceWorkerGuard() {
                try { Thread.sleep(15); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                swCalls.incrementAndGet();
            }
            @Override public void applyWebContentsDebugging(boolean enabled) {
                dbgCalls.incrementAndGet();
            }
        };
        try {
            ToolWebPane.resetHardeningForTest(slowHooks);
            int threads = 16;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            for (int i = 0; i < threads; i++) {
                Thread t = new Thread(() -> {
                    ready.countDown();
                    try { go.await(2, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    ToolPanel.ensureWebViewHardened();
                    done.countDown();
                }, "test-harden-" + i);
                t.setDaemon(true);
                t.start();
            }
            check(ready.await(2, TimeUnit.SECONDS), "all racing threads ready");
            go.countDown();
            check(done.await(5, TimeUnit.SECONDS), "all racing threads completed");
            check(swCalls.get() == 1 && dbgCalls.get() == 1 && ToolPanel.isWebViewInitialized(),
                "16 concurrent ensureWebViewHardened() calls install SW guard and webdebug exactly once");
        } finally {
            ToolWebPane.resetHardeningForTest(null);
        }
    }

    private static void testRuntimeFailureRecovery() {
        AtomicBoolean failSw = new AtomicBoolean(true);
        AtomicBoolean failDbg = new AtomicBoolean(true);
        AtomicInteger swSuccess = new AtomicInteger(0);
        AtomicInteger dbgSuccess = new AtomicInteger(0);
        ToolWebPane.WebViewRuntimeHooks flakyHooks = new ToolWebPane.WebViewRuntimeHooks() {
            @Override public void installServiceWorkerGuard() {
                if (failSw.get()) throw new RuntimeException("WebView provider updating");
                swSuccess.incrementAndGet();
            }
            @Override public void applyWebContentsDebugging(boolean enabled) {
                if (failDbg.get()) throw new RuntimeException("WebView provider updating");
                dbgSuccess.incrementAndGet();
            }
        };
        try {
            ToolWebPane.resetHardeningForTest(flakyHooks);
            ToolPanel.ensureWebViewHardened();
            check(swSuccess.get() == 0 && dbgSuccess.get() == 0 && !ToolPanel.isWebViewInitialized(),
                "Transient RuntimeException is swallowed and leaves process uninitialized for retry");

            // Partial recovery: SW guard succeeds while webdebug still throws
            failSw.set(false);
            ToolPanel.ensureWebViewHardened();
            check(swSuccess.get() == 1 && dbgSuccess.get() == 0 && ToolPanel.isWebViewInitialized(),
                "Partial recovery records SW guard installed and webViewInitialized=true");

            // Full recovery: next call retries only webdebug without reinstalling SW guard
            failDbg.set(false);
            ToolPanel.ensureWebViewHardened();
            check(swSuccess.get() == 1 && dbgSuccess.get() == 1,
                "Subsequent ensureWebViewHardened() retries only missing webdebug step without reinstalling SW guard");

            // P1-2 regression: transient failure when toggling desired=true after prior hardening must clear HARDENED so retry runs
            failDbg.set(true);
            ToolPanel.setWebContentsDebuggingDesired(true);
            check(swSuccess.get() == 1 && dbgSuccess.get() == 1 && ToolPanel.isWebContentsDebuggingDesired(),
                "Transient failure during setWebContentsDebuggingDesired(true) preserves desired=true without counting success");
            failDbg.set(false);
            ToolPanel.ensureWebViewHardened();
            check(swSuccess.get() == 1 && dbgSuccess.get() == 2,
                "ensureWebViewHardened() retries applying desired=true after transient failure");
        } finally {
            ToolWebPane.resetHardeningForTest(null);
        }
    }

    private static void testWorkerGuardCoversAllUiHosts() throws Exception {
        Class<?> envClass = Class.forName("ha.chi.neo.Env");
        Field hostField = envClass.getDeclaredField("HOST");
        hostField.setAccessible(true);
        String originalHost = (String) hostField.get(null);

        String[] dot2Variants = {
            "127.0.0.2", "127.0.0.2.", "127.2", "0x7f000002", "2130706434", "0177.0.0.2",
            "[::ffff:127.0.0.2]", "::ffff:127.0.0.2", "[0:0:0:0:0:ffff:127.0.0.2]",
            "[0000:0000:0000:0000:0000:ffff:7f00:0002]", "[::ffff:7f00:2]", "[::ffff:127.2]"
        };
        String[] dot1Variants = {
            "127.0.0.1", "127.0.0.1.", "127.1", "0x7f000001", "2130706433", "0177.0.0.1",
            "[::ffff:127.0.0.1]", "::ffff:127.0.0.1", "[0:0:0:0:0:ffff:127.0.0.1]",
            "[0000:0000:0000:0000:0000:ffff:7f00:0001]", "[::ffff:7f00:1]", "[::ffff:127.1]"
        };

        try {
            // Normal mode: Env.HOST = 127.0.0.2
            hostField.set(null, "127.0.0.2");
            for (String h : dot2Variants) {
                check(NativeHostBridge.isUiHost(h), "Env=127.0.0.2: isUiHost blocks " + h);
                check(ToolWebPane.isBlockedWorkerTarget(h, "http://" + h + ":8080/w.js"),
                    "Env=127.0.0.2: ToolWebPane worker guard blocks " + h);
            }
            check(!NativeHostBridge.isUiHost("example.com") && !NativeHostBridge.isUiHost("127.0.0.1"),
                "Env=127.0.0.2: isUiHost does not block external or 127.0.0.1 dev servers");

            // Fallback mode: Env.HOST = 127.0.0.1 (matches MainActivity.guardServiceWorkers behavior!)
            hostField.set(null, "127.0.0.1");
            for (String h : dot1Variants) {
                check(NativeHostBridge.isUiHost(h), "Env=127.0.0.1: isUiHost blocks " + h);
                check(ToolWebPane.isBlockedWorkerTarget(h, "http://" + h + ":8080/w.js"),
                    "Env=127.0.0.1: ToolWebPane worker guard blocks fallback UI host " + h);
            }
            // Even in 127.0.0.1 fallback mode, 127.0.0.2 & gateway ports remain blocked
            check(ToolWebPane.isBlockedWorkerTarget("127.0.0.2", "http://127.0.0.2:8080/w.js"),
                "Env=127.0.0.1: 127.0.0.2 remains blocked by BrowserWebViewHelper.isForbiddenUrl");
            check(!NativeHostBridge.isUiHost("example.com"),
                "Env=127.0.0.1: isUiHost does not flag external hosts");
        } finally {
            hostField.set(null, originalHost);
        }

        // Gateway ports & internal virtual origins remain strictly blocked
        check(ToolBrowserPolicy.isBlockedInternalUrl("http://127.0.0.1:9893/api/status", 9893)
                && ToolBrowserPolicy.isBlockedInternalUrl("http://localhost:9895/x", 9893)
                && ToolBrowserPolicy.isBlockedInternalUrl("https://abc.tools.hachineo.invalid/w.js", 9893)
                && ToolBrowserPolicy.isBlockedInternalUrl("https://abc.preview.hachineo.invalid/w.js", 9893)
                && ToolBrowserPolicy.isBlockedInternalUrl("https://katex.local/vendor/katex/katex.min.js", 9893)
                && ToolBrowserPolicy.isBlockedInternalUrl("file:///etc/hosts", 9893)
                && ToolBrowserPolicy.isBlockedInternalUrl("content://ha.chi.neo.docs/x", 9893)
                && !ToolBrowserPolicy.isBlockedInternalUrl("https://example.com/worker.js", 9893),
            "Internal gateway ports, virtual hosts, and file/content schemes stay blocked while external workers pass policy");
    }

    private static void testPreviewWorkerRegistrationAndOfflineLifecycle() {
        String hostA = "Alpha-Preview.preview.hachineo.invalid";
        String hostB = "Beta-Preview.preview.hachineo.invalid";
        AtomicBoolean offlineA = new AtomicBoolean(true);
        try {
            // 空/null 输入防御
            ToolWebPane.registerPreviewWorker(null, req -> null, () -> true);
            ToolWebPane.registerPreviewWorker("", req -> null, () -> true);
            ToolWebPane.registerPreviewWorker(hostA, null, () -> true);
            check(!ToolWebPane.hasPreviewWorker(hostA) && !ToolWebPane.hasActiveOfflinePreview(),
                "Invalid preview worker inputs are ignored without registering or flipping offline guard");

            // 注册离线预览（大写 host 应归一化为小写键）
            ToolWebPane.registerPreviewWorker(hostA, req -> null, offlineA::get);
            check(ToolWebPane.hasPreviewWorker(hostA.toLowerCase(java.util.Locale.ROOT)),
                "registerPreviewWorker normalizes host case");
            check(ToolWebPane.hasActiveOfflinePreview(),
                "Offline preview worker activates external worker blocking");

            // 动态切换至联网预览后，离线拦阻应立即解除
            offlineA.set(false);
            check(!ToolWebPane.hasActiveOfflinePreview(),
                "Switching preview to online clears hasActiveOfflinePreview()");

            // 并发存在第二个预览且 isOffline==null 时应保守回落为离线
            ToolWebPane.registerPreviewWorker(hostB, req -> null, null);
            check(ToolWebPane.hasPreviewWorker(hostB) && ToolWebPane.hasActiveOfflinePreview(),
                "Null isOffline supplier conservatively defaults to offline blocking");

            // 注销离线预览（大小写混用）后立即恢复联网放行
            ToolWebPane.unregisterPreviewWorker(hostB.toUpperCase(java.util.Locale.ROOT));
            check(!ToolWebPane.hasPreviewWorker(hostB) && !ToolWebPane.hasActiveOfflinePreview(),
                "unregisterPreviewWorker removes host case-insensitively and updates offline state");

            // 注销全部后恢复空表
            ToolWebPane.unregisterPreviewWorker(hostA);
            check(!ToolWebPane.hasPreviewWorker(hostA) && !ToolWebPane.hasActiveOfflinePreview(),
                "Unregistering all preview workers leaves registry empty");

            // 防回潮：退役两参 registerPreviewWorker(String, Function) 重载不得再存在
            boolean hasTwoArgOverload = true;
            try {
                ToolWebPane.class.getDeclaredMethod("registerPreviewWorker", String.class, Function.class);
            } catch (NoSuchMethodException expected) {
                hasTwoArgOverload = false;
            }
            check(!hasTwoArgOverload, "Retired two-arg ToolWebPane.registerPreviewWorker overload stays removed");
        } finally {
            ToolWebPane.unregisterPreviewWorker(hostA);
            ToolWebPane.unregisterPreviewWorker(hostB);
        }
    }
}
