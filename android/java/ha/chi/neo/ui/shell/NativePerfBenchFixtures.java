package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.os.Handler;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.chat.core.ChatAdapter;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.MathBlock;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.BlockShellFrame;
import ha.chi.neo.ui.widgets.EdgeFadeOverlay;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 正式包内置的本地手动压测宿主契约、统计器、战报拼装与回调桩（供 NativePerfBench / Chaos* 使用，启动不运行、严禁含业务写操作）。
 */
final class NativePerfBenchFixtures {
    interface StageHost {
        Activity act();
        Handler ui();
        NativeTheme theme();
        FrameLayout root();
        RecyclerView rv();
        LinearLayoutManager lm();
        ChatAdapter adapter();
        EdgeFadeOverlay edgeFade();
        Store<ChatState> store();
        Set<String> expandedGroups();
        List<UiBlock> baseBlocks();
        long seed();
        boolean isStopped();
        long nextSeq();
        long nextViewGen();
        long currentViewGen();
        ChaosBlackbox blackbox();
        void setBannerVisible(boolean visible);
        IdleFrameProbe idleProbe();
        ChaosMetrics.Bucket begin(String id, String label);
        void end(ChaosMetrics.Bucket bucket, Runnable next);
        void endWithGc(ChaosMetrics.Bucket bucket, Runnable next);
        void applyTheme(NativeTheme next);
    }

    private NativePerfBenchFixtures() {}

    static void setBlocks(StageHost h, List<UiBlock> blocks, boolean streaming) {
        long t0 = System.nanoTime();
        h.store().setState(stateWithGen(h.currentViewGen(), h.nextSeq(), blocks, streaming, h.expandedGroups()));
        long dt = System.nanoTime() - t0;
        if (dt > 50_000_000L) {
            h.blackbox().recordPoison("setBlocks slow " + (dt / 1_000_000L) + "ms size=" + blocks.size());
        }
    }

    static ChatState stateWithGen(long gen, long seq, List<UiBlock> blocks, boolean streaming, Set<String> exp) {
        return new ChatState(gen, "chaos-s-" + gen, "Chaos", "/ws", 1, blocks, List.of(), Map.of(),
            "0:0", false, false, false, streaming, true, "", exp, seq, 0L, 0);
    }

    static Map<String, Object> buildReportMap(
        String presetName, long seed, boolean debuggable, NativeTheme initTheme,
        float refreshHz, DisplayMetrics dm, double basePssMb, double peakPssMb, double endPssMb,
        float peakTempC, String trip, String outDir, List<ChaosMetrics.Bucket> results, IdleFrameProbe idleProbe
    ) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("preset", presetName);
        meta.put("seed", seed);
        meta.put("debuggable", debuggable);
        meta.put("skin", initTheme.skin);
        meta.put("dark", initTheme.dark);
        meta.put("refreshHz", Math.round(refreshHz * 10.0) / 10.0);
        meta.put("windowPx", dm.widthPixels + "x" + dm.heightPixels);
        meta.put("density", NativeParityIo.round2(dm.density));
        meta.put("peakTempC", Math.round(peakTempC * 10.0) / 10.0);
        meta.put("timestampMs", System.currentTimeMillis());

        int redCnt = 0;
        int yellowCnt = 0;
        int totalFb = 0;
        Map<String, Object> scMap = new LinkedHashMap<>();
        for (ChaosMetrics.Bucket b : results) {
            if (ChaosMetrics.GRADE_RED.equals(b.grade)) redCnt++;
            else if (ChaosMetrics.GRADE_YELLOW.equals(b.grade)) yellowCnt++;
            totalFb += b.fallbacks;
            scMap.put(b.id, b.toMap(refreshHz));
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalStages", results.size());
        summary.put("redCount", redCnt);
        summary.put("yellowCount", yellowCnt);
        summary.put("totalFallbacks", totalFb);
        summary.put("pssBaseMb", Math.round(basePssMb * 10.0) / 10.0);
        summary.put("pssPeakMb", Math.round(peakPssMb * 10.0) / 10.0);
        summary.put("pssEndMb", Math.round(endPssMb * 10.0) / 10.0);
        summary.put("circuitTrip", trip);
        summary.put("outDir", outDir);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("meta", meta);
        report.put("summary", summary);
        report.put("scenarios", scMap);
        if (idleProbe.armedEver()) report.put("idleFrameTrace", idleProbe.report());
        return report;
    }

    static ChatState stateOf(long seq, List<UiBlock> blocks, boolean streaming, Set<String> expandedTools) {
        return new ChatState(
            1L, "bench-session", "Bench", "/ws", 1,
            blocks, List.of(), Map.of(),
            "0:0", false, false, false,
            streaming, true, "",
            expandedTools == null ? Collections.emptySet() : expandedTools,
            seq, 0L, 0
        );
    }

    static int countViews(View root) {
        if (root == null) return 0;
        int total = 1;
        if (root instanceof ViewGroup vg) {
            for (int i = 0, n = vg.getChildCount(); i < n; i++) {
                total += countViews(vg.getChildAt(i));
            }
        }
        return total;
    }

    static int countTrippedFallbacks(View root) {
        if (root == null) return 0;
        int tripped = (root instanceof BlockShellFrame bsf && bsf.isTripped()) ? 1 : 0;
        if (root instanceof ViewGroup vg) {
            for (int i = 0, n = vg.getChildCount(); i < n; i++) {
                tripped += countTrippedFallbacks(vg.getChildAt(i));
            }
        }
        return tripped;
    }

    static BlockHostCallbacks makeCallbacks(Set<String> expandedGroups) {
        Set<String> expandedSteps = new HashSet<>();
        return new BlockHostCallbacks() {
            @Override public void onCopyText(String text, String label) {}
            @Override public void onLinkClick(String url) {}
            @Override public void onImageClick(ImageBlock block) {}
            @Override public void onMathCardClick(MathBlock block) {}
            @Override public void onToggleToolGroup(String blockId) {}
            @Override public void onLongPressMessage(String msgId) {}
            @Override public boolean isToolGroupExpanded(String blockId) { return expandedGroups.contains(blockId); }
            @Override public int getCodeScrollX(String blockId) { return 0; }
            @Override public void saveCodeScrollX(String blockId, int scrollX) {}
            @Override public boolean isToolStepExpanded(String entryId) { return expandedSteps.contains(entryId); }
            @Override public void setToolStepExpanded(String entryId, boolean expanded) {
                if (expanded) expandedSteps.add(entryId); else expandedSteps.remove(entryId);
            }
        };
    }
}
