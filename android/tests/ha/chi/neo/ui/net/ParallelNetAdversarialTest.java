package ha.chi.neo.ui.net;

import ha.chi.neo.ui.model.ExtCoreModels;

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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 极端对抗性压力测试：ParallelNet 高并发乱序模糊测试 + 深层/定制池/跨池循环嵌套防死锁 +
 * 40 线程随机中断取消风暴 + 真实 TCP 回环混沌服务器（500/404/截断 JSON/空体/延迟/TCP RST）。
 */
public final class ParallelNetAdversarialTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        test500RoundFuzzingAndOrderingTorture();
        testDeepNestedFanoutDeadlockTorture();
        testCustomPoolAndCrossPoolCycleDeadlockTorture();
        testShutdownPoolDegradesInlineCleanly();
        testAggressiveInterruptAndCancellationStorm();
        testErrorPropagationCancelsSiblings();
        testLoopbackHttpChaosServerUsageAndExtClients();
        System.out.println("PASS ParallelNetAdversarialTest (" + checks + " assertions)");
    }

    /** 500 轮高并发模糊测试：覆盖 0/1/2/4/16/64 项、随机 0-8ms 乱序完成、35% 异常回退、null 项，强校验 100% 输入保序。 */
    private static void test500RoundFuzzingAndOrderingTorture() throws Exception {
        int[] sizes = { 0, 1, 2, 4, 16, 64 };
        int workerThreads = 4;
        int roundsPerThread = 125; // 4 * 125 = 500 total rounds hammering SHARED_POOL concurrently!
        CountDownLatch done = new CountDownLatch(workerThreads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger totalCompletedRounds = new AtomicInteger(0);

        for (int w = 0; w < workerThreads; w++) {
            final int wid = w;
            Thread t = new Thread(() -> {
                Random rng = new Random(0xC0FFEE_1000L + wid * 7919L);
                try {
                    for (int r = 0; r < roundsPerThread; r++) {
                        final int round = r;
                        int op = r % 3;
                        if (op == 0) {
                            // pair fuzz
                            boolean f1 = rng.nextInt(100) < 35;
                            boolean f2 = rng.nextInt(100) < 35;
                            int d1 = rng.nextInt(9), d2 = rng.nextInt(9);
                            var p = ParallelNet.pair(
                                () -> { sleepMs(d1); if (f1) throw new RuntimeException("p1"); return "A:" + wid + ":" + round; },
                                () -> "FB1:" + wid + ":" + round,
                                () -> { sleepMs(d2); if (f2) throw new IllegalStateException("p2"); return "B:" + wid + ":" + round; },
                                () -> "FB2:" + wid + ":" + round);
                            String exp1 = f1 ? ("FB1:" + wid + ":" + round) : ("A:" + wid + ":" + round);
                            String exp2 = f2 ? ("FB2:" + wid + ":" + round) : ("B:" + wid + ":" + round);
                            if (!exp1.equals(p.first()) || !exp2.equals(p.second())) {
                                throw new AssertionError("pair mismatch round " + round + ": " + p);
                            }
                        } else if (op == 1) {
                            // triple fuzz
                            boolean f1 = rng.nextInt(100) < 35;
                            boolean f2 = rng.nextInt(100) < 35;
                            boolean f3 = rng.nextInt(100) < 35;
                            int d1 = rng.nextInt(9), d2 = rng.nextInt(9), d3 = rng.nextInt(9);
                            var tri = ParallelNet.triple(
                                () -> { sleepMs(d1); if (f1) throw new RuntimeException("t1"); return 1000 + round; }, () -> -1,
                                () -> { sleepMs(d2); if (f2) throw new RuntimeException("t2"); return 2000 + round; }, () -> -2,
                                () -> { sleepMs(d3); if (f3) throw new RuntimeException("t3"); return 3000 + round; }, () -> -3);
                            int e1 = f1 ? -1 : 1000 + round;
                            int e2 = f2 ? -2 : 2000 + round;
                            int e3 = f3 ? -3 : 3000 + round;
                            if (tri.first() != e1 || tri.second() != e2 || tri.third() != e3) {
                                throw new AssertionError("triple mismatch round " + round + ": " + tri);
                            }
                        } else {
                            // mapOrdered fuzz across sizes 0, 1, 2, 4, 16, 64
                            int sz = sizes[(r / 3) % sizes.length];
                            List<Integer> items = new ArrayList<>(sz);
                            boolean[] failMask = new boolean[sz];
                            int[] delays = new int[sz];
                            for (int i = 0; i < sz; i++) {
                                items.add(i);
                                failMask[i] = rng.nextInt(100) < 35;
                                // Only sleep on small batches or sparsely on 64-item batches to keep 500 rounds fast & wildly out of order
                                delays[i] = sz <= 16 ? rng.nextInt(9) : (i % 7 == 0 ? rng.nextInt(5) : 0);
                            }
                            List<String> out = ParallelNet.mapOrdered(items, idx -> {
                                sleepMs(delays[idx]);
                                if (failMask[idx]) throw new RuntimeException("boom-" + idx);
                                return "ok:" + idx;
                            }, idx -> "fb:" + idx);
                            if (out.size() != sz) throw new AssertionError("size mismatch: " + out.size() + " vs " + sz);
                            for (int i = 0; i < sz; i++) {
                                String exp = (failMask[i] ? "fb:" : "ok:") + i;
                                if (!exp.equals(out.get(i))) {
                                    throw new AssertionError("order/value mismatch at " + i + ": got=" + out.get(i) + " exp=" + exp);
                                }
                            }
                        }
                        totalCompletedRounds.incrementAndGet();
                    }
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                } finally {
                    done.countDown();
                }
            }, "fuzz-pnet-" + w);
            t.setDaemon(true);
            t.start();
        }

        check(done.await(20, TimeUnit.SECONDS), "all 500 concurrent fuzzing rounds finished promptly");
        check(failure.get() == null, "500-round fuzzing zero ordering/isolation errors: " + failure.get());
        check(totalCompletedRounds.get() == 500, "completed exact 500 fuzz rounds: " + totalCompletedRounds.get());

        // Null-element / null-result / null-task safety
        List<String> withNulls = Arrays.asList("a", null, "c");
        List<String> nullRes = ParallelNet.mapOrdered(withNulls, s -> s == null ? null : s.toUpperCase(), s -> "fb");
        check(nullRes.size() == 3 && "A".equals(nullRes.get(0)) && nullRes.get(1) == null && "C".equals(nullRes.get(2)),
            "mapOrdered safely handles null inputs and null outputs");
        List<String> nullTaskRes = ParallelNet.mapOrdered(List.of("x", "y"), null, s -> "fb:" + s);
        check(nullTaskRes.equals(List.of("fb:x", "fb:y")), "mapOrdered safely handles null task via fallback");
    }

    /** 8 个并发外层调用者冲进 SHARED_POOL，每层 3 级嵌套（mapOrdered -> pair -> mapOrdered），断言 3s 内零死锁完成。 */
    private static void testDeepNestedFanoutDeadlockTorture() throws Exception {
        int callers = 8;
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(callers);
        AtomicReference<Throwable> err = new AtomicReference<>();

        long t0 = System.nanoTime();
        for (int c = 0; c < callers; c++) {
            final int cid = c;
            Thread t = new Thread(() -> {
                ready.countDown();
                try {
                    go.await(2, TimeUnit.SECONDS);
                    List<String> out = ParallelNet.mapOrdered(List.of(1, 2, 3, 4), a -> {
                        var pair = ParallelNet.pair(
                            () -> ParallelNet.mapOrdered(List.of(10, 20, 30), b -> cid * 1000 + a * 100 + b, b -> -1),
                            List::of,
                            () -> ParallelNet.mapOrdered(List.of(1, 2, 3), b -> a * 10 + b, b -> -1),
                            List::of);
                        return pair.first() + "|" + pair.second();
                    }, a -> "fb");
                    if (out.size() != 4 || !out.get(3).equals("[" + (cid * 1000 + 410) + ", " + (cid * 1000 + 420) + ", " + (cid * 1000 + 430) + "]|[41, 42, 43]")) {
                        throw new AssertionError("deep nested mismatch for caller " + cid + ": " + out);
                    }
                } catch (Throwable ex) {
                    err.compareAndSet(null, ex);
                } finally {
                    done.countDown();
                }
            }, "deep-nest-" + c);
            t.setDaemon(true);
            t.start();
        }

        check(ready.await(2, TimeUnit.SECONDS), "8 deep-nested callers ready");
        go.countDown();
        check(done.await(3, TimeUnit.SECONDS), "8 concurrent 3-level nested SHARED_POOL callers finished without deadlock (<3s)");
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        check(err.get() == null && ms < 3000, "deep nested fanout exact results in " + ms + "ms: " + err.get());
    }

    /** 定制 1 线程 / 2 线程有界池的深层嵌套 + 跨池循环（poolA -> poolB -> poolA）零死锁验证（直接覆盖 P2-3）。 */
    private static void testCustomPoolAndCrossPoolCycleDeadlockTorture() throws Exception {
        ExecutorService pool1 = ParallelNet.newBoundedDaemonPool("torture-1t", 1);
        ExecutorService pool2 = ParallelNet.newBoundedDaemonPool("torture-2t", 2);
        ExecutorService poolA = ParallelNet.newBoundedDaemonPool("torture-cycA", 1);
        ExecutorService poolB = ParallelNet.newBoundedDaemonPool("torture-cycB", 1);
        try {
            // 1. Single-thread custom pool: 3-level nested pair -> triple -> mapOrdered (previously 100% guaranteed deadlock!)
            CountDownLatch d1 = new CountDownLatch(1);
            AtomicReference<Throwable> e1 = new AtomicReference<>();
            Thread t1 = new Thread(() -> {
                try {
                    var res = ParallelNet.pair(pool1,
                        () -> ParallelNet.mapOrdered(pool1, List.of(1, 2, 3), x -> x * 2, x -> -1), List::of,
                        () -> ParallelNet.triple(pool1,
                            () -> "a", () -> "fa",
                            () -> ParallelNet.mapOrdered(pool1, List.of(4, 5, 6), x -> x * 3, x -> -1), List::of,
                            () -> ParallelNet.pair(pool1, () -> 7, () -> -1, () -> 8, () -> -1), () -> null),
                        () -> null);
                    if (!res.first().equals(List.of(2, 4, 6)) || !res.second().second().equals(List.of(12, 15, 18))
                            || res.second().third().second() != 8) {
                        throw new AssertionError("1-thread custom nested mismatch: " + res);
                    }
                } catch (Throwable ex) { e1.set(ex); }
                finally { d1.countDown(); }
            }, "test-custom-1t");
            t1.setDaemon(true);
            t1.start();
            check(d1.await(3, TimeUnit.SECONDS) && e1.get() == null,
                "1-thread custom pool 3-level nested fan-out completes without deadlock: " + e1.get());

            // 2. 2-thread custom pool bombarded by 6 concurrent callers each doing 2-level nested mapOrdered
            int callers = 6;
            CountDownLatch d2 = new CountDownLatch(callers);
            AtomicReference<Throwable> e2 = new AtomicReference<>();
            for (int c = 0; c < callers; c++) {
                final int cid = c;
                Thread t = new Thread(() -> {
                    try {
                        List<List<Integer>> out = ParallelNet.mapOrdered(pool2, List.of(1, 2, 3, 4),
                            a -> ParallelNet.mapOrdered(pool2, List.of(10, 20, 30), b -> cid + a * b, b -> -1),
                            a -> List.of());
                        if (out.size() != 4 || !out.get(2).equals(List.of(cid + 30, cid + 60, cid + 90))) {
                            throw new AssertionError("2-thread custom nested mismatch: " + out);
                        }
                    } catch (Throwable ex) { e2.compareAndSet(null, ex); }
                    finally { d2.countDown(); }
                }, "test-custom-2t-" + c);
                t.setDaemon(true);
                t.start();
            }
            check(d2.await(3, TimeUnit.SECONDS) && e2.get() == null,
                "2-thread custom pool under 6 concurrent nested callers completes without deadlock: " + e2.get());

            // 3. Cross-pool cycle: poolA (1t) -> poolB (1t) -> poolA (1t)
            CountDownLatch d3 = new CountDownLatch(1);
            AtomicReference<Throwable> e3 = new AtomicReference<>();
            Thread t3 = new Thread(() -> {
                try {
                    var res = ParallelNet.pair(poolA,
                        () -> "left", () -> "fl",
                        () -> ParallelNet.pair(poolB,
                            () -> "mid", () -> "fm",
                            () -> ParallelNet.pair(poolA, () -> "deep1", () -> "f1", () -> "deep2", () -> "f2"),
                            () -> null),
                        () -> null);
                    if (!"deep2".equals(res.second().second().second())) {
                        throw new AssertionError("cross-pool cycle mismatch: " + res);
                    }
                } catch (Throwable ex) { e3.set(ex); }
                finally { d3.countDown(); }
            }, "test-cross-cycle");
            t3.setDaemon(true);
            t3.start();
            check(d3.await(3, TimeUnit.SECONDS) && e3.get() == null,
                "cross-pool cycle poolA(1t)->poolB(1t)->poolA(1t) completes without deadlock: " + e3.get());
        } finally {
            pool1.shutdownNow();
            pool2.shutdownNow();
            poolA.shutdownNow();
            poolB.shutdownNow();
        }
    }

    private static void testShutdownPoolDegradesInlineCleanly() {
        ExecutorService dead = ParallelNet.newBoundedDaemonPool("torture-dead", 2);
        dead.shutdownNow();
        var p = ParallelNet.pair(dead, () -> "p1", () -> "f1", () -> "p2", () -> "f2");
        check("p1".equals(p.first()) && "p2".equals(p.second()), "shutdown pool pair degrades inline");
        var tri = ParallelNet.triple(dead, () -> 1, () -> -1, () -> 2, () -> -2, () -> 3, () -> -3);
        check(tri.first() == 1 && tri.second() == 2 && tri.third() == 3, "shutdown pool triple degrades inline");
        var list = ParallelNet.mapOrdered(dead, List.of("a", "b", "c"), s -> s + "!", s -> "fb");
        check(list.equals(List.of("a!", "b!", "c!")), "shutdown pool mapOrdered degrades inline");
    }

    /** 40 线程并发阻塞 5s 任务并在 1-15ms 随机中断：全员 <500ms 返回、中断标记必恢复、后台子任务必收 cancel(true) 无僵尸。 */
    private static void testAggressiveInterruptAndCancellationStorm() throws Exception {
        int callerCount = 40;
        ExecutorService stormPool = ParallelNet.newBoundedDaemonPool("torture-int-storm", 16);
        AtomicInteger zombieCompleted = new AtomicInteger(0);
        AtomicInteger workerStarted = new AtomicInteger(0);
        AtomicInteger workerCancelled = new AtomicInteger(0);
        AtomicInteger interruptedRestoredCount = new AtomicInteger(0);
        AtomicInteger promptReturnCount = new AtomicInteger(0);
        AtomicReference<Throwable> err = new AtomicReference<>();
        CountDownLatch allDone = new CountDownLatch(callerCount);

        try {
            List<Thread> callers = new ArrayList<>(callerCount);
            CountDownLatch allLaunched = new CountDownLatch(callerCount);
            Random rng = new Random(0xBAD_1A7E_CAFE_1L);
            int[] interruptDelays = new int[callerCount];
            for (int i = 0; i < callerCount; i++) interruptDelays[i] = 1 + rng.nextInt(15);

            for (int i = 0; i < callerCount; i++) {
                final int id = i;
                final int mode = i % 3;
                Thread caller = new Thread(() -> {
                    allLaunched.countDown();
                    long t0 = System.nanoTime();
                    try {
                        if (mode == 0) {
                            var p = ParallelNet.pair(stormPool,
                                () -> blockingSleep5s(false, workerStarted, workerCancelled, zombieCompleted), () -> "fb0",
                                () -> blockingSleep5s(true, workerStarted, workerCancelled, zombieCompleted), () -> "fb1");
                            if (p == null) throw new AssertionError("null pair");
                        } else if (mode == 1) {
                            var tri = ParallelNet.triple(stormPool,
                                () -> blockingSleep5s(false, workerStarted, workerCancelled, zombieCompleted), () -> "fb0",
                                () -> blockingSleep5s(true, workerStarted, workerCancelled, zombieCompleted), () -> "fb1",
                                () -> blockingSleep5s(true, workerStarted, workerCancelled, zombieCompleted), () -> "fb2");
                            if (tri == null) throw new AssertionError("null triple");
                        } else {
                            var res = ParallelNet.mapOrdered(stormPool, List.of(0, 1, 2, 3),
                                idx -> blockingSleep5s(idx > 0, workerStarted, workerCancelled, zombieCompleted),
                                idx -> "fb-" + idx);
                            if (res.size() != 4) throw new AssertionError("wrong mapOrdered size: " + res.size());
                        }
                        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                        if (elapsedMs < 500) promptReturnCount.incrementAndGet();
                        else err.compareAndSet(null, new AssertionError("caller " + id + " took " + elapsedMs + "ms (>=500ms)"));
                        if (Thread.currentThread().isInterrupted()) interruptedRestoredCount.incrementAndGet();
                        else err.compareAndSet(null, new AssertionError("caller " + id + " lost interrupt flag"));
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    } finally {
                        Thread.interrupted();
                        allDone.countDown();
                    }
                }, "int-storm-" + i);
                caller.setDaemon(true);
                callers.add(caller);
                caller.start();
            }

            check(allLaunched.await(3, TimeUnit.SECONDS), "all 40 interrupt-storm callers started");
            // Interrupt each caller at its random 1-15ms offset
            for (int i = 0; i < callerCount; i++) {
                final Thread target = callers.get(i);
                final int delayMs = interruptDelays[i];
                Thread interrupter = new Thread(() -> {
                    sleepMs(delayMs);
                    target.interrupt();
                }, "int-trigger-" + i);
                interrupter.setDaemon(true);
                interrupter.start();
            }

            check(allDone.await(3, TimeUnit.SECONDS), "all 40 interrupted callers returned within 3s");
            check(err.get() == null, "zero failures during 40-thread interrupt storm: " + err.get());
            check(promptReturnCount.get() == callerCount,
                "every single one of 40 callers returned <500ms (got " + promptReturnCount.get() + "/40)");
            check(interruptedRestoredCount.get() == callerCount,
                "every single one of 40 callers preserved Thread.isInterrupted()==true (got " + interruptedRestoredCount.get() + "/40)");

            // Wait briefly for cancelled worker threads to observe InterruptedException and verify ZERO zombies slept 5s
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1000);
            while (workerCancelled.get() < workerStarted.get() && System.nanoTime() < deadline) {
                sleepMs(10);
            }
            check(workerStarted.get() > 0 && workerCancelled.get() == workerStarted.get(),
                "every started sibling worker received cancel(true) interrupt (" + workerCancelled.get() + "/" + workerStarted.get() + ")");
            check(zombieCompleted.get() == 0, "zero zombie tasks survived 5s sleep");
        } finally {
            stormPool.shutdownNow();
        }
    }

    private static String blockingSleep5s(
        boolean trackWorker, AtomicInteger started, AtomicInteger cancelled, AtomicInteger zombies
    ) {
        if (trackWorker) started.incrementAndGet();
        try {
            Thread.sleep(5_000);
            zombies.incrementAndGet();
            return "zombie";
        } catch (InterruptedException ie) {
            if (trackWorker) cancelled.incrementAndGet();
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    /** Error（如 AssertionError）绝不能被 fallback 吞掉，且必须在任何位置透传并 cancel 同伴任务。 */
    private static void testErrorPropagationCancelsSiblings() throws Exception {
        // 1. pair slot 0 throws Error -> cancels slot 1
        CountDownLatch s1Started = new CountDownLatch(1);
        CountDownLatch s1Cancelled = new CountDownLatch(1);
        boolean caughtPair0 = false;
        try {
            ParallelNet.pair(
                () -> {
                    try { s1Started.await(2, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    throw new AssertionError("fatal-pair-0");
                }, () -> "fb0",
                () -> {
                    s1Started.countDown();
                    try { Thread.sleep(5_000); } catch (InterruptedException ie) { s1Cancelled.countDown(); Thread.currentThread().interrupt(); }
                    return "ok";
                }, () -> "fb1");
        } catch (AssertionError expected) {
            caughtPair0 = "fatal-pair-0".equals(expected.getMessage());
        }
        check(caughtPair0, "pair slot-0 AssertionError propagates instead of falling back");
        check(s1Cancelled.await(2, TimeUnit.SECONDS), "pair slot-0 Error cancels in-flight slot-1 worker");

        // 2. triple slot 1 throws Error -> cancels slot 2
        CountDownLatch s2Started = new CountDownLatch(1);
        CountDownLatch s2Cancelled = new CountDownLatch(1);
        boolean caughtTri1 = false;
        try {
            ParallelNet.triple(
                () -> {
                    try { s2Started.await(2, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    return "a";
                }, () -> "fba",
                () -> { throw new AssertionError("fatal-tri-1"); }, () -> "fbb",
                () -> {
                    s2Started.countDown();
                    try { Thread.sleep(5_000); } catch (InterruptedException ie) { s2Cancelled.countDown(); Thread.currentThread().interrupt(); }
                    return "c";
                }, () -> "fbc");
        } catch (AssertionError expected) {
            caughtTri1 = "fatal-tri-1".equals(expected.getMessage());
        }
        check(caughtTri1, "triple slot-1 AssertionError propagates");
        check(s2Cancelled.await(2, TimeUnit.SECONDS), "triple slot-1 Error cancels in-flight slot-2 worker");

        // 3. mapOrdered mid-item throws Error -> propagates and cancels siblings
        CountDownLatch mStarted = new CountDownLatch(1);
        CountDownLatch mCancelled = new CountDownLatch(1);
        boolean caughtMap = false;
        try {
            ParallelNet.mapOrdered(List.of(0, 1, 2), idx -> {
                if (idx == 0) {
                    try { mStarted.await(2, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    return "0";
                }
                if (idx == 1) throw new AssertionError("fatal-map-1");
                mStarted.countDown();
                try { Thread.sleep(5_000); } catch (InterruptedException ie) { mCancelled.countDown(); Thread.currentThread().interrupt(); }
                return "2";
            }, idx -> "fb-" + idx);
        } catch (AssertionError expected) {
            caughtMap = "fatal-map-1".equals(expected.getMessage());
        }
        check(caughtMap, "mapOrdered worker AssertionError propagates");
        check(mCancelled.await(2, TimeUnit.SECONDS), "mapOrdered Error cancels sibling worker futures");
    }

    /** 真实回环 TCP 混沌服务器对抗 NativeUsageClient.fetchAccountOverviewWith 与 NativeExtClient。 */
    private static void testLoopbackHttpChaosServerUsageAndExtClients() throws Exception {
        // 12 providers: active_ok, login_ok, and 10 keyed providers with deterministic chaos behaviors:
        // healthy fast, healthy delayed 80ms, HTTP 500, HTTP 404, 200 truncated JSON, 200 empty body, TCP RST!
        List<String> providerSpecs = List.of(
            "p_ok_1", "p_500", "p_trunc", "p_ok_2_slow", "p_rst",
            "p_404", "p_empty", "p_ok_3", "p_rst_2", "p_ok_4_slow"
        );
        Map<String, Long> expectedHealthyTokens = Map.of(
            "p_ok_1", 101L,
            "p_ok_2_slow", 202L,
            "p_ok_3", 303L,
            "p_ok_4_slow", 404L
        );

        StringBuilder providersJson = new StringBuilder();
        providersJson.append("{\"active\":\"active_ok\",\"providers\":[")
            .append("{\"id\":\"active_ok\",\"label\":\"Active\",\"login\":false,\"hasKey\":true,\"active\":true},")
            .append("{\"id\":\"login_other\",\"label\":\"Login\",\"login\":true,\"hasKey\":false,\"active\":false}");
        for (String pid : providerSpecs) {
            providersJson.append(",{\"id\":\"").append(pid).append("\",\"label\":\"").append(pid)
                .append("\",\"login\":false,\"hasKey\":true,\"active\":false}");
        }
        providersJson.append("]}");
        String providersBody = providersJson.toString();

        try (ChaosHttpServer srv = new ChaosHttpServer((path, sock) -> {
            if ("/api/status".equals(path)) {
                srvReply(sock, 200, "{\"provider\":\"active_ok\",\"providerLabel\":\"Active\",\"keyMode\":\"key\",\"model\":\"gpt-chaos\"}");
                return;
            }
            if ("/api/providers".equals(path)) {
                srvReply(sock, 200, providersBody);
                return;
            }
            if (path.startsWith("/api/login/status")) {
                sleepMs(35);
                srvReply(sock, 200, "{\"loggedIn\":true,\"email\":\"chaos@test.dev\"}");
                return;
            }
            if (path.startsWith("/api/billing?id=")) {
                String id = path.substring("/api/billing?id=".length()).split("&")[0];
                switch (id) {
                    case "active_ok" -> { sleepMs(30); srvReply(sock, 200, "{\"id\":\"active_ok\",\"tokOld\":{\"in\":999,\"out\":9,\"cache\":0}}"); }
                    case "p_ok_1" -> { sleepMs(10); srvReply(sock, 200, "{\"id\":\"p_ok_1\",\"tokOld\":{\"in\":101,\"out\":1,\"cache\":0}}"); }
                    case "p_ok_2_slow" -> { sleepMs(80); srvReply(sock, 200, "{\"id\":\"p_ok_2_slow\",\"tokOld\":{\"in\":202,\"out\":2,\"cache\":0}}"); }
                    case "p_ok_3" -> { sleepMs(5); srvReply(sock, 200, "{\"id\":\"p_ok_3\",\"tokOld\":{\"in\":303,\"out\":3,\"cache\":0}}"); }
                    case "p_ok_4_slow" -> { sleepMs(75); srvReply(sock, 200, "{\"id\":\"p_ok_4_slow\",\"tokOld\":{\"in\":404,\"out\":4,\"cache\":0}}"); }
                    case "p_500" -> { sleepMs(20); srvReply(sock, 500, "{\"error\":\"internal boom\"}"); }
                    case "p_404" -> { sleepMs(15); srvReply(sock, 404, "not found"); }
                    case "p_trunc" -> { sleepMs(25); srvReply(sock, 200, "{\"id\":\"p_trunc\",\"tokOld\":{\"in\":123"); }
                    case "p_empty" -> { sleepMs(12); srvReply(sock, 200, ""); }
                    case "p_rst", "p_rst_2" -> {
                        // Immediate TCP RST!
                        try { sock.setSoLinger(true, 0); } catch (IOException ignored) { /* best-effort RST */ }
                        sock.close();
                    }
                    default -> srvReply(sock, 404, "{}");
                }
                return;
            }
            if ("/api/devkit/modules".equals(path)) {
                sleepMs(30);
                srvReply(sock, 200, "{\"supported\":true,\"modular\":true,\"items\":[{\"id\":\"python\",\"state\":\"ok\"}]}");
                return;
            }
            if ("/api/components".equals(path)) {
                sleepMs(30);
                srvReply(sock, 200, "{\"supported\":true,\"items\":[{\"id\":\"ffmpeg\",\"version\":\"7.0\",\"state\":\"ok\"}]}");
                return;
            }
            if (path.startsWith("/api/ext/off")) {
                String modeStr = path.contains("mode=") ? path.substring(path.indexOf("mode=") + 5) : "3";
                switch (modeStr) {
                    case "0" -> srvReply(sock, 500, "err");
                    case "1" -> srvReply(sock, 200, "{\"comp\":[\"broken");
                    case "2" -> { try { sock.setSoLinger(true, 0); } catch (IOException ignored) { /* RST */ } sock.close(); }
                    default -> srvReply(sock, 200, "{\"comp\":[\"ffmpeg\"],\"mod\":[\"python\"]}");
                }
                return;
            }
            srvReply(sock, 404, "");
        })) {
            NativeUsageClient.OverviewFetcher fetcher = new NativeUsageClient.OverviewFetcher() {
                @Override public NativeUsageClient.StatusResult fetchServerStatus() {
                    var r = srv.get("/api/status");
                    return r.ok() ? NativeUsageClient.parseServerStatusBody(r.body())
                        : new NativeUsageClient.StatusResult(false, null, "HTTP " + r.code());
                }
                @Override public NativeUsageClient.ProvidersResult fetchProviders() {
                    var r = srv.get("/api/providers");
                    return r.ok() ? NativeUsageClient.parseProvidersBody(r.body())
                        : new NativeUsageClient.ProvidersResult(false, "", List.of(), "HTTP " + r.code());
                }
                @Override public NativeUsageClient.LoginStatusResult fetchQuota(boolean force) {
                    var r = srv.get(force ? "/api/login/status?refresh=quota" : "/api/login/status");
                    return r.ok() ? NativeUsageClient.parseLoginStatusBody(r.body())
                        : new NativeUsageClient.LoginStatusResult(false, null, "HTTP " + r.code());
                }
                @Override public NativeUsageClient.BillingResult fetchBilling(String pid, boolean force) {
                    var r = srv.get("/api/billing?id=" + pid + (force ? "&refresh=1" : ""));
                    return r.ok() ? NativeUsageClient.parseBillingBody(r.body(), TimeZone.getTimeZone("UTC"))
                        : new NativeUsageClient.BillingResult(false, null, "HTTP " + r.code());
                }
            };

            // Run 5 full rounds against the real TCP chaos server!
            List<String> expectedOrder = new ArrayList<>();
            expectedOrder.add("login_other");
            expectedOrder.addAll(providerSpecs);

            for (int round = 0; round < 5; round++) {
                var res = NativeUsageClient.fetchAccountOverviewWith(fetcher, false, true, null);
                check(res.ok() && res.overview() != null, "chaos round " + round + " overview ok");
                var ov = res.overview();
                check(ov.activeProvider() != null && "active_ok".equals(ov.activeProvider().id())
                        && ov.activeBilling() != null && ov.activeBilling().totalIn() == 999L,
                    "chaos round " + round + " active provider intact");

                List<String> actualOrder = new ArrayList<>();
                Map<String, NativeUsageClient.OtherProviderState> byId = new HashMap<>();
                for (var o : ov.others()) {
                    actualOrder.add(o.provider().id());
                    byId.put(o.provider().id(), o);
                }
                check(actualOrder.equals(expectedOrder),
                    "chaos round " + round + " exact deterministic order: " + actualOrder);
                check(byId.get("login_other").loginStatus() != null && byId.get("login_other").loginStatus().loggedIn(),
                    "chaos round " + round + " login_other intact");

                for (var e : expectedHealthyTokens.entrySet()) {
                    var st = byId.get(e.getKey());
                    check(st != null && st.billing() != null && st.billing().totalIn() == e.getValue(),
                        "chaos round " + round + " healthy provider " + e.getKey() + " full parsed data intact");
                }
                for (String bad : List.of("p_500", "p_404", "p_trunc", "p_empty", "p_rst", "p_rst_2")) {
                    var st = byId.get(bad);
                    check(st != null && st.billing() == null,
                        "chaos round " + round + " broken provider " + bad + " safely isolated to billing=null");
                }
            }

            // Exercise NativeExtClient.fetchModulesWith & fetchComponentsWith across 500 / truncated JSON / TCP RST / 200 on /api/ext/off!
            for (int mode = 0; mode < 4; mode++) {
                final int m = mode;
                var mr = NativeExtClient.fetchModulesWith(
                    () -> {
                        var r = srv.get("/api/devkit/modules");
                        return new DevBridgeClient.FetchResult(r.ok(), r.code(), r.body(), "", r.ok() ? "" : "HTTP " + r.code());
                    },
                    () -> {
                        var r = srv.get("/api/ext/off?mode=" + m);
                        if (!r.ok()) return ExtCoreModels.ExtOffState.EMPTY;
                        try { return ExtCoreModels.parseExtOff(r.body()); }
                        catch (Exception ex) { return ExtCoreModels.ExtOffState.EMPTY; }
                    },
                    null);
                check(mr.ok() && mr.data() != null && mr.data().items().size() == 1 && "python".equals(mr.data().items().get(0).id()),
                    "NativeExtClient.fetchModulesWith mode=" + mode + " keeps healthy modules despite ext/off chaos");
                if (mode == 3) check(mr.off().mod().contains("python"), "ext/off healthy mode=3 parsed python");
                else check(mr.off() == ExtCoreModels.ExtOffState.EMPTY, "ext/off chaos mode=" + mode + " isolated to EMPTY");
            }

            for (int mode = 0; mode < 4; mode++) {
                final int m = mode;
                var cr = NativeExtClient.fetchComponentsWith(
                    () -> {
                        var r = srv.get("/api/components");
                        return new DevBridgeClient.FetchResult(r.ok(), r.code(), r.body(), "", r.ok() ? "" : "HTTP " + r.code());
                    },
                    () -> {
                        var r = srv.get("/api/ext/off?mode=" + m);
                        if (!r.ok()) return ExtCoreModels.ExtOffState.EMPTY;
                        try { return ExtCoreModels.parseExtOff(r.body()); }
                        catch (Exception ex) { return ExtCoreModels.ExtOffState.EMPTY; }
                    },
                    null);
                check(cr.ok() && cr.data() != null && cr.data().items().size() == 1 && "ffmpeg".equals(cr.data().items().get(0).id()),
                    "NativeExtClient.fetchComponentsWith mode=" + mode + " keeps healthy components despite ext/off chaos");
                if (mode == 3) check(cr.off().comp().contains("ffmpeg"), "ext/off healthy mode=3 parsed ffmpeg");
                else check(cr.off() == ExtCoreModels.ExtOffState.EMPTY, "ext/off chaos mode=" + mode + " isolated to EMPTY");
            }
        }
    }

    private static void srvReply(Socket sock, int code, String bodyStr) throws IOException {
        byte[] body = bodyStr.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + (code >= 200 && code < 300 ? "OK" : "ERR") + "\r\n"
            + "Content-Type: application/json; charset=utf-8\r\n"
            + "Content-Length: " + body.length + "\r\n"
            + "Connection: close\r\n\r\n";
        OutputStream out = sock.getOutputStream();
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static void sleepMs(long ms) {
        if (ms <= 0) return;
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    private static final class ChaosHttpServer implements AutoCloseable {
        @FunctionalInterface interface RawHandler { void handle(String path, Socket sock) throws IOException; }
        record HttpResp(int code, String body) { boolean ok() { return code >= 200 && code < 300; } }

        private final ServerSocket ss;
        private final ExecutorService workers = ParallelNet.newBoundedDaemonPool("chaos-http-srv", 12);
        private volatile boolean closed;

        ChaosHttpServer(RawHandler handler) throws IOException {
            ss = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
            Thread accept = new Thread(() -> {
                while (!closed) {
                    try {
                        Socket s = ss.accept();
                        workers.execute(() -> serve(s, handler));
                    } catch (IOException ignored) { /* closed */ }
                }
            }, "chaos-http-accept");
            accept.setDaemon(true);
            accept.start();
        }

        private void serve(Socket s, RawHandler handler) {
            try (Socket sock = s) {
                sock.setSoTimeout(3000);
                BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                String reqLine = br.readLine();
                if (reqLine == null) return;
                String[] parts = reqLine.split(" ");
                String path = parts.length >= 2 ? parts[1] : "/";
                for (String line; (line = br.readLine()) != null && !line.isEmpty(); ) { /* drain headers */ }
                handler.handle(path, sock);
            } catch (IOException ignored) { /* client closed or intentional RST */ }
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
}
