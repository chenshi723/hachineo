package ha.chi.neo.ui.shell;

import java.util.List;
import java.util.Map;

public final class IdleFrameProbeTest {
    private static StackTraceElement frame(String c, String m) { return new StackTraceElement(c, m, "X.java", 11); }
    public static void main(String[] args) {
        var raw = new StackTraceElement[] {
            frame(IdleFrameProbe.class.getName() + "$Phase", "record"),
            frame(NativePerfBench.class.getName() + "$BenchSession$1", "onDescendantInvalidated"),
            frame("android.view.View", "onDrawScrollBars"), frame("android.view.View", "draw") };
        var caller = IdleFrameProbe.callerFrames(raw);
        if (!caller.equals(List.of("android.view.View.onDrawScrollBars:11", "android.view.View.draw:11")))
            throw new AssertionError(caller);
        var async = IdleFrameProbe.callerFrames(new StackTraceElement[]{frame("android.view.ViewRootImpl$InvalidateOnAnimationRunnable", "run")});
        if (!async.get(0).contains("InvalidateOnAnimationRunnable")) throw new AssertionError("unattributed delivery must remain visible");
        // 显式宿主类前缀（R8 / 重命名安全）：匹配到的宿主钩子帧跳过，非宿主同名方法帧保留
        var renamedStack = new StackTraceElement[] {
            frame(IdleFrameProbe.class.getName() + "$Phase", "record"),
            frame("a.b.RenamedHost$1", "requestLayout"),
            frame("com.example.RealWidget", "requestLayout"),
            frame("android.view.View", "draw"),
        };
        var explicit = IdleFrameProbe.callerFrames(renamedStack, "a.b.RenamedHost");
        if (!explicit.equals(List.of("com.example.RealWidget.requestLayout:11", "android.view.View.draw:11")))
            throw new AssertionError("explicit host prefix filtering failed: " + explicit);
        var withPrefix = new IdleFrameProbe(NativePerfBench.class.getName());
        withPrefix.stop(false);
        if (withPrefix.armedEver() || withPrefix.idleDraws() != 0) throw new AssertionError("prefixed probe not armed");
        var empty = new IdleFrameProbe();
        empty.stop(false);
        if (empty.armedEver() || empty.idleDraws() != 0 || !Boolean.FALSE.equals(empty.report().get("complete")))
            throw new AssertionError("no diagnosis when not armed");
        if (!((Map<?,?>)empty.report().get("idle")).get("timeline").equals(List.of())) throw new AssertionError("empty trace");
        System.out.println("PASS IdleFrameProbeTest");
    }
}
