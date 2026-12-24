package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.ComponentCallbacks2;
import android.os.Bundle;
import android.os.Parcel;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;

import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.widgets.RichTextFormatter;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Random;

/**
 * 正式包内置的本地手动压测第二部分：混沌毁灭档关卡执行器（仅手动触发；L7 劈裂毒丸 / L8 多指+2MB+Binder / L9 低内存 / L10 雪崩 / 静置 0 帧）。
 */
final class ChaosDestructionStages {
    private ChaosDestructionStages() {}

    /** L7：UTF-8 劈裂字节毒丸 + 400 层嵌套 + 单行 30 万字符无空格代码 + Zalgo/RTL/NUL 核弹。 */
    static void runL7Poison(NativePerfBenchFixtures.StageHost h, Runnable next) {
        int badUtf8 = ChaosFixtures.runByteSplitUtf8Torture(h.seed());
        List<UiBlock> poisons = ChaosFixtures.buildL7PoisonBlocks();
        ChaosMetrics.Bucket b = h.begin("l7_byte_split_poison", "L7 劈裂字节 + 30万字单行 + Zalgo/RTL/NUL 毒丸");
        b.corruptChars = badUtf8;
        long t0 = System.nanoTime();
        h.blackbox().recordPoison("L7 inject: 400-nest + 50-Zalgo + 300k-single-line");
        NativePerfBenchFixtures.setBlocks(h, poisons, false);
        b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
        h.ui().postDelayed(() -> {
            if (h.isStopped()) { h.end(b, next); return; }
            h.rv().scrollBy(0, h.theme().dp(260));
            h.ui().postDelayed(() -> h.end(b, next), 260L);
        }, 220L);
    }

    /** L8：多指并发触摸 Monkey + 输入框 2MB 粘贴核弹 + Activity.onSaveInstanceState Parcel 1MB 检测。 */
    static void runL8MultiTouchAndBinder(NativePerfBenchFixtures.StageHost h, Runnable next) {
        NativePerfBenchFixtures.setBlocks(h, h.baseBlocks(), false);
        String twoMb = ChaosFixtures.buildTwoMbPastePayload();
        h.ui().postDelayed(() -> {
            if (h.isStopped()) { next.run(); return; }
            ChaosMetrics.Bucket b = h.begin("l8_multitouch_2mb_binder", "L8 多指并发 + 2MB 输入核弹 + Binder 1MB 检");
            b.checkParcel = true;
            long t0 = System.nanoTime();
            b.parcelBytes = measureSaveInstanceParcelBytes(h.act(), h.blackbox());
            EditText nukeInput = new EditText(h.act());
            nukeInput.setVisibility(View.INVISIBLE);
            h.root().addView(nukeInput, new FrameLayout.LayoutParams(h.theme().dp(300), h.theme().dp(60)));
            try {
                nukeInput.setText(twoMb);
                if (nukeInput.getText() != null && nukeInput.getText().length() > 100) {
                    nukeInput.getText().delete(0, 100);
                    nukeInput.setText("");
                }
            } catch (Throwable t) {
                h.blackbox().recordPoison("L8 2MB EditText: " + t.getClass().getSimpleName());
                b.ghostCount++;
            } finally {
                h.root().removeView(nukeInput);
            }
            b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
            dispatchMultiPointerStormAsync(h, b, () -> h.ui().postDelayed(() -> h.end(b, next), 120L));
        }, 120L);
    }

    private static int measureSaveInstanceParcelBytes(Activity act, ChaosBlackbox bb) {
        Parcel p = Parcel.obtain();
        try {
            Bundle out = new Bundle();
            try {
                Method m = Activity.class.getDeclaredMethod("onSaveInstanceState", Bundle.class);
                m.setAccessible(true);
                m.invoke(act, out);
            } catch (Throwable reflErr) {
                if (act.getWindow() != null) out.putBundle("window", act.getWindow().saveHierarchyState());
            }
            out.writeToParcel(p, 0);
            return p.dataSize();
        } catch (Throwable t) {
            bb.recordPoison("L8 Parcel err: " + t.getMessage());
            return -1;
        } finally {
            p.recycle();
        }
    }

    private static void dispatchMultiPointerStormAsync(NativePerfBenchFixtures.StageHost h, ChaosMetrics.Bucket b, Runnable done) {
        RecyclerView rv = h.rv();
        Random rnd = new Random(h.seed() ^ 0x8888L);
        int w = Math.max(200, rv.getWidth());
        int height = Math.max(400, rv.getHeight());
        MotionEvent.PointerProperties[] props = { new MotionEvent.PointerProperties(), new MotionEvent.PointerProperties() };
        props[0].id = 0; props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        props[1].id = 1; props[1].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] coords = { new MotionEvent.PointerCoords(), new MotionEvent.PointerCoords() };
        final int[] round = { 0 };
        Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            @Override public void doFrame(long ns) {
                if (h.isStopped() || round[0]++ >= 16) { done.run(); return; }
                long t0 = System.nanoTime();
                long down = SystemClock.uptimeMillis();
                try {
                    MotionEvent eDown = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, w * 0.5f, height * 0.6f, 0);
                    rv.dispatchTouchEvent(eDown); eDown.recycle();
                    coords[0].x = w * 0.45f; coords[0].y = height * 0.6f; coords[0].pressure = 1f; coords[0].size = 1f;
                    coords[1].x = w * 0.55f; coords[1].y = height * 0.4f; coords[1].pressure = 1f; coords[1].size = 1f;
                    MotionEvent pDown = MotionEvent.obtain(down, down + 4,
                        MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0);
                    rv.dispatchTouchEvent(pDown); pDown.recycle();
                    for (int step = 1; step <= 4; step++) {
                        coords[0].y = height * 0.6f - step * 35f + rnd.nextInt(15);
                        coords[1].y = height * 0.4f + step * 25f - rnd.nextInt(15);
                        MotionEvent mv = MotionEvent.obtain(down, down + step * 8L, MotionEvent.ACTION_MOVE,
                            2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0);
                        rv.dispatchTouchEvent(mv); mv.recycle();
                    }
                    MotionEvent pUp = MotionEvent.obtain(down, down + 40,
                        MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        2, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0);
                    rv.dispatchTouchEvent(pUp); pUp.recycle();
                    MotionEvent eCancel = MotionEvent.obtain(down, down + 44, MotionEvent.ACTION_CANCEL, w * 0.5f, height * 0.5f, 0);
                    rv.dispatchTouchEvent(eCancel); eCancel.recycle();
                } catch (Throwable t) {
                    b.ghostCount++;
                }
                b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
                Choreographer.getInstance().postFrameCallback(this);
            }
        });
    }

    /** L9：依次派发 TRIM_MEMORY_RUNNING_LOW → CRITICAL → COMPLETE + 缓存清空冷恢复校验。 */
    static void runL9TrimMemory(NativePerfBenchFixtures.StageHost h, Runnable next) {
        ChaosMetrics.Bucket b = h.begin("l9_trim_memory_recovery", "L9 低内存三级催命 + 缓存清空冷恢复");
        b.checkLeak = true;
        long t0 = System.nanoTime();
        try {
            h.act().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW);
            h.act().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
            h.act().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE);
            RichTextFormatter.warmMetricsFromTheme(h.act(), h.theme());
            long g = h.nextViewGen();
            h.store().setState(NativePerfBenchFixtures.stateWithGen(g, h.nextSeq(), h.baseBlocks(), false, h.expandedGroups()));
        } catch (Throwable t) {
            h.blackbox().recordPoison("L9 trim err: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            b.ghostCount++;
        }
        b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
        h.ui().postDelayed(() -> h.endWithGc(b, next), 140L);
    }

    /** L10：8 秒冻结后 5,000 条积压 SSE 事件瞬时雪崩解冻验证（验证单帧合批零丢失、不冲垮主线程）。 */
    static void runL10FreezeAvalanche(NativePerfBenchFixtures.StageHost h, Runnable next) {
        long g = h.nextViewGen();
        h.store().setState(NativePerfBenchFixtures.stateWithGen(g, h.nextSeq(), h.baseBlocks(), true, h.expandedGroups()));
        int baseN = h.baseBlocks().size();
        NativeStreamEvent.PatchBlocks[] backlog = new NativeStreamEvent.PatchBlocks[5000];
        String sid = "chaos-s-" + g;
        for (int i = 0; i < 5000; i++) {
            ParagraphBlock tail = new ParagraphBlock("l10-tail", "m-l10", "assistant", "body", 0, 0, "", false,
                "雪崩恢复最终态 seq=" + i + " (共 5000 条积压事件已单帧合批)", List.of());
            backlog[i] = new NativeStreamEvent.PatchBlocks(sid, "run-10", "m-l10", 1, 0, 1, List.of(tail));
        }
        ChaosMetrics.Bucket b = h.begin("l10_freeze_avalanche", "L10 冻结解冻 5000 事件雪崩合批自愈");
        ChatFrameBatcher batcher = new ChatFrameBatcher(h.store(), h.ui(), null);
        batcher.reset(g);
        long t0 = System.nanoTime();
        for (int i = 0; i < 5000; i++) batcher.enqueue(g, backlog[i]);
        batcher.flushFrame();
        b.recordWorkMs((System.nanoTime() - t0) / 1_000_000.0);
        List<UiBlock> cur = h.store().getState().blocks();
        boolean ok = cur.size() == baseN + 1 && cur.get(cur.size() - 1) instanceof ParagraphBlock pb && pb.text().contains("seq=4999");
        if (!ok) b.ghostCount++;
        h.ui().postDelayed(() -> h.end(b, next), 220L);
    }

    static void runIdleZeroRedraw(NativePerfBenchFixtures.StageHost h, Runnable next) {
        IdleFrameProbe probe = h.idleProbe();
        probe.arm(h.root());
        h.expandedGroups().clear();
        h.rv().stopScroll();
        h.setBannerVisible(false);
        NativePerfBenchFixtures.setBlocks(h, h.baseBlocks(), false);
        h.ui().postDelayed(() -> {
            if (h.isStopped()) { next.run(); return; }
            probe.beginIdle();
            ChaosMetrics.Bucket b = h.begin("idle_zero_redraw", "纯静置 1.5s 零空转重绘审计");
            b.checkIdle = true;
            h.ui().postDelayed(() -> {
                probe.stop(true);
                if (!b.totals.isEmpty() || probe.idleDraws() > 0) {
                    h.blackbox().recordPoison("idle diag: fm=" + b.totals.size() + " vtoDraws=" + probe.idleDraws() + "; see idleFrameTrace");
                }
                h.end(b, next);
            }, 1500L);
        }, 850L);
    }
}
