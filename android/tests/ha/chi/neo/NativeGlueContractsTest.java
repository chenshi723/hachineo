package ha.chi.neo;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;

import androidx.recyclerview.widget.AsyncListDiffer;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListUpdateCallback;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.chat.contract.BlockHostCallbacks;
import ha.chi.neo.ui.composer.ComposerPermStripView;
import ha.chi.neo.ui.composer.ComposerPillBar;
import ha.chi.neo.ui.drawer.DrawerAccountPopover;
import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.ImageBlock;
import ha.chi.neo.ui.model.LiveStatusCodec;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MathBlock;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.PathTarget;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.model.SessionsPageLogic;
import ha.chi.neo.ui.model.SettingsProviderModels;
import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.UiPrefsCodec;
import ha.chi.neo.ui.model.WorkspaceDirPolicy;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.net.NativeActionClient;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.net.WorkspaceFileClient;
import ha.chi.neo.ui.pages.BookmarksPageView;
import ha.chi.neo.ui.pages.SessionsListAdapter;
import ha.chi.neo.ui.pages.UsageChartsView;
import ha.chi.neo.ui.pages.UsagePageView;
import ha.chi.neo.ui.settings.AutoCompactSliderView;
import ha.chi.neo.ui.settings.BehaviorSettingsPane;
import ha.chi.neo.ui.settings.ProviderSettingsPane;
import ha.chi.neo.ui.settings.SettingsHost;
import ha.chi.neo.ui.settings.UsageSettingsPane;
import ha.chi.neo.ui.shell.NativeBridgeEventsHelper;
import ha.chi.neo.ui.shell.NativeChatChrome;
import ha.chi.neo.ui.shell.NativeChatView;
import ha.chi.neo.ui.shell.NativeImageLoader;
import ha.chi.neo.ui.shell.NativePathRouteHelper;
import ha.chi.neo.ui.shell.NativeSaveAsHelper;
import ha.chi.neo.ui.shell.NativeSessionMetaSync;
import ha.chi.neo.ui.shell.NativeSettingsEntry;
import ha.chi.neo.ui.shell.NativeSurfaceCoordinator;
import ha.chi.neo.ui.shell.NativeWorkspaceTools;
import ha.chi.neo.ui.shell.PathSaveAsStore;
import ha.chi.neo.ui.shell.QuotaPopoverHelper;
import ha.chi.neo.ui.shell.WorkspaceColumns;
import ha.chi.neo.ui.shell.WorkspaceGeometry;
import ha.chi.neo.ui.shell.WorkspaceProjectBinding;
import ha.chi.neo.ui.shell.WorkspaceProjectPicker;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.web.BrowserPreviewController;
import ha.chi.neo.ui.web.BrowserPreviewProxy;
import ha.chi.neo.ui.web.BrowserWebViewHelper;
import ha.chi.neo.ui.web.DocumentToolPanel;
import ha.chi.neo.ui.web.TerminalPane;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageDialogs;
import ha.chi.neo.ui.widgets.PermCardActionsHelper;
import ha.chi.neo.ui.widgets.PermCardStateHelper;
import ha.chi.neo.ui.widgets.SegmentTrackView;
import ha.chi.neo.ui.widgets.ToolStepContentFormatter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tier-2 胶水设置开关与安全守卫契约测试（依赖 android.jar + AppConfig 桩，零 View 实例构造）。
 * 覆盖：UiMotion 开关、ui.msgActs 掩码、ui.extImg 与 NativeImageLoader SSRF 防御、
 * cc.qbWarn/cc.qbWarned 阈值与去重、cc.enterKey 与 cc_lay_fold。
 */
public final class NativeGlueContractsTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws IOException {
        testUiMotionSwitch();
        testMsgActsHideMaskParsing();
        testExtImgProtectionAndSsrfGuard();
        testQuotaWarnSwitchThresholdsAndDedup();
        testEnterKeyAndFoldLayoutPrefs();
        testSurfacePrefAllowlistAndQbWarnedContract();
        testAdversarialTerminalFontSizePersistence();
        testAdversarialArchiveJobPolling();
        testAdversarialSaveAsFileName();
        testToolStepJumpPathAndSurfaceViewerContracts();
        // Leave-page / dirty-viewer confirm / back-navigation contracts migrated to ui/shell/LeavePageBehaviorTest (R-152).
        testBatch04SurfaceBridgeBehaviors();
        testBatch02InterruptAndPermContracts();
        testBatch03ChatStreamTasksAndBookmarksContracts();
        testBatch05ProjectPathPreviewOfficeContracts();
        testRedTeamBetaContracts();
        testRealDeviceRt3Regressions();
        testBatch06Contracts();
        testSurfaceWarmStandbyAndLocalFontContracts();
        testUsageSegmentedBarCompactContracts();
        testPopupImeAndSettingsRootContracts();
        testGoldenDialogBoundedMeasureAndTroubleShareContracts();
        testR31SegmentedBarScrollRaceRegressions();
        testR32UpdateStatusAndBadgeRaceRegressions();
        testR33CapsStaleMcpCallbackAndSharedFilterRegressions();
        testR106ProjectAndCwdProjectionContracts();
        testR114ListDifferReuseAndDiffContracts();
        testR115SegmentedOptionDisableAndReplayContracts();
        testR117PageDialogsSingleSettlementContracts();
        testR119UsageEnergyDirectEntryContracts();
        testR123AutoCompactConvergenceContracts();
        testHostUrlPolicyAndEdgeInsetsContracts();
        testFirstRunCommitGateAndViewSeparationContracts();
        testR2BookmarkHeadAndExportDegradedContracts();

        System.out.println("PASS NativeGlueContractsTest (" + passed + " assertions)");
    }

    private static void testUiMotionSwitch() {
        try {
            UiMotion.setEnabled(true);
            check(UiMotion.enabled(), "UiMotion.setEnabled(true) -> enabled() == true");

            UiMotion.setEnabled(!"off".equals("off"));
            check(!UiMotion.enabled(), "cc.motion == \"off\" -> enabled() == false");

            UiMotion.setEnabled(!"off".equals("on"));
            check(UiMotion.enabled(), "cc.motion reset to \"on\" -> enabled() == true");

            UiMotion.setEnabled(!"off".equals(null));
            check(UiMotion.enabled(), "cc.motion null/default -> enabled() == true");
        } finally {
            UiMotion.setEnabled(true);
        }
    }

    private static void testMsgActsHideMaskParsing() {
        check(BlockHostCallbacks.HIDE_COPY == 1, "HIDE_COPY == 1");
        check(BlockHostCallbacks.HIDE_RESEND == 2, "HIDE_RESEND == 2");
        check(BlockHostCallbacks.HIDE_SHARE == 4, "HIDE_SHARE == 4");
        check(BlockHostCallbacks.HIDE_MARK == 8, "HIDE_MARK == 8");
        check(BlockHostCallbacks.HIDE_DEL == 16, "HIDE_DEL == 16");

        BlockHostCallbacks defaults = new BlockHostCallbacks() {
            @Override public void onCopyText(String text, String label) {}
            @Override public void onLinkClick(String url) {}
            @Override public void onImageClick(ImageBlock block) {}
            @Override public void onMathCardClick(MathBlock block) {}
            @Override public void onToggleToolGroup(String blockId) {}
            @Override public void onLongPressMessage(String msgId) {}
            @Override public boolean isToolGroupExpanded(String blockId) { return false; }
            @Override public int getCodeScrollX(String blockId) { return 0; }
            @Override public void saveCodeScrollX(String blockId, int scrollX) {}
        };
        check(defaults.getMsgActsHideMask(true) == 0 && defaults.getMsgActsHideMask(false) == 0,
            "BlockHostCallbacks default getMsgActsHideMask returns 0");

        check(NativeChatView.parseMsgActsHideMask("{}", true) == 0
                && NativeChatView.parseMsgActsHideMask("{}", false) == 0,
            "empty {} yields mask 0");
        check(NativeChatView.parseMsgActsHideMask(null, true) == 0
                && NativeChatView.parseMsgActsHideMask("", false) == 0
                && NativeChatView.parseMsgActsHideMask("{bad", true) == 0,
            "null/empty/malformed ui.msgActs yields mask 0");

        String cfg = "{\"user\":[\"copy\",\"mark\"],\"bot\":[\"del\"]}";
        int userMask = NativeChatView.parseMsgActsHideMask(cfg, true);
        int botMask = NativeChatView.parseMsgActsHideMask(cfg, false);
        check(userMask == (BlockHostCallbacks.HIDE_COPY | BlockHostCallbacks.HIDE_MARK),
            "user [copy, mark] -> HIDE_COPY | HIDE_MARK");
        check(botMask == BlockHostCallbacks.HIDE_DEL,
            "bot [del] -> HIDE_DEL");

        String allCfg = "{\"user\":[\"copy\",\"resend\",\"share\",\"mark\",\"del\",\"unknown_key\"]}";
        int allMask = NativeChatView.parseMsgActsHideMask(allCfg, true);
        int expectedAll = BlockHostCallbacks.HIDE_COPY | BlockHostCallbacks.HIDE_RESEND
            | BlockHostCallbacks.HIDE_SHARE | BlockHostCallbacks.HIDE_MARK | BlockHostCallbacks.HIDE_DEL;
        check(allMask == expectedAll, "all 5 valid keys combined and unknown key ignored");
    }

    private static void testExtImgProtectionAndSsrfGuard() {
        check(NativeImageLoader.isExtImgAuto("auto"), "ui.extImg == \"auto\" disables protection");
        check(!NativeImageLoader.isExtImgAuto(null), "ui.extImg == null keeps protection enabled");
        check(!NativeImageLoader.isExtImgAuto(""), "ui.extImg == \"\" keeps protection enabled");
        check(!NativeImageLoader.isExtImgAuto("click"), "ui.extImg == \"click\" keeps protection enabled");

        check(NativeImageLoader.isSafeExternalImageUrl("https://cdn.example.com/images/pic.png"),
            "public https URL allowed");
        check(NativeImageLoader.isSafeExternalImageUrl("http://93.184.216.34/pic.jpg"),
            "public http IP URL allowed");
        check(NativeImageLoader.isSafeExternalImageUrl("https://0x0.st/abc.png"),
            "domain starting with 0x (0x0.st) allowed");
        check(NativeImageLoader.isSafeExternalImageUrl("https://0x.org/logo.png"),
            "domain starting with 0x (0x.org) allowed");
        check(NativeImageLoader.isSafeExternalImageUrl("https://01.sub.example.com/a.png"),
            "domain with numeric subdomain (01.sub.example.com) allowed");
        check(NativeImageLoader.isSafeExternalImageUrl("https://[2606:2800:220:1:248:1893:25c8:1946]/a.png"),
            "public IPv6 URL allowed");

        for (String blocked : List.of(
            "",
            "file:///sdcard/a.png",
            "javascript:alert(1)",
            "data:image/png;base64,AAAA",
            "http://127.0.0.1:" + AppConfig.PORT + "/api/file?path=%2Fetc%2Fhosts",
            "http://127.0.0.1/a.png",
            "https://127.0.0.1:8443/a.png",
            "http://localhost/a.png",
            "http://localhost:9893/a.png",
            "http://sub.localhost/a.png",
            "http://127.0.0.2/a.png",
            "http://[::1]/a.png",
            "http://[::1]:9893/a.png",
            "http://0.0.0.0/a.png",
            "http://10.0.0.1/a.png",
            "http://172.16.0.1/a.png",
            "http://172.31.255.254/a.png",
            "http://192.168.1.1/a.png",
            "http://169.254.169.254/latest/meta-data",
            "http://[fc00::1]/a.png",
            "http://[fe80::1]/a.png",
            "http://printer.local/a.png",
            "http://0177.0.0.1/a.png",
            "http://012.0.0.1/a.png",
            "http://0177.0.0.1:9893/api/status",
            "http://0177.00.00.01/a.png",
            "http://0300.0250.0.1/a.png",
            "http://0x7f000001/a.png",
            "http://0x7f.0.0.1/a.png",
            "http://127.1/a.png",
            "http://2130706433/a.png",
            "https://[64:ff9b::127.0.0.1]/a.png",
            "https://[64:ff9b:1::10.0.0.1]/a.png",
            "https://[::ffff:0:127.0.0.1]/a.png",
            "https://[::127.0.0.1]/a.png",
            "https://[::ffff:127.0.0.1]/a.png"
        )) {
            check(!NativeImageLoader.isSafeExternalImageUrl(blocked),
                "SSRF/loopback/private URL rejected: " + blocked);
        }
        check(!NativeImageLoader.isSafeExternalImageUrl(null), "null URL rejected");
    }

    private static void testQuotaWarnSwitchThresholdsAndDedup() {
        check(QuotaPopoverHelper.isQuotaWarnEnabled(null), "cc.qbWarn null -> default true");
        check(QuotaPopoverHelper.isQuotaWarnEnabled(""), "cc.qbWarn empty -> default true");
        check(QuotaPopoverHelper.isQuotaWarnEnabled("{}"), "cc.qbWarn {} -> default true");
        check(QuotaPopoverHelper.isQuotaWarnEnabled("{\"quota\":true}"), "cc.qbWarn {\"quota\":true} -> true");
        check(!QuotaPopoverHelper.isQuotaWarnEnabled("{\"quota\":false}"), "cc.qbWarn {\"quota\":false} -> false");
        check(QuotaPopoverHelper.isQuotaWarnEnabled("{malformed"), "cc.qbWarn malformed -> default true");

        check(QuotaPopoverHelper.resolveQuotaWarnThreshold(79.9) == 0, "79.9% -> threshold 0");
        check(QuotaPopoverHelper.resolveQuotaWarnThreshold(80.0) == 80, "80.0% -> threshold 80");
        check(QuotaPopoverHelper.resolveQuotaWarnThreshold(94.9) == 80, "94.9% -> threshold 80");
        check(QuotaPopoverHelper.resolveQuotaWarnThreshold(95.0) == 95, "95.0% -> threshold 95");
        check(QuotaPopoverHelper.resolveQuotaWarnThreshold(100.0) == 95, "100.0% -> threshold 95");
        check(QuotaPopoverHelper.resolveQuotaWarnThreshold(Double.POSITIVE_INFINITY) == 0,
            "Double.POSITIVE_INFINITY ignored -> threshold 0");
        check(QuotaPopoverHelper.resolveQuotaWarnThreshold(Double.NEGATIVE_INFINITY) == 0,
            "Double.NEGATIVE_INFINITY ignored -> threshold 0");
        check(QuotaPopoverHelper.resolveQuotaWarnThreshold(Double.NaN) == 0,
            "Double.NaN ignored -> threshold 0");

        ComposerModels.QuotaBrief q75 = new ComposerModels.QuotaBrief(
            "额度 75%", "d", 75.0, false, 75.0, 20.0, "acct", 1000L, 0,
            List.of(new ComposerModels.QuotaBucket("5h", "5 小时", 75.0, "14:15"))
        );
        ComposerModels.QuotaBrief q82 = new ComposerModels.QuotaBrief(
            "额度 82%", "d", 82.0, true, 82.0, 20.0, "acct", 1000L, 0,
            List.of(new ComposerModels.QuotaBucket("5h", "5 小时", 82.0, "14:15"))
        );
        ComposerModels.QuotaBrief q96 = new ComposerModels.QuotaBrief(
            "额度 96%", "d", 96.0, true, 96.0, 20.0, "acct", 1000L, 0,
            List.of(new ComposerModels.QuotaBucket("5h", "5 小时", 96.0, "14:15"))
        );
        ComposerModels.QuotaBrief qNextWin85 = new ComposerModels.QuotaBrief(
            "额度 85%", "d", 85.0, true, 85.0, 20.0, "acct", 2000L, 0,
            List.of(new ComposerModels.QuotaBucket("5h", "5 小时", 85.0, "19:15"))
        );

        QuotaPopoverHelper.QuotaWarnResult disabled = QuotaPopoverHelper.evaluateQuotaWarnings("{\"quota\":false}", "{}", q96);
        check(disabled != null && disabled.message().isEmpty(), "disabled cc.qbWarn suppresses 96% warning");

        QuotaPopoverHelper.QuotaWarnResult under = QuotaPopoverHelper.evaluateQuotaWarnings("{}", "{}", q75);
        check(under != null && under.message().isEmpty(), "75% under 80% threshold emits no warning");

        QuotaPopoverHelper.QuotaWarnResult warn80 = QuotaPopoverHelper.evaluateQuotaWarnings("{}", "{}", q82);
        check(warn80 != null && !warn80.message().isEmpty(), "82% triggers 80% threshold warning");

        QuotaPopoverHelper.QuotaWarnResult dedup80 = QuotaPopoverHelper.evaluateQuotaWarnings("{}", warn80.updatedWarnedJson(), q82);
        check(dedup80 != null && dedup80.message().isEmpty(), "82% in same reset window deduped via cc.qbWarned");

        QuotaPopoverHelper.QuotaWarnResult warn95 = QuotaPopoverHelper.evaluateQuotaWarnings("{}", warn80.updatedWarnedJson(), q96);
        check(warn95 != null && !warn95.message().isEmpty(), "96% escalates past 80% dedup and triggers 95% warning");

        QuotaPopoverHelper.QuotaWarnResult dedup95 = QuotaPopoverHelper.evaluateQuotaWarnings("{}", warn95.updatedWarnedJson(), q96);
        check(dedup95 != null && dedup95.message().isEmpty(), "96% in same reset window deduped via cc.qbWarned");

        QuotaPopoverHelper.QuotaWarnResult nextWin = QuotaPopoverHelper.evaluateQuotaWarnings("{}", warn95.updatedWarnedJson(), qNextWin85);
        check(nextWin != null && !nextWin.message().isEmpty(), "new reset window triggers fresh 80% warning");

        ComposerModels.QuotaBrief qNonFinite = new ComposerModels.QuotaBrief(
            "额度", "d", Double.NaN, false, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, "acct", 3000L, 0,
            List.of(
                new ComposerModels.QuotaBucket("5h", "5 小时", Double.POSITIVE_INFINITY, "14:15"),
                new ComposerModels.QuotaBucket("7d", "每周", Double.NaN, "12/12")
            )
        );
        QuotaPopoverHelper.QuotaWarnResult nonFiniteRes = QuotaPopoverHelper.evaluateQuotaWarnings("{}", "{}", qNonFinite);
        check(nonFiniteRes != null && nonFiniteRes.message().isEmpty(),
            "non-finite pct (NaN/+Infinity/-Infinity) ignored by evaluateQuotaWarnings");
    }

    private static void testEnterKeyAndFoldLayoutPrefs() {
        check(ComposerPillBar.isEnterToSend("send"), "cc.enterKey == \"send\" -> enter sends");
        check(ComposerPillBar.isEnterToSend(null), "cc.enterKey == null -> default enter sends");
        check(ComposerPillBar.isEnterToSend(""), "cc.enterKey == \"\" -> default enter sends");
        check(!ComposerPillBar.isEnterToSend("newline"), "cc.enterKey == \"newline\" -> enter inserts newline");

        check(ComposerPillBar.shouldSendOnEnterKey("send", false, false), "send mode: bare Enter sends");
        check(!ComposerPillBar.shouldSendOnEnterKey("send", false, true), "send mode: Shift+Enter inserts newline");
        check(ComposerPillBar.shouldSendOnEnterKey("send", true, false), "send mode: Ctrl+Enter sends");

        check(!ComposerPillBar.shouldSendOnEnterKey("newline", false, false), "newline mode: bare Enter does not send");
        check(!ComposerPillBar.shouldSendOnEnterKey("newline", false, true), "newline mode: Shift+Enter does not send");
        check(ComposerPillBar.shouldSendOnEnterKey("newline", true, false), "newline mode: Ctrl+Enter sends");

        int sendIme = ComposerPillBar.imeOptionsForEnterKey("send");
        int nlIme = ComposerPillBar.imeOptionsForEnterKey("newline");
        check((sendIme & EditorInfo.IME_MASK_ACTION) == EditorInfo.IME_ACTION_SEND
                && (sendIme & EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0
                && (sendIme & EditorInfo.IME_FLAG_NO_EXTRACT_UI) != 0,
            "send mode sets IME_ACTION_SEND without NO_ENTER_ACTION");
        check((nlIme & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
                && (nlIme & EditorInfo.IME_MASK_ACTION) == 0,
            "newline mode sets IME_FLAG_NO_ENTER_ACTION");
        check((ComposerPillBar.rawInputTypeForEnterKey("send") & InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0,
            "send mode omits TYPE_TEXT_FLAG_MULTI_LINE on rawInputType so IME shows Send key");
        check((ComposerPillBar.rawInputTypeForEnterKey("newline") & InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0,
            "newline mode enables TYPE_TEXT_FLAG_MULTI_LINE on rawInputType");
        check(ComposerPillBar.shouldSendOnEditorAction("send", EditorInfo.IME_ACTION_SEND, true, false, false),
            "soft IME_ACTION_SEND triggers send in send mode");
        check(ComposerPillBar.shouldSendOnEditorAction("send", EditorInfo.IME_ACTION_DONE, true, false, false),
            "soft IME_ACTION_DONE triggers send in send mode");
        check(!ComposerPillBar.shouldSendOnEditorAction("newline", EditorInfo.IME_ACTION_SEND, true, false, false),
            "soft IME_ACTION_SEND suppressed in newline mode");
        check(!ComposerPillBar.shouldSendOnEditorAction("send", EditorInfo.IME_NULL, false, false, false),
            "IME_NULL ACTION_UP does not double-send");
        check(!ComposerPillBar.shouldSendOnEditorAction("send", EditorInfo.IME_NULL, true, false, true),
            "IME_NULL Shift+Enter does not send");
        check(ComposerPillBar.shouldSendOnEditorAction("newline", EditorInfo.IME_NULL, true, true, false),
            "IME_NULL Ctrl+Enter sends in newline mode");
        check(ComposerPillBar.RECEIVE_CONTENT_MIME_TYPES != null && ComposerPillBar.RECEIVE_CONTENT_MIME_TYPES.length > 0,
            "RECEIVE_CONTENT_MIME_TYPES non-empty");
        for (String mime : ComposerPillBar.RECEIVE_CONTENT_MIME_TYPES) {
            check(mime != null && !mime.isEmpty() && !mime.startsWith("*") && mime.indexOf('/') > 0,
                "View.setOnReceiveContentListener forbids leading '*' MIME: " + mime);
        }

        check(WorkspaceColumns.isFoldLayoutEnabled("1"), "cc_lay_fold == \"1\" -> fold layout enabled");
        check(WorkspaceColumns.isFoldLayoutEnabled(null), "cc_lay_fold == null -> default enabled");
        check(WorkspaceColumns.isFoldLayoutEnabled(""), "cc_lay_fold == \"\" -> default enabled");
        check(!WorkspaceColumns.isFoldLayoutEnabled("0"), "cc_lay_fold == \"0\" -> fold creases ignored");

        List<WorkspaceGeometry.Span> raw = List.of(new WorkspaceGeometry.Span(485, 505));
        check(WorkspaceColumns.effectiveFolds(raw, "1").size() == 1, "cc_lay_fold == \"1\" keeps hinge creases");
        check(WorkspaceColumns.effectiveFolds(raw, "0").isEmpty(), "cc_lay_fold == \"0\" clears hinge creases");
    }

    private static void testSurfacePrefAllowlistAndQbWarnedContract() {
        for (String key : List.of("cc.enterKey", "cc.motion", "cc.qbWarn", "cc.qbWarned", "cc_lay_fold")) {
            check(UiPrefsCodec.isAllowedPrefKey(key),
                "UiPrefsCodec allows pref key: " + key);
        }
        check("".equals(UiPrefsStore.getString(null, "cc.qbWarned", "")),
            "UiPrefsStore.getString(null, \"cc.qbWarned\", \"\") safely returns empty string");
        UiPrefsStore.putString(null, "cc.qbWarned", "{\"5h:14:15\":80}");
        passed++;
    }

    private static void testAdversarialTerminalFontSizePersistence() {
        check(TerminalPane.clampFontSize(-5) == 8, "terminal fontSize clamps below min to 8");
        check(TerminalPane.clampFontSize(8) == 8, "terminal fontSize keeps min 8");
        check(TerminalPane.clampFontSize(16) == 16, "terminal fontSize keeps 16");
        check(TerminalPane.clampFontSize(28) == 28, "terminal fontSize keeps max 28");
        check(TerminalPane.clampFontSize(99) == 28, "terminal fontSize clamps above max to 28");

        check(TerminalPane.parseFontSize(null) == 13, "parseFontSize(null) -> default 13");
        check(TerminalPane.parseFontSize("") == 13, "parseFontSize(empty) -> default 13");
        check(TerminalPane.parseFontSize("abc") == 13, "parseFontSize(invalid) -> default 13");
        check(TerminalPane.parseFontSize("NaN") == 13, "parseFontSize(NaN) -> default 13");
        check(TerminalPane.parseFontSize("Infinity") == 13, "parseFontSize(Infinity) -> default 13");
        check(TerminalPane.parseFontSize("17") == 17, "parseFontSize(\"17\") -> 17");
        check(TerminalPane.parseFontSize("17.6") == 18, "parseFontSize(\"17.6\") -> rounds to 18");
        check(TerminalPane.parseFontSize("2") == 8, "parseFontSize(\"2\") -> clamps to 8");
        check(TerminalPane.parseFontSize("50") == 28, "parseFontSize(\"50\") -> clamps to 28");
    }

    private static void testAdversarialArchiveJobPolling() throws IOException {
        WorkspaceFileClient.ArchiveJob running = WorkspaceFileClient.parseArchiveJob(
            "{\"id\":\"job-1\",\"state\":\"running\",\"pct\":42,\"dest\":\"/sdcard/a.zip\"}");
        check("job-1".equals(running.id()) && running.isRunning() && !running.isDone() && running.pct() == 42,
            "parseArchiveJob parses running job");

        WorkspaceFileClient.ArchiveJob done = WorkspaceFileClient.parseArchiveJob(
            "{\"id\":\"job-1\",\"state\":\"done\",\"pct\":100,\"dest\":\"/sdcard/a.zip\"}");
        check(WorkspaceFileClient.verifyTerminalArchiveJob(done) == done,
            "verifyTerminalArchiveJob accepts done job");

        WorkspaceFileClient.ArchiveJob failed = WorkspaceFileClient.parseArchiveJob(
            "{\"id\":\"job-2\",\"state\":\"error\",\"error\":\"No space left\"}");
        boolean threwErr = false;
        try { WorkspaceFileClient.verifyTerminalArchiveJob(failed); }
        catch (IOException e) { threwErr = e.getMessage() != null && e.getMessage().contains("No space left"); }
        check(threwErr, "verifyTerminalArchiveJob surfaces server error message");

        WorkspaceFileClient.ArchiveJob wrongPw = WorkspaceFileClient.parseArchiveJob(
            "{\"id\":\"job-3\",\"state\":\"error\",\"wrongPassword\":true}");
        boolean threwPw = false;
        try { WorkspaceFileClient.verifyTerminalArchiveJob(wrongPw); }
        catch (IOException e) { threwPw = e.getMessage() != null && !e.getMessage().isEmpty(); }
        check(threwPw, "verifyTerminalArchiveJob rejects wrongPassword archive job");

        WorkspaceFileClient.ArchiveJob cancelled = WorkspaceFileClient.parseArchiveJob(
            "{\"id\":\"job-4\",\"state\":\"cancelled\"}");
        boolean threwCancel = false;
        try { WorkspaceFileClient.verifyTerminalArchiveJob(cancelled); }
        catch (IOException e) { threwCancel = e.getMessage() != null && !e.getMessage().isEmpty(); }
        check(threwCancel, "verifyTerminalArchiveJob rejects cancelled archive job");

        boolean threwBad = false;
        try { WorkspaceFileClient.parseArchiveJob("{not-json"); }
        catch (IOException e) { threwBad = true; }
        check(threwBad, "parseArchiveJob rejects malformed JSON");
    }

    private static void testAdversarialSaveAsFileName() {
        check("notes#1.md".equals(NativeSaveAsHelper.resolveFileName("/sdcard/notes#1.md", null, null)),
            "local path with literal # preserves full filename");
        check("a?b.txt".equals(NativeSaveAsHelper.resolveFileName("/sdcard/a?b.txt", null, null)),
            "local path with literal ? preserves full filename");
        check("report.pdf".equals(NativeSaveAsHelper.resolveFileName("https://example.com/dl/report.pdf?sig=1#p2", null, null)),
            "https URL strips query and fragment");
        check("notes.md".equals(NativeSaveAsHelper.resolveFileName("file:///sdcard/notes.md#L10-L20", null, null)),
            "file:// URL strips fragment");
        check("file".equals(NativeSaveAsHelper.resolveFileName("/api/file?path=%2Fsdcard%2Fa.txt&download=1", null, null)),
            "/api/ URL strips query string");
        check("custom.txt".equals(NativeSaveAsHelper.resolveFileName("/sdcard/a#b.txt", "custom.txt", null)),
            "explicit name overrides source basename");
        check("export.png".equals(NativeSaveAsHelper.resolveFileName("data:image/png;base64,AA", null, "image/png")),
            "data URL resolves extension from mime");
    }

    private static void testToolStepJumpPathAndSurfaceViewerContracts() {
        String cwd = "/data/user/0/ha.chi.neo/files/home/workspace";
        String longBrainPath = "/data/user/0/ha.chi.neo/files/home/.gemini/antigravity-cli/brain/2f703f4e-1fbf-459c-b832-6565f7a05516/scratch/vidnew/f_0064.png";
        ToolEntry longImg = new ToolEntry(
            "t1", "tool", "read_file",
            longBrainPath.substring(0, 90) + "…",
            "{\n  \"Path\": \"" + longBrainPath + "\"\n}",
            "Showing binary file", "done"
        );
        check(longBrainPath.equals(longImg.inputPath()), "ToolEntry.inputPath extracts >90-char full Path");
        check(longBrainPath.equals(ToolStepContentFormatter.resolveJumpPath(longImg, cwd)),
            "resolveJumpPath preserves >90-char brain path even when summary is truncated with ellipsis");

        String realSvg = "/data/user/0/ha.chi.neo/files/home/workspace/pelican-on-a-bicycle.svg";
        String truncWriteJson = "{\n  \"Content\": \"<svg data-x=\\\"Path\\\": \\\"/fake/inside/content.svg\\\">"
            + "x".repeat(60) + "\",\n  \"Path\": \"" + realSvg + "\",\n  \"Tail\": \"unterminated...";
        ToolEntry truncWrite = new ToolEntry(
            "t2", "tool", "write_file",
            "写入 SVG",
            truncWriteJson,
            "ok", "done"
        );
        check(realSvg.equals(truncWrite.inputPath()),
            "truncated JSON top-level scanner ignores fake Path inside Content string and extracts real Path");
        check(realSvg.equals(ToolStepContentFormatter.resolveJumpPath(truncWrite, cwd)),
            "resolveJumpPath resolves truncated write_file Path even when summary is non-path label");

        ToolEntry withLine = new ToolEntry(
            "t3", "tool", "read_file",
            "HachiNeo/Foo.java:42-80",
            "{\"Path\": \"/ws/my folder/Foo.java\", \"StartLine\": 42, \"EndLine\": 80}",
            "ok", "done"
        );
        check("/ws/my folder/Foo.java:42".equals(ToolStepContentFormatter.resolveJumpPath(withLine, cwd)),
            "resolveJumpPath preserves spaces and StartLine from inputPreview JSON");

        ToolEntry failedReadMissing = new ToolEntry(
            "t4", "tool", "read_file",
            "HachiNeo/ui/shell/ChatPaginationController.java",
            "{\"Path\": \"" + cwd + "/HachiNeo/ui/shell/ChatPaginationController.java\"}",
            "file does not exist", "error"
        );
        check(failedReadMissing.isNotFoundError(), "failed read with file does not exist flagged as not-found");
        check("".equals(ToolStepContentFormatter.resolveJumpPath(failedReadMissing, cwd)),
            "failed read_file with file does not exist suppresses misleading jump button");

        ToolEntry failedEditOther = new ToolEntry(
            "t5", "tool", "edit_file",
            "HachiNeo/Foo.java",
            "{\"Path\": \"" + cwd + "/HachiNeo/Foo.java\"}",
            "Target not matched", "error"
        );
        check((cwd + "/HachiNeo/Foo.java").equals(ToolStepContentFormatter.resolveJumpPath(failedEditOther, cwd)),
            "failed edit_file on existing file still allows jump");

        for (String vk : List.of("cc.vw.wrap", "cc.vw.mdmode", "cc.vw.htmlmode")) {
            check(UiPrefsCodec.isAllowedPrefKey(vk), "UiPrefsCodec allows viewer pref: " + vk);
        }
    }

    private static void testBatch04SurfaceBridgeBehaviors() {
        // #4: Bounded draft persistence & LRU eviction by timestamp (dirty tool-switch guard moved to LeavePageBehaviorTest)
        Map<String, String> drafts = new LinkedHashMap<>();
        for (int i = 1; i <= 17; i++) {
            drafts = UiPrefsCodec.mergeDraftUpdate(
                drafts,
                "cc.draft:/w/f" + i + ".txt",
                "{\"at\":" + (1000L + i) + ",\"text\":\"body-" + i + "\"}",
                16
            );
        }
        check(drafts.size() == 16 && !drafts.containsKey("cc.draft:/w/f1.txt")
                && drafts.containsKey("cc.draft:/w/f17.txt"),
            "#4 mergeDraftUpdate enforces bounded max 16 drafts and evicts oldest");
        drafts = UiPrefsCodec.mergeDraftUpdate(drafts, "cc.draft:/w/f17.txt", null, 16);
        check(!drafts.containsKey("cc.draft:/w/f17.txt") && drafts.size() == 15,
            "#4 mergeDraftUpdate removes cleared draft key");

        // #5: Programmatic trailing-space paths preserved vs user-pasted leading-space trimmed
        PathTarget spaced = NativeWorkspaceTools.preserveProgrammaticPath(
            "/workspace/report.txt ", PathTarget.parse("/workspace/report.txt ", 0));
        check(spaced != null && "/workspace/report.txt ".equals(spaced.path()),
            "#5 preserveProgrammaticPath keeps trailing space in programmatic path");
        PathTarget linePath = NativeWorkspaceTools.preserveProgrammaticPath(
            "/workspace/a.txt:42", PathTarget.parse("/workspace/a.txt:42", 0));
        check(linePath != null && "/workspace/a.txt".equals(linePath.path()) && linePath.line() == 42,
            "#5 preserveProgrammaticPath keeps :line extraction");
        PathTarget userPasted = NativeWorkspaceTools.preserveProgrammaticPath(
            "  /workspace/report.txt  ", PathTarget.parse("  /workspace/report.txt  ", 0));
        check(userPasted != null && "/workspace/report.txt".equals(userPasted.path()),
            "#5 preserveProgrammaticPath trims user-pasted text with leading space");

        // #32: POST /api/settings triggers account state refresh & NativeSettingsEntry toggles drawer login/logout items
        check(NativeSurfaceCoordinator.shouldRefreshAccountState("/api/settings"),
            "#32 NativeSurfaceCoordinator refreshes account state after POST /api/settings");
        check(NativeSurfaceCoordinator.shouldRefreshAccountState("/api/providers"),
            "#32 NativeSurfaceCoordinator refreshes account state after /api/providers");
        check(!NativeSurfaceCoordinator.shouldRefreshAccountState("/api/sessions"),
            "#32 unrelated endpoints do not trigger account refresh");

        NativeSettingsEntry entry = new NativeSettingsEntry(null, null, null, null);
        entry.updateAccountState(true, true, 0);
        check(entry.actions().stream().anyMatch(a -> "退出登录".equals(a.label())),
            "#32 logged-in official provider exposes logout drawer action");
        entry.updateAccountState(false, null, 0);
        check(entry.actions().stream().noneMatch(a -> "退出登录".equals(a.label()) || "登录账户".equals(a.label())),
            "#32 switching to API key provider removes login/logout drawer actions");
        entry.updateAccountState(true, false, 0);
        check(entry.actions().stream().anyMatch(a -> "登录账户".equals(a.label())),
            "#32 switching back to logged-out official provider shows login drawer action");
        check(entry.actions().stream().noneMatch(a -> "流畅度压测台".equals(a.label())),
            "NativeSettingsEntry omits chaos bench when callback is null");
        NativeSettingsEntry benchEntry = new NativeSettingsEntry(null, null, null, () -> {});
        check(benchEntry.actions().stream().anyMatch(a -> "流畅度压测台".equals(a.label())),
            "NativeSettingsEntry exposes chaos bench when callback is provided (available in release builds too)");

        // #33: "auto" language preference preserved & follows OS locale zh / fallback en
        check("auto".equals(Tr.normalizeStoredPref("auto")), "#33 Tr preserves 'auto' preference");
        check("en".equals(Tr.resolveEffectiveLanguage("auto", Locale.ENGLISH)), "#33 'auto' resolves en under Locale.ENGLISH");
        check("en".equals(Tr.resolveEffectiveLanguage("auto", Locale.JAPANESE)), "#33 'auto' falls back to en under Locale.JAPANESE");
        check("zh".equals(Tr.resolveEffectiveLanguage("auto", Locale.SIMPLIFIED_CHINESE)), "#33 'auto' resolves zh under Locale.SIMPLIFIED_CHINESE");
        check("zh".equals(Tr.resolveEffectiveLanguage("zh", Locale.JAPANESE)), "#33 explicit 'zh' stays zh");
    }

    private static void testBatch02InterruptAndPermContracts() {
        // #1: 按钮文案与动作边界严格一致（why:"card"、unstarted -> 重发；仅真正运行中断 -> 继续）
        LiveStatusModels.LiveSnapshot snap = LiveStatusCodec.decodeSnapshotObj(MiniJson.asObj(MiniJson.parse(
            "{\"interrupted\":["
            + "{\"id\":\"c1\",\"sessionId\":\"s1\",\"text\":\"原文A\",\"why\":\"card\"},"
            + "{\"id\":\"u1\",\"sessionId\":\"s2\",\"text\":\"原文B\",\"why\":\"unstarted\"},"
            + "{\"id\":\"u2\",\"sessionId\":\"s4\",\"text\":\"原文D\",\"started\":false},"
            + "{\"id\":\"m1\",\"sessionId\":\"s3\",\"text\":\"原文C\",\"cause\":\"stop\"},"
            + "{\"id\":\"n1\",\"sessionId\":null,\"text\":\"超长前缀\",\"textCut\":true,\"why\":\"card\","
            + " \"req\":{\"projectId\":\"p-custom\",\"pin\":{\"provider\":\"gemini-key\",\"model\":\"gemini-2.5-pro\",\"effort\":\"high\"}}}"
            + "]}")));
        LiveStatusModels.InterruptedRun rCard = snap.interruptedForSession("s1");
        LiveStatusModels.InterruptedRun rUnst = snap.interruptedForSession("s2");
        LiveStatusModels.InterruptedRun rUnstBool = snap.interruptedForSession("s4");
        LiveStatusModels.InterruptedRun rMid = snap.interruptedForSession("s3");
        LiveStatusModels.InterruptedRun rNew = snap.interruptedForSession("");
        check(!ComposerPermStripView.shouldContinueInterrupted(rCard)
            && "重发".equals(ComposerPermStripView.interruptedActionLabel(rCard)),
            "#1 why:'card' button label & action both resend");
        check(!ComposerPermStripView.shouldContinueInterrupted(rUnst)
            && "重发".equals(ComposerPermStripView.interruptedActionLabel(rUnst))
            && !ComposerPermStripView.shouldContinueInterrupted(rUnstBool)
            && "重发".equals(ComposerPermStripView.interruptedActionLabel(rUnstBool)),
            "#1 why:'unstarted' & started:false button label & action both resend");
        check(ComposerPermStripView.shouldContinueInterrupted(rMid)
            && "继续".equals(ComposerPermStripView.interruptedActionLabel(rMid)),
            "#1 real mid-run interrupt button label & action both continue");

        // #2: 新会话重发恢复项目、模型与截断提示，且下次 sendChat 请求体携带恢复的 projectId 与 pin
        NativeSessionMetaSync.ResendResult resNew = NativeSessionMetaSync.planInterruptedResend(
            "", rNew,
            List.of(new NativeDrawerClient.ProjectItem("p-custom", "CustomProj", "/ws/custom", "")),
            true);
        check(resNew.restoreProject() && "p-custom".equals(resNew.projectId())
            && "/ws/custom".equals(resNew.projectPath()) && "CustomProj".equals(resNew.projectName()),
            "#2 new session resend resolves project metadata");
        check(resNew.restorePin() && "gemini-2.5-pro".equals(resNew.pin().get("model"))
            && "gemini-key".equals(resNew.pin().get("provider")) && "high".equals(resNew.pin().get("effort")),
            "#2 new session resend preserves pin");
        check(resNew.showTextCutNotice(), "#2 new session resend triggers textCut truncation notice");
        @SuppressWarnings("unchecked")
        Map<String, Object> nextSendBody = NativeActionClient.buildChatBody(
            "超长前缀", "idem-1234", "", "", new LinkedHashMap<String, Object>(resNew.pin()), "cid-1", "auto", resNew.projectId());
        check("p-custom".equals(nextSendBody.get("projectId")), "#2 next sendChat body carries restored projectId");
        check(nextSendBody.get("pin") instanceof Map<?, ?> pm && "gemini-2.5-pro".equals(pm.get("model"))
            && "gemini-key".equals(pm.get("provider")), "#2 next sendChat body carries restored pin");

        // 已有会话（如 why:'card'）重发不得覆盖新会话草稿项目/模型
        NativeSessionMetaSync.ResendResult resExisting = NativeSessionMetaSync.planInterruptedResend(
            "s1", rCard, List.of(), false);
        check(!resExisting.restoreProject() && !resExisting.restorePin(),
            "#2 existing session resend does not overwrite draft project/pin");

        // #14: ACP request_permission 提问卡诚实降级（禁提交伪答案，允许仅放行或拒绝）+ 422 错误透传
        LiveStatusModels.PendingPermInfo acpAsk = LiveStatusCodec.decodeSinglePerm("r1", MiniJson.asObj(MiniJson.parse(
            "{\"id\":\"p-acp\",\"tool\":\"ask_question\",\"answersUnsupported\":true,"
            + "\"input\":{\"questions\":[{\"question\":\"选哪个？\",\"options\":[\"A\",\"B\"]}]}}")));
        LiveStatusModels.PendingPermInfo claudeAsk = LiveStatusCodec.decodeSinglePerm("r2", MiniJson.asObj(MiniJson.parse(
            "{\"id\":\"p-claude\",\"tool\":\"AskUserQuestion\",\"answersUnsupported\":false,"
            + "\"input\":{\"questions\":[{\"question\":\"选哪个？\",\"options\":[\"A\",\"B\"]}]}}")));
        check(!PermCardStateHelper.canSubmitAskAnswers(true, null),
            "#14 live==null ask_question must not flash submit_answers before state arrives");
        check(!PermCardStateHelper.canSubmitAskAnswers(true, acpAsk),
            "#14 ACP request_permission ask_question must not allow fake answer submission");
        check(PermCardStateHelper.canSubmitAskAnswers(true, claudeAsk),
            "#14 standard ask_question with answer transport keeps form submission");
        List<String> acpActions = PermCardActionsHelper.actionKindsFor(acpAsk, true, false);
        List<String> claudeActions = PermCardActionsHelper.actionKindsFor(claudeAsk, true, false);
        check(!acpActions.contains("submit_answers") && acpActions.contains("allow_only") && acpActions.contains("deny_toggle"),
            "#14 degraded ACP ask_question offers explicit allow/deny without fake submit_answers: " + acpActions);
        check(claudeActions.contains("submit_answers") && claudeActions.contains("deny_no_answer"),
            "#14 standard ask_question keeps submit_answers & deny_no_answer: " + claudeActions);
        check(!PermCardStateHelper.askDegradedNotice(acpAsk).isEmpty(),
            "#14 degraded ACP ask_question provides explicit user notice");

        NativeActionClient.SimpleResult err422 = NativeActionClient.toSimpleWithServerMessage(
            new DevBridgeClient.FetchResult(false, 422, "{\"ok\":false,\"error\":\"answers_unsupported\",\"message\":\"当前 ACP 权限通道不支持回传提问答案\"}", "/api/perm/answer", "HTTP 422"));
        check(!err422.ok() && err422.statusCode() == 422 && err422.message().contains("不支持回传提问答案"),
            "#14 NativeActionClient surfaces server 422 message clearly");
    }

    private static void testBatch03ChatStreamTasksAndBookmarksContracts() {
        // #16: Hello(resume=false) while holding prior initialSince triggers silent catch-up refresh
        check(ha.chi.neo.ui.shell.NativeChatStreamHelper.shouldRefreshOnHelloReconnect(false, true),
            "#16 non-resume Hello reconnect with initialSince triggers catch-up refresh");
        check(!ha.chi.neo.ui.shell.NativeChatStreamHelper.shouldRefreshOnHelloReconnect(true, true),
            "#16 resume=true Hello does not trigger redundant full refresh");
        check(!ha.chi.neo.ui.shell.NativeChatStreamHelper.shouldRefreshOnHelloReconnect(false, false),
            "#16 initial cold Hello without initialSince does not trigger redundant refresh");

        // #20: Page tasks vs live SSE tasks race guard
        check(ha.chi.neo.ui.shell.NativeWorkspaceController.shouldApplyPageTasks(200L, 150L),
            "#20 newer HTTP page tasks after last SSE task event apply cleanly");
        check(!ha.chi.neo.ui.shell.NativeWorkspaceController.shouldApplyPageTasks(100L, 150L),
            "#20 stale HTTP page tasks fetched before newer SSE task event are ignored");

        // Drawer account label fallback when ProvidersData is null or empty
        check("antigravity".equals(ha.chi.neo.ui.shell.NativeWorkspaceController.resolveDrawerAccountLabel(null, "antigravity", false)),
            "drawer account label falls back to snapshot provider when accountProviders is null");
        check("antigravity".equals(ha.chi.neo.ui.shell.NativeWorkspaceController.resolveDrawerAccountLabel(
                ha.chi.neo.ui.model.SettingsProviderModels.ProvidersData.EMPTY, "antigravity", false)),
            "drawer account label falls back to snapshot provider when accountProviders has empty activeId");
        ha.chi.neo.ui.model.SettingsProviderModels.ProvidersData loadedPv =
            ha.chi.neo.ui.model.SettingsProviderModels.parseProviders(
                "{\"active\":\"antigravity\",\"providers\":[{\"id\":\"antigravity\",\"label\":\"谷歌订阅\",\"labelEn\":\"Google sign-in\"}]}");
        check("谷歌订阅".equals(ha.chi.neo.ui.shell.NativeWorkspaceController.resolveDrawerAccountLabel(loadedPv, "other", false)),
            "drawer account label resolves localized zh provider label");
        check("Google sign-in".equals(ha.chi.neo.ui.shell.NativeWorkspaceController.resolveDrawerAccountLabel(loadedPv, "other", true)),
            "drawer account label resolves localized en provider label");

        // #8: NativeDrawerClient bookmark payload includes nth + SessionAuxCache live alias bind/unbind
        String bmBody = NativeDrawerClient.buildAddBookmarkJson("s1", "live:r1:u0", 0, "user", "同正文", 1);
        Map<String, Object> parsedBm = MiniJson.asObj(MiniJson.parse(bmBody));
        check(MiniJson.numInt(parsedBm, "nth", -1) == 1,
            "#8 NativeDrawerClient.buildAddBookmarkJson serializes nth");

        ha.chi.neo.ui.shell.SessionAuxCache aux = new ha.chi.neo.ui.shell.SessionAuxCache();
        ha.chi.neo.ui.model.DrawerModels.BookmarkItem bm1 = new ha.chi.neo.ui.model.DrawerModels.BookmarkItem(
            "bm-id-1", "s1", "T", "uuid-1", 10L, 0, "user", "同正文", 0L);
        ha.chi.neo.ui.model.DrawerModels.BookmarkItem bm2 = new ha.chi.neo.ui.model.DrawerModels.BookmarkItem(
            "bm-id-2", "s1", "T", "uuid-2", 20L, 0, "user", "同正文", 0L);
        aux.setBookmarks("s1", List.of(bm1, bm2));
        aux.bindBookmarkForMsg("s1", "live:r1:u0", bm1);
        aux.bindBookmarkForMsg("s1", "live:r2:u0", bm2);

        List<ha.chi.neo.ui.model.UiBlock> dupBlocks = List.of(
            new ha.chi.neo.ui.model.MsgFooterBlock("f1", "live:r1:u0", "user", "", "同正文", false),
            new ha.chi.neo.ui.model.MsgFooterBlock("f2", "live:r2:u0", "user", "", "同正文", false)
        );
        ha.chi.neo.ui.model.DrawerModels.BookmarkItem hit1 = aux.resolveBookmarkForMsg("s1", "live:r1:u0", 0, "user", "同正文", dupBlocks);
        ha.chi.neo.ui.model.DrawerModels.BookmarkItem hit2 = aux.resolveBookmarkForMsg("s1", "live:r2:u0", 0, "user", "同正文", dupBlocks);
        check(hit1 != null && "bm-id-1".equals(hit1.id()), "#8 live:r1:u0 resolves exact bm-id-1");
        check(hit2 != null && "bm-id-2".equals(hit2.id()), "#8 live:r2:u0 resolves exact bm-id-2 without cross-matching");

        aux.removeBookmark("s1", "bm-id-1", "live:r1:u0");
        ha.chi.neo.ui.model.DrawerModels.BookmarkItem afterRemove1 = aux.resolveBookmarkForMsg("s1", "live:r1:u0", 0, "user", "同正文", dupBlocks);
        ha.chi.neo.ui.model.DrawerModels.BookmarkItem afterRemove2 = aux.resolveBookmarkForMsg("s1", "live:r2:u0", 0, "user", "同正文", dupBlocks);
        check(afterRemove1 == null, "#8 removing bm-id-1 clears live:r1:u0 even with identical body on live:r2:u0");
        check(afterRemove2 != null && "bm-id-2".equals(afterRemove2.id()), "#8 live:r2:u0 remains bookmarked");
    }

    private static void testBatch05ProjectPathPreviewOfficeContracts() throws IOException {
        // #21: NativeDrawerClient.parseMoveSessionBody parses moved cwd for active session & tree sync
        NativeDrawerClient.MoveResult mvProj = NativeDrawerClient.parseMoveSessionBody(
            200, "{\"ok\":true,\"cwd\":\"/ws/proj-b\"}", "");
        check(mvProj.ok() && "/ws/proj-b".equals(mvProj.cwd()),
            "#21 parseMoveSessionBody extracts target project cwd");
        NativeDrawerClient.MoveResult mvErr = NativeDrawerClient.parseMoveSessionBody(
            400, "{\"error\":\"项目不存在\"}", "HTTP 400");
        check(!mvErr.ok() && "项目不存在".equals(mvErr.error()),
            "#21 parseMoveSessionBody surfaces gateway error");

        // #22: ComposerCompletionController preserves project P browseDir on same-workspace refresh & resets on switch
        try {
            Class<?> ccCls = Class.forName("ha.chi.neo.ui.composer.ComposerCompletionController");
            var ctor = ccCls.getDeclaredConstructor(
                android.widget.EditText.class,
                Class.forName("ha.chi.neo.ui.composer.ComposerCompletionView"),
                ha.chi.neo.ui.composer.ComposerCallbacks.class,
                Class.forName("ha.chi.neo.ui.composer.ComposerCompletionController$Host")
            );
            ctor.setAccessible(true);
            Object cc = ctor.newInstance(null, null, null, null);
            var setWs = ccCls.getDeclaredMethod("setWorkspaceDir", String.class);
            var enterDir = ccCls.getDeclaredMethod("enterDir", String.class);
            var browseField = ccCls.getDeclaredField("browseDir");
            setWs.setAccessible(true);
            enterDir.setAccessible(true);
            browseField.setAccessible(true);
            setWs.invoke(cc, "/ws/proj-p");
            check("/ws/proj-p".equals(browseField.get(cc)), "#22 setWorkspaceDir initializes browseDir to proj-p");
            browseField.set(cc, "/ws/proj-p/sub");
            setWs.invoke(cc, "/ws/proj-p");
            check("/ws/proj-p/sub".equals(browseField.get(cc)),
                "#22 redundant setWorkspaceDir(proj-p) preserves subdirectory browseDir");
            setWs.invoke(cc, "/ws/proj-b");
            check("/ws/proj-b".equals(browseField.get(cc)),
                "#22 moving to proj-b updates browseDir to proj-b");
            var resetDir = ccCls.getDeclaredMethod("resetBrowseDir");
            resetDir.setAccessible(true);
            resetDir.invoke(cc);
            check("".equals(browseField.get(cc)), "#22 resetBrowseDir clears state on session switch");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("ComposerCompletionController reflection failed: " + e, e);
        }

        // #23: Full click chain ToolOutputPathSpanHelper -> LinkClassifier -> parseClassifiedLocal preserves %23/%3F & #L12C3
        String chatLine = "查看 file:///sdcard/dir%20name/a%23b%3Fc.txt#L12C3 和 file:///sdcard/img%231%3Fv2.png";
        List<ha.chi.neo.ui.widgets.ToolOutputPathSpanHelper.Range> ranges =
            ha.chi.neo.ui.widgets.ToolOutputPathSpanHelper.findRanges(chatLine);
        check(ranges.size() == 2, "#23 ToolOutputPathSpanHelper finds both file:// links");
        NativeChatView.LinkAction fileAct = NativeChatView.classifyLinkTarget(ranges.get(0).target());
        check(fileAct.kind() == NativeChatView.LinkKind.LOCAL_FILE, "#23 file link classified as LOCAL_FILE");
        PathTarget finalFile = PathTarget.parseClassifiedLocal(fileAct.target());
        check(finalFile != null && "/sdcard/dir name/a#b?c.txt".equals(finalFile.path()) && finalFile.line() == 12,
            "#23 full chain preserves # and ? and extracts line 12 from #L12C3 without double-stripping");

        NativeChatView.LinkAction imgAct = NativeChatView.classifyLinkTarget(ranges.get(1).target());
        check(imgAct.kind() == NativeChatView.LinkKind.LOCAL_IMAGE, "#23 image link classified as LOCAL_IMAGE");
        PathTarget finalImg = PathTarget.parseClassifiedLocal(imgAct.target());
        check(finalImg != null && "/sdcard/img#1?v2.png".equals(finalImg.path()) && finalImg.kind() == PathTarget.Kind.IMAGE,
            "#23 full image chain preserves # and ?");

        // Double-encoded %2523 -> literal %23 after single decode
        NativeChatView.LinkAction pctAct = NativeChatView.classifyLinkTarget("file:///sdcard/a%2523b.txt");
        PathTarget finalPct = PathTarget.parseClassifiedLocal(pctAct.target());
        check(finalPct != null && "/sdcard/a%23b.txt".equals(finalPct.path()),
            "#23 %2523 decoded once to literal %23");

        // Wave 1 #5 regression check: trailing space in programmatic path still preserved
        PathTarget progSpace = NativeWorkspaceTools.preserveProgrammaticPath(
            "/workspace/report.txt ", PathTarget.parse("/workspace/report.txt ", 0));
        check(progSpace != null && "/workspace/report.txt ".equals(progSpace.path()),
            "#5 programmatic trailing space remains preserved");

        // #24: PathSaveAsStore survives same-process Activity recreation and flags lost state on process kill
        PathSaveAsStore.Resolution sameProc = PathSaveAsStore.resolveOnActivityResult(
            android.app.Activity.RESULT_OK, true, "/ws/export.zip", "", "");
        check(sameProc.outcome() == PathSaveAsStore.Outcome.READY && "/ws/export.zip".equals(sameProc.sourcePath()),
            "#24 static pending slot recovers sourcePath after same-process Activity rebuild");
        PathSaveAsStore.Resolution bundleOnly = PathSaveAsStore.resolveOnActivityResult(
            android.app.Activity.RESULT_OK, true, "", "/ws/export-bundle.zip", "");
        check(bundleOnly.outcome() == PathSaveAsStore.Outcome.READY && "/ws/export-bundle.zip".equals(bundleOnly.sourcePath()),
            "#24 Bundle onSaveInstanceState recovers sourcePath");
        PathSaveAsStore.Resolution procKillPrefs = PathSaveAsStore.resolveOnActivityResult(
            android.app.Activity.RESULT_OK, true, "", "", "/ws/export-prefs.zip");
        check(procKillPrefs.outcome() == PathSaveAsStore.Outcome.READY && "/ws/export-prefs.zip".equals(procKillPrefs.sourcePath()),
            "#24 persisted prefs recovers sourcePath after process kill");
        PathSaveAsStore.Resolution trailingSpace = PathSaveAsStore.resolveOnActivityResult(
            android.app.Activity.RESULT_OK, true, "/ws/report.txt ", "", "");
        check(trailingSpace.outcome() == PathSaveAsStore.Outcome.READY && "/ws/report.txt ".equals(trailingSpace.sourcePath()),
            "#24+#5 PathSaveAsStore preserves trailing space in sourcePath");
        PathSaveAsStore.savePendingForTest("/ws/trail.txt ");
        PathSaveAsStore.Resolution memTrailing = PathSaveAsStore.resolveOnActivityResult(
            android.app.Activity.RESULT_OK, true, PathSaveAsStore.peekMemPendingForTest(), "", "");
        PathSaveAsStore.savePendingForTest("");
        check(memTrailing.outcome() == PathSaveAsStore.Outcome.READY && "/ws/trail.txt ".equals(memTrailing.sourcePath()),
            "#24+#5 savePending preserves trailing space without trimming");
        check("/ws/surf.txt ".equals(NativeSaveAsHelper.normalizeSourcePath("/ws/surf.txt ")),
            "#24+#5 NativeSaveAsHelper.normalizeSourcePath preserves trailing space");
        PathSaveAsStore.Resolution procKillLost = PathSaveAsStore.resolveOnActivityResult(
            android.app.Activity.RESULT_OK, true, "", "", "");
        check(procKillLost.outcome() == PathSaveAsStore.Outcome.STATE_LOST,
            "#24 empty state on RESULT_OK with URI reports STATE_LOST (never silent swallow)");
        PathSaveAsStore.Resolution cancelled = PathSaveAsStore.resolveOnActivityResult(
            android.app.Activity.RESULT_CANCELED, false, "", "", "");
        check(cancelled.outcome() == PathSaveAsStore.Outcome.CANCELLED,
            "#24 RESULT_CANCELED resolves CANCELLED");

        // Virtual origin preview sandbox, M-2 approval, proxy rewrite, WebRTC freeze stub & BrowserWebViewHelper security
        testVirtualOriginPreviewSandboxContracts();

        // #26: DocumentToolPanel.LayoutState keeps pdfMode=true on conversion failure so Retry re-POSTs /api/office/pdf
        DocumentToolPanel.LayoutState docState = new DocumentToolPanel.LayoutState(false);
        check(!docState.isPdfMode() && docState.open() == DocumentToolPanel.LayoutAction.OPEN_WEB,
            "#26 DOCX starts in web layout");
        check(docState.toggleLayout() == DocumentToolPanel.LayoutAction.CONVERT_PDF && docState.isPdfMode(),
            "#26 tapping original layout sets pdfMode=true and requests CONVERT_PDF");
        check(docState.onConvertResult(false, "") == null && docState.isPdfMode() && docState.isRetryVisible(),
            "#26 conversion failure keeps pdfMode=true and shows retry");
        check(docState.open() == DocumentToolPanel.LayoutAction.CONVERT_PDF,
            "#26 tapping retry while pdfMode=true dispatches second POST /api/office/pdf (not GET web layout)");
        check(docState.onConvertResult(true, "/api/office/pdf?path=x&k=1") == DocumentToolPanel.LayoutAction.OPEN_PDF
                && docState.isPdfMode() && !docState.isRetryVisible(),
            "#26 second conversion success opens converted PDF");
        check(docState.toggleLayout() == DocumentToolPanel.LayoutAction.OPEN_WEB && !docState.isPdfMode(),
            "#26 toggling back to web layout opens web view");
    }

    private static void testRedTeamBetaContracts() throws IOException {
        // RT-B01: All 15 OFFICE formats start in pdfMode=true with nativePdf=false -> CONVERT_PDF first & on retry
        DocumentToolPanel.LayoutState officeState = new DocumentToolPanel.LayoutState(false, true);
        check(officeState.isPdfMode() && officeState.open() == DocumentToolPanel.LayoutAction.CONVERT_PDF,
            "RT-B01 OFFICE LayoutState(false, true) requests CONVERT_PDF before opening");
        check(officeState.onConvertResult(false, "") == null && officeState.isRetryVisible()
                && officeState.open() == DocumentToolPanel.LayoutAction.CONVERT_PDF,
            "RT-B01 OFFICE failed conversion keeps retrying CONVERT_PDF");
        check(officeState.onConvertResult(true, "/api/office/pdf?path=x&k=0123456789abcdef0123")
                == DocumentToolPanel.LayoutAction.OPEN_PDF,
            "RT-B01 OFFICE conversion success opens converted PDF");
        officeState.onOpenFailed();
        check(officeState.converted().isEmpty() && officeState.open() == DocumentToolPanel.LayoutAction.CONVERT_PDF,
            "RT-B01 OFFICE open failure clears converted path and retries CONVERT_PDF");
        DocumentToolPanel.LayoutState pdfState = new DocumentToolPanel.LayoutState(true, true);
        check(pdfState.open() == DocumentToolPanel.LayoutAction.OPEN_PDF,
            "RT-B01 native PDF opens directly");
        pdfState.onOpenFailed();
        check(pdfState.open() == DocumentToolPanel.LayoutAction.OPEN_PDF,
            "RT-B01 native PDF stays OPEN_PDF on retry");

        // RT-B02: deleteIfEmpty only deletes size==0; tryBegin guard; writeOnSuccess no pre-truncation
        check(!NativeSaveAsHelper.deleteIfEmpty(null, null), "RT-B02 null resolver/uri never deletes");
        AtomicInteger deleteCalls = new AtomicInteger();
        check(!NativeSaveAsHelper.deleteIfEmptyCore(() -> 1024L, () -> { deleteCalls.incrementAndGet(); return true; })
                && deleteCalls.get() == 0,
            "RT-B02 non-empty file (size=1024) never deleted");
        check(!NativeSaveAsHelper.deleteIfEmptyCore(() -> -1L, () -> { deleteCalls.incrementAndGet(); return true; })
                && deleteCalls.get() == 0,
            "RT-B02 unknown/null size (-1) never deleted");
        check(!NativeSaveAsHelper.deleteIfEmptyCore(() -> { throw new LinkageError("stub"); },
                () -> { deleteCalls.incrementAndGet(); return true; }) && deleteCalls.get() == 0,
            "RT-B02 LinkageError/query failure safely returns false without deleting");
        check(NativeSaveAsHelper.deleteIfEmptyCore(() -> 0L, () -> { deleteCalls.incrementAndGet(); return true; })
                && deleteCalls.get() == 1,
            "RT-B02 verified empty file (size==0) is deleted");

        check(PathSaveAsStore.canBeginPending("", false), "RT-B02 empty memPendingPath can begin");
        check(!PathSaveAsStore.canBeginPending("/ws/first.txt", true), "RT-B02 active live owner blocks concurrent SaveAs");
        check(PathSaveAsStore.canBeginPending("/ws/first.txt", false), "RT-B02 destroyed owner does not deadlock next SaveAs");

        AtomicBoolean openedStream = new AtomicBoolean(false);
        boolean failedGateway = false;
        try {
            NativePathRouteHelper.writeOnSuccess(500, new ByteArrayInputStream(new byte[0]), () -> {
                openedStream.set(true);
                return new ByteArrayOutputStream();
            });
        } catch (IOException expected) {
            failedGateway = true;
        }
        check(failedGateway && !openedStream.get(),
            "RT-B02 NativePathRouteHelper never opens/truncates destination stream when gateway fails");
        ByteArrayOutputStream written = new ByteArrayOutputStream();
        NativePathRouteHelper.writeOnSuccess(200, new ByteArrayInputStream("ok".getBytes(StandardCharsets.UTF_8)), () -> written);
        check("ok".equals(written.toString(StandardCharsets.UTF_8)),
            "RT-B02 NativePathRouteHelper writes stream on HTTP 200");

        // RT-B03 (NativeWorkspaceTools.closeThenCore state machine) migrated to ui/shell/LeavePageBehaviorTest (R-152).

        // RT-B04: LinkClassifier end-to-end preserves #, ?, trailing space, %3A12, existing :12 files & P1VisualFixes URL suffixes
        NativeChatView.LinkAction specialLink = NativeChatView.classifyLinkTarget("/workspace/a #1?b .txt ");
        check(specialLink.kind() == NativeChatView.LinkKind.LOCAL_FILE
                && "/workspace/a #1?b .txt ".equals(specialLink.target()),
            "RT-B04 LinkClassifier preserves #, ? and trailing space in raw local path");
        NativeChatView.LinkAction hashLink = NativeChatView.classifyLinkTarget("/workspace/a#1.txt");
        check(hashLink.kind() == NativeChatView.LinkKind.LOCAL_FILE && "/workspace/a#1.txt".equals(hashLink.target()),
            "RT-B04 LinkClassifier preserves literal # in filename");
        NativeChatView.LinkAction qLink = NativeChatView.classifyLinkTarget("/workspace/a?b.txt");
        check(qLink.kind() == NativeChatView.LinkKind.LOCAL_FILE && "/workspace/a?b.txt".equals(qLink.target()),
            "RT-B04 LinkClassifier preserves literal ? in filename");
        NativeChatView.LinkAction pctColon = NativeChatView.classifyLinkTarget("file:///workspace/time%3A12");
        check(pctColon.kind() == NativeChatView.LinkKind.LOCAL_FILE && "/workspace/time:12".equals(pctColon.target()),
            "RT-B04 LinkClassifier preserves decoded %3A12 without line stripping");
        NativeChatView.LinkAction pngParam = NativeChatView.classifyLinkTarget("/path/a.PNG?t=123#frag");
        check(pngParam.kind() == NativeChatView.LinkKind.LOCAL_IMAGE && "/path/a.PNG".equals(pngParam.target()),
            "RT-B04 LinkClassifier preserves P1VisualFixes image query/fragment stripping");
        NativeChatView.LinkAction pySection = NativeChatView.classifyLinkTarget("/path/bili_upload.py?raw=1#section");
        check(pySection.kind() == NativeChatView.LinkKind.LOCAL_FILE && "/path/bili_upload.py".equals(pySection.target()),
            "RT-B04 LinkClassifier preserves P1VisualFixes script ?raw=1#section");
        NativeChatView.LinkAction pyLine = NativeChatView.classifyLinkTarget("/path/bili_upload.py?raw=1#L10");
        check(pyLine.kind() == NativeChatView.LinkKind.LOCAL_FILE && "/path/bili_upload.py:10".equals(pyLine.target()),
            "RT-B04 LinkClassifier preserves P1VisualFixes script ?raw=1#L10");

        Path tmpDir = Files.createTempDirectory("rt-b04-colon-");
        try {
            Path colonFile = Files.createFile(tmpDir.resolve("log:12"));
            NativeChatView.LinkAction existingColon = NativeChatView.classifyLinkTarget(colonFile.toAbsolutePath().toString());
            check(existingColon.kind() == NativeChatView.LinkKind.LOCAL_FILE
                    && colonFile.toAbsolutePath().toString().equals(existingColon.target()),
                "RT-B04 existing disk file ending with :12 is not stripped by LinkClassifier");
        } finally {
            try (var s = Files.list(tmpDir)) {
                for (Path p : s.toList()) Files.deleteIfExists(p);
            }
            Files.deleteIfExists(tmpDir);
        }

        // RT-B05: Tr pre-init lock
        Locale prevLoc = Locale.getDefault();
        try {
            Tr.initUiPrefsForTest(null);
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE);
            String beforeInit = Tr.lang();
            check("zh".equals(beforeInit), "RT-B05 Tr.lang() before init uses OS locale zh");
            Map<String, Object> trBacking = new LinkedHashMap<>();
            trBacking.put("lang", "en");
            Tr.initUiPrefsForTest(fakeSharedPrefs(trBacking));
            check("en".equals(Tr.lang()), "RT-B05 Tr.lang() after init reads persisted en instead of locking empty pref");

            // EN <-> ZH live switching regression for account menu & copy toast using real java-en.json
            String repoRoot = System.getProperty("repo.root", ".");
            Map<String, Object> rawEn = MiniJson.asObj(MiniJson.parse(
                Files.readString(Path.of(repoRoot, "android", "assets", "i18n", "java-en.json"), StandardCharsets.UTF_8)));
            Map<String, String> enDict = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : rawEn.entrySet()) {
                if (e.getValue() instanceof String sv) enDict.put(e.getKey(), sv);
            }
            Tr.initDictsForTest(Map.of("en", enDict));

            // 1) Started in EN: every account menu label, updSmall, and copy toast is English
            NativeSettingsEntry langEntry = new NativeSettingsEntry(null, null, null, () -> {});
            langEntry.updateAccountState(true, true, 3);
            List<DrawerAccountPopover.Action> enActs = langEntry.actions();
            List<String> enLabels = enActs.stream().map(DrawerAccountPopover.Action::label).toList();
            check(enLabels.equals(List.of(
                    "Settings", "Avatar & nickname", "Switch provider / account", "Usage",
                    "Updates", "Report on GitHub", "Sign out", "Smoothness benchmark")),
                "EN account menu labels fully localized: " + enLabels);
            check("3 update(s) available".equals(enActs.get(4).small()),
                "EN update badge localized: " + enActs.get(4).small());
            check(UiCopy.navSettings().equals(enActs.get(0).label()) && UiCopy.navUsage().equals(enActs.get(3).label()),
                "EN account menu shares UiCopy nav SSoT");
            langEntry.updateAccountState(true, false, 0);
            check("Sign in".equals(langEntry.actions().get(6).label()), "EN logged-out action is Sign in");
            check("Copied".equals(UiCopy.copied())
                    && "Copied".equals(UiCopy.copied(null))
                    && "Copied".equals(UiCopy.copied("   "))
                    && "Copied Message text".equals(UiCopy.copied(NativeTheme.t("消息正文")))
                    && "Copied mermaid".equals(UiCopy.copied("mermaid"))
                    && "Copied Main.java".equals(UiCopy.copied("Main.java")),
                "EN UiCopy.copied formats empty/null/localized/filename labels cleanly");
            check("Compress failed: HTTP 500".equals(NativeTheme.f("{0}失败：{1}", NativeTheme.t("压缩"), "HTTP 500"))
                    && "Extract failed: EOF".equals(NativeTheme.f("{0}失败：{1}", NativeTheme.t("解压"), "EOF")),
                "EN archive failure toast uses ASCII colon without Chinese punctuation");
            ToolEntry readStep = new ToolEntry("t-1", "tool", "Read", "/ws/Main.java", "", "", "done");
            String stepKeyEn = ToolStepContentFormatter.stepHeadCacheKey(readStep, "/ws", "shise", 1, 2, false);

            // 2) Switch EN -> ZH: immediate synchronous rebuild has zero English leftovers
            NativeHostBridge.setLang("zh");
            langEntry.updateAccountState(true, true, 3);
            List<DrawerAccountPopover.Action> zhActs = langEntry.actions();
            List<String> zhLabels = zhActs.stream().map(DrawerAccountPopover.Action::label).toList();
            check(zhLabels.equals(List.of(
                    "设置", "头像与昵称", "切换接口 / 账户", "用量",
                    "更新", "到 GitHub 反馈", "退出登录", "流畅度压测台")),
                "EN->ZH switch resets every account menu label to Chinese with zero English leftovers: " + zhLabels);
            check("有 3 项可更新".equals(zhActs.get(4).small()),
                "EN->ZH switch resets update badge to Chinese: " + zhActs.get(4).small());
            check("已复制".equals(UiCopy.copied())
                    && "已复制".equals(UiCopy.copied(null))
                    && "已复制".equals(UiCopy.copied("  "))
                    && "已复制 消息正文".equals(UiCopy.copied(NativeTheme.t("消息正文")))
                    && "已复制 Main.java".equals(UiCopy.copied("Main.java")),
                "ZH UiCopy.copied formats empty/null/localized/filename labels cleanly");
            check("压缩失败：HTTP 500".equals(NativeTheme.f("{0}失败：{1}", NativeTheme.t("压缩"), "HTTP 500"))
                    && "解压失败：EOF".equals(NativeTheme.f("{0}失败：{1}", NativeTheme.t("解压"), "EOF")),
                "ZH archive failure toast formats cleanly");
            String stepKeyZh = ToolStepContentFormatter.stepHeadCacheKey(readStep, "/ws", "shise", 1, 2, false);
            check(stepKeyEn != null && stepKeyZh != null && !stepKeyEn.equals(stepKeyZh),
                "ToolStepContentFormatter.stepHeadCacheKey invalidates across EN->ZH language switch");

            // 3) Switch ZH -> EN: immediate rebuild flips back to English
            NativeHostBridge.setLang("en");
            List<DrawerAccountPopover.Action> enAgain = langEntry.actions();
            check("Settings".equals(enAgain.get(0).label())
                    && "Usage".equals(enAgain.get(3).label())
                    && "3 update(s) available".equals(enAgain.get(4).small())
                    && "Sign out".equals(enAgain.get(6).label()),
                "ZH->EN switch immediately restores English menu labels and update badge");
            check(stepKeyEn.equals(ToolStepContentFormatter.stepHeadCacheKey(readStep, "/ws", "shise", 1, 2, false)),
                "ToolStepContentFormatter.stepHeadCacheKey returns to EN key on ZH->EN switch");
        } finally {
            Tr.initDictsForTest(null);
            Tr.initUiPrefsForTest(null);
            Locale.setDefault(prevLoc);
        }

        // RT-B08: oversized draft eviction via UiPrefsCodec
        String overJson = "{\"at\":2,\"text\":\"" + "\\\"".repeat(1024 * 1024) + "\"}";
        Map<String, String> mergedEvict = UiPrefsCodec.mergeDraftUpdate(
            Map.of("cc.draft:/w/big.json", "{\"at\":1,\"text\":\"old-v1\"}"),
            "cc.draft:/w/big.json", overJson, 16);
        check(!mergedEvict.containsKey("cc.draft:/w/big.json"),
            "RT-B08 mergeDraftUpdate evicts stale v1 when new draft exceeds 1.5 MiB JSON cap");

        // R2B-03: LinkAction exactPath + line preserves %3A12 & #L5 without secondary :line stripping
        NativeChatView.LinkAction pctColonAct = NativeChatView.classifyLinkTarget("file:///workspace/time%3A12");
        check("/workspace/time:12".equals(pctColonAct.target()) && "/workspace/time:12".equals(pctColonAct.exactPath())
                && pctColonAct.line() == 0,
            "R2B-03 LinkAction preserves exactPath=/workspace/time:12 line=0");
        PathTarget toolsColon = NativeWorkspaceTools.resolveClassifiedLocal(pctColonAct);
        PathTarget fallbackColon = NativePathRouteHelper.resolveLocalFallback(pctColonAct);
        check(toolsColon != null && "/workspace/time:12".equals(toolsColon.path()) && toolsColon.line() == 0
                && fallbackColon != null && "/workspace/time:12".equals(fallbackColon.path()) && fallbackColon.line() == 0,
            "R2B-03 resolveClassifiedLocal & resolveLocalFallback do not strip :12 from time:12");

        Path tmpColonDir = Files.createTempDirectory("r2b03-colon-");
        try {
            Path time12File = Files.createFile(tmpColonDir.resolve("time:12"));
            String uriWithLine = "file://" + tmpColonDir.toAbsolutePath() + "/time%3A12#L5";
            NativeChatView.LinkAction pctLineAct = NativeChatView.classifyLinkTarget(uriWithLine);
            check((time12File.toAbsolutePath() + ":5").equals(pctLineAct.target())
                    && time12File.toAbsolutePath().toString().equals(pctLineAct.exactPath()) && pctLineAct.line() == 5,
                "R2B-03 LinkAction keeps compatible target():5 while preserving exactPath and line=5");
            PathTarget toolsColonLine = NativeWorkspaceTools.resolveClassifiedLocal(pctLineAct);
            PathTarget fallbackColonLine = NativePathRouteHelper.resolveLocalFallback(pctLineAct);
            check(toolsColonLine != null && time12File.toAbsolutePath().toString().equals(toolsColonLine.path())
                    && toolsColonLine.line() == 5
                    && fallbackColonLine != null && time12File.toAbsolutePath().toString().equals(fallbackColonLine.path())
                    && fallbackColonLine.line() == 5,
                "R2B-03 existing disk time:12#L5 preserves filename and line=5");
        } finally {
            try (var s = Files.list(tmpColonDir)) { for (Path p : s.toList()) Files.deleteIfExists(p); }
            Files.deleteIfExists(tmpColonDir);
        }
        NativeChatView.LinkAction legacy2Arg = new NativeChatView.LinkAction(
            NativeChatView.LinkKind.LOCAL_FILE, "/path/bili_upload.py:10");
        PathTarget legacyResolved = NativeWorkspaceTools.resolveClassifiedLocal(legacy2Arg);
        check(legacyResolved != null && "/path/bili_upload.py".equals(legacyResolved.path()) && legacyResolved.line() == 10,
            "R2B-03 2-arg LinkAction compatibility still extracts :10");

        // R2B-04: NativeWorkspaceTools.resolveOpenPath uses parseBareLocal when !File.exists()
        for (String raw : List.of("/workspace/a #1?b .txt ", "/workspace/a#1.txt", "/workspace/a?b.txt")) {
            PathTarget pt = NativeWorkspaceTools.resolveOpenPath(raw, 0);
            check(pt != null && raw.equals(pt.path()) && pt.line() == 0,
                "R2B-04 resolveOpenPath preserves bare path without #/? truncation: " + raw);
        }
        PathTarget openUrlQuery = NativeWorkspaceTools.resolveOpenPath("/workspace/a.png?v=1.2", 0);
        check(openUrlQuery != null && "/workspace/a.png".equals(openUrlQuery.path())
                && openUrlQuery.kind() == PathTarget.Kind.IMAGE,
            "R2B-04 resolveOpenPath strips URL ?v=1.2 on non-existent path");
        PathTarget openExplicitLine = NativeWorkspaceTools.resolveOpenPath("/workspace/a#1.txt", 7);
        check(openExplicitLine != null && "/workspace/a#1.txt".equals(openExplicitLine.path()) && openExplicitLine.line() == 7,
            "R2B-04 resolveOpenPath preserves literal # with explicitLine>0");

        // R2B-09: PathSaveAsStore whitespace-only rejection + runGuardedSaveAs finally lock release
        check(PathSaveAsStore.canBeginPending("   ", true),
            "R2B-09 canBeginPending treats whitespace-only memPath as empty/non-blocking");
        PathSaveAsStore.savePendingForTest("   ");
        check(PathSaveAsStore.peekMemPendingForTest().isEmpty(),
            "R2B-09 savePendingForTest rejects whitespace-only path");
        AtomicInteger guardClears = new AtomicInteger();
        check(!NativeSurfaceCoordinator.runGuardedSaveAs(() -> true, () -> false, guardClears::incrementAndGet)
                && guardClears.get() == 1,
            "R2B-09 runGuardedSaveAs clears pending lock when launch returns false");
        guardClears.set(0);
        boolean threwLaunch = false;
        try {
            NativeSurfaceCoordinator.runGuardedSaveAs(() -> true,
                () -> { throw new IllegalArgumentException("bad rom picker"); }, guardClears::incrementAndGet);
        } catch (IllegalArgumentException expected) {
            threwLaunch = true;
        }
        check(threwLaunch && guardClears.get() == 1,
            "R2B-09 runGuardedSaveAs releases pending lock in finally on unexpected RuntimeException");

        // R2B-10: cleanupFailedDestinationCore deletes startedEmpty partial file, preserves pre-existing non-empty file
        AtomicInteger partialDel = new AtomicInteger();
        check(NativeSaveAsHelper.cleanupFailedDestinationCore(true, () -> 28L, () -> { partialDel.incrementAndGet(); return true; })
                && partialDel.get() == 1,
            "R2B-10 cleanupFailedDestinationCore deletes brand-new file with partial bytes when startedEmpty=true");
        AtomicInteger existingDel = new AtomicInteger();
        check(!NativeSaveAsHelper.cleanupFailedDestinationCore(false, () -> 1024L, () -> { existingDel.incrementAndGet(); return true; })
                && existingDel.get() == 0,
            "R2B-10 cleanupFailedDestinationCore preserves non-empty existing file when startedEmpty=false");
        AtomicInteger emptyExistingDel = new AtomicInteger();
        check(NativeSaveAsHelper.cleanupFailedDestinationCore(false, () -> 0L, () -> { emptyExistingDel.incrementAndGet(); return true; })
                && emptyExistingDel.get() == 1,
            "R2B-10 cleanupFailedDestinationCore deletes 0-byte file when startedEmpty=false");
        check(NativeSaveAsHelper.querySize(null, null) == -1L,
            "R2B-10 querySize(null, null) returns -1L safely");
    }

    private static void testRealDeviceRt3Regressions() {
        // RT3-3: NativeChatChrome never overwrites non-chat page header subtitle or unhides context bar
        check(NativeChatChrome.shouldSyncChatSubtitle("", true),
            "RT3-3 chat surface with chromeState syncs chat subtitle on theme update");
        check(NativeChatChrome.shouldSyncChatSubtitle(null, true),
            "RT3-3 null pageOverrideId with chromeState syncs chat subtitle");
        check(!NativeChatChrome.shouldSyncChatSubtitle("ext", true),
            "RT3-3 active pageOverrideId blocks chat subtitle overwrite on theme update");
        check(!NativeChatChrome.shouldSyncChatSubtitle("", false),
            "RT3-3 missing chromeState skips syncSubtitle");
    }

    private static void testBatch06Contracts() {
        // #28: NativeDrawerClient.parseBatchTrashBody preserves done/failed/busy and fails closed on bad payload
        NativeDrawerClient.BatchTrashResult partial = NativeDrawerClient.parseBatchTrashBody(
            200, "{\"ok\":true,\"done\":[\"B\"],\"failed\":[\"A\",\"C\"],\"busy\":[\"A\"]}", "");
        check(partial.ok() && partial.done().equals(List.of("B"))
                && partial.failed().equals(List.of("A", "C"))
                && partial.busy().equals(List.of("A")) && partial.goneCount() == 1,
            "#28 parseBatchTrashBody preserves done/failed/busy and computes goneCount");
        NativeDrawerClient.BatchTrashResult legacyNoBusy = NativeDrawerClient.parseBatchTrashBody(
            200, "{\"ok\":true,\"done\":[\"B\"],\"failed\":[\"A\"]}", "");
        check(legacyNoBusy.ok() && legacyNoBusy.busyCount() == 1 && legacyNoBusy.goneCount() == 0,
            "#28 parseBatchTrashBody falls back to busy=failed when older gateway omits busy");
        NativeDrawerClient.BatchTrashResult badJson = NativeDrawerClient.parseBatchTrashBody(200, "not-json", "");
        check(!badJson.ok() && !badJson.error().isEmpty(),
            "#28 parseBatchTrashBody fails closed on malformed JSON");
        NativeDrawerClient.BatchTrashResult httpErr = NativeDrawerClient.parseBatchTrashBody(
            500, "{\"ok\":false,\"message\":\"disk full\"}", "HTTP 500");
        check(!httpErr.ok() && "disk full".equals(httpErr.error()),
            "#28 parseBatchTrashBody propagates server error message on non-2xx");

        // #36: TerminalPane copy cap raised to 120k and truncation toasts never falsely say "已复制全部"
        check(TerminalPane.maxCopyChars() >= 120_000,
            "#36 TerminalPane.maxCopyChars allows 12,001+ chars without dropping prefix");
        check("已复制全部".equals(TerminalPane.copyToastMessage(false, false, false)),
            "#36 uncut full copy reports 已复制全部");
        check("已复制最后 3000 行".equals(TerminalPane.copyToastMessage(false, true, false)),
            "#36 line-cut full copy reports 已复制最后 3000 行");
        String fullCharCut = TerminalPane.copyToastMessage(false, false, true);
        check(!fullCharCut.equals("已复制全部") && fullCharCut.contains("末尾"),
            "#36 char-cut full copy explicitly warns trailing truncation: " + fullCharCut);
        check("已复制选中内容".equals(TerminalPane.copyToastMessage(true, false, false)),
            "#36 uncut selection copy reports 已复制选中内容");
        String selCharCut = TerminalPane.copyToastMessage(true, false, true);
        check(!selCharCut.equals("已复制选中内容") && selCharCut.contains("截断"),
            "#36 char-cut selection copy explicitly warns truncation: " + selCharCut);
    }

    private static void testSurfaceWarmStandbyAndLocalFontContracts() {
        // Accent reset contract: explicit "" removes stale accent from cc.ui while null leaves saved cc.ui intact
        String savedWithAccent = "{\"accent\":\"#4285f4\",\"extImg\":true,\"navPins\":[\"sessions\"]}";
        Map<String, Object> clearedUi = MiniJson.asObj(MiniJson.parse(
            UiPrefsCodec.mergeUiJsonWithAccent(savedWithAccent, "")));
        check(!clearedUi.containsKey("accent") && MiniJson.bool(clearedUi, "extImg", false),
            "mergeUiJsonWithAccent removes stale accent on explicit empty string while preserving sibling keys");
        Map<String, Object> preservedUi = MiniJson.asObj(MiniJson.parse(
            UiPrefsCodec.mergeUiJsonWithAccent(savedWithAccent, null)));
        check("#4285f4".equals(MiniJson.str(preservedUi, "accent", ""))
                && MiniJson.bool(preservedUi, "extImg", false),
            "mergeUiJsonWithAccent keeps saved accent unchanged when KEY_ACCENT is null (never set)");
        Map<String, Object> updatedUi = MiniJson.asObj(MiniJson.parse(
            UiPrefsCodec.mergeUiJsonWithAccent(savedWithAccent, "#D23A2F")));
        check("#d23a2f".equals(MiniJson.str(updatedUi, "accent", ""))
                && MiniJson.bool(updatedUi, "extImg", false),
            "mergeUiJsonWithAccent normalizes valid hex accent to lowercase");
        Map<String, Object> invalidAccentUi = MiniJson.asObj(MiniJson.parse(
            UiPrefsCodec.mergeUiJsonWithAccent(savedWithAccent, "not-a-color")));
        check("#4285f4".equals(MiniJson.str(invalidAccentUi, "accent", "")),
            "mergeUiJsonWithAccent ignores non-empty malformed accent without wiping saved accent");
        Map<String, Object> malformedSavedUi = MiniJson.asObj(MiniJson.parse(
            UiPrefsCodec.mergeUiJsonWithAccent("not-json", "")));
        check(malformedSavedUi.isEmpty(),
            "mergeUiJsonWithAccent falls back to empty object on malformed saved cc.ui");
    }

    private static void testUsageSegmentedBarCompactContracts() {
        try {
            check(FormControlsKit.SegmentedBar.class.getMethod("setCompact", boolean.class) != null,
                "FormControlsKit.SegmentedBar exposes public setCompact(boolean)");
        } catch (NoSuchMethodException e) {
            throw new AssertionError("FormControlsKit.SegmentedBar missing public setCompact(boolean)", e);
        }
    }

    private static void testPopupImeAndSettingsRootContracts() {
        check(ha.chi.neo.ui.settings.NativeSettingsOverlay.resolveInitialCategory("", false, "general") == null
                && "general".equals(ha.chi.neo.ui.settings.NativeSettingsOverlay.resolveInitialCategory("", true, null))
                && "provider".equals(ha.chi.neo.ui.settings.NativeSettingsOverlay.resolveInitialCategory("provider", false, "general")),
            "NativeSettingsOverlay.resolveInitialCategory resolves phone root, wide default, and deep links");
    }

    private static void testGoldenDialogBoundedMeasureAndTroubleShareContracts() {
        // Wide-screen BoundedCard must honor fixed LayoutParams.height (e.g. 1dp divider) instead of measuring raw View with AT_MOST(cap)
        check(FormControlsKit.GoldenDialog.resolveBoundedChildHeightCap(1860, 0, 3) == 3,
            "GoldenDialog divider fixed height=3px must not expand to cap=1860px");
        check(FormControlsKit.GoldenDialog.resolveBoundedChildHeightCap(1860, 0, -2) == 1860,
            "GoldenDialog WRAP_CONTENT child receives full cap=1860px");
        check(FormControlsKit.GoldenDialog.resolveBoundedChildHeightCap(1860, 20, -1) == 1840,
            "GoldenDialog MATCH_PARENT child deducts vertical margins from cap");
        check(FormControlsKit.GoldenDialog.resolveBoundedChildHeightCap(10, 0, 48) == 10,
            "GoldenDialog clamps fixed child height to available cap");

        // Short scroll body wraps tightly; tall scroll body clamps to remaining space; setBodyView fills remaining golden-ratio height
        int cap = 1860, chrome = 280;
        check(FormControlsKit.GoldenDialog.computeWideBodyHeightPx(cap, chrome, 420, false) == 420,
            "GoldenDialog short confirm body wraps to 420px instead of full cap");
        check(FormControlsKit.GoldenDialog.computeWideBodyHeightPx(cap, chrome, 2400, false) == 1580,
            "GoldenDialog tall scroll body clamps to rem=cap-chrome=1580px");
        check(FormControlsKit.GoldenDialog.computeWideBodyHeightPx(cap, chrome, 1, true) == 1580,
            "GoldenDialog setBodyView picker fills full rem=1580px on wide screens");

        // Compact centered-card mode on narrow phones vs unchanged full-screen mode for non-compact forms/pickers
        check(FormControlsKit.GoldenDialog.shouldUseCardMode(1080, 3.0f, true),
            "GoldenDialog compact=true uses centered card mode on 360dp narrow phone");
        check(!FormControlsKit.GoldenDialog.shouldUseCardMode(1080, 3.0f, false),
            "GoldenDialog compact=false keeps full-screen mode on 360dp narrow phone");
        check(FormControlsKit.GoldenDialog.shouldUseCardMode(1082, 2.625f, true)
                && !FormControlsKit.GoldenDialog.shouldUseCardMode(1082, 2.625f, false),
            "GoldenDialog separates compact vs full-screen mode on 412dp phone");
        check(FormControlsKit.GoldenDialog.shouldUseCardMode(1360, 2.0f, false)
                && FormControlsKit.GoldenDialog.shouldUseCardMode(1360, 2.0f, true),
            "GoldenDialog always uses card mode on >= 680dp wide screens");

        // Card width sizing: narrow compact deducts 32dp margins & clamps min 280dp; wide keeps min 320dp
        check(FormControlsKit.GoldenDialog.computeCardWidthPx(1080, 3.0f, 420, true) == 984,
            "GoldenDialog compact width on 360dp@3x phone = 1080 - 96 = 984px (328dp)");
        check(FormControlsKit.GoldenDialog.computeCardWidthPx(1080, 3.0f, 200, true) == 840,
            "GoldenDialog compact width on 360dp@3x phone enforces 280dp floor (840px)");
        check(FormControlsKit.GoldenDialog.computeCardWidthPx(1440, 2.0f, 420, true) == 840,
            "GoldenDialog compact width on 720dp@2x wide screen caps at maxWidthDp=420 (840px)");
        check(FormControlsKit.GoldenDialog.computeCardWidthPx(1440, 2.0f, 560, false) == 1120,
            "GoldenDialog non-compact wide width caps at maxWidthDp=560 (1120px)");
        check(FormControlsKit.GoldenDialog.computeCardWidthPx(1440, 2.0f, 200, false) == 640,
            "GoldenDialog non-compact wide width keeps 320dp floor (640px)");
        check(FormControlsKit.GoldenDialog.computeWideMaxHeightPx(984, 2400, 192) == Math.round(984 * 1.618f),
            "GoldenDialog narrow compact maxH respects golden ratio & 64dp vertical margin");

        // Public compact(...) factory overloads & call-site wiring contracts
        try {
            check(FormControlsKit.GoldenDialog.class.getMethod("compact",
                    android.content.Context.class, ha.chi.neo.ui.theme.NativeTheme.class, String.class) != null,
                "GoldenDialog exposes public static compact(Context, NativeTheme, String)");
            check(FormControlsKit.GoldenDialog.class.getMethod("compact",
                    android.content.Context.class, ha.chi.neo.ui.theme.NativeTheme.class, String.class, int.class) != null,
                "GoldenDialog exposes public static compact(Context, NativeTheme, String, int)");
            String[] compactConfirmFiles = {
                "android/java/ha/chi/neo/ui/pages/ExtPageHelper.java",
                "android/java/ha/chi/neo/ui/pages/ExtMcpCmdsHelper.java",
                "android/java/ha/chi/neo/ui/widgets/PageDialogs.java",
                "android/java/ha/chi/neo/ui/settings/CodexRelayCard.java",
                "android/java/ha/chi/neo/ui/files/WorkspaceGitDiffView.java",
                "android/java/ha/chi/neo/ui/files/WorkspaceViewerPanel.java",
                "android/java/ha/chi/neo/ui/settings/RunSettingsPane.java",
                "android/java/ha/chi/neo/ui/settings/StorageSettingsPane.java",
            };
            for (String rel : compactConfirmFiles) {
                check(readRepoFile(rel).contains("FormControlsKit.GoldenDialog.compact("),
                    rel + " uses FormControlsKit.GoldenDialog.compact(...) for short confirm dialogs");
            }
            check(readRepoFile("android/java/ha/chi/neo/ui/settings/ProviderFetchModelsHelper.java")
                    .contains("new FormControlsKit.GoldenDialog("),
                "Tall picker ProviderFetchModelsHelper stays on full GoldenDialog");
        } catch (NoSuchMethodException | IOException e) {
            throw new AssertionError("GoldenDialog compact contract check failed", e);
        }
    }

    private static void testR31SegmentedBarScrollRaceRegressions() {
        final class FakeSegBtn {
            final String id;
            Object parent;
            FakeSegBtn(String id, Object parent) { this.id = id; this.parent = parent; }
        }
        Object track = new Object();
        List<String> ids = new ArrayList<>(List.of("a", "b", "c"));
        List<FakeSegBtn> btns = new ArrayList<>(List.of(
            new FakeSegBtn("a", track), new FakeSegBtn("b", track), new FakeSegBtn("c", track)));
        String[] selected = { "c" };
        List<FakeSegBtn> scrolled = new ArrayList<>();

        // (a) Selecting last option then shrinking/clearing options before posted runnable runs
        Runnable taskLast = FormControlsKit.SegmentedBar.buildScrollTask(
            ids, btns, selected[0], b -> b.parent, track, () -> selected[0], scrolled::add);
        check(taskLast != null, "R-31: selecting valid last option produces scroll runnable");
        for (FakeSegBtn b : btns) b.parent = null;
        ids.clear(); btns.clear();
        taskLast.run(); // must not throw IndexOutOfBoundsException
        check(scrolled.isEmpty(), "R-31(a): clearing options before posted runnable runs skips scroll without OOB");

        // Also shrinking from 3 options to 1 option
        ids.addAll(List.of("a", "b", "c"));
        btns.addAll(List.of(new FakeSegBtn("a", track), new FakeSegBtn("b", track), new FakeSegBtn("c", track)));
        selected[0] = "c";
        Runnable taskShrink = FormControlsKit.SegmentedBar.buildScrollTask(
            ids, btns, selected[0], b -> b.parent, track, () -> selected[0], scrolled::add);
        for (FakeSegBtn b : btns) b.parent = null;
        ids.clear(); btns.clear();
        ids.add("a"); btns.add(new FakeSegBtn("a", track));
        selected[0] = "a";
        taskShrink.run();
        check(scrolled.isEmpty(), "R-31(a): shrinking options before posted runnable runs skips stale scroll");

        // (b) Reordering / rebuilding options with same ID detaches old button -> old runnable skipped
        ids.clear(); btns.clear();
        FakeSegBtn oldA = new FakeSegBtn("a", track), oldB = new FakeSegBtn("b", track);
        ids.addAll(List.of("a", "b")); btns.addAll(List.of(oldA, oldB));
        selected[0] = "b";
        Runnable taskOldB = FormControlsKit.SegmentedBar.buildScrollTask(
            ids, btns, selected[0], b -> b.parent, track, () -> selected[0], scrolled::add);
        oldA.parent = null; oldB.parent = null;
        FakeSegBtn newB = new FakeSegBtn("b", track), newA = new FakeSegBtn("a", track);
        ids.clear(); btns.clear();
        ids.addAll(List.of("b", "a")); btns.addAll(List.of(newB, newA));
        taskOldB.run();
        check(scrolled.isEmpty(), "R-31(b): detached old button is not scrolled after reorder/rebuild with same ID");
        Runnable taskNewB = FormControlsKit.SegmentedBar.buildScrollTask(
            ids, btns, selected[0], b -> b.parent, track, () -> selected[0], scrolled::add);
        taskNewB.run();
        check(scrolled.size() == 1 && scrolled.get(0) == newB,
            "R-31(b): attached new button scrolls normally after rebuild");

        // (c) Rapid double selection A then B -> stale A runnable skipped, only B scrolls
        scrolled.clear();
        selected[0] = "a";
        Runnable taskA = FormControlsKit.SegmentedBar.buildScrollTask(
            ids, btns, selected[0], b -> b.parent, track, () -> selected[0], scrolled::add);
        selected[0] = "b";
        Runnable taskB = FormControlsKit.SegmentedBar.buildScrollTask(
            ids, btns, selected[0], b -> b.parent, track, () -> selected[0], scrolled::add);
        taskA.run();
        check(scrolled.isEmpty(), "R-31(c): stale A runnable is skipped when B is already selected");
        taskB.run();
        check(scrolled.size() == 1 && scrolled.get(0) == newB,
            "R-31(c): latest B runnable scrolls to B");

        check(FormControlsKit.SegmentedBar.buildScrollTask(ids, btns, "missing", b -> b.parent, track, () -> selected[0], scrolled::add) == null
                && FormControlsKit.SegmentedBar.buildScrollTask(null, btns, "a", b -> b.parent, track, () -> selected[0], scrolled::add) == null,
            "R-31: missing ID or null list returns null runnable");
    }

    private static void testR32UpdateStatusAndBadgeRaceRegressions() {
        // Bug A: unsupported status hides update controls while keeping notices + ghProxy visible
        ha.chi.neo.ui.net.SettingsOpsClient.UpdateStatusResult unsupExplicit =
            ha.chi.neo.ui.net.SettingsOpsClient.parseUpdateStatusBody("{\"ok\":false,\"state\":\"unsupported\"}");
        ha.chi.neo.ui.net.SettingsOpsClient.UpdateStatusResult unsupNoItems =
            ha.chi.neo.ui.net.SettingsOpsClient.parseUpdateStatusBody("{\"ok\":true}");
        check(ha.chi.neo.ui.settings.UpdateSettingsPane.isUnsupportedResult(unsupExplicit)
                && ha.chi.neo.ui.settings.UpdateSettingsPane.isUnsupportedResult(unsupNoItems),
            "R-32(a): explicit unsupported state and missing-items payload classify as unsupported");

        ha.chi.neo.ui.settings.UpdateSettingsPane.StatusVisibility visUnsup =
            ha.chi.neo.ui.settings.UpdateSettingsPane.resolveVisibility(
                ha.chi.neo.ui.model.SettingsOpsModels.UpdateStatus.UNSUPPORTED.withPrefs(false, true));
        check(!visUnsup.versions() && !visUnsup.channel() && !visUnsup.flavor() && !visUnsup.auto()
                && visUnsup.notices() && visUnsup.ghProxy() && visUnsup.hideError(),
            "R-32(a): unsupported status hides versions/channel/flavor/auto/errorBanner and keeps notices/ghProxy visible");
        // Re-evaluating (language/theme change repaint) stays hidden
        check(visUnsup.equals(ha.chi.neo.ui.settings.UpdateSettingsPane.resolveVisibility(unsupExplicit.status())),
            "R-32(a): repeated paintStatus for unsupported status remains hidden");

        // Switching from unsupported to supported restores controls (with and without flavor)
        ha.chi.neo.ui.net.SettingsOpsClient.UpdateStatusResult supNoFlavor =
            ha.chi.neo.ui.net.SettingsOpsClient.parseUpdateStatusBody("{\"ok\":true,\"items\":[]}");
        ha.chi.neo.ui.net.SettingsOpsClient.UpdateStatusResult supWithFlavor =
            ha.chi.neo.ui.net.SettingsOpsClient.parseUpdateStatusBody("{\"ok\":true,\"flavor\":\"28\",\"items\":[]}");
        check(!ha.chi.neo.ui.settings.UpdateSettingsPane.isUnsupportedResult(supNoFlavor)
                && !ha.chi.neo.ui.settings.UpdateSettingsPane.isUnsupportedResult(supWithFlavor),
            "R-32(a): supported status results are not classified as unsupported");
        ha.chi.neo.ui.settings.UpdateSettingsPane.StatusVisibility visSupNoFlv =
            ha.chi.neo.ui.settings.UpdateSettingsPane.resolveVisibility(supNoFlavor.status());
        check(visSupNoFlv.versions() && visSupNoFlv.channel() && !visSupNoFlv.flavor() && visSupNoFlv.auto()
                && visSupNoFlv.notices() && visSupNoFlv.ghProxy() && !visSupNoFlv.hideError(),
            "R-32(a): switching to supported (no flavor) restores versions/channel/auto");
        ha.chi.neo.ui.settings.UpdateSettingsPane.StatusVisibility visSupFlv =
            ha.chi.neo.ui.settings.UpdateSettingsPane.resolveVisibility(supWithFlavor.status());
        check(visSupFlv.versions() && visSupFlv.channel() && visSupFlv.flavor() && visSupFlv.auto(),
            "R-32(a): switching to supported (with flavor) restores versions/channel/flavor/auto");

        // (b) Temporary fetch failures are NOT treated as unsupported
        ha.chi.neo.ui.net.SettingsOpsClient.UpdateStatusResult netErr =
            new ha.chi.neo.ui.net.SettingsOpsClient.UpdateStatusResult(false, false, null, "timeout");
        ha.chi.neo.ui.net.SettingsOpsClient.UpdateStatusResult busyErr =
            ha.chi.neo.ui.net.SettingsOpsClient.parseUpdateStatusBody("{\"ok\":false,\"error\":\"busy\"}");
        check(!ha.chi.neo.ui.settings.UpdateSettingsPane.isUnsupportedResult(netErr)
                && !ha.chi.neo.ui.settings.UpdateSettingsPane.isUnsupportedResult(busyErr)
                && busyErr.status() != null && busyErr.status().supported() && !busyErr.ok(),
            "R-32(b): temporary fetch failure (raw==null or supported==true) is never treated as unsupported");

        // (c) Bug B: NativeSettingsOverlay badge generation ownership & invalidation
        check(!ha.chi.neo.ui.settings.NativeSettingsOverlay.shouldProbeUpdateBadge("update")
                && ha.chi.neo.ui.settings.NativeSettingsOverlay.shouldProbeUpdateBadge("general")
                && ha.chi.neo.ui.settings.NativeSettingsOverlay.shouldProbeUpdateBadge(null),
            "R-32(c): open(\"update\") skips redundant background probeUpdateBadge while other categories probe");

        AtomicInteger gen = new AtomicInteger(0);
        int probe1 = gen.incrementAndGet();
        check(ha.chi.neo.ui.settings.NativeSettingsOverlay.canApplyUpdateProbe(probe1, gen),
            "R-32(c): active probe matches current discoverGen");
        ha.chi.neo.ui.settings.NativeSettingsOverlay.invalidateUpdateProbe("storage", gen);
        check(ha.chi.neo.ui.settings.NativeSettingsOverlay.canApplyUpdateProbe(probe1, gen),
            "R-32(c): entering or updating non-update category does not invalidate update probe");
        ha.chi.neo.ui.settings.NativeSettingsOverlay.invalidateUpdateProbe("update", gen);
        check(!ha.chi.neo.ui.settings.NativeSettingsOverlay.canApplyUpdateProbe(probe1, gen),
            "R-32(c): entering update category invalidates earlier background probe");

        int probe2 = gen.incrementAndGet();
        check(ha.chi.neo.ui.settings.NativeSettingsOverlay.canApplyUpdateProbe(probe2, gen),
            "R-32(c): subsequent probe tracks new discoverGen");
        ha.chi.neo.ui.settings.NativeSettingsOverlay.invalidateUpdateProbe("update", gen);
        check(!ha.chi.neo.ui.settings.NativeSettingsOverlay.canApplyUpdateProbe(probe2, gen),
            "R-32(c): paneHost.updateCategoryBadge(\"update\", ...) invalidates stale in-flight probe");
    }

    private static void testR33CapsStaleMcpCallbackAndSharedFilterRegressions() {
        List<ha.chi.neo.ui.model.CapsModels.McpServer> staleSrv = List.of(
            new ha.chi.neo.ui.model.CapsModels.McpServer("old-srv", "connected", "stdio", ""));
        List<ha.chi.neo.ui.model.CapsModels.McpServer> freshSrv = List.of(
            new ha.chi.neo.ui.model.CapsModels.McpServer("new-srv", "enabled", "http", ""));
        List<ha.chi.neo.ui.model.CapsModels.McpServer> thirdSrv = List.of(
            new ha.chi.neo.ui.model.CapsModels.McpServer("third-srv", "connected", "sse", ""));

        // Shared MCP filter predicate covers name, status, and transport type
        List<ha.chi.neo.ui.model.CapsModels.McpServer> allMcp = List.of(staleSrv.get(0), freshSrv.get(0), thirdSrv.get(0));
        check(ha.chi.neo.ui.model.CapsModels.filterMcpServers(allMcp, "HTTP").equals(freshSrv)
                && ha.chi.neo.ui.model.CapsModels.filterMcpServers(allMcp, "connected").size() == 2
                && ha.chi.neo.ui.model.CapsModels.filterMcpServers(allMcp, "third").equals(thirdSrv),
            "R-33: CapsModels.filterMcpServers filters case-insensitively across name/status/type");
    }

    private static void testVirtualOriginPreviewSandboxContracts() throws IOException {
        java.net.URI grant = java.net.URI.create("http://localhost:18888/0123456789abcdef01234567/index.html");
        try (BrowserPreviewProxy proxy1 = new BrowserPreviewProxy(grant);
             BrowserPreviewProxy proxy2 = new BrowserPreviewProxy(grant)) {
            check(proxy1.virtualHost().endsWith(BrowserPreviewProxy.PREVIEW_HOST_SUFFIX)
                    && !proxy1.virtualHost().equals(proxy2.virtualHost()),
                "P0-2 each preview instance allocates a unique random *.preview.hachineo.invalid origin");
            check(("https://" + proxy1.virtualHost() + "/index.html").equals(proxy1.virtualPageUrl().toASCIIString()),
                "P0-2 virtualPageUrl strips /<cap> from WebView-visible URL");
            check(proxy1.matchesUrl(proxy1.virtualPageUrl().toASCIIString())
                    && !proxy1.matchesUrl(proxy2.virtualPageUrl().toASCIIString())
                    && !proxy1.matchesUrl("http://" + proxy1.virtualHost() + "/index.html"),
                "P0-2 matchesUrl strictly isolates per-instance HTTPS virtual origin");
            check(proxy1.isRawUpstreamUrl("http://localhost:18888/0123456789abcdef01234567/index.html")
                    && proxy1.isRawUpstreamUrl("http://127.0.0.1:18888/a.js")
                    && !proxy1.isRawUpstreamUrl("http://localhost:19999/a.js"),
                "P0-2 identifies raw loopback preview port so online pages cannot bypass virtual origin");

            String vBase = proxy1.virtualOrigin().toASCIIString();
            check("http://127.0.0.1:18888/0123456789abcdef01234567/index.html"
                    .equals(proxy1.rewriteToUpstream(vBase + "/index.html")),
                "P0-2 rewrites main page to loopback with /<cap> prefix");
            check("http://127.0.0.1:18888/0123456789abcdef01234567/assets/cover%20photo.png?v=2"
                    .equals(proxy1.rewriteToUpstream(vBase + "/assets/cover%20photo.png?v=2#frag")),
                "P0-2 rewrites asset path preserving %20 and query while stripping fragment");
            check(proxy1.rewriteToUpstream("https://evil.example/index.html") == null
                    && proxy1.rewriteToUpstream("https://user@" + proxy1.virtualHost() + "/index.html") == null
                    && proxy1.rewriteToUpstream("https://" + proxy1.virtualHost() + ":8443/index.html") == null,
                "P0-2 rejects foreign host, userinfo, and non-443 port in upstream rewrite");
            check(BrowserPreviewProxy.isCspReportPath(vBase + "/__cc/csp/0123456789abcdef01234567",
                    proxy1.virtualHost(), proxy1.cap())
                    && !BrowserPreviewProxy.isCspReportPath(vBase + "/__cc/csp/wrong", proxy1.virtualHost(), proxy1.cap()),
                "P0-2 recognizes exact /__cc/csp/<cap> report path for 204 short-circuit");

            // Content-Type mime/charset split (null charset preserves GBK & binary)
            String[] ctUtf8 = BrowserPreviewProxy.parseContentType("text/html; charset=utf-8");
            check("text/html".equals(ctUtf8[0]) && "utf-8".equals(ctUtf8[1]),
                "P0-2 parseContentType extracts mime and explicit charset");
            String[] ctNoCharset = BrowserPreviewProxy.parseContentType("text/html");
            check("text/html".equals(ctNoCharset[0]) && ctNoCharset[1] == null,
                "P0-2 parseContentType returns null charset when absent (preserves GBK/binary)");
            String[] ctQuoted = BrowserPreviewProxy.parseContentType("text/javascript; charset=\"UTF-8\"");
            check("text/javascript".equals(ctQuoted[0]) && "UTF-8".equals(ctQuoted[1]),
                "P0-2 parseContentType unquotes charset");
            check("Partial Content".equals(BrowserPreviewProxy.nonEmptyReason(206, ""))
                    && "No Content".equals(BrowserPreviewProxy.nonEmptyReason(204, null))
                    && "Custom".equals(BrowserPreviewProxy.nonEmptyReason(200, " Custom ")),
                "P0-2 nonEmptyReason guarantees non-empty HTTP reason phrase");

            // Cookie/Set-Cookie stripping
            Map<String, List<String>> rawHdrs = new LinkedHashMap<>();
            rawHdrs.put(null, List.of("HTTP/1.1 200 OK"));
            rawHdrs.put("Set-Cookie", List.of("sid=evil; Path=/"));
            rawHdrs.put("Cookie", List.of("a=b"));
            rawHdrs.put("Content-Range", List.of("bytes 0-9/100"));
            rawHdrs.put("Cache-Control", List.of("no-store"));
            Map<String, String> filtered = BrowserPreviewProxy.filterResponseHeaders(rawHdrs);
            check(!filtered.containsKey("Set-Cookie") && !filtered.containsKey("Cookie")
                    && "bytes 0-9/100".equals(filtered.get("Content-Range"))
                    && "no-store".equals(filtered.get("Cache-Control")),
                "P0-2 strips Cookie/Set-Cookie while keeping Range and Cache-Control headers");

            // P0-3 offline WebRTC freeze stub ISO-8859-1 byte-lossless injection (UTF-8 + raw GBK)
            byte[] gbkPrefix = "<!doctype html><html><head><meta charset=\"gbk\"></head><body>".getBytes(StandardCharsets.ISO_8859_1);
            byte[] gbkBody = new byte[] { (byte) 0xC4, (byte) 0xE3, (byte) 0xBA, (byte) 0xC3 }; // GBK "你好"
            byte[] gbkSuffix = "</body></html>".getBytes(StandardCharsets.ISO_8859_1);
            ByteArrayOutputStream gbkStream = new ByteArrayOutputStream();
            gbkStream.write(gbkPrefix); gbkStream.write(gbkBody); gbkStream.write(gbkSuffix);
            byte[] patched = BrowserPreviewProxy.injectOfflineWebRtcStub(gbkStream.toByteArray());
            String patchedLatin1 = new String(patched, StandardCharsets.ISO_8859_1);
            int headIdx = patchedLatin1.indexOf("<head>");
            int metaIdx = patchedLatin1.indexOf("<meta charset=\"gbk\">");
            int stubIdx = patchedLatin1.indexOf("RTCPeerConnection");
            check(stubIdx > headIdx && stubIdx < metaIdx
                    && patchedLatin1.contains("webkitRTCPeerConnection")
                    && patchedLatin1.contains("mozRTCPeerConnection")
                    && patchedLatin1.contains("SecurityError")
                    && patchedLatin1.contains("Object.defineProperty"),
                "P0-3 injects non-writable WebRTC freeze stub at very start of <head>");
            int bodyIdx = patchedLatin1.indexOf("<body>") + "<body>".length();
            check(patched[bodyIdx] == (byte) 0xC4 && patched[bodyIdx + 1] == (byte) 0xE3
                    && patched[bodyIdx + 2] == (byte) 0xBA && patched[bodyIdx + 3] == (byte) 0xC3,
                "P0-3 ISO-8859-1 stub injection preserves raw GBK bytes losslessly");

            // Offline HTML comment masking: <!-- <head> --> before real <head> must NOT trap WebRTC stub inside comment
            byte[] commentHtml = "<!-- <head> --><!doctype html><html><head><meta charset=\"utf-8\"></head><body>ok</body></html>"
                .getBytes(StandardCharsets.ISO_8859_1);
            String commentPatched = new String(BrowserPreviewProxy.injectOfflineWebRtcStub(commentHtml), StandardCharsets.ISO_8859_1);
            int commentEnd = commentPatched.indexOf("-->");
            int realHead = commentPatched.indexOf("<head>", commentEnd);
            int stubPos = commentPatched.indexOf("RTCPeerConnection");
            check(stubPos > realHead && stubPos > commentEnd,
                "injectOfflineWebRtcStub skips HTML comments and injects after real <head>");

            // Offline CSP hardening for fallback HTML and standalone SVG documents
            String fallbackCsp = BrowserPreviewProxy.offlineFallbackCsp(proxy1.cap());
            String svgCsp = BrowserPreviewProxy.offlineSvgCsp(proxy1.cap());
            check(fallbackCsp.contains("frame-src 'self'") && fallbackCsp.contains("object-src 'none'"),
                "offlineFallbackCsp locks frame-src 'self' and object-src 'none'");
            check(svgCsp.contains("script-src 'none'") && svgCsp.contains("frame-src 'none'") && svgCsp.contains("object-src 'none'"),
                "offlineSvgCsp blocks scripts, frames, and objects inside offline SVG documents");

            // MathPreviewDialog CSP nonce uniqueness + script-nonce parity + </script> & U+2028/U+2029 JS string escaping
            String mathHtml1 = ha.chi.neo.ui.web.MathPreviewDialog.buildHtml("a\u2028b\u2029</script>", null);
            String mathHtml2 = ha.chi.neo.ui.web.MathPreviewDialog.buildHtml("a", null);
            int n1 = mathHtml1.indexOf("'nonce-"), n2 = mathHtml2.indexOf("'nonce-");
            int n1End = n1 > 0 ? mathHtml1.indexOf('\'', n1 + 7) : -1;
            int n2End = n2 > 0 ? mathHtml2.indexOf('\'', n2 + 7) : -1;
            String nonce1 = (n1 > 0 && n1End > n1 + 7) ? mathHtml1.substring(n1 + 7, n1End) : "";
            String nonce2 = (n2 > 0 && n2End > n2 + 7) ? mathHtml2.substring(n2 + 7, n2End) : "";
            check(!nonce1.isEmpty() && !nonce2.isEmpty() && !nonce1.equals(nonce2)
                    && mathHtml1.contains("<script nonce='" + nonce1 + "'>")
                    && mathHtml1.contains("\\u003C/script\\u003E")
                    && mathHtml1.contains("\\u2028") && mathHtml1.contains("\\u2029")
                    && !mathHtml1.contains("\u2028") && !mathHtml1.contains("\u2029")
                    && mathHtml1.contains("default-src 'none'"),
                "MathPreviewDialog.buildHtml emits matching unique CSP nonces and escapes </script> and U+2028/U+2029");

            // Blink CSP console blocked-host extraction
            check("cdn.jsdelivr.net".equals(BrowserPreviewProxy.extractCspBlockedHost(
                    "Refused to load the script 'https://cdn.jsdelivr.net/npm/x.js' because it violates the following Content Security Policy directive: \"default-src 'self'\"."))
                    && "ws.evil.test".equals(BrowserPreviewProxy.extractCspBlockedHost(
                    "Refused to connect to 'wss://ws.evil.test:8443/sock' because it violates Content Security Policy"))
                    && "".equals(BrowserPreviewProxy.extractCspBlockedHost("normal console log 'https://ok.test'")),
                "P0-2 extracts blocked external host from Blink CSP console warnings");

            // M-2 page approval bound strictly to virtualPageUrl origin + resourcePath
            check(BrowserPreviewController.isApprovedVirtualPage(true, proxy1.virtualPageUrl(), vBase + "/index.html")
                    && BrowserPreviewController.isApprovedVirtualPage(true, proxy1.virtualPageUrl(), vBase + "/index.html?x=1#top")
                    && !BrowserPreviewController.isApprovedVirtualPage(true, proxy1.virtualPageUrl(), vBase + "/sibling.html")
                    && !BrowserPreviewController.isApprovedVirtualPage(false, proxy1.virtualPageUrl(), vBase + "/index.html")
                    && !BrowserPreviewController.isApprovedVirtualPage(true, proxy1.virtualPageUrl(), proxy2.virtualPageUrl().toASCIIString())
                    && !BrowserPreviewController.isApprovedVirtualPage(true, proxy1.virtualPageUrl(), grant.toASCIIString()),
                "M-2 isApprovedVirtualPage grants net strictly to approved virtual origin + page path");

            // BrowserWebViewHelper security interception & helpers
            check(BrowserWebViewHelper.isPreviewOriginUrl(vBase + "/app.js", proxy1.virtualPageUrl())
                    && BrowserWebViewHelper.isPreviewOriginUrl("blob:https://x/1", proxy1.virtualPageUrl())
                    && !BrowserWebViewHelper.isPreviewOriginUrl("http://localhost/index.html", proxy1.virtualPageUrl())
                    && !BrowserWebViewHelper.isPreviewOriginUrl("http://127.0.0.1/index.html", proxy1.virtualPageUrl())
                    && !BrowserWebViewHelper.isPreviewOriginUrl(proxy2.virtualPageUrl().toASCIIString(), proxy1.virtualPageUrl()),
                "BrowserWebViewHelper.isPreviewOriginUrl rejects localhost/127.0.0.1 and foreign virtual origins");
            check(ha.chi.neo.ui.model.ToolBrowserPolicy.isBlockedInternalUrl("https://" + proxy1.virtualHost() + "/x", 9893)
                    && ha.chi.neo.ui.model.ToolBrowserPolicy.isBlockedInternalUrl("http://127.0.0.2:9893/", 9893)
                    && ha.chi.neo.ui.model.ToolBrowserPolicy.isBlockedInternalUrl("http://127.0.0.1:9893/api/sessions", 9893)
                    && ha.chi.neo.ui.model.ToolBrowserPolicy.isBlockedInternalUrl("file:///sdcard/a.html", 9893)
                    && !ha.chi.neo.ui.model.ToolBrowserPolicy.isBlockedInternalUrl("https://example.com/page", 9893),
                "ToolBrowserPolicy blocks *.hachineo.invalid, 127.0.0.2, gateway port, and file://");
            check("example.com:8443/admin/panel".equals(BrowserWebViewHelper.formatExternalWebTarget("https://example.com:8443/admin/panel?tok=1"))
                    && "example.com".equals(BrowserWebViewHelper.formatExternalWebTarget("https://example.com/")),
                "P2-3 formatExternalWebTarget displays host[:port] and truncated path");
            Map<String, Object> pickOff = BrowserWebViewHelper.parsePickedEvalResult("\"{\\\"cc\\\":\\\"pickoff\\\"}\"");
            check(pickOff != null && "pickoff".equals(MiniJson.str(pickOff, "cc", ""))
                    && BrowserWebViewHelper.pickPollScript().contains("__ccPickOff"),
                "P2-4 pickPollScript and parsePickedEvalResult surface Esc pickoff immediately");

            // Open-in-Browser contracts: external preview capability validation, virtual->external subpath mapping, and direct web launch gate
            String extCap = "0123456789abcdef01234567";
            java.net.URI extGrant = ha.chi.neo.ui.model.ToolBrowserPolicy.externalPreviewGrant(
                "http://127.0.0.1:45678/" + extCap + "/%E6%B1%9F%E5%8D%97.html", 9893);
            check(extGrant != null && "127.0.0.1".equals(extGrant.getHost()) && extGrant.getPort() == 45678,
                "externalPreviewGrant accepts 127.0.0.1 random-port capability URL with percent-encoded Chinese filename");
            check(ha.chi.neo.ui.model.ToolBrowserPolicy.externalPreviewGrant("http://localhost:45678/" + extCap + "/a.html", 9893) != null,
                "externalPreviewGrant accepts localhost random-port capability URL");
            for (String badGrant : new String[] {
                "http://127.0.0.1:9893/" + extCap + "/a.html",
                "http://127.0.0.1:9894/" + extCap + "/a.html",
                "http://127.0.0.1:9895/" + extCap + "/a.html",
                "http://127.0.0.1:45678/" + extCap + "/a.html?token=secret",
                "http://127.0.0.1:45678/" + extCap + "/a.html#frag",
                "https://127.0.0.1:45678/" + extCap + "/a.html",
                "http://user@127.0.0.1:45678/" + extCap + "/a.html",
                "http://127.0.0.2:45678/" + extCap + "/a.html",
                "http://10.0.0.1:45678/" + extCap + "/a.html",
                "http://127.0.0.1:80/" + extCap + "/a.html",
                "http://127.0.0.1:45678/shortcap/a.html",
                "http://127.0.0.1:45678/" + extCap + "/__cc",
                "http://127.0.0.1:45678/" + extCap + "/sub/a.html",
            }) {
                check(ha.chi.neo.ui.model.ToolBrowserPolicy.externalPreviewGrant(badGrant, 9893) == null,
                    "externalPreviewGrant rejects unsafe grant: " + badGrant);
            }
            check(("http://127.0.0.1:45678/" + extCap + "/sub/detail.html?tab=2#sec").equals(
                ha.chi.neo.ui.model.ToolBrowserPolicy.buildExternalPreviewTarget(
                    extGrant, proxy1.virtualOrigin(), vBase + "/sub/detail.html?tab=2#sec")),
                "buildExternalPreviewTarget preserves in-preview subpath, query and fragment");
            check(("http://127.0.0.1:45678/" + extCap + "/%E6%B1%9F%E5%8D%97.html").equals(
                ha.chi.neo.ui.model.ToolBrowserPolicy.buildExternalPreviewTarget(
                    extGrant, proxy1.virtualOrigin(), vBase + "/")),
                "buildExternalPreviewTarget falls back to root page for bare slash");
            for (String badVirtual : new String[] {
                "https://evil.example/phish.html",
                vBase + "/../.env",
                vBase + "/%2e%2e/.env",
                vBase + "/a%2fb.html",
                vBase + "/a%5cb.html",
                vBase + "/__cc/eruda.js",
                vBase + "/" + extCap + "/nested.html",
                "",
            }) {
                check(extGrant.toASCIIString().equals(
                    ha.chi.neo.ui.model.ToolBrowserPolicy.buildExternalPreviewTarget(extGrant, proxy1.virtualOrigin(), badVirtual)),
                    "buildExternalPreviewTarget safely falls back for: " + badVirtual);
            }
            check("https://example.com/a?q=1#top".equals(
                ha.chi.neo.ui.model.ToolBrowserPolicy.externalWebLaunchUrl("https://example.com/a?q=1#top", 9893))
                && "http://127.0.0.1:3000/".equals(
                    ha.chi.neo.ui.model.ToolBrowserPolicy.externalWebLaunchUrl("http://127.0.0.1:3000/", 9893))
                && extGrant.toASCIIString().equals(
                    ha.chi.neo.ui.model.ToolBrowserPolicy.externalWebLaunchUrl(extGrant.toASCIIString(), 9893))
                && "https://example.com/s?q=a%20b".equals(
                    ha.chi.neo.ui.model.ToolBrowserPolicy.externalWebLaunchUrl("https://example.com/s?q=a b", 9893)),
                "externalWebLaunchUrl permits valid http(s), dev server and external preview loopback URLs");
            for (String blockedExt : new String[] {
                "http://127.0.0.1:9893/api/sessions",
                "http://127.0.0.1:9894/",
                "http://127.0.0.1:9895/",
                "http://127.0.0.2:8080/",
                "https://" + proxy1.virtualHost() + "/index.html",
                "file:///data/user/0/ha.chi.neo/files/a.html",
                "content://ha.chi.neo.files/a.html",
                "javascript:alert(1)",
                "data:text/html,<h1>x</h1>",
                "about:blank",
                "chrome-error://chromewebdata/",
                "mailto:test@example.com",
                "intent://evil#Intent;scheme=https;end",
                "http://user:pass@example.com/",
                "",
            }) {
                check(ha.chi.neo.ui.model.ToolBrowserPolicy.externalWebLaunchUrl(blockedExt, 9893) == null,
                    "externalWebLaunchUrl rejects blocked/non-web URL: " + blockedExt);
            }
            // Normal web mode externalBtn enablement contract (slow load, WebView init failure with address bar text, blocked/non-web URLs)
            check(ha.chi.neo.ui.model.ToolBrowserPolicy.canOpenWebExternally("https://example.com/slow", "", 9893),
                "canOpenWebExternally stays enabled during slow load / WebView init failure when address bar holds valid URL");
            check(ha.chi.neo.ui.model.ToolBrowserPolicy.canOpenWebExternally("127.0.0.1:3000", "", 9893),
                "canOpenWebExternally enables local dev server address before page start");
            check(ha.chi.neo.ui.model.ToolBrowserPolicy.canOpenWebExternally("kotlin docs", "", 9893),
                "canOpenWebExternally enables search keywords that resolve to https search");
            check(ha.chi.neo.ui.model.ToolBrowserPolicy.canOpenWebExternally("", "https://example.com/cur", 9893)
                    && ha.chi.neo.ui.model.ToolBrowserPolicy.canOpenWebExternally("https://example.com/cur", "https://example.com/cur", 9893),
                "canOpenWebExternally enables committed valid web URL");
            check(!ha.chi.neo.ui.model.ToolBrowserPolicy.canOpenWebExternally("", "", 9893)
                    && !ha.chi.neo.ui.model.ToolBrowserPolicy.canOpenWebExternally("   ", "about:blank", 9893)
                    && !ha.chi.neo.ui.model.ToolBrowserPolicy.canOpenWebExternally("chrome-error://chromewebdata/", "chrome-error://chromewebdata/", 9893),
                "canOpenWebExternally disables blank, about:blank, and chrome-error pages");
            for (String badAddr : new String[] {
                "file:///etc/passwd",
                "about:blank",
                "javascript:alert(1)",
                "http://127.0.0.1:9893/api",
                "http://127.0.0.2:8080/",
                "https://" + proxy1.virtualHost() + "/index.html",
            }) {
                check(!ha.chi.neo.ui.model.ToolBrowserPolicy.canOpenWebExternally(badAddr, "", 9893)
                        && !ha.chi.neo.ui.model.ToolBrowserPolicy.canOpenWebExternally(badAddr, "https://example.com/", 9893),
                    "canOpenWebExternally disables blocked/non-web address input: " + badAddr);
            }
        }

        // P2-1 FileChooser extension -> MIME normalization
        Map<String, String> mimeMap = Map.of("png", "image/png", "jpg", "image/jpeg", "pdf", "application/pdf");
        String[] normalized = MainActivity.normalizeAcceptMimeTypes(new String[] { ".png,.JPG", "image/*", ".pdf" }, mimeMap::get);
        check(java.util.Arrays.equals(new String[] { "image/png", "image/jpeg", "image/*", "application/pdf" }, normalized),
            "P2-1 normalizeAcceptMimeTypes maps extensions to valid MIME list");
        check(MainActivity.normalizeAcceptMimeTypes(new String[] { ".png", "*/*" }, mimeMap::get).length == 0
                && MainActivity.normalizeAcceptMimeTypes(new String[] { ".unknownext" }, mimeMap::get).length == 0,
            "P2-1 wildcard or unknown extension falls back cleanly to unfiltered */*");

        // Wiring contracts across ToolWebPane, BrowserToolPanel, BrowserWebViewHelper, BrowserPaneChrome, ToolPanel & Shell
        String workerSrc = readRepoFile("android/java/ha/chi/neo/ui/web/ToolWebPane.java");
        String panelSrc = readRepoFile("android/java/ha/chi/neo/ui/web/BrowserToolPanel.java");
        String helperSrc = readRepoFile("android/java/ha/chi/neo/ui/web/BrowserWebViewHelper.java");
        String previewCtrlSrc = readRepoFile("android/java/ha/chi/neo/ui/web/BrowserPreviewController.java");
        String chromeSrc = readRepoFile("android/java/ha/chi/neo/ui/web/BrowserPaneChrome.java");
        String shellSrc = readRepoFile("android/java/ha/chi/neo/ui/shell/NativeWorkspaceShell.java");
        check(workerSrc.contains("registerPreviewWorker(") && workerSrc.contains("unregisterPreviewWorker(")
                && workerSrc.contains("hasActiveOfflinePreview()"),
            "P0-2 ToolWebPane registers preview virtual host workers and blocks external workers when offline preview is active");
        check(panelSrc.contains("setBlockNetworkLoads(!allowNet)") && panelSrc.contains("mainFrameError")
                && panelSrc.contains("public void setHostActive(boolean active)")
                && panelSrc.contains("UiToast.show("),
            "BrowserToolPanel enforces setBlockNetworkLoads, mainFrameError guard, hostActive pause, and preview download toast");
        check(helperSrc.contains("setDomStorageEnabled(true)") && helperSrc.contains("setDatabaseEnabled(!localPreview)")
                && helperSrc.contains("LOAD_NO_CACHE")
                && previewCtrlSrc.contains("WebStorage.getInstance().deleteOrigin(old.virtualOrigin().toASCIIString())")
                && helperSrc.contains("setBackgroundColor(Color.WHITE)")
                && helperSrc.contains("onPermissionRequest(") && helperSrc.contains("onGeolocationPermissionsShowPrompt(")
                && helperSrc.contains("onConsoleMessage("),
            "BrowserWebViewHelper enables per-origin DOM storage cleaned via WebStorage.deleteOrigin, keeps white canvas, denies media/geo permissions, and hooks CSP console");
        check(chromeSrc.contains("lastCommittedUrl") && shellSrc.contains("tp.setHostActive("),
            "P2-2/P1-3 BrowserPaneChrome restores committed URL on blur and NativeWorkspaceShell propagates hostActive");
    }

    private static android.content.SharedPreferences fakeSharedPrefs(Map<String, Object> backing) {
        return (android.content.SharedPreferences) Proxy.newProxyInstance(
            android.content.SharedPreferences.class.getClassLoader(),
            new Class<?>[] { android.content.SharedPreferences.class },
            (proxy, method, args) -> {
                String name = method.getName();
                if ("getString".equals(name)) {
                    Object v = backing.get(args[0]);
                    return v instanceof String s ? s : (String) args[1];
                }
                if ("getAll".equals(name)) return new LinkedHashMap<>(backing);
                if ("contains".equals(name)) return backing.containsKey(args[0]);
                if ("edit".equals(name)) return fakeEditor(backing);
                Class<?> rt = method.getReturnType();
                return rt == boolean.class ? Boolean.FALSE : null;
            }
        );
    }

    private static android.content.SharedPreferences.Editor fakeEditor(Map<String, Object> backing) {
        Map<String, Object> staged = new LinkedHashMap<>(backing);
        return (android.content.SharedPreferences.Editor) Proxy.newProxyInstance(
            android.content.SharedPreferences.Editor.class.getClassLoader(),
            new Class<?>[] { android.content.SharedPreferences.Editor.class },
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "putString" -> {
                        if (args[1] == null) staged.remove(args[0]);
                        else staged.put((String) args[0], args[1]);
                        return proxy;
                    }
                    case "remove" -> { staged.remove(args[0]); return proxy; }
                    case "clear" -> { staged.clear(); return proxy; }
                    case "commit", "apply" -> { backing.clear(); backing.putAll(staged); return Boolean.TRUE; }
                    default -> { return proxy; }
                }
            }
        );
    }

    private static void testR106ProjectAndCwdProjectionContracts() {
        // 1. Path normalization, root "/", trailing slash, sibling prefix, and /sdcard alias
        check("/".equals(WorkspaceDirPolicy.normStoragePath("///")), "R-106: normStoragePath keeps root '/'");
        check("/storage/emulated/0".equals(WorkspaceDirPolicy.normStoragePath("/sdcard/")),
            "R-106: normStoragePath maps /sdcard/ to /storage/emulated/0");
        check("/storage/emulated/0/proj".equals(WorkspaceDirPolicy.normStoragePath("/sdcard/proj///")),
            "R-106: normStoragePath maps /sdcard/proj///");
        check(WorkspaceDirPolicy.isSameOrChildPath("/ws/proj/sub", "/ws/proj/"),
            "R-106: trailing slash matches child path");
        check(!WorkspaceDirPolicy.isSameOrChildPath("/ws/proj-2", "/ws/proj"),
            "R-106: sibling prefix /ws/proj-2 does NOT match /ws/proj");
        check(WorkspaceDirPolicy.isSameOrChildPath("/ws/any", "/"),
            "R-106: root '/' matches absolute child paths");
        check(!WorkspaceDirPolicy.isSameOrChildPath("rel/path", "/"),
            "R-106: root '/' rejects non-absolute path");
        check(WorkspaceDirPolicy.isSameOrChildPath("/sdcard/proj/a", "/storage/emulated/0/proj"),
            "R-106: /sdcard and /storage/emulated/0 alias match");

        List<NativeDrawerClient.ProjectItem> projects = List.of(
            new NativeDrawerClient.ProjectItem("p-root", "Root", "/", ""),
            new NativeDrawerClient.ProjectItem("p-a", "Alpha", "/ws/proj/", ""),
            new NativeDrawerClient.ProjectItem("p-sub", "Sub", "/ws/proj/sub", ""),
            new NativeDrawerClient.ProjectItem("p-b", "Beta", "/storage/emulated/0/beta", "")
        );
        check("p-sub".equals(WorkspaceProjectBinding.findProjectByCwd(projects, "/ws/proj/sub/file").id()),
            "R-106: longest nested project wins");
        check("p-a".equals(WorkspaceProjectBinding.findProjectByCwd(projects, "/ws/proj").id()),
            "R-106: trailing-slash project path matches exact cwd");
        check("p-root".equals(WorkspaceProjectBinding.findProjectByCwd(projects, "/ws/proj-2").id()),
            "R-106: sibling /ws/proj-2 skips /ws/proj and falls back to root");
        check("p-b".equals(WorkspaceProjectBinding.findProjectByCwd(projects, "/sdcard/beta/dir").id()),
            "R-106: /sdcard alias matches /storage/emulated/0 project");

        // 2. URL encoding & withDir=1 project delete parsing
        check("s 2".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/s%202/move?v=1")),
            "R-106: move route decodes %20 and strips query");
        check("s+2".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/s%2B2/move")),
            "R-106: move route decodes %2B");
        check("s+2".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/s+2/move")),
            "R-106: move route preserves literal +");
        check("会话A".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/%E4%BC%9A%E8%AF%9DA/move")),
            "R-106: move route decodes UTF-8 sid");
        check("bad%ZZ".equals(WorkspaceDirPolicy.parseMovedSessionIdFromApiPath("/api/sessions/bad%ZZ/move")),
            "R-106: malformed percent falls back safely");
        check(!WorkspaceDirPolicy.isProjectDeleteWithDirApi("/api/projects/p-a"),
            "R-106: delete without withDir=1 is false");
        check(!WorkspaceDirPolicy.isProjectDeleteWithDirApi("/api/projects/p-a?withDir=0&path=%2Fws%2Fproj"),
            "R-106: withDir=0 is false");
        check(!WorkspaceDirPolicy.isProjectDeleteWithDirApi("/api/projects/p-a?x_withDir=1&path=%2Fws%2Fproj"),
            "R-106: substring key x_withDir=1 is rejected");
        check("/ws/my proj/c++".equals(WorkspaceDirPolicy.parseDeletedProjectDirFromApiPath(
                "/api/projects/p-a?withDir=1&path=%2Fws%2Fmy%20proj%2Fc%2B%2B")),
            "R-106: withDir=1 decodes space and + in path");
        check("/ws/项目".equals(WorkspaceDirPolicy.parseDeletedProjectDirFromApiPath(
                "/api/projects/p-a?path=%2Fws%2F%E9%A1%B9%E7%9B%AE&withDir=1")),
            "R-106: withDir=1 works regardless of query param order");

        // 3. Foreground & background move dedup (API/SSE same sid commits ONCE)
        long[] nowMs = { 10_000L };
        WorkspaceProjectBinding binding = new WorkspaceProjectBinding(() -> nowMs[0]);
        binding.applyProjectsSnapshot(projects, "/ws");

        // 3a. Local/SSE concrete move -> duplicate SSE -> API without cwd: ONLY 1 commit
        var m1 = binding.reconcileMove("s1", "/storage/emulated/0/beta", true, "s1", "/ws/proj");
        check(m1.action() == WorkspaceProjectBinding.MoveAction.COMMIT_ACTIVE
                && "/storage/emulated/0/beta".equals(m1.effectiveCwd())
                && "Beta".equals(m1.projection().pillName())
                && "/storage/emulated/0/beta".equals(m1.projection().filesDir()),
            "R-106: first foreground move commits active projection");
        nowMs[0] += 50L;
        var m2 = binding.reconcileMove("s1", "/sdcard/beta/", true, "s1", "/storage/emulated/0/beta");
        check(m2.action() == WorkspaceProjectBinding.MoveAction.IGNORE,
            "R-106: duplicate SSE move with equivalent normalized cwd is ignored");
        nowMs[0] += 50L;
        var m3 = binding.reconcileMove("s1", "", false, "s1", "/storage/emulated/0/beta");
        check(m3.action() == WorkspaceProjectBinding.MoveAction.IGNORE,
            "R-106: subsequent API move without cwd within window is ignored (committed once)");

        // 3b. API arrives FIRST (no cwd) -> duplicate API ignored -> SSE arrives -> refresh callback arrives: ONLY 1 commit
        nowMs[0] += 5_000L;
        var a1 = binding.reconcileMove("s1", "", false, "s1", "/storage/emulated/0/beta");
        check(a1.action() == WorkspaceProjectBinding.MoveAction.REFRESH_ACTIVE,
            "R-106: API move without recent commit requests REFRESH_ACTIVE");
        nowMs[0] += 20L;
        var aDup = binding.reconcileMove("s1", "", false, "s1", "/storage/emulated/0/beta");
        check(aDup.action() == WorkspaceProjectBinding.MoveAction.IGNORE,
            "R-106: duplicate API move while refresh pending is ignored");
        nowMs[0] += 20L;
        var sHit = binding.reconcileMove("s1", "/ws/proj", true, "s1", "/storage/emulated/0/beta");
        check(sHit.action() == WorkspaceProjectBinding.MoveAction.COMMIT_ACTIVE
                && "/ws/proj".equals(sHit.effectiveCwd()),
            "R-106: SSE with concrete cwd settles pending refresh once");
        nowMs[0] += 20L;
        var cbLate = binding.reconcileMove("s1", "/ws/proj", true, "s1", "/ws/proj");
        check(cbLate.action() == WorkspaceProjectBinding.MoveAction.IGNORE,
            "R-106: late refresh callback matching settled SSE cwd does not double-commit");

        // 3c. API first -> Store updates via refreshMovedSession -> callback settles once -> late SSE ignored
        nowMs[0] += 5_000L;
        var a2 = binding.reconcileMove("s1", "", false, "s1", "/ws/proj");
        check(a2.action() == WorkspaceProjectBinding.MoveAction.REFRESH_ACTIVE,
            "R-106: second API move after window requests REFRESH_ACTIVE");
        binding.onStoreStateChanged("s1", "/ws/proj/sub", false);
        var cbFirst = binding.reconcileMove("s1", "/ws/proj/sub", true, "s1", "/ws/proj/sub");
        check(cbFirst.action() == WorkspaceProjectBinding.MoveAction.COMMIT_ACTIVE,
            "R-106: refresh callback still settles pending refresh even after store already received new cwd");
        nowMs[0] += 20L;
        var sseLate = binding.reconcileMove("s1", "/ws/proj/sub", true, "s1", "/ws/proj/sub");
        check(sseLate.action() == WorkspaceProjectBinding.MoveAction.IGNORE,
            "R-106: late SSE matching callback-settled move is ignored");

        // 3d. Immediate real move to a different cwd within window is NEVER swallowed
        nowMs[0] += 100L;
        var realNext = binding.reconcileMove("s1", "/ws", true, "s1", "/ws/proj/sub");
        check(realNext.action() == WorkspaceProjectBinding.MoveAction.COMMIT_ACTIVE
                && "/ws".equals(realNext.effectiveCwd())
                && "Root".equals(realNext.projection().pillName()),
            "R-106: distinct target cwd within dedup window commits immediately");

        // 3e. Background sid: API + SSE in both orders invalidate once & NEVER touch active session
        String activeBeforeBg = binding.effectiveSessionCwd("s1", "/ws");
        var bgApi = binding.reconcileMove("s-bg", "", false, "s1", "/ws");
        check(bgApi.action() == WorkspaceProjectBinding.MoveAction.INVALIDATE_BACKGROUND
                && "s-bg".equals(bgApi.sid())
                && activeBeforeBg.equals(binding.effectiveSessionCwd("s1", "/ws")),
            "R-106: background API move invalidates only s-bg and leaves active cwd untouched");
        nowMs[0] += 30L;
        var bgSse = binding.reconcileMove("s-bg", "/ws/proj", true, "s1", "/ws");
        check(bgSse.action() == WorkspaceProjectBinding.MoveAction.IGNORE,
            "R-106: matching background SSE right after API does not double-invalidate");
        nowMs[0] += 30L;
        var bgSseNew = binding.reconcileMove("s-bg", "/storage/emulated/0/beta", true, "s1", "/ws");
        check(bgSseNew.action() == WorkspaceProjectBinding.MoveAction.INVALIDATE_BACKGROUND,
            "R-106: background move to a different cwd invalidates cleanly");
        nowMs[0] += 30L;
        var bgApiDup = binding.reconcileMove("s-bg", "", false, "s1", "/ws");
        check(bgApiDup.action() == WorkspaceProjectBinding.MoveAction.IGNORE,
            "R-106: background API after SSE within window is ignored");

        // 4. Delete withDir=1 vs non-withDir & project removal fallback
        var delMatch = binding.evaluateProjectDeletedApi("/api/projects/p-a?withDir=1&path=%2Fws%2Fproj", "s1", "/ws/proj/sub");
        check(!delMatch.resetToNewChat(), "R-106: override cwd /ws does not match deleted /ws/proj");
        binding.onUserSwitch("s2", "/sdcard/beta/child");
        var delAlias = binding.evaluateProjectDeletedApi("/api/projects/p-b?withDir=1&path=%2Fstorage%2Femulated%2F0%2Fbeta", "s2", "");
        check(delAlias.refreshSessions() && delAlias.resetToNewChat(),
            "R-106: withDir=1 matching active child dir via /sdcard alias resets to new chat");
        var delSibling = binding.evaluateProjectDeletedApi("/api/projects/p-b?withDir=1&path=%2Fstorage%2Femulated%2F0%2Fbeta2", "s2", "");
        check(delSibling.refreshSessions() && !delSibling.resetToNewChat(),
            "R-106: withDir=1 on sibling dir does not reset active session");
        var delNoDir = binding.evaluateProjectDeletedApi("/api/projects/p-b", "s2", "");
        check(!delNoDir.refreshSessions() && !delNoDir.resetToNewChat(),
            "R-106: delete without withDir=1 does not reset session");

        // 5. Draft project -> snapshot deletion fallback -> adoption -> store catchup & stale tolerance
        binding.onUserSwitch("", "");
        binding.setDraftProject("p-a", "/ws/proj", "Alpha");
        var draftProj = binding.computeProjection("", "");
        check("/ws/proj".equals(draftProj.composerDir()) && "/ws/proj".equals(draftProj.filesDir())
                && "Alpha".equals(draftProj.pillName()) && draftProj.pillVisible(),
            "R-106: draft project projects unified composerDir, filesDir, and pill");
        // Snapshot drops p-a -> clears draft and falls back both composer & files to defaultWorkspace /ws
        binding.applyProjectsSnapshot(List.of(projects.get(3)), "/ws");
        var fallbackProj = binding.computeProjection("", "");
        check(binding.draftProjectId().isEmpty() && "/ws".equals(fallbackProj.composerDir())
                && "/ws".equals(fallbackProj.filesDir()) && fallbackProj.pillName().isEmpty(),
            "R-106: removing draft project in snapshot clears draft and falls back to defaultWorkspace");

        // Blank draft with p-b -> adopted as s-new -> keeps override until store diverges
        binding.setDraftProject("p-b", "/storage/emulated/0/beta", "Beta");
        binding.onSessionAdoptedOrSwitched("", "s-new");
        check(binding.draftProjectId().isEmpty()
                && "/storage/emulated/0/beta".equals(binding.effectiveSessionCwd("s-new", "")),
            "R-106: adoption transfers draft project cwd to active session override");
        var staleProj = binding.onStoreStateChanged("s-new", "/ws/old", false);
        check("/storage/emulated/0/beta".equals(staleProj.effectiveCwd()),
            "R-106: initial store cwd does not wipe adopted override before store diverges");
        var divergedProj = binding.onStoreStateChanged("s-new", "/ws/other", false);
        check("/ws/other".equals(divergedProj.effectiveCwd()) && binding.activeSessionOverrideSid().isEmpty(),
            "R-106: subsequent store cwd change clears expired override");

        // Delivery dedup & reset on attach
        binding.resetDeliveredFilesDir();
        check(binding.markFilesDirDelivered("/ws/other") && !binding.markFilesDirDelivered("/ws/other")
                && binding.markFilesDirDelivered(""),
            "R-106: filesDir delivery dedups identical values and allows clearing to empty");

        // 6. Shared WorkspaceProjectPicker model & NativeBridgeEventsHelper cleanup
        var modelDraft = WorkspaceProjectPicker.buildModel(projects, "p-a", false);
        check(modelDraft.checkedIndex() == 2 && modelDraft.labels()[2].startsWith("✓ ")
                && "p-a".equals(modelDraft.projectIds()[2]),
            "R-106: shared picker checks active project for draft");
        var modelNone = WorkspaceProjectPicker.buildModel(projects, "", true);
        check(modelNone.checkedIndex() == 0 && modelNone.labels()[0].startsWith("✓ ")
                && modelNone.projectIds()[0].isEmpty(),
            "R-106: shared picker checks unassigned option when no project bound");

        boolean bridgeStillHasProjectOps = false;
        for (var m : NativeBridgeEventsHelper.class.getDeclaredMethods()) {
            String n = m.getName();
            if ("openProjectPicker".equals(n) || "showProjectPickerDialog".equals(n)
                    || "handleSessionsMoved".equals(n) || "handleSurfaceMovedApi".equals(n)
                    || "handleProjectDeletedApi".equals(n) || "parseMovedSessionIdFromApiPath".equals(n)) {
                bridgeStillHasProjectOps = true;
            }
        }
        check(!bridgeStillHasProjectOps,
            "R-106: NativeBridgeEventsHelper no longer owns project picker or move/delete routing");
    }

    private static <T> List<String> runRealDiff(List<T> oldList, List<T> newList, DiffUtil.ItemCallback<T> itemCb) {
        DiffUtil.DiffResult res = DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override public int getOldListSize() { return oldList.size(); }
            @Override public int getNewListSize() { return newList.size(); }
            @Override public boolean areItemsTheSame(int oldPos, int newPos) {
                return itemCb.areItemsTheSame(oldList.get(oldPos), newList.get(newPos));
            }
            @Override public boolean areContentsTheSame(int oldPos, int newPos) {
                return itemCb.areContentsTheSame(oldList.get(oldPos), newList.get(newPos));
            }
            @Override public Object getChangePayload(int oldPos, int newPos) {
                return itemCb.getChangePayload(oldList.get(oldPos), newList.get(newPos));
            }
        }, true);
        List<String> ops = new ArrayList<>();
        res.dispatchUpdatesTo(new ListUpdateCallback() {
            @Override public void onInserted(int p, int c) { ops.add("ins:" + p + ":" + c); }
            @Override public void onRemoved(int p, int c) { ops.add("rem:" + p + ":" + c); }
            @Override public void onMoved(int f, int t) { ops.add("mov:" + f + "->" + t); }
            @Override public void onChanged(int p, int c, Object pl) { ops.add("chg:" + p + ":" + c + ":" + pl); }
        });
        return ops;
    }

    private static void testR114ListDifferReuseAndDiffContracts() {
        // 1. Adapter structure: both BookmarksPageView.BmAdapter and SessionsListAdapter use AsyncListDiffer<>(this, DIFF)
        // directly (no custom ListUpdateCallback wrapper class) and override payload onBindViewHolder
        Class<?> bmAdapterCls = null;
        for (Class<?> nested : BookmarksPageView.class.getDeclaredClasses()) {
            if ("BmAdapter".equals(nested.getSimpleName())) bmAdapterCls = nested;
        }
        check(bmAdapterCls != null, "R-114: BookmarksPageView.BmAdapter present");
        for (Class<?> adapterCls : List.of(bmAdapterCls, SessionsListAdapter.class)) {
            boolean hasDiffer = false;
            for (var f : adapterCls.getDeclaredFields()) {
                if (f.getType() == AsyncListDiffer.class) hasDiffer = true;
            }
            check(hasDiffer, "R-114: " + adapterCls.getSimpleName() + " owns AsyncListDiffer");
            boolean hasPayloadBind = false;
            try {
                adapterCls.getDeclaredMethod("onBindViewHolder", RecyclerView.ViewHolder.class, int.class, List.class);
                hasPayloadBind = true;
            } catch (NoSuchMethodException ignored) { /* checked below */ }
            check(hasPayloadBind, "R-114: " + adapterCls.getSimpleName() + " preserves payload onBindViewHolder override");
            for (Class<?> inner : adapterCls.getDeclaredClasses()) {
                check(!ListUpdateCallback.class.isAssignableFrom(inner),
                    "R-114: " + adapterCls.getSimpleName() + " must not declare manual ListUpdateCallback wrapper");
            }
        }

        // 2. BookmarksPageView row diff: empty -> loading -> populated -> move -> deleting change -> clear
        DiffUtil.ItemCallback<BookmarksPageView.BmRow> bmDiff = BookmarksPageView.rowDiffCallback();
        List<BookmarksPageView.BmRow> bmLoading = BookmarksPageView.buildRows(false, false, "", List.of(), List.of(), java.util.Set.of());
        List<BookmarksPageView.BmRow> bmEmpty = BookmarksPageView.buildRows(true, false, "", List.of(), List.of(), java.util.Set.of());
        check(bmLoading.size() == 1 && bmEmpty.size() == 1, "R-114: bookmarks loading/empty produce single EmptyRow");
        check(runRealDiff(bmLoading, bmEmpty, bmDiff).equals(List.of("chg:0:1:null")),
            "R-114: bookmarks loading->empty updates same EmptyRow in place");

        DrawerModels.BookmarkItem b1 = new DrawerModels.BookmarkItem("b1", "s1", "S1", "u1", 0L, 0, "assistant", "first", 200L);
        DrawerModels.BookmarkItem b2 = new DrawerModels.BookmarkItem("b2", "s2", "S2", "u2", 0L, 0, "user", "second", 100L);
        List<BookmarksPageView.BmRow> bmPop1 = BookmarksPageView.buildRows(true, false, "", List.of(b1, b2), List.of(), java.util.Set.of());
        List<BookmarksPageView.BmRow> bmPopDel = BookmarksPageView.buildRows(true, false, "", List.of(b1, b2), List.of(), java.util.Set.of("b2"));
        check(runRealDiff(bmPop1, bmPop1, bmDiff).isEmpty(), "R-114: identical bookmarks snapshot yields 0 diff ops");
        check(runRealDiff(bmPop1, bmPopDel, bmDiff).equals(List.of("chg:3:1:null")),
            "R-114: bookmarks deleting state change yields single in-place change");

        // Reorder b2 above b1 -> groups & items move cleanly
        List<BookmarksPageView.BmRow> bmMoved = BookmarksPageView.buildRows(true, false, "", List.of(b2, b1), List.of(), java.util.Set.of());
        List<String> bmMoveOps = runRealDiff(bmPop1, bmMoved, bmDiff);
        check(bmMoveOps.stream().anyMatch(op -> op.startsWith("mov:")),
            "R-114: reordering bookmarks emits move operations: " + bmMoveOps);

        // Defensive copy & empty -> null normalization for AsyncListDiffer
        List<BookmarksPageView.BmRow> mutableBm = new ArrayList<>(bmPop1);
        List<BookmarksPageView.BmRow> normBm = BookmarksPageView.normalizeSubmittedRows(mutableBm);
        mutableBm.clear();
        check(normBm != null && normBm.size() == bmPop1.size(),
            "R-114: BookmarksPageView.normalizeSubmittedRows defensively copies submitted list");
        check(BookmarksPageView.normalizeSubmittedRows(null) == null
                && BookmarksPageView.normalizeSubmittedRows(List.of()) == null,
            "R-114: BookmarksPageView.normalizeSubmittedRows maps null/empty to null");

        // Batch selection mode rows (group allSelected + item selected state & diff)
        DrawerModels.BookmarkItem b1b = new DrawerModels.BookmarkItem("b1b", "s1", "S1", "u1b", 10L, 0, "user", "second in s1", 150L);
        List<BookmarksPageView.BmRow> selPartial = BookmarksPageView.buildRows(
            true, false, "", List.of(b1, b1b, b2), List.of(), java.util.Set.of(), true, java.util.Set.of("b1", "b2"));
        List<BookmarksPageView.BmRow> selAllS1 = BookmarksPageView.buildRows(
            true, false, "", List.of(b1, b1b, b2), List.of(), java.util.Set.of(), true, java.util.Set.of("b1", "b1b", "b2"));
        BookmarksPageView.GroupRow gS1Partial = (BookmarksPageView.GroupRow) selPartial.get(0);
        BookmarksPageView.GroupRow gS1All = (BookmarksPageView.GroupRow) selAllS1.get(0);
        BookmarksPageView.GroupRow gS2All = (BookmarksPageView.GroupRow) selPartial.get(3);
        BookmarksPageView.ItemRow iB1 = (BookmarksPageView.ItemRow) selPartial.get(1);
        BookmarksPageView.ItemRow iB1b = (BookmarksPageView.ItemRow) selPartial.get(2);
        check(gS1Partial.selectMode() && !gS1Partial.allSelected() && gS1All.allSelected() && gS2All.allSelected(),
            "BookmarksPageView select mode tracks per-session group allSelected accurately");
        check(iB1.selectMode() && iB1.selected() && iB1b.selectMode() && !iB1b.selected(),
            "BookmarksPageView select mode tracks per-item selected state");
        check(!runRealDiff(selPartial, selAllS1, bmDiff).isEmpty(),
            "BookmarksPageView toggling selection emits diff updates for group and item rows");

        // Bookmark Markdown export response parsing
        NativeDrawerClient.ExportResult expOk = ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
            true, "{\"ok\":true,\"count\":2,\"file\":\"/shared/exports/bookmarks-20261226-151000.md\",\"shared\":true}", "", 1);
        check(expOk.ok() && expOk.count() == 2 && expOk.shared() && expOk.file().endsWith(".md"),
            "NativePagesClient.parseBookmarksExportBody parses successful Markdown export response");
        NativeDrawerClient.ExportResult expErr = ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
            false, "{\"ok\":false,\"message\":\"没有可导出的书签\"}", "http 400", 0);
        check(!expErr.ok() && "没有可导出的书签".equals(expErr.error()),
            "NativePagesClient.parseBookmarksExportBody surfaces server error message");
        NativeDrawerClient.ExportResult expNull = ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
            true, "null", "", 1);
        check(!expNull.ok() && !expNull.error().isEmpty(),
            "NativePagesClient.parseBookmarksExportBody rejects non-object JSON payload");
        NativeDrawerClient.ExportResult expNoFile = ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
            true, "{\"ok\":true,\"count\":1}", "", 1);
        check(!expNoFile.ok() && !expNoFile.error().isEmpty(),
            "NativePagesClient.parseBookmarksExportBody rejects response missing export file");
        NativeDrawerClient.ExportResult expArr = ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
            true, "[]", "", 1);
        check(!expArr.ok() && "invalid response".equals(expArr.error()),
            "NativePagesClient.parseBookmarksExportBody rejects JSON array as invalid response");
        NativeDrawerClient.ExportResult expOkFalse = ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
            true, "{\"ok\":false,\"file\":\"/tmp/x.md\",\"message\":\"导出受限\"}", "", 1);
        check(!expOkFalse.ok() && "导出受限".equals(expOkFalse.error()),
            "NativePagesClient.parseBookmarksExportBody rejects ok=false even on HTTP 200");
        NativeDrawerClient.ExportResult expEmptyErr = ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
            false, "", "http 507", 1);
        check(!expEmptyErr.ok() && "http 507".equals(expEmptyErr.error()),
            "NativePagesClient.parseBookmarksExportBody surfaces transport error on empty body");

        // L-01: strict fail-closed on blank/untrimmed/relative/traversal/non-.md file, non-string error object, invalid count
        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(true, "{\"ok\":true,\"file\":\"   \",\"count\":1}", "", 1).ok(),
            "L-01: rejects whitespace-only file");
        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(true, "{\"ok\":true,\"file\":\"/tmp/a.md\",\"count\":1,\"error\":{}}", "", 1).ok(),
            "L-01: rejects non-string error object");
        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(true, "{\"ok\":true,\"file\":\"relative/a.md\",\"count\":1}", "", 1).ok(),
            "L-01: rejects relative export file path");
        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(true, "{\"ok\":true,\"file\":\"/tmp/../etc/a.md\",\"count\":1}", "", 1).ok(),
            "L-01: rejects path traversal in export file");
        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(true, "{\"ok\":true,\"file\":\"/tmp/a.txt\",\"count\":1}", "", 1).ok(),
            "L-01: rejects non-.md export file");
        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(true, "{\"ok\":true,\"file\":\" /tmp/a.md \",\"count\":1}", "", 1).ok(),
            "L-01: rejects untrimmed export file");
        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(true, "{\"ok\":true,\"file\":\"/tmp/a.md\",\"count\":-1}", "", 1).ok(),
            "L-01: rejects negative export count");
        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(true, "{\"ok\":true,\"file\":\"/tmp/a.md\",\"count\":1.5}", "", 1).ok(),
            "L-01: rejects fractional export count");

        // M-09: BookmarksPageView.canAcceptSingleDelete blocks stale ViewHolder clicks during select/batch/export/destroyed/deleting/missing
        List<DrawerModels.BookmarkItem> curBms = List.of(b1, b2);
        check(BookmarksPageView.canAcceptSingleDelete(false, false, false, false, "b1", curBms, java.util.Set.of()),
            "M-09: accepts valid idle list-mode single delete");
        check(!BookmarksPageView.canAcceptSingleDelete(false, true, false, false, "b1", curBms, java.util.Set.of()),
            "M-09: rejects stale ViewHolder single delete after entering select mode");
        check(!BookmarksPageView.canAcceptSingleDelete(false, false, true, false, "b1", curBms, java.util.Set.of()),
            "M-09: rejects single delete while batchDeleting");
        check(!BookmarksPageView.canAcceptSingleDelete(false, false, false, true, "b1", curBms, java.util.Set.of()),
            "M-09: rejects single delete while exporting");
        check(!BookmarksPageView.canAcceptSingleDelete(true, false, false, false, "b1", curBms, java.util.Set.of()),
            "M-09: rejects single delete after destroy");
        check(!BookmarksPageView.canAcceptSingleDelete(false, false, false, false, "b1", curBms, java.util.Set.of("b1")),
            "M-09: rejects duplicate single delete while already deleting");
        check(!BookmarksPageView.canAcceptSingleDelete(false, false, false, false, "gone-id", curBms, java.util.Set.of()),
            "M-09: rejects single delete for ID absent from current dataset");

        // M-10: BookmarksPageView.ExportGate invalidates in-flight export on leave/back/destroy
        BookmarksPageView.ExportGate expGate = new BookmarksPageView.ExportGate();
        int eg1 = expGate.begin();
        check(expGate.isExporting(), "M-10: ExportGate active after begin");
        check(expGate.cancel() && !expGate.isExporting() && !expGate.cancel(),
            "M-10: onLeave cancel clears active export state once");
        check(!expGate.complete(eg1, false), "M-10: late callback after onLeave cancel is rejected");
        int eg2 = expGate.begin();
        check(expGate.complete(eg2, false) && !expGate.isExporting(),
            "M-10: fresh export after re-enter completes cleanly");
        int eg3 = expGate.begin();
        expGate.invalidateAll();
        check(!expGate.isExporting() && !expGate.complete(eg3, false),
            "M-10: invalidateAll on back/destroy blocks late callback");

        // Defensive mutability check: empty pruneSelection returns mutable Set supporting removeAll (OpenJDK 21 safe)
        java.util.Set<String> emptyPruned = BookmarksPageView.pruneSelection(java.util.Set.of(), List.of());
        emptyPruned.removeAll(java.util.Set.of("b1"));
        check(emptyPruned.isEmpty(), "BookmarksPageView.pruneSelection returns mutable set even when empty");

        // ChatJumpHighlight.resolveTargetBlockIndex: survives auto-older prepend index shifts
        check(ha.chi.neo.ui.chat.core.ChatJumpHighlight.resolveTargetBlockIndex(2, "a:bm:p0", 27, 35, false) == 27,
            "ChatJumpHighlight resolves shifted blockId index after older-page prepend");
        check(ha.chi.neo.ui.chat.core.ChatJumpHighlight.resolveTargetBlockIndex(2, "a:bm:p0", -1, 35, true) == -1,
            "ChatJumpHighlight retries when blockId is not yet committed during pending diff");
        check(ha.chi.neo.ui.chat.core.ChatJumpHighlight.resolveTargetBlockIndex(2, "", -1, 10, false) == 2,
            "ChatJumpHighlight preserves fallback index when targetBlockId is empty");

        // 3. SessionsListAdapter.DIFF: empty -> populated -> move -> badge/selection update -> clear
        DiffUtil.ItemCallback<SessionsPageLogic.Row> sessDiff = SessionsListAdapter.DIFF;
        SessionSummary s1 = new SessionSummary("s1", "Alpha", 200L, 0L, false, 12, "/ws/a");
        SessionSummary s2 = new SessionSummary("s2", "Beta", 100L, 0L, false, 8, "/ws/b");
        SessionsPageLogic.Row rEmpty = new SessionsPageLogic.EmptyRow("none", "ic_sessions", "Empty", "");
        SessionsPageLogic.Row rHdr = new SessionsPageLogic.GroupHeaderRow("today", "今天", 2, false, false);
        SessionsPageLogic.Row rS1 = new SessionsPageLogic.SessionRow(
            s1, false, false, false, SessionsPageLogic.LiveBadge.NONE, "", "", "", 0, "");
        SessionsPageLogic.Row rS2 = new SessionsPageLogic.SessionRow(
            s2, false, false, false, SessionsPageLogic.LiveBadge.NONE, "", "", "", 0, "");
        SessionsPageLogic.Row rS1Selected = new SessionsPageLogic.SessionRow(
            s1, true, true, true, SessionsPageLogic.LiveBadge.GENERATING, "", "", "", 0, "");

        List<SessionsPageLogic.Row> listEmpty = List.of(rEmpty);
        List<SessionsPageLogic.Row> listPop = List.of(rHdr, rS1, rS2);
        List<SessionsPageLogic.Row> listReordered = List.of(rHdr, rS2, rS1);
        List<SessionsPageLogic.Row> listUpdated = List.of(rHdr, rS1Selected, rS2);

        List<String> emptyToPop = runRealDiff(listEmpty, listPop, sessDiff);
        check(emptyToPop.contains("rem:0:1") && emptyToPop.contains("ins:0:3"),
            "R-114: sessions empty->populated removes empty row and inserts rows: " + emptyToPop);
        check(runRealDiff(listPop, listPop, sessDiff).isEmpty(),
            "R-114: identical sessions snapshot yields 0 diff ops");
        List<String> sessMoveOps = runRealDiff(listPop, listReordered, sessDiff);
        check(sessMoveOps.contains("mov:2->1") || sessMoveOps.contains("mov:1->2"),
            "R-114: reordering sessions emits move operation: " + sessMoveOps);
        check(runRealDiff(listPop, listUpdated, sessDiff).equals(List.of("chg:1:1:null")),
            "R-114: session selection/badge change emits single in-place change");

        List<SessionsPageLogic.Row> mutableSess = new ArrayList<>(listPop);
        List<SessionsPageLogic.Row> normSess = SessionsListAdapter.normalizeSubmittedRows(mutableSess);
        mutableSess.clear();
        check(normSess != null && normSess.size() == 3,
            "R-114: SessionsListAdapter.normalizeSubmittedRows defensively copies submitted list");
        check(SessionsListAdapter.normalizeSubmittedRows(null) == null
                && SessionsListAdapter.normalizeSubmittedRows(List.of()) == null,
            "R-114: SessionsListAdapter.normalizeSubmittedRows maps null/empty to null");
    }

    private static void testR115SegmentedOptionDisableAndReplayContracts() {
        // 1. Public API & structural separation: SegmentTrackView extracted, narrow disable API on SegmentedBar,
        // DeviceShizukuCard.setSegEnabled child-traversal helper removed
        try {
            check(FormControlsKit.SegmentedBar.class.getMethod("setOptionEnabled", String.class, boolean.class) != null,
                "R-115: SegmentedBar exposes public setOptionEnabled(String, boolean)");
            check(FormControlsKit.SegmentedBar.class.getMethod("isOptionEnabled", String.class) != null,
                "R-115: SegmentedBar exposes public isOptionEnabled(String)");
            check(FormControlsKit.SegmentedBar.class.getMethod("setEnabled", boolean.class) != null,
                "R-115: SegmentedBar exposes public setEnabled(boolean)");
        } catch (NoSuchMethodException e) {
            throw new AssertionError("R-115: missing SegmentedBar disable API", e);
        }
        for (Class<?> nested : FormControlsKit.SegmentedBar.class.getDeclaredClasses()) {
            check(!"TrackView".equals(nested.getSimpleName()),
                "R-115: TrackView moved out of FormControlsKit.SegmentedBar into SegmentTrackView");
        }
        for (var m : ha.chi.neo.ui.settings.DeviceShizukuCard.class.getDeclaredMethods()) {
            check(!"setSegEnabled".equals(m.getName()),
                "R-115: DeviceShizukuCard no longer has child-traversal setSegEnabled helper");
        }

        // 2. OptionEnabledState: per-option disable by ID, click blocking, alpha preservation
        SegmentTrackView.OptionEnabledState state = new SegmentTrackView.OptionEnabledState();
        List<String> clicks = new ArrayList<>();
        check(state.isGroupEnabled() && state.barAlpha() == 1f
                && state.isEffectivelyEnabled("direct") && state.optionAlpha("direct") == 1f,
            "R-115: initial state enables group and all options at alpha 1.0");

        state.setOptionEnabled("direct", false);
        check(state.isGroupEnabled() && state.barAlpha() == 1f
                && !state.isEffectivelyEnabled("direct") && state.optionAlpha("direct") == 0.38f
                && state.isEffectivelyEnabled("auto") && state.optionAlpha("auto") == 1f
                && state.isEffectivelyEnabled("loader") && state.optionAlpha("loader") == 1f,
            "R-115: disabling 'direct' dims only 'direct' to 0.38f without affecting siblings or bar alpha");

        check(!state.handleOptionClick("direct", clicks::add) && clicks.isEmpty(),
            "R-115: clicking disabled option 'direct' is blocked with 0 callbacks");
        check(state.handleOptionClick("loader", clicks::add) && clicks.equals(List.of("loader")),
            "R-115: clicking enabled sibling 'loader' invokes callback");

        // 3. Option rebuild / reorder / language label change replays disabled state by ID (not child index!)
        List<String> reorderedIds = List.of("loader", "auto", "direct");
        List<Boolean> replayedEnabled = new ArrayList<>();
        List<Float> replayedAlphas = new ArrayList<>();
        for (String id : reorderedIds) {
            replayedEnabled.add(state.isEffectivelyEnabled(id));
            replayedAlphas.add(state.optionAlpha(id));
        }
        check(replayedEnabled.equals(List.of(true, true, false))
                && replayedAlphas.equals(List.of(1f, 1f, 0.38f)),
            "R-115: rebuilding/reordering options replays disabled state by ID (not hardcoded index 1)");

        // 4. Whole-group disable composes with per-option disable and restores cleanly on re-enable
        state.setGroupEnabled(false);
        check(!state.isGroupEnabled() && state.barAlpha() == 0.45f
                && !state.isEffectivelyEnabled("auto") && !state.isEffectivelyEnabled("direct")
                && !state.isEffectivelyEnabled("loader")
                && state.optionAlpha("auto") == 1f && state.optionAlpha("direct") == 0.38f,
            "R-115: whole-group disable sets barAlpha=0.45f and blocks every option");
        clicks.clear();
        check(!state.handleOptionClick("auto", clicks::add) && !state.handleOptionClick("loader", clicks::add)
                && clicks.isEmpty(),
            "R-115: clicks on all options are blocked while group is disabled");

        state.setGroupEnabled(true);
        check(state.barAlpha() == 1f && state.isEffectivelyEnabled("auto") && state.isEffectivelyEnabled("loader")
                && !state.isEffectivelyEnabled("direct") && state.optionAlpha("direct") == 0.38f,
            "R-115: re-enabling group restores enabled options while preserving per-option 'direct' disable");

        // 5. Re-enabling individual option & null safety
        state.setOptionEnabled("direct", true);
        state.setOptionEnabled(null, false);
        check(state.isEffectivelyEnabled("direct") && state.optionAlpha("direct") == 1f
                && state.handleOptionClick("direct", clicks::add) && clicks.equals(List.of("direct")),
            "R-115: re-enabling 'direct' restores clickability and alpha=1.0 cleanly");
    }

    private static final class FakeDialogHandle implements PageDialogs.DialogHandle {
        boolean showing;
        boolean showSucceeds = true;
        RuntimeException showError;
        boolean dismissOnShowBeforeThrow;
        boolean fireDismissSync;
        int showCalls;
        int dismissCalls;
        Runnable onDismissCb;

        @Override public boolean isShowing() { return showing; }
        @Override public void show() {
            showCalls++;
            if (dismissOnShowBeforeThrow && onDismissCb != null) {
                showing = false;
                onDismissCb.run();
            }
            if (showError != null) throw showError;
            showing = showSucceeds;
        }
        @Override public void dismiss() {
            dismissCalls++;
            showing = false;
            if (fireDismissSync && onDismissCb != null) onDismissCb.run();
        }
        @Override public void setOnDismiss(Runnable onDismiss) { this.onDismissCb = onDismiss; }
        void triggerLateDismiss() {
            showing = false;
            if (onDismissCb != null) onDismissCb.run();
        }
    }

    private static void testR117PageDialogsSingleSettlementContracts() {
        // 1. Variant mapping & null context guard
        check("danger".equals(PageDialogs.okVariant(true)), "R-117: danger confirm maps to danger variant");
        check("primary".equals(PageDialogs.okVariant(false)), "R-117: normal confirm maps to primary variant");
        check(!PageDialogs.canShowInContext(null), "R-117: null context cannot show dialog");

        // 2. Normal confirm + rapid double/triple confirm + late onDismiss + cancel after confirm -> strictly 1 onOk, 0 onCancel
        PageDialogs.Slot slot = new PageDialogs.Slot();
        AtomicInteger ok1 = new AtomicInteger(), can1 = new AtomicInteger();
        FakeDialogHandle h1 = new FakeDialogHandle();
        h1.fireDismissSync = true;
        PageDialogs.ConfirmSession s1 = slot.openConfirm(true, s -> h1, ok1::incrementAndGet, can1::incrementAndGet);
        check(s1 != null && s1.isActive() && slot.isShowing() && !s1.isSettled(), "R-117: confirm dialog active while showing");
        s1.confirm();
        s1.confirm();
        s1.cancel();
        h1.triggerLateDismiss();
        check(ok1.get() == 1 && can1.get() == 0 && s1.isConfirmed() && !s1.isCancelled() && !slot.isShowing() && h1.dismissCalls == 1,
            "R-117: repeat confirm + cancel + late dismiss settles strictly once as confirmed");

        // 3. Explicit cancel + repeat cancel + confirm after cancel + late onDismiss -> strictly 0 onOk, 1 onCancel
        AtomicInteger ok2 = new AtomicInteger(), can2 = new AtomicInteger();
        FakeDialogHandle h2 = new FakeDialogHandle();
        PageDialogs.ConfirmSession s2 = slot.openConfirm(true, s -> h2, ok2::incrementAndGet, can2::incrementAndGet);
        s2.cancel();
        s2.cancel();
        s2.confirm();
        h2.triggerLateDismiss();
        check(ok2.get() == 0 && can2.get() == 1 && s2.isCancelled() && !s2.isConfirmed() && !slot.isShowing(),
            "R-117: repeat cancel + confirm + late dismiss settles strictly once as cancelled");

        // 4. External dismiss (outside tap / system back / header close) + duplicate onDismiss -> strictly 1 onCancel
        AtomicInteger ok3 = new AtomicInteger(), can3 = new AtomicInteger();
        FakeDialogHandle h3 = new FakeDialogHandle();
        PageDialogs.ConfirmSession s3 = slot.openConfirm(true, s -> h3, ok3::incrementAndGet, can3::incrementAndGet);
        h3.triggerLateDismiss();
        h3.triggerLateDismiss();
        s3.confirm();
        check(ok3.get() == 0 && can3.get() == 1 && s3.isCancelled() && !slot.isShowing(),
            "R-117: external dismiss settles strictly once as cancelled");

        // 5. onBackPressed intercepts showing dialog once and returns false when idle
        AtomicInteger ok4 = new AtomicInteger(), can4 = new AtomicInteger();
        FakeDialogHandle h4 = new FakeDialogHandle();
        slot.openConfirm(true, s -> h4, ok4::incrementAndGet, can4::incrementAndGet);
        check(slot.onBackPressed() && ok4.get() == 0 && can4.get() == 1 && !slot.isShowing(),
            "R-117: onBackPressed settles showing dialog as cancel");
        h4.triggerLateDismiss();
        check(can4.get() == 1 && !slot.onBackPressed(),
            "R-117: late dismiss after back does not re-cancel and idle onBackPressed returns false");

        // 6. canShow == false settles immediately as cancel without constructing handle
        AtomicInteger ok5 = new AtomicInteger(), can5 = new AtomicInteger(), built5 = new AtomicInteger();
        PageDialogs.ConfirmSession s5 = slot.openConfirm(false, s -> { built5.incrementAndGet(); return new FakeDialogHandle(); },
            ok5::incrementAndGet, can5::incrementAndGet);
        check(s5 != null && s5.isCancelled() && built5.get() == 0 && ok5.get() == 0 && can5.get() == 1 && !slot.isShowing(),
            "R-117: unshowable context skips dialog creation and rolls back once");

        // 7. show() throws RuntimeException (e.g. BadTokenException) -> settles once as cancel even with late dismiss
        AtomicInteger ok6 = new AtomicInteger(), can6 = new AtomicInteger();
        FakeDialogHandle h6 = new FakeDialogHandle();
        h6.showError = new IllegalStateException("BadTokenException");
        PageDialogs.ConfirmSession s6 = slot.openConfirm(true, s -> h6, ok6::incrementAndGet, can6::incrementAndGet);
        h6.triggerLateDismiss();
        check(s6 != null && s6.isCancelled() && ok6.get() == 0 && can6.get() == 1 && !slot.isShowing(),
            "R-117: show() throw settles strictly once as cancel");

        // 8. show() fires synchronous onDismiss before throwing -> still strictly 1 cancel
        AtomicInteger ok7 = new AtomicInteger(), can7 = new AtomicInteger();
        FakeDialogHandle h7 = new FakeDialogHandle();
        h7.dismissOnShowBeforeThrow = true;
        h7.showError = new IllegalArgumentException("window gone");
        slot.openConfirm(true, s -> h7, ok7::incrementAndGet, can7::incrementAndGet);
        check(ok7.get() == 0 && can7.get() == 1 && !slot.isShowing(),
            "R-117: sync dismiss + throw during show() still settles strictly once");

        // 9. show() returns silently with isShowing() == false & factory throws -> both settle once as cancel
        AtomicInteger can8 = new AtomicInteger(), can9 = new AtomicInteger();
        FakeDialogHandle h8 = new FakeDialogHandle();
        h8.showSucceeds = false;
        slot.openConfirm(true, s -> h8, null, can8::incrementAndGet);
        slot.openConfirm(true, s -> { throw new IllegalStateException("ctor fail"); }, null, can9::incrementAndGet);
        check(can8.get() == 1 && can9.get() == 1 && !slot.isShowing(),
            "R-117: silent non-showing and factory failure each settle once as cancel");

        // 10. Replacement dialog: old settles once; delayed old onDismiss must NOT clear new dialog
        AtomicInteger oldCan = new AtomicInteger(), newOk = new AtomicInteger(), newCan = new AtomicInteger();
        FakeDialogHandle hOld = new FakeDialogHandle(), hNew = new FakeDialogHandle();
        slot.openConfirm(true, s -> hOld, null, oldCan::incrementAndGet);
        PageDialogs.ConfirmSession sNew = slot.openConfirm(true, s -> hNew, newOk::incrementAndGet, newCan::incrementAndGet);
        check(oldCan.get() == 1 && newCan.get() == 0 && slot.isShowing() && sNew.isActive(),
            "R-117: opening replacement dialog cancels old dialog once and activates new dialog");
        hOld.triggerLateDismiss();
        check(oldCan.get() == 1 && newCan.get() == 0 && slot.isShowing() && sNew.isActive(),
            "R-117: late dismiss of replaced dialog does not clear active replacement");
        sNew.confirm();
        check(newOk.get() == 1 && newCan.get() == 0 && !slot.isShowing(),
            "R-117: replacement dialog confirms cleanly");

        // 11. onOk opening a follow-up dialog synchronously: old delayed dismiss does not clobber follow-up
        AtomicInteger followCan = new AtomicInteger();
        FakeDialogHandle hFirst = new FakeDialogHandle(), hFollow = new FakeDialogHandle();
        PageDialogs.ConfirmSession[] followRef = new PageDialogs.ConfirmSession[1];
        PageDialogs.ConfirmSession sFirst = slot.openConfirm(true, s -> hFirst, () -> {
            followRef[0] = slot.openConfirm(true, s -> hFollow, null, followCan::incrementAndGet);
        }, null);
        sFirst.confirm();
        hFirst.triggerLateDismiss();
        check(followRef[0] != null && followRef[0].isActive() && slot.isShowing() && followCan.get() == 0,
            "R-117: confirm callback opening follow-up dialog is isolated from old dialog late dismiss");

        // 12. Tracked custom dialog shares slot mutex & old-dismiss isolation
        FakeDialogHandle hTracked = new FakeDialogHandle();
        check(slot.openTracked(true, hTracked) && followCan.get() == 1 && slot.isShowing(),
            "R-117: openTracked settles prior confirm once and takes slot");
        hFollow.triggerLateDismiss();
        check(slot.isShowing() && followCan.get() == 1,
            "R-117: late dismiss of prior confirm does not clear tracked dialog");
        check(slot.onBackPressed() && !slot.isShowing() && hTracked.dismissCalls == 1,
            "R-117: onBackPressed dismisses tracked dialog");

        // 13. destroy() suppresses all callbacks (active dialog, late dismiss, stale confirm/cancel, future opens)
        AtomicInteger dOk = new AtomicInteger(), dCan = new AtomicInteger(), afterCan = new AtomicInteger();
        FakeDialogHandle hDest = new FakeDialogHandle();
        PageDialogs.ConfirmSession sDest = slot.openConfirm(true, s -> hDest, dOk::incrementAndGet, dCan::incrementAndGet);
        slot.destroy();
        hDest.triggerLateDismiss();
        sDest.confirm();
        sDest.cancel();
        PageDialogs.ConfirmSession afterDestroy = slot.openConfirm(true, s -> new FakeDialogHandle(),
            dOk::incrementAndGet, afterCan::incrementAndGet);
        check(slot.isDestroyed() && afterDestroy == null && hDest.dismissCalls == 1
                && dOk.get() == 0 && dCan.get() == 0 && afterCan.get() == 0,
            "R-117: destroy() dismisses cleanly with zero callbacks and rejects subsequent opens");

        // 14. Structural contract: migrated panes own PageDialogs.Slot and dropped hand-rolled confirm helpers
        for (Class<?> hostCls : List.of(
                ha.chi.neo.ui.settings.DeviceSettingsPane.class,
                ha.chi.neo.ui.settings.UpdateSettingsPane.class)) {
            boolean hasSlot = false;
            for (var f : hostCls.getDeclaredFields()) {
                if (f.getType() == PageDialogs.Slot.class) hasSlot = true;
            }
            check(hasSlot, "R-117: " + hostCls.getSimpleName() + " owns PageDialogs.Slot");
        }
    }

    private static void testR119UsageEnergyDirectEntryContracts() {
        // 1. UsageSettingsPane merged overview entry + dedicated sub="energy" routing
        check("".equals(UsageSettingsPane.resolveUsageSub(false)),
            "R-119: overview usage entry resolves to empty sub");
        check("energy".equals(UsageSettingsPane.resolveUsageSub(true)),
            "R-119: energy detail entry resolves to sub=\"energy\"");
        List<String> opened = new ArrayList<>();
        SettingsHost fakeHost = (SettingsHost) Proxy.newProxyInstance(
            SettingsHost.class.getClassLoader(),
            new Class<?>[] { SettingsHost.class },
            (proxy, method, args) -> {
                if ("openPage".equals(method.getName())) {
                    opened.add(args[0] + ":" + args[1]);
                    return null;
                }
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                return null;
            });
        UsageSettingsPane.openUsageEntry(fakeHost, false);
        UsageSettingsPane.openUsageEntry(fakeHost, true);
        UsageSettingsPane.openUsageEntry(null, true);
        check(opened.equals(List.of("usage:", "usage:energy")),
            "R-119: openUsageEntry routes overview -> usage:\"\" and energy -> usage:\"energy\" without new routes");
        for (var f : UsageSettingsPane.class.getDeclaredFields()) {
            check(!"statsRow".equals(f.getName()) && !"statsBtn".equals(f.getName()),
                "R-119: duplicate statsRow/statsBtn removed from UsageSettingsPane");
        }

        // 2. UsagePageView.isEnergySub normalization
        check(UsagePageView.isEnergySub("energy") && UsagePageView.isEnergySub("ENERGY")
                && UsagePageView.isEnergySub("  energy  "),
            "R-119: isEnergySub accepts canonical/case-insensitive/trimmed energy token");
        check(!UsagePageView.isEnergySub(null) && !UsagePageView.isEnergySub("")
                && !UsagePageView.isEnergySub("   ") && !UsagePageView.isEnergySub("overview")
                && !UsagePageView.isEnergySub("energy-detail"),
            "R-119: isEnergySub rejects empty/null/unrelated sub targets");

        // 3. Scroll coordinate clamping & detached safety
        check(UsagePageView.computeRelativeTop(null, null) == -1,
            "R-119: computeRelativeTop(null, null) fails closed to -1");
        check(UsagePageView.computeScrollTargetY(-1, 36, 2400, 800) == -1,
            "R-119: negative relativeTop returns -1 (no scroll)");
        check(UsagePageView.computeScrollTargetY(1200, 36, 2400, 800) == 1164,
            "R-119: scroll target applies top breathing gap cleanly");
        check(UsagePageView.computeScrollTargetY(1900, 36, 2400, 800) == 1600,
            "R-119: scroll target clamps to maxScroll (contentH - viewportH)");
        check(UsagePageView.computeScrollTargetY(400, 36, 600, 800) == 0,
            "R-119: scroll target clamps to 0 when content fits inside viewport");
        check(UsagePageView.computeScrollTargetY(20, 36, 2400, 800) == 0,
            "R-119: scroll target never goes negative when relTop < topGap");

        // 4. Per-visit EnergyFocusTracker lifecycle: overview, direct energy, settle once, no retry re-yank
        UsagePageView.EnergyFocusTracker ft = new UsagePageView.EnergyFocusTracker();
        int vOverview = ft.onEnter("");
        check(vOverview == 1 && !ft.isEnergyTarget() && !ft.canScroll(vOverview) && ft.pendingLoads() == 0
                && !ft.onInitialLoadSettled(vOverview, UsagePageView.EnergyFocusTracker.LOAD_ENERGY),
            "R-119: overview visit does not arm energy scroll or load tracking");

        int vEnergy = ft.onEnter("energy");
        check(vEnergy == 2 && ft.isEnergyTarget() && ft.canScroll(vEnergy) && !ft.canScroll(vOverview)
                && ft.pendingLoads() == UsagePageView.EnergyFocusTracker.LOAD_ALL,
            "R-119: energy visit arms all 3 initial loads and invalidates prior visit");

        // Early scroll before loads settle keeps scrollActive=true so async layout shifts can re-align
        ft.markScrollExecuted(vEnergy);
        check(ft.canScroll(vEnergy), "R-119: early scroll keeps focus active until initial loads settle");

        // Arbitrary completion order: ACCOUNT -> USAGE -> ENERGY, each settles strictly once
        check(ft.onInitialLoadSettled(vEnergy, UsagePageView.EnergyFocusTracker.LOAD_ACCOUNT)
                && !ft.onInitialLoadSettled(vEnergy, UsagePageView.EnergyFocusTracker.LOAD_ACCOUNT),
            "R-119: LOAD_ACCOUNT settles once per visit");
        check(ft.onInitialLoadSettled(vEnergy, UsagePageView.EnergyFocusTracker.LOAD_USAGE)
                && !ft.onInitialLoadSettled(vEnergy, UsagePageView.EnergyFocusTracker.LOAD_USAGE),
            "R-119: LOAD_USAGE settles once per visit");
        check(ft.onInitialLoadSettled(vEnergy, UsagePageView.EnergyFocusTracker.LOAD_ENERGY)
                && !ft.onInitialLoadSettled(vEnergy, UsagePageView.EnergyFocusTracker.LOAD_ENERGY)
                && ft.pendingLoads() == 0,
            "R-119: LOAD_ENERGY settles once per visit and drains pendingLoads");
        check(ft.canScroll(vEnergy),
            "R-119: final post-layout scroll remains authorized right after last load settles");
        ft.markScrollExecuted(vEnergy);
        check(!ft.canScroll(vEnergy)
                && !ft.onInitialLoadSettled(0, UsagePageView.EnergyFocusTracker.LOAD_ENERGY)
                && !ft.onInitialLoadSettled(vEnergy, UsagePageView.EnergyFocusTracker.LOAD_ENERGY),
            "R-119: after final scroll completes, retries/polls/view switches never re-trigger scroll");

        // 5. User touch/drag immediately cancels pending auto-scroll
        int vDrag = ft.onEnter("energy");
        check(ft.onInitialLoadSettled(vDrag, UsagePageView.EnergyFocusTracker.LOAD_ACCOUNT),
            "R-119: pre-drag load settlement allowed");
        ft.onUserScroll();
        check(!ft.canScroll(vDrag) && ft.pendingLoads() == 0
                && !ft.onInitialLoadSettled(vDrag, UsagePageView.EnergyFocusTracker.LOAD_USAGE)
                && !ft.onInitialLoadSettled(vDrag, UsagePageView.EnergyFocusTracker.LOAD_ENERGY),
            "R-119: user drag cancels pending scroll and blocks remaining async height re-align");

        // 6. Rapid page switch / onLeave invalidates stale visit immediately
        int vQuick = ft.onEnter("energy");
        ft.onLeave();
        check(ft.visitSeq() > vQuick && !ft.isEnergyTarget() && !ft.canScroll(vQuick)
                && !ft.canScroll(ft.visitSeq()) && ft.pendingLoads() == 0
                && !ft.onInitialLoadSettled(vQuick, UsagePageView.EnergyFocusTracker.LOAD_ENERGY),
            "R-119: onLeave invalidates visit token and cancels stale scroll/IO");

        // 7. Re-enter energy after leave -> fresh visit; re-enter overview over active energy -> cancels energy
        int vReenter = ft.onEnter("energy");
        check(vReenter > vQuick && ft.isEnergyTarget() && ft.canScroll(vReenter) && !ft.canScroll(vQuick),
            "R-119: returning and re-entering energy starts fresh visit cleanly");
        int vSwitchOverview = ft.onEnter("");
        check(vSwitchOverview > vReenter && !ft.isEnergyTarget() && !ft.canScroll(vReenter)
                && !ft.canScroll(vSwitchOverview) && ft.pendingLoads() == 0,
            "R-119: direct re-entry to overview invalidates prior energy focus");

        // 8. Idempotent expand API exists on EnergySectionView (no callback / no toggle collapse)
        try {
            var ensureMethod = UsageChartsView.EnergySectionView.class.getMethod("ensureDetailOpen");
            check(ensureMethod.getReturnType() == boolean.class,
                "R-119: EnergySectionView.ensureDetailOpen() exposes idempotent boolean contract");
        } catch (NoSuchMethodException e) {
            check(false, "R-119: missing EnergySectionView.ensureDetailOpen(): " + e);
        }
    }

    private static void testR123AutoCompactConvergenceContracts() throws IOException {
        // 1. AutoCompactMath exact formatting, grouped-number parsing, and clamped toast keys
        check("0".equals(SettingsProviderModels.AutoCompactMath.formatExactTokens(-10))
                && "0".equals(SettingsProviderModels.AutoCompactMath.formatExactTokens(0))
                && "175,000".equals(SettingsProviderModels.AutoCompactMath.formatExactTokens(175_000))
                && "1,000,000".equals(SettingsProviderModels.AutoCompactMath.formatExactTokens(1_000_000)),
            "R-123: formatExactTokens formats grouped integers safely");
        check("500".equals(SettingsProviderModels.AutoCompactMath.formatCompactWithExact(500))
                && "175k (175,000)".equals(SettingsProviderModels.AutoCompactMath.formatCompactWithExact(175_000))
                && "1.00M (1,000,000)".equals(SettingsProviderModels.AutoCompactMath.formatCompactWithExact(1_000_000)),
            "R-123: formatCompactWithExact pairs compact and exact token count");
        check("".equals(SettingsProviderModels.AutoCompactMath.formatExactInput(0))
                && "".equals(SettingsProviderModels.AutoCompactMath.formatExactInput(-1))
                && "175000".equals(SettingsProviderModels.AutoCompactMath.formatExactInput(175_000)),
            "R-123: formatExactInput emits plain digits or empty string");

        var grouped = SettingsProviderModels.AutoCompactMath.parseManualInput(" 175,000 ");
        var underscored = SettingsProviderModels.AutoCompactMath.parseManualInput("250_000");
        var lowOob = SettingsProviderModels.AutoCompactMath.parseManualInput("50,000");
        var highOob = SettingsProviderModels.AutoCompactMath.parseManualInput("1,500,000");
        var clearedBlank = SettingsProviderModels.AutoCompactMath.parseManualInput("   ");
        var clearedZero = SettingsProviderModels.AutoCompactMath.parseManualInput("0");
        check(Integer.valueOf(175_000).equals(grouped.value()) && grouped.clampedFlag() == 0
                && Integer.valueOf(250_000).equals(underscored.value()) && underscored.clampedFlag() == 0,
            "R-123: parseManualInput accepts pasted comma/underscore exact token numbers");
        check(Integer.valueOf(100_000).equals(lowOob.value()) && lowOob.clampedFlag() == -1
                && Integer.valueOf(1_000_000).equals(highOob.value()) && highOob.clampedFlag() == 1
                && clearedBlank.value() == null && clearedBlank.clampedFlag() == 0
                && clearedZero.value() == null && clearedZero.clampedFlag() == 0,
            "R-123: parseManualInput clamps low/high OOB and clears blank/zero to null");
        check("压缩线最小 100k，已按 100k 存".equals(SettingsProviderModels.AutoCompactMath.clampedToastKey(-1))
                && "压缩线最大 1M，已按 1M 存".equals(SettingsProviderModels.AutoCompactMath.clampedToastKey(1))
                && "已保存".equals(SettingsProviderModels.AutoCompactMath.clampedToastKey(0)),
            "R-123: clampedToastKey maps low/high/normal flags accurately");

        // 2. resolveDisplay covers known window, OOB > window, default, small custom window, and unknown window
        var knownSet = SettingsProviderModels.AutoCompactMath.resolveDisplay(200_000, 175_000, 160_000, true);
        check(knownSet.mode() == SettingsProviderModels.AutoCompactMath.DisplayMode.KNOWN_SET
                && knownSet.displayTokens() == 175_000 && knownSet.windowPercent() == 88
                && knownSet.showSlider() && knownSet.showClear() && "175000".equals(knownSet.exactInput()),
            "R-123: known window + exact custom value keeps slider, clear, and exact input synced");

        var knownOverWin = SettingsProviderModels.AutoCompactMath.resolveDisplay(200_000, 300_000, 160_000, true);
        check(knownOverWin.mode() == SettingsProviderModels.AutoCompactMath.DisplayMode.KNOWN_SET
                && knownOverWin.displayTokens() == 300_000 && knownOverWin.windowPercent() == 150
                && knownOverWin.showSlider() && knownOverWin.showClear() && "300000".equals(knownOverWin.exactInput()),
            "R-123: known window preserves exact stored autoCompactWindow even when exceeding model window");

        var knownDef = SettingsProviderModels.AutoCompactMath.resolveDisplay(200_000, 0, 160_000, true);
        check(knownDef.mode() == SettingsProviderModels.AutoCompactMath.DisplayMode.KNOWN_DEFAULT
                && knownDef.displayTokens() == 160_000 && knownDef.windowPercent() == 80
                && knownDef.showSlider() && !knownDef.showClear() && "".equals(knownDef.exactInput()),
            "R-123: known window default state hides clear and shows default tokens");

        var knownAuto = SettingsProviderModels.AutoCompactMath.resolveDisplay(200_000, 0, 0, false);
        check(knownAuto.mode() == SettingsProviderModels.AutoCompactMath.DisplayMode.KNOWN_AUTO
                && knownAuto.showSlider() && !knownAuto.showClear() && "".equals(knownAuto.exactInput()),
            "R-123: known window without default resolves to KNOWN_AUTO");

        var smallWinDef = SettingsProviderModels.AutoCompactMath.resolveDisplay(80_000, 0, 40_000, true);
        check(smallWinDef.mode() == SettingsProviderModels.AutoCompactMath.DisplayMode.KNOWN_DEFAULT
                && smallWinDef.displayTokens() == 40_000 && smallWinDef.windowPercent() == 50
                && !smallWinDef.showSlider() && !smallWinDef.showClear(),
            "R-123: small known custom window (<=100k) hides slider without falsely claiming unknown window");

        var smallWinSet = SettingsProviderModels.AutoCompactMath.resolveDisplay(80_000, 100_000, 40_000, true);
        check(smallWinSet.mode() == SettingsProviderModels.AutoCompactMath.DisplayMode.KNOWN_SET
                && !smallWinSet.showSlider() && smallWinSet.showClear() && "100000".equals(smallWinSet.exactInput()),
            "R-123: small known custom window with set value exposes exact input and clear");

        var unknownSet = SettingsProviderModels.AutoCompactMath.resolveDisplay(0, 250_000, 0, true);
        check(unknownSet.mode() == SettingsProviderModels.AutoCompactMath.DisplayMode.UNKNOWN_SET
                && unknownSet.displayTokens() == 250_000 && !unknownSet.showSlider()
                && unknownSet.showClear() && "250000".equals(unknownSet.exactInput()),
            "R-123: unknown window with set value resolves to UNKNOWN_SET with exact input and clear");

        var unknownAcp = SettingsProviderModels.AutoCompactMath.resolveDisplay(0, 0, 0, true);
        var unknownNonAcp = SettingsProviderModels.AutoCompactMath.resolveDisplay(0, 0, 0, false);
        check(unknownAcp.mode() == SettingsProviderModels.AutoCompactMath.DisplayMode.UNKNOWN_ACP_EMPTY
                && !unknownAcp.showSlider() && !unknownAcp.showClear()
                && unknownNonAcp.mode() == SettingsProviderModels.AutoCompactMath.DisplayMode.UNKNOWN_AUTO
                && !unknownNonAcp.showSlider() && !unknownNonAcp.showClear(),
            "R-123: unknown empty window distinguishes ACP vs non-ACP default display");

        // 3. BehaviorSettingsPane read-only summary formatting and category jump routing
        check("默认".equals(BehaviorSettingsPane.formatAutoCompactSummary(0, "默认"))
                && "默认".equals(BehaviorSettingsPane.formatAutoCompactSummary(-100, "默认"))
                && "".equals(BehaviorSettingsPane.formatAutoCompactSummary(0, null))
                && "175k (175,000)".equals(BehaviorSettingsPane.formatAutoCompactSummary(175_000, "默认"))
                && "1.00M (1,000,000)".equals(BehaviorSettingsPane.formatAutoCompactSummary(1_000_000, "Default")),
            "R-123: BehaviorSettingsPane read-only summary displays exact tokens or localized default");

        List<String> switched = new ArrayList<>();
        SettingsHost switchHost = (SettingsHost) Proxy.newProxyInstance(
            SettingsHost.class.getClassLoader(),
            new Class<?>[] { SettingsHost.class },
            (proxy, method, args) -> {
                if ("switchCategory".equals(method.getName())) {
                    switched.add(String.valueOf(args[0]));
                    return null;
                }
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                return null;
            });
        BehaviorSettingsPane.openAutoCompactSettings(switchHost);
        BehaviorSettingsPane.openAutoCompactSettings(null);
        check(switched.equals(List.of("provider")) && "provider".equals(BehaviorSettingsPane.AUTO_COMPACT_TARGET_CAT),
            "R-123: BehaviorSettingsPane jumps to provider category via host.switchCategory(\"provider\")");

        // 4. Single-writer & parity structural contracts (zero duplicate autoCompactWindow writer in BehaviorSettingsPane)
        for (var f : BehaviorSettingsPane.class.getDeclaredFields()) {
            String n = f.getName();
            check(!"compactInput".equals(n) && !"compactSaveBtn".equals(n)
                    && !"compactGen".equals(n) && !"compactInputBg".equals(n),
                "R-123: duplicate autoCompactWindow editor field removed from BehaviorSettingsPane: " + n);
        }
        for (var m : BehaviorSettingsPane.class.getDeclaredMethods()) {
            check(!"saveAutoCompactInput".equals(m.getName()),
                "R-123: duplicate saveAutoCompactInput removed from BehaviorSettingsPane");
        }
        String behaviorSrc = readRepoFile("android/java/ha/chi/neo/ui/settings/BehaviorSettingsPane.java");
        check(!behaviorSrc.contains("\"autoCompactWindow\""),
            "R-123: BehaviorSettingsPane never writes autoCompactWindow (single writer in ProviderSettingsPane)");
        String sliderSrc = readRepoFile("android/java/ha/chi/neo/ui/settings/AutoCompactSliderView.java");
        check(sliderSrc.contains("manualBox.setVisibility(VISIBLE)")
                && !sliderSrc.contains("manualBox.setVisibility(known ? GONE : VISIBLE)"),
            "R-123: AutoCompactSliderView keeps exact input + save/clear available even when window is known");
        try {
            AutoCompactSliderView.class.getMethod("setCommitListener", AutoCompactSliderView.CommitListener.class);
            AutoCompactSliderView.class.getMethod("clearInputFocus");
            check(true, "R-123: AutoCompactSliderView exposes CommitListener and clearInputFocus APIs");
        } catch (NoSuchMethodException e) {
            check(false, "R-123: AutoCompactSliderView missing parity API: " + e);
        }
        String providerSrc = readRepoFile("android/java/ha/chi/neo/ui/settings/ProviderSettingsPane.java");
        check(providerSrc.contains("\"autoCompactWindow\"")
                && providerSrc.contains("setCommitListener")
                && providerSrc.contains("acSlider.clearInputFocus()"),
            "R-123: ProviderSettingsPane is the sole autoCompactWindow committer and clears focus on leave");
    }

    private static void testHostUrlPolicyAndEdgeInsetsContracts() throws IOException {
        // 1. HostUrlPolicy: local gateway URL detection across IPv4/IPv6/inet_aton/custom-port variants
        for (String gw : List.of(
            "http://127.0.0.2:9893/",
            "http://127.0.0.1:9893/api/status",
            "http://localhost:9895/x",
            "http://LOCALHOST.:9893/",
            "http://sub.localhost:9893/",
            "http://0x7f000001:9893/",
            "http://2130706434:9893/",
            "http://127.2:9893/",
            "http://0177.0.0.1:9893/",
            "http://0.0.0.0:9893/",
            "http://[::1]:9893/",
            "http://[::]:9893/",
            "http://[::ffff:127.0.0.1]:9893/",
            "http://[0:0:0:0:0:ffff:127.0.0.2]:9895/",
            "http://127.0.0.1:009893/",
            "http://127.0.0.2:18080/custom"
        )) {
            check(HostUrlPolicy.isGatewayUrl(gw, 18080), "HostUrlPolicy blocks local gateway URL: " + gw);
            check(HostUrlPolicy.isForbiddenBrowserUrl(gw, 18080), "HostUrlPolicy forbids browser access to gateway URL: " + gw);
        }

        // 2. HostUrlPolicy: external links & local non-gateway dev servers allowed
        for (String ok : List.of(
            "https://example.com/docs",
            "http://example.com:9893/public",
            "https://api.github.com/repos",
            "http://127.0.0.1:8080/dev",
            "http://localhost:3000/app",
            "http://[::1]:5173/"
        )) {
            check(!HostUrlPolicy.isGatewayUrl(ok, 9893), "HostUrlPolicy allows non-gateway URL: " + ok);
            check(!HostUrlPolicy.isForbiddenBrowserUrl(ok, 9893), "HostUrlPolicy allows browser navigation to: " + ok);
        }

        // 3. HostUrlPolicy: dangerous schemes & malformed/obfuscated URLs blocked by isForbiddenBrowserUrl
        for (String bad : List.of(
            "file:///etc/passwd",
            "content://ha.chi.neo.docs/workspace/a.txt",
            "javascript:alert(1)",
            "vbscript:msgbox(1)",
            "view-source:https://example.com",
            "filesystem:https://example.com/temporary/a.txt",
            "http:127.0.0.2:9893",
            "https://evil.com\\@example.com/",
            "//127.0.0.2:9893/",
            "http://127.0.0.2:8080/legacy-dot2",
            "http://127.2:8080/",
            "http://[::ffff:127.0.0.2]:8080/",
            "https://example.com/\r\nX-Inject:1",
            "   "
        )) {
            check(HostUrlPolicy.isForbiddenBrowserUrl(bad, 9893), "HostUrlPolicy forbids dangerous/malformed URL: " + bad);
        }

        // 4. Custom non-special schemes (e.g. mailto / myapp) parse cleanly as non-malformed, non-gateway, non-forbidden-browser
        HostUrlPolicy.SecurityUrl mailto = HostUrlPolicy.parseSecurityUrl("mailto:user@example.com");
        check(!mailto.malformed() && "mailto".equals(mailto.scheme()) && mailto.host() == null
                && !HostUrlPolicy.isGatewayUrl("mailto:user@example.com", 9893)
                && !HostUrlPolicy.isForbiddenBrowserUrl("mailto:user@example.com", 9893),
            "HostUrlPolicy parses non-special custom scheme cleanly without false gateway block");
        HostUrlPolicy.SecurityUrl deep = HostUrlPolicy.parseSecurityUrl("myapp://open/item?id=1");
        check(!deep.malformed() && "myapp".equals(deep.scheme()) && "open".equals(deep.host()) && deep.port() == -1
                && !HostUrlPolicy.isGatewayUrl("myapp://open/item?id=1", 9893),
            "HostUrlPolicy parses custom scheme with authority cleanly");

        // 5. uiHost parameterization: 127.0.0.2 default vs 127.0.0.1 fallback mode
        check(HostUrlPolicy.isUiHostUrl("http://127.0.0.2:8080/a", "127.0.0.2")
                && !HostUrlPolicy.isUiHostUrl("http://127.0.0.1:8080/a", "127.0.0.2")
                && HostUrlPolicy.isUiHostUrl("http://127.0.0.1:8080/a", "127.0.0.1")
                && !HostUrlPolicy.isUiHostUrl("http://127.0.0.2:8080/a", "127.0.0.1"),
            "HostUrlPolicy.isUiHostUrl honors explicit uiHost parameter in both 127.0.0.2 and 127.0.0.1 modes");

        // 6. NativeHostBridge delegation matches HostUrlPolicy
        check(NativeHostBridge.isGatewayUrl("http://127.0.0.1:" + NativeHostBridge.gatewayPort() + "/api/status")
                && !NativeHostBridge.isGatewayUrl("https://example.com/")
                && NativeHostBridge.isForbiddenBrowserUrl("file:///sdcard/a.html")
                && !NativeHostBridge.isForbiddenBrowserUrl("https://example.com/"),
            "NativeHostBridge URL policy methods delegate consistently to HostUrlPolicy");

        // 7. Real edge insets (cutout + IME) across setup root & native shell keyboard helper
        check(java.util.Arrays.equals(
                MainActivity.computeEdgeInsets(35, 16, 108, 16, 64, 80, 120, 80, 90),
                new int[] { 16, 108, 16, 64 }),
            "MainActivity.computeEdgeInsets API 35 preserves merged systemBars|displayCutout 4 edges");
        check(java.util.Arrays.equals(
                MainActivity.computeEdgeInsets(29, 0, 72, 24, 48, 88, 96, 12, 60),
                new int[] { 88, 96, 24, 60 }),
            "MainActivity.computeEdgeInsets API 29 merges 4-edge DisplayCutout max");
        check(java.util.Arrays.equals(
                MainActivity.computeEdgeInsets(28, 40, 60, 0, 48, 20, 96, 72, 48),
                new int[] { 40, 96, 72, 48 }),
            "MainActivity.computeEdgeInsets API 28 merges 4-edge DisplayCutout max");
        check(java.util.Arrays.equals(
                MainActivity.computeEdgeInsets(27, 0, 60, 0, 48, 88, 96, 88, 60),
                new int[] { 0, 60, 0, 48 }),
            "MainActivity.computeEdgeInsets API 27 ignores DisplayCutout");
        check(ha.chi.neo.ui.shell.NativeKeyboardHelper.computeImeLiftBottom(48, 720) == 672
                && ha.chi.neo.ui.shell.NativeKeyboardHelper.computeImeLiftBottom(48, 48) == 0
                && ha.chi.neo.ui.shell.NativeKeyboardHelper.computeImeLiftBottom(48, 0) == 0
                && ha.chi.neo.ui.shell.NativeKeyboardHelper.computeImeLiftBottom(0, 640) == 640,
            "NativeKeyboardHelper.computeImeLiftBottom subtracts gesture nav inset without double-lift");

        // 8. Structural separation: MainActivity no longer hosts stateless URL parsers or dead uiPageDecision
        String mainSrc = readRepoFile("android/java/ha/chi/neo/MainActivity.java");
        check(!mainSrc.contains("parseSecurityUrl(")
                && !mainSrc.contains("isGatewayUrl(")
                && !mainSrc.contains("isUiHost(")
                && !mainSrc.contains("uiPageDecision("),
            "MainActivity removed stateless URL parsers and dead Web uiPageDecision");
        String bridgeSrc = readRepoFile("android/java/ha/chi/neo/NativeHostBridge.java");
        check(bridgeSrc.contains("HostUrlPolicy.isGatewayUrl(")
                && bridgeSrc.contains("HostUrlPolicy.isUiHost(")
                && bridgeSrc.contains("HostUrlPolicy.isUiHostUrl(")
                && bridgeSrc.contains("HostUrlPolicy.isForbiddenBrowserUrl("),
            "NativeHostBridge delegates all 4 URL policy checks to HostUrlPolicy");
    }

    private static void testFirstRunCommitGateAndViewSeparationContracts() throws IOException {
        // 1. Single-commit invariant: same setup epoch commits at most once; shell mounts before pending clears & dispatches
        {
            MainActivity.BootCommitGate<String> gate = new MainActivity.BootCommitGate<>();
            gate.setInitialPending("ACTION_SEND:cold-photo.png");
            int ep1 = gate.beginSetup();
            check(ep1 == 1 && !gate.isBooted() && !gate.isDestroyed(),
                "BootCommitGate beginSetup initializes epoch 1 unbooted");

            List<String> trace = new ArrayList<>();
            boolean first = gate.tryCommitSuccess(ep1, () -> {
                trace.add("mount");
                check(!gate.isBooted(), "booted remains false until shell mount completes");
            }, intent -> {
                trace.add("dispatch:" + intent);
                check(gate.isBooted(), "booted is true before pending intent dispatches");
                check(!gate.tryCommitSuccess(ep1, () -> trace.add("reentrant-mount"), x -> trace.add("reentrant-dispatch")),
                    "re-entrant commit during pending dispatch is rejected");
            });
            boolean second = gate.tryCommitSuccess(ep1, () -> trace.add("dup-mount"), x -> trace.add("dup-dispatch"));
            boolean invalid = gate.tryCommitSuccess(0, () -> trace.add("zero-mount"), x -> trace.add("zero-dispatch"));
            check(first && !second && !invalid && gate.isBooted(),
                "BootCommitGate commits exactly once for current epoch and rejects duplicates/invalid epoch");
            check(trace.equals(List.of("mount", "dispatch:ACTION_SEND:cold-photo.png")),
                "BootCommitGate mounts shell first then dispatches cold-share pending intent once");
        }

        // 2. Retry / devkit-replace re-entry: stale epoch rejected, new epoch preserves pending & commits once
        {
            MainActivity.BootCommitGate<String> gate = new MainActivity.BootCommitGate<>();
            gate.setInitialPending("ACTION_SEND:retry-file.pdf");
            int ep1 = gate.beginSetup();
            // Simulate failure + user retry -> epoch advances to 2, pending preserved
            int ep2 = gate.beginSetup();
            check(ep2 == ep1 + 1 && !gate.isBooted(), "retry advances epoch and keeps booted=false");

            AtomicInteger mounts = new AtomicInteger();
            List<String> dispatched = new ArrayList<>();
            check(!gate.tryCommitSuccess(ep1, mounts::incrementAndGet, dispatched::add),
                "stale epoch-1 completion is rejected after retry starts epoch-2");
            check(mounts.get() == 0 && dispatched.isEmpty() && !gate.isBooted(),
                "rejected stale commit neither mounts shell nor consumes pending");

            check(gate.tryCommitSuccess(ep2, mounts::incrementAndGet, dispatched::add),
                "current epoch-2 completion succeeds");
            check(mounts.get() == 1 && dispatched.equals(List.of("ACTION_SEND:retry-file.pdf")) && gate.isBooted(),
                "retry delivers preserved cold-share pending intent once");

            // Simulate devkit replace/local install tearing down shell -> epoch 3
            int ep3 = gate.beginSetup();
            check(ep3 == ep2 + 1 && !gate.isBooted(), "devkit replace re-enters setup with epoch 3");
            check(!gate.tryCommitSuccess(ep2, mounts::incrementAndGet, dispatched::add),
                "stale epoch-2 rejected during devkit replace");
            check(gate.tryCommitSuccess(ep3, mounts::incrementAndGet, dispatched::add),
                "epoch-3 commits cleanly with empty pending");
            check(mounts.get() == 2 && dispatched.size() == 1 && gate.isBooted(),
                "epoch-3 mounts once and does not re-dispatch already drained pending");
        }

        // 3. Rotation / Activity destruction & recreation: destroyed gate rejects all late commits & intents
        {
            MainActivity.BootCommitGate<String> oldGate = new MainActivity.BootCommitGate<>();
            oldGate.setInitialPending("ACTION_SEND:rot.jpg");
            int ep1 = oldGate.beginSetup();
            oldGate.markDestroyed();
            AtomicInteger oldMounts = new AtomicInteger();
            List<String> oldDispatched = new ArrayList<>();
            check(oldGate.isDestroyed() && !oldGate.isBooted(), "destroyed gate reports destroyed and not booted");
            check(!oldGate.tryCommitSuccess(ep1, oldMounts::incrementAndGet, oldDispatched::add),
                "destroyed gate rejects late setup success commit");
            check(oldGate.beginSetup() == -1, "destroyed gate refuses new setup epoch");
            check(!oldGate.onIncomingIntent(MainActivity.ACTION_PRIV_OK, MainActivity::immediateWhileBooting),
                "destroyed gate refuses incoming intents");
            check(oldMounts.get() == 0 && oldDispatched.isEmpty(),
                "destroyed gate executes zero mounts and zero dispatches");

            // Edge race: destroy happens mid-mountNativeShell -> does not commit or dispatch pending
            MainActivity.BootCommitGate<String> midGate = new MainActivity.BootCommitGate<>();
            midGate.setInitialPending("ACTION_SEND:mid.jpg");
            int epMid = midGate.beginSetup();
            List<String> midDispatched = new ArrayList<>();
            boolean midOk = midGate.tryCommitSuccess(epMid, midGate::markDestroyed, midDispatched::add);
            check(!midOk && !midGate.isBooted() && midDispatched.isEmpty(),
                "destruction during mountNativeShell aborts commit and skips pending dispatch");

            // Recreated Activity starts fresh gate and commits once
            MainActivity.BootCommitGate<String> freshGate = new MainActivity.BootCommitGate<>();
            freshGate.setInitialPending("ACTION_SEND:rot.jpg");
            int freshEp = freshGate.beginSetup();
            List<String> freshDispatched = new ArrayList<>();
            check(freshGate.tryCommitSuccess(freshEp, () -> {}, freshDispatched::add)
                    && freshDispatched.equals(List.of("ACTION_SEND:rot.jpg")),
                "recreated Activity gate commits once and hands off cold share");
        }

        // 4. Cold-share vs immediate-while-booting confirm intents (PRIV_OK/CONSENT/A11Y_OK bypass pending)
        {
            MainActivity.BootCommitGate<String> gate = new MainActivity.BootCommitGate<>();
            gate.setInitialPending("ACTION_SEND:initial.txt");
            int ep = gate.beginSetup();
            check(gate.onIncomingIntent(MainActivity.ACTION_PRIV_OK, MainActivity::immediateWhileBooting),
                "PRIV_OK dispatches immediately while booting without overwriting pending");
            check(gate.onIncomingIntent(MainActivity.ACTION_CONSENT, MainActivity::immediateWhileBooting),
                "CONSENT dispatches immediately while booting without overwriting pending");
            check(gate.onIncomingIntent(MainActivity.ACTION_A11Y_OK, MainActivity::immediateWhileBooting),
                "A11Y_OK dispatches immediately while booting without overwriting pending");
            check(!gate.onIncomingIntent("ACTION_SEND:updated.txt", MainActivity::immediateWhileBooting),
                "subsequent cold-share while booting updates pending instead of immediate dispatch");

            List<String> delivered = new ArrayList<>();
            check(gate.tryCommitSuccess(ep, () -> {}, delivered::add)
                    && delivered.equals(List.of("ACTION_SEND:updated.txt")),
                "commit delivers latest cold-share pending intent after shell mount");
            check(gate.onIncomingIntent("ACTION_SEND:warm.txt", MainActivity::immediateWhileBooting),
                "post-boot incoming share dispatches immediately");
        }

        // 5. FirstRunView.ProgressTracker speed smoothing, ETA formatting & phase reset
        {
            FirstRunView.ProgressTracker trk = new FirstRunView.ProgressTracker();
            FirstRunView.ProgressTracker.Snapshot unknown = trk.sample(10L << 20, 0L, 1_000L);
            check(unknown.indeterminate() && unknown.percent() == 0 && "10.0 MB".equals(unknown.line()),
                "ProgressTracker handles unknown total as indeterminate MB line");

            FirstRunView.ProgressTracker.Snapshot s0 = trk.sample(0L, 200L << 20, 2_000L);
            check(!s0.indeterminate() && s0.percent() == 0 && "0.0 MB / 200 MB · 0%".equals(s0.line()),
                "ProgressTracker resets on new phase and formats initial percentage");

            FirstRunView.ProgressTracker.Snapshot s1 = trk.sample(10L << 20, 200L << 20, 3_000L);
            check(!s1.indeterminate() && s1.percent() == 5
                    && s1.line().contains("10.0 MB / 200 MB · 5%")
                    && s1.line().contains("10.0 MB/s")
                    && s1.line().contains("19"),
                "ProgressTracker computes 10 MB/s and 19s ETA after 1s sample");

            FirstRunView.ProgressTracker.Snapshot sSlow = trk.sample(11L << 20, 200L << 20, 13_000L);
            check(sSlow.line().contains("剩约") && !sSlow.indeterminate(),
                "ProgressTracker smooths speed across slow interval and formats ETA");

            // Phase reset when done decreases (e.g., download finished -> extraction starts from 0)
            FirstRunView.ProgressTracker.Snapshot sReset = trk.sample(2L << 20, 100L << 20, 14_000L);
            check(!sReset.indeterminate() && sReset.percent() == 2 && !sReset.line().contains("/s"),
                "ProgressTracker resets speed & ETA when a new phase starts at lower byte offset");

            FirstRunView.ProgressTracker.Snapshot sDone = trk.sample(100L << 20, 100L << 20, 15_000L);
            check(sDone.percent() == 100 && !sDone.line().contains("剩约"),
                "ProgressTracker omits ETA at 100% completion");
        }

        // 6. Structural ownership: single commitSetupSuccess point in MainActivity & one-way FirstRunView boundary
        String mainSrc = readRepoFile("android/java/ha/chi/neo/MainActivity.java");
        int commitCalls = 0;
        for (int idx = 0; (idx = mainSrc.indexOf("commitSetupSuccess(", idx)) >= 0; idx += "commitSetupSuccess(".length()) {
            commitCalls++;
        }
        check(commitCalls == 4, // 1 declaration + 3 setup/devkit delivery paths
            "MainActivity funnels all 3 setup/devkit delivery paths into single commitSetupSuccess() (count=" + commitCalls + ")");
        check(!mainSrc.contains("showNative(); booted = true;")
                && !mainSrc.contains("buildSetupUi(")
                && !mainSrc.contains("new Mark(")
                && mainSrc.contains("new FirstRunView(")
                && mainSrc.contains("private void showNative()"),
            "MainActivity delegates setup UI to FirstRunView and preserves single commit point + showNative()");
        String firstRunCode = readRepoFile("android/java/ha/chi/neo/FirstRunView.java")
            .replaceAll("/\\*[\\s\\S]*?\\*/|//[^\\n]*", "");
        check(!firstRunCode.contains("MainActivity")
                && !firstRunCode.contains("GatewayService")
                && !firstRunCode.contains("Updater.")
                && !firstRunCode.contains("NativeHostBridge"),
            "FirstRunView code has zero reverse references to MainActivity/GatewayService/Updater/NativeHostBridge");
    }

    private static void testR2BookmarkHeadAndExportDegradedContracts() {
        // R2-M02: normalizeBookmarkHead 先统一 CRLF 再 trim 再按代理对安全截断 200 字符，不二次删尾部有效空格
        String sp1 = "x".repeat(199) + " A";
        String sp2 = "x".repeat(199) + "B";
        String normSp1 = ha.chi.neo.ui.model.DrawerLogic.normalizeBookmarkHead(sp1);
        check(normSp1.length() == 200 && normSp1.endsWith(" "),
            "R2-M02: 200th char space preserved without post-slice trim");
        List<ha.chi.neo.ui.model.UiBlock> spBlocks = List.of(
            new ha.chi.neo.ui.model.MsgFooterBlock("f1", "live:r1:a", "assistant", "", sp1, false),
            new ha.chi.neo.ui.model.MsgFooterBlock("f2", "live:r2:a", "assistant", "", sp2, false)
        );
        check(ha.chi.neo.ui.model.DrawerLogic.countLaterBookmarkMatches(spBlocks, "f1", "assistant", sp1) == 0,
            "R2-M02: sp1 (199x + ' A') does not count sp2 (199x + 'B') as duplicate");

        String crlf1 = "a\r\n".repeat(99) + "XY";
        String normCrlf = ha.chi.neo.ui.model.DrawerLogic.normalizeBookmarkHead(crlf1);
        check(normCrlf.length() == 200 && normCrlf.equals("a\n".repeat(99) + "XY"),
            "R2-M02: CRLF normalized before 200-char slicing");

        String sur = "a".repeat(199) + "\uD83D\uDE00TAIL";
        String normSur = ha.chi.neo.ui.model.DrawerLogic.normalizeBookmarkHead(sur);
        check(normSur.length() == 199 && normSur.equals("a".repeat(199)),
            "R2-M02: surrogate pair at char 199/200 backs off to 199 without orphan high surrogate");

        // R2-M05: NativePagesClient 透传并严格校验 excerptOnlyCount / truncatedItems，BookmarksPageView 诚实提示降级数量
        NativeDrawerClient.ExportResult degraded = ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
            true, "{\"ok\":true,\"file\":\"/exports/bm.md\",\"count\":5,\"excerptOnlyCount\":1,\"truncatedItems\":2}", "", 5);
        check(degraded.ok() && degraded.count() == 5 && degraded.excerptOnlyCount() == 1 && degraded.truncatedItems() == 2,
            "R2-M05: parseBookmarksExportBody preserves excerptOnlyCount and truncatedItems");

        NativeDrawerClient.ExportResult clean = ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
            true, "{\"ok\":true,\"file\":\"/exports/bm.md\",\"count\":3}", "", 3);
        check(clean.ok() && clean.count() == 3 && clean.excerptOnlyCount() == 0 && clean.truncatedItems() == 0,
            "R2-M05: omitted optional degraded counts default to 0");

        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
                true, "{\"ok\":true,\"file\":\"/exports/bm.md\",\"count\":2,\"excerptOnlyCount\":-1}", "", 2).ok(),
            "R2-M05: negative excerptOnlyCount rejected");
        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
                true, "{\"ok\":true,\"file\":\"/exports/bm.md\",\"count\":2,\"truncatedItems\":1.5}", "", 2).ok(),
            "R2-M05: fractional truncatedItems rejected");
        check(!ha.chi.neo.ui.net.NativePagesClient.parseBookmarksExportBody(
                true, "{\"ok\":true,\"file\":\"/exports/bm.md\",\"count\":2,\"excerptOnlyCount\":\"1\"}", "", 2).ok(),
            "R2-M05: string excerptOnlyCount rejected");

        String sumClean = BookmarksPageView.formatExportSummary(clean);
        check(sumClean.contains("3") && !sumClean.contains("摘录") && !sumClean.contains("截断"),
            "R2-M05: clean export summary has no degraded warning: " + sumClean);
        String sumExcerpt = BookmarksPageView.formatExportSummary(
            new NativeDrawerClient.ExportResult(true, 3, "/exports/bm.md", false, "", 1, 0));
        check(sumExcerpt.contains("3") && sumExcerpt.contains("1") && sumExcerpt.contains("摘录"),
            "R2-M05: excerpt-only export summary discloses degraded count: " + sumExcerpt);
        String sumTrunc = BookmarksPageView.formatExportSummary(
            new NativeDrawerClient.ExportResult(true, 3, "/exports/bm.md", false, "", 0, 2));
        check(sumTrunc.contains("3") && sumTrunc.contains("2") && sumTrunc.contains("截断"),
            "R2-M05: truncated export summary discloses truncated count: " + sumTrunc);
        String sumBoth = BookmarksPageView.formatExportSummary(degraded);
        check(sumBoth.contains("5") && sumBoth.contains("1") && sumBoth.contains("2")
                && sumBoth.contains("摘录") && sumBoth.contains("截断"),
            "R2-M05: combined degraded summary discloses both excerpt-only and truncated counts: " + sumBoth);
    }

    private static String readRepoFile(String relPath) throws IOException {
        String repoProp = System.getProperty("repo.root", "").trim();
        if (!repoProp.isEmpty()) {
            Path p = Paths.get(repoProp).resolve(relPath);
            if (Files.exists(p)) return Files.readString(p, StandardCharsets.UTF_8);
        }
        Path cur = Paths.get("").toAbsolutePath();
        while (cur != null) {
            Path candidate = cur.resolve(relPath);
            if (Files.exists(candidate)) return Files.readString(candidate, StandardCharsets.UTF_8);
            cur = cur.getParent();
        }
        throw new IOException("Cannot locate repo file: " + relPath);
    }
}
