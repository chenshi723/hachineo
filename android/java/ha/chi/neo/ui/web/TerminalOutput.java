package ha.chi.neo.ui.web;

import android.os.Handler;

import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.net.TerminalGatewayClient;
import ha.chi.neo.ui.net.TerminalGatewayClient.StreamScope;
import ha.chi.neo.ui.net.TerminalSseReader;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** Reads signed PTY output off the UI thread; only one bounded message can await the renderer. */
final class TerminalOutput {
    private static final int CHUNK = 16 * 1024;
    private static final long FIRST_REPLAY_MS = 10000, ACK_MS = 8000;

    enum State { CONNECTED, WAITING, FAILED, MISSING }
    @FunctionalInterface interface Listener { void state(long generation, State state); }

    private final Handler ui;
    private final TerminalGatewayClient gateway;
    private final Consumer<String> post;
    private final Listener listener;
    private final ThreadPoolExecutor reader = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(4), r -> new Thread(r, "native-terminal-output"));
    private Run current;

    TerminalOutput(Handler ui, TerminalGatewayClient gateway, Consumer<String> post, Listener listener) {
        this.ui = ui;
        this.gateway = gateway;
        this.post = post;
        this.listener = listener;
        reader.allowCoreThreadTimeOut(true);
    }

    void bind(String id, long generation, StreamScope scope) {
        Run run = new Run(id, generation, scope);
        current = run;
        ui.postDelayed(run.deadline, FIRST_REPLAY_MS);
    }

    void subscribe(long generation) {
        Run run = current;
        if (run == null || run.generation != generation || run.task != null || reader.isShutdown()) return;
        try {
            run.task = reader.submit(() -> read(run));
        } catch (RejectedExecutionException rejected) {
            reader.purge();
            if (reader.isShutdown() || current != run) return;
            try {
                run.task = reader.submit(() -> read(run));
            } catch (RejectedExecutionException ignored) {
                ui.post(() -> signal(run, State.FAILED));
            }
        }
    }

    void acknowledge(long generation, long serial, boolean accepted) {
        Run run = current;
        if (run == null || run.generation != generation) return;
        Packet packet = run.pending;
        if (packet != null && packet.serial == serial) packet.done.complete(accepted);
    }

    void clear() {
        Run run = current;
        current = null;
        if (run == null) return;
        ui.removeCallbacks(run.deadline);
        run.scope.close();
        if (run.task != null) run.task.cancel(true);
        reader.purge();
    }

    void destroy() {
        clear();
        reader.shutdownNow();
    }

    private final class Run {
        final String id;
        final long generation;
        final StreamScope scope;
        final Runnable deadline = () -> signal(this, State.FAILED);
        Future<?> task;
        boolean timingReplay = true;
        volatile Packet pending;
        long serial;

        Run(String id, long generation, StreamScope scope) {
            this.id = id;
            this.generation = generation;
            this.scope = scope;
        }
    }

    private record Packet(long serial, CompletableFuture<Boolean> done) {}

    private void signal(Run run, State state) {
        if (run != current) return;
        switch (state) {
            case CONNECTED -> {
                run.timingReplay = false;
                ui.removeCallbacks(run.deadline);
            }
            case FAILED, MISSING -> clear();
            case WAITING -> {
                // One deadline for the whole reconnect window, not a fresh timeout per attempt.
                if (!run.timingReplay) {
                    run.timingReplay = true;
                    ui.postDelayed(run.deadline, FIRST_REPLAY_MS);
                }
            }
        }
        listener.state(run.generation, state);
    }

    private void read(Run run) {
        long delay = 500;
        while (run.scope.isOpen()) {
            // One replay per connection. Live bytes must not overtake its snapshot.
            boolean[] replay = {false}, exited = {false};
            try (var stream = gateway.stream(run.id, run.scope)) {
                TerminalSseReader.read(stream, (event, json) -> {
                    if (!run.scope.isOpen()) return false;
                    boolean isReplay = "replay".equals(event);
                    if (isReplay && replay[0] || !isReplay && !replay[0]) {
                        throw new IOException("Unexpected terminal event order");
                    }
                    deliver(run, event, json);
                    if (isReplay) {
                        replay[0] = true;
                        ui.post(() -> signal(run, State.CONNECTED));
                    }
                    exited[0] = "exit".equals(event);
                    return !exited[0];
                });
                if (exited[0]) return;
            } catch (TerminalGatewayClient.Failure error) {
                if (error.status == 404) { ui.post(() -> signal(run, State.MISSING)); return; }
            } catch (IOException interruptedOrDisconnected) {
                // No output is logged. A subsequent replay fills the gap after any transient error.
            }
            if (!run.scope.isOpen() || Thread.currentThread().isInterrupted()) return;
            ui.post(() -> signal(run, State.WAITING));
            if (replay[0]) delay = 500;
            try { Thread.sleep(delay); }
            catch (InterruptedException stop) { Thread.currentThread().interrupt(); return; }
            delay = Math.min(5000, delay * 2);
        }
    }

    private void deliver(Run run, String event, String json) throws IOException {
        int start = 0;
        do {
            if (!run.scope.isOpen()) throw new IOException("Terminal output closed");
            int end = Math.min(json.length(), start + CHUNK);
            if (end < json.length() && Character.isHighSurrogate(json.charAt(end - 1))
                    && Character.isLowSurrogate(json.charAt(end))) end--;
            Packet packet = new Packet(++run.serial, new CompletableFuture<>());
            String message = JsonWriter.stringify(Map.of("type", "frame", "generation", run.generation,
                "serial", packet.serial, "event", event, "json", json.substring(start, end), "more", end < json.length()));
            run.pending = packet;
            ui.post(() -> {
                if (run == current && run.scope.isOpen()) post.accept(message);
            });
            try {
                if (!packet.done.get(ACK_MS, TimeUnit.MILLISECONDS)) throw new IOException("Invalid terminal output");
            } catch (TimeoutException stalled) {
                run.scope.close();
                ui.post(() -> signal(run, State.FAILED));
                throw new IOException("Terminal renderer stopped acknowledging output");
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                throw new IOException("Terminal output cancelled", stop);
            } catch (ExecutionException error) {
                throw new IOException("Terminal output not rendered", error);
            } finally {
                run.pending = null;
            }
            start = end;
        } while (start < json.length());
    }
}
