package ha.chi.neo.ui.net;

import ha.chi.neo.ui.model.CapsModels;
import ha.chi.neo.ui.model.EnergyModels;
import ha.chi.neo.ui.model.ExtCoreModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.ProjectModels;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.UnknownBlock;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 并行网络扇出与次级页并发拉取回归测试：
 * 1. 验证真实并行重叠（CountDownLatch 并发屏障 + 真实本地 HTTP 回环服务器 + 墙钟耗时显著低于串行之和）；
 * 2. 验证确定性输出排序（后项先完成时输出顺序仍严格等于输入顺序）；
 * 3. 验证部分失败隔离（单项抛异常或 HTTP 500 不污染/不打翻其余成功项，Error 正常透传）；
 * 4. 验证中断/取消安全（预中断立即回退、运行中中断立即 Future.cancel(true) 并恢复中断标记、嵌套扇出不死锁）；
 * 5. 验证所有次级页客户端并行包（NativeUsageClient / NativeExtClient / NativePagesClient / NativeDrawerClient / SettingsCoreClient）与页面接线。
 */
public final class ParallelNetClientsTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static String readRepoFile(String rel) throws IOException {
        Path root = Paths.get(System.getProperty("repo.root", ".")).toAbsolutePath().normalize();
        return Files.readString(root.resolve(rel), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        testPoolIsBoundedDaemonWithCoreTimeout();
        testParallelBarrierAndSpeedup();
        testDeterministicOrderUnderReverseCompletion();
        testPartialFailureIsolationAndErrorPropagation();
        testInterruptAndCancellationSafety();
        testNestedFanoutDoesNotDeadlock();
        testUsageOverviewRealHttpParallelOrderAndPartialFailure();
        testUsageEnergyPairParallelAndReuse();
        testExtClientParallelModulesAndComponents();
        testPagesDrawerAndSettingsBundlesParallel();
        testSecondaryPageWiringContracts();
        testNativeSseClientStreamDecodingAndCursorReset();
        System.out.println("PASS ParallelNetClientsTest (" + checks + " assertions)");
    }

    private static void testPoolIsBoundedDaemonWithCoreTimeout() throws Exception {
        check(ParallelNet.SHARED_MAX_WORKERS == 4, "shared fan-out pool is bounded to 4 workers");
        ExecutorService custom = ParallelNet.newBoundedDaemonPool("test-bounded-pool", 3);
        try {
            check(custom instanceof ThreadPoolExecutor tpe
                    && tpe.getMaximumPoolSize() == 3
                    && tpe.allowsCoreThreadTimeOut(),
                "newBoundedDaemonPool configures bounded size and allowCoreThreadTimeOut(true)");
            AtomicBoolean isDaemon = new AtomicBoolean(false);
            CountDownLatch ran = new CountDownLatch(1);
            custom.execute(() -> {
                isDaemon.set(Thread.currentThread().isDaemon());
                ran.countDown();
            });
            check(ran.await(2, TimeUnit.SECONDS) && isDaemon.get(),
                "newBoundedDaemonPool creates daemon threads so JVM tests never hang");
        } finally {
            custom.shutdownNow();
        }
    }

    private static void testParallelBarrierAndSpeedup() {
        List<Integer> items = List.of(0, 1, 2, 3);
        CountDownLatch allEntered = new CountDownLatch(4);
        long t0 = System.nanoTime();
        List<String> out = ParallelNet.mapOrdered(items, idx -> {
            allEntered.countDown();
            try {
                // Only passes if all 4 items actually enter concurrently!
                if (!allEntered.await(2, TimeUnit.SECONDS)) return "SERIAL_TIMEOUT_" + idx;
                Thread.sleep(100);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return "INT_" + idx;
            }
            return "ok-" + idx;
        }, idx -> "fb-" + idx);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        check(out.equals(List.of("ok-0", "ok-1", "ok-2", "ok-3")),
            "4-way mapOrdered enters concurrently (passes 4-party barrier) and preserves order: " + out);
        check(elapsedMs < 350,
            "4 x 100ms parallel tasks finished in " + elapsedMs + "ms (< 350ms vs 400ms serial)");
    }

    private static void testDeterministicOrderUnderReverseCompletion() {
        List<String> items = List.of("first", "second", "third", "fourth", "fifth");
        int[] delaysMs = { 220, 160, 110, 60, 10 };
        List<String> completionOrder = Collections.synchronizedList(new ArrayList<>());

        List<String> results = ParallelNet.mapOrdered(items, name -> {
            int idx = items.indexOf(name);
            try { Thread.sleep(delaysMs[idx]); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); return "int:" + name; }
            completionOrder.add(name);
            return "val:" + name;
        }, name -> "err:" + name);

        check(results.equals(List.of("val:first", "val:second", "val:third", "val:fourth", "val:fifth")),
            "mapOrdered strictly preserves input order despite out-of-order completion: " + results);
        check(!"first".equals(completionOrder.get(0)),
            "later items actually completed before 'first': completionOrder=" + completionOrder);
    }

    private static void testPartialFailureIsolationAndErrorPropagation() {
        var p1 = ParallelNet.pair(
            () -> { throw new IllegalStateException("boom-1"); }, () -> "fb-1",
            () -> "ok-2", () -> "fb-2");
        check("fb-1".equals(p1.first()) && "ok-2".equals(p1.second()),
            "pair isolates first-task RuntimeException");

        var p2 = ParallelNet.pair(
            () -> "ok-1", () -> "fb-1",
            () -> { throw new IllegalArgumentException("boom-2"); }, () -> "fb-2");
        check("ok-1".equals(p2.first()) && "fb-2".equals(p2.second()),
            "pair isolates second-task RuntimeException");

        var tri = ParallelNet.triple(
            () -> "A", () -> "fbA",
            () -> { throw new RuntimeException("boom-B"); }, () -> "fbB",
            () -> "C", () -> "fbC");
        check("A".equals(tri.first()) && "fbB".equals(tri.second()) && "C".equals(tri.third()),
            "triple isolates middle-task RuntimeException");

        List<String> mapped = ParallelNet.mapOrdered(List.of("k0", "k1", "k2", "k3", "k4"), k -> {
            if ("k0".equals(k) || "k2".equals(k)) throw new RuntimeException("fail-" + k);
            return "ok:" + k;
        }, k -> "fb:" + k);
        check(mapped.equals(List.of("fb:k0", "ok:k1", "fb:k2", "ok:k3", "ok:k4")),
            "mapOrdered isolates per-item failures while preserving order and successful siblings");

        boolean errorPropagated = false;
        try {
            ParallelNet.pair(() -> "ok", () -> "fb", () -> { throw new AssertionError("fatal"); }, () -> "fb2");
        } catch (AssertionError expected) {
            errorPropagated = "fatal".equals(expected.getMessage());
        }
        check(errorPropagated, "Fatal Error in worker is rethrown instead of silently swallowed");
    }

    private static void testInterruptAndCancellationSafety() throws Exception {
        // 1. Pre-interrupted thread returns fallbacks immediately without invoking tasks
        AtomicInteger invoked = new AtomicInteger(0);
        Thread.currentThread().interrupt();
        try {
            var p = ParallelNet.pair(
                () -> { invoked.incrementAndGet(); return "a"; }, () -> "fbA",
                () -> { invoked.incrementAndGet(); return "b"; }, () -> "fbB");
            check(Thread.currentThread().isInterrupted(), "pre-interrupted flag preserved");
            check("fbA".equals(p.first()) && "fbB".equals(p.second()) && invoked.get() == 0,
                "pre-interrupted pair skips tasks and returns fallbacks");
        } finally {
            Thread.interrupted(); // clear test thread interrupt flag
        }

        // 2. Mid-flight interrupt cancels worker futures with cancel(true) and restores interrupt flag
        CountDownLatch workerStarted = new CountDownLatch(2);
        CountDownLatch workerInterrupted = new CountDownLatch(2);
        AtomicBoolean callerInterruptPreserved = new AtomicBoolean(false);
        CountDownLatch callerDone = new CountDownLatch(1);
        List<String>[] callerResult = new List[1];

        Thread caller = new Thread(() -> {
            callerResult[0] = ParallelNet.mapOrdered(List.of("c0", "w1", "w2"), id -> {
                if ("c0".equals(id)) {
                    try { workerStarted.await(2, TimeUnit.SECONDS); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); return "int-c0"; }
                    return "done-c0";
                }
                workerStarted.countDown();
                try {
                    Thread.sleep(10_000);
                    return "never-" + id;
                } catch (InterruptedException ie) {
                    workerInterrupted.countDown();
                    Thread.currentThread().interrupt();
                    return "int-" + id;
                }
            }, id -> "fb-" + id);
            callerInterruptPreserved.set(Thread.currentThread().isInterrupted());
            callerDone.countDown();
        }, "test-interrupt-caller");
        caller.setDaemon(true);
        caller.start();

        check(workerStarted.await(2, TimeUnit.SECONDS), "worker subtasks started before interrupt");
        Thread.sleep(30);
        caller.interrupt();
        check(callerDone.await(2, TimeUnit.SECONDS), "interrupted caller returned promptly instead of hanging");
        check(callerInterruptPreserved.get(), "caller thread interrupt status restored after InterruptedException");
        check(workerInterrupted.await(2, TimeUnit.SECONDS), "in-flight worker futures received cancel(true) interrupt");
        check(callerResult[0] != null && callerResult[0].size() == 3
                && "fb-w1".equals(callerResult[0].get(1)) && "fb-w2".equals(callerResult[0].get(2)),
            "cancelled slots receive fallback values cleanly: " + callerResult[0]);
    }

    private static void testNestedFanoutDoesNotDeadlock() throws Exception {
        // Fill all 4 shared workers simultaneously with tasks that themselves invoke ParallelNet.mapOrdered
        CountDownLatch done = new CountDownLatch(1);
        List<List<Integer>>[] holder = new List[1];
        Thread t = new Thread(() -> {
            holder[0] = ParallelNet.mapOrdered(List.of(1, 2, 3, 4, 5), outer ->
                ParallelNet.mapOrdered(List.of(10, 20, 30), inner -> outer * inner, inner -> -1),
                outer -> List.of());
            done.countDown();
        }, "test-nested-fanout");
        t.setDaemon(true);
        t.start();
        check(done.await(3, TimeUnit.SECONDS), "nested fan-out completes without pool-starvation deadlock");
        check(holder[0] != null && holder[0].size() == 5
                && holder[0].get(0).equals(List.of(10, 20, 30))
                && holder[0].get(4).equals(List.of(50, 100, 150)),
            "nested fan-out produces exact ordered results");
    }

    /** 真实回环 HTTP 服务器测试 NativeUsageClient.fetchAccountOverviewWith 并发加速、严格保序与部分失败隔离。 */
    private static void testUsageOverviewRealHttpParallelOrderAndPartialFailure() throws Exception {
        AtomicInteger activeReqs = new AtomicInteger(0);
        AtomicInteger maxConcurrent = new AtomicInteger(0);
        List<String> billingFinishedOrder = Collections.synchronizedList(new ArrayList<>());

        try (LocalTestHttpServer server = new LocalTestHttpServer(path -> {
            int cur = activeReqs.incrementAndGet();
            maxConcurrent.accumulateAndGet(cur, Math::max);
            try {
                if ("/api/status".equals(path)) {
                    sleepQuiet(80);
                    return LocalTestHttpServer.ok("{\"provider\":\"active_key\",\"providerLabel\":\"Active\",\"keyMode\":\"key\",\"model\":\"m-1\"}");
                }
                if ("/api/providers".equals(path)) {
                    sleepQuiet(80);
                    return LocalTestHttpServer.ok("{\"active\":\"active_key\",\"providers\":["
                        + "{\"id\":\"active_key\",\"label\":\"Active\",\"login\":false,\"hasKey\":true,\"active\":true},"
                        + "{\"id\":\"claude_login\",\"label\":\"Claude\",\"login\":true,\"hasKey\":false,\"active\":false},"
                        + "{\"id\":\"p_slow\",\"label\":\"Slow\",\"login\":false,\"hasKey\":true,\"active\":false},"
                        + "{\"id\":\"p_mid\",\"label\":\"Mid\",\"login\":false,\"hasKey\":true,\"active\":false},"
                        + "{\"id\":\"p_fail\",\"label\":\"Fail\",\"login\":false,\"hasKey\":true,\"active\":false},"
                        + "{\"id\":\"p_fast\",\"label\":\"Fast\",\"login\":false,\"hasKey\":true,\"active\":false}"
                        + "]}");
                }
                if (path.startsWith("/api/login/status")) {
                    sleepQuiet(90);
                    return LocalTestHttpServer.ok("{\"loggedIn\":true,\"email\":\"u@test.dev\"}");
                }
                if (path.startsWith("/api/billing?id=")) {
                    String id = path.substring("/api/billing?id=".length()).split("&")[0];
                    switch (id) {
                        case "active_key" -> { sleepQuiet(100); billingFinishedOrder.add(id); return LocalTestHttpServer.ok("{\"id\":\"active_key\",\"tokOld\":{\"in\":100,\"out\":10,\"cache\":0}}"); }
                        case "p_slow" -> { sleepQuiet(220); billingFinishedOrder.add(id); return LocalTestHttpServer.ok("{\"id\":\"p_slow\",\"tokOld\":{\"in\":111,\"out\":1,\"cache\":0}}"); }
                        case "p_mid" -> { sleepQuiet(140); billingFinishedOrder.add(id); return LocalTestHttpServer.ok("{\"id\":\"p_mid\",\"tokOld\":{\"in\":222,\"out\":2,\"cache\":0}}"); }
                        case "p_fail" -> { sleepQuiet(60); billingFinishedOrder.add(id); return LocalTestHttpServer.err(500, "{\"error\":\"upstream down\"}"); }
                        case "p_fast" -> { sleepQuiet(15); billingFinishedOrder.add(id); return LocalTestHttpServer.ok("{\"id\":\"p_fast\",\"tokOld\":{\"in\":444,\"out\":4,\"cache\":0}}"); }
                        default -> { return LocalTestHttpServer.err(404, "{\"error\":\"unknown\"}"); }
                    }
                }
                return LocalTestHttpServer.err(404, "{\"error\":\"not found\"}");
            } finally {
                activeReqs.decrementAndGet();
            }
        })) {
            NativeUsageClient.OverviewFetcher httpFetcher = new NativeUsageClient.OverviewFetcher() {
                @Override public NativeUsageClient.StatusResult fetchServerStatus() {
                    var r = server.get("/api/status");
                    return r.ok() ? NativeUsageClient.parseServerStatusBody(r.body())
                        : new NativeUsageClient.StatusResult(false, null, "HTTP " + r.code());
                }
                @Override public NativeUsageClient.ProvidersResult fetchProviders() {
                    var r = server.get("/api/providers");
                    return r.ok() ? NativeUsageClient.parseProvidersBody(r.body())
                        : new NativeUsageClient.ProvidersResult(false, "", List.of(), "HTTP " + r.code());
                }
                @Override public NativeUsageClient.LoginStatusResult fetchQuota(boolean force) {
                    var r = server.get(force ? "/api/login/status?refresh=quota" : "/api/login/status");
                    return r.ok() ? NativeUsageClient.parseLoginStatusBody(r.body())
                        : new NativeUsageClient.LoginStatusResult(false, null, "HTTP " + r.code());
                }
                @Override public NativeUsageClient.BillingResult fetchBilling(String pid, boolean force) {
                    var r = server.get("/api/billing?id=" + pid + (force ? "&refresh=1" : ""));
                    return r.ok() ? NativeUsageClient.parseBillingBody(r.body(), TimeZone.getTimeZone("UTC"))
                        : new NativeUsageClient.BillingResult(false, null, "HTTP " + r.code());
                }
            };

            long t0 = System.nanoTime();
            NativeUsageClient.AccountOverviewResult res =
                NativeUsageClient.fetchAccountOverviewWith(httpFetcher, false, true, null);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            // Serial sum would be 80+80 + 100+90+220+140+60+15 = 785ms; parallel should be ~300-450ms and maxConcurrent >= 3
            check(res.ok() && res.overview() != null, "real-HTTP overview succeeds");
            check(maxConcurrent.get() >= 3,
                "real-HTTP overview overlaps requests concurrently (maxConcurrent=" + maxConcurrent.get() + ")");
            check(elapsedMs < 650,
                "real-HTTP overview completed faster than serial sum (" + elapsedMs + "ms vs 785ms serial)");

            var ov = res.overview();
            check(ov.activeProvider() != null && "active_key".equals(ov.activeProvider().id())
                    && ov.activeBilling() != null && ov.activeBilling().totalIn() == 100L,
                "active provider billing intact");

            List<NativeUsageClient.OtherProviderState> others = ov.others();
            List<String> ids = new ArrayList<>();
            for (var o : others) ids.add(o.provider().id());
            check(ids.equals(List.of("claude_login", "p_slow", "p_mid", "p_fail", "p_fast")),
                "others strictly preserves input provider order despite p_fast finishing before p_slow: " + ids);
            check(others.get(0).loginStatus() != null && others.get(0).loginStatus().loggedIn(),
                "other login provider populated concurrently");
            check(others.get(1).billing() != null && others.get(1).billing().totalIn() == 111L,
                "p_slow billing intact");
            check(others.get(2).billing() != null && others.get(2).billing().totalIn() == 222L,
                "p_mid billing intact");
            check(others.get(3).billing() == null,
                "p_fail HTTP 500 isolated to billing=null without breaking siblings");
            check(others.get(4).billing() != null && others.get(4).billing().totalIn() == 444L,
                "p_fast billing intact");
            check(billingFinishedOrder.indexOf("p_fast") < billingFinishedOrder.indexOf("p_slow"),
                "p_fast genuinely finished before p_slow on the wire: " + billingFinishedOrder);
        }
    }

    private static void testUsageEnergyPairParallelAndReuse() {
        CountDownLatch bothEntered = new CountDownLatch(2);
        var pair = NativeUsageClient.fetchEnergyPairWith(v -> {
            bothEntered.countDown();
            try { check(bothEntered.await(2, TimeUnit.SECONDS), "energy day & week overlap"); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            return new NativeUsageClient.EnergyResult(true, null, v);
        }, true, true, EnergyModels.VIEW_WEEK, null);
        check(pair.today().ok() && EnergyModels.VIEW_DAY.equals(pair.today().error())
                && pair.detail().ok() && EnergyModels.VIEW_WEEK.equals(pair.detail().error()),
            "fetchEnergyPair runs day & week concurrently and preserves slot mapping");

        AtomicInteger dayCalls = new AtomicInteger(0);
        var reused = NativeUsageClient.fetchEnergyPairWith(v -> {
            dayCalls.incrementAndGet();
            return new NativeUsageClient.EnergyResult(true, null, v);
        }, true, true, EnergyModels.VIEW_DAY, null);
        check(dayCalls.get() == 1 && reused.today() == reused.detail(),
            "fetchEnergyPair reuses single day fetch when detail view is also day");
    }

    private static void testExtClientParallelModulesAndComponents() {
        CountDownLatch modBarrier = new CountDownLatch(2);
        NativeExtClient.ModulesResult mr = NativeExtClient.fetchModulesWith(
            () -> {
                modBarrier.countDown();
                try { check(modBarrier.await(2, TimeUnit.SECONDS), "modules + ext/off overlap"); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                return new DevBridgeClient.FetchResult(true, 200, "{\"modules\":[]}", "", "");
            },
            () -> {
                modBarrier.countDown();
                try { check(modBarrier.await(2, TimeUnit.SECONDS), "ext/off + modules overlap"); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                return new ExtCoreModels.ExtOffState(Set.of(), Set.of("m1"));
            },
            null);
        check(mr.ok() && mr.off().mod().contains("m1"), "fetchModulesWith runs in parallel and returns both payloads");

        // Partial failure: ext/off throws -> modules still succeed with ExtOffState.EMPTY & offOk=false (M10)
        NativeExtClient.ModulesResult mrPartial = NativeExtClient.fetchModulesWith(
            () -> new DevBridgeClient.FetchResult(true, 200, "{\"modules\":[]}", "", ""),
            () -> { throw new RuntimeException("ext/off unavailable"); },
            null);
        check(mrPartial.ok() && mrPartial.off() == ExtCoreModels.ExtOffState.EMPTY && !mrPartial.offOk(),
            "fetchModulesWith isolates ext/off failure and marks offOk=false");
        NativeExtClient.ComponentsResult crPartialOff = NativeExtClient.fetchComponentsStrict(
            () -> new DevBridgeClient.FetchResult(true, 200, "{\"items\":[]}", "", ""),
            () -> new NativeExtClient.ExtOffFetchResult(false, ExtCoreModels.ExtOffState.EMPTY, "off timeout"),
            null);
        check(crPartialOff.ok() && !crPartialOff.offOk() && "off timeout".equals(crPartialOff.offError()),
            "fetchComponentsStrict exposes ext/off failure instead of silently treating as all-enabled");

        CountDownLatch compBarrier = new CountDownLatch(2);
        NativeExtClient.ComponentsResult cr = NativeExtClient.fetchComponentsWith(
            () -> {
                compBarrier.countDown();
                try { check(compBarrier.await(2, TimeUnit.SECONDS), "components + ext/off overlap"); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                return new DevBridgeClient.FetchResult(true, 200, "{\"items\":[]}", "", "");
            },
            () -> {
                compBarrier.countDown();
                try { check(compBarrier.await(2, TimeUnit.SECONDS), "ext/off + components overlap"); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                return new ExtCoreModels.ExtOffState(Set.of("c1"), Set.of());
            },
            null);
        check(cr.ok() && cr.off().comp().contains("c1"), "fetchComponentsWith runs in parallel and returns both payloads");

        // Primary failure returns ok=false with ExtOffState.EMPTY
        NativeExtClient.ComponentsResult crFail = NativeExtClient.fetchComponentsWith(
            () -> new DevBridgeClient.FetchResult(false, 502, "", "", "gw err"),
            () -> new ExtCoreModels.ExtOffState(Set.of("c1"), Set.of()),
            null);
        check(!crFail.ok() && crFail.off() == ExtCoreModels.ExtOffState.EMPTY && "gw err".equals(crFail.error()),
            "fetchComponentsWith preserves failure contract when primary fails");
    }

    private static void testPagesDrawerAndSettingsBundlesParallel() {
        // 1. ExtCapabilitiesSection bundle (2-way)
        CountDownLatch capsBarrier = new CountDownLatch(2);
        var capsBundle = NativePagesClient.fetchCapabilitiesAndPermWith(
            () -> { capsBarrier.countDown(); awaitLatch(capsBarrier); return new NativePagesClient.CapsResult(true, CapsModels.CapsData.EMPTY, ""); },
            () -> { capsBarrier.countDown(); awaitLatch(capsBarrier); throw new RuntimeException("perm err"); },
            null);
        check(capsBundle.caps().ok() && !capsBundle.perm().ok(),
            "fetchCapabilitiesAndPermWith runs concurrently and isolates perm failure");

        // 2. ProjectsPageView detail + instr bundle (2-way)
        CountDownLatch projBarrier = new CountDownLatch(2);
        ProjectModels.ProjectDetail stubDetail = new ProjectModels.ProjectDetail(
            new ProjectModels.ProjectSummary("p1", "Demo", "/ws/demo", "", "", "", "", "", 0L, true, 0, 0L, 0),
            List.of(), List.of(), List.of(), "", List.of());
        ProjectModels.ProjectInstr stubInstr = new ProjectModels.ProjectInstr("# rules", "/ws/demo/CLAUDE.md", true, "");
        var projOk = NativePagesClient.fetchProjectDetailBundleWith(
            () -> { projBarrier.countDown(); awaitLatch(projBarrier); return new NativePagesClient.ProjectDetailResult(true, stubDetail, ""); },
            () -> { projBarrier.countDown(); awaitLatch(projBarrier); return new NativePagesClient.ProjectInstrResult(true, stubInstr, ""); },
            null);
        check(projOk.detail().ok() && projOk.instr() != null && projOk.instr().ok(),
            "fetchProjectDetailBundleWith fetches detail & instr concurrently");

        var projFail = NativePagesClient.fetchProjectDetailBundleWith(
            () -> new NativePagesClient.ProjectDetailResult(false, null, "404"),
            () -> new NativePagesClient.ProjectInstrResult(true, stubInstr, ""),
            null);
        check(!projFail.detail().ok() && projFail.instr() == null,
            "fetchProjectDetailBundleWith drops instr when detail fails");

        // 3. RunSettingsPane bundle (3-way!)
        CountDownLatch runBarrier = new CountDownLatch(3);
        var runBundle = SettingsCoreClient.fetchRunPaneBundleWith(
            () -> { runBarrier.countDown(); awaitLatch(runBarrier); return SettingsCoreClient.parseSettingsBody("{\"maxParallel\":3}"); },
            () -> { runBarrier.countDown(); awaitLatch(runBarrier); throw new RuntimeException("exec-mode err"); },
            () -> { runBarrier.countDown(); awaitLatch(runBarrier); return SettingsCoreClient.parsePrivStatusBody("{\"ok\":true,\"state\":\"ok\"}"); },
            null);
        check(runBundle.settings().ok() && !runBundle.execMode().ok() && runBundle.privStatus().ok(),
            "fetchRunPaneBundleWith runs all 3 calls concurrently and isolates middle failure");

        // 4. GeneralSettingsPane bundle (2-way)
        CountDownLatch genBarrier = new CountDownLatch(2);
        var genBundle = SettingsCoreClient.fetchGeneralPaneBundleWith(
            () -> { genBarrier.countDown(); awaitLatch(genBarrier); return new SettingsCoreClient.FontsResult(true, SettingsDeviceModels.UserFontList.EMPTY, ""); },
            () -> { genBarrier.countDown(); awaitLatch(genBarrier); return new SettingsCoreClient.UiPrefsResult(true, Map.of("skin", "paper"), ""); },
            null);
        check(genBundle.fonts().ok() && genBundle.uiPrefs().ok() && "paper".equals(genBundle.uiPrefs().prefs().get("skin")),
            "fetchGeneralPaneBundleWith runs fonts + uiPrefs concurrently");
    }

    private static void testSecondaryPageWiringContracts() throws IOException {
        check(readRepoFile("android/java/ha/chi/neo/ui/pages/ExtCapabilitiesSection.java").contains("NativePagesClient.fetchCapabilitiesAndPerm("),
            "ExtCapabilitiesSection wires parallel fetchCapabilitiesAndPerm");
        check(readRepoFile("android/java/ha/chi/neo/ui/pages/ProjectsPageView.java").contains("NativePagesClient.fetchProjectDetailBundle("),
            "ProjectsPageView wires parallel fetchProjectDetailBundle");
        check(readRepoFile("android/java/ha/chi/neo/ui/pages/SessionsPageView.java").contains("NativeDrawerClient.fetchProjects("),
            "SessionsPageView wires fetchProjects");
        check(readRepoFile("android/java/ha/chi/neo/ui/pages/UsagePageView.java").contains("NativeUsageClient.fetchEnergyPair("),
            "UsagePageView wires parallel fetchEnergyPair");
        check(readRepoFile("android/java/ha/chi/neo/ui/settings/RunSettingsPane.java").contains("SettingsCoreClient.fetchRunPaneBundle("),
            "RunSettingsPane wires 3-way parallel fetchRunPaneBundle");
        check(readRepoFile("android/java/ha/chi/neo/ui/settings/GeneralSettingsPane.java").contains("SettingsCoreClient.fetchGeneralPaneBundle("),
            "GeneralSettingsPane wires parallel fetchGeneralPaneBundle");
        check(readRepoFile("android/java/ha/chi/neo/ui/settings/BehaviorSettingsPane.java").contains("ParallelNet.pair("),
            "BehaviorSettingsPane wires parallel settings + runtime status");
        check(readRepoFile("android/java/ha/chi/neo/ui/settings/UpdateSettingsPane.java").contains("ParallelNet.pair("),
            "UpdateSettingsPane wires parallel update status + settings");
        check(readRepoFile("android/java/ha/chi/neo/ui/settings/DeviceSettingsPane.java").contains("ParallelNet.newBoundedDaemonPool("),
            "DeviceSettingsPane statusIo uses bounded multi-thread daemon pool");
        check(readRepoFile("android/java/ha/chi/neo/ui/shell/NativeSessionMetaSync.java").contains("ParallelNet.pair("),
            "NativeSessionMetaSync wires parallel session-model + models catalog");
        check(readRepoFile("android/java/ha/chi/neo/ui/shell/NativeUiSyncHelper.java").contains("ParallelNet.triple("),
            "NativeUiSyncHelper wires 3-way parallel ui + account + update refresh");
        check(readRepoFile("android/java/ha/chi/neo/ui/shell/NativeWelcomeHelper.java").contains("ParallelNet.pair("),
            "NativeWelcomeHelper wires parallel modelReady + notices refresh");
    }

    private static void awaitLatch(CountDownLatch latch) {
        try { check(latch.await(2, TimeUnit.SECONDS), "parallel barrier timed out (would indicate serial execution)"); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw new AssertionError(ie); }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    /** 零外部依赖的极简多线程回环 HTTP 测试桩，验证真实并发连接重叠与 HTTP 500 隔离。 */
    private static final class LocalTestHttpServer implements AutoCloseable {
        @FunctionalInterface interface Handler { HttpResp handle(String path); }
        record HttpResp(int code, String body) { boolean ok() { return code >= 200 && code < 300; } }
        static HttpResp ok(String body) { return new HttpResp(200, body); }
        static HttpResp err(int code, String body) { return new HttpResp(code, body); }

        private final ServerSocket ss;
        private final ExecutorService workers = ParallelNet.newBoundedDaemonPool("test-http-srv", 8);
        private volatile boolean closed;

        LocalTestHttpServer(Handler handler) throws IOException {
            ss = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
            Thread accept = new Thread(() -> {
                while (!closed) {
                    try {
                        Socket s = ss.accept();
                        workers.execute(() -> serve(s, handler));
                    } catch (IOException ignored) { /* server socket closed on teardown */ }
                }
            }, "test-http-accept");
            accept.setDaemon(true);
            accept.start();
        }

        private void serve(Socket s, Handler handler) {
            try (Socket sock = s) {
                sock.setSoTimeout(3000);
                BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                String reqLine = br.readLine();
                if (reqLine == null) return;
                String[] parts = reqLine.split(" ");
                String path = parts.length >= 2 ? parts[1] : "/";
                for (String line; (line = br.readLine()) != null && !line.isEmpty(); ) { /* drain headers */ }
                HttpResp resp = handler.handle(path);
                byte[] body = resp.body().getBytes(StandardCharsets.UTF_8);
                String head = "HTTP/1.1 " + resp.code() + " " + (resp.ok() ? "OK" : "ERR") + "\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n\r\n";
                OutputStream out = sock.getOutputStream();
                out.write(head.getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
            } catch (IOException ignored) { /* client closed connection */ }
        }

        HttpResp get(String path) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL("http://127.0.0.1:" + ss.getLocalPort() + path).openConnection(Proxy.NO_PROXY);
                conn.setConnectTimeout(2000);
                conn.setReadTimeout(3000);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                var in = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                byte[] bytes = in == null ? new byte[0] : in.readAllBytes();
                return new HttpResp(code, new String(bytes, StandardCharsets.UTF_8));
            } catch (IOException e) {
                return new HttpResp(0, "");
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        @Override public void close() throws IOException {
            closed = true;
            ss.close();
            workers.shutdownNow();
        }
    }

    private static void testNativeSseClientStreamDecodingAndCursorReset() {
        List<NativeStreamEvent> delivered = new ArrayList<>();
        List<String> connectLog = new ArrayList<>();
        AtomicBoolean failOnNextEvent = new AtomicBoolean(false);
        NativeSseClient client = new NativeSseClient(null, "s-r124", "boot1.10", "run-skip", new NativeSseClient.Listener() {
            @Override public void onConnected(boolean resumed) {
                connectLog.add("connected:" + resumed);
            }
            @Override public void onConnected(boolean resumed, boolean sentSinceCursor) {
                connectLog.add("connected:" + resumed + ":" + sentSinceCursor);
            }
            @Override public void onDisconnected(String reason) {
                connectLog.add("disconnected:" + reason);
            }
            @Override public void onEvent(NativeStreamEvent event) {
                if (failOnNextEvent.getAndSet(false)) throw new IllegalStateException("simulated listener crash");
                delivered.add(event);
            }
        });

        // 1) 无 ID 的 resume=true hello 保留 initialSince/skipRunId，避免断流丢续传游标
        client.markAttemptSentSinceForTest(true);
        boolean[] healthy = { false };
        check(client.dispatchFrame("", "{\"type\":\"hello\",\"boot\":\"boot1\",\"cid\":\"c1\",\"busSeq\":10,\"schemaEpoch\":1,\"resume\":true}", healthy),
            "R-124 resume hello without id succeeds");
        check(healthy[0], "R-124 healthy frame marked on hello");
        check("boot1.10".equals(client.initialSince()) && "run-skip".equals(client.skipRunId())
            && "boot1.10".equals(client.effectiveSinceToken()) && "run-skip".equals(client.effectiveSkipRunId()),
            "R-124 resume hello without id preserves initialSince/skipRunId");
        check(connectLog.size() == 1 && "connected:true:true".equals(connectLog.get(0)),
            "R-124 hello invokes onConnected(resumed=true, sentSinceCursor=true)");

        // 2) 含未知块的合法 patch_blocks 走 StreamEventCodec 正常降级为 UnknownBlock 并推进 lastEventId、清 initialSince
        healthy[0] = false;
        String patchWithUnknown = "{\"type\":\"patch_blocks\",\"sessionId\":\"s-r124\",\"runId\":\"r1\",\"msgId\":\"m1\",\"schemaEpoch\":1,"
            + "\"fromIndex\":0,\"deleteCount\":0,\"blocks\":[{\"type\":\"future_widget_r124\",\"blockId\":\"u1\",\"msgId\":\"m1\",\"title\":\"未来卡片\"}]}";
        check(client.dispatchFrame("boot1.11", patchWithUnknown, healthy),
            "R-124 valid patch_blocks with unknown block succeeds");
        check(healthy[0] && "boot1.11".equals(client.lastEventId()) && client.initialSince().isEmpty() && client.skipRunId().isEmpty()
            && "boot1.11".equals(client.effectiveSinceToken()) && client.effectiveSkipRunId().isEmpty(),
            "R-124 valid patch_blocks advances lastEventId and clears initialSince/skipRunId");
        check(delivered.get(delivered.size() - 1) instanceof NativeStreamEvent.PatchBlocks pb
            && pb.blocks().size() == 1 && pb.blocks().get(0) instanceof UnknownBlock ub
            && "future_widget_r124".equals(ub.rawType()) && "未来卡片".equals(ub.fallbackPlainText()),
            "R-124 NativeSseClient delivers degraded UnknownBlock from StreamEventCodec");

        // 3) 未知事件类型解码为 Heartbeat 并正常推进游标
        check(client.dispatchFrame("boot1.12", "{\"type\":\"future_signal_r124\",\"v\":1}", healthy),
            "R-124 unknown event succeeds as Heartbeat");
        check("boot1.12".equals(client.lastEventId())
            && delivered.get(delivered.size() - 1) instanceof NativeStreamEvent.Heartbeat hb
            && "future_signal_r124".equals(hb.rawType()),
            "R-124 unknown event delivers Heartbeat and advances cursor");

        // 4) 坏补丁严格失效：返回 false（触发断流重连）、不投递给 listener、彻底清空游标以强制快照重同步
        int deliveredBeforeBad = delivered.size();
        healthy[0] = false;
        String badPatch = "{\"type\":\"patch_blocks\",\"sessionId\":\"s-r124\",\"runId\":\"r1\",\"msgId\":\"m1\",\"schemaEpoch\":1,"
            + "\"fromIndex\":0,\"deleteCount\":0,\"blocks\":[{\"type\":\"paragraph\",\"blockId\":\"b1\",\"msgId\":\"wrong_msg\",\"text\":\"x\"}]}";
        check(!client.dispatchFrame("boot1.13", badPatch, healthy),
            "R-124 malformed patch_blocks must fail frame dispatch to trigger reconnect");
        check(!healthy[0] && delivered.size() == deliveredBeforeBad,
            "R-124 malformed patch_blocks must not mark healthy or notify listener");
        check(client.lastEventId().isEmpty() && client.initialSince().isEmpty() && client.skipRunId().isEmpty()
            && client.effectiveSinceToken().isEmpty(),
            "R-124 malformed patch_blocks must clear lastEventId/initialSince/skipRunId for clean resync");

        // 5) 非法 JSON 与非续传 hello + listener 异常也会清游标触发重连
        NativeSseClient client2 = new NativeSseClient(null, "s-r124", "boot1.20", "run-skip2", new NativeSseClient.Listener() {
            @Override public void onConnected(boolean resumed) {}
            @Override public void onDisconnected(String reason) {}
            @Override public void onEvent(NativeStreamEvent event) {
                if (failOnNextEvent.getAndSet(false)) throw new RuntimeException("boom");
                delivered.add(event);
            }
        });
        check(client2.dispatchFrame("", "{\"type\":\"hello\",\"boot\":\"boot2\",\"cid\":\"c2\",\"busSeq\":1,\"schemaEpoch\":1,\"resume\":false}", healthy),
            "R-124 non-resume hello succeeds");
        check(client2.initialSince().isEmpty() && client2.skipRunId().isEmpty(),
            "R-124 non-resume hello clears initialSince/skipRunId");
        check(client2.dispatchFrame("boot2.2", "{\"type\":\"sync\",\"schemaEpoch\":1}", healthy),
            "R-124 sync advances cursor to boot2.2");
        check("boot2.2".equals(client2.lastEventId()), "R-124 cursor is boot2.2 before listener crash");
        failOnNextEvent.set(true);
        check(!client2.dispatchFrame("boot2.3", "{\"type\":\"sync\",\"schemaEpoch\":1}", healthy),
            "R-124 listener exception aborts frame dispatch");
        check(client2.lastEventId().isEmpty() && client2.effectiveSinceToken().isEmpty(),
            "R-124 listener exception resets cursor for full reconnect resync");
    }
}
