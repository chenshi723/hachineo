package ha.chi.neo;

import ha.chi.neo.ui.model.BlockReducer;
import ha.chi.neo.ui.model.ChatState;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.LiveStatusCodec;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.NativeSessionPage;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.model.StreamEventCodec;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolGroupBlock;
import ha.chi.neo.ui.model.ToolResultPatch;
import ha.chi.neo.ui.model.UiBlock;
import ha.chi.neo.ui.model.UiPrefsCodec;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.NativeSseFrameReader;
import ha.chi.neo.ui.store.Store;
import ha.chi.neo.ui.web.BrowserToolPanel;
import ha.chi.neo.ui.web.MathPreviewDialog;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Wave 4 安全边界、协议校验与极端内存防御加固回归测试（纯 JVM）。
 * 覆盖 B1-03~06、B3-04/05/09/11、B5-03/12/18、B6-13~18。
 */
public final class ReviewWave4HardeningTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    private static ParagraphBlock para(String id, String msgId, String text) {
        return new ParagraphBlock(id, msgId, "assistant", "body", 0, 0, "", false, text, List.of());
    }

    public static void main(String[] args) throws Exception {
        testDevBridgeBoundedRead();
        testNativeSseFrameReaderLimitsAndStop();
        testNativeActionAuthoritativeBodies();
        testStoreCommitOrderRegistrationAndIsolation();
        testMiniJsonExactIntsAndBudgets();
        testJsonWriterBounded();
        testStreamEventCodecStrictValidation();
        testBlockReducerContiguousSpanAndToolResultsPruning();
        testLiveStatusGuardConservativeClassification();
        testUiPrefsAllowlist();
        testMathPreviewKatexAssetAllowlist();
        testBrowserToolPanelFloatMtimeParsing();
        System.out.println("PASS ReviewWave4HardeningTest (" + checks + " checks)");
    }

    private static void testDevBridgeBoundedRead() throws Exception {
        byte[] small = "hello-utf8-你好".getBytes(StandardCharsets.UTF_8);
        String ok = DevBridgeClient.readUtf8Bounded(new ByteArrayInputStream(small), 64);
        check("hello-utf8-你好".equals(ok), "B3-04: 有界读取应完整返回合法响应");

        byte[] big = new byte[200];
        java.util.Arrays.fill(big, (byte) 'a');
        boolean threw = false;
        try {
            DevBridgeClient.readUtf8Bounded(new ByteArrayInputStream(big), 100);
        } catch (DevBridgeClient.ResponseTooLargeException e) {
            threw = true;
        }
        check(threw, "B3-04: 超字节上限应抛 ResponseTooLargeException 而非继续分配");
        check(!DevBridgeClient.shouldAutoRetry("GET", 200, false), "B3-04: 200 非重试状态");
        check(!DevBridgeClient.shouldAutoRetry("GET", 413, false), "B3-04: 413 超限非重试状态");
        check(!DevBridgeClient.shouldAutoRetry("POST", 401, false), "B3-04: POST 写操作绝不重试");
    }

    private static void testNativeSseFrameReaderLimitsAndStop() throws Exception {
        String sse = "id: b.1\ndata: {\"a\":1}\n\nid: b.2\ndata: {\"b\":2}\n\n";
        List<String> frames = new ArrayList<>();
        NativeSseFrameReader.read(
            new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
            1024,
            () -> false,
            (id, data) -> {
                frames.add(id + "=" + data);
                return true;
            }
        );
        check(frames.size() == 2 && "b.1={\"a\":1}".equals(frames.get(0)) && "b.2={\"b\":2}".equals(frames.get(1)),
            "B3-05: 正常 SSE 帧应完整按序交付");

        // 超长单行帧必须抛出 IOException 熔断而非无界增长
        String huge = "data: " + "x".repeat(300) + "\n\n";
        boolean capped = false;
        try {
            NativeSseFrameReader.read(
                new ByteArrayInputStream(huge.getBytes(StandardCharsets.UTF_8)),
                128,
                () -> false,
                (id, data) -> true
            );
        } catch (IOException e) {
            capped = true;
        }
        check(capped, "B3-05: 超单帧上限应抛 IOException 熔断");

        // B3-09: isStopped=true 时立停且不投递后续帧
        AtomicBoolean stopped = new AtomicBoolean(false);
        List<String> partial = new ArrayList<>();
        NativeSseFrameReader.read(
            new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
            1024,
            stopped::get,
            (id, data) -> {
                partial.add(id);
                stopped.set(true);
                return true;
            }
        );
        check(partial.size() == 1 && "b.1".equals(partial.get(0)), "B3-09: isStopped 置位后不得投递后续帧");
    }

    private static void testNativeActionAuthoritativeBodies() {
        Map<String, Object> spoofPerm = new LinkedHashMap<>();
        spoofPerm.put("runId", "spoof-run");
        spoofPerm.put("id", "spoof-perm");
        spoofPerm.put("allow", Boolean.TRUE);
        Map<String, Object> permBody = NativeActionClient.buildPermAnswerBody("real-run", "real-perm", spoofPerm);
        check("real-run".equals(permBody.get("runId")), "B3-11: buildPermAnswerBody 不得被 caller 覆盖 runId");
        check("real-perm".equals(permBody.get("id")), "B3-11: buildPermAnswerBody 不得被 caller 覆盖 id");
        check(Boolean.TRUE.equals(permBody.get("allow")), "B3-11: buildPermAnswerBody 保留合法字段 allow");

        Map<String, Object> spoofModel = new LinkedHashMap<>();
        spoofModel.put("id", "other-sess");
        spoofModel.put("reset", Boolean.TRUE);
        spoofModel.put("model", "gemini-4");
        Map<String, Object> patchBody = NativeActionClient.buildSessionModelBody("real-sess", spoofModel, false);
        check("real-sess".equals(patchBody.get("id")), "B3-11: buildSessionModelBody(reset=false) 不得被 patch 覆盖 id");
        check(!patchBody.containsKey("reset"), "B3-11: buildSessionModelBody(reset=false) 不得被 patch 注入 reset");
        check("gemini-4".equals(patchBody.get("model")), "B3-11: buildSessionModelBody(reset=false) 保留合法字段 model");
        Map<String, Object> resetBody = NativeActionClient.buildSessionModelBody("real-sess", spoofModel, true);
        check("real-sess".equals(resetBody.get("id")) && Boolean.TRUE.equals(resetBody.get("reset")) && !resetBody.containsKey("model"),
            "B3-11: buildSessionModelBody(reset=true) 权威绑定 id/reset 并忽略 patch");
    }

    private static void testStoreCommitOrderRegistrationAndIsolation() {
        // B1-03: 异步队列严格按提交顺序投递
        List<Runnable> deferred = new ArrayList<>();
        Store<Integer> asyncStore = new Store<>(0, deferred::add);
        List<Integer> seen = new ArrayList<>();
        asyncStore.subscribe(seen::add);
        while (!deferred.isEmpty()) deferred.remove(0).run();
        seen.clear();

        asyncStore.dispatch(v -> v + 1);
        asyncStore.dispatch(v -> v + 10);
        asyncStore.dispatch(v -> v + 100);
        while (!deferred.isEmpty()) deferred.remove(0).run();
        check(List.of(1, 11, 111).equals(seen), "B1-03: 异步 dispatcher 应严格按提交顺序投递状态");

        // B1-04: 同一监听器重复订阅拥有独立 Registration，取消其一不影响另一个，且取消幂等
        Store<Integer> store = new Store<>(0);
        AtomicInteger hits = new AtomicInteger(0);
        Store.Listener<Integer> same = s -> hits.incrementAndGet();
        Runnable unsub1 = store.subscribe(same);
        Runnable unsub2 = store.subscribe(same);
        hits.set(0);
        unsub1.run();
        unsub1.run(); // 幂等
        store.dispatch(v -> v + 1);
        check(hits.get() == 1, "B1-04: 重复订阅各自独立且取消幂等");
        unsub2.run();
        store.dispatch(v -> v + 1);
        check(hits.get() == 1, "B1-04: 全部取消后不再收到通知");

        // B1-05: reducer 内重入 dispatch 拒绝
        boolean reentrantRejected = false;
        try {
            store.dispatch(v -> {
                store.dispatch(x -> x + 1);
                return v + 1;
            });
        } catch (IllegalStateException e) {
            reentrantRejected = true;
        }
        check(reentrantRejected, "B1-05: reducer 内重入 dispatch 必须抛出 IllegalStateException");

        // B1-06: 2 参构造拒绝 null dispatcher；监听器抛错不阻断其他监听器
        boolean nullDispRejected = false;
        try {
            new Store<>(0, null);
        } catch (NullPointerException e) {
            nullDispRejected = true;
        }
        check(nullDispRejected, "B1-06: 2 参 Store(initial, null) 应拒绝 null dispatcher");

        List<Integer> healthySeen = new ArrayList<>();
        store.subscribe(s -> { if (s > 10) throw new RuntimeException("boom"); });
        store.subscribe(healthySeen::add);
        healthySeen.clear();
        store.setState(42);
        check(List.of(42).equals(healthySeen), "B1-06: 单个监听器抛错不得阻断后续监听器");
    }

    private static void testMiniJsonExactIntsAndBudgets() {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(
            "{\"okInt\":2147483647,\"minInt\":-2147483648,\"overInt\":2147483648,\"frac\":1.5,\"sci\":1e30,\"maxLong\":9223372036854775807,\"str\":\"123\"}"
        ));
        check(Integer.valueOf(Integer.MAX_VALUE).equals(MiniJson.exactInt(m, "okInt")), "B6-13: MAX_VALUE 合法");
        check(Integer.valueOf(Integer.MIN_VALUE).equals(MiniJson.exactInt(m, "minInt")), "B6-13: MIN_VALUE 合法");
        check(MiniJson.exactInt(m, "overInt") == null, "B6-13: 超 int 范围拒绝回绕");
        check(MiniJson.exactInt(m, "frac") == null, "B6-13: 小数拒绝截断");
        check(MiniJson.exactInt(m, "sci") == null, "B6-13: 科学计数法溢出拒绝");
        check(MiniJson.exactLong(m, "sci") == null, "B6-13: exactLong 拒绝浮点溢出");
        check(Long.valueOf(Long.MAX_VALUE).equals(MiniJson.exactLong(m, "maxLong")), "B6-13: Long.MAX_VALUE 合法");
        check(MiniJson.exactInt(m, "str") == null, "B6-13: 字符串非整数");

        // B6-14: 宽数组节点预算与字符串预算在解码时立即拦截
        StringBuilder wide = new StringBuilder("[");
        for (int i = 0; i < 60; i++) {
            if (i > 0) wide.append(',');
            wide.append(i);
        }
        wide.append(']');
        boolean nodeCapped = false;
        try {
            MiniJson.parse(wide.toString(), 4096, 32, 1024);
        } catch (IllegalArgumentException e) {
            nodeCapped = true;
        }
        check(nodeCapped, "B6-14: 宽数组超节点预算应受控拒绝");

        boolean strCapped = false;
        try {
            MiniJson.parse("{\"s\":\"" + "a".repeat(200) + "\"}", 4096, 100, 64);
        } catch (IllegalArgumentException e) {
            strCapped = true;
        }
        check(strCapped, "B6-14: 超长字符串预算应受控拒绝");
    }

    private static void testJsonWriterBounded() {
        Map<String, Object> huge = new LinkedHashMap<>();
        for (int i = 0; i < 100; i++) huge.put("k" + i, "v".repeat(50));
        String out = JsonWriter.stringifyBounded(huge, 120);
        check(out.length() <= 121 && out.endsWith("…"), "B6-14: stringifyBounded 应在 120+1 字符预算内截断");
        String exact = JsonWriter.stringifyBounded(Map.of("a", 1), 100);
        check("{\"a\":1}".equals(exact), "B6-14: 预算内 stringifyBounded 与原输出逐字一致");
    }

    private static void expectDecodeRejected(String json, String msg) {
        boolean rejected = false;
        try {
            if (StreamEventCodec.decodeStreamEvent(json) == null) rejected = true;
        } catch (IllegalArgumentException e) {
            rejected = true;
        }
        check(rejected, msg);
    }

    private static void testStreamEventCodecStrictValidation() {
        // B6-13: 非法水位 / 索引拒绝整条事件
        expectDecodeRejected("{\"type\":\"patch_blocks\",\"schemaEpoch\":1,\"msgId\":\"m1\",\"fromIndex\":1.5,\"deleteCount\":0,\"blocks\":[]}",
            "B6-13: 小数 fromIndex 必须拒绝");
        expectDecodeRejected("{\"type\":\"patch_blocks\",\"schemaEpoch\":1,\"msgId\":\"m1\",\"fromIndex\":2147483648,\"deleteCount\":0,\"blocks\":[]}",
            "B6-13: 溢出 fromIndex 必须拒绝");
        expectDecodeRejected("{\"type\":\"hello\",\"schemaEpoch\":1,\"busSeq\":1e30}",
            "B6-13: 溢出 busSeq 必须拒绝");

        // B6-15: 缺失/错型/含坏成员的 blocks 拒绝；显式合法空数组接受
        expectDecodeRejected("{\"type\":\"reset_msg\",\"schemaEpoch\":1,\"msgId\":\"m1\"}",
            "B6-15: 缺失 blocks 的 reset_msg 必须拒绝");
        expectDecodeRejected("{\"type\":\"reset_msg\",\"schemaEpoch\":1,\"msgId\":\"m1\",\"blocks\":\"bad\"}",
            "B6-15: 非数组 blocks 的 reset_msg 必须拒绝");
        expectDecodeRejected("{\"type\":\"reset_msg\",\"schemaEpoch\":1,\"msgId\":\"m1\",\"blocks\":[123]}",
            "B6-15: 含坏成员的 reset_msg 必须拒绝而非降级为空数组");
        expectDecodeRejected("{\"type\":\"reset_msg\",\"schemaEpoch\":1,\"msgId\":\"m1\",\"blocks\":[{\"type\":\"paragraph\",\"blockId\":\"b1\",\"msgId\":\"m2\",\"text\":\"x\"}]}",
            "B6-16: msgId 归属不匹配的块必须拒绝");
        check(StreamEventCodec.decodeStreamEvent("{\"type\":\"reset_msg\",\"schemaEpoch\":1,\"msgId\":\"m1\",\"blocks\":[]}") != null,
            "B6-15: 显式空数组 blocks:[] 合法接受");
        expectDecodeRejected("{\"type\":\"update_block\",\"schemaEpoch\":1,\"blockId\":\"b1\"}",
            "B6-15: 缺 patch 对象的 update_block 必须拒绝");
    }

    private static void testBlockReducerContiguousSpanAndToolResultsPruning() {
        // B6-16: 交错文档 [A, B, A] 下，reset_msg(A) 和 patch_blocks(A) 绝不能删掉或破坏 B
        UiBlock a1 = para("a1", "A", "A-1");
        UiBlock b1 = para("b1", "B", "B-1");
        UiBlock a2 = para("a2", "A", "A-2");
        BlockReducer.Document interleaved = new BlockReducer.Document(1, List.of(a1, b1, a2), Map.of());
        NativeStreamEvent resetA = new NativeStreamEvent.ResetMsg("s1", "r1", "A", 1, List.of(para("a3", "A", "A-new")));
        BlockReducer.Document afterSingle = BlockReducer.applyEvent(interleaved, resetA);
        BlockReducer.Document afterBatch = BlockReducer.applyBatch(interleaved, List.of(resetA), 0);
        check(afterSingle.blocks().size() == 3 && "b1".equals(afterSingle.blocks().get(1).blockId()),
            "B6-16: 单条归约遇到非连续区间 A-B-A 不得误删 B");
        check(afterBatch.blocks().equals(afterSingle.blocks()),
            "B6-16: 批量归约与单条归约在非连续区间不变量完全一致");

        // B6-17: 翻页超过 32 页时 toolResults 有界裁剪，且保留跨页“先结果、后工具”未匹配项
        ChatState st = ChatState.initial(1L, "s1", "t");
        Map<String, ToolResultPatch> initTr = new LinkedHashMap<>();
        initTr.put("cross-tool-pending", new ToolResultPatch("cross-tool-pending", true, false, "cross-out"));
        st = st.withInitialPage(new NativeSessionPage(
            "s1", "t", "/", 1,
            List.of(para("init-0", "m-init", "hello")),
            "100:0", true, 1000L, null, initTr, "boot", 1L, 0
        ));
        for (int p = 0; p < 40; p++) {
            Map<String, ToolResultPatch> pageTr = new LinkedHashMap<>();
            for (int j = 0; j < 20; j++) {
                String tid = "t-" + p + "-" + j;
                pageTr.put(tid, new ToolResultPatch(tid, true, false, "out-" + tid));
            }
            ToolEntry te = new ToolEntry("t-" + p + "-0", "tool", "Bash", "run", "", "", "done");
            UiBlock grp = new ToolGroupBlock("g-" + p, "m-" + p, "assistant", "Bash", "1 项", "done", false, List.of(te));
            st = st.withOlderPage(new NativeSessionPage(
                "s1", "t", "/", 1, List.of(grp), (90 - p) + ":0", true, 1000L, null, pageTr, "boot", 1L, 0
            ));
        }
        check(st.toolResults().size() <= BlockReducer.MAX_UNMATCHED_TOOL_RESULTS + st.blocks().size(),
            "B6-17: 连续前翻 40 页后 toolResults 总数必须受有界预算控制（实际 " + st.toolResults().size() + "）");
        // 新近翻出的最新窗口内 tool 仍保留在 toolResults 中
        check(st.toolResults().containsKey("t-39-0"), "B6-17: 当前窗口内工具结果必须保留");
    }

    private static void testLiveStatusGuardConservativeClassification() {
        LiveStatusModels.PendingPermInfo plain = LiveStatusCodec.decodeSinglePerm("r1", MiniJson.asObj(MiniJson.parse(
            "{\"id\":\"p1\",\"tool\":\"Bash\",\"input\":{\"command\":\"ls\"}}"
        )));
        check(!plain.hasGuard() && plain.isSimpleBatchAllowable() && plain.isQuickAllowable(),
            "B6-18: 普通无 guard 权限允许批量与快捷允许");

        LiveStatusModels.PendingPermInfo knownGuard = LiveStatusCodec.decodeSinglePerm("r1", MiniJson.asObj(MiniJson.parse(
            "{\"id\":\"p2\",\"tool\":\"Bash\",\"guard\":{\"cat\":\"secret\",\"what\":\"key\"}}"
        )));
        check(knownGuard.hasGuard() && !knownGuard.isSimpleBatchAllowable(),
            "B6-18: 已知 guard 禁止批量允许");

        LiveStatusModels.PendingPermInfo userconfGuard = LiveStatusCodec.decodeSinglePerm("r1", MiniJson.asObj(MiniJson.parse(
            "{\"id\":\"p2b\",\"tool\":\"UserConfig\",\"guard\":{\"cat\":\"userconf\",\"what\":\"cfg\"}}"
        )));
        check(userconfGuard.hasGuard() && !userconfGuard.isSimpleBatchAllowable() && !userconfGuard.isQuickAllowable(),
            "B6-18: userconf guard 禁止批量与快捷允许");

        LiveStatusModels.PendingPermInfo emptyObjGuard = LiveStatusCodec.decodeSinglePerm("r1", MiniJson.asObj(MiniJson.parse(
            "{\"id\":\"p3\",\"tool\":\"Bash\",\"guard\":{}}"
        )));
        check(emptyObjGuard.hasGuard() && "unknown".equals(emptyObjGuard.guardCat())
            && !emptyObjGuard.isSimpleBatchAllowable() && !emptyObjGuard.isQuickAllowable(),
            "B6-18: 空对象 guard 必须按 unknown 守旧归类，禁止批量/快捷允许");

        LiveStatusModels.PendingPermInfo scalarGuard = LiveStatusCodec.decodeSinglePerm("r1", MiniJson.asObj(MiniJson.parse(
            "{\"id\":\"p4\",\"tool\":\"Bash\",\"guard\":true}"
        )));
        check(scalarGuard.hasGuard() && !scalarGuard.isSimpleBatchAllowable() && !scalarGuard.isQuickAllowable(),
            "B6-18: 非对象 guard:true 必须按 unknown 守旧归类，禁止批量/快捷允许");
    }

    private static void testUiPrefsAllowlist() {
        check(UiPrefsCodec.isAllowedPrefKey("ccapp.theme"), "B5-12: 允许白名单偏好键 ccapp.theme");
        check(UiPrefsCodec.isAllowedPrefKey("ccapp.lang"), "B5-12: 允许白名单偏好键 ccapp.lang");
        check(!UiPrefsCodec.isAllowedPrefKey("evil_pref"), "B5-12: 拒绝非白名单偏好键");
    }

    private static void testMathPreviewKatexAssetAllowlist() {
        check(MathPreviewDialog.isAllowedKatexAssetPath("/vendor/katex/katex.min.css"), "B5-18: 允许白名单 CSS");
        check(MathPreviewDialog.isAllowedKatexAssetPath("/vendor/katex/katex.min.js"), "B5-18: 允许白名单 JS");
        check(MathPreviewDialog.isAllowedKatexAssetPath("/vendor/katex/fonts/KaTeX_Main-Regular.woff2"), "B5-18: 允许规范字体");
        check(!MathPreviewDialog.isAllowedKatexAssetPath("/vendor/katex/../app.js"), "B5-18: 拒绝 .. 路径穿越");
        check(!MathPreviewDialog.isAllowedKatexAssetPath("/vendor/katex/%2e%2e/index.html"), "B5-18: 拒绝编码路径穿越");
        check(!MathPreviewDialog.isAllowedKatexAssetPath("/vendor/katex/fonts/evil.js"), "B5-18: 拒绝非 woff2 字体路径");
        check(!MathPreviewDialog.isAllowedKatexAssetPath("/vendor/katex/other.js"), "B5-18: 拒绝清单外资产");
    }

    private static void testBrowserToolPanelFloatMtimeParsing() {
        Map<String, Object> m1 = MiniJson.asObj(MiniJson.parse("{\"mtime\":1796936815257.4175}"));
        Map<String, Object> m2 = MiniJson.asObj(MiniJson.parse("{\"mtime\":1796936815257.8175}"));
        Map<String, Object> mInt = MiniJson.asObj(MiniJson.parse("{\"mtime\":1796936815257}"));
        double t1 = BrowserToolPanel.parseMtime(m1);
        double t2 = BrowserToolPanel.parseMtime(m2);
        check(t1 > 0.0 && t2 > 0.0 && t1 != t2,
            "BrowserToolPanel.parseMtime 保留浮点毫秒并能区分同毫秒内亚毫秒更新");
        check(BrowserToolPanel.parseMtime(mInt) == 1796936815257.0,
            "BrowserToolPanel.parseMtime 兼容整数 mtime");
        check(BrowserToolPanel.parseMtime(Map.of("mtime", Double.NaN)) == 0.0
            && BrowserToolPanel.parseMtime(Map.of("mtime", Double.POSITIVE_INFINITY)) == 0.0
            && BrowserToolPanel.parseMtime(Map.of("mtime", -1.5)) == 0.0
            && BrowserToolPanel.parseMtime(Map.of("mtime", "123")) == 0.0,
            "BrowserToolPanel.parseMtime 拒绝非有限/负数/字符串 mtime");
    }
}
