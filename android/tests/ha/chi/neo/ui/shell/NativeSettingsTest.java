package ha.chi.neo.ui.shell;

import ha.chi.neo.ui.drawer.DrawerAccountPopover.Action;
import ha.chi.neo.ui.settings.GeneralDialogsHelper;
import ha.chi.neo.ui.settings.NativeSettingsOverlay;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemePalettes;
import ha.chi.neo.ui.widgets.SegmentTrackView;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Run against the Java runner's output plus android.jar; no Android runtime calls. */
public final class NativeSettingsTest {
    public static void main(String[] args) throws Exception {
        initialCategoryResolution();
        drawerSettingsEntryBehavior();
        accountMenuSyncOnLanguageChangeAndContract();
        diagnosticStageCatalogAndIsolation();
        coldStartWalRecoveryWithoutAutoBench();
        dialogAndSkinHeightInvariants();
        System.out.println("PASS NativeSettingsTest (settings root, entry, layout invariants & R-113 diagnostic isolation)");
    }

    private static void initialCategoryResolution() {
        // Narrow phone: empty/null/unknown opens top-level settings list (null), ignoring lastWideCat
        check(NativeSettingsOverlay.resolveInitialCategory("", false, "general") == null,
            "narrow phone empty cat opens root list (null)");
        check(NativeSettingsOverlay.resolveInitialCategory(null, false, "provider") == null,
            "narrow phone null cat opens root list (null)");
        check(NativeSettingsOverlay.resolveInitialCategory("unknown", false, "storage") == null,
            "narrow phone unknown cat opens root list (null)");

        // Wide tablet: empty/null/unknown opens lastWideCat when valid, else falls back to "general"
        check("storage".equals(NativeSettingsOverlay.resolveInitialCategory("", true, "storage")),
            "wide tablet empty cat restores valid lastWideCat");
        check("general".equals(NativeSettingsOverlay.resolveInitialCategory("", true, null)),
            "wide tablet empty cat with null lastWideCat falls back to general");
        check("general".equals(NativeSettingsOverlay.resolveInitialCategory(null, true, "")),
            "wide tablet null cat with empty lastWideCat falls back to general");
        check("general".equals(NativeSettingsOverlay.resolveInitialCategory("bogus", true, "bogus")),
            "wide tablet unknown cat and unknown lastWideCat falls back to general");

        // Explicit deep links keep exact category on both narrow phone and wide tablet
        for (String cat : List.of("general", "provider", "update", "trouble")) {
            check(cat.equals(NativeSettingsOverlay.resolveInitialCategory(cat, false, "storage")),
                "narrow phone deep link keeps exact category: " + cat);
            check(cat.equals(NativeSettingsOverlay.resolveInitialCategory(cat, true, "storage")),
                "wide tablet deep link keeps exact category: " + cat);
        }
    }

    private static final class RecordingRouter implements NativeSettingsEntry.Router {
        final List<String> calls = new ArrayList<>();

        @Override public void openSettings(String cat, boolean triggerIssue, boolean focusProfile) {
            calls.add("openSettings:" + cat + ":" + triggerIssue + ":" + focusProfile);
        }

        @Override public void openCenterPage(String pageId, String sub) {
            calls.add("openCenter:" + pageId + ":" + sub);
        }

        @Override public void confirmLogout() {
            calls.add("confirmLogout");
        }

        @Override public void closeSettings() {
            calls.add("closeSettings");
        }
    }

    private static void drawerSettingsEntryBehavior() {
        List<String> expectedBaseLabels = List.of(
            "设置", "头像与昵称", "切换接口 / 账户", "用量", "更新",
            "到 GitHub 反馈"
        );
        List<String> expectedBaseCalls = List.of(
            "openSettings::false:false",
            "openSettings:general:false:true",
            "openSettings:provider:false:false",
            "openCenter:usage:",
            "openSettings:update:false:false",
            "openSettings:trouble:true:false"
        );

        // 1. (loginMode=false, loggedIn=null, updateCount=0), without chaos console
        RecordingRouter r1 = new RecordingRouter();
        NativeSettingsEntry e1 = new NativeSettingsEntry(r1, null);
        e1.updateAccountState(false, null, 0);
        List<Action> a1 = e1.actions();
        check(a1.size() == 6, "base state without chaos console has 6 actions (got " + a1.size() + ")");
        check(a1.stream().map(Action::label).toList().equals(expectedBaseLabels),
            "base state labels match exact order");
        check("".equals(a1.get(4).small()), "update badge empty when updateCount=0");
        check(a1.get(5).separated() && !a1.get(5).danger(), "到 GitHub 反馈 starts separated section");
        for (Action act : a1) act.open().run();
        check(r1.calls.equals(expectedBaseCalls), "all 6 base actions invoke exact router calls: " + r1.calls);
        e1.destroy();
        check(r1.calls.get(r1.calls.size() - 1).equals("closeSettings"), "destroy() routes to closeSettings()");

        // 2. (loginMode=true, loggedIn=true, updateCount=3), with chaos console
        RecordingRouter r2 = new RecordingRouter();
        AtomicInteger chaosClicks = new AtomicInteger(0);
        NativeSettingsEntry e2 = new NativeSettingsEntry(r2, chaosClicks::incrementAndGet);
        e2.updateAccountState(true, true, 3);
        List<Action> a2 = e2.actions();
        check(a2.size() == 8, "logged-in with chaos console has 8 actions (got " + a2.size() + ")");
        check("有 3 项可更新".equals(a2.get(4).small()), "update badge shows 有 3 项可更新 (got " + a2.get(4).small() + ")");
        Action logoutAct = a2.get(6);
        Action chaosAct = a2.get(7);
        check("退出登录".equals(logoutAct.label()) && logoutAct.separated() && logoutAct.danger(),
            "logged-in state shows separated danger 退出登录 action");
        check("流畅度压测台".equals(chaosAct.label()) && chaosAct.separated() && !chaosAct.danger()
                && "Dev".equals(chaosAct.small()),
            "chaos console action shows 流畅度压测台 with Dev badge");
        for (Action act : a2) act.open().run();
        List<String> expectedCalls2 = new ArrayList<>(expectedBaseCalls);
        expectedCalls2.add("confirmLogout");
        check(r2.calls.equals(expectedCalls2), "logged-in actions invoke exact base calls + confirmLogout: " + r2.calls);
        check(chaosClicks.get() == 1, "流畅度压测台 callback invoked exactly once");

        // 3. (loginMode=true, loggedIn=false, updateCount=0), without chaos console
        RecordingRouter r3 = new RecordingRouter();
        NativeSettingsEntry e3 = new NativeSettingsEntry(r3, null);
        e3.updateAccountState(true, false, 0);
        List<Action> a3 = e3.actions();
        check(a3.size() == 7, "logged-out without chaos console has 7 actions (got " + a3.size() + ")");
        check("".equals(a3.get(4).small()), "logged-out updateCount=0 keeps empty badge");
        Action loginAct = a3.get(6);
        check("登录账户".equals(loginAct.label()) && "ic_swap".equals(loginAct.icon())
                && loginAct.separated() && !loginAct.danger(),
            "logged-out state shows separated non-danger 登录账户 action");
        for (Action act : a3) act.open().run();
        List<String> expectedCalls3 = new ArrayList<>(expectedBaseCalls);
        expectedCalls3.add("openSettings:provider:false:false");
        check(r3.calls.equals(expectedCalls3), "logged-out 登录账户 routes to provider settings: " + r3.calls);

        // 4. (loginMode=true, loggedIn=null, updateCount=-2), with chaos console -> unknown login omits login/logout & clamps negative badge
        RecordingRouter r4 = new RecordingRouter();
        AtomicInteger chaosClicks4 = new AtomicInteger(0);
        NativeSettingsEntry e4 = new NativeSettingsEntry(r4, chaosClicks4::incrementAndGet);
        e4.updateAccountState(true, null, -2);
        List<Action> a4 = e4.actions();
        check(a4.size() == 7, "unknown login state omits login/logout and keeps chaos console (got " + a4.size() + ")");
        check("".equals(a4.get(4).small()), "negative updateCount clamped to 0 (empty badge)");
        check("流畅度压测台".equals(a4.get(6).label()), "7th action is 流畅度压测台 when loggedIn is null");
        a4.get(6).open().run();
        check(chaosClicks4.get() == 1 && r4.calls.isEmpty(), "invoking 流畅度压测台 fires only chaos callback");
    }

    private static void accountMenuSyncOnLanguageChangeAndContract() throws IOException {
        // 1. NativeUiSyncHelper.onLanguageChanged() synchronously pushes cached account state before any async HTTP completes
        RecordingRouter r = new RecordingRouter();
        NativeSettingsEntry entry = new NativeSettingsEntry(r, () -> {});
        AtomicReference<List<Action>> delivered = new AtomicReference<>(List.of());
        AtomicInteger syncCalls = new AtomicInteger(0);
        AtomicInteger asyncRefreshes = new AtomicInteger(0);
        NativeUiSyncHelper sync = new NativeUiSyncHelper(new NativeUiSyncHelper.Listener() {
            @Override public void onAccountMenuStateChanged(boolean loginMode, Boolean loggedIn, int updateCount) {
                syncCalls.incrementAndGet();
                entry.updateAccountState(loginMode, loggedIn, updateCount);
                delivered.set(entry.actions());
            }
            @Override public void onLoggedOut() {}
        }, asyncRefreshes::incrementAndGet);
        sync.seedAccountStateForTest(true, true, 3);

        // Simulate language switch while offline/gateway unreachable (async hook records scheduling but never calls back)
        sync.onLanguageChanged();
        check(syncCalls.get() == 1, "onLanguageChanged notifies listener synchronously before HTTP finishes");
        check(asyncRefreshes.get() == 1, "onLanguageChanged still schedules background account refresh");
        List<Action> snap = delivered.get();
        check(snap.size() == 8 && "有 3 项可更新".equals(snap.get(4).small()) && "退出登录".equals(snap.get(6).label()),
            "synchronous language-switch emission rebuilds actions + update badge from cached state");

        // After destroy(), onLanguageChanged() must be a no-op
        sync.destroy();
        sync.onLanguageChanged();
        check(syncCalls.get() == 1 && asyncRefreshes.get() == 1, "destroyed NativeUiSyncHelper ignores onLanguageChanged");

        // 2. Contract guard: DrawerAccountPopover renders pre-localized Action.label verbatim (zero double-translation)
        //    and NativeSurfaceCoordinator routes onLanguageChanged through uiSync.onLanguageChanged()
        String root = System.getProperty("repo.root", ".");
        String popoverSrc = Files.readString(
            Path.of(root, "android", "java", "ha", "chi", "neo", "ui", "drawer", "DrawerAccountPopover.java"),
            StandardCharsets.UTF_8);
        check(!popoverSrc.contains("NativeTheme.t(action.label())"),
            "DrawerAccountPopover must not double-translate pre-localized Action.label()");
        String coordSrc = Files.readString(
            Path.of(root, "android", "java", "ha", "chi", "neo", "ui", "shell", "NativeSurfaceCoordinator.java"),
            StandardCharsets.UTF_8);
        check(coordSrc.contains("uiSync.onLanguageChanged();"),
            "NativeSurfaceCoordinator.onLanguageChanged must trigger synchronous uiSync.onLanguageChanged()");
        String shellSrc = Files.readString(
            Path.of(root, "android", "java", "ha", "chi", "neo", "ui", "shell", "NativeWorkspaceShell.java"),
            StandardCharsets.UTF_8);
        check(shellSrc.contains("surfaces.onLanguageChanged(null);"),
            "NativeWorkspaceShell.onHostConfigChanged must route OS-locale auto changes through surfaces.onLanguageChanged(null)");
        String drawerChromeSrc = Files.readString(
            Path.of(root, "android", "java", "ha", "chi", "neo", "ui", "drawer", "DrawerChromeViews.java"),
            StandardCharsets.UTF_8);
        int applyIdx = drawerChromeSrc.indexOf("void applyTheme(");
        check(applyIdx > 0 && drawerChromeSrc.substring(applyIdx).contains("NativeTheme.t(\"新对话\")")
                && drawerChromeSrc.substring(applyIdx).contains("NativeTheme.t(\"清空回收站\")"),
            "DrawerChromeViews.applyTheme refreshes localized drawer buttons on language switch");
        String pillSrc = Files.readString(
            Path.of(root, "android", "java", "ha", "chi", "neo", "ui", "composer", "ComposerPillBar.java"),
            StandardCharsets.UTF_8);
        int pillApplyIdx = pillSrc.indexOf("void applyTheme(");
        check(pillApplyIdx > 0 && pillSrc.substring(pillApplyIdx).contains("inputEdit.setHint(NativeTheme.t(\"输入 / 调用技能和命令\"))"),
            "ComposerPillBar.applyTheme refreshes localized composer hint on language switch");
        String drawerViewSrc = Files.readString(
            Path.of(root, "android", "java", "ha", "chi", "neo", "ui", "drawer", "SessionDrawerView.java"),
            StandardCharsets.UTF_8);
        int dvApplyIdx = drawerViewSrc.indexOf("public void applyTheme(");
        check(dvApplyIdx > 0 && drawerViewSrc.substring(dvApplyIdx).contains("rebuildRows();"),
            "SessionDrawerView.applyTheme rebuilds drawer rows when language changes");
    }

    private static void diagnosticStageCatalogAndIsolation() {
        // 1. Full preset / dispatch / single-stage catalog reconciliation
        ChaosConsoleUi.verifyStageCatalog();
        Set<String> dispatchable = ChaosStressStages.dispatchableStageIds();
        check(dispatchable.size() == 14, "expected 14 dispatchable stages, got " + dispatchable.size());
        check(NativePerfBench.stagesForPreset(NativePerfBench.PRESET_STANDARD).size() == 8, "standard preset has 8 stages");
        check(NativePerfBench.stagesForPreset(NativePerfBench.PRESET_PEAK).size() == 4, "peak preset has 4 stages");
        check(NativePerfBench.stagesForPreset(NativePerfBench.PRESET_CHAOS).size() == 4, "chaos preset has 4 stages");
        check(NativePerfBench.stagesForPreset(NativePerfBench.PRESET_HELL).size() == 14, "hell preset has 14 stages");
        check(NativePerfBench.presetUnionStageIds().equals(dispatchable), "preset union must equal dispatchable stages");

        List<String> singleIds = ChaosConsoleUi.singleStageIds();
        check(singleIds.size() == 13, "single stage catalog has 13 buttons (got " + singleIds.size() + ")");
        check(new LinkedHashSet<>(singleIds).size() == singleIds.size(), "single stage IDs must be unique");
        check(!singleIds.contains("tool_group_collapse"),
            "tool_group_collapse must remain composite-only and excluded from standalone single buttons");
        Set<String> rebuilt = new LinkedHashSet<>(singleIds);
        rebuilt.addAll(ChaosStressStages.COMPOSITE_ONLY_STAGE_IDS);
        check(rebuilt.equals(dispatchable), "singleStageIds U COMPOSITE_ONLY == dispatchable");

        // 2. Negative checks: unknown preset, unknown stage, standalone collapse, collapse before expand, duplicates
        expectIae(() -> NativePerfBench.stagesForPreset("unknown_preset"), "unknown preset must throw");
        expectIae(() -> NativePerfBench.stagesForPreset(null), "null preset must throw");
        expectIae(() -> NativePerfBench.presetLabel("unknown_preset"), "unknown preset label must throw");
        expectIae(() -> NativePerfBench.validateStages(List.of(), false), "empty stage list must throw");
        expectIae(() -> NativePerfBench.validateStages(List.of("typo_stage_id"), false), "unknown stage must throw");
        expectIae(() -> NativePerfBench.validateStages(List.of("tool_group_collapse"), true),
            "standalone tool_group_collapse must throw");
        expectIae(() -> NativePerfBench.validateStages(List.of("tool_group_collapse", "tool_group_expand_50"), false),
            "tool_group_collapse before expand must throw");
        expectIae(() -> NativePerfBench.validateStages(List.of("l1_stream_chaos", "l1_stream_chaos"), false),
            "duplicate stage IDs must throw");

        // 3. ChaosStressStages.runStage rejects unknown stage IDs loudly instead of silently invoking onDone
        AtomicInteger silentDone = new AtomicInteger(0);
        NativePerfBenchFixtures.StageHost fakeHost = (NativePerfBenchFixtures.StageHost) Proxy.newProxyInstance(
            NativeSettingsTest.class.getClassLoader(),
            new Class<?>[] { NativePerfBenchFixtures.StageHost.class },
            (proxy, method, params) -> "isStopped".equals(method.getName()) ? Boolean.FALSE : null
        );
        expectIae(() -> ChaosStressStages.runStage(fakeHost, "nonexistent_stage", silentDone::incrementAndGet),
            "dispatching unknown stage must throw");
        check(silentDone.get() == 0, "unknown stage dispatch must not silently invoke onDone");

        // 4. ChaosConsoleUi cohesive orchestration stores RunResult delivered by NativePerfBench
        ChaosMetrics.Bucket bucket = new ChaosMetrics.Bucket("l1_stream_chaos", "L1");
        bucket.totals.add(5.0);
        bucket.evaluate(120f, "");
        String summary = ChaosMetrics.formatBucketSummary(bucket, 120f);
        check(summary.contains("l1_stream_chaos") && summary.contains("frames=1"),
            "ChaosMetrics.formatBucketSummary formats bucket summary cleanly");
        NativePerfBench.RunResult prev = ChaosConsoleUi.lastRun();
        try {
            NativePerfBench.RunResult sample = new NativePerfBench.RunResult(
                "standard", 777L, 120f, List.of(bucket), "ticket-md", "/tmp/out");
            ChaosConsoleUi.recordLastRun(sample);
            check(ChaosConsoleUi.lastRun() == sample, "ChaosConsoleUi retains last bench RunResult");
        } finally {
            ChaosConsoleUi.recordLastRun(prev);
        }
    }

    private static void coldStartWalRecoveryWithoutAutoBench() throws IOException {
        File tmpDir = Files.createTempDirectory("hachineo-wal-test-").toFile();
        try {
            check(!NativePerfBench.isRunning(), "bench must not be running at cold start");
            check("".equals(ChaosBlackbox.consumeCrashReportInDir(tmpDir)),
                "missing WAL file returns empty report");

            File wal = new File(tmpDir, "hell-blackbox.wal");
            Files.writeString(wal.toPath(), "STATE=CLEAN\nSTAGE=done\n\0", StandardCharsets.UTF_8);
            check("".equals(ChaosBlackbox.consumeCrashReportInDir(tmpDir)),
                "STATE=CLEAN WAL returns empty report");

            Files.writeString(wal.toPath(), "STATE=ACTIVE\nSTAGE=l7_byte_split_poison\nSEED=42\n\0", StandardCharsets.UTF_8);
            String activeReport = ChaosBlackbox.consumeCrashReportInDir(tmpDir);
            check(activeReport.startsWith("STATE=ACTIVE") && activeReport.contains("l7_byte_split_poison"),
                "STATE=ACTIVE WAL returns crash report once: " + activeReport);
            check("".equals(ChaosBlackbox.consumeCrashReportInDir(tmpDir)),
                "second WAL read after consume returns empty (reset to STATE=CLEAN)");

            Files.writeString(wal.toPath(), "STATE=CRASHED\nSTAGE=l8_multitouch_2mb_binder\nREASON=OOM\n\0", StandardCharsets.UTF_8);
            String crashedReport = ChaosBlackbox.consumeCrashReportInDir(tmpDir);
            check(crashedReport.startsWith("STATE=CRASHED") && crashedReport.contains("OOM"),
                "STATE=CRASHED WAL returns crash report once: " + crashedReport);
            check("".equals(ChaosBlackbox.consumeCrashReportInDir(tmpDir)),
                "second WAL read after CRASHED consume returns empty");
            check(!NativePerfBench.isRunning(), "WAL cold-start check must never auto-start bench");
        } finally {
            File wal = new File(tmpDir, "hell-blackbox.wal");
            if (wal.exists()) wal.delete();
            tmpDir.delete();
        }
    }

    private static void dialogAndSkinHeightInvariants() {
        // 1) Short choice dialogs (e.g. 2-item Enter key picker) use compact floating card; long lists (10 languages) keep full modal
        check(GeneralDialogsHelper.shouldUseCompactChoiceDialog(2), "2-item Enter key picker uses compact dialog");
        check(GeneralDialogsHelper.shouldUseCompactChoiceDialog(5), "5-item choice picker uses compact dialog");
        check(!GeneralDialogsHelper.shouldUseCompactChoiceDialog(10), "10-item language picker keeps full dialog");

        // 2) Switching across all 4 skins (including shise / softTonal & sujian) keeps identical vertical padding sum in SegmentedBar & NativeThemeSegHelper
        int expectedNormalSum = -1, expectedCompactSum = -1, expectedThemeSheetSum = -1;
        for (String skin : ThemePalettes.WEB_SKINS) {
            SkinRules rules = ThemePalettes.forWebSkin(skin, "#6750A4", false, 1.0f, false).rules;
            int normalSum = SegmentTrackView.trackPadDp(rules, false) + SegmentTrackView.itemPadVDp(rules, false);
            int compactSum = SegmentTrackView.trackPadDp(rules, true) + SegmentTrackView.itemPadVDp(rules, true);
            int themeSheetSum = NativeThemeSegHelper.trackPadDp(rules) + NativeThemeSegHelper.itemPadVDp(rules);
            if (expectedNormalSum < 0) {
                expectedNormalSum = normalSum;
                expectedCompactSum = compactSum;
                expectedThemeSheetSum = themeSheetSum;
            }
            check(normalSum == expectedNormalSum, skin + " normal SegmentedBar vertical pad sum matches: " + normalSum);
            check(compactSum == expectedCompactSum, skin + " compact SegmentedBar vertical pad sum matches: " + compactSum);
            check(themeSheetSum == expectedThemeSheetSum, skin + " NativeThemeSegHelper vertical pad sum matches: " + themeSheetSum);
        }
    }

    private static void expectIae(Runnable r, String message) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException: " + message);
    }

    private static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }
}
