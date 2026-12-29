package ha.chi.neo.ui.shell;

import android.os.SystemClock;
import android.view.View;
import android.view.ViewTreeObserver;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Passive UI-thread probe. A request can coalesce with another or never result in a draw. */
final class IdleFrameProbe implements ViewTreeObserver.OnDrawListener {
    private static final int MAX_EVENTS = 384, MAX_STACKS = 100;
    private View root;
    private Phase phase;
    private final Phase settle, idle;
    private boolean completed;

    IdleFrameProbe() {
        this((Predicate<StackTraceElement>) null);
    }

    IdleFrameProbe(String hostClassPrefix) {
        this(skipHostHooks(hostClassPrefix));
    }

    IdleFrameProbe(Predicate<StackTraceElement> skipHostFrame) {
        this.settle = new Phase(skipHostFrame);
        this.idle = new Phase(skipHostFrame);
    }

    static Predicate<StackTraceElement> skipHostHooks(String hostClassPrefix) {
        if (hostClassPrefix == null || hostClassPrefix.isEmpty()) return null;
        return f -> f != null && f.getClassName().startsWith(hostClassPrefix) && isHostHookMethod(f.getMethodName());
    }

    private static boolean isHostHookMethod(String methodName) {
        return "onDescendantInvalidated".equals(methodName) || "requestLayout".equals(methodName);
    }

    void arm(View windowRoot) {
        root = windowRoot;
        phase = settle;
        settle.start = SystemClock.uptimeMillis();
        root.getViewTreeObserver().addOnDrawListener(this);
    }

    void beginIdle() { if (root != null) { phase = idle; idle.start = SystemClock.uptimeMillis(); } }

    void stop(boolean complete) {
        if (root == null) return;
        ViewTreeObserver vto = root.getViewTreeObserver();
        if (vto.isAlive()) vto.removeOnDrawListener(this);
        root = null;
        phase = null;
        completed = complete;
    }

    boolean armedEver() { return settle.start != 0; }
    int idleDraws() { return idle.draws; }

    Map<String, Object> report() {
        return Map.of("complete", completed, "settle", settle.report(), "idle", idle.report());
    }

    @Override public void onDraw() {
        if (phase != null) { phase.draws++; phase.record("treeDraw", null); }
    }

    void rootLayoutRequest(View target) { if (phase != null) phase.record("rootRequestLayout", target); }

    void descendant(View target) { if (phase != null) phase.record("descendantInvalidated", target); }

    static final class Phase {
        private final Predicate<StackTraceElement> skipHostFrame;
        long start;
        int draws, omitted, stackCount;
        final Map<String, Integer> counts = new LinkedHashMap<>();
        final List<Entry> entries = new ArrayList<>();

        Phase(Predicate<StackTraceElement> skipHostFrame) {
            this.skipHostFrame = skipHostFrame;
        }

        void record(String event, View view) {
            String type = view == null ? "" : view.getClass().getSimpleName();
            String key = type.isEmpty() ? event : event + ":" + type;
            int n = counts.getOrDefault(key, 0) + 1;
            counts.put(key, n);
            if (entries.size() >= MAX_EVENTS) { omitted++; return; }
            // Sample across the window, not just the first burst. Render stack strings after timing ends.
            boolean sample = view != null && stackCount < MAX_STACKS && (n <= 4 || n % 5 == 0);
            StackTraceElement[] stack = sample ? new Throwable().getStackTrace() : null;
            if (sample) stackCount++;
            entries.add(new Entry(SystemClock.uptimeMillis() - start, key, System.identityHashCode(view),
                view == null ? 0 : view.getScrollX(), stack));
        }

        Map<String, Object> report() {
            List<Map<String, Object>> timeline = new ArrayList<>(entries.size());
            for (Entry e : entries) timeline.add(e.asMap(skipHostFrame));
            return Map.of("startUptimeMs", start, "treeDraws", draws, "counts", counts, "timeline", timeline,
                "omittedTimelineEvents", omitted, "sampledStacks", stackCount);
        }
    }

    private record Entry(long ms, String event, int view, int x, StackTraceElement[] stack) {
        Map<String, Object> asMap(Predicate<StackTraceElement> skipHostFrame) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ms", ms); out.put("event", event);
            if (view != 0) { out.put("view", Integer.toHexString(view)); out.put("scrollX", x); }
            if (stack != null) out.put("stack", callerFrames(stack, skipHostFrame));
            return out;
        }
    }

    static List<String> callerFrames(StackTraceElement[] stack) {
        return callerFrames(stack, (Predicate<StackTraceElement>) null);
    }

    static List<String> callerFrames(StackTraceElement[] stack, String hostClassPrefix) {
        return callerFrames(stack, skipHostHooks(hostClassPrefix));
    }

    static List<String> callerFrames(StackTraceElement[] stack, Predicate<StackTraceElement> skipHostFrame) {
        List<String> out = new ArrayList<>();
        boolean seenProbeFrame = false;
        boolean skippedImplicitHook = false;
        for (StackTraceElement f : stack) {
            String c = f.getClassName();
            if (c.startsWith(IdleFrameProbe.class.getName())) {
                seenProbeFrame = true;
                continue;
            }
            if (skipHostFrame != null) {
                if (skipHostFrame.test(f)) continue;
            } else if (seenProbeFrame && !skippedImplicitHook && out.isEmpty() && isHostHookMethod(f.getMethodName())) {
                skippedImplicitHook = true;
                continue;
            }
            out.add(c + "." + f.getMethodName() + ":" + f.getLineNumber());
            if (out.size() == 22) break;
        }
        return out;
    }
}
