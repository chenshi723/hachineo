package ha.chi.neo;

import android.content.Context;
import ha.chi.neo.ui.files.WorkspaceViewerBackend;
import ha.chi.neo.ui.model.ViewerModels;
import ha.chi.neo.ui.theme.NativeTheme;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 第五批 Android 生命周期与安全收口真实行为/故障注入单测（同时在 HachiNeo 与 Codnexture 双变体执行）：
 * 1. PrivAuthGate 私有化 SESS_OK / clearRenewal，并暴露只读 isSessionAllowed(String) 查询；
 * 2. Priv 监听 Socket 初始化失败重置 started 并关闭已绑定 Socket；accept 鉴权/移交失败一律关闭未移交连接；
 * 3. ShizukuAdbPairing NSD 发现窗口 try/finally 配对停止 & Disc 取消拦截；ShizukuSetup.PairSession 代次隔离迟到回调；
 * 4. WorkspaceEditorPaneHelper.saveAsync 将编码异常纳入可恢复异常处理，确保不会卡死 saving=true；
 * 5. 三处旧 "Claude" 品牌文案全部替换为 Antigravity（Codex 变体保持 Codex）。
 */
public final class PrivShizukuAndUiLifecycleTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    private static final class FakeSock implements AutoCloseable {
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicInteger closeCalls = new AtomicInteger(0);

        @Override
        public void close() {
            closed.set(true);
            closeCalls.incrementAndGet();
        }
    }

    private static void testPrivAuthGateEncapsulation() throws Exception {
        Field sessOk = PrivAuthGate.class.getDeclaredField("SESS_OK");
        check(Modifier.isPrivate(sessOk.getModifiers()), "PrivAuthGate.SESS_OK 必须收回为 private");

        Method clearRenewal = PrivAuthGate.class.getDeclaredMethod("clearRenewal", Context.class);
        check(Modifier.isPrivate(clearRenewal.getModifiers()), "PrivAuthGate.clearRenewal 必须收回为 private");

        check(!PrivAuthGate.isSessionAllowed(null), "null 会话口令不得放行");
        check(!PrivAuthGate.isSessionAllowed("not-32-hex"), "畸形会话口令不得放行");
        String tok = "0123456789abcdef0123456789abcdef";
        check(!PrivAuthGate.isSessionAllowed(tok), "未登记口令不得放行");

        sessOk.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<String> set = (Set<String>) sessOk.get(null);
        try {
            check(PrivAuthGate.recordSessionAllowed(set, tok), "合法 32 位十六进制口令应可登记");
            check(PrivAuthGate.isSessionAllowed(tok), "只读查询接口应识别已登记会话口令");
        } finally {
            set.remove(tok);
        }
        check(!PrivAuthGate.isSessionAllowed(tok), "移除后只读查询应返回 false");
    }

    private static void testPrivSocketInitAndHandoffCleanup() {
        // 1) 初始化后半段（chmod / LocalServerSocket）抛错：必须关闭已绑定 socket 且重置 started=false
        FakeSock boundFail = new FakeSock();
        Priv.setStartedForTest(true);
        FakeSock r1 = Priv.initListeningSocket(
            () -> boundFail,
            s -> { throw new IOException("chmod EPERM"); },
            Priv::markStartFailedLocked
        );
        check(r1 == null, "initListeningSocket 失败应返回 null");
        check(boundFail.closed.get(), "initListeningSocket 失败必须关闭已绑定套接字");
        check(!Priv.isStarted(), "initListeningSocket 失败必须重置 Priv.started=false 允许后续重试");

        // 2) 初始化成功：返回 socket 且保持打开
        FakeSock boundOk = new FakeSock();
        Priv.setStartedForTest(true);
        FakeSock r2 = Priv.initListeningSocket(() -> boundOk, s -> {}, Priv::markStartFailedLocked);
        check(r2 == boundOk, "initListeningSocket 成功应返回已绑定套接字");
        check(!boundOk.closed.get(), "initListeningSocket 成功不得关闭监听套接字");
        Priv.markStartFailedLocked();

        // 3) acceptAndHandoff: UID 不符 -> 拒绝、不移交、必关闭
        FakeSock foreign = new FakeSock();
        AtomicBoolean handed = new AtomicBoolean(false);
        boolean okForeign = Priv.acceptAndHandoff(foreign, 10123, s -> 10999, s -> handed.set(true));
        check(!okForeign, "外来 UID 连接必须拒绝");
        check(!handed.get(), "外来 UID 连接不得移交处理线程");
        check(foreign.closed.get(), "外来 UID 连接必须主动关闭");

        // 4) acceptAndHandoff: getPeerCredentials 抛 IOException -> 不移交、必关闭
        FakeSock credErr = new FakeSock();
        boolean okCredErr = Priv.acceptAndHandoff(credErr, 10123, s -> { throw new IOException("ECONNRESET"); }, s -> handed.set(true));
        check(!okCredErr, "读取对端凭据失败必须拒绝");
        check(credErr.closed.get(), "读取对端凭据失败必须关闭套接字");

        // 5) acceptAndHandoff: 线程启动/移交抛错（如 OOM/RuntimeException）-> 必关闭未移交套接字
        FakeSock threadErr = new FakeSock();
        boolean okThreadErr = Priv.acceptAndHandoff(threadErr, 10123, s -> 10123, s -> {
            throw new OutOfMemoryError("pthread_create failed");
        });
        check(!okThreadErr, "移交工作线程失败必须返回 false");
        check(threadErr.closed.get(), "移交工作线程失败必须关闭未移交连接，避免 fd 泄漏");

        // 6) acceptAndHandoff: UID 匹配且成功移交 -> 返回 true 且不得提前关闭（由工作线程接管所有权）
        FakeSock good = new FakeSock();
        AtomicBoolean goodHanded = new AtomicBoolean(false);
        boolean okGood = Priv.acceptAndHandoff(good, 10123, s -> 10123, s -> goodHanded.set(true));
        check(okGood && goodHanded.get(), "合法同 UID 连接应成功移交");
        check(!good.closed.get(), "已移交的连接不得由 accept 线程提前关闭");
    }

    private static void testShizukuNsdFinallyAndPairGeneration() throws Exception {
        // 1) NSD 发现窗口：等待期间 InterruptedException 仍保证 stop 在 finally 执行
        List<String> order = new ArrayList<>();
        boolean interruptedCaught = false;
        try {
            ShizukuAdbPairing.runDiscoveryWindow(
                () -> order.add("start"),
                () -> {
                    order.add("wait");
                    throw new InterruptedException("cancelled");
                },
                () -> order.add("stop")
            );
        } catch (InterruptedException e) {
            interruptedCaught = true;
        }
        check(interruptedCaught, "runDiscoveryWindow 应原样传播中断异常");
        check(Arrays.asList("start", "wait", "stop").equals(order), "等待异常时 stop 必须在 finally 中配对执行");

        // 2) stop 本身抛异常不得覆盖 wait 的主异常
        AtomicBoolean stopCalled = new AtomicBoolean(false);
        RuntimeException mainCaught = null;
        try {
            ShizukuAdbPairing.runDiscoveryWindow(
                () -> {},
                () -> { throw new IllegalArgumentException("wait boom"); },
                () -> {
                    stopCalled.set(true);
                    throw new IllegalStateException("stop fail");
                }
            );
        } catch (RuntimeException e) {
            mainCaught = e;
        }
        check(stopCalled.get(), "异常路径必须尝试调用 stop");
        check(mainCaught instanceof IllegalArgumentException, "stop 异常不得掩盖主异常");

        // 3) Disc.cancel() 拦截迟到的 onServiceFound / onServiceLost 回调
        List<android.net.nsd.NsdServiceInfo> sink = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger lostHits = new AtomicInteger(0);
        ShizukuAdbPairing.Disc disc = new ShizukuAdbPairing.Disc(null, sink, null);
        disc.lost = s -> lostHits.incrementAndGet();
        disc.cancel();
        check(!disc.isActive(), "cancel 后 Disc.isActive() 必须为 false");
        disc.onServiceFound(null);
        disc.onServiceLost(null);
        check(sink.isEmpty() && lostHits.get() == 0, "cancel 后迟到回调不得再写入 sink 或触发 lost");

        // 4) ShizukuSetup.PairSession 代次号隔离迟到回调污染
        ShizukuSetup.PairSession ps = new ShizukuSetup.PairSession();
        long g1 = ps.begin();
        check(ps.isCurrent(g1), "新开始的配对代次应为当前有效代次");
        boolean fresh1 = ps.onResolved(g1, "adb-pair-1", 37111, "127.0.0.1", Set.of("127.0.0.1"));
        check(fresh1 && ps.port() == 37111, "当前代次解析应更新主端口并返回 fresh=true");
        check(Integer.valueOf(37111).equals(ps.snapshotSeen().get("adb-pair-1")), "pairSeen 应记录已发现服务");

        // 停止监听后，g1 的迟到回调必须被彻底丢弃
        ps.invalidate();
        check(!ps.isCurrent(g1), "invalidate 后旧代次必须失效");
        boolean staleAfterStop = ps.onResolved(g1, "adb-pair-stale", 37222, "127.0.0.1", Set.of("127.0.0.1"));
        check(!staleAfterStop, "停止监听后的迟到解析不得触发通知");
        check(ps.snapshotSeen().isEmpty(), "停止监听后的迟到解析不得污染 pairSeen");

        // 开启新代次 g2：重置 port/seen，并隔离来自 g1 的迟到 resolved 与 lost 回调
        long g2 = ps.begin();
        check(g2 > g1 && ps.port() == -1 && ps.snapshotSeen().isEmpty(), "新会话代次必须单调递增并清空旧状态");
        check(!ps.onResolved(g1, "adb-pair-old", 37333, "127.0.0.1", Set.of("127.0.0.1")), "g1 迟到解析不得写入 g2");
        check(ps.port() == -1 && ps.snapshotSeen().isEmpty(), "g1 迟到解析不得污染 g2 端口与服务表");

        check(ps.onResolved(g2, "adb-pair-new", 37444, "127.0.0.1", Set.of("127.0.0.1")), "g2 正常解析应生效");
        check(!ps.onLost(g1, "adb-pair-new"), "g1 迟到 lost 回调不得误删 g2 刚发现的服务");
        check(Integer.valueOf(37444).equals(ps.snapshotSeen().get("adb-pair-new")), "g2 服务表应保持完好");
        check(ps.onLost(g2, "adb-pair-new"), "g2 自身 lost 回调应正常移除");
        check(ps.snapshotSeen().isEmpty(), "g2 服务移除后应为空");
    }

    private static void testWorkspaceEditorSaveEncodingRecovery() throws Exception {
        Class<?> helperCls = Class.forName("ha.chi.neo.ui.files.WorkspaceEditorPaneHelper");
        Class<?> encoderCls = Class.forName("ha.chi.neo.ui.files.WorkspaceEditorPaneHelper$SaveEncoder");
        Method saveAsync = helperCls.getDeclaredMethod(
            "saveAsync",
            ExecutorService.class, Consumer.class, WorkspaceViewerBackend.class, encoderCls,
            String.class, String.class, boolean.class, boolean.class, long.class, boolean.class, BiConsumer.class
        );
        saveAsync.setAccessible(true);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            AtomicInteger backendSaveCalls = new AtomicInteger(0);
            AtomicReference<byte[]> lastSavedBytes = new AtomicReference<>();
            WorkspaceViewerBackend backend = new WorkspaceViewerBackend() {
                @Override public StatResult stat(String path) { return null; }
                @Override public RawFileResult readRaw(String path) { return null; }
                @Override public ViewerModels.SaveOutcome save(String path, byte[] bytes, long mtime, boolean force) {
                    backendSaveCalls.incrementAndGet();
                    lastSavedBytes.set(bytes);
                    return new ViewerModels.SaveOutcome(true, 999L, "", "");
                }
                @Override public String gitDiff(String path) { return ""; }
                @Override public SimpleResult installApk(String path) { return null; }
            };

            // 1) 编码阶段抛异常：必须仍回调 onResult(ok=false)，绝不能让 UI 卡死在 saving=true
            Object throwingEncoder = Proxy.newProxyInstance(
                encoderCls.getClassLoader(),
                new Class<?>[] { encoderCls },
                (proxy, method, args) -> { throw new IllegalStateException("charset encode boom"); }
            );
            CountDownLatch latch1 = new CountDownLatch(1);
            AtomicReference<ViewerModels.SaveOutcome> out1 = new AtomicReference<>();
            AtomicInteger bytes1 = new AtomicInteger(-1);
            boolean q1 = (Boolean) saveAsync.invoke(
                null, exec, (Consumer<Runnable>) Runnable::run, backend, throwingEncoder,
                "a.txt", "hello", false, false, 100L, false,
                (BiConsumer<ViewerModels.SaveOutcome, Integer>) (res, len) -> {
                    out1.set(res);
                    bytes1.set(len);
                    latch1.countDown();
                }
            );
            check(q1 && latch1.await(5, TimeUnit.SECONDS), "编码抛错时 saveAsync 必须仍触发 onResult 回调");
            check(out1.get() != null && !out1.get().ok(), "编码抛错应产出失败 SaveOutcome");
            check(out1.get().error().contains("charset encode boom"), "失败 SaveOutcome 应保留编码异常信息");
            check(bytes1.get() == 0 && backendSaveCalls.get() == 0, "编码失败不得调用 backend.save");

            // 2) 正常路径（带 UTF-8 BOM + CRLF）：真实编码并回传字节数
            Object realEncoder = Proxy.newProxyInstance(
                encoderCls.getClassLoader(),
                new Class<?>[] { encoderCls },
                (proxy, method, args) -> ViewerModels.encodeForSave((String) args[0], (Boolean) args[1], (Boolean) args[2])
            );
            CountDownLatch latch2 = new CountDownLatch(1);
            AtomicReference<ViewerModels.SaveOutcome> out2 = new AtomicReference<>();
            AtomicInteger bytes2 = new AtomicInteger(-1);
            boolean q2 = (Boolean) saveAsync.invoke(
                null, exec, (Consumer<Runnable>) Runnable::run, backend, realEncoder,
                "b.txt", "a\nb", true, true, 100L, false,
                (BiConsumer<ViewerModels.SaveOutcome, Integer>) (res, len) -> {
                    out2.set(res);
                    bytes2.set(len);
                    latch2.countDown();
                }
            );
            check(q2 && latch2.await(5, TimeUnit.SECONDS), "正常保存必须回调 onResult");
            check(out2.get() != null && out2.get().ok() && out2.get().newMtime() == 999L, "正常保存应透传新 mtime");
            byte[] expected = new byte[] { (byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'a', '\r', '\n', 'b' };
            check(Arrays.equals(expected, lastSavedBytes.get()) && bytes2.get() == expected.length, "BOM + CRLF 编码载荷应与回传字节数一致");
        } finally {
            exec.shutdownNow();
        }
    }

    private static void testBrandResidueCleaned() throws Exception {
        Class<?> schedSec = Class.forName("ha.chi.neo.ui.pages.SchedTaskDialogSections");
        Method promptLbl = schedSec.getDeclaredMethod("promptFieldLabel", boolean.class);
        promptLbl.setAccessible(true);
        String agyPrompt = (String) promptLbl.invoke(null, false);
        String codexPrompt = (String) promptLbl.invoke(null, true);
        check(agyPrompt.contains("Antigravity") && !agyPrompt.contains("Claude"), "定时任务提示标签非 Codex 必须为 Antigravity：" + agyPrompt);
        check(codexPrompt.contains("Codex") && !codexPrompt.contains("Claude"), "定时任务提示标签 Codex 必须为 Codex：" + codexPrompt);

        Class<?> energySec = Class.forName("ha.chi.neo.ui.pages.UsageEnergySectionHelper");
        Method energyNote = energySec.getDeclaredMethod("energyCpuNote", boolean.class);
        energyNote.setAccessible(true);
        String agyEnergy = (String) energyNote.invoke(null, false);
        String codexEnergy = (String) energyNote.invoke(null, true);
        check(agyEnergy.contains("Antigravity") && !agyEnergy.contains("Claude"), "能耗说明非 Codex 必须为 Antigravity：" + agyEnergy);
        check(codexEnergy.contains("Codex") && !codexEnergy.contains("Claude"), "能耗说明 Codex 必须为 Codex：" + codexEnergy);

        Class<?> extComp = Class.forName("ha.chi.neo.ui.pages.ExtModulesCompHelper");
        Method modUseLbl = extComp.getDeclaredMethod("modUseLabel", String.class);
        modUseLbl.setAccessible(true);
        String searchLbl = (String) modUseLbl.invoke(null, "search");
        String wantBrand = NativeTheme.isCodex() ? "Codex" : "Antigravity";
        check(searchLbl.contains(wantBrand) && !searchLbl.contains("Claude"), "扩展页 search 用途标签不得残留 Claude：" + searchLbl);
    }

    public static void main(String[] args) throws Exception {
        testPrivAuthGateEncapsulation();
        testPrivSocketInitAndHandoffCleanup();
        testShizukuNsdFinallyAndPairGeneration();
        testWorkspaceEditorSaveEncodingRecovery();
        testBrandResidueCleaned();
        System.out.println("PASS PrivShizukuAndUiLifecycleTest (checks=" + checks + ", engine=" + AppConfig.APP_ENGINE + ")");
    }
}
