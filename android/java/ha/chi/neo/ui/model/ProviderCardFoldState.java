package ha.chi.neo.ui.model;

import ha.chi.neo.ui.model.SettingsProviderModels.LoginStatus;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;

/**
 * 纯 JVM 接口详情/登录卡展开折叠策略与状态机（零 android.* / org.json.*）。
 * 1) 区分「服务商支持登录（ProviderEntry.login）」与「实际已完成健康登录（LoginStatus）」：
 *    - 未登录、登录态未知/过期（stale/unknown）、待验证（verificationRequired）或登录进行中（pending）默认自动展开；
 *    - 仅当当前在用且已确认健康登录，或当前在用且已配置 API Key 时，默认允许收起；
 * 2) 尊重用户手动折叠/展开操作：用户手动切换后，后台轮询、配额刷新或重新拉取列表不覆写手动状态，
 *    仅在切换查看不同服务商时重置为跟随自动策略；
 * 3) Codnexture（Codex）模式保持由独立登录/中转卡片宿主接管，provCardHost 始终隐藏。
 */
public final class ProviderCardFoldState {
    /** 渲染接口头栏操作按钮与折叠容器的纯值决定。 */
    public record FoldUiState(boolean cardHostVisible, boolean moreButtonVisible, boolean codexManaged) {}

    private String viewedProviderId = "";
    private Boolean manualOpen;
    private LoginStatus loginStatus;

    /** 判断某登录态是否处于“已确认、可正常调用模型”的健康已登录状态。 */
    public static boolean isLoginConfirmed(LoginStatus status) {
        return status != null
            && status.loggedIn()
            && !status.unknown()
            && !status.stale()
            && !status.verificationRequired()
            && !status.pending();
    }

    /** 判断某服务商在给定登录态下默认是否应自动展开详情/登录卡。 */
    public static boolean shouldAutoExpand(ProviderEntry provider, LoginStatus loginStatus) {
        if (provider == null) return false;
        if (!provider.active()) return true;
        if (provider.supportsLogin()) return !isLoginConfirmed(loginStatus);
        return !provider.hasKey();
    }

    /** 同步当前查看的服务商 ID（后台刷新列表命中同一 ID 时保留用户手动折叠态）。 */
    public void syncViewedProvider(String providerId) {
        String id = UiBlock.safe(providerId);
        if (!viewedProviderId.isEmpty() && !viewedProviderId.equals(id)) {
            manualOpen = null;
        }
        viewedProviderId = id;
    }

    /** 用户在下拉选单切换到新服务商时，清掉上一个服务商的手动折叠覆写。 */
    public void onProviderSelected(String providerId) {
        String id = UiBlock.safe(providerId);
        if (!viewedProviderId.equals(id)) {
            manualOpen = null;
            viewedProviderId = id;
        }
    }

    /** 更新最近一次观测到的 OAuth 登录状态（绝不覆写用户手动折叠/展开态）。 */
    public void onLoginStatusUpdated(LoginStatus status) {
        this.loginStatus = status;
    }

    /** 用户点击「收起 / 详情」手动切换当前卡片展开态。 */
    public boolean toggleManual(ProviderEntry viewed) {
        boolean next = !isExpanded(viewed);
        manualOpen = Boolean.valueOf(next);
        return next;
    }

    /** 显式设定手动展开/折叠态（便于测试与明确交互入口）。 */
    public void setManualOpen(boolean open) {
        manualOpen = Boolean.valueOf(open);
    }

    public Boolean manualOverride() {
        return manualOpen;
    }

    public LoginStatus currentLoginStatus() {
        return loginStatus;
    }

    public boolean isExpanded(ProviderEntry viewed) {
        if (viewed == null) return false;
        if (manualOpen != null) return manualOpen.booleanValue();
        return shouldAutoExpand(viewed, loginStatus);
    }

    /** 计算 HachiNeo / Codnexture 双变体下 provCardHost 与头栏按钮的最终展示态。 */
    public FoldUiState resolveUi(ProviderEntry viewed, boolean codexActive, boolean creatingCustom) {
        if (codexActive) {
            return new FoldUiState(false, !creatingCustom, true);
        }
        boolean open = isExpanded(viewed);
        return new FoldUiState(open, viewed != null, false);
    }
}
