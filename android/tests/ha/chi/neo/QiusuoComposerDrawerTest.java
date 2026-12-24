package ha.chi.neo;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.view.View;

import ha.chi.neo.ui.composer.ComposerLayoutHelper;
import ha.chi.neo.ui.composer.ComposerPopups;
import ha.chi.neo.ui.composer.ComposerUploadTracker;
import ha.chi.neo.ui.composer.DraftStore;
import ha.chi.neo.ui.drawer.DrawerRowBuilder;
import ha.chi.neo.ui.model.ComposerCodec;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.DrawerCodec;
import ha.chi.neo.ui.model.DrawerLogic;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.LiveStatusQueries;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SessionsPageLogic;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.shell.NewChatSendSequencer;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.AgentsMiniStripView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * M4 + M5 黑盒验收单测（纯 JVM + android.jar 存根安全，零 View/Dialog/PopupWindow 实例构造）：
 * 覆盖输入区纯逻辑辅助、抽屉行构造、上传与系统分享批量回归、以及发送序列化与恢复行为。
 */
public final class QiusuoComposerDrawerTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testComposerMetaBarFormatDurationPureJvm();
        testComposerRunStripPureHelpers();
        testComposerPopupsBreakpointAndModelSheetHelpers();
        testDrawerRowBuilderPureJvm();
        testQiusuoParityDrawerAgentsAndComposer();
        testBatch01CrossProviderPickFix11();
        testComposerMetaPillOpenAiPrefix();
        testBatch01NewChatRapidSendFix12();
        testBatch01UploadAdoptOwnerFix13();
        testBatch01SystemShareSwitchFix6();
        testRedTeamRtA01TrackedRunIdGuard();
        testRedTeamRtA02UploadAdoptLockout();
        testRedTeamRtA09ContinueIdemAndDoubleTap();
        testRtA08ColdStartSendMarksUserActed();
        testRtA10MultiFailedRecoveryMergeAndSwitchedBlank();
        testR2A01A06A10Fixes();
        testComposerImeSettleAndPopupContracts();
        testR108UnifiedSendSnapshotAndOwnerContracts();
        testR109SidebarRowBuilderAndSharedActionsContracts();

        System.out.println("PASS QiusuoComposerDrawerTest (" + passed + " assertions)");
    }

    private static void testComposerMetaBarFormatDurationPureJvm() throws Exception {
        Class<?> cls = Class.forName("ha.chi.neo.ui.composer.ComposerMetaBar");
        Method fmt = cls.getDeclaredMethod("formatDuration", long.class);
        Method fmtFine = cls.getDeclaredMethod("formatDuration", long.class, boolean.class);
        fmt.setAccessible(true);
        fmtFine.setAccessible(true);

        check("0s".equals(fmt.invoke(null, 0L)), "formatDuration(0) == 0s");
        check("0s".equals(fmt.invoke(null, -500L)), "formatDuration(-500) == 0s");
        check("45s".equals(fmt.invoke(null, 45_000L)), "formatDuration(<60s) == 45s");
        check("45.4s".equals(fmtFine.invoke(null, 45_400L, true)), "formatDuration(45_400L, true) == 45.4s");
        check("59.9s".equals(fmtFine.invoke(null, 59_940L, true)), "formatDuration(59_940L, true) == 59.9s");
        check("1m 00s".equals(fmtFine.invoke(null, 60_000L, true)), "formatDuration(60_000L, true) == 1m 00s");
        check("45s".equals(fmtFine.invoke(null, 45_400L, false)), "formatDuration(45_400L, false) == 45s");
        check("1m 05s".equals(fmt.invoke(null, 65_000L)), "formatDuration(65s) == 1m 05s");
        check("35m 41s".equals(fmt.invoke(null, (35 * 60L + 41L) * 1000L)),
            "formatDuration(<60m) == 35m 41s");
        check("1h 01m".equals(fmt.invoke(null, (61 * 60L + 9L) * 1000L)),
            "formatDuration(>=60m) == 1h 01m");
    }

    private static void testComposerRunStripPureHelpers() throws Exception {
        Class<?> cls = Class.forName("ha.chi.neo.ui.composer.ComposerRunStripView");
        Method bgKind = cls.getDeclaredMethod("bgKindLabel", String.class);
        Method fmtMeta = cls.getDeclaredMethod("formatBgMeta", LiveStatusModels.BgTaskInfo.class, long.class);
        bgKind.setAccessible(true);
        fmtMeta.setAccessible(true);

        check("子代理".equals(bgKind.invoke(null, "")), "bgKindLabel empty -> 子代理");
        check("子代理".equals(bgKind.invoke(null, "subagent")), "bgKindLabel subagent -> 子代理");
        check("工作流".equals(bgKind.invoke(null, "workflow")), "bgKindLabel workflow -> 工作流");
        check("常驻".equals(bgKind.invoke(null, "daemon")), "bgKindLabel daemon -> 常驻");
        check("定时".equals(bgKind.invoke(null, "monitor")), "bgKindLabel monitor -> 定时");
        check("命令".equals(bgKind.invoke(null, "bash")), "bgKindLabel bash -> 命令");
        check("命令".equals(bgKind.invoke(null, "shell")), "bgKindLabel shell -> 命令");

        long nowMs = 5_000_000L;
        LiveStatusModels.BgTaskInfo task = new LiveStatusModels.BgTaskInfo(
            "bg-1", "agent", "inspect", "", 14_541L, nowMs - 200_000L, nowMs - 125_000L, 0L, false
        );
        String meta = (String) fmtMeta.invoke(null, task, nowMs);
        check("14.2 KB · 静默 2m 05s".equals(meta),
            "formatBgMeta formats bytes + silence duration: " + meta);
        LiveStatusModels.BgTaskInfo activeTask = new LiveStatusModels.BgTaskInfo(
            "bg-2", "shell", "build", "", 2_048L, nowMs - 18_000L, nowMs - 2_000L, 0L, false, true
        );
        String activeMeta = (String) fmtMeta.invoke(null, activeTask, nowMs);
        check("2.0 KB · 已用 18s".equals(activeMeta),
            "formatBgMeta formats elapsed duration when active: " + activeMeta);
        LiveStatusModels.BgTaskInfo oneShotTask = new LiveStatusModels.BgTaskInfo(
            "bg-3", "monitor", "timer", "", 0L, nowMs - 10_000L, nowMs - 5_000L, nowMs + 45_000L, true, false
        );
        String oneShotMeta = (String) fmtMeta.invoke(null, oneShotTask, nowMs);
        check("剩 45s".equals(oneShotMeta),
            "formatBgMeta formats remaining duration for oneShot: " + oneShotMeta);
        check("".equals(fmtMeta.invoke(null, null, nowMs)), "formatBgMeta(null) returns empty");
    }

    private static void testComposerPopupsBreakpointAndModelSheetHelpers() throws Exception {
        Method useSheet = ComposerPopups.class.getDeclaredMethod("useBottomSheet", int.class, float.class);
        useSheet.setAccessible(true);
        check((boolean) useSheet.invoke(null, 1048, 2.5f), "419.2dp (1048px@2.5x) < 560dp -> bottom sheet");
        check((boolean) useSheet.invoke(null, 1399, 2.5f), "1399px@2.5x (<560dp) -> bottom sheet");
        check(!(boolean) useSheet.invoke(null, 1400, 2.5f), "1400px@2.5x (560dp) -> anchored popup");
        check(!(boolean) useSheet.invoke(null, 2200, 2.0f), "1100dp >= 560dp -> anchored popup");

        // Preserved 3/5/6-arg signatures + 8-arg anchored overload
        check(ComposerPopups.class.getMethod("showAttachMenu", Context.class, NativeTheme.class,
            Class.forName("ha.chi.neo.ui.composer.ComposerCallbacks")) != null,
            "3-arg showAttachMenu preserved");
        check(ComposerPopups.class.getMethod("showAttachMenu", Context.class, NativeTheme.class,
            Class.forName("ha.chi.neo.ui.composer.ComposerCallbacks"),
            ComposerModels.SessionModelInfo.class, ComposerModels.QuotaBrief.class, Runnable.class) != null,
            "6-arg showAttachMenu preserved");
        check(ComposerPopups.class.getMethod("showAttachMenu", Context.class, NativeTheme.class, View.class,
            Class.forName("ha.chi.neo.ui.composer.ComposerCallbacks"),
            ComposerModels.SessionModelInfo.class, ComposerModels.QuotaBrief.class,
            Runnable.class, java.util.function.Consumer.class) != null,
            "8-arg anchored showAttachMenu present");

        Class<?> msCls = Class.forName("ha.chi.neo.ui.composer.ComposerModelSheet");
        Method gds = msCls.getDeclaredMethod("globalDefaultSummary",
            ComposerModels.SessionModelInfo.class, ComposerModels.ModelsCatalog.class);
        Method loadRecent = msCls.getDeclaredMethod("loadRecentIds", Context.class);
        Method resolveRecent = msCls.getDeclaredMethod("resolveRecentModels",
            Context.class, String.class, List.class);
        gds.setAccessible(true);
        loadRecent.setAccessible(true);
        resolveRecent.setAccessible(true);

        ComposerModels.SessionModelInfo ownInfo = new ComposerModels.SessionModelInfo(
            "openai", "gpt-5", "gpt-4.1", "high", "high", true, "anthropic", "claude-sonnet-4", "medium"
        );
        ComposerModels.ModelsCatalog cat = new ComposerModels.ModelsCatalog(
            "anthropic", "claude-sonnet-4", "claude-sonnet-4", "medium", true,
            List.of("low", "medium", "high"),
            List.of(
                new ComposerModels.ModelItem("m1", "Model 1", 200_000, true, true),
                new ComposerModels.ModelItem("m2", "Model 2", 128_000, false, true)
            ),
            List.of(new ComposerModels.ProviderBrief("anthropic", "Anthropic", "Anthropic", true, false, "oauth", "claude-sonnet-4"))
        );
        String summary = (String) gds.invoke(null, ownInfo, cat);
        check("Anthropic · claude-sonnet-4 · medium".equals(summary),
            "globalDefaultSummary formats provider · model · effort: " + summary);
        check(((List<?>) loadRecent.invoke(null, new Object[] { null })).isEmpty(),
            "loadRecentIds(null) safely returns empty");
        List<?> recent = (List<?>) resolveRecent.invoke(null, null, "m2", cat.models());
        check(recent.size() == 1 && "m2".equals(((ComposerModels.ModelItem) recent.get(0)).id()),
            "resolveRecentModels includes current model without throwing on null context");
    }

    private static void testDrawerRowBuilderPureJvm() {
        long now = System.currentTimeMillis();
        SessionSummary s1 = new SessionSummary("s1", "First Chat", now, 0L, false, 12, "/tmp/ws");
        SessionSummary s2 = new SessionSummary("s2", "Running Chat", now - 1000L, 0L, false, 8, "/tmp/ws");
        LiveStatusModels.ActiveRunInfo run2 = new LiveStatusModels.ActiveRunInfo(
            "r2", "c2", "s2", "hi", "/tmp/ws", "", now - 500L, false, false, "default", List.of(), List.of());
        LiveStatusModels.LiveSnapshot snap = new LiveStatusModels.LiveSnapshot(
            List.of(run2), List.of(), List.of(), Map.of(), 3, "antigravity", "claude", "s2");

        DrawerRowBuilder.SessionRowsResult res = DrawerRowBuilder.buildSessionRowsSnapshot(
            List.of(s1, s2), 2, "s1", "all", "", null, 0, "", snap, k -> false);
        check(res.liveCount() == 1, "DrawerRowBuilder reports 1 live session");
        check(!res.rows().isEmpty(), "DrawerRowBuilder produces non-empty row list");
        check(res.rows().stream().anyMatch(r -> "session".equals(r.kind()) && "s1".equals(r.sessionId()) && r.active()),
            "DrawerRowBuilder marks active session s1");
        check(res.rows().stream().anyMatch(r -> "session".equals(r.kind()) && "s2".equals(r.sessionId()) && "生成中".equals(r.statusBadge())),
            "DrawerRowBuilder badges running session s2");
        check(res.rows().stream().noneMatch(r -> "footer".equals(r.kind())),
            "10-arg DrawerRowBuilder defaults showSrHint=false and omits sr-hint footer");

        // 11-arg with showSrHint=true and open group -> appends sr-hint
        DrawerRowBuilder.SessionRowsResult resHint = DrawerRowBuilder.buildSessionRowsSnapshot(
            List.of(s1, s2), 2, "s1", "all", "", null, 0, "", snap, k -> false, true);
        DrawerRowBuilder.RowSnapshot lastHintRow = resHint.rows().get(resHint.rows().size() - 1);
        check("footer".equals(lastHintRow.kind())
                && "长按会话：置顶、重命名、导出、删除".equals(lastHintRow.text()),
            "11-arg DrawerRowBuilder appends long-press hint footer when showSrHint == true and group open");

        // 11-arg with showSrHint=false -> omits sr-hint
        DrawerRowBuilder.SessionRowsResult resNoHint = DrawerRowBuilder.buildSessionRowsSnapshot(
            List.of(s1, s2), 2, "s1", "all", "", null, 0, "", snap, k -> false, false);
        check(resNoHint.rows().stream().noneMatch(r -> "footer".equals(r.kind())),
            "11-arg DrawerRowBuilder omits long-press hint footer when showSrHint == false");

        // 11-arg with showSrHint=true when all groups folded -> omits sr-hint AND hides active session inside collapsed group
        DrawerRowBuilder.SessionRowsResult resFolded = DrawerRowBuilder.buildSessionRowsSnapshot(
            List.of(s1, s2), 2, "s1", "all", "", null, 0, "", snap, k -> true, true);
        check(resFolded.rows().stream().noneMatch(r -> "footer".equals(r.kind()))
                && resFolded.rows().stream().noneMatch(r -> "session".equals(r.kind())),
            "11-arg DrawerRowBuilder omits sr-hint and hides active session when group is folded");

        // Empty sessions -> "暂无对话"
        DrawerRowBuilder.SessionRowsResult emptyRes = DrawerRowBuilder.buildSessionRowsSnapshot(
            List.of(), 0, "", "all", "", null, 0, "", LiveStatusModels.LiveSnapshot.EMPTY, k -> false);
        check(emptyRes.rows().size() == 1
                && "footer".equals(emptyRes.rows().get(0).kind())
                && "暂无对话".equals(emptyRes.rows().get(0).text()),
            "empty session list shows 暂无对话");
    }

    private static void testQiusuoParityDrawerAgentsAndComposer() throws Exception {
        // 1. DrawerCodec parses /agents msg / msg_ok / summary into AgentTraceItem & summaryFile
        String agentsJson = "{\"records\":["
            + "{\"k\":\"spawn\",\"id\":\"ag1\",\"tool\":\"t1\",\"name\":\"Explorer\",\"by\":\"main\",\"at\":1000,\"file\":\"brief.md\"},"
            + "{\"k\":\"spawn\",\"id\":\"ag2\",\"tool\":\"t2\",\"name\":\"Tester\",\"by\":\"main\",\"at\":1200},"
            + "{\"k\":\"msg\",\"mid\":\"m1\",\"from\":\"ag1\",\"to\":\"main\",\"why\":\"found bug\",\"file\":\"log.txt\",\"at\":1500},"
            + "{\"k\":\"msg_ok\",\"mid\":\"m1\",\"ok\":false,\"err\":\"timeout\"},"
            + "{\"k\":\"summary\",\"ids\":[\"ag1\",\"ag2\"],\"file\":\"sum.md\"},"
            + "{\"k\":\"done\",\"id\":\"ag1\",\"status\":\"done\",\"why\":\"complete\",\"file\":\"rep.md\",\"steps\":5,\"at\":2000}"
            + "]}";
        List<DrawerModels.AgentRecord> parsedAgents = DrawerCodec.parseAgentsLedger(agentsJson);
        check(parsedAgents.size() == 2, "DrawerCodec parses 2 agents");
        DrawerModels.AgentRecord a1 = parsedAgents.get(0);
        check(a1.trace().size() == 1 && "m1".equals(a1.trace().get(0).mid())
                && !a1.trace().get(0).ok() && "timeout".equals(a1.trace().get(0).err())
                && "log.txt".equals(a1.trace().get(0).file()),
            "DrawerCodec correlates msg + msg_ok (!ok + err) into AgentRecord.trace");
        check("sum.md".equals(a1.summaryFile()) && "sum.md".equals(parsedAgents.get(1).summaryFile()),
            "DrawerCodec correlates summary file to listed agent ids");

        // 2. AgentsMiniStripView multi-status count "1 在跑  1 完成"
        String multiStatus = AgentsMiniStripView.formatMultiStatusText(parsedAgents);
        check("1 在跑  1 完成".equals(multiStatus), "AgentsMiniStripView multi-status == 1 在跑  1 完成: " + multiStatus);

        // 3. DrawerLogic.groupSidebarSessions 今天 / 昨天 / 更早
        long nowMs = 1_700_050_000_000L;
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(nowMs);
        cal.set(java.util.Calendar.HOUR_OF_DAY, 12);
        long todayNoon = cal.getTimeInMillis();
        long yesterdayNoon = todayNoon - 24L * 3600_000L;
        long olderTs = todayNoon - 3L * 24L * 3600_000L;
        List<DrawerModels.SessionGroup> sideGroups = DrawerLogic.groupSidebarSessions(List.of(
            new SessionSummary("s1", "Today", todayNoon, 0L, false, 1, ""),
            new SessionSummary("s2", "Yesterday", yesterdayNoon, 0L, false, 1, ""),
            new SessionSummary("s3", "Older", olderTs, 0L, false, 1, "")
        ), todayNoon);
        check(sideGroups.size() == 3
                && "今天".equals(sideGroups.get(0).label())
                && "昨天".equals(sideGroups.get(1).label())
                && "更早".equals(sideGroups.get(2).label()),
            "DrawerLogic.groupSidebarSessions produces 今天 / 昨天 / 更早");

        // 4. ComposerCodec defaultModel fallback on empty model + ComposerMetaPillHelper.formatTurnStats
        ComposerModels.SessionModelInfo inhEmpty = ComposerCodec.parseSessionModel(
            "{\"own\":false,\"inherited\":{\"provider\":\"agy\",\"model\":\"\",\"defaultModel\":\"gemini-4-neon\",\"effort\":\"high\"}}");
        check("gemini-4-neon".equals(inhEmpty.inheritedModel()),
            "ComposerCodec falls back to inherited.defaultModel when model == \"\"");
        Method fmtStats = Class.forName("ha.chi.neo.ui.composer.ComposerMetaPillHelper")
            .getDeclaredMethod("formatTurnStats", long.class, int.class);
        fmtStats.setAccessible(true);
        String turnStr = (String) fmtStats.invoke(null, (42L * 60L + 31L) * 1000L, 7200);
        check("42m 31s · ↓7.2k tok".equals(turnStr), "formatTurnStats == 42m 31s · ↓7.2k tok: " + turnStr);

        // 5. User font import/persistence/WOFF unpacking/generation refresh
        int g0 = ha.chi.neo.ui.theme.UserFontStore.generation();
        String tag0 = ha.chi.neo.ui.theme.NativeFontLoader.activeFontTag();
        ha.chi.neo.ui.theme.UserFontStore.invalidate("2c460a7a7106");
        check(ha.chi.neo.ui.theme.UserFontStore.generation() == g0 + 1
                && !tag0.equals(ha.chi.neo.ui.theme.NativeFontLoader.activeFontTag()),
            "UserFontStore.invalidate bumps generation and updates NativeFontLoader.activeFontTag()");
        byte[] sampleTable = "hello-woff-table-data-1234567890".repeat(8).getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream zOut = new java.io.ByteArrayOutputStream();
        try (java.util.zip.DeflaterOutputStream dos = new java.util.zip.DeflaterOutputStream(zOut)) {
            dos.write(sampleTable);
        }
        byte[] comp = zOut.toByteArray();
        java.io.ByteArrayOutputStream woff = new java.io.ByteArrayOutputStream();
        woff.write(new byte[] { 'w', 'O', 'F', 'F', 0, 1, 0, 0, 0, 0, 0, 0, 0, 1 });
        for (int i = 0; i < 30; i++) woff.write(0);
        int off = 64, clen = comp.length, olen = sampleTable.length;
        woff.write(new byte[] { 'n', 'a', 'm', 'e',
            (byte) (off >> 24), (byte) (off >> 16), (byte) (off >> 8), (byte) off,
            (byte) (clen >> 24), (byte) (clen >> 16), (byte) (clen >> 8), (byte) clen,
            (byte) (olen >> 24), (byte) (olen >> 16), (byte) (olen >> 8), (byte) olen,
            0, 0, 0, 0 });
        woff.write(comp);
        byte[] sfnt = ha.chi.neo.ui.theme.UserFontStore.unpackWoffIfNeeded(woff.toByteArray());
        check(sfnt != null && sfnt.length >= 28 + olen && sfnt[0] == 0 && sfnt[1] == 1 && sfnt[12] == 'n' && sfnt[13] == 'a'
                && java.util.Arrays.equals(sfnt, 28, 28 + olen, sampleTable, 0, olen),
            "UserFontStore.unpackWoffIfNeeded unpacks WOFF 1.0 into valid SFNT bytes");
    }

    private static void testBatch01CrossProviderPickFix11() throws Exception {
        Class<?> msCls = Class.forName("ha.chi.neo.ui.composer.ComposerModelSheet");
        Method resolvePick = msCls.getDeclaredMethod("resolvePickProvider",
            ComposerModels.ModelsCatalog.class, String.class);
        Method isViewingActive = msCls.getDeclaredMethod("isViewingActiveProvider",
            ComposerModels.ModelsCatalog.class, String.class);
        resolvePick.setAccessible(true);
        isViewingActive.setAccessible(true);

        String json = "{"
            + "\"provider\":\"antigravity\","
            + "\"listProvider\":\"gemini-key\","
            + "\"current\":\"gemini-4-neon\","
            + "\"defaultModel\":\"gemini-3.8-flash\","
            + "\"nativeModels\":true,"
            + "\"models\":[{\"id\":\"gemini-3.1-pro\",\"name\":\"Gemini 3.1 Pro\",\"context_window\":1048576}]"
            + "}";
        ComposerModels.ModelsCatalog crossCat = ComposerCodec.parseModelsCatalog(json);
        String pickedProv = (String) resolvePick.invoke(null, crossCat, "gemini-key");
        boolean viewingActive = (boolean) isViewingActive.invoke(null, crossCat, "gemini-key");
        check("gemini-key".equals(pickedProv),
            "#11: cross-provider pick must use listProvider (gemini-key), not session provider (got " + pickedProv + ")");
        check(!viewingActive,
            "#11: browsing gemini-key while session is on antigravity must not mark antigravity model active");

        ComposerModels.ModelsCatalog sameCat = ComposerCodec.parseModelsCatalog(
            "{\"provider\":\"antigravity\",\"listProvider\":\"antigravity\",\"current\":\"gemini-4-neon\",\"models\":[]}");
        check("antigravity".equals(resolvePick.invoke(null, sameCat, "antigravity")),
            "#11: same-provider pick resolves antigravity");
        check((boolean) isViewingActive.invoke(null, sameCat, "antigravity"),
            "#11: same-provider view marks active");

        String draftPath = ComposerCodec.buildModelsCatalogPath(
            "", "gemini-key", Map.of("provider", "antigravity", "model", "gemini-4-neon", "effort", "high"), "proj-1");
        check("/api/models?project=proj-1&provider=antigravity&model=gemini-4-neon&effort=high&browse=gemini-key".equals(draftPath),
            "#11: draft models path encodes project + pendingPin + browse: " + draftPath);
        String existingPath = ComposerCodec.buildModelsCatalogPath(
            "sid-1", "gemini-key", Map.of("provider", "ignored", "model", "ignored"), "proj-ignored");
        check("/api/models?sid=sid-1&browse=gemini-key".equals(existingPath),
            "#11: existing session models path omits draft pin/project: " + existingPath);
    }

    private static void testComposerMetaPillOpenAiPrefix() throws Exception {
        Class<?> helperCls = Class.forName("ha.chi.neo.ui.composer.ComposerMetaPillHelper");
        Method fmt = helperCls.getDeclaredMethod("formatModelLabelText",
            ComposerModels.SessionModelInfo.class, String.class);
        fmt.setAccessible(true);

        ComposerModels.SessionModelInfo oai = new ComposerModels.SessionModelInfo(
            "openai", "gpt-6.2-astra", "gpt-6.2-astra", "xhigh", "xhigh", true, "antigravity", "gemini-4-neon", "xhigh");
        check("OpenAI · gpt-6.2-astra · xhigh".equals(fmt.invoke(null, oai, "")),
            "openai session shows OpenAI prefix with model and effort");

        ComposerModels.SessionModelInfo oaiClaude = new ComposerModels.SessionModelInfo(
            "openai", "claude-opus-5-5", "claude-opus-5-5", "", "", true, "antigravity", "", "");
        check("OpenAI · Opus 5.5".equals(fmt.invoke(null, oaiClaude, "")),
            "openai session with claude model name still distinguishes OpenAI prefix");

        ComposerModels.SessionModelInfo ag = new ComposerModels.SessionModelInfo(
            "antigravity", "claude-opus-5-5", "", "xhigh", "xhigh", true, "antigravity", "gemini-4-neon", "xhigh");
        check("Opus 5.5 · xhigh".equals(fmt.invoke(null, ag, "")),
            "antigravity session stays compact without OpenAI prefix");
    }

    private static void testBatch01NewChatRapidSendFix12() throws Exception {
        // Fake deterministic synchronous UI runner with manual timer trigger
        final List<Runnable> delayedTasks = new ArrayList<>();
        NewChatSendSequencer.UiRunner uiRunner = new NewChatSendSequencer.UiRunner() {
            @Override public void post(Runnable r) { r.run(); }
            @Override public NewChatSendSequencer.DelayHandle postDelayed(Runnable r, long delayMs) {
                delayedTasks.add(r);
                return () -> delayedTasks.remove(r);
            }
        };

        // Case 1: M1 in-flight -> M2 clicked -> M2 waits -> M1 returns run-1 -> M2 dispatches with follow=run-1
        NewChatSendSequencer seq = new NewChatSendSequencer(uiRunner, 15_000L);
        final long[] viewGen = { 1L };
        final String[] curSid = { "" };
        final String[] trackedRun = { "" };
        final List<String> posted = new ArrayList<>();
        final Consumer<Boolean>[] m1Done = new Consumer[1];
        final int[] rejectedCount = { 0 };

        seq.enqueue(1L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M1:" + liveSid + ":" + liveFollow);
                m1Done[0] = onUiDone;
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) { rejectedCount[0]++; }
        });
        check(posted.size() == 1 && "M1::".equals(posted.get(0)), "#12: M1 dispatched initially");

        seq.enqueue(1L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M2:" + liveSid + ":" + liveFollow);
                onUiDone.accept(true);
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) { rejectedCount[0]++; }
        });
        check(posted.size() == 1,
            "#12: M2 MUST NOT dispatch with (null, null) before M1 receipt (posted=" + posted + ")");

        trackedRun[0] = "run-1";
        m1Done[0].accept(true);
        check(posted.size() == 2 && "M2::run-1".equals(posted.get(1)),
            "#12: after M1 returns run-1, M2 dispatches with follow=run-1 (posted=" + posted + ")");
        check(rejectedCount[0] == 0, "#12: no rejection on success path");

        // Case 2: M1 fails -> M2 MUST NOT dispatch with (null, null), rejected locally
        NewChatSendSequencer seqFail = new NewChatSendSequencer(uiRunner, 15_000L);
        posted.clear();
        trackedRun[0] = "";
        final boolean[] rej2 = { false };
        seqFail.enqueue(2L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return 2L; }
            @Override public String currentSessionId() { return ""; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M1");
                m1Done[0] = onUiDone;
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {}
        });
        seqFail.enqueue(2L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return 2L; }
            @Override public String currentSessionId() { return ""; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M2-BAD");
                onUiDone.accept(false);
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {
                rej2[0] = !switchedAway && !timedOut;
            }
        });
        m1Done[0].accept(false);
        check(posted.size() == 1 && rej2[0],
            "#12: when M1 fails, M2 must be rejected locally without sending (null, null)");

        // Case 3: M1 times out -> M2 rejected locally with timedOut=true
        NewChatSendSequencer seqTimeout = new NewChatSendSequencer(uiRunner, 15_000L);
        posted.clear();
        delayedTasks.clear();
        final boolean[] rejTimeout = { false };
        seqTimeout.enqueue(3L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return 3L; }
            @Override public String currentSessionId() { return ""; }
            @Override public String trackedRunId() { return ""; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M1");
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {}
        });
        seqTimeout.enqueue(3L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return 3L; }
            @Override public String currentSessionId() { return ""; }
            @Override public String trackedRunId() { return ""; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M2-BAD");
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {
                rejTimeout[0] = !switchedAway && timedOut;
            }
        });
        check(!delayedTasks.isEmpty(), "#12: timeout task scheduled while waiting for M1");
        delayedTasks.get(0).run();
        check(posted.size() == 1 && rejTimeout[0], "#12: timeout rejects M2 locally without double-empty send");

        // Case 4: M1 adopts real session S1 -> M2 dispatches with liveSid=S1, liveFollow=""
        NewChatSendSequencer seqAdopt = new NewChatSendSequencer(uiRunner, 15_000L);
        posted.clear();
        curSid[0] = "";
        trackedRun[0] = "";
        viewGen[0] = 4L;
        seqAdopt.enqueue(4L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M1:" + liveSid + ":" + liveFollow);
                m1Done[0] = onUiDone;
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {}
        });
        seqAdopt.enqueue(4L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M2:" + liveSid + ":" + liveFollow);
                onUiDone.accept(true);
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {}
        });
        curSid[0] = "S1";
        trackedRun[0] = "run-1";
        m1Done[0].accept(true);
        check(posted.size() == 2 && "M2:S1:".equals(posted.get(1)),
            "#12: after M1 adopts S1, M2 dispatches with liveSid=S1 (posted=" + posted + ")");

        // Case 5: user switches viewGen while M1 is in-flight -> M2 rejected with switchedAway=true
        NewChatSendSequencer seqSwitch = new NewChatSendSequencer(uiRunner, 15_000L);
        posted.clear();
        viewGen[0] = 5L;
        final boolean[] rejSwitched = { false };
        seqSwitch.enqueue(5L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return ""; }
            @Override public String trackedRunId() { return ""; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M1");
                m1Done[0] = onUiDone;
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {}
        });
        seqSwitch.enqueue(5L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return ""; }
            @Override public String trackedRunId() { return ""; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M2-BAD");
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {
                rejSwitched[0] = switchedAway && !timedOut;
            }
        });
        viewGen[0] = 6L;
        m1Done[0].accept(true);
        check(posted.size() == 1 && rejSwitched[0],
            "#12: switching viewGen before M1 settles rejects M2 with switchedAway=true");

        // Case 6: M1 fails -> retry / subsequent send in SAME viewGen MUST dispatchHttp (not permanently rejected)
        NewChatSendSequencer seqRetry = new NewChatSendSequencer(uiRunner, 15_000L);
        posted.clear();
        rejectedCount[0] = 0;
        viewGen[0] = 7L;
        curSid[0] = "";
        trackedRun[0] = "";
        seqRetry.enqueue(7L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M1:" + liveSid + ":" + liveFollow);
                m1Done[0] = onUiDone;
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) { rejectedCount[0]++; }
        });
        m1Done[0].accept(false);
        check(seqRetry.isChainIdle(), "#12: chain is idle after M1 fails");

        seqRetry.enqueue(7L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M2:" + liveSid + ":" + liveFollow);
                m1Done[0] = onUiDone;
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) { rejectedCount[0]++; }
        });
        check(posted.size() == 2 && "M2::".equals(posted.get(1)) && rejectedCount[0] == 0,
            "#12: retry after M1 failure in same viewGen MUST dispatchHttp (posted=" + posted + ", rej=" + rejectedCount[0] + ")");
        trackedRun[0] = "run-7";
        curSid[0] = "S7";
        m1Done[0].accept(true);

        // Case 7: M1 succeeded previously -> next send in same viewGen dispatches immediately with sid/follow
        seqRetry.enqueue(7L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M3:" + liveSid + ":" + liveFollow);
                onUiDone.accept(true);
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) { rejectedCount[0]++; }
        });
        check(posted.size() == 3 && "M3:S7:".equals(posted.get(2)) && rejectedCount[0] == 0,
            "#12: subsequent send after M1 success dispatches immediately with S7 (posted=" + posted + ")");

        // Case 8: isChainIdle() inside onRejectedBeforeSend: true when M1 failed, false when M1 is still in flight on timeout
        NewChatSendSequencer seqIdle = new NewChatSendSequencer(uiRunner, 15_000L);
        posted.clear();
        delayedTasks.clear();
        viewGen[0] = 8L;
        curSid[0] = "";
        trackedRun[0] = "";
        final boolean[] idleOnFailReject = { false };
        seqIdle.enqueue(8L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M1");
                m1Done[0] = onUiDone;
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {}
        });
        seqIdle.enqueue(8L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {}
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {
                idleOnFailReject[0] = seqIdle.isChainIdle();
            }
        });
        m1Done[0].accept(false);
        check(idleOnFailReject[0], "#12: isChainIdle() must be true inside onRejectedBeforeSend when M1 failed and no sends remain");

        NewChatSendSequencer seqTimeoutIdle = new NewChatSendSequencer(uiRunner, 15_000L);
        posted.clear();
        delayedTasks.clear();
        viewGen[0] = 9L;
        final boolean[] idleOnTimeoutReject = { true };
        seqTimeoutIdle.enqueue(9L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M1");
                m1Done[0] = onUiDone;
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {}
        });
        seqTimeoutIdle.enqueue(9L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {}
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {
                idleOnTimeoutReject[0] = seqTimeoutIdle.isChainIdle();
            }
        });
        delayedTasks.get(0).run();
        check(!idleOnTimeoutReject[0], "#12: isChainIdle() must be false when M2 timed out while M1 is still in flight");

        // While M1 is still in flight after M2 timed out, M3 MUST still wait for M1 (not fire double-empty)
        seqTimeoutIdle.enqueue(9L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return viewGen[0]; }
            @Override public String currentSessionId() { return curSid[0]; }
            @Override public String trackedRunId() { return trackedRun[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                posted.add("M3:" + liveSid + ":" + liveFollow);
                onUiDone.accept(true);
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {}
        });
        check(posted.size() == 1, "#12: M3 after M2 timeout must still wait while M1 is in flight");
        trackedRun[0] = "run-9";
        m1Done[0].accept(true);
        check(posted.size() == 2 && "M3::run-9".equals(posted.get(1)),
            "#12: M3 dispatches with follow=run-9 once M1 finishes (posted=" + posted + ")");
    }

    private static void testBatch01UploadAdoptOwnerFix13() {
        // Sequence 1: blank new chat starts upload -> adopts realSid -> upload finishes -> realSid count == 0 and gets attachment
        ComposerUploadTracker tracker = new ComposerUploadTracker();
        DraftStore drafts = DraftStore.forPreferences(new MemorySharedPreferences());
        drafts.keepSent("", "first msg", List.of(), "idem-1");

        String owner = tracker.captureOwnerToken();
        int cntAfterStart = tracker.adjustUploadingCount(owner, 1);
        check(cntAfterStart == 1 && tracker.uploadingCountForCurrent() == 1,
            "#13: upload start sets current uploadingCount=1");

        check(tracker.adoptNewSessionId("S1"), "#13: adoptNewSessionId succeeds on blank draft");
        drafts.adoptNewSession("S1");
        check(tracker.uploadingCountForCurrent() == 1, "#13: upload count migrates to S1 after adopt");

        int cntAfterDone = tracker.adjustUploadingCount(owner, -1);
        ComposerUploadTracker.OwnerResolution res = tracker.resolve(owner);
        check(cntAfterDone == 0 && tracker.uploadingCountForCurrent() == 0,
            "#13: upload completion decrements S1 count to 0 (got " + cntAfterDone + ", current=" + tracker.uploadingCountForCurrent() + ")");
        check("S1".equals(res.storageSessionId()) && res.matchesCurrent(),
            "#13: late upload callback resolves to adopted S1 (got sid=" + res.storageSessionId() + ", match=" + res.matchesCurrent() + ")");

        // Sequence 2: blank new chat starts upload -> adopts S1 -> switches to S2 -> upload finishes -> goes to S1, S2 untouched
        ComposerUploadTracker t2 = new ComposerUploadTracker();
        DraftStore d2 = DraftStore.forPreferences(new MemorySharedPreferences());
        String o2 = t2.captureOwnerToken();
        t2.adjustUploadingCount(o2, 1);
        t2.adoptNewSessionId("S1");
        t2.switchSession("S2");
        check(t2.uploadingCountForCurrent() == 0, "#13: S2 starts with uploadingCount=0");
        int s2UiCnt = t2.adjustUploadingCount(o2, -1);
        ComposerUploadTracker.OwnerResolution r2 = t2.resolve(o2);
        check(s2UiCnt == -1 && t2.uploadingCountForCurrent() == 0, "#13: S2 count stays 0");
        check(!r2.matchesCurrent() && "S1".equals(r2.storageSessionId()),
            "#13: upload after adopt+switch resolves to S1, not blank or S2");
        ComposerModels.AttachmentItem att = new ComposerModels.AttachmentItem("uploads/a.png", "a.png", "image", 128L, false);
        d2.putAway(r2.storageSessionId(), "", List.of(att));
        check(d2.get("S1") != null && d2.get("S1").attachments().size() == 1 && d2.get("S2") == null && d2.get("") == null,
            "#13: attachment stored in S1 draft only");
        t2.switchSession("S1");
        check(t2.uploadingCountForCurrent() == 0, "#13: switching back to S1 has count=0");

        // Sequence 3: blank #1 starts upload -> switches to S2 -> switches to blank #2 -> #1 must not block or match #2
        ComposerUploadTracker t3 = new ComposerUploadTracker();
        String oBlank1 = t3.captureOwnerToken();
        t3.adjustUploadingCount(oBlank1, 1);
        t3.switchSession("S2");
        t3.switchSession("");
        check(t3.uploadingCountForCurrent() == 0,
            "#13/#6: new blank draft #2 must have independent uploadingCount=0");
        check(!t3.resolve(oBlank1).matchesCurrent(),
            "#13/#6: blank #1 upload must not match new blank draft #2");

        // #17 Medium: 已有会话 A 上传未完成时触发 ACP 换号 A->B，in-flight ownerToken 应跟随归属 B；且与手动切回 A 的新上传隔离
        ComposerUploadTracker tAcp = new ComposerUploadTracker();
        DraftStore dAcp = DraftStore.forPreferences(new MemorySharedPreferences());
        tAcp.switchSession("A");
        String tokA1 = tAcp.captureOwnerTokenFor("A");
        tAcp.adjustUploadingCount(tokA1, 1);
        check(tAcp.uploadingCountForCurrent() == 1, "#17: A has 1 in-flight upload");

        check(tAcp.adoptSwitchedSession("A", "B"), "#17: ACP switches A -> B");
        dAcp.adoptSwitchedSession("A", "B");
        check("B".equals(tAcp.currentSessionId()) && tAcp.uploadingCountForCurrent() == 1,
            "#17: B inherits in-flight upload count");

        // 子场景 1：仍在 B 上时上传完成，tokA1 必须命中 B（清空 B 的计数并把附件存入 B）
        ComposerUploadTracker.OwnerResolution rSwitched = tAcp.resolve(tokA1);
        check("B".equals(rSwitched.storageSessionId()) && rSwitched.matchesCurrent(),
            "#17: in-flight token captured on A resolves to switched B (got sid=" + rSwitched.storageSessionId() + ")");
        int cntAfterB = tAcp.adjustUploadingCount(tokA1, -1);
        check(cntAfterB == 0 && tAcp.uploadingCountForCurrent() == 0,
            "#17: completing tokA1 decrements B uploadingCount to 0 (got " + cntAfterB + ", cur=" + tAcp.uploadingCountForCurrent() + ")");
        dAcp.putAway(rSwitched.storageSessionId(), "", List.of(att));
        check(dAcp.get("B") != null && dAcp.get("B").attachments().size() == 1 && dAcp.get("A") == null,
            "#17: attachment from switched upload is placed in B only");

        // 子场景 2：换号 A->B 后用户手动切回 A 再开新上传 tokA2，换号前 tokA1 仍归 B，tokA2 归 A 互不串号
        ComposerUploadTracker tIso = new ComposerUploadTracker();
        DraftStore dIso = DraftStore.forPreferences(new MemorySharedPreferences());
        tIso.switchSession("A");
        String tokBeforeSwitch = tIso.captureOwnerTokenFor("A");
        tIso.adjustUploadingCount(tokBeforeSwitch, 1);
        check(tIso.adoptSwitchedSession("A", "B"), "#17: ACP switches A -> B for isolation case");
        tIso.switchSession("A"); // 手动切回 A（新访问代次）
        check(tIso.uploadingCountForCurrent() == 0, "#17: manual switch back to A starts with count=0");
        String tokAfterReturnA = tIso.captureOwnerTokenFor("A");
        tIso.adjustUploadingCount(tokAfterReturnA, 1);
        check(tIso.uploadingCountForCurrent() == 1, "#17: new upload on A increments A count=1");

        ComposerUploadTracker.OwnerResolution rOld = tIso.resolve(tokBeforeSwitch);
        ComposerUploadTracker.OwnerResolution rNew = tIso.resolve(tokAfterReturnA);
        check("B".equals(rOld.storageSessionId()) && !rOld.matchesCurrent(),
            "#17: pre-switch token still resolves to B even after returning to A (got " + rOld.storageSessionId() + ")");
        check("A".equals(rNew.storageSessionId()) && rNew.matchesCurrent(),
            "#17: post-return token resolves to A (got " + rNew.storageSessionId() + ")");
        tIso.adjustUploadingCount(tokBeforeSwitch, -1);
        check(tIso.uploadingCountForCurrent() == 1,
            "#17: finishing pre-switch token must not clear A's new upload count");
        dIso.putAway(rOld.storageSessionId(), "", List.of(att));
        check(dIso.get("B") != null && dIso.get("B").attachments().size() == 1 && dIso.get("A") == null,
            "#17: pre-switch attachment lands on B, not A");
        tIso.adjustUploadingCount(tokAfterReturnA, -1);
        check(tIso.uploadingCountForCurrent() == 0, "#17: finishing A's own upload clears A count to 0");
    }

    private static void testRedTeamRtA02UploadAdoptLockout() {
        ComposerModels.AttachmentItem att = new ComposerModels.AttachmentItem("uploads/rt.png", "rt.png", "image", 64L, false);
        // 1) A(ep:2) uploading -> switch C -> back A(ep:4) -> ACP switch A->B -> finish/fail -> B == 0 & attachment in B, C->B == 0
        ComposerUploadTracker t1 = new ComposerUploadTracker();
        DraftStore d1 = DraftStore.forPreferences(new MemorySharedPreferences());
        t1.switchSession("A");
        String tokEp2 = t1.captureOwnerTokenFor("A");
        t1.adjustUploadingCount(tokEp2, 1);
        t1.switchSession("C");
        t1.switchSession("A");
        check(t1.uploadingCountForCurrent() == 1, "RT-A02-1: returning to A still shows 1 uploading");
        check(t1.adoptSwitchedSession("A", "B"), "RT-A02-1: adoptSwitchedSession A->B succeeds");
        check(t1.uploadingCountForCurrent() == 1, "RT-A02-1: B inherits 1 in-flight upload");
        int afterDone1 = t1.adjustUploadingCount(tokEp2, -1);
        ComposerUploadTracker.OwnerResolution res1 = t1.resolve(tokEp2);
        check(afterDone1 == 0 && t1.uploadingCountForCurrent() == 0,
            "RT-A02-1: B uploadingCountForCurrent MUST drop to 0 after old epoch upload finishes (got " + t1.uploadingCountForCurrent() + ")");
        check("B".equals(res1.storageSessionId()) && res1.matchesCurrent(),
            "RT-A02-1: attachment resolves to B (got " + res1.storageSessionId() + ")");
        d1.putAway(res1.storageSessionId(), "", List.of(att));
        check(d1.get("B") != null && d1.get("B").attachments().size() == 1 && d1.get("A") == null,
            "RT-A02-1: attachment stored in B only");
        t1.switchSession("C");
        t1.switchSession("B");
        check(t1.uploadingCountForCurrent() == 0, "RT-A02-1: revisiting C->B remains 0");

        // 2) On C capture A's ownerToken -> upload -> back A -> ACP switch A->B -> finish -> B == 0 & attachment in B
        ComposerUploadTracker t2 = new ComposerUploadTracker();
        DraftStore d2 = DraftStore.forPreferences(new MemorySharedPreferences());
        t2.switchSession("C");
        String tokAwayA = t2.captureOwnerTokenFor("A");
        t2.adjustUploadingCount(tokAwayA, 1);
        t2.switchSession("A");
        check(t2.uploadingCountForCurrent() == 1, "RT-A02-2: switching to A shows away upload count=1");
        check(t2.adoptSwitchedSession("A", "B"), "RT-A02-2: adoptSwitchedSession A->B succeeds");
        int afterDone2 = t2.adjustUploadingCount(tokAwayA, -1);
        ComposerUploadTracker.OwnerResolution res2 = t2.resolve(tokAwayA);
        check(afterDone2 == 0 && t2.uploadingCountForCurrent() == 0,
            "RT-A02-2: B uploadingCountForCurrent MUST drop to 0 after away upload finishes (got " + t2.uploadingCountForCurrent() + ")");
        check("B".equals(res2.storageSessionId()) && res2.matchesCurrent(),
            "RT-A02-2: away upload attachment resolves to B (got " + res2.storageSessionId() + ")");
        d2.putAway(res2.storageSessionId(), "", List.of(att));
        check(d2.get("B") != null && d2.get("B").attachments().size() == 1 && d2.get("A") == null,
            "RT-A02-2: away upload attachment stored in B only");
    }

    private static void testRedTeamRtA01TrackedRunIdGuard() throws Exception {
        Class<?> routerCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter");
        Method shouldUpdate = routerCls.getDeclaredMethod("shouldUpdateTrackedRunId",
            String.class, NativeActionClient.SendResult.class);
        shouldUpdate.setAccessible(true);

        Class<?> livenessCls = Class.forName("ha.chi.neo.ui.shell.ChatLivenessTracker");
        var ctor = livenessCls.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object liveness = ctor.newInstance();
        Method getTracked = livenessCls.getDeclaredMethod("trackedRunId");
        Method setTracked = livenessCls.getDeclaredMethod("setTrackedRunId", String.class);
        Method matchesView = livenessCls.getDeclaredMethod("matchesCurrentView", String.class, String.class, String.class);
        getTracked.setAccessible(true);
        setTracked.setAccessible(true);
        matchesView.setAccessible(true);

        // Blank new chat sends M1 (started=true, id=r1), then queued M2 (started=false, id=r2), then interjected M3 (injected=true, id=r3)
        NativeActionClient.SendResult res1 = new NativeActionClient.SendResult(true, "r1", true, false, false, 200, "");
        NativeActionClient.SendResult res2 = new NativeActionClient.SendResult(true, "r2", false, false, false, 200, "");
        NativeActionClient.SendResult res3 = new NativeActionClient.SendResult(true, "r3", false, true, false, 200, "");
        NativeActionClient.SendResult resNext = new NativeActionClient.SendResult(true, "r4", true, false, false, 200, "");
        NativeActionClient.SendResult resFail = new NativeActionClient.SendResult(false, "r5", true, false, false, 500, "err");

        String cur = (String) getTracked.invoke(liveness);
        if ((boolean) shouldUpdate.invoke(null, cur, res1)) setTracked.invoke(liveness, res1.runId());
        check("r1".equals(getTracked.invoke(liveness)), "RT-A01: M1 started=true sets trackedRunId=r1");

        cur = (String) getTracked.invoke(liveness);
        check(!(boolean) shouldUpdate.invoke(null, cur, res2), "RT-A01: queued M2 MUST NOT overwrite trackedRunId=r1");
        if ((boolean) shouldUpdate.invoke(null, cur, res2)) setTracked.invoke(liveness, res2.runId());
        check("r1".equals(getTracked.invoke(liveness)), "RT-A01: trackedRunId stays r1 after M2 queued");

        cur = (String) getTracked.invoke(liveness);
        check(!(boolean) shouldUpdate.invoke(null, cur, res3), "RT-A01: interjected M3 MUST NOT overwrite trackedRunId=r1");
        if ((boolean) shouldUpdate.invoke(null, cur, res3)) setTracked.invoke(liveness, res3.runId());
        check("r1".equals(getTracked.invoke(liveness)), "RT-A01: trackedRunId stays r1 after M3 injected");

        check(!(boolean) shouldUpdate.invoke(null, "", res2),
            "R2-A01: queued send (started=false) MUST NOT pollute trackedRunId even when trackedRunId is empty");
        Method shouldUpdate4 = routerCls.getDeclaredMethod("shouldUpdateTrackedRunId",
            String.class, String.class, boolean.class, NativeActionClient.SendResult.class);
        shouldUpdate4.setAccessible(true);
        check(!(boolean) shouldUpdate4.invoke(null, "S1", "", true, res2),
            "R2-A01: 4-arg shouldUpdateTrackedRunId rejects queued send on active session");
        check((boolean) shouldUpdate4.invoke(null, "", "", false, res1),
            "R2-A01: 4-arg shouldUpdateTrackedRunId accepts started=true send");
        check((boolean) shouldUpdate.invoke(null, "r1", resNext), "RT-A01: later started=true run updates trackedRunId");
        check(!(boolean) shouldUpdate.invoke(null, "", resFail), "RT-A01: failed SendResult never updates trackedRunId");
        check(!(boolean) shouldUpdate.invoke(null, "", res3), "RT-A01: injected SendResult never updates trackedRunId");

        String tracked = (String) getTracked.invoke(liveness);
        LiveStatusModels.LiveSnapshot snap = new LiveStatusModels.LiveSnapshot(
            List.of(new LiveStatusModels.ActiveRunInfo("r1", "c1", "", "M1", "", "", 1000L, false, false, "default",
                List.of(new LiveStatusModels.PendingPermInfo("p1", "r1", "Bash", "Bash", "ls", "ls", "", "", List.of(), false, "", "", false, false, List.of(), false)),
                List.of())),
            List.of(new LiveStatusModels.QueueEntry("r2", "c2", "M2", "", "r1", 1001L, false, false, false, false)),
            List.of(), Map.of(), 3, "antigravity", "m1", "", "default");
        LiveStatusModels.ActiveRunInfo active = LiveStatusQueries.runForSession(snap, "", tracked);
        List<LiveStatusModels.PendingPermInfo> perms = LiveStatusQueries.pendingPermsForSession(snap, "", tracked);
        boolean viewMatches = (boolean) matchesView.invoke(liveness, "", "", "r1");
        check(active != null && "r1".equals(active.id()), "RT-A01: runForSession retains active run r1");
        check(perms.size() == 1 && "p1".equals(perms.get(0).id()), "RT-A01: pendingPermsForSession retains p1");
        check(viewMatches, "RT-A01: ChatLivenessTracker.matchesCurrentView retains r1");
    }

    private static void testRedTeamRtA09ContinueIdemAndDoubleTap() throws Exception {
        Class<?> helperCls = Class.forName("ha.chi.neo.ui.shell.InterruptedResendHelper");
        Method planM = helperCls.getDeclaredMethod("plan",
            String.class, LiveStatusModels.InterruptedRun.class, List.class, boolean.class);
        Method idemM = helperCls.getDeclaredMethod("continueIdem", String.class);
        planM.setAccessible(true);
        idemM.setAccessible(true);

        // 1) Empty string pin preserved and restorePin == true
        var snap = ha.chi.neo.ui.model.LiveStatusCodec.decodeSnapshotObj(MiniJson.asObj(MiniJson.parse(
            "{\"interrupted\":[{\"id\":\"i-pin\",\"sessionId\":\"\",\"text\":\"hello\",\"why\":\"unstarted\","
            + "\"req\":{\"projectId\":\"\",\"pin\":{\"model\":\"\",\"effort\":\"\"}}}]}")));
        Object resendRes = planM.invoke(null, "", snap.interrupted().get(0), List.of(), true);
        Method restorePinM = resendRes.getClass().getMethod("restorePin");
        check((boolean) restorePinM.invoke(resendRes), "RT-A09: InterruptedResendHelper.plan restores pin with empty model/effort");

        // 2) continueIdem matches ^[A-Za-z0-9_-]{8,64}$, deterministic and collision-safe for long IDs
        String kEmpty = (String) idemM.invoke(null, "");
        String kShort = (String) idemM.invoke(null, "r1");
        String kSpec = (String) idemM.invoke(null, "run:1/a b");
        String longPrefix = "run_" + "x".repeat(60);
        String kLong1 = (String) idemM.invoke(null, longPrefix + "_1");
        String kLong2 = (String) idemM.invoke(null, longPrefix + "_2");
        String kLong1Again = (String) idemM.invoke(null, longPrefix + "_1");
        for (String k : new String[] { kEmpty, kShort, kSpec, kLong1, kLong2 }) {
            check(k != null && k.matches("^[A-Za-z0-9_-]{8,64}$"),
                "RT-A09: continueIdem matches ^[A-Za-z0-9_-]{8,64}$: " + k);
        }
        check(kLong1.equals(kLong1Again) && !kLong1.equals(kLong2),
            "RT-A09: continueIdem is stable and distinguishes long runIds differing at suffix");

        // 3) ComposerPermStripView.tryClaimContinueClick deduplicates same runId while allowing distinct runIds
        Class<?> stripCls = Class.forName("ha.chi.neo.ui.composer.ComposerPermStripView");
        Method claimM = stripCls.getDeclaredMethod("tryClaimContinueClick", Set.class, String.class);
        claimM.setAccessible(true);
        Set<String> claimed = new java.util.HashSet<>();
        check((boolean) claimM.invoke(null, claimed, "run-1"), "RT-A09: first click for run-1 allowed");
        check(!(boolean) claimM.invoke(null, claimed, "run-1"), "RT-A09: duplicate click for run-1 blocked");
        check((boolean) claimM.invoke(null, claimed, "run-2"), "RT-A09: click for distinct run-2 allowed");
        check(!(boolean) claimM.invoke(null, claimed, ""), "RT-A09: empty runId rejected");
        check(!(boolean) claimM.invoke(null, claimed, null), "RT-A09: null runId rejected");
    }

    private static void testRtA08ColdStartSendMarksUserActed() throws Exception {
        Class<?> ctrlCls = Class.forName("ha.chi.neo.ui.shell.NativeDrawerController");
        Class<?> hostCls = Class.forName("ha.chi.neo.ui.shell.NativeDrawerController$Host");
        Class<?> sdvCls = Class.forName("ha.chi.neo.ui.drawer.SessionDrawerView");
        Class<?> ncvCls = Class.forName("ha.chi.neo.ui.shell.NativeChatView");
        Object hostProxy = java.lang.reflect.Proxy.newProxyInstance(
            hostCls.getClassLoader(),
            new Class<?>[] { hostCls },
            (p, m, a) -> {
                if (m.getReturnType() == boolean.class) return false;
                if (m.getReturnType() == String.class) return "";
                return null;
            });
        var ctor = ctrlCls.getDeclaredConstructor(
            android.app.Activity.class, android.os.Handler.class, java.util.concurrent.ExecutorService.class,
            sdvCls, ncvCls, hostCls);
        ctor.setAccessible(true);
        Object drawerCtrl = ctor.newInstance(null, null, null, null, null, hostProxy);
        Method markM = ctrlCls.getDeclaredMethod("markUserActed");
        markM.setAccessible(true);
        var actedField = ctrlCls.getDeclaredField("userActedBeforeBoot");
        actedField.setAccessible(true);

        check(!(boolean) actedField.get(drawerCtrl), "RT-A08: fresh NativeDrawerController has userActedBeforeBoot=false");
        markM.invoke(drawerCtrl);
        boolean acted = (boolean) actedField.get(drawerCtrl);
        check(acted, "RT-A08: markUserActed sets userActedBeforeBoot=true");

        List<SessionSummary> sessions = List.of(new SessionSummary("old-1", "Old", 100L, 0L, false, 0, ""));
        DrawerLogic.BootSessionDecision dec = DrawerLogic.resolveBootSession("brand-new", true, sessions, acted);
        check(dec.action() == DrawerLogic.BootAction.NO_OP,
            "RT-A08: delayed boot list after markUserActed returns NO_OP instead of switching to list[0]");
    }

    private static void testRtA10MultiFailedRecoveryMergeAndSwitchedBlank() throws Exception {
        // 1. ComposerAttachmentBar.mergeRecovery preserves all 3 consecutive failed messages and deduplicates attachments
        Class<?> barCls = Class.forName("ha.chi.neo.ui.composer.ComposerAttachmentBar");
        Method mergeM = barCls.getDeclaredMethod("mergeRecovery",
            String.class, String.class, List.class,
            String.class, String.class, List.class);
        mergeM.setAccessible(true);

        ComposerModels.AttachmentItem a1 = new ComposerModels.AttachmentItem("uploads/a1.png", "a1.png", "image", 100L, false);
        ComposerModels.AttachmentItem a2 = new ComposerModels.AttachmentItem("uploads/a2.png", "a2.png", "image", 200L, false);
        ComposerModels.AttachmentItem a2Dup = new ComposerModels.AttachmentItem("uploads/a2.png", "a2.png", "image", 200L, false);
        ComposerModels.AttachmentItem a3 = new ComposerModels.AttachmentItem("uploads/a3.txt", "a3.txt", "file", 300L, false);

        Object p1 = mergeM.invoke(null, "", "", List.of(), "找回未确认消息", "第一条", List.of(a1));
        Method lblM = p1.getClass().getDeclaredMethod("label");
        Method txtM = p1.getClass().getDeclaredMethod("text");
        Method attM = p1.getClass().getDeclaredMethod("attachments");
        lblM.setAccessible(true); txtM.setAccessible(true); attM.setAccessible(true);

        Object p2 = mergeM.invoke(null, lblM.invoke(p1), txtM.invoke(p1), attM.invoke(p1),
            "找回未确认消息", "第二条", List.of(a2));
        Object p3 = mergeM.invoke(null, lblM.invoke(p2), txtM.invoke(p2), attM.invoke(p2),
            "找回未确认消息", "第三条", List.of(a2Dup, a3));

        String mergedText = (String) txtM.invoke(p3);
        @SuppressWarnings("unchecked")
        List<ComposerModels.AttachmentItem> mergedAtts = (List<ComposerModels.AttachmentItem>) attM.invoke(p3);
        check("第一条\n\n第二条\n\n第三条".equals(mergedText),
            "RT-A10: 3 failed sends merge without dropping 2nd message (got '" + mergedText + "')");
        check(mergedAtts.size() == 3
                && "uploads/a1.png".equals(mergedAtts.get(0).path())
                && "uploads/a2.png".equals(mergedAtts.get(1).path())
                && "uploads/a3.txt".equals(mergedAtts.get(2).path()),
            "RT-A10: mergeRecovery deduplicates attachments by path");

        // 2. NativeWorkspaceComposerRouter.decideFailedRestore mirrors onRejectedBeforeSend for switched blank & returned sessions
        Class<?> routerCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter");
        Method decideM = routerCls.getDeclaredMethod("decideFailedRestore", boolean.class, String.class, String.class);
        decideM.setAccessible(true);

        Object actPutAwayBlank = decideM.invoke(null, false, "", "S2");
        Object actRestoreReturnedBlank = decideM.invoke(null, false, "", "");
        Object actPutAwayS1 = decideM.invoke(null, false, "S1", "S2");
        Object actRestoreReturnedS1 = decideM.invoke(null, false, "S1", "S1");
        check("PUT_AWAY".equals(String.valueOf(actPutAwayBlank)),
            "RT-A10: !sameGen switched away from blank chat puts failed msg into blank draft slot");
        check("RESTORE_OR_RECOVER".equals(String.valueOf(actRestoreReturnedBlank)),
            "RT-A10: !sameGen returned to blank chat restores failed msg");
        check("PUT_AWAY".equals(String.valueOf(actPutAwayS1)),
            "RT-A10: !sameGen switched away from S1 to S2 puts failed msg into S1 draft");
        check("RESTORE_OR_RECOVER".equals(String.valueOf(actRestoreReturnedS1)),
            "RT-A10: !sameGen returned to S1 restores failed msg");

        // Verify DraftStore.putAway("", ...) actually retains blank chat text & attachments when switched to S2
        DraftStore drafts = DraftStore.forPreferences(new MemorySharedPreferences());
        ComposerUploadTracker tracker = new ComposerUploadTracker();
        String blankToken = tracker.captureOwnerTokenFor("");
        tracker.switchSession("S2");
        String effectiveOwnerSid = tracker.resolve(blankToken).storageSessionId();
        check("".equals(effectiveOwnerSid) && "PUT_AWAY".equals(String.valueOf(decideM.invoke(null, false, effectiveOwnerSid, tracker.currentSessionId()))),
            "RT-A10: blankToken resolves to '' while current is S2");
        drafts.putAway(effectiveOwnerSid, "空白会话失败正文", List.of(a1));
        check(drafts.get("") != null && "空白会话失败正文".equals(drafts.get("").text())
                && drafts.get("").attachments().size() == 1 && drafts.get("S2") == null,
            "RT-A10: blank new chat failed send after switching away is preserved under '' draft slot");
    }

    private static void testR2A01A06A10Fixes() throws Exception {
        // 1. R2-A01: NewChatSendSequencer forwards followRunId() for blank-page queued run q1 -> M2 gets follow=q1
        NewChatSendSequencer seq = new NewChatSendSequencer(new NewChatSendSequencer.UiRunner() {
            @Override public void post(Runnable r) { r.run(); }
            @Override public NewChatSendSequencer.DelayHandle postDelayed(Runnable r, long delayMs) { return () -> {}; }
        }, 5000L);
        final List<String> dispatches = new ArrayList<>();
        final Consumer<Boolean>[] m1Cb = new Consumer[1];
        final String[] followRef = { "" };
        seq.enqueue(1L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return 1L; }
            @Override public String currentSessionId() { return ""; }
            @Override public String trackedRunId() { return ""; }
            @Override public String followRunId() { return followRef[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                dispatches.add("M1:" + liveSid + ":" + liveFollow);
                m1Cb[0] = onUiDone;
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {}
        });
        seq.enqueue(1L, new NewChatSendSequencer.SendCallback() {
            @Override public boolean isDestroyed() { return false; }
            @Override public long currentViewGen() { return 1L; }
            @Override public String currentSessionId() { return ""; }
            @Override public String trackedRunId() { return ""; }
            @Override public String followRunId() { return followRef[0]; }
            @Override public void dispatchHttp(String liveSid, String liveFollow, Consumer<Boolean> onUiDone) {
                dispatches.add("M2:" + liveSid + ":" + liveFollow);
                onUiDone.accept(true);
            }
            @Override public void onRejectedBeforeSend(boolean switchedAway, boolean timedOut) {
                throw new AssertionError("M2 should dispatch with follow=q1, not reject");
            }
        });
        followRef[0] = "q1";
        m1Cb[0].accept(true);
        check(dispatches.size() == 2 && "M2::q1".equals(dispatches.get(1)),
            "R2-A01: NewChatSendSequencer uses followRunId() for blank queued M1 -> M2 (got " + dispatches + ")");

        // 2. R2-A06: ComposerPermStripView.releaseContinueClick allows retry after failure, and router onFailed fires at most once
        Class<?> stripCls = Class.forName("ha.chi.neo.ui.composer.ComposerPermStripView");
        Method claimM = stripCls.getDeclaredMethod("tryClaimContinueClick", Set.class, String.class);
        Method releaseM = stripCls.getDeclaredMethod("releaseContinueClick", Set.class, String.class);
        claimM.setAccessible(true);
        releaseM.setAccessible(true);
        Set<String> claimed = new java.util.HashSet<>();
        check((boolean) claimM.invoke(null, claimed, "intr-1"), "R2-A06: claim intr-1");
        check(!(boolean) claimM.invoke(null, claimed, "intr-1"), "R2-A06: duplicate intr-1 blocked while pending");
        check((boolean) releaseM.invoke(null, claimed, "intr-1"), "R2-A06: releaseContinueClick releases intr-1");
        check(!(boolean) releaseM.invoke(null, claimed, "intr-1"), "R2-A06: second release returns false");
        check((boolean) claimM.invoke(null, claimed, "intr-1"), "R2-A06: retry click succeeds after release");

        Class<?> routerCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter");
        Class<?> hostCls = Class.forName("ha.chi.neo.ui.shell.NativeWorkspaceComposerRouter$Host");
        Object destroyedHost = java.lang.reflect.Proxy.newProxyInstance(
            hostCls.getClassLoader(),
            new Class<?>[] { hostCls },
            (p, m, a) -> {
                if ("isDestroyed".equals(m.getName())) return true;
                if (m.getReturnType() == boolean.class) return false;
                if (m.getReturnType() == String.class) return "";
                return null;
            });
        var rCtor = routerCls.getDeclaredConstructors()[0];
        rCtor.setAccessible(true);
        Object router = rCtor.newInstance(null, null, java.util.concurrent.Executors.newSingleThreadExecutor(),
            null, null, null, null, destroyedHost);
        Method send6 = routerCls.getDeclaredMethod("onSendMessage",
            String.class, List.class, String.class, String.class, Runnable.class, Runnable.class);
        send6.setAccessible(true);
        AtomicInteger failCount = new AtomicInteger(0);
        send6.invoke(router, "continue", List.of(), "idem-a06", "auto", (Runnable) () -> {}, (Runnable) failCount::incrementAndGet);
        check(failCount.get() == 1, "R2-A06: destroyed host triggers onFailed exactly once (got " + failCount.get() + ")");

        // 3. R2-A10: ComposerUploadTracker retains in-flight count>0 aw:/ep: tokens past >64 insertions and evicts after count drops to 0
        ComposerUploadTracker ut = new ComposerUploadTracker();
        ut.switchSession("S2");
        String awActive = ut.captureOwnerTokenFor("S1");
        ut.adjustUploadingCount(awActive, 1);
        for (int i = 0; i < 70; i++) {
            ut.captureOwnerTokenFor("S_IDLE_" + i);
        }
        ComposerUploadTracker.OwnerResolution awRes = ut.resolve(awActive);
        check("S1".equals(awRes.storageSessionId()),
            "R2-A10: in-flight away token preserved past >64 idle captures (got " + awRes.storageSessionId() + ")");
        ut.switchSession("S1");
        check(ut.uploadingCountForCurrent() == 1, "R2-A10: S1 retains uploadingCount=1 after >64 away captures");
        String epActive = ut.captureOwnerTokenFor("S1");
        ut.adjustUploadingCount(epActive, 1);
        for (int i = 0; i < 70; i++) {
            ut.switchSession("S_EP_" + i);
        }
        check("S1".equals(ut.resolve(epActive).storageSessionId()),
            "R2-A10: in-flight ep token preserved past >64 session switches");
        ut.adjustUploadingCount(awActive, -1);
        ut.adjustUploadingCount(epActive, -1);
        for (int i = 0; i < 70; i++) {
            ut.captureOwnerTokenFor("S_AFTER_" + i);
        }
        check("".equals(ut.resolve(awActive).storageSessionId()),
            "R2-A10: once upload count drops to 0, old aw token becomes eligible for idle eviction");
    }

    private static void testBatch01SystemShareSwitchFix6() throws Exception {
        // Sub-case A: Session S1 accepts share (paused upload) -> switch to S2 -> complete -> S2 unchanged, S1 gets attachment
        runShareSwitchCase(false, false);
        // Sub-case B: Blank new chat "" accepts share (paused upload) -> switch to S2 -> complete -> S2 unchanged, "" gets attachment
        runShareSwitchCase(true, false);
        // Sub-case C: Blank new chat "" accepts share -> adopt S1 -> switch to S2 -> complete -> S1 gets attachment, S2 and "" unchanged
        runShareSwitchCase(true, true);
        // Sub-case D: Blank #1 accepts share with text -> switch S2 -> switch blank #2 -> upload fails -> uploadingCount resets to 0 & blank #1 keeps text
        runShareBlankReenterAndFailureCase();
        // Sub-case E (R-41): 3-URI batch partial failure (2 ok, 1 fail), all-fail, runtime exception, and host destroy / hostAlive=false mid-upload
        runShareBatchPartialAllFailAndExceptionCases();
        runShareBatchHostDestroyedMidUploadCases();
        // Sub-case F (R-90): BridgeShellReceiver protocol dispatch without concrete shell downcast
        runBridgeReceiverProtocolContractCases();
    }

    private static void runShareBatchPartialAllFailAndExceptionCases() throws Exception {
        // 1) Partial failure: 2 succeed, 1 fails
        {
            ComposerUploadTracker tracker = new ComposerUploadTracker();
            tracker.switchSession("S1");
            List<String> events = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger plusCalls = new AtomicInteger(0);
            AtomicInteger minusCalls = new AtomicInteger(0);
            AtomicInteger attachCalls = new AtomicInteger(0);
            AtomicReference<String> attachedOwner = new AtomicReference<>("");
            List<NativeHostBridge.UploadedGatewayFile> attached = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger idx = new AtomicInteger(0);
            AtomicBoolean sawSyncPlusBeforeUpload = new AtomicBoolean(false);
            CountDownLatch releaseFirst = new CountDownLatch(1);

            MainBridgeShareHelper.ShareSink sink = new MainBridgeShareHelper.ShareSink() {
                @Override public String captureOwner() {
                    String tok = tracker.captureOwnerToken();
                    events.add("capture:" + tok);
                    return tok;
                }
                @Override public void insertDraft(String ownerToken, String text) {
                    events.add("draft:" + ownerToken + ":" + text);
                }
                @Override public void adjustUploading(String ownerToken, int delta) {
                    events.add("up:" + delta + ":" + ownerToken);
                    tracker.adjustUploadingCount(ownerToken, delta);
                    if (delta > 0) plusCalls.incrementAndGet();
                    if (delta < 0) minusCalls.incrementAndGet();
                }
                @Override public void attachItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                    events.add("attach:" + ownerToken + ":" + items.size());
                    attachCalls.incrementAndGet();
                    attachedOwner.set(ownerToken);
                    attached.addAll(items);
                }
            };
            MainBridgeShareHelper.ShareUploader uploader = uri -> {
                int n = idx.incrementAndGet();
                if (n == 1) {
                    sawSyncPlusBeforeUpload.set(plusCalls.get() == 1 && tracker.uploadingCountForCurrent() == 1);
                    try { releaseFirst.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* test */ }
                }
                events.add("upload:" + n);
                if (n == 2) return new NativeActionClient.UploadResult(false, null, "denied");
                return new NativeActionClient.UploadResult(true,
                    new ComposerModels.AttachmentItem("uploads/f" + n + ".png", "f" + n + ".png", "image", 100L * n, false), "");
            };

            MainBridgeShareHelper helper = new MainBridgeShareHelper(Runnable::run, () -> true, sink, uploader);
            Thread worker = helper.acceptSharedUris(java.util.Arrays.asList(null, null, null), "3-uri note");
            // adjustUploading(+1) MUST already have happened synchronously before acceptSharedUris returns
            check(plusCalls.get() == 1 && tracker.uploadingCountForCurrent() == 1,
                "R-41 partial: adjustUploading(+1) runs synchronously before worker proceeds");
            releaseFirst.countDown();
            worker.join(5000);
            check(!worker.isAlive(), "R-41 partial: worker exited cleanly");
            check(sawSyncPlusBeforeUpload.get(), "R-41 partial: worker observed +1 already set on entry");
            check(plusCalls.get() == 1 && minusCalls.get() == 1 && tracker.uploadingCountForCurrent() == 0,
                "R-41 partial: adjustUploading(-1) ran exactly once in finally returning count to 0");
            check(attachCalls.get() == 1 && attached.size() == 2
                    && "uploads/f1.png".equals(attached.get(0).path())
                    && "uploads/f3.png".equals(attached.get(1).path()),
                "R-41 partial: only 2 successful items attached to captured ownerToken");
            check("S1".equals(tracker.resolve(attachedOwner.get()).storageSessionId()),
                "R-41 partial: items attached to captured S1 ownerToken");
            check(events.indexOf("up:1:" + attachedOwner.get()) < events.indexOf("upload:1"),
                "R-41 partial: +1 ordered before upload:1");
        }

        // 2) All-fail (0 of 3 succeed)
        {
            ComposerUploadTracker tracker = new ComposerUploadTracker();
            tracker.switchSession("S1");
            AtomicInteger plusCalls = new AtomicInteger(0);
            AtomicInteger minusCalls = new AtomicInteger(0);
            AtomicInteger attachCalls = new AtomicInteger(0);
            MainBridgeShareHelper.ShareSink sink = new MainBridgeShareHelper.ShareSink() {
                @Override public String captureOwner() { return tracker.captureOwnerToken(); }
                @Override public void insertDraft(String ownerToken, String text) {}
                @Override public void adjustUploading(String ownerToken, int delta) {
                    tracker.adjustUploadingCount(ownerToken, delta);
                    if (delta > 0) plusCalls.incrementAndGet();
                    if (delta < 0) minusCalls.incrementAndGet();
                }
                @Override public void attachItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                    attachCalls.incrementAndGet();
                }
            };
            MainBridgeShareHelper helper = new MainBridgeShareHelper(Runnable::run, () -> true, sink,
                uri -> new NativeActionClient.UploadResult(false, null, "fail"));
            Thread worker = helper.acceptSharedUris(java.util.Arrays.asList(null, null, null), "all fail");
            check(plusCalls.get() == 1, "R-41 all-fail: +1 happened synchronously");
            worker.join(5000);
            check(minusCalls.get() == 1 && tracker.uploadingCountForCurrent() == 0 && attachCalls.get() == 0,
                "R-41 all-fail: -1 ran once returning count to 0 and attachItems called 0 times");
        }

        // 3) RuntimeException in shareUploader.upload (item 1 succeeds, item 2 throws RuntimeException)
        {
            ComposerUploadTracker tracker = new ComposerUploadTracker();
            tracker.switchSession("S1");
            AtomicInteger plusCalls = new AtomicInteger(0);
            AtomicInteger minusCalls = new AtomicInteger(0);
            AtomicInteger attachCalls = new AtomicInteger(0);
            List<NativeHostBridge.UploadedGatewayFile> attached = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger idx = new AtomicInteger(0);
            CountDownLatch gate = new CountDownLatch(1);
            AtomicReference<Throwable> uncaught = new AtomicReference<>();

            MainBridgeShareHelper.ShareSink sink = new MainBridgeShareHelper.ShareSink() {
                @Override public String captureOwner() { return tracker.captureOwnerToken(); }
                @Override public void insertDraft(String ownerToken, String text) {}
                @Override public void adjustUploading(String ownerToken, int delta) {
                    tracker.adjustUploadingCount(ownerToken, delta);
                    if (delta > 0) plusCalls.incrementAndGet();
                    if (delta < 0) minusCalls.incrementAndGet();
                }
                @Override public void attachItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                    attachCalls.incrementAndGet();
                    attached.addAll(items);
                }
            };
            MainBridgeShareHelper.ShareUploader throwingUploader = uri -> {
                int n = idx.incrementAndGet();
                if (n == 1) {
                    try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* test */ }
                    return new NativeActionClient.UploadResult(true,
                        new ComposerModels.AttachmentItem("uploads/ok1.txt", "ok1.txt", "file", 10L, false), "");
                }
                throw new IllegalStateException("simulated stream crash");
            };
            MainBridgeShareHelper helper = new MainBridgeShareHelper(Runnable::run, () -> true, sink, throwingUploader);
            Thread worker = helper.acceptSharedUris(java.util.Arrays.asList(null, null, null), "boom");
            worker.setUncaughtExceptionHandler((t, ex) -> uncaught.set(ex));
            check(plusCalls.get() == 1 && tracker.uploadingCountForCurrent() == 1,
                "R-41 throw: +1 happened synchronously");
            gate.countDown();
            worker.join(5000);
            check(!worker.isAlive() && uncaught.get() instanceof IllegalStateException,
                "R-41 throw: worker terminated after RuntimeException");
            check(minusCalls.get() == 1 && tracker.uploadingCountForCurrent() == 0,
                "R-41 throw: finally ran adjustUploading(-1) exactly once returning count to 0");
            check(attachCalls.get() == 1 && attached.size() == 1 && "uploads/ok1.txt".equals(attached.get(0).path()),
                "R-41 throw: only item uploaded before exception attached");
        }

        // 4) RuntimeException on item 1 -> 0 attachItems, -1 still runs once returning count to 0
        {
            ComposerUploadTracker tracker = new ComposerUploadTracker();
            AtomicInteger minusCalls = new AtomicInteger(0);
            AtomicInteger attachCalls = new AtomicInteger(0);
            CountDownLatch gate = new CountDownLatch(1);
            MainBridgeShareHelper.ShareSink sink = new MainBridgeShareHelper.ShareSink() {
                @Override public String captureOwner() { return tracker.captureOwnerToken(); }
                @Override public void insertDraft(String ownerToken, String text) {}
                @Override public void adjustUploading(String ownerToken, int delta) {
                    tracker.adjustUploadingCount(ownerToken, delta);
                    if (delta < 0) minusCalls.incrementAndGet();
                }
                @Override public void attachItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                    attachCalls.incrementAndGet();
                }
            };
            MainBridgeShareHelper helper = new MainBridgeShareHelper(Runnable::run, () -> true, sink, uri -> {
                try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* test */ }
                throw new RuntimeException("first item boom");
            });
            Thread worker = helper.acceptSharedUris(java.util.Arrays.asList(null, null, null), null);
            worker.setUncaughtExceptionHandler((t, ex) -> {});
            gate.countDown();
            worker.join(5000);
            check(minusCalls.get() == 1 && tracker.uploadingCountForCurrent() == 0 && attachCalls.get() == 0,
                "R-41 first-throw: -1 ran once returning count to 0 and 0 attachItems");
        }
    }

    private static void runShareBatchHostDestroyedMidUploadCases() throws Exception {
        // Case 1: hostAlive flips false mid-upload -> attachItems NOT called, no crash
        {
            AtomicBoolean alive = new AtomicBoolean(true);
            AtomicInteger attachCalls = new AtomicInteger(0);
            AtomicInteger postDestroySinkCalls = new AtomicInteger(0);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch proceed = new CountDownLatch(1);

            MainBridgeShareHelper.ShareSink sink = new MainBridgeShareHelper.ShareSink() {
                @Override public String captureOwner() { return "tok-host-dead"; }
                @Override public void insertDraft(String ownerToken, String text) {}
                @Override public void adjustUploading(String ownerToken, int delta) {
                    if (delta < 0 && !alive.get()) postDestroySinkCalls.incrementAndGet();
                }
                @Override public void attachItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                    attachCalls.incrementAndGet();
                }
            };
            MainBridgeShareHelper helper = new MainBridgeShareHelper(Runnable::run, alive::get, sink, uri -> {
                entered.countDown();
                try { proceed.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* test */ }
                return new NativeActionClient.UploadResult(true,
                    new ComposerModels.AttachmentItem("uploads/x.png", "x.png", "image", 12L, false), "");
            });
            Thread worker = helper.acceptSharedUris(java.util.Arrays.asList(null, null, null), "text");
            check(entered.await(5, TimeUnit.SECONDS), "R-41 hostAlive=false: upload entered");
            alive.set(false);
            proceed.countDown();
            worker.join(5000);
            check(!worker.isAlive() && attachCalls.get() == 0 && postDestroySinkCalls.get() == 0,
                "R-41 hostAlive=false mid-upload: attachItems never called and no crash on dead host");
        }

        // Case 2: helper.destroy() mid-upload -> remaining URIs aborted, attachItems NOT called, no crash
        {
            AtomicInteger uploadCalls = new AtomicInteger(0);
            AtomicInteger attachCalls = new AtomicInteger(0);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch proceed = new CountDownLatch(1);
            MainBridgeShareHelper.ShareSink sink = new MainBridgeShareHelper.ShareSink() {
                @Override public String captureOwner() { return "tok-destroy"; }
                @Override public void insertDraft(String ownerToken, String text) {}
                @Override public void adjustUploading(String ownerToken, int delta) {}
                @Override public void attachItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                    attachCalls.incrementAndGet();
                }
            };
            MainBridgeShareHelper helper = new MainBridgeShareHelper(Runnable::run, () -> true, sink, uri -> {
                int n = uploadCalls.incrementAndGet();
                if (n == 1) {
                    entered.countDown();
                    try { proceed.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* test */ }
                }
                return new NativeActionClient.UploadResult(true,
                    new ComposerModels.AttachmentItem("uploads/d" + n + ".png", "d" + n + ".png", "image", 12L, false), "");
            });
            Thread worker = helper.acceptSharedUris(java.util.Arrays.asList(null, null, null), "text");
            check(entered.await(5, TimeUnit.SECONDS), "R-41 destroy: first upload entered");
            helper.destroy();
            proceed.countDown();
            worker.join(5000);
            check(!worker.isAlive() && uploadCalls.get() == 1 && attachCalls.get() == 0,
                "R-41 helper.destroy() mid-upload: halts remaining URIs, never calls attachItems, exits cleanly");
        }
    }

    private static void runShareBlankReenterAndFailureCase() throws Exception {
        ComposerUploadTracker tracker = new ComposerUploadTracker();
        DraftStore drafts = DraftStore.forPreferences(new MemorySharedPreferences());
        CountDownLatch uploadEntered = new CountDownLatch(1);
        CountDownLatch releaseUpload = new CountDownLatch(1);
        CountDownLatch uiDone = new CountDownLatch(1);

        MainBridgeShareHelper.ShareSink sink = new MainBridgeShareHelper.ShareSink() {
            @Override public String captureOwner() { return tracker.captureOwnerToken(); }
            @Override public void insertDraft(String ownerToken, String text) {
                ComposerUploadTracker.OwnerResolution r = tracker.resolve(ownerToken);
                drafts.putAway(r.storageSessionId(), text, List.of());
            }
            @Override public void adjustUploading(String ownerToken, int delta) {
                tracker.adjustUploadingCount(ownerToken, delta);
                if (delta < 0) uiDone.countDown();
            }
            @Override public void attachItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                throw new AssertionError("failed upload should not attach items");
            }
        };
        MainBridgeShareHelper.ShareUploader failingUploader = uri -> {
            uploadEntered.countDown();
            try { releaseUpload.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* test */ }
            return new NativeActionClient.UploadResult(false, null, "network fail");
        };
        MainBridgeShareHelper helper = new MainBridgeShareHelper(
            Runnable::run, () -> true, sink, failingUploader);
        String ownerBlank1 = tracker.captureOwnerToken();
        helper.acceptSharedUris(java.util.Arrays.asList((Uri) null), "shared text");
        check(uploadEntered.await(5, TimeUnit.SECONDS), "#6: failing share worker started");

        tracker.switchSession("S2");
        tracker.switchSession("");
        check(tracker.uploadingCountForCurrent() == 0, "#6: blank #2 must not be blocked by blank #1 share upload");
        check(!tracker.resolve(ownerBlank1).matchesCurrent(), "#6: blank #1 share token must not match blank #2");

        releaseUpload.countDown();
        check(uiDone.await(5, TimeUnit.SECONDS), "#6: failing share upload decrements uploading count");
        check(tracker.uploadingCountForCurrent() == 0, "#6: uploadingCount remains 0 after failed upload");
        check(drafts.get("") != null && "shared text".equals(drafts.get("").text()),
            "#6: blank #1 text preserved in draft store");
    }

    private static void runShareSwitchCase(boolean startBlank, boolean adoptBeforeSwitch) throws Exception {
        ComposerUploadTracker tracker = new ComposerUploadTracker();
        DraftStore drafts = DraftStore.forPreferences(new MemorySharedPreferences());
        if (!startBlank) tracker.switchSession("S1");

        CountDownLatch uploadEntered = new CountDownLatch(1);
        CountDownLatch releaseUpload = new CountDownLatch(1);
        CountDownLatch uiDelivered = new CountDownLatch(1);

        MainBridgeShareHelper.ShareSink sink = new MainBridgeShareHelper.ShareSink() {
            @Override public String captureOwner() { return tracker.captureOwnerToken(); }
            @Override public void insertDraft(String ownerToken, String text) {
                ComposerUploadTracker.OwnerResolution r = tracker.resolve(ownerToken);
                drafts.putAway(r.storageSessionId(), text, List.of());
            }
            @Override public void adjustUploading(String ownerToken, int delta) {
                tracker.adjustUploadingCount(ownerToken, delta);
            }
            @Override public void attachItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                ComposerUploadTracker.OwnerResolution r = tracker.resolve(ownerToken);
                List<ComposerModels.AttachmentItem> atts = new ArrayList<>();
                for (NativeHostBridge.UploadedGatewayFile it : items) {
                    atts.add(new ComposerModels.AttachmentItem(it.path(), it.name(), it.kind(), it.size(), false));
                }
                drafts.putAway(r.storageSessionId(), "", atts);
                uiDelivered.countDown();
            }
        };
        MainBridgeShareHelper.ShareUploader uploader = uri -> {
            uploadEntered.countDown();
            try { releaseUpload.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* test */ }
            return new NativeActionClient.UploadResult(true,
                new ComposerModels.AttachmentItem("uploads/shared.pdf", "shared.pdf", "file", 512L, false), "");
        };

        MainBridgeShareHelper helper = new MainBridgeShareHelper(
            Runnable::run, () -> true, sink, uploader);

        helper.acceptSharedUris(java.util.Arrays.asList((Uri) null), null);
        check(uploadEntered.await(5, TimeUnit.SECONDS), "#6: share worker started");

        if (startBlank && adoptBeforeSwitch) {
            tracker.adoptNewSessionId("S1");
            drafts.adoptNewSession("S1");
        }
        // Switch away to S2 while upload is paused in flight
        tracker.switchSession("S2");
        releaseUpload.countDown();
        check(uiDelivered.await(5, TimeUnit.SECONDS), "#6: share upload delivered on UI");

        check(drafts.get("S2") == null || drafts.get("S2").attachments().isEmpty(),
            "#6: target session S2 MUST remain unchanged (got " + drafts.get("S2") + ")");
        String expectedSid = (!startBlank || adoptBeforeSwitch) ? "S1" : "";
        check(drafts.get(expectedSid) != null && drafts.get(expectedSid).attachments().size() == 1
                && "uploads/shared.pdf".equals(drafts.get(expectedSid).attachments().get(0).path()),
            "#6: original owner '" + expectedSid + "' MUST receive shared attachment (got " + drafts.get(expectedSid) + ")");
        if (startBlank && adoptBeforeSwitch) {
            check(drafts.get("") == null || drafts.get("").attachments().isEmpty(),
                "#6+#13: blank slot must not retain attachment after adopt");
        }
        check(tracker.uploadingCountForCurrent() == 0, "#6: S2 uploadingCount remains 0");
    }

    private static void runBridgeReceiverProtocolContractCases() throws Exception {
        NativeHostBridge.BridgeShellReceiver prev = NativeHostBridge.bridgeShellReceiver();
        try {
            // 1) No receiver registered (cold start before shell mount): default sink safely no-ops
            NativeHostBridge.registerBridgeShellReceiver(null);
            MainBridgeShareHelper.ShareSink sink = MainBridgeShareHelper.createDefaultSink();
            check("".equals(sink.captureOwner()), "R-90 null receiver: captureOwner returns empty");
            sink.insertDraft("tok-0", "cold text");
            sink.adjustUploading("tok-0", 1);
            sink.attachItems("tok-0", List.of(new NativeHostBridge.UploadedGatewayFile("uploads/a.txt", "a.txt", "file", 10L)));

            // 2) Legacy minimal 3-method receiver falls back to defaults without downcast
            AtomicReference<String> legacyDraft = new AtomicReference<>("");
            List<String> legacyPaths = new ArrayList<>();
            NativeHostBridge.BridgeShellReceiver legacy = new NativeHostBridge.BridgeShellReceiver() {
                @Override public void openSessionFromNotification(String sessionId) {}
                @Override public void insertDraftText(String text) { legacyDraft.set(text); }
                @Override public void attachSharedPaths(List<String> paths) { legacyPaths.addAll(paths); }
            };
            NativeHostBridge.registerBridgeShellReceiver(legacy);
            check("".equals(sink.captureOwner()), "R-90 legacy receiver: captureOwner defaults to empty");
            sink.insertDraft("ignored-owner", "legacy draft");
            sink.adjustUploading("ignored-owner", 1);
            sink.attachItems("ignored-owner", java.util.Arrays.asList(
                new NativeHostBridge.UploadedGatewayFile("uploads/l1.txt", "l1.txt", "file", 5L),
                new NativeHostBridge.UploadedGatewayFile("", "empty.txt", "file", 0L),
                null));
            check("legacy draft".equals(legacyDraft.get()), "R-90 legacy receiver: insertShareDraft falls back to insertDraftText");
            check(legacyPaths.size() == 1 && "uploads/l1.txt".equals(legacyPaths.get(0)),
                "R-90 legacy receiver: attachSharedItems(owner, items) falls back to attachSharedPaths");

            // 3) Custom owner-aware BridgeShellReceiver (NOT NativeBridgeEventsHelper): proves zero downcast
            ComposerUploadTracker tracker = new ComposerUploadTracker();
            tracker.switchSession("S1");
            DraftStore drafts = DraftStore.forPreferences(new MemorySharedPreferences());
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch attachedLatch = new CountDownLatch(1);
            AtomicInteger plus = new AtomicInteger(0);
            AtomicInteger minus = new AtomicInteger(0);

            NativeHostBridge.BridgeShellReceiver custom = new NativeHostBridge.BridgeShellReceiver() {
                @Override public void openSessionFromNotification(String sessionId) {}
                @Override public void insertDraftText(String text) { throw new AssertionError("should call owner-aware insertShareDraft"); }
                @Override public void attachSharedPaths(List<String> paths) { throw new AssertionError("should call owner-aware attachSharedItems"); }
                @Override public String captureShareOwner() { return tracker.captureOwnerToken(); }
                @Override public void insertShareDraft(String ownerToken, String text) {
                    drafts.putAway(tracker.resolve(ownerToken).storageSessionId(), text, List.of());
                }
                @Override public void adjustShareUploadingCount(String ownerToken, int delta) {
                    tracker.adjustUploadingCount(ownerToken, delta);
                    if (delta > 0) plus.incrementAndGet();
                    if (delta < 0) minus.incrementAndGet();
                }
                @Override public void attachSharedItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                    List<ComposerModels.AttachmentItem> atts = new ArrayList<>();
                    for (NativeHostBridge.UploadedGatewayFile it : items) {
                        atts.add(new ComposerModels.AttachmentItem(it.path(), it.name(), it.kind(), it.size(), false));
                    }
                    drafts.putAway(tracker.resolve(ownerToken).storageSessionId(), "", atts);
                    attachedLatch.countDown();
                }
            };
            NativeHostBridge.registerBridgeShellReceiver(custom);
            MainBridgeShareHelper helper = new MainBridgeShareHelper(
                Runnable::run, () -> true, MainBridgeShareHelper.createDefaultSink(), uri -> {
                    entered.countDown();
                    try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* test */ }
                    return new NativeActionClient.UploadResult(true,
                        new ComposerModels.AttachmentItem("uploads/proto.pdf", "proto.pdf", "file", 128L, false), "");
                });
            Thread w = helper.acceptSharedUris(java.util.Arrays.asList((Uri) null), "proto note");
            check(entered.await(5, TimeUnit.SECONDS), "R-90 custom receiver: upload started");
            check(plus.get() == 1 && tracker.uploadingCountForCurrent() == 1,
                "R-90 custom receiver: adjustShareUploadingCount(+1) dispatched via interface");
            tracker.switchSession("S2");
            release.countDown();
            check(attachedLatch.await(5, TimeUnit.SECONDS), "R-90 custom receiver: attachSharedItems delivered via interface");
            w.join(5000);
            check(minus.get() == 1 && tracker.uploadingCountForCurrent() == 0,
                "R-90 custom receiver: uploading count returned to 0");
            check(drafts.get("S1") != null && "proto note".equals(drafts.get("S1").text())
                    && drafts.get("S1").attachments().size() == 1
                    && "uploads/proto.pdf".equals(drafts.get("S1").attachments().get(0).path()),
                "R-90 custom receiver: draft text & attachment routed to original S1 owner");
            check(drafts.get("S2") == null || drafts.get("S2").attachments().isEmpty(),
                "R-90 custom receiver: switched target S2 stays clean");

            // 4) Unregister mid-upload (simulating destroyed shell): late completion is rejected, wrong unregister ignored
            NativeHostBridge.unregisterBridgeShellReceiver(legacy);
            check(NativeHostBridge.bridgeShellReceiver() == custom,
                "R-90 unregister ignores non-matching receiver");
            AtomicInteger lateCalls = new AtomicInteger(0);
            CountDownLatch entered2 = new CountDownLatch(1);
            CountDownLatch release2 = new CountDownLatch(1);
            NativeHostBridge.BridgeShellReceiver dying = new NativeHostBridge.BridgeShellReceiver() {
                @Override public void openSessionFromNotification(String sessionId) {}
                @Override public void insertDraftText(String text) {}
                @Override public void attachSharedPaths(List<String> paths) {}
                @Override public String captureShareOwner() { return "tok-dying"; }
                @Override public void adjustShareUploadingCount(String ownerToken, int delta) {
                    if (delta < 0) lateCalls.incrementAndGet();
                }
                @Override public void attachSharedItems(String ownerToken, List<NativeHostBridge.UploadedGatewayFile> items) {
                    lateCalls.incrementAndGet();
                }
            };
            NativeHostBridge.registerBridgeShellReceiver(dying);
            MainBridgeShareHelper helper2 = new MainBridgeShareHelper(
                Runnable::run, () -> true, MainBridgeShareHelper.createDefaultSink(), uri -> {
                    entered2.countDown();
                    try { release2.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* test */ }
                    return new NativeActionClient.UploadResult(true,
                        new ComposerModels.AttachmentItem("uploads/late.txt", "late.txt", "file", 8L, false), "");
                });
            Thread w2 = helper2.acceptSharedUris(java.util.Arrays.asList((Uri) null), null);
            check(entered2.await(5, TimeUnit.SECONDS), "R-90 unregister mid-upload: worker started");
            NativeHostBridge.unregisterBridgeShellReceiver(dying);
            release2.countDown();
            w2.join(5000);
            check(lateCalls.get() == 0, "R-90 unregister mid-upload: late completion rejected after shell unregister");

            // 5) NativeBridgeEventsHelper implements BridgeShellReceiver and overrides all 4 owner-aware methods
            Class<?> eventsCls = Class.forName("ha.chi.neo.ui.shell.NativeBridgeEventsHelper");
            check(NativeHostBridge.BridgeShellReceiver.class.isAssignableFrom(eventsCls),
                "R-90 NativeBridgeEventsHelper implements BridgeShellReceiver");
            check(eventsCls.getDeclaredMethod("captureShareOwner").getReturnType() == String.class,
                "R-90 NativeBridgeEventsHelper declares captureShareOwner()");
            check(eventsCls.getDeclaredMethod("insertShareDraft", String.class, String.class) != null,
                "R-90 NativeBridgeEventsHelper declares insertShareDraft(String, String)");
            check(eventsCls.getDeclaredMethod("adjustShareUploadingCount", String.class, int.class) != null,
                "R-90 NativeBridgeEventsHelper declares adjustShareUploadingCount(String, int)");
            check(eventsCls.getDeclaredMethod("attachSharedItems", String.class, List.class) != null,
                "R-90 NativeBridgeEventsHelper declares attachSharedItems(String, List)");
        } finally {
            NativeHostBridge.registerBridgeShellReceiver(prev);
        }
    }

    private static void testComposerImeSettleAndPopupContracts() throws Exception {
        Class<?> helperCls = Class.forName("ha.chi.neo.ui.composer.ComposerAttachMenuHelper");
        Method liftedM = helperCls.getDeclaredMethod("isComposerImeLifted", View.class, View.class);
        Method settleM = helperCls.getDeclaredMethod("dismissImeAndRunWhenSettled",
            Context.class, View.class, Runnable.class);
        Method cancelM = helperCls.getDeclaredMethod("cancelPendingPopupShow");
        var seqField = helperCls.getDeclaredField("pendingShowSeq");
        liftedM.setAccessible(true);
        settleM.setAccessible(true);
        cancelM.setAccessible(true);
        seqField.setAccessible(true);

        check(!(boolean) liftedM.invoke(null, null, null),
            "isComposerImeLifted(null, null) safely returns false");
        int seq0 = (int) seqField.get(null);
        AtomicInteger ran = new AtomicInteger(0);
        settleM.invoke(null, null, null, (Runnable) ran::incrementAndGet);
        int seq1 = (int) seqField.get(null);
        check(ran.get() == 1 && seq1 == seq0 + 1,
            "dismissImeAndRunWhenSettled runs immediately on null anchor fast-path and bumps seq");
        cancelM.invoke(null);
        check((int) seqField.get(null) == seq1 + 1,
            "cancelPendingPopupShow bumps monotonic pendingShowSeq");

        check(ha.chi.neo.ui.composer.ComposerView.class.getMethod("clearIdleFocus") != null,
            "ComposerView exposes public clearIdleFocus()");
    }

    private static void testR108UnifiedSendSnapshotAndOwnerContracts() throws Exception {
        // 1) Structural contracts: zero mirrored upload counter in ComposerAttachmentBar;
        //    ComposerLayoutHelper never re-reads ComposerPillBar / ComposerAttachmentBar during send.
        Class<?> attachBarCls = Class.forName("ha.chi.neo.ui.composer.ComposerAttachmentBar");
        for (Field f : attachBarCls.getDeclaredFields()) {
            check(!"uploadingCount".equals(f.getName()),
                "R-108: ComposerAttachmentBar must not mirror uploadingCount field");
        }
        for (Method m : attachBarCls.getDeclaredMethods()) {
            check(!"uploadingCount".equals(m.getName()) && !"setUploadingCount".equals(m.getName()),
                "R-108: ComposerAttachmentBar must not expose uploadingCount mirror method: " + m.getName());
        }
        for (Method m : ComposerLayoutHelper.class.getDeclaredMethods()) {
            check(!"prepareSendIdem".equals(m.getName()),
                "R-108: legacy ComposerLayoutHelper.prepareSendIdem must be removed");
            if ("prepareSend".equals(m.getName()) || "commitSend".equals(m.getName())) {
                for (Class<?> pt : m.getParameterTypes()) {
                    String pn = pt.getSimpleName();
                    check(!"ComposerPillBar".equals(pn) && !"ComposerAttachmentBar".equals(pn),
                        "R-108: " + m.getName() + " must consume immutable SendSnapshot without re-reading UI views: " + pn);
                }
            }
        }

        // 2) Single immutable snapshot & keep-then-clear ordering (留底后清空)
        ComposerModels.AttachmentItem att1 = new ComposerModels.AttachmentItem("uploads/doc1.pdf", "doc1.pdf", "file", 1024L, false);
        ComposerModels.AttachmentItem att2 = new ComposerModels.AttachmentItem("uploads/img2.png", "img2.png", "image", 2048L, false);
        DraftStore drafts = DraftStore.forPreferences(new MemorySharedPreferences());
        ComposerUploadTracker tracker = new ComposerUploadTracker();
        tracker.switchSession("S_KEEP");

        List<ComposerModels.AttachmentItem> mutableAtts = new ArrayList<>();
        mutableAtts.add(att1);
        ComposerUploadTracker.SendSnapshot snap = tracker.captureSendSnapshot("  hello world  ", mutableAtts, "inject");
        mutableAtts.add(att2); // mutating caller list after capture must NOT affect snapshot
        check("hello world".equals(snap.typed()) && snap.attachments().size() == 1
                && att1.equals(snap.attachments().get(0)) && "inject".equals(snap.mode()),
            "R-108: SendSnapshot captures trimmed text and immutable attachment copy once");

        List<String> order = new ArrayList<>();
        AtomicReference<ComposerLayoutHelper.SendPreparation> dispatched = new AtomicReference<>();
        AtomicReference<ComposerModels.LostSlot> lostAtClearTime = new AtomicReference<>();
        ComposerLayoutHelper.SendPreparation prep = ComposerLayoutHelper.commitSend(
            drafts, tracker, snap,
            () -> {
                order.add("clearUi");
                lostAtClearTime.set(drafts.getAliveLost("S_KEEP"));
            },
            p -> {
                order.add("dispatch");
                dispatched.set(p);
            },
            n -> order.add("blocked:" + n));
        check(prep.status() == ComposerLayoutHelper.SendStatus.READY && !prep.idem().isEmpty(),
            "R-108: normal commitSend returns READY with non-empty idem");
        check(List.of("clearUi", "dispatch").equals(order),
            "R-108: commitSend clears UI only after keepSent and before dispatch: " + order);
        check(lostAtClearTime.get() != null
                && prep.idem().equals(lostAtClearTime.get().idem())
                && "hello world".equals(lostAtClearTime.get().text())
                && lostAtClearTime.get().attachments().equals(List.of(att1)),
            "R-108: lost slot is already persisted with exact snapshot BEFORE onClearUi runs");
        check(dispatched.get() == prep && dispatched.get().snapshot() == snap,
            "R-108: dispatch receives the exact same SendSnapshot instance kept in DraftStore");

        // 2b) Storage failure during keepSent must NOT clear UI or dispatch
        SharedPreferences failingSp = new MemorySharedPreferences() {
            @Override public Editor edit() {
                Editor base = super.edit();
                return new Editor() {
                    @Override public Editor putString(String k, String v) { base.putString(k, v); return this; }
                    @Override public Editor putStringSet(String k, Set<String> v) { return this; }
                    @Override public Editor putInt(String k, int v) { return this; }
                    @Override public Editor putLong(String k, long v) { return this; }
                    @Override public Editor putFloat(String k, float v) { return this; }
                    @Override public Editor putBoolean(String k, boolean v) { return this; }
                    @Override public Editor remove(String k) { base.remove(k); return this; }
                    @Override public Editor clear() { base.clear(); return this; }
                    @Override public boolean commit() { throw new IllegalStateException("disk full"); }
                    @Override public void apply() { throw new IllegalStateException("disk full"); }
                };
            }
        };
        DraftStore failingDrafts = DraftStore.forPreferences(failingSp);
        AtomicInteger failClearCount = new AtomicInteger(0);
        AtomicInteger failDispatchCount = new AtomicInteger(0);
        boolean threwOnKeep = false;
        try {
            ComposerLayoutHelper.commitSend(
                failingDrafts, tracker, snap,
                failClearCount::incrementAndGet,
                p -> failDispatchCount.incrementAndGet(),
                n -> {});
        } catch (IllegalStateException expected) {
            threwOnKeep = true;
        }
        check(threwOnKeep && failClearCount.get() == 0 && failDispatchCount.get() == 0,
            "R-108: keepSent persistence failure aborts before clearing UI or dispatching");

        // 2c) Empty & attachment-only & blocked-by-uploads guards
        ComposerUploadTracker.SendSnapshot emptySnap = tracker.captureSendSnapshot("   \n\t ", List.of(), "auto");
        AtomicInteger emptyUi = new AtomicInteger(0);
        ComposerLayoutHelper.SendPreparation emptyPrep = ComposerLayoutHelper.commitSend(
            drafts, tracker, emptySnap, emptyUi::incrementAndGet, p -> emptyUi.incrementAndGet(), n -> emptyUi.incrementAndGet());
        check(emptyPrep.status() == ComposerLayoutHelper.SendStatus.EMPTY && emptyUi.get() == 0,
            "R-108: empty snapshot returns EMPTY with zero side effects");

        ComposerUploadTracker.SendSnapshot attOnlySnap = tracker.captureSendSnapshot("  ", List.of(att2), "auto");
        check(!attOnlySnap.isEmpty(), "R-108: attachment-only snapshot is non-empty");
        ComposerLayoutHelper.SendPreparation attOnlyPrep = ComposerLayoutHelper.commitSend(
            drafts, tracker, attOnlySnap, () -> {}, p -> {}, n -> {});
        check(attOnlyPrep.status() == ComposerLayoutHelper.SendStatus.READY
                && drafts.getAliveLost("S_KEEP") != null
                && drafts.getAliveLost("S_KEEP").attachments().equals(List.of(att2)),
            "R-108: attachment-only snapshot persists and commits cleanly");

        // 3) 首发 SSE 先到: blank draft sends -> SSE adopts S_EARLY before HTTP settles -> HTTP fails -> in-place restore & idem reuse
        DraftStore earlyDrafts = DraftStore.forPreferences(new MemorySharedPreferences());
        ComposerUploadTracker earlyTracker = new ComposerUploadTracker();
        ComposerUploadTracker.SendSnapshot firstSnap = earlyTracker.captureSendSnapshot("  first message  ", List.of(att1), "auto");
        check("".equals(firstSnap.ownerSessionId()) && firstSnap.ownerToken().startsWith("ep:"),
            "R-108 early SSE: blank snapshot binds empty sid and epoch owner token");
        ComposerLayoutHelper.SendPreparation firstPrep = ComposerLayoutHelper.commitSend(
            earlyDrafts, earlyTracker, firstSnap, () -> {}, p -> {}, n -> {});
        String firstIdem = firstPrep.idem();
        check(firstPrep.status() == ComposerLayoutHelper.SendStatus.READY && !firstIdem.isEmpty(),
            "R-108 early SSE: first send commits lost under blank draft");
        // SSE arrives first and adopts S_EARLY
        check(earlyTracker.adoptNewSessionId("S_EARLY"), "R-108 early SSE: tracker adopts S_EARLY");
        earlyDrafts.adoptNewSession("S_EARLY");
        ComposerUploadTracker.OwnerResolution earlyRes = earlyTracker.resolve(firstSnap.ownerToken());
        check("S_EARLY".equals(earlyRes.storageSessionId()) && earlyRes.matchesCurrent(),
            "R-108 early SSE: original ep token resolves to adopted S_EARLY as current owner");
        check(earlyDrafts.getAliveLost("") == null
                && earlyDrafts.getAliveLost("S_EARLY") != null
                && firstIdem.equals(earlyDrafts.getAliveLost("S_EARLY").idem()),
            "R-108 early SSE: lost idem migrated from blank to S_EARLY");
        // HTTP subsequently fails -> restore in place on S_EARLY
        AtomicReference<String> restoredText = new AtomicReference<>("");
        List<ComposerModels.AttachmentItem> restoredAtts = new ArrayList<>();
        ComposerLayoutHelper.RestoreOutcome earlyRestore = ComposerLayoutHelper.restoreFailedSend(
            earlyDrafts, earlyRes, true,
            (t, list) -> { restoredText.set(t); restoredAtts.addAll(list); },
            (t, list) -> { throw new AssertionError("empty composer must restore in place"); },
            firstSnap.typed(), firstSnap.attachments());
        check(earlyRestore == ComposerLayoutHelper.RestoreOutcome.RESTORED_IN_PLACE
                && "first message".equals(restoredText.get())
                && restoredAtts.equals(List.of(att1)),
            "R-108 early SSE: failed send restores exact snapshot in place on adopted S_EARLY");
        // Retry identical snapshot reuses exact idem; changing attachment mints new idem
        ComposerUploadTracker.SendSnapshot retrySame = earlyTracker.captureSendSnapshot(restoredText.get(), restoredAtts, "auto");
        ComposerLayoutHelper.SendPreparation retrySamePrep = ComposerLayoutHelper.commitSend(
            earlyDrafts, earlyTracker, retrySame, () -> {}, p -> {}, n -> {});
        check(firstIdem.equals(retrySamePrep.idem()),
            "R-108 early SSE: resending identical text+attachments on S_EARLY reuses exact idem");
        ComposerUploadTracker.SendSnapshot retryChanged = earlyTracker.captureSendSnapshot(restoredText.get(), List.of(att2), "auto");
        ComposerLayoutHelper.SendPreparation retryChangedPrep = ComposerLayoutHelper.commitSend(
            earlyDrafts, earlyTracker, retryChanged, () -> {}, p -> {}, n -> {});
        check(!firstIdem.equals(retryChangedPrep.idem()),
            "R-108 early SSE: changing attachments mints fresh idem");
        earlyDrafts.dropLost("S_EARLY", firstIdem);
        check(earlyDrafts.getAliveLost("S_EARLY") != null
                && retryChangedPrep.idem().equals(earlyDrafts.getAliveLost("S_EARLY").idem()),
            "R-108 early SSE: dropLost removes only confirmed idem");

        // 4) 上传晚到 & 空白代次隔离 (blank #1 ep:1 -> S2 -> blank #2 ep:3)
        DraftStore lateDrafts = DraftStore.forPreferences(new MemorySharedPreferences());
        ComposerUploadTracker lateTracker = new ComposerUploadTracker();
        String blank1Tok = lateTracker.captureOwnerToken();
        lateTracker.adjustUploadingCount(blank1Tok, 1);
        lateTracker.adjustUploadingCount(blank1Tok, 1);
        AtomicInteger blockedSeen = new AtomicInteger(-1);
        AtomicInteger blockedClear = new AtomicInteger(0);
        ComposerUploadTracker.SendSnapshot b1Snap = lateTracker.captureSendSnapshot("blocked msg", List.of(), "auto");
        ComposerLayoutHelper.SendPreparation b1Prep = ComposerLayoutHelper.commitSend(
            lateDrafts, lateTracker, b1Snap, blockedClear::incrementAndGet, p -> blockedClear.incrementAndGet(), blockedSeen::set);
        check(b1Prep.status() == ComposerLayoutHelper.SendStatus.BLOCKED_UPLOADING
                && b1Prep.uploadingCount() == 2 && blockedSeen.get() == 2 && blockedClear.get() == 0
                && lateDrafts.getAliveLost("") == null,
            "R-108 late upload: in-flight uploads block send without clearing UI or writing lost");

        // Switch to S2: S2 is NOT blocked by blank #1's uploads
        lateTracker.switchSession("S2");
        ComposerUploadTracker.SendSnapshot s2Snap = lateTracker.captureSendSnapshot("s2 ok", List.of(), "auto");
        ComposerLayoutHelper.SendPreparation s2Prep = ComposerLayoutHelper.commitSend(
            lateDrafts, lateTracker, s2Snap, () -> {}, p -> {}, n -> { throw new AssertionError("S2 must not be blocked"); });
        check(s2Prep.status() == ComposerLayoutHelper.SendStatus.READY,
            "R-108 late upload: switching to S2 clears send block for S2");

        // Switch to blank #2 (ep:3): blank #2 is NOT blocked by blank #1's upload, and late blank #1 arrival must putAway
        lateTracker.switchSession("");
        check(lateTracker.uploadingCountForCurrent() == 0,
            "R-108 late upload: blank #2 epoch is not blocked by blank #1 uploads");
        check(lateTracker.adjustUploadingCount(blank1Tok, -2) == -1,
            "R-108 late upload: completing blank #1 uploads while on blank #2 returns -1 (non-current)");
        ComposerUploadTracker.OwnerResolution staleBlank1 = lateTracker.resolve(blank1Tok);
        check("".equals(staleBlank1.storageSessionId()) && !staleBlank1.matchesCurrent(),
            "R-108 late upload: stale blank #1 token has matchesCurrent=false on blank #2");
        ComposerLayoutHelper.RestoreOutcome staleOutcome = ComposerLayoutHelper.restoreFailedSend(
            lateDrafts, staleBlank1, true,
            (t, list) -> { throw new AssertionError("stale blank #1 must NEVER clobber blank #2 composer"); },
            (t, list) -> { throw new AssertionError("stale blank #1 must NEVER offer recovery on blank #2"); },
            "old blank #1 failed", List.of(att1));
        check(staleOutcome == ComposerLayoutHelper.RestoreOutcome.PUT_AWAY
                && lateDrafts.get("") != null
                && "old blank #1 failed".equals(lateDrafts.get("").text())
                && lateDrafts.get("").attachments().equals(List.of(att1)),
            "R-108 late upload: stale blank #1 failed send puts away cleanly without clobbering blank #2");

        // 5) 切稿 & 失败重发 & ACP 换号恢复
        DraftStore switchDrafts = DraftStore.forPreferences(new MemorySharedPreferences());
        ComposerUploadTracker switchTracker = new ComposerUploadTracker();
        switchTracker.switchSession("S_A");
        ComposerUploadTracker.SendSnapshot snapA = switchTracker.captureSendSnapshot("payload A", List.of(att1, att2), "auto");
        ComposerLayoutHelper.SendPreparation prepA = ComposerLayoutHelper.commitSend(
            switchDrafts, switchTracker, snapA, () -> {}, p -> {}, n -> {});
        String idemA = prepA.idem();

        // 5a) 切稿后失败 -> PUT_AWAY 到 S_A，切回 S_A 后重发复用 idemA
        switchTracker.switchSession("S_B");
        ComposerLayoutHelper.RestoreOutcome awayOut = ComposerLayoutHelper.restoreFailedSend(
            switchDrafts, switchTracker.resolve(snapA.ownerToken()), true,
            (t, list) -> { throw new AssertionError("S_A failure must not restore into S_B"); },
            (t, list) -> { throw new AssertionError("S_A failure must not offer recovery in S_B"); },
            snapA.typed(), snapA.attachments());
        check(awayOut == ComposerLayoutHelper.RestoreOutcome.PUT_AWAY
                && switchDrafts.get("S_A") != null
                && "payload A".equals(switchDrafts.get("S_A").text())
                && switchDrafts.get("S_A").attachments().equals(List.of(att1, att2))
                && switchDrafts.get("S_B") == null,
            "R-108 switch draft: failed send on S_A after switching to S_B puts away to S_A without touching S_B");

        switchTracker.switchSession("S_A");
        ComposerModels.DraftSlot loadedA = switchDrafts.get("S_A");
        ComposerUploadTracker.SendSnapshot resendA = switchTracker.captureSendSnapshot(loadedA.text(), loadedA.attachments(), "auto");
        ComposerLayoutHelper.SendPreparation resendPrepA = ComposerLayoutHelper.commitSend(
            switchDrafts, switchTracker, resendA, () -> {}, p -> {}, n -> {});
        check(idemA.equals(resendPrepA.idem()),
            "R-108 switch draft: returning to S_A and resending putAway draft reuses exact idemA");

        // 5b) 原会话已输入新草稿 -> OFFERED_RECOVERY，不覆盖当前输入
        AtomicReference<String> offeredText = new AtomicReference<>("");
        List<ComposerModels.AttachmentItem> offeredAtts = new ArrayList<>();
        ComposerLayoutHelper.RestoreOutcome busyOut = ComposerLayoutHelper.restoreFailedSend(
            switchDrafts, switchTracker.resolve(resendA.ownerToken()), false,
            (t, list) -> { throw new AssertionError("non-empty composer must not be overwritten in place"); },
            (t, list) -> { offeredText.set(t); offeredAtts.addAll(list); },
            resendA.typed(), resendA.attachments());
        check(busyOut == ComposerLayoutHelper.RestoreOutcome.OFFERED_RECOVERY
                && "payload A".equals(offeredText.get())
                && offeredAtts.equals(List.of(att1, att2)),
            "R-108 failed resend: non-empty current composer triggers OFFERED_RECOVERY with exact snapshot");

        // 5c) ACP 换号 S_A -> S_A_NEW 后失败恢复仍认主且复用 idemA
        check(switchTracker.adoptSwitchedSession("S_A", "S_A_NEW"),
            "R-108 ACP switch: tracker redirects S_A -> S_A_NEW");
        switchDrafts.adoptSwitchedSession("S_A", "S_A_NEW");
        ComposerUploadTracker.OwnerResolution switchedRes = switchTracker.resolve(resendA.ownerToken());
        check("S_A_NEW".equals(switchedRes.storageSessionId()) && switchedRes.matchesCurrent(),
            "R-108 ACP switch: in-flight ownerToken follows S_A -> S_A_NEW");
        AtomicReference<String> swRestored = new AtomicReference<>("");
        List<ComposerModels.AttachmentItem> swRestoredAtts = new ArrayList<>();
        ComposerLayoutHelper.RestoreOutcome swOut = ComposerLayoutHelper.restoreFailedSend(
            switchDrafts, switchedRes, true,
            (t, list) -> { swRestored.set(t); swRestoredAtts.addAll(list); },
            (t, list) -> { throw new AssertionError("empty S_A_NEW should restore in place"); },
            resendA.typed(), resendA.attachments());
        check(swOut == ComposerLayoutHelper.RestoreOutcome.RESTORED_IN_PLACE
                && "payload A".equals(swRestored.get()) && swRestoredAtts.equals(List.of(att1, att2)),
            "R-108 ACP switch: failed send restores in place on S_A_NEW");
        ComposerUploadTracker.SendSnapshot swRetry = switchTracker.captureSendSnapshot(swRestored.get(), swRestoredAtts, "auto");
        ComposerLayoutHelper.SendPreparation swRetryPrep = ComposerLayoutHelper.commitSend(
            switchDrafts, switchTracker, swRetry, () -> {}, p -> {}, n -> {});
        check(idemA.equals(swRetryPrep.idem()),
            "R-108 ACP switch: resending after S_A -> S_A_NEW restore reuses exact idemA");
    }

    private static void testR109SidebarRowBuilderAndSharedActionsContracts() throws Exception {
        // 1. Shared 6 session menu action IDs & order (DrawerLogic <-> DrawerDialogs & SessionsPageView)
        List<String> actionIds = DrawerLogic.SESSION_MENU_ORDER.stream().map(a -> a.id).toList();
        check(List.of("pin", "move_project", "rename", "misc", "export", "trash").equals(actionIds),
            "R-109: DrawerLogic.SESSION_MENU_ORDER exposes exact 6 stable action IDs in order");
        check(DrawerLogic.SessionMenuAction.values().length == 6
                && DrawerLogic.SESSION_MENU_ORDER.size() == 6,
            "R-109: SessionMenuAction enum matches 6-action contract");

        // Verify SessionDrawerView no longer contains secondary regroupSidebarRows pass
        Class<?> sdvCls = Class.forName("ha.chi.neo.ui.drawer.SessionDrawerView");
        boolean hasRegroup = false;
        for (Method m : sdvCls.getDeclaredMethods()) {
            if ("regroupSidebarRows".equals(m.getName())) hasRegroup = true;
        }
        check(!hasRegroup, "R-109: SessionDrawerView eliminated secondary regroupSidebarRows pass");

        // 2. Cross-week & cross-month fixture (fixed local midday timestamp)
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.clear();
        cal.set(2026, java.util.Calendar.MARCH, 15, 12, 0, 0);
        long nowMs = cal.getTimeInMillis();
        long dayMs = 24L * 3600_000L;
        SessionSummary sPin = new SessionSummary("s-pin", "Pinned Old", nowMs - 45L * dayMs, 100L, false, 4, "/work/alpha");
        SessionSummary sToday = new SessionSummary("s-today", "Today Chat", nowMs - 3600_000L, 0L, false, 6, "/work/alpha");
        SessionSummary sYday = new SessionSummary("s-yday", "Yesterday Chat", nowMs - dayMs, 0L, false, 5, "/work/alpha");
        SessionSummary sWeek = new SessionSummary("s-week", "Five Days Ago", nowMs - 5L * dayMs, 0L, false, 7, "/work/beta");
        SessionSummary sMonth = new SessionSummary("s-month", "Twenty Days Ago", nowMs - 20L * dayMs, 0L, false, 9, "/work/beta");
        SessionSummary sPrevMo = new SessionSummary("s-prevmo", "January Chat", nowMs - 55L * dayMs, 0L, false, 3, "/tmp/other");
        SessionSummary sMiscIdle = new SessionSummary("s-misc-idle", "Misc Idle", nowMs - 2L * dayMs, 0L, true, 2, "/tmp/other");
        SessionSummary sMiscLive = new SessionSummary("s-misc-live", "Misc Live", nowMs - 1800_000L, 0L, true, 2, "/work/alpha");
        List<SessionSummary> base = List.of(sPin, sToday, sYday, sWeek, sMonth, sPrevMo, sMiscIdle, sMiscLive);

        LiveStatusModels.ActiveRunInfo liveMiscRun = new LiveStatusModels.ActiveRunInfo(
            "r-misc", "c-m", "s-misc-live", "running misc", "/work/alpha", "", nowMs - 1000L,
            false, false, "default", List.of(), List.of());
        LiveStatusModels.ActiveRunInfo liveFreshRun = new LiveStatusModels.ActiveRunInfo(
            "r-new", "c-n", "s-live-new", "Unpersisted Run", "/work/beta", "", nowMs - 500L,
            false, false, "default", List.of(), List.of());
        LiveStatusModels.LiveSnapshot snap = new LiveStatusModels.LiveSnapshot(
            List.of(liveMiscRun), List.of(), List.of(), Map.of(), 1, "agy", "m", "s-misc-live");

        // DrawerRowBuilder directly emits sidebar groups (pin/today/yday/older/misc), never week/month/m:*
        DrawerRowBuilder.SessionRowsResult sideRes = DrawerRowBuilder.buildSessionRowsSnapshot(
            base, 12, "s-week", "all", "", null, 0, "", snap, k -> false, true, nowMs);
        List<String> sideGroupIds = sideRes.rows().stream()
            .filter(r -> "group".equals(r.kind())).map(DrawerRowBuilder.RowSnapshot::stableId).toList();
        check(List.of("grp:pin", "grp:today", "grp:yday", "grp:older", "grp:misc").equals(sideGroupIds),
            "R-109 cross-week/month: DrawerRowBuilder directly outputs sidebar groups pin/today/yday/older/misc: " + sideGroupIds);
        List<String> sideSessionOrder = sideRes.rows().stream()
            .filter(r -> "session".equals(r.kind())).map(DrawerRowBuilder.RowSnapshot::sessionId).toList();
        check(List.of("s-pin", "s-today", "s-yday", "s-week", "s-month", "s-prevmo", "s-misc-idle", "s-misc-live").equals(sideSessionOrder),
            "R-109 cross-week/month: sidebar row order preserved without secondary regrouping: " + sideSessionOrder);
        check(List.of("s-misc-idle").equals(sideRes.clearableMiscIds()),
            "R-109: clearableMiscIds excludes live misc session and keeps idle misc session");
        List<String> sideFooters = sideRes.rows().stream()
            .filter(r -> "footer".equals(r.kind())).map(DrawerRowBuilder.RowSnapshot::stableId).toList();
        check(List.of("foot:load-more", "foot:sr-hint").equals(sideFooters),
            "R-109: sidebar footers emit load-more then sr-hint when remaining > 0 and showSrHint=true: " + sideFooters);

        // Full page (SessionsPageLogic) retains distinct week/month/m:YYYY-M grouping on the exact same dataset
        List<SessionsPageLogic.ProjectRef> projects = List.of(
            new SessionsPageLogic.ProjectRef("alpha", "Alpha", "/work/alpha", "#2266aa"),
            new SessionsPageLogic.ProjectRef("beta", "Beta", "/work/beta", "#aa6622"));
        SessionsPageLogic.BuildResult fullRes = SessionsPageLogic.buildSessionView(
            base, 12, "", "s-week", "all", "", null, 0, "", false, Set.of(),
            Map.of(), snap, projects, Set.of(), nowMs, null);
        List<String> fullGroupIds = fullRes.rows().stream()
            .filter(r -> r instanceof SessionsPageLogic.GroupHeaderRow)
            .map(SessionsPageLogic.Row::stableId).toList();
        check(fullGroupIds.equals(List.of("grp:pin", "grp:today", "grp:week", "grp:month", "grp:m:2026-1", "grp:misc")),
            "R-109 cross-week/month: SessionsPageLogic preserves distinct full-page week/month/m:YYYY-M grouping: " + fullGroupIds);

        // 3. Folding contracts (partial fold, folded misc still clearable, full fold omits sr-hint, full-page keeps active)
        DrawerRowBuilder.SessionRowsResult foldOlderAndMisc = DrawerRowBuilder.buildSessionRowsSnapshot(
            base, 12, "s-week", "all", "", null, 0, "", snap,
            k -> "older".equals(k) || "misc".equals(k), true, nowMs);
        List<String> foldOlderSids = foldOlderAndMisc.rows().stream()
            .filter(r -> "session".equals(r.kind())).map(DrawerRowBuilder.RowSnapshot::sessionId).toList();
        check(List.of("s-pin", "s-today", "s-yday").equals(foldOlderSids),
            "R-109 fold: folding older+misc hides their rows (including active s-week) while leaving open groups");
        check(List.of("s-misc-idle").equals(foldOlderAndMisc.clearableMiscIds()),
            "R-109 fold: folding misc still reports non-live clearableMiscIds");
        check(foldOlderAndMisc.rows().stream().anyMatch(r -> "foot:sr-hint".equals(r.stableId())),
            "R-109 fold: partial fold keeps sr-hint when at least one group stays open");

        DrawerRowBuilder.SessionRowsResult foldAll = DrawerRowBuilder.buildSessionRowsSnapshot(
            base, 12, "s-week", "all", "", null, 0, "", snap, k -> true, true, nowMs);
        check(foldAll.rows().stream().noneMatch(r -> "session".equals(r.kind()))
                && foldAll.rows().stream().noneMatch(r -> "foot:sr-hint".equals(r.stableId()))
                && foldAll.rows().stream().anyMatch(r -> "foot:load-more".equals(r.stableId())),
            "R-109 fold: folding all groups hides all sessions & sr-hint while keeping load-more");

        SessionsPageLogic.BuildResult fullFoldWeek = SessionsPageLogic.buildSessionView(
            base, 12, "", "s-week", "all", "", null, 0, "", false, Set.of(),
            Map.of("week", Boolean.TRUE), snap, projects, Set.of(), nowMs, null);
        check(fullFoldWeek.visibleIds().contains("s-week") && !fullFoldWeek.visibleIds().contains("s-yday"),
            "R-109 fold: full page keeps active session visible inside folded week group (distinct from sidebar)");

        // 4. Filtering & search contracts (live with unpersisted run, pin, empty filter, search truncation)
        LiveStatusModels.LiveSnapshot snapWithNew = new LiveStatusModels.LiveSnapshot(
            List.of(liveMiscRun, liveFreshRun), List.of(), List.of(), Map.of(), 2, "agy", "m", "s-live-new");
        DrawerRowBuilder.SessionRowsResult liveOnly = DrawerRowBuilder.buildSessionRowsSnapshot(
            base, 12, "s-live-new", "live", "", null, 0, "", snapWithNew, k -> false, true, nowMs);
        List<String> liveOnlySids = liveOnly.rows().stream()
            .filter(r -> "session".equals(r.kind())).map(DrawerRowBuilder.RowSnapshot::sessionId).toList();
        check(List.of("s-live-new", "s-misc-live").equals(liveOnlySids)
                && liveOnly.liveCount() == 2
                && liveOnly.clearableMiscIds().isEmpty()
                && liveOnly.rows().stream().noneMatch(r -> "foot:load-more".equals(r.stableId())),
            "R-109 filter=live: merges unpersisted run, hides load-more, excludes live misc from clearable");

        DrawerRowBuilder.SessionRowsResult pinOnly = DrawerRowBuilder.buildSessionRowsSnapshot(
            base, 12, "s-pin", "pin", "", null, 0, "", snap, k -> false, false, nowMs);
        List<String> pinSids = pinOnly.rows().stream()
            .filter(r -> "session".equals(r.kind())).map(DrawerRowBuilder.RowSnapshot::sessionId).toList();
        check(List.of("s-pin").equals(pinSids)
                && pinOnly.rows().stream().noneMatch(r -> "foot:load-more".equals(r.stableId())),
            "R-109 filter=pin: keeps only pinned sessions and omits load-more");

        DrawerRowBuilder.SessionRowsResult emptyPin = DrawerRowBuilder.buildSessionRowsSnapshot(
            List.of(sToday), 1, "", "pin", "", null, 0, "", snap, k -> false, true, nowMs);
        check(emptyPin.rows().size() == 1 && "foot:sess-empty".equals(emptyPin.rows().get(0).stableId())
                && emptyPin.liveCount() == 1,
            "R-109 filter empty: emits sess-empty footer while preserving liveCount");

        DrawerRowBuilder.SessionRowsResult searchCap = DrawerRowBuilder.buildSessionRowsSnapshot(
            base, 12, "s-today", "all", "Chat",
            List.of(new DrawerModels.SearchHit("s-today", "Today Chat", "hit", 2, true, nowMs, 0L, 6, "/work/alpha")),
            5, "", snap, k -> false, true, nowMs);
        check(searchCap.rows().size() == 2
                && "s-today".equals(searchCap.rows().get(0).sessionId())
                && "foot:search-cap".equals(searchCap.rows().get(1).stableId())
                && searchCap.clearableMiscIds().isEmpty(),
            "R-109 search: truncated hits emit search-cap footer and empty clearableMiscIds");

        // 5. Moving session contracts (move between projects + move in/out of misc)
        SessionSummary movedToBeta = new SessionSummary(
            sToday.id(), sToday.title(), sToday.mtime(), sToday.pinned(), sToday.misc(), sToday.sizeKb(), "/work/beta");
        List<SessionSummary> afterProjMove = List.of(sPin, movedToBeta, sYday, sWeek, sMonth, sPrevMo, sMiscIdle, sMiscLive);
        DrawerRowBuilder.SessionRowsResult sideAfterProjMove = DrawerRowBuilder.buildSessionRowsSnapshot(
            afterProjMove, 8, "s-today", "all", "", null, 0, "", snap, k -> false, false, nowMs);
        check(sideAfterProjMove.rows().stream().anyMatch(r -> "s-today".equals(r.sessionId()) && r.active())
                && sideAfterProjMove.rows().stream().anyMatch(r -> "grp:today".equals(r.stableId())),
            "R-109 move project: sidebar preserves today bucket and active marker for moved session");
        SessionsPageLogic.BuildResult fullBetaFilter = SessionsPageLogic.buildSessionView(
            afterProjMove, 8, "", "s-today", "p:beta", "", null, 0, "", false, Set.of(),
            Map.of(), snap, projects, Set.of(), nowMs, null);
        check(fullBetaFilter.visibleIds().contains("s-today")
                && fullBetaFilter.rows().stream().anyMatch(r -> r instanceof SessionsPageLogic.SessionRow sr
                    && "s-today".equals(sr.summary().id()) && "Beta".equals(sr.projectName())),
            "R-109 move project: full page reflects updated project filter p:beta and project badge");

        SessionSummary movedOutOfMisc = new SessionSummary(
            sMiscIdle.id(), sMiscIdle.title(), nowMs - dayMs, 0L, false, sMiscIdle.sizeKb(), sMiscIdle.cwd());
        DrawerRowBuilder.SessionRowsResult sideAfterMiscMove = DrawerRowBuilder.buildSessionRowsSnapshot(
            List.of(sToday, movedOutOfMisc, sMiscLive), 3, "s-today", "all", "", null, 0, "", snap, k -> false, false, nowMs);
        check(sideAfterMiscMove.clearableMiscIds().isEmpty()
                && sideAfterMiscMove.rows().stream().anyMatch(r -> "grp:yday".equals(r.stableId()))
                && sideAfterMiscMove.rows().stream().anyMatch(r -> "s-misc-idle".equals(r.sessionId())),
            "R-109 move misc: removing misc moves session to yday and empties clearableMiscIds");
    }

    private static class MemorySharedPreferences implements SharedPreferences {
        private final Map<String, Object> data = new HashMap<>();
        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String key, String defValue) {
            Object v = data.get(key); return v instanceof String s ? s : defValue;
        }
        @Override public Set<String> getStringSet(String key, Set<String> defValues) { return defValues; }
        @Override public int getInt(String key, int defValue) { return defValue; }
        @Override public long getLong(String key, long defValue) { return defValue; }
        @Override public float getFloat(String key, float defValue) { return defValue; }
        @Override public boolean getBoolean(String key, boolean defValue) { return defValue; }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public Editor edit() {
            return new Editor() {
                private final Map<String, Object> staged = new HashMap<>(data);
                @Override public Editor putString(String key, String value) { if (value == null) staged.remove(key); else staged.put(key, value); return this; }
                @Override public Editor putStringSet(String key, Set<String> values) { return this; }
                @Override public Editor putInt(String key, int value) { return this; }
                @Override public Editor putLong(String key, long value) { return this; }
                @Override public Editor putFloat(String key, float value) { return this; }
                @Override public Editor putBoolean(String key, boolean value) { return this; }
                @Override public Editor remove(String key) { staged.remove(key); return this; }
                @Override public Editor clear() { staged.clear(); return this; }
                @Override public boolean commit() { data.clear(); data.putAll(staged); return true; }
                @Override public void apply() { commit(); }
            };
        }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
    }
}
