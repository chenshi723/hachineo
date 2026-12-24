package ha.chi.neo.ui.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 原生只读网络并发扇出工具（零 Android/View 依赖）：
 * - 共享有界守护线程池（最多 4 线程，allowCoreThreadTimeOut=true，空闲 30 秒自动回收，不阻塞 JVM 退出）；
 * - 主调线程直跑首个任务（caller-runs-first）+ 嵌套扇出退化串行，杜绝池耗尽死锁；
 * - 强保输入顺序（绝不按完成顺序乱序）、单项异常隔离回退、中断时立即 Future.cancel(true) 并恢复中断标记。
 */
public final class ParallelNet {
    public static final int SHARED_MAX_WORKERS = 4;
    private static final long KEEP_ALIVE_SEC = 30L;
    private record ActiveExecNode(ExecutorService exec, ActiveExecNode parent) {}

    private static final AtomicInteger SHARED_SEQ = new AtomicInteger(1);
    private static final ThreadLocal<ActiveExecNode> ACTIVE_EXECS = new ThreadLocal<>();
    private static final ExecutorService SHARED_POOL = newBoundedDaemonPool("hachineo-net-fanout", SHARED_MAX_WORKERS);

    public record Pair<A, B>(A first, B second) {}

    public record Triple<A, B, C>(A first, B second, C third) {}

    private ParallelNet() {}

    /** 创建带空闲回收的有界守护线程池（所有线程均为 daemon，不阻止测试进程退出）。 */
    public static ExecutorService newBoundedDaemonPool(String namePrefix, int maxThreads) {
        int cap = Math.max(1, maxThreads);
        AtomicInteger seq = "hachineo-net-fanout".equals(namePrefix) ? SHARED_SEQ : new AtomicInteger(1);
        String prefix = (namePrefix == null || namePrefix.isEmpty()) ? "hachineo-net-pool" : namePrefix;
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
            cap, cap, KEEP_ALIVE_SEC, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(r, prefix + "-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public static <A, B> Pair<A, B> pair(
        Supplier<A> firstTask, Supplier<A> firstFallback,
        Supplier<B> secondTask, Supplier<B> secondFallback
    ) {
        return pair(SHARED_POOL, firstTask, firstFallback, secondTask, secondFallback);
    }

    public static <A, B> Pair<A, B> pair(
        ExecutorService executor,
        Supplier<A> firstTask, Supplier<A> firstFallback,
        Supplier<B> secondTask, Supplier<B> secondFallback
    ) {
        if (Thread.currentThread().isInterrupted()) {
            return new Pair<>(fallbackValue(firstFallback), fallbackValue(secondFallback));
        }
        ExecutorService exec = executor == null ? SHARED_POOL : executor;
        if (shouldRunInline(exec)) {
            A a = safeCall(firstTask, firstFallback);
            B b = Thread.currentThread().isInterrupted() ? fallbackValue(secondFallback) : safeCall(secondTask, secondFallback);
            return new Pair<>(a, b);
        }
        Future<B> secondFuture = submitSafe(exec, secondTask, secondFallback);
        try {
            A a = safeCall(firstTask, firstFallback);
            B b;
            if (secondFuture == null) {
                b = Thread.currentThread().isInterrupted() ? fallbackValue(secondFallback) : safeCall(secondTask, secondFallback);
            } else {
                b = awaitFuture(secondFuture, secondFallback, null, 0);
            }
            return new Pair<>(a, b);
        } finally {
            cancelFuture(secondFuture);
        }
    }

    public static <A, B, C> Triple<A, B, C> triple(
        Supplier<A> aTask, Supplier<A> aFallback,
        Supplier<B> bTask, Supplier<B> bFallback,
        Supplier<C> cTask, Supplier<C> cFallback
    ) {
        return triple(SHARED_POOL, aTask, aFallback, bTask, bFallback, cTask, cFallback);
    }

    public static <A, B, C> Triple<A, B, C> triple(
        ExecutorService executor,
        Supplier<A> aTask, Supplier<A> aFallback,
        Supplier<B> bTask, Supplier<B> bFallback,
        Supplier<C> cTask, Supplier<C> cFallback
    ) {
        if (Thread.currentThread().isInterrupted()) {
            return new Triple<>(fallbackValue(aFallback), fallbackValue(bFallback), fallbackValue(cFallback));
        }
        ExecutorService exec = executor == null ? SHARED_POOL : executor;
        if (shouldRunInline(exec)) {
            A a = safeCall(aTask, aFallback);
            B b = Thread.currentThread().isInterrupted() ? fallbackValue(bFallback) : safeCall(bTask, bFallback);
            C c = Thread.currentThread().isInterrupted() ? fallbackValue(cFallback) : safeCall(cTask, cFallback);
            return new Triple<>(a, b, c);
        }
        Future<?>[] all = new Future<?>[2];
        try {
            Future<B> bFuture = submitSafe(exec, bTask, bFallback);
            all[0] = bFuture;
            Future<C> cFuture = submitSafe(exec, cTask, cFallback);
            all[1] = cFuture;
            A a = safeCall(aTask, aFallback);
            B b;
            if (bFuture == null) {
                b = Thread.currentThread().isInterrupted() ? fallbackValue(bFallback) : safeCall(bTask, bFallback);
            } else {
                b = awaitFuture(bFuture, bFallback, all, 0);
            }
            C c;
            if (cFuture == null) {
                c = Thread.currentThread().isInterrupted() ? fallbackValue(cFallback) : safeCall(cTask, cFallback);
            } else {
                c = awaitFuture(cFuture, cFallback, all, 1);
            }
            return new Triple<>(a, b, c);
        } finally {
            cancelAll(all, 0);
        }
    }

    /** 并行映射列表并严格按输入索引顺序返回结果；每项异常隔离、支持中断取消。 */
    public static <T, R> List<R> mapOrdered(
        List<T> items, Function<T, R> task, Function<T, R> fallbackOnFailure
    ) {
        return mapOrdered(SHARED_POOL, items, task, fallbackOnFailure);
    }

    public static <T, R> List<R> mapOrdered(
        ExecutorService executor, List<T> items, Function<T, R> task, Function<T, R> fallbackOnFailure
    ) {
        if (items == null || items.isEmpty()) return List.of();
        int n = items.size();
        if (n == 1) {
            T item = items.get(0);
            R val = Thread.currentThread().isInterrupted()
                ? fallbackItem(fallbackOnFailure, item)
                : safeApply(task, fallbackOnFailure, item);
            return Collections.unmodifiableList(Collections.singletonList(val));
        }
        if (Thread.currentThread().isInterrupted()) {
            List<R> cancelled = new ArrayList<>(n);
            for (int i = 0; i < n; i++) cancelled.add(fallbackItem(fallbackOnFailure, items.get(i)));
            return Collections.unmodifiableList(cancelled);
        }
        ExecutorService exec = executor == null ? SHARED_POOL : executor;
        if (shouldRunInline(exec)) {
            List<R> out = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                T item = items.get(i);
                out.add(Thread.currentThread().isInterrupted()
                    ? fallbackItem(fallbackOnFailure, item)
                    : safeApply(task, fallbackOnFailure, item));
            }
            return Collections.unmodifiableList(out);
        }
        @SuppressWarnings("unchecked")
        Future<R>[] futures = (Future<R>[]) new Future<?>[n];
        List<R> out = new ArrayList<>(n);
        try {
            for (int i = 1; i < n; i++) {
                final T item = items.get(i);
                futures[i] = submitSafe(exec, () -> task == null ? fallbackItem(fallbackOnFailure, item) : task.apply(item),
                    () -> fallbackItem(fallbackOnFailure, item));
            }
            out.add(safeApply(task, fallbackOnFailure, items.get(0)));
            for (int i = 1; i < n; i++) {
                final T item = items.get(i);
                if (futures[i] == null) {
                    out.add(Thread.currentThread().isInterrupted()
                        ? fallbackItem(fallbackOnFailure, item)
                        : safeApply(task, fallbackOnFailure, item));
                } else {
                    out.add(awaitFuture(futures[i], () -> fallbackItem(fallbackOnFailure, item), futures, i));
                }
            }
            return Collections.unmodifiableList(out);
        } finally {
            cancelAll(futures, 1);
        }
    }

    private static boolean shouldRunInline(ExecutorService exec) {
        for (ActiveExecNode cur = ACTIVE_EXECS.get(); cur != null; cur = cur.parent()) {
            if (cur.exec() == exec) return true;
        }
        return false;
    }

    private static <R> Future<R> submitSafe(ExecutorService exec, Supplier<R> task, Supplier<R> fallback) {
        final ActiveExecNode callerChain = ACTIVE_EXECS.get();
        try {
            return exec.submit(() -> {
                ActiveExecNode prev = ACTIVE_EXECS.get();
                ACTIVE_EXECS.set(new ActiveExecNode(exec, callerChain));
                try {
                    return safeCall(task, fallback);
                } finally {
                    if (prev == null) ACTIVE_EXECS.remove();
                    else ACTIVE_EXECS.set(prev);
                }
            });
        } catch (RejectedExecutionException rejected) {
            /* 调用方传入的定制池已关闭时回退由主调线程降级处理 */
            return null;
        }
    }

    private static <R> R awaitFuture(Future<R> future, Supplier<R> fallback, Future<?>[] all, int fromIdx) {
        if (Thread.currentThread().isInterrupted()) {
            cancelFuture(future);
            if (all != null) cancelAll(all, fromIdx);
            return fallbackValue(fallback);
        }
        try {
            return future.get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            cancelFuture(future);
            if (all != null) cancelAll(all, fromIdx);
            return fallbackValue(fallback);
        } catch (ExecutionException ee) {
            if (ee.getCause() instanceof Error err) throw err;
            return fallbackValue(fallback);
        } catch (CancellationException ce) {
            return fallbackValue(fallback);
        }
    }

    private static <R> R safeCall(Supplier<R> task, Supplier<R> fallback) {
        if (Thread.currentThread().isInterrupted() || task == null) return fallbackValue(fallback);
        try {
            return task.get();
        } catch (RuntimeException ex) {
            return fallbackValue(fallback);
        }
    }

    private static <T, R> R safeApply(Function<T, R> task, Function<T, R> fallback, T item) {
        if (Thread.currentThread().isInterrupted() || task == null) return fallbackItem(fallback, item);
        try {
            return task.apply(item);
        } catch (RuntimeException ex) {
            return fallbackItem(fallback, item);
        }
    }

    private static <R> R fallbackValue(Supplier<R> fallback) {
        return fallback == null ? null : fallback.get();
    }

    private static <T, R> R fallbackItem(Function<T, R> fallback, T item) {
        return fallback == null ? null : fallback.apply(item);
    }

    private static void cancelAll(Future<?>[] futures, int startIdx) {
        if (futures == null) return;
        for (int i = startIdx; i < futures.length; i++) cancelFuture(futures[i]);
    }

    private static void cancelFuture(Future<?> f) {
        if (f != null && !f.isDone()) f.cancel(true);
    }
}
