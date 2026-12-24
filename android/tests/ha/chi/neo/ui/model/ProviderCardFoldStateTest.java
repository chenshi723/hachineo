package ha.chi.neo.ui.model;

import ha.chi.neo.ui.model.SettingsProviderModels.LoginStatus;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;

import java.util.List;

/**
 * 纯 JVM 行为测试：验证 ProviderCardFoldState 与 ProviderEntry.autoExpanded() 在
 * 未登录、登录失效/待验证、已登录、已配 Key、用户手动折叠后防重弹、切换厂商重置以及 Codnexture 分支下的行为。
 */
public final class ProviderCardFoldStateTest {
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static ProviderEntry provider(String id, String group, boolean login, boolean hasKey, boolean active) {
        return new ProviderEntry(
            id, id, id, group, false, login, login,
            "", "", "", "", "", "", "", false, 0, 0, List.of(),
            "", "", "", hasKey, "", false, false, active
        );
    }

    private static LoginStatus loginStatus(
        boolean loggedIn, boolean unknown, boolean stale,
        boolean pending, boolean verificationRequired, boolean lastFailed
    ) {
        return new LoginStatus(
            loggedIn, unknown, stale, loggedIn ? "oauth-personal" : "none",
            loggedIn ? "user@example.com" : "", "", "",
            pending, false, false, pending ? "https://accounts.example.com/auth" : "",
            verificationRequired, verificationRequired ? "https://accounts.example.com/verify" : "",
            stale || unknown ? "probe failed" : "", lastFailed, null
        );
    }

    public static void main(String[] args) {
        testUnauthenticatedLoginAutoExpands();
        testExpiredStaleUnknownPendingVerificationAutoExpands();
        testConfirmedLoggedInDefaultCollapses();
        testKeyProviderDefaultCollapseAndExpand();
        testManualFoldSurvivesRefreshAndPolling();
        testManualExpandSurvivesRefreshAndResetsOnProviderSwitch();
        testCodnextureBranchRegression();
        System.out.println("PASS ProviderCardFoldStateTest (" + passed + " assertions)");
    }

    private static void testUnauthenticatedLoginAutoExpands() {
        ProviderEntry activeLogin = provider("antigravity", "antigravity", true, false, true);
        check(activeLogin.supportsLogin(), "login capability flag preserved");
        check(activeLogin.autoExpanded(), "0-arg autoExpanded() does not mistake login capability for loggedIn");
        check(activeLogin.autoExpanded(null), "autoExpanded(null) expands login provider when status not loaded");
        check(activeLogin.autoExpanded(LoginStatus.EMPTY), "autoExpanded(EMPTY) expands when not logged in");

        ProviderCardFoldState state = new ProviderCardFoldState();
        state.syncViewedProvider("antigravity");
        ProviderCardFoldState.FoldUiState beforeStatus = state.resolveUi(activeLogin, false, false);
        check(beforeStatus.cardHostVisible() && beforeStatus.moreButtonVisible() && !beforeStatus.codexManaged(),
            "active login provider opens card before login status arrives");

        state.onLoginStatusUpdated(loginStatus(false, false, false, false, false, false));
        ProviderCardFoldState.FoldUiState loggedOut = state.resolveUi(activeLogin, false, false);
        check(loggedOut.cardHostVisible(), "active login provider stays expanded when loggedIn=false");
    }

    private static void testExpiredStaleUnknownPendingVerificationAutoExpands() {
        ProviderEntry activeLogin = provider("antigravity", "antigravity", true, false, true);

        LoginStatus staleCached = loginStatus(true, false, true, false, false, false);
        LoginStatus unknownProbe = loginStatus(false, true, false, false, false, false);
        LoginStatus unknownWithCached = loginStatus(true, true, false, false, false, false);
        LoginStatus verifyReq = loginStatus(false, false, false, false, true, false);
        LoginStatus verifyReqDefensive = loginStatus(true, false, false, false, true, false);
        LoginStatus pendingAuth = loginStatus(false, false, false, true, false, false);
        LoginStatus pendingSwitch = loginStatus(true, false, false, true, false, false);
        LoginStatus failedLogout = loginStatus(false, false, false, false, false, true);

        check(activeLogin.autoExpanded(staleCached), "stale cached login auto-expands");
        check(activeLogin.autoExpanded(unknownProbe), "unknown login status auto-expands");
        check(activeLogin.autoExpanded(unknownWithCached), "unknown=true even with loggedIn=true auto-expands");
        check(activeLogin.autoExpanded(verifyReq), "verificationRequired auto-expands");
        check(activeLogin.autoExpanded(verifyReqDefensive), "verificationRequired overrides loggedIn=true and auto-expands");
        check(activeLogin.autoExpanded(pendingAuth), "pending OAuth flow auto-expands");
        check(activeLogin.autoExpanded(pendingSwitch), "pending account switch auto-expands");
        check(activeLogin.autoExpanded(failedLogout), "lastFailed + !loggedIn auto-expands");

        // Confirmed logged-in transitions to stale / verificationRequired on refresh -> auto-expands if user didn't fold
        ProviderCardFoldState state = new ProviderCardFoldState();
        state.syncViewedProvider("antigravity");
        state.onLoginStatusUpdated(loginStatus(true, false, false, false, false, false));
        check(!state.resolveUi(activeLogin, false, false).cardHostVisible(), "confirmed login starts collapsed");
        state.onLoginStatusUpdated(verifyReq);
        check(state.resolveUi(activeLogin, false, false).cardHostVisible(),
            "transition to verificationRequired auto-expands when user has not manually folded");
    }

    private static void testConfirmedLoggedInDefaultCollapses() {
        ProviderEntry activeLogin = provider("antigravity", "antigravity", true, false, true);
        ProviderEntry inactiveLogin = provider("antigravity-enterprise", "antigravity", true, false, false);
        LoginStatus healthy = loginStatus(true, false, false, false, false, false);

        check(ProviderCardFoldState.isLoginConfirmed(healthy), "healthy login status is confirmed");
        check(!activeLogin.autoExpanded(healthy), "active login provider with confirmed login collapses by default");
        check(inactiveLogin.autoExpanded(healthy), "inactive login provider stays expanded even when logged in");

        ProviderCardFoldState state = new ProviderCardFoldState();
        state.syncViewedProvider("antigravity");
        state.onLoginStatusUpdated(healthy);
        ProviderCardFoldState.FoldUiState ui = state.resolveUi(activeLogin, false, false);
        check(!ui.cardHostVisible() && ui.moreButtonVisible() && !ui.codexManaged(),
            "confirmed active login collapses host and keeps details toggle visible");
    }

    private static void testKeyProviderDefaultCollapseAndExpand() {
        ProviderEntry activeWithKey = provider("gemini", "antigravity", false, true, true);
        ProviderEntry activeNoKey = provider("gemini", "antigravity", false, false, true);
        ProviderEntry inactiveWithKey = provider("gemini", "antigravity", false, true, false);
        LoginStatus loggedOut = loginStatus(false, false, false, false, false, false);

        check(!activeWithKey.autoExpanded(), "active API key provider with key collapses by default");
        check(!activeWithKey.autoExpanded(loggedOut), "active API key provider ignores OAuth loggedOut state");
        check(activeNoKey.autoExpanded(), "active API key provider without key auto-expands");
        check(inactiveWithKey.autoExpanded(), "inactive API key provider auto-expands");

        ProviderCardFoldState state = new ProviderCardFoldState();
        state.syncViewedProvider("gemini");
        state.onLoginStatusUpdated(loggedOut);
        check(!state.resolveUi(activeWithKey, false, false).cardHostVisible(),
            "state resolves active keyed provider as collapsed");
        check(state.resolveUi(activeNoKey, false, false).cardHostVisible(),
            "state resolves active unkeyed provider as expanded");
    }

    private static void testManualFoldSurvivesRefreshAndPolling() {
        ProviderEntry activeLogin = provider("antigravity", "antigravity", true, false, true);
        ProviderCardFoldState state = new ProviderCardFoldState();
        state.syncViewedProvider("antigravity");
        state.onLoginStatusUpdated(loginStatus(false, false, false, false, false, false));
        check(state.isExpanded(activeLogin), "unauthenticated login card starts auto-expanded");

        // User manually collapses the card
        boolean afterToggle = state.toggleManual(activeLogin);
        check(!afterToggle && Boolean.FALSE.equals(state.manualOverride()), "manual toggle sets override to FALSE");
        check(!state.resolveUi(activeLogin, false, false).cardHostVisible(), "card host hides after manual collapse");

        // Background provider reload + polling / status refreshes must NOT re-open the card
        state.syncViewedProvider("antigravity");
        state.onLoginStatusUpdated(loginStatus(false, false, false, false, false, false));
        check(!state.resolveUi(activeLogin, false, false).cardHostVisible(), "logged-out refresh does not reopen manual fold");

        state.onLoginStatusUpdated(loginStatus(false, false, false, true, false, false));
        check(!state.resolveUi(activeLogin, false, false).cardHostVisible(), "pending poll refresh does not reopen manual fold");

        state.onLoginStatusUpdated(loginStatus(false, false, false, false, true, false));
        check(!state.resolveUi(activeLogin, false, false).cardHostVisible(), "verificationRequired refresh does not reopen manual fold");

        state.onLoginStatusUpdated(loginStatus(true, false, true, false, false, false));
        check(!state.resolveUi(activeLogin, false, false).cardHostVisible(), "stale refresh does not reopen manual fold");

        state.onLoginStatusUpdated(null);
        check(!state.resolveUi(activeLogin, false, false).cardHostVisible(), "null/failed refresh does not reopen manual fold");
    }

    private static void testManualExpandSurvivesRefreshAndResetsOnProviderSwitch() {
        ProviderEntry activeLogin = provider("antigravity", "antigravity", true, false, true);
        ProviderEntry inactiveKey = provider("gemini", "antigravity", false, true, false);
        LoginStatus healthy = loginStatus(true, false, false, false, false, false);

        ProviderCardFoldState state = new ProviderCardFoldState();
        state.syncViewedProvider("antigravity");
        state.onLoginStatusUpdated(healthy);
        check(!state.isExpanded(activeLogin), "healthy login starts collapsed");

        // User manually expands to inspect quota/actions
        check(state.toggleManual(activeLogin), "manual toggle expands collapsed card");
        state.onLoginStatusUpdated(healthy);
        state.syncViewedProvider("antigravity");
        check(state.isExpanded(activeLogin), "subsequent quota/login refresh keeps manually expanded card open");

        // Switching to a different provider clears manual override
        state.onProviderSelected("gemini");
        check(state.manualOverride() == null, "selecting another provider clears manual override");
        check(state.isExpanded(inactiveKey), "inactive provider auto-expands after switch");

        // Switching back to antigravity preserves known healthy loginStatus and defaults back to collapsed
        state.onProviderSelected("antigravity");
        check(state.manualOverride() == null && state.currentLoginStatus() == healthy,
            "switching back retains known loginStatus without stale manual override");
        check(!state.isExpanded(activeLogin), "healthy active login defaults collapsed after switching back");
    }

    private static void testCodnextureBranchRegression() {
        ProviderEntry codexLogin = provider("codex-chatgpt", "codex", true, false, true);
        ProviderEntry codexKey = provider("codex-openai", "codex", false, false, false);
        ProviderEntry codexCustom = provider("codex-custom-1", "codex", false, true, true);

        ProviderCardFoldState state = new ProviderCardFoldState();
        state.syncViewedProvider("codex-chatgpt");
        state.onLoginStatusUpdated(loginStatus(false, false, false, false, true, false));
        state.setManualOpen(true);

        // Even with unauthenticated/verificationRequired/manualOpen=true, Codnexture never opens AGY provCardHost
        for (ProviderEntry p : new ProviderEntry[] { codexLogin, codexKey, codexCustom, null }) {
            ProviderCardFoldState.FoldUiState normal = state.resolveUi(p, true, false);
            check(!normal.cardHostVisible() && normal.moreButtonVisible() && normal.codexManaged(),
                "Codnexture hides provCardHost and shows '+ 添加' button when not creating custom");

            ProviderCardFoldState.FoldUiState creating = state.resolveUi(p, true, true);
            check(!creating.cardHostVisible() && !creating.moreButtonVisible() && creating.codexManaged(),
                "Codnexture hides both provCardHost and '+ 添加' button while creating custom provider");
        }
    }
}
