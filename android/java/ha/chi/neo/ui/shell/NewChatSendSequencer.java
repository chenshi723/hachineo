package ha.chi.neo.ui.shell;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * 同代次（viewGen）串行化发送排程器（#12）：
 * - 新对话首条 POST 未回执前连发第二条不同正文时，不并发发出 (sessionId=null, follow=null)，
 *   而是等待首条回执拿到 runId / adoptedSessionId 后再带着 follow 或 sid 发出；
 * - 若首条失败、超时（15s）或用户已切走会话，则本地中止并交由调用方恢复草稿；
 * - 仅排队等待尚未完成的同代次前驱请求，前驱已完结时后续重试或新发送直接立即发出。
 */
public final class NewChatSendSequencer {
    public static final long DEFAULT_WAIT_TIMEOUT_MS = 15_000L;

    public interface DelayHandle {
        void cancel();
    }

    public interface UiRunner {
        void post(Runnable r);
        DelayHandle postDelayed(Runnable r, long delayMs);
    }

    public interface SendCallback {
        boolean isDestroyed();
        long currentViewGen();
        String currentSessionId();
        String trackedRunId();
        default String followRunId() { return trackedRunId(); }
        void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone);
        void onRejectedBeforeSend(boolean switchedAway, boolean timedOut);
    }

    private final UiRunner ui;
    private final long waitTimeoutMs;
    private long activeGen = -1L;
    private CompletableFuture<Boolean> tail;
    private CompletableFuture<Boolean> activeHttp;
    private int pendingCount;
    private int inFlightCount;

    public NewChatSendSequencer(UiRunner ui) {
        this(ui, DEFAULT_WAIT_TIMEOUT_MS);
    }

    public NewChatSendSequencer(UiRunner ui, long waitTimeoutMs) {
        this.ui = ui;
        this.waitTimeoutMs = Math.max(1L, waitTimeoutMs);
    }

    public void enqueue(long sendGen, SendCallback cb) {
        if (sendGen != activeGen) {
            activeGen = sendGen;
            tail = null;
            activeHttp = null;
            pendingCount = 0;
            inFlightCount = 0;
        }
        CompletableFuture<Boolean> prior = null;
        if (tail != null && !tail.isDone()) prior = tail;
        else if (activeHttp != null && !activeHttp.isDone()) prior = activeHttp;

        final CompletableFuture<Boolean> current = new CompletableFuture<>();
        tail = current;
        pendingCount++;

        if (prior == null) {
            startImmediate(sendGen, cb, current);
            return;
        }

        final boolean[] decided = { false };
        final DelayHandle timer = ui.postDelayed(() -> {
            if (decided[0]) return;
            decided[0] = true;
            onPriorSettled(sendGen, cb, true, current);
        }, waitTimeoutMs);

        prior.whenComplete((ok, err) -> ui.post(() -> {
            if (decided[0]) return;
            decided[0] = true;
            if (timer != null) timer.cancel();
            onPriorSettled(sendGen, cb, false, current);
        }));
    }

    public boolean isChainIdle() {
        return pendingCount <= 0 && inFlightCount <= 0;
    }

    private void startImmediate(long sendGen, SendCallback cb, CompletableFuture<Boolean> current) {
        if (cb.isDestroyed()) {
            decrementPending(sendGen);
            current.complete(false);
            return;
        }
        if (cb.currentViewGen() != sendGen) {
            decrementPending(sendGen);
            cb.onRejectedBeforeSend(true, false);
            current.complete(false);
            return;
        }
        String liveSid = safe(cb.currentSessionId());
        String liveFollow = liveSid.isEmpty() ? safe(cb.followRunId()) : "";
        dispatch(sendGen, cb, liveSid, liveFollow, current);
    }

    private void onPriorSettled(long sendGen, SendCallback cb, boolean timedOut, CompletableFuture<Boolean> current) {
        if (cb.isDestroyed()) {
            decrementPending(sendGen);
            current.complete(false);
            return;
        }
        if (cb.currentViewGen() != sendGen) {
            decrementPending(sendGen);
            cb.onRejectedBeforeSend(true, false);
            current.complete(false);
            return;
        }
        String liveSid = safe(cb.currentSessionId());
        String liveFollow = liveSid.isEmpty() ? safe(cb.followRunId()) : "";
        if (liveSid.isEmpty() && liveFollow.isEmpty()) {
            decrementPending(sendGen);
            cb.onRejectedBeforeSend(false, timedOut);
            current.complete(false);
            return;
        }
        dispatch(sendGen, cb, liveSid, liveFollow, current);
    }

    private void dispatch(
        long sendGen, SendCallback cb, String liveSid, String liveFollow, CompletableFuture<Boolean> current
    ) {
        if (sendGen == activeGen) {
            inFlightCount++;
            activeHttp = current;
        }
        cb.dispatchHttp(liveSid, liveFollow, ok -> {
            if (sendGen == activeGen) {
                inFlightCount = Math.max(0, inFlightCount - 1);
                pendingCount = Math.max(0, pendingCount - 1);
            }
            current.complete(Boolean.TRUE.equals(ok));
        });
    }

    private void decrementPending(long sendGen) {
        if (sendGen == activeGen) {
            pendingCount = Math.max(0, pendingCount - 1);
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
