package ha.chi.neo.ui.store;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * 纯 JVM 单向状态容器 Store<S>（护栏 1 & 144Hz 铁律）：
 * - 统一挂在 Adapter / 面板 Controller 层，严禁挂 ViewHolder onViewDetachedFromWindow；
 * - 锁内提交版本并按提交顺序串行派发通知（B1-03）；
 * - 每次订阅拥有独立 Registration 身份与起始版本，不收订阅前旧广播、退订幂等（B1-04）；
 * - 禁止 reducer 内重入 dispatch 覆盖内层状态，但允许监听器内合法派发（B1-05）；
 * - 显式要求非空 dispatcher；首帧注册失败自动回滚，单监听器异常不阻断其余监听者或 drain（B1-06）。
 */
public final class Store<S> {
    public interface Listener<S> {
        void onStateChanged(S next);
    }

    private static final class Registration<S> {
        final Listener<S> listener;
        final long startVersion;
        volatile boolean active = true;

        Registration(Listener<S> listener, long startVersion) {
            this.listener = listener;
            this.startVersion = startVersion;
        }
    }

    private record Delivery<S>(long version, S snapshot, Registration<S> target) {}

    private final Object lock = new Object();
    private final CopyOnWriteArrayList<Registration<S>> regs = new CopyOnWriteArrayList<>();
    private final ArrayDeque<Delivery<S>> pending = new ArrayDeque<>();
    private final Executor dispatcher;
    private volatile S state;
    private long version = 0L;
    private boolean draining = false;
    private boolean inReducer = false;

    /** 纯 JVM 同步测试入口。Android UI 宿主须使用 2 参构造显式注入主线程 Executor。 */
    public Store(S initial) {
        this(initial, Runnable::run);
    }

    public Store(S initial, Executor dispatcher) {
        this.state = Objects.requireNonNull(initial, "initial state");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    }

    public S getState() {
        return state;
    }

    /** 原子更新状态，仅在状态实际变化时按提交顺序派发通知。 */
    public S dispatch(UnaryOperator<S> reducer) {
        Objects.requireNonNull(reducer, "reducer");
        final S next;
        boolean kick = false;
        synchronized (lock) {
            if (inReducer) {
                throw new IllegalStateException("Re-entrant Store.dispatch() inside reducer is not allowed");
            }
            inReducer = true;
            try {
                S prev = state;
                next = Objects.requireNonNull(reducer.apply(prev), "reduced state");
                if (Objects.equals(prev, next)) return prev;
                state = next;
                long v = ++version;
                if (!regs.isEmpty()) {
                    pending.addLast(new Delivery<>(v, next, null));
                    if (!draining) {
                        draining = true;
                        kick = true;
                    }
                }
            } finally {
                inReducer = false;
            }
        }
        if (kick) scheduleDrain(null);
        return next;
    }

    public S setState(S next) {
        return dispatch(prev -> next);
    }

    /** 订阅全量状态，按提交序列收到一次当前快照；返回幂等取消订阅句柄。 */
    public Runnable subscribe(Listener<S> listener) {
        Objects.requireNonNull(listener, "listener");
        final Registration<S> reg;
        boolean kick = false;
        synchronized (lock) {
            long v = version;
            reg = new Registration<>(listener, v);
            regs.add(reg);
            pending.addLast(new Delivery<>(v, state, reg));
            if (!draining) {
                draining = true;
                kick = true;
            }
        }
        if (kick) {
            boolean[] inSubscribe = { true };
            try {
                scheduleDrain(reg, inSubscribe);
            } catch (RuntimeException ex) {
                cancelRegistration(reg);
                throw ex;
            } finally {
                inSubscribe[0] = false;
            }
        }
        return () -> cancelRegistration(reg);
    }

    /** 订阅派生切片，仅在切片值发生变化时回调（Objects.equals 去重）。 */
    public <T> Runnable select(Function<S, T> selector, Consumer<T> consumer) {
        Objects.requireNonNull(selector, "selector");
        Objects.requireNonNull(consumer, "consumer");
        final Object[] last = { new Object() }; // sentinel
        final Object sliceLock = new Object();
        Listener<S> wrapped = s -> {
            T val = selector.apply(s);
            boolean changed;
            synchronized (sliceLock) {
                changed = !Objects.equals(last[0], val);
                if (changed) last[0] = val;
            }
            if (changed) consumer.accept(val);
        };
        return subscribe(wrapped);
    }

    public void clearListeners() {
        synchronized (lock) {
            for (Registration<S> r : regs) r.active = false;
            regs.clear();
            pending.clear();
        }
    }

    private void cancelRegistration(Registration<S> reg) {
        if (reg == null) return;
        reg.active = false;
        regs.remove(reg);
    }

    private void scheduleDrain(Registration<S> initialTarget) {
        scheduleDrain(initialTarget, null);
    }

    private void scheduleDrain(Registration<S> initialTarget, boolean[] inSubscribe) {
        try {
            dispatcher.execute(() -> drainQueue(initialTarget, inSubscribe));
        } catch (RuntimeException ex) {
            synchronized (lock) {
                draining = false;
                if (initialTarget != null) {
                    pending.removeIf(d -> d.target == initialTarget);
                }
            }
            throw ex;
        }
    }

    private void drainQueue(Registration<S> syncInitialTarget, boolean[] inSubscribe) {
        RuntimeException syncInitialErr = null;
        try {
            while (true) {
                final Delivery<S> d;
                synchronized (lock) {
                    d = pending.pollFirst();
                    if (d == null) {
                        draining = false;
                        break;
                    }
                }
                if (d.target != null) {
                    if (!d.target.active) continue;
                    try {
                        d.target.listener.onStateChanged(d.snapshot);
                    } catch (RuntimeException err) {
                        if (d.target == syncInitialTarget) {
                            cancelRegistration(d.target);
                            if (inSubscribe != null && inSubscribe[0]) syncInitialErr = err;
                            else reportListenerError(err);
                        } else {
                            reportListenerError(err);
                        }
                    }
                } else {
                    for (Registration<S> r : regs) {
                        if (!r.active || r.startVersion >= d.version) continue;
                        try {
                            r.listener.onStateChanged(d.snapshot);
                        } catch (RuntimeException err) {
                            reportListenerError(err);
                        }
                    }
                }
            }
        } finally {
            boolean reschedule = false;
            synchronized (lock) {
                if (pending.isEmpty()) {
                    draining = false;
                } else {
                    draining = true;
                    reschedule = true;
                }
            }
            if (reschedule) {
                try {
                    dispatcher.execute(() -> drainQueue(null, null));
                } catch (RuntimeException ex) {
                    synchronized (lock) { draining = false; }
                    reportListenerError(ex);
                }
            }
        }
        if (syncInitialErr != null) throw syncInitialErr;
    }

    private static void reportListenerError(RuntimeException err) {
        Thread.UncaughtExceptionHandler h = Thread.currentThread().getUncaughtExceptionHandler();
        if (h != null) {
            try { h.uncaughtException(Thread.currentThread(), err); } catch (Throwable ignored) { /* 兜底隔离 */ }
        }
    }
}
