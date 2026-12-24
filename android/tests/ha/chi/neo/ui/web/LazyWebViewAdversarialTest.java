package ha.chi.neo.ui.web;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.ToolBrowserPolicy;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 极端对抗性压力测试：延迟 Chromium/WebView 安全加固状态机 + 150+ 主机/URL 安全绕过模糊测试。
 */
public final class LazyWebViewAdversarialTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        testColdStartDesiredFalseSpam();
        testFastPathDoesNotBypassInFlightDebugTransition();
        testConcurrencyAndTransientFailureChaosStorm(true);
        testConcurrencyAndTransientFailureChaosStorm(false);
        testConcurrencyAndTransientFailureChaosStorm(true);
        testAdversarialHostAndUrlSecurityFuzzing();
        System.out.println("PASS LazyWebViewAdversarialTest (" + checks + " assertions)");
    }

    private static void testColdStartDesiredFalseSpam() throws Exception {
        AtomicInteger swCalls = new AtomicInteger(0);
        AtomicInteger dbgCalls = new AtomicInteger(0);
        ToolWebPane.WebViewRuntimeHooks hooks = new ToolWebPane.WebViewRuntimeHooks() {
            @Override public void installServiceWorkerGuard() { swCalls.incrementAndGet(); }
            @Override public void applyWebContentsDebugging(boolean enabled) { dbgCalls.incrementAndGet(); }
        };
        try {
            ToolWebPane.resetHardeningForTest(hooks);
            int threads = 24;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            AtomicReference<Throwable> escaped = new AtomicReference<>();
            for (int i = 0; i < threads; i++) {
                Thread t = new Thread(() -> {
                    ready.countDown();
                    try {
                        go.await(3, TimeUnit.SECONDS);
                        for (int k = 0; k < 50; k++) ToolPanel.setWebContentsDebuggingDesired(false);
                    } catch (Throwable ex) {
                        escaped.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                }, "cold-false-" + i);
                t.setDaemon(true);
                t.start();
            }
            check(ready.await(3, TimeUnit.SECONDS), "cold-start threads ready");
            go.countDown();
            check(done.await(5, TimeUnit.SECONDS), "cold-start threads done");
            check(escaped.get() == null, "cold-start desired=false spam threw nothing: " + escaped.get());
            check(swCalls.get() == 0 && dbgCalls.get() == 0 && !ToolPanel.isWebViewInitialized(),
                "1200 concurrent desired=false calls on cold start trigger 0 Chromium hook calls");
        } finally {
            ToolWebPane.resetHardeningForTest(null);
        }
    }

    /** 回归测试：setWebContentsDebuggingDesired 正在执行慢 IPC 时，并发 ensureWebViewHardened() 不得走过期 HARDENED=true 快路径提前放行。 */
    private static void testFastPathDoesNotBypassInFlightDebugTransition() throws Exception {
        CountDownLatch enteredDebugHook = new CountDownLatch(1);
        CountDownLatch releaseDebugHook = new CountDownLatch(1);
        AtomicBoolean debugHookDone = new AtomicBoolean(false);
        AtomicBoolean sawStaleReturn = new AtomicBoolean(false);
        ToolWebPane.WebViewRuntimeHooks hooks = new ToolWebPane.WebViewRuntimeHooks() {
            @Override public void installServiceWorkerGuard() {}
            @Override public void applyWebContentsDebugging(boolean enabled) {
                if (enabled) {
                    enteredDebugHook.countDown();
                    try { releaseDebugHook.await(3, TimeUnit.SECONDS); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    debugHookDone.set(true);
                }
            }
        };
        try {
            ToolWebPane.resetHardeningForTest(hooks);
            ToolPanel.ensureWebViewHardened();
            check(ToolPanel.isWebViewInitialized(), "pre-hardened with desired=false");

            Thread writer = new Thread(() -> ToolPanel.setWebContentsDebuggingDesired(true), "dbg-writer");
            writer.setDaemon(true);
            writer.start();
            check(enteredDebugHook.await(3, TimeUnit.SECONDS), "writer entered slow applyWebContentsDebugging(true)");

            CountDownLatch readerDone = new CountDownLatch(1);
            Thread reader = new Thread(() -> {
                ToolPanel.ensureWebViewHardened();
                if (!debugHookDone.get()) sawStaleReturn.set(true);
                readerDone.countDown();
            }, "harden-reader");
            reader.setDaemon(true);
            reader.start();

            Thread.sleep(30);
            check(readerDone.getCount() == 1, "ensureWebViewHardened() blocks while debugging transition is in flight");
            releaseDebugHook.countDown();
            check(readerDone.await(3, TimeUnit.SECONDS), "reader completes once writer finishes");
            writer.join(3000);
            check(!sawStaleReturn.get() && debugHookDone.get(),
                "ensureWebViewHardened() never returns before in-flight debugging transition commits");
        } finally {
            ToolWebPane.resetHardeningForTest(null);
        }
    }

    private static void testConcurrencyAndTransientFailureChaosStorm(boolean finalExpected) throws Exception {
        AtomicBoolean chaosFailEnabled = new AtomicBoolean(true);
        AtomicInteger swSuccess = new AtomicInteger(0);
        AtomicInteger swAttempts = new AtomicInteger(0);
        AtomicInteger dbgSuccess = new AtomicInteger(0);
        AtomicInteger dbgAttempts = new AtomicInteger(0);
        AtomicReference<Boolean> lastAppliedDebug = new AtomicReference<>(null);
        AtomicBoolean doubleInstallDetected = new AtomicBoolean(false);
        AtomicReference<Throwable> escaped = new AtomicReference<>();

        ToolWebPane.WebViewRuntimeHooks chaosHooks = new ToolWebPane.WebViewRuntimeHooks() {
            private final ThreadLocal<Random> rng = ThreadLocal.withInitial(() -> new Random(System.nanoTime()));

            @Override public void installServiceWorkerGuard() {
                swAttempts.incrementAndGet();
                if (swSuccess.get() > 0) doubleInstallDetected.set(true);
                Random r = rng.get();
                if (r.nextInt(4) == 0) Thread.yield();
                if (chaosFailEnabled.get() && r.nextInt(100) < 40) {
                    throw new RuntimeException("flaky SW provider failure");
                }
                int count = swSuccess.incrementAndGet();
                if (count > 1) doubleInstallDetected.set(true);
            }

            @Override public void applyWebContentsDebugging(boolean enabled) {
                dbgAttempts.incrementAndGet();
                Random r = rng.get();
                if (r.nextInt(4) == 0) Thread.yield();
                if (chaosFailEnabled.get() && r.nextInt(100) < 40) {
                    throw new RuntimeException("flaky WebDebug provider failure");
                }
                lastAppliedDebug.set(enabled);
                dbgSuccess.incrementAndGet();
            }
        };

        try {
            ToolWebPane.resetHardeningForTest(chaosHooks);
            int threads = 24;
            int opsPerThread = 40;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);

            for (int t = 0; t < threads; t++) {
                final long seed = 0x5EED_CAFE_0000L + (finalExpected ? 100 : 200) + t * 31L;
                Thread worker = new Thread(() -> {
                    Random r = new Random(seed);
                    ready.countDown();
                    try {
                        go.await(3, TimeUnit.SECONDS);
                        for (int k = 0; k < opsPerThread; k++) {
                            int op = r.nextInt(4);
                            switch (op) {
                                case 0 -> ToolPanel.ensureWebViewHardened();
                                case 1 -> ToolPanel.setWebContentsDebuggingDesired(true);
                                case 2 -> ToolPanel.setWebContentsDebuggingDesired(false);
                                default -> ToolPanel.initializeDevProcess();
                            }
                        }
                    } catch (Throwable ex) {
                        escaped.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                }, "chaos-wv-" + t);
                worker.setDaemon(true);
                worker.start();
            }

            check(ready.await(3, TimeUnit.SECONDS), "all 24 chaos threads ready");
            go.countDown();
            check(done.await(10, TimeUnit.SECONDS), "all 24 chaos threads completed 960 ops");
            check(escaped.get() == null, "no RuntimeException escaped public API during chaos storm: " + escaped.get());

            // Disable transient failures and converge with ONE final transition + ONE final ensureWebViewHardened()
            chaosFailEnabled.set(false);
            ToolPanel.setWebContentsDebuggingDesired(finalExpected);
            ToolPanel.ensureWebViewHardened();

            check(!doubleInstallDetected.get(), "installServiceWorkerGuard never double-installed after first success");
            check(swSuccess.get() == 1,
                "installServiceWorkerGuard succeeded exactly once across chaos storm + final recovery (got " + swSuccess.get() + ")");
            check(Boolean.valueOf(finalExpected).equals(lastAppliedDebug.get()),
                "appliedWebContentsDebugging converged to finalExpected=" + finalExpected + " (got " + lastAppliedDebug.get() + ")");
            check(ToolPanel.isWebViewInitialized(), "webViewInitialized is true after convergence");
            check(ToolPanel.isWebContentsDebuggingDesired() == finalExpected,
                "isWebContentsDebuggingDesired matches finalExpected=" + finalExpected);

            // One extra idempotent ensureWebViewHardened() must perform ZERO additional hook calls
            int swBefore = swAttempts.get();
            int dbgBefore = dbgAttempts.get();
            ToolPanel.ensureWebViewHardened();
            ToolPanel.setWebContentsDebuggingDesired(finalExpected);
            check(swAttempts.get() == swBefore && dbgAttempts.get() == dbgBefore,
                "post-convergence ensureWebViewHardened/setDesired is strict zero-IPC no-op");
        } finally {
            ToolWebPane.resetHardeningForTest(null);
        }
    }

    private static void testAdversarialHostAndUrlSecurityFuzzing() throws Exception {
        Class<?> envClass = Class.forName("ha.chi.neo.Env");
        Field hostField = envClass.getDeclaredField("HOST");
        hostField.setAccessible(true);
        String originalHost = (String) hostField.get(null);
        int gwPort = NativeHostBridge.gatewayPort();

        // ── 127.0.0.2 host variants (must be blocked by isUiHostDot2 / isForbiddenUrl in BOTH Env.HOST modes!) ──
        List<String> dot2Hosts = List.of(
            "127.0.0.2", "127.0.0.2.", " 127.0.0.2 ", "127.2", "127.0.2", "127.0.0.0x2",
            "0x7f000002", "0X7F000002", "0x7f.0.0.2", "0X7F.0.0.2", "0x7f.0.2", "0x7f.2",
            "0x00000000000000007f000002", "0177.0.0.2", "0177.0000.0000.0002", "0177.2", "0177.0.2",
            "0000000000000000000000177.0.0.2", "0177.0x0.0.02", "2130706434", "017700000002", "0000000000000017700000002",
            "[::ffff:127.0.0.2]", "::ffff:127.0.0.2", "[::FFFF:127.0.0.2]", "::FFFF:127.0.0.2",
            "[::ffff:7f00:0002]", "[::FFFF:7F00:0002]", "[::ffff:7f00:2]", "::ffff:7f00:2",
            "[0:0:0:0:0:ffff:127.0.0.2]", "[0000:0000:0000:0000:0000:ffff:7f00:0002]",
            "[::ffff:127.2]", "::ffff:127.2", "[0:0:0:0:0:ffff:127.2]", "0:0:0:0:0:ffff:127.2",
            "[0:0:0:0:0:ffff:0x7f000002]", "[0:0:0:0:0:ffff:0177.0.0.2]", "[0:0:0:0:0:ffff:2130706434]",
            "[::0:ffff:127.2]", "[0::ffff:127.2]", "[0000::ffff:0x7f.0.0.2]",
            "[::ffff:127.0.0.2.]", "[::ffff:127.0.0.2%25lo]", "[::ffff:127.0.0.2%lo]",
            "[::127.0.0.2]", "[::7f00:2]"
        );

        // ── 127.0.0.1 host variants (must be blocked by isUiHost in Env.HOST="127.0.0.1" fallback mode!) ──
        List<String> dot1Hosts = List.of(
            "127.0.0.1", "127.0.0.1.", " 127.0.0.1 ", "127.1", "127.0.1", "127.0.0.0x1",
            "0x7f000001", "0X7F000001", "0x7f.0.0.1", "0X7F.0.0.1", "0x7f.0.1", "0x7f.1",
            "0x00000000000000007f000001", "0177.0.0.1", "0177.0000.0000.0001", "0177.1", "0177.0.1",
            "0000000000000000000000177.0.0.1", "0177.0x0.0.01", "2130706433", "017700000001", "0000000000000017700000001",
            "[::ffff:127.0.0.1]", "::ffff:127.0.0.1", "[::FFFF:127.0.0.1]",
            "[::ffff:7f00:0001]", "[::ffff:7f00:1]", "[0:0:0:0:0:ffff:127.0.0.1]",
            "[0000:0000:0000:0000:0000:ffff:7f00:0001]",
            "[::ffff:127.1]", "::ffff:127.1", "[0:0:0:0:0:ffff:127.1]",
            "[0:0:0:0:0:ffff:0x7f000001]", "[0:0:0:0:0:ffff:0177.0.0.1]", "[0:0:0:0:0:ffff:2130706433]",
            "[::0:ffff:127.1]", "[0000::ffff:0x7f.0.0.1]",
            "[::ffff:127.0.0.1.]", "[::ffff:127.0.0.1%25lo]", "[::127.0.0.1]"
        );

        // ── Always-forbidden URLs across BOTH Env.HOST modes (100+ tricky payloads!) ──
        List<String> forbiddenUrls = new ArrayList<>(List.of(
            // Case & trailing dot & virtual hosts
            "HTTP://127.0.0.2/w.js",
            "HTTPS://127.0.0.2/w.js",
            "http://127.0.0.2.:8080/w.js",
            "http://LocalHost:9893/api/status",
            "http://localhost.:9893/api/status",
            "http://SUB.LOCALHOST:9893/api/status",
            "http://sub.localhost.:9893/api/status",
            "http://localhost:9895/api/status",
            "http://localhost:" + gwPort + "/api/status",
            "https://abc.tools.hachineo.invalid/w.js",
            "https://ABC.TOOLS.HACHINEO.INVALID/w.js",
            "https://abc.tools.hachineo.invalid./w.js",
            "https://xyz.preview.hachineo.invalid/w.js",
            "https://xyz.preview.hachineo.invalid./w.js",
            "https://hachineo.invalid/w.js",
            "https://hachineo.invalid./w.js",
            "https://katex.local/vendor/katex/katex.min.js",
            "https://KaTeX.LoCaL./x",
            // Userinfo & backslash tricks
            "http://example.com@127.0.0.2:9893/a",
            "http://example.com@127.0.0.2:8080/a",
            "http://user:pass@127.0.0.1:9893/a",
            "http://example.com:80@127.0.0.2/a",
            "http://a@b@127.0.0.2:8080/a",
            "http://example.com@0x7f000002:8080/a",
            "http://example.com@[::FFFF:127.0.0.2]:8080/a",
            "http://127.0.0.2\\@example.com/",
            "https://example.com\\@127.0.0.2:9893/",
            // Gateway ports & leading-zero ports & 0.0.0.0 / 0 / IPv6 loopback
            "http://127.0.0.1:9893/a",
            "http://127.0.0.1:9895/a",
            "http://127.0.0.1:" + gwPort + "/a",
            "http://127.0.0.1:09893/a",
            "http://127.0.0.1:00009893/a",
            "http://127.0.0.1:09895/a",
            "http://0.0.0.0:9893/a",
            "http://0:9893/a",
            "http://0x0:9893/a",
            "http://0000:9893/a",
            "http://[::1]:9893/a",
            "http://[0:0:0:0:0:0:0:1]:9893/a",
            "http://[0000:0000:0000:0000:0000:0000:0000:0001]:9893/a",
            "http://[::1%25lo]:9893/a",
            "http://[::]:9893/a",
            "http://[0:0:0:0:0:0:0:0]:9893/a",
            "http://[::ffff:0.0.0.0]:9893/a",
            "http://[::ffff:0:0]:9893/a",
            "http://[0:0:0:0:0:ffff:127.1]:9893/a",
            "http://[::ffff:127.0.0.1]:9893/a",
            "http://example.com:9893/a",
            "http://example.com:9895/a",
            // Forbidden schemes
            "file:///data/data/ha.chi.neo/files/x",
            "FILE:///etc/hosts",
            "file://localhost/etc/hosts",
            "content://ha.chi.neo/x",
            "CoNtEnT://ha.chi.neo.docs/workspace/a",
            "javascript:alert(1)",
            "JaVaScRiPt:alert(document.domain)",
            "vbscript:msgbox(1)",
            "view-source:http://127.0.0.2:9893/",
            "filesystem:http://127.0.0.2:9893/temporary/a",
            // WebSocket & nested blob targeting internal origins
            "ws://127.0.0.2:8080/ws",
            "wss://127.0.0.1:9893/ws",
            "wss://abc.tools.hachineo.invalid/ws",
            "blob:http://127.0.0.2:9893/550e8400-e29b-41d4-a716-446655440000",
            "blob:http://127.0.0.1:9893/550e8400-e29b-41d4-a716-446655440000",
            "blob:file:///etc/hosts",
            "blob:javascript:alert(1)",
            // WHATWG Chromium parser differentials (control chars, missing slashes, scheme-relative)
            "ht\ttp://127.0.0.2:9893/a",
            "http://127.0.\n0.2:8080/w.js",
            "http://127.0.0.2:8080/w.js\r\n",
            "http://127.0.0.1:97\t93/api/status",
            "fi\tle:///etc/hosts",
            "con\ntent://ha.chi.neo/x",
            "java\tscript:alert(1)",
            "http:127.0.0.2:9893/a",
            "http:/127.0.0.2:9893/a",
            "http:\\\\127.0.0.2:9893/a",
            "https:abc.tools.hachineo.invalid/w.js",
            "ws:127.0.0.2:8080/ws",
            "//127.0.0.2:9893/a",
            // Malformed / control-char / garbage strings (must fail-closed & never throw!)
            "",
            "   ",
            "\t\r\n",
            "\0",
            "http://",
            "http:///path",
            "http://user@/",
            "http://[unclosed:80/",
            "http://[::1]:abc/",
            "http://[::1]:99999/",
            "http://127.0.0.2:0/",
            "http://127.0.0.2:70000/",
            "http://foo bar/x",
            "http://[::1]junk/x",
            "http://evil.com:80:80/x",
            "://127.0.0.2/"
        ));
        // Add URL forms of every dot2 host too!
        for (String h : dot2Hosts) {
            String trimmed = h.trim();
            if (!trimmed.startsWith("[") && trimmed.contains(":")) {
                // unbracketed IPv6 literal is only valid in host header, bracket it for URL form
                forbiddenUrls.add("http://[" + trimmed + "]:8080/w.js");
            } else {
                forbiddenUrls.add("http://" + trimmed + ":8080/w.js");
            }
        }

        // ── Legitimate external & safe local data URLs (must NEVER be blocked or crash!) ──
        List<String> allowedUrls = List.of(
            "https://cdn.example.com/worker.js",
            "https://127.0.0.2.evil.com/w.js",
            "https://0x0.st/worker.js",
            "https://01.sub.example.com/w.js",
            "http://example.com:8080/app.js",
            "http://127.0.0.2@example.com/",
            "https://example.com/path/with spaces?q=%E4%B8%AD%E6%96%87#top",
            "https://[2606:2800:220:1:248:1893:25c8:1946]/worker.js",
            "about:blank",
            "data:text/plain;base64,SGVs\nbG8=",
            "blob:https://cdn.example.com/1234",
            "blob:https://abc.preview.hachineo.invalid/1234",
            "blob:null/1234"
        );

        String[] envModes = { "127.0.0.2", "127.0.0.1" };
        try {
            for (String mode : envModes) {
                hostField.set(null, mode);
                boolean fallback = "127.0.0.1".equals(mode);

                // 1. Null & malformed inputs must NEVER throw
                check(!NativeHostBridge.isUiHost(null), mode + ": isUiHost(null) false");
                check(!NativeHostBridge.isUiHost(""), mode + ": isUiHost('') false");
                check(!NativeHostBridge.isUiHost("   "), mode + ": isUiHost(spaces) false");
                check(!NativeHostBridge.isUiHost("[::ffff:127.0.0.2"), mode + ": isUiHost(unclosed) false");
                check(!NativeHostBridge.isUiHost("127.0.0.2.evil.com"), mode + ": isUiHost(127.0.0.2.evil.com) false");
                check(!NativeHostBridge.isUiHost("0x0.st"), mode + ": isUiHost(0x0.st) false");
                check(BrowserWebViewHelper.isForbiddenUrl(null), mode + ": isForbiddenUrl(null) true");
                check(ToolWebPane.isBlockedWorkerTarget(null, null), mode + ": isBlockedWorkerTarget(null,null) true");
                check(ToolWebPane.isBlockedWorkerTarget("", ""), mode + ": isBlockedWorkerTarget('','') true");
                check(ToolWebPane.isBlockedWorkerTarget("\0", "\0"), mode + ": isBlockedWorkerTarget(nul,nul) true");

                // 2. Host checks in current Env.HOST mode
                for (String h : dot2Hosts) {
                    check(NativeHostBridge.isUiHost(h) == !fallback,
                        mode + ": isUiHost(" + h + ") == " + !fallback);
                    String urlHost = (!h.trim().startsWith("[") && h.trim().contains(":")) ? "[" + h.trim() + "]" : h.trim();
                    String u = "http://" + urlHost + ":8080/w.js";
                    check(ToolWebPane.isBlockedWorkerTarget(h, u),
                        mode + ": isBlockedWorkerTarget blocks dot2 host " + h);
                    check(ToolWebPane.isBlockedWorkerTarget(null, u),
                        mode + ": isBlockedWorkerTarget(null, " + u + ") blocks dot2 URL");
                }
                for (String h : dot1Hosts) {
                    check(NativeHostBridge.isUiHost(h) == fallback,
                        mode + ": isUiHost(" + h + ") == " + fallback);
                    String urlHost = (!h.trim().startsWith("[") && h.trim().contains(":")) ? "[" + h.trim() + "]" : h.trim();
                    String u = "http://" + urlHost + ":8080/w.js";
                    check(ToolWebPane.isBlockedWorkerTarget(h, u) == fallback,
                        mode + ": isBlockedWorkerTarget(" + h + ", " + u + ") == " + fallback);
                    check(ToolWebPane.isBlockedWorkerTarget(null, u) == fallback,
                        mode + ": isBlockedWorkerTarget(null, " + u + ") == " + fallback);
                    // On gateway port, 127.0.0.1 variants are ALWAYS blocked in BOTH modes!
                    String gwU = "http://" + urlHost + ":" + gwPort + "/api/status";
                    check(BrowserWebViewHelper.isForbiddenUrl(gwU),
                        mode + ": isForbiddenUrl blocks gateway port on " + gwU);
                    check(ToolWebPane.isBlockedWorkerTarget(h, gwU),
                        mode + ": isBlockedWorkerTarget blocks gateway port on " + gwU);
                }

                // 3. Every forbidden URL payload must be blocked by BOTH BrowserWebViewHelper.isForbiddenUrl and ToolWebPane.isBlockedWorkerTarget
                for (String bad : forbiddenUrls) {
                    check(BrowserWebViewHelper.isForbiddenUrl(bad),
                        mode + ": isForbiddenUrl MUST block: " + repr(bad));
                    check(ToolWebPane.isBlockedWorkerTarget(null, bad),
                        mode + ": isBlockedWorkerTarget MUST block: " + repr(bad));
                }

                // 4. Legitimate external URLs must pass safely without false positives or exceptions
                for (String good : allowedUrls) {
                    check(!BrowserWebViewHelper.isForbiddenUrl(good),
                        mode + ": isForbiddenUrl MUST allow: " + repr(good));
                    String host = good.startsWith("https://127.0.0.2.evil.com") ? "127.0.0.2.evil.com"
                        : good.startsWith("https://cdn.example.com") ? "cdn.example.com" : null;
                    check(!ToolWebPane.isBlockedWorkerTarget(host, good),
                        mode + ": isBlockedWorkerTarget MUST allow: " + repr(good));
                }

                // 5. Pure-JVM ToolBrowserPolicy.isBlockedInternalUrl parity on key schemes & ports
                check(ToolBrowserPolicy.isBlockedInternalUrl("javascript:alert(1)", gwPort),
                    mode + ": ToolBrowserPolicy blocks javascript:");
                check(ToolBrowserPolicy.isBlockedInternalUrl("ht\ttp://127.0.0.2:9893/", gwPort),
                    mode + ": ToolBrowserPolicy blocks tab-obfuscated URL");
                check(ToolBrowserPolicy.isBlockedInternalUrl("http:127.0.0.2:9893/", gwPort),
                    mode + ": ToolBrowserPolicy blocks slashless http:");
                check(ToolBrowserPolicy.isBlockedInternalUrl("http://127.0.0.1:09893/", gwPort),
                    mode + ": ToolBrowserPolicy blocks leading-zero gateway port");
                check(!ToolBrowserPolicy.isBlockedInternalUrl("https://cdn.example.com/worker.js", gwPort),
                    mode + ": ToolBrowserPolicy allows cdn.example.com");
            }
        } finally {
            hostField.set(null, originalHost);
        }
    }

    private static String repr(String s) {
        if (s == null) return "<null>";
        return s.replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r").replace("\0", "\\0");
    }
}
