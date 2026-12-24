package ha.chi.neo;

import android.content.SharedPreferences;

import ha.chi.neo.ui.composer.DraftStore;
import ha.chi.neo.ui.model.ComposerDraftCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ComposerQuotaCodec;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.StreamEventCodec;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.widgets.PermCardStateHelper;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Wave 3A + 3B 纯 JVM 回归测试（草稿多槽/共享缓存/附件重试、权限内容键、回收站解析、流式补丁清空与模型边界）。
 */
public final class ReviewWave3RegressionTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    private static SharedPreferences fakePrefs() {
        Map<String, Object> data = new HashMap<>();
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
            SharedPreferences.Editor.class.getClassLoader(),
            new Class<?>[] { SharedPreferences.Editor.class },
            (proxy, method, args) -> {
                String n = method.getName();
                if ("putString".equals(n)) { data.put((String) args[0], args[1]); return proxy; }
                if ("remove".equals(n)) { data.remove(args[0]); return proxy; }
                if ("clear".equals(n)) { data.clear(); return proxy; }
                if ("commit".equals(n)) return Boolean.TRUE;
                return null;
            }
        );
        return (SharedPreferences) Proxy.newProxyInstance(
            SharedPreferences.class.getClassLoader(),
            new Class<?>[] { SharedPreferences.class },
            (proxy, method, args) -> {
                String n = method.getName();
                if ("getString".equals(n)) {
                    Object v = data.get(args[0]);
                    return v instanceof String s ? s : args[1];
                }
                if ("edit".equals(n)) return editor;
                if ("equals".equals(n)) return proxy == args[0];
                if ("hashCode".equals(n)) return System.identityHashCode(proxy);
                return null;
            }
        );
    }

    public static void main(String[] args) {
        // 1. B2-01/02/03/21: DraftStore shared cache, multi-lost, strict idem drop, attachment-only recovery & reuseIdemIfSame
        SharedPreferences sp = fakePrefs();
        DraftStore storeA = DraftStore.forPreferences(sp);
        DraftStore storeB = DraftStore.forPreferences(sp);
        storeA.saveDraft("sess-X", "draft X", List.of());
        storeB.saveDraft("sess-Y", "draft Y", List.of());
        DraftStore storeC = DraftStore.forPreferences(sp);
        check("draft X".equals(storeC.get("sess-X").text()), "B2-03: two DraftStore instances share cache without erasing sess-X");
        check("draft Y".equals(storeC.get("sess-Y").text()), "B2-03: sess-Y persisted across instances");

        ComposerModels.AttachmentItem img1 = new ComposerModels.AttachmentItem("/ws/a.png", "a.png", "image", 1024, false);
        ComposerModels.AttachmentItem img2 = new ComposerModels.AttachmentItem("/ws/b.png", "b.png", "image", 2048, false);
        storeA.keepSent("sess-M", "msg A", List.of(img1), "idem-A");
        storeA.keepSent("sess-M", "msg B", List.of(), "idem-B");
        check(storeA.getAliveLostList("sess-M").size() == 2, "B2-01: second send preserves first unconfirmed lost slot");
        storeA.dropLost("sess-M", "");
        storeA.dropLost("sess-M", null);
        check(storeA.getAliveLostList("sess-M").size() == 2, "B2-01: empty/null idem never drops unconfirmed lost");
        check("idem-A".equals(storeA.reuseIdemIfSame("sess-M", "msg A", List.of(img1))), "B2-02: exact text+att retry reuses idem-A");
        check(storeA.reuseIdemIfSame("sess-M", "msg A", List.of()) == null, "B2-02: removing attachment does NOT reuse idem-A");
        check(storeA.reuseIdemIfSame("sess-M", "msg A", List.of(img2)) == null, "B2-02: different attachment does NOT reuse idem-A");
        storeA.dropLost("sess-M", "idem-B");
        check(storeA.getAliveLostList("sess-M").size() == 1 && "idem-A".equals(storeA.getAliveLost("sess-M").idem()),
            "B2-01: confirming B leaves A recoverable");

        // Pure-attachment lost slot survives encode/decode and isAlive
        storeA.keepSent("sess-P", "", List.of(img1), "idem-P");
        check(storeA.getAliveLost("sess-P") != null && "idem-P".equals(storeA.getAliveLost("sess-P").idem()),
            "B2-21: attachment-only lost slot is alive");
        check("idem-P".equals(storeA.reuseIdemIfSame("sess-P", "", List.of(img1))),
            "B2-02/21: attachment-only retry reuses idem-P");
        String encoded = ComposerDraftCodec.encodeDraftMap(Map.of("sess-M", storeA.get("sess-M"), "sess-P", storeA.get("sess-P")));
        Map<String, ComposerModels.DraftSlot> decoded = ComposerDraftCodec.decodeDraftMap(encoded);
        check(decoded.get("sess-P").lost() != null && decoded.get("sess-P").lost().isAlive(System.currentTimeMillis()),
            "B2-21: attachment-only lost round-trips via ComposerDraftCodec");

        // Async draft save updates in-memory cache immediately and never clobbers newer sync writes
        SharedPreferences spAsync = fakePrefs();
        DraftStore asyncStore = DraftStore.forPreferences(spAsync);
        asyncStore.saveDraftAsync("sess-async", "first async draft", List.of());
        check("first async draft".equals(asyncStore.get("sess-async").text()),
            "saveDraftAsync updates in-memory cache synchronously");
        asyncStore.saveDraft("sess-async", "newer sync draft", List.of());
        DraftStore.awaitPendingAsyncWritesForTest();
        String persistedAsyncRaw = spAsync.getString("drafts_json", "");
        Map<String, ComposerModels.DraftSlot> persistedAsync = ComposerDraftCodec.decodeDraftMap(persistedAsyncRaw);
        check(persistedAsync.get("sess-async") != null
                && "newer sync draft".equals(persistedAsync.get("sess-async").text()),
            "older saveDraftAsync cannot clobber newer sync saveDraft");
        asyncStore.saveDraftAsync("sess-async", "final async draft", List.of());
        DraftStore.awaitPendingAsyncWritesForTest();
        Map<String, ComposerModels.DraftSlot> persistedFinal = ComposerDraftCodec.decodeDraftMap(spAsync.getString("drafts_json", ""));
        check(persistedFinal.get("sess-async") != null
                && "final async draft".equals(persistedFinal.get("sess-async").text()),
            "saveDraftAsync persists latest draft off main thread");

        // 2. B2-13: PermCardStateHelper content renderKey & cross-holder submitting lock
        PermCardStateHelper.clearAllForTest();
        PermCardBlock pb = new PermCardBlock("blk1", "m1", "assistant", "p1", "AskUserQuestion", "sum", "det", "", false);
        LiveStatusModels.PendingPermInfo live1 = new LiveStatusModels.PendingPermInfo(
            "p1", "r1", "AskUserQuestion", "AskUserQuestion", "sum", "", "", "",
            List.of("ruleA"), false, "", "", true, false,
            List.of(new LiveStatusModels.PermQuestion("Q1", List.of(new LiveStatusModels.PermOption("OptA", "d1")), false)));
        LiveStatusModels.PendingPermInfo live2 = new LiveStatusModels.PendingPermInfo(
            "p1", "r1", "AskUserQuestion", "AskUserQuestion", "sum", "", "", "",
            List.of("ruleB"), false, "", "", true, false,
            List.of(new LiveStatusModels.PermQuestion("Q1", List.of(new LiveStatusModels.PermOption("OptB", "d1")), false)));
        String rk1 = PermCardStateHelper.buildRenderKey(pb, live1, false, false, null);
        String rk2 = PermCardStateHelper.buildRenderKey(pb, live2, false, false, null);
        check(!rk1.equals(rk2), "B2-13: equal-count option/suggestion change produces distinct renderKey");
        check(PermCardStateHelper.markSubmitting("r1", "p1"), "B2-13: first markSubmitting succeeds");
        check(!PermCardStateHelper.markSubmitting("r1", "p1"), "B2-13: duplicate submit blocked across holders");
        check(PermCardStateHelper.isSubmitting("r1", "p1"), "B2-13: isSubmitting reflects in-flight state");
        PermCardStateHelper.clearSubmitting("r1", "p1");
        check(!PermCardStateHelper.isSubmitting("r1", "p1"), "B2-13: clearSubmitting unlocks retry on failure");

        // 3. B3-19: NativeDrawerClient.parseRestoreTrashBody rejects corrupt/ambiguous bodies
        check(NativeDrawerClient.parseRestoreTrashBody("{\"ok\":true,\"done\":[\"s1\"],\"failed\":[]}").ok(),
            "B3-19: valid restore receipt succeeds");
        check(!NativeDrawerClient.parseRestoreTrashBody("{\"ok\":true,\"done\":[],\"failed\":[{\"id\":\"s1\",\"error\":\"busy\"}]}").ok(),
            "B3-19: non-empty failed reports failure");
        check(!NativeDrawerClient.parseRestoreTrashBody("{\"ok\":tr").ok(),
            "B3-19: truncated JSON must NOT report success");
        check(!NativeDrawerClient.parseRestoreTrashBody("[]").ok(),
            "B3-19: non-object JSON must NOT report success");
        check(!NativeDrawerClient.parseRestoreTrashBody("{}").ok(),
            "B3-19: empty object missing ok/done must NOT report success");

        // 4. B5-11 (Java): ToolGroupBlock.applyEntryPatchesFromMaps explicit empty outputPreview clears old preview
        ToolGroupBlock tg = new ToolGroupBlock("g1", "m1", "assistant", "思考", "", "running", false,
            List.of(new ToolEntry("th1", "thinking", "思考过程", "10 字", "", "hello world", "running")));
        ToolGroupBlock tgKeep = tg.applyEntryPatchesFromMaps(List.of(Map.of("id", "th1", "summary", "5 字")));
        check("hello world".equals(tgKeep.items().get(0).outputPreview()),
            "B5-11: absent outputPreview preserves existing preview");
        ToolGroupBlock tgCleared = tg.applyEntryPatchesFromMaps(List.of(Map.of("id", "th1", "outputPreview", "", "status", "done")));
        check("".equals(tgCleared.items().get(0).outputPreview()) && "done".equals(tgCleared.items().get(0).status()),
            "B5-11: explicit empty outputPreview clears preview text");

        // 5. B6-21: StreamEventCodec reads nested usage.context_window
        NativeStreamEvent evSnake = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"run_end\",\"sessionId\":\"s1\",\"runId\":\"r1\",\"usage\":{\"context_tokens\":12000,\"context_window\":200000,\"output_tokens\":300}}");
        NativeStreamEvent evCamel = StreamEventCodec.decodeStreamEvent(
            "{\"type\":\"run_end\",\"sessionId\":\"s1\",\"runId\":\"r1\",\"usage\":{\"contextTokens\":12000,\"contextWindow\":200000,\"outputTokens\":300}}");
        check(evSnake instanceof NativeStreamEvent.RunLifecycle rs && rs.contextWindow() == 200000,
            "B6-21: run_end reads nested usage.context_window");
        check(evCamel instanceof NativeStreamEvent.RunLifecycle rc && rc.contextWindow() == 200000,
            "B6-21: run_end reads nested usage.contextWindow");

        // 7. B6-25: ComposerQuotaCodec supports credits-only (including 0) and saturates huge credits without wraparound
        ComposerModels.QuotaBrief zeroCr = ComposerQuotaCodec.parseLoginQuota("{\"loggedIn\":true,\"limits\":{\"credits\":0}}", "");
        check(zeroCr.hasData() && zeroCr.credits() == 0 && zeroCr.percent() < 0.0,
            "B6-25: credits=0 is valid data with no fabricated percentage");
        ComposerModels.QuotaBrief posCr = ComposerQuotaCodec.parseLoginQuota("{\"loggedIn\":true,\"limits\":{\"credits\":420}}", "");
        check(posCr.hasData() && posCr.credits() == 420 && posCr.percent() < 0.0,
            "B6-25: positive credits-only is preserved");
        ComposerModels.QuotaBrief hugeCr = ComposerQuotaCodec.parseLoginQuota("{\"loggedIn\":true,\"limits\":{\"credits\":3000000000}}", "");
        check(hugeCr.hasData() && hugeCr.credits() == Integer.MAX_VALUE,
            "B6-25: huge credits saturates to Integer.MAX_VALUE instead of wrapping negative");
        ComposerModels.QuotaBrief emptyLim = ComposerQuotaCodec.parseLoginQuota("{\"loggedIn\":true,\"limits\":{}}", "");
        check(!emptyLim.hasData(), "B6-25: empty limits without buckets or credits remains EMPTY");

        System.out.println("PASS ReviewWave3RegressionTest (" + checks + " checks)");
    }
}
